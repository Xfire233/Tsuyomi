/*
 * SPDX-FileCopyrightText: 2026 Tsuyomi Contributors
 * SPDX-License-Identifier: Apache-2.0
 */

package org.tsuyomi.android

import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.test.ext.junit.runners.AndroidJUnit4
import java.io.File
import java.time.Instant
import java.util.UUID
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.tsuyomi.core.preferences.LibraryPreferencesRepository
import org.tsuyomi.feature.library.SystemLibraryFilter
import org.tsuyomi.feature.library.projectedEntries
import org.tsuyomi.shared.librarydomain.LibraryBook
import org.tsuyomi.shared.librarydomain.ReadingProgress
import org.tsuyomi.shared.locator.DocumentIdentity
import org.tsuyomi.shared.locator.ReaderLocator
import org.tsuyomi.shared.model.BookIdentity

/**
 * `reload` samples `state.filter` when it starts and publishes `entries` for that sample when it
 * finishes, while `selectTab` publishes outside `reloadMutex`. A tab selected while a reload is in
 * flight can therefore be left holding entries computed for the previously selected tab.
 *
 * The Continue tab projects through `CONTINUE -> entry.readerVisitedAt != null`, and root entries
 * carry no reader visit, so such a mix renders an empty Continue list.
 */
@RunWith(AndroidJUnit4::class)
class LibraryTabReloadRaceInstrumentedTest {
    @get:Rule
    val composeRule = createAndroidComposeRule<MainActivity>()

    @Test
    fun books_that_other_tests_removed_from_the_library_still_occupy_the_continue_tab() = runBlocking {
        val application = composeRule.activity.application as TsuyomiApplication
        val repository = application.libraryRepository
        val target = BookIdentity.Remote("fixture.tab.race", "target")
        val leftovers = (0 until 40).map { BookIdentity.Remote("fixture.tab.race", "leftover-$it") }
        try {
            (listOf(target) + leftovers).forEach { identity ->
                val entry = LibraryBook(
                    identity = identity,
                    title = "残留 $identity",
                    addedAt = Instant.EPOCH,
                    metadataUpdatedAt = Instant.EPOCH,
                )
                repository.saveBook(entry)
                assertTrue(repository.addToLibrary(entry))
                repository.saveProgress(
                    ReadingProgress(
                        identity = identity,
                        locator = ReaderLocator(
                            document = DocumentIdentity(identity, "chapter-1"),
                            blockId = "block-1",
                            characterOffset = 10,
                            bookProgress = 0.25,
                            capturedAt = Instant.EPOCH.plusSeconds(600L + identityCount(identity)),
                        ),
                    ),
                )
            }
            // Mirrors what every other suite leaves behind: the membership is gone, the progress is not.
            assertEquals(leftovers.size, repository.removeFromLibrary(leftovers.toSet()))
            assertEquals(
                "removing a book from the library left its reading progress behind",
                leftovers.size.toLong(),
                repository.readerHistoryEntries().count { it.book.identity in leftovers.toSet() }.toLong(),
            )
        } finally {
            repository.removeFromLibrary(leftovers.toSet() + target)
        }
    }

    private fun identityCount(identity: BookIdentity.Remote): Long =
        identity.remoteBookId.substringAfterLast('-').toLongOrNull() ?: 0L

    /** The pager pre-composes neighbouring pages, so the surface tag alone is ambiguous. */
    private fun continueSurface() =
        hasTestTag("library-book-surface") and hasAnyAncestor(hasTestTag("library-primary-page-CONTINUE"))

