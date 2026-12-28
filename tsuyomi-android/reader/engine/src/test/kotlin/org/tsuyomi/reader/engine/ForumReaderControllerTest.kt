// SPDX-FileCopyrightText: 2026 Tsuyomi Contributors
// SPDX-License-Identifier: Apache-2.0
package org.tsuyomi.reader.engine

import kotlin.coroutines.Continuation
import kotlin.coroutines.EmptyCoroutineContext
import kotlin.coroutines.resume
import kotlin.coroutines.startCoroutine
import kotlin.coroutines.suspendCoroutine
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import org.tsuyomi.shared.locator.DocumentIdentity
import org.tsuyomi.shared.locator.LocatorPrecision
import org.tsuyomi.shared.locator.ReaderLocator
import org.tsuyomi.shared.model.BookIdentity
import org.tsuyomi.shared.sourcecontract.ForumCatalogueCandidate
import org.tsuyomi.shared.sourcecontract.ForumCatalogueSource
import org.tsuyomi.shared.sourcecontract.ForumCatalogueSourceKind
import org.tsuyomi.shared.sourcecontract.ForumCoverEvidence
import org.tsuyomi.shared.sourcecontract.ForumEvidenceException
import org.tsuyomi.shared.sourcecontract.ForumEvidenceFailureKind
import org.tsuyomi.shared.sourcecontract.ForumNavigationEntry
import org.tsuyomi.shared.sourcecontract.ForumPageResult
import org.tsuyomi.shared.sourcecontract.ForumPageTarget
import org.tsuyomi.shared.sourcecontract.ForumPostPresentation
import org.tsuyomi.shared.sourcecontract.ForumReaderCapabilities
import org.tsuyomi.shared.sourcecontract.ForumReaderLimits
import org.tsuyomi.shared.sourcecontract.ForumReaderOperation
import org.tsuyomi.shared.sourcecontract.ForumReaderSource
import org.tsuyomi.shared.sourcecontract.ForumSelectionRole
import org.tsuyomi.shared.sourcecontract.ForumSourceLease
import org.tsuyomi.shared.sourcecontract.ForumThreadNavigation
import org.tsuyomi.shared.sourcecontract.ForumStoryBoundary
import org.tsuyomi.shared.sourcecontract.ForumStoryBoundaryKind
import org.tsuyomi.shared.sourcecontract.ReaderBlock
import org.tsuyomi.shared.sourcecontract.ReaderDocument
import org.tsuyomi.shared.sourcecontract.ReaderDocumentKind
import org.tsuyomi.shared.sourcecontract.ReaderResourceRef
import org.tsuyomi.shared.sourcecontract.nestedBlocks
import org.tsuyomi.shared.sourcecontract.ReaderAnchorTarget
import org.tsuyomi.shared.sourcecontract.forumDecorationImageId
import org.tsuyomi.shared.sourcecontract.SourceDiagnostic
import org.tsuyomi.shared.sourcecontract.SourceErrorCode
import org.tsuyomi.shared.sourcecontract.SourceException

/** Full bound physical DTOs exercise the same public adapter contract consumed by the app, not HTML heuristics. */
class ForumReaderControllerTest {
    @Test fun initialObservationMountsOnceWithoutSecondGetAndKeepsRemoteBookIdentity() {
        val fixture = Fixture()
        runImmediate { fixture.controller.loadInitial(fixture.pages.getValue(1), fixture.source.captureOperation()) }
        assertTrue(fixture.source.requests.isEmpty())
        assertEquals(fixture.lease.book, fixture.controller.state.document!!.identity.book)
        assertEquals(ReaderDocumentKind.THREAD_PAGE, fixture.controller.state.document!!.kind)
        assertEquals(listOf("directory", "start-a"), fixture.controller.state.document!!.blocks.pids())
        assertTrue(fixture.controller.state.unit is ForumReadingUnit.Physical)
        assertNull(fixture.controller.state.acceptedCatalogue)
        assertEquals(1, fixture.store.pages.size)
    }

    @Test fun initialCatalogueUsesChronologicalChaptersNot880PhysicalPagesWithoutUpfrontTargetReads() {
        val f = Fixture()
        val navigation = f.navigation.copy(catalogueEntries = (1..880).map { page ->
            ForumNavigationEntry("page-$page", "第${page}页", "physical-$page", page, page - 1, ForumSelectionRole.CANONICAL)
        })
        for ((number, page) in f.pages.toMap()) f.pages[number] = page.copy(navigation = navigation,
            nextPhysicalPage = number + 1, threadEnd = false)
        f.open()
        val physical = f.controller.state.document
        runImmediate { f.controller.discoverInitialCatalogue() }
        assertEquals(physical, f.controller.state.document)
        assertTrue(f.source.requests.isEmpty())
        assertTrue(f.source.resolvedPids.isEmpty())
        assertEquals(2, f.controller.state.acceptedCatalogue!!.entries.size)
        assertEquals(880, f.controller.state.navigation!!.catalogueEntries.size)
        runImmediate { f.controller.preferInitialCatalogue() }
        assertNull(f.controller.state.failure)
        assertEquals("a", (f.controller.state.unit as ForumReadingUnit.OwnerChapter).entryId)
        assertEquals(listOf("start-a", "middle-a", "reply-a", "reply-middle"), f.controller.state.document!!.blocks.pids())
        assertEquals(setOf("reply-a", "reply-middle"), f.controller.state.replyPostIds)
        assertEquals(listOf(ForumPageTarget.PhysicalPage(2), ForumPageTarget.PhysicalPage(3)), f.source.requests)
        assertTrue(f.source.resolvedPids.isEmpty())
    }
    @Test fun largeV2CatalogueAdoptsAndNavigatesOnlySelectedSpansThenRestoresSameLeaseOffline() {
        val f = Fixture(limits = ForumReaderLimits(candidateStarts = 4096), verifierVersion = 2)
        val candidates = largeCandidates()
        f.pages[1] = f.pages.getValue(1).copy(candidates = candidates,
            catalogueSource = ForumCatalogueSource(ForumCatalogueSourceKind.FIRST, "directory", "owner", 0, 1))
        f.open()
        runImmediate { f.controller.discoverInitialCatalogue() }
        assertNull(f.controller.state.failure)
        val catalogue = requireNotNull(f.controller.state.acceptedCatalogue)
        assertEquals(candidates, catalogue.entries.map { it.candidate })
        assertEquals(listOf(1), catalogue.dependencies.map { it.physicalPage })
        assertTrue(f.source.requests.isEmpty())
        assertTrue(f.source.resolvedPids.isEmpty())
        runImmediate { f.controller.selectOwner("large-0") }
        assertNull(f.controller.state.failure)
        assertEquals(listOf("start-a", "middle-a", "reply-a", "reply-middle"), f.controller.state.document!!.blocks.pids())
        runImmediate { f.controller.cacheOwnerChapter("large-0"); f.controller.cacheOwnerChapter("large-1"); f.controller.navigateOwner(true) }
        assertNull(f.controller.state.failure)
        assertEquals("large-1", (f.controller.state.unit as ForumReadingUnit.OwnerChapter).entryId)
        assertEquals(listOf("start-b"), f.controller.state.document!!.blocks.pids())
        assertEquals(listOf(ForumPageTarget.PhysicalPage(2), ForumPageTarget.PhysicalPage(3)), f.source.requests)
        assertTrue(f.source.resolvedPids.isEmpty())
        val reads = f.source.requests.size
        val restored = f.newController()
        runImmediate { restored.restoreCatalogue(); restored.selectOwner("large-0", offlineOnly = true); restored.navigateOwner(true, offlineOnly = true) }
        assertNull(restored.state.failure)
        assertEquals(catalogue, restored.state.acceptedCatalogue)
        assertEquals(f.lease, restored.state.lease)
        assertEquals("large-1", (restored.state.unit as ForumReadingUnit.OwnerChapter).entryId)
        assertEquals(reads, f.source.requests.size)

        val narrow = ForumReaderController(f.lease, f.source, f.store, {}, ForumReaderLimits())
        runImmediate { narrow.loadPhysical(offlineOnly = true) }
        assertEquals(ForumFailureKind.CAPPED, narrow.state.failure!!.kind)
        assertNull(narrow.state.document)
        val root = f.store.pages.getValue(f.lease to 1)
        f.store.pages[f.lease to 1] = root.copy(catalogueSource = root.catalogueSource!!.copy(floor = null))
        val changed = f.newController()
        runImmediate { changed.restoreCatalogue() }
        assertEquals(ForumFailureKind.STALE, changed.state.failure!!.kind)
        assertNull(changed.state.acceptedCatalogue)
        assertEquals(reads, f.source.requests.size)
    }

    @Test fun largeTypedCatalogueCannotEnterV1LeaseOrUnchangedDefaultBudget() {
        for (version in 1..2) {
            val f = Fixture(verifierVersion = version)
            f.pages[1] = f.pages.getValue(1).copy(candidates = largeCandidates(),
                catalogueSource = ForumCatalogueSource(ForumCatalogueSourceKind.FIRST, "directory", "owner", 0, 1))
            f.open()
            assertEquals(if (version == 1) ForumFailureKind.STRUCTURAL else ForumFailureKind.CAPPED, f.controller.state.failure!!.kind)
            assertNull(f.controller.state.acceptedCatalogue)
            assertTrue(f.store.pages.isEmpty())
        }
    }

    private fun largeCandidates(): List<ForumCatalogueCandidate> = (256 downTo 0).map { index ->
        fun pid(value: Int) = when (value) { 0 -> "start-a"; 1 -> "start-b"; else -> "unrequested-pid-$value" }
        ForumCatalogueCandidate("large-$index", "Authored chapter $index", pid(index), "directory", 256 - index,
            if (index == 256) null else pid(index + 1))
    }


    @Test fun initialSingleStartIsAnActualChapterWithoutAnotherPhysicalRead() {
        val f = Fixture()
        f.pages[1] = f.pages.getValue(1).copy(candidates = listOf(f.candidates.single { it.entryId == "a" }.copy(nextStartPid = null)))
        f.source.boundary = ForumStoryBoundary(f.lease, "start-a", 1, ForumStoryBoundaryKind.EXPLICIT_END)
        f.open()
        runImmediate { f.controller.preferInitialCatalogue() }
        assertNull(f.controller.state.failure)
        assertEquals(1, f.controller.state.acceptedCatalogue!!.entries.size)
        assertEquals("a", (f.controller.state.unit as ForumReadingUnit.OwnerChapter).entryId)
        assertEquals(listOf("start-a"), f.controller.state.document!!.blocks.pids())
        assertTrue(f.source.requests.isEmpty())
    }

    @Test fun initialPreferenceCannotAdoptMountedSavedExactPhysicalPosition() {
        val f = Fixture(); f.open()
        val document = requireNotNull(f.controller.state.document)
        val locator = ReaderDocumentSession(document, null, ReaderPresentation.SCROLL).navigateToBlock(1, 5).locator
        f.controller.observeDisplayed(document, locator, LocatorPrecision.EXACT)
        val before = f.controller.state
        runImmediate { f.controller.preferInitialCatalogue() }
        assertEquals(before, f.controller.state)
        assertTrue(f.source.requests.isEmpty())
        assertTrue(f.store.catalogues.isEmpty())
    }

    @Test fun rejectedInitialDiscoveryKeepsPhysicalFallbackWithTypedCatalogueFailure() {
        val f = Fixture()
        f.pages[1] = f.pages.getValue(1).copy(candidatesComplete = false, coverEvidence = ForumCoverEvidence.Unresolved)
        f.open()
        assertNull(f.controller.state.failure)
        val origin = requireNotNull(f.controller.state.document)
        assertTrue(f.controller.state.unit is ForumReadingUnit.Physical)
        runImmediate { f.controller.preferInitialCatalogue() }
        assertNull(f.controller.state.failure)
        assertEquals(origin, f.controller.state.document)
        assertTrue(f.controller.state.unit is ForumReadingUnit.Physical)
        assertEquals(ForumFailureKind.INCOMPLETE, (f.controller.state.catalogue as ForumCatalogueState.Failed).failure.kind)
        assertTrue(f.source.requests.isEmpty())
    }

    @Test fun cancelledInitialCatalogueCannotCommitOrSelectAfterLateStorageCompletion() {
        val f = Fixture(); f.open()
        val origin = f.controller.state.document
        f.store.pauseCatalogueWrite = true
        val pending = start { f.controller.preferInitialCatalogue() }
        assertFalse(pending.finished)
        f.controller.cancel()
        requireNotNull(f.store.pendingCatalogueCommit).resume(Unit)
        assertTrue(pending.finished)
        assertTrue(pending.failure is java.util.concurrent.CancellationException)
        assertEquals(origin, f.controller.state.document)
        assertTrue(f.controller.state.unit is ForumReadingUnit.Physical)
        assertNull(f.controller.state.acceptedCatalogue)
        assertTrue(f.store.catalogues.isEmpty())
        assertTrue(f.source.requests.isEmpty())
    }

    @Test fun suspendedInitialBoundaryPublishesNoUntrimmedBodyOrTailResources() {
        val f = Fixture()
        val first = f.pages.getValue(1)
        f.pages[1] = first.copy(document = first.document.copy(blocks = first.document.blocks +
            ReaderBlock.Post("owner-tail", "owner-tail", "owner", blocks = listOf(
                ReaderBlock.Image("tail-image", ReaderResourceRef.RemoteHttps("https://forum.example/tail.png"))))))
        f.source.pauseBoundary = true
        val states = mutableListOf<ForumReaderState>()
        val controller = ForumReaderController(f.lease, f.source, f.store, states::add)
        val starting = start { controller.loadInitial(f.pages.getValue(1), f.source.captureOperation()) }
        assertFalse(starting.finished)
        assertNull(controller.state.document)
        assertTrue(states.all { it.document == null })
        assertTrue(f.source.requests.isEmpty())
        f.source.pendingBoundary!!.resume(ForumStoryBoundary(f.lease, "start-a", 1, ForumStoryBoundaryKind.EXPLICIT_END))
        assertTrue(starting.finished)
        assertNull(starting.failure)
        assertEquals(listOf("directory", "start-a"), controller.state.document!!.blocks.pids())
        assertTrue(states.none { it.document?.blocks?.pids()?.contains("owner-tail") == true })
        assertTrue(f.source.requests.isEmpty())
    }

    @Test fun semanticReplyResumeSelectsOnlyTheCompatibleAdmittedProjectionWithoutAnotherInitialRead() {
        val f = Fixture(); f.open()
        val raw = f.pages.getValue(1).document
        val reply = ReaderDocumentSession(raw, null, ReaderPresentation.SCROLL).navigateToBlock(2, 5).locator
        assertEquals("reply-a", reply.blockId)
        assertFalse(f.controller.state.repliesEnabled)
        runImmediate { f.controller.resume(reply) }
        assertNull(f.controller.state.failure)
        assertTrue(f.controller.state.repliesEnabled)
        assertEquals(reply.blockId, f.controller.state.locator!!.blockId)
        assertEquals(reply.characterOffset, f.controller.state.locator!!.characterOffset)
        assertEquals(LocatorPrecision.EXACT, ReaderDocumentSession(f.controller.state.document!!,
            f.controller.state.locator, ReaderPresentation.SCROLL).position.precision)
        assertTrue(f.source.requests.isEmpty())
    }

    @Test fun semanticReplyResumeOnDiscussionOnlyStoryPagePreservesBodyPositionOnlineAndOffline() {
        for (offline in listOf(false, true)) {
            val f = Fixture()
            val page = f.pages.getValue(2)
            f.pages[2] = page.copy(document = page.document.copy(blocks = page.document.blocks.drop(1)))
            f.open()
            runImmediate { f.controller.setRepliesEnabled(true); f.controller.loadPhysical(physicalPage = 2) }
            val saved = ReaderDocumentSession(f.controller.state.document!!, null, ReaderPresentation.SCROLL).navigateToBlock(0, 5).locator
            assertEquals("reply-middle", saved.blockId)
            val fresh = f.newController()
            runImmediate { fresh.loadPhysical(physicalPage = 1, offlineOnly = true) }
            f.source.requests.clear()
            runImmediate { fresh.resume(saved, offlineOnly = offline) }
            assertNull(fresh.state.failure)
            assertTrue(fresh.state.repliesEnabled)
            assertEquals(ForumReadingUnit.Physical(2, "page-2"), fresh.state.unit)
            assertEquals(saved.blockId, fresh.state.locator!!.blockId)
            assertEquals(5, fresh.state.locator!!.characterOffset)
            assertEquals(LocatorPrecision.EXACT, ReaderDocumentSession(fresh.state.document!!, fresh.state.locator,
                ReaderPresentation.SCROLL).position.precision)
            assertTrue(f.source.requests.isEmpty())
        }
    }

    @Test fun semanticResumeOnAliasOnlyPhysicalPageKeepsSavedPidAndOffsetInsteadOfImplicitAliasStart() {
        for (offline in listOf(false, true)) for (postIndex in listOf(0, 1)) {
            val f = Fixture()
            val navigation = f.navigation.copy(catalogueEntries = f.navigation.catalogueEntries.filterNot { it.physicalPage == 2 } + listOf(
                ForumNavigationEntry("alias-2a", "Owner alias", "physical-2", 2, 2, ForumSelectionRole.ALIAS, "middle-a"),
                ForumNavigationEntry("alias-2b", "Reply alias", "physical-2", 2, 4, ForumSelectionRole.ALIAS, "reply-middle")))
            f.pages.keys.toList().forEach { page -> f.pages[page] = f.pages.getValue(page).copy(navigation = navigation) }
            f.open()
            runImmediate { f.controller.setRepliesEnabled(true); f.controller.loadPhysical(physicalPage = 2) }
            val saved = ReaderDocumentSession(f.controller.state.document!!, null, ReaderPresentation.SCROLL).navigateToBlock(postIndex, 5).locator
            val fresh = f.newController()
            runImmediate { fresh.loadPhysical(physicalPage = 1, offlineOnly = true) }
            f.source.requests.clear()
            runImmediate { fresh.resume(saved, offlineOnly = offline) }
            assertNull(fresh.state.failure)
            assertEquals(ForumReadingUnit.Physical(2, "alias-2a"), fresh.state.unit)
            assertEquals(saved.blockId, fresh.state.locator!!.blockId)
            assertEquals(5, fresh.state.locator!!.characterOffset)
            assertEquals(LocatorPrecision.EXACT, ReaderDocumentSession(fresh.state.document!!, fresh.state.locator,
                ReaderPresentation.SCROLL).position.precision)
            assertTrue(f.source.requests.isEmpty())
        }
    }

    @Test fun directPidAliasKeepsSelectionAndDirectionalCommandSkipsDuplicatePhysicalPages() {
        val f = Fixture()
        f.open()
        runImmediate { f.controller.loadPhysical(entryId = "alias-a") }
        assertEquals(ForumReadingUnit.Physical(1, "alias-a"), f.controller.state.unit)
        assertEquals("start-a", f.controller.state.locator!!.blockId)
        runImmediate { f.controller.navigatePhysical(true) }
        assertEquals(ForumReadingUnit.Physical(2, "page-2"), f.controller.state.unit)
        assertEquals(ForumPageTarget.PhysicalPage(2), f.source.requests.last())
        runImmediate { f.controller.navigatePhysical(false) }
        assertEquals(ForumReadingUnit.Physical(1, "page-1"), f.controller.state.unit)
    }

    @Test fun directRouteIsNotRedirectedByHistoryPidOnAnotherPhysicalPage() {
        val f = Fixture()
        f.open()
        val history = ReaderDocumentSession(f.pages.getValue(3).document, null, ReaderPresentation.SCROLL).navigateToBlock(0).locator
        runImmediate { f.controller.loadPhysical("alias-a", resume = history) }
        assertEquals(ForumReadingUnit.Physical(1, "alias-a"), f.controller.state.unit)
        assertEquals("start-a", f.controller.state.locator!!.blockId)
        assertTrue(f.source.requests.isEmpty())
    }

    @Test fun catalogueDisplayOrderDoesNotDetermineInclusiveExclusiveSpanChronology() {
        val f = Fixture()
        f.open(); f.build()
        assertEquals(listOf("b", "a"), f.controller.state.acceptedCatalogue!!.entries.map { it.candidate.entryId })
        runImmediate { f.controller.selectOwner("a") }
        val span = (f.controller.state.unit as ForumReadingUnit.OwnerChapter).span
        assertEquals(listOf("start-a", "middle-a"), span.orderedOwnerPids)
        assertEquals("start-a", span.startPid)
        assertEquals("start-b", span.endPidExclusive)
        assertEquals(listOf(1, 2, 3), span.dependencies.map { it.physicalPage })
        assertEquals(ReaderDocumentKind.CHAPTER, span.document.kind)
        assertTrue(span.document.blocks.first().nestedBlocks().any { it is ReaderBlock.Image })
        assertTrue(span.document.blocks.first().nestedBlocks().any { it is ReaderBlock.Quote })
        assertEquals("start-a", f.controller.state.locator!!.blockId)
        runImmediate { f.controller.selectOwner("b") }
        val last = (f.controller.state.unit as ForumReadingUnit.OwnerChapter).span
        assertEquals(listOf("start-b"), last.orderedOwnerPids)
        assertNull(last.endPidExclusive)
        assertTrue(f.pages.getValue(last.dependencies.last().physicalPage).threadEnd)
    }

    @Test fun onlineReentryReusesDiskBoundaryPagesAndSpanWhileExplicitRefreshFetchesAgain() {
        val f = Fixture()
        f.open(); f.build()
        runImmediate { f.controller.selectOwner("a") }
        val original = (f.controller.state.unit as ForumReadingUnit.OwnerChapter).span
        f.source.requests.clear()
        val boundaries = f.source.boundaryRequests
        val reentry = f.newController()
        runImmediate {
            reentry.loadInitial(f.store.pages.getValue(f.lease to 1), f.source.captureOperation())
            reentry.restoreCatalogue()
            reentry.selectOwner("a")
        }
        assertNull(reentry.state.failure)
        assertEquals(original, (reentry.state.unit as ForumReadingUnit.OwnerChapter).span)
        assertTrue(f.source.requests.isEmpty())
        assertEquals(boundaries, f.source.boundaryRequests)
        runImmediate { reentry.selectOwner("a", refresh = true) }
        assertNull(reentry.state.failure)
        assertEquals(listOf(1, 2, 3).map { ForumPageTarget.PhysicalPage(it) }, f.source.requests)
        assertEquals(boundaries + 1, f.source.boundaryRequests)
    }

    @Test fun sourcePostOrderExcludesPinnedLaterChaptersAndRetainsReorderedMembersWithoutChangingPhysicalBody() {
        for (ids in listOf(listOf(1, 19) + (2..18) + 20, listOf(19, 2, 1) + (3..18) + 20)) {
            val f = Fixture(verifierVersion = 3)
            val posts = ids.map { id -> ReaderBlock.Post("pid-$id", id.toString(), "owner", blocks =
                listOf(ReaderBlock.Paragraph("body-$id", "Body $id"))) }
            val provenance = ids.first().toString()
            f.pages[1] = f.pages.getValue(1).copy(nextPhysicalPage = null, threadEnd = true,
                document = f.pages.getValue(1).document.copy(blocks = posts),
                candidates = listOf(ForumCatalogueCandidate("a", "First", "1", provenance, 0, "2"),
                    ForumCatalogueCandidate("b", "Middle", "2", provenance, 1, "20"),
                    ForumCatalogueCandidate("c", "Final", "20", provenance, 2)),
                catalogueSource = ForumCatalogueSource(ForumCatalogueSourceKind.FIRST, provenance, "owner", 0, 1),
                postOrder = (1..20).map(Int::toString))
            f.source.boundary = ForumStoryBoundary(f.lease, "20", 1, ForumStoryBoundaryKind.LAST_OWNER)
            f.open()
            assertEquals(ids.map(Int::toString), f.controller.state.document!!.blocks.pids())
            f.build()
            runImmediate { f.controller.selectOwner("a") }
            assertNull(f.controller.state.failure)
            assertEquals(listOf("1"), (f.controller.state.unit as ForumReadingUnit.OwnerChapter).span.orderedOwnerPids)
            val correct = (f.controller.state.unit as ForumReadingUnit.OwnerChapter).span
            val pinned = posts.single { it.postId == "19" }
            val spanKey = Triple(f.lease, correct.catalogueFingerprint, "a")
            f.store.spans[spanKey] = correct.copy(orderedOwnerPids = listOf("1", "19"),
                document = correct.document.copy(blocks = correct.document.blocks + pinned))
            val offline = f.newController()
            runImmediate { offline.restoreCatalogue(); offline.selectOwner("a", offlineOnly = true) }
            assertEquals(ForumFailureKind.STALE, offline.state.failure?.kind)
            f.source.requests.clear()
            val online = f.newController()
            runImmediate { online.restoreCatalogue(); online.selectOwner("a") }
            assertNull(online.state.failure)
            assertEquals(correct, (online.state.unit as ForumReadingUnit.OwnerChapter).span)
            assertTrue(f.source.requests.isEmpty())
            runImmediate { f.controller.selectOwner("b") }
            assertNull(f.controller.state.failure)
            val span = (f.controller.state.unit as ForumReadingUnit.OwnerChapter).span
            assertEquals((2..19).map(Int::toString), span.orderedOwnerPids)
            assertEquals(listOf(forumPageDependency(f.pages.getValue(1))), span.dependencies)
            assertEquals(posts, f.pages.getValue(1).document.blocks)
            runImmediate { f.controller.loadPhysical(physicalPage = 1) }
            val physical = requireNotNull(f.controller.state.document)
            val atPinned = ReaderDocumentSession(physical, null, ReaderPresentation.SCROLL)
                .navigateToBlock(physical.blocks.indexOfFirst { (it as ReaderBlock.Post).postId == "19" }, 3).locator
            f.controller.observeDisplayed(physical, atPinned, LocatorPrecision.EXACT)
            runImmediate { f.controller.offerAdoption() }
            val offer = requireNotNull(f.controller.state.adoptionOffer)
            assertEquals("b", offer.entryId)
            assertTrue(f.controller.confirmAdoption(offer))
            assertEquals(span.document, f.controller.state.document)
            val saved = requireNotNull(f.controller.state.locator)
            runImmediate { f.controller.setRepliesEnabled(true) }
            assertNull(f.controller.state.failure)
            assertEquals(span.document, f.controller.state.document)
            assertEquals("b", (f.controller.state.unit as ForumReadingUnit.OwnerChapter).entryId)
            runImmediate { f.controller.resume(saved) }
            assertNull(f.controller.state.failure)
            assertEquals(span.document, f.controller.state.document)
            assertEquals(saved.blockId, f.controller.state.locator?.blockId)
            assertEquals(saved.characterOffset, f.controller.state.locator?.characterOffset)
        }
    }

    @Test fun numericEndpointsDoNotChangeOpaqueOrNonmonotonicSourceMembership() {
        for (version in 1..3) {
            val f = Fixture(verifierVersion = version)
            val chronological = listOf("10", "opaque-middle", "5", "20", "30")
            val listed = if (version == 3) listOf("10", "30", "20", "5", "opaque-middle") else chronological
            val posts = listed.map { pid -> ReaderBlock.Post("post-$pid", pid,
                if (pid == "20") "other-author" else "owner", blocks = if (pid == "20")
                    listOf(ReaderBlock.Divider("empty-delimiter")) else listOf(ReaderBlock.Paragraph("body-$pid", "Body $pid"))) }
            f.pages[1] = f.pages.getValue(1).copy(nextPhysicalPage = null, threadEnd = true,
                document = f.pages.getValue(1).document.copy(blocks = posts),
                candidates = listOf(ForumCatalogueCandidate("a", "First", "10", "10", 0, "20"),
                    ForumCatalogueCandidate("b", "Invalid next target", "20", "10", 1, "30"),
                    ForumCatalogueCandidate("c", "Final", "30", "10", 2)),
                catalogueSource = ForumCatalogueSource(ForumCatalogueSourceKind.FIRST, "10", "owner", 0, 1),
                postOrder = chronological.takeIf { version == 3 })
            f.source.boundary = ForumStoryBoundary(f.lease, "30", 1, ForumStoryBoundaryKind.LAST_OWNER)
            f.open(); f.build()
            runImmediate { f.controller.selectOwner("a") }
            assertNull(f.controller.state.failure)
            val span = (f.controller.state.unit as ForumReadingUnit.OwnerChapter).span
            assertEquals(listOf("10", "opaque-middle", "5"), span.orderedOwnerPids)
            assertEquals("20", span.endPidExclusive)
            assertEquals(ReaderDocumentKind.CHAPTER, span.document.kind)
            assertEquals(posts, f.pages.getValue(1).document.blocks)
        }
    }

    @Test fun v3StoryBoundaryAndTailMembershipUseOpaqueOrderWhileEachPhysicalProjectionKeepsListedOrder() {
        val f = Fixture(verifierVersion = 3)
        val listed = listOf("tail-a", "last-owner", "root", "tail-b")
        val posts = listed.map { pid -> ReaderBlock.Post(pid, pid,
            if (pid.startsWith("tail")) "reply-author" else "owner",
            blocks = listOf(ReaderBlock.Paragraph("body-$pid", "Body $pid"))) }
        f.pages[1] = f.pages.getValue(1).copy(nextPhysicalPage = null, threadEnd = true,
            document = f.pages.getValue(1).document.copy(blocks = posts), candidates = emptyList(),
            postOrder = listOf("root", "last-owner", "tail-b", "tail-a"))
        f.source.boundary = ForumStoryBoundary(f.lease, "last-owner", 1, ForumStoryBoundaryKind.LAST_OWNER)
        f.open()
        assertNull(f.controller.state.failure)
        assertEquals(listOf("last-owner", "root"), f.controller.state.document!!.blocks.pids())
        runImmediate { f.controller.loadPost("root") }
        assertTrue(f.controller.state.unit is ForumReadingUnit.Physical)
        assertEquals(listOf("last-owner", "root"), f.controller.state.document!!.blocks.pids())
        runImmediate { f.controller.loadPost("tail-a") }
        assertNull(f.controller.state.failure)
        assertTrue(f.controller.state.unit is ForumReadingUnit.TrailingReplies)
        assertEquals(listOf("tail-a", "tail-b"), f.controller.state.document!!.blocks.pids())
        assertEquals(posts, f.pages.getValue(1).document.blocks)
    }

    @Test fun orderlessHistoricalPageRemainsPhysicalButSelectedV3ChapterRequiresItsOwnProof() {
        val f = Fixture(verifierVersion = 3)
        f.open(); f.build()
        val first = f.pages.getValue(1)
        f.store.pages[f.lease to 1] = first.copy(postOrder = null)
        val oldCatalogue = f.store.catalogues.getValue(f.lease)
        val oldDependencies = listOf(forumPageDependency(f.store.pages.getValue(f.lease to 1)))
        f.store.catalogues[f.lease] = oldCatalogue.copy(dependencies = oldDependencies,
            fingerprint = forumCatalogueFingerprint(f.lease, oldCatalogue.entries, oldDependencies))
        val historical = f.newController()
        runImmediate { historical.loadPhysical(offlineOnly = true); historical.restoreCatalogue() }
        assertNull(historical.state.failure)
        val origin = historical.state.document
        runImmediate { historical.selectOwner("a", offlineOnly = true) }
        assertEquals(ForumFailureKind.OFFLINE_MISSING, historical.state.failure?.kind)
        assertEquals(origin, historical.state.document)
        assertNotNull(historical.state.acceptedCatalogue)
        val originLocator = historical.state.locator
        f.source.requests.clear()
        runImmediate { historical.cacheOwnerChapter("a") }
        assertNull(historical.state.failure)
        val currentCatalogue = requireNotNull(historical.state.acceptedCatalogue)
        val cached = f.store.spans.getValue(Triple(f.lease, currentCatalogue.fingerprint, "a"))
        assertEquals(listOf("start-a", "middle-a"), cached.orderedOwnerPids)
        assertEquals(setOf("a"), historical.state.cachedOwnerEntries)
        assertEquals(origin, historical.state.document)
        assertEquals(originLocator, historical.state.locator)
        assertEquals(listOf("https://forum.example/a.png"), f.store.resources.map { (it.resource as ReaderResourceRef.RemoteHttps).url })
        assertEquals(listOf(1, 2, 3).map { ForumPageTarget.PhysicalPage(it) }, f.source.requests)
        runImmediate { historical.selectOwner("a") }
        assertNull(historical.state.failure)
        assertEquals(cached, (historical.state.unit as ForumReadingUnit.OwnerChapter).span)
        assertEquals(listOf(1, 2, 3).map { ForumPageTarget.PhysicalPage(it) }, f.source.requests)
    }

