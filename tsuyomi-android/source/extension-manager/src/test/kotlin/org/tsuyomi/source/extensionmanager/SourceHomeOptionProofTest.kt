/*
 * SPDX-FileCopyrightText: 2026 Tsuyomi Contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package org.tsuyomi.source.extensionmanager

import java.io.File
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test
import org.tsuyomi.shared.sourcecontract.*

/** Exercises the actual SDK gate before producer invocation, with authenticated offline route fixtures. */
class SourceHomeOptionProofTest {
    private class Harness {
        val packageInfo: VerifiedHxpPackage
        val lease: SourceReadLease
        var live = true
        var producerCalls = 0
        var transports = 0
        var duplicateFilter = false
        var wrongDefault = false
        var wrongFinalUrl = false
        var wrongBuilder = false
        var rejectSelectedBuilder = false
        var builderCalls = 0
        var dependentSort = false
        var pagedHome = false
        var verificationRequired = false
        var typeOptions = listOf("0", "1")
        var sortOptionsByType: Map<String, List<String>> = emptyMap()
        val requestedUrls = mutableListOf<String>()
        val transportedLeases = mutableListOf<SourceReadLease>()
        var resetRelations: Map<String, List<String>> = emptyMap()
        val policyExecution: SourcePolicyReadExecution
        val execution: SourceProjectionExecution
        init {
            val path = "tsuyomi-protocol/fixtures/source/policy-cases.json"
            val file = generateSequence(File(System.getProperty("user.dir"))) { it.parentFile }.map { File(it, path) }.first { it.isFile }
            val policy = Json.parseToJsonElement(file.readText()).jsonObject.getValue("cases").jsonArray
                .first { it.jsonObject.getValue("name").jsonPrimitive.content == "esj-decorated-native-reading" }.jsonObject.getValue("value").jsonObject
            packageInfo = projectionPackage(policy)
            lease = captured()
            policyExecution = SourcePolicyReadExecution(packageInfo.sourcePolicy)
            execution = SourceProjectionExecution(packageInfo, projectionOrigins, policyExecution, Any(),
                admit = { it.admission() }, call = { function, response, request ->
                    producerCalls++
                    val selected = request.getValue("selectedFilters").jsonObject
                    if (function == "buildHomeRequestV2") {
                        assertNull(response)
                        builderCalls++
                        if (rejectSelectedBuilder && selected.any { (id, value) ->
                            value.jsonPrimitive.content != policyExecution.homeFilterDefaults[id]
                        }) throw SourceProjectionException(SourceFailureCodeV1.INVALID_INPUT)
                        val type = selected["type"]?.jsonPrimitive?.content ?: "0"
                        val sort = selected["sort"]?.jsonPrimitive?.content ?: "1"
                        val tag = selected["tag"]?.jsonPrimitive?.content ?: "all"
                        val page = request["cursor"]?.takeUnless { it == JsonNull }?.jsonPrimitive?.content ?: "1"
                        val path = if (tag == "all") "/list-$type$sort/$page.html" else "/tags-$type$sort/%E7%95%B0%E4%B8%96%E7%95%8C/$page.html"
                        projectionRoot("""{"url":"https://source.example${if (wrongBuilder) "/arbitrary" else path}","method":"GET","headers":{"Accept":"text/html,application/xhtml+xml"},"decode":"auto","cache":"network-only","referrerUrl":"https://source.example/"}""")
                    } else {
                        assertEquals("parseHomeV2", function); assertNotNull(response)
                        if (verificationRequired) throw SourceProjectionException(SourceFailureCodeV1.VERIFICATION_REQUIRED)
                        val type = selected["type"]?.jsonPrimitive?.content ?: "0"
                        val next = if (pagedHome && request["cursor"] == JsonNull) "2" else null
                        val filters = listOf(
                            filter("type", "0", typeOptions),
                            filter("sort", if (wrongDefault) "2" else "1", sortOptionsByType[type] ?: listOf("1", "2")),
                            filter("tag", "all", listOf("all", "tag-0")),
                        ).let { if (duplicateFilter) it + it.first() else it }
                        JsonObject(SourceProjectionJsonCodec.request(projectionSource, request.getValue("requestId").jsonPrimitive.content, 2) + mapOf(
                            "title" to JsonPrimitive("Offline Home"), "filters" to JsonArray(filters), "selectedFilters" to selected,
                            "sections" to JsonArray(emptyList()), "features" to JsonArray(emptyList()), "tagReferences" to JsonArray(emptyList()),
                            "nextCursor" to (next?.let(::JsonPrimitive) ?: JsonNull), "complete" to JsonPrimitive(next == null)))
                    }
                }, network = { captured, request, context, custody ->
                    assertNull(custody)
                    captured.admission(); assertNotNull(context); assertEquals(context!!.request, request)
                    transports++
                    requestedUrls.add(request.url)
                    transportedLeases.add(captured)
                    projectionResponse(if (wrongFinalUrl) "https://source.example/list-99/1.html" else request.url)
                }, captureCookieCustody = { error("Home option operations do not capture favorite cookie custody") })
        }
        fun captured(packageSha: String = packageInfo.packageSha256, grant: String = requireNotNull(packageInfo.effectiveGrantFingerprint),
            revision: Long = 1, generation: Long = 1, hmac: String = "private-keyed-authority", operationCurrent: () -> Boolean = { true },
            sourceId: String = projectionSource) =
            SourceReadLease(sourceId, packageSha, grant, revision, generation, hmac) {
                if (!live || !operationCurrent()) throw SourceProjectionException(SourceFailureCodeV1.CANCELLED)
            }
        private fun filter(id: String, default: String, options: List<String>) = JsonObject(mapOf(
            "id" to JsonPrimitive(id), "label" to JsonPrimitive(id), "defaultValue" to JsonPrimitive(default),
            "options" to JsonArray(options.map { JsonObject(mapOf("value" to JsonPrimitive(it), "label" to JsonPrimitive(it))) })) +
            ((resetRelations[id] ?: if (dependentSort && id == "type") listOf("sort") else null)?.let {
                mapOf("resetFilters" to JsonArray(it.map(::JsonPrimitive)))
            } ?: emptyMap()))
        suspend fun bootstrap() = execution.home(execution.beginHome(lease, emptyMap()))
        suspend fun pausedAppend(lease: SourceReadLease = this.lease, selected: Map<String, String> = mapOf("type" to "1", "sort" to "2")):
            Pair<SourceHomeContinuation, SourceReadVerification> {
            pagedHome = true
            execution.home(execution.beginHome(lease, emptyMap()))
            val traversal = execution.beginHome(lease, selected)
            execution.home(traversal)
            val continuation = execution.homeContinuation(traversal)
            return continuation to challenge(traversal)
        }
        suspend fun challenge(traversal: SourceHomeTraversal): SourceReadVerification {
            verificationRequired = true
            try {
                execution.home(traversal)
                error("Expected actual Home parser verification failure")
            } catch (failure: SourceProjectionException) {
                assertEquals(SourceFailureCodeV1.VERIFICATION_REQUIRED, failure.code)
                return requireNotNull(failure.readVerification)
            } finally { verificationRequired = false }
        }
        suspend fun approve(verification: SourceReadVerification, classified: () -> Unit = {}) {
            val grant = requireNotNull(packageInfo.effectiveGrantFingerprint)
            val url = verification.requestUrl(projectionSource, packageInfo.packageSha256, grant)
            assertTrue(verification.classifyPage(projectionSource, packageInfo.packageSha256, grant, url,
                "<html>Exact renewed Home page</html>", 1024, policyExecution) { _, operation, book, chapter ->
                assertEquals("home", operation); assertNull(book); assertNull(chapter)
                classified()
            })
        }
    }
    private suspend fun rejected(code: SourceFailureCodeV1, block: suspend () -> Unit) {
        try { block(); fail("Expected native finite option admission failure") }
        catch (error: SourceProjectionException) { assertEquals(code, error.code) }
    }

