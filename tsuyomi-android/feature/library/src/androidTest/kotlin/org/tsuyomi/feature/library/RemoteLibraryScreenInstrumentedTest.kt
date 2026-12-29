/*
 * SPDX-FileCopyrightText: 2026 Tsuyomi Contributors
 * SPDX-License-Identifier: Apache-2.0
 */

package org.tsuyomi.feature.library

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.DeviceConfigurationOverride
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.ForcedSize
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.isDisplayed
import androidx.compose.ui.test.FontScale
import androidx.compose.ui.test.then
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.hasScrollToNodeAction
import androidx.compose.ui.test.filterToOne
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.junit4.StateRestorationTester
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.longClick
import androidx.compose.ui.test.down
import androidx.compose.ui.test.moveBy
import androidx.compose.ui.test.up
import androidx.compose.ui.test.advanceEventTime
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToIndex
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import kotlin.math.abs
import org.junit.Test
import org.junit.runner.RunWith
import java.time.Instant
import org.tsuyomi.core.preferences.ColorSchemePreference
import org.tsuyomi.core.display.DisplayDecisionReason
import org.tsuyomi.core.display.DisplayEnvironment
import org.tsuyomi.core.display.DisplayEnvironmentProvider
import org.tsuyomi.core.preferences.DisplayPreference
import org.tsuyomi.core.preferences.DisplayPreferences
import org.tsuyomi.core.display.DisplayProfile
import org.tsuyomi.core.display.MotionPolicy
import org.tsuyomi.core.media.api.CoverUiState
import org.tsuyomi.shared.librarydomain.LibraryBook
import org.tsuyomi.shared.librarydomain.LibraryEntry
import org.tsuyomi.core.media.api.FallbackSpec
import org.tsuyomi.core.ui.icons.TsuyomiIcons
import org.tsuyomi.core.ui.theme.TsuyomiTheme
import org.tsuyomi.core.ui.components.CoverCardPresentationProvider
import org.tsuyomi.shared.model.CoverCardPresentation

import org.tsuyomi.shared.model.BookIdentity
import androidx.compose.ui.unit.dp
import org.tsuyomi.shared.sourcecontract.RemoteTarget
import org.tsuyomi.shared.sourcecontract.SourceBookSummary

@RunWith(AndroidJUnit4::class)
class RemoteLibraryScreenInstrumentedTest {
    @get:Rule
    val composeRule = createComposeRule()

    @OptIn(ExperimentalTestApi::class)
    @Test
    fun groupedMirrorUsesFolderFirstSharedLibrarySurfaceWithoutPinAction() {
        var openedTarget: String? = null
        composeRule.setContent {
            DeviceConfigurationOverride(DeviceConfigurationOverride.ForcedSize(DpSize(840.dp, 900.dp))) {
            DisplayEnvironmentProvider(environment) {
                TsuyomiTheme(environment) {
                    RemoteLibraryScreen(sourceId = SourceId,
                    sourceName = "文库8",
                    books = books,
                    selectedIds = emptySet(),
                    state = RemoteLibraryViewState.CONTENT,
                    message = null, onNavigateUp = {},
                    onRefresh = {},
                    onToggleSelection = {},
                    onClearSelection = {},
                    onRequestCopy = {}, onOpenVerification = {},
                    onOpenBook = {},
                    targets = targets,
                    groupingEnabled = true,
                    onOpenTarget = { openedTarget = it },)
                }
            }
            }
        }

        composeRule.onNodeWithTag("remote-library-folder-favorites").assertIsDisplayed().performClick()
        assertEquals("favorites", openedTarget)
        composeRule.onNodeWithTag(remoteBookTestTag("1")).assertIsDisplayed()
        val viewportWidth = composeRule.onRoot().fetchSemanticsNode().boundsInRoot.width
        val cardWidth = composeRule.onNodeWithTag(remoteBookTestTag("1")).fetchSemanticsNode().boundsInRoot.width
        val cellFraction = cardWidth / viewportWidth
        assertTrue("Wide grid cell occupies $cellFraction of the viewport", cellFraction in (150f / 840f)..(200f / 840f))
        composeRule.onNodeWithContentDescription("更多操作").performClick()
        composeRule.onNodeWithText("固定到快捷书架").assertDoesNotExist()
        composeRule.onNodeWithText("全部复制到本地书架").assertIsDisplayed()
    }

