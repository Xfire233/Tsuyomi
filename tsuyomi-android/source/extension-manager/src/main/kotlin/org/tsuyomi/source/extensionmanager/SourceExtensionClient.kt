/*
 * SPDX-FileCopyrightText: 2026 Tsuyomi Contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package org.tsuyomi.source.extensionmanager

import android.util.Log
import java.io.Closeable
import java.net.URI
import java.net.URLEncoder
import java.nio.charset.Charset
import java.nio.charset.StandardCharsets
import java.util.UUID
import java.util.concurrent.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.tsuyomi.core.network.HostNetworkError
import org.tsuyomi.core.network.HostNetworkException
import org.tsuyomi.core.network.HostNetworkGateway
import org.tsuyomi.core.network.SourceNetworkGrant
import org.tsuyomi.core.network.RemoteOperationRequestPolicy
import org.tsuyomi.core.network.RemoteOperationRedirectPolicy
import org.tsuyomi.core.network.SourceOperationContext
import org.tsuyomi.core.network.ProtectedSourceRequestContext
import org.tsuyomi.core.network.remoteLibraryAddContext
import org.tsuyomi.core.network.remoteLibraryReadContext
import org.tsuyomi.core.network.remoteLibraryTargetsContext
import org.tsuyomi.core.network.remoteLibraryRemoveContext
import org.tsuyomi.core.network.remoteLibraryMoveContext
import org.tsuyomi.core.network.updateCheckContext
import org.tsuyomi.core.network.responseUtf8Size
import org.tsuyomi.shared.model.BookIdentity
import org.tsuyomi.shared.sourcecontract.DecodeMode
import org.tsuyomi.shared.sourcecontract.NetworkCacheMode
import org.tsuyomi.shared.sourcecontract.NetworkMethod
import org.tsuyomi.shared.sourcecontract.ReaderBlock
import org.tsuyomi.shared.sourcecontract.forumOwnerContentId
import org.tsuyomi.shared.sourcecontract.ReaderDocument
import org.tsuyomi.shared.sourcecontract.SourceBookDetail
import org.tsuyomi.shared.sourcecontract.SourceBookSummary
import org.tsuyomi.shared.sourcecontract.RemoteLibraryAddOutcome
import org.tsuyomi.shared.sourcecontract.RemoteLibraryAddResult
import org.tsuyomi.shared.sourcecontract.RemoteLibraryRemoveOutcome
import org.tsuyomi.shared.sourcecontract.RemoteLibraryRemoveResult
import org.tsuyomi.shared.sourcecontract.RemoteLibraryMoveOutcome
import org.tsuyomi.shared.sourcecontract.RemoteLibraryMoveResult
import org.tsuyomi.shared.sourcecontract.RemoteTarget
import org.tsuyomi.shared.sourcecontract.RemoteLibraryTargetsResult
import org.tsuyomi.shared.sourcecontract.RemoteLibraryPage
import org.tsuyomi.shared.sourcecontract.SourceHomeFilter
import org.tsuyomi.shared.sourcecontract.SourceHomeFeature
import org.tsuyomi.shared.sourcecontract.SourceHomeFilterOption
import org.tsuyomi.shared.sourcecontract.SourceHomePage
import org.tsuyomi.shared.sourcecontract.SourceHomeSection
import org.tsuyomi.shared.sourcecontract.SourceChapter
import org.tsuyomi.shared.sourcecontract.SourceDiagnostic
import org.tsuyomi.shared.sourcecontract.SourceDirectory
import org.tsuyomi.shared.sourcecontract.SourceDirectoryUnit
import org.tsuyomi.shared.sourcecontract.SourceErrorCode
import org.tsuyomi.shared.sourcecontract.SourceException
import org.tsuyomi.shared.sourcecontract.SourceNetworkRequest
import org.tsuyomi.shared.sourcecontract.SourceNetworkResponse
import org.tsuyomi.shared.sourcecontract.SourceCookieMode
import org.tsuyomi.shared.sourcecontract.SourceUpdateChapter
import org.tsuyomi.shared.sourcecontract.SourceUpdateOutcome
import org.tsuyomi.shared.sourcecontract.SourceUpdateProbeResult
import org.tsuyomi.shared.sourcecontract.SourceSearchDescriptor
import org.tsuyomi.shared.sourcecontract.SourceSearchRequest
import org.tsuyomi.shared.sourcecontract.SourceSearchPage
import org.tsuyomi.shared.sourcecontract.SourceSearchKind
import org.tsuyomi.source.extensionmanager.SourceSearchJsonCodec.exact
import org.tsuyomi.source.extensionmanager.SourceSearchJsonCodec.boolean
import org.tsuyomi.source.extensionmanager.SourceSearchJsonCodec.string
import org.tsuyomi.source.quickjsruntime.QuickJsArgumentLimitException
import org.tsuyomi.source.quickjsruntime.QuickJsRuntimeError
import org.tsuyomi.source.quickjsruntime.QuickJsRuntimeException
import org.tsuyomi.source.quickjsruntime.QuickJsRuntimeLane
import org.tsuyomi.source.quickjsruntime.QuickJsRuntimeLimits

/** Explicit host freshness intent, inherited through existing session adapters without changing lanes. */
suspend fun <T> withSourceReadRefresh(enabled: Boolean = true, block: suspend () -> T): T =
    if (enabled) withContext(SourceReadRefresh()) { block() } else block()

private class SourceReadRefresh : kotlin.coroutines.AbstractCoroutineContextElement(Key) {
    companion object Key : kotlin.coroutines.CoroutineContext.Key<SourceReadRefresh> {}
}

/**
 * Host-owned orchestration for one verified extension version. JavaScript builds requests and parses
 * bounded text; Android validates transport and converts JSON into strict protocol DTOs.
 */
