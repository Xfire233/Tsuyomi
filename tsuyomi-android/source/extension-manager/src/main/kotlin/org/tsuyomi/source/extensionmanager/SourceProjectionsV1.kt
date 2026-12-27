/*
 * SPDX-FileCopyrightText: 2026 Tsuyomi Contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package org.tsuyomi.source.extensionmanager

import kotlinx.coroutines.sync.withLock

import org.tsuyomi.shared.sourcecontract.ReaderBlock
import org.tsuyomi.shared.sourcecontract.ReaderDocument
import org.tsuyomi.shared.sourcecontract.ForumCatalogueSource
import org.tsuyomi.shared.sourcecontract.SourceAuthorReference
import org.tsuyomi.shared.sourcecontract.SourceBookSummary

/** Value identity only. A retained position must never retain a foreground admission callback. */
internal data class SourceReadAuthority(
    private val sourceId: String, private val packageSha256: String, private val effectiveGrantFingerprint: String,
    private val credentialRevision: Long, private val ownerGeneration: Long, private val credentialAuthorityHmac: String,
) {
    override fun toString(): String = "SourceReadAuthority(redacted)"
}

/** Host-only captured authority. The admission callback MUST reject retired/cancelled leases. */
class SourceReadLease(
    val sourceId: String,
    val packageSha256: String,
    val effectiveGrantFingerprint: String,
    val credentialRevision: Long,
    val ownerGeneration: Long,
    credentialAuthorityHmac: String,
    internal val admission: suspend () -> Unit,
) {
    internal val authority = SourceReadAuthority(sourceId, packageSha256, effectiveGrantFingerprint,
        credentialRevision, ownerGeneration, credentialAuthorityHmac)
    init {
        require(sourceId.isNotBlank() && packageSha256.matches(Regex("[a-f0-9]{64}")))
        require(effectiveGrantFingerprint.isNotBlank() && credentialAuthorityHmac.isNotBlank())
        require(credentialRevision >= 0 && ownerGeneration >= 0)
    }
    /** Rechecks this captured host lease; never recaptures credentials or replaces its authority. */
    suspend fun admit() = admission()
    /** Host-only equality; credential authority remains private and never enters JS or diagnostics. */
    fun sameAuthority(other: SourceReadLease): Boolean = authority == other.authority
    override fun toString(): String = "SourceReadLease(redacted)"
}

/** Ephemeral host-only media authority; independent cover owners need no live producer runtime. */
class SourceMediaOwner internal constructor(
    private val packageInfo: VerifiedHxpPackage,
    private val gateway: org.tsuyomi.core.network.HostNetworkGateway,
    private val grant: org.tsuyomi.core.network.SourceNetworkGrant,
    private val policy: SourcePolicyReadExecution,
    private val lease: SourceReadLease,
    private val admitLease: suspend () -> Unit,
    private val directoryEvidence: (String) -> SourcePolicyDirectoryEvidence? = { null },
) {
    suspend fun fetch(book: org.tsuyomi.shared.model.BookIdentity.Remote,
        chapter: org.tsuyomi.shared.sourcecontract.SourceChapter?, url: String, referrer: String,
        admission: suspend () -> Unit): org.tsuyomi.core.network.HostMediaResponse {
        require(book.sourceId == lease.sourceId && lease.sourceId == packageInfo.manifest.sourceId.value &&
            lease.packageSha256 == packageInfo.packageSha256 && lease.effectiveGrantFingerprint == packageInfo.effectiveGrantFingerprint)
        admitLease()
        admission()
        val evidence = chapter?.takeIf { policy.requiresDirectoryChapter(it) }
            ?.let { directoryEvidence(book.remoteBookId) ?: throw SourceProjectionException(SourceFailureCodeV1.INCOMPLETE) }
        val context = policy.mediaReferrerContext(book.remoteBookId, chapter, referrer, lease, evidence)
        val mediaGrant = if (context == null) grant else grant.copy(protectedReadRules = grant.protectedReadRules + context.rule)
        val proof = context?.let { gateway.captureSourceMediaReferrer(mediaGrant, it) }
        return gateway.fetchSourceMedia(mediaGrant, url, referrer, proof) {
            admitLease()
            admission()
            evidence?.let { policy.admitDirectoryChapter(it, lease) }
        }.also { admitLease(); admission() }
    }

    override fun toString(): String = "SourceMediaOwner(redacted)"

    companion object {
        /** Independent search/cover lifetime; this never captures a closed query client. */
        fun capture(packageInfo: VerifiedHxpPackage, gateway: org.tsuyomi.core.network.HostNetworkGateway,
            grant: org.tsuyomi.core.network.SourceNetworkGrant, lease: SourceReadLease): SourceMediaOwner {
            val policy = SourcePolicyReadExecution(packageInfo.sourcePolicy)
            return SourceMediaOwner(packageInfo, gateway, grant.copy(protectedReadRules = policy.grantedRules),
                policy, lease, lease.admission)
        }
    }
}

