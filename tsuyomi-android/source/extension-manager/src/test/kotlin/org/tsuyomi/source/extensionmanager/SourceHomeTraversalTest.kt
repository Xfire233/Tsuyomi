/*
 * SPDX-FileCopyrightText: 2026 Tsuyomi Contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package org.tsuyomi.source.extensionmanager

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test
import org.tsuyomi.shared.sourcecontract.*

class SourceHomeTraversalTest {
    @Test fun coldSavedNondefaultSelectionLoadsDirectlyWithoutBootstrap() = runBlocking {
        val h = Harness(); val selected = mapOf("type" to "1", "sort" to "2")
        val page = h.execution.home(h.execution.beginHome(h.lease, selected))
        assertEquals(selected, page.selectedFilters)
        assertEquals(listOf("https://source.example/home?type=1&sort=2&page=1"), h.urls)
        assertEquals(1, h.builders)
    }
    @Test fun invalidColdSelectionIsRejectedByRealProducerWithoutHiddenDefaultGet() = runBlocking {
        val h = Harness(); val traversal = h.execution.beginHome(h.lease, mapOf("type" to "999"))
        assertThrows(SourceProjectionException::class.java) { runBlocking { h.execution.home(traversal) } }
        assertEquals(1, h.builders); assertTrue(h.urls.isEmpty())
    }
    @Test fun continuationRetainsExactSelectionCursorAndCurrentOwner() = runBlocking<Unit> {
        val h = Harness(); val selected = mapOf("type" to "1", "sort" to "2")
        val first = h.execution.beginHome(h.lease, selected); h.execution.home(first)
        val continuation = h.execution.homeContinuation(first)
        val next = h.execution.beginHome(h.captured(), selected, continuation)
        assertTrue(h.execution.home(next).complete)
        assertEquals("https://source.example/home?type=1&sort=2&page=2", h.urls.last())
        assertThrows(SourceProjectionException::class.java) { runBlocking { h.execution.beginHome(h.lease, mapOf("type" to "0"), continuation) } }
        assertThrows(SourceProjectionException::class.java) { runBlocking { h.execution.beginHome(h.captured(revision = 2), selected, continuation) } }
        val other = Harness(pkg = h.pkg)
        assertThrows(SourceProjectionException::class.java) { runBlocking { other.execution.beginHome(other.lease, selected, continuation) } }
    }
    @Test fun resumedAppendWaitsForCancelledPageCleanupAndUsesOnlyNewAdmission() = runBlocking {
        withTimeout(5000) {
            for (exhaust in listOf(false, true)) {
                val h = Harness()
                val traversal = h.execution.beginHome(h.lease, emptyMap())
                h.execution.home(traversal)
                val position = h.execution.homeContinuation(traversal)
                val entered = CompletableDeferred<Unit>()
                val releasing = CompletableDeferred<Unit>()
                val release = CompletableDeferred<Unit>()
                h.onRequest = {
                    entered.complete(Unit)
                    try { release.await() } finally {
                        withContext(NonCancellable) {
                            releasing.complete(Unit)
                            release.await()
                            if (exhaust) position.retryBudget.charge(position.retryBudget.remainingMillis() * 1_000_000L)
                        }
                    }
                }
                val old = async { h.execution.home(traversal) }
                try {
                    entered.await()
                    old.cancel()
                    releasing.await()
                    h.onRequest = null
                    h.visit++
                    val resumed = h.execution.beginHome(h.captured(), emptyMap(), position)
                    val waiting = async(start = CoroutineStart.UNDISPATCHED) {
                        try { assertTrue(h.execution.home(resumed).complete); null }
                        catch (error: SourceProjectionException) { error.code }
                    }
                    assertFalse(waiting.isCompleted)
                    assertEquals(2, h.builders)
                    release.complete(Unit)
                    assertEquals(if (exhaust) SourceFailureCodeV1.CAPPED else null, waiting.await())
                    val pages = if (exhaust) listOf("1", "2") else listOf("1", "2", "2")
                    assertEquals(pages, h.urls.map { it.substringAfterLast("page=") })
                    val refused = runCatching { h.execution.beginHome(h.lease, emptyMap(), position) }.exceptionOrNull()
                    assertEquals(SourceFailureCodeV1.CANCELLED, (refused as SourceProjectionException).code)
                } finally { release.complete(Unit) }
            }
        }
    }

    @Test fun retirementBeforeReadPreventsProducerAndTransport() = runBlocking {
        val h = Harness(); val traversal = h.execution.beginHome(h.lease, emptyMap()); h.live = false
        assertThrows(SourceProjectionException::class.java) { runBlocking { h.execution.home(traversal) } }
        assertEquals(0, h.builders); assertTrue(h.urls.isEmpty())
    }
    @Test fun approvedRenewalUsesExactFailedPageOnceAndNewOwnerWithoutBootstrap() = runBlocking<Unit> {
        val original = Harness(); val selected = mapOf("type" to "1", "sort" to "2")
        val traversal = original.execution.beginHome(original.lease, selected)
        original.execution.home(traversal)
        val continuation = original.execution.homeContinuation(traversal)
        original.challenge = true
        val failure = assertThrows(SourceProjectionException::class.java) { runBlocking { original.execution.home(traversal) } }
        val verification = requireNotNull(failure.readVerification)
        original.approve(verification)
        val replacement = Harness(pkg = original.pkg); val current = replacement.captured(revision = 2)
        val renewed = replacement.execution.renewHome(current, continuation, verification)
        assertSame(continuation.retryBudget, renewed.retryBudget)
        assertTrue(replacement.execution.home(renewed).complete)
        assertEquals(listOf("https://source.example/home?type=1&sort=2&page=2"), replacement.urls)
        assertEquals(0, replacement.builders)
        assertThrows(SourceProjectionException::class.java) { runBlocking { replacement.execution.renewHome(current, continuation, verification) } }
    }
    @Test fun postChallengeRequiresManualCompletionAndCannotBecomeGetRenewal() = runBlocking<Unit> {
        val h = Harness(post = true); val traversal = h.execution.beginHome(h.lease, emptyMap()); h.challenge = true
        val failure = assertThrows(SourceProjectionException::class.java) { runBlocking { h.execution.home(traversal) } }
        val verification = requireNotNull(failure.readVerification)
        assertEquals(NetworkMethod.POST, verification.method); assertFalse(verification.automaticResumeAllowed)
        assertThrows(SourceProjectionException::class.java) { runBlocking { h.execution.renewHome(h.captured(revision = 2), null, verification) } }
    }
    @Test fun normalizedFilterDuplicatesStillCannotPublish() = runBlocking {
        val h = Harness(); h.duplicate = true
        assertThrows(SourceProjectionException::class.java) { runBlocking { h.execution.home(h.execution.beginHome(h.lease, emptyMap())) } }
        assertEquals(1, h.urls.size)
    }

    private class Harness(val post: Boolean = false, val pkg: VerifiedHxpPackage = projectionPackage()) {
        var live = true; var challenge = false; var duplicate = false; var builders = 0
        val urls = mutableListOf<String>()
        var visit = 0
        var onRequest: (suspend () -> Unit)? = null
        val lease = captured()
        private val origin = HttpsOrigin("https://source.example")
        private fun literal(value: String) = SourcePolicyValue.Literal(value)
        private fun filterValue(id: String, default: String) = SourcePolicyValue.FilterValue(id, default)
        private val route = SourcePolicyRequest(SourcePolicyUri(origin, listOf(literal("home")), listOf(
            SourcePolicyQueryField("type", filterValue("type", "0"), SourcePolicyPresence.REQUIRED),
            SourcePolicyQueryField("sort", filterValue("sort", "1"), SourcePolicyPresence.REQUIRED),
            SourcePolicyQueryField("page", SourcePolicyValue.Binding(SourcePolicyBindingName.PAGE, SourcePolicyBindingType.POSITIVE_INTEGER), SourcePolicyPresence.REQUIRED)),
            SourcePolicyQueryEncoding.UTF8), if (post) NetworkMethod.POST else NetworkMethod.GET,
            if (post) SourcePolicyBody(SourcePolicyBodyEncoding.URLENCODED_UTF8, listOf(SourcePolicyBodyField("read", literal("home")))) else null,
            emptyList(), DecodeMode.UTF8, null, emptyList())
        private val policy = requireNotNull(pkg.sourcePolicy)
        private val read = SourcePolicyReadExecution(SourcePolicyV1(policy.sourceId, policy.home, policy.account, policy.history,
            policy.favorites, policy.forum, policy.canonicalJson, SourcePolicyNativeReads(listOf(SourcePolicyNativeReadRoute(SourcePolicyNativeReadOperation.HOME, route, emptyList())))))
        val execution = SourceProjectionExecution(pkg, projectionOrigins, read, Any(), { it.admission() },
            { function, response, input ->
                val selected = input.getValue("selectedFilters").jsonObject
                if (function == "buildHomeRequestV2") {
                    builders++
                    val type = selected["type"]?.jsonPrimitive?.content ?: "0"
                    val sort = selected["sort"]?.jsonPrimitive?.content ?: "1"
                    if (type !in listOf("0", "1") || sort !in listOf("1", "2")) throw SourceProjectionException(SourceFailureCodeV1.INVALID_INPUT)
                    buildJsonObject {
                        put("url", "https://source.example/home?type=$type&sort=$sort&page=${if (input["cursor"] == JsonNull) 1 else 2}")
                        put("method", if (post) "POST" else "GET"); put("decode", "utf-8"); put("cache", "network-only")
                        put("headers", buildJsonObject { })
                        if (post) put("form", buildJsonObject { put("read", "home") })
                    }
                } else {
                    assertEquals("parseHomeV2", function); assertNotNull(response)
                    if (challenge) throw SourceProjectionException(SourceFailureCodeV1.VERIFICATION_REQUIRED)
                    val complete = input["cursor"] != JsonNull
                    val filters = listOf(filter("type", "0", listOf("0", "1")), filter("sort", "1", listOf("1", "2")))
                    JsonObject(SourceProjectionJsonCodec.request(projectionSource, input.getValue("requestId").jsonPrimitive.content, 2) + mapOf(
                        "title" to JsonPrimitive("Home"), "filters" to JsonArray(if (duplicate) filters + filters.first() else filters),
                        "selectedFilters" to selected, "sections" to JsonArray(emptyList()), "features" to JsonArray(emptyList()),
                        "tagReferences" to JsonArray(emptyList()), "nextCursor" to if (complete) JsonNull else JsonPrimitive("next"), "complete" to JsonPrimitive(complete)))
                }
            }, { captured, request, context, _ ->
                captured.admission(); assertEquals(request, requireNotNull(context).request); urls.add(request.url)
                onRequest?.invoke()
                projectionResponse(request.url)
            },
            { error("No credential favorite custody required for Home") })
        fun captured(revision: Long = 1, foreground: Int = visit) = SourceReadLease(projectionSource, pkg.packageSha256, requireNotNull(pkg.effectiveGrantFingerprint), revision, 1, "authority") {
            if (!live || foreground != visit) throw SourceProjectionException(SourceFailureCodeV1.CANCELLED)
        }
        suspend fun approve(verification: SourceReadVerification) {
            val grant = requireNotNull(pkg.effectiveGrantFingerprint)
            val url = verification.requestUrl(projectionSource, pkg.packageSha256, grant)
            assertTrue(verification.classifyPage(projectionSource, pkg.packageSha256, grant, url, "Verified Home", 1024, read) { _, _, _, _ -> })
        }
        private fun filter(id: String, default: String, options: List<String>) = buildJsonObject {
            put("id", id); put("label", id); put("defaultValue", default)
            put("options", JsonArray(options.map { buildJsonObject { put("value", it); put("label", it) } }))
        }
    }
}
