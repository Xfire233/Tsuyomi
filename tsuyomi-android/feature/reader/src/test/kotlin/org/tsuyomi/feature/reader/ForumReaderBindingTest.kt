/*
 * SPDX-FileCopyrightText: 2026 Tsuyomi Contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package org.tsuyomi.feature.reader

import java.time.Instant
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.tsuyomi.reader.engine.ForumCatalogueState
import org.tsuyomi.reader.engine.ForumPageDependency
import org.tsuyomi.reader.engine.ForumReaderState
import org.tsuyomi.reader.engine.ForumReadingUnit
import org.tsuyomi.reader.engine.VerifiedForumCatalogue
import org.tsuyomi.reader.engine.VerifiedForumEntry
import org.tsuyomi.reader.engine.VerifiedForumSpan
import org.tsuyomi.shared.sourcecontract.forumOwnerContentId
import org.tsuyomi.shared.locator.DocumentIdentity
import org.tsuyomi.shared.model.BookIdentity
import org.tsuyomi.shared.sourcecontract.ReaderNavigationCountUnit
import org.tsuyomi.shared.sourcecontract.ForumCatalogueCandidate
import org.tsuyomi.shared.sourcecontract.ForumNavigationEntry
import org.tsuyomi.shared.sourcecontract.ForumReaderCapabilities
import org.tsuyomi.shared.sourcecontract.ForumSelectionRole
import org.tsuyomi.shared.sourcecontract.ForumSourceLease
import org.tsuyomi.shared.sourcecontract.ForumThreadNavigation
import org.tsuyomi.shared.sourcecontract.ForumStoryBoundary
import org.tsuyomi.shared.sourcecontract.ForumStoryBoundaryKind
import org.tsuyomi.reader.engine.forumRepliesContentId
import org.tsuyomi.shared.sourcecontract.ReaderBlock
import org.tsuyomi.shared.sourcecontract.ReaderDocument
import org.tsuyomi.shared.sourcecontract.ReaderDocumentKind
import org.tsuyomi.shared.sourcecontract.ReaderNavigationTarget

class ForumReaderBindingTest {
    @Test fun enabledAcceptedCatalogueExposesOnlyChaptersWithoutImplicitAdoptionAndCanReturnToPhysical() {
        val fixture = Fixture()
        val actions = mutableListOf<ForumReaderAction>()
        val physical = ForumReaderBinding(fixture.physical, actions::add)
        val rows = physical.navigationTargets("Physical pages", "Verified owner chapters")
        assertEquals(listOf(forumOwnerContentId("b"), forumOwnerContentId("a")), rows.map { it.contentId })
        assertTrue(rows.all { it.sectionTitle == "Verified owner chapters" })
        assertEquals(ReaderNavigationCountUnit.CHAPTER, physical.navigationCountUnit)
        assertTrue(actions.isEmpty()) // Building/projecting the catalogue does not adopt or mount anything.
        physical.select(rows.single { it.contentId == forumOwnerContentId("b") })
        assertEquals(listOf(ForumReaderAction.SelectOwner("b")), actions)
        assertEquals(ForumReadingUnit.Physical(1, "page-1"), physical.state.unit)
        assertNull(physical.state.adoptionOffer)

        val entry = fixture.catalogue.entries.first()
        val chapter = ReaderDocument(DocumentIdentity(fixture.book, forumOwnerContentId("b"), "span-body"), entry.candidate.label,
            listOf(ReaderBlock.Post("post-9002", "9002", authorId = "owner", blocks = listOf(ReaderBlock.Paragraph("body-9002", "Chapter B body")))))
        val span = VerifiedForumSpan(fixture.lease, fixture.catalogue.fingerprint, "b", entry.candidate.startPid,
            null, listOf(entry.candidate.startPid), listOf(fixture.catalogue.dependencies.last()), chapter, emptyList())
        val owner = ForumReaderBinding(fixture.physical.copy(document = chapter, unit = ForumReadingUnit.OwnerChapter("b", span)), actions::add)
        assertEquals(forumOwnerContentId("b"), owner.currentNavigationId())
        val disabled = owner.copy(state = owner.state.copy(catalogueEnabled = false))
        assertEquals(ReaderNavigationCountUnit.PAGE, disabled.navigationCountUnit)
        assertEquals(listOf("page-1", "page-2"), disabled.navigationTargets().map { it.contentId })
        assertEquals(owner.currentNavigationId(), disabled.currentNavigationId())
        disabled.select(disabled.navigationTargets().single { it.contentId == "page-2" })
        assertEquals(ForumReaderAction.SelectPhysical("page-2"), actions.last())
        assertTrue(actions.none { it == ForumReaderAction.OfferAdoption || it is ForumReaderAction.ConfirmAdoption })
    }

    @Test fun unverifiedEmptyDisabledAndRetiredCataloguesNeverExposeOrDispatchOwnerRows() {
        val fixture = Fixture()
        val actions = mutableListOf<ForumReaderAction>()
        val states = listOf(
            fixture.physical.copy(acceptedCatalogue = null, catalogue = ForumCatalogueState.Building(1, 2)),
            fixture.physical.copy(catalogueEnabled = false, catalogue = ForumCatalogueState.Disabled),
            fixture.physical.copy(acceptedCatalogue = fixture.catalogue.copy(entries = emptyList())),
        )
        for (state in states) {
            val boundary = ForumStoryBoundary(fixture.lease, "9001", 1, ForumStoryBoundaryKind.EXPLICIT_END)
            val binding = ForumReaderBinding(state.copy(storyBoundary = boundary), actions::add)
            assertEquals(listOf("page-1", "page-2"), binding.navigationTargets().map { it.contentId })
            assertEquals(ReaderNavigationCountUnit.PAGE, binding.navigationCountUnit)
            binding.select(ReaderNavigationTarget(forumOwnerContentId("b"), "Unverified or disabled target"))
        }
        val retired = ForumReaderBinding(fixture.physical.copy(retired = true), actions::add)
        assertTrue(retired.navigationTargets().isEmpty())
        retired.select(ReaderNavigationTarget("page-1", "Physical 1"))
        retired.select(ReaderNavigationTarget(forumOwnerContentId("b"), "Chapter B"))
        assertTrue(actions.isEmpty())
    }

    @Test fun evidencedStoryEndExposesExactlyOneStableTailRowAndAccessibleDirectIntent() {
        val f = Fixture()
        val boundary = ForumStoryBoundary(f.lease, "9001", 1, ForumStoryBoundaryKind.EXPLICIT_END)
        val actions = mutableListOf<ForumReaderAction>()
        val binding = ForumReaderBinding(f.physical.copy(storyBoundary = boundary, storyEnded = true), actions::add)
        val rows = binding.navigationTargets("Physical pages", "Story")
        assertEquals(listOf(forumOwnerContentId("b"), forumOwnerContentId("a"), forumRepliesContentId(f.lease.threadId)),
            rows.map { it.contentId })
        assertEquals(ReaderNavigationCountUnit.ENTRY, binding.navigationCountUnit)
        val tail = rows.single { it.contentId == forumRepliesContentId(f.lease.threadId) }
        binding.select(tail)
        assertEquals(ForumReaderAction.RequestTrailingReplies, actions.single())
        assertTrue(binding.adjacentNavigation().nextAvailable)
        val replies = ForumReaderBinding(binding.state.copy(unit = ForumReadingUnit.TrailingReplies(2, boundary)), actions::add)
        assertEquals(tail.contentId, replies.currentNavigationId())
        assertEquals(rows.map { it.contentId }, replies.navigationTargets().map { it.contentId })
        assertEquals(ReaderNavigationCountUnit.ENTRY, replies.navigationCountUnit)
        assertEquals(listOf(forumOwnerContentId("b"), forumOwnerContentId("a")),
            binding.copy(state = binding.state.copy(capabilities = binding.state.capabilities.copy(repliesMode = false)))
                .navigationTargets().map { it.contentId })
        assertEquals(ReaderNavigationCountUnit.CHAPTER,
            binding.copy(state = binding.state.copy(capabilities = binding.state.capabilities.copy(repliesMode = false)))
                .navigationCountUnit)
    }

    @Test fun scrollContinuationRequiresMountedTailAndSettledForumState() {
        val f = Fixture()
        val boundary = ForumStoryBoundary(f.lease, "9001", 1, ForumStoryBoundaryKind.EXPLICIT_END)
        val document = f.document.copy(identity = f.document.identity.copy(contentId = forumRepliesContentId(f.lease.threadId)),
            title = "后续回复")
        val confirmed = f.physical.copy(document = document, unit = ForumReadingUnit.TrailingReplies(1, boundary),
            storyBoundary = boundary, repliesEnabled = true)
        val actions = mutableListOf<ForumReaderAction>()
        val navigation = ForumReaderBinding(confirmed, actions::add).adjacentNavigation()
        assertTrue(navigation.scrollContinuationEnabled)
        assertTrue(navigation.previousAvailable)
        assertTrue(navigation.nextAvailable)
        assertTrue(actions.isEmpty())
        navigation.onNavigate(true, false)
        navigation.onNavigate(false, true)
        assertEquals(listOf(ForumReaderAction.Adjacent(true), ForumReaderAction.Adjacent(false, true)), actions)
        assertEquals(ReaderDocumentKind.THREAD_PAGE, document.kind)
        for (state in listOf(
            confirmed.copy(repliesEnabled = false),
            confirmed.copy(lease = f.lease.copy(ownerId = "replacement-owner")),
            confirmed.copy(document = document.copy(kind = ReaderDocumentKind.UNKNOWN)),
            confirmed.copy(unit = ForumReadingUnit.TrailingReplies(0, boundary)),
            confirmed.copy(storyBoundary = null),
            confirmed.copy(storyBoundary = boundary.copy(endPid = "another-pid")),
            confirmed.copy(unit = f.physical.unit),
            confirmed.copy(document = f.document),
            confirmed.copy(capabilities = confirmed.capabilities.copy(repliesMode = false)),
        )) assertTrue(!ForumReaderBinding(state, actions::add).adjacentNavigation().scrollContinuationEnabled)
        for (state in listOf(
            confirmed.copy(loading = true),
            confirmed.copy(retired = true),
            confirmed.copy(controlsVisible = true),
            confirmed.copy(adoptionOffer = org.tsuyomi.reader.engine.ForumAdoptionOffer("offer", f.catalogue.fingerprint, 0, 0, "a", "Chapter A")),
            confirmed.copy(failure = org.tsuyomi.reader.engine.ForumReaderFailure(org.tsuyomi.reader.engine.ForumFailureKind.TRANSIENT, "cancelled")),
        )) {
            val blocked = ForumReaderBinding(state, actions::add).adjacentNavigation()
            assertTrue(!blocked.scrollContinuationEnabled)
            assertTrue(!blocked.previousAvailable)
            assertTrue(!blocked.nextAvailable)
        }
        assertTrue(!ForumReaderBinding(confirmed.copy(unit = ForumReadingUnit.TrailingReplies(2, boundary)), actions::add)
            .adjacentNavigation().nextAvailable)
    }

    @Test fun ownerDirectionUsesProducerPointersWhileDirectoryKeepsAuthoredOrder() {
        val f = Fixture()
        for ((id, previous, next) in listOf(Triple("a", false, true), Triple("b", true, false))) {
            val entry = f.catalogue.entries.single { it.candidate.entryId == id }
            val span = VerifiedForumSpan(f.lease, f.catalogue.fingerprint, id, entry.candidate.startPid,
                entry.candidate.nextStartPid, listOf(entry.candidate.startPid), emptyList(), f.document, emptyList())
            val binding = ForumReaderBinding(f.physical.copy(unit = ForumReadingUnit.OwnerChapter(id, span))) {}
            assertEquals(previous, binding.adjacentNavigation().previousAvailable)
            assertEquals(next, binding.adjacentNavigation().nextAvailable)
            assertEquals(listOf(forumOwnerContentId("b"), forumOwnerContentId("a")),
                binding.navigationTargets().map { it.contentId })
        }
    }

    @Test fun unverifiedNaturalEndChapterRemainsNavigableWithoutChapterCompletion() {
        val f = Fixture()
        assertTrue(ForumReaderBinding(f.physical) {}.chapterContentComplete())
        assertTrue(!ForumReaderBinding(f.physical.copy(rootOnly = true)) {}.chapterContentComplete())
        for (kind in listOf(ReaderDocumentKind.CHAPTER, ReaderDocumentKind.THREAD_PAGE)) {
            val document = f.document.copy(kind = kind)
            val span = VerifiedForumSpan(f.lease, f.catalogue.fingerprint, "a", "9001",
                if (kind == ReaderDocumentKind.CHAPTER) "9002" else null, listOf("9001"), emptyList(), document, emptyList())
            val actions = mutableListOf<ForumReaderAction>()
            val binding = ForumReaderBinding(f.physical.copy(document = document, unit = ForumReadingUnit.OwnerChapter("a", span)), actions::add)
            assertEquals(kind == ReaderDocumentKind.CHAPTER, binding.chapterContentComplete())
            assertTrue(binding.adjacentNavigation().nextAvailable)
            binding.select(binding.navigationTargets().single { it.contentId == forumOwnerContentId("b") })
            assertEquals(listOf(ForumReaderAction.SelectOwner("b")), actions)
            assertNull(binding.state.failure)
        }
    }

    private class Fixture {
        val book = BookIdentity.Remote("org.tsuyomi.fixture", "original-book")
        val lease = ForumSourceLease(book, "thread", "package", "grant", "credential", "a".repeat(64), "navigation", "owner")
        val document = ReaderDocument(DocumentIdentity(book, "physical-1", "page-body-1"), "Thread",
            listOf(ReaderBlock.Post("post-9001", "9001", authorId = "owner", blocks = listOf(ReaderBlock.Paragraph("body-9001", "Reading body")))),
            kind = ReaderDocumentKind.THREAD_PAGE)
        val navigation = ForumThreadNavigation(book, lease.threadId, lease.navigationRevision, listOf(
            ForumNavigationEntry("page-1", "Physical 1", "physical-1", 1, 0, ForumSelectionRole.CANONICAL),
            ForumNavigationEntry("page-2", "Physical 2", "physical-2", 2, 1, ForumSelectionRole.CANONICAL),
        ))
        val catalogue = VerifiedForumCatalogue(lease, "b".repeat(64), Instant.EPOCH, listOf(
            VerifiedForumEntry(ForumCatalogueCandidate("b", "Chapter B", "9002", "9001", 0), 2, "physical-2", 0),
            VerifiedForumEntry(ForumCatalogueCandidate("a", "Chapter A", "9001", "9001", 1, "9002"), 1, "physical-1", 0),
        ), listOf(
            ForumPageDependency(1, "physical-1", "page-body-1", "c".repeat(64)),
            ForumPageDependency(2, "physical-2", "page-body-2", "d".repeat(64)),
        ))
        val physical = ForumReaderState(lease, ForumReaderCapabilities(ownerMode = true, repliesMode = true, ownerCatalogue = true),
            document = document, unit = ForumReadingUnit.Physical(1, "page-1"), navigation = navigation,
            catalogueEnabled = true, catalogue = ForumCatalogueState.Complete(catalogue), acceptedCatalogue = catalogue)
    }
}
