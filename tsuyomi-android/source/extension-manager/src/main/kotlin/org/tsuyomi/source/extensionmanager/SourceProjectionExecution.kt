/*
 * SPDX-FileCopyrightText: 2026 Tsuyomi Contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package org.tsuyomi.source.extensionmanager

import java.util.UUID
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.*
import org.tsuyomi.core.network.ProtectedSourceRequestContext
import org.tsuyomi.core.network.ProtectedSourceCookieCustody
import org.tsuyomi.core.network.SourceReadTrace
import org.tsuyomi.shared.sourcecontract.*

/** Native read sequence owner; no legacy classification, snapshots, last-good or write escalation. */
internal class SourceProjectionExecution(
    private val packageInfo: VerifiedHxpPackage,
    private val origins: Set<HttpsOrigin>,
    private val policyExecution: SourcePolicyReadExecution,
    private val client: Any,
    private val admit: suspend (SourceReadLease) -> Unit,
    private val call: suspend (String, SourceNetworkResponse?, JsonObject) -> JsonObject,
    private val network: suspend (SourceReadLease, SourceNetworkRequest, ProtectedSourceRequestContext?, ProtectedSourceCookieCustody?) -> SourceNetworkResponse,
    private val captureCookieCustody: (String) -> ProtectedSourceCookieCustody,
) {
    private val source get() = packageInfo.manifest.sourceId.value
    private fun attempt() = UUID.randomUUID().toString()
    private var homeOptions: SourceHomeOptionEvidence? = null
    // Finite option sets, not pages or producer DTOs; all entries share one captured authority.
    private val homeOptionContexts = LinkedHashMap<Pair<String, Map<String, String>>, Set<String>>()
    private suspend fun <T> projection(block: suspend () -> T): T = try { block() }
    catch (cancelled: java.util.concurrent.CancellationException) { throw cancelled }
    catch (error: SourceProjectionException) {
        SourceReadTrace.current()?.failure(SourceReadTrace.sourceReason(error.code.wireValue))
        throw error
    }
    catch (_: IllegalArgumentException) {
        SourceReadTrace.current()?.failure(SourceReadTrace.Reason.MALFORMED)
        throw SourceProjectionException(SourceFailureCodeV1.MALFORMED)
    }
    catch (_: IllegalStateException) {
        SourceReadTrace.current()?.failure(SourceReadTrace.Reason.MALFORMED)
        throw SourceProjectionException(SourceFailureCodeV1.MALFORMED)
    }

    suspend fun account(lease: SourceReadLease, allowReadVerification: Boolean = true,
        cookieCustody: ProtectedSourceCookieCustody? = null): SourceAccountObservation =
        SourceReadTrace.read(SourceReadTrace.Operation.ACCOUNT) { projection {
        val trace = SourceReadTrace.current()
        trace?.begin(SourceReadTrace.Stage.AUTHORITY_ADMISSION)
        admit(lease)
        val custody = cookieCustody ?: if (packageInfo.sourcePolicy?.favorites?.writeIdentity != null) captureCookieCustody("account.read") else null
        custody?.admit()
        trace?.pass(SourceReadTrace.Stage.AUTHORITY_ADMISSION)
        val id = attempt(); val request = SourceProjectionJsonCodec.request(source, id)
        trace?.begin(SourceReadTrace.Stage.REQUEST_POLICY)
        val context = policyExecution.context("account.read", null, 1)
        trace?.pass(SourceReadTrace.Stage.REQUEST_POLICY)
        val response = network(lease, context.request, context, custody)
        custody?.admit()
        val (state, accountId, displayName) = withReadVerification(context.takeIf { allowReadVerification }, lease, { admit(lease); custody?.admit() }) {
            val root = call("parseAccountV1", response, request)
            SourceProjectionJsonCodec.account(root, source, id, trace)
        }
        trace?.pass(SourceReadTrace.Stage.PROJECTION_VALIDATION)
        trace?.begin(SourceReadTrace.Stage.AUTHORITY_ADMISSION)
        admit(lease)
        custody?.admit()
        trace?.pass(SourceReadTrace.Stage.AUTHORITY_ADMISSION)
        SourceAccountObservation(source, id, state, accountId, displayName, lease, client, custody, allowReadVerification)
    } }
    suspend fun beginList(operation: String, observation: SourceAccountObservation): SourceListTraversal {
        admit(observation.lease)
        observation.cookieCustody?.admit()
        if (observation.client !== client || observation.state != "authenticated" || observation.displayName.isNullOrBlank()) throw SourceProjectionException(SourceFailureCodeV1.LOGIN_REQUIRED)
        if (operation !in policyExecution.rules) throw SourceProjectionException(SourceFailureCodeV1.UNSUPPORTED)
        synchronized(observation) {
            if (observation.consumedForList) throw SourceProjectionException(SourceFailureCodeV1.INVALID_INPUT)
            observation.consumedForList = true
        }
        val cookieCustody = if (packageInfo.sourcePolicy?.favorites?.writeIdentity != null) {
            observation.cookieCustody ?: throw SourceProjectionException(SourceFailureCodeV1.CANCELLED)
        } else null
        val authority = cookieCustody?.authorityFor(operation, policyExecution.context(operation, null, 1).request.url)
        return SourceListTraversal(operation, observation, cookieCustody, authority)
    }
    private suspend fun admitList(traversal: SourceListTraversal) {
        val trace = SourceReadTrace.current()
        trace?.begin(SourceReadTrace.Stage.AUTHORITY_ADMISSION)
        traversal.cookieCustody?.admit()
        admit(traversal.observation.lease)
        traversal.cookieCustody?.admit()
        trace?.pass(SourceReadTrace.Stage.AUTHORITY_ADMISSION)
    }
    private class ListResponse(val id: String, val root: JsonObject, val context: ProtectedSourceRequestContext)
    private suspend fun listResponse(traversal: SourceListTraversal, operation: String, parser: String): ListResponse {
        SourceReadTrace.current()?.begin(SourceReadTrace.Stage.PROJECTION_VALIDATION)
        if (traversal.operation != operation || traversal.observation.client !== client || traversal.retired || traversal.complete) throw SourceProjectionException(SourceFailureCodeV1.INVALID_INPUT)
        admitList(traversal)
        val id = attempt()
        val request = SourceProjectionJsonCodec.request(source, id, fields = mapOf("cursor" to (traversal.cursor?.let(::JsonPrimitive) ?: JsonNull)))
        SourceReadTrace.current()?.begin(SourceReadTrace.Stage.REQUEST_POLICY)
        val context = policyExecution.context(operation, traversal.cursor, traversal.page)
        SourceReadTrace.current()?.pass(SourceReadTrace.Stage.REQUEST_POLICY)
        val response = network(traversal.observation.lease, context.request, context, traversal.cookieCustody)
        if (operation == "favorites.read" && packageInfo.sourcePolicy?.favorites?.writeIdentity != null) {
            admitList(traversal)
            val accountRequest = SourceProjectionJsonCodec.request(source, id)
            val account = withReadVerification(context.takeIf { traversal.observation.readVerificationAllowed }, traversal.observation.lease, { admitList(traversal) }) {
                val root = call("parseAccountV1", response, accountRequest)
                SourceProjectionJsonCodec.account(root, source, id, SourceReadTrace.current())
            }
            SourceReadTrace.current()?.pass(SourceReadTrace.Stage.PROJECTION_VALIDATION)
            require(response.cacheState == NetworkCacheState.BYPASSED && response.status in 200..299 &&
                response.finalUrl == (context.redirects.lastOrNull() ?: context.request.url) && response.decodeUsed == context.request.decode)
            admitList(traversal)
            SourceReadTrace.current()?.begin(SourceReadTrace.Stage.PROJECTION_VALIDATION)
            require(account.first == "authenticated" && account.second == traversal.observation.accountId)
        }
        val root = withReadVerification(context.takeIf { traversal.observation.readVerificationAllowed }, traversal.observation.lease, { admitList(traversal) }) { call(parser, response, request) }
        if (packageInfo.sourcePolicy?.favorites?.writeIdentity != null) admitList(traversal)
        return ListResponse(id, root, context)
    }
    private fun advance(traversal: SourceListTraversal, books: List<String>, cursor: String?, complete: Boolean) {
        if (books.any { it in traversal.books } || !complete && books.isEmpty() || cursor != null && !traversal.cursors.add(cursor)) {
            traversal.retired = true; throw SourceProjectionException(SourceFailureCodeV1.INCOMPLETE)
        }
        if (traversal.page >= 1000 && !complete) { traversal.retired = true; throw SourceProjectionException(SourceFailureCodeV1.CAPPED) }
        traversal.books.addAll(books); traversal.cursor = cursor; traversal.complete = complete
        if (!complete) traversal.page++
    }
    suspend fun history(traversal: SourceListTraversal): SourceHistoryPageV1 = traversal.lock.withLock {
        SourceReadTrace.read(SourceReadTrace.Operation.HISTORY) {
        try {
        projection {
            val response = listResponse(traversal, "history.read", "parseReadHistoryPageV1")
            val trace = SourceReadTrace.current()
            val page = withReadVerification(response.context.takeIf { traversal.observation.readVerificationAllowed }, traversal.observation.lease, { admitList(traversal) }) {
                SourceProjectionJsonCodec.history(response.root, source, response.id, traversal.observation.accountId, traversal.cursor, origins, trace)
            }
            admitList(traversal)
            trace?.begin(SourceReadTrace.Stage.PROJECTION_VALIDATION)
            advance(traversal, page.items.map { it.summary.identity.remoteBookId }, page.nextCursor, page.complete)
            trace?.pass(SourceReadTrace.Stage.PAGE_COMPLETE, count = page.items.size)
            page
        }
        } catch (cancelled: java.util.concurrent.CancellationException) { traversal.retired = true; throw cancelled }
        }
    }
    suspend fun favorites(traversal: SourceListTraversal): SourceFavoritesPageV1 = traversal.lock.withLock {
        SourceReadTrace.read(SourceReadTrace.Operation.FAVORITES) {
        try {
        projection {
            val response = listResponse(traversal, "favorites.read", "parseFavoritesPageV1")
            val trace = SourceReadTrace.current()
            val page = withReadVerification(response.context.takeIf { traversal.observation.readVerificationAllowed }, traversal.observation.lease, { admitList(traversal) }) {
                SourceProjectionJsonCodec.favorites(response.root, source, response.id, traversal.observation.accountId, traversal.cursor, origins, trace)
            }
            admitList(traversal)
            trace?.begin(SourceReadTrace.Stage.PROJECTION_VALIDATION)
            if (packageInfo.sourcePolicy?.favorites?.writeIdentity != null) require(page.accountId == traversal.observation.accountId)
            val records = page.items.mapNotNull { it.recordId }
            if (records.any { it in traversal.recordIds }) {
                traversal.retired = true; throw SourceProjectionException(SourceFailureCodeV1.INCOMPLETE)
            }
            advance(traversal, page.items.map { it.summary.identity.remoteBookId }, page.nextCursor, page.complete)
            traversal.recordIds.addAll(records)
            trace?.pass(SourceReadTrace.Stage.PAGE_COMPLETE, count = page.items.size)
            page
        }
        } catch (cancelled: java.util.concurrent.CancellationException) { traversal.retired = true; throw cancelled }
        catch (error: Exception) {
            if (packageInfo.sourcePolicy?.favorites?.writeIdentity != null) traversal.retired = true
            throw error
        }
        }
    }
    suspend fun listPublication(traversal: SourceListTraversal) = traversal.lock.withLock {
        try {
        if (traversal.observation.client !== client || traversal.retired || !traversal.complete) throw SourceProjectionException(SourceFailureCodeV1.INCOMPLETE)
        SourceReadTrace.current()?.begin(SourceReadTrace.Stage.AUTHORITY_ADMISSION)
        admitList(traversal)
        SourceReadTrace.current()?.pass(SourceReadTrace.Stage.PUBLICATION_ADMISSION)
        } catch (cancelled: java.util.concurrent.CancellationException) { traversal.retired = true; throw cancelled }
    }
    suspend fun beginHome(lease: SourceReadLease, selectedFilters: Map<String, String>,
        continuation: SourceHomeContinuation? = null): SourceHomeTraversal {
        admit(lease)
        if (packageInfo.sourcePolicy?.home == null) throw SourceProjectionException(SourceFailureCodeV1.UNSUPPORTED)
        val selected = projection { SourceProjectionJsonCodec.selection(JsonObject(selectedFilters.mapValues { JsonPrimitive(it.value) })) }
        if (continuation != null && (continuation.renewalOnly || continuation.client !== client || !continuation.lease.sameAuthority(lease) ||
                continuation.selectedFilters != selected)) throw SourceProjectionException(SourceFailureCodeV1.CANCELLED)
        val evidence = homeSelectionEvidence(lease, selected, continuation?.optionEvidence)
        return SourceHomeTraversal(lease, client, selected, evidence).also { traversal ->
            if (continuation != null) {
                traversal.cursor = continuation.cursor
                traversal.page = continuation.page
                traversal.cursors.addAll(continuation.cursors)
            }
        }
    }
    suspend fun homeContinuation(traversal: SourceHomeTraversal): SourceHomeContinuation = traversal.lock.withLock {
        if (traversal.client !== client || traversal.retired || traversal.complete)
            throw SourceProjectionException(SourceFailureCodeV1.CURSOR_EXPIRED)
        admit(traversal.lease)
        captureHomeContinuation(traversal)
    }

    private fun captureHomeContinuation(traversal: SourceHomeTraversal) = SourceHomeContinuation(client, traversal.lease,
        java.util.Collections.unmodifiableMap(traversal.selectedFilters.toMap()), traversal.cursor,
        traversal.page, java.util.Collections.unmodifiableSet(traversal.cursors.toSet()), traversal.renewalContinuation != null,
        traversal.optionEvidence)

    suspend fun renewHome(lease: SourceReadLease, continuation: SourceHomeContinuation?,
        verification: SourceReadVerification): SourceHomeTraversal {
        admit(lease)
        if (packageInfo.sourcePolicy?.home == null) throw SourceProjectionException(SourceFailureCodeV1.UNSUPPORTED)
        if (lease.sourceId != source || lease.packageSha256 != packageInfo.packageSha256 ||
            lease.effectiveGrantFingerprint != packageInfo.effectiveGrantFingerprint) throw SourceProjectionException(SourceFailureCodeV1.CANCELLED)
        val (original, context) = verification.consumeHomeRenewal(continuation, lease)
        // This approval carries only the already-admitted failed request, never general option authority.
        return SourceHomeTraversal(lease, client, original.selectedFilters).also { traversal ->
            traversal.cursor = original.cursor
            traversal.page = original.page
            traversal.cursors.addAll(original.cursors)
            traversal.renewalContext = context
            traversal.renewalContinuation = original
        }
    }

    suspend fun home(traversal: SourceHomeTraversal): SourceHomePageV2 = traversal.lock.withLock {
        SourceReadTrace.read(SourceReadTrace.Operation.HOME) {
        try {
        projection {
            if (traversal.client !== client || traversal.retired || traversal.complete) throw SourceProjectionException(SourceFailureCodeV1.INVALID_INPUT)
            admit(traversal.lease)
            val renewal = traversal.renewalContinuation
            if (renewal == null) homeSelectionEvidence(traversal.lease, traversal.selectedFilters, traversal.optionEvidence)
            else if (traversal.renewalAttempted || traversal.selectedFilters != renewal.selectedFilters || traversal.cursor != renewal.cursor ||
                traversal.page != renewal.page || traversal.cursors != renewal.cursors) throw SourceProjectionException(SourceFailureCodeV1.CANCELLED)
            val id = attempt()
            val request = SourceProjectionJsonCodec.request(source, id, 2, mapOf("selectedFilters" to JsonObject(traversal.selectedFilters.mapValues { JsonPrimitive(it.value) }), "cursor" to (traversal.cursor?.let(::JsonPrimitive) ?: JsonNull)))
            // A reopened producer may have lost its observed option map. Only a consumed exact
            // renewal capability may supply the prior native GET for current-policy re-expansion.
            val networkRequest = if (renewal != null) traversal.renewalContext?.request
                ?: throw SourceProjectionException(SourceFailureCodeV1.CANCELLED)
            else {
                val built = call("buildHomeRequestV2", null, request); SourceProjectionJsonCodec.failure(built, source, id)
                SourceSearchJsonCodec.admitGet(built, origins)
            }
            val context = policyExecution.builtContext(SourcePolicyNativeReadOperation.HOME, networkRequest,
                mapOf(SourcePolicyBindingName.PAGE to traversal.page.toString(), SourcePolicyBindingName.CURSOR to traversal.cursor), traversal.selectedFilters)
            traversal.renewalContext?.let { approved ->
                if (context == null || context.rule.operation != approved.rule.operation || context.request != approved.request ||
                    context.redirects != approved.redirects) throw SourceProjectionException(SourceFailureCodeV1.CANCELLED)
            }
            if (renewal != null) traversal.renewalAttempted = true
            val response = network(traversal.lease, context?.request ?: networkRequest, context, null)
            val page = withReadVerification(context, traversal.lease, { admit(traversal.lease) },
                homeContinuation = { captureHomeContinuation(traversal) }) {
                val root = call("parseHomeV2", response, request)
                SourceProjectionJsonCodec.home(root, source, id, traversal.selectedFilters, traversal.cursor, origins, SourceReadTrace.current())
            }
            if (context != null) require(response.cacheState == NetworkCacheState.BYPASSED && response.status in 200..299 &&
                response.finalUrl == (context.redirects.lastOrNull() ?: context.request.url))
            admit(traversal.lease)
            SourceReadTrace.current()?.begin(SourceReadTrace.Stage.PROJECTION_VALIDATION)
            if (page.nextCursor != null && !traversal.cursors.add(page.nextCursor)) { traversal.retired = true; throw SourceProjectionException(SourceFailureCodeV1.INCOMPLETE) }
            val options = if (context != null) captureHomeOptions(traversal.lease, page) else null
            admit(traversal.lease)
            if (options != null) rememberHomeOptions(options)
            if (renewal != null) {
                traversal.optionEvidence = options
                traversal.renewalContext = null
                traversal.renewalContinuation = null
            }
            traversal.cursor = page.nextCursor; traversal.complete = page.complete
            if (!page.complete) traversal.page++
            SourceReadTrace.current()?.pass(SourceReadTrace.Stage.PAGE_COMPLETE, count = page.sections.size)
            page
        }
        } catch (cancelled: java.util.concurrent.CancellationException) { traversal.retired = true; throw cancelled }
        }
    }

    private suspend fun homeSelectionEvidence(lease: SourceReadLease, selected: Map<String, String>,
        captured: SourceHomeOptionEvidence? = null): SourceHomeOptionEvidence? {
        if (lease.sourceId != source || lease.packageSha256 != packageInfo.packageSha256 ||
            lease.effectiveGrantFingerprint != packageInfo.effectiveGrantFingerprint) throw SourceProjectionException(SourceFailureCodeV1.CANCELLED)
        val defaults = policyExecution.homeFilterDefaults
        if (!defaults.keys.containsAll(selected.keys)) throw SourceProjectionException(SourceFailureCodeV1.INVALID_INPUT)
        if (selected.all { (id, value) -> defaults[id] == value }) return null
        val evidence = captured ?: synchronized(homeOptionContexts) {
            val latest = homeOptions ?: throw SourceProjectionException(SourceFailureCodeV1.INVALID_INPUT)
            if (latest.client !== client || !latest.lease.sameAuthority(lease)) throw SourceProjectionException(SourceFailureCodeV1.CANCELLED)
            if (selected.all { (id, value) -> value == defaults[id] || latest.contexts.getValue(id).all { (parent, observed) ->
                    (selected[parent] ?: defaults[parent]) == observed
                } }) return@synchronized latest
            val options = mutableMapOf<String, Set<String>>()
            val contexts = mutableMapOf<String, Map<String, String>>()
            selected.forEach { (id, value) ->
                if (value != defaults[id]) {
                    val context = java.util.Collections.unmodifiableMap(latest.contexts.getValue(id).mapValues { (parent, _) ->
                        selected[parent] ?: defaults.getValue(parent)
                    })
                    options[id] = homeOptionContexts[id to context] ?: throw SourceProjectionException(SourceFailureCodeV1.INVALID_INPUT)
                    contexts[id] = context
                }
            }
            SourceHomeOptionEvidence(client, lease, java.util.Collections.unmodifiableMap(options),
                java.util.Collections.unmodifiableMap(contexts))
        }
        if (evidence.client !== client || !evidence.lease.sameAuthority(lease)) throw SourceProjectionException(SourceFailureCodeV1.CANCELLED)
        admit(lease)
        if (selected.any { (id, value) -> value != defaults[id] &&
                (value !in evidence.options[id].orEmpty() || evidence.contexts[id].orEmpty().any { (parent, observed) ->
                    (selected[parent] ?: defaults[parent]) != observed
                }) }) throw SourceProjectionException(SourceFailureCodeV1.INVALID_INPUT)
        return evidence
    }

    private fun rememberHomeOptions(evidence: SourceHomeOptionEvidence) = synchronized(homeOptionContexts) {
        val previous = homeOptions
        // Dependency changes cannot make a proof from an older graph applicable.
        if (previous != null && (!previous.lease.sameAuthority(evidence.lease) ||
                previous.contexts.any { (id, context) -> context.keys != evidence.contexts.getValue(id).keys })) {
            homeOptionContexts.clear()
        }
        evidence.options.forEach { (id, values) ->
            val key = id to evidence.contexts.getValue(id)
            homeOptionContexts.remove(key)
            homeOptionContexts[key] = values
        }
        // Replacement, including missing options, is final for each exact ancestor context.
        while (homeOptionContexts.size > 64) {
            val oldest = homeOptionContexts.entries.iterator()
            oldest.next(); oldest.remove()
        }
        homeOptions = evidence
    }

    private fun captureHomeOptions(lease: SourceReadLease, page: SourceHomePageV2): SourceHomeOptionEvidence {
        val defaults = policyExecution.homeFilterDefaults
        require(page.filters.map { it.id }.toSet() == defaults.keys && page.filters.size == defaults.size)
        val options = page.filters.associate { filter ->
            require(filter.defaultValue == defaults[filter.id] && filter.options.any { it.value == filter.defaultValue })
            val values = filter.options.map { it.value }.toSet()
            require(values.size == filter.options.size)
            filter.id to java.util.Collections.unmodifiableSet(values)
        }
        val contexts = page.filters.associate { filter ->
            filter.id to java.util.Collections.unmodifiableMap(page.optionContext(filter.id))
        }
        return SourceHomeOptionEvidence(client, lease, java.util.Collections.unmodifiableMap(options),
            java.util.Collections.unmodifiableMap(contexts))
    }
    suspend fun beginForum(lease: SourceReadLease, remoteBookId: String, threadId: String, purpose: SourceForumOperationPurpose): SourceForumOperation {
        admit(lease)
        if (packageInfo.sourcePolicy?.forum == null) throw SourceProjectionException(SourceFailureCodeV1.UNSUPPORTED)
        projection { SourceProjectionJsonCodec.text(remoteBookId, 1024, bytes = true); SourceProjectionJsonCodec.text(threadId, 1024, bytes = true); require(remoteBookId == threadId) }
        return SourceForumOperation(lease, client, remoteBookId, threadId, purpose)
    }
    private suspend fun admitForum(operation: SourceForumOperation) {
        admit(operation.lease)
        val limits = packageInfo.sourcePolicy?.forum?.limits ?: throw SourceProjectionException(SourceFailureCodeV1.UNSUPPORTED)
        if (operation.client !== client || operation.retired) throw SourceProjectionException(SourceFailureCodeV1.CANCELLED)
        if ((System.nanoTime() - operation.startedNanos) / 1_000_000 >= limits.deadlineMs) { operation.retired = true; throw SourceProjectionException(SourceFailureCodeV1.CAPPED) }
    }
    suspend fun forum(operation: SourceForumOperation, target: SourceForumTargetV1, remainingMillis: Long = Long.MAX_VALUE): SourceForumPage {
        try {
            admitForum(operation)
            val signedRemaining = requireNotNull(packageInfo.sourcePolicy?.forum).limits.deadlineMs - (System.nanoTime() - operation.startedNanos) / 1_000_000
            val remaining = minOf(remainingMillis, signedRemaining)
            if (remaining <= 0) throw SourceProjectionException(SourceFailureCodeV1.CAPPED)
            return kotlinx.coroutines.withTimeoutOrNull(remaining) { forumCaptured(operation, target) }
                ?: throw SourceProjectionException(SourceFailureCodeV1.CAPPED)
        } catch (failure: Throwable) {
            operation.retired = true
            throw failure
        }
    }

    private suspend fun forumCaptured(operation: SourceForumOperation, target: SourceForumTargetV1): SourceForumPage {
        return operation.lock.withLock {
            projection {
                admitForum(operation)
                val forumPolicy = requireNotNull(packageInfo.sourcePolicy?.forum)
                val limits = forumPolicy.limits
                val pageCap = when (operation.purpose) { SourceForumOperationPurpose.CHAPTER_SPAN -> limits.maxPhysicalPagesPerSpan; SourceForumOperationPurpose.CATALOGUE_BUILD -> limits.maxDistinctPagesPerBuild; SourceForumOperationPurpose.PAGE -> 1 }
                if (operation.pages >= pageCap) throw SourceProjectionException(SourceFailureCodeV1.CAPPED)
                suspend fun <T> get(request: SourceForumRequestV1, resolution: Boolean, decode: (JsonObject, SourceNetworkResponse) -> T): T {
                    admitForum(operation)
                    if (++operation.requests > pageCap * 2) throw SourceProjectionException(SourceFailureCodeV1.CAPPED)
                    val encoded = SourceProjectionJsonCodec.forumRequest(request)
                    val built = call("buildForumPageRequestV1", null, encoded)
                    SourceProjectionJsonCodec.failure(built, source, request.requestId)
                    val networkRequest = SourceSearchJsonCodec.admitGet(built, origins)
                    val physicalPage = when (val target = request.target) {
                        is SourceForumTargetV1.PhysicalPage -> target.page
                        is SourceForumTargetV1.Post -> request.resolvedPhysicalPage
                    }
                    val context = policyExecution.builtContext(if (resolution) SourcePolicyNativeReadOperation.FORUM_RESOLVE else SourcePolicyNativeReadOperation.FORUM_PAGE,
                        networkRequest, mapOf(SourcePolicyBindingName.BOOK_ID to request.remoteBookId, SourcePolicyBindingName.THREAD_ID to request.threadId,
                            SourcePolicyBindingName.PID to (request.target as? SourceForumTargetV1.Post)?.pid, SourcePolicyBindingName.PAGE to physicalPage?.toString()))
                    val response = network(operation.lease, context?.request ?: networkRequest, context, null)
                    admitForum(operation)
                    val result = withReadVerification(context, operation.lease, { admit(operation.lease) }) {
                        val root = call(if (resolution) "parseForumPostResolutionV1" else "parseForumPageV${forumPolicy.pageVersion}", response, encoded)
                        admitForum(operation)
                        SourceProjectionJsonCodec.failure(root, source, request.requestId)
                        operation.bytes += root.toString().encodeToByteArray().size
                        if (operation.bytes > limits.maxNormalizedBytesPerOperation) throw SourceProjectionException(SourceFailureCodeV1.CAPPED)
                        // Validate selected raw provenance here, before this same-request response drops.
                        decode(root, response)
                    }
                    admitForum(operation)
                    return result
                }
                var request = SourceForumRequestV1(source, attempt(), operation.remoteBookId, operation.threadId, target)
                if (target is SourceForumTargetV1.Post) {
                    val resolution = get(request, true) { root, _ -> SourceProjectionJsonCodec.resolution(root, request) }
                    admitForum(operation)
                    request = request.copy(requestId = attempt(), resolvedPhysicalPage = resolution.physicalPage)
                }
                val page = get(request, false) { root, response ->
                    SourceProjectionJsonCodec.forum(root, request, origins, limits, forumPolicy.pageVersion, response)
                }
                operation.pages++; operation.posts += page.document.blocks.filterIsInstance<ReaderBlock.Post>().size
                operation.candidates += page.candidates.size; operation.distinctPages.add(page.physicalPage)
                if (operation.pages > pageCap || operation.posts > limits.maxPostsPerOperation || operation.candidates > limits.maxCandidates) throw SourceProjectionException(SourceFailureCodeV1.CAPPED)
                admitForum(operation)
                page
            }
        }
    }
    suspend fun forumResolvePost(operation: SourceForumOperation, pid: String, remainingMillis: Long): SourceForumPostResolutionV1 {
        try {
            admitForum(operation)
            val remaining = minOf(remainingMillis, requireNotNull(packageInfo.sourcePolicy?.forum).limits.deadlineMs - (System.nanoTime() - operation.startedNanos) / 1_000_000)
            if (remaining <= 0) throw SourceProjectionException(SourceFailureCodeV1.CAPPED)
            return kotlinx.coroutines.withTimeoutOrNull(remaining) {
                operation.lock.withLock {
                    projection {
                        admitForum(operation)
                        require(operation.requests == 0)
                        operation.requests++
                        val request = SourceForumRequestV1(source, attempt(), operation.remoteBookId, operation.threadId, SourceForumTargetV1.Post(pid))
                        val encoded = SourceProjectionJsonCodec.forumRequest(request)
                        val built = call("buildForumPageRequestV1", null, encoded); SourceProjectionJsonCodec.failure(built, source, request.requestId)
                        val networkRequest = SourceSearchJsonCodec.admitGet(built, origins)
                        val context = policyExecution.builtContext(SourcePolicyNativeReadOperation.FORUM_RESOLVE, networkRequest,
                            mapOf(SourcePolicyBindingName.BOOK_ID to request.remoteBookId, SourcePolicyBindingName.THREAD_ID to request.threadId, SourcePolicyBindingName.PID to pid))
                        val response = network(operation.lease, context?.request ?: networkRequest, context, null)
                        admitForum(operation)
                        val result = withReadVerification(context, operation.lease, { admit(operation.lease) }) {
                            call("parseForumPostResolutionV1", response, encoded).also {
                                SourceProjectionJsonCodec.failure(it, source, request.requestId)
                            }
                        }
                        SourceProjectionJsonCodec.resolution(result, request).also { admitForum(operation) }
                    }
                }
            } ?: throw SourceProjectionException(SourceFailureCodeV1.CAPPED)
        } catch (failure: Throwable) { operation.retired = true; throw failure }
    }

    suspend fun forumBoundary(operation: SourceForumOperation, ownerId: String, remainingMillis: Long,
        admittedPostPage: suspend (String) -> Int?): SourceForumBoundaryV1 {
        if (packageInfo.sourcePolicy?.nativeReads?.routes?.none { it.operation == SourcePolicyNativeReadOperation.FORUM_BOUNDARY } != false) {
            throw SourceProjectionException(SourceFailureCodeV1.UNSUPPORTED)
        }
        try {
            admitForum(operation)
            val limits = requireNotNull(packageInfo.sourcePolicy?.forum).limits
            val remaining = minOf(remainingMillis, limits.deadlineMs - (System.nanoTime() - operation.startedNanos) / 1_000_000)
            if (remaining <= 0) throw SourceProjectionException(SourceFailureCodeV1.CAPPED)
            return kotlinx.coroutines.withTimeoutOrNull(remaining) {
                operation.lock.withLock {
                    projection {
                        require(operation.requests == 0 && operation.pages == 0)
                        suspend fun get(encoded: JsonObject, id: String, builder: String, parser: String,
                            route: SourcePolicyNativeReadOperation, inputs: Map<SourcePolicyBindingName, String?>): JsonObject {
                            admitForum(operation)
                            if (++operation.requests > 3) throw SourceProjectionException(SourceFailureCodeV1.CAPPED)
                            val built = call(builder, null, encoded)
                            SourceProjectionJsonCodec.failure(built, source, id)
                            val request = SourceSearchJsonCodec.admitGet(built, origins)
                            val context = policyExecution.builtContext(route, request, inputs)
                            val response = network(operation.lease, context?.request ?: request, context, null)
                            admitForum(operation)
                            val result = call(parser, response, encoded)
                            operation.bytes += result.toString().encodeToByteArray().size
                            if (operation.bytes > limits.maxNormalizedBytesPerOperation) throw SourceProjectionException(SourceFailureCodeV1.CAPPED)
                            admitForum(operation)
                            return result
                        }
                        suspend fun ownerPage(page: Int): SourceForumOwnerEvidenceV1 {
                            val request = SourceForumBoundaryRequestV1(source, attempt(), operation.remoteBookId, operation.threadId, ownerId, page)
                            val result = get(SourceProjectionJsonCodec.boundaryRequest(request), request.requestId,
                                "buildForumBoundaryRequestV1", "parseForumBoundaryV1", SourcePolicyNativeReadOperation.FORUM_BOUNDARY,
                                mapOf(SourcePolicyBindingName.BOOK_ID to operation.remoteBookId, SourcePolicyBindingName.THREAD_ID to operation.threadId,
                                    SourcePolicyBindingName.OWNER_ID to ownerId, SourcePolicyBindingName.PAGE to page.toString()))
                            return SourceProjectionJsonCodec.boundary(result, request)
                        }
                        val first = ownerPage(1)
                        val terminal = if (first.kind == "lastOwner" && requireNotNull(first.ownerPages) > 1) {
                            ownerPage(requireNotNull(first.ownerPages))
                        } else first
                        if (terminal.ownerPages != first.ownerPages || terminal.kind == "lastOwner" && terminal.ownerPage != terminal.ownerPages) {
                            throw SourceProjectionException(SourceFailureCodeV1.INCOMPLETE)
                        }
                        admitForum(operation)
                        val admittedPage = admittedPostPage(terminal.lastPid)
                        admitForum(operation)
                        val physicalPage = if (admittedPage != null) {
                            require(admittedPage in 1..1_000_000_000)
                            admittedPage
                        } else {
                            val request = SourceForumRequestV1(source, attempt(), operation.remoteBookId, operation.threadId, SourceForumTargetV1.Post(terminal.lastPid))
                            val result = get(SourceProjectionJsonCodec.forumRequest(request), request.requestId,
                                "buildForumPageRequestV1", "parseForumPostResolutionV1", SourcePolicyNativeReadOperation.FORUM_RESOLVE,
                                mapOf(SourcePolicyBindingName.BOOK_ID to operation.remoteBookId, SourcePolicyBindingName.THREAD_ID to operation.threadId,
                                    SourcePolicyBindingName.PID to terminal.lastPid))
                            SourceProjectionJsonCodec.resolution(result, request).physicalPage
                        }
                        admitForum(operation)
                        SourceForumBoundaryV1(terminal.lastPid, physicalPage, terminal.kind)
                    }
                }
            } ?: throw SourceProjectionException(SourceFailureCodeV1.CAPPED)
        } catch (failure: Throwable) {
            operation.retired = true
            throw failure
        }
    }

    suspend fun forumPublication(operation: SourceForumOperation) = operation.lock.withLock {
        try { admitForum(operation) }
        catch (cancelled: java.util.concurrent.CancellationException) { operation.retired = true; throw cancelled }
    }
}
