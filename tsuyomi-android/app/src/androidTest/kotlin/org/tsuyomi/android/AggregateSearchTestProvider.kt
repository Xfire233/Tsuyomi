/*
 * SPDX-FileCopyrightText: 2026 Tsuyomi Contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package org.tsuyomi.android

import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.coroutines.CancellationException
import org.tsuyomi.core.webview.CapturedVerifiedPage
import org.tsuyomi.shared.sourcecontract.*
import org.tsuyomi.source.extensionmanager.PausedSourceSearch
import org.tsuyomi.source.extensionmanager.PreparedPausedSearchPage
import org.tsuyomi.source.extensionmanager.VerifiedHxpPackage

/** Explicit modern descriptor seam; never upgrades or rewrites the historical replay archive. */
internal class AggregateSearchTestProvider(
    val packages: List<VerifiedHxpPackage>,
    private val descriptors: Map<String, SourceSearchDescriptor?> = packages.associate { pkg -> pkg.manifest.sourceId.value to descriptor(pkg.manifest.sourceId.value) },
    private val pageResult: suspend (SourceSearchRequest) -> SourceSearchPage,
) : SourceSearchSessionProvider {
    val requests = CopyOnWriteArrayList<SourceSearchRequest>()
    val leases = packages.associate { pkg -> pkg.manifest.sourceId.value to UpdateSource(pkg, UpdateSourceLease(
        pkg.manifest.sourceId.value, pkg.manifest.version.original, pkg.packageSha256, 1L, "anonymous",
        "missing", 0L, pkg.effectiveGrantFingerprint ?: "fixture-grant")) }.toMutableMap()
    var closes = 0
    override suspend fun covers(source: UpdateSource): Pair<SourceCoverCache, SourceCoverCacheState>? = null
    override suspend fun installed() = packages
    override suspend fun evidence(sourceId: String) = leases[sourceId]
    override suspend fun publishCache(source: UpdateSource, commit: () -> Unit) {
        if (!cacheAuthorityMatches(source)) throw CancellationException("Search fixture source retired")
        commit()
    }
    override suspend fun open(source: UpdateSource, admission: suspend (SourceSearchRequest) -> Unit): SourceSearchSession = object : SourceSearchSession {
        private var closed = false
        override suspend fun descriptor() = descriptors[source.lease.sourceId]
        override suspend fun page(request: SourceSearchRequest): SourceSearchPage {
            admission(request)
            check(!closed)
            requests += request
            return pageResult(request)
        }
        override fun paused(requestId: String): PausedSourceSearch? = null
        override suspend fun canUseForegroundPage(paused: PausedSourceSearch, snapshot: CapturedVerifiedPage): Boolean = false
        override suspend fun prepareForegroundPage(paused: PausedSourceSearch, snapshot: CapturedVerifiedPage): PreparedPausedSearchPage? = null
        override suspend fun resume(paused: PausedSourceSearch, snapshot: CapturedVerifiedPage): SourceSearchPage =
            error("Test provider has no paused SDK handle")
        override fun close() { if (!closed) { closed = true; closes++ } }
    }
    companion object {
        fun descriptor(sourceId: String, filters: List<SourceSearchFilter> = emptyList(), kinds: List<SourceSearchKind> = SourceSearchKind.entries,
            requiresAuthorId: Boolean = false, directoryAvailable: Boolean = true) = SourceSearchDescriptor(
            sourceId = sourceId, queryKinds = kinds, filters = filters, authorRequiresId = requiresAuthorId, directoryAvailable = directoryAvailable)
    }
}