    @Test fun chronologicalOwnerPreloadFetchesOnlyNextSpanAndForegroundPersistsItForOfflineReuse() {
        val f = Fixture()
        val navigation = f.navigation.copy(catalogueEntries = f.navigation.catalogueEntries +
            ForumNavigationEntry("page-4", "Physical 4", "physical-4", 4, 4, ForumSelectionRole.CANONICAL))
        for (number in f.pages.keys.toList()) f.pages[number] = f.pages.getValue(number).copy(navigation = navigation)
        val third = f.pages.getValue(3)
        f.pages[3] = third.copy(nextPhysicalPage = 4, threadEnd = false)
        f.pages[4] = third.copy(physicalPage = 4, document = third.document.copy(
            identity = DocumentIdentity(f.book, "physical-4", "revision-4"),
            blocks = listOf(ReaderBlock.Post("last-owner", "last-owner", "owner", blocks = listOf(
                ReaderBlock.Paragraph("last-owner-body", "Continued final chapter"))))))
        f.source.boundary = ForumStoryBoundary(f.lease, "last-owner", 4, ForumStoryBoundaryKind.LAST_OWNER)
        f.open(); f.build()
        runImmediate { f.controller.selectOwner("a") }
        val origin = f.controller.state
        val storedPages = f.store.pages.toMap()
        val storedSpans = f.store.spans.toMap()
        f.source.requests.clear()
        f.source.pauseNext = true
        val preload = start { f.controller.prefetchAdjacent() }
        val heldPage = requireNotNull(f.source.pending)
        assertFalse(preload.finished)
        assertTrue(origin === f.controller.state)
        val foreground = start { f.controller.navigateOwner(true) }
        assertFalse(foreground.finished)
        assertTrue(f.controller.state.loading)
        assertEquals(origin.unit, f.controller.state.unit)
        assertEquals(origin.document, f.controller.state.document)
        assertEquals(origin.locator, f.controller.state.locator)
        assertEquals(storedPages, f.store.pages)
        assertEquals(storedSpans, f.store.spans)
        assertEquals(listOf(ForumPageTarget.PhysicalPage(4)), f.source.requests)

        heldPage.resume(f.pages.getValue(4))
        assertTrue(preload.finished)
        assertNull(preload.failure)
        assertTrue(foreground.finished)
        assertNull(foreground.failure)
        assertNull(f.controller.state.failure)
        val span = (f.controller.state.unit as ForumReadingUnit.OwnerChapter).span
        assertEquals("b", span.entryId)
        assertEquals(listOf("start-b", "last-owner"), span.orderedOwnerPids)
        val selected = requireNotNull(f.controller.state.document)
        assertEquals(span.document.identity, selected.identity)
        assertEquals(setOf("reply-b"), f.controller.state.replyPostIds)
        assertEquals(f.book, selected.identity.book)
        assertEquals(listOf(f.pages.getValue(3).document.blocks.first(), f.pages.getValue(4).document.blocks.single(),
            f.pages.getValue(3).document.blocks.last()), selected.blocks)
        val locator = requireNotNull(f.controller.state.locator)
        assertEquals(selected.identity, locator.document)
        assertEquals("start-b", locator.blockId)
        assertEquals(0, locator.characterOffset)
        assertEquals(LocatorPrecision.EXACT, ReaderDocumentSession(selected, locator, ReaderPresentation.SCROLL).position.precision)
        assertEquals(listOf(ForumPageTarget.PhysicalPage(4)), f.source.requests)
        assertTrue(f.store.pages.containsKey(f.lease to 4))
        val offline = f.newController()
        runImmediate { offline.restoreCatalogue(); offline.selectOwner("b", offlineOnly = true) }
        assertNull(offline.state.failure)
        assertEquals(selected, offline.state.document)
        assertEquals(span, (offline.state.unit as ForumReadingUnit.OwnerChapter).span)
        assertEquals(listOf(ForumPageTarget.PhysicalPage(4)), f.source.requests)
    }

    @Test fun failedOwnerTurnRetriesOnlyItsResolvedChapterOnlineAndOffline() {
        for (offline in listOf(false, true)) {
            val f = Fixture()
            var fail = true
            val engine = ForumReaderController(f.lease, f.source, f.store, {}, prepareAdjacent = {
                if (fail) throw SourceException(SourceErrorCode.NETWORK_TIMEOUT,
                    SourceDiagnostic("adjacent-timeout", "chapter", "timeout"))
                fun() { assertFalse(fail) }
            })
            runImmediate {
                engine.loadInitial(f.pages.getValue(1), f.source.captureOperation())
                engine.buildCatalogue()
                engine.selectOwner("a")
            }
            val before = engine.state
            runImmediate { engine.navigateOwner(true) }
            val ticket = requireNotNull(engine.state.adjacentTicket)
            assertEquals("Chapter B", ticket.targetLabel)
            assertEquals(SourceErrorCode.NETWORK_TIMEOUT, engine.state.failure?.sourceFailure?.code)
            assertTrue(engine.state.document === before.document)
            assertEquals(before.locator, engine.state.locator)
            val requests = f.source.requests.toList()
            fail = false
            runImmediate { assertTrue(engine.retryAdjacent(offline)) }
            assertNull(engine.state.failure)
            assertTrue(engine.state.adjacentTicket === ticket)
            assertEquals("b", (engine.state.unit as ForumReadingUnit.OwnerChapter).entryId)
            assertEquals("start-b", engine.state.locator?.blockId)
            if (offline) assertEquals(requests, f.source.requests)
            runImmediate { assertFalse(engine.retryAdjacent(offline)) }
        }
    }

    @Test fun requiredImageDeadlineKeepsTheNamedOwnerTargetForRetry() {
        val f = Fixture()
        val end = f.imageOnlyStoryEnd()
        var time = 0L
        val engine = ForumReaderController(f.lease, f.source, f.store, {}, nanoTime = { time }, prepareAdjacent = { target ->
            assertEquals(end, target.document.blocks.first())
            target.beginImage()
            if (time == 0L) time = f.source.limits.deadlineMillis * 1_000_000L
            fun() { assertTrue(target.fence.isCurrent()) }
        })
        runImmediate {
            engine.loadInitial(f.pages.getValue(1), f.source.captureOperation())
            engine.buildCatalogue()
            engine.selectOwner("a")
        }
        val origin = engine.state
        runImmediate { engine.navigateOwner(true) }
        val ticket = requireNotNull(engine.state.adjacentTicket)
        assertTrue(ticket.forward)
        assertEquals("Chapter B", ticket.targetLabel)
        assertEquals(ForumImageFailure.TIMEOUT, engine.state.failure?.imageFailure)
        assertTrue(engine.state.document === origin.document)
        assertEquals(origin.documentGeneration, engine.state.documentGeneration)
        runImmediate { assertTrue(engine.retryAdjacent(false)) }
        assertNull(engine.state.failure)
        assertTrue(engine.state.adjacentTicket === ticket)
        assertEquals("b", (engine.state.unit as ForumReadingUnit.OwnerChapter).entryId)
    }

    @Test fun offlineMissAfterTimeoutKeepsTheSameTargetForOnlineRetry() {
        val f = Fixture()
        f.open()
        val origin = f.controller.state
        f.source.failure = SourceException(SourceErrorCode.NETWORK_TIMEOUT, SourceDiagnostic("adjacent-timeout", "chapter", "timeout"))
        runImmediate { f.controller.navigatePhysical(true) }
        val ticket = requireNotNull(f.controller.state.adjacentTicket)
        val before = f.source.requests.toList()
        f.source.failure = null
        runImmediate { assertTrue(f.controller.retryAdjacent(true)) }
        assertEquals(ForumFailureKind.OFFLINE_MISSING, f.controller.state.failure?.kind)
        assertEquals(before, f.source.requests)
        assertTrue(f.controller.state.adjacentTicket === ticket)
        assertTrue(f.controller.state.document === origin.document)
        runImmediate { assertTrue(f.controller.retryAdjacent(false)) }
        assertEquals(2, (f.controller.state.unit as ForumReadingUnit.Physical).page)
        assertTrue(f.controller.state.adjacentTicket === ticket)
        assertNull(f.controller.state.failure)
    }

    @Test fun cancelledLateLayoutCannotPublishEvenAfterTheSourceReturns() {
        val f = Fixture()
        var held: Continuation<Unit>? = null
        val engine = ForumReaderController(f.lease, f.source, f.store, {}, prepareAdjacent = {
            suspendCoroutine<Unit> { held = it }
            fun() { fail("Cancelled landing cannot publish") }
        })
        runImmediate { engine.loadInitial(f.pages.getValue(1), f.source.captureOperation()) }
        val before = engine.state
        val turn = start { engine.navigatePhysical(true) }
        assertFalse(turn.finished)
        engine.setControlsVisible(true)
        engine.cancel()
        requireNotNull(held).resume(Unit)
        assertTrue(turn.finished)
        assertTrue(engine.state.document === before.document)
        assertEquals(before.documentGeneration, engine.state.documentGeneration)
        assertEquals(before.unit, engine.state.unit)
        assertTrue(engine.state.controlsVisible)
        assertFalse(engine.state.loading)
        assertNull(engine.state.failure)
    }

    @Test fun ownerNavigationFollowsDeclaredChainNotAuthoredDisplayOrder() {
        val f = Fixture(); f.open(); f.build()
        runImmediate { f.controller.selectOwner("a"); f.controller.navigateOwner(true) }
        assertEquals("b", (f.controller.state.unit as ForumReadingUnit.OwnerChapter).entryId)
        runImmediate { f.controller.navigateOwner(false) }
        assertEquals("a", (f.controller.state.unit as ForumReadingUnit.OwnerChapter).entryId)
        assertEquals(listOf("b", "a"), f.controller.state.acceptedCatalogue!!.entries.map { it.candidate.entryId })
    }

    @Test fun unavailableLegacyBoundariesAreNotConfusedWithKnownNullableLastStart() {
        val f = Fixture()
        f.pages[1] = f.pages.getValue(1).copy(catalogueBoundariesAvailable = false)
        f.build()
        assertEquals(ForumFailureKind.UPGRADE_REQUIRED, f.controller.state.failure!!.kind)
        assertNull(f.controller.state.acceptedCatalogue)
        assertTrue(f.store.catalogues.isEmpty())
        assertEquals(listOf(ForumPageTarget.PhysicalPage(1)), f.source.requests)
        f.pages[1] = f.pages.getValue(1).copy(candidates = listOf(f.candidates.first()), catalogueBoundariesAvailable = true)
        f.build()
        assertNull(f.controller.state.failure)
        assertNull(f.controller.state.acceptedCatalogue!!.entries.single().candidate.nextStartPid)
    }

    @Test fun chapterDiscussionUsesAdmittedChronologyAndDownloadsAllMediaEvenWhileHidden() {
        val f = Fixture(verifierVersion = 3)
        val page = f.pages.getValue(2)
        val answer = ReaderBlock.Post("node-answer", "answer", "owner", replyToPostId = "reply-a", blocks = listOf(
            ReaderBlock.Paragraph("answer-text", "A direct answer")))
        val ambiguous = answer.copy(blockId = "node-continuation", postId = "continuation", replyToPostId = "missing",
            blocks = listOf(ReaderBlock.Paragraph("continued-text", "Possible continuation")))
        val image = ReaderBlock.Image("reader-image", ReaderResourceRef.RemoteHttps("https://forum.example/discussion.png"))
        val reader = (page.document.blocks.last() as ReaderBlock.Post).let { it.copy(blocks = it.blocks + image) }
        f.pages[2] = page.copy(document = page.document.copy(blocks = listOf(reader, ambiguous, page.document.blocks.first(), answer),
            anchors = mapOf("reader" to ReaderAnchorTarget("reply-middle-body", 2))),
            postOrder = listOf("middle-a", "answer", "continuation", "reply-middle"),
            postPresentation = listOf(ForumPostPresentation("reply-middle", "https://forum.example/reader.png", null)))
        f.open(); f.build()
        runImmediate { f.controller.selectOwner("a") }
        val visible = f.controller.state
        val span = (visible.unit as ForumReadingUnit.OwnerChapter).span
        val document = requireNotNull(visible.document)
        assertEquals(listOf("start-a", "middle-a", "answer", "continuation"), span.orderedOwnerPids)
        assertEquals(listOf("start-a", "middle-a", "continuation", "reply-a", "answer", "reply-middle"), document.blocks.pids())
        assertEquals(setOf("reply-a", "answer", "reply-middle"), visible.replyPostIds)
        assertEquals(span.document.identity, document.identity)
        assertEquals(reader, document.blocks.last())
        assertEquals(ReaderAnchorTarget("reply-middle-body", 2), document.anchors["reader"])
        val reply = ReaderDocumentSession(document, null, ReaderPresentation.PAGED).navigateToBlock(5, 4).locator
        f.controller.observeDisplayed(document, reply, LocatorPrecision.EXACT)
        val requests = f.source.requests.toList()
        runImmediate { f.controller.setRepliesEnabled(false) }
        val hidden = f.controller.state
        assertEquals(reply, hidden.hiddenReply)
        assertEquals(visible.unit, hidden.unit)
        assertEquals(listOf("start-a", "middle-a", "continuation"), hidden.document!!.blocks.pids())
        assertTrue(hidden.document!!.anchors.isEmpty())
        assertTrue(hidden.replyPostIds.isEmpty())
        assertTrue(hidden.postPresentation.isEmpty())
        f.controller.observeDisplayed(hidden.document!!, requireNotNull(hidden.locator), LocatorPrecision.EXACT)
        assertEquals(reply, f.controller.state.hiddenReply)
        runImmediate { f.controller.cacheOwnerChapter("a") }
        assertEquals(hidden.document, f.controller.state.document)
        assertEquals(reply, f.controller.state.hiddenReply)
        assertEquals(listOf("a-image", "reader-image", forumDecorationImageId("reply-middle")),
            f.store.resources.map { it.blockId })
        runImmediate { f.controller.setRepliesEnabled(true) }
        assertEquals(document, f.controller.state.document)
        assertEquals(reply.blockId, f.controller.state.locator?.blockId)
        assertEquals(4, f.controller.state.locator?.characterOffset)
        assertEquals(span, f.store.spans.values.single())
        runImmediate { f.controller.loadPost("reply-a") }
        assertEquals(visible.unit, f.controller.state.unit)
        assertEquals("reply-a", f.controller.state.locator?.blockId)
        assertEquals(document, f.controller.state.document)
        assertEquals(requests, f.source.requests)
        val reopened = ForumReaderController(f.lease, f.source, f.store, {}, initialReplies = false)
        runImmediate { reopened.restoreCatalogue(); reopened.resume(reply, offlineOnly = true) }
        assertNull(reopened.state.failure)
        assertEquals(reply, reopened.state.hiddenReply)
        assertEquals(hidden.document, reopened.state.document)
        runImmediate { reopened.setRepliesEnabled(true) }
        assertEquals("reply-middle", reopened.state.locator?.blockId)
        assertEquals(4, reopened.state.locator?.characterOffset)
        assertEquals(requests, f.source.requests)
        f.store.resources.remove(image)
        runImmediate { f.controller.cacheOwnerChapter("b") }
        assertFalse("evicted reply invalidates previous chapter", "a" in f.controller.state.cachedOwnerEntries)
    }

    @Test fun absentCatalogueInterleavesPhysicalOrderAndTailRemainsIndependentOfPreference() {
        val f = Fixture(verifierVersion = 3)
        val first = f.pages.getValue(1)
        f.pages[1] = first.copy(candidates = emptyList(), document = first.document.copy(
            blocks = listOf(first.document.blocks.first(), first.document.blocks.last(), first.document.blocks[1])))
        f.open()
        runImmediate { f.controller.preferInitialCatalogue() }
        assertEquals(ForumReadingUnit.Physical(1, "page-1"), f.controller.state.unit)
        assertEquals(listOf("directory", "reply-a", "start-a"), f.controller.state.document!!.blocks.pids())
        assertEquals(setOf("reply-a"), f.controller.state.replyPostIds)
        assertTrue(f.source.requests.isEmpty())
        runImmediate { f.controller.setRepliesEnabled(false); f.controller.loadPhysical(physicalPage = 3) }
        assertEquals(listOf("start-b"), f.controller.state.document!!.blocks.pids())
        runImmediate { f.controller.selectTrailingReplies() }
        assertFalse(f.controller.state.showReplies)
        assertEquals(setOf("reply-b"), f.controller.state.replyPostIds)
        assertTrue(f.controller.state.unit is ForumReadingUnit.TrailingReplies)
        runImmediate { f.controller.navigateTrailingReplies(false) }
        assertFalse(f.controller.state.repliesEnabled)
        assertTrue(f.controller.state.replyPostIds.isEmpty())
    }

    @Test fun scrollingPrioritizesUnverifiedRowsWithoutRestartingAliasChecks() {
        var visible = setOf("page-3")
        val pending = prioritizedChapterIds(listOf("page-1", "page-2", "page-3", "page-2")) { visible }.iterator()
        assertEquals("page-3", pending.next())
        visible = setOf("page-3", "page-2")
        assertEquals("page-2", pending.next())
        assertEquals("page-1", pending.next())
        assertFalse(pending.hasNext())
    }

    @Test fun cacheCandidateBatchVerifiesOncePerContentAndRejectsAmbiguousOrMissingAliasesAndMedia() {
        val f = Fixture()
        val first = f.pages.getValue(1)
        val routes = f.navigation.catalogueEntries.filterNot { it.physicalPage == 2 } + listOf(
            ForumNavigationEntry("alias-2a", "Alias 2a", "physical-2", 2, 4, ForumSelectionRole.ALIAS, "middle-a"),
            ForumNavigationEntry("alias-2b", "Alias 2b", "physical-2", 2, 5, ForumSelectionRole.ALIAS, "missing"))
        f.pages[1] = first.copy(navigation = f.navigation.copy(catalogueEntries = routes))
        f.open()
        val candidates = listOf("physical-1", "physical-1", "physical-2", "unknown")
        fun cached(): Set<String> {
            var result = emptySet<String>()
            runImmediate { result = f.controller.cachedPhysicalContentIds(candidates, setOf(1, 2)) {} }
            return result
        }
        assertTrue(cached().isEmpty())
        runImmediate { f.controller.cachePhysical("page-1") }
        val checks = f.store.verifications
        assertEquals(setOf("physical-1"), cached())
        assertEquals(checks + 1, f.store.verifications)
        f.store.resources.clear()
        assertTrue(cached().isEmpty())
    }

    @Test fun cachedPhysicalContentIdsEmitsVisibleProgressBeforeOffscreenAndFailsClosedWithoutPrerequisites() {
        val f = Fixture()
        f.open()
        runImmediate { f.controller.cachePhysical("page-1") }
        runImmediate { f.controller.cachePhysical("page-2") }
        runImmediate { f.controller.cachePhysical("page-3") }

        val emissions = mutableListOf<Set<String>>()
        val candidates = listOf("physical-3", "physical-1", "physical-2")
        var result = emptySet<String>()
        runImmediate {
            result = f.controller.cachedPhysicalContentIds(
                candidates = candidates,
                cachedPages = setOf(1, 2, 3),
                visible = { setOf("physical-1") },
                onProgress = { partial -> emissions += partial },
            ) {}
        }
        assertTrue("Expected visible row progress emission before offscreen completion: $emissions",
            emissions.isNotEmpty() && emissions.first() == setOf("physical-1"))
        assertEquals(setOf("physical-1", "physical-2", "physical-3"), result)

        f.store.pages.remove(f.lease to 1)
        val failedEmissions = mutableListOf<Set<String>>()
        var failedResult = emptySet<String>()
        runImmediate {
            failedResult = f.controller.cachedPhysicalContentIds(
                candidates = listOf("physical-2", "physical-3"),
                cachedPages = setOf(2, 3),
                visible = { setOf("physical-2") },
                onProgress = { partial -> failedEmissions += partial },
            ) {}
        }
        assertTrue(failedResult.isEmpty())
        assertTrue("Expected zero emissions when offline prerequisites fail: $failedEmissions", failedEmissions.isEmpty())
    }

    @Test fun ownerAuthoredCatalogueNominatesCoTranslatorAndCollectsOnlyBothChapterAuthors() {
        val f = Fixture(verifierVersion = 3)
        val first = f.pages.getValue(1)
        f.pages[1] = first.copy(catalogueSource = ForumCatalogueSource(ForumCatalogueSourceKind.FIRST, "directory", "owner", 0, 1),
            document = first.document.copy(blocks = first.document.blocks.map { block ->
                val post = block as ReaderBlock.Post
                if (post.postId == "start-a") post.copy(authorId = "co-translator") else post
            }))
        val second = f.pages.getValue(2)
        val continuation = ReaderBlock.Post("co-continuation", "co-continuation", "co-translator", blocks = listOf(
            ReaderBlock.Paragraph("co-continuation-body", "Nominated translator continuation")))
        f.pages[2] = second.copy(document = second.document.copy(blocks = second.document.blocks + continuation),
            postOrder = second.postOrder!! + continuation.postId)
        f.open(); f.build()
        assertEquals(f.candidates, f.controller.state.acceptedCatalogue!!.entries.map { it.candidate })
        runImmediate { f.controller.selectOwner("a") }
        assertNull(f.controller.state.failure)
        assertEquals(listOf("start-a", "middle-a", "co-continuation", "reply-a", "reply-middle"), f.controller.state.document!!.blocks.pids())
        assertEquals(setOf("reply-a", "reply-middle"), f.controller.state.replyPostIds)
        runImmediate { f.controller.setRepliesEnabled(false) }
        assertEquals(listOf("co-translator", "owner", "co-translator"),
            f.controller.state.document!!.blocks.map { (it as ReaderBlock.Post).authorId })
        assertEquals("start-b", (f.controller.state.unit as ForumReadingUnit.OwnerChapter).span.endPidExclusive)
        assertEquals(listOf(ForumPageTarget.PhysicalPage(1), ForumPageTarget.PhysicalPage(2), ForumPageTarget.PhysicalPage(3)), f.source.requests)
    }

    @Test fun finalNominatedCoTranslatorTraversesPagesAndStopsBeforeThirdPartyReplyWithoutEndingStory() {
        val f = finalCoTranslatorFixture(stopAtReply = true)
        runImmediate { f.controller.selectOwner("b") }
        assertNull(f.controller.state.failure)
        val selected = (f.controller.state.unit as ForumReadingUnit.OwnerChapter).span
        assertEquals(listOf("middle-a", "reply-middle", "co-continuation"), selected.orderedOwnerPids)
        assertEquals(listOf(2, 3), selected.dependencies.map { it.physicalPage })
        assertEquals(ReaderDocumentKind.CHAPTER, selected.document.kind)
        assertFalse(f.controller.state.storyEnded)
        assertNull(f.controller.state.storyBoundary)
        val reads = f.source.requests.toList()
        val offline = f.newController()
        runImmediate { offline.restoreCatalogue(); offline.selectOwner("b", offlineOnly = true) }
        assertNull(offline.state.failure)
        assertEquals(selected, (offline.state.unit as ForumReadingUnit.OwnerChapter).span)
        assertFalse(offline.state.storyEnded)
        assertEquals(reads, f.source.requests)
    }

    @Test fun finalNominatedCoTranslatorTraversesPagesUntilAdmittedNaturalThreadEnd() {
        val f = finalCoTranslatorFixture(stopAtReply = false)
        runImmediate { f.controller.selectOwner("b") }
        assertNull(f.controller.state.failure)
        val selected = (f.controller.state.unit as ForumReadingUnit.OwnerChapter).span
        assertEquals(listOf("middle-a", "reply-middle", "co-continuation", "owner-continuation"), selected.orderedOwnerPids)
        assertEquals(listOf(2, 3), selected.dependencies.map { it.physicalPage })
        assertEquals(ReaderDocumentKind.CHAPTER, selected.document.kind)
        assertTrue(f.controller.state.storyEnded)
        assertNull(f.controller.state.storyBoundary)
        val reads = f.source.requests.toList()
        val offline = f.newController()
        runImmediate { offline.restoreCatalogue(); offline.selectOwner("b", offlineOnly = true) }
        assertNull(offline.state.failure)
        assertEquals(selected, (offline.state.unit as ForumReadingUnit.OwnerChapter).span)
        assertTrue(offline.state.storyEnded)
        assertEquals(reads, f.source.requests)
    }

    private fun finalCoTranslatorFixture(stopAtReply: Boolean): Fixture {
        val f = Fixture(verifierVersion = 3)
        val first = f.pages.getValue(1)
        f.pages[1] = first.copy(catalogueSource = ForumCatalogueSource(ForumCatalogueSourceKind.FIRST, "directory", "owner", 0, 1),
            candidates = first.candidates.map { candidate ->
                if (candidate.entryId == "b") candidate.copy(startPid = "middle-a") else candidate.copy(nextStartPid = "middle-a")
            })
        val second = f.pages.getValue(2)
        f.pages[2] = second.copy(document = second.document.copy(blocks = second.document.blocks.mapIndexed { index, block ->
            (block as ReaderBlock.Post).copy(authorId = if (index == 0) "co-translator" else "owner")
        }))
        val last = f.pages.getValue(3)
        val continuation = ReaderBlock.Post("co-continuation", "co-continuation", "co-translator", blocks = listOf(
            ReaderBlock.Paragraph("co-continuation-body", "Nominated translator continuation")))
        val owner = ReaderBlock.Post("owner-continuation", "owner-continuation", "owner", blocks = listOf(
            ReaderBlock.Paragraph("owner-continuation-body", "Owner continuation")))
        val blocks = if (stopAtReply) listOf(continuation, last.document.blocks.last(), owner) else listOf(continuation, owner)
        f.pages[3] = last.copy(document = last.document.copy(blocks = blocks), postOrder = blocks.map { (it as ReaderBlock.Post).postId })
        f.source.boundary = null
        f.open(); f.build()
        return f
    }

    @Test fun nonCatalogueOwnerOnlyProjectionStillExcludesNominatedTranslatorAndOrdinaryReplies() {
        val f = Fixture()
        val first = f.pages.getValue(1)
        f.pages[1] = first.copy(document = first.document.copy(blocks = first.document.blocks.map { block ->
            val post = block as ReaderBlock.Post
            if (post.postId == "start-a") post.copy(authorId = "co-translator") else post
        }))
        f.open()
        assertFalse(f.controller.state.repliesEnabled)
        assertTrue(f.controller.state.unit is ForumReadingUnit.Physical)
        assertEquals(listOf("directory"), f.controller.state.document!!.blocks.pids())
        assertTrue(f.controller.state.document!!.blocks.all { (it as ReaderBlock.Post).authorId == f.lease.ownerId })
        assertNull(f.controller.state.acceptedCatalogue)
    }

    @Test fun crossPageDuplicatePidIsRefreshableStaleButSamePageDuplicateIsStructural() {
        for (samePage in listOf(false, true)) {
            val f = Fixture()
            val second = f.pages.getValue(2)
            val duplicate = if (samePage) second.document.blocks.first() else f.pages.getValue(1).document.blocks.last()
            // Mutate after DTO construction to exercise the controller's defensive
            // same-page check; normal ReaderDocument construction rejects it first.
            val blocks = second.document.blocks.toMutableList()
            f.pages[2] = second.copy(document = second.document.copy(blocks = blocks))
            blocks += duplicate
            f.open(); f.build()
            val origin = f.controller.state.document
            runImmediate { f.controller.selectOwner("a") }
            assertEquals(if (samePage) ForumFailureKind.STRUCTURAL else ForumFailureKind.STALE, f.controller.state.failure!!.kind)
            assertEquals(if (samePage) "duplicate-post-pid" else "cross-page-post-shift", f.controller.state.failure!!.reason)
            assertEquals(origin, f.controller.state.document)
            assertTrue(f.store.spans.isEmpty())
        }
    }

    @Test fun liveNavigationRevisionGrowthIsStaleRatherThanForeignPageCorruption() {
        val f = Fixture(); f.open(); f.build()
        val origin = f.controller.state.document
        f.pages[2] = f.pages.getValue(2).copy(navigation = f.navigation.copy(revision = "navigation-grown"))
        runImmediate { f.controller.selectOwner("a") }
        assertEquals(ForumFailureKind.STALE, f.controller.state.failure!!.kind)
        assertEquals("navigation-lease-changed", f.controller.state.failure!!.reason)
        assertEquals(origin, f.controller.state.document)
    }

    @Test fun selectedSpanTraversesPagesWithoutResolvingNextAndBadNextChapterStaysLocal() {
        val f = Fixture()
        val first = f.pages.getValue(1)
        f.pages[1] = first.copy(candidates = listOf(
            ForumCatalogueCandidate("c", "Broken later chapter", "start-b", "directory", 0),
            ForumCatalogueCandidate("b", "Middle", "middle-a", "directory", 1, "start-b"),
            ForumCatalogueCandidate("a", "First", "start-a", "directory", 2, "middle-a")))
        val third = f.pages.getValue(3)
        f.pages[3] = third.copy(document = third.document.copy(blocks = third.document.blocks.map {
            (it as ReaderBlock.Post).copy(authorId = "reply-author", blocks = listOf(ReaderBlock.Divider("${it.postId}-empty-body")))
        } + ReaderBlock.Post("last-owner", "last-owner", "owner", blocks = listOf(ReaderBlock.Paragraph("last-body", "Actual final owner body")))))
        f.source.boundary = ForumStoryBoundary(f.lease, "last-owner", 3, ForumStoryBoundaryKind.LAST_OWNER)
        f.build()
        val catalogue = requireNotNull(f.controller.state.acceptedCatalogue)
        runImmediate { f.controller.selectOwner("a") }
        assertNull(f.controller.state.failure)
        assertEquals(listOf("start-a", "reply-a"), f.controller.state.document!!.blocks.pids())
        assertEquals(setOf("reply-a"), f.controller.state.replyPostIds)
        assertEquals(listOf(ForumPageTarget.PhysicalPage(1), ForumPageTarget.PhysicalPage(2)), f.source.requests)
        assertEquals(0, f.source.boundaryRequests)
        val firstDocument = f.controller.state.document
        runImmediate { f.controller.selectOwner("b") }
        assertNull(f.controller.state.failure)
        assertEquals(listOf("middle-a", "reply-middle"), f.controller.state.document!!.blocks.pids())
        assertEquals(setOf("reply-middle"), f.controller.state.replyPostIds)
        assertEquals(listOf(ForumPageTarget.PhysicalPage(1), ForumPageTarget.PhysicalPage(2), ForumPageTarget.PhysicalPage(3)), f.source.requests)
        assertTrue(f.source.resolvedPids.isEmpty())
        val middleDocument = f.controller.state.document
        runImmediate { f.controller.selectOwner("c") }
        assertEquals(ForumFailureKind.STRUCTURAL, f.controller.state.failure!!.kind)
        assertEquals("invalid-chapter-start", f.controller.state.failure!!.reason)
        assertEquals(middleDocument, f.controller.state.document)
        assertEquals(catalogue, f.controller.state.acceptedCatalogue)
        runImmediate { f.controller.selectOwner("a") }
        assertNull(f.controller.state.failure)
        assertEquals(firstDocument, f.controller.state.document)
    }