    @Test fun firstNondefaultAndUnknownSelectionsNeverReachJsButExactDefaultBootstrapMintsUsableProof(): Unit = runBlocking {
        val harness = Harness()
        rejected(SourceFailureCodeV1.INVALID_INPUT) { harness.execution.beginHome(harness.lease, mapOf("type" to "1")) }
        rejected(SourceFailureCodeV1.INVALID_INPUT) { harness.execution.beginHome(harness.lease, mapOf("unknown" to "0")) }
        assertEquals(0, harness.producerCalls); assertEquals(0, harness.transports)
        val first = harness.bootstrap()
        assertTrue(first.selectedFilters.isEmpty()); assertEquals(1, harness.transports)
        val selected = mapOf("type" to "1", "sort" to "2", "tag" to "tag-0")
        val traversal = harness.execution.beginHome(harness.lease, selected)
        val page = harness.execution.home(traversal)
        assertEquals(selected, page.selectedFilters); assertEquals(2, harness.transports)
        assertThrows(UnsupportedOperationException::class.java) { (traversal.optionEvidence!!.options as MutableMap<String, Set<String>>).clear() }
        assertThrows(UnsupportedOperationException::class.java) { (traversal.optionEvidence!!.options.getValue("type") as MutableSet<String>).clear() }
    }

    @Test fun explicitSignedDefaultsNeedNoPriorPageAndColdSavedInvalidOptionsFailWithoutSelectedGet() = runBlocking {
        val harness = Harness()
        val defaults = mapOf("type" to "0", "sort" to "1", "tag" to "all")
        assertEquals(defaults, harness.execution.home(harness.execution.beginHome(harness.lease, defaults)).selectedFilters)
        val calls = harness.producerCalls
        rejected(SourceFailureCodeV1.INVALID_INPUT) { harness.execution.beginHome(harness.lease, mapOf("type" to "999")) }
        assertEquals(calls, harness.producerCalls); assertEquals(1, harness.transports)
        val coldOwner = Harness()
        rejected(SourceFailureCodeV1.INVALID_INPUT) { coldOwner.execution.beginHome(coldOwner.lease, mapOf("type" to "1")) }
        assertEquals(0, coldOwner.producerCalls)
    }

