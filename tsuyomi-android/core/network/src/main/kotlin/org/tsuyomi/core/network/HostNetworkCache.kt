/*
 * SPDX-FileCopyrightText: 2026 Tsuyomi Contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package org.tsuyomi.core.network

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInput
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.EOFException
import java.io.IOException
import java.nio.charset.CharacterCodingException
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap
import org.tsuyomi.core.files.QuotaFileStore
import org.tsuyomi.core.files.StorageException
import org.tsuyomi.shared.sourcecontract.DecodeMode
import org.tsuyomi.shared.sourcecontract.NetworkCacheState
import org.tsuyomi.shared.sourcecontract.SourceNetworkResponse

data class HostNetworkCacheKey(
    val sourceId: String,
    val extensionVersion: String,
    val identity: String,
    val decode: DecodeMode,
)

interface HostNetworkCache {
    fun beginRefresh(key: HostNetworkCacheKey): HostNetworkRefresh
    fun get(key: HostNetworkCacheKey): SourceNetworkResponse?
    fun put(key: HostNetworkCacheKey, response: SourceNetworkResponse)
    fun remove(key: HostNetworkCacheKey)
    fun removeIfSame(key: HostNetworkCacheKey, response: SourceNetworkResponse)
    fun putIfAbsent(key: HostNetworkCacheKey, response: SourceNetworkResponse)
}

/** Lives only from request preparation through classification and DTO admission. */
class HostNetworkRefresh internal constructor(
    private val order: Order,
    private val sequence: Long,
    private val release: () -> Unit,
) : java.io.Closeable {
    internal class Order {
        var issued = 0L
        var active = 0
        var accepted = 0L
    }

    internal fun publish(write: () -> Unit) = synchronized(order) {
        if (sequence > order.accepted) {
            write()
            order.accepted = sequence
        }
    }

    override fun close() = release()
}

// Only overlapping reads need a watermark. Don't retain a history of URLs or hold a
// partition-wide monitor over cache I/O. Failed/cancelled attempts never advance it.
private class RefreshOrders<K> {
    private val orders = mutableMapOf<K, HostNetworkRefresh.Order>()

    @Synchronized fun begin(key: K): HostNetworkRefresh {
        val order = orders.getOrPut(key) { HostNetworkRefresh.Order() }
        order.active++
        return HostNetworkRefresh(order, ++order.issued) {
            synchronized(this) { if (--order.active == 0) orders.remove(key) }
        }
    }
}

class InMemoryHostNetworkCache : HostNetworkCache {
    private val responses = ConcurrentHashMap<Lookup, SourceNetworkResponse>()
    private val refreshes = RefreshOrders<Lookup>()

    override fun beginRefresh(key: HostNetworkCacheKey) = refreshes.begin(lookup(key))

    override fun get(key: HostNetworkCacheKey): SourceNetworkResponse? = responses[lookup(key)]

    override fun put(key: HostNetworkCacheKey, response: SourceNetworkResponse) {
        responses[lookup(key)] = response
    }

    override fun remove(key: HostNetworkCacheKey) {
        responses.remove(lookup(key))
    }

    override fun removeIfSame(key: HostNetworkCacheKey, response: SourceNetworkResponse) {
        responses.computeIfPresent(lookup(key)) { _, stored -> stored.takeUnless { it.sameRecord(response) } }
    }

    override fun putIfAbsent(key: HostNetworkCacheKey, response: SourceNetworkResponse) {
        responses.putIfAbsent(lookup(key), response)
    }
}

// Replay changes cacheState; diagnosticId survives replay but is not a unique storage token.
// Compare the fields actually persisted, including the body, only on rejection.
private fun SourceNetworkResponse.sameRecord(other: SourceNetworkResponse): Boolean =
    this === other || diagnosticId == other.diagnosticId && status == other.status && finalUrl == other.finalUrl &&
        decodeUsed == other.decodeUsed && headers == other.headers && text == other.text && bytes.contentEquals(other.bytes)