    @Test fun nextDelimiterNeedsNeitherOwnerNorBodyAndOnlySelectedStartGetsPidResolution() {
        for (nonowner in listOf(false, true)) {
            val f = Fixture()
            f.pages[1] = f.pages.getValue(1).copy(candidates = listOf(
                ForumCatalogueCandidate("b", "Middle", "middle-a", "directory", 0, "start-b"),
                ForumCatalogueCandidate("c", "Broken next chapter", "start-b", "directory", 1)))
            val third = f.pages.getValue(3)
            val delimiter = third.document.blocks.first() as ReaderBlock.Post
            val invalidStart = if (nonowner) delimiter.copy(authorId = "reply-author")
                else delimiter.copy(blocks = listOf(ReaderBlock.Divider("empty-next-body")))
            f.pages[3] = third.copy(document = third.document.copy(blocks = listOf(invalidStart) + third.document.blocks.drop(1) +
                ReaderBlock.Post("last-owner", "last-owner", "owner", blocks = listOf(ReaderBlock.Paragraph("last-body", "Final owner body")))))
            f.source.boundary = ForumStoryBoundary(f.lease, "last-owner", 3, ForumStoryBoundaryKind.LAST_OWNER)
            f.open(); f.build()
            val catalogue = f.controller.state.acceptedCatalogue
            runImmediate { f.controller.selectOwner("b") }
            assertNull(f.controller.state.failure)
            assertEquals(listOf("middle-a", "reply-middle"), f.controller.state.document!!.blocks.pids())
            assertEquals(setOf("reply-middle"), f.controller.state.replyPostIds)
            assertEquals(listOf("middle-a"), f.source.resolvedPids)
            assertEquals(listOf(ForumPageTarget.PhysicalPage(1), ForumPageTarget.PhysicalPage(2), ForumPageTarget.PhysicalPage(3)), f.source.requests)
            val origin = f.controller.state.document
            val locator = f.controller.state.locator
            runImmediate { f.controller.cacheOwnerChapter("b") }
            assertNull(f.controller.state.failure)
            assertTrue("b" in f.controller.state.cachedOwnerEntries)
            val reads = f.source.requests.toList()
            val offline = f.newController()
            runImmediate { offline.restoreCatalogue(); offline.selectOwner("b", offlineOnly = true) }
            assertNull(offline.state.failure)
            assertEquals(origin, offline.state.document)
            assertEquals(reads, f.source.requests)
            runImmediate { f.controller.selectOwner("c") }
            if (nonowner) {
                assertNull(f.controller.state.failure)
                assertEquals(listOf("start-b", "reply-b", "last-owner"), f.controller.state.document!!.blocks.pids())
            } else {
                assertEquals("invalid-chapter-start", f.controller.state.failure!!.reason)
                assertEquals(origin, f.controller.state.document)
                assertEquals(locator, f.controller.state.locator)
            }
            assertEquals(catalogue, f.controller.state.acceptedCatalogue)
            assertEquals(listOf("middle-a"), f.source.resolvedPids)
        }
    }

    @Test fun missingDeclaredDelimiterAtNaturalThreadEndKeepsSelectedContentWithoutClaimingCompletion() {
        val f = Fixture()
        f.pages[1] = f.pages.getValue(1).copy(candidates = listOf(
            ForumCatalogueCandidate("a", "First", "start-a", "directory", 0, "missing-next"),
            ForumCatalogueCandidate("b", "Unreachable", "missing-next", "directory", 1)))
        f.source.boundary = null
        f.open(); f.build()
        val catalogue = f.controller.state.acceptedCatalogue
        runImmediate { f.controller.selectOwner("a") }
        assertNull(f.controller.state.failure)
        val selected = (f.controller.state.unit as ForumReadingUnit.OwnerChapter).span
        assertEquals(listOf("start-a", "middle-a", "start-b"), selected.orderedOwnerPids)
        assertEquals(ReaderDocumentKind.THREAD_PAGE, selected.document.kind)
        assertNull(selected.endPidExclusive)
        assertFalse(f.controller.state.storyEnded)
        assertEquals(catalogue, f.controller.state.acceptedCatalogue)
        assertTrue(f.controller.state.cachedOwnerEntries.isEmpty())
        assertTrue(f.source.resolvedPids.isEmpty())
        assertTrue(f.source.requests.none { it is ForumPageTarget.Post })
        val reads = f.source.requests.toList()
        val offline = f.newController()
        runImmediate { offline.restoreCatalogue(); offline.selectOwner("a", offlineOnly = true) }
        assertNull(offline.state.failure)
        assertEquals(selected, (offline.state.unit as ForumReadingUnit.OwnerChapter).span)
        assertFalse(offline.state.storyEnded)
        assertTrue(offline.state.cachedOwnerEntries.isEmpty())
        assertEquals(reads, f.source.requests)
    }

    @Test fun missingDelimiterStopsAtIndependentStoryEndAndNeverClaimsCompleteOfflineChapter() {
        val f = Fixture()
        f.pages[1] = f.pages.getValue(1).copy(candidates = listOf(
            ForumCatalogueCandidate("a", "First", "start-a", "directory", 0, "missing-next"),
            ForumCatalogueCandidate("b", "Unreachable", "missing-next", "directory", 1)))
        f.source.boundary = ForumStoryBoundary(f.lease, "middle-a", 2, ForumStoryBoundaryKind.EXPLICIT_END)
        f.open(); f.build()
        runImmediate { f.controller.selectOwner("a") }
        assertNull(f.controller.state.failure)
        val selected = (f.controller.state.unit as ForumReadingUnit.OwnerChapter).span
        assertEquals(listOf("start-a", "middle-a"), selected.orderedOwnerPids)
        assertEquals(ReaderDocumentKind.THREAD_PAGE, selected.document.kind)
        assertNull(selected.endPidExclusive)
        assertTrue(f.controller.state.storyEnded)
        assertEquals(listOf(1, 2), selected.dependencies.map { it.physicalPage })
        assertTrue(f.source.requests.none { it == ForumPageTarget.PhysicalPage(3) || it is ForumPageTarget.Post })
        runImmediate { f.controller.selectTrailingReplies() }
        assertEquals(listOf("reply-middle"), f.controller.state.document!!.blocks.pids())
        val savedTail = ReaderDocumentSession(requireNotNull(f.controller.state.document), null, ReaderPresentation.SCROLL)
            .navigateToBlock(0, 4).locator
        runImmediate { f.controller.navigateTrailingReplies(false, landAtEnd = true) }
        val returned = f.controller.state
        assertNull(returned.failure)
        assertEquals(selected, (returned.unit as ForumReadingUnit.OwnerChapter).span)
        assertEquals("First", returned.adjacentTicket?.targetLabel)
        assertEquals("middle-a", returned.locator?.blockId)
        assertEquals("Continued owner body".length, returned.locator?.characterOffset)
        assertEquals(ReaderDocumentKind.THREAD_PAGE, returned.document!!.kind)
        assertTrue(returned.storyEnded)
        assertTrue("missing-next" !in f.source.resolvedPids)
        runImmediate { f.controller.cacheOwnerChapter("a") }
        assertNull(f.controller.state.failure)
        assertTrue(f.controller.state.cachedOwnerEntries.isEmpty())
        assertEquals(selected.document, f.controller.state.document)
        val reads = f.source.requests.toList()
        val offline = f.newController()
        runImmediate { offline.restoreCatalogue(); offline.selectOwner("a", offlineOnly = true) }
        assertNull(offline.state.failure)
        assertEquals(selected, (offline.state.unit as ForumReadingUnit.OwnerChapter).span)
        assertTrue(offline.state.storyEnded)
        assertTrue(offline.state.cachedOwnerEntries.isEmpty())
        assertEquals(reads, f.source.requests)
        runImmediate { f.controller.loadPhysical(physicalPage = 2) }
        val physical = requireNotNull(f.controller.state.document)
        val locator = ReaderDocumentSession(physical, null, ReaderPresentation.SCROLL).navigateToBlock(0, 2).locator
        f.controller.observeDisplayed(physical, locator, LocatorPrecision.EXACT)
        assertTrue(f.controller.state.adoptionAvailable)
        runImmediate { f.controller.offerAdoption() }
        assertEquals("a", f.controller.state.adoptionOffer!!.entryId)
        assertTrue(f.controller.confirmAdoption(f.controller.state.adoptionOffer!!))
        assertEquals(ReaderDocumentKind.THREAD_PAGE, f.controller.state.document!!.kind)
        assertEquals("middle-a", f.controller.state.locator!!.blockId)
        assertEquals(2, f.controller.state.locator!!.characterOffset)
        assertTrue(f.controller.state.cachedOwnerEntries.isEmpty())
        assertEquals(reads, f.source.requests)
        f.controller.close()
        val requests = f.source.requests.toList()
        for (cachedOnly in listOf(false, true)) {
            val rebuilt = f.newController()
            runImmediate {
                rebuilt.loadPhysical(physicalPage = 1, offlineOnly = cachedOnly)
                if (cachedOnly) rebuilt.restoreCatalogue() else rebuilt.discoverInitialCatalogue()
                rebuilt.resume(savedTail, offlineOnly = cachedOnly)
            }
            assertTrue(rebuilt.state.resumedFrom === savedTail)
            f.store.spanReads.clear()
            runImmediate { rebuilt.navigateTrailingReplies(false, offlineOnly = cachedOnly, landAtEnd = true) }
            val restored = rebuilt.state
            assertNull(restored.failure)
            assertEquals(selected, (restored.unit as ForumReadingUnit.OwnerChapter).span)
            assertEquals("middle-a", restored.locator?.blockId)
            assertEquals("Continued owner body".length, restored.locator?.characterOffset)
            assertEquals(ReaderDocumentKind.THREAD_PAGE, restored.document!!.kind)
            assertTrue(restored.cachedOwnerEntries.isEmpty())
            assertEquals(listOf("a"), f.store.spanReads)
            assertEquals(requests, f.source.requests)
            rebuilt.close()
        }
    }

    @Test fun rebuiltTailPrefersRecoveredTerminalOverStaleUnresolvedSpan() {
        val f = Fixture()
        f.pages[1] = f.pages.getValue(1).copy(candidates = listOf(
            f.candidates[0].copy(startPid = "middle-a"), f.candidates[1].copy(nextStartPid = "middle-a")))
        val second = f.pages.getValue(2)
        f.pages[2] = second.copy(document = second.document.copy(blocks = second.document.blocks.drop(1)))
        f.open(); f.build()
        runImmediate { f.controller.selectOwner("a") }
        val stale = (f.controller.state.unit as ForumReadingUnit.OwnerChapter).span
        assertEquals(ReaderDocumentKind.THREAD_PAGE, stale.document.kind)
        f.pages[2] = second.copy(document = second.document.copy(blocks = second.document.blocks.take(1)))
        runImmediate { f.controller.selectOwner("b", refresh = true) }
        assertNull(f.controller.state.failure)
        val terminal = (f.controller.state.unit as ForumReadingUnit.OwnerChapter).span
        assertEquals("b", terminal.entryId)
        assertEquals(ReaderDocumentKind.CHAPTER, terminal.document.kind)
        assertEquals(stale.dependencies.last(), terminal.dependencies.last())
        assertEquals(stale, f.store.spans[Triple(f.lease, terminal.catalogueFingerprint, "a")])
        runImmediate { f.controller.selectTrailingReplies() }
        val saved = ReaderDocumentSession(requireNotNull(f.controller.state.document), null, ReaderPresentation.SCROLL)
            .navigateToBlock(0, 4).locator
        f.controller.close()
        val reads = f.source.requests.toList()
        val rebuilt = f.newController()
        runImmediate { rebuilt.loadPhysical(offlineOnly = true); rebuilt.restoreCatalogue(); rebuilt.resume(saved, offlineOnly = true) }
        assertTrue(rebuilt.state.resumedFrom === saved)
        f.store.spanReads.clear()
        runImmediate { rebuilt.navigateTrailingReplies(false, offlineOnly = true, landAtEnd = true) }
        assertNull(rebuilt.state.failure)
        assertEquals(terminal, (rebuilt.state.unit as ForumReadingUnit.OwnerChapter).span)
        assertEquals("Chapter B", rebuilt.state.adjacentTicket?.targetLabel)
        assertEquals("start-b", rebuilt.state.locator?.blockId)
        assertEquals("Final chapter body".length, rebuilt.state.locator?.characterOffset)
        assertEquals(listOf("b"), f.store.spanReads)
        assertEquals(reads, f.source.requests)
        rebuilt.close()
    }

    @Test fun rebuiltTailSkipsStaleTerminalWhenItsStartDisappears() {
        val f = Fixture()
        f.pages[1] = f.pages.getValue(1).copy(candidates = listOf(
            f.candidates[0].copy(startPid = "middle-a"), f.candidates[1].copy(nextStartPid = "middle-a")))
        f.open(); f.build()
        runImmediate { f.controller.selectOwner("b") }
        val stale = (f.controller.state.unit as ForumReadingUnit.OwnerChapter).span
        assertEquals(ReaderDocumentKind.CHAPTER, stale.document.kind)
        val second = f.pages.getValue(2)
        f.pages[2] = second.copy(document = second.document.copy(blocks = second.document.blocks.drop(1)))
        runImmediate { f.controller.selectOwner("a", refresh = true) }
        assertNull(f.controller.state.failure)
        val selected = (f.controller.state.unit as ForumReadingUnit.OwnerChapter).span
        assertEquals(stale.dependencies.last(), selected.dependencies.last())
        assertNotEquals(stale.dependencies.first(), selected.dependencies[1])
        val key = Triple(f.lease, selected.catalogueFingerprint, "b")
        assertEquals(stale, f.store.spans[key])
        val saved = f.saveAndCloseTail()
        f.checkRebuiltStoryEnd(saved, selected)
        // Matching the new page digest still cannot manufacture the old start.
        f.store.spans[key] = stale.copy(dependencies = selected.dependencies.drop(1))
        f.checkRebuiltStoryEnd(saved, selected)
    }

    @Test fun rebuiltTailSkipsCompleteMiddleChapterEndingBeforeReversedStart() {
        val f = Fixture()
        val first = f.pages.getValue(1)
        val b = ReaderBlock.Post("before-b", "before-b", "owner", blocks = listOf(ReaderBlock.Paragraph("b-body", "Body B")))
        val c = ReaderBlock.Post("before-c", "before-c", "other", blocks = listOf(ReaderBlock.Divider("empty-c")))
        f.pages[1] = first.copy(document = first.document.copy(
            blocks = first.document.blocks.take(1) + b + c + first.document.blocks.drop(1)), candidates = listOf(
            ForumCatalogueCandidate("c", "Empty", c.postId, "directory", 0),
            ForumCatalogueCandidate("a", "First", "start-a", "directory", 1, b.postId),
            ForumCatalogueCandidate("b", "Middle", b.postId, "directory", 2, c.postId)))
        f.open(); f.build()
        runImmediate { f.controller.selectOwner("b") }
        val middle = (f.controller.state.unit as ForumReadingUnit.OwnerChapter).span
        assertEquals(c.postId, middle.endPidExclusive)
        assertEquals(ReaderDocumentKind.CHAPTER, middle.document.kind)
        runImmediate { f.controller.selectOwner("a") }
        val selected = (f.controller.state.unit as ForumReadingUnit.OwnerChapter).span
        f.checkRebuiltStoryEnd(f.saveAndCloseTail(), selected)
    }

    private fun Fixture.saveAndCloseTail(): ReaderLocator {
        runImmediate { controller.selectTrailingReplies() }
        val saved = ReaderDocumentSession(requireNotNull(controller.state.document), null, ReaderPresentation.SCROLL)
            .navigateToBlock(0, 4).locator
        controller.close()
        return saved
    }

    private fun Fixture.checkRebuiltStoryEnd(saved: ReaderLocator, selected: VerifiedForumSpan) {
        val reads = source.requests.toList()
        // Exactly the winning span fits; a second charge for page two would exhaust the budget.
        val rebuilt = ForumReaderController(lease, source, store, {}, ForumReaderLimits(spanPages = 3, normalizedBytes = 3000))
        runImmediate { rebuilt.loadPhysical(offlineOnly = true); rebuilt.restoreCatalogue(); rebuilt.resume(saved, offlineOnly = true) }
        assertTrue(rebuilt.state.resumedFrom === saved)
        store.spanReads.clear()
        runImmediate { rebuilt.navigateTrailingReplies(false, offlineOnly = true, landAtEnd = true) }
        assertNull(rebuilt.state.failure)
        assertEquals(listOf("a"), store.spanReads)
        assertEquals(selected, (rebuilt.state.unit as ForumReadingUnit.OwnerChapter).span)
        assertEquals(ReaderDocumentKind.THREAD_PAGE, selected.document.kind)
        assertEquals("start-b", rebuilt.state.locator?.blockId)
        assertTrue(rebuilt.state.storyEnded)
        assertEquals(reads, source.requests)
        rebuilt.close()
    }

    @Test fun cancellingPredecessorLookupPreservesOfflineTail() {
        val f = Fixture()
        f.pages[1] = f.pages.getValue(1).copy(candidates = listOf(
            ForumCatalogueCandidate("b", "Unreachable", "missing-next", "directory", 0),
            ForumCatalogueCandidate("a", "First", "start-a", "directory", 1, "missing-next")))
        f.source.boundary = ForumStoryBoundary(f.lease, "middle-a", 2, ForumStoryBoundaryKind.EXPLICIT_END)
        f.open(); f.build()
        runImmediate { f.controller.selectOwner("a"); f.controller.selectTrailingReplies() }
        val saved = ReaderDocumentSession(requireNotNull(f.controller.state.document), null, ReaderPresentation.SCROLL)
            .navigateToBlock(0, 4).locator
        f.controller.close()
        f.store.beforeSpanLookup = { throw CancellationException("cancelled return") }
        val reads = f.source.requests.toList()
        val rebuilt = f.newController()
        runImmediate { rebuilt.loadPhysical(offlineOnly = true); rebuilt.restoreCatalogue(); rebuilt.resume(saved, offlineOnly = true) }
        f.store.spanReads.clear()
        val origin = rebuilt.state
        assertTrue(origin.resumedFrom === saved)
        val cancelled = start { rebuilt.navigateTrailingReplies(false, offlineOnly = true, landAtEnd = true) }
        assertTrue(cancelled.failure is CancellationException)
        assertTrue(origin.document === rebuilt.state.document)
        assertEquals(origin.locator, rebuilt.state.locator)
        assertTrue(f.store.spanReads.isEmpty())
        f.store.beforeSpanLookup = null
        runImmediate { rebuilt.navigateTrailingReplies(false, offlineOnly = true, landAtEnd = true) }
        assertNull(rebuilt.state.failure)
        assertEquals(listOf("a"), f.store.spanReads)
        assertEquals(ReaderDocumentKind.THREAD_PAGE, rebuilt.state.document!!.kind)
        assertEquals("middle-a", rebuilt.state.locator?.blockId)
        assertEquals(reads, f.source.requests)
        rebuilt.close()
    }

    @Test fun rebuiltTailFindsProvedStoryBeforeMultipleUnreachableStartsWithoutScanning() {
        val f = Fixture()
        f.pages[1] = f.pages.getValue(1).copy(candidates = listOf(
            ForumCatalogueCandidate("c", "Missing C", "missing-c", "directory", 0),
            ForumCatalogueCandidate("a", "First", "start-a", "directory", 1, "missing-b"),
            ForumCatalogueCandidate("b", "Missing B", "missing-b", "directory", 2, "missing-c")))
        f.source.boundary = ForumStoryBoundary(f.lease, "middle-a", 2, ForumStoryBoundaryKind.EXPLICIT_END)
        f.open(); f.build()
        runImmediate { f.controller.selectOwner("a") }
        val selected = (f.controller.state.unit as ForumReadingUnit.OwnerChapter).span
        runImmediate { f.controller.selectTrailingReplies() }
        val tail = requireNotNull(f.controller.state.document)
        val saved = ReaderDocumentSession(tail, null, ReaderPresentation.SCROLL).navigateToBlock(0, 4).locator
        f.controller.close()
        val reads = f.source.requests.toList()
        for (offline in listOf(false, true)) {
            val rebuilt = f.newController()
            runImmediate {
                rebuilt.loadPhysical(offlineOnly = offline)
                if (offline) rebuilt.restoreCatalogue() else rebuilt.discoverInitialCatalogue()
                rebuilt.resume(saved, offlineOnly = offline)
            }
            assertTrue(rebuilt.state.resumedFrom === saved)
            f.store.spanReads.clear()
            runImmediate { rebuilt.navigateTrailingReplies(false, offlineOnly = offline, landAtEnd = true) }
            assertNull(rebuilt.state.failure)
            assertEquals(listOf("a"), f.store.spanReads)
            assertEquals(selected, (rebuilt.state.unit as ForumReadingUnit.OwnerChapter).span)
            assertEquals(ReaderDocumentKind.THREAD_PAGE, rebuilt.state.document!!.kind)
            assertEquals("middle-a", rebuilt.state.locator?.blockId)
            assertTrue(rebuilt.state.cachedOwnerEntries.isEmpty())
            assertEquals(reads, f.source.requests)
            rebuilt.close()
        }
        // A selector cannot excuse a changed dependency earlier in the same span.
        val key = Triple(f.lease, selected.catalogueFingerprint, "a")
        val stale = selected.dependencies.first().copy(digest = "0".repeat(64))
        f.store.spans[key] = selected.copy(dependencies = listOf(stale, selected.dependencies.last()))
        val rejected = f.newController()
        runImmediate {
            rejected.loadPhysical(offlineOnly = true); rejected.restoreCatalogue(); rejected.resume(saved, offlineOnly = true)
            rejected.navigateTrailingReplies(false, offlineOnly = true, landAtEnd = true)
        }
        assertEquals(ForumFailureKind.STALE, rejected.state.failure?.kind)
        assertEquals(tail, rejected.state.document)
        assertEquals(reads, f.source.requests)
    }

    @Test fun unreachableDelimiterContinuationPreservesOriginWithoutPartialSpan() {
        val f = Fixture()
        f.open(); f.build()
        val origin = f.controller.state.document
        val catalogue = f.controller.state.acceptedCatalogue
        f.source.beforeReturn = {
            if (f.source.requests.last() == ForumPageTarget.PhysicalPage(2))
                f.source.failure = java.io.IOException("Endpoint page unavailable")
        }
        runImmediate { f.controller.selectOwner("a") }
        assertEquals(ForumFailureKind.TRANSIENT, f.controller.state.failure!!.kind)
        assertEquals(origin, f.controller.state.document)
        assertEquals(catalogue, f.controller.state.acceptedCatalogue)
        assertTrue(f.store.spans.isEmpty())
        assertEquals(listOf(ForumPageTarget.PhysicalPage(1), ForumPageTarget.PhysicalPage(2), ForumPageTarget.PhysicalPage(3)), f.source.requests)
        assertTrue(f.source.resolvedPids.isEmpty())
    }

    @Test fun cancelledSequentialTraversalCannotReadNextPageOrPublishPartialSpan() {
        val f = Fixture(); f.open(); f.build()
        val origin = f.controller.state.document
        val locator = f.controller.state.locator
        val catalogue = f.controller.state.acceptedCatalogue
        f.source.pauseNext = true
        val pending = start { f.controller.selectOwner("a") }
        assertFalse(pending.finished)
        assertEquals(listOf(ForumPageTarget.PhysicalPage(1), ForumPageTarget.PhysicalPage(2)), f.source.requests)
        assertTrue(f.source.resolvedPids.isEmpty())
        f.controller.cancel()
        f.source.pending!!.resume(f.pages.getValue(2))
        assertTrue(pending.finished)
        assertEquals(origin, f.controller.state.document)
        assertEquals(locator, f.controller.state.locator)
        assertEquals(catalogue, f.controller.state.acceptedCatalogue)
        assertTrue(f.store.spans.isEmpty())
        assertEquals(listOf(ForumPageTarget.PhysicalPage(1), ForumPageTarget.PhysicalPage(2)), f.source.requests)
    }

    @Test fun interiorAdoptionUsesActualDelimiterPositionEvenWhenNextChapterIsInvalid() {
        val f = Fixture()
        val terminal = f.pages.getValue(3)
        val nextStart = terminal.document.blocks.first() as ReaderBlock.Post
        f.pages[3] = terminal.copy(document = terminal.document.copy(blocks = listOf(nextStart.copy(authorId = "reply-author")) +
            terminal.document.blocks.drop(1) + ReaderBlock.Post("last-owner", "last-owner", "owner",
                blocks = listOf(ReaderBlock.Paragraph("last-body", "Final owner body")))))
        f.source.boundary = ForumStoryBoundary(f.lease, "last-owner", 3, ForumStoryBoundaryKind.LAST_OWNER)
        f.open(); f.build()
        runImmediate { f.controller.loadPhysical(physicalPage = 3); f.controller.loadPhysical(physicalPage = 2) }
        val physical = requireNotNull(f.controller.state.document)
        val locator = ReaderDocumentSession(physical, null, ReaderPresentation.SCROLL).navigateToBlock(0, 2).locator
        f.controller.observeDisplayed(physical, locator, LocatorPrecision.EXACT)
        assertTrue(f.controller.state.adoptionAvailable)
        val reads = f.source.requests.toList()
        runImmediate { f.controller.offerAdoption() }
        assertNull(f.controller.state.failure)
        assertEquals("a", f.controller.state.adoptionOffer!!.entryId)
        assertEquals(reads, f.source.requests)
        assertTrue(f.source.resolvedPids.isEmpty())
        assertTrue(f.controller.confirmAdoption(f.controller.state.adoptionOffer!!))
        assertEquals(listOf("start-a", "middle-a", "reply-a", "reply-middle"), f.controller.state.document!!.blocks.pids())
        assertEquals("middle-a", f.controller.state.locator!!.blockId)
        assertEquals(2, f.controller.state.locator!!.characterOffset)
    }

    @Test fun adjacentPreloadTraversesToInvalidLaterDelimiterWithoutResolvingIt() {
        val f = Fixture()
        f.pages[1] = f.pages.getValue(1).copy(candidates = listOf(
            ForumCatalogueCandidate("a", "First", "start-a", "directory", 0, "middle-a"),
            ForumCatalogueCandidate("b", "Middle", "middle-a", "directory", 1, "start-b"),
            ForumCatalogueCandidate("c", "Invalid later chapter", "start-b", "directory", 2)))
        val terminal = f.pages.getValue(3)
        f.pages[3] = terminal.copy(document = terminal.document.copy(blocks = terminal.document.blocks.map {
            (it as ReaderBlock.Post).copy(authorId = "reply-author")
        } + ReaderBlock.Post("last-owner", "last-owner", "owner", blocks = listOf(ReaderBlock.Paragraph("last-body", "Final owner body")))))
        f.source.boundary = ForumStoryBoundary(f.lease, "last-owner", 3, ForumStoryBoundaryKind.LAST_OWNER)
        f.open(); f.build()
        runImmediate { f.controller.selectOwner("a") }
        val origin = f.controller.state
        val storedPages = f.store.pages.toMap()
        val storedSpans = f.store.spans.toMap()
        runImmediate { f.controller.prefetchAdjacent() }
        assertTrue(origin === f.controller.state)
        assertEquals(storedPages, f.store.pages)
        assertEquals(storedSpans, f.store.spans)
        assertEquals(listOf(ForumPageTarget.PhysicalPage(1), ForumPageTarget.PhysicalPage(2), ForumPageTarget.PhysicalPage(3)), f.source.requests)
        assertTrue(f.source.resolvedPids.isEmpty())
        val reads = f.source.requests.toList()
        runImmediate { f.controller.navigateOwner(true) }
        assertNull(f.controller.state.failure)
        assertEquals("b", (f.controller.state.unit as ForumReadingUnit.OwnerChapter).entryId)
        assertEquals(listOf("middle-a", "reply-middle"), f.controller.state.document!!.blocks.pids())
        assertEquals(setOf("reply-middle"), f.controller.state.replyPostIds)
        assertEquals(reads, f.source.requests)
        assertTrue(f.store.spans.keys.any { it.third == "b" })
    }

    @Test fun delimiterBeforeSelectedStartOnSamePageDoesNotVetoNaturalEndFallback() {
        val f = Fixture()
        f.pages[1] = f.pages.getValue(1).copy(candidates = listOf(
            ForumCatalogueCandidate("before", "Earlier target", "directory", "directory", 0),
            ForumCatalogueCandidate("a", "Selected", "start-a", "directory", 1, "directory")))
        f.source.boundary = null
        f.build()
        runImmediate { f.controller.selectOwner("a") }
        assertNull(f.controller.state.failure)
        val span = (f.controller.state.unit as ForumReadingUnit.OwnerChapter).span
        assertEquals(listOf("start-a", "middle-a", "start-b"), span.orderedOwnerPids)
        assertEquals(ReaderDocumentKind.THREAD_PAGE, span.document.kind)
        assertNull(span.endPidExclusive)
        assertFalse(f.controller.state.storyEnded)
        assertTrue(f.source.resolvedPids.isEmpty())
        assertTrue(f.source.requests.none { it is ForumPageTarget.Post })
    }

    @Test fun reversedDeclaredTargetBeforeStartDoesNotVetoReadableSelectedChapterAtNaturalEnd() {
        val f = Fixture()
        f.pages[1] = f.pages.getValue(1).copy(candidates = f.candidates.map {
            it.copy(nextStartPid = if (it.entryId == "b") "start-a" else null)
        })
        f.open(); f.build()
        val catalogue = requireNotNull(f.controller.state.acceptedCatalogue)
        val boundary = f.controller.state.storyBoundary
        runImmediate { f.controller.selectOwner("b") }
        assertNull(f.controller.state.failure)
        val selected = (f.controller.state.unit as ForumReadingUnit.OwnerChapter).span
        assertEquals(listOf("start-b"), selected.orderedOwnerPids)
        assertEquals(ReaderDocumentKind.THREAD_PAGE, selected.document.kind)
        assertNull(selected.endPidExclusive)
        assertEquals(catalogue, f.controller.state.acceptedCatalogue)
        assertEquals(boundary, f.controller.state.storyBoundary)
        assertEquals(selected, f.store.spans.values.single())
        runImmediate { f.controller.selectOwner("a") }
        assertNull(f.controller.state.failure)
        assertEquals(listOf("start-a", "middle-a", "start-b", "reply-a", "reply-middle"), f.controller.state.document!!.blocks.pids())
    }

    @Test fun lastChapterUsesIndependentStoryBoundaryNotThreadEndOrCatalogueInference() {
        val f = Fixture()
        f.source.boundary = ForumStoryBoundary(f.lease, "middle-a", 2, ForumStoryBoundaryKind.EXPLICIT_END)
        f.pages[1] = f.pages.getValue(1).copy(candidates = listOf(f.candidates.last().copy(nextStartPid = null)))
        f.build()
        assertEquals(0, f.source.boundaryRequests)
        runImmediate { f.controller.selectOwner("a") }
        assertNull(f.controller.state.failure)
        assertEquals(1, f.source.boundaryRequests)
        val span = (f.controller.state.unit as ForumReadingUnit.OwnerChapter).span
        assertEquals(listOf("start-a", "middle-a"), span.orderedOwnerPids)
        assertEquals(listOf(1, 2), span.dependencies.map { it.physicalPage })
        assertFalse(f.pages.getValue(2).threadEnd)
        assertTrue(f.controller.state.storyEnded)
        assertTrue(f.source.requests.none { it == ForumPageTarget.PhysicalPage(3) })
    }

    @Test fun adoptionForInteriorPostWaitsForActuallyKnownNextBoundaryWithoutPrefetching() {
        val f = Fixture(); f.open(); f.build()
        runImmediate { f.controller.loadPhysical(physicalPage = 2) }
        val document = requireNotNull(f.controller.state.document)
        val locator = ReaderDocumentSession(document, null, ReaderPresentation.SCROLL).navigateToBlock(0, 2).locator
        f.controller.observeDisplayed(document, locator, LocatorPrecision.EXACT)
        assertFalse(f.controller.state.adoptionAvailable)
        val requests = f.source.requests.toList()
        runImmediate { f.controller.offerAdoption() }
        assertNull(f.controller.state.adoptionOffer)
        assertEquals(requests, f.source.requests)
        runImmediate { f.controller.loadPhysical(physicalPage = 3); f.controller.loadPhysical(physicalPage = 2) }
        f.controller.observeDisplayed(f.controller.state.document!!, locator, LocatorPrecision.EXACT)
        assertTrue(f.controller.state.adoptionAvailable)
        runImmediate { f.controller.offerAdoption() }
        assertEquals("a", f.controller.state.adoptionOffer!!.entryId)
    }

    @Test fun unchangedDownloadPreservesInteriorAdoptionAcrossPages() = checkInteriorAdoption(prefetch = false)

