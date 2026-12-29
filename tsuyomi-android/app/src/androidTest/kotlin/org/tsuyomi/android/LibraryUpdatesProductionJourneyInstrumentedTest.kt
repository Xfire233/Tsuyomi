/*
 * SPDX-FileCopyrightText: 2026 Tsuyomi Contributors
 * SPDX-License-Identifier: Apache-2.0
 */

package org.tsuyomi.android

import android.net.Uri
import androidx.compose.ui.test.ComposeTimeoutException
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.isDisplayed
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.isRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.printToString
import androidx.room.withTransaction
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.work.WorkInfo
import androidx.work.WorkManager
import java.io.File
import java.time.Instant
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.junit.rules.ExternalResource
import org.junit.rules.RuleChain
import org.junit.rules.TestRule
import org.tsuyomi.core.database.RemoteMirrorReplaceRequest
import org.tsuyomi.core.security.SourceCredentialHandoverKind
import org.tsuyomi.core.security.SourceCredentialPartition
import org.tsuyomi.shared.librarydomain.RemoteMirrorBookSnapshot
import org.tsuyomi.source.extensionmanager.VerifiedHxpPackage
import org.tsuyomi.shared.librarydomain.LibraryBook
import org.tsuyomi.shared.librarydomain.ReadingProgress
import org.tsuyomi.shared.librarydomain.SourceAvailability
import org.tsuyomi.core.preferences.DisplayPreference
import org.tsuyomi.core.preferences.DisplayPreferences
import org.tsuyomi.core.preferences.LibraryPresentationPreferences
import org.tsuyomi.feature.browse.BrowseUiState
import org.tsuyomi.feature.library.libraryMirrorRootId
import org.tsuyomi.shared.backup.PortableReaderPreferences
import org.tsuyomi.shared.librarydomain.UpdateSessionStates
import org.tsuyomi.shared.librarydomain.UpdateSnapshot
import org.tsuyomi.shared.librarydomain.CollectionKind
import org.tsuyomi.shared.librarydomain.LibraryCollection
import org.tsuyomi.shared.smartshelf.SmartPredicate
import org.tsuyomi.shared.smartshelf.SmartRule
import org.tsuyomi.shared.smartshelf.SmartRuleNode
import org.tsuyomi.shared.locator.DocumentIdentity
import org.tsuyomi.shared.locator.ReaderLocator
import org.tsuyomi.shared.model.BookIdentity

/**
 * Exercises signed update transport through the production Library root, exact unresolved batches,
 * ignore/Undo, mirror-only membership, exact completion reconciliation, and zero website writes.
 */
@RunWith(AndroidJUnit4::class)
class LibraryUpdatesProductionJourneyInstrumentedTest {
    val composeRule = createAndroidComposeRule<MainActivity>()

    @get:Rule
    val journeyRules: TestRule = RuleChain.outerRule(object : ExternalResource() {
        // Restore shared preferences only after Activity and composition coroutines are disposed.
        override fun after() {
            tearDownFixtureJourney()
        }
    }).around(composeRule)

    private val application: TsuyomiApplication
        get() = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext as TsuyomiApplication
    private val identity = BookIdentity.Remote(SOURCE_ID, REMOTE_BOOK_ID)
    private val updateRowTag = "library-book-${identity.storageKey}"
    private val updateActionsTag = "library-update-actions-${identity.sourceId}-${identity.remoteBookId}"
    private lateinit var fixtureBook: LibraryBook
    private lateinit var originalReaderPreferences: PortableReaderPreferences
    private lateinit var originalLibraryPreferences: LibraryPresentationPreferences
    private var preexistingSessionIds = emptySet<String>()
    private var sourceWasExcluded = false
    private var originalSourceAvailability: SourceAvailability? = null
    private lateinit var originalDisplayPreferences: DisplayPreferences
    private lateinit var fixturePackage: VerifiedHxpPackage
    private var originalHandover: ByteArray? = null
    private var fixtureHandoverCreated = false
    private lateinit var fixtureMirrorOwner: String
    private lateinit var fixtureArchive: File
    private var fixtureSetupStarted = false

