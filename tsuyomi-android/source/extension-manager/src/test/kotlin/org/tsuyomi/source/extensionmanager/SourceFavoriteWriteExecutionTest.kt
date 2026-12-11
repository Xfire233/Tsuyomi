/*
 * SPDX-FileCopyrightText: 2026 Tsuyomi Contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package org.tsuyomi.source.extensionmanager

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test
import org.tsuyomi.core.network.*
import org.tsuyomi.shared.model.BookIdentity
import org.tsuyomi.shared.sourcecontract.*

class SourceFavoriteWriteExecutionTest {
    @Test fun addAndRemoveRequireBuilderAndIndependentFreshReadback() = runBlocking {
        for (desired in listOf(true, false)) {
            val h = Harness(desired)
            val result = h.execute() as SourceFavoriteWriteResult.Confirmed
            assertTrue(result.changed); assertEquals(desired, result.observedPresent)
            assertEquals(1, h.accepts); assertEquals(1, h.mutations)
            assertEquals(2, h.stateIds.distinct().size)
            assertEquals("raw-private-token", h.builderBody)
            assertEquals("csrf=raw-private-token", h.mutationBody)
            assertSame(result, h.settled)
        }
    }
    @Test fun alreadyDesiredDoesNotBuildOrMutate() = runBlocking {
        val h = Harness(); h.present = true
        assertFalse((h.execute() as SourceFavoriteWriteResult.Confirmed).changed)
        assertEquals(0, h.mutations); assertEquals(0, h.accepts); assertNull(h.builderBody)
    }
    @Test fun wrongBuilderEchoOrDestinationNeverMutates() = runBlocking {
        for (field in listOf("sourceId", "requestId", "bookId", "accountId", "action", "origin")) {
            val h = Harness(); h.badField = field
            assertThrows(Exception::class.java) { runBlocking { h.execute() } }
            assertEquals(0, h.mutations); assertEquals(0, h.accepts)
        }
    }
    @Test fun getMutationIsOneUseAndNeverAutomaticallyReplayed() = runBlocking {
        val h = Harness(method = NetworkMethod.GET); h.uncertain = true
        assertTrue(h.execute() is SourceFavoriteWriteResult.Unresolved)
        assertEquals(1, h.mutations)
        assertThrows(SourceProjectionException::class.java) { runBlocking { h.execute() } }
        assertEquals(1, h.mutations)
    }
    @Test fun transportUncertaintyAfterPostAcceptanceSettlesUnresolved() = runBlocking {
        val h = Harness(); h.uncertain = true
        assertTrue(h.execute() is SourceFavoriteWriteResult.Unresolved)
        assertEquals(1, h.accepts); assertEquals(1, h.mutations)
        assertTrue(h.settled is SourceFavoriteWriteResult.Unresolved)
    }
    @Test fun oppositeIndependentReadbackDoesNotClaimMutationSuccess() = runBlocking {
        val h = Harness(); h.applyMutation = false
        assertEquals(SourceFavoriteUnresolvedReason.CONTRADICTORY_READBACK, (h.execute() as SourceFavoriteWriteResult.Unresolved).reason)
    }
    @Test fun retirementAtBuilderCannotSendAndTerminalTokenCannotRevive() = runBlocking<Unit> {
        val h = Harness(); h.retireAtBuilder = true
        assertThrows(SourceProjectionException::class.java) { runBlocking { h.execute() } }
        assertEquals(0, h.mutations)
        h.live = true
        assertThrows(SourceProjectionException::class.java) { runBlocking { h.execute() } }
    }
    @Test fun sourceAuthorizationIsBoundToExplicitMutationNotOrdinaryRead() = runBlocking {
        val h = Harness(); h.authorization = true
        assertTrue(h.execute() is SourceFavoriteWriteResult.Confirmed)
        assertEquals("Bearer raw-private-token", h.mutationAuthorization)
    }
    @Test fun sourceCannotOverrideHostCookieHeader() = runBlocking {
        val h = Harness(); h.cookieHeader = true
        assertThrows(Exception::class.java) { runBlocking { h.execute() } }
        assertEquals(0, h.mutations)
    }
    @Test fun wrongObservedActorCannotReachBuilder() = runBlocking {
        val h = Harness(); h.observedAccount = "other"
        assertThrows(Exception::class.java) { runBlocking { h.execute() } }
        assertNull(h.builderBody); assertEquals(0, h.mutations)
    }

    @Test fun firstPagePositiveStopsBeforeUnrelatedPagesEvenWithTargetCompleteProof() = runBlocking {
        for (targetProofComplete in listOf(false, true)) {
            val h = Harness(paged = true)
            h.beforePages = listOf(listOf("book", "peer"), listOf("unrelated-later"))
            h.targetProofComplete = targetProofComplete
            val result = h.execute() as SourceFavoriteWriteResult.Confirmed
            assertFalse(result.changed)
            assertEquals(listOf(false to 1), h.listRequests)
            assertEquals(0, h.mutations)
            assertNull(h.builderBody)
        }
    }

    @Test fun postAddFirstPagePositiveStopsItsFreshReadbackWithoutTraversingUnrelatedPages() = runBlocking {
        val h = Harness(paged = true)
        h.beforePages = listOf(listOf("before-1"), listOf("before-2"))
        h.afterPages = listOf(listOf("book", "after-peer"), listOf("unrelated-later"))
        val result = h.execute() as SourceFavoriteWriteResult.Confirmed
        assertTrue(result.changed)
        assertEquals(listOf(false to 1, false to 2, true to 1), h.listRequests)
        assertEquals(1, h.accepts)
        assertEquals(1, h.mutations)
        assertEquals(3, h.stateIds.distinct().size)
        assertEquals("csrf=raw-private-token", h.mutationBody)
    }

    @Test fun targetOnSecondPageContinuesUntilItsObservedRowButNotThroughTheRemainder() = runBlocking {
        val h = Harness(paged = true)
        h.beforePages = listOf(listOf("before-peer"), listOf("book"), listOf("unrelated-later"))
        assertFalse((h.execute() as SourceFavoriteWriteResult.Confirmed).changed)
        assertEquals(listOf(false to 1, false to 2), h.listRequests)
        assertEquals(0, h.mutations)
    }

    @Test fun missingTargetOnPartialPageCannotProveAbsenceOrAuthorizeMutation() = runBlocking {
        val h = Harness(paged = true)
        h.beforePages = listOf(listOf("before-peer"), listOf("later-peer"))
        h.failListPage = 2
        assertThrows(HostNetworkException::class.java) { runBlocking { h.execute() } }
        assertEquals(setOf(false to 1, false to 2), h.listRequests.toSet())
        assertEquals(0, h.accepts)
        assertEquals(0, h.mutations)
        assertNull(h.builderBody)
    }

    @Test fun incompleteEarlierStatePageStillAllowsLaterPositiveWithoutReadingFurtherPages() = runBlocking {
        for (afterMutation in listOf(false, true)) {
            val h = Harness(paged = true)
            val pages = listOf(listOf("early-peer"), listOf("book"), listOf("unrelated-later"))
            h.beforePages = if (afterMutation) listOf(emptyList()) else pages
            if (afterMutation) h.afterPages = pages
            h.omittedRowPages += afterMutation to 1
            val result = h.execute() as SourceFavoriteWriteResult.Confirmed
            assertEquals(afterMutation, result.changed)
            assertTrue(result.observedPresent)
            assertEquals(if (afterMutation) listOf(false to 1, true to 1, true to 2) else listOf(false to 1, false to 2), h.listRequests)
            assertEquals(if (afterMutation) 1 else 0, h.accepts)
            assertEquals(if (afterMutation) 1 else 0, h.mutations)
            assertEquals(h.listRequests.size, h.stateIds.distinct().size)
            assertSame(result, h.settled)
        }
    }

    @Test fun incompleteEarlierStatePagePreventsExhaustedAbsenceFromAuthorizingAddOrConfirmingRemove() = runBlocking {
        val add = Harness(paged = true)
        add.beforePages = listOf(listOf("early-peer"), listOf("final-peer"))
        add.omittedRowPages += false to 1
        val failure = assertThrows(SourceProjectionException::class.java) { runBlocking { add.execute() } }
        assertEquals(SourceFailureCodeV1.INCOMPLETE, failure.code)
        assertEquals(listOf(false to 1, false to 2), add.listRequests)
        assertEquals(0, add.accepts)
        assertEquals(0, add.mutations)
        assertNull(add.builderBody)
        assertNull(add.settled)

        val remove = Harness(desired = false, paged = true)
        remove.beforePages = listOf(listOf("book"))
        remove.afterPages = listOf(listOf("early-peer"), listOf("final-peer"))
        remove.omittedRowPages += true to 1
        val result = remove.execute() as SourceFavoriteWriteResult.Unresolved
        assertEquals(SourceFavoriteUnresolvedReason.STATE_UNPROVED, result.reason)
        assertEquals(listOf(false to 1, true to 1, true to 2), remove.listRequests)
        assertEquals(1, remove.accepts)
        assertEquals(1, remove.mutations)
        assertEquals(3, remove.stateIds.distinct().size)
        assertSame(result, remove.settled)
    }
 

    @Test fun recordlessListedPositiveRequiresCompleteMatchingTargetProofOnItsOwnPage() = runBlocking<Unit> {
        for (targetPage in listOf(1, 2)) for (completeProof in listOf(false, true)) {
            val h = Harness(paged = true)
            h.beforePages = if (targetPage == 1) listOf(listOf("book"), listOf("unrelated-later"))
                else listOf(emptyList(), listOf("book"), listOf("unrelated-later"))
            h.targetRecordId = null
            h.targetProofComplete = completeProof
            if (targetPage == 2) h.omittedRowPages += false to 1
            if (completeProof) {
                val result = h.execute() as SourceFavoriteWriteResult.Confirmed
                assertFalse(result.changed)
                assertTrue(result.observedPresent)
            } else {
                val failure = assertThrows(SourceProjectionException::class.java) { runBlocking { h.execute() } }
                assertEquals(SourceFailureCodeV1.INCOMPLETE, failure.code)
            }
            assertEquals((1..targetPage).map { false to it }, h.listRequests)
            assertEquals(0, h.accepts)
            assertEquals(0, h.mutations)
            assertNull(h.builderBody)
        }
    }

    @Test fun recordlessAcceptedAddNeedsIndependentCompletePositiveReadback() = runBlocking<Unit> {
        for (completeProof in listOf(false, true)) {
            val h = Harness(paged = true)
            h.beforePages = listOf(emptyList())
            h.afterPages = listOf(listOf("book"), listOf("unrelated-later"))
            h.targetRecordId = null
            h.targetProofComplete = completeProof
            val result = h.execute()
            if (completeProof) {
                assertTrue((result as SourceFavoriteWriteResult.Confirmed).changed)
                assertTrue(result.observedPresent)
            } else assertEquals(SourceFavoriteUnresolvedReason.STATE_UNPROVED, (result as SourceFavoriteWriteResult.Unresolved).reason)
            assertEquals(listOf(false to 1, true to 1), h.listRequests)
            assertEquals(1, h.accepts)
            assertEquals(1, h.mutations)
            assertEquals(2, h.stateIds.distinct().size)
            assertSame(result, h.settled)
        }
    }

    private class Harness(val desired: Boolean = true, val method: NetworkMethod = NetworkMethod.POST, paged: Boolean = false) {
        private val policy = projectionPolicy().let { root ->
            val favorites = root.getValue("favorites").jsonObject
            JsonObject(root + ("favorites" to JsonObject(favorites + listOf("add", "remove").associateWith { action ->
                val sequence = favorites.getValue(action).jsonObject
                JsonObject(sequence + mapOf("mutate" to buildJsonObject { put("origin", "https://source.example"); put("method", method.name) }) +
                    if (paged) mapOf("stateRead" to favorites.getValue("read"), "verifyRead" to favorites.getValue("read")) else emptyMap())
            })))
        }
        private val pkg = projectionPackage(policy)
        private val native = SourceFavoriteNativePolicy(pkg.sourcePolicy)
        private val reads = SourcePolicyReadExecution(pkg.sourcePolicy)
        private val grant = SourceNetworkGrant(projectionSource, pkg.manifest.version.original, projectionOrigins, SourceCookieMode.NONE, emptySet(),
            maxConcurrentRequests = 1, requestTimeoutMs = 1000, maxResponseBytes = 65536, protectedSurfaces = reads.surfaces,
            protectedReadRules = reads.grantedRules, protectedNativeRules = native.grantedRules, protectedMutationRules = native.mutationRules)
        var present = !desired
        var observedAccount = "account"
        var accepts = 0; var mutations = 0
        var live = true; var uncertain = false; var applyMutation = true; var retireAtBuilder = false
        var authorization = false; var cookieHeader = false; var badField: String? = null
        var builderBody: String? = null; var mutationBody: String? = null; var mutationAuthorization: String? = null
        var settled: SourceFavoriteWriteResult? = null
        val stateIds = mutableListOf<String>()
        var beforePages: List<List<String>>? = null
        var afterPages: List<List<String>>? = null
        var failListPage: Int? = null
        var targetProofComplete = true
        var targetRecordId: String? = "record"
        val listRequests = mutableListOf<Pair<Boolean, Int>>()
        val omittedRowPages = mutableSetOf<Pair<Boolean, Int>>()
        private val gateway = HostNetworkGateway(HostHttpTransport { error("Ordinary fallback is forbidden") },
            nativeSingleHandoff = HostNativeSingleHandoffTransport { request ->
                requireNotNull(request.nativeAcceptance).invoke()
                if (request.url.path == "/mutation") {
                    mutations++; mutationBody = request.body?.decodeToString(); mutationAuthorization = request.headers["Authorization"]
                    if (applyMutation) present = desired
                    if (uncertain) throw HostNetworkException(HostNetworkError.TRANSPORT)
                }
                val body = when {
                    request.url.path.endsWith("-preflight") -> "raw-private-token"
                    request.url.path.startsWith("/favorites") -> {
                        val page = request.url.path.substringAfterLast('/').toIntOrNull() ?: 1
                        val after = mutations != 0
                        listRequests += after to page
                        if (page == failListPage) throw HostNetworkException(HostNetworkError.TRANSPORT)
                        val pages = (if (after) afterPages else beforePages) ?: listOf(if (present) listOf("book") else emptyList())
                        val books = pages.getOrNull(page - 1) ?: error("Unexpected page $page after=$after")
                        buildJsonObject {
                            put("books", JsonArray(books.map(::JsonPrimitive)))
                            put("accountId", observedAccount)
                            put("omittedRows", (after to page) in omittedRowPages)
                            put("complete", page == pages.size)
                            put("nextCursor", if (page == pages.size) JsonNull else JsonPrimitive("next-$page"))
                        }.toString()
                    }
                    else -> "mutation response is not state evidence"
                }
                HostHttpResponse(200, request.url, HostResponseHeaders.of("content-type" to "text/plain"), body.encodeToByteArray())
            })
        private val lease = SourceFavoriteWriteLease(projectionSource, "book", "account", desired, pkg.packageSha256,
            pkg.manifest.version.original, requireNotNull(pkg.effectiveGrantFingerprint), 1, 1, "authority")
        private val token = lease.directActionToken({ accepts++; true }, { settled = it })
        private val executor = SourceFavoriteWriteExecution(pkg, native, { if (!live) throw SourceProjectionException(SourceFailureCodeV1.CANCELLED) },
            { function, response, input ->
                val id = input.getValue("requestId")
                when (function) {
                    "buildFavoriteMutationV1" -> {
                        builderBody = response?.text
                        if (retireAtBuilder) live = false
                        val headers = buildJsonObject {
                            if (authorization) put("Authorization", "Bearer raw-private-token")
                            if (cookieHeader) put("Cookie", "forbidden")
                        }
                        val request = buildJsonObject {
                            put("url", if (badField == "origin") "https://foreign.example/mutation" else "https://source.example/mutation")
                            put("method", method.name); put("decode", "utf-8"); put("cache", "network-only"); put("headers", headers)
                            if (method == NetworkMethod.POST) put("form", buildJsonObject { put("csrf", requireNotNull(response?.text)) })
                        }
                        JsonObject(input.filterKeys { it in setOf("schemaVersion", "sourceId", "requestId", "bookId", "accountId", "action") } +
                            mapOf("request" to request) + (badField?.takeUnless { it == "origin" }?.let { mapOf(it to JsonPrimitive("wrong")) } ?: emptyMap()))
                    }
                    "parseAccountV1" -> {
                        val page = page(response)
                        projectionRoot("""{"schemaVersion":1,"sourceId":"$projectionSource","requestId":$id,"state":"authenticated","account":{"id":${page.getValue("accountId")},"displayName":"Account"}}""")
                    }
                    "parseFavoriteStateV1" -> {
                        stateIds.add(id.jsonPrimitive.content)
                        val page = page(response)
                        val found = page.getValue("books").jsonArray.any { it.jsonPrimitive.content == "book" }
                        if (!found && page.getValue("omittedRows").jsonPrimitive.boolean) {
                            projectionRoot("""{"kind":"error","sourceId":"$projectionSource","requestId":$id,"code":"incomplete"}""")
                        } else {
                            val complete = page.getValue("complete").jsonPrimitive.boolean || found && targetProofComplete
                            val record = if (complete && found) targetRecordId?.let(::JsonPrimitive) ?: JsonNull else JsonNull
                            projectionRoot("""{"sourceId":"$projectionSource","requestId":$id,"bookId":"book","accountId":${page.getValue("accountId")},"observedPresent":${if (complete) found.toString() else "null"},"recordId":$record,"complete":$complete}""")
                        }
                    }
                    "parseFavoritesPageV1" -> {
                        val page = page(response)
                        val items = page.getValue("books").jsonArray.joinToString(prefix = "[", postfix = "]") { value ->
                            val book = value.jsonPrimitive.content
                            val record = (if (book == "book") targetRecordId else "record-$book")?.let(::JsonPrimitive) ?: JsonNull
                            """{"summary":${projectionSummary(book)},"recordId":$record,"metadataRevision":null}"""
                        }
                        projectionRoot("""{"schemaVersion":1,"sourceId":"$projectionSource","requestId":$id,"accountId":${page.getValue("accountId")},"topology":"flat","items":$items,"nextCursor":${page.getValue("nextCursor")},"complete":${page.getValue("complete")}}""")
                    }
                    else -> error("Unexpected export $function")
                }
            })
        private fun page(response: SourceNetworkResponse?) = Json.parseToJsonElement(requireNotNull(response?.text)).jsonObject
        suspend fun execute() = executor.execute(BookIdentity.Remote(projectionSource, "book"), desired, token, gateway, grant)
    }
}
