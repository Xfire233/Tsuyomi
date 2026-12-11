/*
 * SPDX-FileCopyrightText: 2026 Tsuyomi Contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package org.tsuyomi.source.extensionmanager

import java.util.UUID
import java.util.concurrent.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.isActive
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.serialization.json.*
import org.tsuyomi.core.network.HostNetworkException
import org.tsuyomi.core.network.HostNetworkGateway
import org.tsuyomi.core.network.ProtectedSourceTransaction
import org.tsuyomi.core.network.SourceNetworkGrant
import org.tsuyomi.shared.model.BookIdentity
import org.tsuyomi.shared.sourcecontract.SourceNetworkResponse
import org.tsuyomi.source.extensionmanager.SourceSearchJsonCodec.boolean
import org.tsuyomi.source.extensionmanager.SourceSearchJsonCodec.exact
import org.tsuyomi.source.extensionmanager.SourceSearchJsonCodec.nullableString
import org.tsuyomi.source.extensionmanager.SourceSearchJsonCodec.string
import org.tsuyomi.source.extensionmanager.SourceSearchJsonCodec.shape

internal class SourceFavoriteWriteExecution(
    private val packageInfo: VerifiedHxpPackage,
    private val native: SourceFavoriteNativePolicy,
    private val admit: suspend (SourceFavoriteWriteLease) -> Unit,
    private val call: suspend (String, SourceNetworkResponse?, JsonObject) -> JsonObject,
    private val now: () -> Long = System::nanoTime,
    private val deadlineMillis: Long = 120_000,
) {
    init { require(deadlineMillis in 1..120_000) }
    private data class Proof(val present: Boolean?, val record: String?, val complete: Boolean, val response: SourceNetworkResponse? = null)

    suspend fun execute(book: BookIdentity.Remote, desiredPresent: Boolean, token: SourceFavoriteActionToken,
        gateway: HostNetworkGateway, grant: SourceNetworkGrant): SourceFavoriteWriteResult {
        val lease = token.lease
        val operationContext = currentCoroutineContext()
        val startedNanos = now()
        var accepted = false
        var result: SourceFavoriteWriteResult? = null
        var stage = "state"
        val cookieCustody = if (packageInfo.sourcePolicy?.favorites?.writeIdentity != null) lease.nativeCookieCustody else null
        suspend fun admission() {
            currentCoroutineContext().ensureActive()
            cookieCustody?.admit()
            if (now() - startedNanos >= deadlineMillis * 1_000_000L) throw SourceProjectionException(SourceFailureCodeV1.CAPPED)
            if (book.sourceId != lease.sourceId || book.remoteBookId != lease.bookId || desiredPresent != lease.desiredPresent ||
                lease.sourceId != packageInfo.manifest.sourceId.value || lease.packageSha256 != packageInfo.packageSha256 ||
                lease.packageVersion != packageInfo.manifest.version.original || lease.effectiveGrantFingerprint != packageInfo.effectiveGrantFingerprint ||
                packageInfo.publisherIdentity !is HxpPublisherIdentity.Signed) throw SourceProjectionException(SourceFailureCodeV1.CANCELLED)
            admit(lease)
            cookieCustody?.admit()
            currentCoroutineContext().ensureActive()
            if (now() - startedNanos >= deadlineMillis * 1_000_000L) throw SourceProjectionException(SourceFailureCodeV1.CAPPED)
        }
        val inputs = mapOf(SourcePolicyBindingName.BOOK_ID to lease.bookId, SourcePolicyBindingName.ACCOUNT_ID to lease.accountId,
            SourcePolicyBindingName.ACTION to if (desiredPresent) "add" else "remove")
        try {
            result = withSourceReadRetryBudget { withTimeout(deadlineMillis) {
            if (packageInfo.publisherIdentity !is HxpPublisherIdentity.Signed) throw SourceProjectionException(SourceFailureCodeV1.CANCELLED)
            if (!gateway.hasNativeSingleHandoffTransport) throw SourceProjectionException(SourceFailureCodeV1.UNSUPPORTED)
            if (packageInfo.sourcePolicy?.favorites?.writeIdentity != null && cookieCustody == null)
                throw SourceProjectionException(SourceFailureCodeV1.CANCELLED)
            admission()
            // Inert unsigned declarations never claim a native action. Every denied invocation is
            // terminal through retirement settlement; accepted actions remain one-use.
            token.claim()
            val favorites = packageInfo.sourcePolicy?.favorites ?: throw SourceProjectionException(SourceFailureCodeV1.UNSUPPORTED)
            if (favorites.writeIdentity == null && lease.accountId == null) throw SourceProjectionException(SourceFailureCodeV1.MALFORMED)
            val sequence = (if (desiredPresent) favorites.add else favorites.remove) ?: throw SourceProjectionException(SourceFailureCodeV1.UNSUPPORTED)
            val outcome = gateway.protectedTransaction(grant, ::admission, cookieCustody) { session ->
                val before = state(session, sequence.stateRead, lease, inputs, ::admission)
                requireComplete(before)
                admission()
                if (before.present == desiredPresent) return@protectedTransaction SourceFavoriteWriteResult.Confirmed(lease, false, ::admission)
                val bound = inputs + (SourcePolicyBindingName.RECORD_ID to before.record)
                stage = "preflight"
                val response = sequence.preflight?.let { preflight ->
                    native.request(session, preflight.request, lease, bound, admission = ::admission)
                } ?: requireNotNull(before.response)
                admission()
                val id = UUID.randomUUID().toString()
                val builderInput = SourceProjectionJsonCodec.request(lease.sourceId, id, fields = mapOf(
                    "bookId" to JsonPrimitive(lease.bookId), "accountId" to JsonPrimitive(lease.accountId),
                    "action" to JsonPrimitive(if (desiredPresent) "add" else "remove"), "recordId" to (before.record?.let(::JsonPrimitive) ?: JsonNull),
                    "current" to buildJsonObject { put("observedPresent", requireNotNull(before.present)); put("recordId", before.record?.let(::JsonPrimitive) ?: JsonNull); put("complete", true) }))
                val built = call("buildFavoriteMutationV1", SourceProjectionJsonCodec.rawResponse(response), builderInput)
                SourceProjectionJsonCodec.failure(built, lease.sourceId, id)
                built.exact("schemaVersion", "sourceId", "requestId", "bookId", "accountId", "action", "request")
                SourceProjectionJsonCodec.identity(built, lease.sourceId, id, 1)
                require(built.string("bookId") == lease.bookId && built.nullableString("accountId") == lease.accountId &&
                    built.string("action") == if (desiredPresent) "add" else "remove")
                stage = "mutation"
                admission()
                native.mutate(session, sequence.mutate, mutationRequest(built.getValue("request").jsonObject), ::admission) {
                    admission()
                    token.accept { accepted = true }
                    admission()
                }
                stage = "verify"
                // Independent fresh traversal, request IDs and observations. Mutation status is NOT proof.
                admission()
                val after = state(session, sequence.verifyRead, lease, inputs, ::admission)
                requireComplete(after)
                admission()
                if (after.present != desiredPresent) SourceFavoriteWriteResult.Unresolved(lease, SourceFavoriteUnresolvedReason.CONTRADICTORY_READBACK)
                else SourceFavoriteWriteResult.Confirmed(lease, true, ::admission)
            }
            admission()
            outcome
            } }
        } catch (cancelled: CancellationException) {
            val timedOut = cancelled is TimeoutCancellationException && operationContext.isActive
            if (!accepted) {
                if (timedOut) throw SourceProjectionException(SourceFailureCodeV1.CAPPED)
                throw cancelled
            }
            result = SourceFavoriteWriteResult.Unresolved(lease, if (timedOut) SourceFavoriteUnresolvedReason.TRANSPORT_UNCERTAIN else SourceFavoriteUnresolvedReason.CANCELLED_AFTER_ACCEPT)
        } catch (error: Exception) {
            if (!accepted) {
                if (error is SourceProjectionException || error is HostNetworkException) throw error
                throw SourceProjectionException(SourceFailureCodeV1.MALFORMED)
            }
            val reason = when {
                error is HostNetworkException -> SourceFavoriteUnresolvedReason.TRANSPORT_UNCERTAIN
                error is SourceProjectionException && error.code == SourceFailureCodeV1.CANCELLED -> SourceFavoriteUnresolvedReason.IDENTITY_CHANGED
                error is SourceProjectionException && error.code == SourceFailureCodeV1.CAPPED -> SourceFavoriteUnresolvedReason.TRANSPORT_UNCERTAIN
                stage == "verify" -> SourceFavoriteUnresolvedReason.STATE_UNPROVED
                else -> SourceFavoriteUnresolvedReason.TRANSPORT_UNCERTAIN
            }
            result = SourceFavoriteWriteResult.Unresolved(lease, reason)
        } finally {
            // Retired authority cannot prevent captured-identity ledger settlement after acceptance.
            withContext(NonCancellable) {
                if (accepted && !operationContext.isActive) result = SourceFavoriteWriteResult.Unresolved(lease, SourceFavoriteUnresolvedReason.CANCELLED_AFTER_ACCEPT)
                if (accepted && result == null) result = SourceFavoriteWriteResult.Unresolved(lease, SourceFavoriteUnresolvedReason.TRANSPORT_UNCERTAIN)
                token.settle(result)
            }
        }
        return requireNotNull(result)
    }

    private suspend fun state(session: ProtectedSourceTransaction, rule: SourcePolicyRequest, lease: SourceFavoriteWriteLease,
        inputs: Map<SourcePolicyBindingName, String?>, admission: suspend () -> Unit): Proof {
        val paged = (listOfNotNull(rule.destination, rule.referrer) + rule.redirects).flatMap { it.path + it.query.map { field -> field.value } }
            .flatMap { if (it is SourcePolicyValue.Template) it.parts else listOf(it) }
            .filterIsInstance<SourcePolicyValue.Binding>().any { it.name == SourcePolicyBindingName.PAGE || it.name == SourcePolicyBindingName.CURSOR }
        val books = mutableSetOf<String>()
        val records = mutableSetOf<String>()
        val cursors = mutableSetOf<String>()
        var cursor: String? = null
        var absenceUnproved = false
        for (page in 1..1000) {
            admission()
            val id = UUID.randomUUID().toString()
            val request = SourceProjectionJsonCodec.request(lease.sourceId, id, fields = mapOf("bookId" to JsonPrimitive(lease.bookId), "accountId" to JsonPrimitive(lease.accountId)))
            val rawResponse = native.request(session, rule, lease, inputs + mapOf(SourcePolicyBindingName.PAGE to page.toString(), SourcePolicyBindingName.CURSOR to cursor), admission = admission)
            admission()
            val response = SourceProjectionJsonCodec.rawResponse(rawResponse)
            admission()
            val proof = try {
                proof(call("parseFavoriteStateV1", response, request), lease, id)
            } catch (failure: SourceProjectionException) {
                if (failure.code != SourceFailureCodeV1.INCOMPLETE) throw failure
                // A malformed row prevents absence proof, not a positive on this or a later page.
                absenceUnproved = true
                null
            }
            admission()
            // EVERY exact state response, including a nonpaged index, proves authentication and
            // target-list identity. An unrelated account GET or page-local absence grants nothing.
            val accountRequest = SourceProjectionJsonCodec.request(lease.sourceId, id)
            val account = SourceProjectionJsonCodec.account(call("parseAccountV1", response, accountRequest), lease.sourceId, id)
            admission()
            require(account.first == "authenticated" && account.second == lease.accountId)
            val listRequest = SourceProjectionJsonCodec.request(lease.sourceId, id, fields = mapOf("cursor" to (cursor?.let(::JsonPrimitive) ?: JsonNull)))
            val list = SourceProjectionJsonCodec.favorites(call("parseFavoritesPageV1", response, listRequest), lease.sourceId, id,
                lease.accountId, cursor, packageInfo.manifest.capabilities.network.origins)
            admission()
            require(list.accountId == lease.accountId)
            val pageBooks = list.items.map { it.summary.identity.remoteBookId }
            val pageRecords = list.items.mapNotNull { it.recordId }
            require(pageBooks.none { it in books } && pageRecords.none { it in records } && pageRecords.size == pageRecords.toSet().size)
            val target = list.items.singleOrNull { it.summary.identity.remoteBookId == lease.bookId }
            if (target != null) {
                if (proof?.complete == true) require(proof.present == true && proof.record == target.recordId)
                if (target.recordId == null && proof?.complete != true) throw SourceProjectionException(SourceFailureCodeV1.INCOMPLETE)
                return Proof(true, target.recordId, true, response)
            }
            if (proof?.complete == true) require(list.complete && proof.present == false && proof.record == null)
            if (list.complete) {
                if (absenceUnproved) throw SourceProjectionException(SourceFailureCodeV1.INCOMPLETE)
                return Proof(false, null, true, response)
            }
            require(paged)
            books.addAll(pageBooks); records.addAll(pageRecords)
            val next = requireNotNull(list.nextCursor)
            require(cursors.add(next)); cursor = next
        }
        throw SourceProjectionException(SourceFailureCodeV1.CAPPED)
    }

    private fun proof(root: JsonObject, lease: SourceFavoriteWriteLease, id: String): Proof {
        SourceProjectionJsonCodec.failure(root, lease.sourceId, id)
        root.exact("sourceId", "requestId", "bookId", "accountId", "observedPresent", "recordId", "complete")
        require(root.string("sourceId") == lease.sourceId && root.string("requestId") == id && root.string("bookId") == lease.bookId && root.nullableString("accountId") == lease.accountId)
        val present = root.getValue("observedPresent").let { if (it == JsonNull) null else requireNotNull((it as? JsonPrimitive)?.takeUnless { value -> value.isString }?.booleanOrNull) }
        val record = root.nullableString("recordId")?.let { SourceProjectionJsonCodec.text(it, 1024, bytes = true) }
        val complete = root.boolean("complete")
        require(if (complete) present != null else present == null && record == null)
        require(present != false || record == null)
        return Proof(present, record, complete)
    }
    private fun mutationRequest(root: JsonObject): org.tsuyomi.shared.sourcecontract.SourceNetworkRequest {
        root.shape(setOf("url", "method", "decode", "cache"), setOf("headers", "form", "utf8Body", "semanticCacheKey", "referrerUrl", "query", "queryEncoding"))
        for (name in listOf("url", "method", "decode", "cache")) root.string(name)
        for (name in listOf("utf8Body", "semanticCacheKey", "referrerUrl", "queryEncoding")) root[name]?.let { if (it != JsonNull) root.string(name) }
        for (name in listOf("headers", "form")) root[name]?.let { value -> if (value != JsonNull) value.jsonObject.values.forEach { require(it is JsonPrimitive && it.isString) } }
        root["query"]?.let { value -> if (value != JsonNull) value.jsonArray.forEach { item ->
            item.jsonObject.let { it.exact("name", "value"); it.string("name"); it.string("value") }
        } }
        return parseRequest(root)
    }
    private fun requireComplete(proof: Proof) {
        if (!proof.complete || proof.present == null) throw SourceProjectionException(SourceFailureCodeV1.INCOMPLETE)
    }
}
