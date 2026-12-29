/*
 * SPDX-FileCopyrightText: 2026 Tsuyomi Contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package org.tsuyomi.core.media.internal

import android.app.ActivityManager
import android.content.ComponentCallbacks2
import android.content.Context
import android.graphics.Bitmap
import android.graphics.ImageDecoder
import android.util.LruCache
import java.io.File
import java.net.URI
import java.nio.ByteBuffer
import java.security.MessageDigest
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.floor
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import org.tsuyomi.core.files.QuotaFileStore
import org.tsuyomi.core.files.StorageQuota
import org.tsuyomi.core.files.StorageRoot
import org.tsuyomi.core.files.StorageRoots
import org.tsuyomi.core.media.api.COVER_DISK_QUOTA
import org.tsuyomi.core.media.api.CoverMediaFetcher
import org.tsuyomi.core.media.api.MediaKind
import org.tsuyomi.core.media.api.OFFLINE_MEDIA_DISK_QUOTA
import org.tsuyomi.core.media.api.OfflineMediaFingerprint
import org.tsuyomi.core.media.api.OfflineMediaReadback
import org.tsuyomi.core.media.api.OfflineMediaReadbacks
import org.tsuyomi.core.media.api.OfflineMediaTarget
import org.tsuyomi.core.media.api.offlineMediaNamespace
import org.tsuyomi.shared.sourcecontract.HttpsOrigin
import org.tsuyomi.shared.sourcecontract.MediaPurpose

private const val DEFAULT_MAX_RESPONSE_BYTES = 8 * 1024 * 1024
private const val MAX_SOURCE_PIXELS = 50_000_000L
private const val COVER_MEMORY_BYTES = 32 * 1024 * 1024
internal const val MIN_COVER_MEMORY_BYTES = 32 * 1024 * 1024
internal const val MAX_COVER_MEMORY_BYTES = 96 * 1024 * 1024
private const val COVER_MEMORY_HEAP_PERCENT = 18L
private const val READER_MEMORY_BYTES = 24 * 1024 * 1024

internal fun computeCoverMemoryBudgetBytes(memoryClassMiB: Int): Int {
    val scaled = memoryClassMiB.coerceAtLeast(0).toLong() * 1024L * 1024L * COVER_MEMORY_HEAP_PERCENT / 100L
    return scaled.coerceIn(MIN_COVER_MEMORY_BYTES.toLong(), MAX_COVER_MEMORY_BYTES.toLong()).toInt()
}

/** Process-wide bounded cover bitmap LRU partitioned by source and durable owner namespace. */
internal object SharedCoverMemoryPool {
    private val lock = Any()
    @Volatile
    private var instance: LruCache<String, Bitmap>? = null

    fun get(context: Context): LruCache<String, Bitmap> = instance ?: synchronized(lock) {
        instance ?: run {
            val manager = context.applicationContext.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
            val budget = computeCoverMemoryBudgetBytes(manager?.memoryClass ?: 0)
            object : LruCache<String, Bitmap>(budget) {
                override fun sizeOf(key: String, value: Bitmap): Int = value.allocationByteCount
            }.also { instance = it }
        }
    }

    fun evictSource(sourceId: String) {
        val cache = instance ?: return
        val prefix = "$sourceId\u0000"
        for (key in cache.snapshot().keys) {
            if (key.startsWith(prefix)) cache.remove(key)
        }
    }

    fun evictAll() {
        instance?.evictAll()
    }

    @Suppress("DEPRECATION")
    fun trimMemory(level: Int) {
        val cache = instance ?: return
        when {
            level >= ComponentCallbacks2.TRIM_MEMORY_BACKGROUND ||
                level == ComponentCallbacks2.TRIM_MEMORY_RUNNING_CRITICAL -> cache.evictAll()
            level == ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN ||
                level == ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW -> cache.trimToSize(cache.maxSize() / 2)
        }
    }
}
private val SOURCE_IMAGE_MIME_TYPES = setOf("image/jpeg", "image/png", "image/webp")