    @Test
    fun the_continue_tab_renders_the_newest_reader_activity_while_older_progress_remains() {
        val application = composeRule.activity.application as TsuyomiApplication
        val repository = application.libraryRepository
        val target = BookIdentity.Remote("fixture.tab.race", "target")
        val leftovers = (0 until 40).map { BookIdentity.Remote("fixture.tab.race", "leftover-$it") }
        try {
            runBlocking {
                (listOf(target) + leftovers).forEach { identity ->
                    val entry = LibraryBook(
                        identity = identity,
                        title = "样书 ${identity.remoteBookId}",
                        addedAt = Instant.EPOCH,
                        metadataUpdatedAt = Instant.EPOCH,
                    )
                    repository.saveBook(entry)
                    assertTrue(repository.addToLibrary(entry))
                    repository.saveProgress(
                        ReadingProgress(
                            identity = identity,
                            locator = ReaderLocator(
                                document = DocumentIdentity(identity, "chapter-1"),
                                blockId = "block-1",
                                characterOffset = 10,
                                bookProgress = 0.25,
                                capturedAt = Instant.EPOCH.plusSeconds(600L + identityCount(identity)),
                            ),
                        ),
                    )
                }
                assertEquals(leftovers.size, repository.removeFromLibrary(leftovers.toSet()))
                // The Reader admission the journey produces, which outranks every leftover timestamp.
                repository.recordReaderVisit(target, Instant.EPOCH.plusSeconds(60))
            }

            composeRule.activityRule.scenario.recreate()
            composeRule.waitUntil(15_000) {
                composeRule.onAllNodesWithTag("tsuyomi-tab-CONTINUE").fetchSemanticsNodes().isNotEmpty()
            }
            composeRule.onNodeWithTag("tsuyomi-tab-CONTINUE").performClick()

            val projection = runBlocking {
                val scopeJob = SupervisorJob()
                val preferenceFile = File(composeRule.activity.cacheDir, "tab-projection-${UUID.randomUUID()}.preferences_pb")
                val store = PreferenceDataStoreFactory.create(
                    scope = CoroutineScope(Dispatchers.IO + scopeJob),
                    produceFile = { preferenceFile },
                )
                try {
                    val controller = LibraryFlowController(repository, LibraryPreferencesRepository(store), "FIXTURE_TAB_RACE")
                    controller.reload("failed")
                    controller.selectTab(SystemLibraryFilter.CONTINUE)
                    controller.state.projectedEntries().map { it.book.title }
                } finally {
                    scopeJob.cancel()
                    preferenceFile.delete()
                }
            }

            val cardTitle = "样书 ${target.remoteBookId}"
            assertTrue(
                "the Continue projection lost the recorded book: ${projection.size} entries",
                projection.contains(cardTitle),
            )
            // The corrected premise: the row is reachable, not already inside the first window. The
            // Continue tab legitimately lists records whose shelf entry was removed, so a long list is
            // expected and the surface has to be driven to the row.
            composeRule.waitUntil(15_000) {
                composeRule.onAllNodes(continueSurface()).fetchSemanticsNodes().isNotEmpty()
            }
            composeRule.onNode(continueSurface()).performScrollToNode(hasText(cardTitle))
            composeRule.waitUntil(15_000) {
                composeRule.onAllNodesWithText(cardTitle, useUnmergedTree = true)
                    .fetchSemanticsNodes().isNotEmpty()
            }
        } finally {
            runBlocking { repository.removeFromLibrary(leftovers.toSet() + target) }
        }
    }

    @Test
    fun a_tab_selected_during_a_reload_keeps_entries_that_belong_to_that_tab() = runBlocking {
        val application = composeRule.activity.application as TsuyomiApplication
        val repository = application.libraryRepository
        val scopeJob = SupervisorJob()
        val preferenceFile = File(composeRule.activity.cacheDir, "tab-race-${UUID.randomUUID()}.preferences_pb")
        val store = PreferenceDataStoreFactory.create(
            scope = CoroutineScope(Dispatchers.IO + scopeJob),
            produceFile = { preferenceFile },
        )
        val visited = BookIdentity.Remote("fixture.tab.race", "visited-book")
        val filler = (0 until 60).map { BookIdentity.Remote("fixture.tab.race", "filler-$it") }
        try {
            listOf(visited) .plus(filler).forEach { identity ->
                val entry = LibraryBook(
                    identity = identity,
                    title = identity.remoteBookId,
                    addedAt = Instant.EPOCH,
                    metadataUpdatedAt = Instant.EPOCH,
                )
                repository.saveBook(entry)
                assertTrue(repository.addToLibrary(entry))
            }
            val capturedAt = Instant.EPOCH.plusSeconds(60)
            repository.saveProgress(
                ReadingProgress(
                    identity = visited,
                    locator = ReaderLocator(
                        document = DocumentIdentity(visited, "chapter-1"),
                        blockId = "block-1",
                        characterOffset = 10,
                        bookProgress = 0.25,
                        capturedAt = capturedAt,
                    ),
                ),
            )

            val controller = LibraryFlowController(
                repository,
                LibraryPreferencesRepository(store),
                "FIXTURE_TAB_RACE",
            )
            controller.reload("failed")
            assertEquals(SystemLibraryFilter.ALL, controller.state.filter)

            repeat(25) { attempt ->
                assertEquals(SystemLibraryFilter.ALL, controller.state.filter)
                val reloading = launch { controller.reload("failed") }
                delay(attempt.toLong())
                controller.selectTab(SystemLibraryFilter.CONTINUE)
                reloading.join()
                assertEquals(SystemLibraryFilter.CONTINUE, controller.state.filter)
                assertTrue(
                    "attempt $attempt selected CONTINUE but kept entries that belong to another tab",
                    controller.state.entries.all { it.readerVisitedAt != null },
                )
                controller.selectTab(SystemLibraryFilter.ALL)
            }
        } finally {
            repository.removeFromLibrary(filler.toSet() + visited).let { }
            scopeJob.cancel()
            preferenceFile.delete()
        }
    }

