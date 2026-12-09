/*
 * SPDX-FileCopyrightText: 2026 Tsuyomi Contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package org.tsuyomi.core.media.api

import android.content.Context
import android.graphics.Bitmap
import kotlinx.coroutines.flow.Flow
import org.tsuyomi.core.media.internal.DefaultCoverRepository
import org.tsuyomi.shared.sourcecontract.HttpsOrigin
import org.tsuyomi.shared.sourcecontract.MediaPurpose

data class CoverMediaPayload(val bytes: ByteArray, val contentType: String)

fun interface CoverMediaFetcher {
    suspend fun fetch(url: String, referrerUrl: String?): CoverMediaPayload
    /** Bind host-owned reference/lifetime once; legacy fetchers retain their original transport. */
    fun prepare(request: CoverRequest): CoverMediaFetcher = this
    fun checkCurrent() = Unit
    suspend fun admit() = Unit
    /** Rechecks the prepared owner around only the final non-suspending cache mutation. */
    suspend fun admitPublication(action: () -> Unit) {
        admit()
        checkCurrent()
        action()
    }
    val ownerIdentity: Any get() = this
}

enum class MediaKind {
    COVER,
    READER_ILLUSTRATION,
}

/** Host-side observed references, never a producer-visible permission or serialized cache state. */
sealed interface SourceMediaReference {
    data class Cover(
        val sourceId: String,
        val remoteBookId: String,
        val coverUrl: String?,
        val canonicalReferrer: String?,
        val coverPurpose: MediaPurpose = MediaPurpose.SOURCE_AUTHENTICATED,
    ) : SourceMediaReference
    class Chapter(
        val document: org.tsuyomi.shared.sourcecontract.ReaderDocument,
        val chapter: org.tsuyomi.shared.sourcecontract.SourceChapter,
        val networkAdmission: (suspend () -> Unit)? = null,
        val admission: () -> Unit = {},
    ) : SourceMediaReference
    class Forum(
        val sourceId: String,
        val remoteBookId: String,
        val image: org.tsuyomi.shared.sourcecontract.ReaderBlock.Image,
        val canonicalReferrer: String,
        val networkAdmission: (suspend () -> Unit)? = null,
        val admission: () -> Unit,
    ) : SourceMediaReference
}

data class CoverRequest(
    val sourceId: String,
    val packageRevision: String,
    val credentialRevision: String,
    val transportUrl: String,
    val referrerUrl: String? = null,
    val targetWidthPx: Int,
    val targetHeightPx: Int,
    val fallback: FallbackSpec,
    val mediaKind: MediaKind = MediaKind.COVER,
    val sourceReference: SourceMediaReference? = null,
    val purpose: MediaPurpose = MediaPurpose.SOURCE_AUTHENTICATED,
) {
    init {
        require(sourceId.isNotBlank())
        require(packageRevision.isNotBlank())
        require(credentialRevision.isNotBlank())
        require(targetWidthPx > 0 && targetHeightPx > 0)
    }
}

data class FallbackSpec(val title: String, val sourceLabel: String?)

enum class CoverFailureReason {
    INVALID_REFERENCE,
    ORIGIN_NOT_GRANTED,
    NETWORK,
    RESPONSE_REJECTED,
    DECODE_FAILED,
}

sealed interface CoverUiState {
    data class Absent(val fallback: FallbackSpec) : CoverUiState
    data class Loading(val fallback: FallbackSpec) : CoverUiState
    data class Ready(val bitmap: Bitmap) : CoverUiState
    data class StaleReady(val bitmap: Bitmap, val provenance: String) : CoverUiState
    data class Failed(val reason: CoverFailureReason, val fallback: FallbackSpec) : CoverUiState
    data class Fallback(val spec: FallbackSpec) : CoverUiState
}

/** Exact bytes prepared under the original download owner, verified against current disk. */
class OfflineMediaReadback internal constructor(
    private val read: suspend (OfflineMediaReadbacks?, () -> Unit) -> Boolean,
) {
    /** Reads disk without fetching or decoding. A successful read can supply proof to the same batch. */
    suspend fun verify(readbacks: OfflineMediaReadbacks? = null, admission: () -> Unit): Boolean = read(readbacks, admission)
}

internal const val COVER_DISK_MAX_BYTES = 128L * 1024L * 1024L
internal const val OFFLINE_MEDIA_ENTRY_LIMIT = 4_000
internal const val OFFLINE_MEDIA_DISK_MAX_BYTES = 512L * 1024L * 1024L
internal const val OFFLINE_MEDIA_DISK_MAX_ENTRIES = 16_000
internal val COVER_DISK_QUOTA = org.tsuyomi.core.files.StorageQuota(COVER_DISK_MAX_BYTES, OFFLINE_MEDIA_ENTRY_LIMIT)
internal val OFFLINE_MEDIA_DISK_QUOTA = org.tsuyomi.core.files.StorageQuota(OFFLINE_MEDIA_DISK_MAX_BYTES, OFFLINE_MEDIA_DISK_MAX_ENTRIES)
internal fun offlineMediaNamespace(cacheNamespace: String): String = "offline-$cacheNamespace"
internal data class OfflineMediaFingerprint(val size: Int, val digest: ByteArray)