    @OptIn(ExperimentalTestApi::class)
    @Test
    fun einkRetainedMirrorStatusPagesReachExplicitBookSelectionWithoutLocalRemovalPermission() {
        val book = books.first()
        var selectedIds by mutableStateOf(emptySet<String>())
        var copies = 0
        var opens = 0
        var retries = 0
        val einkEnvironment = environment.copy(
            preferences = environment.preferences.copy(displayPreference = DisplayPreference.EINK),
            effectiveProfile = DisplayProfile.EINK, decisionReason = DisplayDecisionReason.MANUAL_EINK,
            motionPolicy = MotionPolicy.INSTANT)
        var currentEnvironment by mutableStateOf(einkEnvironment)
        composeRule.setContent {
            DeviceConfigurationOverride(DeviceConfigurationOverride.ForcedSize(DpSize(320.dp, 480.dp))
                .then(DeviceConfigurationOverride.FontScale(2f))) {
                DisplayEnvironmentProvider(currentEnvironment) {
                    TsuyomiTheme(currentEnvironment) {
                        RemoteLibraryScreen(SourceId, "文库8", listOf(book), selectedIds, RemoteLibraryViewState.CONTENT,
                            message = (0..39).joinToString("\n") { "cause-$it" }, onNavigateUp = {}, onRefresh = { retries++ },
                        onToggleSelection = { selectedIds = setOf(remoteLibrarySelectionId(it)) }, onClearSelection = { selectedIds = emptySet() },
                        onRequestCopy = { copies++ }, onOpenVerification = {}, onOpenBook = { opens++ },
                        refreshFailure = true)
                    }
                }
            }
        }
        var sawCauseEnd = false
        var pages = 0
        val bookCard = composeRule.onNodeWithTag(remoteBookTestTag(book.identity.remoteBookId))
        while (!bookCard.isDisplayed()) {
            sawCauseEnd = sawCauseEnd || composeRule.onNodeWithText("cause-39", substring = true).isDisplayed()
            composeRule.onAllNodes(hasScrollToNodeAction()).assertCountEquals(0)
            composeRule.onNodeWithText("下一页").assertIsEnabled().performClick()
            pages++
            assertTrue("Mirror selection was unreachable", pages < 200)
        }
        assertTrue(sawCauseEnd)
        composeRule.onAllNodes(hasScrollToNodeAction()).assertCountEquals(0)
        bookCard.assertIsDisplayed().performTouchInput { longClick() }
        composeRule.runOnIdle {
            assertEquals(setOf(remoteLibrarySelectionId(book)), selectedIds)
            assertEquals(0, opens)
        }
        composeRule.onNodeWithText("选择").assertDoesNotExist()
        composeRule.onNodeWithTag("library-drag-preview").assertDoesNotExist()
        composeRule.onNodeWithTag("library-delete-drop-target").assertDoesNotExist()
        composeRule.runOnIdle { currentEnvironment = environment }
        composeRule.waitForIdle()
        composeRule.runOnIdle { currentEnvironment = einkEnvironment }
        composeRule.waitForIdle()
        bookCard.assertIsDisplayed()
        composeRule.runOnIdle { assertEquals(setOf(remoteLibrarySelectionId(book)), selectedIds) }
        composeRule.onNodeWithContentDescription("复制所选到本地书架").performClick()
        assertEquals(1, copies)
        assertEquals(0, retries)
    }

    @Test
    fun failedRefreshKeepsFiveBooksAndCountWithLocalizedCauseUntilExplicitRetry() {
        val retained = (1..5).map { number ->
            SourceBookSummary(BookIdentity.Remote(SourceId, number.toString()), "收藏$number", null, null, "https://example.com/$number")
        }
        var state by mutableStateOf(RemoteLibraryViewState.CONTENT)
        var refreshes = 0
        composeRule.setContent {
            DisplayEnvironmentProvider(environment) {
                TsuyomiTheme(environment) {
                    RemoteLibraryScreen(sourceId = SourceId,
                    sourceName = "文库8",
                    books = if (state == RemoteLibraryViewState.EMPTY) emptyList() else retained,
                    selectedIds = emptySet(),
                    state = state,
                    message = if (state == RemoteLibraryViewState.CONTENT) "网络不可用。" else null,
                    refreshFailure = state == RemoteLibraryViewState.CONTENT,
                    unresolvedBookOperations = mapOf("1" to "ADD"), onNavigateUp = {},
                    onRefresh = { refreshes++; state = RemoteLibraryViewState.EMPTY },
                    onToggleSelection = {},
                    onClearSelection = {},
                    onRequestCopy = {}, onOpenVerification = {},
                    onOpenBook = {},)
                }
            }
        }
        composeRule.onNodeWithText("文库8 · 5 本").assertIsDisplayed()
        retained.forEach { composeRule.onNodeWithTag(libraryBookTestTag(it.identity)).assertIsDisplayed() }
        composeRule.onNodeWithText("网络不可用。").assertIsDisplayed()
        composeRule.onNodeWithContentDescription("加入网站收藏结果待确认", useUnmergedTree = true).assertIsDisplayed()
        composeRule.onNodeWithText("重试读取").performClick()
        assertEquals(1, refreshes)
        composeRule.onNodeWithText("网站收藏为空").assertIsDisplayed()
        composeRule.onNodeWithTag(remoteBookTestTag("1")).assertDoesNotExist()
    }
    @Test
    fun refreshErrorWithoutPreviousRowsShowsFullErrorAndRetry() {
        var retries = 0
        composeRule.setContent {
            DisplayEnvironmentProvider(environment) {
                TsuyomiTheme(environment) {
                    RemoteLibraryScreen(sourceId = SourceId,
                    sourceName = "文库8",
                    books = emptyList(),
                    selectedIds = emptySet(),
                    state = RemoteLibraryViewState.ERROR,
                    message = "网络不可用。", onNavigateUp = {},
                    onRefresh = { retries++ },
                    onToggleSelection = {},
                    onClearSelection = {},
                    onRequestCopy = {}, onOpenVerification = {},
                    onOpenBook = {},)
                }
            }
        }
        composeRule.onNodeWithText("网站收藏读取失败").assertIsDisplayed()
        composeRule.onNodeWithText("网络不可用。").assertIsDisplayed()
        composeRule.onNodeWithTag(remoteBookTestTag("1")).assertDoesNotExist()
        composeRule.onNodeWithText("重试读取").performClick()
        assertEquals(1, retries)
    }