    @Test fun replacementLeaseReusesStableOptionsWithoutReadmittingRetiredOperation(): Unit = runBlocking {
        val harness = Harness()
        var oldOperationCurrent = true
        val oldLease = harness.captured(operationCurrent = { oldOperationCurrent })
        val defaults = mapOf("type" to "0", "sort" to "1", "tag" to "all")
        val initial = harness.execution.home(harness.execution.beginHome(oldLease, defaults))
        assertEquals(defaults, initial.selectedFilters)
        assertEquals(1, harness.transports)
        val selected = mapOf("type" to "1", "sort" to "2", "tag" to "tag-0")
        val oldTraversal = harness.execution.beginHome(oldLease, selected)

        // Only this operation fence retires; client/package/grant/credentials/owner stay current.
        oldOperationCurrent = false
        val freshLease = harness.captured()
        assertTrue(oldLease.sameAuthority(freshLease))
        val beforeReplacement = harness.producerCalls
        val replacement = harness.execution.beginHome(freshLease, selected)
        assertEquals(beforeReplacement, harness.producerCalls)
        val refreshed = harness.execution.home(replacement)
        assertEquals(selected, refreshed.selectedFilters)
        assertEquals(2, harness.transports)

        val afterReplacement = harness.producerCalls
        rejected(SourceFailureCodeV1.CANCELLED) { harness.execution.home(oldTraversal) }
        rejected(SourceFailureCodeV1.CANCELLED) { harness.execution.beginHome(oldLease, selected) }
        assertEquals(afterReplacement, harness.producerCalls)
        assertEquals(2, harness.transports)
    }

    @Test fun homeContinuationRejectsForeignAuthorityAndClientEvenForDefaultSelections(): Unit = runBlocking {
        for (selected in listOf(emptyMap(), mapOf("type" to "0", "sort" to "1", "tag" to "all"))) {
            val harness = Harness(); harness.pagedHome = true
            val traversal = harness.execution.beginHome(harness.lease, selected)
            assertFalse(harness.execution.home(traversal).complete)
            val continuation = harness.execution.homeContinuation(traversal)
            val before = harness.producerCalls
            val transports = harness.transports
            val foreign = listOf(harness.captured(revision = 2), harness.captured(hmac = "replacement-credential"),
                harness.captured(generation = 2), harness.captured(sourceId = "org.tsuyomi.other"),
                harness.captured(packageSha = "b".repeat(64)), harness.captured(grant = "replacement-grant"))
            for (lease in foreign) rejected(SourceFailureCodeV1.CANCELLED) {
                harness.execution.beginHome(lease, selected, continuation)
            }
            rejected(SourceFailureCodeV1.CANCELLED) {
                harness.execution.beginHome(harness.lease, selected + ("sort" to "2"), continuation)
            }
            assertEquals(before, harness.producerCalls); assertEquals(transports, harness.transports)

            val otherClient = Harness()
            assertTrue(harness.lease.sameAuthority(otherClient.lease))
            rejected(SourceFailureCodeV1.CANCELLED) {
                otherClient.execution.beginHome(otherClient.lease, selected, continuation)
            }
            assertEquals(0, otherClient.producerCalls); assertEquals(0, otherClient.transports)
        }
    }

    @Test fun homeContinuationReplacementAdmitsOnlyCurrentSameAuthorityOperation(): Unit = runBlocking {
        for (selected in listOf(emptyMap(), mapOf("type" to "1", "sort" to "2"))) {
            val harness = Harness(); harness.pagedHome = true
            var originalCurrent = true
            var originalAdmissions = 0
            val original = harness.captured(operationCurrent = { originalAdmissions++; originalCurrent })
            harness.execution.home(harness.execution.beginHome(original, emptyMap()))
            val traversal = harness.execution.beginHome(original, selected)
            harness.execution.home(traversal)
            val continuation = harness.execution.homeContinuation(traversal)
            originalCurrent = false
            val retiredAdmissions = originalAdmissions
            var currentAdmissions = 0
            val current = harness.captured(operationCurrent = { currentAdmissions++; true })
            assertTrue(original.sameAuthority(current))
            val before = harness.producerCalls
            val transports = harness.transports

            val resumed = harness.execution.beginHome(current, selected, continuation)
            assertEquals(before, harness.producerCalls); assertEquals(transports, harness.transports)
            assertTrue(harness.execution.home(resumed).complete)
            val type = selected["type"] ?: "0"
            val sort = selected["sort"] ?: "1"
            assertEquals("https://source.example/list-$type$sort/2.html", harness.requestedUrls.last())
            assertEquals(before + 2, harness.producerCalls); assertEquals(transports + 1, harness.transports)
            assertEquals(retiredAdmissions, originalAdmissions)
            assertTrue(currentAdmissions > 0)
            rejected(SourceFailureCodeV1.CANCELLED) {
                harness.execution.beginHome(original, selected, continuation)
            }
        }
    }

