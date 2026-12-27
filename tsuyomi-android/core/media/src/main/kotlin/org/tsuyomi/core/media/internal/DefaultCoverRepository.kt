/*
 * SPDX-FileCopyrightText: 2026 Tsuyomi Contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package org.tsuyomi.core.media.internal

import android.content.Context
import java.security.MessageDigest
import java.util.concurrent.CancellationException
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import org.tsuyomi.core.media.api.CoverFailureReason
import org.tsuyomi.core.media.api.CoverMediaFetcher
import org.tsuyomi.core.media.api.CoverRepository
import org.tsuyomi.core.media.api.CoverRequest
import org.tsuyomi.core.media.api.CoverUiState
import org.tsuyomi.core.media.api.OfflineMediaReadback
import org.tsuyomi.core.media.api.OfflineMediaReadbacks
import org.tsuyomi.shared.sourcecontract.HttpsOrigin

internal class DefaultCoverRepository(
    context: Context,
    origins: Set<HttpsOrigin>,
    maxResponseBytes: Int,
    private val sourceId: String,
    private val packageRevision: String,
    private val credentialRevision: String,
    private val mediaFetcher: CoverMediaFetcher?,
    durableOwner: String? = null,
) : CoverRepository {
    val cacheNamespace = "cover-${if (durableOwner == null) partitionHash(sourceId, packageRevision, credentialRevision) else ownerHash(sourceId, durableOwner)}"
    private val loader = HostCoverLoader(
        context = context,
        policy = MediaOriginPolicy(origins),
        cacheNamespace = cacheNamespace,
        maxResponseBytes = maxResponseBytes,
        mediaFetcher = mediaFetcher,
        sharedCoverMemory = SharedCoverMemoryPool.get(context),
        memoryKeyPrefix = "$sourceId\u0000$cacheNamespace\u0000",
    )
    private val closed = AtomicBoolean(false)

    override fun canDisplay(): Boolean = try {
        if (closed.get()) false else {
            mediaFetcher?.checkCurrent()
            true
        }
    } catch (_: CancellationException) {
        false
    }

    override fun cached(request: CoverRequest): CoverUiState.Ready? = try {
        cachedOwned(request, mediaFetcher?.prepare(request))
    } catch (_: CancellationException) {
        null
    }

    private fun cachedOwned(request: CoverRequest, fetcher: CoverMediaFetcher?): CoverUiState.Ready? {
        if (closed.get() || request.sourceId != sourceId || request.packageRevision != packageRevision ||
            request.credentialRevision != credentialRevision
        ) return null
        fetcher?.checkCurrent()
        return try {
            loader.cached(request.transportUrl, request.targetWidthPx, request.targetHeightPx, request.mediaKind, request.purpose)
                ?.let(CoverUiState::Ready)
        } catch (error: MediaLoadException) {
            reportCoverFailure("cache", request.transportUrl, error.failure.name)
            null
        }
    }

    private fun requirePartition(request: CoverRequest) {
        if (closed.get() || request.sourceId != sourceId || request.packageRevision != packageRevision ||
            request.credentialRevision != credentialRevision) throw CancellationException("media-cache-partition-retired")
    }

    override suspend fun cacheForOffline(request: CoverRequest, commit: suspend (suspend () -> Unit) -> Unit): OfflineMediaReadback {
        requirePartition(request)
        val fetcher = mediaFetcher?.prepare(request)
        val readback = loader.cacheForOffline(request.transportUrl, request.referrerUrl, request.targetWidthPx, request.targetHeightPx,
            sourceFetcher = fetcher, purpose = request.purpose) { action ->
            requirePartition(request)
            commit { requirePartition(request); action() }
        }
        requirePartition(request)
        return OfflineMediaReadback { readbacks, admission ->
            readback.verify(readbacks) {
                requirePartition(request)
                admission()
            }
        }
    }

    override suspend fun readOffline(request: CoverRequest, admission: () -> Unit): CoverUiState? =
        withOfflineAdmission(request, admission, rejected = { CoverUiState.Failed(it.toPublicReason(), request.fallback) }) { fetcher ->
            loader.readOffline(request.transportUrl, request.targetWidthPx, request.targetHeightPx, request.mediaKind, fetcher, request.purpose)
                ?.let(CoverUiState::Ready)
        }

    override suspend fun verifyOffline(request: CoverRequest, readbacks: OfflineMediaReadbacks?, admission: () -> Unit): Boolean =
        withOfflineAdmission(request, admission, rejected = { false }) { fetcher ->
            val proof = loader.verifyOffline(request.transportUrl, request.purpose, readbacks, fetcher)
            proof ?: (loader.readOffline(request.transportUrl, request.targetWidthPx, request.targetHeightPx, request.mediaKind, fetcher, request.purpose) != null)
        }

    private suspend inline fun <T> withOfflineAdmission(request: CoverRequest, admission: () -> Unit,
        rejected: (MediaFailure) -> T, read: (CoverMediaFetcher?) -> T): T {
        requirePartition(request)
        val fetcher = mediaFetcher?.prepare(request)
        fetcher?.admit()
        admission()
        // Even a rejected decode must pass the final owner checks before reaching the Reader.
        val result = try {
            read(fetcher)
        } catch (error: MediaLoadException) {
            reportCoverFailure("offline", request.transportUrl, error.failure.name)
            rejected(error.failure)
        }
        requirePartition(request)
        admission()
        fetcher?.admit()
        currentCoroutineContext().ensureActive()
        return result
    }

    private fun reportCoverFailure(stage: String, url: String, reason: String) {
        val described = runCatching {
            val uri = java.net.URI(url)
            buildString {
                append(uri.scheme).append("://").append(uri.host)
                if (uri.port != -1) append(':').append(uri.port)
            }
        }.getOrDefault("unparsable")
        android.util.Log.w("TsuyomiCover", "rejected stage=$stage reason=$reason origin=$described")
    }

    override fun observe(request: CoverRequest): Flow<CoverUiState> = flow {
        if (closed.get() || request.sourceId != sourceId || request.packageRevision != packageRevision ||
            request.credentialRevision != credentialRevision
        ) {
            reportCoverFailure("partition", request.transportUrl, CoverFailureReason.INVALID_REFERENCE.name)
            emit(CoverUiState.Failed(CoverFailureReason.INVALID_REFERENCE, request.fallback))
            return@flow
        }
        var fetcher: CoverMediaFetcher? = null
        val cachedState: CoverUiState? = try {
            fetcher = mediaFetcher?.prepare(request)
            fetcher?.admit()
            cachedOwned(request, fetcher)
        } catch (error: Throwable) {
            mediaFailureState(request, error)
        }
        if (cachedState != null) {
            if (cachedState is CoverUiState.Ready) fetcher?.admit() else mediaFetcher?.admit()
            requirePartition(request)
            emit(cachedState)
            return@flow
        }
        emit(CoverUiState.Loading(request.fallback))
        val state = try {
            CoverUiState.Ready(
                loader.load(
                    request.transportUrl,
                    request.referrerUrl,
                    request.targetWidthPx,
                    request.targetHeightPx,
                    request.mediaKind,
                    fetcher,
                    request.purpose,
                ),
            )
        } catch (error: Throwable) {
            mediaFailureState(request, error)
        }
        if (state is CoverUiState.Ready) fetcher?.admit() else mediaFetcher?.admit()
        requirePartition(request)
        emit(state)
    }

    private fun mediaFailureState(request: CoverRequest, error: Throwable): CoverUiState.Failed {
        val reason = when (error) {
            is MediaLoadException -> error.failure.toPublicReason()
            is IllegalArgumentException -> CoverFailureReason.INVALID_REFERENCE
            is CancellationException -> throw error
            is SecurityException -> throw error
            is Error -> throw error
            else -> CoverFailureReason.NETWORK
        }
        val stage = if (error is IllegalArgumentException) "reference" else "fetch"
        reportCoverFailure(stage, request.transportUrl, if (error is MediaLoadException) error.failure.name else reason.name)
        return CoverUiState.Failed(reason, request.fallback)
    }

    override fun close() {
        if (closed.compareAndSet(false, true)) {
            loader.close()
            (mediaFetcher as? java.io.Closeable)?.close()
        }
    }

    private fun MediaFailure.toPublicReason(): CoverFailureReason = when (this) {
        MediaFailure.INVALID_URL -> CoverFailureReason.INVALID_REFERENCE
        MediaFailure.ORIGIN_NOT_GRANTED -> CoverFailureReason.ORIGIN_NOT_GRANTED
        MediaFailure.HTTP_FAILURE, MediaFailure.REDIRECT_LIMIT -> CoverFailureReason.NETWORK
        MediaFailure.RESPONSE_TOO_LARGE, MediaFailure.UNSUPPORTED_CONTENT -> CoverFailureReason.RESPONSE_REJECTED
        MediaFailure.DECODE_FAILED -> CoverFailureReason.DECODE_FAILED
    }

    companion object {
        fun ownerHash(sourceId: String, owner: String): String = MessageDigest.getInstance("SHA-256")
            .digest("$sourceId\u0000owner:$owner".encodeToByteArray()).toHexString().take(24)
        fun partitionHash(sourceId: String, packageRevision: String, credentialRevision: String): String =
            MessageDigest.getInstance("SHA-256")
                .digest("$sourceId\u0000$packageRevision\u0000$credentialRevision".toByteArray(Charsets.UTF_8))
                .toHexString().take(24)
    }
}
