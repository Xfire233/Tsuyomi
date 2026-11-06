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