    @Before
    fun setUpFixtureJourney() = runBlocking {
        check(application.packageName == "org.tsuyomi.android.fixture") { "This Journey requires the isolated fixture package" }
        originalDisplayPreferences = application.displayController.preferences.first()
        originalReaderPreferences = application.readerPreferencesRepository.preferences.first()
        originalLibraryPreferences = application.libraryPreferencesRepository.preferences.first()
        preexistingSessionIds = updateSessionIds()
        originalSourceAvailability = application.libraryRepository.sourceAvailability(SOURCE_ID)
        sourceWasExcluded = sourceIsExcluded()
        fixtureSetupStarted = true
        application.libraryPreferencesRepository.updateShowUpdatesOnly(false)
        deleteFixtureUpdateRows()
        if (sourceWasExcluded) deleteSourceExclusion()
        deleteFixtureReaderState()
        application.libraryRepository.removeFromLibrary(identity)
        installSignedFixture()
        fixtureBook = LibraryBook(
            identity = identity,
            title = "雾港纪事",
            addedAt = Instant.EPOCH,
            metadataUpdatedAt = Instant.EPOCH,
            author = "林川",
            canonicalUrl = "https://www.wenku8.net/book/1234.htm",
        )
        application.libraryRepository.addToLibrary(fixtureBook)
        application.libraryRepository.saveProgress(
            ReadingProgress(
                identity = identity,
                locator = ReaderLocator(
                    document = DocumentIdentity(identity, "10001"),
                    blockId = "fixture-resume",
                    characterOffset = 0,
                    chapterProgress = 0.25,
                    bookProgress = 0.25,
                    capturedAt = FIXTURE_TIME,
                ),
            ),
        )
        application.readerPreferencesRepository.update(originalReaderPreferences.copy(flow = "paged"))
        application.displayController.setDisplayPreference(DisplayPreference.STANDARD)
        Phase2SourceGateway.resetOperationCounts()
        composeRule.activityRule.scenario.recreate()
        Unit
    }

    private fun tearDownFixtureJourney() = runBlocking {
        if (!fixtureSetupStarted || application.packageName != "org.tsuyomi.android.fixture") return@runBlocking
        // Opt-in only: retain this signed-fixture run for host-side Android CLI visual inspection.
        if (InstrumentationRegistry.getArguments().getString("keep_p4c_review_state") == "true") return@runBlocking
        Phase2SourceGateway.resetOperationCounts()
        if (::fixtureMirrorOwner.isInitialized) application.libraryRepository.removeRemoteMirrorBook(identity, fixtureMirrorOwner)
        application.libraryRepository.removeFromLibrary(identity)
        deleteFixtureReaderState()
        deleteFixtureUpdateRows()
        deleteSessionsCreatedByThisJourney()
        if (sourceWasExcluded) restoreSourceExclusion()
        if (::fixtureMirrorOwner.isInitialized) deleteMirrorBinding(SOURCE_ID, fixtureMirrorOwner)
        if (fixtureHandoverCreated) application.sourceCredentials.restoreHandoverActivationSnapshot(SOURCE_ID, originalHandover)
        if (::originalLibraryPreferences.isInitialized) {
            application.libraryPreferencesRepository.updateRootNodes(originalLibraryPreferences.rootNodes)
            application.libraryPreferencesRepository.updateShowUpdatesOnly(originalLibraryPreferences.showUpdatesOnly)
        }
        restoreSourceAvailability()
        if (::originalDisplayPreferences.isInitialized) {
            application.displayController.setDisplayPreference(originalDisplayPreferences.displayPreference)
            application.displayController.setColorSchemePreference(originalDisplayPreferences.colorSchemePreference)
            application.displayController.setDynamicColorEnabled(originalDisplayPreferences.dynamicColorEnabled)
        }
        if (::originalReaderPreferences.isInitialized) {
            application.readerPreferencesRepository.update(originalReaderPreferences)
        }
        if (::fixtureArchive.isInitialized) fixtureArchive.delete()
    }