    @Test fun approvedHomeRenewalRejectsUnapprovedForeignMismatchedAndReplayedProofsBeforeEgress(): Unit = runBlocking {
        val original = Harness()
        val (continuation, verification) = original.pausedAppend()
        val replacement = Harness()
        val current = replacement.captured(revision = 2, generation = 2, hmac = "renewed-authority")
        rejected(SourceFailureCodeV1.CANCELLED) { replacement.execution.renewHome(current, continuation, verification) }
        val grant = requireNotNull(original.packageInfo.effectiveGrantFingerprint)
        val url = verification.requestUrl(projectionSource, original.packageInfo.packageSha256, grant)
        rejected(SourceFailureCodeV1.MALFORMED) {
            verification.classifyPage(projectionSource, original.packageInfo.packageSha256, grant, url,
                "<html>Foreign policy executor</html>", 1024, SourcePolicyReadExecution(original.packageInfo.sourcePolicy)) { _, _, _, _ ->
                fail("A foreign rule owner reached the renewal classifier")
            }
        }
        rejected(SourceFailureCodeV1.CANCELLED) { replacement.execution.renewHome(current, continuation, verification) }
        original.approve(verification)
        rejected(SourceFailureCodeV1.CANCELLED) { replacement.execution.renewHome(current, null, verification) }
        fun changed(client: Any = continuation.client, lease: SourceReadLease = continuation.lease,
            selected: Map<String, String> = continuation.selectedFilters, cursor: String? = continuation.cursor,
            page: Int = continuation.page, cursors: Set<String> = continuation.cursors,
            optionEvidence: SourceHomeOptionEvidence? = continuation.optionEvidence) =
            SourceHomeContinuation(client, lease, selected, cursor, page, cursors, continuation.renewalOnly, optionEvidence)
        for (mismatch in listOf(changed(client = Any()), changed(lease = original.captured(revision = 9)),
            changed(selected = mapOf("type" to "0", "sort" to "2")), changed(cursor = "3"),
            changed(page = 3), changed(cursors = continuation.cursors + "foreign-cursor"), changed(optionEvidence = null))) {
            rejected(SourceFailureCodeV1.CANCELLED) { replacement.execution.renewHome(current, mismatch, verification) }
        }
        for (foreign in listOf(replacement.captured(packageSha = "b".repeat(64)), replacement.captured(grant = "other-grant"),
            replacement.captured(sourceId = "org.tsuyomi.other"))) {
            rejected(SourceFailureCodeV1.CANCELLED) { replacement.execution.renewHome(foreign, continuation, verification) }
        }
        rejected(SourceFailureCodeV1.INVALID_INPUT) { replacement.execution.beginHome(current, continuation.selectedFilters) }
        assertEquals(0, replacement.producerCalls); assertEquals(0, replacement.transports)
        replacement.execution.renewHome(current, continuation, verification)
        rejected(SourceFailureCodeV1.CANCELLED) { replacement.execution.renewHome(current, continuation, verification) }
        assertEquals(0, replacement.producerCalls); assertEquals(0, replacement.transports)
    }

    @Test fun approvedHomeRenewalUsesOnlyNewLeaseAndExactPageWithoutBootstrappingOptions(): Unit = runBlocking {
        val original = Harness()
        var originalCurrent = true
        var originalAdmissions = 0
        val originalLease = original.captured(operationCurrent = { originalAdmissions++; originalCurrent })
        val (continuation, verification) = original.pausedAppend(originalLease)
        original.approve(verification)
        originalCurrent = false
        val retiredAdmissions = originalAdmissions
        val replacement = Harness(); replacement.rejectSelectedBuilder = true
        val current = replacement.captured(revision = 2, generation = 2, hmac = "renewed-authority")
        val renewed = replacement.execution.renewHome(current, continuation, verification)
        rejected(SourceFailureCodeV1.INVALID_INPUT) { replacement.execution.beginHome(current, continuation.selectedFilters) }
        assertEquals(0, replacement.producerCalls); assertEquals(0, replacement.transports)
        assertTrue(replacement.execution.home(renewed).complete)
        assertEquals(0, replacement.builderCalls); assertEquals(1, replacement.producerCalls)
        assertEquals(listOf("https://source.example/list-12/2.html"), replacement.requestedUrls)
        assertSame(current, replacement.transportedLeases.single())
        assertEquals(retiredAdmissions, originalAdmissions)
        assertNotNull(renewed.optionEvidence)
        assertTrue(renewed.optionEvidence!!.lease.sameAuthority(current))
        val ordinary = replacement.execution.beginHome(current, continuation.selectedFilters)
        assertNotNull(ordinary.optionEvidence)
        rejected(SourceFailureCodeV1.INVALID_INPUT) { replacement.execution.home(ordinary) }
        assertEquals(1, replacement.builderCalls); assertEquals(1, replacement.transports)
    }

