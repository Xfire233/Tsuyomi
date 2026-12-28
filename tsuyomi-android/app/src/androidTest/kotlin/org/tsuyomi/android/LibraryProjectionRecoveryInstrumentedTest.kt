/*
 * SPDX-FileCopyrightText: 2026 Tsuyomi Contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package org.tsuyomi.android

import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.test.ext.junit.runners.AndroidJUnit4
import java.time.Instant
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.Future
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.tsuyomi.core.database.CollectionDeletionPolicy
import org.tsuyomi.core.database.RemoteMirrorReplaceRequest
import org.tsuyomi.core.database.libraryMirrorSummary
import org.tsuyomi.core.display.DisplayDecisionReason
import org.tsuyomi.core.display.DisplayEnvironment
import org.tsuyomi.core.display.DisplayEnvironmentProvider
import org.tsuyomi.core.display.DisplayProfile
import org.tsuyomi.core.display.MotionPolicy
import org.tsuyomi.core.preferences.DisplayPreference
import org.tsuyomi.core.preferences.DisplayPreferences
import org.tsuyomi.core.ui.theme.TsuyomiTheme
import org.tsuyomi.feature.library.LibraryScreen
import org.tsuyomi.shared.librarydomain.CollectionKind
import org.tsuyomi.shared.librarydomain.LibraryBook
import org.tsuyomi.shared.librarydomain.LibraryCollection
import org.tsuyomi.shared.librarydomain.RemoteMirrorBookSnapshot
import org.tsuyomi.shared.model.BookIdentity
import org.tsuyomi.shared.smartshelf.SmartPredicate
import org.tsuyomi.shared.smartshelf.SmartRule
import org.tsuyomi.shared.smartshelf.SmartRuleNode

@RunWith(AndroidJUnit4::class)
internal class LibraryProjectionRecoveryInstrumentedTest : SourceFlowInstrumentedTestFixture() {
    @get:Rule val ui = createComposeRule()
    private val shelf by lazy { LibraryFlowController(library, (context.applicationContext as TsuyomiApplication).libraryPreferencesRepository) }
    private val pin = LibraryBook(BookIdentity.Remote("fixture.a", "pin"), "本地保留", Instant.EPOCH, Instant.EPOCH)
    private var opened: BookIdentity? = null

    private fun mount() {
        val environment = DisplayEnvironment(
            preferences = DisplayPreferences(displayPreference = DisplayPreference.STANDARD),
            effectiveProfile = DisplayProfile.STANDARD, decisionReason = DisplayDecisionReason.MANUAL_STANDARD,
            detectedDeviceLabel = null, dynamicColorEligible = false, dynamicColorEffective = false,
            effectiveDarkTheme = false, motionPolicy = MotionPolicy.STANDARD, redrawEpoch = 0L,
        )
        ui.setContent {
            DisplayEnvironmentProvider(environment) { TsuyomiTheme(environment) {
                LibraryScreen(state = shelf.state, collections = shelf.collections,
                    primaryTabStates = shelf.primaryTabStates(), onSelectTab = shelf::selectTab,
                    showNavigationNodes = shelf.selectedCollectionId == null, currentCollectionId = shelf.selectedCollectionId,
                    onOpenCollection = { shelf.selectCollection(it.collectionId) },
                    onOpenBook = { opened = it.book.identity }, onRetry = {})
            } }
        }
    }

    private fun card(book: LibraryBook) = ui.onNodeWithTag("library-book-${book.identity.storageKey}")
    private fun folder(id: String) = ui.onNodeWithTag("library-root-node-collection:$id")
    private suspend fun seedFolders() {
        library.addToLibrary(pin)
        for ((id, parent) in listOf("parent" to null, "child" to "parent")) {
            library.createManualCollectionWithMemberships(LibraryCollection(id, CollectionKind.MANUAL, id, parent, 0), setOf(pin.identity))
        }
        library.createSmartCollection(LibraryCollection("dependent", CollectionKind.SMART, "依赖", null, 1),
            SmartRule(root = SmartRuleNode.Predicate(SmartPredicate.InManualCollection(setOf("parent")))))
        shelf.reload("failed")
        assertEquals(1, shelf.state.collectionCounts["dependent"])
    }

    @Test
    fun committedSubtreeDisappearsEvenWhenCallerIsCancelled() = runBlocking {
        seedFolders()
        shelf.selectCollection("parent")
        shelf.reload("failed")
        mount()
        card(pin).assertIsDisplayed()
        assertEquals(1, shelf.state.collectionCounts["child"])
        shelf.requestCollectionDeletion(setOf("parent"), "failed", CollectionDeletionPolicy.DELETE_SUBTREES)
        val executor = Executors.newSingleThreadExecutor()
        val release = CountDownLatch(1)
        val parked = CompletableDeferred<Future<Boolean>>()
        executor.asCoroutineDispatcher().use { dispatcher ->
            queryObserver = { sql ->
                if (!parked.isCompleted && sql.startsWith("DELETE FROM collections", true)) {
                    parked.complete(executor.parkRoomCaller(release))
                }
            }
            try {
                val origin = async(dispatcher) { shelf.removeSelection("failed") }
                val gate = withTimeout(5_000) { parked.await() }
                assertEquals(listOf("dependent"), library.withShelfTransaction({}) { library.collections().map { it.collectionId } })
                origin.cancel()
                release.countDown()
                withTimeout(5_000) { origin.join() }
                assertTrue(origin.isCancelled && gate.get())
            } finally {
                release.countDown()
                queryObserver = null
            }
        }
        card(pin).assertDoesNotExist()
        assertTrue(shelf.state.collectionCounts.isEmpty())
        assertEquals(null, shelf.deletionPreview)
        shelf.configureSourceReconciliationOwners { error("read unavailable") }
        shelf.restoreLibraryHome()
        assertEquals("failed", shelf.state.refreshFailure)
        folder("parent").assertDoesNotExist()
        folder("child").assertDoesNotExist()
        card(pin).performClick()
        assertEquals(pin.identity, opened)
    }

    @Test
    fun failedReloadKeepsPromotedFolderButNotDeletedMembership() {
        runBlocking { seedFolders() }
        mount()
        folder("parent").assertIsDisplayed()
        runBlocking(Dispatchers.Main.immediate) {
            shelf.requestCollectionDeletion(setOf("parent"), "failed")
            shelf.configureSourceReconciliationOwners { error("read unavailable") }
            assertTrue(shelf.removeSelection("failed"))
            assertEquals("failed", shelf.state.refreshFailure)
        }
        folder("parent").assertDoesNotExist()
        assertTrue("dependent" !in shelf.state.collectionCounts)
        folder("child").performClick()
        runBlocking(Dispatchers.Main.immediate) {
            shelf.configureSourceReconciliationOwners { null }
            shelf.reload("failed")
        }
        card(pin).performClick()
        assertEquals(pin.identity, opened)
        assertTrue(runBlocking { library.collectionEntries("dependent") }.isEmpty())
    }

    @Test
    fun admittedScanRemovesStaleNegativeMatchButNotAnIndependentPinOnReadFailure() {
        val peer = pin.copy(identity = BookIdentity.Remote("fixture.a", "other"), title = "新章节")
        runBlocking {
            for (book in listOf(pin, peer)) library.addToLibrary(book)
            val rule = SmartRuleNode.Any(listOf(
                SmartRuleNode.Predicate(SmartPredicate.TitleContains(setOf(pin.title))),
                SmartRuleNode.Not(SmartRuleNode.Predicate(SmartPredicate.HasUnresolvedUpdate)),
            ))
            library.createSmartCollection(LibraryCollection("scan", CollectionKind.SMART, "更新", null, 0), SmartRule(root = rule))
            shelf.reload("failed")
            shelf.selectCollection("scan")
            shelf.reload("failed")
            assertEquals(2, shelf.state.entries.size)
            shelf.updateUnresolved(listOf(pin, peer).map {
                org.tsuyomi.shared.librarydomain.UnresolvedUpdate(it.identity as BookIdentity.Remote, it.title, "anchor",
                    emptyList(), listOf("new"), null, 1L)
            }, null)
            shelf.configureSourceReconciliationOwners { error("failed read") }
            shelf.reload("failed")
            assertEquals("failed", shelf.state.refreshFailure)
        }
        mount()
        card(peer).assertDoesNotExist()
        card(pin).performClick()
        assertEquals(pin.identity, opened)
    }

    @Test
    fun committedRuleReplacementCannotReopenOldMatchesAfterFailedRead() {
        val peer = pin.copy(identity = BookIdentity.Remote("fixture.b", "peer"), title = "新匹配")
        runBlocking {
            for ((id, book) in mapOf("old" to pin, "new" to peer)) {
                library.addToLibrary(book)
                library.createSmartCollection(LibraryCollection(id, CollectionKind.SMART, id, null, 0),
                    SmartRule(root = SmartRuleNode.Predicate(SmartPredicate.TitleContains(setOf(book.title)))))
            }
            shelf.reload("failed")
            shelf.selectCollection("old")
            shelf.reload("failed")
            assertEquals(pin.identity, shelf.state.entries.single().book.identity)
            shelf.configureSourceReconciliationOwners { error("read unavailable") }
            val rule = requireNotNull(shelf.collectionRuleDraft("new")).tree
            assertTrue(shelf.saveSmartCollection("old", "changed", rule, "failed"))
            assertEquals("failed", shelf.state.failure)
            assertEquals(peer.identity, library.collectionEntries("old").single().book.identity)
        }
        mount()
        card(pin).assertDoesNotExist()
        runBlocking(Dispatchers.Main.immediate) {
            shelf.configureSourceReconciliationOwners { null }
            shelf.reload("failed")
        }
        card(peer).performClick()
        assertEquals(peer.identity, opened)
    }

    @Test
    fun failedReloadRetainsOnlyIndependentlyMatchingPinsInCompoundRules() {
        val sibling = pin.copy(identity = BookIdentity.Remote("fixture.a", "sibling"), title = "仅靠更新条件")
        val b = pin.copy(identity = BookIdentity.Remote("fixture.b", "peer"), title = "独立来源")
        val aRule = SmartRuleNode.Predicate(SmartPredicate.SourceIn(setOf("fixture.a")))
        val bRule = SmartRuleNode.Predicate(SmartPredicate.SourceIn(setOf("fixture.b")))
        val updated = SmartRuleNode.Predicate(SmartPredicate.HasUnresolvedUpdate)
        val any = SmartRuleNode.Any(listOf(aRule, SmartRuleNode.All(listOf(bRule, updated))))
        val independent = SmartRuleNode.Predicate(SmartPredicate.TitleContains(setOf(pin.title)))
        val sameSource = SmartRuleNode.Any(listOf(independent, SmartRuleNode.Not(updated)))
        runBlocking {
            listOf(pin, sibling, b).forEach { library.addToLibrary(it) }
            for ((id, root) in mapOf("either" to any, "nested" to sameSource)) {
                library.createSmartCollection(LibraryCollection(id, CollectionKind.SMART, id, null, 0), SmartRule(root = root))
            }
            shelf.reload("failed")
            shelf.selectCollection("either")
            shelf.reload("failed")
            assertEquals(setOf(pin.identity, sibling.identity), shelf.state.entries.map { it.book.identity }.toSet())
            shelf.selectCollection("nested")
            shelf.reload("failed")
            assertEquals(3, shelf.state.entries.size)
            shelf.retireSourceDisplay(setOf("fixture.a"))
            shelf.configureSourceReconciliationOwners { error("failed read") }
            shelf.reload("failed")
            assertEquals("failed", shelf.state.refreshFailure)
        }
        mount()
        card(sibling).assertDoesNotExist()
        card(b).assertIsDisplayed()
        card(pin).performClick()
        assertEquals(pin.identity, opened)
        runBlocking(Dispatchers.Main.immediate) {
            shelf.selectCollection("either")
            shelf.reload("failed")
            assertEquals("failed", shelf.state.refreshFailure)
        }
        card(b).assertDoesNotExist()
        card(sibling).performClick()
        assertEquals(sibling.identity, opened)
    }

    @Test
    fun cachedSmartRuleRetainsItsScopeAcrossAnotherFolder() {
        val peer = pin.copy(identity = BookIdentity.Remote("fixture.b", "peer"), title = "其他来源")
        runBlocking {
            library.addToLibrary(pin)
            library.addToLibrary(peer)
            val noUpdate = SmartRuleNode.Not(SmartRuleNode.Predicate(SmartPredicate.HasUnresolvedUpdate))
            library.createSmartCollection(LibraryCollection("scoped", CollectionKind.SMART, "按更新筛选", null, 0),
                SmartRule(root = noUpdate))
            library.createSmartCollection(LibraryCollection("peer", CollectionKind.SMART, "其他来源", null, 1),
                SmartRule(root = SmartRuleNode.All(listOf(noUpdate, SmartRuleNode.Predicate(SmartPredicate.SourceIn(setOf("fixture.b")))))))
            library.createCollection(LibraryCollection("manual", CollectionKind.MANUAL, "手动", null, 2))
            shelf.reload("failed")
            shelf.retireSourceDisplay(setOf("fixture.a"))
            assertEquals(1, shelf.state.collectionCounts["peer"])
            shelf.selectCollection("scoped")
            shelf.reload("failed")
            assertEquals(2, shelf.state.entries.size)
            shelf.selectCollection("manual")
            shelf.reload("failed")
            shelf.retireSourceDisplay(setOf("fixture.a"))
            shelf.selectCollection("scoped")
            shelf.configureSourceReconciliationOwners { error("read unavailable") }
            shelf.reload("failed")
            assertEquals("failed", shelf.state.refreshFailure)
        }
        mount()
        card(pin).assertDoesNotExist()
        card(peer).performClick()
        assertEquals(peer.identity, opened)
    }

    @Test
    fun startupDefersSmartCountsUntilMirrorOwnersAreResolved() = runBlocking {
        val owner = "private:fixture"
        val mirror = pin.copy(identity = BookIdentity.Remote("fixture.b", "mirror"), title = "仅网站收藏")
        library.addToLibrary(pin)
        library.createManualCollectionWithMemberships(
            LibraryCollection("manual", CollectionKind.MANUAL, "本地", null, 0), setOf(pin.identity))
        library.saveRemoteMirrorSnapshot(RemoteMirrorReplaceRequest("fixture.b", "fixture.b",
            listOf(RemoteMirrorBookSnapshot(mirror, null)), emptyList(), Instant.EPOCH,
            durableOwner = owner, membershipComplete = true))
        library.createSmartCollection(LibraryCollection("smart", CollectionKind.SMART, "智能", null, 1),
            SmartRule(root = SmartRuleNode.Predicate(SmartPredicate.SourceIn(setOf("fixture.b")))))

        val prefs = (context.applicationContext as TsuyomiApplication).libraryPreferencesRepository
        val seed = LibraryFlowController.readStartupSeed(library, prefs, "STANDARD")
        shelf.applyStartupSeed(seed, preserveSavedPresentation = false)
        assertEquals(1, shelf.state.collectionCounts["manual"])
        assertTrue("smart" !in shelf.state.collectionCounts)
        shelf.configureMirrorSummaries(inventoryReady = false) { null }
        shelf.reload("failed")
        assertEquals(pin.identity, shelf.state.entries.single().book.identity)
        assertEquals(1, shelf.state.collectionCounts["manual"])
        assertTrue("smart" !in shelf.state.collectionCounts)
        shelf.configureMirrorSummaries { library.libraryMirrorSummary(it, owner) }
        shelf.reload("failed")
        assertEquals(1, shelf.state.collectionCounts["smart"])
        shelf.selectCollection("smart")
        shelf.reload("failed")
        assertEquals(mirror.identity, shelf.state.entries.single().book.identity)

        // An empty discovery changes no package list. Readiness alone must wake the observer.
        val probing = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        shelf.configureMirrorSummaries(inventoryReady = false) {
            probing.complete(Unit)
            release.await()
            library.libraryMirrorSummary(it, owner)
        }
        val subscription = launch { shelf.observe(Routes.Library, null, "failed") { true } }
        try {
            withTimeout(5_000) { probing.await() }
            shelf.configureMirrorSummaries { null }
            release.complete(Unit)
            withTimeout(5_000) { while (shelf.state.collectionCounts["smart"] != 0) delay(10) }
            assertEquals(1, shelf.state.collectionCounts["manual"])
        } finally {
            release.complete(Unit)
            subscription.cancelAndJoin()
        }
    }

    @Test
    fun sourceRetirementPreservesSiblingCountsAndClickableMixedResults() {
        val owner = "private:fixture"
        val a = pin.copy(identity = BookIdentity.Remote("fixture.a", "a"), title = "退出来源")
        val b = pin.copy(identity = BookIdentity.Remote("fixture.b", "b"), title = "独立来源")
        runBlocking {
            library.addToLibrary(pin)
            for (book in listOf(a, b)) {
                val source = (book.identity as BookIdentity.Remote).sourceId
                library.saveRemoteMirrorSnapshot(RemoteMirrorReplaceRequest(source, source,
                    listOf(RemoteMirrorBookSnapshot(book, null)), emptyList(), Instant.EPOCH,
                    durableOwner = owner, membershipComplete = true))
            }
            for ((id, sources) in mapOf("mixed" to setOf("fixture.a", "fixture.b"), "other" to setOf("fixture.b"))) {
                library.createSmartCollection(LibraryCollection(id, CollectionKind.SMART, id, null, 0),
                    SmartRule(root = SmartRuleNode.Predicate(SmartPredicate.SourceIn(sources))))
            }
            shelf.configureMirrorSummaries { library.libraryMirrorSummary(it, owner) }
            shelf.reload("failed")
            assertEquals(mapOf("mixed" to 3, "other" to 1), shelf.state.collectionCounts)
            shelf.retireSourceDisplay(setOf("fixture.a"))
            assertEquals(mapOf("other" to 1), shelf.state.collectionCounts)
            shelf.reload("failed")
        }
        mount()
        folder("mixed").performClick()
        runBlocking(Dispatchers.Main.immediate) { shelf.reload("failed") }
        card(a).assertIsDisplayed()
        runBlocking(Dispatchers.Main.immediate) {
            shelf.retireSourceDisplay(setOf("fixture.a"))
            shelf.configureMirrorSummaries { error("read unavailable") }
            shelf.reload("failed")
            assertEquals("failed", shelf.state.refreshFailure)
        }
        card(a).assertDoesNotExist()
        card(pin).assertIsDisplayed()
        card(b).performClick()
        assertEquals(b.identity, opened)
    }
}