    @Test fun unchangedDownloadPreservesClaimedPrefetchDelimiter() = checkInteriorAdoption(prefetch = true)

    private fun checkInteriorAdoption(prefetch: Boolean) {
        val f = Fixture(verifierVersion = 3)
        if (prefetch) f.pages[1] = f.pages.getValue(1).copy(candidates = f.candidates +
            ForumCatalogueCandidate("intro", "Opening", "directory", "directory", 2, "start-a"))
        f.open(); f.build()
        runImmediate {
            if (prefetch) {
                f.controller.selectOwner("intro")
                f.controller.prefetchAdjacent()
                assertFalse(f.store.pages.containsKey(f.lease to 3))
            } else f.controller.loadPhysical(physicalPage = 3)
            f.controller.loadPhysical(physicalPage = 2)
        }
        val document = requireNotNull(f.controller.state.document)
        val locator = ReaderDocumentSession(document, null, ReaderPresentation.SCROLL).navigateToBlock(0, 2).locator
        f.controller.observeDisplayed(document, locator, LocatorPrecision.EXACT)
        assertTrue(f.controller.state.adoptionAvailable)
        val requests = f.source.requests.toList()
        f.store.beforeWrite = { if (it == null) throw ForumCacheReplaced() }
        assertTrue(start { f.controller.offerAdoption() }.failure is ForumCacheReplaced)
        assertEquals(f.pages.getValue(3), f.store.pages[f.lease to 3])
        assertTrue(document === f.controller.state.document)
        assertEquals(locator, f.controller.state.locator)
        assertTrue("unchanged chapter boundaries must retain adoption", f.controller.state.adoptionAvailable)
        f.store.beforeWrite = null
        runImmediate { f.controller.offerAdoption() }
        val offer = requireNotNull(f.controller.state.adoptionOffer)
        assertEquals("a", offer.entryId)
        assertTrue(f.controller.confirmAdoption(offer))
        val mounted = ReaderDocumentSession(requireNotNull(f.controller.state.document), f.controller.state.locator,
            ReaderPresentation.SCROLL).position
        assertEquals("middle-a", mounted.locator.blockId)
        assertEquals(2, mounted.locator.characterOffset)
        assertEquals(LocatorPrecision.EXACT, mounted.precision)
        assertEquals(requests, f.source.requests)
    }

    @Test fun completeReplyModeKeepsEveryPostAndOrderedQuoteImageBodyInSameReaderDocument() {
        val f = Fixture()
        f.open()
        val origin = f.controller.state.document!!
        val locator = ReaderDocumentSession(origin, null, ReaderPresentation.SCROLL).navigateToBlock(1, 2).locator
        f.controller.observeDisplayed(origin, locator, LocatorPrecision.EXACT)
        runImmediate { f.controller.setRepliesEnabled(true) }
        val replies = f.controller.state.document!!
        assertEquals(listOf("directory", "start-a", "reply-a"), replies.blocks.pids())
        assertEquals(locator.blockId, f.controller.state.locator!!.blockId)
        assertEquals(locator.characterOffset, f.controller.state.locator!!.characterOffset)
        assertEquals(f.pages.getValue(1).document.blocks, replies.blocks)
        assertTrue(f.controller.state.repliesEnabled)
        f.controller.setOwnerHeaderVisible(true)
        assertEquals(replies, f.controller.state.document)
        runImmediate { f.controller.offerAdoption() }
        assertNull(f.controller.state.adoptionOffer)
    }

    @Test fun physicalReplySwitchParksExactReplyAndRestoresItWithoutAnotherRead() {
        val f = Fixture()
        f.open()
        runImmediate { f.controller.setRepliesEnabled(true) }
        val document = f.controller.state.document!!
        val locator = ReaderDocumentSession(document, null, ReaderPresentation.SCROLL).navigateToBlock(2, 4).locator
        f.controller.observeDisplayed(document, locator, LocatorPrecision.EXACT)
        runImmediate { f.controller.setRepliesEnabled(false) }
        assertNull(f.controller.state.failure)
        assertEquals(listOf("directory", "start-a"), f.controller.state.document!!.blocks.pids())
        assertEquals(locator, f.controller.state.hiddenReply)
        assertFalse(f.controller.state.repliesEnabled)
        runImmediate { f.controller.setRepliesEnabled(true) }
        assertEquals(document, f.controller.state.document)
        assertEquals(locator.blockId, f.controller.state.locator?.blockId)
        assertEquals(4, f.controller.state.locator?.characterOffset)
        assertNull(f.controller.state.hiddenReply)
        assertTrue(f.source.requests.isEmpty())
    }

    @Test fun noDirectoryIncompleteDiscoveryAndSingleEntryHaveIndependentOutcomes() {
        val f = Fixture()
        f.pages[1] = f.pages.getValue(1).copy(candidates = emptyList(), candidatesComplete = true)
        f.open(); f.build()
        assertEquals(ForumCatalogueState.NoDirectory, f.controller.state.catalogue)
        assertTrue(f.store.catalogues.isEmpty())
        f.pages[1] = f.pages.getValue(1).copy(candidatesComplete = false, coverEvidence = ForumCoverEvidence.Unresolved)
        f.build()
        assertEquals(ForumFailureKind.INCOMPLETE, f.controller.state.failure!!.kind)
        assertTrue(f.controller.state.catalogue is ForumCatalogueState.Failed)
        assertTrue(f.store.catalogues.isEmpty())
        val one = ForumCatalogueCandidate("a", "Chapter A", "start-a", "directory", 0)
        f.pages[1] = f.pages.getValue(1).copy(candidates = listOf(one), candidatesComplete = true)
        f.build()
        val accepted = requireNotNull(f.controller.state.acceptedCatalogue)
        assertEquals(listOf("a"), accepted.entries.map { it.candidate.entryId })
        assertNull(accepted.entries.single().candidate.nextStartPid)
        runImmediate { f.controller.selectOwner("a") }
        assertEquals(listOf("start-a", "middle-a", "start-b", "reply-a", "reply-middle"), f.controller.state.document!!.blocks.pids())
    }

    @Test fun metadataAdmissionDoesNotResolveTargetsAndSelectedStartChecksSubstantiveBody() {
        val f = Fixture()
        f.source.boundary = null
        val emptyStart = f.pages.getValue(3)
        val post = (emptyStart.document.blocks.first() as ReaderBlock.Post).copy(authorId = "reply-author", blocks = listOf(ReaderBlock.Divider("empty-divider")))
        f.pages[3] = emptyStart.copy(document = emptyStart.document.copy(blocks = listOf(post)))
        f.build()
        val accepted = requireNotNull(f.controller.state.acceptedCatalogue)
        assertEquals(listOf(ForumPageTarget.PhysicalPage(1)), f.source.requests)
        assertEquals(0, f.source.boundaryRequests)
        assertTrue(f.source.resolvedPids.isEmpty())
        assertTrue(accepted.entries.all { it.physicalPage == null && it.contentId == null && it.postIndex == null })
        assertEquals(listOf(1), accepted.dependencies.map { it.physicalPage })
        f.source.boundary = ForumStoryBoundary(f.lease, "start-b", 3, ForumStoryBoundaryKind.LAST_OWNER)
        runImmediate { f.controller.selectOwner("b") }
        assertEquals(ForumFailureKind.STRUCTURAL, f.controller.state.failure!!.kind)
        assertEquals(accepted, f.controller.state.acceptedCatalogue)
        assertTrue(f.store.spans.isEmpty())
        f.pages[3] = emptyStart.copy(document = emptyStart.document.copy(blocks = listOf(post.copy(
            blocks = listOf(ReaderBlock.Image("b-image", ReaderResourceRef.RemoteHttps("https://forum.example/b.png")))))))
        runImmediate { f.controller.selectOwner("b", refresh = true) }
        assertNull(f.controller.state.failure)
        assertEquals(listOf("start-b"), f.controller.state.document!!.blocks.pids())
    }

    @Test fun candidateProvenanceMustBeAnAdmittedFirstOrSecondOwnerPost() {
        val f = Fixture()
        val first = f.pages.getValue(1)
        f.pages[1] = first.copy(candidates = first.candidates.map { it.copy(provenancePostId = "reply-a") })
        f.open(); f.build()
        assertEquals(ForumFailureKind.STRUCTURAL, f.controller.state.failure!!.kind)
        assertTrue(f.store.catalogues.isEmpty())
    }

    @Test fun admittedRawCatalogueSourcesBuildAndReenterOutsideNormalizedFirstTwoOrWithoutSourceBody() {
        val sources = listOf(
            ForumCatalogueSource(ForumCatalogueSourceKind.FIRST, "directory", "owner", 0, null),
            ForumCatalogueSource(ForumCatalogueSourceKind.LISTED_SECOND, "directory", "owner", 1, 3),
            ForumCatalogueSource(ForumCatalogueSourceKind.DECLARED_FLOOR_TWO, "directory", "owner", 17, 2),
        )
        for (source in sources) for (retainSource in listOf(false, true)) {
            val f = Fixture()
            val first = f.pages.getValue(1)
            val normalized = first.document.blocks.drop(1) + if (retainSource) first.document.blocks.take(1) else emptyList()
            f.pages[1] = first.copy(document = first.document.copy(blocks = normalized), catalogueSource = source)
            f.open(); f.build()
            val accepted = requireNotNull(f.controller.state.acceptedCatalogue) { f.controller.state.failure.toString() }
            assertEquals(listOf("start-b", "start-a"), accepted.entries.map { it.candidate.startPid })
            // Catalogue verification caches starts, not an offline-readable owner span.
            runImmediate { f.controller.cacheOwnerChapter("b") }
            assertNull(f.controller.state.failure)
            assertTrue("b" in f.controller.state.cachedOwnerEntries)
            val requests = f.source.requests.size
            val reentry = f.newController()
            runImmediate { reentry.restoreCatalogue() }
            assertNull(reentry.state.failure)
            assertEquals(accepted, reentry.state.acceptedCatalogue)
            runImmediate { reentry.selectOwner("b", offlineOnly = true) }
            assertNull(reentry.state.failure)
            assertEquals(listOf("start-b"), reentry.state.document!!.blocks.pids())
            assertEquals(requests, f.source.requests.size)
        }
    }

    @Test fun legacyNullProvenanceStillRejectsOwnerDirectoryOutsideNormalizedFirstTwo() {
        val f = Fixture()
        val first = f.pages.getValue(1)
        f.pages[1] = first.copy(document = first.document.copy(blocks = first.document.blocks.drop(1) + first.document.blocks.take(1)))
        f.open(); f.build()
        assertEquals(ForumFailureKind.STRUCTURAL, f.controller.state.failure!!.kind)
        assertNull(f.controller.state.acceptedCatalogue)
        assertTrue(f.store.catalogues.isEmpty())
    }

    @Test fun selectedProofChangeInvalidatesOfflineDependencyAndRebuiltCatalogueWithoutBodyChange() {
        val f = Fixture()
        val first = f.pages.getValue(1)
        val proof = ForumCatalogueSource(ForumCatalogueSourceKind.LISTED_SECOND, "directory", "owner", 1, null)
        f.pages[1] = first.copy(catalogueSource = proof)
        f.open(); f.build()
        val original = requireNotNull(f.controller.state.acceptedCatalogue)
        val changed = f.pages.getValue(1).copy(catalogueSource = proof.copy(floor = 3))
        f.store.pages[f.lease to 1] = changed
        val reentry = f.newController()
        val requests = f.source.requests.size
        runImmediate { reentry.restoreCatalogue() }
        assertEquals(ForumFailureKind.STALE, reentry.state.failure!!.kind)
        assertNull(reentry.state.acceptedCatalogue)
        assertEquals(requests, f.source.requests.size)
        f.pages[1] = changed
        f.build()
        val rebuilt = requireNotNull(f.controller.state.acceptedCatalogue)
        assertEquals(original.entries, rebuilt.entries)
        assertNotEquals(original.dependencies.single { it.physicalPage == 1 }, rebuilt.dependencies.single { it.physicalPage == 1 })
        assertNotEquals(original.fingerprint, rebuilt.fingerprint)
    }

    @Test fun unchangedLegacyNullProofRestoresButCannotCrossCredentialScope() {
        val f = Fixture(); f.open(); f.build()
        val accepted = requireNotNull(f.controller.state.acceptedCatalogue)
        val requests = f.source.requests.size
        val restored = f.newController()
        runImmediate { restored.restoreCatalogue() }
        assertEquals(accepted, restored.state.acceptedCatalogue)
        assertNull(restored.state.failure)
        val foreign = ForumReaderController(f.lease.copy(credentialRevision = "different-account"), f.source, f.store, {})
        runImmediate { foreign.restoreCatalogue() }
        assertNull(foreign.state.acceptedCatalogue)
        assertEquals(ForumFailureKind.STALE, foreign.state.failure!!.kind)
        assertEquals(requests, f.source.requests.size)
    }

    @Test fun transientRebuildAndDisableEnablePreservePriorFingerprintWithoutFreshCacheWrite() {
        val f = Fixture()
        f.open(); f.build()
        val accepted = f.controller.state.acceptedCatalogue!!
        val writes = f.store.catalogueWrites
        f.source.failure = ForumEvidenceException(ForumEvidenceFailureKind.TRANSIENT)
        f.build()
        assertEquals(accepted, f.controller.state.acceptedCatalogue)
        assertEquals(accepted, (f.controller.state.catalogue as ForumCatalogueState.Failed).retained)
        assertEquals(writes, f.store.catalogueWrites)
        runImmediate { f.controller.setCatalogueEnabled(false) }
        assertEquals(ForumCatalogueState.Disabled, f.controller.state.catalogue)
        runImmediate { f.controller.setCatalogueEnabled(true) }
        assertEquals(accepted.fingerprint, f.controller.state.acceptedCatalogue!!.fingerprint)
    }

    @Test fun unknownNextMissingEndRepeatedPinnedAndCapsNeverWriteAShortenedChapter() {
        val f = Fixture()
        f.open(); f.build()
        val origin = f.controller.state.document
        val page2 = f.pages.getValue(2)
        val pinned = f.pages.getValue(1).document.blocks[1]
        f.pages[2] = page2.copy(document = page2.document.copy(blocks = listOf(pinned) + page2.document.blocks))
        runImmediate { f.controller.selectOwner("a") }
        assertEquals(ForumFailureKind.STALE, f.controller.state.failure!!.kind)
        assertEquals(origin, f.controller.state.document)
        assertTrue(f.store.spans.isEmpty())
        f.pages[2] = page2.copy(pageComplete = false, nextPhysicalPage = null)
        runImmediate { f.controller.selectOwner("a", refresh = true) }
        assertEquals(ForumFailureKind.INCOMPLETE, f.controller.state.failure!!.kind)
        assertTrue(f.store.spans.isEmpty())
        val capped = Fixture(limits = ForumReaderLimits(spanPages = 1))
        capped.open(); capped.build()
        runImmediate { capped.controller.selectOwner("a") }
        assertEquals(ForumFailureKind.CAPPED, capped.controller.state.failure!!.kind)
        assertTrue(capped.store.spans.isEmpty())
    }

    @Test fun normalizedBytesAndDeadlineAreWholeOperationBoundsNotPerRequestBounds() {
        val f = Fixture(limits = ForumReaderLimits(normalizedBytes = 1500))
        f.open(); f.build()
        assertTrue(f.controller.state.catalogue is ForumCatalogueState.Complete)
        runImmediate { f.controller.selectOwner("a") }
        assertEquals(ForumFailureKind.CAPPED, f.controller.state.failure!!.kind)
        assertTrue(f.store.spans.isEmpty())
        var time = 0L
        val deadline = Fixture(nanoTime = { time })
        deadline.source.beforeReturn = { time = 120_000_000_000L }
        deadline.build()
        assertEquals(ForumFailureKind.CAPPED, deadline.controller.state.failure!!.kind)
        assertTrue(deadline.store.catalogues.isEmpty())
    }

    @Test fun offlineSpanRequiresAllDependencyPagesAndRestoresSemanticPidOffsetWithoutNetwork() {
        val f = Fixture()
        f.open(); f.build()
        runImmediate { f.controller.cacheOwnerChapter("a") }
        val generated = f.store.spans.values.single()
        // Persisted before helper extraction: SHA-256 of the original framed bytes [0x31, 0x00, 0x61].
        // Do not derive this expected identity using the current helper under test.
        val historicalContentId = "forum-owner:03a95b5f06d98dcab602707b0911bb8c8340ee27cd8cc89fb4e11187d35d58ca"
        val span = generated.copy(document = generated.document.copy(identity =
            generated.document.identity.copy(contentId = historicalContentId)))
        f.store.spans[f.store.spans.keys.single()] = span
        val locator = ReaderDocumentSession(span.document, null, ReaderPresentation.SCROLL).navigateToBlock(1, 3).locator
        val fresh = f.newController()
        val requests = f.source.requests.size
        runImmediate { fresh.restoreCatalogue(); fresh.resume(locator, offlineOnly = true) }
        assertNull(fresh.state.failure)
        assertTrue(fresh.state.unit is ForumReadingUnit.OwnerChapter)
        assertEquals(historicalContentId, fresh.state.document?.identity?.contentId)
        assertEquals(span, (fresh.state.unit as ForumReadingUnit.OwnerChapter).span)
        assertEquals(listOf("start-a", "middle-a", "reply-a", "reply-middle"), fresh.state.document!!.blocks.pids())
        assertEquals(locator.blockId, fresh.state.locator?.blockId)
        assertEquals(locator.characterOffset, fresh.state.locator?.characterOffset)
        assertEquals(locator.textAnchorDigest, fresh.state.locator?.textAnchorDigest)
        assertEquals(locator.capturedAt, fresh.state.locator?.capturedAt)
        assertEquals(LocatorPrecision.EXACT, ReaderDocumentSession(fresh.state.document!!, fresh.state.locator, ReaderPresentation.PAGED).position.precision)
        assertEquals(requests, f.source.requests.size)
        f.store.pages.remove(f.lease to 2)
        val incomplete = f.newController()
        runImmediate { incomplete.restoreCatalogue(); incomplete.selectOwner("a", offlineOnly = true) }
        assertEquals(ForumFailureKind.OFFLINE_MISSING, incomplete.state.failure!!.kind)
        assertNull(incomplete.state.document)
        assertEquals(requests, f.source.requests.size)
    }

    @Test fun credentialChangesRetireLiveEvidenceButUnrelatedTargetChangesDoNotInvalidateDiscovery() {
        val f = Fixture()
        f.open(); f.build()
        val catalogue = requireNotNull(f.controller.state.acceptedCatalogue)
        runImmediate { f.controller.cacheOwnerChapter("b") }
        val otherLease = f.lease.copy(credentialRevision = "credentials-2")
        val other = ForumReaderController(otherLease, f.source, f.store, {})
        runImmediate { other.restoreCatalogue() }
        assertEquals(ForumFailureKind.STALE, other.state.failure!!.kind)
        assertNull(other.state.acceptedCatalogue)
        val page = f.store.pages.getValue(f.lease to 3)
        f.store.pages[f.lease to 3] = page.copy(document = page.document.copy(title = "changed"))
        val changed = f.newController()
        runImmediate { changed.restoreCatalogue() }
        assertEquals(catalogue, changed.state.acceptedCatalogue)
        assertNull(changed.state.failure)
        runImmediate { changed.selectOwner("b", offlineOnly = true) }
        assertEquals(ForumFailureKind.STALE, changed.state.failure!!.kind)
        assertEquals(catalogue, changed.state.acceptedCatalogue)
        assertNull(changed.state.document)
    }

    @Test fun changedTargetBodyIsObservedBySelectedReadWithoutRepinningCatalogue() {
        val f = Fixture()
        f.open(); f.build()
        val originalCatalogue = requireNotNull(f.controller.state.acceptedCatalogue)
        val original = f.pages.getValue(3)
        val post = original.document.blocks.first() as ReaderBlock.Post
        val edited = post.copy(blocks = listOf(ReaderBlock.Paragraph("start-b-body", "Edited final chapter body")))
        f.pages[3] = original.copy(document = original.document.copy(
            identity = original.document.identity.copy(revision = "revision-3-edited"),
            blocks = listOf(edited) + original.document.blocks.drop(1),
        ))
        f.build()
        assertEquals(originalCatalogue.fingerprint, f.controller.state.acceptedCatalogue!!.fingerprint)
        runImmediate { f.controller.selectOwner("b") }
        assertNull(f.controller.state.failure)
        assertEquals(listOf("Edited final chapter body"), f.controller.state.document!!.blocks
            .filterIsInstance<ReaderBlock.Post>().flatMap { it.blocks }.filterIsInstance<ReaderBlock.Paragraph>().map { it.text })
    }


    @Test fun adoptionUsesActuallyDisplayedExactPositionAndConfirmIsGenerationFenced() {
        val f = Fixture()
        f.open(); f.build()
        val document = f.controller.state.document!!
        val session = ReaderDocumentSession(document, null, ReaderPresentation.SCROLL)
        val locator = session.navigateToBlock(1, 2).locator
        runImmediate { f.controller.offerAdoption() }
        assertNull(f.controller.state.adoptionOffer) // A saved/guessed locator is not a displayed observation.
        f.controller.observeDisplayed(document, locator, LocatorPrecision.EXACT)
        runImmediate { f.controller.offerAdoption() }
        val first = f.controller.state.adoptionOffer!!
        assertEquals("a", first.entryId)
        assertEquals(document, f.controller.state.document)
        assertEquals(locator, f.controller.state.locator)
        f.controller.observeDisplayed(document, session.navigateToBlock(1, 3).locator, LocatorPrecision.EXACT)
        assertFalse(f.controller.confirmAdoption(first))
        assertEquals(document, f.controller.state.document)
        runImmediate { f.controller.offerAdoption() }
        val second = f.controller.state.adoptionOffer!!
        assertTrue(f.controller.confirmAdoption(second))
        assertTrue(f.controller.state.unit is ForumReadingUnit.OwnerChapter)
        assertEquals("start-a", f.controller.state.locator!!.blockId)
        assertEquals(3, f.controller.state.locator!!.characterOffset)
        assertFalse(f.controller.confirmAdoption(second))
    }

    @Test fun degradedImageMappingDismissAndLeaseRetirementPreservePhysicalOrigin() {
        val f = Fixture()
        f.open(); f.build()
        val document = f.controller.state.document!!
        val locator = ReaderDocumentSession(document, null, ReaderPresentation.SCROLL).navigateToBlock(1, 1).locator
        f.controller.observeDisplayed(document, locator, LocatorPrecision.DEGRADED)
        runImmediate { f.controller.offerAdoption() }
        assertNull(f.controller.state.adoptionOffer)
        f.controller.observeDisplayed(document, locator, LocatorPrecision.EXACT)
        runImmediate { f.controller.offerAdoption() }
        val dismissed = f.controller.state.adoptionOffer!!
        f.controller.dismissAdoption()
        assertFalse(f.controller.confirmAdoption(dismissed))
        assertEquals(document, f.controller.state.document)
        runImmediate { f.controller.offerAdoption() }
        val stale = f.controller.state.adoptionOffer!!
        f.source.current = false
        assertFalse(f.controller.confirmAdoption(stale))
        assertEquals(document, f.controller.state.document)
        assertEquals(locator, f.controller.state.locator)
    }

    @Test fun cancelledOrRetiredReadCannotMountOrWriteLatePhysicalEvidence() {
        val f = Fixture()
        f.open()
        val origin = f.controller.state.document
        f.source.pauseNext = true
        val completion = start { f.controller.loadPhysical(physicalPage = 2) }
        assertFalse(completion.finished)
        f.controller.cancel()
        f.source.pending!!.resume(f.pages.getValue(2))
        assertTrue(completion.finished)
        assertEquals(origin, f.controller.state.document)
        assertFalse(f.store.pages.containsKey(f.lease to 2))
        f.source.pauseNext = true
        val retired = start { f.controller.loadPhysical(physicalPage = 3) }
        f.source.current = false
        f.source.pending!!.resume(f.pages.getValue(3))
        assertTrue(retired.finished)
        assertEquals(origin, f.controller.state.document)
        assertFalse(f.store.pages.containsKey(f.lease to 3))
    }

    @Test fun cancelledCatalogueAtomicCommitFenceRejectsLateCacheSuccess() {
        val f = Fixture()
        f.open()
        f.store.pauseCatalogueWrite = true
        val completion = start { f.controller.buildCatalogue() }
        assertFalse(completion.finished)
        f.controller.cancel()
        f.store.pendingCatalogueCommit!!.resume(Unit)
        assertTrue(completion.finished)
        assertTrue(f.store.catalogues.isEmpty())
        assertNull(f.controller.state.acceptedCatalogue)
    }

    @Test fun sourceOptionAbaBetweenCataloguePagesCannotRenewTheLogicalRead() {
        val f = Fixture()
        f.open()
        val original = f.controller.state.document
        val before = f.source.requests.size
        f.store.pausePageWrite = true
        val pending = start { f.controller.buildCatalogue() }
        assertFalse(pending.finished)
        f.source.setEnabled(false); f.source.setEnabled(true)
        f.store.pendingPageCommit!!.resume(Unit)
        assertTrue(pending.finished)
        assertEquals("Retired build must not start its next source page", before + 1, f.source.requests.size)
        assertTrue(f.store.catalogues.isEmpty())
        assertNull(f.controller.state.acceptedCatalogue)
        assertEquals(original, f.controller.state.document)
        f.build()
        assertTrue(f.controller.state.catalogue is ForumCatalogueState.Complete)
    }

    @Test fun sourceOptionAbaWhileCatalogueCommitSuspendsCannotPublishOrCacheOldBuild() {
        val f = Fixture()
        f.open()
        f.store.pauseCatalogueWrite = true
        val pending = start { f.controller.buildCatalogue() }
        assertFalse(pending.finished)
        f.source.setEnabled(false); f.source.setEnabled(true)
        f.store.pendingCatalogueCommit!!.resume(Unit)
        assertTrue(pending.finished)
        assertTrue(f.store.catalogues.isEmpty())
        assertEquals(0, f.store.catalogueWrites)
        assertNull(f.controller.state.acceptedCatalogue)
        f.build()
        assertEquals(1, f.store.catalogueWrites)
        assertTrue(f.controller.state.catalogue is ForumCatalogueState.Complete)
    }

    @Test fun disabledSourceRetainsOfflinePhysicalAndCatalogueRestoration() {
        val f = Fixture()
        f.open(); f.build()
        val retained = f.controller.state.acceptedCatalogue
        val requests = f.source.requests.toList()
        f.source.setEnabled(false)
        val restored = f.newController()
        runImmediate { restored.loadPhysical(offlineOnly = true); restored.restoreCatalogue() }
        assertNull(restored.state.failure)
        assertEquals(retained, restored.state.acceptedCatalogue)
        assertEquals(f.lease.book, restored.state.document?.identity?.book)
        assertEquals(requests, f.source.requests)
    }

    @Test fun bodyDecorationAndCoverEvidenceShareResourceIdentityBudgetAndGrantChecks() {
        val f = Fixture()
        val first = f.pages.getValue(1)
        f.pages[1] = first.copy(postPresentation = listOf(ForumPostPresentation("start-a", null,
            listOf(ReaderBlock.Paragraph("a-text", "signature must not collide with body")))))
        f.open()
        assertEquals(ForumFailureKind.STRUCTURAL, f.controller.state.failure!!.kind)
        assertNull(f.controller.state.document)
        f.pages[1] = first.copy(coverEvidence = ForumCoverEvidence.Present("https://forum.example/not-body.png", "start-a"))
        f.open()
        assertEquals(ForumFailureKind.STRUCTURAL, f.controller.state.failure!!.kind)
        f.pages[1] = first.copy(coverEvidence = ForumCoverEvidence.Present("https://forum.example/a.png", "start-a"))
        f.open()
        assertEquals(f.pages.getValue(1).coverEvidence, f.controller.state.cover)
    }

    @Test fun modeAndCatalogueControlsRequireCapturedSignedCapabilitiesBeforeAnyGet() {
        val f = Fixture()
        val source = MemorySource(f.lease, f.pages, ForumReaderLimits()).also {
            it.capabilities = ForumReaderCapabilities(ownerMode = true, repliesMode = false, ownerCatalogue = false)
        }
        val controller = ForumReaderController(f.lease, source, f.store, {})
        runImmediate { controller.loadInitial(f.pages.getValue(1), source.captureOperation()); controller.setRepliesEnabled(true) }
        assertEquals(ForumFailureKind.STRUCTURAL, controller.state.failure!!.kind)
        assertFalse(controller.state.repliesEnabled)
        assertTrue(source.requests.isEmpty())
        runImmediate { controller.buildCatalogue() }
        assertEquals(ForumFailureKind.STRUCTURAL, controller.state.failure!!.kind)
        assertTrue(source.requests.isEmpty())
        assertNull(controller.state.acceptedCatalogue)
        try {
            ForumReaderController(f.lease, f.source, f.store, {}, ForumReaderLimits())
            // A normal equal budget is allowed; the narrower signed-budget case must reject widening.
            val narrow = MemorySource(f.lease, f.pages, ForumReaderLimits(posts = 3))
            ForumReaderController(f.lease, narrow, f.store, {}, ForumReaderLimits(posts = 4))
            fail("Host must not widen authenticated operation limits")
        } catch (_: IllegalArgumentException) { }
    }

    @Test fun semanticHistoryResolvesExactPidAcrossPagesWithoutGuessingPageOne() {
        val f = Fixture()
        f.open()
        val locator = ReaderDocumentSession(f.pages.getValue(2).document, null, ReaderPresentation.PAGED).navigateToBlock(0, 5).locator
        runImmediate { f.controller.resume(locator) }
        assertEquals(ForumReadingUnit.Physical(2, "page-2"), f.controller.state.unit)
        assertEquals(ForumPageTarget.PhysicalPage(2), f.source.requests.last())
        assertEquals("middle-a", f.controller.state.locator!!.blockId)
        assertEquals(5, f.controller.state.locator!!.characterOffset)
        assertEquals(LocatorPrecision.EXACT, ReaderDocumentSession(f.controller.state.document!!, f.controller.state.locator, ReaderPresentation.SCROLL).position.precision)
        val origin = f.controller.state.document
        val requests = f.source.requests.size
        val missing = locator.copy(document = DocumentIdentity(f.book, "unknown-span", "old"), blockId = "uncached-pid")
        runImmediate { f.controller.resume(missing, offlineOnly = true) }
        assertEquals(ForumFailureKind.OFFLINE_MISSING, f.controller.state.failure!!.kind)
        assertEquals(origin, f.controller.state.document)
        assertEquals(requests, f.source.requests.size)
    }

    @Test fun disablingOwnerCatalogueReturnsToExactPhysicalPidWithoutLosingRetainedEvidence() {
        val f = Fixture()
        f.open(); f.build()
        runImmediate { f.controller.selectOwner("a") }
        val catalogue = f.controller.state.acceptedCatalogue!!
        val span = f.controller.state.document!!
        val locator = ReaderDocumentSession(span, null, ReaderPresentation.PAGED).navigateToBlock(1, 3).locator
        f.controller.observeDisplayed(span, locator, LocatorPrecision.EXACT)
        val requests = f.source.requests.size
        runImmediate { f.controller.setCatalogueEnabled(false, offlineOnly = true) }
        assertEquals(ForumCatalogueState.Disabled, f.controller.state.catalogue)
        assertEquals(ForumReadingUnit.Physical(2, "page-2"), f.controller.state.unit)
        assertEquals("middle-a", f.controller.state.locator!!.blockId)
        assertEquals(3, f.controller.state.locator!!.characterOffset)
        assertEquals(catalogue.fingerprint, f.controller.state.acceptedCatalogue!!.fingerprint)
        assertEquals(requests, f.source.requests.size)
    }

    @Test fun actualDirectoryPostOutsideAcceptedIntervalsNeverOffersAdoption() {
        val f = Fixture()
        f.open(); f.build()
        val document = f.controller.state.document!!
        val locator = ReaderDocumentSession(document, null, ReaderPresentation.PAGED).navigateToBlock(0, 1).locator
        f.controller.observeDisplayed(document, locator, LocatorPrecision.EXACT)
        assertFalse(f.controller.state.adoptionAvailable)
        runImmediate { f.controller.offerAdoption() }
        assertNull(f.controller.state.adoptionOffer)
        assertEquals(document, f.controller.state.document)
    }