    @Test
    fun realAdmissionRetirementAndCompletionWithdrawOnlyDependentResults() {
        Phase2SourceGateway.useShortUpdateBaselineDirectory()
        refreshAndAwaitTerminalSession("baseline")
        Phase2SourceGateway.useAppendedUpdateDirectory()
        val update = refreshAndAwaitTerminalSession("append").updates.single { it.identity == identity }
        val repository = application.libraryRepository
        val u = SmartRuleNode.Predicate(SmartPredicate.HasUnresolvedUpdate)
        val source = SmartRuleNode.Predicate(SmartPredicate.SourceIn(setOf(SOURCE_ID)))
        val book = SmartRuleNode.Predicate(SmartPredicate.TitleContains(setOf(fixtureBook.title)))
        val rules = mapOf("positive" to u, "negative" to SmartRuleNode.Not(u), "independent" to SmartRuleNode.Any(listOf(source, u)))
        val prefix = java.util.UUID.randomUUID().toString()
        val shelf = LibraryFlowController(repository, application.libraryPreferencesRepository)
        shelf.configureUpdateAccess(application)
        runBlocking {
            try {
                for ((name, node) in rules) {
                    repository.createSmartCollection(LibraryCollection(prefix + name, CollectionKind.SMART, name, null, 0),
                        SmartRule(root = SmartRuleNode.All(listOf(book, node))))
                }
                shelf.reload("failed")
                assertEquals(0, shelf.state.collectionCounts[prefix + "negative"])
                assertEquals(1, shelf.state.collectionCounts[prefix + "positive"])
                shelf.retireSourceDisplay(setOf(SOURCE_ID))
                assertEquals(1, shelf.state.collectionCounts[prefix + "independent"])
                assertEquals(null, shelf.state.collectionCounts[prefix + "negative"])
                shelf.selectCollection(prefix + "negative")
                shelf.reload("failed")
                assertTrue(shelf.state.entries.isEmpty() && !shelf.state.loading && shelf.state.failure == null)
                shelf.retireSourceDisplay(setOf(SOURCE_ID))
                assertTrue(shelf.state.loading)
                shelf.selectCollection(prefix + "positive")
                shelf.reload("failed")
                assertEquals(identity, shelf.state.entries.single().book.identity)
                val undo = requireNotNull(shelf.ignoreUpdate(application.updateCoordinator, update))
                assertTrue(shelf.state.entries.isEmpty())
                shelf.undoUpdate(application.updateCoordinator, undo)
                shelf.reload("failed")
                val authority = requireNotNull(application.updateReadAuthority(SOURCE_ID))
                for (id in update.newChapterIds) {
                    assertEquals(identity, shelf.state.entries.single().book.identity)
                    repository.markChapterCompleted(identity, id)
                    shelf.reconcileCompleted(application.updateCoordinator, identity, id, authority) { true }
                }
                assertTrue(shelf.state.entries.isEmpty())
                assertEquals(null, currentUpdate())
                assertEquals(0, Phase2SourceGateway.websiteMutationCount())
            } finally {
                for (name in rules.keys) repository.deleteCollection(prefix + name)
            }
        }
    }

