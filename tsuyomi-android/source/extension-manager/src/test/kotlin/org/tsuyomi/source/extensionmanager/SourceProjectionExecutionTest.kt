/*
 * SPDX-FileCopyrightText: 2026 Tsuyomi Contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package org.tsuyomi.source.extensionmanager

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test
import org.tsuyomi.core.network.ProtectedSourceRequestContext
import org.tsuyomi.shared.sourcecontract.*

class SourceProjectionExecutionTest {
    @Test fun separateListPullsRequireSeparateFreshAccountObservations() = runBlocking {
        val harness = Harness(); harness.authenticated()
        val first = harness.execution.account(harness.lease)
        harness.execution.beginList("history.read", first)
        failure(SourceFailureCodeV1.INVALID_INPUT) { harness.execution.beginList("favorites.read", first) }
        assertEquals(1, harness.requests.size)
        val second = harness.execution.account(harness.lease)
        assertNotEquals(first.requestId, second.requestId)
        harness.execution.beginList("favorites.read", second)
        assertEquals(2, harness.requests.size)
    }

    @Test fun cancelledListParserCannotResumeOrPublishItsTraversal() = runBlocking {
        val harness = Harness(); harness.authenticated()
        val traversal = harness.execution.beginList("favorites.read", harness.execution.account(harness.lease))
        val parserEntered = CompletableDeferred<Unit>()
        harness.parse = { _, _ -> parserEntered.complete(Unit); delay(1000); error("Cancelled parser resumed") }
        val pending = async { harness.execution.favorites(traversal) }
        parserEntered.await(); pending.cancelAndJoin()
        assertTrue(pending.isCancelled); assertEquals(2, harness.requests.size)
        failure(SourceFailureCodeV1.INVALID_INPUT) { harness.execution.favorites(traversal) }
        failure(SourceFailureCodeV1.INCOMPLETE) { harness.execution.listPublication(traversal) }
        assertEquals(2, harness.requests.size)
    }

    @Test fun exhaustedParentDeadlineRetiresBeforeAnyBuilderOrGet() = runBlocking {
        val harness = Harness()
        val operation = harness.execution.beginForum(harness.lease, "thread", "thread", SourceForumOperationPurpose.PAGE)
        failure(SourceFailureCodeV1.CAPPED) { harness.execution.forum(operation, SourceForumTargetV1.Post("pid-2"), 0) }
        assertTrue(harness.requests.isEmpty()); assertTrue(harness.parserRequests.isEmpty())
        failure(SourceFailureCodeV1.CANCELLED) { harness.execution.forum(operation, SourceForumTargetV1.Post("pid-2")) }
    }

    @Test fun parentDeadlineIncludesResolutionParserAndNeverResetsForSecondGet() = runBlocking {
        val harness = Harness()
        harness.parse = { function, request ->
            assertEquals("parseForumPostResolutionV1", function)
            delay(1000)
            projectionRoot("""{"schemaVersion":1,"sourceId":"$projectionSource","requestId":"${request.getValue("requestId").jsonPrimitive.content}","threadId":"thread","pid":"pid-2","physicalPage":2}""")
        }
        val operation = harness.execution.beginForum(harness.lease, "thread", "thread", SourceForumOperationPurpose.PAGE)
        failure(SourceFailureCodeV1.CAPPED) { harness.execution.forum(operation, SourceForumTargetV1.Post("pid-2"), 100) }
        assertEquals(1, harness.requests.size)
        failure(SourceFailureCodeV1.CANCELLED) { harness.execution.forum(operation, SourceForumTargetV1.Post("pid-2")) }
        assertEquals(1, harness.requests.size)
    }

    @Test fun callerCancellationDuringResolutionRetiresWithoutDeadlineReclassification() = runBlocking {
        val harness = Harness()
        val parserEntered = CompletableDeferred<Unit>()
        harness.parse = { _, _ -> parserEntered.complete(Unit); delay(1000); error("Cancelled parser resumed") }
        val operation = harness.execution.beginForum(harness.lease, "thread", "thread", SourceForumOperationPurpose.PAGE)
        val pending = async { harness.execution.forum(operation, SourceForumTargetV1.Post("pid-2")) }
        parserEntered.await(); pending.cancelAndJoin()
        assertTrue(pending.isCancelled); assertEquals(1, harness.requests.size)
        failure(SourceFailureCodeV1.CANCELLED) { harness.execution.forum(operation, SourceForumTargetV1.Post("pid-2")) }
        assertEquals(1, harness.requests.size)
    }

    @Test fun findpostRedirectIsObservedNeverFollowedAndCrossOriginStillFails() = runBlocking {
        val base = projectionPolicy()
        fun field(name: String, binding: String) = JsonObject(mapOf("name" to JsonPrimitive(name), "presence" to JsonPrimitive("required"),
            "value" to JsonObject(mapOf("kind" to JsonPrimitive("binding"), "name" to JsonPrimitive(binding), "type" to JsonPrimitive("id")))))
        val original = base.getValue("account").jsonObject.getValue("read").jsonObject
        val resolve = JsonObject((original - "accept") + mapOf(
            "path" to JsonArray(listOf(JsonObject(mapOf("kind" to JsonPrimitive("literal"), "value" to JsonPrimitive("resolve"))))),
            "query" to JsonArray(listOf(field("tid", "threadId"), field("pid", "pid"))),
            "queryEncoding" to JsonPrimitive("utf-8"), "decode" to JsonPrimitive("utf-8"),
            "referrer" to JsonNull, "redirects" to JsonArray(emptyList())))
        val route = JsonObject(mapOf("operation" to JsonPrimitive("forum.resolve"), "read" to resolve, "filters" to JsonArray(emptyList())))
        val policy = JsonObject(base + ("nativeReads" to JsonObject(mapOf("version" to JsonPrimitive(1), "routes" to JsonArray(listOf(route))))))
        val packageInfo = projectionPackage(policy)
        val rules = SourcePolicyReadExecution(packageInfo.sourcePolicy)
        val grant = org.tsuyomi.core.network.SourceNetworkGrant(projectionSource, "1.0.0", projectionOrigins,
            SourceCookieMode.NONE, emptySet(), maxConcurrentRequests = 1, requestTimeoutMs = 1000, maxResponseBytes = 1024,
            protectedReadRules = rules.grantedRules, protectedSurfaces = rules.surfaces)
        var transports = 0; val observed = mutableListOf<String?>(); var location = "https://source.example/mobile?page=9"
        val transport = org.tsuyomi.core.network.HostHttpTransport { request ->
            transports++
            org.tsuyomi.core.network.HostHttpResponse(302, request.url,
                org.tsuyomi.core.network.HostResponseHeaders.of("location" to location), byteArrayOf())
        }
        val gateway = org.tsuyomi.core.network.HostNetworkGateway(
            org.tsuyomi.core.network.HostHttpTransport { error("Protected resolution used ordinary transport") },
            nativeSingleHandoff = org.tsuyomi.core.network.HostNativeSingleHandoffTransport { request ->
                requireNotNull(request.nativeAcceptance).invoke()
                transport.execute(request)
            },
        )
        val lease = SourceReadLease(projectionSource, packageInfo.packageSha256, requireNotNull(packageInfo.effectiveGrantFingerprint), 1, 1, "synthetic-keyed-authority") {}
        val execution = SourceProjectionExecution(packageInfo, projectionOrigins, rules, Any(), { it.admission() },
            call = { function, response, request ->
                if (function == "buildForumPageRequestV1") {
                    projectionRoot("""{"url":"https://source.example/resolve?tid=thread&pid=pid-2","method":"GET","decode":"utf-8","cache":"network-only"}""")
                } else {
                    assertEquals("parseForumPostResolutionV1", function); observed += response?.observedRedirect
                    projectionRoot("""{"kind":"error","sourceId":"$projectionSource","requestId":"${request.getValue("requestId").jsonPrimitive.content}","code":"incomplete"}""")
                }
            }, network = { captured, request, context, custody -> gateway.request(grant, request, protectedContext = context,
                cookieCustody = custody, admission = { captured.admission() }) }, captureCookieCustody = { operation ->
                gateway.captureCookieCustody(grant, operation, rules.context(operation, null, 1).request.url) })
        failure(SourceFailureCodeV1.INCOMPLETE) {
            execution.forum(execution.beginForum(lease, "thread", "thread", SourceForumOperationPurpose.PAGE), SourceForumTargetV1.Post("pid-2"))
        }
        assertEquals(1, transports); assertEquals(listOf<String?>(location), observed)
        location = "https://other.example/mobile?page=9"
        try {
            execution.forum(execution.beginForum(lease, "thread", "thread", SourceForumOperationPurpose.PAGE), SourceForumTargetV1.Post("pid-2"))
            fail("Expected cross-origin redirect failure")
        } catch (error: org.tsuyomi.core.network.HostNetworkException) { assertEquals(org.tsuyomi.core.network.HostNetworkError.REDIRECT_DISALLOWED, error.error) }
        assertEquals(2, transports); assertEquals(1, observed.size)
    }

    private class Harness(policy: JsonObject = projectionPolicy()) {
        val packageInfo = projectionPackage(policy)
        val owner = Any()
        var live = true
        var parse: suspend (String, JsonObject) -> JsonObject = { _, _ -> error("Unexpected parser") }
        var build: (String, JsonObject) -> JsonObject = { _, _ ->
            projectionRoot("""{"url":"https://source.example/thread","method":"GET","decode":"utf-8","cache":"network-only"}""")
        }
        var responseText: String = "synthetic fixture"
        val requests = mutableListOf<SourceNetworkRequest>()
        val requestRoles = mutableListOf<String?>()
        val parserRequests = mutableListOf<Pair<String, JsonObject>>()
        val parserResponses = mutableListOf<Pair<String, SourceNetworkResponse?>>()
        val lease = SourceReadLease(projectionSource, packageInfo.packageSha256, requireNotNull(packageInfo.effectiveGrantFingerprint), 1, 1, "synthetic-keyed-authority") { if (!live) throw SourceProjectionException(SourceFailureCodeV1.CANCELLED) }
        private val policyExecution = SourcePolicyReadExecution(packageInfo.sourcePolicy)
        private val grant = org.tsuyomi.core.network.SourceNetworkGrant(projectionSource, "1.0.0", projectionOrigins,
            SourceCookieMode.NONE, emptySet(), maxConcurrentRequests = 1, requestTimeoutMs = 1000, maxResponseBytes = 1024,
            protectedReadRules = policyExecution.grantedRules, protectedSurfaces = policyExecution.surfaces)
        private val gateway = org.tsuyomi.core.network.HostNetworkGateway(
            org.tsuyomi.core.network.HostHttpTransport { error("Parser harness supplies its response directly") },
            nativeCookieAuthorityKey = javax.crypto.spec.SecretKeySpec(ByteArray(32) { 1 }, "HmacSHA256"))
        val execution = SourceProjectionExecution(packageInfo, projectionOrigins, policyExecution, owner,
            admit = { captured -> captured.admission() },
            call = { function, response, request ->
                parserRequests += function to request
                parserResponses += function to response
                if (function == "buildForumPageRequestV1" || function == "buildForumBoundaryRequestV1" || function == "buildHomeRequestV2") {
                    assertNull(response)
                    build(function, request)
                } else { assertNotNull(response); parse(function, request) }
            },
            network = { captured, request, context, custody ->
                custody?.admit()
                captured.admission(); if (context != null) assertEquals(context.request, request)
                assertEquals(NetworkCacheMode.NETWORK_ONLY, request.cache)
                requestRoles += context?.rule?.operation
                requests += request; projectionResponse(request.url).copy(text = responseText)
            }, captureCookieCustody = { operation ->
                gateway.captureCookieCustody(grant, operation, policyExecution.context(operation, null, 1).request.url,
                    allowResponseEvolution = packageInfo.sourcePolicy?.favorites?.writeIdentity?.mode == "credential-bound") })
        fun authenticated() {
            parse = { function, request ->
                assertEquals("parseAccountV1", function)
                JsonObject(SourceProjectionJsonCodec.request(projectionSource, request.getValue("requestId").jsonPrimitive.content) + mapOf("state" to JsonPrimitive("authenticated"), "account" to JsonObject(mapOf("id" to JsonNull, "displayName" to JsonPrimitive("Reader")))))
            }
        }
    }
    private suspend fun failure(code: SourceFailureCodeV1, action: suspend () -> Unit) {
        try { action(); fail("Expected source failure") } catch (error: SourceProjectionException) { assertEquals(code, error.code) }
    }
    @Test fun physicalInitialPageUsesOneGetAndSameResponseForReaderAndNavigation() = runBlocking {
        val harness = Harness()
        harness.parse = { function, request -> assertEquals("parseForumPageV1", function); projectionForum(request.getValue("requestId").jsonPrimitive.content, 1) }
        val operation = harness.execution.beginForum(harness.lease, "thread", "thread", SourceForumOperationPurpose.PAGE)
        val page = harness.execution.forum(operation, SourceForumTargetV1.PhysicalPage(1))
        assertEquals(1, harness.requests.size); assertEquals("page-1", page.document.identity.contentId)
        assertEquals("page-1", page.navigation.catalogueEntries.single().contentId)
        assertEquals(listOf("buildForumPageRequestV1", "parseForumPageV1"), harness.parserRequests.map { it.first })
    }

    @Test fun negotiatedV2UsesOneSameResponseNativeAdmissionAndReturnsOnlyTypedProof() = runBlocking {
        val policy = projectionPolicy()
        val h = Harness(JsonObject(policy + ("forum" to JsonObject(policy.getValue("forum").jsonObject + ("pageVersion" to JsonPrimitive(2))))))
        h.responseText = requireNotNull(projectionCatalogueResponse(projectionCatalogueRow("101", metadata = ",\"number\":1"),
            projectionCatalogueRow("102", metadata = ",\"number\":99"), projectionCatalogueRow("103", metadata = ",\"number\":2")).text)
        h.parse = { function, request ->
            assertEquals("parseForumPageV2", function)
            assertEquals(JsonPrimitive(1), request["schemaVersion"])
            projectionCataloguePage(requestId = request.getValue("requestId").jsonPrimitive.content)
        }
        val operation = h.execution.beginForum(h.lease, "86420", "86420", SourceForumOperationPurpose.PAGE)
        val page = h.execution.forum(operation, SourceForumTargetV1.PhysicalPage(1))
        assertEquals(ForumCatalogueSource(ForumCatalogueSourceKind.LISTED_SECOND, "102", "7", 1, 99), page.catalogueSource)
        assertFalse(page.document.blocks.filterIsInstance<ReaderBlock.Post>().any { it.postId == "102" })
        assertEquals(1, h.requests.size)
        assertEquals(listOf("buildForumPageRequestV1", "parseForumPageV2"), h.parserRequests.map { it.first })
        h.execution.forumPublication(operation)
    }

    @Test fun forgedV2ProofRetiresOriginalOperationBeforeDeliveryWithoutAnotherGet() = runBlocking {
        for (raw in listOf(projectionCatalogueResponse(projectionCatalogueRow("101", metadata = ",\"number\":3"),
            projectionCatalogueRow("102", metadata = ",\"number\":99"), projectionCatalogueRow("103", metadata = ",\"number\":2")),
            projectionCatalogueResponse(projectionCatalogueRow("101", metadata = ",\"number\":1"),
                projectionCatalogueRow("102", "8", ",\"number\":99"), projectionCatalogueRow("103", metadata = ",\"number\":2")))) {
            val policy = projectionPolicy()
            val h = Harness(JsonObject(policy + ("forum" to JsonObject(policy.getValue("forum").jsonObject + ("pageVersion" to JsonPrimitive(2))))))
            h.responseText = requireNotNull(raw.text)
            h.parse = { _, request -> projectionCataloguePage(requestId = request.getValue("requestId").jsonPrimitive.content) }
            val operation = h.execution.beginForum(h.lease, "86420", "86420", SourceForumOperationPurpose.PAGE)
            failure(SourceFailureCodeV1.MALFORMED) { h.execution.forum(operation, SourceForumTargetV1.PhysicalPage(1)) }
            failure(SourceFailureCodeV1.CANCELLED) { h.execution.forumPublication(operation) }
            failure(SourceFailureCodeV1.CANCELLED) { h.execution.forum(operation, SourceForumTargetV1.PhysicalPage(1)) }
            assertEquals(1, h.requests.size)
        }
    }
    @Test fun postUsesExactlyTwoGetsFreshAttemptIdsAndRetainsOriginalPid() = runBlocking {
        val harness = Harness()
        harness.parse = { function, request ->
            val id = request.getValue("requestId").jsonPrimitive.content
            assertEquals(JsonPrimitive("pid-2"), request.getValue("target").jsonObject["pid"])
            if (function == "parseForumPostResolutionV1") {
                assertEquals(JsonNull, request["resolvedPhysicalPage"])
                projectionRoot("""{"schemaVersion":1,"sourceId":"$projectionSource","requestId":"$id","threadId":"thread","pid":"pid-2","physicalPage":2}""")
            } else { assertEquals(JsonPrimitive(2), request["resolvedPhysicalPage"]); projectionForum(id) }
        }
        val operation = harness.execution.beginForum(harness.lease, "thread", "thread", SourceForumOperationPurpose.PAGE)
        assertEquals(2, harness.execution.forum(operation, SourceForumTargetV1.Post("pid-2")).physicalPage)
        assertEquals(2, harness.requests.size)
        val builders = harness.parserRequests.filter { it.first == "buildForumPageRequestV1" }.map { it.second }
        assertNotEquals(builders[0]["requestId"], builders[1]["requestId"])
        assertEquals(builders[0]["target"], builders[1]["target"])
        failure(SourceFailureCodeV1.CAPPED) { harness.execution.forum(operation, SourceForumTargetV1.Post("pid-2")) }
        assertEquals(2, harness.requests.size)
    }
    @Test fun wrongResolutionAndCancelledLeaseNeverIssuePhysicalFallback() = runBlocking {
        for (cancelled in listOf(false, true)) {
            val harness = Harness()
            harness.parse = { _, request ->
                if (cancelled) harness.live = false
                projectionRoot("""{"schemaVersion":1,"sourceId":"$projectionSource","requestId":"${request.getValue("requestId").jsonPrimitive.content}","threadId":"thread","pid":"wrong","physicalPage":2}""")
            }
            val operation = harness.execution.beginForum(harness.lease, "thread", "thread", SourceForumOperationPurpose.PAGE)
            failure(if (cancelled) SourceFailureCodeV1.CANCELLED else SourceFailureCodeV1.MALFORMED) { harness.execution.forum(operation, SourceForumTargetV1.Post("pid-2")) }
            assertEquals(1, harness.requests.size)
            failure(SourceFailureCodeV1.CANCELLED) { harness.execution.forum(operation, SourceForumTargetV1.Post("pid-2")) }
            assertEquals(1, harness.requests.size)
        }
    }
    @Test fun metadataOnlyPidResolutionNeverFetchesPhysicalBody() = runBlocking {
        val h = Harness()
        h.parse = { function, request ->
            assertEquals("parseForumPostResolutionV1", function)
            projectionRoot("""{"schemaVersion":1,"sourceId":"$projectionSource","requestId":"${request.getValue("requestId").jsonPrimitive.content}","threadId":"thread","pid":"pid-2","physicalPage":2}""")
        }
        val operation = h.execution.beginForum(h.lease, "thread", "thread", SourceForumOperationPurpose.PAGE)
        assertEquals(2, h.execution.forumResolvePost(operation, "pid-2", 1000).physicalPage)
        assertEquals(1, h.requests.size)
        assertEquals(listOf("buildForumPageRequestV1", "parseForumPostResolutionV1"), h.parserRequests.map { it.first })
    }

    @Test fun boundaryMetadataRequiresCapturedOwnerAndExplicitProofForMissingCount() {
        val request = SourceForumBoundaryRequestV1(projectionSource, "boundary", "thread", "thread", "owner", 1)
        fun evidence(kind: String, pages: String, owner: String = "owner") = projectionRoot("""{"schemaVersion":1,"sourceId":"$projectionSource","requestId":"boundary","remoteBookId":"thread","threadId":"thread","ownerId":"$owner","ownerPage":1,"ownerPages":$pages,"lastPid":"pid-2","kind":"$kind"}""")
        assertEquals("explicitEnd", SourceProjectionJsonCodec.boundary(evidence("explicitEnd", "null"), request).kind)
        assertEquals(2, SourceProjectionJsonCodec.boundary(evidence("lastOwner", "2"), request).ownerPages)
        for (invalid in listOf(evidence("lastOwner", "null"), evidence("lastOwner", "2", "foreign"))) {
            try { SourceProjectionJsonCodec.boundary(invalid, request); fail("Invalid boundary must not be admitted") }
            catch (_: IllegalArgumentException) { }
        }
    }

    @Test fun admittedBoundaryPageSkipsOnlyResolverAfterIndependentOwnerProof() = runBlocking {
        val h = boundaryHarness()
        val operation = h.execution.beginForum(h.lease, "thread", "thread", SourceForumOperationPurpose.PAGE)
        val boundary = h.execution.forumBoundary(operation, "owner", 1000) {
            assertEquals(listOf("forum.boundary"), h.requestRoles)
            2
        }
        assertEquals(SourceForumBoundaryV1("pid-2", 2, "lastOwner"), boundary)
        h.execution.forumPublication(operation)
        assertEquals(listOf("forum.boundary"), h.requestRoles)
        assertEquals(1, h.requests.size)
        assertEquals(listOf("buildForumBoundaryRequestV1", "parseForumBoundaryV1"), h.parserRequests.map { it.first })
    }

    @Test fun missingAdmittedBoundaryPageKeepsOneMetadataResolverAndNoPhysicalGet() = runBlocking {
        val h = boundaryHarness()
        val operation = h.execution.beginForum(h.lease, "thread", "thread", SourceForumOperationPurpose.PAGE)
        val boundary = h.execution.forumBoundary(operation, "owner", 1000) { null }
        assertEquals(SourceForumBoundaryV1("pid-2", 2, "lastOwner"), boundary)
        h.execution.forumPublication(operation)
        assertEquals(listOf("forum.boundary", "forum.resolve"), h.requestRoles)
        assertEquals(2, h.requests.size)
        assertEquals(listOf("buildForumBoundaryRequestV1", "parseForumBoundaryV1", "buildForumPageRequestV1", "parseForumPostResolutionV1"),
            h.parserRequests.map { it.first })
    }

    @Test fun retiredOrCancelledSuspendedBoundaryHintCannotResolveOrPublish() = runBlocking {
        for (cancelled in listOf(false, true)) {
            val h = boundaryHarness()
            val operation = h.execution.beginForum(h.lease, "thread", "thread", SourceForumOperationPurpose.PAGE)
            val entered = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            var boundary: SourceForumBoundaryV1? = null
            val pending = async {
                try {
                    boundary = h.execution.forumBoundary(operation, "owner", 1000) {
                        entered.complete(Unit)
                        release.await()
                        2
                    }
                    null
                } catch (failure: SourceProjectionException) {
                    failure.code
                }
            }
            entered.await()
            assertEquals(listOf("forum.boundary"), h.requestRoles)
            if (cancelled) {
                pending.cancelAndJoin()
                assertTrue(pending.isCancelled)
            } else {
                h.live = false
                release.complete(Unit)
                assertEquals(SourceFailureCodeV1.CANCELLED, pending.await())
            }
            assertNull(boundary)
            failure(SourceFailureCodeV1.CANCELLED) { h.execution.forumPublication(operation) }
            assertEquals(listOf("forum.boundary"), h.requestRoles)
            assertEquals(1, h.requests.size)
        }
    }

    private fun boundaryHarness(): Harness {
        val base = projectionPolicy()
        fun literal(value: String) = JsonObject(mapOf("kind" to JsonPrimitive("literal"), "value" to JsonPrimitive(value)))
        fun binding(name: String, type: String = "id") = JsonObject(mapOf("name" to JsonPrimitive(name), "presence" to JsonPrimitive("required"),
            "value" to JsonObject(mapOf("kind" to JsonPrimitive("binding"), "name" to JsonPrimitive(name), "type" to JsonPrimitive(type)))))
        fun route(operation: String, path: String, fields: List<JsonObject>): JsonObject {
            val read = JsonObject(base.getValue("account").jsonObject.getValue("read").jsonObject + mapOf(
                "path" to JsonArray(listOf(literal(path))), "query" to JsonArray(fields)))
            return JsonObject(mapOf("operation" to JsonPrimitive(operation), "read" to read, "filters" to JsonArray(emptyList())))
        }
        val routes = listOf(
            route("forum.boundary", "boundary", listOf(binding("threadId"), binding("ownerId"), binding("page", "positiveInteger"))),
            route("forum.resolve", "resolve", listOf(binding("threadId"), binding("pid"))),
        )
        return Harness(JsonObject(base + ("nativeReads" to JsonObject(mapOf("version" to JsonPrimitive(1), "routes" to JsonArray(routes)))))).apply {
            build = { function, request ->
                val thread = request.getValue("threadId").jsonPrimitive.content
                val url = if (function == "buildForumBoundaryRequestV1") {
                    "https://source.example/boundary?threadId=$thread&ownerId=${request.getValue("ownerId").jsonPrimitive.content}&page=${request.getValue("ownerPage").jsonPrimitive.int}"
                } else {
                    "https://source.example/resolve?threadId=$thread&pid=${request.getValue("target").jsonObject.getValue("pid").jsonPrimitive.content}"
                }
                projectionRoot("""{"url":"$url","method":"GET","decode":"utf-8","cache":"network-only"}""")
            }
            parse = { function, request ->
                val id = request.getValue("requestId").jsonPrimitive.content
                when (function) {
                    "parseForumBoundaryV1" -> projectionRoot("""{"schemaVersion":1,"sourceId":"$projectionSource","requestId":"$id","remoteBookId":"thread","threadId":"thread","ownerId":"owner","ownerPage":1,"ownerPages":1,"lastPid":"pid-2","kind":"lastOwner"}""")
                    "parseForumPostResolutionV1" -> projectionRoot("""{"schemaVersion":1,"sourceId":"$projectionSource","requestId":"$id","threadId":"thread","pid":"pid-2","physicalPage":2}""")
                    else -> error("Boundary discovery decoded physical content")
                }
            }
        }
    }

    @Test fun separateFreshDisplayOnlyAccountAllowsListsButRetiredOrOtherClientProofCannotPublish() = runBlocking {
        val harness = Harness(); harness.authenticated()
        val account = harness.execution.account(harness.lease)
        assertNull(account.accountId); assertEquals("Reader", account.displayName); assertEquals(1, harness.requests.size)
        val traversal = harness.execution.beginList("favorites.read", account)
        harness.parse = { function, request ->
            assertEquals("parseFavoritesPageV1", function)
            assertNotEquals(account.requestId, request.getValue("requestId").jsonPrimitive.content)
            projectionRoot("""{"schemaVersion":1,"sourceId":"$projectionSource","requestId":"${request.getValue("requestId").jsonPrimitive.content}","accountId":null,"topology":"flat","items":[],"nextCursor":null,"complete":true}""")
        }
        assertTrue(harness.execution.favorites(traversal).complete)
        harness.execution.listPublication(traversal)
        val other = Harness()
        failure(SourceFailureCodeV1.LOGIN_REQUIRED) { other.execution.beginList("favorites.read", account) }
        assertTrue(other.requests.isEmpty())
        harness.live = false
        failure(SourceFailureCodeV1.CANCELLED) { harness.execution.listPublication(traversal) }
    }
    @Test fun credentialReadOnlyReconciliationRequiresSameResponseAccountForEveryCompleteListPage() = runBlocking {
        val h = Harness(projectionPolicy("native-credential-favorite-toggle")); h.authenticated()
        val account = h.execution.account(h.lease)
        val traversal = h.execution.beginList("favorites.read", account)
        h.parse = { function, request ->
            val id = request.getValue("requestId").jsonPrimitive.content
            if (function == "parseAccountV1") projectionRoot("""{"schemaVersion":1,"sourceId":"$projectionSource","requestId":"$id","state":"authenticated","account":{"id":null,"displayName":"Reader"}}""")
            else projectionRoot("""{"schemaVersion":1,"sourceId":"$projectionSource","requestId":"$id","accountId":null,"topology":"flat","items":[],"nextCursor":null,"complete":true}""")
        }
        assertTrue(h.execution.favorites(traversal).complete)
        h.execution.listPublication(traversal)
        assertEquals(2, h.requests.size)
        assertNotEquals(account.requestId, h.parserRequests.last().second.getValue("requestId").jsonPrimitive.content)
        assertSame(h.parserResponses[h.parserResponses.lastIndex - 1].second, h.parserResponses.last().second)
        h.live = false
        failure(SourceFailureCodeV1.CANCELLED) { h.execution.listPublication(traversal) }
    }

    @Test fun credentialReconciliationRejectsAnonymousReplacementAndNullableListIdentityConflicts() = runBlocking {
        for (failureMode in listOf("anonymous", "replacement", "list")) {
            val h = Harness(projectionPolicy("native-credential-favorite-toggle")); h.authenticated()
            val traversal = h.execution.beginList("favorites.read", h.execution.account(h.lease))
            h.parse = { function, request ->
                val id = request.getValue("requestId").jsonPrimitive.content
                if (function == "parseAccountV1") {
                    val authenticated = failureMode != "anonymous"
                    projectionRoot("""{"schemaVersion":1,"sourceId":"$projectionSource","requestId":"$id","state":"${if (authenticated) "authenticated" else "anonymous"}","account":${if (!authenticated) "null" else """{"id":${if (failureMode == "replacement") "\"replacement\"" else "null"},"displayName":"Reader"}"""}}""")
                } else projectionRoot("""{"schemaVersion":1,"sourceId":"$projectionSource","requestId":"$id","accountId":"invented","topology":"flat","items":[],"nextCursor":null,"complete":true}""")
            }
            failure(SourceFailureCodeV1.MALFORMED) { h.execution.favorites(traversal) }
            failure(SourceFailureCodeV1.INCOMPLETE) { h.execution.listPublication(traversal) }
            failure(SourceFailureCodeV1.INVALID_INPUT) { h.execution.favorites(traversal) }
            assertEquals(2, h.requests.size)
        }
    }

    @Test fun credentialPartialOrParserRetiredListCannotPublishReconciliation() = runBlocking {
        for (retired in listOf(false, true)) {
            val h = Harness(projectionPolicy("native-credential-favorite-toggle")); h.authenticated()
            val traversal = h.execution.beginList("favorites.read", h.execution.account(h.lease))
            h.parse = { function, request ->
                val id = request.getValue("requestId").jsonPrimitive.content
                if (function == "parseAccountV1") projectionRoot("""{"schemaVersion":1,"sourceId":"$projectionSource","requestId":"$id","state":"authenticated","account":{"id":null,"displayName":"Reader"}}""")
                else {
                    if (retired) h.live = false
                    projectionRoot("""{"schemaVersion":1,"sourceId":"$projectionSource","requestId":"$id","accountId":null,"topology":"flat","items":[{"summary":${projectionSummary()},"recordId":null,"metadataRevision":null}],"nextCursor":${if (retired) "null" else "\"next\""},"complete":$retired}""")
                }
            }
            if (retired) failure(SourceFailureCodeV1.CANCELLED) { h.execution.favorites(traversal) }
            else assertFalse(h.execution.favorites(traversal).complete)
            failure(SourceFailureCodeV1.INCOMPLETE) { h.execution.listPublication(traversal) }
            assertEquals(2, h.requests.size)
        }
    }

    @Test fun listLineageOwnsNativePageOrdinalRejectsRepeatedBooksAndCannotPublishPartial() = runBlocking {
        val harness = Harness(); harness.authenticated()
        val traversal = harness.execution.beginList("history.read", harness.execution.account(harness.lease))
        harness.parse = { _, request -> projectionRoot("""{"schemaVersion":1,"sourceId":"$projectionSource","requestId":"${request.getValue("requestId").jsonPrimitive.content}","accountId":null,"items":[{"summary":${projectionSummary()},"chapter":{"chapterId":"chapter","title":"Chapter","canonicalUrl":"https://source.example/book/thread/chapter"},"precision":"chapter","remoteReadAt":null}],"nextCursor":"next-${traversal.page}","complete":false}""") }
        harness.execution.history(traversal)
        assertEquals(2, traversal.page)
        failure(SourceFailureCodeV1.INCOMPLETE) { harness.execution.listPublication(traversal) }
        failure(SourceFailureCodeV1.INCOMPLETE) { harness.execution.history(traversal) }
        failure(SourceFailureCodeV1.INCOMPLETE) { harness.execution.listPublication(traversal) }
    }
}