    @Test fun approvedHomeRenewalSecondChallengeRequiresItsOwnCurrentClientCapability(): Unit = runBlocking {
        val original = Harness()
        val (originalContinuation, originalVerification) = original.pausedAppend()
        original.approve(originalVerification)
        val second = Harness(); second.rejectSelectedBuilder = true
        var secondCurrent = true
        val secondLease = second.captured(revision = 2, generation = 2, hmac = "second-authority", operationCurrent = { secondCurrent })
        val renewed = second.execution.renewHome(secondLease, originalContinuation, originalVerification)
        val secondContinuation = second.execution.homeContinuation(renewed)
        val secondVerification = second.challenge(renewed)
        val afterChallenge = second.producerCalls
        rejected(SourceFailureCodeV1.CANCELLED) { second.execution.home(renewed) }
        assertEquals(afterChallenge, second.producerCalls); assertEquals(1, second.transports)
        assertEquals(0, second.builderCalls); assertEquals(1, afterChallenge)
        assertEquals(listOf("https://source.example/list-12/2.html"), second.requestedUrls)
        second.approve(secondVerification)
        secondCurrent = false
        val third = Harness(); third.rejectSelectedBuilder = true
        val thirdLease = third.captured(revision = 3, generation = 3, hmac = "third-authority")
        rejected(SourceFailureCodeV1.CANCELLED) { third.execution.renewHome(thirdLease, originalContinuation, secondVerification) }
        val retried = third.execution.renewHome(thirdLease, secondContinuation, secondVerification)
        assertTrue(third.execution.home(retried).complete)
        assertEquals(listOf("https://source.example/list-12/2.html"), third.requestedUrls)
        assertSame(thirdLease, third.transportedLeases.single())
        assertEquals(0, third.builderCalls); assertEquals(1, third.producerCalls)
    }

    @Test fun homeRenewalCannotApproveBeforeFinalOriginalAdmissionOrChangeFrozenPage(): Unit = runBlocking {
        val original = Harness()
        var live = true
        val (continuation, verification) = original.pausedAppend(original.captured(operationCurrent = { live }))
        rejected(SourceFailureCodeV1.CANCELLED) { original.approve(verification) { live = false } }
        val replacement = Harness()
        val current = replacement.captured(revision = 2)
        rejected(SourceFailureCodeV1.CANCELLED) { replacement.execution.renewHome(current, continuation, verification) }
        assertEquals(0, replacement.producerCalls); assertEquals(0, replacement.transports)
        live = true
        original.approve(verification)
        val renewed = replacement.execution.renewHome(current, continuation, verification)
        renewed.page = 3
        renewed.cursor = "3"
        rejected(SourceFailureCodeV1.CANCELLED) { replacement.execution.home(renewed) }
        assertEquals(0, replacement.producerCalls); assertEquals(0, replacement.transports)
    }

    @Test fun pendingDefaultRenewalContinuationCannotEscapeIntoOrdinaryRestore(): Unit = runBlocking {
        val original = Harness()
        val (continuation, verification) = original.pausedAppend(selected = emptyMap())
        original.approve(verification)
        val replacement = Harness()
        val current = replacement.captured(revision = 2, hmac = "renewed-default-authority")
        val renewed = replacement.execution.renewHome(current, continuation, verification)
        val pending = replacement.execution.homeContinuation(renewed)
        rejected(SourceFailureCodeV1.CANCELLED) { replacement.execution.beginHome(current, emptyMap(), pending) }
        assertEquals(0, replacement.producerCalls); assertEquals(0, replacement.transports)
        assertTrue(replacement.execution.home(renewed).complete)
        assertEquals(listOf("https://source.example/list-01/2.html"), replacement.requestedUrls)
        rejected(SourceFailureCodeV1.CANCELLED) { replacement.execution.beginHome(current, emptyMap(), pending) }
    }

    @Test fun selectedFirstPageRenewalKeepsExactQueryAndCurrentClientSecondChallenge(): Unit = runBlocking {
        val original = Harness()
        original.bootstrap()
        val selected = mapOf("type" to "1", "sort" to "2")
        val initial = original.execution.beginHome(original.lease, selected)
        val initialSnapshot = original.execution.homeContinuation(initial)
        assertNull(initialSnapshot.cursor); assertEquals(1, initialSnapshot.page)
        val initialVerification = original.challenge(initial)
        original.approve(initialVerification)
        original.live = false
        val second = Harness(); second.rejectSelectedBuilder = true
        val secondLease = second.captured(revision = 2, hmac = "second-first-page-authority")
        val renewed = second.execution.renewHome(secondLease, null, initialVerification)
        assertEquals(selected, renewed.selectedFilters)
        val pending = second.execution.homeContinuation(renewed)
        assertNull(pending.cursor); assertEquals(1, pending.page)
        rejected(SourceFailureCodeV1.CANCELLED) { second.execution.beginHome(secondLease, selected, pending) }
        rejected(SourceFailureCodeV1.INVALID_INPUT) { second.execution.beginHome(secondLease, selected) }
        val nextVerification = second.challenge(renewed)
        val afterChallenge = second.producerCalls
        rejected(SourceFailureCodeV1.CANCELLED) { second.execution.home(renewed) }
        assertEquals(afterChallenge, second.producerCalls)
        assertEquals(listOf("https://source.example/list-12/1.html"), second.requestedUrls)
        assertEquals(0, second.builderCalls); assertEquals(1, afterChallenge); assertEquals(1, second.transports)
        second.approve(nextVerification)
        second.live = false
        val third = Harness(); third.rejectSelectedBuilder = true
        val thirdLease = third.captured(revision = 3, hmac = "third-first-page-authority")
        rejected(SourceFailureCodeV1.CANCELLED) { third.execution.renewHome(thirdLease, initialSnapshot, nextVerification) }
        val retried = third.execution.renewHome(thirdLease, pending, nextVerification)
        assertEquals(selected, third.execution.home(retried).selectedFilters)
        assertEquals(listOf("https://source.example/list-12/1.html"), third.requestedUrls)
        assertSame(thirdLease, third.transportedLeases.single())
        assertNotNull(third.execution.beginHome(thirdLease, selected).optionEvidence)
        assertEquals(0, third.builderCalls); assertEquals(1, third.producerCalls); assertEquals(1, third.transports)
    }