/** Display-only normalized data, without a cookie/account proof or any publication API. */
class SourceBrowserReadPreview internal constructor(
    val accountName: String?,
    val books: List<org.tsuyomi.shared.sourcecontract.SourceBookSummary>,
    val membershipComplete: Boolean,
    private val accountId: String?,
    val nextCursor: String?,
) {
    /** Only compares signed observations inside the same visible-browsing preview. */
    fun hasSameDisplayActor(other: SourceBrowserReadPreview): Boolean =
        accountId == other.accountId && (accountId != null || accountName == other.accountName)

    /** An absent identifier cannot authenticate a saved account; a contradictory one vetoes the display association. */
    fun doesNotContradictAccount(savedAccountId: String?): Boolean =
        savedAccountId == null || accountId == null || accountId == savedAccountId
}

/** Identity handle created only by a fresh account GET on this client and lease. */
class SourceAccountObservation internal constructor(
    val sourceId: String, val requestId: String, val state: String,
    val accountId: String?, val displayName: String?,
    internal val lease: SourceReadLease, internal val client: Any,
    internal val cookieCustody: org.tsuyomi.core.network.ProtectedSourceCookieCustody?,
    internal val readVerificationAllowed: Boolean = true,
) {
}

class SourceListTraversal internal constructor(
    internal val operation: String, internal var observation: SourceAccountObservation,
    internal val cookieCustody: org.tsuyomi.core.network.ProtectedSourceCookieCustody?,
    internal val cookieAuthority: String?,
    internal val retryBudget: SourceReadRetryBudget = SourceReadRetryBudget(),
    favoriteTargets: Set<String> = emptySet(),
) {
    internal val favoriteTargets: Set<String> = java.util.Collections.unmodifiableSet(favoriteTargets.toSet())
    internal val observedFavoriteTargets = mutableSetOf<String>()
    internal val absentFavoriteTargets = mutableSetOf<String>()
    internal val uncertainFavoriteAbsences = mutableSetOf<String>()
    internal var cursor: String? = null
    internal var page: Int = 1
    internal var complete: Boolean = false
    internal var retired: Boolean = false
    internal var renewalContext: org.tsuyomi.core.network.ProtectedSourceRequestContext? = null
    internal val cursors = mutableSetOf<String>()
    internal val books = mutableSetOf<String>()
    internal val recordIds = mutableSetOf<String>()
    internal val lock = kotlinx.coroutines.sync.Mutex()
}

class SourceHomeTraversal internal constructor(internal val lease: SourceReadLease, internal val client: Any,
    internal val selectedFilters: Map<String, String>, internal val retryBudget: SourceReadRetryBudget,
    // Hold through the budget charge, including cancellation cleanup of a superseded traversal.
    internal val lock: kotlinx.coroutines.sync.Mutex,
) {
    internal var cursor: String? = null
    internal var page = 1
    internal var complete = false
    internal var retired = false
    internal var renewalContext: org.tsuyomi.core.network.ProtectedSourceRequestContext? = null
    internal var renewalContinuation: SourceHomeContinuation? = null
    internal var renewalAttempted = false
    internal val cursors = mutableSetOf<String>()
}

