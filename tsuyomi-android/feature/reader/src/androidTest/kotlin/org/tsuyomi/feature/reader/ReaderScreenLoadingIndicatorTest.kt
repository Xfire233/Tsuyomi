/*
 * SPDX-FileCopyrightText: 2026 Tsuyomi Contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package org.tsuyomi.feature.reader

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.click
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.test.espresso.Espresso.pressBack
import org.junit.Rule
import org.junit.Assert.assertEquals
import org.junit.Test
import org.tsuyomi.core.display.DisplayDecisionReason
import org.tsuyomi.core.display.DisplayEnvironment
import org.tsuyomi.core.display.DisplayEnvironmentProvider
import org.tsuyomi.core.display.DisplayProfile
import org.tsuyomi.core.display.MotionPolicy
import org.tsuyomi.core.preferences.ColorSchemePreference
import org.tsuyomi.core.preferences.DisplayPreference
import org.tsuyomi.core.preferences.DisplayPreferences
import org.tsuyomi.core.ui.theme.TsuyomiTheme
import org.tsuyomi.reader.engine.ForumReaderState
import org.tsuyomi.reader.engine.ForumReadingUnit
import org.tsuyomi.reader.engine.VerifiedForumSpan
import org.tsuyomi.shared.sourcecontract.ForumReaderCapabilities
import org.tsuyomi.shared.sourcecontract.ForumSourceLease
import org.tsuyomi.shared.sourcecontract.ReaderDocumentKind
import org.tsuyomi.shared.locator.DocumentIdentity
import org.tsuyomi.shared.model.BookIdentity
import org.tsuyomi.shared.sourcecontract.ReaderBlock
import org.tsuyomi.shared.sourcecontract.ReaderDocument
import org.tsuyomi.shared.sourcecontract.ReaderNavigationTarget
import org.tsuyomi.shared.sourcecontract.SourceDiagnostic
import org.tsuyomi.shared.sourcecontract.SourceErrorCode
import org.tsuyomi.shared.sourcecontract.SourceException

class ReaderScreenLoadingIndicatorTest {
    @get:Rule
    val composeRule = createComposeRule()

    @Test
    fun mountedDocumentShowsInlineLoadingIndicatorWhileSwitchingChapter() {
        val book = BookIdentity.Remote("org.tsuyomi.fixture", "book-1")
        val document = ReaderDocument(
            identity = DocumentIdentity(book, "chapter-1"),
            title = "第一章",
            blocks = listOf(ReaderBlock.Paragraph("p-1", "当前章节正文")),
        )
        var loading by mutableStateOf(true)
        composeRule.mainClock.autoAdvance = false
        mountReader(document, loading = { loading })
        composeRule.mainClock.advanceTimeBy(100)
        composeRule.onNodeWithText("当前章节正文").assertIsDisplayed()
        composeRule.onNodeWithTag("reader-chapter-loading-indicator")
            .assertIsDisplayed()
            .assertTextEquals("正在加载章节")

        composeRule.runOnUiThread { loading = false }
        composeRule.mainClock.advanceTimeBy(100)
        composeRule.onNodeWithTag("reader-chapter-loading-indicator").assertDoesNotExist()
        composeRule.onNodeWithText("当前章节正文").assertIsDisplayed()
    }

    @Test
    fun chapterReplySettingAppearsOnlyWithSupportAndTracksTheBookRatherThanPhysicalMode() {
        val book = BookIdentity.Remote("org.tsuyomi.fixture", "forum-book")
        val document = ReaderDocument(DocumentIdentity(book, "chapter-1"), "第一章",
            listOf(ReaderBlock.Post("post-1", "101", authorId = "owner", blocks = listOf(ReaderBlock.Paragraph("p-1", "正文")))),
            kind = ReaderDocumentKind.CHAPTER)
        val lease = ForumSourceLease(book, "thread", "package", "grant", "credential", "a".repeat(64), "navigation", "owner")
        val span = VerifiedForumSpan(lease, "b".repeat(64), "chapter-1", "101", "102", listOf("101"), emptyList(), document, emptyList())
        var state by mutableStateOf(ForumReaderState(lease, ForumReaderCapabilities(true, true, true), document = document,
            unit = ForumReadingUnit.OwnerChapter("chapter-1", span), repliesEnabled = false, showReplies = true))
        val changes = mutableListOf<Boolean>()
        mountReader(document, forum = {
            ForumReaderBinding(state) { action ->
                if (action is ForumReaderAction.RepliesEnabled) {
                    changes += action.enabled
                    state = state.copy(showReplies = action.enabled)
                }
            }
        })
        composeRule.onNodeWithTag("reader-bottom-action-设置").performClick()
        composeRule.onNodeWithTag("reader-open-all-settings").performScrollTo().performClick()
        val toggle = composeRule.onNodeWithText("显示本书章末回复")
        toggle.performScrollTo().assertIsDisplayed().assertIsOn().performClick()
        toggle.assertIsOff().performClick()
        toggle.assertIsOn()
        composeRule.runOnIdle {
            assertEquals(listOf(false, true), changes)
            state = state.copy(capabilities = ForumReaderCapabilities(true, false, true))
        }
        toggle.assertDoesNotExist()
    }

    @Test
    fun backCancelsAnAdjacentLoadAndKeepsTheOriginAvailable() {
        val book = BookIdentity.Remote("org.tsuyomi.fixture", "book-cancel")
        val document = ReaderDocument(DocumentIdentity(book, "chapter-1"), "第一章",
            listOf(ReaderBlock.Paragraph("p-1", "当前章节正文")))
        val events = mutableListOf<String>()
        var loading by mutableStateOf(false)
        mountReader(document, loading = { loading }, flow = "paged",
            select = { events += "directory" },
            adjacent = { target, end -> events += "${target.contentId}:$end"; loading = true },
            cancel = { if (loading) { events += "cancel"; loading = false } })
        composeRule.onNodeWithText("下一章").performClick()
        composeRule.onNodeWithTag("reader-chapter-loading-indicator").assertIsDisplayed()
        pressBack()
        composeRule.onNodeWithText("当前章节正文").assertIsDisplayed()
        composeRule.onNodeWithTag("reader-chapter-loading-indicator").assertDoesNotExist()
        composeRule.onNodeWithTag("reader-content-surface").performTouchInput {
            click(Offset(width * 0.9f, centerY))
        }
        composeRule.onNodeWithTag("reader-chapter-loading-indicator").assertIsDisplayed()
        pressBack()
        composeRule.onNodeWithText("当前章节正文").assertIsDisplayed()
        composeRule.onNodeWithTag("reader-chapter-loading-indicator").assertDoesNotExist()
        composeRule.runOnIdle { assertEquals(listOf("chapter-2:false", "cancel", "chapter-2:false", "cancel"), events) }
    }

    @Test
    fun backCancelsRetriedAdjacentTurnWithoutReplayingTheFailedTail() {
        val book = BookIdentity.Remote("org.tsuyomi.fixture", "book-retry")
        val document = ReaderDocument(DocumentIdentity(book, "chapter-1"), "第一章",
            listOf(ReaderBlock.Paragraph("origin", "保留原章正文")))
        val events = mutableListOf<String>()
        var loading by mutableStateOf(false)
        var failure by mutableStateOf<SourceException?>(null)
        mountReader(document, loading = { loading }, flow = "paged", failure = { failure },
            adjacent = { target, _ -> events += target.contentId; loading = true },
            retry = { events += "retry"; failure = null; loading = true },
            cancel = { if (loading) { events += "cancel"; loading = false } })
        composeRule.onNodeWithText("保留原章正文").assertIsDisplayed()
        composeRule.onNodeWithTag("reader-content-surface").performTouchInput {
            click(Offset(width * 0.9f, centerY))
            click(Offset(width * 0.1f, centerY))
        }
        composeRule.onNodeWithTag("reader-chapter-loading-indicator").assertIsDisplayed()
        composeRule.runOnIdle {
            loading = false
            failure = SourceException(SourceErrorCode.NETWORK_TIMEOUT,
                SourceDiagnostic("adjacent-retry", "chapter", "timeout"))
        }
        composeRule.onNodeWithText("另有 1 次翻页未执行", substring = true).assertIsDisplayed()
        composeRule.onNodeWithText("重试网络请求").performClick()
        composeRule.onNodeWithTag("reader-chapter-loading-indicator").assertIsDisplayed()
        pressBack()
        composeRule.onNodeWithTag("reader-chapter-loading-indicator").assertDoesNotExist()
        composeRule.onNodeWithText("保留原章正文").assertIsDisplayed()
        composeRule.runOnIdle { assertEquals(listOf("chapter-2", "retry", "cancel"), events) }
    }

    private fun mountReader(document: ReaderDocument, loading: () -> Boolean = { false },
        select: (ReaderNavigationTarget) -> Unit = {}, cancel: (() -> Unit)? = null,
        flow: String = "scroll", adjacent: ((ReaderNavigationTarget, Boolean) -> Unit)? = null,
        failure: () -> SourceException? = { null }, retry: () -> Unit = {},
        forum: () -> ForumReaderBinding? = { null }) {
        val environment = DisplayEnvironment(
            preferences = DisplayPreferences(
                displayPreference = DisplayPreference.STANDARD,
                colorSchemePreference = ColorSchemePreference.LIGHT,
            ),
            effectiveProfile = DisplayProfile.STANDARD,
            decisionReason = DisplayDecisionReason.MANUAL_STANDARD,
            detectedDeviceLabel = null,
            dynamicColorEligible = false,
            dynamicColorEffective = false,
            effectiveDarkTheme = false,
            motionPolicy = MotionPolicy.STANDARD,
            redrawEpoch = 0,
        )
        composeRule.setContent {
            DisplayEnvironmentProvider(environment) {
                TsuyomiTheme(environment) {
                    ReaderScreen(
                        document = document,
                        bookIdentity = document.identity.book,
                        loading = loading(),
                        forum = forum(),
                        failure = failure(),
                        restoredLocator = null,
                        restorationGeneration = 0L,
                        navigationTargets = listOf(
                            ReaderNavigationTarget("chapter-1", "第一章"),
                            ReaderNavigationTarget("chapter-2", "第二章"),
                        ),
                        currentContentId = "chapter-1",
                        bookmarks = emptyList(),
                        onToggleBookmark = {},
                        onSelectBookmark = {},
                        onReturnToOrigin = {},
                        onRemoveBookmark = {},
                        requestedFlow = flow,
                        hasFlowOverride = false,
                        onFlowOverrideChanged = {},
                        onSelectContent = select,
                        onSelectAdjacentContent = adjacent,
                        onCancelAdjacent = cancel,
                        onNavigateLink = {},
                        onNavigateUp = {},
                        imageStates = emptyMap(),
                        onImageVisible = {},
                        onRetryImage = {},
                        onLocatorChanged = { _, _ -> },
                        onRetry = retry,
                        onUseOfflineCache = {},
                        onOpenVerification = {},
                    )
                }
            }
        }
    }
}