/** Short-lived evidence for one download batch, retaining no source references, payloads or bitmaps. */
class OfflineMediaReadbacks {
    private var owner: Any? = null
    private val byPath = LinkedHashMap<String, OfflineMediaFingerprint>()

    internal fun record(owner: Any, path: String, fingerprint: OfflineMediaFingerprint) {
        if (this.owner !== owner) {
            this.owner = owner
            byPath.clear()
        }
        byPath.remove(path)
        byPath[path] = fingerprint
        if (byPath.size > OFFLINE_MEDIA_ENTRY_LIMIT) {
            byPath.keys.iterator().apply { next(); remove() }
        }
    }

    internal fun find(owner: Any, path: String): OfflineMediaFingerprint? =
        if (this.owner === owner) byPath[path] else null
}

interface CoverRepository {
    fun cached(request: CoverRequest): CoverUiState.Ready?
    fun observe(request: CoverRequest): Flow<CoverUiState>
    /** Validate and cache one resource; callers must verify every returned readback after all batch writes. */
    suspend fun cacheForOffline(request: CoverRequest, commit: suspend (suspend () -> Unit) -> Unit): OfflineMediaReadback
    /** Read actual admitted disk bytes only; never fetch missing offline resources or trust memory alone. */
    suspend fun readOffline(request: CoverRequest, admission: () -> Unit): CoverUiState.Ready?
    /** Independently admits an offline status check, using only this batch's matching byte evidence. */
    suspend fun verifyOffline(request: CoverRequest, readbacks: OfflineMediaReadbacks?, admission: () -> Unit): Boolean =
        readOffline(request, admission) != null
    fun close() = Unit
}

object CoverRepositoryFactory {
    fun create(
        context: Context,
        origins: Set<HttpsOrigin>,
        maxResponseBytes: Int,
        sourceId: String,
        packageRevision: String,
        credentialRevision: String,
        mediaFetcher: CoverMediaFetcher,
        durableOwner: String? = null,
    ): CoverRepository = DefaultCoverRepository(
        context = context.applicationContext,
        origins = origins,
        maxResponseBytes = maxResponseBytes,
        sourceId = sourceId,
        packageRevision = packageRevision,
        credentialRevision = credentialRevision,
        mediaFetcher = mediaFetcher,
        durableOwner = durableOwner,
    )

    /** Drops all in-memory decoded cover bitmaps belonging to [sourceId] across partitions. */
    fun evictSourceMemory(sourceId: String) {
        org.tsuyomi.core.media.internal.SharedCoverMemoryPool.evictSource(sourceId)
    }

    /** Drops all in-memory decoded cover bitmaps across all sources. */
    fun evictAllMemory() {
        org.tsuyomi.core.media.internal.SharedCoverMemoryPool.evictAll()
    }

    /** Trims the shared in-memory cover pool in response to [android.content.ComponentCallbacks2] levels. */
    fun trimMemory(level: Int) {
        org.tsuyomi.core.media.internal.SharedCoverMemoryPool.trimMemory(level)
    }

    /** Copies only a caller-proven old owner; unknown historical namespaces are never enumerated. */
    fun migrateOwnedBytes(context: Context, sourceId: String, packageRevision: String, credentialRevision: String,
        owner: String, previousOwner: String? = null) {
        fun digest(value: String) = java.security.MessageDigest.getInstance("SHA-256").digest(value.encodeToByteArray())
            .take(12).joinToString("") { "%02x".format(it.toInt() and 255) }
        val from = if (previousOwner == null) "cover-${digest("$sourceId\u0000$packageRevision\u0000$credentialRevision")}" else
            "cover-${digest("$sourceId\u0000owner:$previousOwner")}" 
        val to = "cover-${digest("$sourceId\u0000owner:$owner")}" 
        if (from == to) return
        val roots = org.tsuyomi.core.files.StorageRoots.from(context)
        fun migrateStore(root: org.tsuyomi.core.files.StorageRoot, fromNamespace: String, toNamespace: String, quota: org.tsuyomi.core.files.StorageQuota) {
            if (!java.io.File(roots.directory(root), fromNamespace).isDirectory) return
            val old = org.tsuyomi.core.files.QuotaFileStore(roots, root, fromNamespace, quota)
            val current = org.tsuyomi.core.files.QuotaFileStore(roots, root, toNamespace, quota)
            val marker = "migration/$fromNamespace"
            if (current.read(marker) != null) return
            for (entry in old.entries()) {
                if (entry.relativePath.startsWith("migration/")) continue
                val bytes = old.read(entry.relativePath) ?: continue
                if (current.read(entry.relativePath) == null) current.write(entry.relativePath, bytes)
            }
            current.write(marker, byteArrayOf(1))
        }
        migrateStore(org.tsuyomi.core.files.StorageRoot.CACHE, from, to, COVER_DISK_QUOTA)
        migrateStore(org.tsuyomi.core.files.StorageRoot.NO_BACKUP, offlineMediaNamespace(from), offlineMediaNamespace(to), OFFLINE_MEDIA_DISK_QUOTA)
    }
}