    @Test
    fun signed_fixture_updates_integrate_with_library_root_without_website_writeback() {
        waitForText("书架")
        composeRule.onNodeWithTag("library-update-filter").assertIsDisplayed()

        Phase2SourceGateway.useShortUpdateBaselineDirectory()
        val baseline = refreshAndAwaitTerminalSession("baseline")
        assertEquals(UpdateSessionStates.COMPLETED, baseline.session?.state)
        assertTrue(baseline.session?.unavailableMirrorReasons.orEmpty().isEmpty())
        assertTrue(baseline.updates.none { it.identity == identity })
        val baselineItem = baseline.sessionItems.single { it.identity == identity }
        assertEquals("UNCHANGED", baselineItem.state)
        assertTrue(!baselineItem.anchor.isNullOrBlank())
        assertEquals(0, Phase2SourceGateway.websiteMutationCount())

        Phase2SourceGateway.useAppendedUpdateDirectory()
        val appended = refreshAndAwaitTerminalSession("appended directory")
        assertEquals(UpdateSessionStates.COMPLETED, appended.session?.state)
        assertEquals("UPDATED", appended.sessionItems.single { it.identity == identity }.state)
        val update = appended.updates.single { it.identity == identity }
        assertEquals(listOf("10002", "10003"), update.newChapterIds)
        assertEquals(0, Phase2SourceGateway.websiteMutationCount())
        waitForTag(updateRowTag)
        composeRule.onNodeWithTag("library-update-filter").performClick()
        waitForText("有更新")
        composeRule.onNodeWithText("有更新").performClick()
        waitForTag("library-filter-summary-edit")
        composeRule.onNodeWithTag("library-filter-summary-edit").performClick()
        composeRule.onNodeWithText("筛选与排序").assertIsDisplayed()
        composeRule.onNodeWithText("筛选").assertIsDisplayed()
        composeRule.onNodeWithText("排序").assertIsDisplayed()
        composeRule.onNodeWithText("全部").performClick()
        waitForTag(updateRowTag)

        composeRule.onNodeWithTag(updateActionsTag, useUnmergedTree = true).performClick()
        val ignoreLabel = composeRule.activity.getString(org.tsuyomi.feature.library.R.string.updates_ignore_current)
        waitForText(ignoreLabel)
        composeRule.onNodeWithText(ignoreLabel).performClick()
        waitUntil { currentUpdate() == null }
        waitForText("撤销")
        composeRule.onNodeWithText("撤销").performClick()
        waitUntil { currentUpdate() != null }
        waitForTag(updateRowTag)
        runBlocking {
            application.libraryRepository.ensureRemoteMirrorBinding(SOURCE_ID, fixturePackage.manifest.displayName, fixtureMirrorOwner)
            application.libraryRepository.upsertRemoteMirrorBook(fixtureBook, targetId = null, durableOwner = fixtureMirrorOwner)
            assertTrue(application.libraryRepository.removeFromLibrary(identity))
        }
        val denied = refreshAndAwaitTerminalSession("unaligned mirror only")
        val deniedSession = requireNotNull(denied.session)
        assertEquals(UpdateSessionStates.PARTIAL, deniedSession.state)
        assertEquals(0, deniedSession.total)
        assertEquals(listOf("mirror-reverification-required"), deniedSession.unavailableMirrorReasons)
        assertTrue(denied.sessionItems.isEmpty())
        assertEquals(0, Phase2SourceGateway.websiteMutationCount())

        runBlocking {
            application.libraryRepository.saveRemoteMirrorSnapshot(
                RemoteMirrorReplaceRequest(
                    SOURCE_ID, fixturePackage.manifest.displayName, listOf(RemoteMirrorBookSnapshot(fixtureBook, null)),
                    emptyList(), FIXTURE_TIME, durableOwner = fixtureMirrorOwner,
                ),
                mirrorAlignment = requireNotNull(SourceGatewayFactory.mirrorAlignment(application, fixturePackage)),
            )
        }
        val aligned = refreshAndAwaitTerminalSession("aligned mirror only")
        assertEquals(UpdateSessionStates.COMPLETED, aligned.session?.state)
        assertTrue(aligned.session?.unavailableMirrorReasons.orEmpty().isEmpty())
        assertEquals(identity, aligned.sessionItems.single().identity)
        assertEquals(update.newChapterIds, aligned.updates.single { it.identity == identity }.newChapterIds)
        composeRule.activityRule.scenario.recreate()
        val mirrorRoot = composeRule.onNodeWithTag("library-root-node-${libraryMirrorRootId(SOURCE_ID)}")
        waitUntil { mirrorRoot.isDisplayed() }
        mirrorRoot.assertIsDisplayed().performClick()
        waitForTag(updateRowTag)

        composeRule.onNodeWithTag(updateRowTag).performClick()
        waitForTag("detail-identity-module")
        assertEquals(
            "10001",
            runBlocking { application.libraryRepository.progress(identity)?.locator?.document?.contentId },
        )
        assertEquals(0, Phase2SourceGateway.websiteMutationCount())
        composeRule.onNodeWithContentDescription("返回").performClick()
        waitForTag(updateRowTag)

        completeChapter("10003")
        waitUntil {
            runBlocking { application.libraryRepository.completedChapterIds(identity) } == setOf("10003") &&
                currentUpdate() != null
        }

        completeChapter("10002")
        waitUntil {
            runBlocking { application.libraryRepository.completedChapterIds(identity) } == setOf("10002", "10003") &&
                currentUpdate() == null
        }
        assertEquals(0, Phase2SourceGateway.liveTransportRequestCount())
        assertEquals(0, Phase2SourceGateway.websiteMutationCount())
        composeRule.activityRule.scenario.recreate()
        waitUntil { currentUpdate() == null }
        if (InstrumentationRegistry.getArguments().getString("keep_p4c_review_state") == "true") {
            composeRule.onNodeWithContentDescription("返回").performClick()
            waitForTag("library-update-filter")
            prepareVisualReviewState()
        }
    }

    private fun completeChapter(chapterId: String) {
        runBlocking {
            val authority = requireNotNull(application.updateReadAuthority(identity.sourceId))
            application.libraryRepository.markChapterCompleted(identity, chapterId)
            application.updateCoordinator.reconcileCompleted(
                identity,
                setOf(chapterId),
                authority,
            )
        }
    }