private data class Lookup(val sourceId: String, val identity: String, val decode: DecodeMode, val version: String?)

// The historical record stores a bare semantic alias or METHOD:absolute-HTTPS-URL. Only the
// latter contains '/', which is forbidden in a semantic alias by the Host API.
private val HostNetworkCacheKey.isSemanticAlias: Boolean get() = '/' !in identity

private fun lookup(key: HostNetworkCacheKey) =
    Lookup(key.sourceId, key.identity, key.decode, key.extensionVersion.takeIf { key.isSemanticAlias })

/**
 * Private, bounded raw-cache backing. Keep one backing per storage namespace in the app process
 * so that opening a new credential partition or gateway does not rescan on-disk legacy headers.
 */
class FileHostNetworkCache(private val files: QuotaFileStore) {
    /** Bind only an opaque credential revision, not a session, grant or transport. */
    fun forPartition(partition: String = DEFAULT_PARTITION): HostNetworkCache {
        require(partition.isNotBlank() && partition.length <= MAX_PARTITION_BYTES && '\u0000' !in partition)
        return Partition(partition)
    }

    // Only older builds write legacy paths. Snapshot candidate names once per backing, then
    // retry only headers that could not be inspected because of I/O errors.
    private val pendingLegacyPaths by lazy {
        files.entries().mapNotNullTo(ArrayDeque()) { entry ->
            entry.relativePath.takeIf { it.matches(RESPONSE_PATH) && entry.byteCount in 1L..MAX_ENTRY_BYTES.toLong() }
        }
    }
    private val legacyPaths = mutableMapOf<Lookup, MutableList<LegacyEntry>>()

    private val refreshes = RefreshOrders<String>()

    private inner class Partition(private val partition: String) : HostNetworkCache {
        override fun beginRefresh(key: HostNetworkCacheKey) = refreshes.begin(path(key, partition))

        override fun get(key: HostNetworkCacheKey): SourceNetworkResponse? {
            val canonical = path(key, partition)
            return synchronized(lockFor(canonical)) {
                readDecoded(canonical, key, partition)?.let { return@synchronized it }
                for (legacy in legacyPathsFor(key, partition)) {
                    val response = readDecoded(legacy, key, partition, legacy = true) ?: continue
                    // Atomic relocation preserves the readable old file if publication fails.
                    runCatching { files.relocate(legacy, canonical) }
                    return@synchronized response
                }
                null
            }
        }

        override fun put(key: HostNetworkCacheKey, response: SourceNetworkResponse) {
            if (response.text == null || response.bytes != null) return
            val canonical = path(key, partition)
            synchronized(lockFor(canonical)) {
                runCatching { files.write(canonical, encode(key, response)) }
            }
        }

        override fun putIfAbsent(key: HostNetworkCacheKey, response: SourceNetworkResponse) {
            val canonical = path(key, partition)
            synchronized(lockFor(canonical)) {
                if (get(key) == null) put(key, response)
            }
        }

        override fun removeIfSame(key: HostNetworkCacheKey, response: SourceNetworkResponse) {
            val canonical = path(key, partition)
            synchronized(lockFor(canonical)) {
                if (readDecoded(canonical, key, partition)?.sameRecord(response) == true) {
                    runCatching { files.delete(canonical) }
                }
                // A failed migration or another installed version may have left another copy.
                for (legacy in legacyPathsFor(key, partition)) {
                    if (readDecoded(legacy, key, partition, legacy = true)?.sameRecord(response) == true) {
                        runCatching { files.delete(legacy) }
                    }
                }
            }
        }

        override fun remove(key: HostNetworkCacheKey) {
            val canonical = path(key, partition)
            synchronized(lockFor(canonical)) {
                runCatching { files.delete(canonical) }
                for (legacy in legacyPathsFor(key, partition)) deleteLegacy(legacy, key, partition)
            }
        }
    }

