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
import org.tsuyomi.source.extensionmanager.SourceForumCandidateV1
import org.tsuyomi.source.extensionmanager.SourceForumCoverV1
import org.tsuyomi.source.extensionmanager.SourceForumNavigationEntryV1
import org.tsuyomi.source.extensionmanager.SourceForumNavigationV1
import org.tsuyomi.source.extensionmanager.SourceForumPage

class ForumCacheCodecTest {
    private val book = BookIdentity.Remote("org.tsuyomi.test.forum", "thread")
    private val lease = ForumSourceLease(book, "thread", "package", "grant", "credential", "a".repeat(64), "navigation", "owner")
    private val document = ReaderDocument(DocumentIdentity(book, "physical-1", "revision"), "Thread", listOf(
        ReaderBlock.Post("post-a", "post-a", authorId = "owner", blocks = listOf(ReaderBlock.Paragraph("body-a", "Canonical body"))),
        ReaderBlock.Post("post-b", "post-b", authorId = "reader", blocks = listOf(ReaderBlock.Paragraph("body-b", "Canonical reply"))),
    ), kind = ReaderDocumentKind.THREAD_PAGE)
    private val sidecar = listOf(ForumPostPresentation("post-a", "https://forum.example/avatar.png", listOf(
        ReaderBlock.Paragraph("signature-a", "Not canonical progress text"),
        ReaderBlock.Image("signature-image", ReaderResourceRef.RemoteHttps("https://forum.example/signature.png", MediaPurpose.PUBLIC), width = 4, height = 6),
    ), MediaPurpose.PUBLIC))
    private val candidates = listOf(ForumCatalogueCandidate("chapter-a", "First", "post-a", "post-a", 0, "post-c"),
        ForumCatalogueCandidate("chapter-b", "Second", "post-c", "post-a", 1))