class SourceExtensionClient private constructor(
    private val packageInfo: VerifiedHxpPackage,
    private val gateway: HostNetworkGateway,
    private val runtime: QuickJsRuntimeLane,
    private val verifiedGet: HostNetworkGateway? = null,
    private val verifiedGetAllowed: () -> Boolean = { true },
    private val onVerifiedGetChallenge: (() -> Unit)? = null,
    private val searchAdmission: suspend (SourceSearchRequest) -> Unit = {},
    private val nativeReadLease: suspend (SourcePolicyNativeReadOperation, String, SourceChapter?) -> SourceReadLease = { _, _, _ -> throw SourceProjectionException(SourceFailureCodeV1.UNSUPPORTED) },
    private val favoriteWriteAdmission: (suspend (SourceFavoriteWriteLease) -> Unit)? = null,
) : Closeable {
    private val manifest = packageInfo.manifest
    val sourcePolicy: SourcePolicyV1? get() = packageInfo.sourcePolicy
    val packageSha256: String get() = packageInfo.packageSha256
    val effectiveGrantFingerprint: String? get() = packageInfo.effectiveGrantFingerprint
    /** Account/browser handoff MUST call this before placing a current browser URL in JS arguments. */
    fun recognizedBookUrlV1(url: String): SourceRecognizedBookUrlV1? =
        if (closed) null else SourceBookUrlRecognition.recognize(sourcePolicy, url)
    private val policyExecution = SourcePolicyReadExecution(packageInfo.sourcePolicy)
    private val favoritePolicyExecution = SourceFavoriteNativePolicy(packageInfo.sourcePolicy)
    private val grant = SourceNetworkGrant(
        sourceId = manifest.sourceId.value,
        extensionVersion = manifest.version.original,
        origins = manifest.capabilities.network.origins,
        maxConcurrentRequests = manifest.capabilities.network.maxConcurrentRequests,
        requestTimeoutMs = manifest.capabilities.network.requestTimeoutMs,
        cookieMode = if (manifest.capabilities.cookies.sourceScoped) {
            SourceCookieMode.SOURCE_SCOPED
        } else {
            SourceCookieMode.NONE
        },
        cookieOrigins = manifest.capabilities.cookies.origins,
        legacyHttpRedirectOrigins = manifest.capabilities.webLogin.origins
            .takeIf { manifest.capabilities.webLogin.enabled }
            .orEmpty(),
        maxResponseBytes = manifest.capabilities.network.maxResponseBytes,
        remoteReadPolicy = manifest.capabilities.remoteLibrary.policies[RemoteOperation.READ]?.toNetworkPolicy(),
        remoteTargetsPolicy = manifest.capabilities.remoteLibrary.policies[RemoteOperation.TARGETS]?.toNetworkPolicy(),
        remoteAddPolicy = manifest.capabilities.remoteLibrary.policies[RemoteOperation.ADD]?.toNetworkPolicy(),
        remoteRemovePolicy = manifest.capabilities.remoteLibrary.policies[RemoteOperation.REMOVE]?.toNetworkPolicy(),
        remoteMovePolicy = manifest.capabilities.remoteLibrary.policies[RemoteOperation.MOVE]?.toNetworkPolicy(),
        updateCheckPolicy = manifest.capabilities.updateCheck?.policy?.toNetworkPolicy(),
        protectedReadRules = policyExecution.grantedRules,
        protectedSurfaces = policyExecution.surfaces,
        protectedReadRootReferrers = policyExecution.rootReferrers,
        protectedNativeRules = favoritePolicyExecution.grantedRules,
        protectedMutationRules = favoritePolicyExecution.mutationRules,
    )

    private val searchLock = Mutex()
    private val searchStateLock = Any()
    @Volatile
    private var closed = false
    @Volatile
    private var verifiedGetStickyUntilRealtimeMs: Long = 0L
    private var paused: PausedSourceSearch? = null
    private var descriptorLoaded = false
    private var descriptor: SourceSearchDescriptor? = null
    private val directoryEvidence = linkedMapOf<String, SourcePolicyDirectoryEvidence>()
    /** Entries exist only for current in-flight reads or the bounded retained proofs. */
    private val directoryAttempts = mutableMapOf<String, Any>()
    private var searchTraversal: SourcePolicySearchTraversal? = null

    private fun retireReadCustody() = synchronized(searchStateLock) {
        directoryEvidence.clear()
        directoryAttempts.clear()
        searchTraversal = null
    }

    private val projections = SourceProjectionExecution(packageInfo, grant.origins, policyExecution, this,
        ::admitReadLease, ::modernCall, ::modernNetwork, ::captureNativeCookieCustody)

    /** Media retains this executor's rule identities and external-directory proof, never a replacement. */
    fun mediaOwner(lease: SourceReadLease): SourceMediaOwner = SourceMediaOwner(
        packageInfo, gateway, grant, policyExecution, lease, { admitReadLease(lease) },
        { bookId -> synchronized(searchStateLock) { directoryEvidence[bookId] } },
    )

    fun browserReadPreviewUrl(operation: String, cursor: String? = null, page: Int = 1): String? = projections.browserReadPreviewUrl(operation, cursor, page)

    suspend fun browserReadPreview(lease: SourceReadLease, operation: String, pageUrl: String, html: String,
        cursor: String?, page: Int): SourceBrowserReadPreview {
        requirePolicyExports()
        return projections.browserReadPreview(lease, operation, pageUrl, html, cursor, page) { function, request ->
            call(function, arrayOf(html, pageUrl, request), "source-projection").jsonObject
        }
    }

    /** Explicit account status always reads; other operations may re-admit a real current observation. */
    suspend fun accountStatusV1(lease: SourceReadLease, allowReadVerification: Boolean = true,
        cookieCustody: org.tsuyomi.core.network.ProtectedSourceCookieCustody? = null): SourceAccountObservation =
        projections.account(lease, allowReadVerification, cookieCustody)
    suspend fun reuseAccountObservationV1(lease: SourceReadLease, observation: SourceAccountObservation,
        cookieCustody: org.tsuyomi.core.network.ProtectedSourceCookieCustody? = null): SourceAccountObservation? =
        projections.reuseAccount(lease, observation, cookieCustody)
    suspend fun beginHistoryV1(observation: SourceAccountObservation): SourceListTraversal = projections.beginList("history.read", observation)
    suspend fun beginHistoryV1(lease: SourceReadLease, observation: SourceAccountObservation? = null,
        cookieCustody: org.tsuyomi.core.network.ProtectedSourceCookieCustody? = null,
        allowReadVerification: Boolean = true): SourceListTraversal =
        projections.beginList("history.read", lease, observation, cookieCustody, allowReadVerification)
    suspend fun beginFavoritesV1(lease: SourceReadLease, observation: SourceAccountObservation? = null,
        cookieCustody: org.tsuyomi.core.network.ProtectedSourceCookieCustody? = null,
        allowReadVerification: Boolean = true, favoriteTargets: Set<String> = emptySet()): SourceListTraversal =
        projections.beginList("favorites.read", lease, observation, cookieCustody, allowReadVerification, favoriteTargets)
    suspend fun listAccountObservationV1(traversal: SourceListTraversal): SourceAccountObservation = projections.listAccountObservation(traversal)
    suspend fun renewListV1(lease: SourceReadLease, oldTraversal: SourceListTraversal,
        verification: SourceReadVerification): SourceListTraversal = projections.renewList(lease, oldTraversal, verification)
    suspend fun beginFavoritesV1(observation: SourceAccountObservation, favoriteTargets: Set<String> = emptySet()): SourceListTraversal =
        projections.beginList("favorites.read", observation, favoriteTargets)
    suspend fun readHistoryPageV1(traversal: SourceListTraversal): SourceHistoryPageV1 = projections.history(traversal)
    /** Credential-bound policy additionally requires exact same-response authenticated account/list
     * identity on every page; a separate status or partial traversal cannot mint settlement proof. */
    suspend fun favoritesPageV1(traversal: SourceListTraversal): SourceFavoritesPageV1 = projections.favorites(traversal)
    /** Recheck immediately before host atomic mirror/import publication under the captured lease. */
    suspend fun admitListPublication(traversal: SourceListTraversal) = projections.listPublication(traversal)
    /** Admit a bound listed target (real record or complete matching recordless proof), or proved exhausted absence. */
    suspend fun admitFavoriteTarget(traversal: SourceListTraversal, bookId: String) {
        require(traversal.operation == "favorites.read")
        projections.listPublication(traversal, bookId)
    }
    /** Native-only authority of this client's actual complete favorites observation. */
    fun favoriteCookieAuthority(traversal: SourceListTraversal): String? = listCookieAuthority(traversal, "favorites.read")

    /** Native-only authority of this client's actual complete history observation. */
    fun historyCookieAuthority(traversal: SourceListTraversal): String? = listCookieAuthority(traversal, "history.read")

    private fun listCookieAuthority(traversal: SourceListTraversal, operation: String): String? {
        if (closed || traversal.observation.client !== this || traversal.operation != operation ||
            traversal.retired || !traversal.complete) throw SourceProjectionException(SourceFailureCodeV1.INCOMPLETE)
        if (sourcePolicy?.favorites?.writeIdentity == null) return null
        val custody = traversal.cookieCustody ?: throw SourceProjectionException(SourceFailureCodeV1.CANCELLED)
        custody.admit()
        return traversal.cookieAuthority ?: throw SourceProjectionException(SourceFailureCodeV1.CANCELLED)
    }
    suspend fun beginHomeV2(lease: SourceReadLease, selectedFilters: Map<String, String> = emptyMap(),
        continuation: SourceHomeContinuation? = null): SourceHomeTraversal = projections.beginHome(lease, selectedFilters, continuation)
    /** One-use retry of the exact physical Home read approved by its originating verification capability. */
    suspend fun renewHomeV2(lease: SourceReadLease, continuation: SourceHomeContinuation?,
        verification: SourceReadVerification): SourceHomeTraversal = projections.renewHome(lease, continuation, verification)
    suspend fun homePageV2(traversal: SourceHomeTraversal): SourceHomePageV2 = projections.home(traversal)
    suspend fun homeContinuationV2(traversal: SourceHomeTraversal): SourceHomeContinuation = projections.homeContinuation(traversal)
    suspend fun beginForumV1(lease: SourceReadLease, remoteBookId: String, threadId: String,
        purpose: SourceForumOperationPurpose = SourceForumOperationPurpose.PAGE): SourceForumOperation = projections.beginForum(lease, remoteBookId, threadId, purpose)
    suspend fun forumPage(operation: SourceForumOperation, target: SourceForumTargetV1, remainingMillis: Long = Long.MAX_VALUE): SourceForumPage =
        projections.forum(operation, target, remainingMillis)
    suspend fun forumBoundaryV1(operation: SourceForumOperation, ownerId: String, remainingMillis: Long,
        admittedPostPage: suspend (String) -> Int?): SourceForumBoundaryV1 =
        projections.forumBoundary(operation, ownerId, remainingMillis, admittedPostPage)
    suspend fun forumResolvePostV1(operation: SourceForumOperation, pid: String, remainingMillis: Long): SourceForumPostResolutionV1 = projections.forumResolvePost(operation, pid, remainingMillis)
    suspend fun admitForumPublication(operation: SourceForumOperation) = projections.forumPublication(operation)
    private fun captureNativeCookieCustody(operation: String): org.tsuyomi.core.network.ProtectedSourceCookieCustody = try {
        if (!gateway.hasNativeSingleHandoffTransport) throw SourceProjectionException(SourceFailureCodeV1.UNSUPPORTED)
        gateway.captureCookieCustody(grant, operation, policyExecution.context(operation, null, 1).request.url,
            allowResponseEvolution = sourcePolicy?.favorites?.writeIdentity?.mode == "credential-bound")
    } catch (_: org.tsuyomi.core.network.HostNativeCookieAuthorityUnavailableException) {
        throw SourceProjectionException(SourceFailureCodeV1.UNSUPPORTED)
    }
    /** Cheap explicit-mode capability check; does not capture cookies or compute native authority. */
    val favoriteCookieCustodyUnavailableReason: SourceFailureCodeV1?
        get() = when {
            sourcePolicy?.favorites?.writeIdentity == null -> null
            closed -> SourceFailureCodeV1.CANCELLED
            !gateway.hasNativeCookieCustodySupport -> SourceFailureCodeV1.UNSUPPORTED
            else -> null
        }

    /** Host-local prerequisite only; no credential capture, request, or extension failure projection. */
    fun requireProtectedCookieMetadata() {
        if (closed) throw SourceProjectionException(SourceFailureCodeV1.CANCELLED)
        if (sourcePolicy?.favorites?.writeIdentity != null) gateway.requireCookieMetadata(grant)
    }

    /** Capture synchronously at the direct user intent, before permission or account/IO suspension. */
    fun captureFavoriteCookieCustody(): org.tsuyomi.core.network.ProtectedSourceCookieCustody? {
        if (closed) throw SourceProjectionException(SourceFailureCodeV1.CANCELLED)
        return if (sourcePolicy?.favorites?.writeIdentity != null) captureNativeCookieCustody("favorites.read") else null
    }
    /** Synchronous original history cookie scope for saved-data read/adoption admission. */
    fun captureHistoryCookieCustody(): org.tsuyomi.core.network.ProtectedSourceCookieCustody? {
        if (closed) throw SourceProjectionException(SourceFailureCodeV1.CANCELLED)
        return if (sourcePolicy?.favorites?.writeIdentity != null) captureNativeCookieCustody("history.read") else null
    }
    /** Host API 1.4: native desired state, never a producer-built mutation or JS-visible user token. */
    suspend fun setFavorite(book: BookIdentity.Remote, present: Boolean,
        directActionToken: SourceFavoriteActionToken): SourceFavoriteWriteResult {
        val executor = SourceFavoriteWriteExecution(packageInfo, favoritePolicyExecution, { lease ->
            currentCoroutineContext().ensureActive()
            if (closed) throw SourceProjectionException(SourceFailureCodeV1.CANCELLED)
            val admission = favoriteWriteAdmission ?: throw SourceProjectionException(SourceFailureCodeV1.UNSUPPORTED)
            if (sourcePolicy?.favorites?.writeIdentity != null && lease.nativeCookieCustody == null)
                throw SourceProjectionException(SourceFailureCodeV1.CANCELLED)
            lease.nativeCookieCustody?.admit()
            requirePolicyExports()
            admission(lease)
            currentCoroutineContext().ensureActive()
            if (closed) throw SourceProjectionException(SourceFailureCodeV1.CANCELLED)
        }, ::modernCall)
        return executor.execute(book, present, directActionToken, gateway, grant)
    }


    private suspend fun admitReadLease(lease: SourceReadLease) {
        val trace = org.tsuyomi.core.network.SourceReadTrace.current()
        trace?.begin(org.tsuyomi.core.network.SourceReadTrace.Stage.AUTHORITY_ADMISSION)
        currentCoroutineContext().ensureActive()
        if (closed || lease.sourceId != manifest.sourceId.value || lease.packageSha256 != packageInfo.packageSha256 ||
            lease.effectiveGrantFingerprint != packageInfo.effectiveGrantFingerprint) {
            trace?.failure(org.tsuyomi.core.network.SourceReadTrace.Reason.CANCELLED)
            retireReadCustody()
            throw SourceProjectionException(SourceFailureCodeV1.CANCELLED)
        }
        synchronized(searchStateLock) {
            directoryEvidence.entries.removeAll {
                val stale = !it.value.lease.sameAuthority(lease)
                if (stale) directoryAttempts.remove(it.key)
                stale
            }
            if (searchTraversal?.lease?.sameAuthority(lease) == false) searchTraversal = null
        }
        try { lease.admission() }
        catch (failure: Throwable) {
            trace?.failure(if (failure is SourceProjectionException)
                org.tsuyomi.core.network.SourceReadTrace.sourceReason(failure.code.wireValue)
                else org.tsuyomi.core.network.SourceReadTrace.reason(failure))
            retireReadCustody(); throw failure
        }
        currentCoroutineContext().ensureActive()
        if (closed) {
            trace?.failure(org.tsuyomi.core.network.SourceReadTrace.Reason.CANCELLED)
            throw SourceProjectionException(SourceFailureCodeV1.CANCELLED)
        }
        trace?.pass(org.tsuyomi.core.network.SourceReadTrace.Stage.AUTHORITY_ADMISSION)
    }

    private suspend fun requirePolicyExports() {
        val policy = sourcePolicy ?: return
        try { runtime.requireFunctions(policy.requiredExports) }
        catch (error: QuickJsRuntimeException) {
            when (error.error) {
                QuickJsRuntimeError.MISSING_FUNCTION -> throw SourceProjectionException(SourceFailureCodeV1.UNSUPPORTED)
                QuickJsRuntimeError.CLOSED -> throw SourceProjectionException(SourceFailureCodeV1.CANCELLED)
                else -> failRuntime(error, "source-policy-exports")
            }
        }
    }

    private suspend fun modernCall(function: String, response: SourceNetworkResponse?, request: JsonObject): JsonObject {
        val trace = org.tsuyomi.core.network.SourceReadTrace.current()
        if (response?.status == 206) {
            trace?.begin(org.tsuyomi.core.network.SourceReadTrace.Stage.RESPONSE_CLASSIFICATION)
            throw SourceProjectionException(SourceFailureCodeV1.INCOMPLETE)
        }
        if (response != null) trace?.begin(org.tsuyomi.core.network.SourceReadTrace.Stage.PARSER)
        val arguments: Array<Any?> = when {
            response == null -> arrayOf(request)
            response.observedRedirect != null -> arrayOf(response.text.orEmpty(), response.finalUrl, request, response.observedRedirect)
            else -> arrayOf(response.text.orEmpty(), response.finalUrl, request)
        }
        val root = call(function, arguments, "source-projection").jsonObject
        if (response != null) trace?.pass(org.tsuyomi.core.network.SourceReadTrace.Stage.PARSER)
        // An observed, unfollowed redirect is evidence for its parser, not an HTTP failure.
        if (response != null) trace?.begin(org.tsuyomi.core.network.SourceReadTrace.Stage.RESPONSE_CLASSIFICATION)
        if (response != null && response.status !in 200..299 && response.observedRedirect == null && root["kind"] != JsonPrimitive("error")) {
            throw SourceProjectionException(requireNotNull(SourceProjectionJsonCodec.httpFailure(response.status)))
        }
        if (response != null) trace?.pass(org.tsuyomi.core.network.SourceReadTrace.Stage.RESPONSE_CLASSIFICATION)
        return root
    }

    private suspend fun nativeResponseSlot(lease: SourceReadLease) =
        currentCoroutineContext()[SourceNativeReadOperation]?.responseSlot(this, lease, gateway)

    private suspend fun admitNativeResponse(lease: SourceReadLease?, response: SourceNetworkResponse) {
        if (lease != null) currentCoroutineContext()[SourceNativeReadOperation]?.admitResponse(this, lease, response)
    }

    private suspend fun modernNetwork(lease: SourceReadLease, request: SourceNetworkRequest, context: ProtectedSourceRequestContext?,
        cookieCustody: org.tsuyomi.core.network.ProtectedSourceCookieCustody?): SourceNetworkResponse {
        val trace = org.tsuyomi.core.network.SourceReadTrace.current()
        trace?.begin(org.tsuyomi.core.network.SourceReadTrace.Stage.AUTHORITY_ADMISSION)
        admitReadLease(lease)
        cookieCustody?.admit()
        requirePolicyExports()
        trace?.pass(org.tsuyomi.core.network.SourceReadTrace.Stage.AUTHORITY_ADMISSION)
        val responseSlot = if (context != null && cookieCustody == null) nativeResponseSlot(lease) else null
        val response = try {
            transientRead(request, admission = { requirePolicyExports(); admitReadLease(lease); cookieCustody?.admit() }) {
                gateway.request(readGrant(context), request, protectedContext = context, cookieCustody = cookieCustody,
                    responseSlot = responseSlot, admission = {
                    requirePolicyExports(); admitReadLease(lease); cookieCustody?.admit()
                })
            }
        } catch (_: org.tsuyomi.core.network.HostNativeTransportUnavailableException) {
            throw SourceProjectionException(SourceFailureCodeV1.UNSUPPORTED)
        }
        trace?.begin(org.tsuyomi.core.network.SourceReadTrace.Stage.AUTHORITY_ADMISSION)
        admitReadLease(lease)
        cookieCustody?.admit()
        val publicResponse = SourceProjectionJsonCodec.rawResponse(response)
        trace?.begin(org.tsuyomi.core.network.SourceReadTrace.Stage.AUTHORITY_ADMISSION)
        admitReadLease(lease)
        cookieCustody?.admit()
        return publicResponse
    }
    private fun readGrant(context: ProtectedSourceRequestContext?): SourceNetworkGrant =
        if (context == null || grant.protectedReadRules.any { it === context.rule }) grant
        else grant.copy(protectedReadRules = grant.protectedReadRules + context.rule)


    /** Null means precisely the native MISSING_FUNCTION result, never a failed descriptor. */
    suspend fun searchDescriptor(): SourceSearchDescriptor? = searchLock.withLock { loadSearchDescriptor() }

    private suspend fun loadSearchDescriptor(): SourceSearchDescriptor? {
        requireSearchOpen()
        if (descriptorLoaded) return descriptor
        val modern = callOptional("getSearchDescriptorV2", emptyArray(), "search-descriptor", allowMissing = true)
        val version = if (modern == null) 1 else 2
        val root = modern ?: callOptional("getSearchDescriptorV1", emptyArray(), "search-descriptor", allowMissing = true)
        descriptor = root?.let { malformedResponse("search-descriptor", "invalid-search-descriptor") {
            if (version == 2) requireProtocolExports(
                setOf("buildSearchRequestV2", "parseSearchStepV2", "parseDetailV2"),
                "search-descriptor", "invalid-search-descriptor",
            )
            SourceSearchJsonCodec.descriptor(it.jsonObject, manifest.sourceId.value, version)
        } }
        requireSearchOpen()
        descriptorLoaded = true
        return descriptor
    }

    suspend fun searchPage(request: SourceSearchRequest): SourceSearchPage = searchLock.withLock {
        synchronized(searchStateLock) { paused = null }
        val admitted = request.copy(filters = request.filters.toMap())
        val declared = loadSearchDescriptor()
            ?: fail(SourceErrorCode.SEARCH_UPGRADE_REQUIRED, "search-v1", "search-upgrade-required")
        try {
            declared.validate(admitted)
            if (admitted.kind == SourceSearchKind.BOOK_URL) {
                SourceSearchJsonCodec.admitUrl(admitted.value, grant.origins)
            }
        } catch (_: IllegalArgumentException) {
            fail(SourceErrorCode.INVALID_SEARCH_INPUT, "search-v1-input", "invalid-input")
        } catch (_: java.net.URISyntaxException) {
            fail(SourceErrorCode.INVALID_SEARCH_INPUT, "search-v1-input", "invalid-input")
        }
        val lookupBookId = if (sourcePolicy != null) {
            when (admitted.kind) {
                SourceSearchKind.BOOK_ID -> if (policyExecution.hasNative(SourcePolicyNativeReadOperation.DETAIL)) admitted.value.also {
                    if (!it.matches(Regex("[1-9][0-9]{0,19}")))
                        fail(SourceErrorCode.INVALID_SEARCH_INPUT, "search-v1-input", "invalid-book-id")
                } else null
                SourceSearchKind.BOOK_URL -> recognizedBookUrlV1(admitted.value)?.remoteBookId
                    ?: fail(SourceErrorCode.INVALID_SEARCH_INPUT, "search-v1-input", "unrecognized-book-url")
                else -> null
            }
        } else null
        val detailLease = lookupBookId?.let { captureNativeRead(SourcePolicyNativeReadOperation.DETAIL, it) }
        var previousTraversal: SourcePolicySearchTraversal? = null
        val traversal = malformedResponse("search-v1-input", "invalid-search-lineage") {
            val nativeOperation = policyExecution.nativeSearchOperation(admitted)
            if (nativeOperation == null) {
                synchronized(searchStateLock) { searchTraversal = null }
                null
            } else {
                val lease = requireNotNull(captureNativeRead(nativeOperation, ""))
                val retained = synchronized(searchStateLock) { searchTraversal }
                if (admitted.cursor != null && retained != null) {
                    previousTraversal = retained
                    retained.forkContinuation().also { policyExecution.continueSearch(it, admitted, lease) }
                } else policyExecution.beginSearch(admitted, declared, lease, ::admitReadLease)
            }
        }
        try {
            searchAdmission(admitted)
            requireSearchOpen()
            var automaticRecovery = false
            val built = malformedResponse("search-v1-build", "invalid-search-request") {
                val version = declared.schemaVersion
                val root = call("buildSearchRequestV$version", arrayOf(SourceSearchJsonCodec.request(admitted, version)), "search-v$version-build").jsonObject
                searchFailure(root)
                if (version == 2) {
                    automaticRecovery = declared.automaticReadRecovery && root.boolean("automaticReadRecovery")
                    SourceSearchJsonCodec.admitRead(root, grant.origins)
                }
                else if (traversal != null || detailLease != null) admitNativeGet(root) else SourceSearchJsonCodec.admitGet(root, grant.origins)
            }
            executeSearchStep(admitted, built, 0, gateway, traversal, detailLease, lookupBookId,
                retryBudget = if (declared.schemaVersion == 2) sourceReadRetryBudgetFor(grant.requestTimeoutMs) else null, automaticRecovery = automaticRecovery)
        } catch (error: HostNetworkException) {
            if (traversal != null || detailLease != null) retireReadCustody()
            fail(mapNetworkError(error.error), "search-v1-network", error.error.name.lowercase(), error.diagnosticId)
        } catch (failure: SourceException) {
            if (traversal != null || detailLease != null) retireReadCustody()
            val previous = previousTraversal
            val retryable = failure.code == SourceErrorCode.RATE_LIMITED ||
                failure.diagnostic.stage == "search-v1-network" && when (failure.diagnostic.safeCode) {
                    "timeout", "offline", "transport" -> true
                    else -> false
                }
            if (previous != null && retryable && traversal?.published == false) {
                // No normalized page was observed, so the shared admitted cursor history is unchanged.
                // Fresh admission only, never I/O: explicit retry builds a new native context/handoff.
                admitReadLease(previous.lease)
                searchAdmission(admitted)
                requireSearchOpen()
                synchronized(searchStateLock) {
                    if (!closed && searchTraversal == null) searchTraversal = previous
                }
            }
            throw failure
        } catch (failure: Throwable) {
            if (traversal != null || detailLease != null) retireReadCustody()
            throw failure
        }
    }

    fun pausedSearch(requestId: String): PausedSourceSearch? = synchronized(searchStateLock) {
        paused?.takeIf { !closed && it.request.requestId == requestId }
    }

    /** Pure foreground evidence: no transport, publication, retry-budget use or handle consumption. */
    suspend fun canUsePausedSearchPage(paused: PausedSourceSearch, requestUrl: String, pageUrl: String, text: String): Boolean =
        inspectPausedSearchPage(paused, requestUrl, pageUrl, text) != null

    /** Retain only validated DTOs. The route claims this handle within its final publication gate. */
    suspend fun preparePausedSearchPage(paused: PausedSourceSearch, requestUrl: String, pageUrl: String, text: String): PreparedPausedSearchPage? {
        val page = inspectPausedSearchPage(paused, requestUrl, pageUrl, text) ?: return null
        return PreparedPausedSearchPage(page) {
            synchronized(searchStateLock) {
                if (closed || this.paused !== paused) return@synchronized false
                this.paused = null
                true
            }
        }
    }

    private suspend fun inspectPausedSearchPage(paused: PausedSourceSearch, requestUrl: String, pageUrl: String, text: String): SourceSearchPage? =
        try {
            searchLock.withLock { validatePausedSearchPage(paused, requestUrl, pageUrl, text) }
        } catch (cancelled: CancellationException) {
            currentCoroutineContext().ensureActive()
            null
        } catch (_: SourceException) {
            null
        }

    private fun requireCurrentPausedSearch(handle: PausedSourceSearch) {
        if (!handle.foregroundPageEligible || pausedSearch(handle.request.requestId) !== handle) {
            fail(SourceErrorCode.SEARCH_RECOVERY_EXPIRED, "search-v1-resume", "search-recovery-expired")
        }
    }

    private suspend fun validatePausedSearchPage(paused: PausedSourceSearch, requestUrl: String, pageUrl: String, text: String): SourceSearchPage {
        requireCurrentPausedSearch(paused)
        val request = paused.request
        val declared = requireNotNull(descriptor)
        searchAdmission(request)
        requireCurrentPausedSearch(paused)
        val page = malformedResponse("search-v1-resume", "invalid-foreground-search-result") {
            require(requestUrl == paused.networkRequest.url && pageUrl == requestUrl)
            withContext(Dispatchers.Default) {
                require(text.isNotBlank() && text.responseUtf8Size() in 0L..grant.maxResponseBytes.toLong())
                SourceSearchJsonCodec.admitUrl(pageUrl, grant.origins)
            }
            // A probe must not give extension code a chance to change the live continuation's JS state.
            val scratch = createRuntime(manifest)
            try {
                scratch.evaluateModule(packageInfo.readVerifiedEntryModule(), manifest.entry)
                require(searchClassification(text, pageUrl, scratch) == "ok")
                val root = parseSearchStep(text, pageUrl, request, paused.step, declared.schemaVersion, scratch)
                withContext(Dispatchers.Default) { SourceSearchJsonCodec.terminalPage(root, request, grant.origins, declared) }
            } finally {
                scratch.closeAndAwait()
            }
        }
        searchAdmission(request)
        currentCoroutineContext().ensureActive()
        requireCurrentPausedSearch(paused)
        return page
    }

    /** Consumes the exact handle once. Only the paused step uses the snapshot bridge. */
    suspend fun resumeSearchPage(paused: PausedSourceSearch, snapshotGateway: HostNetworkGateway): SourceSearchPage = searchLock.withLock {
        if (!paused.automaticResumeAllowed) fail(SourceErrorCode.SEARCH_RECOVERY_EXPIRED, "search-v1-resume", "post-requires-explicit-retry")
        val admitted = synchronized(searchStateLock) {
            if (closed || this.paused !== paused) {
                fail(SourceErrorCode.SEARCH_RECOVERY_EXPIRED, "search-v1-resume", "search-recovery-expired")
            }
            this.paused = null
            paused
        }
        searchAdmission(admitted.request)
        requireSearchOpen()
        executeSearchStep(admitted.request, admitted.networkRequest, admitted.step, snapshotGateway,
            retryBudget = admitted.retryBudget, automaticRecovery = admitted.automaticReadRecovery)
    }

    private suspend fun executeSearchStep(
        request: SourceSearchRequest,
        networkRequest: SourceNetworkRequest,
        step: Int,
        transport: HostNetworkGateway,
        traversal: SourcePolicySearchTraversal? = null,
        detailLease: SourceReadLease? = null,
        lookupBookId: String? = null,
        retryBudget: SourceReadRetryBudget? = null,
        automaticRecovery: Boolean = false,
    ): SourceSearchPage = withSourceReadRetryBudget(retryBudget, enabled = descriptor?.schemaVersion == 2) {
        requireSearchOpen()
        try {
            requirePolicyExports()
            val protectedContext = malformedResponse("search-v1-build", "invalid-protected-search-request") {
                when {
                    traversal != null -> policyExecution.searchContext(traversal, networkRequest, traversal.lease)
                    detailLease != null -> {
                        admitReadLease(detailLease)
                        requireNotNull(policyExecution.builtContext(SourcePolicyNativeReadOperation.DETAIL, networkRequest,
                            mapOf(SourcePolicyBindingName.BOOK_ID to requireNotNull(lookupBookId))))
                    }
                    else -> null
                }
            }
            val admitSearchStep: suspend () -> Unit = {
                requireSearchOpen(); requirePolicyExports(); searchAdmission(request)
                traversal?.let { policyExecution.admitSearch(it, it.lease) }; detailLease?.let { admitReadLease(it) }
            }
            val verifiedGetEligible = transport === gateway && protectedContext == null &&
                traversal == null && detailLease == null && networkRequest.method == NetworkMethod.GET
            val rawResponse = try {
                transientRead(networkRequest, enabled = automaticRecovery, admission = admitSearchStep) {
                    transport.request(readGrant(protectedContext), protectedContext?.request ?: networkRequest, protectedContext = protectedContext, admission = admitSearchStep)
                }
            } catch (error: HostNetworkException) {
                fail(mapNetworkError(error.error), "search-v1-network", error.error.name.lowercase(), error.diagnosticId)
            }
            admitSearchStep()
            var response = if (protectedContext == null) rawResponse else SourceProjectionJsonCodec.rawResponse(rawResponse)
            admitSearchStep()
            suspend fun validateClassification(candidate: SourceNetworkResponse) {
                val classification = classifyReadResponse(candidate) { text ->
                    if (candidate.status == 429) "rate-limited" else searchClassification(text, candidate.finalUrl)
                }
                when (classification) {
                    "ok" -> Unit
                    "session-required", "login-required" -> fail(SourceErrorCode.SESSION_REQUIRED, "search-v1-classify", "session-required")
                    "session-expired" -> {
                        fail(if (request.cursor == null) SourceErrorCode.SESSION_REQUIRED else SourceErrorCode.SEARCH_CURSOR_EXPIRED,
                            "search-v1-classify", "session-expired")
                    }
                    "verification-required" -> {
                        if (detailLease != null && protectedContext != null) withReadVerification(protectedContext, detailLease,
                            { admitReadLease(detailLease) }, remoteBookId = lookupBookId) { throw SourceProjectionException(SourceFailureCodeV1.VERIFICATION_REQUIRED) }
                        fail(SourceErrorCode.VERIFICATION_REQUIRED, "search-v1-classify", "verification-required")
                    }
                    "expired-cursor", "cursor-expired" -> fail(SourceErrorCode.SEARCH_CURSOR_EXPIRED, "search-v1-classify", "cursor-expired")
                    "rate-limited" -> fail(SourceErrorCode.RATE_LIMITED, "search-v1-classify", "rate-limited")
                    "invalid-input" -> fail(SourceErrorCode.INVALID_SEARCH_INPUT, "search-v1-classify", "invalid-input")
                    "access-denied" -> fail(SourceErrorCode.ACCESS_DENIED, "search-v1-classify", classification)
                    "empty-content" -> fail(SourceErrorCode.EMPTY_SOURCE_RESPONSE, "search-v1-classify", classification)
                    "method-rejected", "server-unavailable", "maintenance" -> throw SourceProjectionException(
                        SourceFailureCodeV1.entries.single { it.wireValue == classification })
                    "malformed", "parse-error" -> fail(SourceErrorCode.MALFORMED_SOURCE_RESPONSE, "search-v1-classify", "wrong-page")
                    else -> fail(SourceErrorCode.MALFORMED_SOURCE_RESPONSE, "search-v1-classify", "invalid-page-classification")
                }
            }
            try {
                validateClassification(response)
            } catch (error: SourceException) {
                if (!verifiedGetEligible || verifiedGet == null || !verifiedGetAllowed() ||
                    (error.code != SourceErrorCode.SESSION_REQUIRED && error.code != SourceErrorCode.VERIFICATION_REQUIRED)
                ) {
                    throw error
                }
                val retried = try {
                    verifiedGet.request(grant, networkRequest.copy(cache = NetworkCacheMode.NETWORK_ONLY), admission = admitSearchStep)
                } catch (fallbackError: HostNetworkException) {
                    admitSearchStep()
                    Log.w("TsuyomiWebView", "search-fallback-failed code=${fallbackError.error}")
                    throw error
                }
                admitSearchStep()
                try {
                    validateClassification(retried)
                } catch (verifiedError: SourceException) {
                    if (verifiedError.code == SourceErrorCode.SESSION_REQUIRED ||
                        verifiedError.code == SourceErrorCode.VERIFICATION_REQUIRED
                    ) {
                        onVerifiedGetChallenge?.invoke()
                    }
                    throw verifiedError
                }
                admitSearchStep()
                response = retried
            }
            val declared = requireNotNull(descriptor)
            val version = declared.schemaVersion
            val root = parseSearchStep(response.text.orEmpty(), response.finalUrl, request, step, version)
            if (detailLease == null) searchFailure(root)
            else withReadVerification(protectedContext, detailLease, { admitReadLease(detailLease) }, remoteBookId = lookupBookId) {
                try { searchFailure(root) }
                catch (failure: SourceException) {
                    if (failure.code != SourceErrorCode.VERIFICATION_REQUIRED) throw failure
                    throw SourceProjectionException(SourceFailureCodeV1.VERIFICATION_REQUIRED)
                }
            }
            return@withSourceReadRetryBudget malformedResponse("search-v1-parse", "invalid-search-step") {
                when (root.string("kind")) {
                    "page" -> {
                        withContext(Dispatchers.Default) {
                            SourceSearchJsonCodec.terminalPage(root, request, grant.origins, declared)
                        }.also {
                            if (lookupBookId != null) {
                                require(it.nextCursor == null && it.items.size <= 1)
                                it.items.forEach { item ->
                                    require(item.identity == BookIdentity.Remote(manifest.sourceId.value, lookupBookId))
                                    val recognized = requireNotNull(recognizedBookUrlV1(item.canonicalUrl))
                                    require(recognized.sourceId == manifest.sourceId.value && recognized.remoteBookId == lookupBookId)
                                }
                            }
                            if (traversal != null) {
                                policyExecution.observeSearchPage(traversal, it, response, traversal.lease)
                                if (it.nextCursor != null && traversal.cursors.size >= 256)
                                    throw SourceProjectionException(SourceFailureCodeV1.CAPPED)
                                policyExecution.admitSearch(traversal, traversal.lease)
                                synchronized(searchStateLock) {
                                    if (!closed) searchTraversal = traversal.takeIf { it.nextCursor != null && it.cursors.size < 256 }
                                }
                            }
                            detailLease?.let { lease -> admitReadLease(lease) }
                            searchAdmission(request)
                            requireSearchOpen()
                        }
                    }
                    "request" -> {
                        root.exact("kind", "request")
                        require(step == 0) { "Search exceeded two steps" }
                        require(traversal == null && detailLease == null) { "Protected reads cannot switch request authority" }
                        val next = if (version == 2) SourceSearchJsonCodec.admitRead(root.requiredObject("request"), grant.origins)
                            else SourceSearchJsonCodec.admitGet(root.requiredObject("request"), grant.origins)
                        executeSearchStep(request, next, 1, gateway, retryBudget = kotlinx.coroutines.currentCoroutineContext()[SourceReadRetryBudget],
                            automaticRecovery = version == 2 && descriptor?.automaticReadRecovery == true && root.requiredObject("request").boolean("automaticReadRecovery"))
                    }
                    else -> error("Unknown search step")
                }
            }
        } catch (failure: SourceException) {
            if (traversal == null && detailLease == null &&
                (failure.code == SourceErrorCode.SESSION_REQUIRED || failure.code == SourceErrorCode.VERIFICATION_REQUIRED)) {
                val activeBudget = kotlinx.coroutines.currentCoroutineContext()[SourceReadRetryBudget]
                synchronized(searchStateLock) {
                    // An inner second-step failure owns recovery; never replace it with step zero.
                    if (!closed && paused == null) paused = PausedSourceSearch(request, networkRequest, step, UUID.randomUUID().toString(),
                        failure.code == SourceErrorCode.VERIFICATION_REQUIRED, activeBudget, automaticRecovery)
                }
            }
            throw failure
        }
    }

    private suspend fun searchClassification(text: String, finalUrl: String, lane: QuickJsRuntimeLane = runtime): String =
        malformedResponse("search-v1-classify", "invalid-page-classification") {
            val value = call("classifyPage", arrayOf<Any?>(text, finalUrl, "search-v1", null, null), "search-v1-classify", lane).jsonPrimitive
            require(value.isString)
            value.content
        }

    private suspend fun parseSearchStep(text: String, finalUrl: String, request: SourceSearchRequest, step: Int, version: Int,
        lane: QuickJsRuntimeLane = runtime): JsonObject =
        call("parseSearchStepV$version", arrayOf<Any?>(text, finalUrl, SourceSearchJsonCodec.request(request, version), step),
            "search-v$version-parse", lane).jsonObject

    private fun requireSearchOpen() {
        synchronized(searchStateLock) {
            if (closed) fail(SourceErrorCode.SEARCH_RECOVERY_EXPIRED, "search-v1", "client-closed")
        }
    }

    private fun searchFailure(root: JsonObject) {
        if ((root["kind"] as? JsonPrimitive)?.content != "error") return
        try {
            root.exact("kind", "code")
            val code = when (root.string("code")) {
                "invalid-input" -> SourceErrorCode.INVALID_SEARCH_INPUT
                "cursor-expired" -> SourceErrorCode.SEARCH_CURSOR_EXPIRED
                "rate-limited" -> SourceErrorCode.RATE_LIMITED
                else -> error("Unknown search failure")
            }
            fail(code, "search-v1", root.string("code"))
        } catch (_: IllegalArgumentException) {
            fail(SourceErrorCode.MALFORMED_SOURCE_RESPONSE, "search-v1", "invalid-search-failure")
        } catch (_: IllegalStateException) {
            fail(SourceErrorCode.MALFORMED_SOURCE_RESPONSE, "search-v1", "invalid-search-failure")
        }
    }
    val supportsUpdateChecks: Boolean
        get() = manifest.capabilities.updateCheck?.version == 2

    suspend fun searchRequestUrl(query: String, page: Int = 1): String =
        requestUrl("buildSearchRequest", arrayOf<Any?>(query, page), "search-network")

    suspend fun authorSearchRequestUrl(author: String, page: Int = 1): String =
        requestUrl("buildAuthorSearchRequest", arrayOf<Any?>(author, page), "author-search-network")

    suspend fun detailRequestUrl(remoteBookId: String): String =
        requestUrl("buildDetailRequest", arrayOf<Any?>(remoteBookId), "detail-network")

    suspend fun directoryRequestUrl(remoteBookId: String): String =
        requestUrl("buildDirectoryRequest", arrayOf<Any?>(remoteBookId), "directory-network")
    suspend fun chapterRequestUrl(chapter: SourceChapter, remoteBookId: String): String {
        chapterParser()
        return requestUrl(
            "buildChapterRequest",
            arrayOf<Any?>(chapter.url, remoteBookId, chapter.chapterId),
            "chapter-network",
        )
    }


    suspend fun search(query: String, page: Int = 1, offlineOnly: Boolean = false, admission: (suspend () -> Unit)? = null): List<SourceBookSummary> {
        val response = invokeClassified(
            "buildSearchRequest",
            arrayOf<Any?>(query, page),
            "search-network",
            "search-classify",
            "search",
            offlineOnly,
            admission = admission,
        )
        return malformedResponse("search-parse", "invalid-search-results") {
            val root = call(
                "parseSearch",
                arrayOf<Any?>(response.text.orEmpty(), response.finalUrl),
                "search-parse",
            ).jsonObject
            withContext(Dispatchers.Default) { root.requiredArray("items").map { parseSummary(it.jsonObject) } }
        }.also { if (!offlineOnly) admission?.invoke() }
    }

    suspend fun authorSearch(author: String, page: Int = 1, offlineOnly: Boolean = false, admission: (suspend () -> Unit)? = null): List<SourceBookSummary> {
        val response = invokeClassified(
            "buildAuthorSearchRequest",
            arrayOf<Any?>(author, page),
            "author-search-network",
            "author-search-classify",
            "search",
            offlineOnly,
            admission = admission,
        )
        return malformedResponse("author-search-parse", "invalid-search-results") {
            val root = call(
                "parseSearch",
                arrayOf<Any?>(response.text.orEmpty(), response.finalUrl),
                "author-search-parse",
            ).jsonObject
            withContext(Dispatchers.Default) { root.requiredArray("items").map { parseSummary(it.jsonObject) } }
        }.also { if (!offlineOnly) admission?.invoke() }
    }
    suspend fun homeRequestUrl(
        selectedFilters: Map<String, String> = emptyMap(),
        cursor: String? = null,
    ): String = requestUrl(
        "buildHomeRequest",
        arrayOf<Any?>(cursor, selectedFilters),
        "home-network",
    )

    suspend fun home(
        selectedFilters: Map<String, String> = emptyMap(),
        cursor: String? = null,
        offlineOnly: Boolean = false,
        admission: (suspend () -> Unit)? = null,
    ): SourceHomePage {
        if (!manifest.capabilities.home.enabled) {
            fail(SourceErrorCode.MALFORMED_SOURCE_RESPONSE, "home", "home-not-granted")
        }
        if (selectedFilters.size > 16 || selectedFilters.any { (key, value) ->
                !key.matches(Regex("^[A-Za-z0-9._-]{1,64}$")) ||
                    !value.matches(Regex("^[A-Za-z0-9._-]{1,64}$"))
            }
        ) {
            fail(SourceErrorCode.MALFORMED_SOURCE_RESPONSE, "home", "invalid-home-filters")
        }
        val arguments = arrayOf<Any?>(cursor, selectedFilters)
        val response = invokeClassified(
            "buildHomeRequest",
            arguments,
            "home-network",
            "home-classify",
            "home",
            offlineOnly,
            admission = admission,
        )
        return malformedResponse("home-parse", "invalid-home-page") {
            val mediaVersion = searchDescriptor()?.schemaVersion ?: 1
            val root = call(if (mediaVersion == 2) "parseHomeMediaV2" else "parseHome",
                arrayOf<Any?>(response.text.orEmpty(), cursor, selectedFilters), "home-parse").jsonObject
            withContext(Dispatchers.Default) { parseHomePage(root, mediaVersion, grant.origins) }
        }.also { if (!offlineOnly) admission?.invoke() }
    }


    private suspend fun captureNativeRead(operation: SourcePolicyNativeReadOperation, bookId: String, chapter: SourceChapter? = null): SourceReadLease? {
        if (!policyExecution.hasNative(operation)) return null
        return try { nativeReadLease(operation, bookId, chapter).also { admitReadLease(it) } }
        catch (failure: Throwable) { retireReadCustody(); throw failure }
    }
    private fun admitNativeGet(root: JsonObject): SourceNetworkRequest {
        require(root.string("cache") == "network-only" && (root["semanticCacheKey"] == null || root["semanticCacheKey"] == JsonNull))
        return SourceSearchJsonCodec.admitGet(root, grant.origins)
    }


    suspend fun detail(remoteBookId: String, offlineOnly: Boolean = false, admission: (suspend () -> Unit)? = null): SourceBookDetail {
        val mediaVersion = searchDescriptor()?.schemaVersion ?: 1
        val nativeLease = captureNativeRead(SourcePolicyNativeReadOperation.DETAIL, remoteBookId)
        val response = invokeClassified(
            "buildDetailRequest",
            arrayOf<Any?>(remoteBookId),
            "detail-network",
            "detail-classify",
            "detail",
            offlineOnly,
            remoteBookId = remoteBookId,
            nativeLease = nativeLease,
            admission = admission,
        )
        return malformedResponse("detail-parse", "invalid-detail") {
            val root = call(if (mediaVersion == 2) "parseDetailV2" else "parseDetail", arrayOf<Any?>(response.text.orEmpty(), remoteBookId), "detail-parse").jsonObject
            val parsed = withContext(Dispatchers.Default) { parseDetail(root, mediaVersion, grant.origins) }
            if (nativeLease != null) {
                require(parsed.summary.identity == BookIdentity.Remote(manifest.sourceId.value, remoteBookId))
                SourceSearchJsonCodec.admitUrl(parsed.summary.canonicalUrl, grant.origins)
            }
            val declared = searchDescriptor()
            nativeLease?.let { admitReadLease(it) }
            parsed.copy(directoryAvailable = declared?.directoryAvailable ?: parsed.directoryAvailable)
        }.also { if (!offlineOnly) admission?.invoke(); admitNativeResponse(nativeLease, response) }
    }

    suspend fun directory(remoteBookId: String, offlineOnly: Boolean = false, admission: (suspend () -> Unit)? = null,
        cookieCustody: org.tsuyomi.core.network.ProtectedSourceCookieCustody? = null,
        admittedForumPage: suspend (SourceForumPage, SourceReadLease) -> Unit = { _, _ -> }): SourceDirectory {
        if (!offlineOnly && (sourcePolicy?.forum?.pageVersion ?: 1) >= 2 && currentCoroutineContext()[SourceNativeReadOperation] == null)
            return withSourceNativeReadOperation { directory(remoteBookId, offlineOnly, admission, cookieCustody, admittedForumPage) }
        val attempt = Any()
        synchronized(searchStateLock) {
            if (closed) throw SourceProjectionException(SourceFailureCodeV1.CANCELLED)
            directoryEvidence.remove(remoteBookId)
            directoryAttempts[remoteBookId] = attempt
        }
        fun admitAttempt() = synchronized(searchStateLock) {
            if (closed || directoryAttempts[remoteBookId] !== attempt)
                throw SourceProjectionException(SourceFailureCodeV1.CANCELLED)
        }
        suspend fun admitAttemptLease(lease: SourceReadLease) {
            admitAttempt()
            admitReadLease(lease)
            admitAttempt()
        }
        val directoryAdmission: suspend () -> Unit = {
            admitAttempt()
            admission?.invoke()
            admitAttempt()
        }
        try {
            val nativeLease = captureNativeRead(SourcePolicyNativeReadOperation.DIRECTORY, remoteBookId)
            admitAttempt()
            var directoryContext: ProtectedSourceRequestContext? = null
            var directoryResponse: SourceNetworkResponse? = null
            var forumObservation: SourceForumPage? = null
            val response = invokeClassified(
                "buildDirectoryRequest",
                arrayOf<Any?>(remoteBookId),
                "directory-network",
                "directory-classify",
                "directory",
                offlineOnly,
                remoteBookId = remoteBookId,
                nativeLease = nativeLease,
                nativeObservation = { context, raw -> directoryContext = context; directoryResponse = raw },
                cookieCustody = cookieCustody,
                admission = directoryAdmission,
            )
            return malformedResponse("directory-parse", "invalid-directory") {
                val root = call("parseDirectory", arrayOf<Any?>(response.text.orEmpty(), remoteBookId), "directory-parse").jsonObject
                var directory = withContext(Dispatchers.Default) {
                    val identity = BookIdentity.Remote(root.requiredString("sourceId"), root.requiredString("remoteBookId"))
                    val complete = root.directoryComplete()
                    val chapters = root.requiredArray("chapters").map { chapter ->
                        val value = chapter.jsonObject
                        SourceChapter(
                            chapterId = value.requiredString("chapterId"),
                            title = value.requiredString("title"),
                            url = value.requiredString("url"),
                            volumeTitle = value.optionalString("volumeTitle"),
                        )
                    }
                    if (nativeLease != null) {
                        require(identity == BookIdentity.Remote(manifest.sourceId.value, remoteBookId))
                        require(chapters.map { it.chapterId }.toSet().size == chapters.size)
                        chapters.forEach { SourceSearchJsonCodec.admitUrl(it.url, grant.origins) }
                    }
                    SourceDirectory(identity, chapters,
                        if (sourcePolicy?.forum != null) SourceDirectoryUnit.PAGE else SourceDirectoryUnit.CHAPTER,
                        complete = complete,
                        unavailableChapterRanges = root.decodeUnavailableChapterRanges())
                }
                if (nativeLease != null) {
                    admitAttemptLease(nativeLease)
                    if (!offlineOnly && cookieCustody == null && (sourcePolicy?.forum?.pageVersion ?: 1) >= 2) {
                        // Ordinary directory parsing and its captured admission complete before the
                        // independently admitted forum parser may consume the same physical response.
                        if (policyExecution.hasDirectoryChapters()) policyExecution.admitDirectory(remoteBookId,
                            directory, requireNotNull(directoryContext),
                            requireNotNull(directoryResponse), nativeLease, ::admitAttemptLease)
                        directoryAdmission()
                        admitNativeResponse(nativeLease, response)
                        directory = forumDirectoryChapters(remoteBookId, directory, nativeLease,
                            requireNotNull(directoryContext), response, ::admitAttemptLease) { forumObservation = it }
                    }
                }
                directory.also { admitted ->
                    val evidence = if (!offlineOnly && nativeLease != null && policyExecution.hasDirectoryChapters()) {
                        policyExecution.admitDirectory(remoteBookId, admitted, requireNotNull(directoryContext),
                            requireNotNull(directoryResponse), nativeLease, ::admitAttemptLease)
                    } else null
                    if (!offlineOnly) directoryAdmission()
                    if (evidence != null) {
                        admitAttemptLease(evidence.lease)
                        synchronized(searchStateLock) {
                            admitAttempt()
                            if (directoryEvidence.size >= 8) {
                                val evicted = directoryEvidence.keys.first()
                                directoryEvidence.remove(evicted)
                                directoryAttempts.remove(evicted)
                            }
                            directoryEvidence[remoteBookId] = evidence
                        }
                    } else admitAttempt()
                }
            }.also {
                admitNativeResponse(nativeLease, response)
                forumObservation?.let { page ->
                    val observedLease = requireNotNull(nativeLease)
                    admitAttemptLease(observedLease)
                    directoryAdmission()
                    admittedForumPage(page, observedLease)
                    admitAttemptLease(observedLease)
                    directoryAdmission()
                }
            }
        } finally {
            synchronized(searchStateLock) {
                if (directoryAttempts[remoteBookId] === attempt && directoryEvidence[remoteBookId] == null)
                    directoryAttempts.remove(remoteBookId)
            }
        }
    }

    private suspend fun forumDirectoryChapters(remoteBookId: String, physical: SourceDirectory,
        lease: SourceReadLease, directoryContext: ProtectedSourceRequestContext, response: SourceNetworkResponse,
        admission: suspend (SourceReadLease) -> Unit, observation: (SourceForumPage) -> Unit): SourceDirectory {
        if (sourcePolicy?.forum?.ownerCatalogueCandidates != true) return physical
        val probe = SourceForumRequestV1(manifest.sourceId.value, UUID.randomUUID().toString(), remoteBookId,
            remoteBookId, SourceForumTargetV1.PhysicalPage(1))
        val built = modernCall("buildForumPageRequestV1", null, SourceProjectionJsonCodec.forumRequest(probe))
        SourceProjectionJsonCodec.failure(built, manifest.sourceId.value, probe.requestId)
        val request = SourceSearchJsonCodec.admitNativeRead(built, grant.origins)
        val context = policyExecution.builtContext(SourcePolicyNativeReadOperation.FORUM_PAGE, request,
            mapOf(SourcePolicyBindingName.BOOK_ID to remoteBookId, SourcePolicyBindingName.THREAD_ID to remoteBookId,
                SourcePolicyBindingName.PAGE to "1")) ?: return physical
        // Equality is complete request equality, not URL similarity. The real forum operation below
        // independently rebuilds/admit its request and rechecks the gateway's physical Cookie proof.
        if (context.request != directoryContext.request || context.redirects != directoryContext.redirects ||
            nativeResponseSlot(lease)?.hasAdmittedResponse(context.request) != true) return physical
        admission(lease)
        val forum = try {
            val operation = beginForumV1(lease, remoteBookId, remoteBookId)
            forumPage(operation, SourceForumTargetV1.PhysicalPage(1)).also { admitForumPublication(operation) }
        } catch (failure: SourceProjectionException) {
            when (failure.code) {
                SourceFailureCodeV1.MALFORMED, SourceFailureCodeV1.INCOMPLETE, SourceFailureCodeV1.CAPPED,
                SourceFailureCodeV1.UNSUPPORTED -> return physical
                else -> throw failure
            }
        }
        if (forum.pageComplete) observation(forum)
        if (!forum.candidatesComplete || forum.candidates.isEmpty()) return physical
        val root = call("parseDirectory", arrayOf<Any?>(response.text.orEmpty(), remoteBookId, "forumCatalogue"), "directory-parse").jsonObject
        val complete = root.directoryComplete()
        val chapters = withContext(Dispatchers.Default) {
            require(root.requiredString("sourceId") == manifest.sourceId.value && root.requiredString("remoteBookId") == remoteBookId)
            val projected = root.requiredArray("chapters")
            val candidates = forum.candidates.associateBy { it.entryId }
            // A genuine older producer may ignore the optional argument and retain its physical rows.
            if (projected.size != candidates.size || projected.any { it.jsonObject.requiredString("chapterId") !in candidates }) return@withContext null
            val seen = HashSet<String>()
            projected.map { item ->
                val row = item.jsonObject
                val id = row.requiredString("chapterId")
                val candidate = candidates.getValue(id)
                require(seen.add(id) && row.requiredString("title") == candidate.label)
                val url = row.requiredString("url")
                SourceSearchJsonCodec.admitUrl(url, grant.origins)
                SourceChapter(forumOwnerContentId(id), candidate.label, url, row.optionalString("volumeTitle"))
            }
        } ?: return physical
        admission(lease)
        return SourceDirectory(physical.bookIdentity, chapters, SourceDirectoryUnit.CHAPTER, complete = complete)
    }

    suspend fun checkUpdates(remoteBookId: String, previousAnchor: String?, admission: (suspend () -> Unit)? = null): SourceUpdateProbeResult {
        val identity = BookIdentity.Remote(manifest.sourceId.value, remoteBookId)
        val checkedAt = System.currentTimeMillis()
        if (!supportsUpdateChecks) {
            return updateProbeResult(
                identity = identity,
                checkedAt = checkedAt,
                previousAnchor = previousAnchor,
                outcome = SourceUpdateOutcome.UNAVAILABLE,
                reason = "update-check-not-granted",
            )
        }
        val capability = requireNotNull(manifest.capabilities.updateCheck)
        val nativeLease = if (capability.nativeRouting != null)
            requireNotNull(captureNativeRead(SourcePolicyNativeReadOperation.UPDATE_CHECK, remoteBookId)) else null
        val legacyContext = capability.policy?.let { updateCheckContext(it.toNetworkPolicy(), remoteBookId) }
        return try {
            val response = invokeClassified(
                function = "buildUpdateCheckV2Request",
                arguments = arrayOf(remoteBookId),
                networkStage = "update-check-network",
                classifyStage = "update-check-classify",
                operation = "update-check",
                offlineOnly = false,
                remoteBookId = remoteBookId,
                operationContext = legacyContext,
                nativeLease = nativeLease,
                allowOfflineFallback = false,
                admission = admission,
            )
            nativeLease?.let { admitReadLease(it) }
            val parsed = malformedResponse("update-check-parse", "invalid-update-check") {
                parseUpdateCheck(
                    call(
                        "parseUpdateCheckV2",
                        arrayOf(response.text.orEmpty(), remoteBookId),
                        "update-check-parse",
                    ).jsonObject,
                )
            }
            val admitted = admitSourceUpdateCheck(identity, previousAnchor, parsed)
            nativeLease?.let { admitReadLease(it) }
            updateProbeResult(
                identity = identity,
                checkedAt = checkedAt,
                previousAnchor = previousAnchor,
                outcome = admitted.outcome,
                anchor = admitted.anchor,
                chapters = admitted.chapters,
                newChapterIds = admitted.newChapterIds,
                lastUpdatedDate = admitted.lastUpdatedDate,
                reason = admitted.reason,
            )
                .also { nativeLease?.let { lease -> admitReadLease(lease) }; admission?.invoke() }
        } catch (error: CancellationException) {
            throw error
        } catch (error: SourceException) {
            nativeLease?.let { admitReadLease(it) }
            if (error.code == SourceErrorCode.EXTENSION_CANCELLED) {
                throw CancellationException("Source update check cancelled").apply { initCause(error) }
            }
            val unavailable = error.code in setOf(SourceErrorCode.SESSION_REQUIRED, SourceErrorCode.VERIFICATION_REQUIRED)
            updateProbeResult(
                identity = identity,
                checkedAt = checkedAt,
                previousAnchor = previousAnchor,
                outcome = if (unavailable) SourceUpdateOutcome.UNAVAILABLE else SourceUpdateOutcome.FAILED,
                reason = "source-${error.code.name.lowercase().replace('_', '-')}" +
                    ".${error.diagnostic.stage.takeIf(UPDATE_DIAGNOSTIC_STAGE::matches) ?: "unknown"}" +
                    ".${error.diagnostic.safeCode.takeIf(UPDATE_DIAGNOSTIC_CODE::matches) ?: "unknown"}",
            )
        } catch (error: SourceProjectionException) {
            nativeLease?.let { admitReadLease(it) }
            if (error.code == SourceFailureCodeV1.CANCELLED) {
                throw CancellationException("Source update check cancelled").apply { initCause(error) }
            }
            val unavailable = error.code in setOf(SourceFailureCodeV1.UNSUPPORTED, SourceFailureCodeV1.UPGRADE_REQUIRED,
                SourceFailureCodeV1.LOGIN_REQUIRED, SourceFailureCodeV1.SESSION_EXPIRED, SourceFailureCodeV1.VERIFICATION_REQUIRED,
                SourceFailureCodeV1.RATE_LIMITED, SourceFailureCodeV1.SERVER_UNAVAILABLE, SourceFailureCodeV1.MAINTENANCE)
            updateProbeResult(identity, checkedAt, previousAnchor,
                if (unavailable) SourceUpdateOutcome.UNAVAILABLE else SourceUpdateOutcome.FAILED,
                reason = "source-${error.code.wireValue}.update-check")
        } catch (error: SecurityException) {
            throw error
        } catch (error: Error) {
            throw error
        } catch (_: Throwable) {
            nativeLease?.let { admitReadLease(it) }
            updateProbeResult(
                identity = identity,
                checkedAt = checkedAt,
                previousAnchor = previousAnchor,
                outcome = SourceUpdateOutcome.FAILED,
                reason = "update-check-invalid-result",
            )
        }
    }
    /** Compare History identity with a directory member without granting a URL alias or fetching evidence. */
    suspend fun matchesHistoryChapter(remoteBookId: String, history: SourceHistoryChapterV1, chapter: SourceChapter): Boolean {
        if (history.chapterId != chapter.chapterId) return false
        if (!policyExecution.requiresDirectoryChapter(chapter)) return history.canonicalUrl == chapter.url
        val evidence = synchronized(searchStateLock) { directoryEvidence[remoteBookId] }
            ?: throw SourceProjectionException(SourceFailureCodeV1.CANCELLED)
        admitReadLease(evidence.lease)
        return policyExecution.matchesDirectoryHistoryChapter(remoteBookId, history, chapter, evidence, evidence.lease)
    }

    /** Admit an absent exact History chapter ID without fetching or treating parsed/cache data as proof. */
    suspend fun admitHistoryChapterAbsence(remoteBookId: String, history: SourceHistoryChapterV1, directory: SourceDirectory) {
        val evidence = synchronized(searchStateLock) { directoryEvidence[remoteBookId] }
            ?: throw SourceProjectionException(SourceFailureCodeV1.INCOMPLETE)
        admitReadLease(evidence.lease)
        policyExecution.admitHistoryChapterAbsence(remoteBookId, history, directory, evidence, evidence.lease)
        synchronized(searchStateLock) {
            if (directoryEvidence[remoteBookId] !== evidence) throw SourceProjectionException(SourceFailureCodeV1.CANCELLED)
        }
    }

    suspend fun chapter(
        chapter: SourceChapter,
        remoteBookId: String,
        offlineOnly: Boolean = false,
        admission: (suspend () -> Unit)? = null,
    ): ReaderDocument {
        val parser = chapterParser()
        val nativeLease = captureNativeRead(SourcePolicyNativeReadOperation.CHAPTER, remoteBookId, chapter)
        val evidence = if (nativeLease != null && policyExecution.requiresDirectoryChapter(chapter)) {
            if (offlineOnly) fail(SourceErrorCode.NETWORK_OFFLINE, "chapter-network", "native-read-network-only")
            malformedResponse("chapter-network", "invalid-directory-evidence") {
                var retained = synchronized(searchStateLock) { directoryEvidence[remoteBookId] }
                if (retained == null || !retained.lease.sameAuthority(nativeLease)) {
                    directory(remoteBookId, admission = admission)
                    retained = synchronized(searchStateLock) { directoryEvidence[remoteBookId] }
                }
                requireNotNull(retained).also { policyExecution.admitDirectoryChapter(it, nativeLease) }
            }
        } else null
        val response = invokeClassified(
            "buildChapterRequest",
            arrayOf<Any?>(chapter.url, remoteBookId, chapter.chapterId),
            "chapter-network",
            "chapter-classify",
            "chapter",
            offlineOnly,
            remoteBookId = remoteBookId,
            chapterId = chapter.chapterId,
            nativeLease = nativeLease,
            nativeChapter = chapter,
            directoryProof = evidence,
            admission = admission,
        )
        return malformedResponse("chapter-parse", "invalid-document") {
            val root = call(parser,
                arrayOf<Any?>(response.text.orEmpty(), remoteBookId, chapter.chapterId, chapter.title, chapter.url),
                "chapter-parse").jsonObject
            withContext(Dispatchers.Default) {
                parseDocument(root, expectedSourceId = manifest.sourceId.value,
                    expectedRemoteBookId = remoteBookId, expectedContentId = chapter.chapterId)
            }.also {
                nativeLease?.let { lease ->
                    admitReadLease(lease)
                    evidence?.let { policyExecution.admitDirectoryChapter(it, lease) }
                }
            }
        }.also { if (!offlineOnly) admission?.invoke() }
    }

    private suspend fun chapterParser(): String {
        if (searchDescriptor()?.schemaVersion != 2) return "parseChapter"
        requireProtocolExports(setOf("parseChapterV2"), "chapter-parse", "invalid-document")
        return "parseChapterV2"
    }

    suspend fun listRemoteLibrary(cursor: String?, admission: (suspend () -> Unit)? = null): RemoteLibraryPage {
        val policy = manifest.capabilities.remoteLibrary.policies[RemoteOperation.READ]
            ?: fail(SourceErrorCode.MALFORMED_SOURCE_RESPONSE, "remote-library-read", "remote-read-not-granted")
        val response = invokeClassified(
            "buildRemoteLibraryRequest",
            arrayOf<Any?>(cursor),
            "remote-library-read-network",
            "remote-library-read-classify",
            "remote-library",
            offlineOnly = false,
            operationContext = remoteLibraryReadContext(policy.toNetworkPolicy(), cursor),
            admission = admission,
        )
        return malformedResponse("remote-library-read-parse", "invalid-page") {
            val mediaVersion = searchDescriptor()?.schemaVersion ?: 1
            val root = call(if (mediaVersion == 2) "parseRemoteLibraryV2" else "parseRemoteLibrary", arrayOf<Any?>(response.text.orEmpty()), "remote-library-read-parse").jsonObject
            val items = withContext(Dispatchers.Default) { root.requiredArray("items").map { parseSummary(it.jsonObject, mediaVersion, grant.origins) } }
            val nextCursor = root.optionalString("nextCursor")
            val complete = root["complete"]?.jsonPrimitive?.booleanOrNull
                ?: fail(SourceErrorCode.MALFORMED_SOURCE_RESPONSE, "remote-library-read-parse", "missing-complete")
            val membershipComplete = root["membershipComplete"]?.let { element ->
                (element as? JsonPrimitive)?.takeUnless { it.isString }?.booleanOrNull
                    ?: fail(SourceErrorCode.MALFORMED_SOURCE_RESPONSE, "remote-library-read-parse", "invalid-membership-proof")
            } ?: true
            RemoteLibraryPage(items, nextCursor, complete, membershipComplete)
        }.also { admission?.invoke() }
    }

    suspend fun addRemoteLibrary(remoteBookId: String, directActionToken: String): RemoteLibraryAddResult {
        val policy = manifest.capabilities.remoteLibrary.policies[RemoteOperation.ADD]
            ?: fail(SourceErrorCode.MALFORMED_SOURCE_RESPONSE, "remote-library-add", "remote-add-not-granted")
        val response = invokeNetwork(
            "buildRemoteLibraryAddRequest",
            arrayOf<Any?>(remoteBookId),
            "remote-library-add-network",
            offlineOnly = false,
            operationContext = remoteLibraryAddContext(policy.toNetworkPolicy(), remoteBookId, directActionToken),
        )
        classifyPageText(response.text.orEmpty(), response.finalUrl, "remote-library-add-classify", "generic")
        return malformedResponse("remote-library-add-parse", "invalid-result") {
            val root = call(
                "parseRemoteLibraryAdd",
                arrayOf<Any?>(response.text.orEmpty(), remoteBookId, response.finalUrl),
                "remote-library-add-parse",
            ).jsonObject
            val identity = BookIdentity.Remote(root.requiredString("sourceId"), root.requiredString("remoteBookId"))
            if (identity.sourceId != manifest.sourceId.value || identity.remoteBookId != remoteBookId) {
                fail(SourceErrorCode.MALFORMED_SOURCE_RESPONSE, "remote-library-add-parse", "identity-mismatch")
            }
            val outcome = when (root.requiredString("outcome")) {
                "applied" -> RemoteLibraryAddOutcome.APPLIED
                "already-present" -> RemoteLibraryAddOutcome.ALREADY_PRESENT
                else -> fail(SourceErrorCode.MALFORMED_SOURCE_RESPONSE, "remote-library-add-parse", "invalid-outcome")
            }
            RemoteLibraryAddResult(identity, outcome)
        }
    }

    suspend fun removeRemoteLibrary(remoteBookId: String, directActionToken: String): RemoteLibraryRemoveResult {
        val policy = manifest.capabilities.remoteLibrary.policies[RemoteOperation.REMOVE]
            ?: fail(SourceErrorCode.MALFORMED_SOURCE_RESPONSE, "remote-library-remove", "remote-remove-not-granted")
        val response = invokeNetwork(
            "buildRemoteLibraryRemoveRequest",
            arrayOf<Any?>(remoteBookId),
            "remote-library-remove-network",
            offlineOnly = false,
            operationContext = remoteLibraryRemoveContext(policy.toNetworkPolicy(), remoteBookId, directActionToken),
        )
        classifyPageText(response.text.orEmpty(), response.finalUrl, "remote-library-remove-classify", "generic")
        return malformedResponse("remote-library-remove-parse", "invalid-result") {
            val root = call("parseRemoteLibraryRemove", arrayOf<Any?>(response.text.orEmpty(), remoteBookId), "remote-library-remove-parse").jsonObject
            val identity = BookIdentity.Remote(root.requiredString("sourceId"), root.requiredString("remoteBookId"))
            if (identity.sourceId != manifest.sourceId.value || identity.remoteBookId != remoteBookId) {
                fail(SourceErrorCode.MALFORMED_SOURCE_RESPONSE, "remote-library-remove-parse", "identity-mismatch")
            }
            val outcome = when (root.requiredString("outcome")) {
                "applied" -> RemoteLibraryRemoveOutcome.APPLIED
                "already-absent" -> RemoteLibraryRemoveOutcome.ALREADY_ABSENT
                else -> fail(SourceErrorCode.MALFORMED_SOURCE_RESPONSE, "remote-library-remove-parse", "invalid-outcome")
            }
            RemoteLibraryRemoveResult(identity, outcome)
        }
    }

    suspend fun moveRemoteLibrary(remoteBookId: String, targetId: String, directActionToken: String): RemoteLibraryMoveResult {
        val policy = manifest.capabilities.remoteLibrary.policies[RemoteOperation.MOVE]
            ?: fail(SourceErrorCode.MALFORMED_SOURCE_RESPONSE, "remote-library-move", "remote-move-not-granted")
        val response = invokeNetwork(
            "buildRemoteLibraryMoveRequest",
            arrayOf<Any?>(remoteBookId, targetId),
            "remote-library-move-network",
            offlineOnly = false,
            operationContext = remoteLibraryMoveContext(policy.toNetworkPolicy(), remoteBookId, targetId, directActionToken),
        )
        classifyPageText(response.text.orEmpty(), response.finalUrl, "remote-library-move-classify", "generic")
        return malformedResponse("remote-library-move-parse", "invalid-result") {
            val root = call("parseRemoteLibraryMove", arrayOf<Any?>(response.text.orEmpty(), remoteBookId, targetId), "remote-library-move-parse").jsonObject
            val identity = BookIdentity.Remote(root.requiredString("sourceId"), root.requiredString("remoteBookId"))
            val returnedTargetId = root.requiredString("targetId")
            if (identity.sourceId != manifest.sourceId.value || identity.remoteBookId != remoteBookId || returnedTargetId != targetId) {
                fail(SourceErrorCode.MALFORMED_SOURCE_RESPONSE, "remote-library-move-parse", "identity-mismatch")
            }
            val outcome = when (root.requiredString("outcome")) {
                "applied" -> RemoteLibraryMoveOutcome.APPLIED
                "already-at-target" -> RemoteLibraryMoveOutcome.ALREADY_AT_TARGET
                else -> fail(SourceErrorCode.MALFORMED_SOURCE_RESPONSE, "remote-library-move-parse", "invalid-outcome")
            }
            RemoteLibraryMoveResult(identity, targetId, outcome)
        }
    }

    suspend fun listRemoteTargets(admission: (suspend () -> Unit)? = null): RemoteLibraryTargetsResult {
        val policy = manifest.capabilities.remoteLibrary.policies[RemoteOperation.TARGETS]
            ?: fail(SourceErrorCode.MALFORMED_SOURCE_RESPONSE, "remote-library-targets", "remote-targets-not-granted")
        val response = invokeClassified(
            "buildRemoteLibraryTargetsRequest",
            emptyArray(),
            "remote-library-targets-network",
            "remote-library-targets-classify",
            "generic",
            offlineOnly = false,
            operationContext = remoteLibraryTargetsContext(policy.toNetworkPolicy()),
            admission = admission,
        )
        return malformedResponse("remote-library-targets-parse", "invalid-targets") {
            val root = call("parseRemoteLibraryTargets", arrayOf<Any?>(response.text.orEmpty()), "remote-library-targets-parse").jsonObject
            withContext(Dispatchers.Default) { decodeRemoteTargets(root, manifest.sourceId.value) }
        }.also { admission?.invoke() }
    }

    private fun updateProbeResult(
        identity: BookIdentity.Remote,
        checkedAt: Long,
        previousAnchor: String?,
        outcome: SourceUpdateOutcome,
        anchor: String? = null,
        chapters: List<SourceUpdateChapter> = emptyList(),
        newChapterIds: List<String> = emptyList(),
        lastUpdatedDate: String? = null,
        reason: String?,
    ) = SourceUpdateProbeResult(
        identity = identity,
        sourceVersion = manifest.version.original,
        packageSha256 = packageInfo.packageSha256,
        checkedAt = checkedAt,
        outcome = outcome,
        previousAnchor = previousAnchor?.takeIf(OPAQUE_UPDATE_ANCHOR::matches),
        anchor = anchor,
        chapters = chapters,
        newChapterIds = newChapterIds,
        lastUpdatedDate = lastUpdatedDate,
        reason = reason,
    )

    private suspend fun invokeNetwork(
        function: String,
        arguments: Array<out Any?>,
        stage: String,
        offlineOnly: Boolean,
        operationContext: SourceOperationContext? = null,
    ): SourceNetworkResponse {
        val request = buildNetworkRequest(function, arguments, stage, offlineOnly)
        return try {
            gateway.request(grant, request, operationContext)
        } catch (error: HostNetworkException) {
            fail(mapNetworkError(error.error), stage, error.error.name.lowercase(), error.diagnosticId)
        }
    }

    private suspend fun invokeClassified(
        function: String,
        arguments: Array<out Any?>,
        networkStage: String,
        classifyStage: String,
        operation: String,
        offlineOnly: Boolean,
        remoteBookId: String? = null,
        chapterId: String? = null,
        operationContext: SourceOperationContext? = null,
        allowOfflineFallback: Boolean = true,
        nativeLease: SourceReadLease? = null,
        nativeChapter: SourceChapter? = null,
        directoryProof: SourcePolicyDirectoryEvidence? = null,
        nativeObservation: (ProtectedSourceRequestContext, SourceNetworkResponse) -> Unit = { _, _ -> },
        cookieCustody: org.tsuyomi.core.network.ProtectedSourceCookieCustody? = null,
        admission: (suspend () -> Unit)? = null,
    ): SourceNetworkResponse = withSourceReadRetryBudget(budget = sourceReadRetryBudgetFor(grant.requestTimeoutMs), enabled = nativeLease != null) {
        val refresh = !offlineOnly && currentCoroutineContext()[SourceReadRefresh] != null
        val nativeOperation = when (operation) {
            "detail" -> SourcePolicyNativeReadOperation.DETAIL
            "directory" -> SourcePolicyNativeReadOperation.DIRECTORY
            "chapter" -> SourcePolicyNativeReadOperation.CHAPTER
            "update-check" -> SourcePolicyNativeReadOperation.UPDATE_CHECK
            else -> null
        }.takeIf { nativeLease != null }
        if (nativeLease != null && offlineOnly) fail(SourceErrorCode.NETWORK_OFFLINE, networkStage, "native-read-network-only")
        nativeLease?.let { admitReadLease(it) }
        val request = malformedResponse(networkStage, "invalid-native-request") {
            val built = if (nativeOperation == null) buildNetworkRequest(function, arguments, networkStage, offlineOnly)
            else SourceSearchJsonCodec.admitNativeRead(call(function, arguments, "$networkStage-request").jsonObject, grant.origins)
            // Native requests retain their signed network-only validation; only legacy cache reads
            // need a host override. Offline reads never turn into an implicit network request.
            if (refresh && nativeOperation == null) built.copy(cache = NetworkCacheMode.NETWORK_ONLY) else built
        }
        val nativeContext = malformedResponse(networkStage, "invalid-native-request") {
            nativeOperation?.let { kind ->
                if (directoryProof != null) {
                    policyExecution.directoryChapterContext(requireNotNull(remoteBookId), requireNotNull(nativeChapter), request,
                        directoryProof, requireNotNull(nativeLease))
                } else {
                    require(kind != SourcePolicyNativeReadOperation.CHAPTER) { "Chapter read requires captured directory membership" }
                    requireNotNull(policyExecution.builtContext(kind, request, mapOf(SourcePolicyBindingName.BOOK_ID to requireNotNull(remoteBookId))))
                }
            }
        }
        if (nativeLease != null) requirePolicyExports()
        if (!offlineOnly) admission?.invoke()
        val responseSlot = if (nativeLease != null && nativeContext != null && cookieCustody == null)
            nativeResponseSlot(nativeLease) else null
        // Signed native network-only reads must not be rewritten into ordinary cache/browser reads.
        val cacheableGet = nativeLease == null && request.method == NetworkMethod.GET &&
            operation in setOf("home", "search", "detail", "directory", "chapter")
        var usedVerifiedGet = false
        suspend fun admitRequest() {
            if (!offlineOnly) admission?.invoke()
            nativeLease?.let { requirePolicyExports(); admitReadLease(it) }
            if (directoryProof != null) policyExecution.admitDirectoryChapter(directoryProof, requireNotNull(nativeLease))
        }
        suspend fun verifiedRequest(): SourceNetworkResponse {
            admitRequest()
            usedVerifiedGet = true
            return try {
                requireNotNull(verifiedGet).request(grant, request.copy(cache = NetworkCacheMode.NETWORK_ONLY), operationContext,
                    admission = { admitRequest() })
            } catch (failure: Throwable) {
                verifiedGetStickyUntilRealtimeMs = 0L
                throw failure
            }
        }
        val response = try {
            if (!offlineOnly && cacheableGet && verifiedGet != null && verifiedGetAllowed() &&
                android.os.SystemClock.elapsedRealtime() < verifiedGetStickyUntilRealtimeMs) {
                val cached = if (refresh) null else try {
                    gateway.request(grant, request.copy(cache = NetworkCacheMode.OFFLINE_ONLY), operationContext,
                        admission = { admitRequest() })
                } catch (failure: HostNetworkException) {
                    if (failure.error != HostNetworkError.OFFLINE_MISS) throw failure
                    null
                }
                cached ?: verifiedRequest()
            } else {
                transientRead(request, enabled = nativeLease != null, admission = {
                    if (!offlineOnly) admission?.invoke()
                    nativeLease?.let { requirePolicyExports(); admitReadLease(it) }
                    if (directoryProof != null) policyExecution.admitDirectoryChapter(directoryProof, requireNotNull(nativeLease))
                }) {
                    gateway.request(readGrant(nativeContext), nativeContext?.request ?: request, operationContext, protectedContext = nativeContext,
                        cookieCustody = cookieCustody, responseSlot = responseSlot, admission = {
                            if (!offlineOnly) admission?.invoke()
                            nativeLease?.let { requirePolicyExports(); admitReadLease(it) }
                            if (directoryProof != null) policyExecution.admitDirectoryChapter(directoryProof, requireNotNull(nativeLease))
                        })
                }
            }
        } catch (_: org.tsuyomi.core.network.HostNativeTransportUnavailableException) {
            throw SourceProjectionException(SourceFailureCodeV1.UNSUPPORTED)
        } catch (error: HostNetworkException) {
            fail(mapNetworkError(error.error), networkStage, error.error.name.lowercase(), error.diagnosticId)
        }
        if (!offlineOnly) admission?.invoke()
        try {
            if (nativeOperation == SourcePolicyNativeReadOperation.UPDATE_CHECK) {
                malformedResponse(networkStage, "invalid-native-update-response") {
                    require(response.cacheState == org.tsuyomi.shared.sourcecontract.NetworkCacheState.BYPASSED &&
                        response.finalUrl == requireNotNull(nativeContext).request.url && nativeContext.redirects.isEmpty())
                }
                nativeLease?.let { admitReadLease(it) }
                SourceProjectionJsonCodec.httpFailure(response.status)?.let { throw SourceProjectionException(it) }
            }
            if (directoryProof != null) malformedResponse(networkStage, "invalid-external-chapter-response") {
                policyExecution.admitDirectoryChapterResponse(directoryProof, requireNotNull(nativeLease), requireNotNull(nativeContext), response)
            }
            nativeLease?.let { admitReadLease(it) }
            val publicResponse = if (nativeContext == null) response else SourceProjectionJsonCodec.rawResponse(response)
            nativeLease?.let { admitReadLease(it) }
            if (nativeLease == null) classify(publicResponse, classifyStage, operation, remoteBookId, chapterId)
            else withReadVerification(nativeContext, nativeLease, { admitReadLease(nativeLease) }, remoteBookId, chapterId) {
                try { classify(publicResponse, classifyStage, operation, remoteBookId, chapterId) }
                catch (failure: SourceException) {
                    if (failure.code != SourceErrorCode.VERIFICATION_REQUIRED) throw failure
                    throw SourceProjectionException(SourceFailureCodeV1.VERIFICATION_REQUIRED)
                }
            }
            if (directoryProof != null) malformedResponse(networkStage, "invalid-external-chapter-response") {
                policyExecution.admitDirectoryChapterContent(directoryProof, requireNotNull(nativeLease), requireNotNull(nativeContext), response)
            }
            if (nativeOperation == SourcePolicyNativeReadOperation.DIRECTORY) {
                // Classification may explain remediation, but cannot admit a failed HTTP response as a directory.
                SourceProjectionJsonCodec.httpFailure(response.status)?.let { throw SourceProjectionException(it) }
            }
            if (!offlineOnly) admission?.invoke()
            if (!offlineOnly && nativeLease == null) gateway.rememberLastGood(grant, request, publicResponse)
            nativeLease?.let { admitReadLease(it) }
            if (!offlineOnly) admission?.invoke()
            if (nativeContext != null) nativeObservation(nativeContext, response)
            if (usedVerifiedGet) verifiedGetStickyUntilRealtimeMs = android.os.SystemClock.elapsedRealtime() + 180_000L
            return@withSourceReadRetryBudget publicResponse
        } catch (error: SourceException) {
            if (!offlineOnly) admission?.invoke()
            if (usedVerifiedGet) {
                verifiedGetStickyUntilRealtimeMs = 0L
                if (error.code == SourceErrorCode.SESSION_REQUIRED || error.code == SourceErrorCode.VERIFICATION_REQUIRED) {
                    onVerifiedGetChallenge?.invoke()
                }
                gateway.forgetLastGood(grant, request)
                throw error
            }
            if (nativeLease != null) throw error
            gateway.forgetLastGood(grant, request)
            if (
                offlineOnly ||
                error.code != SourceErrorCode.SESSION_REQUIRED &&
                error.code != SourceErrorCode.VERIFICATION_REQUIRED
            ) {
                throw error
            }
            val retried = if (verifiedGet == null || !verifiedGetAllowed()) {
                Log.w("TsuyomiWebView", "fallback-unavailable reason=no-verified-transport")
                null
            } else {
                try {
                    verifiedRequest()
                } catch (failure: HostNetworkException) {
                    Log.w("TsuyomiWebView", "fallback-failed code=${failure.error}")
                    null
                }
            }
            var finalError = error
            if (retried != null) {
                try {
                    admission?.invoke()
                    classify(retried, classifyStage, operation, remoteBookId, chapterId)
                    gateway.rememberLastGood(grant, request, retried)
                    if (cacheableGet) verifiedGetStickyUntilRealtimeMs = android.os.SystemClock.elapsedRealtime() + 180_000L
                    admission?.invoke()
                    return@withSourceReadRetryBudget retried
                } catch (verifiedError: SourceException) {
                    verifiedGetStickyUntilRealtimeMs = 0L
                    if (verifiedError.code == SourceErrorCode.SESSION_REQUIRED ||
                        verifiedError.code == SourceErrorCode.VERIFICATION_REQUIRED) {
                        onVerifiedGetChallenge?.invoke()
                    }
                    finalError = verifiedError
                }
            }
            if (
                !allowOfflineFallback ||
                refresh ||
                finalError.code != SourceErrorCode.SESSION_REQUIRED &&
                finalError.code != SourceErrorCode.VERIFICATION_REQUIRED
            ) {
                throw finalError
            }
            val cached = try {
                gateway.request(grant, request.copy(cache = NetworkCacheMode.OFFLINE_ONLY), operationContext,
                    admission = { admission?.invoke() })
            } catch (_: HostNetworkException) {
                throw finalError
            }
            try {
                admission?.invoke()
                classify(cached, classifyStage, operation, remoteBookId, chapterId)
                admission?.invoke()
                return@withSourceReadRetryBudget cached
            } catch (_: SourceException) {
                gateway.forgetLastGood(grant, request)
                throw finalError
            }
        } catch (error: SourceProjectionException) {
            if (manifest.sourceId.value == WENKU8_SOURCE_ID && nativeLease == null) {
                if (!offlineOnly) admission?.invoke()
                gateway.forgetLastGood(grant, request)
            }
            throw error
        }
    }

    private suspend fun requestUrl(
        function: String,
        arguments: Array<out Any?>,
        stage: String,
    ): String {
        val request = buildNetworkRequest(function, arguments, stage, offlineOnly = false)
        if (request.method != NetworkMethod.GET || request.form != null || request.utf8Body != null) {
            fail(SourceErrorCode.MALFORMED_SOURCE_RESPONSE, "$stage-request", "verified-page-request-not-get")
        }
        return request.url
    }

    private suspend fun buildNetworkRequest(
        function: String,
        arguments: Array<out Any?>,
        stage: String,
        offlineOnly: Boolean,
    ): SourceNetworkRequest = try {
        val root = call(function, arguments, "$stage-request").jsonObject
        (if (sourcePolicy?.nativeReads != null && function in NATIVE_READ_BUILD_EXPORTS) SourceSearchJsonCodec.admitNativeRead(root, grant.origins)
        else parseRequest(root)).let { built ->
            if (offlineOnly) built.copy(cache = NetworkCacheMode.OFFLINE_ONLY) else built
        }
    } catch (error: CancellationException) {
        throw error
    } catch (error: SourceException) {
        throw error
    } catch (error: SecurityException) {
        throw error
    } catch (error: Error) {
        throw error
    } catch (_: Throwable) {
        fail(SourceErrorCode.MALFORMED_SOURCE_RESPONSE, "$stage-request", "invalid-request-dto")
    }

    private suspend fun <T> malformedResponse(
        stage: String,
        safeCode: String,
        block: suspend () -> T,
    ): T = try {
        block()
    } catch (error: CancellationException) {
        throw error
    } catch (error: SourceException) {
        throw error
    } catch (error: SourceProjectionException) {
        throw error
    } catch (error: SecurityException) {
        throw error
    } catch (error: Error) {
        throw error
    } catch (_: Throwable) {
        fail(SourceErrorCode.MALFORMED_SOURCE_RESPONSE, stage, safeCode)
    }

    private suspend fun requireProtocolExports(names: Set<String>, stage: String, malformedCode: String) {
        try {
            runtime.requireFunctions(names)
        } catch (error: QuickJsRuntimeException) {
            when (error.error) {
                QuickJsRuntimeError.MISSING_FUNCTION, QuickJsRuntimeError.INVALID_FUNCTION_DECLARATION ->
                    fail(SourceErrorCode.MALFORMED_SOURCE_RESPONSE, stage, malformedCode)
                else -> failRuntime(error, stage)
            }
        }
    }

    private fun failRuntime(error: QuickJsRuntimeException, stage: String): Nothing {
        if (error.error == QuickJsRuntimeError.CANCELLED) {
            throw CancellationException("Source operation cancelled").apply { initCause(error) }
        }
        val code = when (error.error) {
            QuickJsRuntimeError.EXECUTION_LIMIT -> SourceErrorCode.EXTENSION_TIMEOUT
            QuickJsRuntimeError.CLOSED -> SourceErrorCode.EXTENSION_CANCELLED
            else -> SourceErrorCode.EXTENSION_RUNTIME_FAILURE
        }
        fail(code, stage, error.error.name.lowercase())
    }

    /** In-memory browser evidence only. The capability admits the exact request and originating operation. */
    suspend fun classifyReadVerification(capability: SourceReadVerification, text: String, pageUrl: String): Boolean {
        return capability.classifyPage(manifest.sourceId.value, packageSha256, effectiveGrantFingerprint, pageUrl,
            text, manifest.capabilities.network.maxResponseBytes, policyExecution) { publicBody, operation, remoteBookId, chapterId ->
            classifyPageText(publicBody, pageUrl, "native-renewal-classify", operation, remoteBookId, chapterId)
        }
    }

    private suspend fun classify(
        response: SourceNetworkResponse,
        stage: String,
        operation: String = "generic",
        remoteBookId: String? = null,
        chapterId: String? = null,
    ) = admitPageClassification(classifyReadResponse(response) { text ->
        pageClassification(text, response.finalUrl, stage, operation, remoteBookId, chapterId)
    }, stage)

    private suspend fun classifyPageText(text: String, pageUrl: String, stage: String, operation: String,
        remoteBookId: String? = null, chapterId: String? = null) =
        admitPageClassification(pageClassification(text, pageUrl, stage, operation, remoteBookId, chapterId), stage)

    private suspend inline fun classifyReadResponse(response: SourceNetworkResponse, classifyText: (String) -> String): String {
        val text = response.text.orEmpty()
        if (manifest.sourceId.value != WENKU8_SOURCE_ID) return classifyText(text)
        if (response.isChallengePage) return "verification-required"

        val httpFailure = when (response.status) {
            404, 410 -> SourceFailureCodeV1.EMPTY_CONTENT
            else -> SourceProjectionJsonCodec.httpFailure(response.status)
        }
        if (httpFailure != null && httpFailure != SourceFailureCodeV1.ACCESS_DENIED) return httpFailure.wireValue
        if (text.isBlank()) return httpFailure?.wireValue ?: SourceFailureCodeV1.EMPTY_CONTENT.wireValue
        val page = classifyText(text)
        // Wenku8 also returns login/challenge HTML with 403. The status alone proves neither.
        return if (httpFailure == null) page else when (page) {
            "verification-required", "session-required", "login-required", "session-expired" -> page
            else -> httpFailure.wireValue
        }
    }

    private suspend fun pageClassification(text: String, pageUrl: String, stage: String, operation: String,
        remoteBookId: String?, chapterId: String?): String {
        val arguments = listOf<Any?>(text, pageUrl, operation, remoteBookId, chapterId).toTypedArray()
        return malformedResponse(stage, "invalid-page-classification") {
            call("classifyPage", arguments, stage).jsonPrimitive.content
        }
    }

    private fun admitPageClassification(classification: String, stage: String) {
        when (classification) {
            "ok" -> Unit
            "session-required", "login-required", "session-expired" -> fail(SourceErrorCode.SESSION_REQUIRED, stage, classification)
            "verification-required" -> fail(SourceErrorCode.VERIFICATION_REQUIRED, stage, "verification-required")
            "rate-limited" -> fail(SourceErrorCode.RATE_LIMITED, stage, classification)
            "expired-cursor", "cursor-expired" -> fail(SourceErrorCode.SEARCH_CURSOR_EXPIRED, stage, classification)
            "access-denied" -> fail(SourceErrorCode.ACCESS_DENIED, stage, classification)
            "empty-content" -> fail(SourceErrorCode.EMPTY_SOURCE_RESPONSE, stage, classification)
            "unsupported", "method-rejected", "server-unavailable", "maintenance" -> throw SourceProjectionException(
                SourceFailureCodeV1.entries.single { it.wireValue == classification })
            "malformed" -> fail(SourceErrorCode.MALFORMED_SOURCE_RESPONSE, stage, "wrong-page")
            else -> fail(SourceErrorCode.MALFORMED_SOURCE_RESPONSE, stage, "invalid-page-classification")
        }
    }

    private suspend fun call(function: String, arguments: Array<out Any?>, stage: String, lane: QuickJsRuntimeLane = runtime): JsonElement =
        requireNotNull(callOptional(function, arguments, stage, lane = lane))

    private suspend fun callOptional(function: String, arguments: Array<out Any?>, stage: String, allowMissing: Boolean = false,
        lane: QuickJsRuntimeLane = runtime): JsonElement? {
        val argumentsJson = withContext(Dispatchers.Default) {
            JsonArray(arguments.map(::jsonValue)).toString()
        }
        val result = try {
            lane.callJson(
                function, argumentsJson,
                requireOwnFunction = allowMissing || function in V2_EXPORTS || function in MODERN_EXPORTS,
            )
        } catch (error: QuickJsArgumentLimitException) {
            if (function in MODERN_EXPORTS) throw SourceProjectionException(SourceFailureCodeV1.CAPPED)
            throw error
        } catch (error: QuickJsRuntimeException) {
            if (allowMissing && error.error == QuickJsRuntimeError.MISSING_FUNCTION) return null
            if (function in MODERN_EXPORTS && error.error == QuickJsRuntimeError.MISSING_FUNCTION) {
                throw SourceProjectionException(SourceFailureCodeV1.UNSUPPORTED)
            }
            failRuntime(error, stage)
        }
        return withContext(Dispatchers.Default) {
            malformedResponse(stage, "invalid-json-result") {
                if (function in MODERN_EXPORTS || sourcePolicy?.nativeReads != null && function in NATIVE_READ_BUILD_EXPORTS) {
                    try { SourceProjectionJsonCodec.decode(result, physicalPage = function == "parseForumPageV1" || function == "parseForumPageV2" || function == "parseForumPageV3") }
                    catch (_: IllegalArgumentException) { throw SourceProjectionException(SourceFailureCodeV1.MALFORMED) }
                    catch (_: IllegalStateException) { throw SourceProjectionException(SourceFailureCodeV1.MALFORMED) }
                } else if (function in setOf("getSearchDescriptorV1", "buildSearchRequestV1", "parseSearchStepV1",
                        "getSearchDescriptorV2", "buildSearchRequestV2", "parseSearchStepV2")) {
                    SourceSearchJsonCodec.decode(result)
                } else {
                    requireReaderJsonNesting(result)
                    JSON.parseToJsonElement(result)
                }
            }
        }
    }

    /** Retire synchronously; QuickJS destruction does not block this caller. */
    override fun close() {
        synchronized(searchStateLock) {
            if (closed) return
            closed = true
            paused = null
            directoryEvidence.clear()
            directoryAttempts.clear()
            searchTraversal = null
            verifiedGetStickyUntilRealtimeMs = 0L
            runtime.close()
        }
        verifiedGet?.close()
    }

    /** Retire and suspend until QuickJS destruction, even during cancellation cleanup. */
    suspend fun closeAndAwait() {
        try { close() } finally { runtime.closeAndAwait() }
    }

    /** Scope a temporary client whose native runtime must be destroyed before returning. */
    suspend inline fun <T> useAndAwait(block: (SourceExtensionClient) -> T): T =
        try { use(block) } finally { closeAndAwait() }

    companion object {

        private val JSON = Json { ignoreUnknownKeys = false; isLenient = false }
        private val MODERN_EXPORTS = setOf("buildHomeRequestV2", "parseHomeV2", "parseAccountV1", "parseReadHistoryPageV1", "parseFavoritesPageV1", "parseFavoriteStateV1", "buildForumPageRequestV1", "parseForumPostResolutionV1", "parseForumPageV1", "parseForumPageV2", "parseForumPageV3", "buildForumBoundaryRequestV1", "parseForumBoundaryV1")
        private val V2_EXPORTS = setOf("buildSearchRequestV2", "parseSearchStepV2", "parseDetailV2", "parseChapterV2",
            "parseHomeMediaV2", "parseRemoteLibraryV2")
        private val NATIVE_READ_BUILD_EXPORTS = setOf("buildDetailRequest", "buildDirectoryRequest", "buildChapterRequest", "buildUpdateCheckV2Request", "parseUpdateCheckV2")
        // Only bounded host tokens enter the durable report; never exception messages or source payloads.
        private val UPDATE_DIAGNOSTIC_STAGE = Regex("^[a-z][a-z0-9_-]{0,31}$")
        private val UPDATE_DIAGNOSTIC_CODE = Regex("^[a-z][a-z0-9_-]{0,47}$")

        private fun createRuntime(manifest: HxpManifest) = QuickJsRuntimeLane(
            label = "${manifest.sourceId.value}-${manifest.version.original}",
            limits = QuickJsRuntimeLimits(
                maxMemoryBytes = manifest.resourceLimits.maxMemoryBytes.toLong(),
                maxExecutionWallTimeMs = manifest.resourceLimits.maxExecutionWallTimeMs,
            ),
        )

        fun canVerifyHandoverUid(packageInfo: VerifiedHxpPackage): Boolean =
            packageInfo.publisherIdentity is HxpPublisherIdentity.Signed &&
                packageInfo.sourcePolicy?.account?.read?.method == NetworkMethod.GET &&
                packageInfo.sourcePolicy?.favorites?.writeIdentity == null &&
                "source-account:read" in packageInfo.effectiveCapabilities

        /** The handover host gets only a UID, never an account observation or reusable client. */
        suspend fun verifyHandoverUid(packageInfo: VerifiedHxpPackage, gateway: HostNetworkGateway, lease: SourceReadLease): String? {
            if (!canVerifyHandoverUid(packageInfo)) return null
            lease.admit()
            return open(packageInfo, gateway).useAndAwait { client ->
                val account = client.projections.account(lease, allowReadVerification = false, requireFreshSuccess = true)
                account.accountId.takeIf { account.state == "authenticated" }
            }
        }

        /**
         * favoriteWriteAdmission is a trusted native gate, not an extension or UI flag. Its owner
         * must check the exact current dedicated-account site receipt, signed package trust,
         * independent desired-action approval, credential authority/revision and owner generation.
         * Omit it until those proofs AND a durable action recorder exist. A fixture/digest alone
         * grants nothing. Every stage rechecks the gate; no source code receives it or its token.
         * Opening checks required exports, not mutation authority. Omitting this gate leaves reads
         * usable under their own leases; setFavorite rejects before state/preflight/mutation egress.
         */
        suspend fun open(
            packageInfo: VerifiedHxpPackage,
            gateway: HostNetworkGateway,
            verifiedGet: HostNetworkGateway? = null,
            verifiedGetAllowed: () -> Boolean = { true },
            onVerifiedGetChallenge: (() -> Unit)? = null,
            searchAdmission: suspend (SourceSearchRequest) -> Unit = {},
            nativeReadLease: suspend (SourcePolicyNativeReadOperation, String, SourceChapter?) -> SourceReadLease = { _, _, _ -> throw SourceProjectionException(SourceFailureCodeV1.UNSUPPORTED) },
            favoriteWriteAdmission: (suspend (SourceFavoriteWriteLease) -> Unit)? = null,
        ): SourceExtensionClient {
            val manifest = packageInfo.manifest
            val runtime = createRuntime(manifest)
            return try {
                runtime.evaluateModule(packageInfo.readVerifiedEntryModule(), manifest.entry)
                SourceExtensionClient(
                    packageInfo,
                    gateway,
                    runtime,
                    verifiedGet,
                    verifiedGetAllowed,
                    onVerifiedGetChallenge,
                    searchAdmission,
                    nativeReadLease,
                    favoriteWriteAdmission,
                )
                    .also { it.requirePolicyExports() }
            } catch (failure: Throwable) {
                try {
                    try { verifiedGet?.close() } finally { runtime.closeAndAwait() }
                } catch (cleanup: Throwable) {
                    if (cleanup !== failure) failure.addSuppressed(cleanup)
                }
                throw failure
            }
        }
    }
}