    private fun prepareVisualReviewState() {
        runBlocking {
            deleteFixtureReaderState()
            deleteFixtureUpdateRows()
            deleteSessionsCreatedByThisJourney()
        }
        Phase2SourceGateway.useShortUpdateBaselineDirectory()
        val baseline = refreshAndAwaitTerminalSession("visual baseline")
        assertEquals(UpdateSessionStates.COMPLETED, baseline.session?.state)
        val item = baseline.sessionItems.single { it.identity == identity }
        assertEquals("UNCHANGED", item.state)
        assertTrue(!item.anchor.isNullOrBlank())
        assertTrue(baseline.updates.none { it.identity == identity })

        Phase2SourceGateway.useAppendedUpdateDirectory()
        val appended = refreshAndAwaitTerminalSession("visual append")
        assertEquals(UpdateSessionStates.COMPLETED, appended.session?.state)
        assertEquals("UPDATED", appended.sessionItems.single { it.identity == identity }.state)
        assertEquals(listOf("10002", "10003"), appended.updates.single { it.identity == identity }.newChapterIds)
        // Both refreshes above must succeed with mirror membership alone. Only local shelf
        // rows render the update badge, so restore the pin for the final visual check.
        runBlocking { application.libraryRepository.addToLibrary(fixtureBook) }
        waitForTag(updateRowTag)
        waitForText("+2")
        composeRule.onNodeWithText("+2").assertExists()
        assertEquals(0, Phase2SourceGateway.liveTransportRequestCount())
        assertEquals(0, Phase2SourceGateway.websiteMutationCount())
    }

    private fun refreshAndAwaitTerminalSession(step: String): UpdateSnapshot {
        val workManager = WorkManager.getInstance(application)
        fun manualWork() = workManager.getWorkInfosForUniqueWork(WorkManagerUpdateScheduler.ManualWorkName).get()
        val previousWorkIds = manualWork().mapTo(mutableSetOf()) { it.id }
        val previousSessionIds = updateSessionIds()
        composeRule.onNodeWithContentDescription("刷新").assertIsEnabled().performClick()

        var newWorkState: WorkInfo.State? = null
        var terminal: UpdateSnapshot? = null
        try {
            composeRule.waitUntil(timeoutMillis = SESSION_TIMEOUT_MILLIS) {
                val work = manualWork().singleOrNull { it.id !in previousWorkIds } ?: return@waitUntil false
                newWorkState = work.state
                if (!work.state.isFinished) return@waitUntil false
                assertEquals("$step: manual refresh worker", WorkInfo.State.SUCCEEDED, work.state)
                val snapshot = runBlocking { application.updateCoordinator.snapshots.first() }
                val session = snapshot.session
                check(session != null && session.id !in previousSessionIds && session.state in TERMINAL_SESSION_STATES) {
                    "$step: worker finished without a new terminal session (state=${session?.state})"
                }
                terminal = snapshot
                true
            }
        } catch (failure: ComposeTimeoutException) {
            throw AssertionError("$step: no completed manual refresh work (new work state=$newWorkState)", failure)
        }
        return requireNotNull(terminal)
    }

    private fun currentUpdate() = runBlocking {
        application.updateCoordinator.snapshots.first().updates.singleOrNull { it.identity == identity }
    }

    private fun waitForText(text: String) {
        composeRule.waitUntil(timeoutMillis = SESSION_TIMEOUT_MILLIS) {
            composeRule.onAllNodesWithText(text).fetchSemanticsNodes().isNotEmpty()
        }
    }

    private fun waitForTag(tag: String) {
        try {
            composeRule.waitUntil(timeoutMillis = SESSION_TIMEOUT_MILLIS) {
                composeRule.onAllNodesWithTag(tag).fetchSemanticsNodes().isNotEmpty()
            }
        } catch (failure: ComposeTimeoutException) {
            throw AssertionError("Missing $tag\n" + filterDiagnostics(), failure)
        }
    }