    @Test fun coldDefaultBootstrapRenewalMintsOnlyActualCurrentProofForRemainingStages(): Unit = runBlocking {
        val original = Harness(); original.dependentSort = true
        val defaults = original.execution.beginHome(original.lease, emptyMap())
        val verification = original.challenge(defaults)
        original.approve(verification)
        original.live = false
        val replacement = Harness(); replacement.dependentSort = true
        val current = replacement.captured(revision = 2, hmac = "renewed-cold-bootstrap")
        val resumed = replacement.execution.renewHome(current, null, verification)
        val pending = replacement.execution.homeContinuation(resumed)
        rejected(SourceFailureCodeV1.CANCELLED) { replacement.execution.beginHome(current, emptyMap(), pending) }
        rejected(SourceFailureCodeV1.INVALID_INPUT) { replacement.execution.beginHome(current, mapOf("type" to "1")) }
        assertTrue(replacement.execution.home(resumed).selectedFilters.isEmpty())
        val dependent = mapOf("type" to "1", "sort" to "1")
        replacement.execution.home(replacement.execution.beginHome(current, dependent))
        val selected = dependent + ("sort" to "2")
        replacement.execution.home(replacement.execution.beginHome(current, selected))
        assertEquals(listOf("https://source.example/list-01/1.html", "https://source.example/list-11/1.html",
            "https://source.example/list-12/1.html"), replacement.requestedUrls)
        assertTrue(replacement.transportedLeases.all { it === current })
    }

    @Test fun dependentBootstrapRenewalContinuesSelectedRequestWithoutRepeatingDefaultProbe(): Unit = runBlocking {
        val original = Harness(); original.dependentSort = true
        original.bootstrap()
        val dependent = mapOf("type" to "1", "sort" to "1")
        val failed = original.execution.beginHome(original.lease, dependent)
        val snapshot = original.execution.homeContinuation(failed)
        val verification = original.challenge(failed)
        original.approve(verification)
        original.live = false
        val replacement = Harness(); replacement.dependentSort = true
        val current = replacement.captured(revision = 2, hmac = "renewed-dependent-bootstrap")
        val resumed = replacement.execution.renewHome(current, snapshot, verification)
        assertEquals(dependent, replacement.execution.home(resumed).selectedFilters)
        val selected = dependent + ("sort" to "2")
        assertEquals(selected, replacement.execution.home(replacement.execution.beginHome(current, selected)).selectedFilters)
        assertEquals(listOf("https://source.example/list-11/1.html", "https://source.example/list-12/1.html"), replacement.requestedUrls)
        assertTrue(replacement.transportedLeases.all { it === current })
    }

    @Test fun packageGrantCredentialRevisionHmacAndOwnerRetirementCannotReuseWarmOptions() = runBlocking {
        val harness = Harness(); harness.dependentSort = true; harness.bootstrap()
        harness.execution.home(harness.execution.beginHome(harness.lease, mapOf("type" to "1")))
        val before = harness.producerCalls
        val retired = listOf(harness.captured(packageSha = "b".repeat(64)), harness.captured(grant = "changed-grant"),
            harness.captured(revision = 2), harness.captured(generation = 2), harness.captured(hmac = "other-private-authority"),
            harness.captured(sourceId = "org.tsuyomi.other"))
        val selectedA = mapOf("type" to "0", "sort" to "2")
        for (lease in retired) rejected(SourceFailureCodeV1.CANCELLED) { harness.execution.beginHome(lease, selectedA) }
        assertEquals(before, harness.producerCalls)
        val pending = harness.execution.beginHome(harness.lease, selectedA)
        harness.live = false
        rejected(SourceFailureCodeV1.CANCELLED) { harness.execution.home(pending) }
        assertEquals(before, harness.producerCalls); assertEquals(2, harness.transports)
    }

