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

internal class SourceFavoriteWriteExecution(
    private val packageInfo: VerifiedHxpPackage,
    private val native: SourceFavoriteNativePolicy,
    private val admit: suspend (SourceFavoriteWriteLease) -> Unit,
    private val call: suspend (String, SourceNetworkResponse?, JsonObject) -> JsonObject,
    private val now: () -> Long = System::nanoTime,
    private val deadlineMillis: Long = 120_000,
) {
    init { require(deadlineMillis in 1..120_000) }
    private data class Proof(val present: Boolean?, val record: String?, val complete: Boolean)

    suspend fun execute(book: BookIdentity.Remote, desiredPresent: Boolean, token: SourceFavoriteActionToken,
        gateway: HostNetworkGateway, grant: SourceNetworkGrant): SourceFavoriteWriteResult {
        val lease = token.lease
        val operationContext = currentCoroutineContext()
        val startedNanos = now()
        var accepted = false
        var result: SourceFavoriteWriteResult? = null
        var secrets: NativeFavoriteSecrets? = null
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
            result = withTimeout(deadlineMillis) {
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
                sequence.preflight?.let { preflight ->
                    val response = native.request(session, preflight.request, lease, bound, admission = ::admission)
                    admission()
                    secrets = NativeFavoriteSecrets.extract(preflight.response, response, lease, bound, now)
                }
                stage = "mutation"
                admission()
                native.request(session, sequence.mutate, lease, bound, secrets, ::admission) {
                    admission()
                    token.accept { accepted = true }
                    admission()
                }
                secrets?.destroy(); secrets = null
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
            }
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
            secrets?.destroy()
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
        var record: String? = null
        var found = false
        for (page in 1..1000) {
            admission()
            val id = UUID.randomUUID().toString()
            val request = SourceProjectionJsonCodec.request(lease.sourceId, id, fields = mapOf("bookId" to JsonPrimitive(lease.bookId), "accountId" to JsonPrimitive(lease.accountId)))
            val rawResponse = native.request(session, rule, lease, inputs + mapOf(SourcePolicyBindingName.PAGE to page.toString(), SourcePolicyBindingName.CURSOR to cursor), admission = admission)
            admission()
            val response = SourceProjectionJsonCodec.safeView(rule, rawResponse)
            admission()
            val proof = proof(call("parseFavoriteStateV1", response, request), lease, id)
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
            require(list.complete || list.items.isNotEmpty())
            if (!paged) require(list.complete && proof.complete)
            list.items.singleOrNull { it.summary.identity.remoteBookId == lease.bookId }?.let { found = true; record = it.recordId }
            if (!list.complete) require(!proof.complete)
            if (proof.complete) require(proof.present == found && proof.record == record)
            books.addAll(pageBooks); records.addAll(pageRecords)
            if (list.complete) return Proof(found, record, true)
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
    private fun requireComplete(proof: Proof) {
        if (!proof.complete || proof.present == null) throw SourceProjectionException(SourceFailureCodeV1.INCOMPLETE)
    }
}