/** Opaque host-memory continuation bound to its original SDK client and captured authority. */
class SourceHomeContinuation internal constructor(
    internal val client: Any, internal val authority: SourceReadAuthority,
    internal val selectedFilters: Map<String, String>, internal val cursor: String?,
    internal val page: Int, internal val cursors: Set<String>,
    // A pending one-use renewal cannot be cloned into an ordinary traversal, even for defaults.
    internal val renewalOnly: Boolean,
    internal val retryBudget: SourceReadRetryBudget,
    internal val lock: kotlinx.coroutines.sync.Mutex,
) {
    override fun toString(): String = "SourceHomeContinuation(redacted)"
}

enum class SourceForumOperationPurpose { PAGE, CATALOGUE_BUILD, CHAPTER_SPAN }
class SourceForumOperation internal constructor(internal val lease: SourceReadLease, internal val client: Any,
    internal val remoteBookId: String, internal val threadId: String, internal val purpose: SourceForumOperationPurpose,
    internal val startedNanos: Long = System.nanoTime(), internal val retryBudget: SourceReadRetryBudget = SourceReadRetryBudget()) {
    internal var requests = 0
    internal var pages = 0
    internal var posts = 0
    internal var bytes = 0
    internal var candidates = 0
    @Volatile
    internal var retired = false
    internal val distinctPages = mutableSetOf<Int>()
    internal val lock = kotlinx.coroutines.sync.Mutex()
}

data class SourceHomeFilterV2(val id: String, val label: String, val options: List<SourceHomeOptionV2>, val defaultValue: String,
    val resetFilters: List<String> = emptyList())
data class SourceHomeOptionV2(val value: String, val label: String)
data class SourceHomeFeatureV2(val id: String, val title: String, val selectedFilters: Map<String, String>)

/** A known typeId survives an unavailable typeLabel; a nonnull label requires its real type ID. */
data class SourceThreadMetadataV1(
    val threadId: String, val authorReference: SourceAuthorReference?, val boardId: String,
    val boardLabel: String, val typeId: String?, val typeLabel: String?, val replyCount: Int?,
    val viewCount: Int?, val lastActivity: String?, val pinned: Boolean, val digest: Boolean,
)
data class SourceHomeItemV2(val summary: SourceBookSummary, val thread: SourceThreadMetadataV1?)
data class SourceHomeSectionV2(val id: String, val title: String, val items: List<SourceHomeItemV2>)
data class SourceTagReferenceV1(val id: String, val name: String)
data class SourceHomePageV2(
    val sourceId: String, val requestId: String, val title: String, val filters: List<SourceHomeFilterV2>,
    val selectedFilters: Map<String, String>, val sections: List<SourceHomeSectionV2>,
    val features: List<SourceHomeFeatureV2>, val tagReferences: List<SourceTagReferenceV1>,
    val nextCursor: String?, val complete: Boolean,
) {
    /** Describes filter dependency context; it is not a second capability or bootstrap proof. */
    fun optionContext(filterId: String): Map<String, String> {
        val context = mutableMapOf<String, String>()
        fun ancestors(id: String) {
            filters.forEach { parent ->
                if (id in parent.resetFilters && parent.id !in context) {
                    context[parent.id] = selectedFilters[parent.id] ?: parent.defaultValue
                    ancestors(parent.id)
                }
            }
        }
        ancestors(filterId)
        return context
    }
}
data class SourceHistoryChapterV1(val chapterId: String, val title: String, val canonicalUrl: String)
data class SourceHistoryItemV1(val summary: SourceBookSummary, val chapter: SourceHistoryChapterV1)
data class SourceHistoryPageV1(val sourceId: String, val requestId: String, val accountId: String?,
    val items: List<SourceHistoryItemV1>, val nextCursor: String?, val complete: Boolean)
/** [metadataRevision] is the source's opaque listed-update token; only the host compares revisions. */
data class SourceFavoriteItemV1(val summary: SourceBookSummary, val recordId: String?, val metadataRevision: String?)
data class SourceFavoritesPageV1(val sourceId: String, val requestId: String, val accountId: String?,
    val items: List<SourceFavoriteItemV1>, val nextCursor: String?, val complete: Boolean,
    val membershipComplete: Boolean = true)