    @Test
    fun simpleMirrorAggregatesBooksAndOffersGroupingOptInWithoutFolderChrome() {
        var groupingEnabled: Boolean? = null
        composeRule.setContent {
            DisplayEnvironmentProvider(environment) {
                TsuyomiTheme(environment) {
                    RemoteLibraryScreen(sourceId = SourceId,
                    sourceName = "文库8",
                    books = books,
                    selectedIds = emptySet(),
                    state = RemoteLibraryViewState.CONTENT,
                    message = null, onNavigateUp = {},
                    onRefresh = {},
                    onToggleSelection = {},
                    onClearSelection = {},
                    onRequestCopy = {}, onOpenVerification = {},
                    onOpenBook = {},
                    targets = targets,
                    groupingEnabled = false,
                    onGroupingEnabledChange = { groupingEnabled = it },)
                }
            }
        }

        composeRule.onNodeWithText("网站收藏").assertIsDisplayed()
        composeRule.onNodeWithTag("remote-library-folder-favorites").assertDoesNotExist()
        composeRule.onNodeWithTag(remoteBookTestTag("1")).assertIsDisplayed()
        composeRule.onNodeWithContentDescription("更多操作").performClick()
        composeRule.onNodeWithText("启用网站分组").assertIsDisplayed().performClick()
        assertEquals(true, groupingEnabled)
    }

    @Test
    fun multiBookSelectionExposesSingleBookWebsiteBoundary() {
        composeRule.setContent {
            DisplayEnvironmentProvider(environment) {
                TsuyomiTheme(environment) {
                    RemoteLibraryScreen(sourceId = SourceId,
                    sourceName = "文库8",
                    books = books,
                    selectedIds = books.mapTo(linkedSetOf(), ::remoteLibrarySelectionId),
                    state = RemoteLibraryViewState.CONTENT,
                    message = null, onNavigateUp = {},
                    onRefresh = {},
                    onToggleSelection = {},
                    onClearSelection = {},
                    onRequestCopy = {}, onOpenVerification = {},
                    onOpenBook = {},
                    targets = targets,)
                }
            }
        }

        composeRule.onNodeWithText("批量复制；网站移动/移除仅限单本").assertIsDisplayed()
    }

    @Test
    fun singleSelectionExposesLabelledMoveAndRemoveActions() {
        var movedBookId: String? = null
        var removedBookId: String? = null
        composeRule.setContent {
            DisplayEnvironmentProvider(environment) {
                TsuyomiTheme(environment) {
                    RemoteLibraryScreen(sourceId = SourceId,
                    sourceName = "文库8",
                    books = books,
                    selectedIds = setOf(remoteLibrarySelectionId(books.first())),
                    state = RemoteLibraryViewState.CONTENT,
                    message = null, onNavigateUp = {},
                    onRefresh = {},
                    onToggleSelection = {},
                    onClearSelection = {},
                    onRequestCopy = {}, onOpenVerification = {},
                    onOpenBook = {},
                    groupingEnabled = true,
                    onRequestMoveBook = { book, target ->
                        assertEquals(null, target)
                        movedBookId = book.identity.remoteBookId
                    },
                    onRequestRemoveBook = { removedBookId = it.identity.remoteBookId },)
                }
            }
        }

        composeRule.onNodeWithContentDescription("移至网站分组").performClick()
        composeRule.onNodeWithContentDescription("更多操作").performClick()
        composeRule.onAllNodesWithText("从文库8取消收藏").filterToOne(hasClickAction()).performClick()
        assertEquals("1", movedBookId)
        assertEquals("1", removedBookId)
    }

    @Test
    fun simpleModeKeepsRemoveButHidesMoveForSingleSelection() {
        composeRule.setContent {
            DisplayEnvironmentProvider(environment) {
                TsuyomiTheme(environment) {
                    RemoteLibraryScreen(sourceId = SourceId,
                    sourceName = "文库8",
                    books = books,
                    selectedIds = setOf(remoteLibrarySelectionId(books.first())),
                    state = RemoteLibraryViewState.CONTENT,
                    message = null, onNavigateUp = {},
                    onRefresh = {},
                    onToggleSelection = {},
                    onClearSelection = {},
                    onRequestCopy = {}, onOpenVerification = {},
                    onOpenBook = {},
                    groupingEnabled = false,)
                }
            }
        }

        composeRule.onNodeWithContentDescription("移至网站分组").assertDoesNotExist()
        composeRule.onNodeWithContentDescription("从文库8取消收藏").assertIsDisplayed()
    }

