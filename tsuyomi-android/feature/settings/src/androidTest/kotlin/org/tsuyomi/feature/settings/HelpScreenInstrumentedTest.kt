/*
 * SPDX-FileCopyrightText: 2026 Tsuyomi Contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package org.tsuyomi.feature.settings

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.isDisplayed
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTextInputSelection
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.unit.dp
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.tsuyomi.core.display.DisplayDecisionReason
import org.tsuyomi.core.display.DisplayEnvironment
import org.tsuyomi.core.display.DisplayEnvironmentProvider
import org.tsuyomi.core.display.DisplayProfile
import org.tsuyomi.core.display.MotionPolicy
import org.tsuyomi.core.preferences.DisplayPreference
import org.tsuyomi.core.preferences.DisplayPreferences
class HelpScreenInstrumentedTest {
    @get:Rule
    val composeRule = createComposeRule()

    @Test
    fun helpFiltersTopicsByQueryAndExpandsAnswersInlineWithoutIntroReplay() {
        composeRule.setContent {
            DisplayEnvironmentProvider(standardEnvironment) {
                MaterialTheme {
                    HelpScreen()
                }
            }
        }

        composeRule.onAllNodesWithText("功能说明").assertCountEquals(0)
        composeRule.onAllNodesWithText("知道了").assertCountEquals(0)
        composeRule.onAllNodesWithText("重置功能说明已读版本").assertCountEquals(0)

        composeRule.onNodeWithText("更新检查如何工作？").performScrollTo().performClick()
        composeRule.onNodeWithText("读完本批新章或“忽略当前更新”后会清除标记", substring = true).assertIsDisplayed()
        assertTrue(
            composeRule.onNodeWithText("更新检查如何工作？")
                .fetchSemanticsNode()
                .config.contains(SemanticsActions.Collapse),
        )
        composeRule.onNodeWithText("更新检查如何工作？").performClick()
        composeRule.onAllNodesWithText("读完本批新章或“忽略当前更新”后会清除标记", substring = true).assertCountEquals(0)

        composeRule.onNodeWithText("加入、移出本地书架与网站收藏会改动哪里？").performScrollTo().performClick()
        composeRule.onNodeWithText("结果待确认时可刷新核对，不会自动重发", substring = true).assertIsDisplayed()

        composeRule.onNode(hasSetTextAction()).performScrollTo().performTextInput("导入与导出")
        composeRule.onNodeWithText("数据导入与导出包含哪些内容？").performScrollTo().assertIsDisplayed()
        composeRule.onAllNodesWithText("本地书架与网站收藏有什么区别？").assertCountEquals(0)
        composeRule.onAllNodesWithText("更新检查如何工作？").assertCountEquals(0)

        composeRule.onNode(hasSetTextAction()).performScrollTo().performTextInput("不存在")
        composeRule.onNodeWithText("没有匹配的帮助").performScrollTo().assertIsDisplayed()
        composeRule.onNodeWithText("清除搜索").performScrollTo().performClick()
        composeRule.onNodeWithText("本地书架与网站收藏有什么区别？").performScrollTo().assertIsDisplayed()
    }

    @Test
    fun helpDoesNotExposeInterfacePreferenceReset() {
        composeRule.setContent {
            DisplayEnvironmentProvider(standardEnvironment) {
                MaterialTheme {
                    HelpScreen()
                }
            }
        }

        composeRule.onAllNodesWithText("重置界面与阅读偏好").assertCountEquals(0)
    }

    @Test
    fun einkKeepsLaterHelpTopicsReachableAndExpandableWithoutScroll() {
        composeRule.setContent {
            Box(Modifier.size(280.dp, 360.dp)) {
                DisplayEnvironmentProvider(einkEnvironment) {
                    MaterialTheme {
                        HelpScreen()
                    }
                }
            }
        }

        assertNoScrollActions()
        composeRule.onAllNodesWithText("功能说明").assertCountEquals(0)
        advanceUntilDisplayed("重置界面会删除数据吗？", substring = false)
        composeRule.onNodeWithText("重置界面会删除数据吗？").performClick()
        advanceUntilDisplayed("不触碰书籍、收藏夹")
        composeRule.onNodeWithText("不触碰书籍、收藏夹", substring = true).assertIsDisplayed()
    }

    @Test
    fun helpQueryAndExpandedAnswerSurvivePageAndProfileChanges() {
        var profile by mutableStateOf(DisplayProfile.EINK)
        composeRule.setContent {
            Box(Modifier.size(320.dp, 480.dp)) {
                val environment = if (profile == DisplayProfile.EINK) einkEnvironment else standardEnvironment
                DisplayEnvironmentProvider(environment) {
                    MaterialTheme {
                        HelpScreen()
                    }
                }
            }
        }

        composeRule.onNode(hasSetTextAction()).performTextInput("缓存")
        composeRule.onNode(hasSetTextAction()).performTextInputSelection(TextRange(1))
        composeRule.onNode(hasSetTextAction()).assertDraft("缓存", TextRange(1))
        advanceUntilDisplayed("缓存包含什么？")
        composeRule.onNodeWithText("缓存包含什么？").performClick()
        assertTrue(isQuestionExpanded())
        composeRule.onAllNodesWithText("本地书架与网站收藏有什么区别？").assertCountEquals(0)
        advanceUntilDisplayed("为什么来源页面要求登录验证？")
        showSearchField()
        composeRule.onNode(hasSetTextAction()).assertDraft("缓存", TextRange(1))
        advanceUntilDisplayed("缓存包含什么？")
        assertTrue(isQuestionExpanded())

        composeRule.runOnIdle { profile = DisplayProfile.STANDARD }
        composeRule.waitForIdle()
        composeRule.onNode(hasSetTextAction()).performScrollTo().assertDraft("缓存", TextRange(1))
        composeRule.onNodeWithText("缓存包含什么？").performScrollTo()
        assertTrue(isQuestionExpanded())

        composeRule.runOnIdle { profile = DisplayProfile.EINK }
        composeRule.waitForIdle()
        assertNoScrollActions()
        showSearchField()
        composeRule.onNode(hasSetTextAction()).assertDraft("缓存", TextRange(1))
        advanceUntilDisplayed("缓存包含什么？")
        assertTrue(isQuestionExpanded())
        advanceUntilDisplayed("缓存保存已验证")
        showSearchField()
        composeRule.onNode(hasSetTextAction()).assertDraft("缓存", TextRange(1)).performTextInput("命中")
        composeRule.onNode(hasSetTextAction()).assertDraft("缓命中存", TextRange(3))
    }

    private fun isQuestionExpanded(): Boolean = composeRule
        .onNodeWithText("缓存包含什么？")
        .fetchSemanticsNode()
        .config.contains(SemanticsActions.Collapse)

    private fun SemanticsNodeInteraction.assertDraft(text: String, selection: TextRange) =
        assert(SemanticsMatcher.expectValue(SemanticsProperties.EditableText, AnnotatedString(text)))
            .assert(SemanticsMatcher.expectValue(SemanticsProperties.TextSelectionRange, selection))

    private fun showSearchField() {
        repeat(100) {
            if (composeRule.onNode(hasSetTextAction()).isDisplayed()) return
            composeRule.onNodeWithText("上一页").assertIsDisplayed().assertIsEnabled().performClick()
        }
        composeRule.onNode(hasSetTextAction()).assertIsDisplayed()
    }

    private fun assertNoScrollActions() {
        composeRule.onAllNodes(
            SemanticsMatcher.keyIsDefined(SemanticsActions.ScrollBy),
            useUnmergedTree = true,
        ).assertCountEquals(0)
    }

    private fun advanceUntilDisplayed(text: String, substring: Boolean = true, maxPageTransitions: Int = 100) {
        repeat(maxPageTransitions) {
            val displayed = composeRule.onAllNodes(hasText(text, substring = substring))
            if (displayed.fetchSemanticsNodes().indices.any { displayed[it].isDisplayed() }) return
            composeRule.onNodeWithText("下一页").assertIsDisplayed().assertIsEnabled().performClick()
        }
        composeRule.onNodeWithText(text, substring = substring).assertIsDisplayed()
    }

    private companion object {
        val standardEnvironment = DisplayEnvironment(
            preferences = DisplayPreferences(displayPreference = DisplayPreference.STANDARD),
            effectiveProfile = DisplayProfile.STANDARD,
            decisionReason = DisplayDecisionReason.MANUAL_STANDARD,
            detectedDeviceLabel = null,
            dynamicColorEligible = false,
            dynamicColorEffective = false,
            effectiveDarkTheme = false,
            motionPolicy = MotionPolicy.STANDARD,
            redrawEpoch = 0,
        )
        val einkEnvironment = standardEnvironment.copy(
            preferences = standardEnvironment.preferences.copy(displayPreference = DisplayPreference.EINK),
            effectiveProfile = DisplayProfile.EINK,
            decisionReason = DisplayDecisionReason.MANUAL_EINK,
            motionPolicy = MotionPolicy.INSTANT,
        )
    }
}