const val WENKU8_SOURCE_ID = "org.tsuyomi.wenku8"


internal fun parseRequest(value: JsonObject): SourceNetworkRequest {
    val baseUrl = value.requiredString("url")
    val query = value["query"]
        ?.takeUnless { it is JsonNull }
        ?.jsonArray
        ?.map { parameter ->
            parameter.jsonObject.let { it.requiredString("name") to it.requiredString("value") }
        }
    val queryEncoding = value.optionalString("queryEncoding")
        ?.let { wireValue -> DecodeMode.entries.single { it.wireValue == wireValue } }
    require((query == null) == (queryEncoding == null)) { "Query and query encoding must be specified together" }
    val url = if (query == null) {
        baseUrl
    } else {
        encodeUrlQuery(baseUrl, query, requireNotNull(queryEncoding))
    }
    return SourceNetworkRequest(
        url = url,
        method = NetworkMethod.valueOf(value.requiredString("method")),
        headers = value["headers"]?.jsonObject?.mapValues { it.value.jsonPrimitive.content } ?: emptyMap(),
        form = value["form"]?.takeUnless { it is JsonNull }?.jsonObject?.mapValues { it.value.jsonPrimitive.content },
        utf8Body = value.optionalString("utf8Body"),
        decode = DecodeMode.entries.single { it.wireValue == value.requiredString("decode") },
        cache = NetworkCacheMode.entries.single { it.wireValue == value.requiredString("cache") },
        semanticCacheKey = value.optionalString("semanticCacheKey"),
        referrerUrl = value.optionalString("referrerUrl"),
    )
}