    @Test
    fun remoteRemoveRequiresVerbAndEffectSpecificConfirmation() {
        var confirmedBookId: String? = null
        var pendingRemoval by mutableStateOf<SourceBookSummary?>(books.first())
        composeRule.setContent {
            DisplayEnvironmentProvider(environment) {
                TsuyomiTheme(environment) {
                    RemoteLibraryScreen(sourceId = SourceId,
                    sourceName = "文库8",
                    books = books,
                    selectedIds = emptySet(),
                    state = RemoteLibraryViewState.CONTENT,
                    message = null, onNavigateUp = {},
                    onRefresh = {},
                    onToggleSelection = {},
                    onClearSelection = {},
                    onRequestCopy = {}, onOpenVerification = {},
                    onOpenBook = {},
                    removeConfirmationBook = pendingRemoval,
                    onDismissRemoveConfirmation = { pendingRemoval = null },
                    onConfirmRemove = { confirmedBookId = it.identity.remoteBookId },)
                }
            }
        }

        composeRule.onAllNodesWithText("从文库8取消收藏").filterToOne(hasClickAction()).assertIsDisplayed()
        composeRule.onNodeWithText("取消").performClick()
        assertEquals(null, confirmedBookId)
        composeRule.onAllNodesWithText("从文库8取消收藏").filterToOne(hasClickAction()).assertDoesNotExist()
        composeRule.runOnIdle { pendingRemoval = books.first() }
        composeRule.onAllNodesWithText("从文库8取消收藏").filterToOne(hasClickAction()).performClick()
        assertEquals("1", confirmedBookId)
    }

    @Test
    fun stationaryLongPressSelectsBeforeMovementRevealsDistinctDragTargets() {
        var selectedIds by mutableStateOf(emptySet<String>())
        composeRule.setContent {
            DisplayEnvironmentProvider(environment) {
                TsuyomiTheme(environment) {
                    RemoteLibraryScreen(sourceId = SourceId,
                    sourceName = "文库8",
                    books = books,
                    selectedIds = selectedIds,
                    state = RemoteLibraryViewState.CONTENT,
                    message = null, onNavigateUp = {},
                    onRefresh = {},
                    onToggleSelection = { book ->
                        val selectionId = remoteLibrarySelectionId(book)
                        selectedIds = if (selectionId in selectedIds) {
                            selectedIds - selectionId
                        } else {
                            selectedIds + selectionId
                        }
                    },
                    onClearSelection = { selectedIds = emptySet() },
                    onRequestCopy = {}, onOpenVerification = {},
                    onOpenBook = {},)
                }
            }
        }

        val book = composeRule.onNodeWithTag(remoteBookTestTag("1"))
        book.performSemanticsAction(SemanticsActions.OnLongClick)
        composeRule.waitUntil(5_000) { selectedIds.size == 1 }
        composeRule.onNodeWithTag("library-drag-preview").assertDoesNotExist()
        composeRule.onNodeWithTag("remote-local-copy").assertDoesNotExist()
        book.performTouchInput {
            down(center)
            advanceEventTime(1_000)
            moveBy(Offset(0f, 80f), delayMillis = 120)
        }
        composeRule.waitUntil(5_000) {
            composeRule.onAllNodesWithTag("library-drag-preview").fetchSemanticsNodes().isNotEmpty()
        }
        composeRule.onNodeWithTag("remote-local-copy").assertExists()
        composeRule.onNodeWithText("网站收藏保持不变").assertIsDisplayed()
        composeRule.onNodeWithTag("remote-remove").assertExists()
        composeRule.onNodeWithText("本地书籍与数据保留").assertIsDisplayed()
        composeRule.onNodeWithTag("library-delete-drop-target").assertDoesNotExist()
        book.performTouchInput { up() }
    }

    @Test
    fun unselectedHoldOnlyAddsAndClearedBatchCannotDrop() {
        var selected by mutableStateOf(setOf(remoteLibrarySelectionId(books.first())))
        val copies = mutableListOf<Set<String>>()
        composeRule.setContent {
            DisplayEnvironmentProvider(environment) {
                TsuyomiTheme(environment) {
                    RemoteLibraryScreen(
                        sourceId = SourceId, sourceName = "文库8", books = books, selectedIds = selected,
                        state = RemoteLibraryViewState.CONTENT, message = null, onNavigateUp = {}, onRefresh = {},
                        onToggleSelection = { selected = selected + remoteLibrarySelectionId(it) },
                        onClearSelection = { selected = emptySet() }, onRequestCopy = { copies += selected },
                        onOpenVerification = {}, onOpenBook = {},
                    )
                }
            }
        }
        val second = composeRule.onNodeWithTag(remoteBookTestTag(books[1].identity.remoteBookId))
        val copy = composeRule.onNodeWithTag("remote-local-copy")
        fun drag() {
            second.performTouchInput { down(center); advanceEventTime(1_000); moveBy(Offset(1f, 1f)) }
            composeRule.onNodeWithText("已选择 2 项").assertIsDisplayed()
            composeRule.onRoot().performTouchInput { moveBy(Offset(0f, 90f)) }
        }
        drag()
        copy.assertDoesNotExist()
        composeRule.onRoot().performTouchInput { up() }
        drag()
        val point = copy.assertIsDisplayed().fetchSemanticsNode().boundsInRoot.center
        composeRule.onRoot().performTouchInput { moveTo(point) }
        composeRule.runOnIdle { selected = emptySet() }
        copy.assertDoesNotExist()
        composeRule.onRoot().performTouchInput { up() }
        assertTrue(copies.isEmpty())
    }