    @Test
    fun a_write_during_load_and_a_missed_hidden_notification_both_recover_on_the_selected_page() =
        exerciseInitialRead(switchDuringLoad = false)

    @Test
    fun switching_tabs_before_the_first_projection_never_publishes_the_initial_page() =
        exerciseInitialRead(switchDuringLoad = true)

    private fun exerciseInitialRead(switchDuringLoad: Boolean) = runBlocking {
        val app = composeRule.activity.application as TsuyomiApplication
        val repository = app.libraryRepository
        val source = "fixture.return"
        val id = BookIdentity.Remote(source, UUID.randomUUID().toString())
        val book = LibraryBook(id, "Return", Instant.EPOCH, Instant.EPOCH)
        val controller = LibraryFlowController(repository, app.libraryPreferencesRepository)
        val reading = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        controller.configureSourceReconciliationOwners {
            if (it == source) {
                reading.complete(Unit)
                release.await()
            }
            null
        }
        fun mount() = launch { controller.observe(Routes.Library, null, "failed") { true } }
        suspend fun awaitEntry(expected: Boolean) = withTimeout(10_000) {
            while (controller.state.loading || controller.state.refreshing ||
                controller.state.entries.none { it.book.identity == id && it.readLater == expected }) delay(10)
        }
        repository.addToLibrary(book)
        val first = mount()
        try {
            withTimeout(10_000) { reading.await() }
            // The startup observer can be in flight before the first interactive
            // frame. Neither a partial empty projection nor a late ALL result may win.
            assertTrue(controller.rootScreenState().loading)
            if (switchDuringLoad) {
                controller.selectTab(SystemLibraryFilter.READ_LATER)
                assertTrue(controller.rootScreenState().loading)
            }
            repository.setReadLater(id, true)
            controller.invalidate()
            release.complete(Unit)
            awaitEntry(true)
            if (!switchDuringLoad) {
                controller.selectTab(SystemLibraryFilter.READ_LATER)
                awaitEntry(true)
            }
            assertEquals(SystemLibraryFilter.READ_LATER, controller.rootScreenState().filter)
            assertTrue(controller.rootScreenState().entries.any { it.book.identity == id })
            first.cancelAndJoin()
            controller.releaseBookLists()
            repository.setReadLater(id, false)
            val resumed = mount()
            try {
                withTimeout(10_000) { while (controller.state.loading) delay(10) }
                assertEquals(null, controller.state.failure)
                assertEquals(SystemLibraryFilter.READ_LATER, controller.state.filter)
                assertTrue(controller.state.entries.none { it.book.identity == id })
            } finally {
                resumed.cancelAndJoin()
            }
        } finally {
            first.cancelAndJoin()
            repository.setReadLater(id, false)
            repository.removeFromLibrary(id)
        }
    }

