/*
 * SPDX-FileCopyrightText: 2026 Tsuyomi Contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package org.tsuyomi.source.extensionmanager

import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test
import org.tsuyomi.shared.sourcecontract.*

class SourceProjectionJsonCodecTest {
    @Test fun favoriteMembershipCompletenessDefaultsStrictlyAndIsIndependentOfPagination() {
        val root = projectionRoot("""{"schemaVersion":1,"sourceId":"$projectionSource","requestId":"request","accountId":null,"topology":"flat","items":[],"nextCursor":null,"complete":true}""")
        fun decode(value: JsonObject) = SourceProjectionJsonCodec.favorites(value, projectionSource, "request", null, null, projectionOrigins)
        assertTrue(decode(root).membershipComplete)
        for (complete in listOf(true, false)) {
            val page = JsonObject(root + mapOf("complete" to JsonPrimitive(complete),
                "nextCursor" to if (complete) JsonNull else JsonPrimitive("next")))
            for (membership in listOf(true, false)) {
                assertEquals(membership, decode(JsonObject(page + ("membershipComplete" to JsonPrimitive(membership)))).membershipComplete)
            }
        }
        for (value in listOf(JsonNull, JsonPrimitive("false"), JsonPrimitive(0), JsonObject(emptyMap()))) {
            assertEquals(SourceFailureCodeV1.MALFORMED, assertThrows(SourceProjectionException::class.java) {
                decode(JsonObject(root + ("membershipComplete" to value)))
            }.code)
        }
    }
    @Test fun rawBodyCredentialsReachTrustedProducerWithoutNativeSiteReparse() {
        val body = """<script>window.session='private';</script>{"Variables":{"formhash":"private","unknown":{"x":1}}}"""
        val original = projectionResponse("https://source.example/arbitrary").copy(text = body)
        assertSame(original, SourceProjectionJsonCodec.rawResponse(original))
        assertEquals(body, SourceProjectionJsonCodec.boundedBody(body))
    }
    @Test fun rawResponseStillRequiresLiveBoundedTextEnvelope() {
        for (response in listOf(projectionResponse("https://source.example/").copy(cacheState = NetworkCacheState.FRESH),
            projectionResponse("https://source.example/").copy(text = null, bytes = byteArrayOf(1)))) {
            assertThrows(IllegalArgumentException::class.java) { SourceProjectionJsonCodec.rawResponse(response) }
        }
        assertThrows(SourceProjectionException::class.java) { SourceProjectionJsonCodec.boundedBody("x".repeat(16 * 1024 * 1024 + 1)) }
    }
    @Test fun normalizedJsonRejectsDuplicatesMalformedUnicodeAndDepth() {
        for (raw in listOf("""{"x":1,"x":2}""", """{"x":"\ud800"}""", "{" + "\"x\":[".repeat(32) + "0")) {
            assertThrows(Exception::class.java) { SourceProjectionJsonCodec.decode(raw) }
        }
    }
    @Test fun accountIdentityIsEchoedAndUnavailableIdIsHonest() {
        val root = projectionRoot("""{"schemaVersion":1,"sourceId":"$projectionSource","requestId":"request","state":"authenticated","account":{"id":null,"displayName":"Reader"}}""")
        assertEquals(Triple("authenticated", null, "Reader"), SourceProjectionJsonCodec.account(root, projectionSource, "request"))
        assertThrows(IllegalArgumentException::class.java) { SourceProjectionJsonCodec.account(root, projectionSource, "other") }
    }
    @Test fun publicMediaCanUseNewCdnButAuthenticatedMediaCannotBorrowOrigin() {
        val public = SourceSearchJsonCodec.media(projectionRoot("""{"url":"https://new-cdn.example/image.png"}"""), projectionOrigins)
        assertEquals(MediaPurpose.PUBLIC, public.purpose)
        assertThrows(IllegalArgumentException::class.java) {
            SourceSearchJsonCodec.media(projectionRoot("""{"url":"https://new-cdn.example/image.png","purpose":"source-authenticated"}"""), projectionOrigins)
        }
    }
    @Test fun normalizedForumKeepsCapturedBookAndPageIdentity() {
        val request = SourceForumRequestV1(projectionSource, "attempt", "thread", "thread", SourceForumTargetV1.PhysicalPage(2))
        val limits = requireNotNull(projectionPackage().sourcePolicy?.forum).limits
        assertEquals(2, SourceProjectionJsonCodec.forum(projectionForum(), request, projectionOrigins, limits).physicalPage)
        assertThrows(IllegalArgumentException::class.java) {
            SourceProjectionJsonCodec.forum(projectionForum(physicalPage = 3), request, projectionOrigins, limits)
        }
    }
    @Test fun normalizedCatalogueMetadataMayReferToOmittedTrustedSourceRow() {
        val request = SourceForumRequestV1(projectionSource, "attempt", "86420", "86420", SourceForumTargetV1.PhysicalPage(1))
        val limits = requireNotNull(projectionPackage().sourcePolicy?.forum).limits
        val page = SourceProjectionJsonCodec.forum(projectionCataloguePage(), request, projectionOrigins, limits, 2)
        assertEquals("102", page.catalogueSource?.postId)
        assertEquals("102", page.candidates.single().provenancePostId)
    }
    @Test fun normalizedCatalogueOwnerAndCandidateProvenanceMustStillAgree() {
        val request = SourceForumRequestV1(projectionSource, "attempt", "86420", "86420", SourceForumTargetV1.PhysicalPage(1))
        val limits = requireNotNull(projectionPackage().sourcePolicy?.forum).limits
        val root = projectionCataloguePage()
        val source = root.getValue("catalogueSource").jsonObject
        val foreign = JsonObject(root + ("catalogueSource" to JsonObject(source + ("authorId" to JsonPrimitive("foreign")))))
        assertThrows(IllegalArgumentException::class.java) { SourceProjectionJsonCodec.forum(foreign, request, projectionOrigins, limits, 2) }
        val candidate = root.getValue("candidates").jsonArray.single().jsonObject
        val wrong = JsonObject(root + ("candidates" to JsonArray(listOf(JsonObject(candidate + ("provenancePostId" to JsonPrimitive("foreign")))))))
        assertThrows(IllegalArgumentException::class.java) { SourceProjectionJsonCodec.forum(wrong, request, projectionOrigins, limits, 2) }
    }
    @Test fun forumV2SingleKnownNullBoundaryPreservesNegotiatedSchema() {
        val page = decodeCatalogue(projectionCataloguePage())
        assertEquals(2, page.schemaVersion)
        assertNull(page.candidates.single().nextStartPid)
    }
    @Test fun forumV3RequiresAnExactOpaqueAllAuthorPostOrderWithoutReorderingPhysicalBody() {
        val posts = listOf(projectionCataloguePost("10"), projectionCataloguePost("opaque", author = "other"),
            projectionCataloguePost("5"), projectionCataloguePost("20"))
        val legacy = projectionCataloguePage(posts = posts)
        val root = JsonObject(legacy + mapOf("schemaVersion" to JsonPrimitive(3),
            "postOrder" to JsonArray(listOf("5", "opaque", "10", "20").map(::JsonPrimitive))))
        val request = SourceForumRequestV1(projectionSource, "attempt", "86420", "86420", SourceForumTargetV1.PhysicalPage(1))
        val limits = requireNotNull(projectionPackage().sourcePolicy?.forum).limits
        val admitted = SourceProjectionJsonCodec.forum(root, request, projectionOrigins, limits, 3)
        assertEquals(3, admitted.schemaVersion)
        assertEquals(listOf("5", "opaque", "10", "20"), admitted.postOrder)
        assertEquals(listOf("10", "opaque", "5", "20"), admitted.document.blocks.map { (it as ReaderBlock.Post).postId })
        for (order in listOf(listOf("10", "5", "20"), listOf("10", "opaque", "5", "5"),
            listOf("10", "opaque", "5", "foreign"), emptyList())) {
            assertThrows(IllegalArgumentException::class.java) {
                SourceProjectionJsonCodec.forum(JsonObject(root + ("postOrder" to JsonArray(order.map(::JsonPrimitive)))),
                    request, projectionOrigins, limits, 3)
            }
        }
        assertThrows(IllegalArgumentException::class.java) {
            SourceProjectionJsonCodec.forum(JsonObject(root - "postOrder"), request, projectionOrigins, limits, 3)
        }
        assertThrows(IllegalArgumentException::class.java) {
            SourceProjectionJsonCodec.forum(JsonObject(legacy + ("postOrder" to root.getValue("postOrder"))),
                request, projectionOrigins, limits, 2)
        }
        assertNull(SourceProjectionJsonCodec.forum(legacy, request, projectionOrigins, limits, 2).postOrder)
    }
    @Test fun forumV2RejectsMissingBoundaryRatherThanTreatingItAsTerminal() {
        val root = projectionCataloguePage()
        val candidate = root.getValue("candidates").jsonArray.single().jsonObject
        val missing = JsonObject(root + ("candidates" to JsonArray(listOf(JsonObject(candidate - "nextStartPid")))))
        assertThrows(IllegalArgumentException::class.java) { decodeCatalogue(missing) }
    }
    @Test fun forumV2DuplicatePointerMemberIsRejectedBeforeNormalizedDecoding() {
        val raw = projectionCataloguePage().toString().replace("\"nextStartPid\":null", "\"nextStartPid\":null,\"nextStartPid\":null")
        assertThrows(Exception::class.java) { SourceProjectionJsonCodec.decode(raw, physicalPage = true) }
    }

    @Test fun forumV2RejectsDuplicateIncomingMissingTargetDisconnectedAndCyclicPointers() {
        fun candidate(id: String, next: String?): JsonObject = buildJsonObject {
            put("entryId", "chapter-$id"); put("label", id); put("startPid", id); put("provenancePostId", "102")
            put("displayOrder", id.single().code); put("nextStartPid", next?.let(::JsonPrimitive) ?: JsonNull)
        }
        val malformed = listOf(
            listOf(candidate("a", "c"), candidate("b", "c"), candidate("c", null)),
            listOf(candidate("a", "missing")),
            listOf(candidate("a", null), candidate("b", null)),
            listOf(candidate("a", "b"), candidate("b", "a")),
            listOf(candidate("a", null), candidate("b", "c"), candidate("c", "b")),
            listOf(candidate("a", "a")),
        )
        for (candidates in malformed) {
            val root = JsonObject(projectionCataloguePage() + ("candidates" to JsonArray(candidates)))
            assertThrows(RuntimeException::class.java) { decodeCatalogue(root) }
        }
        val authored = listOf(candidate("c", null), candidate("a", "b"), candidate("b", "c"))
        val page = decodeCatalogue(JsonObject(projectionCataloguePage() + ("candidates" to JsonArray(authored))))
        assertEquals(listOf("c", "a", "b"), page.candidates.map { it.startPid })
        assertEquals(listOf(null, "b", "c"), page.candidates.map { it.nextStartPid })
    }
    @Test fun completeLargeV2CatalogueRetainsAuthoredOrderExactPointersAndSelectedSource() {
        val limits = requireNotNull(projectionPackage(projectionForumPolicy(4096, 2), "1.5.0").sourcePolicy?.forum).limits
        val request = SourceForumRequestV1(projectionSource, "attempt", "86420", "86420", SourceForumTargetV1.PhysicalPage(1))
        for (count in listOf(257, 4096)) {
            val root = largeCatalogue(count)
            val page = SourceProjectionJsonCodec.forum(root, request, projectionOrigins, limits, 2)
            assertEquals(count, page.candidates.size)
            assertTrue(page.candidatesComplete)
            assertEquals(2, page.schemaVersion)
            assertEquals("102", page.catalogueSource!!.postId)
            assertEquals((count - 1 downTo 0).map { "exact-pid-$it" }, page.candidates.map { it.startPid })
            assertEquals((count - 1 downTo 0).map { if (it + 1 == count) null else "exact-pid-${it + 1}" }, page.candidates.map { it.nextStartPid })
            assertTrue(page.candidates.all { it.provenancePostId == "102" })
        }
        val narrow = requireNotNull(projectionPackage(projectionForumPolicy(257, 2), "1.5.0").sourcePolicy?.forum).limits
        assertEquals(SourceFailureCodeV1.CAPPED, assertThrows(SourceProjectionException::class.java) {
            SourceProjectionJsonCodec.forum(largeCatalogue(258), request, projectionOrigins, narrow, 2)
        }.code)
        assertThrows(IllegalArgumentException::class.java) { SourceProjectionJsonCodec.forum(largeCatalogue(4097), request, projectionOrigins, limits, 2) }
        for ((field, value) in listOf("provenancePostId" to JsonPrimitive("foreign"), "nextStartPid" to JsonPrimitive("missing"))) {
            val root = largeCatalogue(257)
            val candidates = root.getValue("candidates").jsonArray.toMutableList()
            candidates[256] = JsonObject(candidates[256].jsonObject + (field to value))
            assertThrows(RuntimeException::class.java) {
                SourceProjectionJsonCodec.forum(JsonObject(root + ("candidates" to JsonArray(candidates))), request, projectionOrigins, limits, 2)
            }
        }
        for (count in listOf(256, 257)) {
            val root = largeCatalogue(count)
            val v1 = JsonObject((root - "catalogueSource") + mapOf("schemaVersion" to JsonPrimitive(1),
                "candidates" to JsonArray(root.getValue("candidates").jsonArray.map {
                    JsonObject((it.jsonObject - "nextStartPid") + ("provenancePostId" to JsonPrimitive("101")))
                })))
            if (count == 256) assertEquals(count, SourceProjectionJsonCodec.forum(v1, request, projectionOrigins, limits, 1).candidates.size)
            else assertThrows(IllegalArgumentException::class.java) { SourceProjectionJsonCodec.forum(v1, request, projectionOrigins, limits, 1) }
        }
    }

    private fun largeCatalogue(count: Int): JsonObject = JsonObject(projectionCataloguePage() + ("candidates" to JsonArray((count - 1 downTo 0).map { index ->
        buildJsonObject {
            put("entryId", "authored-$index"); put("label", "Chapter $index"); put("startPid", "exact-pid-$index")
            put("provenancePostId", "102"); put("displayOrder", count - 1 - index)
            put("nextStartPid", if (index + 1 == count) JsonNull else JsonPrimitive("exact-pid-${index + 1}"))
        }
    })))

    private fun decodeCatalogue(root: JsonObject): SourceForumPage = SourceProjectionJsonCodec.forum(root,
        SourceForumRequestV1(projectionSource, "attempt", "86420", "86420", SourceForumTargetV1.PhysicalPage(1)),
        projectionOrigins, requireNotNull(projectionPackage().sourcePolicy?.forum).limits, 2)

    @Test fun normalizedFailureDoesNotTurnIntoSuccess() {
        val failure = assertThrows(SourceProjectionException::class.java) {
            SourceProjectionJsonCodec.failure(projectionRoot("""{"kind":"error","sourceId":"$projectionSource","requestId":"request","code":"verification-required"}"""), projectionSource, "request")
        }
        assertEquals(SourceFailureCodeV1.VERIFICATION_REQUIRED, failure.code)
    }
}