    @Test
    fun deepGroupedDragUsesVisibleDestinationsAndCopiesOnlyTheSelectedBatch() {
        val shelf = List(90) { index ->
            books.first().copy(identity = BookIdentity.Remote(SourceId, "$index"), title = "书籍 $index")
        }
        var selected by mutableStateOf(emptySet<String>())
        val groups = targets + List(6) { RemoteTarget("more-$it", "更多网站分组 $it") }
        val copies = mutableListOf<Set<String>>()
        val moves = mutableListOf<Pair<SourceBookSummary, RemoteTarget?>>()
        val removals = mutableListOf<SourceBookSummary>()
        composeRule.setContent {
            DisplayEnvironmentProvider(environment) {
                TsuyomiTheme(environment) {
                    RemoteLibraryScreen(
                        sourceId = SourceId, sourceName = "文库8", books = shelf, selectedIds = selected,
                        state = RemoteLibraryViewState.CONTENT, message = null, onNavigateUp = {}, onRefresh = {},
                        onToggleSelection = { book ->
                            val id = remoteLibrarySelectionId(book)
                            selected = if (id in selected) selected - id else selected + id
                        },
                        onClearSelection = { selected = emptySet() }, onRequestCopy = { copies += selected },
                        onOpenVerification = {}, onOpenBook = {}, groupingEnabled = true,
                        targets = groups, selectedTargetId = "default",
                        onRequestMoveBook = { book, target -> moves += book to target },
                        onRequestRemoveBook = { removals += it },
                    )
                }
            }
        }
        composeRule.onNodeWithContentDescription("切换布局").performClick()
        composeRule.onNodeWithTag("library-book-surface").performScrollToIndex(60)
        val book = composeRule.onNodeWithTag(remoteBookTestTag("61")).assertIsDisplayed()
        val original = book.fetchSemanticsNode().boundsInRoot
        val folder = composeRule.onNodeWithTag("remote-library-folder-favorites")
        val remove = composeRule.onNodeWithTag("remote-remove")
        val copy = composeRule.onNodeWithTag("remote-local-copy")
        fun dragOver(tag: String) {
            copy.assertDoesNotExist()
            book.performTouchInput {
                down(center)
                advanceEventTime(1_000)
                moveBy(Offset(0f, 80f), delayMillis = 120)
            }
            val destination = composeRule.onNodeWithTag(tag)
            composeRule.waitUntil(5_000) { destination.isDisplayed() }
            val target = destination.fetchSemanticsNode().boundsInRoot
            assertEquals(original, book.fetchSemanticsNode().boundsInRoot)
            composeRule.onRoot().performTouchInput { moveTo(target.center) }
        }
        dragOver("remote-library-folder-favorites")
        copy.assertIsDisplayed()
        remove.assertIsDisplayed()
        composeRule.onNodeWithTag("remote-library-folder-default").assertDoesNotExist()
        composeRule.onRoot().performTouchInput { cancel() }
        folder.assertDoesNotExist()
        remove.assertDoesNotExist()
        assertTrue(moves.isEmpty() && removals.isEmpty() && copies.isEmpty())
        dragOver("remote-library-folder-favorites")
        val row = composeRule.onNodeWithTag("remote-drag-folders").fetchSemanticsNode().boundsInRoot
        val last = composeRule.onNodeWithTag("remote-library-folder-more-5")
        last.assertDoesNotExist()
        composeRule.onRoot().performTouchInput { moveTo(Offset(row.right - 4f, row.center.y)) }
        composeRule.waitUntil(5_000) { last.isDisplayed() }
        val lastCenter = last.fetchSemanticsNode().boundsInRoot.center
        composeRule.onRoot().performTouchInput { moveTo(lastCenter); up() }
        dragOver("remote-remove")
        composeRule.onRoot().performTouchInput { up() }
        assertEquals(listOf(shelf[61] to groups.last()), moves)
        assertEquals(listOf(shelf[61]), removals)

        composeRule.onNodeWithTag(remoteBookTestTag("60")).performTouchInput { down(center); up() }
        val batch = setOf(remoteLibrarySelectionId(shelf[60]), remoteLibrarySelectionId(shelf[61]))
        assertEquals(batch, selected)
        dragOver("remote-local-copy")
        composeRule.onNodeWithText("网站操作仅支持单本").assertIsDisplayed()
        remove.assertDoesNotExist()
        folder.assertDoesNotExist()
        composeRule.onRoot().performTouchInput { up() }
        copy.assertDoesNotExist()
        assertEquals(listOf(batch), copies)
        dragOver("remote-local-copy")
        composeRule.runOnIdle { selected = emptySet() }
        composeRule.onRoot().performTouchInput { up() }
        assertEquals(listOf(batch), copies)
        assertEquals(1, moves.size)
        assertEquals(1, removals.size)
    }

    @Test
    fun listDragPreviewRetainsLeadingCoverAndCurrentTextStack() {
        composeRule.setContent {
            DisplayEnvironmentProvider(environment) {
                TsuyomiTheme(environment) {
                    LibraryBookDragPreview(
                        entries = listOf(shortcutEntry),
                        layout = LibraryLayout.LIST,
                        coverState = { CoverUiState.Fallback(FallbackSpec(it.book.title, SourceId)) },
                    )
                }
            }
        }

        val coverBounds = composeRule.onNodeWithTag("library-drag-preview-list-cover", useUnmergedTree = true)
            .fetchSemanticsNode().boundsInRoot
        assertTrue(kotlin.math.abs(coverBounds.width / coverBounds.height - 5f / 7f) < 0.02f)
        composeRule.onNodeWithText("快捷书籍").assertIsDisplayed()
        composeRule.onNodeWithText("测试作者").assertIsDisplayed()
        composeRule.onNodeWithText("未开始").assertIsDisplayed()
    }