    @Test
    fun retireSourceDisplay_cancels_suspended_openFromShelf_without_falling_back_to_detail() = runBlocking {
        kotlinx.coroutines.withContext(Dispatchers.Main.immediate) {
            val app = composeRule.activity.application as TsuyomiApplication
            val controller = LibraryFlowController(app.libraryRepository, app.libraryPreferencesRepository)
            controller.selectTab(SystemLibraryFilter.CONTINUE)
            val source = "fixture.handover.race"
            val entry = org.tsuyomi.shared.librarydomain.LibraryEntry(
                book = LibraryBook(
                    identity = BookIdentity.Remote(source, "book-1"),
                    title = "切换源竞赛",
                    addedAt = Instant.EPOCH,
                    metadataUpdatedAt = Instant.EPOCH,
                ),
                libraryAddedAt = Instant.EPOCH,
                rating = null,
                localTags = emptySet(),
                sourceAvailable = true,
                reconciliation = null,
            )
            val entered = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            var detailCalls = 0
            val scopeJob = SupervisorJob()
            val scope = CoroutineScope(scopeJob + Dispatchers.Main.immediate)
            try {
                controller.openFromShelf(
                    scope = scope,
                    entry = entry,
                    current = { true },
                    resume = {
                        entered.complete(Unit)
                        release.await()
                        false
                    },
                    detail = {
                        detailCalls++
                        true
                    },
                )
                withTimeout(5_000) { entered.await() }
                controller.retireSourceDisplay(setOf(source))
                release.complete(Unit)
                kotlinx.coroutines.yield()
                kotlinx.coroutines.delay(50)
                assertEquals(0, detailCalls)
            } finally {
                release.complete(Unit)
                scopeJob.cancelAndJoin()
                controller.releaseBookLists()
            }
        }
    }

