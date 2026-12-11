/*
 * SPDX-FileCopyrightText: 2026 Tsuyomi Contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package org.tsuyomi.feature.reader

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import org.junit.Rule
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
import org.tsuyomi.shared.locator.DocumentIdentity
import org.tsuyomi.shared.model.BookIdentity
import org.tsuyomi.shared.sourcecontract.ReaderBlock
import org.tsuyomi.shared.sourcecontract.ReaderDocument
import org.tsuyomi.shared.sourcecontract.ReaderNavigationTarget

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
        var loading by mutableStateOf(true)
        composeRule.mainClock.autoAdvance = false
        composeRule.setContent {
            DisplayEnvironmentProvider(environment) {
                TsuyomiTheme(environment) {
                    ReaderScreen(
                        document = document,
                        bookIdentity = book,
                        loading = loading,
                        failure = null,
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
                        requestedFlow = "scroll",
                        hasFlowOverride = false,
                        onFlowOverrideChanged = {},
                        onSelectContent = {},
                        onNavigateLink = {},
                        onNavigateUp = {},
                        imageStates = emptyMap(),
                        onImageVisible = {},
                        onRetryImage = {},
                        onLocatorChanged = { _, _ -> },
                        onRetry = {},
                        onUseOfflineCache = {},
                        onOpenVerification = {},
                    )
                }
            }
        }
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
}