    @Test
    fun compactDragPreviewRetainsHeadlineSupportingAndTrailingStructure() {
        composeRule.setContent {
            DisplayEnvironmentProvider(environment) {
                TsuyomiTheme(environment) {
                    LibraryBookDragPreview(
                        entries = listOf(shortcutEntry),
                        layout = LibraryLayout.COMPACT,
                        coverState = { CoverUiState.Fallback(FallbackSpec(it.book.title, SourceId)) },
                    )
                }
            }
        }

        composeRule.onNodeWithTag("library-drag-preview-compact-content").assertIsDisplayed()
        composeRule.onNodeWithText("快捷书籍").assertIsDisplayed()
        composeRule.onNodeWithText("测试作者").assertIsDisplayed()
        composeRule.onNodeWithText("★ 4").assertIsDisplayed()
    }

    @Test
    fun bookCenterAndInsertionEdgeResolveToMutuallyExclusiveDestinations() {
        val coordinator = LibraryDragCoordinator()
        val moving = BookIdentity.Remote(SourceId, "moving")
        val target = BookIdentity.Remote(SourceId, "target")
        coordinator.registerBook(target, index = 1, bounds = Rect(120f, 0f, 220f, 140f))
        coordinator.registerLibrary(Rect(0f, 0f, 300f, 500f), reorderEnabled = true)
        coordinator.start(
            subjectKey = "moving",
            positionInWindow = Offset(50f, 70f),
            payload = LibraryDragPayload.Books(setOf(moving)),
            canRemove = true,
            libraryReorderSource = true,
        )

        coordinator.moveTo(Offset(170f, 70f))
        assertEquals(target, coordinator.bookTargetIdentity)
        assertEquals(-1, coordinator.libraryInsertionIndex)

        coordinator.moveTo(Offset(125f, 70f))
        assertEquals(null, coordinator.bookTargetIdentity)
        assertEquals(1, coordinator.libraryInsertionIndex)

        coordinator.moveTo(Offset(170f, 70f))
        assertEquals(target, coordinator.bookTargetIdentity)
        assertEquals(-1, coordinator.libraryInsertionIndex)
    }