/** Public resources are independent of manifest origins; private media retains source admission. */
internal class MediaOriginPolicy(origins: Set<HttpsOrigin>) {
    private val allowed = origins.mapTo(linkedSetOf()) { it.canonical }

    init {
        require(allowed.isNotEmpty()) { "Media policy requires at least one origin" }
    }

    fun requireAllowed(url: String, purpose: MediaPurpose = MediaPurpose.SOURCE_AUTHENTICATED): String {
        val uri = runCatching { URI(url) }.getOrNull() ?: throw MediaLoadException(MediaFailure.INVALID_URL)
        if (!uri.scheme.equals("https", ignoreCase = true) || uri.host.isNullOrBlank() || uri.userInfo != null || uri.fragment != null) {
            throw MediaLoadException(MediaFailure.INVALID_URL)
        }
        val origin = HttpsOrigin(
            if (uri.port == -1 || uri.port == 443) "https://${uri.host}" else "https://${uri.host}:${uri.port}",
        ).canonical
        if (purpose == MediaPurpose.SOURCE_AUTHENTICATED && origin !in allowed) throw MediaLoadException(MediaFailure.ORIGIN_NOT_GRANTED)
        return uri.toASCIIString()
    }
}

internal enum class MediaFailure {
    INVALID_URL,
    ORIGIN_NOT_GRANTED,
    HTTP_FAILURE,
    REDIRECT_LIMIT,
    RESPONSE_TOO_LARGE,
    UNSUPPORTED_CONTENT,
    DECODE_FAILED,
}
internal class MediaLoadException(val failure: MediaFailure, cause: Throwable? = null) : Exception(failure.name, cause)


internal data class EncodedMedia(val bytes: ByteArray, val contentType: String)

internal interface MediaTransport {
    suspend fun fetch(url: String, policy: MediaOriginPolicy, maxBytes: Int): EncodedMedia
}