sealed interface SourceForumTargetV1 {
    data class PhysicalPage(val page: Int) : SourceForumTargetV1
    data class Post(val pid: String) : SourceForumTargetV1
}
data class SourceForumRequestV1(val sourceId: String, val requestId: String, val remoteBookId: String,
    val threadId: String, val target: SourceForumTargetV1, val resolvedPhysicalPage: Int? = null)
data class SourceForumPostResolutionV1(val sourceId: String, val requestId: String, val threadId: String, val pid: String, val physicalPage: Int)
data class SourceForumBoundaryRequestV1(val sourceId: String, val requestId: String, val remoteBookId: String,
    val threadId: String, val ownerId: String, val ownerPage: Int)
data class SourceForumOwnerEvidenceV1(val ownerPage: Int, val ownerPages: Int?, val lastPid: String, val kind: String)
data class SourceForumBoundaryV1(val endPid: String, val physicalPage: Int, val kind: String)
data class SourceForumNavigationEntryV1(val entryId: String, val label: String, val contentId: String,
    val physicalPage: Int, val order: Int, val selectionRole: String, val postId: String?)
data class SourceForumNavigationV1(val sourceId: String, val remoteBookId: String, val threadId: String,
    val revision: String, val catalogueEntries: List<SourceForumNavigationEntryV1>)
data class SourceForumPresentationV1(val postId: String, val avatarUrl: String?, val signature: List<ReaderBlock>?,
    val avatarPurpose: org.tsuyomi.shared.sourcecontract.MediaPurpose = org.tsuyomi.shared.sourcecontract.MediaPurpose.SOURCE_AUTHENTICATED)
data class SourceForumCandidateV1(val entryId: String, val label: String, val startPid: String, val provenancePostId: String, val displayOrder: Int,
    val nextStartPid: String? = null)
sealed interface SourceForumCoverV1 {
    data class Present(val url: String, val postId: String,
        val purpose: org.tsuyomi.shared.sourcecontract.MediaPurpose = org.tsuyomi.shared.sourcecontract.MediaPurpose.SOURCE_AUTHENTICATED) : SourceForumCoverV1
    data object Absent : SourceForumCoverV1
    data object Unresolved : SourceForumCoverV1
}
data class SourceForumPage(val sourceId: String, val requestId: String, val remoteBookId: String,
    val threadId: String, val physicalPage: Int, val ownerId: String, val pageComplete: Boolean,
    val nextPhysicalPage: Int?, val threadEnd: Boolean, val document: ReaderDocument,
    val navigation: SourceForumNavigationV1, val postPresentation: List<SourceForumPresentationV1>,
    val candidates: List<SourceForumCandidateV1>, val candidatesComplete: Boolean, val catalogueSource: ForumCatalogueSource?,
    val coverEvidence: SourceForumCoverV1,
    val normalizedBytes: Int,
    val schemaVersion: Int = 1,
    val postOrder: List<String>? = null)