    /**
     * A missing-tag timeout used to report only the semantics tree, and that dump came back as a bare
     * root with no descendants, so the failure carried no evidence at all. These reads answer the two
     * questions the Library filter cases turn on: whether a selection reached the controller (it
     * persists `showUpdatesOnly`), and what the filter surface actually rendered.
     */
    private fun filterDiagnostics(): String = runBlocking {
        val persisted = application.libraryPreferencesRepository.preferences.first().showUpdatesOnly
        buildString {
            appendLine("persisted showUpdatesOnly = $persisted")
            appendLine("nodes 'library-filter-summary' = ${nodeCount("library-filter-summary")}")
            appendLine("nodes 'library-filter-summary-edit' = ${nodeCount("library-filter-summary-edit")}")
            appendLine("nodes 'library-update-filter' = ${nodeCount("library-update-filter")}")
            appendLine("nodes 'library-primary-tabs' = ${nodeCount("library-primary-tabs")}")
            appendLine("nodes text '有更新' = ${composeRule.onAllNodesWithText("有更新").fetchSemanticsNodes().size}")
            append("root tree:\n")
            append(composeRule.onAllNodes(isRoot(), useUnmergedTree = true).printToString())
        }
    }

    private fun nodeCount(tag: String): Int =
        composeRule.onAllNodesWithTag(tag, useUnmergedTree = true).fetchSemanticsNodes().size

    private fun waitUntil(condition: () -> Boolean) {
        composeRule.waitUntil(timeoutMillis = SESSION_TIMEOUT_MILLIS, condition = condition)
    }

    private suspend fun installSignedFixture() {
        val controller = SourceInstallController(composeRule.activity, application.libraryRepository)
        val existing = controller.activateInstalledSource(SOURCE_ID)
        val packageInfo = if (existing?.packageSha256 == FIXTURE_SHA256) {
            existing
        } else {
            fixtureArchive = File(composeRule.activity.cacheDir, "updates-production-fixture.hxp")
            composeRule.activity.assets.open("wenku8-fixture.hxp").use { input ->
                fixtureArchive.outputStream().use(input::copyTo)
            }
            controller.prepare(Uri.fromFile(fixtureArchive), composeRule.activity.contentResolver)
            check(controller.state is BrowseUiState.Approval) {
                "Signed Wenku8 fixture was not prepared: ${controller.state}"
            }
            controller.approve(allowDowngrade = false)
            requireNotNull(controller.activePackage)
        }
        check(packageInfo.packageSha256 == FIXTURE_SHA256) { "Unexpected signed fixture digest" }
        fixturePackage = packageInfo
        // Start a fresh, signed-out private partition before the first baseline. Never manufacture
        // an account or clear an occupied credential partition to obtain mirror alignment.
        val credentials = application.sourceCredentials
        val binding = SourceGatewayFactory.handoverBinding(packageInfo)
        val state = credentials.handoverState(SOURCE_ID)
        check(state.kind == SourceCredentialHandoverKind.READY)
        check(state.binding == null || state.binding == binding)
        check(state.stableUid == null && packageInfo.manifest.capabilities.cookies.origins.all { origin ->
            credentials.getSnapshot(SourceCredentialPartition(SOURCE_ID, origin)) == null
        })
        originalHandover = credentials.handoverActivationSnapshot(SOURCE_ID)
        check(credentials.clearHandover(binding, state.generation))
        fixtureHandoverCreated = true
        fixtureMirrorOwner = SourceGatewayFactory.durableOwner(application, packageInfo)
        val availability = application.libraryRepository.sourceAvailability(SOURCE_ID)
        application.libraryRepository.setSourceAvailability(
            sourceId = SOURCE_ID,
            version = packageInfo.manifest.version.original,
            available = true,
            generation = (availability?.generation ?: 0L) + 1L,
        )
    }

    private suspend fun deleteFixtureUpdateRows() {
        application.databaseForTesting.withTransaction {
            val database = application.databaseForTesting.openHelper.writableDatabase
            database.execSQL(
                "DELETE FROM update_ignore_undos WHERE source_id = ? AND remote_book_id = ?",
                arrayOf(SOURCE_ID, REMOTE_BOOK_ID),
            )
            database.execSQL(
                "DELETE FROM unresolved_updates WHERE source_id = ? AND remote_book_id = ?",
                arrayOf(SOURCE_ID, REMOTE_BOOK_ID),
            )
            database.execSQL(
                "DELETE FROM update_baselines WHERE source_id = ? AND remote_book_id = ?",
                arrayOf(SOURCE_ID, REMOTE_BOOK_ID),
            )
            database.execSQL(
                "DELETE FROM update_book_exclusions WHERE source_id = ? AND remote_book_id = ?",
                arrayOf(SOURCE_ID, REMOTE_BOOK_ID),
            )
        }
    }