internal class HostCoverLoader(
    context: Context,
    private val policy: MediaOriginPolicy,
    cacheNamespace: String,
    private val maxResponseBytes: Int = DEFAULT_MAX_RESPONSE_BYTES,
    private val mediaFetcher: CoverMediaFetcher? = null,
    private val transport: MediaTransport? = null,
    diskQuota: StorageQuota = COVER_DISK_QUOTA,
    offlineDiskQuota: StorageQuota = OFFLINE_MEDIA_DISK_QUOTA,
    private val onBitmapDecoded: (() -> Unit)? = null,
    private val sharedCoverMemory: LruCache<String, Bitmap>? = null,
    private val memoryKeyPrefix: String = "",
) {
    private data class LoadKey(
        val normalizedUrl: String,
        val normalizedReferrerUrl: String?,
        val targetWidthPx: Int,
        val targetHeightPx: Int,
        val mediaKind: MediaKind,
        val ownerIdentity: Any?,
        val purpose: MediaPurpose,
    )

    private class InFlightLoad(
        val deferred: Deferred<Bitmap>,
        var observers: Int,
    )

    private val storageRoots by lazy { StorageRoots.from(context) }
    private val disk by lazy {
        QuotaFileStore(
            roots = storageRoots,
            root = StorageRoot.CACHE,
            namespace = cacheNamespace,
            quota = diskQuota,
        )
    }
    private val offlineNamespace = offlineMediaNamespace(cacheNamespace)
    private val offlineDiskDelegate = lazy {
        QuotaFileStore(
            roots = storageRoots,
            root = StorageRoot.NO_BACKUP,
            namespace = offlineNamespace,
            quota = offlineDiskQuota,
        )
    }
    private val offlineDisk: QuotaFileStore get() = offlineDiskDelegate.value
    private fun existingOfflineDisk(): QuotaFileStore? = when {
        offlineDiskDelegate.isInitialized() -> offlineDiskDelegate.value
        File(storageRoots.noBackupDirectory, offlineNamespace).isDirectory -> offlineDiskDelegate.value
        else -> null
    }
    private val coverMemory = sharedCoverMemory ?: bitmapCache(COVER_MEMORY_BYTES)
    private val readerMemory = bitmapCache(READER_MEMORY_BYTES)
    private val closed = AtomicBoolean(false)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val inFlightMutex = Mutex()
    private val inFlight = mutableMapOf<LoadKey, InFlightLoad>()
    /**
     * Bounds concurrent exchanges with the source. It deliberately covers the network request only:
     * memory hits, decoding and disk writes run outside it, so a slow decode or a cache lookup can
     * never hold a network slot while a visible cover waits for one.
     *
     * The bound is paced against the reference reader's image fetcher, which runs ten concurrent
     * cover downloads and releases its slot after the disk write. Two slots made a visible grid
     * arrive pair by pair; on a high-latency link the last of twelve covers waited six rounds.
     */
    private val networkConcurrency = Semaphore(8)

    init {
        require(maxResponseBytes in 1..16_777_216) { "Invalid media response limit" }
    }

    fun cached(
        url: String,
        targetWidthPx: Int,
        targetHeightPx: Int,
        mediaKind: MediaKind = MediaKind.COVER,
        purpose: MediaPurpose = MediaPurpose.SOURCE_AUTHENTICATED,
    ): Bitmap? {
        require(targetWidthPx > 0 && targetHeightPx > 0)
        if (closed.get()) return null
        val normalized = policy.requireAllowed(url, purpose)
        return memoryFor(mediaKind).get(memoryKey(normalized, targetWidthPx, targetHeightPx, purpose))
    }

    suspend fun load(url: String, targetWidthPx: Int, targetHeightPx: Int): Bitmap =
        load(
            url = url,
            referrerUrl = null,
            targetWidthPx = targetWidthPx,
            targetHeightPx = targetHeightPx,
            mediaKind = MediaKind.COVER,
        )

    suspend fun load(
        url: String,
        referrerUrl: String?,
        targetWidthPx: Int,
        targetHeightPx: Int,
        mediaKind: MediaKind = MediaKind.COVER,
        sourceFetcher: CoverMediaFetcher? = mediaFetcher,
        purpose: MediaPurpose = MediaPurpose.SOURCE_AUTHENTICATED,
    ): Bitmap {
        admit(sourceFetcher)
        require(targetWidthPx > 0 && targetHeightPx > 0)
        if (closed.get()) throw CancellationException("media-loader-closed")
        val normalized = policy.requireAllowed(url, purpose)
        val normalizedReferrer = if (purpose == MediaPurpose.PUBLIC) referrerUrl else referrerUrl?.let(policy::requireAllowed)
        val memoryKey = memoryKey(normalized, targetWidthPx, targetHeightPx, purpose)
        memoryFor(mediaKind).get(memoryKey)?.let { admit(sourceFetcher); return it }
        val key = LoadKey(normalized, normalizedReferrer, targetWidthPx, targetHeightPx, mediaKind, sourceFetcher?.ownerIdentity, purpose)
        return coalescedLoad(key, sourceFetcher).also { admit(sourceFetcher) }
    }

    /** Explicit downloads validate encoded bytes without retaining a display bitmap. */
    suspend fun cacheForOffline(
        url: String,
        referrerUrl: String?,
        targetWidthPx: Int,
        targetHeightPx: Int,
        sourceFetcher: CoverMediaFetcher? = mediaFetcher,
        purpose: MediaPurpose = MediaPurpose.SOURCE_AUTHENTICATED,
        commit: suspend (suspend () -> Unit) -> Unit,
    ): OfflineMediaReadback {
        admit(sourceFetcher)
        require(targetWidthPx > 0 && targetHeightPx > 0)
        currentCoroutineContext().ensureActive()
        if (closed.get()) throw CancellationException("media-loader-closed")
        val normalized = policy.requireAllowed(url, purpose)
        val referrer = if (purpose == MediaPurpose.PUBLIC) referrerUrl else referrerUrl?.let(policy::requireAllowed)
        val path = diskPath(normalized, purpose)
        val existingOffline = withContext(Dispatchers.IO) { existingOfflineDisk()?.read(path) }
        suspend fun validated(bytes: ByteArray?): ByteArray? {
            if (bytes == null) return null
            return try {
                decodeValidated(bytes, targetWidthPx, targetHeightPx).recycle()
                bytes
            } catch (_: MediaLoadException) {
                null // Corrupt bytes are not an offline hit. Retain them until a replacement is admitted.
            }
        }
        val bytes = validated(existingOffline)
            ?: validated(withContext(Dispatchers.IO) { disk.read(path) })
            ?: validated(legacyPrivateBytes(normalized, purpose))
            ?: run {
                val response = fetchBoundedToSource(normalized, referrer, sourceFetcher)
                if (response.contentType !in SOURCE_IMAGE_MIME_TYPES) throw MediaLoadException(MediaFailure.UNSUPPORTED_CONTENT)
                decodeValidated(response.bytes, targetWidthPx, targetHeightPx, response.contentType).recycle()
                response.bytes
            }
        admit(sourceFetcher)
        val digest = withContext(Dispatchers.IO) {
            val expected = MessageDigest.getInstance("SHA-256").digest(bytes)
            OfflineMediaTarget.install(offlineDisk, path, currentCoroutineContext()[OfflineMediaTarget], existingOffline,
                verified = bytes === existingOffline) {
                offlineDisk.writeSuspending(path, bytes) { move ->
                    admit(sourceFetcher)
                    commit { publish(sourceFetcher, move) }
                }
            }
            expected
        }
        admit(sourceFetcher)
        val fingerprint = OfflineMediaFingerprint(bytes.size, digest)
        return OfflineMediaReadback { readbacks, admission ->
            admit(sourceFetcher)
            admission()
            val matches = withContext(Dispatchers.IO) { existingOfflineDisk()?.let { matchesDiskBytes(it, path, fingerprint) } == true }
            admission()
            admit(sourceFetcher)
            if (matches) readbacks?.record(this, path, fingerprint)
            matches
        }
    }

    /** Null means no verified evidence was reusable; callers should fall back to decode validation. */
    suspend fun verifyOffline(
        url: String, purpose: MediaPurpose, readbacks: OfflineMediaReadbacks?, sourceFetcher: CoverMediaFetcher?,
    ): Boolean? {
        val normalized = policy.requireAllowed(url, purpose)
        val path = diskPath(normalized, purpose)
        val fingerprint = readbacks?.find(this, path) ?: return null
        admit(sourceFetcher)
        val matches = withContext(Dispatchers.IO) { existingOfflineDisk()?.let { matchesDiskBytes(it, path, fingerprint) } == true }
        admit(sourceFetcher)
        return matches
    }

    private enum class DiskByteMatch { MATCH, MISMATCH, MISSING }

    private suspend fun matchesDiskBytes(store: QuotaFileStore, path: String, fingerprint: OfflineMediaFingerprint): Boolean =
        matchDiskBytes(store, path, fingerprint) == DiskByteMatch.MATCH

    private suspend fun matchDiskBytes(store: QuotaFileStore, path: String, fingerprint: OfflineMediaFingerprint): DiskByteMatch {
        val context = currentCoroutineContext()
        return store.readStream(path) { stream ->
            val digest = MessageDigest.getInstance("SHA-256")
            val chunk = ByteArray(minOf(fingerprint.size, 8 * 1024).coerceAtLeast(1))
            var remaining = fingerprint.size
            while (remaining > 0) {
                context.ensureActive()
                val count = stream.read(chunk, 0, minOf(remaining, chunk.size))
                if (count == -1) return@readStream DiskByteMatch.MISMATCH
                digest.update(chunk, 0, count)
                remaining -= count
            }
            if (stream.read() == -1 && MessageDigest.isEqual(digest.digest(), fingerprint.digest)) {
                DiskByteMatch.MATCH
            } else {
                DiskByteMatch.MISMATCH
            }
        } ?: DiskByteMatch.MISSING
    }

    /** Offline reads require disk evidence, including after process restart; no transport fallback. */
    suspend fun readOffline(url: String, targetWidthPx: Int, targetHeightPx: Int, mediaKind: MediaKind,
        sourceFetcher: CoverMediaFetcher? = mediaFetcher, purpose: MediaPurpose = MediaPurpose.SOURCE_AUTHENTICATED): Bitmap? {
        admit(sourceFetcher)
        require(targetWidthPx > 0 && targetHeightPx > 0)
        currentCoroutineContext().ensureActive()
        if (closed.get()) throw CancellationException("media-loader-closed")
        val normalized = policy.requireAllowed(url, purpose)
        val path = diskPath(normalized, purpose)
        val bytes = withContext(Dispatchers.IO) { existingOfflineDisk()?.read(path) ?: disk.read(path) }
            ?: legacyPrivateBytes(normalized, purpose) ?: return null
        val bitmap = decodeValidated(bytes, targetWidthPx, targetHeightPx)
        var retained = false
        try {
            admit(sourceFetcher)
            currentCoroutineContext().ensureActive()
            if (closed.get()) throw CancellationException("media-loader-closed")
            memoryFor(mediaKind).put(memoryKey(normalized, targetWidthPx, targetHeightPx, purpose), bitmap)
            retained = true
            return bitmap
        } finally {
            if (!retained) bitmap.recycle()
        }
    }

    fun close() {
        if (!closed.compareAndSet(false, true)) return
        scope.cancel(CancellationException("media-loader-closed"))
        if (sharedCoverMemory == null) coverMemory.evictAll()
        readerMemory.evictAll()
    }

    private suspend fun coalescedLoad(key: LoadKey, fetcher: CoverMediaFetcher?): Bitmap {
        val entry = inFlightMutex.withLock {
            if (closed.get()) throw CancellationException("media-loader-closed")
            inFlight[key]?.takeUnless { it.deferred.isCompleted }?.also { it.observers += 1 } ?: InFlightLoad(
                deferred = scope.async(start = CoroutineStart.LAZY) { loadUnshared(key, fetcher) },
                observers = 1,
            ).also { inFlight[key] = it }
        }
        entry.deferred.start()
        try {
            return entry.deferred.await()
        } finally {
            val cancelUnused = withContext(NonCancellable) {
                inFlightMutex.withLock {
                    entry.observers -= 1
                    if (entry.observers == 0) {
                        if (inFlight[key] === entry) inFlight.remove(key)
                        entry.deferred.isActive
                    } else {
                        false
                    }
                }
            }
            if (cancelUnused) entry.deferred.cancel(CancellationException("media-load-unobserved"))
        }
    }

    private suspend fun loadUnshared(key: LoadKey, fetcher: CoverMediaFetcher?): Bitmap {
        admit(fetcher)
        val memory = memoryFor(key.mediaKind)
        val memoryKey = memoryKey(key.normalizedUrl, key.targetWidthPx, key.targetHeightPx, key.purpose)
        memory.get(memoryKey)?.let { admit(fetcher); return it }
        val diskPath = diskPath(key.normalizedUrl, key.purpose)
        val offlineStore = existingOfflineDisk()
        val offlineCached = offlineStore?.let { readDisk(it, diskPath) }
        val cacheCached = if (offlineCached == null) readDisk(disk, diskPath) else null
        val cached = offlineCached ?: cacheCached ?: legacyPrivateBytes(key.normalizedUrl, key.purpose)
        if (cached != null) {
            try {
                val bitmap = decodeValidated(cached, key.targetWidthPx, key.targetHeightPx)
                var retained = false
                try {
                    publish(fetcher) {
                        memory.put(memoryKey, bitmap)
                        retained = true
                    }
                    return bitmap
                } finally { if (!retained) bitmap.recycle() }
            } catch (_: MediaLoadException) {
                when {
                    offlineCached != null && offlineStore != null -> withContext(Dispatchers.IO) {
                        OfflineMediaTarget.removeCorrupt(offlineStore, diskPath, offlineCached)
                    }
                    cacheCached != null -> deleteDisk(disk, diskPath)
                    else -> deleteDisk(disk, legacyPrivateDiskPath(key.normalizedUrl))
                }
            }
        }
        val response = fetchBoundedToSource(key.normalizedUrl, key.normalizedReferrerUrl, fetcher)
        if (response.contentType !in SOURCE_IMAGE_MIME_TYPES) {
            throw MediaLoadException(MediaFailure.UNSUPPORTED_CONTENT)
        }
        val bitmap = decodeValidated(response.bytes, key.targetWidthPx, key.targetHeightPx, response.contentType)
        var retained = false
        try {
            admit(fetcher)
            writeDisk(disk, diskPath, response.bytes, fetcher)
            publish(fetcher) {
                memory.put(memoryKey, bitmap)
                retained = true
            }
            return bitmap
        } finally { if (!retained) bitmap.recycle() }
    }

    private suspend fun fetchBoundedToSource(normalized: String, referrerUrl: String?, fetcher: CoverMediaFetcher?): EncodedMedia =
        networkConcurrency.withPermit {
            admit(fetcher)
            fetcher?.fetch(normalized, referrerUrl)
                ?.let { admit(fetcher); EncodedMedia(it.bytes, it.contentType) }
                ?: transport?.fetch(normalized, policy, maxResponseBytes)
                ?: throw MediaLoadException(MediaFailure.HTTP_FAILURE)
        }

    private suspend fun decodeValidated(
        bytes: ByteArray,
        targetWidthPx: Int,
        targetHeightPx: Int,
        expectedMimeType: String? = null,
    ): Bitmap = decodeValidatedBitmap(
        bytes, targetWidthPx, targetHeightPx, maxResponseBytes, expectedMimeType, staticSourceImage = true,
    ).also { onBitmapDecoded?.invoke() }

    private suspend fun readDisk(store: QuotaFileStore, path: String): ByteArray? = withContext(Dispatchers.IO) {
        try {
            store.read(path)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (security: SecurityException) {
            throw security
        } catch (error: Error) {
            throw error
        } catch (_: Exception) {
            null
        }
    }

    private suspend fun writeDisk(store: QuotaFileStore, path: String, bytes: ByteArray, fetcher: CoverMediaFetcher?) = withContext(Dispatchers.IO) {
        try {
            admit(fetcher)
            store.writeSuspending(path, bytes) { move ->
                publish(fetcher, move)
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (security: SecurityException) {
            throw security
        } catch (error: Error) {
            throw error
        } catch (_: Exception) {
            Unit
        }
    }

    private suspend fun deleteDisk(store: QuotaFileStore, path: String) = withContext(Dispatchers.IO) {
        try {
            store.delete(path)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (security: SecurityException) {
            throw security
        } catch (error: Error) {
            throw error
        } catch (_: Exception) {
            Unit
        }
    }

    private suspend fun publish(fetcher: CoverMediaFetcher?, action: () -> Unit) {
        val job = currentCoroutineContext()
        val publish = {
            job.ensureActive()
            if (closed.get()) throw CancellationException("media-loader-closed")
            action()
        }
        if (fetcher == null) publish() else fetcher.admitPublication(publish)
    }

    private suspend fun admit(fetcher: CoverMediaFetcher?) {
        currentCoroutineContext().ensureActive()
        if (closed.get()) throw CancellationException("media-loader-closed")
        fetcher?.admit()
        currentCoroutineContext().ensureActive()
        if (closed.get()) throw CancellationException("media-loader-closed")
    }

    private fun memoryFor(mediaKind: MediaKind): LruCache<String, Bitmap> = when (mediaKind) {
        MediaKind.COVER -> coverMemory
        MediaKind.READER_ILLUSTRATION -> readerMemory
    }

    private fun bitmapCache(maxBytes: Int) = object : LruCache<String, Bitmap>(maxBytes) {
        override fun sizeOf(key: String, value: Bitmap): Int = value.allocationByteCount
    }

    private fun memoryKey(normalizedUrl: String, targetWidthPx: Int, targetHeightPx: Int, purpose: MediaPurpose): String =
        "$memoryKeyPrefix${purpose.name}\u0000$normalizedUrl#$targetWidthPx:$targetHeightPx"

    // The enclosing repository namespace retains the captured package/account partition. Old URL-only
    // records are readable only as private media; they never satisfy a public-purpose lookup.
    private fun diskPath(normalizedUrl: String, purpose: MediaPurpose): String =
        "${sha256("${purpose.name}\u0000$normalizedUrl")}.image"

    private fun legacyPrivateDiskPath(url: String): String = "${sha256(url)}.image"

    private suspend fun legacyPrivateBytes(url: String, purpose: MediaPurpose): ByteArray? =
        if (purpose == MediaPurpose.SOURCE_AUTHENTICATED) readDisk(disk, legacyPrivateDiskPath(url)) else null

    private fun sha256(value: String): String = MessageDigest.getInstance("SHA-256")
        .digest(value.toByteArray(Charsets.UTF_8)).toHexString()
}

/** Shared source/publication decoder. Input bytes and decoded pixels have independent bounds. */
internal suspend fun decodeValidatedBitmap(
    bytes: ByteArray,
    targetWidthPx: Int,
    targetHeightPx: Int,
    maxResponseBytes: Int,
    expectedMimeType: String? = null,
    staticSourceImage: Boolean = false,
): Bitmap = withContext(Dispatchers.Default) {
    if (bytes.isEmpty() || bytes.size > maxResponseBytes) throw MediaLoadException(MediaFailure.RESPONSE_TOO_LARGE)
    try {
        ImageDecoder.decodeBitmap(ImageDecoder.createSource(ByteBuffer.wrap(bytes))) { decoder, info, _ ->
            if (staticSourceImage && (info.mimeType !in SOURCE_IMAGE_MIME_TYPES || info.isAnimated)) {
                throw MediaLoadException(MediaFailure.UNSUPPORTED_CONTENT)
            }
            val width = info.size.width
            val height = info.size.height
            if (width <= 0 || height <= 0 || width.toLong() * height > MAX_SOURCE_PIXELS ||
                (expectedMimeType != null && info.mimeType != expectedMimeType)
            ) throw MediaLoadException(MediaFailure.DECODE_FAILED)
            val scale = minOf(targetWidthPx.toDouble() / width, targetHeightPx.toDouble() / height, 1.0)
            decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
            decoder.setTargetSize(
                floor(width * scale).toInt().coerceIn(1, targetWidthPx),
                floor(height * scale).toInt().coerceIn(1, targetHeightPx),
            )
        }
    } catch (error: MediaLoadException) {
        throw error
    } catch (error: java.io.IOException) {
        throw MediaLoadException(MediaFailure.DECODE_FAILED, error)
    } catch (error: IllegalArgumentException) {
        throw MediaLoadException(MediaFailure.DECODE_FAILED, error)
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (error: IllegalStateException) {
        throw MediaLoadException(MediaFailure.DECODE_FAILED, error)
    }
}