    @Test fun selectedSpanChargesEverySequentialPhysicalPageToOnePostBudget() {
        val f = Fixture(limits = ForumReaderLimits(posts = 6))
        f.open(); f.build()
        assertTrue(f.controller.state.catalogue is ForumCatalogueState.Complete)
        runImmediate { f.controller.selectOwner("a") }
        assertEquals(ForumFailureKind.CAPPED, f.controller.state.failure!!.kind)
        assertTrue(f.store.spans.isEmpty())
    }

    @Test fun adapterReceivesDecreasingRemainingDeadlineAcrossSelectedSpan() {
        var time = 0L
        val f = Fixture(nanoTime = { time })
        f.source.beforeReturn = { time += 10_000_000_000L }
        f.build()
        assertEquals(listOf(120_000L), f.source.remainingBudgets)
        runImmediate { f.controller.selectOwner("a") }
        assertNull(f.controller.state.failure)
        assertEquals(listOf(120_000L, 120_000L, 110_000L), f.source.remainingBudgets)
    }

    @Test fun deadlineCancellationIsCappedWithoutReplacingMountedPhysicalContent() {
        var time = 0L
        val f = Fixture(nanoTime = { time })
        f.open()
        val origin = f.controller.state.document
        f.source.beforeReturn = {
            time = 120_000_000_000L
            throw java.util.concurrent.CancellationException("sdk deadline")
        }
        f.build()
        assertEquals(ForumFailureKind.CAPPED, f.controller.state.failure!!.kind)
        assertEquals(origin, f.controller.state.document)
        assertTrue(f.store.catalogues.isEmpty())
        assertFalse(f.controller.state.loading)
    }

    @Test fun userCancellationBeforeDeadlineRemainsCancellationAndKeepsPhysicalContent() {
        val f = Fixture()
        f.open()
        val origin = f.controller.state.document
        f.source.beforeReturn = { throw java.util.concurrent.CancellationException("user cancellation") }
        try {
            f.build()
            fail("Cancellation must reach the foreground operation owner")
        } catch (_: java.util.concurrent.CancellationException) {
            assertEquals(origin, f.controller.state.document)
            assertNull(f.controller.state.failure)
            assertFalse(f.controller.state.loading)
            assertTrue(f.store.catalogues.isEmpty())
        }
    }

    @Test fun failedLateReadUnderRetiredLeaseInvalidatesAcceptedCatalogueRatherThanRetainingTransient() {
        val f = Fixture()
        f.open(); f.build()
        val origin = f.controller.state.document
        f.source.beforeReturn = {
            f.source.current = false
            throw ForumEvidenceException(ForumEvidenceFailureKind.TRANSIENT)
        }
        f.build()
        assertEquals(ForumFailureKind.STALE, f.controller.state.failure!!.kind)
        assertNull(f.controller.state.acceptedCatalogue)
        assertEquals(origin, f.controller.state.document)
    }

    @Test fun offlineReplySwitchRetainsChapterEvenAfterOtherDownloadsEvictItsPhysicalPage() {
        val f = Fixture(limits = ForumReaderLimits(cataloguePages = 2, normalizedBytes = 3000))
        f.open(); f.build()
        runImmediate { f.controller.selectOwner("a") }
        runImmediate { f.controller.setRepliesEnabled(false) }
        val spanDocument = f.controller.state.document!!
        val locator = ReaderDocumentSession(spanDocument, null, ReaderPresentation.SCROLL).navigateToBlock(1, 2).locator
        f.controller.observeDisplayed(spanDocument, locator, LocatorPrecision.EXACT)
        // Refresh discovery to evict the old terminal page from bounded memory, not from disk.
        f.build()
        f.pages[3] = f.pages.getValue(3).copy(normalizedBytes = 2500)
        runImmediate { f.controller.cacheOwnerChapter("b") }
        val requests = f.source.requests.size
        runImmediate { f.controller.setRepliesEnabled(true, offlineOnly = true) }
        assertNull(f.controller.state.failure)
        assertEquals(requests, f.source.requests.size)
        assertTrue(f.controller.state.showReplies)
        assertEquals("a", (f.controller.state.unit as ForumReadingUnit.OwnerChapter).entryId)
        assertEquals(locator.blockId, f.controller.state.locator!!.blockId)
        assertEquals(locator.characterOffset, f.controller.state.locator!!.characterOffset)
        assertEquals(listOf("start-a", "middle-a", "reply-a", "reply-middle"), f.controller.state.document!!.blocks.pids())
    }

    @Test fun internalLinksResolveActualFetchedAnchorsAndPreserveDirectPidAliases() {
        val f = Fixture()
        val second = f.pages.getValue(2)
        f.pages[2] = second.copy(document = second.document.copy(anchors = mapOf("authored-anchor" to ReaderAnchorTarget("middle-a-body", 2))))
        f.open()
        runImmediate { f.controller.navigateInternal("physical-2", "authored-anchor") }
        assertEquals(ForumReadingUnit.Physical(2, "page-2"), f.controller.state.unit)
        assertEquals("middle-a", f.controller.state.locator!!.blockId)
        assertEquals(2, f.controller.state.locator!!.characterOffset)
        runImmediate { f.controller.navigateInternal("alias-a", null) }
        assertEquals(ForumReadingUnit.Physical(1, "alias-a"), f.controller.state.unit)
        assertEquals("start-a", f.controller.state.locator!!.blockId)
        assertEquals(listOf(ForumPageTarget.PhysicalPage(2)), f.source.requests)
    }

    @Test fun missingInternalRouteOrOpaqueAnchorNeverGuessesPidPageOrChangesMountedContent() {
        val f = Fixture()
        f.open()
        val origin = f.controller.state.document
        runImmediate { f.controller.navigateInternal("opaque-post-target", "start-b") }
        assertEquals(ForumFailureKind.INCOMPLETE, f.controller.state.failure!!.kind)
        assertTrue(f.source.requests.isEmpty())
        assertEquals(origin, f.controller.state.document)
        runImmediate { f.controller.navigateInternal("physical-2", "start-b") }
        assertEquals(ForumFailureKind.INCOMPLETE, f.controller.state.failure!!.kind)
        assertEquals(ForumPageTarget.PhysicalPage(2), f.source.requests.last())
        assertEquals(origin, f.controller.state.document)
    }

    @Test fun spanDownloadCachesOnlyBodyAndDecorationImagesWithinItsVerifiedOwnerPostsWithoutProgressWrites() {
        val f = Fixture()
        f.pages[1] = f.pages.getValue(1).copy(postPresentation = listOf(
            ForumPostPresentation("directory", "https://forum.example/directory-avatar.png", null),
            ForumPostPresentation("start-a", "https://forum.example/avatar-a.png", listOf(
                ReaderBlock.Paragraph("signature-text", "Actual owner signature"),
                ReaderBlock.Image("signature-image", ReaderResourceRef.RemoteHttps("https://forum.example/signature-a.png")))),
            ForumPostPresentation("reply-a", "https://forum.example/reply-avatar.png", null)))
        f.pages[2] = f.pages.getValue(2).copy(postPresentation = listOf(ForumPostPresentation("middle-a", "https://forum.example/avatar-middle.png", null)))
        f.pages[3] = f.pages.getValue(3).copy(postPresentation = listOf(ForumPostPresentation("start-b", "https://forum.example/next-chapter-avatar.png", null)))
        f.open(); f.build()
        runImmediate { f.controller.selectOwner("a") }
        val document = f.controller.state.document!!
        val locator = ReaderDocumentSession(document, null, ReaderPresentation.SCROLL).navigateToBlock(1, 2).locator
        f.controller.observeDisplayed(document, locator, LocatorPrecision.EXACT)
        val mountedGeneration = f.controller.state.documentGeneration
        runImmediate { f.controller.cacheOwnerChapter("a") }
        assertEquals(listOf("https://forum.example/a.png", "https://forum.example/avatar-a.png",
            "https://forum.example/signature-a.png", "https://forum.example/avatar-middle.png", "https://forum.example/reply-avatar.png"),
            f.store.resources.map { (it.resource as ReaderResourceRef.RemoteHttps).url })
        assertEquals(forumDecorationImageId("start-a"), f.store.resources[1].blockId)
        assertEquals(forumDecorationImageId("start-a", "signature-image"), f.store.resources[2].blockId)
        assertEquals(listOf("start-a", "middle-a", "reply-a"), f.controller.state.postPresentation.map { it.postId })
        assertEquals(listOf("start-a", "middle-a"), (f.controller.state.unit as ForumReadingUnit.OwnerChapter).span.postPresentation.map { it.postId })
        assertEquals(setOf("a"), f.controller.state.cachedOwnerEntries)
        assertEquals(document, f.controller.state.document)
        assertEquals(locator, f.controller.state.locator)
        assertEquals(mountedGeneration, f.controller.state.documentGeneration)
    }

    @Test fun failedResourceDownloadCannotPublishOfflineCompletionOrReplaceReader() {
        val f = Fixture()
        f.open(); f.build()
        val origin = f.controller.state.document
        f.store.resourceFailure = java.io.IOException("durable quota commit failed")
        runImmediate { f.controller.cacheOwnerChapter("a") }
        assertEquals(ForumFailureKind.TRANSIENT, f.controller.state.failure!!.kind)
        assertTrue(f.controller.state.cachedOwnerEntries.isEmpty())
        assertTrue(f.store.resources.isEmpty())
        assertEquals(origin, f.controller.state.document)
    }

    @Test fun lateResourceCommitIsRejectedWhenMountedDocumentChanges() {
        val f = Fixture()
        f.open(); f.build()
        val mountedGeneration = f.controller.state.documentGeneration
        f.store.beforeResourceCommit = { runImmediate { f.controller.loadPhysical(physicalPage = 2) } }
        try {
            runImmediate { f.controller.cacheOwnerChapter("a") }
            fail("Retired resource commit must cancel")
        } catch (_: java.util.concurrent.CancellationException) {
            assertTrue(f.store.resources.isEmpty())
            assertTrue(f.controller.state.cachedOwnerEntries.isEmpty())
            assertEquals(mountedGeneration, f.store.lastResourceFence!!.documentGeneration)
            assertTrue(f.controller.state.documentGeneration > mountedGeneration)
            assertEquals(ForumReadingUnit.Physical(2, "page-2"), f.controller.state.unit)
        }
    }

    @Test fun pageOneReplacementStillOwnsInitialNetworkRevisionAtFinalMove() {
        val f = Fixture(verifierVersion = 3)
        var attempted = false
        var published = false
        val store = object : ForumPhysicalReplacement, ForumReaderStore by f.store {
            override suspend fun publishPhysicalReplacement(lease: ForumSourceLease, route: ForumNavigationEntry,
                fence: ForumCacheWriteFence, verifyMedia: suspend () -> Unit) {
                verifyMedia()
                attempted = true
                f.source.setEnabled(false)
                f.source.setEnabled(true)
                fence.commit { published = true }
            }
        }
        val engine = ForumReaderController(f.lease, f.source, store, {})
        runImmediate {
            val operation = f.source.captureOperation()
            operation.admitNetwork()
            engine.loadInitial(f.pages.getValue(1), operation, refresh = true)
        }
        val result = start { engine.cachePhysical("page-1") }
        assertTrue(attempted)
        assertTrue(result.failure is CancellationException)
        assertFalse(published)
    }

    @Test fun physicalReplacementRequiresExactAliasAndReadsBackHiddenReplyMediaBeforeSuccess() {
        val f = Fixture(verifierVersion = 3)
        val alias = ForumNavigationEntry("alias-2", "Direct continuation", "physical-2", 2, 4,
            ForumSelectionRole.ALIAS, "middle-a")
        val navigation = f.navigation.copy(catalogueEntries = f.navigation.catalogueEntries + alias)
        val first = f.pages.getValue(1).copy(navigation = navigation)
        val old = f.pages.getValue(2).copy(navigation = navigation)
        val image = ReaderBlock.Image("reply-image", ReaderResourceRef.RemoteHttps("https://forum.example/reply.png"))
        val reply = old.document.blocks.last() as ReaderBlock.Post
        val updated = old.copy(document = old.document.copy(blocks = listOf(old.document.blocks.first(),
            reply.copy(blocks = reply.blocks + image))), postPresentation = listOf(
            ForumPostPresentation(reply.postId, "https://forum.example/avatar.png", listOf(
                ReaderBlock.Image("signature", ReaderResourceRef.RemoteHttps("https://forum.example/signature.png"))))))
        f.store.pages[f.lease to 2] = old
        f.store.boundaries[f.lease] = requireNotNull(f.source.boundary)
        var published: ForumNavigationEntry? = null
        val store = object : ForumPhysicalReplacement, ForumReaderStore by f.store {
            override suspend fun publishPhysicalReplacement(lease: ForumSourceLease, route: ForumNavigationEntry,
                fence: ForumCacheWriteFence, verifyMedia: suspend () -> Unit) {
                verifyMedia()
                fence.commit { published = route }
            }
        }
        val engine = ForumReaderController(f.lease, f.source, store, {}, initialReplies = false)
        runImmediate { engine.loadInitial(first, f.source.captureOperation(), refresh = true) }
        val mounted = requireNotNull(engine.state.document)
        assertFalse(engine.state.repliesEnabled)
        f.pages[2] = old.copy(document = old.document.copy(blocks = listOf(reply)), postOrder = listOf(reply.postId))
        runImmediate { assertFalse(engine.cachePhysical(alias.entryId)) }
        assertNull(published)
        assertEquals("wrong-target-pid", engine.state.failure?.reason)
        f.pages[2] = updated
        runImmediate { assertTrue(engine.cachePhysical(alias.entryId)) }
        assertEquals(alias, published)
        assertEquals(1, f.source.boundaryRequests)
        assertEquals(listOf(ForumPageTarget.PhysicalPage(2), ForumPageTarget.PhysicalPage(2)), f.source.requests)
        assertEquals(updated, f.store.pages[f.lease to 2])
        assertEquals(listOf(image.blockId, forumDecorationImageId(reply.postId), forumDecorationImageId(reply.postId, "signature")),
            f.store.resources.map { it.blockId })
        assertEquals(1, f.store.verifications)
        assertEquals(mounted, engine.state.document)
        val offline = f.newController()
        runImmediate { offline.loadPhysical(physicalPage = 1, offlineOnly = true) }
        runImmediate { assertTrue(offline.isPhysicalCached(alias.entryId)) }
        f.store.resources.remove(image)
        runImmediate { assertFalse(offline.isPhysicalCached(alias.entryId)) }
        assertEquals(2, f.source.requests.size)
    }

    @Test fun physicalDownloadFeedsOfflineReaderAndExcludesUnconfirmedTailMedia() {
        val f = Fixture()
        f.source.boundary = ForumStoryBoundary(f.lease, "start-a", 1, ForumStoryBoundaryKind.EXPLICIT_END)
        val first = f.pages.getValue(1)
        val tail = first.document.blocks.last() as ReaderBlock.Post
        f.pages[1] = first.copy(document = first.document.copy(blocks = first.document.blocks.dropLast(1) +
            tail.copy(blocks = tail.blocks + ReaderBlock.Image("tail-image", ReaderResourceRef.RemoteHttps("https://forum.example/tail.png")))),
            postPresentation = listOf(ForumPostPresentation("start-a", "https://forum.example/story-avatar.png", null),
                ForumPostPresentation("reply-a", "https://forum.example/tail-avatar.png", null)))
        f.open()
        val mounted = f.controller.state.document
        var cached = false
        runImmediate { cached = f.controller.cachePhysical("page-1") }
        assertTrue(cached)
        assertEquals(listOf("https://forum.example/a.png", "https://forum.example/story-avatar.png"),
            f.store.resources.map { (it.resource as ReaderResourceRef.RemoteHttps).url })
        assertEquals(mounted, f.controller.state.document)
        val offline = f.newController()
        runImmediate { offline.loadPhysical(physicalPage = 1, offlineOnly = true) }
        runImmediate { offline.loadPhysical(entryId = "alias-a", offlineOnly = true) }
        assertNull(offline.state.failure)
        assertEquals(listOf("directory", "start-a"), offline.state.document!!.blocks.pids())
        assertEquals("start-a", offline.state.locator!!.blockId)
        assertTrue(f.source.requests.isEmpty())
    }

    @Test fun physicalDownloadRequiresStoryBoundaryAndNeverTreatsSelectionAsTailConfirmation() {
        val f = Fixture()
        f.source.boundary = ForumStoryBoundary(f.lease, "start-a", 1, ForumStoryBoundaryKind.EXPLICIT_END)
        f.open()
        var cached = true
        runImmediate { cached = f.controller.cachePhysical("page-2") }
        assertFalse(cached)
        assertEquals(ForumFailureKind.INCOMPLETE, f.controller.state.failure!!.kind)
        assertTrue(f.source.requests.isEmpty())
        assertTrue(f.store.resources.isEmpty())

        val unresolved = Fixture()
        unresolved.source.boundary = null
        unresolved.open()
        runImmediate { cached = unresolved.controller.cachePhysical("page-1") }
        assertFalse(cached)
        assertEquals(ForumFailureKind.INCOMPLETE, unresolved.controller.state.failure!!.kind)
        assertTrue(unresolved.source.requests.isEmpty())
        assertTrue(unresolved.store.resources.isEmpty())
    }

    @Test fun cachedPhysicalPageStillPinsAncillaryResourceTransportAndPublicationToOriginalEpoch() {
        val f = Fixture(); f.open()
        val before = f.source.requests.toList()
        val origin = f.controller.state.document
        f.store.beforeResourceCommit = { f.source.setEnabled(false); f.source.setEnabled(true) }
        val pending = start { f.controller.cachePhysical("page-1") }
        assertTrue(pending.finished)
        assertTrue(pending.failure is java.util.concurrent.CancellationException)
        assertTrue(f.store.resources.isEmpty())
        assertEquals(origin, f.controller.state.document)
        assertEquals("A retained page does not need another SDK page read", before, f.source.requests)
        f.store.beforeResourceCommit = null
        var complete = false
        runImmediate { complete = f.controller.cachePhysical("page-1") }
        assertTrue(complete)
    }

    @Test fun physicalCacheStatusDetectsEvictionAndDownloadRequiresOfflineStartupReadback() {
        val f = Fixture(); f.open()
        f.store.beforeResourceCommit = { f.store.pages.remove(f.lease to 1) }
        var cached = true
        runImmediate { cached = f.controller.cachePhysical("page-2") }
        assertFalse(cached)
        assertEquals(ForumFailureKind.OFFLINE_MISSING, f.controller.state.failure!!.kind)

        val evicted = Fixture(); evicted.open()
        runImmediate { cached = evicted.controller.cachePhysical("page-1") }
        assertTrue(cached)
        evicted.store.resources.clear()
        runImmediate { cached = evicted.controller.isPhysicalCached("page-1") }
        assertFalse(cached)
        assertEquals(ForumFailureKind.TRANSIENT, evicted.controller.state.failure!!.kind)
        assertTrue(evicted.source.requests.isEmpty())
    }

    @Test fun ownerDownloadCannotClaimCompleteWhenItsStoredDependencyIntervalIsEvicted() {
        val f = Fixture(); f.open(); f.build()
        runImmediate { f.controller.cacheOwnerChapter("b") }
        assertEquals(setOf("b"), f.controller.state.cachedOwnerEntries)
        f.store.beforeResourceCommit = { f.store.pages.remove(f.lease to 2) }
        runImmediate { f.controller.cacheOwnerChapter("a") }
        assertEquals(ForumFailureKind.OFFLINE_MISSING, f.controller.state.failure!!.kind)
        assertTrue(f.controller.state.cachedOwnerEntries.isEmpty())
    }

    @Test fun providerRootBlockIdsRemainDistinctFromPidsAcrossAdoptionRepliesAndSemanticReentry() {
        val f = Fixture()
        for (entry in f.pages.entries) {
            val page = entry.value
            entry.setValue(page.copy(document = page.document.copy(blocks = page.document.blocks.map { block ->
                val post = block as ReaderBlock.Post
                post.copy(blockId = "post-${post.postId}")
            })))
        }
        f.open()
        runImmediate { f.controller.loadPhysical("alias-a") }
        assertEquals("start-a", f.controller.state.locator!!.blockId)
        var document = f.controller.state.document!!
        var locator = ReaderDocumentSession(document, null, ReaderPresentation.SCROLL).navigateToBlock(1, 2).locator
        assertEquals("start-a", locator.blockId) // The native session emits PID, not producer node ID.
        assertEquals("post-start-a", document.blocks[1].blockId)
        f.controller.observeDisplayed(document, locator, LocatorPrecision.EXACT)
        runImmediate { f.controller.setRepliesEnabled(true); f.controller.setRepliesEnabled(false) }
        assertEquals("start-a", f.controller.state.locator!!.blockId)
        f.build()
        document = f.controller.state.document!!
        locator = ReaderDocumentSession(document, null, ReaderPresentation.SCROLL).navigateToBlock(1, 2).locator
        f.controller.observeDisplayed(document, locator, LocatorPrecision.EXACT)
        runImmediate { f.controller.offerAdoption() }
        assertTrue(f.controller.confirmAdoption(f.controller.state.adoptionOffer!!))
        document = f.controller.state.document!!
        locator = ReaderDocumentSession(document, null, ReaderPresentation.SCROLL).navigateToBlock(1, 2).locator
        f.controller.observeDisplayed(document, locator, LocatorPrecision.EXACT)
        val readsBeforeMode = f.source.requests.size
        runImmediate { f.controller.setRepliesEnabled(true) }
        assertEquals(readsBeforeMode, f.source.requests.size)
        assertEquals("middle-a", f.controller.state.locator!!.blockId)
        runImmediate { f.controller.resume(locator) }
        assertTrue(f.controller.state.unit is ForumReadingUnit.OwnerChapter)
        assertEquals("middle-a", f.controller.state.locator!!.blockId)
        f.controller.observeDisplayed(f.controller.state.document!!, f.controller.state.locator!!, LocatorPrecision.EXACT)
        val readsBeforeDisable = f.source.requests.size
        runImmediate { f.controller.setCatalogueEnabled(false) }
        assertEquals(readsBeforeDisable, f.source.requests.size)
        assertEquals(ForumReadingUnit.Physical(2, "page-2"), f.controller.state.unit)
        assertEquals("middle-a", f.controller.state.locator!!.blockId)
        assertNull(f.controller.state.failure)
    }

    @Test fun explicitPidTargetResolvesUnknownPageThroughSourceWithoutGuessedPageOne() {
        val f = Fixture()
        f.open()
        runImmediate { f.controller.loadPost("start-b") }
        assertEquals(listOf(ForumPageTarget.PhysicalPage(3)), f.source.requests)
        assertEquals(listOf("start-b"), f.source.resolvedPids)
        assertEquals(ForumReadingUnit.Physical(3, "page-3"), f.controller.state.unit)
        assertEquals("start-b", f.controller.state.locator!!.blockId)
        assertEquals(f.book, f.controller.state.document!!.identity.book)
    }

    @Test fun closeRetainsDisplayedHistoryButRetiresAllNavigationAdoptionAndCommitEvidence() {
        val f = Fixture()
        f.open(); f.build()
        val document = f.controller.state.document!!
        val locator = ReaderDocumentSession(document, null, ReaderPresentation.SCROLL).navigateToBlock(1).locator
        f.controller.observeDisplayed(document, locator, LocatorPrecision.EXACT)
        f.controller.setControlsVisible(true)
        f.controller.close()
        assertTrue(f.controller.state.retired)
        assertFalse(f.controller.state.controlsVisible)
        assertFalse(f.controller.state.adoptionAvailable)
        assertNull(f.controller.state.acceptedCatalogue)
        assertEquals(document, f.controller.state.document)
        assertEquals(locator, f.controller.state.locator)
    }

    @Test fun actualLastOwnerKeepsCrossFloorStoryAndDirectBoundaryNavigationReusesTail() {
        val f = Fixture()
        f.source.boundary = ForumStoryBoundary(f.lease, "middle-a", 2, ForumStoryBoundaryKind.EXPLICIT_END)
        f.open()
        assertEquals(1, f.source.boundaryRequests)
        assertTrue(f.source.requests.isEmpty())
        runImmediate { f.controller.loadPhysical(physicalPage = 2) }
        val document = f.controller.state.document!!
        val end = ReaderDocumentSession(document, null, ReaderPresentation.SCROLL).navigateToBlock(0, 20).locator
        f.controller.observeDisplayed(document, end, LocatorPrecision.EXACT)
        val reads = f.source.requests.size
        runImmediate { f.controller.navigatePhysical(true) }
        assertTrue(f.controller.state.unit is ForumReadingUnit.TrailingReplies)
        assertEquals(listOf("reply-middle"), f.controller.state.document!!.blocks.pids())
        assertEquals(forumRepliesContentId(f.lease.threadId), f.controller.state.document!!.identity.contentId)
        assertEquals(reads, f.source.requests.size) // Admitted boundary page is reused, not fetched again.
        runImmediate { f.controller.navigateTrailingReplies(true) }
        assertEquals(listOf("start-b", "reply-b"), f.controller.state.document!!.blocks.pids())
        assertEquals(forumRepliesContentId(f.lease.threadId), f.controller.state.document!!.identity.contentId)
    }

    @Test fun directAfterBoundarySelectionLoadsExactPageWithoutSecondConfirmation() {
        val f = Fixture()
        f.source.boundary = ForumStoryBoundary(f.lease, "middle-a", 2, ForumStoryBoundaryKind.EXPLICIT_END)
        f.open()
        val origin = f.controller.state.document!!
        val locator = ReaderDocumentSession(origin, null, ReaderPresentation.SCROLL).navigateToBlock(1, 5).locator
        f.controller.observeDisplayed(origin, locator, LocatorPrecision.EXACT)
        runImmediate { f.controller.loadPhysical(entryId = "page-3") }
        assertNull(f.controller.state.failure)
        assertEquals(listOf(ForumPageTarget.PhysicalPage(3)), f.source.requests)
        assertEquals(3, (f.controller.state.unit as ForumReadingUnit.TrailingReplies).page)
        assertEquals(listOf("start-b", "reply-b"), f.controller.state.document!!.blocks.pids())
    }

    @Test fun cancelledOrRetiredDirectTailNavigationCannotMountLateTarget() {
        for (retired in listOf(false, true)) {
            val f = Fixture()
            f.source.boundary = ForumStoryBoundary(f.lease, "middle-a", 2, ForumStoryBoundaryKind.EXPLICIT_END)
            f.open()
            val origin = f.controller.state.document
            f.source.pauseNext = true
            val loading = start { f.controller.loadPhysical(entryId = "page-3") }
            assertFalse(loading.finished)
            if (retired) f.source.current = false else f.controller.cancel()
            f.source.pending!!.resume(f.pages.getValue(3))
            assertTrue(loading.finished)
            assertEquals(origin, f.controller.state.document)
            assertEquals(ForumReadingUnit.Physical(1, "page-1"), f.controller.state.unit)
            assertEquals(listOf(ForumPageTarget.PhysicalPage(3)), f.source.requests)
            assertFalse(f.store.pages.containsKey(f.lease to 3))
        }
    }

    private fun Fixture.resumeColdTail(engine: ForumReaderController = controller, directory: Boolean = false,
        sharedPage: Boolean = false, startOnTail: Boolean = false) {
        source.boundary = ForumStoryBoundary(lease, "middle-a", 2, ForumStoryBoundaryKind.EXPLICIT_END)
        val lastStart = if (startOnTail) "reply-b" else "middle-a"
        val rows = if (directory) listOf(candidates[0].copy(startPid = lastStart),
            candidates[1].copy(nextStartPid = lastStart)) else emptyList()
        pages[1] = pages.getValue(1).copy(candidates = rows)
        val second = pages.getValue(2)
        if (!sharedPage) pages[2] = second.copy(document = second.document.copy(blocks = second.document.blocks.take(1)))
        val third = pages.getValue(3)
        val replies = third.document.copy(blocks = third.document.blocks.takeLast(1))
        pages[3] = third.copy(document = replies)
        val tail = replies.copy(identity = replies.identity.copy(contentId = forumRepliesContentId(lease.threadId)), title = "后续回复")
        val saved = ReaderDocumentSession(tail, null, ReaderPresentation.SCROLL).navigateToBlock(0, 4).locator
        runImmediate {
            engine.loadInitial(pages.getValue(1), source.captureOperation())
            engine.discoverInitialCatalogue()
            engine.resume(saved)
        }
        assertTrue(engine.state.resumedFrom === saved)
        assertEquals(3, (engine.state.unit as ForumReadingUnit.TrailingReplies).page)
        assertFalse(store.pages.containsKey(lease to 2))
    }

    // Authored order is B, A; the next-start chain is A -> B. B spans pages 2 and 3.
    private fun Fixture.openSpanningStory(shared: Boolean, translated: Boolean = false, firstReplyAuthor: String = "reader",
        singleChapter: Boolean = false) {
        val routes = navigation.copy(catalogueEntries = navigation.catalogueEntries + (4..5).map { number ->
            ForumNavigationEntry("page-$number", "Physical $number", "physical-$number", number, number, ForumSelectionRole.CANONICAL)
        })
        val terminal = candidates[0].copy(startPid = "middle-a")
        pages[1] = pages.getValue(1).copy(navigation = routes, candidates = if (singleChapter) listOf(terminal)
            else listOf(terminal, candidates[1].copy(nextStartPid = "middle-a")))
        val second = pages.getValue(2)
        val first = second.document.blocks.first() as ReaderBlock.Post
        val start = if (translated) first.copy(authorId = "translator") else first
        pages[2] = second.copy(navigation = routes, document = second.document.copy(blocks = listOf(start)),
            postOrder = second.postOrder?.let { listOf(start.postId) })
        val end = pages.getValue(3)
        pages[3] = end.copy(navigation = routes, nextPhysicalPage = 4, threadEnd = false,
            postOrder = if (shared) end.postOrder else end.postOrder?.take(1),
            document = if (shared) end.document else end.document.copy(blocks = end.document.blocks.take(1)))
        for (number in 4..5) {
            val pid = "reply-$number"
            val post = ReaderBlock.Post(pid, pid, if (number == 4) firstReplyAuthor else "reader",
                blocks = listOf(ReaderBlock.Paragraph("body-$number", "Reply $number")))
            pages[number] = end.copy(navigation = routes, physicalPage = number, nextPhysicalPage = if (number == 4) 5 else null,
                postOrder = end.postOrder?.let { listOf(pid) },
                threadEnd = number == 5, document = end.document.copy(blocks = listOf(post),
                    identity = DocumentIdentity(book, "physical-$number", "revision-$number")))
        }
        open()
        runImmediate { controller.discoverInitialCatalogue() }
    }

    private fun Fixture.assertFinalOwnerLanding() {
        val landed = controller.state
        assertNull(landed.failure)
        assertEquals("b", (landed.unit as ForumReadingUnit.OwnerChapter).entryId)
        assertEquals(listOf("middle-a", "start-b"), landed.document!!.blocks.pids())
        assertEquals("start-b", landed.locator?.blockId)
        assertEquals("Final chapter body".length, landed.locator?.characterOffset)
        assertTrue(landed.storyEnded)
        assertEquals("Chapter B", landed.adjacentTicket?.targetLabel)
        runImmediate { controller.navigateOwner(false) }
        assertEquals("a", (controller.state.unit as ForumReadingUnit.OwnerChapter).entryId)
    }

    @Test fun directTailFromEarlierChapterReturnsToVerifiedFinalChapter() {
        for (shared in listOf(false, true)) {
            val f = Fixture()
            f.openSpanningStory(shared)
            runImmediate { f.controller.selectOwner("a"); f.controller.selectTrailingReplies() }
            assertEquals(if (shared) 3 else 4, (f.controller.state.unit as ForumReadingUnit.TrailingReplies).page)
            runImmediate { f.controller.navigateTrailingReplies(false, landAtEnd = true) }
            f.assertFinalOwnerLanding()
        }
    }

