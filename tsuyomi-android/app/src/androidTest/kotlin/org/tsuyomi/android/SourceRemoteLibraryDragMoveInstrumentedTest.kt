/*
 * SPDX-FileCopyrightText: 2026 Tsuyomi Contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package org.tsuyomi.android

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.isDisplayed
import androidx.compose.ui.test.longClick
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToIndex
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTouchInput
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModelStore
import androidx.navigation.NavHostController
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.rememberNavController
import androidx.test.ext.junit.runners.AndroidJUnit4
import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.tsuyomi.core.display.DisplayDecisionReason
import org.tsuyomi.core.display.DisplayEnvironment
import org.tsuyomi.core.display.DisplayEnvironmentProvider
import org.tsuyomi.core.display.DisplayProfile
import org.tsuyomi.core.display.MotionPolicy
import org.tsuyomi.core.preferences.DisplayPreference
import org.tsuyomi.core.preferences.DisplayPreferences
import org.tsuyomi.core.ui.layout.TsuyomiWindowSize
import org.tsuyomi.core.ui.theme.TsuyomiTheme
import org.tsuyomi.shared.backup.PortableReaderPreferences
import org.tsuyomi.shared.librarydomain.RemoteReconciliationState
import org.tsuyomi.shared.sourcecontract.RemoteLibraryMoveOutcome
import org.tsuyomi.shared.sourcecontract.RemoteLibraryMoveResult
import org.tsuyomi.shared.sourcecontract.RemoteLibraryPage
import org.tsuyomi.shared.sourcecontract.RemoteLibraryTargetsResult
import org.tsuyomi.shared.sourcecontract.RemoteTarget

@RunWith(AndroidJUnit4::class)
internal class SourceRemoteLibraryDragMoveInstrumentedTest : SourceFlowInstrumentedTestFixture() {
    @get:Rule
    val composeRule = createComposeRule()

    @Test
    fun groupedDropMovesOnceWhileCancelledDragAndDismissedPickerNeverWrite() = groupedDrop(clippedCopy = false)

    @Test
    fun partiallyVisibleBookCopiesToHighlightedLocalTargetWithoutWebsiteWrite() = groupedDrop(clippedCopy = true)

    private fun groupedDrop(clippedCopy: Boolean) {
        val source = SOURCE_FLOW_TEST_SOURCE_ID
        val origin = RemoteTarget("default", "默认书架")
        val destination = RemoteTarget("favorites", "特别收藏")
        val cancelled = summary(source, "55001", "保留原分组").copy(remoteTargetId = origin.targetId)
        val moved = summary(source, "55002", "移动此书").copy(remoteTargetId = origin.targetId)
        val missing = summary(source, "55003", "不再收藏").copy(remoteTargetId = if (clippedCopy) destination.targetId else origin.targetId)
        val others = (1..18).map { summary(source, "551$it", "未选择 $it").copy(remoteTargetId = origin.targetId) }
        val retained = listOf(cancelled) + others + moved
        var shelf = listOf(missing) + retained
        val writes = CopyOnWriteArrayList<Pair<String, String>>()
        val flow = controller {
            FakeSession(
                listRemote = { RemoteLibraryPage(shelf, null, true) },
                addRemote = { id, _ -> writes += id to "add"; error("COPY attempted ADD") },
                removeRemote = { id, _ -> writes += id to "remove"; error("COPY attempted REMOVE") },
                targetsResult = { RemoteLibraryTargetsResult(source, listOf(origin, destination)) },
                moveRemote = { id, target, token ->
                    directActionTokens.accept(source, id, token)
                    writes += id to target
                    RemoteLibraryMoveResult(summary(source, id, id).identity, target, RemoteLibraryMoveOutcome.APPLIED)
                },
            )
        }
        val application = context.applicationContext as TsuyomiApplication
        val preferences = application.libraryPreferencesRepository
        val grouping = runBlocking { preferences.preferences.first().websiteGroupingBySource[source] }
        lateinit var navigation: NavHostController
        val models = ViewModelStore()
        val covers = SourceCoverCache(context)
        val mounted = mutableStateOf(true)
        val environment = DisplayEnvironment(
            preferences = DisplayPreferences(displayPreference = DisplayPreference.STANDARD),
            effectiveProfile = DisplayProfile.STANDARD, decisionReason = DisplayDecisionReason.MANUAL_STANDARD,
            detectedDeviceLabel = null, dynamicColorEligible = false, dynamicColorEffective = false,
            effectiveDarkTheme = false, motionPolicy = MotionPolicy.STANDARD, redrawEpoch = 0L,
        )
        try {
            val installed = runBlocking(Dispatchers.Main.immediate) {
                val pkg = installFixture()
                fixtureInstaller.restoreInstalled()
                putCredential(source)
                flow.open(pkg)
                assertTrue(flow.refreshRemoteLibrarySnapshot(pkg) is RemoteLibrarySnapshotRefreshResult.Success)
                pkg
            }
            val libraryFlow = LibraryFlowController(library, preferences)
            val actor = SourceGatewayFactory.durableOwner(context, installed)
            libraryFlow.configureSourceReconciliationOwners { actor }
            runBlocking {
                assertTrue(libraryFlow.setWebsiteGroupingEnabled(source, true, "failed"))
                assertTrue(library.libraryEntries().isEmpty())
            }
            flow.remoteLibrary.onShelfChange = libraryFlow::bookChanged
            composeRule.setContent {
                if (mounted.value) DisplayEnvironmentProvider(environment) { TsuyomiTheme(environment) {
                    val nav = rememberNavController()
                    navigation = nav
                    val owner = remember(nav) { SourceRouteOwner(fixtureInstaller, flow, covers, nav, {}, library, {}) }
                    val local = remember { LocalBookFlow(application, SavedStateHandle()).also { models.put("local", it) } }
                    val imports = remember { PublicationImportCoordinator(application, SavedStateHandle()).also { models.put("imports", it) } }
                    CompositionLocalProvider(LocalDestinationScaffold provides DestinationScaffold(
                        TsuyomiWindowSize(400, 800), { _, _ -> }, { _, _, _ -> },
                    )) {
                        NavHost(nav, startDestination = Routes.libraryMirror(source)) {
                            sourceRoutes(nav, owner, libraryFlow, PortableReaderPreferences(), {}, { _, _, _, _, _ -> },
                                { _, _, _ -> }, {}, local, imports, sourceHomeList = { false })
                        }
                    }
                } }
            }
            val folderTag = "remote-library-folder-${destination.targetId}"
            val surface = composeRule.onNodeWithTag("library-book-surface")
            val peer = composeRule.onNodeWithTag("library-book-${cancelled.identity.storageKey}")
            val disappearing = composeRule.onNodeWithTag("library-book-${missing.identity.storageKey}")
            composeRule.waitUntil(5_000) { composeRule.onNodeWithTag(folderTag).isDisplayed() }
            surface.performScrollToIndex(1)
            if (clippedCopy) {
                val copy = composeRule.onNodeWithTag("remote-local-copy")
                val folder = composeRule.onNode(hasTestTag("remote-library-folder-${origin.targetId}") and hasAnyAncestor(hasTestTag("remote-drag-folders")))
                fun hold() {
                    val point = disappearing.assertIsDisplayed().fetchSemanticsNode().boundsInRoot.center
                    composeRule.onRoot().performTouchInput {
                        down(point)
                        advanceEventTime(1_000)
                        moveBy(Offset(0f, 80f), delayMillis = 120)
                    }
                    composeRule.waitUntil(5_000) { copy.isDisplayed() && folder.isDisplayed() }
                }
                hold()
                val shift = folder.fetchSemanticsNode().boundsInRoot.center.y - copy.fetchSemanticsNode().boundsInRoot.center.y
                composeRule.onRoot().performTouchInput { cancel() }
                val top = disappearing.fetchSemanticsNode().positionInRoot.y
                val edge = surface.fetchSemanticsNode().boundsInRoot.top
                surface.performSemanticsAction(SemanticsActions.ScrollBy) { it(0f, top - edge + shift) }
                val clipped = disappearing.fetchSemanticsNode()
                val hidden = clipped.boundsInRoot.top - clipped.positionInRoot.y
                assertTrue("hidden=$hidden, shift=$shift", hidden > 0f && clipped.boundsInRoot.height > 0f)
                hold()
                val website = folder.fetchSemanticsNode().boundsInRoot
                val local = copy.fetchSemanticsNode().boundsInRoot
                val point = Offset((maxOf(local.left, website.left) + minOf(local.right, website.right)) / 2, local.center.y)
                assertTrue("local=$local website=$website hidden=$hidden", local.contains(point) && website.contains(point + Offset(0f, hidden)))
                composeRule.onRoot().performTouchInput { moveTo(point) }
                val highlighted = copy.fetchSemanticsNode().config[SemanticsProperties.StateDescription]
                composeRule.onRoot().performTouchInput { up() }
                composeRule.waitUntil(5_000) { writes.isNotEmpty() || composeRule.onNodeWithText(context.getString(R.string.remote_library_copy_result, 1, 1)).isDisplayed() }
                assertEquals("COPY highlight=$highlighted", emptyList<Pair<String, String>>(), writes.toList())
                assertEquals("当前拖放目标", highlighted)
                assertEquals(listOf(missing.identity), runBlocking { library.libraryEntries().map { it.book.identity } })
                return
            }
            disappearing.performTouchInput { longClick() }
            peer.performClick()
            composeRule.onNodeWithText("已选择 2 项").assertIsDisplayed()
            // Replace the same owner's snapshot while another entry covers the selected route.
            composeRule.runOnIdle { navigation.navigate(Routes.libraryMirrorFolder(source, origin.targetId)) }
            composeRule.waitUntil(5_000) { composeRule.onNodeWithText(origin.displayName).isDisplayed() && peer.isDisplayed() }
            runBlocking(Dispatchers.Main.immediate) {
                shelf = retained
                assertTrue(flow.refreshRemoteLibrarySnapshot(installed) is RemoteLibrarySnapshotRefreshResult.Success)
                assertTrue(navigation.popBackStack())
            }
            composeRule.waitUntil(5_000) { composeRule.onNodeWithText("已选择 1 项").isDisplayed() }
            surface.performScrollToIndex(1)
            disappearing.assertDoesNotExist()
            peer.assertIsDisplayed()
            val last = composeRule.onNodeWithTag("library-book-${moved.identity.storageKey}")
            surface.performScrollToIndex(retained.size) // The full-span header occupies index zero.
            last.performClick()
            composeRule.onNodeWithText("已选择 2 项").assertIsDisplayed()
            fun dragOver(bookKey: String, targetTag: String) {
                val book = composeRule.onNodeWithTag("library-book-$bookKey")
                composeRule.waitUntil(5_000) { book.isDisplayed() }
                book.performTouchInput {
                    down(center)
                    advanceEventTime(1_000)
                    moveBy(Offset(0f, 100f), delayMillis = 120)
                }
                val target = if (targetTag == folderTag) {
                    composeRule.onNode(hasTestTag(folderTag) and hasAnyAncestor(hasTestTag("remote-drag-folders")))
                } else composeRule.onNodeWithTag(targetTag)
                composeRule.waitUntil(5_000) { target.isDisplayed() }
                val point = target.fetchSemanticsNode().boundsInRoot.center
                composeRule.onRoot().performTouchInput { moveTo(point) }
            }
            composeRule.onNodeWithTag(folderTag).assertDoesNotExist()
            val beforeCopy = runBlocking { requireNotNull(flow.remoteMirrorSnapshot(installed)).books.map { it.book.identity } }
            assertEquals(retained.map { it.identity }.toSet(), beforeCopy.toSet())
            dragOver(moved.identity.storageKey, "remote-local-copy")
            composeRule.onNodeWithTag("remote-remove").assertDoesNotExist()
            composeRule.onNodeWithTag(folderTag).assertDoesNotExist()
            composeRule.onRoot().performTouchInput { up() }
            val copied = context.getString(R.string.remote_library_copy_result, 2, 2)
            composeRule.waitUntil(5_000) { composeRule.onNodeWithText(copied).isDisplayed() }
            composeRule.onNodeWithContentDescription("退出选择").assertDoesNotExist()
            assertTrue(writes.isEmpty())
            runBlocking {
                assertEquals(setOf(cancelled.identity, moved.identity), library.libraryEntries().map { it.book.identity }.toSet())
                val mirror = requireNotNull(flow.remoteMirrorSnapshot(installed))
                assertEquals(beforeCopy, mirror.books.map { it.book.identity })
                assertTrue(mirror.books.all { it.targetId == origin.targetId })
                libraryFlow.reload("failed")
                libraryFlow.releaseBookLists(retainCaller = true)
            }
            surface.performScrollToIndex(1)
            dragOver(cancelled.identity.storageKey, folderTag)
            composeRule.onRoot().performTouchInput { cancel() }
            composeRule.onNodeWithTag("library-drag-preview").assertDoesNotExist()
            composeRule.onNodeWithContentDescription("移至网站分组").performClick()
            composeRule.onNodeWithTag("remote-move-target-${destination.targetId}").assertIsDisplayed()
            composeRule.onNodeWithText("取消").performClick()
            composeRule.onNodeWithContentDescription("退出选择").performClick()
            assertTrue(writes.isEmpty())
            assertEquals(setOf(cancelled.identity, moved.identity), libraryFlow.state.entries.map { it.book.identity }.toSet())

            surface.performScrollToIndex(retained.size)
            composeRule.onNodeWithTag(folderTag).assertDoesNotExist()
            dragOver(moved.identity.storageKey, folderTag)
            composeRule.onRoot().performTouchInput { up() }
            composeRule.waitUntil(5_000) { composeRule.onNodeWithText("移动网站收藏结果待确认").isDisplayed() }
            assertEquals(listOf(moved.identity.remoteBookId to destination.targetId), writes.toList())
            runBlocking {
                assertEquals(null, flow.remoteLibrary.reconciliation(installed, cancelled.identity))
                val record = requireNotNull(flow.remoteLibrary.reconciliation(installed, moved.identity))
                assertEquals(RemoteReconciliationState.UNRESOLVED, record.state)
                assertEquals(destination.targetId, record.targetId)
                assertEquals(destination.displayName, record.targetName)
                libraryFlow.configureSourceReconciliationOwners { throw android.database.sqlite.SQLiteException("failed read") }
                libraryFlow.reload("failed")
                assertEquals("failed", libraryFlow.state.refreshFailure)
                assertEquals(cancelled.identity, libraryFlow.state.entries.single().book.identity)
                libraryFlow.configureSourceReconciliationOwners { actor }
                libraryFlow.reload("failed")
                val card = libraryFlow.state.entries.single { it.book.identity == moved.identity }
                assertEquals(RemoteReconciliationState.UNRESOLVED, card.reconciliation)
                assertEquals("MOVE", card.reconciliationOperation?.uppercase())
            }
        } finally {
            composeRule.runOnIdle { mounted.value = false }
            composeRule.waitForIdle()
            runBlocking(Dispatchers.Main.immediate) { models.clear(); flow.close(); covers.clear() }
            runBlocking {
                if (grouping == null) preferences.clearWebsiteGroupingOverride(source)
                else preferences.updateWebsiteGrouping(source, grouping)
            }
        }
    }
}