    @Test fun duplicateMismatchedOptionsAndNonexactGetCannotPublishAProof() = runBlocking {
        for (kind in listOf("duplicate", "default", "final", "builder")) {
            val harness = Harness()
            harness.duplicateFilter = kind == "duplicate"; harness.wrongDefault = kind == "default"
            harness.wrongFinalUrl = kind == "final"; harness.wrongBuilder = kind == "builder"
            rejected(SourceFailureCodeV1.MALFORMED) { harness.bootstrap() }
            val before = harness.producerCalls
            rejected(SourceFailureCodeV1.INVALID_INPUT) { harness.execution.beginHome(harness.lease, mapOf("type" to "1")) }
            assertEquals(before, harness.producerCalls)
            if (kind == "builder") assertEquals(0, harness.transports) else assertEquals(1, harness.transports)
        }
    }
    @Test fun dependentOptionsRequireExactAncestorContextBeforeBuilderAndContinuation(): Unit = runBlocking {
        val harness = Harness(); harness.dependentSort = true
        harness.bootstrap()
        val before = harness.producerCalls
        rejected(SourceFailureCodeV1.INVALID_INPUT) {
            harness.execution.beginHome(harness.lease, mapOf("type" to "1", "sort" to "2", "tag" to "tag-0"))
        }
        assertEquals(before, harness.producerCalls)
        val bootstrap = mapOf("type" to "1", "sort" to "1", "tag" to "tag-0")
        harness.execution.home(harness.execution.beginHome(harness.lease, bootstrap))
        val selected = bootstrap + ("sort" to "2")
        assertEquals(selected, harness.execution.home(harness.execution.beginHome(harness.lease, selected)).selectedFilters)
        val after = harness.producerCalls
        // Returning to the default ancestor may reuse its own previously observed options.
        assertEquals(mapOf("type" to "0"), harness.execution.beginHome(harness.lease, mapOf("sort" to "2"))
            .optionEvidence!!.contexts.getValue("sort"))
        assertEquals(after, harness.producerCalls)
        val captured = harness.execution.beginHome(harness.lease, selected)
        harness.execution.home(harness.execution.beginHome(harness.lease, emptyMap()))
        assertEquals(selected, harness.execution.home(captured).selectedFilters)
        assertThrows(UnsupportedOperationException::class.java) {
            (captured.optionEvidence!!.contexts.getValue("sort") as MutableMap<String, String>).clear()
        }
    }

    @Test fun cachedPrimaryReturnAdmitsItsSecondarySelectionContinuationAndCapturedAppend(): Unit = runBlocking {
        val harness = Harness(); harness.dependentSort = true; harness.pagedHome = true
        harness.bootstrap()
        val selectedA = mapOf("type" to "0", "sort" to "2")
        val cachedA = harness.execution.beginHome(harness.lease, selectedA)
        assertFalse(harness.execution.home(cachedA).complete)
        val continuationA = harness.execution.homeContinuation(cachedA)
        harness.execution.home(harness.execution.beginHome(harness.lease, mapOf("type" to "1")))
        val before = harness.producerCalls
        val transports = harness.transports

        // The host revisits cached A without a GET or a producer page being trusted as evidence.
        val changedA = harness.execution.beginHome(harness.lease, selectedA)
        val resumedA = harness.execution.beginHome(harness.lease, selectedA, continuationA)
        assertEquals(before, harness.producerCalls); assertEquals(transports, harness.transports)
        assertEquals(mapOf("type" to "0"), changedA.optionEvidence!!.contexts.getValue("sort"))
        assertEquals(selectedA, harness.execution.home(cachedA).selectedFilters)
        assertEquals("https://source.example/list-02/2.html", harness.requestedUrls.last())
        assertTrue(harness.execution.home(resumedA).complete)
        assertEquals("https://source.example/list-02/2.html", harness.requestedUrls.last())
        assertEquals(selectedA, harness.execution.home(changedA).selectedFilters)
    }

    @Test fun ordinaryContinuationRetainsCapturedProofAfterSameContextReplacementOrBoundedEviction(): Unit = runBlocking {
        for (evict in listOf(false, true)) {
            val harness = Harness(); harness.dependentSort = true; harness.pagedHome = true
            harness.typeOptions = (0..65).map(Int::toString)
            harness.bootstrap()
            val selected = mapOf("type" to "0", "sort" to "2")
            val original = harness.execution.beginHome(harness.lease, selected)
            harness.execution.home(original)
            val continuation = harness.execution.homeContinuation(original)
            if (evict) {
                for (type in 1..65) harness.execution.home(harness.execution.beginHome(harness.lease, mapOf("type" to type.toString())))
            } else {
                harness.sortOptionsByType = mapOf("0" to listOf("1"))
                harness.bootstrap()
            }
            val before = harness.producerCalls
            val transports = harness.transports
            rejected(SourceFailureCodeV1.INVALID_INPUT) { harness.execution.beginHome(harness.lease, selected) }
            val replacementLease = harness.captured()
            val restored = harness.execution.beginHome(replacementLease, selected, continuation)
            assertSame(original.optionEvidence, continuation.optionEvidence)
            assertSame(original.optionEvidence, restored.optionEvidence)
            assertEquals(before, harness.producerCalls); assertEquals(transports, harness.transports)
            // Restoration must not republish the old snapshot as general option authority.
            rejected(SourceFailureCodeV1.INVALID_INPUT) { harness.execution.beginHome(replacementLease, selected) }
            harness.sortOptionsByType = emptyMap()
            assertTrue(harness.execution.home(original).complete)
            assertTrue(harness.execution.home(restored).complete)
            assertEquals(listOf("https://source.example/list-02/2.html", "https://source.example/list-02/2.html"),
                harness.requestedUrls.takeLast(2))
        }
    }