    private fun Fixture.resumeFifthPage(): ReaderLocator {
        val fifth = pages.getValue(5).document
        val tail = fifth.copy(identity = fifth.identity.copy(contentId = forumRepliesContentId(lease.threadId)), title = "后续回复")
        val saved = ReaderDocumentSession(tail, null, ReaderPresentation.SCROLL).navigateToBlock(0, 3).locator
        runImmediate { controller.resume(saved) }
        assertTrue(controller.state.resumedFrom === saved)
        return saved
    }

    @Test fun v3OfflineTailReturnFitsOnlyTheTwoChapterPagesWithoutRereadingDiscovery() {
        val f = Fixture(limits = ForumReaderLimits(normalizedBytes = 200 * 1024), verifierVersion = 3)
        for (number in 1..3) f.pages[number] = f.pages.getValue(number).copy(normalizedBytes = 80 * 1024)
        f.openSpanningStory(shared = true)
        runImmediate { f.controller.selectOwner("b") }
        assertNull(f.controller.state.failure)
        val expected = (f.controller.state.unit as ForumReadingUnit.OwnerChapter).span
        val saved = f.saveAndCloseTail()
        val reads = f.source.requests.toList()
        val rebuilt = f.newController()
        runImmediate {
            rebuilt.loadPhysical(offlineOnly = true)
            rebuilt.restoreCatalogue()
            rebuilt.resume(saved, offlineOnly = true)
        }
        assertTrue(rebuilt.state.resumedFrom === saved)
        val accepted = requireNotNull(rebuilt.state.acceptedCatalogue)
        f.store.pageReads.clear()
        runImmediate { rebuilt.navigateTrailingReplies(false, offlineOnly = true, landAtEnd = true) }
        assertNull(rebuilt.state.failure)
        assertTrue(rebuilt.state.acceptedCatalogue === accepted)
        assertEquals(expected, (rebuilt.state.unit as ForumReadingUnit.OwnerChapter).span)
        assertEquals("start-b", rebuilt.state.locator?.blockId)
        assertEquals(listOf(3, 2), f.store.pageReads)
        assertEquals(reads, f.source.requests)
        rebuilt.close()
    }

    @Test fun v3TailPreviousAfterDiscoveryEvictionRetainsOnlyIdenticalCatalogueEvidence() {
        for (changed in listOf(false, true)) {
            val f = Fixture(limits = ForumReaderLimits(cataloguePages = 2), verifierVersion = 3)
            f.openSpanningStory(shared = false)
            val engine = f.controller
            val accepted = requireNotNull(engine.state.acceptedCatalogue)
            runImmediate {
                engine.selectOwner("b")
                engine.selectTrailingReplies()
                engine.navigateTrailingReplies(true)
            }
            assertEquals(5, (engine.state.unit as ForumReadingUnit.TrailingReplies).page)
            runImmediate { engine.navigateTrailingReplies(false, landAtEnd = true) }
            val origin = engine.state
            assertEquals(4, (origin.unit as ForumReadingUnit.TrailingReplies).page)
            if (changed) {
                val first = f.pages.getValue(1)
                f.store.pages[f.lease to 1] = first.copy(document = first.document.copy(
                    identity = first.document.identity.copy(revision = "changed-discovery")))
            }
            runImmediate { engine.navigateTrailingReplies(false, landAtEnd = true) }
            if (changed) {
                assertEquals(ForumFailureKind.STALE, engine.state.failure?.kind)
                assertTrue(engine.state.document === origin.document)
                assertEquals(origin.locator, engine.state.locator)
            } else {
                assertTrue(engine.state.acceptedCatalogue === accepted)
                f.assertFinalOwnerLanding()
            }
        }
    }

    @Test fun jointTailReturnAfterExplicitEndBecomesLastOwnerRequiresOnlineRevalidation() {
        checkJointTailRevalidation(singleChapter = false)
        checkJointTailRevalidation(singleChapter = true)
    }

    private fun checkJointTailRevalidation(singleChapter: Boolean) {
        val f = Fixture(verifierVersion = 3)
        val explicit = ForumStoryBoundary(f.lease, "start-b", 3, ForumStoryBoundaryKind.EXPLICIT_END)
        f.source.boundary = explicit
        f.openSpanningStory(shared = false, translated = true, singleChapter = singleChapter)
        val engine = f.controller
        runImmediate { engine.selectOwner("b") }
        val old = (engine.state.unit as ForumReadingUnit.OwnerChapter).span
        assertEquals(listOf(2, 3), old.dependencies.map { it.physicalPage })
        runImmediate { engine.selectTrailingReplies() }
        val saved = ReaderDocumentSession(requireNotNull(engine.state.document), null, ReaderPresentation.SCROLL)
            .navigateToBlock(0, 3).locator
        f.source.boundary = explicit.copy(kind = ForumStoryBoundaryKind.LAST_OWNER)
        runImmediate { engine.resume(saved, refresh = true) }
        val origin = engine.state
        assertEquals(f.source.boundary, origin.storyBoundary)
        assertEquals(4, (origin.unit as ForumReadingUnit.TrailingReplies).page)
        val reads = f.source.requests.toList()
        val key = Triple(f.lease, old.catalogueFingerprint, old.entryId)
        runImmediate { engine.navigateTrailingReplies(false, offlineOnly = true, landAtEnd = true) }
        assertEquals(ForumFailureKind.STALE, engine.state.failure?.kind)
        assertEquals("offline-terminal-span-changed", engine.state.failure?.reason)
        assertEquals("Chapter B", engine.state.adjacentTicket?.targetLabel)
        assertEquals(reads, f.source.requests)
        assertTrue(origin.document === engine.state.document)
        assertEquals(origin.locator, engine.state.locator)
        assertEquals(old, f.store.spans[key])
        runImmediate { assertTrue(engine.retryAdjacent(offlineOnly = false)) }
        assertNull(engine.state.failure)
        val updated = (engine.state.unit as ForumReadingUnit.OwnerChapter).span
        assertEquals(old.orderedOwnerPids, updated.orderedOwnerPids)
        assertEquals(listOf(2, 3, 4), updated.dependencies.map { it.physicalPage })
        assertEquals(updated, f.store.spans[key])
        assertEquals("start-b", engine.state.locator?.blockId)
        engine.close()
        val rebuilt = f.newController()
        runImmediate {
            rebuilt.loadPhysical(offlineOnly = true)
            rebuilt.restoreCatalogue()
            rebuilt.resume(saved, offlineOnly = true)
            rebuilt.navigateTrailingReplies(false, offlineOnly = true, landAtEnd = true)
        }
        assertNull(rebuilt.state.failure)
        assertEquals(updated, (rebuilt.state.unit as ForumReadingUnit.OwnerChapter).span)
        assertEquals(reads, f.source.requests)
        rebuilt.close()
    }

    @Test fun explicitEndStopsJointChapterBeforeOwnerDiscussionInBothDirectionsAndOffline() {
        val f = Fixture(limits = ForumReaderLimits(cataloguePages = 2), verifierVersion = 3)
        f.source.boundary = ForumStoryBoundary(f.lease, "start-b", 3, ForumStoryBoundaryKind.EXPLICIT_END)
        f.openSpanningStory(shared = false, translated = true, firstReplyAuthor = "owner")
        val saved = f.resumeFifthPage()
        runImmediate { f.controller.navigateTrailingReplies(false, landAtEnd = true) }
        assertEquals(listOf("reply-4"), f.controller.state.document!!.blocks.pids())
        runImmediate { f.controller.navigateTrailingReplies(false, landAtEnd = true) }
        val returned = f.controller.state
        assertNull(returned.failure)
        val span = (returned.unit as ForumReadingUnit.OwnerChapter).span
        assertEquals(listOf("middle-a", "start-b"), span.orderedOwnerPids)
        assertEquals(listOf(2, 3), span.dependencies.map { it.physicalPage })
        assertEquals("start-b", returned.locator?.blockId)
        assertTrue(returned.storyEnded)
        val reads = f.source.requests.toList()
        for (offline in listOf(false, true)) {
            val fresh = f.newController()
            runImmediate {
                fresh.loadPhysical(offlineOnly = offline)
                if (offline) fresh.restoreCatalogue() else fresh.discoverInitialCatalogue()
                fresh.selectOwner("b", offlineOnly = offline)
            }
            assertNull(fresh.state.failure)
            assertEquals(span, (fresh.state.unit as ForumReadingUnit.OwnerChapter).span)
            runImmediate {
                fresh.resume(saved, offlineOnly = offline)
                fresh.navigateTrailingReplies(false, offlineOnly = offline, landAtEnd = true)
                fresh.navigateTrailingReplies(false, offlineOnly = offline, landAtEnd = true)
            }
            assertNull(fresh.state.failure)
            assertEquals(span, (fresh.state.unit as ForumReadingUnit.OwnerChapter).span)
            assertEquals(reads, f.source.requests)
        }
    }

    @Test fun legacyJointDelimiterRequiresExactOfflineEvidenceAndKeepsItsSemanticRevision() {
        val f = Fixture(verifierVersion = 3)
        // Produce the legacy contiguous proof: the first third-party post on 4 was the stop.
        f.openSpanningStory(shared = false, translated = true)
        runImmediate { f.controller.selectOwner("b") }
        val old = (f.controller.state.unit as ForumReadingUnit.OwnerChapter).span
        assertEquals(listOf(2, 3, 4), old.dependencies.map { it.physicalPage })
        val saved = ReaderDocumentSession(old.document, null, ReaderPresentation.SCROLL).navigateToBlock(1, 5).locator
        f.controller.close()
        f.store.boundaries[f.lease] = ForumStoryBoundary(f.lease, "start-b", 3, ForumStoryBoundaryKind.EXPLICIT_END)
        val reads = f.source.requests.toList()
        val page = f.store.pages.getValue(f.lease to 4)
        val key = Triple(f.lease, old.catalogueFingerprint, old.entryId)
        fun restore(): ForumReaderState {
            val fresh = f.newController()
            runImmediate { fresh.loadPhysical(offlineOnly = true); fresh.restoreCatalogue(); fresh.resume(saved, offlineOnly = true) }
            assertEquals(reads, f.source.requests)
            return fresh.state
        }
        val resumed = restore()
        assertNull(resumed.failure)
        assertEquals(old.copy(dependencies = old.dependencies.take(2)), (resumed.unit as ForumReadingUnit.OwnerChapter).span)
        assertEquals(saved.document, resumed.locator?.document)
        assertEquals(saved.characterOffset, resumed.locator?.characterOffset)
        f.store.pages[f.lease to 4] = page.copy(document = page.document.copy(identity = page.document.identity.copy(revision = "changed")))
        assertEquals(ForumFailureKind.STALE, restore().failure?.kind)
        val owner = (page.document.blocks.first() as ReaderBlock.Post).copy(authorId = f.lease.ownerId)
        val notDelimiter = page.copy(document = page.document.copy(blocks = listOf(owner)))
        f.store.pages[f.lease to 4] = notDelimiter
        f.store.spans[key] = old.copy(dependencies = old.dependencies.take(2) + forumPageDependency(notDelimiter))
        assertEquals(ForumFailureKind.STALE, restore().failure?.kind)
        f.store.pages[f.lease to 4] = page
        f.store.spans[key] = old.copy(document = old.document.copy(blocks = old.document.blocks.dropLast(1)))
        assertEquals(ForumFailureKind.STALE, restore().failure?.kind)
    }

    @Test fun coldJointChapterPreviousUsesMountedThirdPartyDelimiterAndKeepsOfflineProof() {
        val f = Fixture(limits = ForumReaderLimits(cataloguePages = 2), verifierVersion = 3)
        f.source.boundary = ForumStoryBoundary(f.lease, "start-b", 3, ForumStoryBoundaryKind.LAST_OWNER)
        f.openSpanningStory(shared = false, translated = true)
        val saved = f.resumeFifthPage()
        val engine = f.controller
        runImmediate { engine.navigateTrailingReplies(false, landAtEnd = true) }
        assertEquals(4, (engine.state.unit as ForumReadingUnit.TrailingReplies).page)
        runImmediate { engine.navigateTrailingReplies(false, landAtEnd = true) }
        assertNull(engine.state.failure)
        val span = (engine.state.unit as ForumReadingUnit.OwnerChapter).span
        assertEquals("b", span.entryId)
        assertEquals(listOf(2, 3, 4), span.dependencies.map { it.physicalPage })
        assertEquals(listOf("middle-a", "start-b"), span.orderedOwnerPids)
        assertEquals(span.orderedOwnerPids, engine.state.document!!.blocks.pids())
        assertEquals("start-b", engine.state.locator?.blockId)
        assertTrue(engine.state.storyEnded)
        assertEquals(1, f.source.requests.count { it == ForumPageTarget.PhysicalPage(4) })
        val reads = f.source.requests.toList()
        val offline = f.newController()
        runImmediate {
            offline.loadPhysical(offlineOnly = true)
            offline.restoreCatalogue()
            offline.resume(saved, offlineOnly = true)
            offline.navigateTrailingReplies(false, offlineOnly = true, landAtEnd = true)
            offline.navigateTrailingReplies(false, offlineOnly = true, landAtEnd = true)
        }
        assertNull(offline.state.failure)
        assertEquals(span, (offline.state.unit as ForumReadingUnit.OwnerChapter).span)
        assertEquals(reads, f.source.requests)
    }

    @Test fun coldTailAcrossFragmentsReturnsToCompleteFinalChapterWithOrWithoutSharedReplies() {
        for (shared in listOf(false, true)) {
            val f = Fixture()
            f.openSpanningStory(shared)
            f.resumeFifthPage()
            for (page in 4 downTo (if (shared) 3 else 4)) {
                runImmediate { f.controller.navigateTrailingReplies(false, landAtEnd = true) }
                assertEquals(page, (f.controller.state.unit as ForumReadingUnit.TrailingReplies).page)
                assertNull(f.controller.state.resumedFrom)
            }
            runImmediate { f.controller.navigateTrailingReplies(false, landAtEnd = true) }
            f.assertFinalOwnerLanding()
        }
    }

    @Test fun explicitPhysicalModeOnTailOverridesRetainedOwnerCatalogue() {
        for (shared in listOf(false, true)) {
            val f = Fixture()
            f.openSpanningStory(shared)
            runImmediate {
                f.controller.selectOwner("a")
                f.controller.selectTrailingReplies()
                f.controller.setCatalogueEnabled(false)
                f.controller.navigateTrailingReplies(false, landAtEnd = true)
            }
            val landed = f.controller.state
            assertNull(landed.failure)
            assertNotNull(landed.acceptedCatalogue)
            assertFalse(landed.catalogueEnabled)
            assertEquals(ForumReadingUnit.Physical(3, "page-3"), landed.unit)
            assertEquals(listOf("start-b"), landed.document!!.blocks.pids())
            assertEquals("start-b", landed.locator?.blockId)
        }
    }

    @Test fun coldTailPreviousResolvesStoryOrRemainingRepliesInOneBoundedRead() {
        for (directory in listOf(false, true)) for (shared in listOf(false, true)) {
            val f = Fixture(limits = ForumReaderLimits(spanPages = 1, normalizedBytes = 1000))
            f.resumeColdTail(directory = directory, sharedPage = shared)
            val before = f.controller.state
            val reads = f.source.requests.size
            val captures = f.source.operationCaptures
            runImmediate { f.controller.navigateTrailingReplies(false, landAtEnd = true) }
            val landed = f.controller.state
            assertNull(landed.failure)
            assertEquals(before.documentGeneration + 1, landed.documentGeneration)
            assertEquals(captures + 1, f.source.operationCaptures)
            assertEquals(listOf(ForumPageTarget.PhysicalPage(2)), f.source.requests.drop(reads))
            assertFalse(requireNotNull(landed.adjacentTicket).forward)
            when {
                shared -> assertEquals(2, (landed.unit as ForumReadingUnit.TrailingReplies).page)
                directory -> assertEquals("b", (landed.unit as ForumReadingUnit.OwnerChapter).entryId)
                else -> assertEquals(ForumReadingUnit.Physical(2, "page-2"), landed.unit)
            }
            assertEquals(!shared, landed.storyEnded)
            assertEquals(if (shared) "reply-middle" else "middle-a", landed.locator?.blockId)
            assertEquals((if (shared) "Another reply" else "Continued owner body").length, landed.locator?.characterOffset)
        }
    }

    @Test fun coldTailPreviousRetriesBoundaryMissThenOnlyTheResolvedStoryLanding() {
        val f = Fixture()
        var attempts = 0
        val engine = ForumReaderController(f.lease, f.source, f.store, {}, prepareAdjacent = { target ->
            assertEquals(listOf("middle-a"), target.document.blocks.pids())
            if (++attempts == 1) throw SourceException(SourceErrorCode.NETWORK_TIMEOUT,
                SourceDiagnostic("story-landing", "forum-reader", "timeout"))
            fun() { assertTrue(target.fence.isCurrent()) }
        })
        f.resumeColdTail(engine, directory = true)
        val origin = engine.state
        val reads = f.source.requests.size
        runImmediate { engine.navigateTrailingReplies(false, offlineOnly = true, landAtEnd = true) }
        val ticket = requireNotNull(engine.state.adjacentTicket)
        assertFalse(ticket.forward)
        assertTrue(ticket.landAtEnd)
        assertEquals(ForumFailureKind.OFFLINE_MISSING, engine.state.failure?.kind)
        assertEquals(reads, f.source.requests.size)
        runImmediate { assertTrue(engine.retryAdjacent(false)) }
        assertTrue(engine.state.adjacentTicket === ticket)
        assertEquals("Chapter B", ticket.targetLabel)
        assertEquals(SourceErrorCode.NETWORK_TIMEOUT, engine.state.failure?.sourceFailure?.code)
        assertTrue(engine.state.document === origin.document)
        assertEquals(origin.locator, engine.state.locator)
        runImmediate { assertTrue(engine.retryAdjacent(false)) }
        assertTrue(engine.state.adjacentTicket === ticket)
        assertNull(engine.state.failure)
        assertEquals("b", (engine.state.unit as ForumReadingUnit.OwnerChapter).entryId)
        assertEquals("middle-a", engine.state.locator?.blockId)
        assertEquals(2, attempts)
        assertEquals(listOf(ForumPageTarget.PhysicalPage(2)), f.source.requests.drop(reads))
    }

    @Test fun coldTailPreviousCannotPublishLateBoundaryAfterExpiryOrRetirement() {
        for (retire in listOf(false, true)) {
            var time = 0L
            val f = Fixture(nanoTime = { time })
            f.resumeColdTail()
            val origin = f.controller.state
            f.source.pauseNext = true
            val turn = start { f.controller.navigateTrailingReplies(false, landAtEnd = true) }
            assertFalse(turn.finished)
            if (retire) f.source.current = false else time = f.source.limits.deadlineMillis * 1_000_000L
            requireNotNull(f.source.pending).resume(f.pages.getValue(2))
            assertTrue(turn.finished)
            assertTrue(f.controller.state.document === origin.document)
            assertEquals(origin.locator, f.controller.state.locator)
            assertFalse(f.store.pages.containsKey(f.lease to 2))
            if (retire) assertNull(f.controller.state.adjacentTicket) else {
                assertTrue(requireNotNull(f.controller.state.failure).deadlineExceeded)
                runImmediate { assertTrue(f.controller.retryAdjacent(false)) }
                assertEquals(ForumReadingUnit.Physical(2, "page-2"), f.controller.state.unit)
            }
        }
    }

    @Test fun coldTailPreviousDoesNotTurnForwardToAnOutOfStoryCatalogueStart() {
        val f = Fixture()
        f.resumeColdTail(directory = true, startOnTail = true)
        val origin = f.controller.state
        val reads = f.source.requests.size
        runImmediate { f.controller.navigateTrailingReplies(false, landAtEnd = true) }
        assertEquals(ForumFailureKind.STALE, f.controller.state.failure?.kind)
        assertTrue(f.controller.state.document === origin.document)
        assertEquals(origin.locator, f.controller.state.locator)
        assertEquals(listOf(ForumPageTarget.PhysicalPage(2)), f.source.requests.drop(reads))
    }

    @Test fun confirmedTailPreviousFragmentLandsAtFilteredSemanticBodyEnd() {
        val f = Fixture()
        f.source.boundary = ForumStoryBoundary(f.lease, "middle-a", 2, ForumStoryBoundaryKind.EXPLICIT_END)
        val page = f.pages.getValue(2)
        val reply = (page.document.blocks.last() as ReaderBlock.Post).copy(blocks = listOf(
            ReaderBlock.Paragraph("reply-middle-body", "First reply line"),
            ReaderBlock.Paragraph("reply-middle-end", "Final reply \uD83D\uDE00"),
        ))
        f.pages[2] = page.copy(document = page.document.copy(blocks = page.document.blocks.dropLast(1) + reply))
        f.open()
        runImmediate { f.controller.loadPhysical(physicalPage = 2) }
        runImmediate { f.controller.selectTrailingReplies() }
        runImmediate { f.controller.navigateTrailingReplies(true) }
        val reads = f.source.requests.size
        runImmediate { f.controller.navigateTrailingReplies(false, landAtEnd = true) }
        val document = f.controller.state.document!!
        val position = ReaderDocumentSession(document, f.controller.state.locator, ReaderPresentation.SCROLL).position
        val body = "First reply line\nFinal reply \uD83D\uDE00"
        assertEquals(ForumReadingUnit.TrailingReplies(2, f.source.boundary!!), f.controller.state.unit)
        assertEquals(listOf("reply-middle"), document.blocks.pids())
        assertEquals(forumRepliesContentId(f.lease.threadId), document.identity.contentId)
        assertEquals("reply-middle", position.locator.blockId)
        assertEquals(body.codePointCount(0, body.length), position.characterOffset)
        assertEquals(LocatorPrecision.EXACT, position.precision)
        assertEquals(reads, f.source.requests.size)
        assertNull(f.controller.state.failure)
    }

    private fun Fixture.imageOnlyStoryEnd(): ReaderBlock.Post {
        val page = pages.getValue(3)
        val image = ReaderBlock.Image("story-image", ReaderResourceRef.RemoteHttps("https://forum.example/end.png"))
        val end = (page.document.blocks.first() as ReaderBlock.Post).copy(blocks = listOf(image))
        pages[3] = page.copy(document = page.document.copy(blocks = listOf(end, page.document.blocks.last())))
        return end
    }

    @Test fun sharedStoryImageDecodeFailureAllowsTailDismissAndFreshPreviousTurn() {
        val f = Fixture()
        val end = f.imageOnlyStoryEnd()
        var attempts = 0
        var published = 0
        val engine = ForumReaderController(f.lease, f.source, f.store, {}, prepareAdjacent = { target ->
            assertEquals(listOf(end), target.document.blocks)
            target.beginImage()
            if (++attempts == 1) target.imageFailed(ForumImageFailure.DECODE)
            fun() { published++ }
        })
        runImmediate {
            engine.loadInitial(f.pages.getValue(1), f.source.captureOperation())
            engine.loadPhysical(physicalPage = 3)
            engine.selectTrailingReplies()
        }
        val origin = engine.state
        assertEquals(listOf("reply-b"), origin.document!!.blocks.pids())
        val reads = f.source.requests.toList()
        runImmediate { engine.navigateTrailingReplies(false, landAtEnd = true) }
        val failed = requireNotNull(engine.state.adjacentTicket)
        assertFalse(failed.forward)
        assertEquals("Physical 3", failed.targetLabel)
        assertEquals(ForumImageFailure.DECODE, engine.state.failure?.imageFailure)
        assertEquals(ForumFailureKind.TRANSIENT, engine.state.failure?.kind)
        assertNull(engine.state.failure?.sourceFailure)
        assertTrue(engine.state.document === origin.document)
        assertEquals(origin.locator, engine.state.locator)
        assertEquals(0, published)
        engine.dismissFailure()
        runImmediate { engine.navigateTrailingReplies(false, landAtEnd = true) }
        assertNull(engine.state.failure)
        assertEquals(ForumReadingUnit.Physical(3, "page-3"), engine.state.unit)
        assertEquals("start-b", engine.state.locator?.blockId)
        assertTrue(requireNotNull(engine.state.adjacentTicket) !== failed)
        assertEquals(2, attempts)
        assertEquals(1, published)
        assertEquals(reads, f.source.requests)
    }

    @Test fun missingTailPageIsReadmittedBeforeFollowingItsNextLink() {
        val f = Fixture()
        f.source.boundary = ForumStoryBoundary(f.lease, "middle-a", 2, ForumStoryBoundaryKind.EXPLICIT_END)
        f.open()
        runImmediate { f.controller.selectTrailingReplies() }
        val origin = f.controller.state.document
        val valid = f.pages.getValue(2)
        f.pages[2] = valid.copy(ownerId = "foreign")
        runImmediate { f.controller.loadPhysical(physicalPage = 2, refresh = true) }
        assertEquals(ForumFailureKind.STRUCTURAL, f.controller.state.failure?.kind)
        assertTrue(origin === f.controller.state.document)
        f.controller.dismissFailure()
        f.pages[2] = valid
        f.store.pages.remove(f.lease to 2)
        val reads = f.source.requests.size
        runImmediate { f.controller.navigateTrailingReplies(true) }
        assertEquals(listOf(ForumPageTarget.PhysicalPage(2), ForumPageTarget.PhysicalPage(3)), f.source.requests.drop(reads))
        assertEquals(3, (f.controller.state.unit as ForumReadingUnit.TrailingReplies).page)
        assertNull(f.controller.state.failure)
    }

    @Test fun confirmedTailPreviousToPhysicalStoryLandsAtProjectedStoryEndNotDiscussionEnd() {
        val f = Fixture(); f.open()
        runImmediate { f.controller.loadPhysical(physicalPage = 3) }
        runImmediate { f.controller.selectTrailingReplies() }
        assertEquals(listOf("reply-b"), f.controller.state.document!!.blocks.pids())
        val reads = f.source.requests.size
        runImmediate { f.controller.navigateTrailingReplies(false, landAtEnd = true) }
        val document = f.controller.state.document!!
        val position = ReaderDocumentSession(document, f.controller.state.locator, ReaderPresentation.SCROLL).position
        assertEquals(ForumReadingUnit.Physical(3, "page-3"), f.controller.state.unit)
        assertEquals(listOf("start-b"), document.blocks.pids())
        assertEquals(ReaderDocumentKind.CHAPTER, document.kind)
        assertEquals("start-b", position.locator.blockId)
        assertEquals("Final chapter body".length, position.characterOffset)
        assertEquals(LocatorPrecision.EXACT, position.precision)
        assertTrue(f.controller.state.storyEnded)
        assertEquals(reads, f.source.requests.size)
        assertNull(f.controller.state.failure)
    }

    @Test fun ordinaryTailPreviousKeepsDefaultStartForFragmentAndPhysicalStory() {
        val f = Fixture()
        f.source.boundary = ForumStoryBoundary(f.lease, "middle-a", 2, ForumStoryBoundaryKind.EXPLICIT_END)
        f.open()
        runImmediate { f.controller.loadPhysical(physicalPage = 2) }
        runImmediate { f.controller.selectTrailingReplies() }
        runImmediate { f.controller.navigateTrailingReplies(true) }
        runImmediate { f.controller.navigateTrailingReplies(false) }
        val tail = f.controller.state.document!!
        val tailPosition = ReaderDocumentSession(tail, f.controller.state.locator, ReaderPresentation.SCROLL).position
        assertEquals(listOf("reply-middle"), tail.blocks.pids())
        assertEquals("reply-middle", tailPosition.locator.blockId)
        assertEquals(0, tailPosition.characterOffset)
        assertNull(f.controller.state.locator)
        runImmediate { f.controller.navigateTrailingReplies(false) }
        val story = f.controller.state.document!!
        val storyPosition = ReaderDocumentSession(story, f.controller.state.locator, ReaderPresentation.SCROLL).position
        assertEquals(ForumReadingUnit.Physical(2, "page-2"), f.controller.state.unit)
        assertEquals(listOf("middle-a"), story.blocks.pids())
        assertEquals("middle-a", storyPosition.locator.blockId)
        assertEquals(0, storyPosition.characterOffset)
        assertNull(f.controller.state.locator)
        assertNull(f.controller.state.failure)
    }

    @Test fun offlineStartWithoutReadableBoundaryMountsOnlyProvedRootAndKeepsMissingReason() {
        for (unreadable in listOf(false, true)) {
            val f = Fixture()
            f.cacheRootPageWithoutBoundary()
            if (unreadable) f.store.boundaryReadFailure = java.io.IOException("unreadable private boundary")
            runImmediate { f.controller.loadPhysical(offlineOnly = true) }
            val document = f.controller.state.document!!
            assertEquals(listOf("directory"), document.blocks.pids())
            assertEquals(f.pages.getValue(1).document.blocks.take(1), document.blocks)
            assertTrue(f.controller.state.rootOnly)
            assertEquals(ReaderDocumentKind.THREAD_PAGE, document.kind)
            assertEquals(ForumFailureKind.OFFLINE_MISSING, f.controller.state.boundaryFailure!!.kind)
            assertEquals(if (unreadable) "story-boundary-cache-unreadable" else "story-boundary-cache-miss",
                f.controller.state.boundaryFailure!!.reason)
            assertNull(f.controller.state.failure)
            assertNull(f.controller.state.storyBoundary)
            assertFalse(f.controller.state.storyEnded)
            assertTrue(document.blocks.flatMap { it.nestedBlocks() }.none { it is ReaderBlock.Image })
            assertTrue(f.source.requests.isEmpty())
            assertEquals(0, f.source.boundaryRequests)
        }
    }

    @Test fun restoredReplyModeCannotExpandOfflineRootWithoutBoundaryOrAdmitCachedLaterPosts() {
        val f = Fixture()
        f.cacheRootPageWithoutBoundary()
        runImmediate { f.controller.loadPhysical(offlineOnly = true); f.controller.setRepliesEnabled(true, offlineOnly = true) }
        val root = f.controller.state.document!!
        assertTrue(f.controller.state.repliesEnabled)
        assertTrue(f.controller.state.rootOnly)
        assertEquals(listOf("directory"), root.blocks.pids())
        assertEquals(ForumFailureKind.OFFLINE_MISSING, f.controller.state.boundaryFailure!!.kind)
        val savedReply = ReaderDocumentSession(f.pages.getValue(1).document, null, ReaderPresentation.SCROLL)
            .navigateToBlock(2, 2).locator
        val attempts = listOf<suspend () -> Unit>(
            { f.controller.loadPhysical(offlineOnly = true) },
            { f.controller.loadPost("reply-a", offlineOnly = true) },
            { f.controller.resume(savedReply, offlineOnly = true) },
        )
        for (attempt in attempts) {
            runImmediate(attempt)
            assertEquals(ForumFailureKind.OFFLINE_MISSING, f.controller.state.failure!!.kind)
            assertEquals(root, f.controller.state.document)
            assertTrue(f.controller.state.rootOnly)
            assertTrue(f.controller.state.repliesEnabled)
        }
        assertTrue(f.source.requests.isEmpty())
        assertEquals(0, f.source.boundaryRequests)
    }

    @Test fun incompleteOnlineStartAndOfflineReentryShareTheSameSafeRootProjection() {
        val f = Fixture()
        f.cacheRootPageWithoutBoundary()
        f.source.boundaryFailure = ForumEvidenceException(ForumEvidenceFailureKind.INCOMPLETE)
        runImmediate { f.controller.loadInitial(f.pages.getValue(1), f.source.captureOperation(), allowUnresolvedRoot = true) }
        val root = f.controller.state.document!!
        assertEquals(listOf("directory"), root.blocks.pids())
        assertTrue(f.controller.state.rootOnly)
        assertEquals(ForumFailureKind.INCOMPLETE, f.controller.state.boundaryFailure!!.kind)
        assertTrue(f.store.boundaries.isEmpty())
        val fresh = f.newController()
        runImmediate { fresh.loadPhysical(offlineOnly = true) }
        assertEquals(root, fresh.state.document)
        assertTrue(fresh.state.rootOnly)
        assertEquals(ForumFailureKind.OFFLINE_MISSING, fresh.state.boundaryFailure!!.kind)
        assertEquals(1, f.source.boundaryRequests)
        assertTrue(f.source.requests.isEmpty())
    }