    private fun deleteLegacy(path: String, key: HostNetworkCacheKey, partition: String) {
        val stored = runCatching { inspectKey(path) }.getOrNull() ?: return
        if (stored.matches(key) && path == legacyVersionedPath(stored, partition)) {
            runCatching { files.delete(path) }
        }
    }

    private fun legacyPathsFor(key: HostNetworkCacheKey, partition: String): List<String> =
        if (key.isSemanticAlias) {
            // Never read the unversioned alias layout. Cached hits could be re-admitted as
            // last-good by another version, so a matching body header cannot prove provenance.
            listOf(legacyVersionedPath(key, partition))
        } else {
            legacyUrlPathsFor(key, partition)
        }

    @Synchronized
    private fun legacyUrlPathsFor(key: HostNetworkCacheKey, partition: String): List<String> {
        repeat(pendingLegacyPaths.size) {
            val candidate = pendingLegacyPaths.removeFirst()
            val stored = try {
                inspectKey(candidate)
            } catch (_: StorageException) {
                pendingLegacyPaths.addLast(candidate)
                return@repeat
            } ?: return@repeat
            if (!stored.isSemanticAlias) {
                legacyPaths.getOrPut(lookup(stored)) { mutableListOf() }.add(LegacyEntry(candidate, stored))
            }
        }
        // Partition is absent from the header. Require its exact historical hash before opening a body.
        return legacyPaths[lookup(key)].orEmpty().mapNotNull { entry ->
            entry.path.takeIf { it == legacyVersionedPath(entry.key, partition) }
        }
    }

    private data class LegacyEntry(val path: String, val key: HostNetworkCacheKey)

    private fun inspectKey(path: String): HostNetworkCacheKey? = try {
        files.inspect(path) { it.readKey() }
    } catch (error: StorageException) {
        val cause = error.cause
        if (cause is IOException && cause !is EOFException && cause !is CharacterCodingException) throw error
        null
    } catch (_: IllegalArgumentException) {
        null
    }

    private fun readDecoded(
        path: String,
        key: HostNetworkCacheKey,
        partition: String,
        legacy: Boolean = false,
    ): SourceNetworkResponse? {
        val bytes = runCatching { files.read(path) }.getOrNull() ?: return null
        return try {
            decode(bytes, path, key, partition, legacy)
        } catch (_: Exception) {
            runCatching { files.delete(path) }
            null
        }
    }

    private fun encode(key: HostNetworkCacheKey, response: SourceNetworkResponse): ByteArray {
        val output = ByteArrayOutputStream()
        DataOutputStream(output).use { data ->
            data.writeInt(MAGIC)
            data.writeInt(FORMAT_VERSION)
            data.writeString(key.sourceId)
            data.writeString(key.extensionVersion)
            data.writeString(key.identity)
            data.writeString(key.decode.name)
            data.writeInt(response.status)
            data.writeString(response.finalUrl)
            data.writeInt(response.headers.size)
            response.headers.toSortedMap().forEach { (name, value) ->
                data.writeString(name)
                data.writeString(value)
            }
            data.writeString(requireNotNull(response.text))
            data.writeString(response.decodeUsed.name)
            data.writeString(response.diagnosticId)
        }
        return output.toByteArray()
    }