internal fun encodeUrlQuery(
    baseUrl: String,
    query: List<Pair<String, String>>,
    encoding: DecodeMode,
): String {
    require(query.isNotEmpty() && query.size <= 64) { "Query is invalid" }
    val uri = URI(baseUrl)
    require(uri.rawQuery == null && uri.rawFragment == null) { "Structured query requires a query-free URL" }
    val charset = when (encoding) {
        DecodeMode.AUTO -> throw IllegalArgumentException("Query encoding must be explicit")
        DecodeMode.UTF8 -> StandardCharsets.UTF_8
        DecodeMode.GB18030 -> Charset.forName("GB18030")
        DecodeMode.BIG5_HKSCS -> Charset.forName("Big5-HKSCS")
    }
    val encoded = query.joinToString("&") { (name, value) ->
        require(name.isNotEmpty() && name.length <= 256 && value.length <= 2048) { "Query parameter is invalid" }
        "${URLEncoder.encode(name, charset.name())}=${URLEncoder.encode(value, charset.name())}"
    }
    return "${uri.toASCIIString()}?$encoded"
}

private fun parseSummary(value: JsonObject, mediaVersion: Int = 1, origins: Set<org.tsuyomi.shared.sourcecontract.HttpsOrigin> = emptySet()): SourceBookSummary = if (mediaVersion == 2) SourceSearchJsonCodec.summary(value, origins, 2) else SourceBookSummary(
    identity = BookIdentity.Remote(value.requiredString("sourceId"), value.requiredString("remoteBookId")),
    title = value.requiredString("title"),
    author = value.optionalString("author"),
    coverUrl = value.optionalString("coverUrl"),
    canonicalUrl = value.requiredString("canonicalUrl"),
    remoteTargetId = value.optionalString("remoteTargetId"),
    authorReference = SourceSearchJsonCodec.authorReference(value["authorReference"]),
)

