/*
 * SPDX-FileCopyrightText: 2026 Tsuyomi Contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package org.tsuyomi.source.extensionmanager

import java.util.UUID
import kotlinx.coroutines.ensureActive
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
    private suspend fun <T> projection(budget: SourceReadRetryBudget? = null, block: suspend () -> T): T = withSourceReadRetryBudget(budget ?: sourceReadRetryBudgetFor(packageInfo.manifest.capabilities.network.requestTimeoutMs)) { try { block() }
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
    } }

    fun browserReadPreviewUrl(operation: String, cursor: String?, page: Int): String? {
        val manifest = packageInfo.manifest
        if (packageInfo.publisherIdentity !is HxpPublisherIdentity.Signed ||
            packageInfo.sourcePolicy?.favorites?.writeIdentity?.mode != "credential-bound" ||
            operation !in setOf("account.read", "favorites.read", "history.read") ||
            operation !in policyExecution.rules || !manifest.capabilities.webLogin.enabled) return null
        val context = policyExecution.context(operation, cursor, page)
        return context.request.url.takeIf { url ->
            context.request.method == NetworkMethod.GET && context.request.cache == NetworkCacheMode.NETWORK_ONLY &&
                context.redirects.isEmpty() && manifest.capabilities.webLogin.origins.any { origin ->
                    url.startsWith("${origin.canonical}/")
                }
        }
    }

    /** Browser document proof is display-only: it can never create an account or traversal lease. */
    suspend fun browserReadPreview(lease: SourceReadLease, operation: String, pageUrl: String, html: String,
        cursor: String?, page: Int, parse: suspend (String, JsonObject) -> JsonObject): SourceBrowserReadPreview = projection {
        admit(lease)
        require(browserReadPreviewUrl(operation, cursor, page) == pageUrl)
        val id = attempt()
        require(html.isNotBlank())
        SourceProjectionJsonCodec.boundedBody(html, packageInfo.manifest.capabilities.network.maxResponseBytes)
        val (state, accountId, name) = SourceProjectionJsonCodec.account(
            parse("parseAccountV1", SourceProjectionJsonCodec.request(source, id)), source, id, SourceReadTrace.current())
        if (state != "authenticated") throw SourceProjectionException(SourceFailureCodeV1.LOGIN_REQUIRED)
        val request = SourceProjectionJsonCodec.request(source, id, fields = mapOf("cursor" to (cursor?.let(::JsonPrimitive) ?: JsonNull)))
        val result = when (operation) {
            "favorites.read" -> SourceProjectionJsonCodec.favorites(parse("parseFavoritesPageV1", request), source, id,
                accountId, cursor, origins, SourceReadTrace.current()).let {
                require(it.accountId == accountId)
                SourceBrowserReadPreview(name, it.items.map { entry -> entry.summary }, it.membershipComplete, accountId, it.nextCursor)
            }
            "history.read" -> SourceProjectionJsonCodec.history(parse("parseReadHistoryPageV1", request), source, id,
                accountId, cursor, origins, SourceReadTrace.current()).let {
                require(it.accountId == accountId)
                SourceBrowserReadPreview(name, it.items.map { entry -> entry.summary }, true, accountId, it.nextCursor)
            }
            "account.read" -> SourceBrowserReadPreview(name, emptyList(), true, accountId, null)
            else -> throw SourceProjectionException(SourceFailureCodeV1.UNSUPPORTED)
        }
        admit(lease)
        result
    }

    suspend fun account(lease: SourceReadLease, allowReadVerification: Boolean = true,
        cookieCustody: ProtectedSourceCookieCustody? = null, requireFreshSuccess: Boolean = false): SourceAccountObservation =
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
        if (requireFreshSuccess && (response.cacheState != NetworkCacheState.BYPASSED || response.status !in 200..299))
            throw SourceProjectionException(SourceFailureCodeV1.INCOMPLETE)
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
    suspend fun beginList(operation: String, observation: SourceAccountObservation,
        favoriteTargets: Set<String> = emptySet()): SourceListTraversal {
        admit(observation.lease)
        observation.cookieCustody?.admit()
        if (observation.client !== client || observation.state != "authenticated") throw SourceProjectionException(SourceFailureCodeV1.LOGIN_REQUIRED)
        if (operation !in policyExecution.rules) throw SourceProjectionException(SourceFailureCodeV1.UNSUPPORTED)
        val cookieCustody = if (packageInfo.sourcePolicy?.favorites?.writeIdentity != null) {
            observation.cookieCustody ?: throw SourceProjectionException(SourceFailureCodeV1.CANCELLED)
        } else null
        val authority = cookieCustody?.authorityFor(operation, policyExecution.context(operation, null, 1).request.url)
        require(operation == "favorites.read" || favoriteTargets.isEmpty())
        favoriteTargets.forEach { SourceProjectionJsonCodec.text(it, 1024, bytes = true) }
        return SourceListTraversal(operation, observation, cookieCustody, authority, favoriteTargets = favoriteTargets)
    }
    suspend fun beginList(operation: String, lease: SourceReadLease, observation: SourceAccountObservation?,
        cookieCustody: ProtectedSourceCookieCustody? = null, allowReadVerification: Boolean = true,
        favoriteTargets: Set<String> = emptySet()): SourceListTraversal {
        admit(lease)
        if (observation != null) {
            val reused = reuseAccount(lease, observation, cookieCustody)
            if (reused != null) {
                val current = SourceAccountObservation(source, reused.requestId, reused.state, reused.accountId,
                    reused.displayName, lease, client, reused.cookieCustody, allowReadVerification)
                return beginList(operation, current, favoriteTargets)
            }
        }
        val custody = cookieCustody ?: if (packageInfo.sourcePolicy?.favorites?.writeIdentity != null) captureCookieCustody(operation) else null
        custody?.admit()
        val pending = SourceAccountObservation(source, attempt(), "unobserved", null, null, lease, client, custody, allowReadVerification)
        if (operation !in policyExecution.rules) throw SourceProjectionException(SourceFailureCodeV1.UNSUPPORTED)
        val authority = custody?.authorityFor(operation, policyExecution.context(operation, null, 1).request.url)
        require(operation == "favorites.read" || favoriteTargets.isEmpty())
        favoriteTargets.forEach { SourceProjectionJsonCodec.text(it, 1024, bytes = true) }
        return SourceListTraversal(operation, pending, custody, authority, favoriteTargets = favoriteTargets)
    }
    suspend fun reuseAccount(lease: SourceReadLease, observation: SourceAccountObservation,
        cookieCustody: ProtectedSourceCookieCustody?): SourceAccountObservation? {
        admit(lease)
        if (observation.client !== client || observation.state != "authenticated" || !observation.lease.sameAuthority(lease)) return null
        try { observation.cookieCustody?.admit() }
        catch (retired: java.util.concurrent.CancellationException) {
            kotlinx.coroutines.currentCoroutineContext().ensureActive()
            return null
        }
        cookieCustody?.admit()
        admit(lease)
        return SourceAccountObservation(source, observation.requestId, observation.state, observation.accountId,
            observation.displayName, lease, client, cookieCustody ?: observation.cookieCustody, observation.readVerificationAllowed)
    }

    suspend fun listAccountObservation(traversal: SourceListTraversal): SourceAccountObservation {
        admitList(traversal)
        if (traversal.observation.state != "authenticated" || traversal.renewalContext != null) throw SourceProjectionException(SourceFailureCodeV1.INCOMPLETE)
        return traversal.observation
    }
    suspend fun renewList(lease: SourceReadLease, previous: SourceListTraversal,
        verification: SourceReadVerification): SourceListTraversal = previous.lock.withLock {
        admit(lease)
        val approved = verification.consumeListRenewal(previous, lease)
        val current = policyExecution.context(previous.operation, previous.cursor, previous.page)
        if (current.request != approved.request || current.redirects != approved.redirects)
            throw SourceProjectionException(SourceFailureCodeV1.CURSOR_EXPIRED)
        val custody = if (packageInfo.sourcePolicy?.favorites?.writeIdentity != null) captureCookieCustody(previous.operation) else null
        custody?.admit()
        val old = previous.observation
        val expected = SourceAccountObservation(source, old.requestId, old.state, old.accountId, old.displayName, lease, client, custody, old.readVerificationAllowed)
        val authority = custody?.authorityFor(previous.operation, current.request.url)
        SourceListTraversal(previous.operation, expected, custody, authority, verification.retryBudget ?: previous.retryBudget,
            previous.favoriteTargets).also {
            it.cursor = previous.cursor; it.page = previous.page
            it.cursors.addAll(previous.cursors); it.books.addAll(previous.books); it.recordIds.addAll(previous.recordIds)
            it.observedFavoriteTargets.addAll(previous.observedFavoriteTargets)
            it.absentFavoriteTargets.addAll(previous.absentFavoriteTargets)
            it.uncertainFavoriteAbsences.addAll(previous.uncertainFavoriteAbsences)
            it.renewalContext = approved
        }
    }
    private suspend fun admitList(traversal: SourceListTraversal) {
        val trace = SourceReadTrace.current()
        trace?.begin(SourceReadTrace.Stage.AUTHORITY_ADMISSION)
        traversal.cookieCustody?.admit()
        admit(traversal.observation.lease)
        traversal.cookieCustody?.admit()
        trace?.pass(SourceReadTrace.Stage.AUTHORITY_ADMISSION)
    }
    private class ListResponse(val id: String, val root: JsonObject, val context: ProtectedSourceRequestContext,
        val raw: SourceNetworkResponse)
    private suspend fun listResponse(traversal: SourceListTraversal, operation: String, parser: String): ListResponse {
        SourceReadTrace.current()?.begin(SourceReadTrace.Stage.PROJECTION_VALIDATION)
        if (traversal.operation != operation || traversal.observation.client !== client || traversal.retired || traversal.complete) throw SourceProjectionException(SourceFailureCodeV1.INVALID_INPUT)
        admitList(traversal)
        val id = attempt()
        val request = SourceProjectionJsonCodec.request(source, id, fields = mapOf("cursor" to (traversal.cursor?.let(::JsonPrimitive) ?: JsonNull)))
        SourceReadTrace.current()?.begin(SourceReadTrace.Stage.REQUEST_POLICY)
        val context = policyExecution.context(operation, traversal.cursor, traversal.page)
        traversal.renewalContext?.let { approved -> if (context.request != approved.request || context.redirects != approved.redirects)
            throw SourceProjectionException(SourceFailureCodeV1.CURSOR_EXPIRED) }
        SourceReadTrace.current()?.pass(SourceReadTrace.Stage.REQUEST_POLICY)
        val response = network(traversal.observation.lease, context.request, context, traversal.cookieCustody)
        admitList(traversal)
        val accountRequest = SourceProjectionJsonCodec.request(source, id)
        val account = withReadVerification(context.takeIf { traversal.observation.readVerificationAllowed }, traversal.observation.lease, { admitList(traversal) }, listTraversal = traversal) {
            val root = call("parseAccountV1", response, accountRequest)
            SourceProjectionJsonCodec.account(root, source, id, SourceReadTrace.current())
        }
        require(response.cacheState == NetworkCacheState.BYPASSED && response.status in 200..299 &&
            response.finalUrl == (context.redirects.lastOrNull() ?: context.request.url))
        admitList(traversal)
        require(account.first == "authenticated")
        val previous = traversal.observation
        if (previous.state == "authenticated" && account.second != previous.accountId) throw SourceProjectionException(SourceFailureCodeV1.SESSION_EXPIRED)
        traversal.observation = SourceAccountObservation(source, id, account.first, account.second, account.third, previous.lease,
            client, traversal.cookieCustody, previous.readVerificationAllowed)
        val root = withReadVerification(context.takeIf { traversal.observation.readVerificationAllowed }, traversal.observation.lease, { admitList(traversal) }, listTraversal = traversal) { call(parser, response, request) }
        if (packageInfo.sourcePolicy?.favorites?.writeIdentity != null) admitList(traversal)
        return ListResponse(id, root, context, response)
    }
    private fun advance(traversal: SourceListTraversal, books: List<String>, cursor: String?, complete: Boolean) {
        if (books.any { it in traversal.books } || cursor != null && !traversal.cursors.add(cursor)) {
            traversal.retired = true; throw SourceProjectionException(SourceFailureCodeV1.INCOMPLETE)
        }
        if (traversal.page >= 1000 && !complete) { traversal.retired = true; throw SourceProjectionException(SourceFailureCodeV1.CAPPED) }
        traversal.books.addAll(books); traversal.cursor = cursor; traversal.complete = complete
        traversal.renewalContext = null
        if (!complete) traversal.page++
    }
    suspend fun history(traversal: SourceListTraversal): SourceHistoryPageV1 = traversal.lock.withLock {
        SourceReadTrace.read(SourceReadTrace.Operation.HISTORY) {
        try {
        projection(traversal.retryBudget) {
            val response = listResponse(traversal, "history.read", "parseReadHistoryPageV1")
            val trace = SourceReadTrace.current()
            val page = withReadVerification(response.context.takeIf { traversal.observation.readVerificationAllowed }, traversal.observation.lease, { admitList(traversal) }, listTraversal = traversal) {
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
        projection(traversal.retryBudget) {
            val response = listResponse(traversal, "favorites.read", "parseFavoritesPageV1")
            val trace = SourceReadTrace.current()
            val page = withReadVerification(response.context.takeIf { traversal.observation.readVerificationAllowed }, traversal.observation.lease, { admitList(traversal) }, listTraversal = traversal) {
                SourceProjectionJsonCodec.favorites(response.root, source, response.id, traversal.observation.accountId, traversal.cursor, origins, trace)
            }
            admitList(traversal)
            trace?.begin(SourceReadTrace.Stage.PROJECTION_VALIDATION)
            if (packageInfo.sourcePolicy?.favorites?.writeIdentity != null) require(page.accountId == traversal.observation.accountId)
            val records = page.items.mapNotNull { it.recordId }
            if (records.any { it in traversal.recordIds }) {
                traversal.retired = true; throw SourceProjectionException(SourceFailureCodeV1.INCOMPLETE)
            }
            observeFavoriteTargets(traversal, response, page)
            admitList(traversal)
            advance(traversal, page.items.map { it.summary.identity.remoteBookId }, page.nextCursor, page.complete)
            traversal.recordIds.addAll(records)
            trace?.pass(SourceReadTrace.Stage.PAGE_COMPLETE, count = page.items.size)
            page
        }
        } catch (cancelled: java.util.concurrent.CancellationException) { traversal.retired = true; throw cancelled }
        catch (error: Exception) {
            if (packageInfo.sourcePolicy?.favorites?.writeIdentity != null || traversal.favoriteTargets.isNotEmpty()) traversal.retired = true
            throw error
        }
        }
    }
    private suspend fun observeFavoriteTargets(traversal: SourceListTraversal, response: ListResponse, page: SourceFavoritesPageV1) {
        if (traversal.favoriteTargets.isEmpty()) return
        if (!page.membershipComplete) {
            traversal.uncertainFavoriteAbsences.addAll(traversal.favoriteTargets - traversal.observedFavoriteTargets)
        }
        val listedWithoutRecord = mutableSetOf<String>()
        for (item in page.items) {
            val bookId = item.summary.identity.remoteBookId
            if (bookId !in traversal.favoriteTargets) continue
            if (item.recordId != null) traversal.observedFavoriteTargets += bookId
            else listedWithoutRecord += bookId
        }
        for (bookId in traversal.favoriteTargets) {
            if (bookId in traversal.observedFavoriteTargets) continue
            // A real listed record already proves presence, even on a row-uncertain partial page.
            val request = SourceProjectionJsonCodec.request(source, response.id, fields = mapOf(
                "bookId" to JsonPrimitive(bookId), "accountId" to (page.accountId?.let(::JsonPrimitive) ?: JsonNull)))
            val root = try {
                withReadVerification(response.context.takeIf { traversal.observation.readVerificationAllowed },
                    traversal.observation.lease, { admitList(traversal) }, listTraversal = traversal) {
                    call("parseFavoriteStateV1", response.raw, request).also {
                        SourceProjectionJsonCodec.failure(it, source, response.id)
                    }
                }
            } catch (failure: SourceProjectionException) {
                if (failure.code != SourceFailureCodeV1.INCOMPLETE) throw failure
                traversal.uncertainFavoriteAbsences += bookId
                continue
            }
            admitList(traversal)
            SourceSearchJsonCodec.run {
                root.exact("sourceId", "requestId", "bookId", "accountId", "observedPresent", "recordId", "complete")
                require(root.string("sourceId") == source && root.string("requestId") == response.id &&
                    root.string("bookId") == bookId && root.nullableString("accountId") == page.accountId)
                val present = root.getValue("observedPresent").let { value ->
                    if (value == JsonNull) null else requireNotNull((value as? JsonPrimitive)?.takeUnless { it.isString }?.booleanOrNull)
                }
                val record = root.nullableString("recordId")?.let { SourceProjectionJsonCodec.text(it, 1024, bytes = true) }
                val complete = root.boolean("complete")
                require(if (complete) present != null else present == null && record == null)
                require(present != false || record == null)
                if (bookId in listedWithoutRecord && complete && present == true && record == null) traversal.observedFavoriteTargets += bookId
                else if (bookId in listedWithoutRecord || present == true) traversal.uncertainFavoriteAbsences += bookId
                if (page.complete && complete && present == false && bookId !in traversal.uncertainFavoriteAbsences)
                    traversal.absentFavoriteTargets += bookId
            }
        }
    }

    suspend fun listPublication(traversal: SourceListTraversal, targetBookId: String? = null) = traversal.lock.withLock {
        try {
        val sufficient = if (targetBookId == null) traversal.complete else traversal.operation == "favorites.read" &&
            targetBookId in traversal.favoriteTargets &&
            (targetBookId in traversal.observedFavoriteTargets || targetBookId in traversal.absentFavoriteTargets)
        if (traversal.observation.client !== client || traversal.retired || traversal.renewalContext != null || !sufficient)
            throw SourceProjectionException(SourceFailureCodeV1.INCOMPLETE)
        SourceReadTrace.current()?.begin(SourceReadTrace.Stage.AUTHORITY_ADMISSION)
        admitList(traversal)
        SourceReadTrace.current()?.pass(SourceReadTrace.Stage.PUBLICATION_ADMISSION)
        } catch (cancelled: java.util.concurrent.CancellationException) { traversal.retired = true; throw cancelled }
    }
    // Unlike the client itself, this identity cannot retain host callbacks through a saved position.
    private val homeOwner = Any()

    suspend fun beginHome(lease: SourceReadLease, selectedFilters: Map<String, String>,
        continuation: SourceHomeContinuation? = null): SourceHomeTraversal {
        admit(lease)
        if (packageInfo.sourcePolicy?.home == null) throw SourceProjectionException(SourceFailureCodeV1.UNSUPPORTED)
        val selected = projection { SourceProjectionJsonCodec.selection(JsonObject(selectedFilters.mapValues { JsonPrimitive(it.value) })) }
        if (continuation != null && (continuation.renewalOnly || continuation.client !== homeOwner || continuation.authority != lease.authority ||
                continuation.selectedFilters != selected)) throw SourceProjectionException(SourceFailureCodeV1.CANCELLED)
        return SourceHomeTraversal(lease, homeOwner, selected,
            continuation?.retryBudget ?: sourceReadRetryBudgetFor(packageInfo.manifest.capabilities.network.requestTimeoutMs),
            continuation?.lock ?: kotlinx.coroutines.sync.Mutex()).also { traversal ->
            if (continuation != null) {
                traversal.cursor = continuation.cursor
                traversal.page = continuation.page
                traversal.cursors.addAll(continuation.cursors)
            }
        }
    }
    suspend fun homeContinuation(traversal: SourceHomeTraversal): SourceHomeContinuation = traversal.lock.withLock {
        if (traversal.client !== homeOwner || traversal.retired || traversal.complete)
            throw SourceProjectionException(SourceFailureCodeV1.CURSOR_EXPIRED)
        admit(traversal.lease)
        captureHomeContinuation(traversal)
    }

    private fun captureHomeContinuation(traversal: SourceHomeTraversal) = SourceHomeContinuation(homeOwner, traversal.lease.authority,
        java.util.Collections.unmodifiableMap(traversal.selectedFilters.toMap()), traversal.cursor,
        traversal.page, java.util.Collections.unmodifiableSet(traversal.cursors.toSet()), traversal.renewalContinuation != null,
        traversal.retryBudget, traversal.lock)

    suspend fun renewHome(lease: SourceReadLease, continuation: SourceHomeContinuation?,
        verification: SourceReadVerification): SourceHomeTraversal {
        admit(lease)
        if (packageInfo.sourcePolicy?.home == null) throw SourceProjectionException(SourceFailureCodeV1.UNSUPPORTED)
        if (lease.sourceId != source || lease.packageSha256 != packageInfo.packageSha256 ||
            lease.effectiveGrantFingerprint != packageInfo.effectiveGrantFingerprint) throw SourceProjectionException(SourceFailureCodeV1.CANCELLED)
        val (original, context) = verification.consumeHomeRenewal(continuation, lease)
        // Approval carries only the exact failed read and its remaining shared attempt allowance.
        return SourceHomeTraversal(lease, homeOwner, original.selectedFilters, original.retryBudget, original.lock).also { traversal ->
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
        projection(traversal.retryBudget) {
            if (traversal.client !== homeOwner || traversal.retired || traversal.complete) throw SourceProjectionException(SourceFailureCodeV1.INVALID_INPUT)
            admit(traversal.lease)
            val renewal = traversal.renewalContinuation
            if (renewal != null && (traversal.renewalAttempted || traversal.selectedFilters != renewal.selectedFilters || traversal.cursor != renewal.cursor ||
                traversal.page != renewal.page || traversal.cursors != renewal.cursors)) throw SourceProjectionException(SourceFailureCodeV1.CANCELLED)
            val id = attempt()
            val request = SourceProjectionJsonCodec.request(source, id, 2, mapOf("selectedFilters" to JsonObject(traversal.selectedFilters.mapValues { JsonPrimitive(it.value) }), "cursor" to (traversal.cursor?.let(::JsonPrimitive) ?: JsonNull)))
            // Exact verified continuation does not require a hidden default-filter bootstrap.
            val networkRequest = if (renewal != null) traversal.renewalContext?.request
                ?: throw SourceProjectionException(SourceFailureCodeV1.CANCELLED)
            else {
                val built = call("buildHomeRequestV2", null, request); SourceProjectionJsonCodec.failure(built, source, id)
                SourceSearchJsonCodec.admitNativeRead(built, origins)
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
            admit(traversal.lease)
            if (renewal != null) {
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
            projection(operation.retryBudget) {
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
                    val networkRequest = SourceSearchJsonCodec.admitNativeRead(built, origins)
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
                val page = get(request, false) { root, _ ->
                    SourceProjectionJsonCodec.forum(root, request, origins, limits, forumPolicy.pageVersion)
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
                    projection(operation.retryBudget) {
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
                            val request = SourceSearchJsonCodec.admitNativeRead(built, origins)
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