    @Test
    fun mirrorGridCardsAndDragPreviewFollowTheSelectedPresentation() {

        val coordinator = LibraryDragCoordinator()
        val presentation = mutableStateOf(CoverCardPresentation.STANDARD)
        val drops = mutableListOf<LibraryDropDestination>()
        coordinator.onDrop = { _, destination -> drops += destination }
        var mirrorVisible by mutableStateOf(true)
        val mirror = LibraryMirrorShortcut(
            sourceId = SourceId,
            targetId = null,
            label = "Wenku8 超长网站来源名称用于验证省略",
            count = 4,
            frozen = false,
        )
        composeRule.setContent {
            DisplayEnvironmentProvider(environment) {
                CoverCardPresentationProvider(presentation.value) {

                TsuyomiTheme(environment) {
                    Column(Modifier.width(180.dp)) {
                        if (mirrorVisible) {
                        LibraryRootNodeGridCard(
                            item = LibraryRootItem.Mirror(mirror),
                            index = 0,
                            selected = false,
                            selectionActive = false,
                            reorderEnabled = false,
                            dragCoordinator = coordinator,
                            onOpenCollection = {},
                            onOpenMirror = {},
                            onLongPressCollection = {},
                            onToggleCollectionSelection = {},
                        )
                        }
                        LibraryBookGridCard(
                            entry = shortcutEntry,
                            update = null,
                            index = 1,
                            selected = false,
                            selectionActive = false,
                            selectedBookIds = emptySet(),
                            dragCoordinator = coordinator,
                            dragEnabled = false,
                            canRemove = false,
                            coverState = { CoverUiState.Fallback(FallbackSpec(it.book.title, SourceId)) },
                            onCoverVisibility = { _, _ -> },
                            onOpenBook = {},
                            onLongPressBook = {},
                            onToggleBookSelection = {},
                            onIgnoreUpdate = {},
                        )
                        LibraryBookDragPreview(
                            entries = listOf(shortcutEntry.copy(book = shortcutEntry.book.copy(title = "拖拽预览书籍"))),
                            layout = LibraryLayout.GRID,
                            coverState = {
                                CoverUiState.Fallback(FallbackSpec(it.book.title, SourceId))
                            },
                        )

                    }
                }
                }

            }
        }

        val standardRootBounds = composeRule.onNodeWithTag("library-root-node-${libraryMirrorRootId(SourceId)}")
            .fetchSemanticsNode().boundsInRoot
        val standardBookBounds = composeRule.onNodeWithTag(remoteBookTestTag("shortcut-book"))
            .fetchSemanticsNode().boundsInRoot
        val standardDragPreviewBounds = composeRule.onNodeWithTag("library-drag-preview-grid-content")
            .fetchSemanticsNode().boundsInRoot
        assertTrue(abs(standardRootBounds.width / standardRootBounds.height - 5f / 7f) < 0.02f)
        assertTrue(abs(standardBookBounds.width / standardBookBounds.height - 5f / 7f) < 0.02f)
        assertTrue(abs(standardDragPreviewBounds.width / standardDragPreviewBounds.height - 5f / 7f) < 0.02f)

        composeRule.runOnIdle { presentation.value = CoverCardPresentation.WIDE }
        composeRule.waitForIdle()

        val rootBounds = composeRule.onNodeWithTag("library-root-node-${libraryMirrorRootId(SourceId)}")
            .fetchSemanticsNode().boundsInRoot
        val bookBounds = composeRule.onNodeWithTag(remoteBookTestTag("shortcut-book"))
            .fetchSemanticsNode().boundsInRoot
        val rootStatusBounds = composeRule.onNodeWithText("网站收藏 · 4 本", useUnmergedTree = true)
            .fetchSemanticsNode().boundsInRoot
        val bookTitleBounds = composeRule.onNodeWithText("快捷书籍", useUnmergedTree = true)
            .fetchSemanticsNode().boundsInRoot
        val bookStatusBounds = composeRule.onNode(
            hasText("未开始") and hasAnyAncestor(hasTestTag(remoteBookTestTag("shortcut-book"))),
            useUnmergedTree = true,
        ).fetchSemanticsNode().boundsInRoot
        val dragPreviewBounds = composeRule.onNodeWithTag("library-drag-preview-grid-content")
            .fetchSemanticsNode().boundsInRoot

        assertTrue(abs(rootBounds.height - bookBounds.height) <= 1f)
        assertTrue(abs(rootBounds.width - bookBounds.width) <= 1f)
        assertTrue(abs(rootBounds.width / rootBounds.height - 16f / 9f) < 0.02f)
        assertTrue(abs(bookBounds.width / bookBounds.height - 16f / 9f) < 0.02f)
        assertTrue(abs(dragPreviewBounds.width / dragPreviewBounds.height - 16f / 9f) < 0.02f)
        assertTrue(rootStatusBounds.bottom <= rootBounds.bottom)
        assertTrue(abs((rootBounds.bottom - rootStatusBounds.bottom) - (bookBounds.bottom - bookStatusBounds.bottom)) <= 1f)
        assertTrue(bookBounds.top <= bookTitleBounds.top)
        assertTrue(bookTitleBounds.bottom <= bookStatusBounds.top)
        assertTrue(bookStatusBounds.bottom <= bookBounds.bottom)
        composeRule.onNodeWithText("网站收藏 · 4 本").assertIsDisplayed()
        val mirrorWindow = composeRule.onNodeWithTag("library-root-node-${libraryMirrorRootId(SourceId)}")
            .fetchSemanticsNode().boundsInWindow
        val bookWindow = composeRule.onNodeWithTag(remoteBookTestTag("shortcut-book"))
            .fetchSemanticsNode().boundsInWindow
        composeRule.runOnIdle {
            coordinator.start(
                subjectKey = "mounted-card-drag",
                positionInWindow = bookWindow.topLeft,
                payload = LibraryDragPayload.Books(setOf(shortcutEntry.book.identity)),
                canRemove = false,
                libraryReorderSource = false,
            )
            coordinator.moveTo(mirrorWindow.center)
            assertEquals(LibraryDropDestination.RemoteMirror(SourceId, null, mirror.label), coordinator.destination)
            mirrorVisible = false
        }
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("library-root-node-${libraryMirrorRootId(SourceId)}").assertDoesNotExist()
        composeRule.runOnIdle {
            assertEquals(null, coordinator.destination)
            coordinator.finish()
            assertEquals(emptyList<LibraryDropDestination>(), drops)
        }
    }

    @OptIn(ExperimentalTestApi::class)
    @Test
    fun mirrorRestoresListViewportWithUpdatedBook() {
        val source = "org.tsuyomi.yamibo"
        var shelf by mutableStateOf(List(240) { index ->
            SourceBookSummary(BookIdentity.Remote(source, "$index"), "帖子 $index", null, null,
                "https://bbs.yamibo.com/thread-$index-1-1.html")
        })
        val restoration = StateRestorationTester(composeRule)
        restoration.setContent {
            DisplayEnvironmentProvider(environment) {
                TsuyomiTheme(environment) {
                    RemoteLibraryScreen(sourceId = source, sourceName = "Yamibo", books = shelf,
                        selectedIds = emptySet(), state = RemoteLibraryViewState.CONTENT,
                        message = null, onNavigateUp = {}, onRefresh = {}, onToggleSelection = {},
                        onClearSelection = {}, onRequestCopy = null, onOpenVerification = {}, onOpenBook = {},
                        groupingEnabled = false, websiteRemovalAvailable = false)
                }
            }
        }
        composeRule.onNodeWithContentDescription("切换布局").performClick()
        composeRule.onNodeWithTag("library-book-surface").performScrollToIndex(120)
        fun bounds(index: Int) = composeRule.onNodeWithTag(libraryBookTestTag(shelf[index].identity))
            .assertIsDisplayed().fetchSemanticsNode().boundsInRoot
        val before = bounds(120)
        assertTrue(bounds(121).top >= before.bottom)
        restoration.emulateSavedInstanceStateRestore()
        assertEquals(before, bounds(120))
        composeRule.runOnIdle {
            shelf = shelf.toMutableList().apply { this[120] = this[120].copy(title = "已更新的标题") }
        }
        composeRule.onNodeWithText("已更新的标题").assertIsDisplayed()
        assertEquals(before.top, bounds(120).top, 1f)
    }