private fun parseDetail(value: JsonObject, mediaVersion: Int = 1, origins: Set<org.tsuyomi.shared.sourcecontract.HttpsOrigin> = emptySet()): SourceBookDetail = SourceBookDetail(
    summary = parseSummary(value.requiredObject("summary"), mediaVersion, origins),
    description = value.optionalString("description"),
    tags = value.requiredArray("tags").map { it.jsonPrimitive.content },
    status = value.optionalString("status"),
    lastUpdatedDate = value.optionalString("lastUpdatedDate"),
    directoryAvailable = value["directoryAvailable"]?.jsonPrimitive?.let {
        require(!it.isString && it.booleanOrNull != null) { "Invalid directory availability" }
        requireNotNull(it.booleanOrNull)
    } ?: true,
)

private fun JsonObject.directoryComplete(): Boolean = if ("complete" in this) boolean("complete") else true

private const val MAX_UPDATE_CHECK_CHAPTERS = 20_000
private val OPAQUE_UPDATE_ANCHOR = Regex("^[A-Za-z0-9._:-]{1,128}$")

private fun parseUpdateCheck(value: JsonObject): ParsedSourceUpdateCheck {
    value.requireExactKeys("sourceId", "remoteBookId", "complete", "order", "chapters", "lastUpdatedDate")
    require(value["complete"]?.jsonPrimitive?.booleanOrNull == true) { "Incomplete update check evidence" }
    require(value.requiredLiteralString("order") == "source") { "Invalid update check chapter order" }
    val chapters = value.requiredArray("chapters")
    require(chapters.size in 1..MAX_UPDATE_CHECK_CHAPTERS) { "Invalid update check chapter count" }
    return ParsedSourceUpdateCheck(
        identity = BookIdentity.Remote(value.requiredLiteralString("sourceId"), value.requiredLiteralString("remoteBookId")),
        chapters = chapters.map { element ->
            element.jsonObject.also { it.requireExactKeys("chapterId", "title") }.let { chapter ->
                SourceUpdateChapter(
                    chapterId = chapter.requiredLiteralString("chapterId"),
                    title = chapter.requiredLiteralString("title"),
                )
            }
        },
        lastUpdatedDate = value.optionalLiteralString("lastUpdatedDate"),
    )
}
private fun parseHomePage(value: JsonObject, mediaVersion: Int = 1, origins: Set<org.tsuyomi.shared.sourcecontract.HttpsOrigin> = emptySet()): SourceHomePage = SourceHomePage(
    schemaVersion = value["schemaVersion"]?.jsonPrimitive?.int
        ?: throw IllegalArgumentException("Missing home schema version"),
    title = value.requiredString("title"),
    filters = value.requiredArray("filters").map { element ->
        val filter = element.jsonObject
        SourceHomeFilter(
            id = filter.requiredString("id"),
            label = filter.requiredString("label"),
            options = filter.requiredArray("options").map { optionElement ->
                val option = optionElement.jsonObject
                SourceHomeFilterOption(
                    value = option.requiredString("value"),
                    label = option.requiredString("label"),
                )
            },
        )
    },
    selectedFilters = value.requiredObject("selectedFilters").mapValues { it.value.jsonPrimitive.content },
    sections = value.requiredArray("sections").map { element ->
        val section = element.jsonObject
        SourceHomeSection(
            id = section.requiredString("id"),
            title = section.requiredString("title"),
            items = section.requiredArray("items").map { parseSummary(it.jsonObject, mediaVersion, origins) },
        )
    },
    features = value["features"]
        ?.takeUnless { it is JsonNull }
        ?.jsonArray
        ?.map { element ->
            val feature = element.jsonObject
            SourceHomeFeature(
                id = feature.requiredString("id"),
                title = feature.requiredString("title"),
                supportingText = feature.optionalString("supportingText"),
                selectedFilters = feature.requiredObject("selectedFilters")
                    .mapValues { it.value.jsonPrimitive.content },
            )
        }
        .orEmpty(),
    nextCursor = value.optionalString("nextCursor"),
    complete = value["complete"]?.jsonPrimitive?.booleanOrNull
        ?: throw IllegalArgumentException("Missing home completion state"),
)