    private fun decode(
        bytes: ByteArray,
        path: String,
        expected: HostNetworkCacheKey,
        partition: String,
        legacy: Boolean,
    ): SourceNetworkResponse? {
        require(bytes.size in 1..MAX_ENTRY_BYTES)
        DataInputStream(ByteArrayInputStream(bytes)).use { data ->
            val stored = data.readKey()
            if (!stored.matches(expected) || (legacy && path != legacyVersionedPath(stored, partition))) return null
            val status = data.readInt()
            val finalUrl = data.readResponseString(MAX_URL_BYTES)
            val headerCount = data.readInt()
            require(headerCount in 0..32)
            val headers = buildMap {
                repeat(headerCount) {
                    put(data.readResponseString(MAX_METADATA_BYTES), data.readResponseString(MAX_HEADER_BYTES))
                }
            }
            val text = data.readResponseString(MAX_TEXT_BYTES)
            val decodeUsed = DecodeMode.valueOf(data.readResponseString(MAX_METADATA_BYTES))
            val diagnosticId = data.readResponseString(MAX_METADATA_BYTES)
            require(data.available() == 0)
            return SourceNetworkResponse(
                status = status,
                finalUrl = finalUrl,
                headers = headers,
                text = text,
                bytes = null,
                decodeUsed = decodeUsed,
                cacheState = NetworkCacheState.FRESH,
                diagnosticId = diagnosticId,
            )
        }
    }

    private fun DataInput.readKey(): HostNetworkCacheKey {
        require(readInt() == MAGIC && readInt() == FORMAT_VERSION)
        return HostNetworkCacheKey(
            sourceId = readString(MAX_METADATA_BYTES),
            extensionVersion = readString(MAX_METADATA_BYTES),
            identity = readString(MAX_IDENTITY_BYTES),
            decode = DecodeMode.valueOf(readString(MAX_METADATA_BYTES)),
        )
    }

    private fun HostNetworkCacheKey.matches(other: HostNetworkCacheKey): Boolean =
        sourceId == other.sourceId && identity == other.identity && decode == other.decode &&
            (!isSemanticAlias || extensionVersion == other.extensionVersion)

    private fun path(key: HostNetworkCacheKey, partition: String): String = if (key.isSemanticAlias) {
        // Separate filenames keep new writes out of the intermediate build's versioned-path fallback.
        "responses/alias-${hash(versionedMaterial(key, partition))}.bin"
    } else {
        "responses/${hash("${key.sourceId}\u0000$partition\u0000${key.identity}\u0000${key.decode.name}")}.bin"
    }

    private fun legacyVersionedPath(key: HostNetworkCacheKey, partition: String): String =
        "responses/${hash(versionedMaterial(key, partition))}.bin"

    private fun versionedMaterial(key: HostNetworkCacheKey, partition: String): String =
        "${key.sourceId}\u0000${key.extensionVersion}\u0000$partition\u0000${key.identity}\u0000${key.decode.name}"

    private fun hash(material: String): String =
        MessageDigest.getInstance("SHA-256").digest(material.encodeToByteArray()).toHexString()

    private fun lockFor(canonical: String): Any = ENTRY_LOCKS[canonical.hashCode() and (ENTRY_LOCKS.size - 1)]

    private fun DataOutputStream.writeString(value: String) {
        val bytes = value.encodeToByteArray()
        writeInt(bytes.size)
        write(bytes)
    }

    private fun DataInputStream.readResponseString(maxBytes: Int): String =
        readString(minOf(maxBytes, available() - Int.SIZE_BYTES))

    private fun DataInput.readString(maxBytes: Int): String {
        val size = readInt()
        require(size in 0..maxBytes)
        return ByteArray(size).also(::readFully).decodeToString(throwOnInvalidSequence = true)
    }

    private companion object {
        const val MAGIC = 0x54535943
        const val FORMAT_VERSION = 1
        const val MAX_ENTRY_BYTES = 17 * 1024 * 1024
        const val MAX_TEXT_BYTES = 16 * 1024 * 1024
        const val MAX_IDENTITY_BYTES = 8 * 1024
        const val MAX_URL_BYTES = 8 * 1024
        const val MAX_HEADER_BYTES = 64 * 1024
        const val MAX_PARTITION_BYTES = 1024
        const val DEFAULT_PARTITION = "anonymous"
        const val MAX_METADATA_BYTES = 1024
        val RESPONSE_PATH = Regex("responses/[0-9a-f]{64}\\.bin")
        // Same key across cache/store instances must not race migration, replacement or removal.
        val ENTRY_LOCKS = Array(32) { Any() }
    }
}