    @Test
    fun modernFlatMirrorKeepsLocalCopyWithoutWebsiteWritesOrFolders() {
        var copied = false
        val book = books.first().copy(identity = BookIdentity.Remote("org.tsuyomi.source.yamibo", "1"),
            canonicalUrl = "https://bbs.yamibo.com/thread-1-1-1.html")
        composeRule.setContent {
            DisplayEnvironmentProvider(environment) {
                TsuyomiTheme(environment) {
                    RemoteLibraryScreen(sourceId = book.identity.sourceId, sourceName = "Yamibo", books = listOf(book),
                        selectedIds = setOf(remoteLibrarySelectionId(book)), state = RemoteLibraryViewState.CONTENT,
                        message = null, onNavigateUp = {}, onRefresh = {},
                    onToggleSelection = {}, onClearSelection = {}, onRequestCopy = { copied = true }, onOpenVerification = {}, onOpenBook = {},
                    groupingEnabled = false, websiteRemovalAvailable = false,
                    onRequestMoveBook = { _, _ -> error("Read-only mirror cannot move website books") },
                    onRequestRemoveBook = { error("Read-only mirror cannot remove website books") })
                }
            }
        }
        composeRule.onNodeWithContentDescription("移至网站分组").assertDoesNotExist()
        composeRule.onNodeWithContentDescription("从Yamibo取消收藏").assertDoesNotExist()
        composeRule.onNodeWithContentDescription("复制所选到本地书架").assertIsDisplayed().performClick()
        assertTrue(copied)
        composeRule.onNodeWithTag("remote-library-folder-favorites").assertDoesNotExist()
    }

    @Test
    fun moveTargetCommitsDirectlyOnStandardAndRequiresConfirmationOnEInk() {
        val targets = listOf(
            RemoteTarget("default", "默认书架", null, "folder"),
            RemoteTarget("vip", "特别收藏", null, "folder"),
        )
        var profile by mutableStateOf(DisplayProfile.STANDARD)
        val moves = mutableListOf<Pair<String, String>>()
        composeRule.setContent {
            val env = environment.copy(effectiveProfile = profile)
            DisplayEnvironmentProvider(env) {
                TsuyomiTheme(env) {
                    RemoteLibraryScreen(
                        sourceId = SourceId,
                        sourceName = "文库8",
                        books = books,
                        selectedIds = emptySet(),
                        state = RemoteLibraryViewState.CONTENT,
                        message = null,
                        onNavigateUp = {},
                        onRefresh = {},
                        onToggleSelection = {},
                        onClearSelection = {},
                        onRequestCopy = {},
                        onOpenVerification = {},
                        onOpenBook = {},
                        targets = targets,
                        selectedTargetId = "default",
                        groupingEnabled = true,
                        moveTargetSelectionBook = books.first(),
                        onConfirmMove = { _, target -> moves += target.targetId to target.displayName },
                    )
                }
            }
        }
        // Standard: selecting target immediately submits with no extra confirm button.
        composeRule.onAllNodesWithText("确认移动").assertCountEquals(0)
        composeRule.onNodeWithTag("remote-move-target-vip").performClick()
        assertEquals(listOf("vip" to "特别收藏"), moves)

        // E-Ink: selecting target does NOT submit until clicking 确认移动.
        composeRule.runOnIdle { moves.clear(); profile = DisplayProfile.EINK }
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("remote-move-target-vip").performClick()
        assertTrue(moves.isEmpty())
        composeRule.onNodeWithText("确认移动").performClick()
        assertEquals(listOf("vip" to "特别收藏"), moves)
    }

    private fun remoteBookTestTag(remoteBookId: String): String =
        libraryBookTestTag(BookIdentity.Remote(SourceId, remoteBookId))

    private companion object {
        const val SourceId = "org.tsuyomi.wenku8"
        val shortcutEntry = LibraryEntry(
            book = LibraryBook(
                identity = BookIdentity.Remote(SourceId, "shortcut-book"),
                title = "快捷书籍",
                addedAt = Instant.EPOCH,
                metadataUpdatedAt = Instant.EPOCH,
                author = "测试作者",
            ),
            libraryAddedAt = Instant.EPOCH,
            rating = 4,
            localTags = emptySet(),
            sourceAvailable = true,
            reconciliation = null,
        )
        val books = listOf(
            SourceBookSummary(BookIdentity.Remote(SourceId, "1"), "文学少女", "野村美月", null, "https://example.com/1"),
            SourceBookSummary(BookIdentity.Remote(SourceId, "2"), "狼与香辛料", "支仓冻砂", null, "https://example.com/2"),
        )
        val targets = listOf(
            RemoteTarget("default", "默认书架", kind = "default"),
            RemoteTarget("favorites", "特别收藏"),
        )
        val environment = DisplayEnvironment(
            preferences = DisplayPreferences(DisplayPreference.STANDARD, ColorSchemePreference.LIGHT),
            effectiveProfile = DisplayProfile.STANDARD,
            decisionReason = DisplayDecisionReason.MANUAL_STANDARD,
            detectedDeviceLabel = null,
            dynamicColorEligible = false,
            dynamicColorEffective = false,
            effectiveDarkTheme = false,
            motionPolicy = MotionPolicy.INSTANT,
            redrawEpoch = 0,
        )
    }
}