private fun parseDocument(
    value: JsonObject,
    expectedSourceId: String,
    expectedRemoteBookId: String,
    expectedContentId: String,
): ReaderDocument = ReaderDocumentJsonCodec.decodeRemote(
    value = value,
    expectedSourceId = expectedSourceId,
    expectedRemoteBookId = expectedRemoteBookId,
    expectedContentId = expectedContentId,
    // This decoder is reached only after classified chapter transport and parseChapter admission.
    // Protocol chapter/threadPage declarations still take precedence over legacy operation provenance.
    legacyOperationKind = org.tsuyomi.shared.sourcecontract.ReaderDocumentKind.CHAPTER,
)

private fun HxpRemoteOperationPolicy.toNetworkPolicy(): RemoteOperationRequestPolicy = RemoteOperationRequestPolicy(
    origin = origin,
    method = method,
    path = path,
    fixedParameters = parameters.filterIsInstance<HxpRemoteParameter.Fixed>().associate { it.name to it.value },
    remoteBookIdParameter = parameters.filterIsInstance<HxpRemoteParameter.RemoteBookId>().singleOrNull()?.name,
    targetIdParameter = parameters.filterIsInstance<HxpRemoteParameter.TargetId>().singleOrNull()?.name,
    cursorParameter = parameters.filterIsInstance<HxpRemoteParameter.Cursor>().singleOrNull()?.name,
    referrerPath = referrerPath,
    redirects = redirects.map { redirect ->
        RemoteOperationRedirectPolicy(
            origin = redirect.origin,
            method = redirect.method,
            path = redirect.path,
            fixedParameters = redirect.parameters.associate { it.name to it.value },
            referrerPath = redirect.referrerPath,
        )
    },
)