    @Test
    fun switching_tabs_before_async_startup_seed_preserves_restored_tab_positions_and_loading_state() = runBlocking {
        kotlinx.coroutines.withContext(Dispatchers.Main.immediate) {
            val app = composeRule.activity.application as TsuyomiApplication
            val repository = app.libraryRepository
            val scopeJob = SupervisorJob()
            val prefFile = File(composeRule.activity.cacheDir, "seed-tab-race-${UUID.randomUUID()}.preferences_pb")
            val store = PreferenceDataStoreFactory.create(
                scope = CoroutineScope(Dispatchers.IO + scopeJob),
                produceFile = { prefFile },
            )
            val prefsRepo = LibraryPreferencesRepository(store)
            val allTab = org.tsuyomi.core.preferences.LibraryTabPresentationPreferences(
                layout = org.tsuyomi.feature.library.LibraryLayout.GRID.name,
                sortMode = org.tsuyomi.feature.library.LibrarySortMode.SMART.name,
                sortDescending = false,
                firstVisibleIndex = 7,
                firstVisibleOffset = 120,
            )
            val continueTab = org.tsuyomi.core.preferences.LibraryTabPresentationPreferences(
                layout = org.tsuyomi.feature.library.LibraryLayout.LIST.name,
                sortMode = org.tsuyomi.feature.library.LibrarySortMode.RECENT.name,
                sortDescending = true,
                firstVisibleIndex = 4,
                firstVisibleOffset = 80,
            )
            val readLaterTab = org.tsuyomi.core.preferences.LibraryTabPresentationPreferences(
                layout = org.tsuyomi.feature.library.LibraryLayout.LIST.name,
                sortMode = org.tsuyomi.feature.library.LibrarySortMode.ADDED.name,
                sortDescending = true,
                firstVisibleIndex = 2,
                firstVisibleOffset = 40,
            )
            val tabMap = mapOf(
                "STANDARD:${SystemLibraryFilter.ALL.name}" to allTab,
                "STANDARD:${SystemLibraryFilter.CONTINUE.name}" to continueTab,
                "STANDARD:${SystemLibraryFilter.READ_LATER.name}" to readLaterTab,
            )
            prefsRepo.updateTabPresentation("STANDARD:${SystemLibraryFilter.ALL.name}", allTab)
            prefsRepo.updateTabPresentation("STANDARD:${SystemLibraryFilter.CONTINUE.name}", continueTab)
            prefsRepo.updateTabPresentation("STANDARD:${SystemLibraryFilter.READ_LATER.name}", readLaterTab)
            val presentationPrefs = prefsRepo.preferences.first()
            fun makeSeed() = LibraryFlowController.StartupLibrarySeed(
                profileName = "STANDARD",
                collections = emptyList(),
                rootEntries = emptyList(),
                continueEntries = emptyList(),
                readLaterEntries = emptyList(),
                tabPresentations = tabMap,
                presentationPreferences = presentationPrefs,
                rootNodePlacements = emptyList(),
                collectionCounts = emptyMap(),
                mirrorShortcuts = emptyList(),
            )
            try {
                // Case A: hasSavedPresentation = true (restored controller on ALL@7/120), switch to CONTINUE before seed arrives.
                val seedA = CompletableDeferred<LibraryFlowController.StartupLibrarySeed?>()
                val restoredController = LibraryFlowController.restored(
                    repository = repository,
                    preferencesRepository = prefsRepo,
                    profileName = "STANDARD",
                    collectionId = "",
                    tagDraft = "",
                    filterName = SystemLibraryFilter.ALL.name,
                    layoutName = org.tsuyomi.feature.library.LibraryLayout.GRID.name,
                    sortModeName = org.tsuyomi.feature.library.LibrarySortMode.SMART.name,
                    sortDescending = "false",
                    firstVisibleIndex = "7",
                    firstVisibleOffset = "120",
                    tagLayoutName = org.tsuyomi.feature.library.LibraryTagLayout.CHIPS.name,
                )
                restoredController.attachStartupSeed(seedA)
                val obsA = launch { restoredController.observe(Routes.Library, null, "failed") { true } }
                kotlinx.coroutines.yield()
                restoredController.selectTab(SystemLibraryFilter.CONTINUE)
                seedA.complete(makeSeed())
                withTimeout(5_000) { while (restoredController.state.loading) delay(10) }
                assertEquals(SystemLibraryFilter.CONTINUE, restoredController.state.filter)
                assertEquals(4, restoredController.state.firstVisibleIndex)
                assertEquals(80, restoredController.state.firstVisibleOffset)
                restoredController.selectTab(SystemLibraryFilter.ALL)
                assertEquals(7, restoredController.state.firstVisibleIndex)
                assertEquals(120, restoredController.state.firstVisibleOffset)
                obsA.cancelAndJoin()
                restoredController.releaseBookLists()

                // Case B: hasSavedPresentation = false, switch ALL -> CONTINUE -> READ_LATER before seed arrives.
                val seedB = CompletableDeferred<LibraryFlowController.StartupLibrarySeed?>()
                val owner = TsuyomiApplication.StartupSeedOwner(seedB)
                val first = requireNotNull(owner.claim())
                val freshController = LibraryFlowController.create(repository, prefsRepo, "STANDARD", first.initial)
                freshController.attachStartupSeed(requireNotNull(first.pending))
                val obsB = launch { freshController.observe(Routes.Library, null, "failed") { true } }
                kotlinx.coroutines.yield()
                freshController.selectTab(SystemLibraryFilter.CONTINUE)
                freshController.selectTab(SystemLibraryFilter.READ_LATER)
                seedB.complete(makeSeed())
                kotlinx.coroutines.yield()
                withTimeout(5_000) { while (freshController.state.loading) delay(10) }
                assertEquals(SystemLibraryFilter.READ_LATER, freshController.state.filter)
                assertEquals(2, freshController.state.firstVisibleIndex)
                assertEquals(40, freshController.state.firstVisibleOffset)
                freshController.selectTab(SystemLibraryFilter.CONTINUE)
                assertEquals(4, freshController.state.firstVisibleIndex)
                assertEquals(80, freshController.state.firstVisibleOffset)
                freshController.persistViewport(13, 210)
                freshController.selectTab(SystemLibraryFilter.ALL)
                assertEquals(7, freshController.state.firstVisibleIndex)
                assertEquals(120, freshController.state.firstVisibleOffset)
                val persisted = prefsRepo.preferences.first().tabPresentations
                assertEquals(allTab, persisted["STANDARD:${SystemLibraryFilter.ALL.name}"])
                assertEquals(continueTab.copy(firstVisibleIndex = 13, firstVisibleOffset = 210),
                    persisted["STANDARD:${SystemLibraryFilter.CONTINUE.name}"])
                obsB.cancelAndJoin()
                freshController.releaseBookLists()

                val later = owner.claim()
                val recreated = LibraryFlowController.create(repository, prefsRepo, "STANDARD", later?.initial)
                try {
                    recreated.attachStartupSeed(later?.pending)
                    recreated.reload("failed")
                    recreated.selectTab(SystemLibraryFilter.CONTINUE)
                    assertEquals(13, recreated.state.firstVisibleIndex)
                    assertEquals(210, recreated.state.firstVisibleOffset)
                    assertEquals(null, later)
                } finally {
                    recreated.releaseBookLists()
                }

                val ready = TsuyomiApplication.StartupSeedOwner(seedB)
                val instant = LibraryFlowController.create(repository, prefsRepo, "STANDARD", ready.claim()?.initial)
                try {
                    assertEquals(7, instant.state.firstVisibleIndex)
                    assertEquals(120, instant.state.firstVisibleOffset)
                    assertEquals(null, ready.claim())
                } finally {
                    instant.releaseBookLists()
                }
            } finally {
                scopeJob.cancelAndJoin()
                prefFile.delete()
            }
        }
    }