    @Test fun historicalAndCurrentVerifierLeasesDecodeButKeepEveryCacheIdentityDistinct() {
        assertEquals(1, lease.verifierVersion)
        val current = lease.copy(verifierVersion = 2)
        assertEquals(lease, ForumCacheCodec.decodeLease(ForumCacheCodec.lease(lease)))
        assertEquals(current, ForumCacheCodec.decodeLease(ForumCacheCodec.lease(current)))
        val ordered = lease.copy(verifierVersion = 3)
        assertEquals(ordered, ForumCacheCodec.decodeLease(ForumCacheCodec.lease(ordered)))
        assertNotEquals(ForumCacheCodec.key(current, "page:1"), ForumCacheCodec.key(ordered, "page:1"))
        for (unsupported in listOf(0, 4)) assertTrue(runCatching {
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
            sidecar, candidates, true, null, ForumCoverEvidence.Present("https://forum.example/actual-cover.png", "post-a", MediaPurpose.PUBLIC), 1000, catalogueBoundariesAvailable = true)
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
        val legacy = JsonObject(encoded + mapOf(
            "presentation" to JsonArray(encoded.getValue("presentation").jsonArray.map { JsonObject(it.jsonObject - "avatarPurpose") }),
            "cover" to JsonObject(encoded.getValue("cover").jsonObject - "purpose")))
        val old = ForumCacheCodec.decodePage(JsonObject(legacy - "catalogueBoundariesAvailable"), lease)
        assertFalse(old.catalogueBoundariesAvailable)
        assertEquals(MediaPurpose.SOURCE_AUTHENTICATED, old.postPresentation.single().avatarPurpose)
        assertEquals(MediaPurpose.SOURCE_AUTHENTICATED, (old.coverEvidence as ForumCoverEvidence.Present).purpose)
    }
    @Test fun postOrderRoundTripBindsDependenciesWithoutChangingListedPhysicalDocuments() {
        val current = lease.copy(verifierVersion = 3)
        val page = cachePage().copy(catalogueBoundariesAvailable = true, postOrder = listOf("post-b", "post-a"))
        val encoded = ForumCacheCodec.page(current, page)
        val restored = ForumCacheCodec.decodePage(encoded, current)
        assertEquals(page, restored)
        assertEquals(document, restored.document)
        assertEquals(listOf("post-b", "post-a"), restored.chronologicalPosts.map { (it as ReaderBlock.Post).postId })
        assertNotEquals(org.tsuyomi.reader.engine.forumPageDependency(page),
            org.tsuyomi.reader.engine.forumPageDependency(page.copy(postOrder = listOf("post-a", "post-b"))))
        for (ids in listOf(listOf("post-a"), listOf("post-a", "post-a"), listOf("post-a", "foreign"))) {
            assertThrows(IllegalArgumentException::class.java) {
                ForumCacheCodec.decodePage(JsonObject(encoded + ("postOrder" to JsonArray(ids.map(::JsonPrimitive)))), current)
            }
        }
        val historical = ForumCacheCodec.decodePage(JsonObject(encoded - "postOrder"), current)
        assertNull(historical.postOrder)
        assertEquals(document.blocks, historical.chronologicalPosts)
        assertEquals(document, historical.document)
        val old = current.copy(verifierVersion = 2)
        val dependency = org.tsuyomi.reader.engine.forumPageDependency(historical)
        val entries = candidates.map { VerifiedForumEntry(it) }
        val oldCatalogue = VerifiedForumCatalogue(old,
            org.tsuyomi.reader.engine.forumCatalogueFingerprint(old, entries, listOf(dependency)),
            Instant.EPOCH, entries, listOf(dependency))
        val rebound = ForumCacheCodec.decodeCatalogue(ForumCacheCodec.catalogue(oldCatalogue), current)
        assertEquals(current, rebound.lease)
        assertNotEquals(oldCatalogue.fingerprint, rebound.fingerprint)
        assertEquals(entries, rebound.entries)
        assertEquals(oldCatalogue.dependencies, rebound.dependencies)
        assertNotEquals(ForumCacheCodec.key(old, "span:${oldCatalogue.fingerprint}:chapter-a"),
            ForumCacheCodec.key(current, "span:${rebound.fingerprint}:chapter-a"))
    }
    @Test fun completeLargeV2CacheRetainsAllAuthoredRowsBoundariesSourceAndVerifierWithoutUpgradeByFlag() {
        val current = lease.copy(verifierVersion = 2)
        val entries = (4095 downTo 0).map { index -> ForumCatalogueCandidate("entry-$index", "Chapter $index", "exact-$index",
            "raw-directory", 4095 - index, if (index == 4095) null else "exact-${index + 1}") }
        val page = cachePage().copy(candidates = entries, catalogueBoundariesAvailable = true)
        val encoded = ForumCacheCodec.page(current, page)
        val sdk = SourceForumPage(book.sourceId, "attempt", book.remoteBookId, page.threadId, page.physicalPage,
            page.ownerId, page.pageComplete, page.nextPhysicalPage, page.threadEnd, page.document,
            SourceForumNavigationV1(book.sourceId, book.remoteBookId, page.threadId, page.navigation.revision,
                page.navigation.catalogueEntries.map { SourceForumNavigationEntryV1(it.entryId, it.label, it.contentId,
                    it.physicalPage, it.order, "canonical", it.postId) }), emptyList(),
            entries.map { SourceForumCandidateV1(it.entryId, it.label, it.startPid, it.provenancePostId, it.displayOrder, it.nextStartPid) },
            page.candidatesComplete, page.catalogueSource, SourceForumCoverV1.Absent, page.normalizedBytes, 2)
        assertEquals(page, sdk.toReaderPage(book))
        assertThrows(IllegalArgumentException::class.java) { sdk.copy(schemaVersion = 1).toReaderPage(book) }
        val decoded = ForumCacheCodec.decodePage(encoded, current)
        assertEquals(page, decoded)
        assertEquals(entries, decoded.candidates)
        assertEquals(page.catalogueSource, decoded.catalogueSource)
        assertTrue(decoded.candidatesComplete)
        assertEquals(current, ForumCacheCodec.decodeLease(encoded.getValue("lease").jsonObject))
        assertThrows(IllegalArgumentException::class.java) { ForumCacheCodec.page(lease, page) }
        assertThrows(IllegalArgumentException::class.java) { ForumCacheCodec.decodePage(encoded, lease) }
        assertThrows(IllegalArgumentException::class.java) {
            ForumCacheCodec.decodePage(JsonObject(encoded + ("catalogueSource" to JsonNull)), current)
        }
        assertThrows(IllegalArgumentException::class.java) { page.copy(catalogueSource = null) }
        assertThrows(IllegalArgumentException::class.java) { page.copy(candidates = entries + entries.last().copy(entryId = "overflow", startPid = "overflow", displayOrder = 4096)) }
        val missing = JsonObject(encoded + ("candidates" to JsonArray(encoded.getValue("candidates").jsonArray.map {
            JsonObject(it.jsonObject - "nextStartPid")
        })))
        assertThrows(IllegalArgumentException::class.java) { ForumCacheCodec.decodePage(missing, current) }
        val dependency = ForumPageDependency(1, "physical-1", "revision", "b".repeat(64))
        val catalogue = VerifiedForumCatalogue(current, "c".repeat(64), Instant.EPOCH, entries.map { VerifiedForumEntry(it) }, listOf(dependency))
        val stored = ForumCacheCodec.catalogue(catalogue)
        assertEquals(catalogue, ForumCacheCodec.decodeCatalogue(stored, current))
        assertThrows(IllegalArgumentException::class.java) { ForumCacheCodec.decodeCatalogue(stored, lease) }
        assertThrows(IllegalArgumentException::class.java) { ForumCacheCodec.catalogue(catalogue.copy(lease = lease)) }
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
        val catalogue = VerifiedForumCatalogue(lease, "c".repeat(64), Instant.parse("2026-10-12T00:00:00Z"), entries, listOf(dependency))
        assertEquals(catalogue, ForumCacheCodec.decodeCatalogue(ForumCacheCodec.catalogue(catalogue), lease))
        val owner = document.copy(identity = DocumentIdentity(book, "owner-chapter-a", "revision"), blocks = document.blocks.take(1))
        val span = VerifiedForumSpan(lease, catalogue.fingerprint, "chapter-a", "post-a", "post-c", listOf("post-a"), dependencies, owner, sidecar)
        val decoded = ForumCacheCodec.decodeSpan(ForumCacheCodec.span(span), lease)
        assertEquals(span, decoded)
        assertEquals(sidecar, decoded.postPresentation)
        val unresolved = span.copy(endPidExclusive = null, document = owner.copy(kind = ReaderDocumentKind.THREAD_PAGE))
        val unresolvedReadBack = ForumCacheCodec.decodeSpan(ForumCacheCodec.span(unresolved), lease)
        assertEquals(unresolved, unresolvedReadBack)
        assertNull(unresolvedReadBack.endPidExclusive)
        assertEquals(ReaderDocumentKind.THREAD_PAGE, unresolvedReadBack.document.kind)
        assertEquals(lease, ForumCacheCodec.decodeLease(ForumCacheCodec.lease(lease)))
        listOf(lease.copy(packageRevision = "other-package"), lease.copy(grantRevision = "other-grant"),
            lease.copy(credentialRevision = "other-credential"), lease.copy(navigationRevision = "other-navigation"),
            lease.copy(sourceFingerprint = "d".repeat(64)), lease.copy(verifierVersion = 2)).forEach { changed ->
            assertNotEquals(ForumCacheCodec.lease(lease), ForumCacheCodec.lease(changed))
        }
    }
    @Test fun lazyCatalogueRoundTripDoesNotInventPhysicalLocations() {
        val dependency = ForumPageDependency(1, "physical-1", "revision", "b".repeat(64))
        val entries = candidates.map { VerifiedForumEntry(it) }
        val catalogue = VerifiedForumCatalogue(lease, org.tsuyomi.reader.engine.forumCatalogueFingerprint(lease, entries, listOf(dependency)),
            Instant.parse("2026-10-12T00:00:00Z"), entries, listOf(dependency))
        val decoded = ForumCacheCodec.decodeCatalogue(ForumCacheCodec.catalogue(catalogue), lease)
        assertEquals(catalogue, decoded)
        assertTrue(decoded.entries.all { it.physicalPage == null && it.contentId == null && it.postIndex == null })
    }
    @Test fun legacyCompleteLocationsMigrateChronologyWithoutChangingAuthoredDisplayOrder() {
        val dependency = ForumPageDependency(1, "physical-1", "revision", "b".repeat(64))
        val entries = listOf(VerifiedForumEntry(candidates[1].copy(displayOrder = 0), 3, "physical-3", 0),
            VerifiedForumEntry(candidates[0].copy(displayOrder = 1), 1, "physical-1", 1))
        val catalogue = VerifiedForumCatalogue(lease, "old-fingerprint", Instant.parse("2026-10-12T00:00:00Z"), entries, listOf(dependency))
        val encoded = ForumCacheCodec.catalogue(catalogue)
        val old = JsonObject((encoded - "catalogueFormat") + ("entries" to JsonArray(encoded.getValue("entries").jsonArray.map { value ->
            val entry = value.jsonObject
            JsonObject(entry + ("candidate" to JsonObject(entry.getValue("candidate").jsonObject - "nextStartPid")))
        })))
        val decoded = ForumCacheCodec.decodeCatalogue(old, lease)
        assertEquals(listOf("chapter-b", "chapter-a"), decoded.entries.map { it.candidate.entryId })
        assertNull(decoded.entries[0].candidate.nextStartPid)
        assertEquals("post-c", decoded.entries[1].candidate.nextStartPid)
        assertEquals(org.tsuyomi.reader.engine.forumCatalogueFingerprint(lease, decoded.entries, decoded.dependencies), decoded.fingerprint)
    }
    @Test fun knownCachedBoundaryRequiresExplicitPointerWhileLegacyMissingRemainsUnavailable() {
        val encoded = ForumCacheCodec.page(lease, cachePage().copy(catalogueBoundariesAvailable = true))
        val missing = JsonObject(encoded + ("candidates" to JsonArray(encoded.getValue("candidates").jsonArray.map {
            JsonObject(it.jsonObject - "nextStartPid")
        })))
        assertTrue(runCatching { ForumCacheCodec.decodePage(missing, lease) }.isFailure)
        val legacy = ForumCacheCodec.decodePage(JsonObject(missing - "catalogueBoundariesAvailable"), lease)
        assertFalse(legacy.catalogueBoundariesAvailable)
        assertTrue(legacy.candidates.all { it.nextStartPid == null })
    }

    @Test fun incompleteLegacyLocationsCannotInventChronology() {
        val dependency = ForumPageDependency(1, "physical-1", "revision", "b".repeat(64))
        val catalogue = VerifiedForumCatalogue(lease, "old-fingerprint", Instant.EPOCH, candidates.map { VerifiedForumEntry(it) }, listOf(dependency))
        val old = JsonObject(ForumCacheCodec.catalogue(catalogue) - "catalogueFormat")
        assertTrue(runCatching { ForumCacheCodec.decodeCatalogue(old, lease) }.isFailure)
    }

    @Test fun newCatalogueCannotSilentlyDiscardUnexpectedTargetDependencies() {
        val dependencies = listOf(ForumPageDependency(1, "physical-1", "revision", "b".repeat(64)),
            ForumPageDependency(3, "physical-3", "revision-3", "c".repeat(64)))
        val catalogue = VerifiedForumCatalogue(lease, "fingerprint", Instant.EPOCH, candidates.map { VerifiedForumEntry(it) }, dependencies)
        assertTrue(runCatching { ForumCacheCodec.decodeCatalogue(ForumCacheCodec.catalogue(catalogue), lease) }.isFailure)
    }

}
