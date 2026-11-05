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

interface CoverRepository {
    fun cached(request: CoverRequest): CoverUiState.Ready?
    fun observe(request: CoverRequest): Flow<CoverUiState>
    /** Success requires actual validated private disk bytes, guarded at the atomic replacement. */
    suspend fun cacheForOffline(request: CoverRequest, commit: suspend (suspend () -> Unit) -> Unit)
    /** Read actual admitted disk bytes only; never fetch missing offline resources or trust memory alone. */
    suspend fun readOffline(request: CoverRequest, admission: () -> Unit): CoverUiState.Ready?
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
        mediaFetcher: CoverMediaFetcher? = null,
    ): CoverRepository = DefaultCoverRepository(
        context = context.applicationContext,
        origins = origins,
        maxResponseBytes = maxResponseBytes,
        sourceId = sourceId,
        packageRevision = packageRevision,
        credentialRevision = credentialRevision,
        mediaFetcher = mediaFetcher,
    )
}
