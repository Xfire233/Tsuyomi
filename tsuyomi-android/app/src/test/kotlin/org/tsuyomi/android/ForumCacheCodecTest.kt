/*
 * SPDX-FileCopyrightText: 2026 Tsuyomi Contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package org.tsuyomi.android

import java.time.Instant
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test
import org.tsuyomi.reader.engine.ForumPageDependency
import org.tsuyomi.reader.engine.VerifiedForumCatalogue
import org.tsuyomi.reader.engine.VerifiedForumEntry
import org.tsuyomi.reader.engine.VerifiedForumSpan
import org.tsuyomi.shared.locator.DocumentIdentity
import org.tsuyomi.shared.model.BookIdentity
import org.tsuyomi.shared.sourcecontract.*

class ForumCacheCodecTest {
    private val book = BookIdentity.Remote("org.tsuyomi.test.forum", "thread")
    private val lease = ForumSourceLease(book, "thread", "package", "grant", "credential", "a".repeat(64), "navigation", "owner")
    private val document = ReaderDocument(DocumentIdentity(book, "physical-1", "revision"), "Thread", listOf(
        ReaderBlock.Post("post-a", "post-a", authorId = "owner", blocks = listOf(ReaderBlock.Paragraph("body-a", "Canonical body"))),
        ReaderBlock.Post("post-b", "post-b", authorId = "reader", blocks = listOf(ReaderBlock.Paragraph("body-b", "Canonical reply"))),
    ), kind = ReaderDocumentKind.THREAD_PAGE)
    private val sidecar = listOf(ForumPostPresentation("post-a", "https://forum.example/avatar.png", listOf(
        ReaderBlock.Paragraph("signature-a", "Not canonical progress text"),
        ReaderBlock.Image("signature-image", ReaderResourceRef.RemoteHttps("https://forum.example/signature.png"), width = 4, height = 6),
    )))
    private val candidates = listOf(ForumCatalogueCandidate("chapter-a", "First", "post-a", "post-a", 0),
        ForumCatalogueCandidate("chapter-b", "Second", "post-c", "post-a", 1))

    @Test fun historicalAndCurrentVerifierLeasesDecodeButKeepEveryCacheIdentityDistinct() {
        assertEquals(1, lease.verifierVersion)
        val current = lease.copy(verifierVersion = 2)
        assertEquals(lease, ForumCacheCodec.decodeLease(ForumCacheCodec.lease(lease)))
        assertEquals(current, ForumCacheCodec.decodeLease(ForumCacheCodec.lease(current)))
        for (unsupported in listOf(0, 3)) assertTrue(runCatching {
            ForumCacheCodec.decodeLease(JsonObject(ForumCacheCodec.lease(lease) + ("verifier" to JsonPrimitive(unsupported))))
        }.isFailure)
        for (suffix in listOf("page:1", "post-index", "catalogue", "span:fingerprint:chapter-a", "story-boundary")) {
            assertNotEquals(SourceSearchStore.digest("${ForumCacheCodec.lease(lease)}\u0000$suffix"),
                SourceSearchStore.digest("${ForumCacheCodec.lease(current)}\u0000$suffix"))
        }
        val boundary = ForumStoryBoundary(lease, "post-a", 1, ForumStoryBoundaryKind.EXPLICIT_END)
        assertTrue(runCatching { ForumCacheCodec.decodeBoundary(ForumCacheCodec.boundary(boundary), current) }.isFailure)
    }

    @Test
    fun pageRoundTripPreservesTypedAliasesActualCoverAndSeparateDecorations() {
        val navigation = ForumThreadNavigation(book, "thread", lease.navigationRevision, listOf(
            ForumNavigationEntry("page-1", "Page 1", document.identity.contentId, 1, 0, ForumSelectionRole.CANONICAL),
            ForumNavigationEntry("post-alias", "Alias", document.identity.contentId, 1, 1, ForumSelectionRole.ALIAS, "post-a"),
            ForumNavigationEntry("page-2", "Page 2", "physical-2", 2, 2, ForumSelectionRole.CANONICAL),
        ))
        val page = ForumPageResult(book, "thread", 1, "owner", true, 2, false, document, navigation,
            sidecar, candidates, true, null, ForumCoverEvidence.Present("https://forum.example/actual-cover.png", "post-a"), 1000)
        val encoded = ForumCacheCodec.page(lease, page)
        val decoded = ForumCacheCodec.decodePage(encoded, lease)
        assertEquals(page, decoded)
        assertEquals(document, decoded.document)
        assertEquals("post-alias", decoded.navigation.entry("post-alias")?.entryId)
        assertEquals("page-2", decoded.navigation.adjacent("post-alias", true)?.entryId)
        assertEquals("Canonical body", (decoded.document.blocks.first() as ReaderBlock.Post).blocks.single().canonicalAnchorText())
        assertFalse(decoded.document.blocks.any { root -> root.nestedBlocks().any { it.blockId == "signature-a" } })
        assertFalse(encoded.toString().contains("requestId"))
        assertFalse(encoded.toString().contains("rawHtml"))
        assertFalse(encoded.toString().contains("cookie"))
    }

    @Test fun forgedCachedSourceOwnerRoleIndexFloorAndCandidateProvenanceAreRejectedWithoutLegacyFallback() {
        val encoded = ForumCacheCodec.page(lease, cachePage())
        val invalidSources = listOf(
            sourceRecord(author = "reader"),
            sourceRecord(postId = "post-a"),
            sourceRecord(kind = "first"),
            sourceRecord(kind = "listedSecond"),
            sourceRecord(kind = "listedSecond", index = 1),
            sourceRecord(floor = 3),
            sourceRecord(index = 2000),
            sourceRecord(kind = "unknown"),
            JsonObject(sourceRecord() - "floor"),
        )
        for (forged in invalidSources) {
            assertTrue("Forged cache proof must not become legacy null: $forged", runCatching {
                ForumCacheCodec.decodePage(JsonObject(encoded + ("catalogueSource" to forged)), lease)
            }.isFailure)
        }
        assertTrue(runCatching {
            ForumCacheCodec.decodePage(JsonObject(encoded + ("page" to JsonPrimitive(2))), lease)
        }.isFailure)
        assertTrue(runCatching {
            ForumCacheCodec.decodePage(JsonObject(encoded + ("candidates" to JsonArray(emptyList()))), lease)
        }.isFailure)
    }

    private fun cachePage() = ForumPageResult(book, "thread", 1, "owner", true, 2, false, document,
        ForumThreadNavigation(book, "thread", lease.navigationRevision, listOf(
            ForumNavigationEntry("page-1", "Page 1", "physical-1", 1, 0, ForumSelectionRole.CANONICAL),
        )), emptyList(), candidates.map { it.copy(provenancePostId = "raw-directory") }, true,
        ForumCatalogueSource(ForumCatalogueSourceKind.DECLARED_FLOOR_TWO, "raw-directory", "owner", 17, 2),
        ForumCoverEvidence.Absent, 1000)

    private fun sourceRecord(kind: String = "declaredFloorTwo", postId: String = "raw-directory", author: String = "owner",
        index: Int = 17, floor: Int = 2) = buildJsonObject {
        put("kind", kind); put("postId", postId); put("authorId", author); put("listedIndex", index); put("floor", floor)
    }

    @Test
    fun catalogueAndSpanRoundTripRetainEvidenceAndDoNotFlattenSignatureIntoBody() {
        val dependency = ForumPageDependency(1, document.identity.contentId, "revision", "b".repeat(64))
        val dependencies = listOf(dependency, ForumPageDependency(2, "physical-2", "revision-2", "e".repeat(64)))
        val entries = candidates.mapIndexed { index, candidate -> VerifiedForumEntry(candidate, index + 1, "physical-${index + 1}", 0) }
        val catalogue = VerifiedForumCatalogue(lease, "c".repeat(64), Instant.parse("2026-10-12T00:00:00Z"), entries, dependencies)
        assertEquals(catalogue, ForumCacheCodec.decodeCatalogue(ForumCacheCodec.catalogue(catalogue), lease))
        val owner = document.copy(identity = DocumentIdentity(book, "owner-chapter-a", "revision"), blocks = document.blocks.take(1))
        val span = VerifiedForumSpan(lease, catalogue.fingerprint, "chapter-a", "post-a", "post-c", listOf("post-a"), dependencies, owner, sidecar)
        val decoded = ForumCacheCodec.decodeSpan(ForumCacheCodec.span(span), lease)
        assertEquals(span, decoded)
        assertEquals(sidecar, decoded.postPresentation)
        assertEquals(lease, ForumCacheCodec.decodeLease(ForumCacheCodec.lease(lease)))
        listOf(lease.copy(packageRevision = "other-package"), lease.copy(grantRevision = "other-grant"),
            lease.copy(credentialRevision = "other-credential"), lease.copy(navigationRevision = "other-navigation"),
            lease.copy(sourceFingerprint = "d".repeat(64)), lease.copy(verifierVersion = 2)).forEach { changed ->
            assertNotEquals(ForumCacheCodec.lease(lease), ForumCacheCodec.lease(changed))
        }
    }
}