    @Test fun missingOfflineBoundaryNeverSubstitutesRootForSavedTargetOrMissingRootProof() {
        for (savedTarget in listOf(false, true)) {
            val f = Fixture()
            f.cacheRootPageWithoutBoundary()
            val page = f.pages.getValue(1)
            val saved = ReaderDocumentSession(page.document, null, ReaderPresentation.SCROLL).navigateToBlock(1, 2).locator
            if (!savedTarget) f.store.pages[f.lease to 1] = page.copy(document = page.document.copy(
                blocks = listOf((page.document.blocks.first() as ReaderBlock.Post).copy(floor = null)) + page.document.blocks.drop(1)))
            runImmediate { f.controller.loadPhysical(offlineOnly = true, resume = saved.takeIf { savedTarget }) }
            assertEquals(ForumFailureKind.OFFLINE_MISSING, f.controller.state.failure!!.kind)
            assertNull(f.controller.state.document)
            assertFalse(f.controller.state.rootOnly)
            assertTrue(f.source.requests.isEmpty())
            assertEquals(0, f.source.boundaryRequests)
        }
    }

    @Test fun foreignReplacementPageFailureRetainsMountedDocumentAndIndependentBoundary() {
        val f = Fixture(); f.open()
        val origin = requireNotNull(f.controller.state.document)
        val boundary = requireNotNull(f.controller.state.storyBoundary)
        val locator = ReaderDocumentSession(origin, null, ReaderPresentation.SCROLL).navigateToBlock(1, 2).locator
        f.controller.observeDisplayed(origin, locator, LocatorPrecision.EXACT)
        runImmediate { f.controller.loadInitial(f.pages.getValue(1).copy(ownerId = "wrong-owner"), f.source.captureOperation()) }
        assertEquals(ForumFailureKind.STRUCTURAL, f.controller.state.failure!!.kind)
        assertEquals("page-identity", f.controller.state.failure!!.reason)
        assertEquals(boundary, f.controller.state.storyBoundary)
        assertEquals(origin, f.controller.state.document)
        assertEquals(locator, f.controller.state.locator)
        assertFalse(f.controller.state.rootOnly)
    }

    @Test fun failedReplacementBoundaryDoesNotDowngradePreviouslyAdmittedDocumentToRoot() {
        val f = Fixture()
        f.cacheRootPageWithoutBoundary()
        f.open()
        val origin = f.controller.state.document!!
        val locator = ReaderDocumentSession(origin, null, ReaderPresentation.SCROLL).navigateToBlock(1, 2).locator
        f.controller.observeDisplayed(origin, locator, LocatorPrecision.EXACT)
        val terminal = f.pages.getValue(3)
        f.pages[3] = terminal.copy(document = terminal.document.copy(blocks = terminal.document.blocks.filterNot {
            (it as ReaderBlock.Post).postId == "start-b"
        }))
        runImmediate { f.controller.loadPhysical(physicalPage = 3) }
        assertEquals(ForumFailureKind.STALE, f.controller.state.failure!!.kind)
        assertEquals("story-boundary-pid-missing", f.controller.state.failure!!.reason)
        assertEquals(origin, f.controller.state.document)
        assertEquals(locator, f.controller.state.locator)
        assertNull(f.controller.state.storyBoundary)
        f.source.boundaryFailure = ForumEvidenceException(ForumEvidenceFailureKind.INCOMPLETE)
        runImmediate { f.controller.loadInitial(f.pages.getValue(1), f.source.captureOperation(), allowUnresolvedRoot = true, refresh = true) }
        assertEquals(ForumFailureKind.INCOMPLETE, f.controller.state.failure!!.kind)
        assertEquals(origin, f.controller.state.document)
        assertEquals(locator, f.controller.state.locator)
        assertFalse(f.controller.state.rootOnly)
    }

    @Test fun unresolvedBoundaryKeepsReadableInitialStoryAndFencesEveryNewBodyPath() {
        val f = Fixture(); f.source.boundary = null; f.open()
        val origin = f.controller.state.document
        val unit = f.controller.state.unit
        val locator = f.controller.state.locator
        assertEquals(listOf("directory", "start-a"), origin!!.blocks.pids())
        assertNull(f.controller.state.storyBoundary)
        assertFalse(f.controller.state.storyEnded)
        val saved = ReaderDocumentSession(f.pages.getValue(2).document, null, ReaderPresentation.SCROLL).navigateToBlock(0, 2).locator
        val attempts = listOf<suspend () -> Unit>(
            { f.controller.loadPhysical(physicalPage = 2) },
            { f.controller.loadPhysical(entryId = "page-2") },
            { f.controller.loadPost("start-b") },
            { f.controller.navigateInternal("physical-2", null) },
            { f.controller.navigatePhysical(true) },
            { f.controller.resume(saved) },
        )
        for (attempt in attempts) {
            runImmediate(attempt)
            assertEquals(ForumFailureKind.INCOMPLETE, f.controller.state.failure!!.kind)
            assertEquals(origin, f.controller.state.document)
            assertEquals(unit, f.controller.state.unit)
            assertEquals(locator, f.controller.state.locator)
            assertFalse(f.controller.state.loading)
            assertTrue(f.source.requests.isEmpty())
        }
        assertEquals(1, f.source.boundaryRequests) // An honest unsupported result is not a failed attempt.
        runImmediate { f.controller.loadPhysical("alias-a") }
        assertNull(f.controller.state.failure)
        assertEquals("start-a", f.controller.state.locator!!.blockId)
        assertTrue(f.source.requests.isEmpty())
    }

    @Test fun unresolvedStoryBoundaryDoesNotBlockMetadataOrNonterminalChapterButStillBlocksLast() {
        val f = Fixture(); f.source.boundary = null; f.open()
        val origin = f.controller.state.document
        f.build()
        val catalogue = requireNotNull(f.controller.state.acceptedCatalogue)
        assertNull(f.controller.state.failure)
        assertEquals(origin, f.controller.state.document)
        assertEquals(listOf(ForumPageTarget.PhysicalPage(1)), f.source.requests)
        assertEquals(1, f.source.boundaryRequests)
        runImmediate { f.controller.selectOwner("a") }
        assertNull(f.controller.state.failure)
        assertEquals(listOf("start-a", "middle-a", "reply-a", "reply-middle"), f.controller.state.document!!.blocks.pids())
        val selected = f.controller.state.document
        runImmediate { f.controller.selectOwner("b") }
        assertEquals(ForumFailureKind.INCOMPLETE, f.controller.state.failure!!.kind)
        assertEquals(selected, f.controller.state.document)
        assertEquals(catalogue, f.controller.state.acceptedCatalogue)
    }

    @Test fun boundaryLoginAndVerificationFailuresRemainTypedAndRetryable() {
        for (code in listOf(SourceErrorCode.SESSION_REQUIRED, SourceErrorCode.VERIFICATION_REQUIRED)) {
            val f = Fixture()
            val challenge = SourceException(code, SourceDiagnostic("boundary-test", "forum-boundary", code.name))
            f.source.boundaryFailure = challenge
            f.open()
            assertEquals(challenge, f.controller.state.failure!!.sourceFailure)
            assertEquals(ForumFailureKind.TRANSIENT, f.controller.state.failure!!.kind)
            assertNull(f.controller.state.document)
            assertNull(f.controller.state.storyBoundary)
            assertTrue(f.source.requests.isEmpty())
            assertTrue(f.store.boundaries.isEmpty())
            f.source.boundaryFailure = null
            runImmediate { f.controller.loadPhysical(physicalPage = 2) }
            assertEquals(2, f.source.boundaryRequests)
            assertEquals(f.source.boundary, f.controller.state.storyBoundary)
            assertEquals(ForumReadingUnit.Physical(2, "page-2"), f.controller.state.unit)
            assertNull(f.controller.state.failure)
        }
    }

    @Test fun failedBoundaryEvidenceAndIoAttemptsAreNotLatchedAsUnsupported() {
        val failures: List<Pair<Exception, ForumFailureKind>> = ForumEvidenceFailureKind.entries.map {
            ForumEvidenceException(it) to ForumFailureKind.valueOf(it.name)
        } + (java.io.IOException("metadata unavailable") to ForumFailureKind.TRANSIENT)
        for ((failure, kind) in failures) {
            val f = Fixture(); f.source.boundaryFailure = failure; f.open()
            val origin = f.controller.state.document
            assertEquals(kind, f.controller.state.failure!!.kind)
            assertNull(f.controller.state.storyBoundary)
            assertTrue(f.source.requests.isEmpty())
            assertNull(origin)
            f.source.boundaryFailure = null
            runImmediate { f.controller.loadPhysical(physicalPage = 2) }
            assertEquals(2, f.source.boundaryRequests)
            assertEquals(ForumReadingUnit.Physical(2, "page-2"), f.controller.state.unit)
            assertNull(f.controller.state.failure)
        }
    }

    @Test fun boundaryCancellationRemainsActionableAndExplicitRetryResolvesAgain() {
        val f = Fixture()
        f.source.boundaryFailure = java.util.concurrent.CancellationException("user cancellation")
        try {
            f.open()
            fail("Boundary cancellation must reach the foreground operation owner")
        } catch (_: java.util.concurrent.CancellationException) {
            assertNull(f.controller.state.document)
            assertNull(f.controller.state.failure)
            assertFalse(f.controller.state.loading)
            assertTrue(f.source.requests.isEmpty())
        }
        f.source.boundaryFailure = null
        runImmediate { f.controller.loadPhysical(physicalPage = 2) }
        assertEquals(2, f.source.boundaryRequests)
        assertEquals(ForumReadingUnit.Physical(2, "page-2"), f.controller.state.unit)
        assertNull(f.controller.state.failure)
    }

    @Test fun cancelledSuspendedBoundaryCannotPublishOverSuccessfulCurrentRetry() {
        val f = Fixture(); f.source.pauseBoundary = true
        val pending = start { f.controller.loadInitial(f.pages.getValue(1), f.source.captureOperation()) }
        assertFalse(pending.finished)
        f.controller.cancel()
        runImmediate { f.controller.loadPhysical(physicalPage = 2) }
        val currentDocument = f.controller.state.document
        val currentGeneration = f.controller.state.generation
        f.source.pendingBoundary!!.resume(ForumStoryBoundary(f.lease, "start-a", 1, ForumStoryBoundaryKind.EXPLICIT_END))
        assertTrue(pending.finished)
        assertNull(pending.failure)
        assertEquals(2, f.source.boundaryRequests)
        assertEquals(currentGeneration, f.controller.state.generation)
        assertEquals(currentDocument, f.controller.state.document)
        assertEquals(f.source.boundary, f.controller.state.storyBoundary)
        assertEquals(f.source.boundary, f.store.boundaries[f.lease])
        assertEquals(listOf(ForumPageTarget.PhysicalPage(2)), f.source.requests)
    }

    @Test fun failedBoundaryReadUnderRetiredLeasePublishesStaleInsteadOfLoginRecovery() {
        val f = Fixture()
        f.source.beforeBoundaryReturn = {
            f.source.current = false
            throw SourceException(SourceErrorCode.SESSION_REQUIRED,
                SourceDiagnostic("boundary-test", "forum-boundary", "SESSION_REQUIRED"))
        }
        f.open()
        assertEquals(ForumFailureKind.STALE, f.controller.state.failure!!.kind)
        assertNull(f.controller.state.failure!!.sourceFailure)
        assertNull(f.controller.state.storyBoundary)
        assertNull(f.controller.state.document)
        assertFalse(f.controller.state.loading)
        assertTrue(f.store.boundaries.isEmpty())
        assertTrue(f.source.requests.isEmpty())
    }

    @Test fun boundaryDeadlineCancellationIsCappedAndDoesNotLatchTheNextRetry() {
        var time = 0L
        val f = Fixture(nanoTime = { time })
        f.source.beforeBoundaryReturn = {
            time = 120_000_000_000L
            throw java.util.concurrent.CancellationException("sdk deadline")
        }
        f.open()
        assertEquals(ForumFailureKind.CAPPED, f.controller.state.failure!!.kind)
        assertNull(f.controller.state.document)
        assertTrue(f.store.boundaries.isEmpty())
        assertTrue(f.source.requests.isEmpty())
        f.source.beforeBoundaryReturn = null
        runImmediate { f.controller.loadPhysical(physicalPage = 2) }
        assertEquals(2, f.source.boundaryRequests)
        assertEquals(ForumReadingUnit.Physical(2, "page-2"), f.controller.state.unit)
        assertNull(f.controller.state.failure)
    }

    @Test fun ordinaryNextSkipsDiscussionOnlyGapWithinBoundaryWithoutOwnerCatalogue() {
        val f = Fixture()
        val gap = f.pages.getValue(2)
        f.pages[2] = gap.copy(document = gap.document.copy(blocks = gap.document.blocks.drop(1)))
        f.open()
        runImmediate { f.controller.navigatePhysical(true) }
        assertEquals(listOf(ForumPageTarget.PhysicalPage(2), ForumPageTarget.PhysicalPage(3)), f.source.requests)
        assertEquals(ForumReadingUnit.Physical(3, "page-3"), f.controller.state.unit)
        assertEquals(listOf("start-b"), f.controller.state.document!!.blocks.pids())
        assertEquals("start-b", ReaderDocumentSession(f.controller.state.document!!, f.controller.state.locator,
            ReaderPresentation.SCROLL).position.locator.blockId)
        assertNull(f.controller.state.acceptedCatalogue)
        assertFalse(f.controller.state.repliesEnabled)
        assertNull(f.controller.state.failure)
    }

    private fun ownerAnswerGap(f: Fixture = Fixture(verifierVersion = 3)): Fixture {
        val gap = f.pages.getValue(2)
        val answer = (gap.document.blocks.first() as ReaderBlock.Post).copy(replyToPostId = "reply-middle")
        // The reader precedes the answer in source chronology, not in display order.
        f.pages[2] = gap.copy(document = gap.document.copy(blocks = listOf(answer, gap.document.blocks.last())),
            postOrder = listOf("reply-middle", "middle-a"))
        f.open()
        return f
    }

    @Test fun hiddenOwnerAnswerGapCannotJumpPastStoryBoundaryIntoTail() {
        val f = Fixture(limits = ForumReaderLimits(spanPages = 1), verifierVersion = 3)
        val routes = f.navigation.copy(catalogueEntries = f.navigation.catalogueEntries +
            ForumNavigationEntry("page-4", "Physical 4", "physical-4", 4, 4, ForumSelectionRole.CANONICAL))
        for (number in f.pages.keys) f.pages[number] = f.pages.getValue(number).copy(navigation = routes)
        f.pages[2] = f.pages.getValue(2).copy(nextPhysicalPage = 4)
        val third = f.pages.getValue(3)
        f.pages[3] = third.copy(nextPhysicalPage = 4, threadEnd = false)
        f.pages[4] = third.copy(physicalPage = 4, postOrder = listOf("tail"), document = third.document.copy(
            identity = DocumentIdentity(f.book, "physical-4", "revision-4"),
            blocks = listOf(ReaderBlock.Post("tail", "tail", "reader", blocks = listOf(
                ReaderBlock.Paragraph("tail-body", "Discussion after the story"))))))
        ownerAnswerGap(f)
        val origin = f.controller.state
        runImmediate { f.controller.navigatePhysical(true) }
        assertEquals(listOf(ForumPageTarget.PhysicalPage(2)), f.source.requests)
        assertEquals(ForumFailureKind.INCOMPLETE, f.controller.state.failure?.kind)
        assertEquals(origin.unit, f.controller.state.unit)
        assertEquals(origin.document, f.controller.state.document)
        assertEquals(origin.locator, f.controller.state.locator)
    }

    @Test fun nextSkipsHiddenOwnerAnswerAndStopsAtStoryBoundary() {
        val f = ownerAnswerGap()
        runImmediate { f.controller.navigatePhysical(true) }
        assertNull(f.controller.state.failure)
        assertEquals(ForumReadingUnit.Physical(3, "page-3"), f.controller.state.unit)
        assertEquals(listOf("start-b"), f.controller.state.document!!.blocks.pids())
        assertTrue(f.controller.state.storyEnded)
        assertEquals(listOf(ForumPageTarget.PhysicalPage(2), ForumPageTarget.PhysicalPage(3)), f.source.requests)
    }

    @Test fun previousSkipsHiddenOwnerAnswerAndLandsOnLastVisiblePost() {
        val f = ownerAnswerGap()
        runImmediate { f.controller.loadPhysical(physicalPage = 3) }
        assertEquals(ForumReadingUnit.Physical(3, "page-3"), f.controller.state.unit)
        runImmediate { f.controller.navigatePhysical(false, landAtEnd = true) }
        assertNull(f.controller.state.failure)
        assertEquals(ForumReadingUnit.Physical(1, "page-1"), f.controller.state.unit)
        assertEquals("start-a", f.controller.state.locator!!.blockId)
    }

    @Test fun offlineTraversalSkipsHiddenOwnerAnswerWithoutRedirectingDirectSelection() {
        val f = ownerAnswerGap()
        f.store.pages[f.lease to 2] = f.pages.getValue(2)
        f.store.pages[f.lease to 3] = f.pages.getValue(3)
        val reader = f.newController()
        runImmediate { reader.loadPhysical(offlineOnly = true); reader.navigatePhysical(true, offlineOnly = true) }
        assertNull(reader.state.failure)
        assertEquals(ForumReadingUnit.Physical(3, "page-3"), reader.state.unit)
        runImmediate { reader.loadPhysical(entryId = "page-2", offlineOnly = true) }
        assertEquals("owner-body-empty", reader.state.failure?.reason)
        assertEquals(ForumReadingUnit.Physical(3, "page-3"), reader.state.unit)
        assertTrue(f.source.requests.isEmpty())
    }

    @Test fun discussionGapTraversalHonorsPageCapBeforeFetchingAnotherBody() {
        val f = Fixture(limits = ForumReaderLimits(spanPages = 1))
        val gap = f.pages.getValue(2)
        f.pages[2] = gap.copy(document = gap.document.copy(blocks = gap.document.blocks.drop(1)))
        f.open()
        val origin = f.controller.state.document
        runImmediate { f.controller.navigatePhysical(true) }
        assertEquals(ForumFailureKind.CAPPED, f.controller.state.failure!!.kind)
        assertEquals(origin, f.controller.state.document)
        assertEquals(ForumReadingUnit.Physical(1, "page-1"), f.controller.state.unit)
        assertEquals(listOf(ForumPageTarget.PhysicalPage(2)), f.source.requests)
    }

    @Test fun discussionGapTraversalHonorsDeadlineAndCancellationBeforeContinuation() {
        var time = 0L
        val deadline = Fixture(nanoTime = { time })
        val gap = deadline.pages.getValue(2)
        deadline.pages[2] = gap.copy(document = gap.document.copy(blocks = gap.document.blocks.drop(1)))
        deadline.open()
        val origin = deadline.controller.state.document
        deadline.source.beforeReturn = { time = 120_000_000_000L }
        runImmediate { deadline.controller.navigatePhysical(true) }
        assertEquals(ForumFailureKind.CAPPED, deadline.controller.state.failure!!.kind)
        assertEquals(origin, deadline.controller.state.document)
        assertEquals(listOf(ForumPageTarget.PhysicalPage(2)), deadline.source.requests)

        val cancelled = Fixture(); cancelled.open(); cancelled.source.pauseNext = true
        val pending = start { cancelled.controller.navigatePhysical(true) }
        cancelled.controller.cancel()
        val kept = cancelled.controller.state.document
        cancelled.source.pending!!.resume(cancelled.pages.getValue(2).copy(document = gap.document))
        assertTrue(pending.finished)
        assertEquals(kept, cancelled.controller.state.document)
        assertFalse(cancelled.controller.state.loading)
        assertEquals(listOf(ForumPageTarget.PhysicalPage(2)), cancelled.source.requests)
    }

    @Test fun explicitSemanticContinueResolvesSavedTailWithoutConfirmation() {
        val f = Fixture(); f.open()
        runImmediate { f.controller.loadPhysical(physicalPage = 3) }
        runImmediate { f.controller.selectTrailingReplies() }
        val tail = f.controller.state.document!!
        val saved = ReaderDocumentSession(tail, null, ReaderPresentation.DUAL_PAGE).navigateToBlock(0, 4).locator
        val fresh = f.newController()
        runImmediate { fresh.loadPhysical(physicalPage = 1, offlineOnly = true) }
        val origin = fresh.state.document
        val reads = f.source.requests.size
        runImmediate { fresh.resume(saved, offlineOnly = true) }
        assertEquals(reads, f.source.requests.size)
        assertEquals(saved.blockId, fresh.state.locator!!.blockId)
        assertEquals(saved.characterOffset, fresh.state.locator!!.characterOffset)
        assertEquals(LocatorPrecision.EXACT, ReaderDocumentSession(fresh.state.document!!, fresh.state.locator, ReaderPresentation.PAGED).position.precision)
        assertFalse(fresh.state.tailResumePending)
    }

    @Test fun degradedResumeRoundTripsEvidencedPhysicalOwnerAndTailUnits() {
        val f = Fixture(); f.open(); f.build()
        fun capture(index: Int) = ReaderDocumentSession(requireNotNull(f.controller.state.document), null, ReaderPresentation.SCROLL)
            .navigateToBlock(index, 5, exact = false).locator
        runImmediate { f.controller.loadPhysical(physicalPage = 2) }
        val physical = capture(0)
        f.controller.observeDisplayed(f.controller.state.document!!, physical, LocatorPrecision.DEGRADED)
        runImmediate { f.controller.resume(physical) }
        assertNull(f.controller.state.failure) // Displayed same-unit fallback is not an exact mode transform.
        runImmediate { f.controller.selectOwner("a") }
        val owner = capture(1)
        runImmediate { f.controller.selectTrailingReplies() }
        val tail = capture(0)

        for ((saved, expectedPage) in listOf(physical to 2, owner to null, tail to 3)) {
            val reads = f.source.requests.size
            val restored = f.newController()
            runImmediate { restored.loadPhysical(offlineOnly = true); restored.restoreCatalogue() }
            var progress = if (expectedPage == 2) saved.copy(blockId = null) else saved
            repeat(2) {
                runImmediate { restored.resume(progress, offlineOnly = true) }
                val state = restored.state
                assertNull(state.failure)
                assertTrue(state.resumedFrom === progress)
                when (expectedPage) {
                    2 -> assertEquals(2, (state.unit as ForumReadingUnit.Physical).page)
                    3 -> assertEquals(3, (state.unit as ForumReadingUnit.TrailingReplies).page)
                    else -> assertEquals("a", (state.unit as ForumReadingUnit.OwnerChapter).entryId)
                }
                val session = ReaderDocumentSession(requireNotNull(state.document), state.locator, ReaderPresentation.PAGED)
                assertEquals(LocatorPrecision.DEGRADED, session.position.precision)
                assertEquals(saved.blockId, session.position.locator.blockId)
                assertEquals(5, session.position.characterOffset)
                progress = session.capture()
            }
            assertEquals(reads, f.source.requests.size)
        }
    }

    @Test fun degradedResumeDoesNotGuessAnotherUnitAndStaleExactStillFails() {
        val f = Fixture(); f.open(); f.build()
        runImmediate { f.controller.loadPhysical(physicalPage = 2) }
        val physical = ReaderDocumentSession(f.controller.state.document!!, null, ReaderPresentation.SCROLL).navigateToBlock(0, 5).locator
        runImmediate { f.controller.selectOwner("a") }
        val owner = ReaderDocumentSession(f.controller.state.document!!, null, ReaderPresentation.SCROLL).navigateToBlock(0, 5).locator
        runImmediate { f.controller.selectTrailingReplies() }
        val tail = ReaderDocumentSession(f.controller.state.document!!, null, ReaderPresentation.SCROLL).navigateToBlock(0, 5).locator
        val fresh = f.newController()
        runImmediate { fresh.loadPhysical(offlineOnly = true); fresh.restoreCatalogue() }
        val origin = fresh.state.document
        val generation = fresh.state.documentGeneration
        val badDigest = "0".repeat(64)
        for (invalid in listOf(
            physical.copy(document = physical.document.copy(contentId = "physical-1"), textAnchorDigest = null),
            physical.copy(document = physical.document.copy(contentId = "unknown-unit"), textAnchorDigest = null),
            owner.copy(blockId = "start-b", textAnchorDigest = null),
            tail.copy(blockId = null, textAnchorDigest = null, characterOffset = null),
            tail.copy(blockId = "start-b", textAnchorDigest = null),
            physical.copy(textAnchorDigest = badDigest), owner.copy(textAnchorDigest = badDigest), tail.copy(textAnchorDigest = badDigest),
        )) {
            val reads = f.source.requests.size
            runImmediate { fresh.resume(invalid, offlineOnly = true) }
            assertNotNull(fresh.state.failure)
            assertEquals(origin, fresh.state.document)
            assertEquals(generation, fresh.state.documentGeneration)
            assertNull(fresh.state.resumedFrom)
            assertEquals(reads, f.source.requests.size)
        }

        runImmediate { f.controller.loadPhysical(physicalPage = 2) }
        f.controller.observeDisplayed(f.controller.state.document!!, physical, LocatorPrecision.EXACT)
        val mounted = f.controller.state
        runImmediate { f.controller.resume(physical.copy(textAnchorDigest = badDigest)) }
        assertEquals("resume-content-transform", f.controller.state.failure?.reason)
        assertEquals(mounted.document, f.controller.state.document)
        assertEquals(mounted.documentGeneration, f.controller.state.documentGeneration)
        assertNull(f.controller.state.resumedFrom)

        val waiting = Fixture(); waiting.open()
        val before = waiting.controller.state
        waiting.source.pauseNext = true
        val pending = start { waiting.controller.resume(physical.copy(textAnchorDigest = null)) }
        assertFalse(pending.finished)
        waiting.controller.cancel()
        requireNotNull(waiting.source.pending).resume(waiting.pages.getValue(2))
        assertTrue(pending.finished)
        assertEquals(before.document, waiting.controller.state.document)
        assertEquals(before.documentGeneration, waiting.controller.state.documentGeneration)
        assertNull(waiting.controller.state.resumedFrom)
    }

    @Test fun adjacentPrefetchIsMemoryOnlyAndForwardNavigationConsumesItWithoutAnotherRequest() {
        val f = Fixture(); f.open()
        val originDocument = requireNotNull(f.controller.state.document)
        val originLocator = ReaderDocumentSession(originDocument, null, ReaderPresentation.SCROLL).navigateToBlock(1, 3).locator
        f.controller.observeDisplayed(originDocument, originLocator, LocatorPrecision.EXACT)
        val before = f.controller.state
        val stored = f.store.pages.toMap()
        f.source.pauseNext = true
        val preload = start { f.controller.prefetchAdjacent() }
        val heldPage = requireNotNull(f.source.pending)
        assertFalse(preload.finished)
        assertTrue(before === f.controller.state)
        val foreground = start { f.controller.navigatePhysical(true) }
        f.controller.cancelPrefetch() // Route cleanup cannot cancel the foreground-owned read.
        assertFalse(foreground.finished)
        assertTrue(f.controller.state.loading)
        assertEquals(before.unit, f.controller.state.unit)
        assertEquals(before.document, f.controller.state.document)
        assertEquals(before.locator, f.controller.state.locator)
        assertEquals(stored, f.store.pages)
        assertEquals(listOf(ForumPageTarget.PhysicalPage(2)), f.source.requests)

        heldPage.resume(f.pages.getValue(2))
        assertTrue(preload.finished)
        assertNull(preload.failure)
        assertTrue(foreground.finished)
        assertNull(foreground.failure)
        assertEquals(listOf(ForumPageTarget.PhysicalPage(2)), f.source.requests)
        assertEquals(1, f.source.boundaryRequests)
        assertEquals(ForumReadingUnit.Physical(2, "page-2"), f.controller.state.unit)
        val document = requireNotNull(f.controller.state.document)
        val expected = f.pages.getValue(2).document
        assertEquals(expected.identity, document.identity)
        assertEquals(expected.blocks.take(1), document.blocks) // The reply is not part of the story projection.
        assertNull(f.controller.state.locator) // Forward navigation leaves the surface at its default start.
        val start = ReaderDocumentSession(document, f.controller.state.locator, ReaderPresentation.SCROLL).position
        assertEquals(expected.identity, start.locator.document)
        assertEquals("middle-a", start.locator.blockId)
        assertEquals(0, start.blockIndex)
        assertEquals(0, start.characterOffset)
        assertEquals(f.pages.getValue(2), f.store.pages[f.lease to 2])
        assertNull(f.controller.state.failure)
    }

    @Test fun ownerAdjacentPrefetchReusesAcceptedSpanWithoutWritesOrSelectionChanges() {
        val f = Fixture()
        // Authored order remains B, A; chronological preloading must still advance A -> B.
        f.open(); f.build()
        runImmediate { f.controller.selectOwner("a") }
        f.source.requests.clear()
        val before = f.controller.state
        val spans = f.store.spans.toMap()
        runImmediate { f.controller.prefetchAdjacent() }
        assertTrue(before === f.controller.state)
        assertEquals(spans, f.store.spans)
        runImmediate { f.controller.navigateOwner(true) }
        assertEquals("b", (f.controller.state.unit as ForumReadingUnit.OwnerChapter).entryId)
        assertTrue(f.source.requests.isEmpty())
        val selected = f.controller.state.unit as ForumReadingUnit.OwnerChapter
        assertEquals(selected.span, f.store.spans[Triple(f.lease, selected.span.catalogueFingerprint, "b")])
    }

    @Test fun explicitPhysicalDownloadConsumesPrefetchedPageAndPersistsCompleteEvidence() {
        val f = Fixture(); f.open()
        runImmediate { f.controller.prefetchAdjacent() }
        assertFalse(f.store.pages.containsKey(f.lease to 2))
        var complete = false
        runImmediate { complete = f.controller.cachePhysical("page-2") }
        assertTrue(complete)
        assertNull(f.controller.state.failure)
        assertEquals(f.pages.getValue(2), f.store.pages[f.lease to 2])
        assertEquals(listOf(ForumPageTarget.PhysicalPage(2)), f.source.requests)
    }

    @Test fun explicitOwnerDownloadConsumesPrefetchedSpanAndKeepsNormalCacheCompletion() {
        val f = Fixture()
        // Downloads consume the chronological successor without rewriting authored order.
        f.open(); f.build()
        runImmediate { f.controller.selectOwner("a"); f.controller.prefetchAdjacent() }
        f.source.requests.clear()
        runImmediate { f.controller.cacheOwnerChapter("b") }
        assertNull(f.controller.state.failure)
        assertEquals(setOf("b"), f.controller.state.cachedOwnerEntries)
        assertTrue(f.source.requests.isEmpty())
        assertTrue(f.store.spans.keys.any { it.third == "b" })
    }

    @Test fun adjacentPrefetchNeverCrossesStoryBoundaryButExplicitNavigationEntersTail() {
        val f = Fixture()
        f.source.boundary = ForumStoryBoundary(f.lease, "start-a", 1, ForumStoryBoundaryKind.EXPLICIT_END)
        f.open()
        val before = f.controller.state
        assertTrue(before.storyEnded)
        runImmediate { f.controller.prefetchAdjacent() }
        assertTrue(before === f.controller.state)
        assertTrue(f.source.requests.isEmpty())
        runImmediate { f.controller.navigatePhysical(true) }
        assertTrue(f.source.requests.isEmpty())
        assertTrue(f.controller.state.unit is ForumReadingUnit.TrailingReplies)
        val offered = f.controller.state
        runImmediate { f.controller.prefetchAdjacent() }
        assertTrue(offered === f.controller.state)
        assertTrue(f.source.requests.isEmpty())
    }

    @Test fun adjacentPrefetchDoesNotResolveAnUnknownStoryBoundary() {
        val f = Fixture(); f.cacheRootPageWithoutBoundary()
        val offline = f.newController()
        runImmediate { offline.loadPhysical(offlineOnly = true) }
        val before = offline.state
        val boundaryReads = f.source.boundaryRequests
        runImmediate { offline.prefetchAdjacent() }
        assertTrue(before === offline.state)
        assertEquals(boundaryReads, f.source.boundaryRequests)
        assertTrue(f.source.requests.isEmpty())
    }