enum class SourceFailureCodeV1(val wireValue: String) {
    INVALID_INPUT("invalid-input"), UNSUPPORTED("unsupported"), UPGRADE_REQUIRED("upgrade-required"),
    LOGIN_REQUIRED("login-required"), SESSION_EXPIRED("session-expired"), VERIFICATION_REQUIRED("verification-required"),
    ACCESS_DENIED("access-denied"), METHOD_REJECTED("method-rejected"), RATE_LIMITED("rate-limited"),
    SERVER_UNAVAILABLE("server-unavailable"), MAINTENANCE("maintenance"), MALFORMED("malformed"),
    EMPTY_CONTENT("empty-content"), CURSOR_EXPIRED("cursor-expired"), INCOMPLETE("incomplete"), CAPPED("capped"), CANCELLED("cancelled"),
}
/** Exact native read recovery. Host memory only; never a DTO, diagnostic or saved-state value. */
class SourceReadVerification internal constructor(
    private val context: org.tsuyomi.core.network.ProtectedSourceRequestContext,
    private val lease: SourceReadLease,
    private val admit: suspend () -> Unit,
    private val remoteBookId: String? = null,
    private val chapterId: String? = null,
    private val homeContinuation: SourceHomeContinuation? = null,
    internal val retryBudget: SourceReadRetryBudget? = null,
    val listTraversal: SourceListTraversal? = null,
) {
    private var homeRenewalApproved = false
    private var homeRenewalConsumed = false
    private var classifiedApproved = false
    private var retryConsumed = false
    private val listCursor = listTraversal?.cursor
    private val listPage = listTraversal?.page
    val method: org.tsuyomi.shared.sourcecontract.NetworkMethod get() = context.request.method
    val automaticResumeAllowed: Boolean get() = method == org.tsuyomi.shared.sourcecontract.NetworkMethod.GET
    suspend fun requestUrl(sourceId: String, packageSha256: String, grantFingerprint: String?): String {
        if (sourceId != lease.sourceId || packageSha256 != lease.packageSha256 ||
            grantFingerprint != lease.effectiveGrantFingerprint) throw SourceProjectionException(SourceFailureCodeV1.CANCELLED)
        admit()
        return context.request.url
    }
    internal suspend fun classifyPage(sourceId: String, packageSha256: String, grantFingerprint: String?, pageUrl: String,
        text: String, maxResponseBytes: Int, policyExecution: SourcePolicyReadExecution,
        classify: suspend (String, String, String?, String?) -> Unit): Boolean {
        if (homeContinuation != null) synchronized(this) { homeRenewalApproved = false }
        require(text.isNotBlank())
        if (requestUrl(sourceId, packageSha256, grantFingerprint) != pageUrl) return false
        if (!automaticResumeAllowed) return false
        classify(SourceProjectionJsonCodec.boundedBody(text, maxResponseBytes), context.rule.operation.removeSuffix(".read"), remoteBookId, chapterId)
        admit()
        synchronized(this) { classifiedApproved = true }
        if (homeContinuation != null) synchronized(this) { if (!homeRenewalConsumed) homeRenewalApproved = true }
        return true
    }
    internal fun consumeHomeRenewal(continuation: SourceHomeContinuation?, current: SourceReadLease):
        Pair<SourceHomeContinuation, org.tsuyomi.core.network.ProtectedSourceRequestContext> = synchronized(this) {
        val original = homeContinuation ?: throw SourceProjectionException(SourceFailureCodeV1.CANCELLED)
        val matches = if (continuation == null) original.page == 1 && original.cursor == null && original.cursors.isEmpty()
        else original.client === continuation.client && original.authority == continuation.authority &&
            original.selectedFilters == continuation.selectedFilters && original.cursor == continuation.cursor &&
            original.page == continuation.page && original.cursors == continuation.cursors && original.renewalOnly == continuation.renewalOnly &&
            original.retryBudget === continuation.retryBudget
        if (!automaticResumeAllowed || !homeRenewalApproved || homeRenewalConsumed || context.rule.operation != "home.read" || !matches ||
            lease.authority != original.authority || current.sourceId != lease.sourceId || current.packageSha256 != lease.packageSha256 ||
            current.effectiveGrantFingerprint != lease.effectiveGrantFingerprint) throw SourceProjectionException(SourceFailureCodeV1.CANCELLED)
        homeRenewalApproved = false
        homeRenewalConsumed = true
        original to context
    }
    internal fun consumeListRenewal(previous: SourceListTraversal, current: SourceReadLease):
        org.tsuyomi.core.network.ProtectedSourceRequestContext = synchronized(this) {
        if (!automaticResumeAllowed || !classifiedApproved || retryConsumed || previous !== listTraversal ||
            previous.cursor != listCursor || previous.page != listPage || previous.complete ||
            context.rule.operation != previous.operation || !previous.observation.lease.sameAuthority(lease) ||
            current.sourceId != lease.sourceId || current.packageSha256 != lease.packageSha256 ||
            current.effectiveGrantFingerprint != lease.effectiveGrantFingerprint) throw SourceProjectionException(SourceFailureCodeV1.CANCELLED)
        retryConsumed = true
        context
    }

    /** Exact classified GET renewal under NEW owner admission; never re-admit retired browser custody. */
    suspend fun <T> withRetryBudget(sourceId: String, packageSha256: String, grantFingerprint: String?,
        admission: suspend () -> Unit, block: suspend () -> T): T {
        synchronized(this) {
            if (!automaticResumeAllowed || homeContinuation != null || listTraversal != null || !classifiedApproved || retryConsumed ||
                sourceId != lease.sourceId || packageSha256 != lease.packageSha256 || grantFingerprint != lease.effectiveGrantFingerprint)
                throw SourceProjectionException(SourceFailureCodeV1.CANCELLED)
            retryConsumed = true
        }
        admission()
        val budget = retryBudget ?: SourceReadRetryBudget()
        budget.expectRenewal(context.request)
        try {
            return withSourceReadRetryBudget(budget) { admission(); block().also { admission() } }
        } finally { budget.clearRenewal() }
    }
    override fun toString(): String = "SourceReadVerification(redacted)"
}