private fun HxpUpdateCheckPolicy.toNetworkPolicy(): RemoteOperationRequestPolicy = RemoteOperationRequestPolicy(
    origin = origin,
    method = NetworkMethod.GET,
    path = path,
    fixedParameters = parameters.filterIsInstance<HxpRemoteParameter.Fixed>().associate { it.name to it.value },
    remoteBookIdParameter = parameters.filterIsInstance<HxpRemoteParameter.RemoteBookId>().singleOrNull()?.name,
    referrerPath = referrerPath,
)

private const val MAX_REMOTE_LIBRARY_TARGETS = 128

internal fun decodeRemoteTargets(root: JsonObject, expectedSourceId: String): RemoteLibraryTargetsResult {
    val sourceId = root.requiredLiteralString("sourceId")
    require(sourceId == expectedSourceId) { "Remote target source mismatch" }
    val rawTargets = root.requiredArray("targets")
    require(rawTargets.isNotEmpty() && rawTargets.size <= MAX_REMOTE_LIBRARY_TARGETS) {
        "Invalid remote target count"
    }
    val targets = rawTargets.map { element ->
        val value = element.jsonObject
        RemoteTarget(
            targetId = value.requiredLiteralString("targetId"),
            displayName = value.requiredLiteralString("displayName"),
            parentId = value.optionalLiteralString("parentId"),
            kind = value.requiredLiteralString("kind"),
        ).also { target -> require(target.kind == "folder") { "Invalid remote target kind" } }
    }
    val targetIds = targets.mapTo(hashSetOf(), RemoteTarget::targetId)
    require(targetIds.size == targets.size) { "Duplicate remote target" }
    require(targets.all { target ->
        target.parentId == null || target.parentId != target.targetId && target.parentId in targetIds
    }) { "Invalid remote target parent" }
    return RemoteLibraryTargetsResult(sourceId, targets)
}

