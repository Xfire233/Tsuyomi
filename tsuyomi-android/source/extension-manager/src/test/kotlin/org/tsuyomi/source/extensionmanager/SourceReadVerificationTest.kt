/*
 * SPDX-FileCopyrightText: 2026 Tsuyomi Contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package org.tsuyomi.source.extensionmanager

import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.tsuyomi.core.network.*
import org.tsuyomi.shared.sourcecontract.*

class SourceReadVerificationTest {
    private val source = projectionSource
    private val packageSha256 = "a".repeat(64)
    private val fingerprint = "captured-grant"
    private val origin = HttpsOrigin("https://source.example")
    private val lease = SourceReadLease(source, packageSha256, fingerprint, 1, 1, "authority") {}
    private fun execution() = SourcePolicyReadExecution(projectionPackage().sourcePolicy)
    private fun context(method: NetworkMethod = NetworkMethod.GET): ProtectedSourceRequestContext {
        val rule = ProtectedSourceReadRule("detail.read", ProtectedSourceSurface(origin, listOf("book")), emptyList(), null, method = method)
        return ProtectedSourceRequestContext(rule, SourceNetworkRequest("https://source.example/book", method,
            decode = DecodeMode.UTF8, cache = NetworkCacheMode.NETWORK_ONLY), emptyList())
    }
    private suspend fun mint(context: ProtectedSourceRequestContext = context(), admission: suspend () -> Unit = {}): SourceReadVerification {
        try { withReadVerification(context, lease, admission, "book", null) { throw SourceProjectionException(SourceFailureCodeV1.VERIFICATION_REQUIRED) } }
        catch (failure: SourceProjectionException) { return requireNotNull(failure.readVerification) }
    }
    private suspend fun approve(capability: SourceReadVerification, raw: String = "Raw response") = capability.classifyPage(
        source, packageSha256, fingerprint, "https://source.example/book", raw, 1024, execution()) { _, operation, book, chapter ->
        assertEquals("detail", operation); assertEquals("book", book); assertNull(chapter)
    }

    @Test fun equivalentNativeLeaseCannotRenewRetiredOriginalAdmission() = runBlocking {
        val gateway = HostNetworkGateway(HostHttpTransport { throw AssertionError("Scope inspection fetched") })
        val client = Any()
        var originalLive = true
        val original = SourceReadLease(source, packageSha256, fingerprint, 1, 1, "authority") {
            if (!originalLive) throw SourceProjectionException(SourceFailureCodeV1.CANCELLED)
        }
        val equivalent = SourceReadLease(source, packageSha256, fingerprint, 1, 1, "authority") {}
        withSourceNativeReadOperation {
            val scope = requireNotNull(kotlinx.coroutines.currentCoroutineContext()[SourceNativeReadOperation])
            scope.responseSlot(client, original, gateway)
            scope.responseSlot(client, equivalent, gateway)
            originalLive = false
            try {
                scope.responseSlot(client, equivalent, gateway)
                fail("Equivalent replacement renewed retired logical operation")
            } catch (failure: SourceProjectionException) { assertEquals(SourceFailureCodeV1.CANCELLED, failure.code) }
        }
    }

    @Test fun browserEvidenceReachesTrustedClassifierVerbatimIncludingBodyCredentials() = runBlocking {
        val capability = mint()
        val raw = """{"auth":"body-private","Variables":{"formhash":"private","unknown":{"x":1}}}"""
        var calls = 0
        assertTrue(capability.classifyPage(source, packageSha256, fingerprint, "https://source.example/book", raw, 1024, execution()) { body, _, _, _ ->
            calls++; assertEquals(raw, body)
        })
        assertEquals(1, calls)
        assertFalse(capability.classifyPage(source, packageSha256, fingerprint, "https://source.example/other", raw, 1024, execution()) { _, _, _, _ -> fail("Wrong target") })
    }
    @Test fun originalPackageAndFinalAuthorityAdmissionStillFenceClassification() = runBlocking<Unit> {
        var live = true
        val capability = mint(admission = { if (!live) throw SourceProjectionException(SourceFailureCodeV1.CANCELLED) })
        assertThrows(SourceProjectionException::class.java) { runBlocking {
            capability.classifyPage(source, "b".repeat(64), fingerprint, "https://source.example/book", "Raw", 1024, execution()) { _, _, _, _ -> fail("Replacement package") }
        } }
        assertThrows(SourceProjectionException::class.java) { runBlocking {
            capability.classifyPage(source, packageSha256, fingerprint, "https://source.example/book", "Raw", 1024, execution()) { _, _, _, _ -> live = false }
        } }
    }
    @Test fun postReadChallengeCannotBeClassifiedOrReplayedAsGet() = runBlocking<Unit> {
        val capability = mint(context(NetworkMethod.POST))
        assertEquals(NetworkMethod.POST, capability.method); assertFalse(capability.automaticResumeAllowed)
        assertFalse(approve(capability))
        assertThrows(SourceProjectionException::class.java) { runBlocking { capability.withRetryBudget(source, packageSha256, fingerprint, {}) { fail("POST replay") } } }
    }
    @Test fun classifiedRetryAdmitsNewOwnerAndConstrainsOnlyFirstActualRead() = runBlocking<Unit> {
        val original = context(); val capability = mint(original)
        assertTrue(approve(capability))
        var admissions = 0
        capability.withRetryBudget(source, packageSha256, fingerprint, { admissions++ }) {
            transientRead(original.request, admission = {}) { Unit }
            transientRead(original.request.copy(url = "https://source.example/next"), admission = {}) { Unit }
        }
        assertTrue(admissions > 0)
        assertThrows(SourceProjectionException::class.java) { runBlocking { capability.withRetryBudget(source, packageSha256, fingerprint, {}) {} } }
    }
    @Test fun classifiedRetryRejectsReplayedPrerequisiteBeforeExactOriginatingRead() = runBlocking<Unit> {
        val capability = mint(); assertTrue(approve(capability))
        assertThrows(SourceProjectionException::class.java) { runBlocking {
            capability.withRetryBudget(source, packageSha256, fingerprint, {}) {
                transientRead(context().request.copy(url = "https://source.example/account"), admission = {}) { fail("Unrelated prerequisite") }
            }
        } }
    }
    @Test fun nativeAndVerifiedContinuationShareOnlyOneTransientAttempt() = runBlocking {
        val budget = SourceReadRetryBudget(); var calls = 0
        withSourceReadRetryBudget(budget) {
            transientRead(context().request, admission = {}) { if (++calls == 1) throw HostNetworkException(HostNetworkError.TRANSPORT) }
        }
        assertEquals(2, calls)
        val capability = withSourceReadRetryBudget(budget) { mint() }
        assertTrue(approve(capability))
        assertThrows(HostNetworkException::class.java) { runBlocking {
            capability.withRetryBudget(source, packageSha256, fingerprint, {}) {
                transientRead(context().request, admission = {}) { calls++; throw HostNetworkException(HostNetworkError.TIMEOUT) }
            }
        } }
        assertEquals(3, calls)
    }
    @Test fun exhaustedActiveDeadlineDoesNotStartAnotherRead() = runBlocking {
        val budget = SourceReadRetryBudget(); budget.charge(120_000_000_000)
        val failure = assertThrows(SourceProjectionException::class.java) { runBlocking { withSourceReadRetryBudget(budget) { fail("Expired read") } } }
        assertEquals(SourceFailureCodeV1.CAPPED, failure.code)
    }
    @Test fun retryBudgetScalesForSixtySecondManifestAndTranslatesOwnExpiryToTimeout() {
        assertEquals(120_000L, sourceReadRetryBudgetFor(15_000).remainingMillis())
        assertEquals(135_000L, sourceReadRetryBudgetFor(60_000).remainingMillis())
        val shortBudget = SourceReadRetryBudget(totalMillis = 50L)
        val failure = assertThrows(HostNetworkException::class.java) {
            runBlocking { withSourceReadRetryBudget(shortBudget) { kotlinx.coroutines.delay(500L) } }
        }
        assertEquals(HostNetworkError.TIMEOUT, failure.error)
    }
    @Test fun transientReadRetriesOnceOnCloudflareTransientGetStatus() = runBlocking {
        val budget = SourceReadRetryBudget()
        val getRequest = context().request.copy(method = NetworkMethod.GET)
        var calls = 0
        val response = withSourceReadRetryBudget(budget) {
            transientRead(getRequest, admission = {}) {
                val status = if (++calls == 1) 520 else 200
                SourceNetworkResponse(status, getRequest.url, emptyMap(), "ok", null, DecodeMode.AUTO, NetworkCacheState.BYPASSED, "diag-retry-$calls")
            }
        }
        assertEquals(2, calls)
        assertEquals(200, response.status)
    }
    @Test fun sourceClassifierOwnsSiteFailureVerdict() = runBlocking {
        val capability = mint()
        val failure = assertThrows(SourceProjectionException::class.java) { runBlocking {
            capability.classifyPage(source, packageSha256, fingerprint, "https://source.example/book", "<html>Site challenge</html>", 1024, execution()) { _, _, _, _ ->
                throw SourceProjectionException(SourceFailureCodeV1.VERIFICATION_REQUIRED)
            }
        } }
        assertEquals(SourceFailureCodeV1.VERIFICATION_REQUIRED, failure.code)
    }
}