    private suspend fun deleteFixtureReaderState() {
        application.databaseForTesting.withTransaction {
            val database = application.databaseForTesting.openHelper.writableDatabase
            database.execSQL(
                "DELETE FROM completed_chapters WHERE source_id = ? AND remote_book_id = ?",
                arrayOf(SOURCE_ID, REMOTE_BOOK_ID),
            )
            database.execSQL(
                "DELETE FROM reading_progress WHERE source_id = ? AND remote_book_id = ?",
                arrayOf(SOURCE_ID, REMOTE_BOOK_ID),
            )
            database.execSQL(
                "DELETE FROM reader_history WHERE source_id = ? AND remote_book_id = ?",
                arrayOf(SOURCE_ID, REMOTE_BOOK_ID),
            )
        }
    }

    private fun updateSessionIds(): Set<String> = buildSet {
        application.databaseForTesting.openHelper.readableDatabase.query("SELECT session_id FROM update_sessions").use { cursor ->
            while (cursor.moveToNext()) add(cursor.getString(0))
        }
    }

    private suspend fun deleteSessionsCreatedByThisJourney() {
        val created = updateSessionIds() - preexistingSessionIds
        if (created.isEmpty()) return
        application.databaseForTesting.withTransaction {
            val database = application.databaseForTesting.openHelper.writableDatabase
            created.forEach { sessionId ->
                database.execSQL("DELETE FROM update_session_items WHERE session_id = ?", arrayOf(sessionId))
                database.execSQL("DELETE FROM update_sessions WHERE session_id = ?", arrayOf(sessionId))
            }
        }
    }

    private fun sourceIsExcluded(): Boolean = application.databaseForTesting.openHelper.readableDatabase.query(
        "SELECT 1 FROM update_source_exclusions WHERE source_id = ?",
        arrayOf(SOURCE_ID),
    ).use { it.moveToFirst() }

    private suspend fun deleteSourceExclusion() {
        application.databaseForTesting.withTransaction {
            application.databaseForTesting.openHelper.writableDatabase.execSQL("DELETE FROM update_source_exclusions WHERE source_id = ?", arrayOf(SOURCE_ID))
        }
    }

    private suspend fun restoreSourceExclusion() {
        application.databaseForTesting.withTransaction {
            application.databaseForTesting.openHelper.writableDatabase.execSQL(
                "INSERT OR IGNORE INTO update_source_exclusions(source_id) VALUES (?)",
                arrayOf(SOURCE_ID),
            )
        }
    }
    private suspend fun restoreSourceAvailability() {
        val original = originalSourceAvailability
        if (original != null) {
            application.libraryRepository.setSourceAvailability(
                sourceId = original.sourceId,
                version = original.verifiedVersion,
                available = original.available,
                generation = original.generation,
            )
        } else {
            application.databaseForTesting.withTransaction {
                application.databaseForTesting.openHelper.writableDatabase.execSQL("DELETE FROM source_availability WHERE source_id = ?", arrayOf(SOURCE_ID))
            }
        }
    }


    private suspend fun deleteMirrorBinding(sourceId: String, owner: String) = application.databaseForTesting.withTransaction {
        application.databaseForTesting.openHelper.writableDatabase.execSQL(
            "DELETE FROM protected_source_observations WHERE source_id = ? AND durable_owner = ? AND kind = 'favorites-actor'",
            arrayOf(sourceId, owner),
        )
        application.databaseForTesting.openHelper.writableDatabase.execSQL(
            "DELETE FROM remote_mirror_bindings WHERE source_id = ? AND durable_owner = ?", arrayOf(sourceId, owner),
        )
    }



    private companion object {
        const val SOURCE_ID = "org.tsuyomi.wenku8"
        const val REMOTE_BOOK_ID = "1234"
        const val FIXTURE_SHA256 = "36db147337636ddc1b5bb00a979e42bb82e97f419ab374c6a5cb62ce852d6af6"
        const val SESSION_TIMEOUT_MILLIS = 45_000L
        val FIXTURE_TIME: Instant = Instant.parse("2026-09-07T00:00:00Z")
        val TERMINAL_SESSION_STATES = setOf(
            UpdateSessionStates.COMPLETED,
            UpdateSessionStates.PARTIAL,
            UpdateSessionStates.FAILED,
            UpdateSessionStates.CANCELLED,
        )
    }
}