internal suspend fun <T> withReadVerification(
    context: org.tsuyomi.core.network.ProtectedSourceRequestContext?, lease: SourceReadLease,
    admit: suspend () -> Unit, remoteBookId: String? = null, chapterId: String? = null,
    homeContinuation: (() -> SourceHomeContinuation?)? = null, listTraversal: SourceListTraversal? = null, block: suspend () -> T,
): T = try { block() } catch (failure: SourceProjectionException) {
    org.tsuyomi.core.network.SourceReadTrace.current()?.failure(
        org.tsuyomi.core.network.SourceReadTrace.sourceReason(failure.code.wireValue))
    if (failure.code != SourceFailureCodeV1.VERIFICATION_REQUIRED || context == null) throw failure
    when (context.rule.operation) {
        "account.read", "history.read", "favorites.read", "home.read", "detail.read", "directory.read", "chapter.read", "forum.page", "forum.resolve" -> Unit
        else -> throw failure
    }
    admit()
    throw SourceProjectionException(failure.code, failure.retryAfterMs,
        SourceReadVerification(context, lease, admit, remoteBookId, chapterId, homeContinuation?.invoke(),
            kotlinx.coroutines.currentCoroutineContext()[SourceReadRetryBudget], listTraversal))
}

class SourceProjectionException(val code: SourceFailureCodeV1, val retryAfterMs: Int? = null,
    val readVerification: SourceReadVerification? = null) : Exception(code.wireValue) {
    init { require(readVerification == null || code == SourceFailureCodeV1.VERIFICATION_REQUIRED) }
    override fun toString(): String = "SourceProjectionException(${code.wireValue})"
}

/** One explicitly combined host read. Diagnostics and persistent caches never provide its identity. */
suspend fun <T> withSourceNativeReadOperation(block: suspend () -> T): T {
    val scope = SourceNativeReadOperation()
    return try { kotlinx.coroutines.withContext(scope) { block() } } finally { scope.close() }
}

internal class SourceNativeReadOperation : kotlin.coroutines.AbstractCoroutineContextElement(Key) {
    companion object Key : kotlin.coroutines.CoroutineContext.Key<SourceNativeReadOperation> {}
    private val lock = kotlinx.coroutines.sync.Mutex()
    private var client: Any? = null
    private var lease: SourceReadLease? = null
    private var response: org.tsuyomi.core.network.HostNativeReadResponseSlot? = null

    suspend fun responseSlot(owner: Any, captured: SourceReadLease,
        gateway: org.tsuyomi.core.network.HostNetworkGateway): org.tsuyomi.core.network.HostNativeReadResponseSlot = lock.withLock {
        val previous = lease
        if (client === owner) previous?.admit()
        if (client !== owner || previous == null || !previous.sameAuthority(captured)) {
            response?.close()
            client = owner
            lease = captured
            response = gateway.nativeReadResponseSlot()
        }
        requireNotNull(response)
    }
    suspend fun admitResponse(owner: Any, captured: SourceReadLease,
        accepted: org.tsuyomi.shared.sourcecontract.SourceNetworkResponse) = lock.withLock {
        if (client === owner && lease?.sameAuthority(captured) == true) response?.admitResponse(accepted)
    }
    fun close() { response?.close(); response = null; lease = null; client = null }
}