    @Test
    fun active_user_settings_changed_while_startup_seed_is_pending_are_preserved() {
        val application = composeRule.activity.application as TsuyomiApplication
        val repository = application.libraryRepository
        runBlocking {
            val scopeJob = SupervisorJob()
            val preferenceFile = File(composeRule.activity.cacheDir, "active-settings-seed-${UUID.randomUUID()}.preferences_pb")
            val store = PreferenceDataStoreFactory.create(
                scope = CoroutineScope(Dispatchers.IO + scopeJob),
                produceFile = { preferenceFile },
            )
            val prefsRepo = LibraryPreferencesRepository(store)
            val allKey = "STANDARD:${SystemLibraryFilter.ALL.name}"
            val continueKey = "STANDARD:${SystemLibraryFilter.CONTINUE.name}"
            val seedPrefs = org.tsuyomi.core.preferences.LibraryPresentationPreferences(
                showUpdatesOnly = false,
                websiteGroupingBySource = mapOf("site.keep" to true, "site.disable" to true),
                tabPresentations = mapOf(
                    allKey to org.tsuyomi.core.preferences.LibraryTabPresentationPreferences(
                        layout = org.tsuyomi.feature.library.LibraryLayout.GRID.name,
                        sortMode = org.tsuyomi.feature.library.LibrarySortMode.SMART.name,
                        sortDescending = false,
                        firstVisibleIndex = 9,
                        firstVisibleOffset = 150,
                    ),
                    continueKey to org.tsuyomi.core.preferences.LibraryTabPresentationPreferences(
                        layout = org.tsuyomi.feature.library.LibraryLayout.GRID.name,
                        sortMode = org.tsuyomi.feature.library.LibrarySortMode.RECENT.name,
                        sortDescending = true,
                        firstVisibleIndex = 4,
                        firstVisibleOffset = 80,
                    ),
                ),
            )
            val seed = LibraryFlowController.StartupLibrarySeed(
                profileName = "STANDARD",
                collections = emptyList(),
                rootEntries = emptyList(),
                continueEntries = emptyList(),
                readLaterEntries = emptyList(),
                tabPresentations = seedPrefs.tabPresentations,
                presentationPreferences = seedPrefs,
                rootNodePlacements = emptyList(),
                collectionCounts = emptyMap(),
                mirrorShortcuts = emptyList(),
            )
            val seedDeferred = CompletableDeferred<LibraryFlowController.StartupLibrarySeed?>()
            val controller = LibraryFlowController(repository, prefsRepo, "STANDARD")
            controller.attachStartupSeed(seedDeferred)
            val obs = launch { controller.observe(Routes.Library, null, "failed") { true } }
            try {
                kotlinx.coroutines.yield()
                controller.setUpdateFilter(org.tsuyomi.feature.library.LibraryUpdateFilter.UPDATES_ONLY)
                assertTrue(controller.setWebsiteGroupingEnabled("site.disable", false, "failed"))
                assertTrue(controller.setWebsiteGroupingEnabled("site.enable", true, "failed"))
                controller.selectTab(SystemLibraryFilter.CONTINUE)
                controller.cycleLayout()
                val chosenLayout = controller.state.layout
                controller.selectSort(org.tsuyomi.feature.library.LibrarySortMode.TITLE)
                controller.selectSortDirection(false)
                controller.updateViewport(12, 340)

                seedDeferred.complete(seed)
                withTimeout(5_000) { while (controller.state.loading) delay(10) }

                assertEquals(SystemLibraryFilter.CONTINUE, controller.state.filter)
                assertEquals(org.tsuyomi.feature.library.LibraryUpdateFilter.UPDATES_ONLY, controller.state.updateFilter)
                assertEquals(setOf("site.keep", "site.enable"), controller.state.websiteGroupingSourceIds)
                assertEquals(chosenLayout, controller.state.layout)
                assertEquals(org.tsuyomi.feature.library.LibrarySortMode.TITLE, controller.state.sortMode)
                assertEquals(false, controller.state.sortDescending)
                assertEquals(12, controller.state.firstVisibleIndex)
                assertEquals(340, controller.state.firstVisibleOffset)
            } finally {
                obs.cancelAndJoin()
                controller.releaseBookLists()
                scopeJob.cancel()
                preferenceFile.delete()
            }
        }
    }
}