private fun JsonObject.requiredLiteralString(name: String): String {
    val value = requireNotNull(this[name] as? JsonPrimitive) { "Missing string: $name" }
    require(value.isString) { "Invalid string: $name" }
    return value.content
}

private fun JsonObject.optionalLiteralString(name: String): String? {
    val value = this[name] ?: return null
    if (value is JsonNull) return null
    require(value is JsonPrimitive && value.isString) { "Invalid string: $name" }
    return value.content
}

private fun JsonObject.requireExactKeys(vararg required: String) {
    require(keys == required.toSet()) { "Unexpected update check result shape" }
}

private fun JsonObject.requiredString(name: String): String = requireNotNull(this[name]?.jsonPrimitive?.contentOrNull)
private fun JsonObject.optionalString(name: String): String? = this[name]?.takeUnless { it is JsonNull }?.jsonPrimitive?.contentOrNull
private fun JsonObject.requiredArray(name: String): JsonArray = requireNotNull(this[name]).jsonArray
private fun JsonObject.requiredObject(name: String): JsonObject = requireNotNull(this[name]).jsonObject

private fun jsonValue(value: Any?): JsonElement = when (value) {
    null -> JsonNull
    is String -> JsonPrimitive(value)
    is Int -> JsonPrimitive(value)
    is Long -> JsonPrimitive(value)
    is Boolean -> JsonPrimitive(value)
    is JsonElement -> value
    is Map<*, *> -> JsonObject(value.entries.associate { (key, item) ->
        require(key is String && item is String) { "Unsupported host map argument" }
        key to JsonPrimitive(item)
    })
    else -> throw IllegalArgumentException("Unsupported host argument")
}

private fun mapNetworkError(error: HostNetworkError): SourceErrorCode = when (error) {
    HostNetworkError.TIMEOUT -> SourceErrorCode.NETWORK_TIMEOUT
    HostNetworkError.OFFLINE -> SourceErrorCode.NETWORK_OFFLINE
    HostNetworkError.REDIRECT_DISALLOWED, HostNetworkError.REDIRECT_LIMIT -> SourceErrorCode.NETWORK_REDIRECT_DISALLOWED
    HostNetworkError.RESPONSE_LIMIT -> SourceErrorCode.NETWORK_RESPONSE_TOO_LARGE
    HostNetworkError.DISALLOWED_ORIGIN -> SourceErrorCode.ORIGIN_NOT_GRANTED
    HostNetworkError.OFFLINE_MISS -> SourceErrorCode.NETWORK_OFFLINE
    else -> SourceErrorCode.EXTENSION_RUNTIME_FAILURE
}

private fun fail(
    code: SourceErrorCode,
    stage: String,
    safeCode: String,
    correlationId: String = UUID.randomUUID().toString(),
): Nothing = throw SourceException(
    code,
    SourceDiagnostic(
        correlationId = correlationId,
        stage = stage.take(64),
        safeCode = safeCode.take(128),
    ),
)