/** One allowance and one active-time deadline shared by native attempts and verification continuations. */
internal class SourceReadRetryBudget(totalMillis: Long = DEFAULT_TOTAL_MILLIS) : kotlin.coroutines.AbstractCoroutineContextElement(Key) {
    companion object Key : kotlin.coroutines.CoroutineContext.Key<SourceReadRetryBudget> {
        const val DEFAULT_TOTAL_MILLIS = 120_000L
    }
    private var remainingNanos = totalMillis * 1_000_000L
    private var transientAvailable = true
    private var renewalRequest: org.tsuyomi.shared.sourcecontract.SourceNetworkRequest? = null
    @Synchronized fun expectRenewal(request: org.tsuyomi.shared.sourcecontract.SourceNetworkRequest) { renewalRequest = request }
    @Synchronized fun clearRenewal() { renewalRequest = null }
    @Synchronized fun admitRequest(request: org.tsuyomi.shared.sourcecontract.SourceNetworkRequest?) {
        renewalRequest?.let { if (request != it) throw SourceProjectionException(SourceFailureCodeV1.CANCELLED) }
        renewalRequest = null
    }
    @Synchronized fun consumeTransient(): Boolean = if (transientAvailable) { transientAvailable = false; true } else false
    @Synchronized fun remainingMillis(): Long = remainingNanos / 1_000_000
    @Synchronized fun charge(nanos: Long) { remainingNanos -= nanos }
}

private val CLOUDFLARE_TRANSIENT_STATUSES = setOf(520, 522, 524)

internal fun sourceReadRetryBudgetFor(requestTimeoutMs: Int): SourceReadRetryBudget =
    SourceReadRetryBudget(maxOf(SourceReadRetryBudget.DEFAULT_TOTAL_MILLIS, requestTimeoutMs.toLong() * 2 + 15_000L))

internal suspend fun <T> withSourceReadRetryBudget(budget: SourceReadRetryBudget? = null, enabled: Boolean = true,
    block: suspend () -> T): T {
    if (!enabled) return block()
    val active = kotlinx.coroutines.currentCoroutineContext()[SourceReadRetryBudget]
    val owner = active ?: budget ?: SourceReadRetryBudget()
    if (active === owner) return block()
    val remaining = owner.remainingMillis()
    if (remaining <= 0) throw SourceProjectionException(SourceFailureCodeV1.CAPPED)
    var completed = false
    var outcome: T? = null
    val started = System.nanoTime()
    try {
        kotlinx.coroutines.withTimeoutOrNull(remaining) {
            kotlinx.coroutines.withContext(owner) {
                outcome = block()
                completed = true
            }
        }
        if (!completed) throw org.tsuyomi.core.network.HostNetworkException(org.tsuyomi.core.network.HostNetworkError.TIMEOUT)
        @Suppress("UNCHECKED_CAST")
        return outcome as T
    } finally { owner.charge(System.nanoTime() - started) }
}

internal suspend fun <T> transientRead(request: org.tsuyomi.shared.sourcecontract.SourceNetworkRequest? = null,
    enabled: Boolean = true, admission: suspend () -> Unit, block: suspend () -> T): T {
    val budget = kotlinx.coroutines.currentCoroutineContext()[SourceReadRetryBudget]
    budget?.admitRequest(request)
    while (true) {
        admission()
        try {
            val value = block()
            if (enabled && budget != null &&
                request?.method == org.tsuyomi.shared.sourcecontract.NetworkMethod.GET &&
                value is org.tsuyomi.shared.sourcecontract.SourceNetworkResponse &&
                value.status in CLOUDFLARE_TRANSIENT_STATUSES &&
                budget.consumeTransient()
            ) {
                admission()
                continue
            }
            return value
        }
        catch (failure: org.tsuyomi.core.network.HostNetworkException) {
            if (!enabled || budget == null || failure.error !in setOf(org.tsuyomi.core.network.HostNetworkError.OFFLINE,
                    org.tsuyomi.core.network.HostNetworkError.TIMEOUT, org.tsuyomi.core.network.HostNetworkError.TRANSPORT) ||
                !budget.consumeTransient()) throw failure
            admission()
        }
    }
}