    @Test fun adjacentPrefetchIsDisabledForExplicitOfflineRequestsAndOfflineMountedDocuments() {
        val f = Fixture(); f.open()
        val before = f.controller.state
        runImmediate { f.controller.prefetchAdjacent(offlineOnly = true) }
        assertTrue(before === f.controller.state)
        val offline = f.newController()
        runImmediate { offline.loadPhysical(offlineOnly = true) }
        assertNull(offline.state.failure)
        val mounted = offline.state
        runImmediate { offline.prefetchAdjacent() }
        assertTrue(mounted === offline.state)
        assertTrue(f.source.requests.isEmpty())
    }

    @Test fun adjacentPrefetchFailuresStaySilentAndForegroundRetainsTypedRecovery() {
        for (code in listOf(SourceErrorCode.NETWORK_OFFLINE, SourceErrorCode.VERIFICATION_REQUIRED)) {
            val f = Fixture(); f.open()
            val before = f.controller.state
            val rejected = SourceException(code, SourceDiagnostic("prefetch-test", "forum-reader", "source-read"))
            f.source.failure = rejected
            runImmediate { f.controller.prefetchAdjacent() }
            assertTrue(before === f.controller.state)
            assertNull(f.controller.state.failure)
            assertFalse(f.store.pages.containsKey(f.lease to 2))
            runImmediate { f.controller.navigatePhysical(true) }
            assertEquals(listOf(ForumPageTarget.PhysicalPage(2), ForumPageTarget.PhysicalPage(2)), f.source.requests)
            assertEquals(rejected, f.controller.state.failure!!.sourceFailure)
            assertEquals(before.document, f.controller.state.document)
        }
    }

    @Test fun rejectedSpanWithAlreadySavedPagesDoesNotTrapNextOnItsRetiredAcquisition() {
        val f = Fixture(); f.open(); f.build()
        runImmediate { f.controller.selectOwner("a"); f.controller.prefetchAdjacent() }
        val origin = f.controller.state.document
        f.store.rejectSpanAcquisition = true
        val rejected = start { f.controller.navigateOwner(true) }
        assertTrue(rejected.failure is CancellationException)
        assertEquals(origin, f.controller.state.document)
        runImmediate { f.controller.navigateOwner(true) }
        val span = (f.controller.state.unit as ForumReadingUnit.OwnerChapter).span
        assertEquals("b", span.entryId)
        assertEquals(span, f.store.spans[Triple(f.lease, span.catalogueFingerprint, "b")])
    }

    @Test fun cancellingChapterResolutionPreservesExactPhysicalAdoption() {
        val f = Fixture(verifierVersion = 3); f.open(); f.build()
        val physical = requireNotNull(f.controller.state.document)
        val locator = ReaderDocumentSession(physical, null, ReaderPresentation.SCROLL).navigateToBlock(1, 2).locator
        f.controller.observeDisplayed(physical, locator, LocatorPrecision.EXACT)
        assertTrue(f.controller.state.adoptionAvailable)
        f.source.pauseNext = true
        val pending = start { f.controller.offerAdoption() }
        requireNotNull(f.source.pending).resumeWith(Result.failure(CancellationException("Reader cancelled")))
        assertTrue(pending.failure is CancellationException)
        assertTrue(f.controller.state.adoptionAvailable)
        runImmediate { f.controller.offerAdoption() }
        assertTrue(f.controller.confirmAdoption(requireNotNull(f.controller.state.adoptionOffer)))
        assertEquals(locator.blockId, f.controller.state.locator?.blockId)
        assertEquals(locator.characterOffset, f.controller.state.locator?.characterOffset)
    }

    @Test fun unchangedDownloadDoesNotRemoveAdoptionFromMountedPhysicalPage() {
        val f = Fixture(verifierVersion = 3); f.open(); f.build()
        runImmediate { f.controller.loadPhysical(physicalPage = 3) }
        val physical = requireNotNull(f.controller.state.document)
        val locator = ReaderDocumentSession(physical, null, ReaderPresentation.SCROLL).navigateToBlock(0, 2).locator
        f.controller.observeDisplayed(physical, locator, LocatorPrecision.EXACT)
        assertTrue(f.controller.state.adoptionAvailable)
        f.store.beforeWrite = { if (it == null) throw ForumCacheReplaced() }
        assertTrue(start { f.controller.offerAdoption() }.failure is ForumCacheReplaced)
        assertTrue(f.controller.state.adoptionAvailable)
        f.store.beforeWrite = null
        runImmediate { f.controller.offerAdoption() }
        assertTrue(f.controller.confirmAdoption(requireNotNull(f.controller.state.adoptionOffer)))
        assertEquals(locator.blockId, f.controller.state.locator?.blockId)
        assertEquals(locator.characterOffset, f.controller.state.locator?.characterOffset)
    }

    @Test fun replacementBeforeSpanPublicationAdvancesTheEndingOnRetryAndOffline() {
        val f = Fixture(verifierVersion = 3); f.open(); f.build()
        runImmediate { f.controller.selectOwner("a"); f.controller.prefetchAdjacent() }
        val origin = f.controller.state.document
        f.store.beforeWrite = { page ->
            if (page == null) {
                f.store.beforeWrite = null
                val previous = f.store.pages.getValue(f.lease to 3)
                val last = ReaderBlock.Post("end", "end", "owner", blocks = listOf(ReaderBlock.Paragraph("final", "New ending")))
                f.store.pages[f.lease to 3] = previous.copy(document = previous.document.copy(blocks = previous.document.blocks + last),
                    postOrder = requireNotNull(previous.postOrder) + last.postId)
                f.store.boundaries[f.lease] = ForumStoryBoundary(f.lease, last.postId, 3, ForumStoryBoundaryKind.LAST_OWNER)
                throw ForumCacheReplaced()
            }
        }
        assertTrue(start { f.controller.navigateOwner(true) }.failure is ForumCacheReplaced)
        assertEquals(origin, f.controller.state.document)
        runImmediate { f.controller.navigateOwner(true) }
        val span = (f.controller.state.unit as ForumReadingUnit.OwnerChapter).span
        assertEquals(listOf("start-b", "end"), span.orderedOwnerPids)
        val offline = f.newController()
        runImmediate { offline.restoreCatalogue(); offline.selectOwner("b", offlineOnly = true) }
        assertEquals(span, (offline.state.unit as ForumReadingUnit.OwnerChapter).span)
    }

    @Test fun oneRetryAfterRejectedOwnerPreloadUsesAllNewlyDownloadedPages() = retryOwnerAfterReplacement(2)
    @Test fun replacingPersistedPrefetchBeforeThirdPageRejectsOldSecondPageOnRetry() = retryOwnerAfterReplacement(3)
    @Test fun replacingPersistedPrefetchBeforeSpanRejectsOldSecondPageOnRetry() = retryOwnerAfterReplacement(null)

    private fun retryOwnerAfterReplacement(rejectAt: Int?) {
        for (inFlight in listOf(false, true)) {
            retryOwnerAfterReplacement(rejectAt, inFlight, retainedSecond = false)
            if (rejectAt != 2) retryOwnerAfterReplacement(rejectAt, inFlight, retainedSecond = true)
        }
    }

    private fun retryOwnerAfterReplacement(rejectAt: Int?, inFlight: Boolean, retainedSecond: Boolean) {
        val f = Fixture(ForumReaderLimits(posts = 7), verifierVersion = 3)
        f.pages[1] = f.pages.getValue(1).copy(candidates = listOf(
            ForumCatalogueCandidate("a", "First", "directory", "directory", 0, "start-a"),
            ForumCatalogueCandidate("b", "Remaining", "start-a", "directory", 1)))
        f.open(); f.build()
        if (retainedSecond) runImmediate { f.controller.loadPhysical(physicalPage = 2) }
        runImmediate { f.controller.selectOwner("a") }
        f.source.pauseNext = inFlight
        val preload = start { f.controller.prefetchAdjacent() }
        val origin = f.controller.state.document
        f.store.beforeWrite = { page ->
            if (page == rejectAt) {
                f.store.beforeWrite = null
                if (rejectAt != 2) assertEquals(f.pages.getValue(2), f.store.pages[f.lease to 2])
                for (number in 2..if (rejectAt == 2) 3 else 2) {
                    val previous = f.pages.getValue(number)
                    val owner = previous.document.blocks.first() as ReaderBlock.Post
                    val updated = owner.copy(blocks = listOf(ReaderBlock.Paragraph("new-$number", "New page $number")))
                    f.store.pages[f.lease to number] = previous.copy(document = previous.document.copy(
                        blocks = listOf(updated) + previous.document.blocks.drop(1)))
                }
                throw ForumCacheReplaced()
            }
        }
        val rejected = start { f.controller.navigateOwner(true) }
        if (inFlight) requireNotNull(f.source.pending).resume(f.pages.getValue(if (retainedSecond) 3 else 2))
        assertTrue(preload.finished)
        assertNull(preload.failure)
        assertTrue(rejected.failure is CancellationException)
        assertEquals(origin, f.controller.state.document)
        runImmediate { f.controller.navigateOwner(true) }
        val span = (f.controller.state.unit as ForumReadingUnit.OwnerChapter).span
        assertEquals("b", span.entryId)
        assertEquals(listOf("New page 2", if (rejectAt == 2) "New page 3" else "Final chapter body"), span.document.blocks.takeLast(2).map {
            ((it as ReaderBlock.Post).blocks.single() as ReaderBlock.Paragraph).text
        })
        val offline = f.newController()
        runImmediate { offline.restoreCatalogue(); offline.selectOwner("b", offlineOnly = true) }
        assertEquals(span, (offline.state.unit as ForumReadingUnit.OwnerChapter).span)
    }

    @Test fun rejectedPrefetchCannotReplaceTheDownloadedPageOnNextOrRetry() {
        for (inFlight in listOf(false, true)) {
            val f = Fixture(); f.open()
            val stale = f.pages.getValue(2)
            val fresh = stale.copy(document = stale.document.copy(title = "New download"))
            f.source.pauseNext = inFlight
            val preload = start { f.controller.prefetchAdjacent() }
            f.store.pages[f.lease to 2] = fresh
            f.store.rejectPageWrite = true
            val next = start { f.controller.navigatePhysical(true) }
            if (inFlight) requireNotNull(f.source.pending).resume(stale)
            assertTrue(preload.finished)
            assertTrue(next.failure is CancellationException)
            runImmediate { f.controller.navigatePhysical(true) }
            assertEquals("New download", f.controller.state.document?.title)
            assertEquals(fresh, f.store.pages[f.lease to 2])
            assertEquals(listOf(ForumPageTarget.PhysicalPage(2)), f.source.requests)
        }
    }

    @Test fun claimedPhysicalPrefetchCannotRenewRevokedReadBeforeExplicitRetry() {
        val f = Fixture(); f.open()
        val originDocument = requireNotNull(f.controller.state.document)
        val originLocator = ReaderDocumentSession(originDocument, null, ReaderPresentation.SCROLL).navigateToBlock(1, 3).locator
        f.controller.observeDisplayed(originDocument, originLocator, LocatorPrecision.EXACT)
        val origin = f.controller.state
        val target = ForumPageTarget.PhysicalPage(2)
        f.source.pauseNext = true
        val preload = start { f.controller.prefetchAdjacent() }
        val heldPage = requireNotNull(f.source.pending)
        val captures = f.source.operationCaptures
        val foreground = start { f.controller.navigatePhysical(true) }
        assertFalse(preload.finished)
        assertFalse(foreground.finished)
        assertEquals(listOf(target), f.source.requests)

        // The installed book lease remains valid, but the captured read cannot cross this option ABA.
        f.source.setEnabled(false); f.source.setEnabled(true)
        assertTrue(f.source.isCurrent(f.lease))
        heldPage.resume(f.pages.getValue(2))

        assertTrue(preload.finished)
        assertTrue(preload.failure is CancellationException)
        assertTrue(foreground.finished)
        assertTrue(foreground.failure is CancellationException)
        assertEquals(captures, f.source.operationCaptures)
        assertEquals(listOf(target), f.source.requests)
        assertFalse(f.controller.state.loading)
        assertNull(f.controller.state.failure)
        assertEquals(origin.documentGeneration, f.controller.state.documentGeneration)
        assertEquals(originDocument, f.controller.state.document)
        assertEquals(originLocator, f.controller.state.locator)
        assertEquals(LocatorPrecision.EXACT, f.controller.state.locationPrecision)
        assertFalse(f.store.pages.containsKey(f.lease to 2))

        runImmediate { f.controller.navigatePhysical(true) }
        assertEquals(captures + 1, f.source.operationCaptures)
        assertEquals(listOf(target, target), f.source.requests)
        assertEquals(ForumReadingUnit.Physical(2, "page-2"), f.controller.state.unit)
        assertNull(f.controller.state.failure)
    }

    @Test fun cancellingForegroundJobRetiresClaimedPhysicalPrefetchBeforeLateResult() = runBlocking {
        val f = Fixture(); f.open()
        val origin = f.controller.state
        val target = ForumPageTarget.PhysicalPage(2)
        f.source.pauseNext = true
        val preload = launch(start = CoroutineStart.UNDISPATCHED) { f.controller.prefetchAdjacent() }
        val heldPage = requireNotNull(f.source.pending)
        try {
            val foreground = launch(start = CoroutineStart.UNDISPATCHED) { f.controller.navigatePhysical(true) }
            assertTrue(f.controller.state.loading)
            withTimeout(5_000) { foreground.cancelAndJoin() }
            assertTrue(preload.isCancelled)
            assertFalse(f.controller.state.loading)
            assertEquals(listOf(target), f.source.requests)
        } finally {
            heldPage.resume(f.pages.getValue(2))
        }
        withTimeout(5_000) { preload.join() }
        assertEquals(origin.documentGeneration, f.controller.state.documentGeneration)
        assertEquals(origin.document, f.controller.state.document)
        assertEquals(origin.locator, f.controller.state.locator)
        assertEquals(listOf(target), f.source.requests)
        assertFalse(f.store.pages.containsKey(f.lease to 2))
        assertNull(f.controller.state.failure)
    }

    @Test fun foregroundNavigationDiscardsLateAdjacentPrefetchInsteadOfCachingIt() {
        val f = Fixture(); f.open(); f.source.pauseNext = true
        val preload = start { f.controller.prefetchAdjacent() }
        val heldPage = requireNotNull(f.source.pending)
        assertFalse(preload.finished)
        runImmediate { f.controller.prefetchAdjacent() } // Only one speculative operation can be in flight.
        runImmediate { f.controller.loadPhysical(physicalPage = 3) }
        val mounted = f.controller.state
        assertEquals(ForumReadingUnit.Physical(3, "page-3"), mounted.unit)
        assertEquals(f.pages.getValue(3).document.identity, mounted.document?.identity)
        assertEquals(listOf(ForumPageTarget.PhysicalPage(2), ForumPageTarget.PhysicalPage(3)), f.source.requests)
        heldPage.resume(f.pages.getValue(2))
        assertTrue(preload.finished)
        assertTrue(preload.failure is java.util.concurrent.CancellationException)
        assertTrue(mounted === f.controller.state)
        assertFalse(f.store.pages.containsKey(f.lease to 2))
        runImmediate { f.controller.loadPhysical(physicalPage = 2) }
        assertEquals(2, f.source.requests.count { it == ForumPageTarget.PhysicalPage(2) })
    }

    @Test fun closeAndLeaseRetirementDiscardLateAdjacentPrefetchWithoutPublishingFailure() {
        for (close in listOf(false, true)) {
            val f = Fixture(); f.open(); f.source.pauseNext = true
            val preload = start { f.controller.prefetchAdjacent() }
            assertFalse(preload.finished)
            if (close) f.controller.close() else f.source.current = false
            val before = f.controller.state
            f.source.pending!!.resume(f.pages.getValue(2))
            assertTrue(preload.finished)
            assertTrue(preload.failure is java.util.concurrent.CancellationException)
            assertTrue(before === f.controller.state)
            assertNull(f.controller.state.failure)
            assertFalse(f.store.pages.containsKey(f.lease to 2))
            if (!close) {
                f.source.current = true
                runImmediate { f.controller.navigatePhysical(true) }
                assertEquals(2, f.source.requests.count { it == ForumPageTarget.PhysicalPage(2) })
            }
        }
    }

    @Test fun explicitPreloadCancellationFenceDiscardsNonCooperativeLateSourceResult() {
        val f = Fixture(); f.open(); f.source.pauseNext = true
        var current = true
        val before = f.controller.state
        val preload = start { f.controller.prefetchAdjacent(isCurrent = { current }) }
        current = false
        f.source.pending!!.resume(f.pages.getValue(2))
        assertTrue(preload.finished)
        assertTrue(preload.failure is java.util.concurrent.CancellationException)
        assertTrue(before === f.controller.state)
        runImmediate { f.controller.navigatePhysical(true) }
        assertEquals(2, f.source.requests.count { it == ForumPageTarget.PhysicalPage(2) })
    }

    @Test fun interveningCatalogueStartBeforeExpectedDelimiterFailsStale() {
        val f = Fixture(verifierVersion = 3)
        fun p(pid: String, text: String) = ReaderBlock.Post(pid, pid, authorId = "owner",
            blocks = listOf(ReaderBlock.Paragraph("$pid-body", text)))
        val candidates = listOf(
            ForumCatalogueCandidate("a", "Chapter A", "10", "directory", 0, "20"),
            ForumCatalogueCandidate("b", "Chapter B", "20", "directory", 1, "30"),
            ForumCatalogueCandidate("c", "Chapter C", "30", "directory", 2),
        )
        val page1 = f.pages.getValue(1)
        f.pages[1] = page1.copy(
            candidates = candidates,
            catalogueSource = ForumCatalogueSource(ForumCatalogueSourceKind.FIRST, "directory", "owner", 0, 1),
        )
        val posts2 = listOf(p("10", "Chapter A"), p("30", "Chapter C"), p("20", "Chapter B"))
        val page2 = f.pages.getValue(2)
        f.pages[2] = page2.copy(
            nextPhysicalPage = null,
            threadEnd = true,
            document = page2.document.copy(blocks = posts2),
            postOrder = posts2.map { it.postId },
        )
        f.open(); f.build()
        runImmediate { f.controller.selectOwner("a") }
        assertEquals(ForumFailureKind.STALE, f.controller.state.failure?.kind)
        assertEquals("story-delimiter-shifted", f.controller.state.failure?.reason)
    }

    private inner class Fixture(limits: ForumReaderLimits = ForumReaderLimits(), nanoTime: () -> Long = System::nanoTime,
        verifierVersion: Int = 1) {
        val book = BookIdentity.Remote("org.tsuyomi.fixture", "originating-book-65")
        val lease = ForumSourceLease(book, "thread-65", "package-1", "grant-1", "credentials-1", "a".repeat(64), "navigation-1", "owner", verifierVersion)
        val navigation = ForumThreadNavigation(book, lease.threadId, lease.navigationRevision, listOf(
            ForumNavigationEntry("page-1", "Physical 1", "physical-1", 1, 0, ForumSelectionRole.CANONICAL),
            ForumNavigationEntry("alias-a", "Direct chapter A post", "physical-1", 1, 1, ForumSelectionRole.ALIAS, "start-a"),
            ForumNavigationEntry("page-2", "Physical 2", "physical-2", 2, 2, ForumSelectionRole.CANONICAL),
            ForumNavigationEntry("page-3", "Physical 3", "physical-3", 3, 3, ForumSelectionRole.CANONICAL),
        ))
        val candidates = listOf(ForumCatalogueCandidate("b", "Chapter B", "start-b", "directory", 0),
            ForumCatalogueCandidate("a", "Chapter A", "start-a", "directory", 1, "start-b"))
        val pages = linkedMapOf(
            1 to page(1, listOf(post("directory", "owner", "Authored directory"),
                ReaderBlock.Post("start-a", "start-a", "owner", "Owner", blocks = listOf(
                    ReaderBlock.Paragraph("a-text", "First chapter body"), ReaderBlock.Quote("a-quote", "Quoted body", attribution = "quote-author"),
                    ReaderBlock.Image("a-image", ReaderResourceRef.RemoteHttps("https://forum.example/a.png")))),
                post("reply-a", "reply-author", "Complete reply"))),
            2 to page(2, listOf(post("middle-a", "owner", "Continued owner body"), post("reply-middle", "reply-author", "Another reply"))),
            3 to page(3, listOf(post("start-b", "owner", "Final chapter body"), post("reply-b", "reply-author", "Final reply"))),
        )
        val source = MemorySource(lease, pages, limits)
        val store = MemoryStore()
        val controller = ForumReaderController(lease, source, store, {}, limits, nanoTime)
        fun open() = runImmediate { controller.loadInitial(pages.getValue(1), source.captureOperation()) }
        fun build() = runImmediate { controller.buildCatalogue() }
        fun newController() = ForumReaderController(lease, source, store, {})
        fun cacheRootPageWithoutBoundary() {
            val first = pages.getValue(1)
            val root = (first.document.blocks.first() as ReaderBlock.Post).copy(floor = 1)
            pages[1] = first.copy(document = first.document.copy(blocks = listOf(root) + first.document.blocks.drop(1)))
            store.pages[lease to 1] = pages.getValue(1)
        }
        private fun page(number: Int, posts: List<ReaderBlock>): ForumPageResult = ForumPageResult(
            book, lease.threadId, number, lease.ownerId, true, if (number < 3) number + 1 else null, number == 3,
            ReaderDocument(DocumentIdentity(book, "physical-$number", "revision-$number"), "Thread", posts, kind = ReaderDocumentKind.THREAD_PAGE),
            navigation, emptyList(), if (number == 1) candidates else emptyList(), true, null, ForumCoverEvidence.Absent, 1000,
            catalogueBoundariesAvailable = true,
            postOrder = posts.map { (it as ReaderBlock.Post).postId }.takeIf { lease.verifierVersion == 3 },
        )
        private fun post(pid: String, author: String, text: String) = ReaderBlock.Post(pid, pid, authorId = author,
            blocks = listOf(ReaderBlock.Paragraph("$pid-body", text)))
    }

    private class MemorySource(val lease: ForumSourceLease, val pages: MutableMap<Int, ForumPageResult>,
        override val limits: ForumReaderLimits) : ForumReaderSource {
        override var capabilities = ForumReaderCapabilities(ownerMode = true, repliesMode = true, ownerCatalogue = true)
        var current = true
        private var enabled = true
        private var optionRevision = 0L
        fun setEnabled(value: Boolean) {
            if (enabled != value) { enabled = value; optionRevision++ }
        }
        private inner class CapturedOperation(val revision: Long) : ForumReaderOperation {
            var networkUsed = false
            private fun admitCurrent() {
                if (!current || networkUsed && (!enabled || revision != optionRevision))
                    throw java.util.concurrent.CancellationException("source-disabled")
            }
            override suspend fun admit() = admitCurrent()
            override suspend fun admitNetwork() { networkUsed = true; admit() }
            override suspend fun commit(action: suspend () -> Unit) { admit(); action() }
            override fun publish(action: () -> Unit) { admitCurrent(); action() }
        }
        var operationCaptures = 0
            private set
        override suspend fun captureOperation(): ForumReaderOperation {
            operationCaptures++
            return CapturedOperation(optionRevision)
        }
        private suspend fun admitNetwork(operation: ForumReaderOperation) {
            val captured = operation as CapturedOperation
            captured.admitNetwork()
        }
        var failure: Exception? = null
        var pauseNext = false
        var pending: Continuation<ForumPageResult>? = null
        var beforeReturn: (() -> Unit)? = null
        val requests = mutableListOf<ForumPageTarget>()
        val remainingBudgets = mutableListOf<Long>()
        var boundary: ForumStoryBoundary? = ForumStoryBoundary(lease, "start-b", 3, ForumStoryBoundaryKind.LAST_OWNER)
        var boundaryRequests = 0
        var boundaryFailure: Exception? = null
        var pauseBoundary = false
        var pendingBoundary: Continuation<ForumStoryBoundary?>? = null
        var beforeBoundaryReturn: (() -> Unit)? = null
        val resolvedPids = mutableListOf<String>()
        override suspend fun resolveStoryBoundary(lease: ForumSourceLease, remainingMillis: Long, operation: ForumReaderOperation,
            admittedPostPage: suspend (String) -> Int?): ForumStoryBoundary? {
            admitNetwork(operation)
            check(isCurrent(lease)); boundaryRequests++
            boundaryFailure?.let { throw it }
            if (pauseBoundary) {
                pauseBoundary = false
                return suspendCoroutine { pendingBoundary = it }
            }
            beforeBoundaryReturn?.invoke()
            return boundary
        }
        override suspend fun resolvePostPage(pid: String, remainingMillis: Long, operation: ForumReaderOperation): Int {
            admitNetwork(operation)
            resolvedPids += pid
            return pages.values.first { page -> page.document.blocks.any { (it as ReaderBlock.Post).postId == pid } }.physicalPage
        }
        override fun isCurrent(lease: ForumSourceLease) = current && this.lease == lease
        override fun isMediaGranted(url: String, purpose: org.tsuyomi.shared.sourcecontract.MediaPurpose) = url.startsWith("https://forum.example/")
        override suspend fun load(target: ForumPageTarget, offlineOnly: Boolean, remainingMillis: Long, operation: ForumReaderOperation): ForumPageResult {
            admitNetwork(operation)
            check(!offlineOnly)
            check(remainingMillis in 1..limits.deadlineMillis)
            remainingBudgets += remainingMillis
            requests += target
            failure?.let { throw it }
            if (pauseNext) {
                pauseNext = false
                return suspendCoroutine { pending = it }
            }
            val result = when (target) {
                is ForumPageTarget.PhysicalPage -> pages.getValue(target.page)
                is ForumPageTarget.Post -> pages.values.first { page -> page.document.blocks.any { (it as ReaderBlock.Post).postId == target.pid } }
            }
            beforeReturn?.invoke()
            return result
        }
    }

    private class MemoryStore : ForumReaderStore {
        val pages = mutableMapOf<Pair<ForumSourceLease, Int>, ForumPageResult>()
        val catalogues = mutableMapOf<ForumSourceLease, VerifiedForumCatalogue>()
        val spans = mutableMapOf<Triple<ForumSourceLease, String, String>, VerifiedForumSpan>()
        val spanReads = mutableListOf<String>()
        var beforeSpanLookup: (() -> Unit)? = null
        val boundaries = mutableMapOf<ForumSourceLease, ForumStoryBoundary>()
        override suspend fun readInitialLease(): ForumSourceLease? = pages.keys.singleOrNull { it.second == 1 }?.first
        override suspend fun readPostPage(lease: ForumSourceLease, pid: String): Int? = pages.entries.singleOrNull { (key, page) ->
            key.first == lease && page.document.blocks.any { (it as ReaderBlock.Post).postId == pid }
        }?.key?.second
        var boundaryReadFailure: Exception? = null
        override suspend fun readBoundary(lease: ForumSourceLease): ForumStoryBoundary? {
            boundaryReadFailure?.let { throw it }
            return boundaries[lease]
        }
        override suspend fun writeBoundary(lease: ForumSourceLease, boundary: ForumStoryBoundary, fence: ForumCacheWriteFence) {
            fence.commit { if (fence.isCurrent()) boundaries[lease] = boundary }
        }
        val resources = mutableListOf<ReaderBlock.Image>()
        var verifications = 0
        var resourceFailure: Exception? = null
        var beforeResourceCommit: (() -> Unit)? = null
        var lastResourceFence: ForumCacheWriteFence? = null
        var catalogueWrites = 0
        var pauseCatalogueWrite = false
        var pendingCatalogueCommit: Continuation<Unit>? = null
        var pausePageWrite = false
        var rejectPageWrite = false
        var beforeWrite: ((Int?) -> Unit)? = null
        var pendingPageCommit: Continuation<Unit>? = null
        val pageReads = mutableListOf<Int>()
        override suspend fun readPage(lease: ForumSourceLease, page: Int): ForumPageResult? {
            pageReads += page
            return pages[lease to page]
        }
        override suspend fun writePage(lease: ForumSourceLease, page: ForumPageResult, fence: ForumCacheWriteFence) {
            if (pausePageWrite) { pausePageWrite = false; suspendCoroutine<Unit> { pendingPageCommit = it } }
            if (rejectPageWrite) { rejectPageWrite = false; throw CancellationException("Newer download") }
            beforeWrite?.invoke(page.physicalPage)
            fence.commit { if (fence.lease == lease && fence.isCurrent()) pages[lease to page.physicalPage] = page }
        }
        override suspend fun readCatalogue(lease: ForumSourceLease) = catalogues[lease]
        override suspend fun writeCatalogue(lease: ForumSourceLease, catalogue: VerifiedForumCatalogue, fence: ForumCacheWriteFence) {
            if (pauseCatalogueWrite) {
                pauseCatalogueWrite = false
                suspendCoroutine<Unit> { pendingCatalogueCommit = it }
            }
            fence.commit { if (fence.lease == lease && fence.isCurrent()) { catalogues[lease] = catalogue; catalogueWrites++ } }
        }
        override suspend fun readSpan(lease: ForumSourceLease, catalogueFingerprint: String, entryId: String): VerifiedForumSpan? {
            spanReads += entryId
            return spans[Triple(lease, catalogueFingerprint, entryId)]
        }
        override suspend fun findStorySpan(catalogue: VerifiedForumCatalogue, endPid: String, before: Int): ForumStorySpan? {
            beforeSpanLookup?.invoke()
            for (index in before - 1 downTo 0) {
                val entry = catalogue.chronologicalEntries[index].candidate
                val span = spans[Triple(catalogue.lease, catalogue.fingerprint, entry.entryId)] ?: continue
                if (span.lease == catalogue.lease && span.catalogueFingerprint == catalogue.fingerprint &&
                    span.entryId == entry.entryId && span.startPid == entry.startPid && span.endPidExclusive == null &&
                    span.orderedOwnerPids.firstOrNull() == entry.startPid && span.orderedOwnerPids.lastOrNull() == endPid)
                    return ForumStorySpan(index, span.dependencies)
            }
            return null
        }
        var rejectSpanAcquisition = false
        private var retiredSpan: ForumReaderOperation? = null
        override suspend fun writeSpan(lease: ForumSourceLease, span: VerifiedForumSpan, fence: ForumCacheWriteFence) {
            beforeWrite?.invoke(null)
            if (rejectSpanAcquisition && retiredSpan == null) retiredSpan = requireNotNull(fence.acquisition)
            if (retiredSpan != null && fence.acquisition === retiredSpan) throw CancellationException("Newer download")
            fence.commit { if (fence.lease == lease && fence.isCurrent()) spans[Triple(lease, span.catalogueFingerprint, span.entryId)] = span }
        }
        override suspend fun cacheResources(lease: ForumSourceLease, images: List<ReaderBlock.Image>, remainingMillis: Long, fence: ForumCacheWriteFence): ForumResourceReadback {
            check(remainingMillis > 0)
            lastResourceFence = fence
            if (images.any { it !in resources }) fence.networkAdmission()
            resourceFailure?.let { throw it }
            beforeResourceCommit?.invoke()
            fence.commit {
                if (fence.lease == lease && fence.isCurrent()) resources += images
                else throw java.util.concurrent.CancellationException("resource fence retired")
            }
            return ForumResourceReadback { remaining -> verifyResources(lease, images, remaining, fence) }
        }
        override suspend fun verifyResources(lease: ForumSourceLease, images: List<ReaderBlock.Image>, remainingMillis: Long, fence: ForumCacheWriteFence) {
            verifications++
            check(remainingMillis > 0)
            if (fence.lease != lease || !fence.isCurrent()) throw java.util.concurrent.CancellationException("resource fence retired")
            if (!resources.containsAll(images)) throw java.io.IOException("resource cache missing")
        }
    }

    private class Completion { var finished = false; var failure: Throwable? = null }
    private fun start(block: suspend () -> Unit): Completion {
        val completion = Completion()
        block.startCoroutine(object : Continuation<Unit> {
            override val context = EmptyCoroutineContext
            override fun resumeWith(result: Result<Unit>) { completion.finished = true; completion.failure = result.exceptionOrNull() }
        })
        return completion
    }
    private fun runImmediate(block: suspend () -> Unit) {
        val completion = start(block)
        check(completion.finished) { "Fixture unexpectedly suspended" }
        completion.failure?.let { throw it }
    }
    private fun List<ReaderBlock>.pids() = map { (it as ReaderBlock.Post).postId }
}
