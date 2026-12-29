/*
 * SPDX-FileCopyrightText: 2026 Tsuyomi Contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package org.tsuyomi.feature.search

import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.State
import androidx.compose.ui.input.InputMode
import androidx.compose.ui.input.InputModeManager
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.platform.LocalInputModeManager
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.performImeAction
import androidx.compose.ui.test.performTextInputSelection
import androidx.compose.ui.text.TextRange
import org.tsuyomi.shared.sourcecontract.SourceAuthorReference
import org.tsuyomi.shared.sourcecontract.SourceSearchDescriptor
import org.tsuyomi.shared.sourcecontract.SourceSearchFilter
import org.tsuyomi.shared.sourcecontract.SourceSearchFilterOption
import org.tsuyomi.shared.sourcecontract.SourceSearchFilterScope
import org.tsuyomi.shared.sourcecontract.SourceSearchKind
import androidx.compose.ui.test.junit4.StateRestorationTester
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.click
import androidx.compose.ui.test.assertHeightIsAtLeast
import androidx.compose.ui.test.assertIsNotDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.isDisplayed
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.DeviceConfigurationOverride
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.FontScale
import androidx.compose.ui.test.ForcedSize
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.hasScrollToNodeAction
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performScrollToKey
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.pressKey
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.dp
import org.junit.Assert.assertEquals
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
import org.tsuyomi.core.ui.theme.TsuyomiTheme
import org.tsuyomi.core.ui.components.CoverCardPresentationProvider
import org.tsuyomi.shared.model.CoverCardPresentation

import org.tsuyomi.shared.model.BookIdentity
import org.tsuyomi.shared.sourcecontract.SourceBookSummary

class SearchScreenInstrumentedTest {
    @get:Rule
    val composeRule = createComposeRule()

    @OptIn(ExperimentalTestApi::class)
    @Test
    fun listCoverContainsTheCompleteTextStackAtLargeFonts() {
        val fontScale = mutableStateOf(2f)
        val book = SourceBookSummary(
            identity = BookIdentity.Remote("source.test", "long-title"),
            title = "这是一本在大字号下仍须保持封面和文字边界的很长书名 A long title",
            author = "作者 Author",
            coverUrl = null,
            canonicalUrl = "https://example.test/book",
        )
        val sourceName = "示例来源"
        var selected: BookIdentity? = null
        val environment = DisplayEnvironment(
            preferences = DisplayPreferences(displayPreference = DisplayPreference.STANDARD),
            effectiveProfile = DisplayProfile.STANDARD,
            decisionReason = DisplayDecisionReason.MANUAL_STANDARD,
            detectedDeviceLabel = null,
            dynamicColorEligible = false,
            dynamicColorEffective = false,
            effectiveDarkTheme = false,
            motionPolicy = MotionPolicy.STANDARD,
            redrawEpoch = 0L,
        )
        composeRule.setContent {
            DeviceConfigurationOverride(DeviceConfigurationOverride.ForcedSize(DpSize(412.dp, 900.dp))) {
                DeviceConfigurationOverride(DeviceConfigurationOverride.FontScale(fontScale.value)) {
                    DisplayEnvironmentProvider(environment) {
                        TsuyomiTheme(environment) {
                            SearchScreen(
                                state = SearchUiState(
                                    draft = SearchDraft(query = "book"), items = listOf(book), phase = SearchPhase.COMPLETE,
                                    sources = listOf(SearchSourceOption(book.identity.sourceId, sourceName)),
                                ),
                                onAction = { if (it is SearchAction.OpenBook) selected = it.book.identity },
                            )
                        }
                    }
                }
            }
        }
        fun assertTextBounds() {
            val cover = composeRule.onNodeWithTag("search-list-cover-source.test:long-title", useUnmergedTree = true)
                .fetchSemanticsNode().boundsInRoot
            for ((label, maxLines) in listOf(book.title to 2, requireNotNull(book.author) to 1, sourceName to 1)) {
                val text = composeRule.onNodeWithText(label, useUnmergedTree = true).assertIsDisplayed()
                val layouts = mutableListOf<TextLayoutResult>()
                text.performSemanticsAction(SemanticsActions.GetTextLayoutResult) { it(layouts) }
                val layout = layouts.single()
                assertTrue("$label exceeded its line budget", layout.lineCount in 1..maxLines)
                assertTrue("$label was vertically clipped", layout.getLineBottom(layout.lineCount - 1) <= layout.size.height + 1f)
                val bounds = text.fetchSemanticsNode().boundsInRoot
                assertTrue("$label crosses cover top: $bounds versus $cover", bounds.top >= cover.top - 1f)
                assertTrue("$label crosses cover bottom: $bounds versus $cover", bounds.bottom <= cover.bottom + 1f)
            }
            assertEquals(5f / 7f, cover.width / cover.height, 0.01f)
        }
        assertTextBounds()
        composeRule.runOnIdle { fontScale.value = 1f }
        assertTextBounds()
        composeRule.onNodeWithText(book.title).performTouchInput { click() }
        composeRule.runOnIdle { assertEquals(book.identity, selected) }
    }

    @Test
    fun gridCardsFollowTheSelectedSharedCoverPresentation() {
        val presentation = mutableStateOf(CoverCardPresentation.STANDARD)
        val book = SourceBookSummary(
            identity = BookIdentity.Remote("source.test", "grid-book"),
            title = "网格书籍",
            author = "作者",
            coverUrl = null,
            canonicalUrl = "https://example.test/grid-book",
        )
        val environment = DisplayEnvironment(
            preferences = DisplayPreferences(displayPreference = DisplayPreference.STANDARD),
            effectiveProfile = DisplayProfile.STANDARD,
            decisionReason = DisplayDecisionReason.MANUAL_STANDARD,
            detectedDeviceLabel = null,
            dynamicColorEligible = false,
            dynamicColorEffective = false,
            effectiveDarkTheme = false,
            motionPolicy = MotionPolicy.STANDARD,
            redrawEpoch = 0L,
        )
        composeRule.setContent {
            DisplayEnvironmentProvider(environment) {
                CoverCardPresentationProvider(presentation.value) {
                    TsuyomiTheme(environment) {
                        SearchScreen(
                            state = SearchUiState(draft = SearchDraft(query = "grid"), items = listOf(book), phase = SearchPhase.COMPLETE, layout = SearchLayout.GRID),
                            onAction = {},
                        )
                    }
                }
            }
        }

        fun cardRatio(): Float {
            val bounds = composeRule.onNodeWithTag("search-grid-source.test:grid-book")
                .fetchSemanticsNode().boundsInRoot
            return bounds.width / bounds.height
        }

        assertEquals(5f / 7f, cardRatio(), 0.01f)
        composeRule.runOnIdle { presentation.value = CoverCardPresentation.WIDE }
        assertEquals(16f / 9f, cardRatio(), 0.01f)
    }

    @Test
    fun loadingSearchDisablesTheOnlySubmitAction() {
        val environment = DisplayEnvironment(
            preferences = DisplayPreferences(displayPreference = DisplayPreference.STANDARD),
            effectiveProfile = DisplayProfile.STANDARD,
            decisionReason = DisplayDecisionReason.MANUAL_STANDARD,
            detectedDeviceLabel = null,
            dynamicColorEligible = false,
            dynamicColorEffective = false,
            effectiveDarkTheme = false,
            motionPolicy = MotionPolicy.STANDARD,
            redrawEpoch = 0L,
        )
        composeRule.setContent {
            DisplayEnvironmentProvider(environment) {
                TsuyomiTheme(environment) {
                    SearchScreen(
                        state = SearchUiState(draft = SearchDraft(query = "进行中的搜索"), phase = SearchPhase.WORKING),
                        onAction = {},
                    )
                }
            }
        }

        composeRule.onNodeWithContentDescription("提交搜索").assertIsNotEnabled()
    }

    @Test
    fun einkSearchPagesKeepCompleteRowsAndRestoreTheSelectedResultPage() {
        val restoration = StateRestorationTester(composeRule)
        val books = List(25) { index ->
            SourceBookSummary(
                identity = BookIdentity.Remote("source.test", "book-$index"),
                title = "Book $index",
                author = "Author $index",
                coverUrl = null,
                canonicalUrl = "https://example.test/book-$index",
            )
        }
        val einkEnvironment = DisplayEnvironment(
            preferences = DisplayPreferences(displayPreference = DisplayPreference.EINK),
            effectiveProfile = DisplayProfile.EINK,
            decisionReason = DisplayDecisionReason.MANUAL_EINK,
            detectedDeviceLabel = null,
            dynamicColorEligible = false,
            dynamicColorEffective = false,
            effectiveDarkTheme = false,
            motionPolicy = MotionPolicy.INSTANT,
            redrawEpoch = 0L,
        )
        val standardEnvironment = einkEnvironment.copy(
            preferences = einkEnvironment.preferences.copy(displayPreference = DisplayPreference.STANDARD),
            effectiveProfile = DisplayProfile.STANDARD,
            decisionReason = DisplayDecisionReason.MANUAL_STANDARD,
            motionPolicy = MotionPolicy.STANDARD,
        )
        val einkProfile = mutableStateOf(true)
        var selected: BookIdentity? = null
        restoration.setContent {
            val environment = if (einkProfile.value) einkEnvironment else standardEnvironment
            DisplayEnvironmentProvider(environment) {
                TsuyomiTheme(environment) {
                    SearchScreen(
                        state = SearchUiState(draft = SearchDraft(query = "books"), items = books, phase = SearchPhase.COMPLETE),
                        onAction = { if (it is SearchAction.OpenBook) selected = it.book.identity },
                    )
                }
            }
        }

        fun visibleBooks(): Set<Int> = buildSet {
            books.indices.forEach { index ->
                if (composeRule.onNodeWithText("Book $index").isDisplayed()) add(index)
            }
        }

        fun assertVisibleTextFits() {
            val viewport = composeRule.onNodeWithTag("search-eink-results-viewport")
                .fetchSemanticsNode().boundsInRoot
            val controlsTop = composeRule.onNodeWithText("下一页").fetchSemanticsNode().boundsInRoot.top
            visibleBooks().forEach { index ->
                val bounds = composeRule.onNodeWithText("Book $index", useUnmergedTree = true)
                    .fetchSemanticsNode().boundsInRoot
                val cover = composeRule.onNodeWithTag("search-list-cover-source.test:book-$index", useUnmergedTree = true)
                    .assertIsDisplayed().fetchSemanticsNode().boundsInRoot
                composeRule.onNodeWithText("Author $index", useUnmergedTree = true).assertIsDisplayed()
                assertTrue(bounds.left >= viewport.left - 1f)
                assertTrue(bounds.right <= viewport.right + 1f)
                assertTrue(bounds.top >= cover.top - 1f)
                assertTrue(bounds.bottom <= cover.bottom + 1f)
                assertTrue(cover.top >= viewport.top - 1f)
                assertTrue(cover.bottom <= controlsTop + 1f)
            }
        }

        composeRule.onAllNodes(hasScrollToNodeAction()).assertCountEquals(0)
        composeRule.onNodeWithText("上一页").assertIsNotEnabled()
        val seenBooks = mutableSetOf<Int>()
        var pageTransitions = 0
        while (true) {
            val visible = visibleBooks()
            seenBooks += visible
            assertVisibleTextFits()
            if (12 in visible && selected == null) {
                composeRule.onNodeWithText("Book 12").performClick()
                composeRule.runOnIdle { assertEquals(books[12].identity, selected) }
            }
            val next = composeRule.onNodeWithText("下一页")
            if (next.fetchSemanticsNode().config.contains(SemanticsProperties.Disabled)) break
            next.performClick()
            composeRule.waitForIdle()
            pageTransitions += 1
            assertTrue("Search did not reach its endpoint", pageTransitions <= books.size)
            composeRule.onAllNodes(hasScrollToNodeAction()).assertCountEquals(0)
        }
        assertEquals(books.indices.toSet(), seenBooks)
        composeRule.onNodeWithText("下一页").assertIsNotEnabled()

        val selectedPage = visibleBooks()
        assertTrue(24 in selectedPage)
        assertVisibleTextFits()

        composeRule.runOnIdle { einkProfile.value = false }
        composeRule.waitForIdle()
        composeRule.onNode(hasScrollToNodeAction()).performScrollToNode(hasText("Book 0"))
        composeRule.onNodeWithText("Book 0").assertIsDisplayed()
        composeRule.onNode(hasScrollToNodeAction()).performScrollToNode(hasText("Book 24"))
        composeRule.onNodeWithText("Book 24").assertIsDisplayed()
        composeRule.runOnIdle { einkProfile.value = true }
        composeRule.waitForIdle()
        composeRule.onAllNodes(hasScrollToNodeAction()).assertCountEquals(0)
        assertEquals(selectedPage, visibleBooks())

        restoration.emulateSavedInstanceStateRestore()
        assertEquals(selectedPage, visibleBooks())
        composeRule.onNodeWithText("上一页").performClick()
        assertTrue(selectedPage != visibleBooks())
    }


    @Test
    fun einkSearchPagingPreservesQueryEditsAndStandardScrollRemainsUnchanged() {
        val books = List(72) { index ->
            SourceBookSummary(
                identity = BookIdentity.Remote("source.test", "paged-$index"),
                title = "Book $index",
                author = "Author $index",
                coverUrl = null,
                canonicalUrl = "https://example.test/paged-$index",
            )
        }
        val resultState = SearchUiState(items = books, phase = SearchPhase.COMPLETE)
        val query = mutableStateOf("submitted query")
        val einkEnvironment = DisplayEnvironment(
            preferences = DisplayPreferences(displayPreference = DisplayPreference.EINK),
            effectiveProfile = DisplayProfile.EINK,
            decisionReason = DisplayDecisionReason.MANUAL_EINK,
            detectedDeviceLabel = null,
            dynamicColorEligible = false,
            dynamicColorEffective = false,
            effectiveDarkTheme = false,
            motionPolicy = MotionPolicy.INSTANT,
            redrawEpoch = 0L,
        )
        val standardEnvironment = einkEnvironment.copy(
            preferences = einkEnvironment.preferences.copy(displayPreference = DisplayPreference.STANDARD),
            effectiveProfile = DisplayProfile.STANDARD,
            decisionReason = DisplayDecisionReason.MANUAL_STANDARD,
            motionPolicy = MotionPolicy.STANDARD,
        )
        val environment = mutableStateOf(einkEnvironment)

        composeRule.setContent {
            DeviceConfigurationOverride(DeviceConfigurationOverride.ForcedSize(DpSize(360.dp, 640.dp))) {
                val display = environment.value
                DisplayEnvironmentProvider(display) {
                    TsuyomiTheme(display) {
                        SearchScreen(
                            state = resultState.copy(draft = SearchDraft(query = query.value)),
                            onAction = { if (it is SearchAction.EditQuery) query.value = it.value },
                        )
                    }
                }
            }
        }

        composeRule.onAllNodes(hasScrollToNodeAction()).assertCountEquals(0)
        var pageTransitions = 0
        while (!composeRule.onNodeWithText("Book 42").isDisplayed()) {
            val next = composeRule.onNodeWithText("下一页")
            assertTrue("Book 42 was not reachable by paging", !next.fetchSemanticsNode().config
                .contains(SemanticsProperties.Disabled))
            next.performClick()
            composeRule.waitForIdle()
            pageTransitions += 1
            assertTrue("Search paging did not advance", pageTransitions <= books.size * 3)
        }
        composeRule.onNode(hasSetTextAction()).performTextReplacement("unsubmitted query edit")
        composeRule.onNodeWithText("Book 42").assertIsDisplayed()
        composeRule.onAllNodes(hasScrollToNodeAction()).assertCountEquals(0)

        composeRule.runOnIdle { environment.value = standardEnvironment }
        composeRule.waitForIdle()
        composeRule.onNode(hasScrollToNodeAction()).performScrollToNode(hasText("Book 71"))
        composeRule.onNodeWithText("Book 71").assertIsDisplayed()
        composeRule.onNode(hasSetTextAction()).performTextReplacement("another unsubmitted edit")
        composeRule.onNodeWithText("Book 71").assertIsDisplayed()

        composeRule.runOnIdle { environment.value = einkEnvironment }
        composeRule.waitForIdle()
        composeRule.onAllNodes(hasScrollToNodeAction()).assertCountEquals(0)
        composeRule.onNodeWithText("Book 42").assertIsDisplayed()
    }

    @OptIn(ExperimentalTestApi::class)
    @Test
    fun einkSearchGridKeepsAllResultsReachableAtNarrowAndWideLargeFontWidths() {
        val width = mutableStateOf(320.dp)
        val books = List(25) { index ->
            SourceBookSummary(
                identity = BookIdentity.Remote("source.test", "adaptive-$index"),
                title = "网格作品 $index",
                author = "作者 $index",
                coverUrl = null,
                canonicalUrl = "https://example.test/adaptive-$index",
            )
        }
        val environment = DisplayEnvironment(
            preferences = DisplayPreferences(displayPreference = DisplayPreference.EINK),
            effectiveProfile = DisplayProfile.EINK,
            decisionReason = DisplayDecisionReason.MANUAL_EINK,
            detectedDeviceLabel = null,
            dynamicColorEligible = false,
            dynamicColorEffective = false,
            effectiveDarkTheme = false,
            motionPolicy = MotionPolicy.INSTANT,
            redrawEpoch = 0L,
        )
        var selected: BookIdentity? = null
        composeRule.setContent {
            DeviceConfigurationOverride(DeviceConfigurationOverride.ForcedSize(DpSize(width.value, 840.dp))) {
                DeviceConfigurationOverride(DeviceConfigurationOverride.FontScale(2f)) {
                    DisplayEnvironmentProvider(environment) {
                        TsuyomiTheme(environment) {
                            SearchScreen(
                                state = SearchUiState(draft = SearchDraft(query = "adaptive"), items = books, phase = SearchPhase.COMPLETE, layout = SearchLayout.GRID),
                                onAction = { if (it is SearchAction.OpenBook) selected = it.book.identity },
                            )
                        }
                    }
                }
            }
        }

        fun bounds(index: Int) = composeRule.onNodeWithTag("search-grid-source.test:adaptive-$index")
            .fetchSemanticsNode().boundsInRoot
        for (viewportWidth in listOf(320.dp, 900.dp)) {
            composeRule.runOnIdle { width.value = viewportWidth }
            composeRule.waitForIdle()
            val first = bounds(0)
            val second = bounds(1)
            assertEquals(first.top, second.top, 1f)
            assertTrue(second.left > first.left)
            val viewport = composeRule.onNodeWithTag("search-eink-results-viewport")
                .fetchSemanticsNode().boundsInRoot
            val controlsTop = composeRule.onNodeWithText("下一页").fetchSemanticsNode().boundsInRoot.top
            fun visibleIndices(): Set<Int> = buildSet {
                books.indices.forEach { index ->
                    val nodes = composeRule.onAllNodesWithTag("search-grid-source.test:adaptive-$index")
                        .fetchSemanticsNodes()
                    if (nodes.any { node ->
                            val bounds = node.boundsInRoot
                            bounds.height > 0f && bounds.left >= viewport.left - 1f &&
                                bounds.right <= viewport.right + 1f && bounds.top >= viewport.top - 1f &&
                                bounds.bottom <= controlsTop + 1f
                        }
                    ) {
                        add(index)
                    }
                }
            }
            fun assertVisibleCardsFit() {
                visibleIndices().forEach { index ->
                    val cardBounds = bounds(index)
                    assertTrue(cardBounds.left >= viewport.left - 1f)
                    assertTrue(cardBounds.right <= viewport.right + 1f)
                    assertTrue(cardBounds.top >= viewport.top - 1f)
                    assertTrue(cardBounds.bottom <= controlsTop + 1f)
                }
            }

            composeRule.onAllNodes(hasScrollToNodeAction()).assertCountEquals(0)
            composeRule.onNodeWithText("上一页").assertIsNotEnabled()
            val seen = mutableSetOf<Int>()
            var pageTransitions = 0
            while (true) {
                val visible = visibleIndices()
                seen += visible
                assertVisibleCardsFit()
                if (12 in visible && selected == null && composeRule.onNodeWithText("网格作品 12").isDisplayed()) {
                    composeRule.onNodeWithText("网格作品 12").performClick()
                    composeRule.runOnIdle { assertEquals(books[12].identity, selected) }
                }
                val next = composeRule.onNodeWithText("下一页")
                if (next.fetchSemanticsNode().config.contains(SemanticsProperties.Disabled)) break
                next.performClick()
                composeRule.waitForIdle()
                pageTransitions += 1
                assertTrue("Search grid did not reach its endpoint", pageTransitions <= books.size * 6)
                composeRule.onAllNodes(hasScrollToNodeAction()).assertCountEquals(0)
            }
            assertEquals(books.indices.toSet(), seen)
            composeRule.onNodeWithText("下一页").assertIsNotEnabled()
            val previous = composeRule.onNodeWithText("上一页")
            var reverseTransitions = 0
            while (!previous.fetchSemanticsNode().config.contains(SemanticsProperties.Disabled)) {
                previous.performClick()
                composeRule.waitForIdle()
                reverseTransitions += 1
                assertTrue("Search grid did not return to its start", reverseTransitions <= books.size * 6)
            }
        }
        composeRule.runOnIdle { assertEquals(books[12].identity, selected) }
    }

    @OptIn(ExperimentalTestApi::class)
    @Test
    fun einkMeasuredPlansOnlyAcquirePlacedSearchCovers() {
        val books = List(72) { index ->
            SourceBookSummary(
                identity = BookIdentity.Remote("source.test", "probe-$index"),
                title = "Probe book $index", author = "Author $index",
                coverUrl = "https://example.test/probe-$index.jpg",
                canonicalUrl = "https://example.test/probe-$index",
            )
        }
        val layout = mutableStateOf(SearchLayout.LIST)
        val activeCovers = mutableSetOf<String>()
        val acquiredCovers = mutableSetOf<String>()
        var searchRequests = 0
        val environment = DisplayEnvironment(
            preferences = DisplayPreferences(displayPreference = DisplayPreference.EINK),
            effectiveProfile = DisplayProfile.EINK,
            decisionReason = DisplayDecisionReason.MANUAL_EINK,
            detectedDeviceLabel = null, dynamicColorEligible = false,
            dynamicColorEffective = false, effectiveDarkTheme = false,
            motionPolicy = MotionPolicy.INSTANT, redrawEpoch = 0L,
        )
        composeRule.setContent {
            DeviceConfigurationOverride(DeviceConfigurationOverride.ForcedSize(DpSize(360.dp, 640.dp))) {
                DisplayEnvironmentProvider(environment) {
                    TsuyomiTheme(environment) {
                        SearchScreen(
                            state = SearchUiState(draft = SearchDraft(query = "submitted query"), items = books, phase = SearchPhase.COMPLETE, layout = layout.value),
                            onAction = { if (it == SearchAction.Submit || it is SearchAction.Retry) searchRequests++ },
                            onCoverVisibility = { book, visible ->
                                val id = book.identity.remoteBookId
                                if (visible) {
                                    activeCovers.add(id)
                                    acquiredCovers.add(id)
                                } else {
                                    assertTrue("Only an acquired cover may be released", activeCovers.remove(id))
                                }
                            },
                        )
                    }
                }
            }
        }
        fun visibleIds(): Set<String> = composeRule.onAllNodes(hasText("Probe book ", substring = true))
            .fetchSemanticsNodes().filter { node ->
                // Measured probes retain title semantics; public display checks placement and viewport clipping.
                node.config[SemanticsProperties.Text].any { title ->
                    title.text.startsWith("Probe book ") && composeRule.onNodeWithText(title.text).isDisplayed()
                }
            }.flatMap { node -> node.config[SemanticsProperties.Text].map { it.text } }
            .filter { it.startsWith("Probe book ") }.map { "probe-${it.removePrefix("Probe book ")}" }.toSet()
        fun assertOnlyPlacedCovers(): Set<String> {
            val placed = visibleIds()
            assertTrue("A real content page must contain results", placed.isNotEmpty())
            composeRule.runOnIdle { assertEquals("Probes cannot activate unplaced covers", placed, activeCovers) }
            return placed
        }
        listOf(SearchLayout.LIST, SearchLayout.GRID).forEach { nextLayout ->
            composeRule.runOnIdle { layout.value = nextLayout }
            val firstPage = assertOnlyPlacedCovers()
            if (nextLayout == SearchLayout.LIST) {
                composeRule.runOnIdle { assertEquals("The complete initial plan stays inert", firstPage, acquiredCovers) }
            }
            composeRule.onNodeWithText("首页").assertIsNotEnabled()
            composeRule.runOnIdle { acquiredCovers.clear() }
            composeRule.onNodeWithText("末页").performClick()
            val lastPage = assertOnlyPlacedCovers()
            assertTrue("The last result must be genuinely placed", "probe-71" in lastPage)
            composeRule.runOnIdle { assertEquals("Endpoint planning does not acquire intermediate covers", lastPage, acquiredCovers) }
            composeRule.onNodeWithText("末页").assertIsNotEnabled()
            composeRule.onNodeWithText("首页").performClick()
            assertEquals(firstPage, assertOnlyPlacedCovers())
            composeRule.onNodeWithText("下一页").performClick()
            assertOnlyPlacedCovers()
            composeRule.onNodeWithText("上一页").performClick()
            assertEquals(firstPage, assertOnlyPlacedCovers())
        }
        composeRule.runOnIdle { layout.value = SearchLayout.COMPACT }
        composeRule.onNodeWithText("Probe book 0").assertIsDisplayed()
        composeRule.runOnIdle {
            assertTrue("Compact rows acquire no cover work", activeCovers.isEmpty())
            assertEquals("Pagination never submits or retries source search", 0, searchRequests)
        }
    }

    @Test
    fun draftEditsPreserveLoadedContentAndTrailingAndImeUseOneSink() {
        val actions = mutableListOf<SearchAction>()
        val book = aggregateBook()
        val ui = mutableStateOf(SearchUiState(draft = SearchDraft(query = "applied"), items = listOf(book),
            phase = SearchPhase.WORKING, submitEnabled = false))
        renderAggregate(ui) { action ->
            actions += action
            if (action is SearchAction.EditQuery) ui.value = ui.value.copy(
                draft = ui.value.draft.copy(query = action.value), draftChanged = true, submitEnabled = true)
            if (action == SearchAction.Submit) ui.value = ui.value.copy(submitEnabled = false)
        }
        composeRule.onNodeWithTag("search-query").performTextReplacement("changed draft")
        composeRule.onNodeWithText(book.title).performScrollTo().assertIsDisplayed()
        composeRule.onNodeWithTag("search-query").performImeAction()
        composeRule.onNodeWithContentDescription("提交搜索").assertIsNotEnabled()
        composeRule.runOnIdle {
            assertEquals(listOf(SearchAction.EditQuery("changed draft"), SearchAction.Submit), actions)
            ui.value = ui.value.copy(submitEnabled = true)
        }
        composeRule.onNodeWithContentDescription("提交搜索").performClick()
        composeRule.runOnIdle { assertEquals(2, actions.count { it == SearchAction.Submit }) }
    }

    @Test
    fun historyRestoresTheWholeDraftWithoutSubmittingAndDeletesLocally() {
        val draft = SearchDraft(query = "named query", kind = SourceSearchKind.AUTHOR,
            selectedSourceIds = setOf("source.test"), commonFilters = mapOf("period" to "week"),
            sourceFilters = mapOf("source.test" to mapOf("sort" to "date")),
            authorReference = SourceAuthorReference("source.test", "42", "作者"))
        val entry = SearchHistoryEntry("history-1", "已保存作者查询", draft)
        val actions = mutableListOf<SearchAction>()
        val ui = mutableStateOf(SearchUiState(history = listOf(entry)))
        renderAggregate(ui) { action ->
            actions += action
            when (action) {
                is SearchAction.RestoreHistory -> ui.value = ui.value.copy(draft = entry.draft)
                is SearchAction.DeleteHistory, SearchAction.ClearHistory -> ui.value = ui.value.copy(history = emptyList())
                else -> Unit
            }
        }
        composeRule.onNodeWithText("搜索历史").performClick()
        composeRule.onNode(hasText(entry.label) and hasAnyAncestor(hasTestTag("search-sheet-scroll"))).performClick()
        composeRule.onNodeWithTag("search-query").assert(SemanticsMatcher.expectValue(SemanticsProperties.EditableText, androidx.compose.ui.text.AnnotatedString(draft.query)))
        composeRule.runOnIdle { assertEquals(draft, ui.value.draft); assertEquals(listOf(SearchAction.RestoreHistory(entry.id)), actions) }
        composeRule.onNodeWithText("搜索历史").performClick()
        composeRule.onNode(androidx.compose.ui.test.hasContentDescription("删除历史：${entry.label}") and
            hasAnyAncestor(hasTestTag("search-sheet-scroll"))).performClick()
        composeRule.onNodeWithText("暂无搜索历史").assertIsDisplayed()
        composeRule.onNodeWithText("清空搜索历史").assertDoesNotExist()
        composeRule.runOnIdle { assertEquals(SearchAction.DeleteHistory(entry.id), actions.last()) }
    }

    @Test
    fun localPersistenceFeedbackDoesNotOfferWebsiteRetryOrHideHistory() {
        val book = aggregateBook()
        val history = SearchHistoryEntry("retained", "保留的查询", SearchDraft(query = "retained"))
        val ui = mutableStateOf(SearchUiState(items = listOf(book), phase = SearchPhase.COMPLETE,
            statusMessage = "聚合状态", history = listOf(history), historyIssue = SearchHistoryIssue.DELETE,
            statuses = listOf(SearchSourceStatus(book.identity.sourceId, "可用来源", itemCount = 1,
                message = "已完成", cacheSaveFailed = true))))
        val actions = mutableListOf<SearchAction>()
        renderAggregate(ui) { actions += it }
        composeRule.onNodeWithText("聚合状态").performClick()
        composeRule.onNodeWithText("未能保存最新离线结果；已加载结果仍可查看。").assertIsDisplayed()
        composeRule.onNodeWithText("重试此来源").assertDoesNotExist()
        composeRule.onNodeWithText("完成").performClick()
        composeRule.onNodeWithText(book.title).performScrollTo().assertIsDisplayed()
        composeRule.onNodeWithTag("search-results-scroll").performScrollToNode(hasText("搜索历史"))
        composeRule.onNodeWithText("搜索历史").performClick()
        composeRule.onNodeWithText("未能删除这条搜索历史。").assertIsDisplayed()
        composeRule.onNodeWithText(history.label).assertIsDisplayed()
        composeRule.runOnIdle { assertTrue(actions.isEmpty()) }
    }

    @Test
    fun standardSearchRestoresTheExactBookAfterAnEmptyThenShorterProjection() {
        val restoration = StateRestorationTester(composeRule)
        val books = List(30) { index ->
            val sample = aggregateBook()
            sample.copy(identity = BookIdentity.Remote("source.test", "book-$index"), title = "Book $index")
        }
        val full = SearchUiState(resultSetId = "invocation", items = books, phase = SearchPhase.COMPLETE)
        val delivered = mutableStateOf<SearchUiState?>(null)
        var mount = full
        val environment = aggregateEnvironment()
        restoration.setContent {
            val initial = remember { mount }
            DisplayEnvironmentProvider(environment) {
                TsuyomiTheme(environment) { SearchScreen(delivered.value ?: initial, onAction = {}) }
            }
        }
        val anchor = books[16]
        composeRule.onNodeWithTag("search-results-scroll").performScrollToKey(bookKey(anchor))
        composeRule.onNodeWithText(anchor.title).assertIsDisplayed()
        composeRule.runOnIdle { mount = SearchUiState(resultSetId = full.resultSetId) }
        restoration.emulateSavedInstanceStateRestore()
        composeRule.onNodeWithText(anchor.title).assertDoesNotExist()
        composeRule.runOnIdle { delivered.value = full.copy(items = books.drop(10), phase = SearchPhase.EXPIRED) }
        composeRule.onNodeWithText(anchor.title).assertIsDisplayed()
        composeRule.runOnIdle { delivered.value = full.copy(resultSetId = "different invocation") }
        composeRule.onNodeWithText(anchor.title).assertIsNotDisplayed()
    }

    @Test
    fun scopedDiscoveryKeepsSelectionVisibleUntilTheSourceIsResolved() {
        val ui = mutableStateOf(SearchUiState(
            draft = SearchDraft(selectedSourceIds = setOf("source.test")), sourcesLoading = true,
        ))
        renderAggregate(ui) { error("Discovery must not trigger a search action") }
        composeRule.onNodeWithText("来源（1）").performClick()
        composeRule.onNodeWithText("正在读取来源信息").assertIsDisplayed()
        composeRule.onNodeWithText("暂无可搜索来源", substring = true).assertDoesNotExist()
        composeRule.runOnIdle {
            ui.value = ui.value.copy(sourcesLoading = false,
                sources = listOf(SearchSourceOption("source.test", "测试来源", aggregateDescriptor())))
        }
        composeRule.onNodeWithText("测试来源").assertIsOn().assertIsEnabled()
        composeRule.onNodeWithText("正在读取来源信息").assertDoesNotExist()
    }

    @Test
    fun unavailableSelectedSourcesExposeTheirReasonAndDoNotToggle() {
        val sources = listOf(
            SearchSourceOption("source.test", "可用来源", aggregateDescriptor()),
            SearchSourceOption("source.old", "旧扩展", unavailableReason = "请升级以支持聚合搜索"),
        )
        val actions = mutableListOf<SearchAction>()
        val ui = mutableStateOf(SearchUiState(draft = SearchDraft(selectedSourceIds = setOf("source.test", "source.old")), sources = sources))
        val environment = aggregateEnvironment()
        lateinit var inputModeManager: InputModeManager
        composeRule.setContent {
            DisplayEnvironmentProvider(environment) {
                TsuyomiTheme(environment) {
                    inputModeManager = LocalInputModeManager.current
                    SearchScreen(ui.value, { actions += it })
                }
            }
        }
        composeRule.onNodeWithText("来源（2）").performClick()
        composeRule.onNodeWithText("旧扩展\n请升级以支持聚合搜索").assertIsOn().assertIsNotEnabled()
        composeRule.onNodeWithText("可用来源").performClick()
        composeRule.runOnIdle { assertEquals(listOf(SearchAction.ToggleSource("source.test")), actions) }
        // Dismiss by keyboard so Material trigger focus can be restored outside touch mode.
        composeRule.runOnIdle { assertTrue(inputModeManager.requestInputMode(InputMode.Keyboard)) }
        composeRule.onNodeWithText("完成")
            .performSemanticsAction(SemanticsActions.RequestFocus) { it() }
            .assertIsFocused()
            .performKeyInput { pressKey(Key.Enter) }
        composeRule.onNodeWithText("来源（2）").assertIsFocused()
        composeRule.runOnIdle { assertEquals(listOf(SearchAction.ToggleSource("source.test")), actions) }
    }

    @Test
    fun savedInvalidOptionsRemainVisibleAndHaveExplicitCorrectionActions() {
        val filter = SourceSearchFilter("sort", "排序条件", SourceSearchFilterScope.SOURCE,
            listOf(SourceSearchFilterOption("date", "完整发布时间选项")), "date")
        val ui = mutableStateOf(SearchUiState(draft = SearchDraft(query = "query", selectedSourceIds = setOf("source.test"),
            sourceFilters = mapOf("source.test" to mapOf("sort" to "removed", "old" to "saved"))),
            sources = listOf(SearchSourceOption("source.test", "测试来源", aggregateDescriptor(listOf(filter))))))
        val actions = mutableListOf<SearchAction>()
        renderAggregate(ui) { actions += it }
        composeRule.onNodeWithText("条件").performClick()
        composeRule.onNodeWithTag("search-sheet-scroll").performScrollToNode(hasText("测试来源"))
        composeRule.onNodeWithText("测试来源").performClick()
        composeRule.onNodeWithTag("search-sheet-scroll").performScrollToNode(hasText("排序条件：removed 已不可用，请重新选择。"))
        composeRule.onNodeWithText("排序条件：removed 已不可用，请重新选择。").assertIsDisplayed()
        composeRule.onNodeWithText("完整发布时间选项").performClick()
        composeRule.onNodeWithTag("search-sheet-scroll").performScrollToNode(hasText("清除此条件：old"))
        composeRule.onNodeWithText("清除此条件：old").performClick()
        composeRule.runOnIdle { assertEquals(listOf(SearchAction.SetSourceFilter("source.test", "sort", "date"),
            SearchAction.RemoveSourceFilter("source.test", "old")), actions) }
    }

    @Test
    fun authorBindingAndDirectScopeErrorsPreserveResultsAndRequireExplicitModes() {
        val author = SourceAuthorReference("source.test", "42", "作者")
        val ui = mutableStateOf(SearchUiState(draft = SearchDraft(query = "edited author", kind = SourceSearchKind.AUTHOR,
            authorReference = author, authorBindingInvalid = true), items = listOf(aggregateBook()),
            sources = listOf(SearchSourceOption("source.test", "测试来源", aggregateDescriptor())),
            phase = SearchPhase.COMPLETE, submitDisabledReason = SearchSubmitReason.INVALID_AUTHOR_BINDING))
        val actions = mutableListOf<SearchAction>()
        renderAggregate(ui) { actions += it }
        composeRule.onNodeWithContentDescription("提交搜索").assertIsNotEnabled()
        composeRule.onNodeWithText("条件").performClick()
        composeRule.onNodeWithTag("search-sheet-scroll").performScrollToNode(hasText("按作者名搜索"))
        composeRule.onNodeWithText("按作者名搜索").performClick()
        composeRule.runOnIdle { assertEquals(listOf(SearchAction.AuthorNameMode), actions) }
        composeRule.onNodeWithText("完成").performClick()
        composeRule.runOnIdle { ui.value = ui.value.copy(draft = SearchDraft(query = "123", kind = SourceSearchKind.BOOK_ID),
            submitDisabledReason = SearchSubmitReason.SINGLE_SOURCE_REQUIRED) }
        composeRule.onNodeWithText("请选择一个来源以查找编号或链接").assertIsDisplayed()
        composeRule.onNodeWithContentDescription("提交搜索").assertIsNotEnabled()
        composeRule.onNodeWithText(aggregateBook().title).performScrollTo().assertIsDisplayed()
    }

    @Test
    fun partialFailuresExposeOnlyBoundTargetedRecoveryAndKeepAdmittedBooks() {
        val actions = mutableListOf<SearchAction>()
        val ui = mutableStateOf(SearchUiState(items = listOf(aggregateBook()), phase = SearchPhase.PARTIAL,
            statusMessage = "聚合状态", statuses = listOf(
                SearchSourceStatus("successful", "成功来源", itemCount = 1),
                SearchSourceStatus("failed", "受限来源", message = "来源限制请求，请稍后明确重试", retryAvailable = true,
                    offlineAvailable = true, failureReason = "来源限制请求，请稍后明确重试"),
                SearchSourceStatus("verify", "验证来源", message = "需要验证", verificationAvailable = true, failureReason = "需要验证"),
            )))
        renderAggregate(ui) { actions += it }
        val hint = hasText("受限来源", substring = true) and SemanticsMatcher.keyIsDefined(SemanticsProperties.Error)
        composeRule.onNode(hint).performScrollTo().assertIsDisplayed()
            .assert(hasText(ui.value.statuses[1].failureReason!!, substring = true))
            .assert(hasText("验证来源", substring = true))
            .assert(hasText(ui.value.statuses[2].failureReason!!, substring = true))
            .assert(SemanticsMatcher.expectValue(SemanticsProperties.LiveRegion, LiveRegionMode.Polite))
        composeRule.onAllNodes(hint).assertCountEquals(1)
        composeRule.onNodeWithTag("search-sheet-scroll").assertDoesNotExist()
        composeRule.runOnIdle { assertTrue("Feedback must not retry or block successful content", actions.isEmpty()) }
        composeRule.onNodeWithText(aggregateBook().title).performScrollTo().assertIsDisplayed()
        composeRule.onNodeWithText("聚合状态").performScrollTo().performClick()
        composeRule.onNodeWithTag("search-sheet-scroll").performScrollToNode(hasText("重试此来源"))
        composeRule.onNodeWithText("重试此来源").performClick()
        composeRule.onNodeWithText("使用对应离线结果").performClick()
        composeRule.onNodeWithTag("search-sheet-scroll").performScrollToNode(hasText("手动登录或验证"))
        composeRule.onNodeWithText("手动登录或验证").performClick()
        composeRule.runOnIdle { assertEquals(listOf(SearchAction.Retry("failed"), SearchAction.UseOffline("failed"), SearchAction.Verify("verify")), actions) }
    }

    @OptIn(ExperimentalTestApi::class)
    @Test
    fun inlineVerificationTargetsNamedChildrenWithoutRetryingOrSubmittingTheDraft() {
        val actions = mutableListOf<SearchAction>()
        val sibling = aggregateBook()
        val first = SearchSourceStatus("first", "第一来源", message = "需要登录验证", retryAvailable = true,
            verificationAvailable = true, failureReason = "需要登录验证")
        val second = SearchSourceStatus("second", "第二来源", message = "需要验证", verificationAvailable = true,
            failureReason = "需要验证")
        val limited = SearchSourceStatus("limited", "受限来源", message = "稍后重试", retryAvailable = true,
            failureReason = "稍后重试")
        val ui = mutableStateOf(SearchUiState(draft = SearchDraft(query = "applied"), items = listOf(sibling),
            phase = SearchPhase.PARTIAL, statuses = listOf(first, second, limited)))
        val environment = aggregateEnvironment()
        composeRule.setContent {
            DeviceConfigurationOverride(DeviceConfigurationOverride.ForcedSize(DpSize(320.dp, 640.dp))) {
                DeviceConfigurationOverride(DeviceConfigurationOverride.FontScale(2f)) {
                    DisplayEnvironmentProvider(environment) {
                        TsuyomiTheme(environment) {
                            SearchScreen(ui.value, { action ->
                                actions += action
                                if (action is SearchAction.EditQuery) ui.value = ui.value.copy(
                                    draft = ui.value.draft.copy(query = action.value), draftChanged = true)
                            })
                        }
                    }
                }
            }
        }
        fun scrollToContent(text: String): SemanticsNodeInteraction {
            return composeRule.onNodeWithText(text).performScrollTo()
        }
        fun openPage(source: String) = androidx.test.platform.app.InstrumentationRegistry.getInstrumentation()
            .targetContext.getString(R.string.search_verify_source_action, source)
        scrollToContent("重试第一来源").assertIsDisplayed().assertIsEnabled()
        scrollToContent(openPage("第一来源")).assertIsDisplayed().assertHeightIsAtLeast(48.dp)
        scrollToContent(openPage("第二来源")).assertIsDisplayed().assertHeightIsAtLeast(48.dp)
        scrollToContent("重试受限来源").assertIsDisplayed()
        composeRule.onNodeWithText(openPage("受限来源")).assertDoesNotExist()
        composeRule.onNodeWithTag("search-sheet-scroll").assertDoesNotExist()
        composeRule.runOnIdle { assertTrue(actions.isEmpty()) }
        composeRule.onNodeWithTag("search-query").performTextReplacement("unsubmitted draft")
        scrollToContent(openPage("第一来源")).performClick()
        composeRule.runOnIdle {
            assertEquals(listOf(SearchAction.EditQuery("unsubmitted draft"), SearchAction.Verify("first")), actions)
            ui.value = ui.value.copy(statuses = listOf(first.copy(actionPending = true), second, limited))
        }
        scrollToContent(openPage("第一来源")).assertIsDisplayed().assertIsNotEnabled().performClick()
        scrollToContent("重试第一来源").assertIsNotEnabled().performClick()
        scrollToContent(openPage("第二来源")).assertIsDisplayed().performClick()
        composeRule.runOnIdle {
            assertEquals(listOf(SearchAction.EditQuery("unsubmitted draft"), SearchAction.Verify("first"), SearchAction.Verify("second")), actions)
            ui.value = ui.value.copy(statuses = listOf(
                first.copy(verificationAvailable = false), second.copy(verificationAvailable = false, retryAvailable = true), limited))
        }
        scrollToContent("重试第一来源").assertIsDisplayed()
        composeRule.onNodeWithText(openPage("第一来源")).assertDoesNotExist()
        scrollToContent("重试第二来源").assertIsDisplayed()
        composeRule.onNodeWithText(openPage("第二来源")).assertDoesNotExist()
        composeRule.onNodeWithTag("search-results-scroll").performScrollToNode(hasText(sibling.title))
        composeRule.onNodeWithText(sibling.title).assertIsDisplayed()
        composeRule.runOnIdle {
            assertEquals(listOf(sibling), ui.value.items)
            assertEquals(listOf(SearchAction.EditQuery("unsubmitted draft"), SearchAction.Verify("first"), SearchAction.Verify("second")), actions)
        }
    }

    @Test
    fun loginReturnOffersIndividuallyNamedRetryWithoutSubmittingTheEditedDraft() {
        val actions = mutableListOf<SearchAction>()
        val sibling = aggregateBook()
        val first = SearchSourceStatus("first", "第一来源", message = "登录已返回，请重试此来源", retryAvailable = true)
        val second = SearchSourceStatus("second", "第二来源", message = "登录已返回，请重试此来源", retryAvailable = true)
        val ui = mutableStateOf(SearchUiState(
            draft = SearchDraft(query = "applied"),
            items = listOf(sibling),
            phase = SearchPhase.PARTIAL,
            statuses = listOf(first, second),
        ))
        renderAggregate(ui) { action ->
            actions += action
            if (action is SearchAction.EditQuery) ui.value = ui.value.copy(
                draft = ui.value.draft.copy(query = action.value), draftChanged = true)
        }
        composeRule.onNodeWithText("重试第一来源").performScrollTo().assertIsDisplayed()
        composeRule.onNodeWithText("重试第二来源").performScrollTo().assertIsDisplayed()
        composeRule.onNodeWithTag("search-sheet-scroll").assertDoesNotExist()
        composeRule.runOnIdle { assertTrue(actions.isEmpty()) }
        composeRule.onNodeWithTag("search-query").performTextReplacement("unsubmitted draft")
        composeRule.onNodeWithText("重试第一来源").performScrollTo().performClick()
        composeRule.runOnIdle {
            assertEquals(listOf(SearchAction.EditQuery("unsubmitted draft"), SearchAction.Retry("first")), actions)
            assertEquals(listOf(sibling), ui.value.items)
            ui.value = ui.value.copy(statuses = listOf(first.copy(retryAvailable = false, actionPending = true), second))
        }
        composeRule.onNodeWithText("重试第一来源").assertDoesNotExist()
        composeRule.onNodeWithText("重试第二来源").performScrollTo().performClick()
        composeRule.runOnIdle { assertEquals(SearchAction.Retry("second"), actions.last()) }
        for (phase in listOf(SearchPhase.EXPIRED, SearchPhase.CAPPED, SearchPhase.CANCELLED)) {
            composeRule.runOnIdle {
                ui.value = ui.value.copy(phase = phase, statuses = listOf(
                    first.copy(retryAvailable = false), second.copy(retryAvailable = false)))
            }
            composeRule.onNodeWithText("重试第一来源").assertDoesNotExist()
            composeRule.onNodeWithText("重试第二来源").assertDoesNotExist()
        }
        composeRule.onNodeWithText(sibling.title).performScrollTo().assertIsDisplayed()
        composeRule.runOnIdle {
            assertEquals(listOf(SearchAction.EditQuery("unsubmitted draft"), SearchAction.Retry("first"), SearchAction.Retry("second")), actions)
        }
    }

    @Test
    fun sourceFailureHintDisappearsOnRecoveryAndQueryReplacementWithoutMaskingEmptyResults() {
        val actions = mutableListOf<SearchAction>()
        val failure = SearchSourceStatus("limited", "受限来源", message = "来源限制请求，请稍后明确重试",
            retryAvailable = true, failureReason = "来源限制请求，请稍后明确重试")
        val ui = mutableStateOf(SearchUiState(items = listOf(aggregateBook()), phase = SearchPhase.PARTIAL,
            statuses = listOf(failure)))
        renderAggregate(ui) { actions += it }
        val hint = hasText(failure.name, substring = true) and SemanticsMatcher.keyIsDefined(SemanticsProperties.Error)
        composeRule.onNode(hint).performScrollTo().assertIsDisplayed()
        composeRule.runOnIdle {
            ui.value = ui.value.copy(phase = SearchPhase.COMPLETE, statuses = listOf(failure.copy(message = "已完成", failureReason = null)))
        }
        composeRule.onNode(hint).assertDoesNotExist()
        composeRule.onNodeWithText(aggregateBook().title).performScrollTo().assertIsDisplayed()
        composeRule.runOnIdle { ui.value = ui.value.copy(items = emptyList(), phase = SearchPhase.FAILED, statuses = listOf(failure)) }
        composeRule.onNode(hint).performScrollTo().assertIsDisplayed()
        composeRule.onNodeWithText("没有匹配结果", substring = true).assertDoesNotExist()
        composeRule.runOnIdle {
            ui.value = ui.value.copy(draft = SearchDraft(query = "replacement"), phase = SearchPhase.WORKING, statuses = emptyList())
        }
        composeRule.onNode(hint).assertDoesNotExist()
        composeRule.runOnIdle { ui.value = ui.value.copy(phase = SearchPhase.EMPTY) }
        composeRule.onNodeWithText("没有匹配结果", substring = true).performScrollTo().assertIsDisplayed()
        composeRule.onNode(hint).assertDoesNotExist()
        composeRule.runOnIdle { assertTrue("Displaying transitions must never submit or retry", actions.isEmpty()) }
    }

    @Test
    fun firstResultKeepsItsTouchTargetWhenSearchFinishes() = assertArrivalTap()

    @Test
    fun narrowSearchKeepsFirstResultThroughCompletion() = assertArrivalTap(width = 280)

    @Test
    fun largeFontSearchKeepsFirstResultThroughCompletion() = assertArrivalTap(fontScale = 1.5f)

    @Test
    fun lateSourceFailureKeepsFirstResultAndOffersRecovery() = assertArrivalTap(failure = true)

    @Test
    fun aggregateCompletionDuringPressOpensFirstResultOnce() = assertArrivalTap(duringPress = true)

    @OptIn(ExperimentalTestApi::class)
    private fun assertArrivalTap(width: Int = 400, fontScale: Float = 1f, failure: Boolean = false, duringPress: Boolean = false) {
        val first = aggregateBook()
        val actions = mutableListOf<SearchAction>()
        val next = first.copy(identity = BookIdentity.Remote(first.identity.sourceId, "next"), title = "相邻作品")
        val ready = SearchSourceStatus(first.identity.sourceId, "成功来源", itemCount = 2)
        val pending = SearchSourceStatus("other", "其他来源", actionPending = true)
        val ui = mutableStateOf(SearchUiState(items = listOf(first, next), phase = SearchPhase.WORKING,
            statuses = listOf(ready, pending), loadingMore = true))
        val environment = aggregateEnvironment()
        composeRule.setContent {
            DeviceConfigurationOverride(DeviceConfigurationOverride.ForcedSize(DpSize(width.dp, 800.dp))) {
                DeviceConfigurationOverride(DeviceConfigurationOverride.FontScale(fontScale)) {
                    DisplayEnvironmentProvider(environment) {
                        TsuyomiTheme(environment) { SearchScreen(ui.value, { actions += it }) }
                    }
                }
            }
        }
        composeRule.onNodeWithText("取消搜索").assertIsDisplayed().assertIsEnabled()
        val result = composeRule.onNodeWithText(first.title).assertIsDisplayed()
        val arrival = result.fetchSemanticsNode().boundsInRoot
        val list = composeRule.onNodeWithTag("search-results-scroll")
        val target = arrival.center - list.fetchSemanticsNode().boundsInRoot.topLeft
        if (duringPress) list.performTouchInput { down(target) }
        composeRule.runOnIdle {
            val settled = pending.copy(actionPending = false, retryAvailable = failure, verificationAvailable = failure,
                failureReason = if (failure) "需要验证" else null)
            ui.value = ui.value.copy(phase = if (failure) SearchPhase.PARTIAL else SearchPhase.COMPLETE,
                statuses = listOf(ready, settled), loadingMore = false)
        }
        composeRule.onNodeWithText("取消搜索").assertDoesNotExist()
        assertEquals(arrival, result.fetchSemanticsNode().boundsInRoot)
        if (duringPress) list.performTouchInput { up() } else list.performTouchInput { click(target) }
        composeRule.runOnIdle { assertEquals(listOf(SearchAction.OpenBook(first)), actions) }
        if (failure) {
            composeRule.onNodeWithText("需要验证", substring = true).assertIsDisplayed()
                .assert(SemanticsMatcher.expectValue(SemanticsProperties.LiveRegion, LiveRegionMode.Polite))
            composeRule.onNodeWithText("重试其他来源").performScrollTo().assertIsEnabled().performClick()
            composeRule.onNodeWithText("打开其他来源网页").performScrollTo().assertIsEnabled().performClick()
            composeRule.runOnIdle {
                assertEquals(listOf(SearchAction.OpenBook(first), SearchAction.Retry("other"), SearchAction.Verify("other")), actions)
            }
        }
    }

    @Test
    fun pageCancellationRetainsContentAndExpiredResultsOfferResearchNotLoadMore() {
        val actions = mutableListOf<SearchAction>()
        val ui = mutableStateOf(SearchUiState(items = listOf(aggregateBook()), phase = SearchPhase.WORKING,
            canLoadMore = true, loadingMore = true))
        renderAggregate(ui) { actions += it }
        composeRule.onNodeWithText("加载更多").performScrollTo().assertIsNotEnabled()
        composeRule.onNodeWithText("取消搜索").performScrollTo().performClick()
        composeRule.runOnIdle { ui.value = ui.value.copy(phase = SearchPhase.EXPIRED, loadingMore = false, canLoadMore = false, canResearch = true) }
        composeRule.onNodeWithText("加载更多").assertDoesNotExist()
        composeRule.onNodeWithText(aggregateBook().title).performScrollTo().assertIsDisplayed()
        composeRule.onNodeWithText("重新搜索").performScrollTo().performClick()
        composeRule.runOnIdle { assertEquals(listOf(SearchAction.Cancel, SearchAction.Research), actions) }
    }

    @OptIn(ExperimentalTestApi::class)
    @Test
    fun compactDoubleFontFormAndWrappedOptionsRemainReachableWithoutSubmitting() {
        val actions = mutableListOf<SearchAction>()
        val longLabel = "完整选项名称：按发布时间由新到旧，不得省略决定性的条件文字"
        val filter = SourceSearchFilter("sort", "排序", SourceSearchFilterScope.SOURCE,
            listOf(SourceSearchFilterOption("date", longLabel)), "date")
        val ui = SearchUiState(draft = SearchDraft(query = "query"),
            sources = listOf(SearchSourceOption("source.test", "测试来源", aggregateDescriptor(listOf(filter)))))
        val environment = aggregateEnvironment()
        composeRule.setContent {
            DeviceConfigurationOverride(DeviceConfigurationOverride.ForcedSize(DpSize(320.dp, 320.dp))) {
                DeviceConfigurationOverride(DeviceConfigurationOverride.FontScale(2f)) {
                    DisplayEnvironmentProvider(environment) {
                        TsuyomiTheme(environment) { SearchScreen(ui, { actions += it }) }
                    }
                }
            }
        }
        composeRule.onNodeWithText("条件").performScrollTo().performClick()
        composeRule.onNodeWithTag("search-sheet-scroll").performScrollToNode(hasText("测试来源"))
        composeRule.onNodeWithText("测试来源").performClick()
        composeRule.onNodeWithTag("search-sheet-scroll").performScrollToNode(hasText(longLabel))
        composeRule.onNodeWithText(longLabel).assertIsSelected()
            .assert(SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.RadioButton)).performClick()
        composeRule.runOnIdle { assertEquals(listOf(SearchAction.SetSourceFilter("source.test", "sort", "date")), actions) }
    }

    private fun renderAggregate(ui: State<SearchUiState>, onAction: (SearchAction) -> Unit) {
        val environment = aggregateEnvironment()
        composeRule.setContent {
            DisplayEnvironmentProvider(environment) {
                TsuyomiTheme(environment) { SearchScreen(ui.value, onAction) }
            }
        }
    }

    private fun aggregateEnvironment() = DisplayEnvironment(
        preferences = DisplayPreferences(displayPreference = DisplayPreference.STANDARD),
        effectiveProfile = DisplayProfile.STANDARD, decisionReason = DisplayDecisionReason.MANUAL_STANDARD,
        detectedDeviceLabel = null, dynamicColorEligible = false, dynamicColorEffective = false,
        effectiveDarkTheme = false, motionPolicy = MotionPolicy.STANDARD, redrawEpoch = 0L,
    )

    private fun aggregateDescriptor(filters: List<SourceSearchFilter> = emptyList()) = SourceSearchDescriptor(
        sourceId = "source.test", queryKinds = listOf(SourceSearchKind.KEYWORD, SourceSearchKind.AUTHOR),
        filters = filters, authorRequiresId = false, directoryAvailable = true,
    )

    @OptIn(ExperimentalTestApi::class)
    @Test
    fun einkConditionsUseOnlyMeasuredOverflowAndNeverRunSourcePaging() {
        val actions = mutableListOf<SearchAction>()
        val labels = List(6) { "完整排序选项 $it：保留所有决定性文字并提供可达的键盘选择" }
        val filter = SourceSearchFilter("sort", "排序", SourceSearchFilterScope.SOURCE,
            labels.mapIndexed { index, label -> SourceSearchFilterOption("option$index", label) }, "option0")
        val ui = SearchUiState(draft = SearchDraft(query = "query"),
            sources = listOf(SearchSourceOption("source.test", "测试来源", aggregateDescriptor(listOf(filter)))))
        val environment = aggregateEnvironment().copy(
            preferences = DisplayPreferences(displayPreference = DisplayPreference.EINK), effectiveProfile = DisplayProfile.EINK,
            decisionReason = DisplayDecisionReason.MANUAL_EINK, motionPolicy = MotionPolicy.INSTANT)
        composeRule.setContent {
            DeviceConfigurationOverride(DeviceConfigurationOverride.ForcedSize(DpSize(320.dp, 480.dp))) {
                DeviceConfigurationOverride(DeviceConfigurationOverride.FontScale(2f)) {
                    DisplayEnvironmentProvider(environment) {
                        TsuyomiTheme(environment) { SearchScreen(ui, { actions += it }) }
                    }
                }
            }
        }
        composeRule.onNodeWithText("条件").performClick()
        val sheetAncestor = hasAnyAncestor(hasTestTag("search-sheet-pager"))
        fun next() = composeRule.onNode(hasText("下一页") and sheetAncestor)
        var steps = 0
        while (!composeRule.onNodeWithText("测试来源").isDisplayed()) {
            next().performClick()
            assertTrue("Conditions section must be reachable", ++steps < 20)
        }
        composeRule.onNodeWithText("测试来源").performClick()
        val seen = mutableSetOf<String>()
        while (true) {
            val visible = mutableSetOf<String>()
            val viewport = composeRule.onNodeWithTag("search-sheet-pager").fetchSemanticsNode().boundsInRoot
            labels.forEach { label ->
                val option = composeRule.onNodeWithContentDescription(label)
                if (option.isDisplayed()) {
                    val bounds = option.fetchSemanticsNode().boundsInRoot
                    assertTrue("The complete option must fit the sheet viewport: $label; $bounds versus $viewport",
                        bounds.left >= viewport.left - 1f && bounds.right <= viewport.right + 1f &&
                            bounds.top >= viewport.top - 1f && bounds.bottom <= viewport.bottom + 1f)
                    visible += label
                }
            }
            seen += visible
            val nextControls = composeRule.onAllNodes(hasText("下一页") and sheetAncestor).fetchSemanticsNodes()
            if (nextControls.isEmpty()) {
                assertEquals("Without paging, every option must fit on the current sheet", labels.toSet(), visible)
                composeRule.onAllNodes(hasText("上一页") and sheetAncestor).assertCountEquals(0)
                break
            }
            next().assertIsDisplayed()
            if (next().fetchSemanticsNode().config.contains(SemanticsProperties.Disabled)) break
            next().performClick()
            assertTrue("Options must reach a finite endpoint", ++steps < 40)
        }
        composeRule.onAllNodes(hasScrollToNodeAction()).assertCountEquals(0)
        assertEquals(labels.toSet(), seen)
        composeRule.runOnIdle { assertTrue("Viewport paging must not fetch or submit", actions.isEmpty()) }
    }

    @OptIn(ExperimentalTestApi::class)
    @Test
    fun queryKeepsFocusAndSelectionWhenTheUsefulViewportCollapses() {
        val height = mutableStateOf(900.dp)
        val actions = mutableListOf<SearchAction>()
        val ui = SearchUiState(draft = SearchDraft(query = "draft"))
        val standardEnvironment = aggregateEnvironment()
        val environment = mutableStateOf(standardEnvironment)
        composeRule.setContent {
            DeviceConfigurationOverride(DeviceConfigurationOverride.ForcedSize(DpSize(360.dp, height.value))) {
                DisplayEnvironmentProvider(environment.value) {
                    TsuyomiTheme(environment.value) { SearchScreen(ui, { actions += it }) }
                }
            }
        }
        composeRule.onNodeWithTag("search-query").performSemanticsAction(SemanticsActions.RequestFocus) { it() }
        composeRule.onNodeWithTag("search-query").performTextInputSelection(TextRange(2))
        fun assertInlineQueryKeepsFocusAndDraft(viewportTag: String) {
            composeRule.onNodeWithTag("search-query").assertIsFocused().assertIsDisplayed()
                .assert(hasAnyAncestor(hasTestTag(viewportTag)))
                .assert(SemanticsMatcher.expectValue(SemanticsProperties.TextSelectionRange, TextRange(2)))
                .assert(SemanticsMatcher("Editable query text remains unchanged") { node ->
                    node.config[SemanticsProperties.EditableText].text == "draft"
                })
            composeRule.runOnIdle { assertTrue("Selection, relocation and profile changes must not edit or execute the query", actions.isEmpty()) }
        }
        composeRule.runOnIdle { height.value = 180.dp }
        assertInlineQueryKeepsFocusAndDraft("search-results-scroll")
        composeRule.runOnIdle {
            environment.value = standardEnvironment.copy(
                preferences = DisplayPreferences(displayPreference = DisplayPreference.EINK), effectiveProfile = DisplayProfile.EINK,
                decisionReason = DisplayDecisionReason.MANUAL_EINK, motionPolicy = MotionPolicy.INSTANT)
        }
        assertInlineQueryKeepsFocusAndDraft("search-eink-results-viewport")
        composeRule.runOnIdle { environment.value = standardEnvironment }
        assertInlineQueryKeepsFocusAndDraft("search-results-scroll")
        composeRule.runOnIdle { assertTrue("Selection and relocation are not query edits", actions.isEmpty()); height.value = 900.dp }
        composeRule.onNodeWithTag("search-query").assertIsFocused()
            .assert(SemanticsMatcher.expectValue(SemanticsProperties.TextSelectionRange, TextRange(2)))
    }

    @Test
    fun profileChangeRetiresDisclosureFocusWithoutChangingTheDraftOrRunningSearch() {
        val environment = mutableStateOf(aggregateEnvironment())
        val draft = SearchDraft(query = "draft", selectedSourceIds = setOf("source.test"), sourceFilters = mapOf("source.test" to mapOf("sort" to "saved")))
        val ui = SearchUiState(draft = draft, sources = listOf(SearchSourceOption("source.test", "测试来源", aggregateDescriptor())))
        val actions = mutableListOf<SearchAction>()
        lateinit var inputModeManager: InputModeManager
        composeRule.setContent {
            DisplayEnvironmentProvider(environment.value) {
                TsuyomiTheme(environment.value) {
                    inputModeManager = LocalInputModeManager.current
                    SearchScreen(ui, { actions += it })
                }
            }
        }
        // Material buttons accept keyboard focus in non-touch mode; open without a touch click.
        composeRule.runOnIdle { assertTrue(inputModeManager.requestInputMode(InputMode.Keyboard)) }
        composeRule.onNodeWithText("来源（1）")
            .performSemanticsAction(SemanticsActions.RequestFocus) { it() }
            .assertIsFocused()
            .performKeyInput { pressKey(Key.Enter) }
        composeRule.onNodeWithText("完成").assertIsFocused()
        composeRule.runOnIdle {
            environment.value = environment.value.copy(preferences = DisplayPreferences(displayPreference = DisplayPreference.EINK),
                effectiveProfile = DisplayProfile.EINK, decisionReason = DisplayDecisionReason.MANUAL_EINK, motionPolicy = MotionPolicy.INSTANT)
        }
        composeRule.onNodeWithText("完成").assertDoesNotExist()
        composeRule.onNodeWithText("来源（1）").assertIsFocused()
        composeRule.runOnIdle { assertEquals(draft, ui.draft); assertTrue(actions.isEmpty()) }
    }

    @OptIn(ExperimentalTestApi::class)
    @Test
    fun compactEinkGridMovesQueryIntoMeasuredViewportWithoutLosingSelection() {
        val height = mutableStateOf(320.dp)
        val actions = mutableListOf<SearchAction>()
        val ui = SearchUiState(draft = SearchDraft(query = "draft"), items = listOf(aggregateBook()),
            phase = SearchPhase.COMPLETE, layout = SearchLayout.GRID)
        val environment = aggregateEnvironment().copy(
            preferences = DisplayPreferences(displayPreference = DisplayPreference.EINK), effectiveProfile = DisplayProfile.EINK,
            decisionReason = DisplayDecisionReason.MANUAL_EINK, motionPolicy = MotionPolicy.INSTANT)
        composeRule.setContent {
            DeviceConfigurationOverride(DeviceConfigurationOverride.ForcedSize(DpSize(320.dp, height.value))) {
                DeviceConfigurationOverride(DeviceConfigurationOverride.FontScale(2f)) {
                    DisplayEnvironmentProvider(environment) {
                        TsuyomiTheme(environment) { SearchScreen(ui, { actions += it }) }
                    }
                }
            }
        }
        val query = composeRule.onNodeWithTag("search-query")
        query.assertIsDisplayed().performSemanticsAction(SemanticsActions.RequestFocus) { it() }
        query.performTextInputSelection(TextRange(2))
        val viewport = composeRule.onNodeWithTag("search-eink-results-viewport").fetchSemanticsNode().boundsInRoot
        val bounds = query.fetchSemanticsNode().boundsInRoot
        assertTrue("The query belongs to the measured viewport when chrome leaves no useful grid row",
            bounds.left >= viewport.left && bounds.right <= viewport.right && bounds.top >= viewport.top && bounds.bottom <= viewport.bottom)
        composeRule.runOnIdle { height.value = 640.dp }
        query.assertIsFocused().assert(SemanticsMatcher.expectValue(SemanticsProperties.TextSelectionRange, TextRange(2)))
        composeRule.runOnIdle { assertTrue("Relocation must not edit or execute the query", actions.isEmpty()) }
    }

    private fun aggregateBook() = SourceBookSummary(BookIdentity.Remote("source.test", "aggregate"),
        "已加载作品", "作者", null, "https://example.test/book/aggregate")
}