    @Test fun identicalSecondaryValueOnAnotherPrimaryCannotBorrowCachedProof(): Unit = runBlocking {
        val harness = Harness(); harness.dependentSort = true
        harness.sortOptionsByType = mapOf("0" to listOf("1", "2"), "1" to listOf("1"))
        harness.bootstrap()
        harness.execution.home(harness.execution.beginHome(harness.lease, mapOf("type" to "1")))
        val before = harness.producerCalls
        rejected(SourceFailureCodeV1.INVALID_INPUT) {
            harness.execution.beginHome(harness.lease, mapOf("type" to "1", "sort" to "2"))
        }
        val validA = harness.execution.beginHome(harness.lease, mapOf("type" to "0", "sort" to "2"))
        assertEquals(mapOf("type" to "0"), validA.optionEvidence!!.contexts.getValue("sort"))
        assertEquals(before, harness.producerCalls); assertEquals(2, harness.transports)
    }

    @Test fun refreshedContextRemovesOldOptionsEvenAfterAnotherPrimaryIsObserved(): Unit = runBlocking {
        val harness = Harness(); harness.dependentSort = true
        harness.bootstrap()
        harness.execution.home(harness.execution.beginHome(harness.lease, mapOf("type" to "1")))
        harness.sortOptionsByType = mapOf("0" to listOf("1"))
        harness.bootstrap()
        harness.execution.home(harness.execution.beginHome(harness.lease, mapOf("type" to "1")))
        val before = harness.producerCalls
        rejected(SourceFailureCodeV1.INVALID_INPUT) {
            harness.execution.beginHome(harness.lease, mapOf("type" to "0", "sort" to "2"))
        }
        assertNotNull(harness.execution.beginHome(harness.lease, mapOf("type" to "1", "sort" to "2")).optionEvidence)
        assertEquals(before, harness.producerCalls); assertEquals(4, harness.transports)
    }

    @Test fun replacementAuthorityBootstrapDropsEveryPreviousContext(): Unit = runBlocking {
        val harness = Harness(); harness.dependentSort = true
        harness.bootstrap()
        harness.execution.home(harness.execution.beginHome(harness.lease, mapOf("type" to "1")))
        val replacement = harness.captured(revision = 2)
        harness.execution.home(harness.execution.beginHome(replacement, emptyMap()))
        val before = harness.producerCalls
        rejected(SourceFailureCodeV1.INVALID_INPUT) {
            harness.execution.beginHome(replacement, mapOf("type" to "1", "sort" to "2"))
        }
        rejected(SourceFailureCodeV1.CANCELLED) {
            harness.execution.beginHome(harness.lease, mapOf("type" to "0", "sort" to "2"))
        }
        assertNotNull(harness.execution.beginHome(replacement, mapOf("sort" to "2")).optionEvidence)
        assertEquals(before, harness.producerCalls); assertEquals(3, harness.transports)
    }

    @Test fun transitiveDependenciesBindEveryAncestorAndRequireCoherentStages() = runBlocking {
        val harness = Harness()
        harness.resetRelations = mapOf("type" to listOf("sort"), "sort" to listOf("tag"))
        harness.bootstrap()
        rejected(SourceFailureCodeV1.INVALID_INPUT) {
            harness.execution.beginHome(harness.lease, mapOf("type" to "1", "sort" to "2", "tag" to "tag-0"))
        }
        harness.execution.home(harness.execution.beginHome(harness.lease, mapOf("type" to "1", "sort" to "1", "tag" to "all")))
        rejected(SourceFailureCodeV1.INVALID_INPUT) {
            harness.execution.beginHome(harness.lease, mapOf("type" to "1", "sort" to "2", "tag" to "tag-0"))
        }
        val second = mapOf("type" to "1", "sort" to "2", "tag" to "all")
        harness.execution.home(harness.execution.beginHome(harness.lease, second))
        val finalSelection = second + ("tag" to "tag-0")
        val captured = harness.execution.beginHome(harness.lease, finalSelection)
        assertEquals(mapOf("type" to "1", "sort" to "2"), captured.optionEvidence!!.contexts.getValue("tag"))
        assertEquals(finalSelection, harness.execution.home(captured).selectedFilters)
    }

    @Test fun invalidDependencyGraphsCannotMintOptions() = runBlocking {
        for (relations in listOf(mapOf("type" to listOf("unknown")), mapOf("type" to listOf("type")),
            mapOf("type" to listOf("sort", "sort")), mapOf("type" to listOf("sort"), "sort" to listOf("type")))) {
            val harness = Harness(); harness.resetRelations = relations
            rejected(SourceFailureCodeV1.MALFORMED) { harness.bootstrap() }
            val before = harness.producerCalls
            rejected(SourceFailureCodeV1.INVALID_INPUT) { harness.execution.beginHome(harness.lease, mapOf("type" to "1")) }
            assertEquals(before, harness.producerCalls)
        }
    }
}
