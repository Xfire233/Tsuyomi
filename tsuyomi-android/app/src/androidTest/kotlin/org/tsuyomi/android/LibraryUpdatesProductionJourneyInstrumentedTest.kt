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
    private var mirrorBindingExisted = false
    private lateinit var fixtureMirrorOwner: String
    private var previousMirrorOwner: String? = null
    private var mirrorOwnerSeeded = false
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
        mirrorBindingExisted = application.libraryRepository.remoteMirrorBindings()
            .any { it.sourceId == SOURCE_ID }
        fixtureSetupStarted = true
        application.libraryPreferencesRepository.updateShowUpdatesOnly(false)
        deleteFixtureUpdateRows()
        if (sourceWasExcluded) deleteSourceExclusion()
        deleteFixtureReaderState()
        application.libraryRepository.removeRemoteMirrorBook(identity)
        application.libraryRepository.removeFromLibrary(identity)
        installSignedFixture()
        // Approval creates the binding; the update scan also requires its durable owner on first refresh.
        seedFixtureMirrorOwner()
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
        application.libraryRepository.removeRemoteMirrorBook(identity)
        application.libraryRepository.removeFromLibrary(identity)
        deleteFixtureReaderState()
        deleteFixtureUpdateRows()
        deleteSessionsCreatedByThisJourney()
        if (sourceWasExcluded) restoreSourceExclusion()
        if (mirrorOwnerSeeded) restoreFixtureMirrorOwner()
        if (!mirrorBindingExisted) deleteMirrorBinding(SOURCE_ID)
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
    fun signed_fixture_updates_integrate_with_library_root_without_website_writeback() {
        waitForText("书架")
        composeRule.onNodeWithTag("library-update-filter").assertIsDisplayed()

        val baseline = runBlocking {
            check(application.libraryRepository.remoteMirrorBindings().none { it.sourceId == UNINSTALLED_MIRROR })
            application.libraryRepository.ensureRemoteMirrorBinding(UNINSTALLED_MIRROR, "未安装的测试来源")
            try {
                Phase2SourceGateway.useShortUpdateBaselineDirectory()
                refreshAndAwaitTerminalSession("baseline")
            } finally {
                deleteMirrorBinding(UNINSTALLED_MIRROR)
            }
        }
        assertEquals(UpdateSessionStates.PARTIAL, baseline.session?.state)
        assertEquals(listOf("source-not-installed"), baseline.session?.unavailableMirrorReasons)
        assertTrue(baseline.sessionItems.none { it.identity.sourceId == UNINSTALLED_MIRROR })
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
            application.libraryRepository.upsertRemoteMirrorBook(fixtureBook, targetId = null)
            application.libraryRepository.removeFromLibrary(identity)
        }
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
            application.libraryRepository.markChapterCompleted(identity, chapterId)
            application.updateCoordinator.reconcileCompleted(
                identity,
                application.libraryRepository.completedChapterIds(identity),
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
        assertEquals(UpdateSessionStates.COMPLETED, refreshAndAwaitTerminalSession("visual baseline").session?.state)

        Phase2SourceGateway.useAppendedUpdateDirectory()
        assertEquals(UpdateSessionStates.COMPLETED, refreshAndAwaitTerminalSession("visual append").session?.state)
        waitForTag(updateRowTag)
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
        fixtureMirrorOwner = SourceGatewayFactory.durableOwner(application, packageInfo)
        val availability = application.libraryRepository.sourceAvailability(SOURCE_ID)
        application.libraryRepository.setSourceAvailability(
            sourceId = SOURCE_ID,
            version = packageInfo.manifest.version.original,
            available = true,
            generation = (availability?.generation ?: 0L) + 1L,
        )
        application.libraryRepository.ensureRemoteMirrorBinding(SOURCE_ID, packageInfo.manifest.displayName)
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


    private suspend fun deleteMirrorBinding(sourceId: String) = application.databaseForTesting.withTransaction {
        application.databaseForTesting.openHelper.writableDatabase.execSQL(
            "DELETE FROM remote_mirror_bindings WHERE source_id = ?", arrayOf(sourceId),
        )
    }

    private suspend fun seedFixtureMirrorOwner() = application.databaseForTesting.withTransaction {
        val database = application.databaseForTesting.openHelper.writableDatabase
        previousMirrorOwner = database.query(
            "SELECT normalized_json FROM protected_source_observations WHERE source_id = ? AND kind = 'legacy-mirror-owner'",
            arrayOf(SOURCE_ID),
        ).use { cursor -> if (cursor.moveToFirst()) cursor.getString(0) else null }
        // Seed only this fixture's legacy owner, without replacing the shelf or touching credentials.
        database.execSQL(
            "INSERT OR IGNORE INTO protected_source_observations " +
                "(source_id, kind, package_sha256, effective_grant, credential_hmac, credential_revision, " +
                "owner_generation, normalized_json, observed_at_epoch_milli) VALUES (?, 'legacy-mirror-owner', '', '', '', '', 0, ?, 0)",
            arrayOf(SOURCE_ID, fixtureMirrorOwner),
        )
        setFixtureMirrorOwner(previousMirrorOwner, fixtureMirrorOwner)
        mirrorOwnerSeeded = true
    }

    private suspend fun restoreFixtureMirrorOwner() = application.databaseForTesting.withTransaction {
        setFixtureMirrorOwner(fixtureMirrorOwner, previousMirrorOwner)
    }

    private fun setFixtureMirrorOwner(expected: String?, owner: String?) {
        val database = application.databaseForTesting.openHelper.writableDatabase
        if (expected == null) return
        if (owner == null) {
            database.execSQL(
                "DELETE FROM protected_source_observations WHERE source_id = ? AND kind = 'legacy-mirror-owner' AND normalized_json = ?",
                arrayOf(SOURCE_ID, expected),
            )
        } else {
            database.execSQL(
                "UPDATE protected_source_observations SET normalized_json = ? WHERE source_id = ? AND kind = 'legacy-mirror-owner' AND normalized_json = ?",
                arrayOf(owner, SOURCE_ID, expected),
            )
        }
    }


    private companion object {
        const val SOURCE_ID = "org.tsuyomi.wenku8"
        const val UNINSTALLED_MIRROR = "fixture.update.uninstalled-mirror"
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
