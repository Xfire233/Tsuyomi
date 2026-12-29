/*
 * SPDX-FileCopyrightText: 2026 Tsuyomi Contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package org.tsuyomi.feature.book

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.junit4.StateRestorationTester
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.windowInsetsPadding
import android.graphics.Insets
import android.view.WindowInsets as FrameworkWindowInsets
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.lightColorScheme
import org.tsuyomi.core.ui.components.TsuyomiDropdownMenu
import org.tsuyomi.core.ui.components.TsuyomiMeasuredPager
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.platform.LocalInputModeManager
import androidx.compose.ui.input.InputMode
import androidx.compose.ui.input.InputModeManager
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.test.DeviceConfigurationOverride
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.FontScale
import androidx.compose.ui.test.ForcedSize
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.state.ToggleableState
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.isDisplayed
import androidx.compose.ui.test.assertIsNotDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.assertIsNotSelected
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.hasStateDescription
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.filterToOne
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performScrollToIndex
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.pressKey
import androidx.compose.ui.test.click
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Rule
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Ignore
import org.junit.Test
import org.junit.runner.RunWith
import org.tsuyomi.core.display.DisplayDecisionReason
import org.tsuyomi.core.display.DisplayEnvironment
import org.tsuyomi.core.display.DisplayEnvironmentProvider
import org.tsuyomi.core.preferences.DisplayPreference
import org.tsuyomi.core.preferences.DisplayPreferences
import org.tsuyomi.core.display.DisplayProfile
import org.tsuyomi.core.display.MotionPolicy
import org.tsuyomi.core.media.api.CoverUiState
import org.tsuyomi.core.media.api.FallbackSpec
import org.tsuyomi.core.ui.theme.TsuyomiTypography
import org.tsuyomi.core.ui.theme.TsuyomiEInkPalette
import org.tsuyomi.core.ui.theme.TsuyomiSpacing
import org.tsuyomi.shared.model.BookIdentity
import org.tsuyomi.shared.sourcecontract.ReaderNavigationTarget
import org.tsuyomi.shared.sourcecontract.SourceBookSummary
import org.tsuyomi.shared.sourcecontract.SourceAuthorReference
import org.tsuyomi.shared.sourcecontract.SourceDirectoryUnit
import kotlin.math.abs


@RunWith(AndroidJUnit4::class)
class BookDetailInstrumentedTest {
    @get:Rule
    val compose = createComposeRule()

    @OptIn(ExperimentalTestApi::class)
    @Test
    fun einkDetailKeepsFittingSemanticModulesTogetherAndCentersReadingInsideContent() {
        val book = sourceBook().copy(title = "作品")
        val chapters = listOf(chapter("c1", "第一章", "第一卷"), chapter("c2", "第二章", "第一卷"))
        var localState by mutableStateOf(DetailLocalState(inLibrary = true))
        var description by mutableStateOf("简介")
        var density = 1f
        var fontScale by mutableStateOf(1f)
        var navigationWidth by mutableStateOf(64.dp)
        var parentConsumesBottom by mutableStateOf(false)
        var hostView: android.view.View? = null
        var expectedBottomInsetPx = 0f
        val readingTargets = mutableListOf<ReaderNavigationTarget>()
        val environment = standardTestEnvironment.copy(effectiveProfile = DisplayProfile.EINK, motionPolicy = MotionPolicy.INSTANT)
        compose.setContent {
            DeviceConfigurationOverride(DeviceConfigurationOverride.ForcedSize(DpSize(424.dp, 900.dp))) {
                DeviceConfigurationOverride(DeviceConfigurationOverride.FontScale(fontScale)) {
                    density = LocalDensity.current.density
                    hostView = LocalView.current
                    DisplayEnvironmentProvider(environment) {
                        MaterialTheme(typography = TsuyomiTypography) {
                            Row(Modifier.fillMaxSize().testTag("detail-host-viewport")
                                .then(if (parentConsumesBottom) Modifier.windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Bottom)) else Modifier)) {
                                Spacer(Modifier.width(navigationWidth))
                                BookDetailScreen(
                                    state = BookScreenState.Content(bookDetail(book, description, listOf("奇幻"), "连载")),
                                    directoryState = BookScreenState.Content(BookDirectory(book.identity, chapters)),
                                    localState = localState,
                                    mutation = null,
                                    coverState = CoverUiState.Fallback(FallbackSpec(book.title, book.identity.sourceId)),
                                    unreadOnly = false,
                                    descending = false,
                                    selectedChapterId = null,
                                    cacheState = DetailCacheState(),
                                    onCacheAction = {},
                                    onSetRating = {},
                                    onSearchAuthor = null,
                                    onSearchSourceAuthor = {},
                                    onToggleUnreadOnly = {},
                                    onToggleOrder = {},
                                    onSelectChapter = {},
                                    onContinueReading = { readingTargets += it },
                                    onAddToLibrary = {},
                                    onRequestRemoveFromLibrary = {},
                                    onRetry = {},
                                    onUseOfflineCache = {},
                                    onOpenVerification = {},
                                    onKeepDefaultLibrary = {},
                                    modifier = Modifier.weight(1f),
                                )
                            }
                        }
                    }
                }
            }
        }
        val tags = listOf("detail-identity-module", "detail-tag-surface", "detail-introduction-module", "detail-unread-filter", "detail-chapter-c1", "detail-chapter-c2")
        tags.forEach { compose.onNodeWithTag(it).assertIsDisplayed() }
        compose.onNodeWithText("上一页").assertDoesNotExist()
        compose.onNodeWithText("下一页").assertDoesNotExist()
        val identity = compose.onNodeWithTag("detail-identity-module").fetchSemanticsNode().boundsInRoot
        val tagModule = compose.onNodeWithTag("detail-tag-surface").fetchSemanticsNode().boundsInRoot
        val introduction = compose.onNodeWithTag("detail-introduction-module").fetchSemanticsNode().boundsInRoot
        assertTrue(tagModule.top >= identity.bottom - 1f)
        assertTrue(introduction.top >= tagModule.bottom - 1f)
        val author = compose.onNodeWithTag("detail-author")
        val touchBounds = author.fetchSemanticsNode().touchBoundsInRoot
        assertTrue(touchBounds.width >= 48f * density - 1f && touchBounds.height >= 48f * density - 1f)
        val pixels = author.captureToImage().toPixelMap()
        var borderTop = pixels.height
        var borderBottom = -1
        for (y in 0 until pixels.height) {
            for (x in 0 until pixels.width) {
                val pixel = pixels[x, y]
                val gray = TsuyomiEInkPalette.N50
                if (abs(pixel.red - gray.red) < 0.02f && abs(pixel.green - gray.green) < 0.02f && abs(pixel.blue - gray.blue) < 0.02f) {
                    borderTop = minOf(borderTop, y)
                    borderBottom = maxOf(borderBottom, y)
                }
            }
        }
        assertTrue("The author must retain a visible fine gray frame", borderBottom >= borderTop)
        assertTrue("The visible author frame must not fill its 48dp touch target", borderBottom - borderTop + 1 < 48f * density - 1f)
        fun assertReadingCentered() {
            val body = compose.onNodeWithTag("book-detail-pages").fetchSemanticsNode().boundsInRoot
            val actionNode = compose.onNodeWithTag("detail-reading-fab").assertIsDisplayed().fetchSemanticsNode()
            val actionPosition = actionNode.positionInRoot
            val actionBottom = actionPosition.y + actionNode.size.height
            val host = compose.onNodeWithTag("detail-host-viewport").fetchSemanticsNode().boundsInRoot
            assertTrue(abs(actionPosition.x + actionNode.size.width / 2f - body.center.x) <= 1f)
            if (navigationWidth > 0.dp) {
                assertTrue("The content center must account for the occupied navigation lane", actionPosition.x + actionNode.size.width / 2f > host.center.x + 1f)
            }
            assertTrue(actionPosition.y >= body.bottom - 1f)
            assertTrue("The entire reading target must retain 48dp within the viewport", actionNode.boundsInRoot.height >= 48f * density - 1f && actionNode.touchBoundsInRoot.height >= 48f * density - 1f)
            assertTrue("The complete outer reading action must remain above the safe bottom", actionBottom <= host.bottom - expectedBottomInsetPx + 1f)
            if (expectedBottomInsetPx > 0f) {
                assertEquals("A parent-consumed bottom inset must not be consumed twice", host.bottom - expectedBottomInsetPx - TsuyomiSpacing.Sm.value * density, actionBottom, 1f)
            }
        }
        assertReadingCentered()
        compose.onNodeWithTag("detail-reading-fab").performClick()
        compose.runOnIdle { assertEquals("c1", readingTargets.single().contentId); localState = localState.copy(progressChapterId = "c2") }
        assertReadingCentered()
        compose.onNodeWithText("继续阅读").assertIsDisplayed()
        compose.onNodeWithTag("detail-reading-fab").performClick()
        compose.runOnIdle { assertEquals(listOf("c1", "c2"), readingTargets.map { it.contentId }) }
        val view = requireNotNull(hostView)
        val originalInsets = compose.runOnIdle { requireNotNull(view.rootWindowInsets) }
        // API29 derives navigation bounds from stable root insets; keep the injected bottom within that real bound.
        val bottomInsetPx = minOf((80f * density).toInt(), originalInsets.stableInsetBottom)
        assertTrue("The inset regression requires a nonzero physical navigation inset", bottomInsetPx > 0)
        val navigationInsets = FrameworkWindowInsets.Builder(originalInsets)
            .setSystemWindowInsets(Insets.of(originalInsets.systemWindowInsetLeft, originalInsets.systemWindowInsetTop,
                originalInsets.systemWindowInsetRight, bottomInsetPx))
            .setStableInsets(Insets.of(originalInsets.stableInsetLeft, originalInsets.stableInsetTop,
                originalInsets.stableInsetRight, bottomInsetPx))
            .build()
        try {
            compose.runOnIdle {
                expectedBottomInsetPx = bottomInsetPx.toFloat()
                view.dispatchApplyWindowInsets(navigationInsets)
            }
            for (rail in listOf(false, true)) {
                for (scale in listOf(1f, 2f)) {
                    compose.runOnIdle {
                        parentConsumesBottom = rail
                        navigationWidth = if (rail) 64.dp else 0.dp
                        fontScale = scale
                    }
                    assertReadingCentered()
                    compose.onNodeWithText("继续阅读").assertIsDisplayed()
                }
            }
        } finally {
            compose.runOnIdle {
                fontScale = 1f
                parentConsumesBottom = false
                navigationWidth = 64.dp
                expectedBottomInsetPx = 0f
                view.dispatchApplyWindowInsets(originalInsets)
            }
        }
        val longDescription = (1..60).joinToString("\n") { "第${it.toString().padStart(2, '0')}段完整简介。" }
        compose.runOnIdle { description = longDescription }
        compose.onNodeWithTag("detail-introduction-expand").assertIsDisplayed().performClick()
        val textScope = hasTestTag("detail-introduction-text") or hasAnyAncestor(hasTestTag("detail-introduction-text"))
        val visiblePassage = StringBuilder()
        var pageTransitions = 0
        while (true) {
            val displayedLines = compose.onAllNodes(textScope, useUnmergedTree = true).fetchSemanticsNodes()
                .filter { node ->
                    node.config.getOrNull(SemanticsProperties.Text)?.isNotEmpty() == true &&
                        compose.onNode(SemanticsMatcher("Introduction line ${node.id}") { it.id == node.id }, useUnmergedTree = true).isDisplayed()
                }
                .sortedBy { it.positionInRoot.y }
            val body = compose.onNodeWithTag("book-detail-pages").fetchSemanticsNode().boundsInRoot
            val footerTop = minOf(
                compose.onNodeWithText("上一页").fetchSemanticsNode().positionInRoot.y,
                compose.onAllNodes(SemanticsMatcher.expectValue(SemanticsProperties.LiveRegion, androidx.compose.ui.semantics.LiveRegionMode.Polite))
                    .fetchSemanticsNodes().minOf { it.positionInRoot.y },
            )
            var previousBottom = body.top
            displayedLines.forEach { node ->
                assertTrue("Displayed introduction lines must not overlap", node.positionInRoot.y >= previousBottom - 1f)
                previousBottom = node.positionInRoot.y + node.size.height
                assertTrue("A complete introduction line must remain above the footer", previousBottom <= footerTop + 1f)
                assertTrue(node.positionInRoot.x >= body.left - 1f && node.positionInRoot.x + node.size.width <= body.right + 1f)
                node.config.getOrNull(SemanticsProperties.Text).orEmpty().forEach { visiblePassage.append(it.text) }
            }
            if (compose.onNodeWithTag("detail-introduction-collapse").isDisplayed()) break
            compose.onNodeWithText("下一页").assertIsEnabled().performClick()
            assertTrue("Expanded introduction must end within its finite passage", ++pageTransitions <= 60)
        }
        assertTrue("Expanded introduction must really overflow", pageTransitions > 0)
        assertEquals(longDescription, visiblePassage.toString())
        compose.onNodeWithTag("detail-introduction-collapse").performClick()
        compose.onNodeWithTag("detail-introduction-expand").assertIsDisplayed()
        compose.onNodeWithTag("detail-reading-fab").assertIsDisplayed()
        compose.runOnIdle { assertEquals(listOf("c1", "c2"), readingTargets.map { it.contentId }) }
    }

    @Test
    fun einkIntroductionExpandsAndCollapsesThroughSemanticTextButtons() {
        val description = List(6) { "真实简介内容。" }.joinToString("\n")
        compose.setContent {
            DisplayEnvironmentProvider(standardTestEnvironment.copy(effectiveProfile = DisplayProfile.EINK)) {
                MaterialTheme(typography = TsuyomiTypography) {
                    DetailIntroductionModule(description)
                }
            }
        }
        val expand = compose.onNodeWithTag("detail-introduction-expand")
        expand.assert(SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.Button)).performClick()
        compose.onNodeWithTag("detail-introduction-collapse")
            .assert(SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.Button)).performClick()
        expand.assertIsDisplayed()
    }

    @OptIn(ExperimentalTestApi::class)
    @Test
    fun directoryFilterAndOrderingRemainReachableAtNarrowLargeFontWidths() {
        var fontScale by mutableStateOf(1f)
        var unreadOnly by mutableStateOf(false)
        var descending by mutableStateOf(false)
        var density = 1f
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        compose.setContent {
            DeviceConfigurationOverride(DeviceConfigurationOverride.ForcedSize(DpSize(320.dp, 640.dp))) {
                DeviceConfigurationOverride(DeviceConfigurationOverride.FontScale(fontScale)) {
                    density = LocalDensity.current.density
                    DisplayEnvironmentProvider(standardTestEnvironment) {
                        MaterialTheme {
                            Column(Modifier.fillMaxWidth().testTag("directory-controls-viewport")) {
                                DetailDirectoryHeader(
                                    totalChapters = 213,
                                    unreadOnly = unreadOnly,
                                    unreadFilterAvailable = true,
                                    descending = descending,
                                    onToggleUnreadOnly = { unreadOnly = !unreadOnly },
                                    onToggleOrder = { descending = !descending },
                                )
                            }
                        }
                    }
                }
            }
        }
        for (scale in listOf(1f, 2f)) {
            compose.runOnIdle {
                fontScale = scale
                unreadOnly = false
                descending = false
            }
            val viewport = compose.onNodeWithTag("directory-controls-viewport")
                .fetchSemanticsNode().boundsInRoot
            val filter = compose.onNodeWithTag("detail-unread-filter")
            val order = compose.onNodeWithContentDescription(context.getString(R.string.book_order_ascending))
            for (control in listOf(filter, order)) {
                control.assertIsDisplayed()
                val bounds = control.fetchSemanticsNode().touchBoundsInRoot
                assertTrue("control clipped at fontScale=$scale: $bounds vs $viewport",
                    bounds.left >= viewport.left - 1f && bounds.right <= viewport.right + 1f)
                assertTrue(bounds.width >= 48f * density - 1f && bounds.height >= 48f * density - 1f)
            }
            filter.performTouchInput { click() }
            filter.assertIsSelected()
            order.performTouchInput { click() }
            compose.onNodeWithContentDescription(context.getString(R.string.book_order_descending)).assertIsDisplayed()
            compose.runOnIdle { assertTrue(descending && unreadOnly) }
        }
    }

    @OptIn(ExperimentalTestApi::class)
    @Test
    fun directoryCountsUseAdmittedUnitsAndPreserveReadingAndRowTargets() {
        val remote = sourceBook().identity
        val local = BookIdentity.Local("01234567-89ab-cdef-0123-456789abcdef")
        // Identical page-shaped labels/IDs on chapter paths ensure copy never classifies semantics.
        val pages = (1..880).map { chapter("page-$it", "第${it}页", "同一目录") }
        val authored = pages.take(2).mapIndexed { index, target -> target.copy(fragment = "anchor-$index") }
        val cases = listOf(
            BookDirectory(remote, pages, unit = SourceDirectoryUnit.PAGE),
            BookDirectory(remote, pages.take(2), unit = SourceDirectoryUnit.CHAPTER),
            BookDirectory(remote, pages.take(2)),
            BookDirectory(local, authored, authoredNavigation = true),
            BookDirectory(BookIdentity.Local("01234567-89ab-cdef-0123-456789abcdee"), pages.take(2)),
        )
        var directory by mutableStateOf(cases.first())
        var progressKnown by mutableStateOf(false)
        val selected = mutableListOf<ReaderNavigationTarget>()
        val continued = mutableListOf<ReaderNavigationTarget>()
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        compose.setContent {
            DeviceConfigurationOverride(DeviceConfigurationOverride.ForcedSize(DpSize(420.dp, 1100.dp))) {
                DisplayEnvironmentProvider(standardTestEnvironment) { MaterialTheme {
                    BookDetailScreen(
                        state = BookScreenState.Content(BookDetailContent(directory.identity, "目录单位")),
                        directoryState = BookScreenState.Content(directory),
                        localState = DetailLocalState(progressKnown = progressKnown, completedChaptersKnown = progressKnown),
                        mutation = null,
                        coverState = CoverUiState.Fallback(FallbackSpec("目录单位", null)),
                        unreadOnly = false, descending = false, selectedChapterId = null,
                        cacheState = DetailCacheState(), onCacheAction = {}, onSetRating = {},
                        onSearchAuthor = null, onToggleUnreadOnly = {}, onToggleOrder = {},
                        onSelectChapter = { selected += it }, onContinueReading = { continued += it },
                        onAddToLibrary = {}, onRequestRemoveFromLibrary = {}, onRetry = {},
                        onUseOfflineCache = {}, onOpenVerification = {}, onKeepDefaultLibrary = {},
                    )
                } }
            }
        }
        // Room has not resolved progress yet. The exact row works, but Start and unread are not facts.
        compose.onNodeWithTag("detail-reading-fab").assertDoesNotExist()
        val earlyTarget = directory.navigationTargets[1]
        compose.onNodeWithTag("detail-chapter-${earlyTarget.contentId}").assertIsDisplayed().performClick()
        compose.runOnIdle {
            assertEquals(listOf(earlyTarget), selected)
            progressKnown = true
        }
        for (candidate in cases) {
            compose.runOnIdle { directory = candidate; selected.clear(); continued.clear() }
            val isPage = candidate.unit == SourceDirectoryUnit.PAGE
            val count = candidate.navigationTargets.size
            val countLabel = context.getString(if (isPage) R.string.book_page_count else R.string.book_chapter_count, count)
            // The full-directory total and the merged, accessible volume button both expose the unit.
            compose.onAllNodesWithText(countLabel, useUnmergedTree = true).assertCountEquals(2)
            compose.onAllNodesWithText(context.getString(if (isPage) R.string.book_chapter_count else R.string.book_page_count, count),
                useUnmergedTree = true).assertCountEquals(0)
            compose.onNodeWithText("同一目录").assert(hasStateDescription(context.getString(R.string.book_volume_expanded)))
            compose.onNodeWithTag("detail-unread-filter").assert(hasStateDescription(context.getString(
                if (isPage) R.string.book_unread_filter_all_pages else R.string.book_unread_filter_all)))
            compose.onNodeWithTag("detail-reading-fab").assertIsDisplayed().performClick()
            val target = candidate.navigationTargets[1]
            compose.onNodeWithTag("detail-chapter-${target.contentId}").assertIsDisplayed().performClick()
            compose.runOnIdle {
                assertEquals(listOf(candidate.navigationTargets.first()), continued)
                assertEquals(listOf(target), selected)
            }
        }
    }

    @Test
    fun directoryGroupsChaptersByVolumeAndDefaultsToCurrentVolume() {
        val book = sourceBook()
        val chapters = listOf(
            chapter("v1-c1", "第一卷 第一章", "第一卷"),
            chapter("v1-c2", "第一卷 第二章", "第一卷"),
            chapter("v2-c1", "第二卷 第一章", "第二卷"),
            chapter("v2-c2", "第二卷 第二章", "第二卷"),
            chapter("v3-c1", "第三卷 第一章", "第三卷"),
        )
        compose.setContent {
            DisplayEnvironmentProvider(standardTestEnvironment) {
            var unreadOnly by remember { mutableStateOf(false) }
            MaterialTheme {
                StandardBookDetailScreen(state = BookScreenState.Content(bookDetail(book, "简介", emptyList(), "连载")),
                directoryState = BookScreenState.Content(BookDirectory(book.identity, chapters)),
                localState = DetailLocalState(
                    inLibrary = true,
                    progressChapterId = "v2-c1",
                    progressChapterFraction = 0.4,
                    completedChapterIds = setOf("v1-c1", "v1-c2"),
                ),
                mutation = null,
                coverState = CoverUiState.Fallback(FallbackSpec(book.title, null)),
                unreadOnly = unreadOnly,
                descending = false,
                selectedChapterId = null,
                cacheState = DetailCacheState(),
                onCacheAction = {},
                onSetRating = {},
                onSearchAuthor = {},
                onConfirmTag = {},
                onToggleUnreadOnly = { unreadOnly = !unreadOnly },
                onToggleOrder = {},
                onSelectChapter = {},
                onContinueReading = {},
                onAddToLibrary = {},
                onRequestRemoveFromLibrary = {},
                onRetry = {},
                onUseOfflineCache = {},
                onOpenVerification = {},
                onKeepDefaultLibrary = {},
                )
            }
            }
        }

        compose.onNodeWithText("第二卷").assert(hasStateDescription("已展开"))
        compose.onNodeWithText("第二卷 第一章").assertIsDisplayed()
        compose.onNodeWithText("第一卷").assert(hasStateDescription("已收起"))
        compose.onNodeWithText("第一卷 第一章").assertDoesNotExist()
        compose.onNodeWithContentDescription("当前顺序：正序，点按切换").assertExists()
        compose.onNodeWithText("仅看未读").assertIsNotSelected().assert(hasStateDescription("当前筛选：全部章节"))

        compose.onNodeWithText("第一卷").performClick()
        compose.onNodeWithText("第一卷").assert(hasStateDescription("已展开"))
        compose.onNodeWithText("第一卷 第一章").assertIsDisplayed()
        compose.onNodeWithText("仅看未读").performClick()
        compose.onNodeWithText("仅看未读").assertIsSelected().assert(hasStateDescription("当前筛选：仅看未读"))
        compose.onNodeWithText("第一卷").assertDoesNotExist()
        compose.onNodeWithText("第二卷 第一章").assertIsDisplayed()
    }

    @OptIn(ExperimentalTestApi::class)
    @Test
    fun einkDetailUsesCanonicalActionsAndRestoresDiscreteChapterPageAcrossProfileFlip() {
        val identity = BookIdentity.Local("01234567-89ab-cdef-0123-456789abcdef")
        var bookTitle by mutableStateOf("本地作品")
        val chapters = (1..25).map { index ->
            chapter("c$index", "第 $index 章", "第一卷")
        }
        var eink by mutableStateOf(true)
        var rating: Int? = null
        var searchedAuthor: String? = null
        var tagEditorOpen by mutableStateOf(false)
        var tagDraft by mutableStateOf("")
        val selectedTargets = mutableListOf<ReaderNavigationTarget>()
        var density = 1f
        val restoration = StateRestorationTester(compose)
        val einkEnvironment = standardTestEnvironment.copy(
            preferences = standardTestEnvironment.preferences.copy(displayPreference = DisplayPreference.EINK),
            effectiveProfile = DisplayProfile.EINK,
            decisionReason = DisplayDecisionReason.MANUAL_EINK,
            motionPolicy = MotionPolicy.INSTANT,
        )

        restoration.setContent {
            DeviceConfigurationOverride(DeviceConfigurationOverride.ForcedSize(DpSize(320.dp, 480.dp))) {
            DeviceConfigurationOverride(DeviceConfigurationOverride.FontScale(2f)) {
            density = LocalDensity.current.density
            val environment = if (eink) einkEnvironment else standardTestEnvironment
            DisplayEnvironmentProvider(environment) {
                MaterialTheme {
                    BookDetailScreen(
                        state = BookScreenState.Content(
                            BookDetailContent(
                                identity = identity,
                                title = bookTitle,
                                author = "作者",
                                description = "简介",
                                tags = listOf("奇幻"),
                            ),
                        ),
                        directoryState = BookScreenState.Content(BookDirectory(identity, chapters)),
                        localState = DetailLocalState(
                            inLibrary = true,
                            localTagsEditable = true,
                            readLater = true,
                            progressChapterId = "c22",
                        ),
                        mutation = null,
                        coverState = CoverUiState.Fallback(FallbackSpec(bookTitle, null)),
                        unreadOnly = false,
                        descending = false,
                        selectedChapterId = null,
                        cacheState = DetailCacheState(),
                        onCacheAction = {},
                        onSetRating = { rating = it },
                        onSearchAuthor = { searchedAuthor = it },
                        onToggleUnreadOnly = {},
                        onToggleOrder = {},
                        onSelectChapter = { selectedTargets += it },
                        onContinueReading = {},
                        onAddToLibrary = {},
                        onRequestRemoveFromLibrary = {},
                        onRetry = {},
                        onUseOfflineCache = {},
                        onOpenVerification = {},
                        tagEditorOpen = tagEditorOpen,
                        tagDraft = tagDraft,
                        onOpenTagEditor = { tagEditorOpen = true },
                        onTagDraftChange = { tagDraft = it },
                        onDismissTagEditor = { tagEditorOpen = false },
                        onConfirmTag = { tagEditorOpen = false },
                        onKeepDefaultLibrary = {},
                    )
                }
            }
            }
            }
        }

        fun reachTag(tag: String, direction: String) {
            repeat(150) {
                if (compose.onNodeWithTag(tag).isDisplayed()) return
                compose.onNodeWithText(direction).assertIsEnabled().performClick()
            }
            error("Detail action $tag was unreachable")
        }
        // Reading progress is not a restored Detail page anchor; reach it through visible page controls.
        compose.onNodeWithTag("detail-identity-module").assertIsDisplayed()
        compose.onNodeWithTag("detail-cover").assertIsDisplayed()
        compose.onNodeWithText("首页").assertIsNotEnabled()
        compose.onNodeWithText("上一页").assertIsNotEnabled()
        reachTag("detail-chapter-c22", "下一页")
        compose.onNodeWithTag("detail-chapter-c22").assertIsDisplayed()
        compose.onNodeWithText("末页").assertIsEnabled().performClick()
        compose.onNodeWithTag("detail-chapter-c25").assertIsDisplayed()
        compose.onNodeWithText("末页").assertIsNotEnabled()
        compose.onNodeWithText("下一页").assertIsNotEnabled()
        compose.onNodeWithText("首页").assertIsEnabled().performClick()
        compose.onNodeWithTag("detail-identity-module").assertIsDisplayed()
        compose.onNodeWithText("首页").assertIsNotEnabled()
        compose.onNodeWithText("上一页").assertIsNotEnabled()
        listOf("detail-cover", "detail-title-block", "detail-author", "detail-rating-star-3-touch").forEach {
            compose.onNodeWithTag(it).assertIsDisplayed()
        }
        val cover = compose.onNodeWithTag("detail-cover").fetchSemanticsNode()
        assertEquals(135f * density, cover.size.width.toFloat(), 1f)
        assertEquals(189f * density, cover.size.height.toFloat(), 1f)
        fun assertIdentityActionFits(tag: String) {
            val target = compose.onNodeWithTag(tag).assertIsDisplayed().fetchSemanticsNode()
            val body = compose.onNodeWithTag("book-detail-pages").fetchSemanticsNode().boundsInRoot
            val footerTop = minOf(
                compose.onNodeWithText("上一页").fetchSemanticsNode().positionInRoot.y,
                compose.onAllNodes(SemanticsMatcher.expectValue(SemanticsProperties.LiveRegion, androidx.compose.ui.semantics.LiveRegionMode.Polite))
                    .fetchSemanticsNodes().minOf { it.positionInRoot.y },
            )
            assertTrue("The complete identity action must remain above the footer", target.positionInRoot.y + target.size.height <= footerTop + 1f)
            assertTrue(target.positionInRoot.x >= body.left - 1f && target.positionInRoot.x + target.size.width <= body.right + 1f)
            assertTrue(target.touchBoundsInRoot.width >= 48f * density - 1f && target.touchBoundsInRoot.height >= 48f * density - 1f)
        }
        assertIdentityActionFits("detail-author")
        assertIdentityActionFits("detail-rating-star-3-touch")
        reachTag("detail-rating-star-3-touch", "上一页")
        compose.onNodeWithTag("detail-rating-star-3-touch").performClick()
        compose.runOnIdle { assertEquals(3, rating) }
        compose.onNodeWithText("下一页").assertIsEnabled().performClick()
        compose.onNodeWithTag("detail-library-action").assertIsDisplayed()
        compose.onNodeWithTag("detail-tag-surface").assertIsDisplayed()
        assertIdentityActionFits("detail-library-action")
        val continuationStatus = compose.onAllNodes(
            SemanticsMatcher.expectValue(SemanticsProperties.LiveRegion, androidx.compose.ui.semantics.LiveRegionMode.Polite),
        ).fetchSemanticsNodes().flatMap { it.config.getOrNull(SemanticsProperties.Text).orEmpty() }
        restoration.emulateSavedInstanceStateRestore()
        compose.onNodeWithTag("detail-library-action").assertIsDisplayed()
        compose.onNodeWithTag("detail-tag-surface").assertIsDisplayed()
        assertIdentityActionFits("detail-library-action")
        assertEquals(continuationStatus, compose.onAllNodes(
            SemanticsMatcher.expectValue(SemanticsProperties.LiveRegion, androidx.compose.ui.semantics.LiveRegionMode.Polite),
        ).fetchSemanticsNodes().flatMap { it.config.getOrNull(SemanticsProperties.Text).orEmpty() })
        reachTag("detail-author", "上一页")
        compose.onNodeWithTag("detail-author")
            .assert(SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.Button))
            .performClick()
        compose.runOnIdle { assertEquals("作者", searchedAuthor) }
        reachTag("detail-add-tag", "下一页")
        compose.onNodeWithTag("detail-add-tag").assertIsEnabled().performClick()
        compose.onNodeWithTag("detail-add-tag-input").assertIsDisplayed()
        compose.runOnIdle { tagEditorOpen = false }
        reachTag("detail-chapter-c1", "下一页")
        compose.onNodeWithTag("detail-chapter-c1").performClick()
        compose.runOnIdle { assertEquals("c1", selectedTargets.single().contentId) }
        val chapterPage = chapters.filter { compose.onNodeWithTag("detail-chapter-${it.contentId}").isDisplayed() }
            .map { it.contentId }
        val pageStatus = compose.onAllNodes(
            SemanticsMatcher.expectValue(SemanticsProperties.LiveRegion, androidx.compose.ui.semantics.LiveRegionMode.Polite),
        ).fetchSemanticsNodes().flatMap { it.config.getOrNull(SemanticsProperties.Text).orEmpty() }
        compose.runOnIdle { eink = false }
        compose.waitForIdle()
        compose.runOnIdle { eink = true }
        compose.waitForIdle()
        compose.onNodeWithTag("detail-chapter-c1").assertIsDisplayed()
        compose.onNodeWithTag("detail-chapter-c22").assertIsNotDisplayed()
        assertEquals(chapterPage, chapters.filter { compose.onNodeWithTag("detail-chapter-${it.contentId}").isDisplayed() }
            .map { it.contentId })
        assertEquals(pageStatus, compose.onAllNodes(
            SemanticsMatcher.expectValue(SemanticsProperties.LiveRegion, androidx.compose.ui.semantics.LiveRegionMode.Polite),
        ).fetchSemanticsNodes().flatMap { it.config.getOrNull(SemanticsProperties.Text).orEmpty() })
        restoration.emulateSavedInstanceStateRestore()
        compose.onNodeWithTag("detail-chapter-c1").assertIsDisplayed()
        assertEquals(chapterPage, chapters.filter { compose.onNodeWithTag("detail-chapter-${it.contentId}").isDisplayed() }.map { it.contentId })
        val fullTitle = "逐字保留的完整作品标题".repeat(24)
        compose.runOnIdle { bookTitle = fullTitle }
        compose.onNodeWithText("首页").assertIsEnabled().performClick()
        compose.onNodeWithTag("detail-title-overflow").performClick()
        reachTag("detail-title-flow", "下一页")
        val visibleTitle = StringBuilder()
        var titlePages = 0
        val titleScope = hasTestTag("detail-title-flow") or hasAnyAncestor(hasTestTag("detail-title-flow"))
        while (compose.onNodeWithTag("detail-title-flow").isDisplayed()) {
            val displayedText = compose.onAllNodes(titleScope, useUnmergedTree = true).fetchSemanticsNodes()
                .filter { node ->
                    node.config.getOrNull(SemanticsProperties.Text)?.isNotEmpty() == true &&
                        compose.onNode(SemanticsMatcher("Title text ${node.id}") { it.id == node.id }, useUnmergedTree = true).isDisplayed()
                }
                .sortedBy { it.positionInRoot.y }
            assertTrue("Each visible title page must contain rendered text", displayedText.isNotEmpty())
            val body = compose.onNodeWithTag("book-detail-pages").fetchSemanticsNode().boundsInRoot
            val footerTop = minOf(
                compose.onNodeWithText("上一页").fetchSemanticsNode().positionInRoot.y,
                compose.onAllNodes(SemanticsMatcher.expectValue(SemanticsProperties.LiveRegion, androidx.compose.ui.semantics.LiveRegionMode.Polite))
                    .fetchSemanticsNodes().minOf { it.positionInRoot.y },
            )
            var previousBottom = body.top
            displayedText.forEach { node ->
                assertTrue("Displayed title segments must not overlap", node.positionInRoot.y >= previousBottom - 1f)
                previousBottom = node.positionInRoot.y + node.size.height
                assertTrue("The entire title segment must remain above the footer", previousBottom <= footerTop + 1f)
                assertTrue(node.positionInRoot.x >= body.left - 1f && node.positionInRoot.x + node.size.width <= body.right + 1f)
                node.config.getOrNull(SemanticsProperties.Text).orEmpty().forEach { visibleTitle.append(it.text) }
            }
            titlePages++
            if (compose.onNodeWithTag("detail-author").isDisplayed()) break
            compose.onNodeWithText("下一页").assertIsEnabled().performClick()
            assertTrue("The complete title must remain reachable within its real text pages", titlePages <= fullTitle.length)
        }
        assertTrue("The expanded title must actually overflow", titlePages > 1)
        assertEquals(fullTitle, visibleTitle.toString())
        compose.onNodeWithTag("detail-title-overflow").assert(hasStateDescription("完整标题已展开")).performClick()
        compose.onNodeWithTag("detail-cover").assertIsDisplayed()
        compose.onNodeWithTag("detail-author").assertIsDisplayed()
        compose.onNodeWithTag("detail-rating-star-3-touch").assertIsDisplayed()
        compose.onNodeWithText("首页").assertIsNotEnabled()
        compose.onNodeWithText("上一页").assertIsNotEnabled()
    }

    @Test
    fun exactUpdateFocusExpandsAndScrollsToItsChapterWithoutChangingResume() {
        val book = sourceBook()
        val chapters = listOf(
            chapter("v1-c1", "第一卷 第一章", "第一卷"),
            chapter("v2-c1", "第二卷 第一章", "第二卷"),
            chapter("v3-c1", "第三卷 第一章", "第三卷"),
        )
        var focusHandled = 0
        compose.setContent {
            DisplayEnvironmentProvider(standardTestEnvironment) {
            MaterialTheme {
                StandardBookDetailScreen(state = BookScreenState.Content(bookDetail(book, "简介", emptyList(), "连载")),
                directoryState = BookScreenState.Content(BookDirectory(book.identity, chapters)),
                localState = DetailLocalState(
                    inLibrary = true,
                    progressChapterId = "v1-c1",
                ),
                mutation = null,
                coverState = CoverUiState.Fallback(FallbackSpec(book.title, null)),
                unreadOnly = false,
                descending = false,
                selectedChapterId = null,
                cacheState = DetailCacheState(),
                onCacheAction = {},
                onSetRating = {},
                onSearchAuthor = {},
                onConfirmTag = {},
                onToggleUnreadOnly = {},
                onToggleOrder = {},
                onSelectChapter = {},
                onContinueReading = {},
                onAddToLibrary = {},
                onRequestRemoveFromLibrary = {},
                onRetry = {},
                onUseOfflineCache = {},
                onOpenVerification = {},
                onKeepDefaultLibrary = {},
                focusChapterId = "v3-c1",
                onFocusHandled = { focusHandled++ },
                )
            }
            }
        }

        compose.waitUntil(5_000) { focusHandled == 1 }
        compose.onNodeWithTag("detail-chapter-v3-c1").assertIsDisplayed()
        compose.onNodeWithTag("detail-chapter-v1-c1").assert(hasStateDescription("未读，当前阅读"))
    }

    @Test
    fun unresolvedAddCannotBeLocallyUnlocked() {
        val book = sourceBook()
        var operation by mutableStateOf("ADD")
        var resyncCalls = 0
        var retryCalls = 0
        var resyncMessage by mutableStateOf<String?>(null)
        compose.setContent {
            DisplayEnvironmentProvider(standardTestEnvironment) {
                MaterialTheme {
                    StandardBookDetailScreen(state = BookScreenState.Content(bookDetail(book, "简介", emptyList(), "连载")),
                    directoryState = BookScreenState.Loading,
                    localState = DetailLocalState(
                        reconciliationOperation = operation,
                        reconciliation = "UNRESOLVED",
                    ),
                    mutation = DetailMutationStatus(DetailMutationOperation.RECONCILE_RETRY, DetailMutationPhase.ERROR, "remote-result-unresolved"),
                    coverState = CoverUiState.Fallback(FallbackSpec(book.title, null)),
                    unreadOnly = false,
                    descending = false,
                    selectedChapterId = null,
                    cacheState = DetailCacheState(),
                    onCacheAction = {},
                    onSetRating = {},
                    onSearchAuthor = {},
                    onConfirmTag = {},
                    onToggleUnreadOnly = {},
                    onToggleOrder = {},
                    onSelectChapter = {},
                    onContinueReading = {},
                    onAddToLibrary = {},
                    onRequestRemoveFromLibrary = {},
                    onRetry = {},
                    onUseOfflineCache = {},
                    onOpenVerification = {},
                    onKeepDefaultLibrary = {},
                    resyncMessage = resyncMessage,
                    onResyncRemoteLibrary = { resyncCalls++; resyncMessage = "已重新读取网站收藏，操作结果仍待确认。" },
                    onRetryRemoteReconciliation = { retryCalls++ },
                    )
                }
            }
        }

        compose.onAllNodesWithTag("book-detail-unresolved-banner").assertCountEquals(1)
        compose.onNodeWithText("remote-result-unresolved").assertDoesNotExist()
        compose.onNodeWithText("加入网站收藏结果待确认").assertIsDisplayed()
        compose.onAllNodesWithTag("cover-unresolved-badge", useUnmergedTree = true).assertCountEquals(0)
        compose.onNodeWithText("重新校准").performClick()
        assertEquals(1, resyncCalls)
        assertEquals(0, retryCalls)
        compose.onNodeWithText("已重新读取网站收藏，操作结果仍待确认。").assertIsDisplayed()
        compose.onAllNodesWithTag("book-detail-unresolved-banner").assertCountEquals(1)
        compose.onNodeWithText("重试加入网站收藏").performClick()
        assertEquals(1, retryCalls)
        compose.onNodeWithText("仅解除锁定").assertDoesNotExist()

        operation = "MOVE"
        compose.onNodeWithContentDescription("网站收藏移动结果待确认", useUnmergedTree = true).assertIsDisplayed()
        compose.onNodeWithText("重试移动网站收藏").assertIsDisplayed()
        compose.onNodeWithText("仅解除锁定").assertDoesNotExist()
    }

    @Test
    fun nativeConfirmedWebsiteOutcomesRenderWithoutLegacyCapabilitiesAndReplaceStaleSuccess() {
        val book = sourceBook()
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val added = context.getString(R.string.book_mutation_success, "加入网站收藏")
        val removed = context.getString(R.string.book_mutation_success, "从网站取消收藏")
        val removing = context.getString(R.string.book_mutation_working, "从网站取消收藏")
        val inLibrary = context.getString(R.string.book_in_library)
        var localState by mutableStateOf(DetailLocalState(
            inLibrary = true,
            rating = 3,
            progressChapterId = "c1",
            // Native favorites must not depend on the legacy remote-library capability gates.
            remoteRemoveEnabled = false,
            remoteMoveEnabled = false,
            reconciliationReadOnly = true,
        ))
        var mutation by mutableStateOf<DetailMutationStatus?>(null)
        var localAddCalls = 0
        var localRemoveCalls = 0
        compose.setContent {
            DisplayEnvironmentProvider(standardTestEnvironment) {
                MaterialTheme {
                    BookDetailScreen(
                        state = BookScreenState.Content(bookDetail(book, "简介", emptyList(), "连载")),
                        directoryState = BookScreenState.Content(BookDirectory(book.identity, listOf(chapter("c1", "第一章", "第一卷")))),
                        localState = localState,
                        mutation = mutation,
                        coverState = CoverUiState.Fallback(FallbackSpec(book.title, book.identity.sourceId)),
                        unreadOnly = false,
                        descending = false,
                        selectedChapterId = null,
                        cacheState = DetailCacheState(),
                        onCacheAction = {},
                        onSetRating = { localState = localState.copy(rating = it) },
                        onSearchAuthor = null,
                        onToggleUnreadOnly = {},
                        onToggleOrder = {},
                        onSelectChapter = {},
                        onContinueReading = {},
                        onAddToLibrary = { localAddCalls++ },
                        onRequestRemoveFromLibrary = { localRemoveCalls++ },
                        onRetry = {},
                        onUseOfflineCache = {},
                        onOpenVerification = {},
                        onKeepDefaultLibrary = {},
                    )
                }
            }
        }

        fun assertLocalMembershipAndControls(rating: Int) {
            compose.onNodeWithTag("detail-library-action")
                .assertIsSelected().assert(hasStateDescription(inLibrary))
            compose.onNodeWithText(inLibrary).assertIsDisplayed().assertIsEnabled()
            compose.onNodeWithTag("detail-rating-star-$rating-touch").assertIsEnabled().assertIsSelected()
            compose.onNodeWithTag("detail-chapter-c1").assert(hasStateDescription("未读，当前阅读"))
            compose.onNodeWithTag("detail-reading-fab").assertIsDisplayed().assertIsEnabled()
            compose.runOnIdle {
                assertTrue(localState.inLibrary)
                assertEquals("c1", localState.progressChapterId)
                assertEquals(0, localAddCalls)
                assertEquals(0, localRemoveCalls)
            }
        }
        compose.onNodeWithText(added).assertDoesNotExist()
        compose.onNodeWithText(removed).assertDoesNotExist()
        assertLocalMembershipAndControls(3)

        // These are the route owner's published inputs, not a website or route-to-UI fixture.
        compose.runOnIdle {
            mutation = DetailMutationStatus(DetailMutationOperation.ADD_TO_REMOTE, DetailMutationPhase.SUCCESS)
        }
        compose.onAllNodesWithText(added).assertCountEquals(1)
        compose.onNodeWithText(added).assertIsDisplayed()
        compose.onNodeWithText(removed).assertDoesNotExist()
        assertLocalMembershipAndControls(3)

        // A cancelled confirmation publishes no replacement mutation; the route-owner tests own
        // cancellation. Recomposition with that retained ADD must keep its visible confirmed result.
        compose.onNodeWithTag("detail-rating-star-4-touch").performClick()
        compose.onAllNodesWithText(added).assertCountEquals(1)
        compose.onNodeWithText(added).assertIsDisplayed()
        compose.onNodeWithText(removed).assertDoesNotExist()
        assertLocalMembershipAndControls(4)

        compose.runOnIdle {
            mutation = DetailMutationStatus(DetailMutationOperation.REMOVE_FROM_REMOTE, DetailMutationPhase.WORKING)
        }
        compose.onNodeWithText(added).assertDoesNotExist()
        compose.onNodeWithText(removed).assertDoesNotExist()
        compose.onNodeWithText(removing).assertIsDisplayed()
        compose.onNodeWithText(inLibrary).assertIsNotEnabled()

        compose.runOnIdle {
            mutation = DetailMutationStatus(DetailMutationOperation.REMOVE_FROM_REMOTE, DetailMutationPhase.SUCCESS)
        }
        compose.onAllNodesWithText(removed).assertCountEquals(1)
        compose.onNodeWithText(removed).assertIsDisplayed()
        compose.onNodeWithText(added).assertDoesNotExist()
        compose.onNodeWithText(removing).assertDoesNotExist()
        assertLocalMembershipAndControls(4)
        compose.onNodeWithText(inLibrary).performClick()
        compose.runOnIdle {
            assertEquals(1, localRemoveCalls)
            assertTrue(localState.inLibrary)
        }
    }

    @Test
    fun mutationFeedbackSeparatesUnknownFailureCurrentObservationAndUnchangedTargets() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        var status by mutableStateOf(DetailMutationStatus(DetailMutationOperation.ADD_TAG, DetailMutationPhase.ERROR))
        compose.setContent {
            DisplayEnvironmentProvider(standardTestEnvironment) {
                MaterialTheme { DetailMutationBanner(status) }
            }
        }
        val generic = context.getString(R.string.book_mutation_error_generic, context.getString(R.string.book_mutation_tag))
        compose.onNodeWithText(generic).assertIsDisplayed()
        compose.onNodeWithText("（）", substring = true).assertDoesNotExist()
        compose.onNodeWithText("()", substring = true).assertDoesNotExist()
        fun expect(reason: DetailMutationReason, phase: DetailMutationPhase, code: String? = null) {
            compose.runOnIdle {
                status = DetailMutationStatus(DetailMutationOperation.ADD_TO_REMOTE, phase, code, reason)
            }
            val message = context.getString(detailMutationReasonResource(reason))
            val expected = if (phase == DetailMutationPhase.SUCCESS) message
                else context.getString(R.string.book_mutation_error_reason, "加入网站收藏", message)
            compose.onNodeWithText(expected).assertIsDisplayed()
            code?.let { compose.onNodeWithText(it, substring = true).assertDoesNotExist() }
        }
        expect(DetailMutationReason.LOGIN_REQUIRED, DetailMutationPhase.ERROR, "session-expired")
        expect(DetailMutationReason.UNRESOLVED, DetailMutationPhase.ERROR, "remote-result-unresolved")
        expect(DetailMutationReason.CANCELLED, DetailMutationPhase.ERROR, "remote-operation-cancelled")
        expect(DetailMutationReason.CURRENT_STATE_OBSERVED, DetailMutationPhase.SUCCESS, "current-state-observed-prior-outcome-unknown")
        expect(DetailMutationReason.ALREADY_PRESENT, DetailMutationPhase.SUCCESS)
        expect(DetailMutationReason.ALREADY_ABSENT, DetailMutationPhase.SUCCESS)
        expect(DetailMutationReason.FAILED, DetailMutationPhase.ERROR, "unrecognized-diagnostic")
    }

    @OptIn(ExperimentalTestApi::class)
    @Test
    fun adaptiveHeaderMovesTheWholeActionGroupAndPreservesTouchTargets() {
        val baselineWidth = (1080f * 160f / 420f).dp
        var viewportWidth by mutableStateOf(baselineWidth)
        var fontScale by mutableStateOf(1f)
        var title by mutableStateOf("文学少女")
        var density = 1f
        lateinit var inputModeManager: InputModeManager
        var lastUpdatedDate by mutableStateOf<String?>("2026-02-03")
        var localState by mutableStateOf(DetailLocalState(inLibrary = true))
        var displayEnvironment by mutableStateOf(standardTestEnvironment)
        compose.setContent {
            DisplayEnvironmentProvider(displayEnvironment) {
            DeviceConfigurationOverride(DeviceConfigurationOverride.ForcedSize(DpSize(viewportWidth, 1000.dp))) {
                DeviceConfigurationOverride(DeviceConfigurationOverride.FontScale(fontScale)) {
                    density = LocalDensity.current.density
                    inputModeManager = LocalInputModeManager.current
                    MaterialTheme(typography = TsuyomiTypography) {
                        val book = sourceBook().copy(title = title)
                        Column {
                            DetailIdentityModule(
                                detail = bookDetail(book, "简介", emptyList(), "连载中", lastUpdatedDate),
                                coverState = CoverUiState.Fallback(FallbackSpec(book.title, null)),
                                localState = localState,
                                onSetRating = { localState = localState.copy(rating = it) },
                                onSearchAuthor = {},
                                onAddToLibrary = {},
                                onRequestRemoveFromLibrary = {},
                                primaryActionEnabled = true,
                                onOpenDestinations = {},
                                destinationMenuExpanded = false,
                                onDestinationMenuExpandedChange = {},
                                destinationMenuItemCount = 0,
                                destinationMenuItemKey = { it.toString() },
                                destinationMenuItemContent = { _, _ -> },
                            )
                            DetailTagActionsModule(
                                tags = listOf("奇幻"),
                                enabled = localState.inLibrary,
                                tagEditorOpen = false,
                                tagDraft = "",
                                onOpenTagEditor = {},
                                onTagDraftChange = {},
                                onDismissTagEditor = {},
                                onConfirmTag = {},
                            )
                        }
                    }
                }
            }
            }
        }
        fun bounds(tag: String) = compose.onNodeWithTag(tag, useUnmergedTree = true).fetchSemanticsNode().boundsInRoot
        fun titleLines(): Int {
            val layouts = mutableListOf<TextLayoutResult>()
            compose.onNodeWithTag("detail-title-flow", useUnmergedTree = true)
                .performSemanticsAction(SemanticsActions.GetTextLayoutResult) { it(layouts) }
            return layouts.single().lineCount
        }
        fun assertCompletePrimaryLabel() {
            val label = if (localState.inLibrary) "已在书架" else "加入书架"
            val labelLayouts = mutableListOf<TextLayoutResult>()
            compose.onNodeWithText(label, useUnmergedTree = true)
                .performSemanticsAction(SemanticsActions.GetTextLayoutResult) { it(labelLayouts) }
            val labelLayout = labelLayouts.single()
            val labelWidth = compose.onNodeWithText(label, useUnmergedTree = true).fetchSemanticsNode().size.width
            assertTrue(
                "The complete primary label must remain on one line",
                labelLayout.lineCount == 1 &&
                    labelLayout.getLineEnd(0, visibleEnd = true) == labelLayout.layoutInput.text.length,
            )
            for (index in labelLayout.layoutInput.text.indices) {
                val glyph = labelLayout.getBoundingBox(index)
                assertTrue("Primary glyph $index must fit: $glyph, width=$labelWidth", glyph.left >= 0f && glyph.right <= labelWidth + 1f)
            }
        }
        fun assertDistributedCoverColumn(expectedTitleLines: Int) {
            val cover = bounds("detail-cover")
            val titleBlock = bounds("detail-title-block")
            val authorRow = bounds("detail-author-row")
            val metadata = bounds("detail-metadata-row")
            val rating = bounds("detail-rating-row")
            val split = bounds("detail-library-action")
            assertTrue("Expected $expectedTitleLines title lines, found ${titleLines()}", titleLines() == expectedTitleLines)
            assertTrue(abs(titleBlock.top - cover.top) <= 1f)
            assertTrue(titleBlock.bottom <= authorRow.top)
            assertTrue(authorRow.bottom <= metadata.top)
            assertTrue(metadata.bottom <= rating.top)
            assertTrue(rating.bottom <= split.top)
            assertTrue(abs(split.bottom - cover.bottom) <= 1f)
            assertTrue(abs(titleBlock.left - authorRow.left) <= 1f)
            assertTrue(abs(authorRow.left - metadata.left) <= 1f)
            assertTrue(abs(metadata.left - rating.left) <= 1f)
            assertTrue(abs(rating.left - split.left) <= 1f)
            assertTrue(abs(bounds("detail-rating-star-1-glyph").left - titleBlock.left) <= 1f)
            val gaps = listOf(
                authorRow.top - titleBlock.bottom,
                metadata.top - authorRow.bottom,
                rating.top - metadata.bottom,
                split.top - rating.bottom,
            )
            assertTrue("Cover-right gaps must be non-negative: $gaps", gaps.all { it >= 0f })
            val opticalUpper = rating.center.y - 8.2f * density - (metadata.bottom - 3f * density)
            val opticalLower = split.top - (rating.center.y + 8.2f * density)
            assertTrue("Rating stars must stay optically centered: upper=$opticalUpper lower=$opticalLower", abs(opticalUpper - opticalLower) <= 2f * density)
            assertTrue(abs(rating.height - 36f * density) <= 1f)
            assertTrue(abs(split.height - 48f * density) <= 1f)
            assertTrue(rating.right < bounds("detail-identity-module").right)
            assertTrue(split.right < bounds("detail-identity-module").right)
            assertCompletePrimaryLabel()
        }
        fun assertLongTitleWithPopupState() {
            val cover = bounds("detail-cover")
            val authorRow = bounds("detail-author-row")
            val metadata = bounds("detail-metadata-row")
            val rating = bounds("detail-rating-row")
            val split = bounds("detail-library-action")
            assertTrue("Expected 4 collapsed title lines, found ${titleLines()}", titleLines() == 4)
            assertTrue("Metadata must relocate beneath the cover for >=3-line titles", metadata.top >= cover.bottom + 5f * density)
            assertTrue(abs(metadata.left - cover.left) <= 1f && metadata.right <= cover.right + 1f)
            listOf(authorRow, rating, split).forEach { block ->
                assertTrue("Right-column block must remain beside cover: $block vs $cover", block.left >= cover.right)
            }
            val expectedBottom = maxOf(cover.bottom, metadata.bottom)
            assertTrue("SplitButton bottom must align with cover+metadata bottom", abs(split.bottom - expectedBottom) <= 2f || split.bottom > expectedBottom)
            assertCompletePrimaryLabel()
        }

        compose.waitForIdle()
        val baselineTag = bounds("detail-tag-label")
        assertTrue(abs(baselineTag.height - 32f * density) <= 1f)
        val addTagTarget = compose.onNodeWithTag("detail-add-tag", useUnmergedTree = true)
            .fetchSemanticsNode().touchBoundsInRoot
        assertTrue(addTagTarget.width >= 48f * density - 1f && addTagTarget.height >= 48f * density - 1f)
        compose.onAllNodesWithTag("detail-add-tag-gap", useUnmergedTree = true).assertCountEquals(0)
        val tagHeader = bounds("detail-tag-header")
        val tagSurface = bounds("detail-tag-surface")
        val tagFlow = bounds("detail-tag-module")
        val addTagBounds = bounds("detail-add-tag")
        val addTagGlyphBounds = bounds("detail-add-tag-glyph")
        val tagTitleBounds = bounds("detail-tag-title")
        assertTrue(tagHeader.height >= 48f * density - 1f)
        assertTrue(abs(addTagBounds.center.y - tagHeader.center.y) <= 1f)
        assertTrue(abs(tagTitleBounds.center.y - tagHeader.center.y) <= 1f)
        assertTrue(tagFlow.top >= tagHeader.bottom - 1f)
        assertTrue(abs(addTagGlyphBounds.width - 24f * density) <= 1f)
        assertTrue(abs(addTagGlyphBounds.height - 24f * density) <= 1f)
        assertTrue(tagFlow.left >= tagSurface.left && tagFlow.right <= tagSurface.right)
        assertDistributedCoverColumn(expectedTitleLines = 1)
        compose.onNodeWithTag("detail-title-overflow").assertDoesNotExist()

        compose.runOnIdle { title = "落第贤者的学院无双～二度转生的最强贤者～" }
        compose.waitForIdle()
        assertDistributedCoverColumn(expectedTitleLines = 2)
        compose.onNodeWithTag("detail-title-overflow").assertDoesNotExist()

        compose.runOnIdle {
            lastUpdatedDate = null
            localState = localState.copy(inLibrary = false)
        }
        compose.waitForIdle()
        assertDistributedCoverColumn(expectedTitleLines = 2)
        repeat(5) { compose.onNodeWithTag("detail-rating-star-${it + 1}-touch").assertIsNotEnabled() }

        compose.runOnIdle {
            title = "文学少女与渴望死亡的小丑以及被隐藏在漫长书页后的秘密".repeat(3)
            lastUpdatedDate = "2026-02-03"
            localState = localState.copy(inLibrary = true)
        }
        compose.waitForIdle()
        assertLongTitleWithPopupState()
        compose.onNodeWithTag("detail-title-overflow", useUnmergedTree = true)
            .assert(hasStateDescription("完整标题已收起"))
        val splitBeforePopup = bounds("detail-library-action")
        compose.onNodeWithContentDescription("查看完整标题", useUnmergedTree = true).performClick()
        compose.waitForIdle()
        compose.onNodeWithTag("detail-title-overflow", useUnmergedTree = true)
            .assert(hasStateDescription("完整标题已展开"))
        compose.onNodeWithTag("detail-title-popup", useUnmergedTree = true).assertIsDisplayed()
        assertTrue("Opening full-title popup must cause zero layout shift", bounds("detail-library-action") == splitBeforePopup)
        compose.onNodeWithContentDescription("收起完整标题", useUnmergedTree = true).performClick()
        compose.waitForIdle()
        compose.onNodeWithTag("detail-title-overflow", useUnmergedTree = true)
            .assert(hasStateDescription("完整标题已收起"))
        val ratingBounds = bounds("detail-rating-row")
        for (value in 1..4) {
            val boundary = (bounds("detail-rating-star-$value-glyph").center.x +
                bounds("detail-rating-star-${value + 1}-glyph").center.x) / 2f
            for ((offset, expected) in listOf(-2f to value, 2f to value + 1)) {
                val tap = Offset(boundary - ratingBounds.left + offset * density, ratingBounds.height / 2f)
                compose.onNodeWithTag("detail-rating-row").performTouchInput { click(tap) }
                compose.onNodeWithTag("detail-rating-star-$expected-touch").assertIsSelected()
                if (expected < 5) compose.onNodeWithTag("detail-rating-star-${expected + 1}-touch").assertIsNotSelected()
                compose.onNodeWithTag("detail-rating-row").performTouchInput { click(tap) }
                repeat(5) { compose.onNodeWithTag("detail-rating-star-${it + 1}-touch").assertIsNotSelected() }
            }
        }
        compose.runOnIdle { assertTrue(inputModeManager.requestInputMode(InputMode.Keyboard)) }
        for (value in 1..5) {
            val star = compose.onNodeWithTag("detail-rating-star-$value-touch")
            star.performSemanticsAction(SemanticsActions.RequestFocus) { it() }.assertIsFocused()
            star.performKeyInput { pressKey(Key.Enter) }.assertIsSelected()
            star.performKeyInput { pressKey(Key.Enter) }.assertIsNotSelected()
        }
        assertLongTitleWithPopupState()

        compose.runOnIdle {
            viewportWidth = 320.dp
            fontScale = 2f
            title = "文学少女"
        }
        compose.waitForIdle()
        val narrowRating = bounds("detail-rating-row")
        val narrowSplit = bounds("detail-library-action")
        assertTrue(narrowSplit.top >= narrowRating.bottom)
        assertTrue(abs(narrowRating.left - narrowSplit.left) <= 1f)
        assertTrue(abs(bounds("detail-rating-band").height - 36f * density) <= 1f)
        assertTrue("The relocated button must not stretch across spare width", narrowSplit.right < bounds("detail-identity-module").right)
        assertCompletePrimaryLabel()
        val narrowDisclosure = bounds("tsuyomi-split-trailing")
        assertTrue(abs(narrowDisclosure.width - 48f * density) <= 1f)
        assertTrue(abs(narrowDisclosure.right - narrowSplit.right) <= 1f)
        val statusLayouts = mutableListOf<TextLayoutResult>()
        compose.onNodeWithTag("detail-publication-status", useUnmergedTree = true)
            .performSemanticsAction(SemanticsActions.GetTextLayoutResult) { it(statusLayouts) }
        val statusLayout = statusLayouts.single()
        assertTrue(
            "Publication status metadata must remain complete at fontScale 2.0",
            statusLayout.lineCount == 1 &&
                statusLayout.getLineEnd(0, visibleEnd = true) == statusLayout.layoutInput.text.length,
        )
        for (index in statusLayout.layoutInput.text.indices) {
            val glyph = statusLayout.getBoundingBox(index)
            assertTrue(glyph.left >= 0f && glyph.right <= statusLayout.size.width + 1f)
            assertTrue(glyph.top >= 0f && glyph.bottom <= statusLayout.size.height + 1f)
        }
        val largeFontTag = bounds("detail-tag-label")
        val largeFontTagText = compose.onNodeWithText("奇幻", useUnmergedTree = true)
            .fetchSemanticsNode().boundsInRoot
        assertTrue(largeFontTag.height >= 32f * density - 1f)
        assertTrue(largeFontTag.height <= 64f * density + 1f)
        assertTrue(largeFontTagText.top >= largeFontTag.top && largeFontTagText.bottom <= largeFontTag.bottom)
        assertTrue(abs(bounds("detail-rating-star-3-glyph").height - 20f * density) <= 1f)
        repeat(5) { index ->
            val target = compose.onNodeWithTag("detail-rating-star-${index + 1}-touch")
                .fetchSemanticsNode().touchBoundsInRoot
            assertTrue(target.width >= 48f * density - 1f && target.height >= 48f * density - 1f)
        }
        compose.onNodeWithTag("detail-rating-star-3-touch").performClick().assertIsSelected()

        compose.runOnIdle {
            viewportWidth = baselineWidth
            fontScale = 1f
            title = "文学少女"
            displayEnvironment = standardTestEnvironment.copy(
                effectiveProfile = DisplayProfile.EINK, motionPolicy = MotionPolicy.INSTANT,
            )
            localState = localState.copy(rating = null)
        }
        val einkTitle = bounds("detail-title-block")
        assertTrue(abs(bounds("detail-rating-star-1-glyph").left - einkTitle.left) <= 1f)
        repeat(5) { index ->
            val target = compose.onNodeWithTag("detail-rating-star-${index + 1}-touch")
                .fetchSemanticsNode().touchBoundsInRoot
            assertTrue(target.width >= 48f * density - 1f && target.height >= 48f * density - 1f)
        }
        compose.onNodeWithTag("detail-rating-star-3-touch").performTouchInput { click() }.assertIsSelected()
        compose.onNodeWithTag("detail-rating-star-3-touch").performTouchInput { click() }.assertIsNotSelected()
    }

    @Test
    fun destinationOutcomeRemainsVisibleAfterMenuDismissal() {
        var retryCount = 0
        var keepDefaultCount = 0
        compose.setContent {
            DisplayEnvironmentProvider(standardTestEnvironment) {
                MaterialTheme(typography = TsuyomiTypography) {
                StandardBookDetailScreen(state = BookScreenState.Content(bookDetail(sourceBook(), "简介", emptyList(), null, null)),
                directoryState = BookScreenState.Content(BookDirectory(sourceBook().identity, listOf(chapter("c1", "第一章", "第一卷")))),
                localState = DetailLocalState(),
                mutation = null,
                coverState = CoverUiState.Fallback(FallbackSpec("测试", null)),
                unreadOnly = false,
                descending = false,
                selectedChapterId = null,
                cacheState = DetailCacheState(),
                onCacheAction = {},
                onSetRating = {},
                onSearchAuthor = {},
                onConfirmTag = {},
                onToggleUnreadOnly = {},
                onToggleOrder = {},
                onSelectChapter = {},
                onContinueReading = {},
                onAddToLibrary = {},
                onRequestRemoveFromLibrary = {},
                onRetry = {},
                onUseOfflineCache = {},
                onOpenVerification = {},
                onKeepDefaultLibrary = { keepDefaultCount += 1 },
                destinationMenuExpanded = false,
                destinationMessage = "已加入默认书架，目标移动尚未完成",
                partialMoveTargetName = "特别收藏",
                onRetryMoveOnly = { retryCount += 1 },
                )
            }
            }
        }

        compose.onNodeWithText("已加入默认书架，目标移动尚未完成").assertIsDisplayed()
        compose.onNodeWithText("保留在默认书架").performClick()
        compose.runOnIdle { assertTrue(keepDefaultCount == 1) }
        compose.onNodeWithText("继续移至特别收藏").performClick()
        compose.runOnIdle { assertTrue(retryCount == 1) }
    }

    @OptIn(ExperimentalTestApi::class)
    @Test
    fun headerAndIntroductionUseCompactDensity() {
        val book = sourceBook().copy(title = "文学少女")
        val description = "文艺社的两位成员调查十年前的人间失格事件。随着线索逐步出现，他们发现每个人都在用自己的方式保护重要的人，也必须面对被隐藏多年的真相。这个过程改变了他们对故事、记忆与彼此关系的理解。"
        var destinationsOpened = false
        var localState by mutableStateOf(DetailLocalState())
        var searchedAuthor: String? = null
        var authorSearchCount = 0
        var removeRequests = 0
        var confirmRemoval: (() -> Unit)? = null
        var mutation by mutableStateOf<DetailMutationStatus?>(null)
        var density = 1f
        compose.setContent {
            DeviceConfigurationOverride(DeviceConfigurationOverride.ForcedSize(standardTestViewport)) {
            DeviceConfigurationOverride(DeviceConfigurationOverride.FontScale(1f)) {
            density = LocalDensity.current.density
            var menuExpanded by remember { mutableStateOf(false) }
            DisplayEnvironmentProvider(standardTestEnvironment) {
            MaterialTheme(typography = TsuyomiTypography) {
                val menu = BookDestinationMenu(
                    readLater = localState.readLater,
                    collections = emptyList(),
                    onToggleReadLater = { enabled ->
                        localState = localState.copy(inLibrary = true, readLater = enabled)
                    },
                    onToggleCollection = {},
                    onCreateCollection = {},
                )
                StandardBookDetailScreen(state = BookScreenState.Content(bookDetail(book, description, listOf("奇幻"), "已完结", "2026-09-04")),
                directoryState = BookScreenState.Content(BookDirectory(book.identity, listOf(chapter("c1", "第一章", "第一卷")))),
                coverState = CoverUiState.Fallback(FallbackSpec(book.title, book.identity.sourceId)),
                localState = localState,
                mutation = mutation,
                unreadOnly = false,
                descending = false,
                selectedChapterId = null,
                cacheState = DetailCacheState(),
                onCacheAction = {},
                onSetRating = { localState = localState.copy(rating = it) },
                onSearchAuthor = { searchedAuthor = it; authorSearchCount++ },
                onConfirmTag = {},
                onToggleUnreadOnly = {},
                onToggleOrder = {},
                onSelectChapter = {},
                onContinueReading = {},
                onAddToLibrary = { localState = localState.copy(inLibrary = true) },
                onRequestRemoveFromLibrary = {
                    removeRequests++
                    confirmRemoval = { localState = localState.copy(inLibrary = false) }
                },
                onOpenDestinations = { destinationsOpened = true },
                destinationMenuExpanded = menuExpanded,
                onDestinationMenuExpandedChange = { menuExpanded = it },
                destinationMenuItemCount = bookDestinationMenuItemCount(menu),
                destinationMenuItemKey = { bookDestinationMenuItemKey(it, menu) },
                destinationMenuItemContent = { index, dismiss -> menu.Item(index, dismiss) },
                onRetry = {},
                onUseOfflineCache = {},
                onOpenVerification = {},
                onKeepDefaultLibrary = {},
                )
            }
            }
            }
            }
        }

        compose.waitForIdle()
        compose.onNodeWithText("上次更新：2026-09-04").assertIsDisplayed()
        assertTrue(authorSearchCount == 0)
        compose.onNodeWithTag("detail-author").performClick()
        compose.waitForIdle()
        assertTrue(searchedAuthor == book.author && authorSearchCount == 1)
        compose.onNodeWithTag("detail-publication-status", useUnmergedTree = true).assertIsDisplayed()
        val coverBounds = compose.onNodeWithTag("detail-cover").fetchSemanticsNode().boundsInRoot
        assertTrue(kotlin.math.abs(coverBounds.width - 135f * density) <= 1f)
        assertTrue(kotlin.math.abs(coverBounds.height - 189f * density) <= 1f)
        val unreadFilterTarget = compose.onNodeWithTag("detail-unread-filter", useUnmergedTree = true)
            .fetchSemanticsNode().touchBoundsInRoot
        assertTrue(unreadFilterTarget.height >= 48f * density - 1f)

        val statusBounds = compose.onNodeWithTag("detail-publication-status", useUnmergedTree = true)
            .fetchSemanticsNode().boundsInRoot
        val authorBounds = compose.onNodeWithTag("detail-author", useUnmergedTree = true)
            .fetchSemanticsNode().boundsInRoot
        val authorRowBounds = compose.onNodeWithTag("detail-author-row").fetchSemanticsNode().boundsInRoot
        val dateBounds = compose.onNodeWithTag("detail-last-updated", useUnmergedTree = true)
            .fetchSemanticsNode().boundsInRoot
        val metadataBounds = compose.onNodeWithTag("detail-metadata-row").fetchSemanticsNode().boundsInRoot
        val compactRatingBounds = compose.onNodeWithTag("detail-rating-row").fetchSemanticsNode().boundsInRoot
        val introductionBounds = compose.onNodeWithTag("detail-introduction-module").fetchSemanticsNode().boundsInRoot
        assertTrue(authorBounds.bottom <= statusBounds.top)
        assertTrue(statusBounds.left < dateBounds.left)
        assertTrue(abs(statusBounds.top - dateBounds.top) <= 1f)
        assertTrue(abs(statusBounds.height - dateBounds.height) <= 1f)
        assertTrue(authorRowBounds.bottom <= metadataBounds.top)
        assertTrue(compactRatingBounds.bottom <= introductionBounds.top)
        repeat(5) { index ->
            val touchBounds = compose.onNodeWithTag("detail-rating-star-${index + 1}-touch")
                .fetchSemanticsNode().touchBoundsInRoot
            assertTrue(touchBounds.width >= 48f * density - 1f)
            assertTrue(touchBounds.height >= 48f * density - 1f)
        }

        val previewBounds = compose.onNodeWithTag("detail-introduction-preview").fetchSemanticsNode().boundsInRoot
        val expandBounds = compose.onNodeWithTag("detail-introduction-expand").fetchSemanticsNode().boundsInRoot
        val expandLabelBounds = compose.onNodeWithTag(
            "detail-introduction-expand-label",
            useUnmergedTree = true,
        ).fetchSemanticsNode().boundsInRoot
        assertTrue(expandBounds.bottom <= previewBounds.bottom + 1f)
        assertTrue(expandBounds.top >= previewBounds.bottom - 48f * density - 1f)
        assertTrue(previewBounds.bottom - expandLabelBounds.bottom <= 2f * density)
        val identityBounds = compose.onNodeWithTag("detail-identity-module").fetchSemanticsNode().boundsInRoot
        val titleBlockBounds = compose.onNodeWithTag("detail-title-block").fetchSemanticsNode().boundsInRoot
        val libraryActionBounds = compose.onNodeWithTag("detail-library-action").fetchSemanticsNode().boundsInRoot
        val splitLeadingBounds = compose.onNodeWithTag("tsuyomi-split-leading", useUnmergedTree = true)
            .fetchSemanticsNode().boundsInRoot
        val splitTrailingBounds = compose.onNodeWithTag("tsuyomi-split-trailing", useUnmergedTree = true)
            .fetchSemanticsNode().boundsInRoot
        val destinationBounds = compose.onNodeWithContentDescription("更多加入选项")
            .fetchSemanticsNode().boundsInRoot
        val tagBounds = compose.onNodeWithTag("detail-tag-module").fetchSemanticsNode().boundsInRoot
        val tagSurfaceBounds = compose.onNodeWithTag("detail-tag-surface").fetchSemanticsNode().boundsInRoot
        val ratingBounds = compose.onNodeWithTag("detail-rating-row").fetchSemanticsNode().boundsInRoot
        assertTrue(abs(libraryActionBounds.left - titleBlockBounds.left) <= 1f)
        assertTrue(abs(ratingBounds.left - titleBlockBounds.left) <= 1f)
        assertTrue(abs(compose.onNodeWithTag("detail-rating-star-1-glyph", useUnmergedTree = true).fetchSemanticsNode().boundsInRoot.left - titleBlockBounds.left) <= 1f)
        assertTrue(abs(libraryActionBounds.bottom - coverBounds.bottom) <= 1f)
        val distributedGaps = listOf(
            authorRowBounds.top - titleBlockBounds.bottom,
            metadataBounds.top - authorRowBounds.bottom,
            ratingBounds.top - metadataBounds.bottom,
            libraryActionBounds.top - ratingBounds.bottom,
        )
        assertTrue(distributedGaps.all { it >= 0f })
        val opticalUpper = ratingBounds.center.y - 8.2f * density - (metadataBounds.bottom - 3f * density)
        val opticalLower = libraryActionBounds.top - (ratingBounds.center.y + 8.2f * density)
        assertTrue(abs(opticalUpper - opticalLower) <= 2f * density)
        assertTrue(libraryActionBounds.right < identityBounds.right)
        assertTrue(kotlin.math.abs(ratingBounds.height - 36f * density) <= 1f)
        assertTrue(kotlin.math.abs(splitTrailingBounds.right - libraryActionBounds.right) <= 1f)
        assertTrue(kotlin.math.abs(splitTrailingBounds.width - 48f * density) <= 1f)
        assertTrue(kotlin.math.abs(splitLeadingBounds.top - splitTrailingBounds.top) <= 1f)
        assertTrue(kotlin.math.abs(splitLeadingBounds.bottom - splitTrailingBounds.bottom) <= 1f)
        assertTrue(kotlin.math.abs(splitLeadingBounds.height - 48f * density) <= 1f)
        assertTrue(kotlin.math.abs(splitTrailingBounds.height - 48f * density) <= 1f)
        assertTrue(destinationBounds.left >= libraryActionBounds.left)
        assertTrue(destinationBounds.right <= libraryActionBounds.right + 1f)
        assertTrue(libraryActionBounds.bottom <= identityBounds.bottom + 1f)
        assertTrue(tagBounds.top >= tagSurfaceBounds.top)
        compose.onNodeWithTag("detail-read-later-action").assertDoesNotExist()
        compose.onNodeWithText("加入书架").performClick()
        compose.onNodeWithText("已在书架").assertIsEnabled().performClick()
        compose.runOnIdle { assertTrue(removeRequests == 1) }
        // A dismissed host confirmation does not change local membership.
        compose.onNodeWithText("已在书架").assertIsDisplayed()
        mutation = DetailMutationStatus(DetailMutationOperation.REMOVE_FROM_LIBRARY, DetailMutationPhase.WORKING)
        compose.onNodeWithText("已在书架").assertIsNotEnabled()
        mutation = null
        compose.runOnIdle {
            assertTrue(confirmRemoval != null)
            confirmRemoval?.invoke()
        }
        compose.onNodeWithText("加入书架").assertIsDisplayed().performClick()
        compose.onNodeWithText("已在书架").assertIsDisplayed()
        compose.onNodeWithContentDescription("更多加入选项").assertIsEnabled().performClick()
        assertTrue(destinationsOpened)
        compose.onNodeWithTag("detail-destination-menu").assertIsDisplayed()
        compose.onNodeWithTag("detail-read-later-action")
            .assertIsNotEnabled().assert(hasStateDescription("正在读取稍后再读状态"))
        compose.runOnIdle { localState = localState.copy(readLater = false) }
        compose.onNodeWithTag("detail-read-later-action")
            .assert(hasStateDescription("未稍后再读"))
            .performClick()
        compose.onNodeWithTag("detail-destination-menu").assertDoesNotExist()
        compose.onNodeWithContentDescription("更多加入选项").performClick()
        compose.onNodeWithTag("detail-read-later-action")
            .assert(hasStateDescription("已稍后再读"))
            .performClick()
        compose.runOnIdle { assertEquals(false, localState.readLater) }
        compose.onNodeWithTag("detail-library-action").assert(hasStateDescription("已在书架"))
        compose.onNodeWithTag("detail-rating-star-1-touch")
            .assertIsEnabled()
            .performClick()
            .assertIsSelected()
        compose.onNodeWithText("已在书架").assertIsDisplayed()
        val collapsedIntroBounds = compose.onNodeWithTag("detail-introduction-text").fetchSemanticsNode().boundsInRoot
        assertTrue("Expected collapsed intro left ${collapsedIntroBounds.left} to align with 16dp (${16f * density})", abs(collapsedIntroBounds.left - 16f * density) <= 1f)
        assertTrue("Expected collapsed intro right ${collapsedIntroBounds.right} to align with 16dp trailing edge (${introductionBounds.right - 16f * density})", abs(collapsedIntroBounds.right - (introductionBounds.right - 16f * density)) <= 1f)

        compose.onNodeWithTag("detail-introduction-expand").performClick()
        val collapseNode = compose.onNodeWithTag("detail-introduction-collapse").assertExists().fetchSemanticsNode()
        val expandedIntroBounds = compose.onNodeWithTag("detail-introduction-text").fetchSemanticsNode().boundsInRoot
        assertTrue(expandedIntroBounds.height > collapsedIntroBounds.height)
        assertTrue("Expected expanded intro left ${expandedIntroBounds.left} to align with 16dp (${16f * density})", abs(expandedIntroBounds.left - 16f * density) <= 1f)
        assertTrue("Expected collapse touch height >= 48dp, got ${collapseNode.touchBoundsInRoot.height}", collapseNode.touchBoundsInRoot.height >= 48f * density - 1f)
        assertTrue("Expected collapse touch width >= 48dp, got ${collapseNode.touchBoundsInRoot.width}", collapseNode.touchBoundsInRoot.width >= 48f * density - 1f)
        val collapseLabelLeft = compose.onNodeWithTag("detail-introduction-collapse", useUnmergedTree = true).fetchSemanticsNode().children.first().boundsInRoot.left
        assertTrue("Expected collapse label left $collapseLabelLeft to align with 16dp (${16f * density})", abs(collapseLabelLeft - 16f * density) <= 1f)
    }

    @OptIn(ExperimentalTestApi::class)
    @Test
    fun twoLineTitleUsesDedicatedAuthorAndStatusRowsAcrossCoverHeight() {
        val book = sourceBook().copy(title = "落第贤者的学院无双～二度转生的最强贤者～")
        compose.setContent {
            DeviceConfigurationOverride(DeviceConfigurationOverride.ForcedSize(standardTestViewport)) {
            DeviceConfigurationOverride(DeviceConfigurationOverride.FontScale(1f)) {
            DisplayEnvironmentProvider(standardTestEnvironment) {
            MaterialTheme(typography = TsuyomiTypography) {
                StandardBookDetailScreen(state = BookScreenState.Content(bookDetail(book, "简介", emptyList(), "已完结")),
                directoryState = BookScreenState.Content(BookDirectory(book.identity, listOf(chapter("c1", "第一章", "第一卷")))),
                localState = DetailLocalState(),
                mutation = null,
                coverState = CoverUiState.Fallback(FallbackSpec(book.title, null)),
                unreadOnly = false,
                descending = false,
                selectedChapterId = null,
                cacheState = DetailCacheState(),
                onCacheAction = {},
                onSetRating = {},
                onSearchAuthor = {},
                onConfirmTag = {},
                onToggleUnreadOnly = {},
                onToggleOrder = {},
                onSelectChapter = {},
                onContinueReading = {},
                onAddToLibrary = {},
                onRequestRemoveFromLibrary = {},
                onRetry = {},
                onUseOfflineCache = {},
                onOpenVerification = {},
                onKeepDefaultLibrary = {},
                )
            }
            }
            }
            }
        }

        compose.waitForIdle()
        compose.onNodeWithTag("detail-last-updated").assertDoesNotExist()
        val layouts = mutableListOf<TextLayoutResult>()
        compose.onNodeWithTag("detail-title-flow", useUnmergedTree = true)
            .performSemanticsAction(SemanticsActions.GetTextLayoutResult) { it(layouts) }
        val titleLayout = layouts.single()
        assertTrue(titleLayout.lineCount == 2)
        assertTrue(titleLayout.getLineEnd(1, visibleEnd = true) == book.title.length)
        compose.onNodeWithTag("detail-title-overflow", useUnmergedTree = true).assertDoesNotExist()

        val coverBounds = compose.onNodeWithTag("detail-cover").fetchSemanticsNode().boundsInRoot
        val titleBounds = compose.onNodeWithTag("detail-title-block").fetchSemanticsNode().boundsInRoot
        val authorRowBounds = compose.onNodeWithTag("detail-author-row").fetchSemanticsNode().boundsInRoot
        val metadataBounds = compose.onNodeWithTag("detail-metadata-row").fetchSemanticsNode().boundsInRoot
        val statusBounds = compose.onNodeWithTag("detail-publication-status", useUnmergedTree = true)
            .fetchSemanticsNode().boundsInRoot
        val authorBounds = compose.onNodeWithTag("detail-author", useUnmergedTree = true)
            .fetchSemanticsNode().boundsInRoot
        val ratingGroupBounds = compose.onNodeWithTag("detail-rating-row").fetchSemanticsNode().boundsInRoot
        val splitBounds = compose.onNodeWithTag("detail-library-action").fetchSemanticsNode().boundsInRoot
        assertTrue(titleBounds.bottom <= authorBounds.top)
        assertTrue(authorRowBounds.bottom <= statusBounds.top)
        assertTrue(abs(splitBounds.bottom - coverBounds.bottom) <= 1f)
        val distributedGaps = listOf(
            authorRowBounds.top - titleBounds.bottom,
            metadataBounds.top - authorRowBounds.bottom,
            ratingGroupBounds.top - metadataBounds.bottom,
            splitBounds.top - ratingGroupBounds.bottom,
        )
        val density = compose.density.density
        assertTrue("Cover-right gaps must be non-negative: $distributedGaps", distributedGaps.all { it >= 0f })
        val opticalUpper = ratingGroupBounds.center.y - 8.2f * density - (metadataBounds.bottom - 3f * density)
        val opticalLower = splitBounds.top - (ratingGroupBounds.center.y + 8.2f * density)
        assertTrue(
            "Rating stars must stay optically centered: upper=$opticalUpper lower=$opticalLower",
            abs(opticalUpper - opticalLower) <= 2f * density,
        )
    }

    @OptIn(ExperimentalTestApi::class)
    @Test
    fun defaultFontLongTitleKeepsCompactCoverRightActionsUntilExpanded() {
        val book = sourceBook().copy(title = "在默认系统字体下仍应保持紧凑详情头部布局的超长书名".repeat(6))
        var viewportWidth by mutableStateOf(411.dp)
        compose.setContent {
            DisplayEnvironmentProvider(standardTestEnvironment) {
                DeviceConfigurationOverride(DeviceConfigurationOverride.ForcedSize(DpSize(viewportWidth, 640.dp))) {
                    MaterialTheme(typography = TsuyomiTypography) {
                        DetailIdentityModule(
                            detail = bookDetail(book, "简介", emptyList(), "连载中", "2026-09-14"),
                            coverState = CoverUiState.Fallback(FallbackSpec(book.title, null)),
                            localState = DetailLocalState(inLibrary = true),
                            onSetRating = {},
                            onSearchAuthor = {},
                            onAddToLibrary = {},
                            onRequestRemoveFromLibrary = {},
                            primaryActionEnabled = true,
                            onOpenDestinations = {},
                            destinationMenuExpanded = false,
                            onDestinationMenuExpandedChange = {},
                            destinationMenuItemCount = 0,
                            destinationMenuItemKey = { it.toString() },
                            destinationMenuItemContent = { _, _ -> },
                        )
                    }
                }
            }
        }

        fun titleLines(): Int {
            val layouts = mutableListOf<TextLayoutResult>()
            compose.onNodeWithTag("detail-title-flow", useUnmergedTree = true)
                .performSemanticsAction(SemanticsActions.GetTextLayoutResult) { it(layouts) }
            return layouts.single().lineCount
        }

        val density = InstrumentationRegistry.getInstrumentation().targetContext.resources.displayMetrics.density
        val cover = compose.onNodeWithTag("detail-cover").fetchSemanticsNode().boundsInRoot
        val author = compose.onNodeWithTag("detail-author-row").fetchSemanticsNode().boundsInRoot
        val metadata = compose.onNodeWithTag("detail-metadata-row").fetchSemanticsNode().boundsInRoot
        val rating = compose.onNodeWithTag("detail-rating-row").fetchSemanticsNode().boundsInRoot
        val libraryAction = compose.onNodeWithTag("detail-library-action").fetchSemanticsNode().boundsInRoot
        assertTrue(abs(cover.width - 135f * density) <= 1f && abs(cover.height - 189f * density) <= 1f)
        assertTrue("Expected 4 collapsed title lines, found ${titleLines()}", titleLines() == 4)
        compose.onNodeWithTag("detail-title-overflow").assertIsDisplayed()
        assertTrue(metadata.top >= cover.bottom + 5f * density && abs(metadata.left - cover.left) <= 1f)
        val leftBottom = maxOf(cover.bottom, metadata.bottom)
        listOf(author, rating, libraryAction).forEach { block ->
            assertTrue(block.left >= cover.right && block.bottom <= leftBottom + 2f)
        }

        compose.runOnIdle { viewportWidth = 360.dp }
        val narrowCover = compose.onNodeWithTag("detail-cover").fetchSemanticsNode().boundsInRoot
        listOf("detail-rating-row", "detail-library-action").forEach { tag ->
            val block = compose.onNodeWithTag(tag).fetchSemanticsNode().boundsInRoot
            assertTrue("Collapsed title must retain the right column at regular phone width", block.left >= narrowCover.right)
        }
        assertTrue(titleLines() == 4)
        compose.runOnIdle { viewportWidth = 411.dp }
        val actionBeforePopup = compose.onNodeWithTag("detail-library-action").fetchSemanticsNode().boundsInRoot

        compose.onNodeWithTag("detail-title-overflow").performClick()
        compose.waitForIdle()
        compose.onNodeWithTag("detail-title-popup", useUnmergedTree = true).assertIsDisplayed()
        val actionAfterPopup = compose.onNodeWithTag("detail-library-action").fetchSemanticsNode().boundsInRoot
        assertTrue("Full-title popup must not shift right-column actions", actionAfterPopup == actionBeforePopup)
    }

    @Test
    fun simpleWebsiteDestinationShowsOneAggregateTarget() {
        var applied = 0
        var refreshed = 0
        val saved = mutableListOf<Pair<String, String>>()
        val restoration = StateRestorationTester(compose)
        restoration.setContent {
            DisplayEnvironmentProvider(standardTestEnvironment) {
            MaterialTheme {
                val create = BookDestinationMenu.rememberCreateAction("book", "测试书") { name, id ->
                    saved += name to id
                    saved.size > 1
                }
                val menu = BookDestinationMenu(
                    readLater = true,
                    collections = List(30) { index ->
                        DetailCollectionDestination("local-$index", "本地收藏夹 $index", index == 0)
                    },
                    onToggleReadLater = {},
                    onToggleCollection = {},
                    onCreateCollection = create,
                    website = listOf(BookDestinationMenu.WebsiteAction("flat", "Yamibo网页收藏", true) { applied++ }),
                    refresh = BookDestinationMenu.WebsiteAction("refresh", "刷新网站收藏") { refreshed++ },
                )
                TsuyomiDropdownMenu(expanded = true, onDismissRequest = {},
                    itemCount = bookDestinationMenuItemCount(menu), itemKey = { bookDestinationMenuItemKey(it, menu) },
                    itemContent = { index -> menu.Item(index) {} })
            }
            }
        }

        compose.onNodeWithText("稍后再读").assertIsDisplayed().assertIsSelected()
        compose.onNodeWithText("Yamibo网页收藏").assertIsDisplayed().assertIsSelected().performClick()
        compose.onNodeWithText("刷新网站收藏").assertIsDisplayed().performClick()
        compose.onNodeWithText("本地收藏夹 0").assertIsSelected().assert(hasClickAction())
        compose.onNodeWithText("新建本地收藏夹").performClick()
        compose.onNodeWithText("新建并加入").assertIsNotEnabled()
        compose.onNodeWithTag("detail-collection-name").performTextInput("未保存")
        compose.onNodeWithText("取消").performClick()
        compose.runOnIdle { assertTrue(saved.isEmpty()) }
        compose.onNodeWithText("新建本地收藏夹").performClick()
        compose.onNodeWithTag("detail-collection-name").performTextInput("  重试  ")
        compose.onNodeWithText("新建并加入").performClick()
        compose.onNodeWithText("未能新建并加入，请重试。").assertIsDisplayed()
        restoration.emulateSavedInstanceStateRestore()
        compose.runOnIdle { assertEquals("重试", saved.single().first) }
        compose.onNodeWithText("新建并加入").performClick()
        compose.onNodeWithTag("detail-collection-name").assertDoesNotExist()
        compose.runOnIdle {
            assertEquals(2, saved.size)
            assertEquals(saved.first(), saved.last())
            assertEquals(1, applied)
            assertEquals(1, refreshed)
        }
    }

    @Test
    fun readingFabUsesValidPersistedChapterIndependentOfPin() {
        val book = sourceBook()
        val chapters = listOf(
            chapter("c1", "第一章", "第一卷"),
            chapter("c2", "第二章", "第一卷"),
        )
        var localState by mutableStateOf(DetailLocalState(inLibrary = false, progressKnown = false, completedChaptersKnown = false))
        val openedChapterIds = mutableListOf<String>()
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        compose.setContent {
            DisplayEnvironmentProvider(standardTestEnvironment) {
                MaterialTheme {
                    StandardBookDetailScreen(
                        state = BookScreenState.Content(bookDetail(book, "简介", emptyList(), "连载")),
                        directoryState = BookScreenState.Content(BookDirectory(book.identity, chapters)),
                        localState = localState,
                        mutation = null,
                        coverState = CoverUiState.Fallback(FallbackSpec(book.title, null)),
                        unreadOnly = false,
                        descending = false,
                        selectedChapterId = null,
                        cacheState = DetailCacheState(),
                        onCacheAction = {},
                        onSetRating = {},
                        onSearchAuthor = {},
                        onConfirmTag = {},
                        onToggleUnreadOnly = {},
                        onToggleOrder = {},
                        onSelectChapter = { openedChapterIds += it.contentId },
                        onContinueReading = { openedChapterIds += it.contentId },
                        onAddToLibrary = {},
                        onRequestRemoveFromLibrary = {},
                        onRetry = {},
                        onUseOfflineCache = {},
                        onOpenVerification = {},
                        onKeepDefaultLibrary = {},
                    )
                }
            }
        }

        compose.onNodeWithTag("detail-reading-fab").assertDoesNotExist()
        compose.onNodeWithTag("book-detail-scroll").performScrollToNode(hasTestTag("detail-chapter-c2"))
        compose.onNodeWithTag("detail-chapter-c2").assert(!hasStateDescription("未读")).performClick()
        compose.runOnIdle {
            assertEquals(listOf("c2"), openedChapterIds)
            localState = DetailLocalState(inLibrary = false)
        }
        compose.onNodeWithTag("book-detail-scroll").performScrollToIndex(0)
        compose.onNodeWithTag("detail-reading-fab").assertIsDisplayed()
            .assert(hasContentDescription(context.getString(R.string.book_start_reading)))
        compose.onNodeWithTag("detail-reading-fab").performClick()
        compose.runOnIdle { assertTrue(openedChapterIds.lastOrNull() == "c1") }

        compose.runOnIdle {
            localState = localState.copy(progressChapterId = "missing", progressChapterFraction = 0.4)
        }
        compose.onNodeWithTag("detail-reading-fab").assertIsDisplayed()
            .assert(hasContentDescription(context.getString(R.string.book_start_reading)))
        compose.onNodeWithTag("detail-reading-fab").performClick()
        compose.runOnIdle { assertTrue(openedChapterIds.lastOrNull() == "c1") }

        compose.runOnIdle {
            localState = localState.copy(progressChapterId = "c2", progressChapterFraction = 0.4)
        }
        compose.onNodeWithTag("detail-reading-fab").assertIsDisplayed()
            .assert(hasContentDescription(context.getString(R.string.book_continue_reading)))
        compose.onNodeWithTag("detail-reading-fab").performClick()
        compose.runOnIdle { assertTrue(openedChapterIds.lastOrNull() == "c2") }
    }

    @Test
    fun directoryFabHidesDuringScrollAndReturnsWhenScrollStops() {
        val book = sourceBook()
        val chapters = (1..80).map { chapter("c$it", "第 $it 章", "第一卷") }
        compose.setContent {
            DisplayEnvironmentProvider(standardTestEnvironment) {
            MaterialTheme {
                StandardBookDetailScreen(state = BookScreenState.Content(bookDetail(book, "简介", emptyList(), "连载")),
                directoryState = BookScreenState.Content(BookDirectory(book.identity, chapters)),
                localState = DetailLocalState(inLibrary = true, progressChapterId = "c1"),
                mutation = null,
                coverState = CoverUiState.Fallback(FallbackSpec(book.title, null)),
                unreadOnly = false,
                descending = false,
                selectedChapterId = null,
                cacheState = DetailCacheState(),
                onCacheAction = {},
                onSetRating = {},
                onSearchAuthor = {},
                onConfirmTag = {},
                onToggleUnreadOnly = {},
                onToggleOrder = {},
                onSelectChapter = {},
                onContinueReading = {},
                onAddToLibrary = {},
                onRequestRemoveFromLibrary = {},
                onRetry = {},
                onUseOfflineCache = {},
                onOpenVerification = {},
                onKeepDefaultLibrary = {},
                )
            }
            }
        }

        val scroll = compose.onNodeWithTag("book-detail-scroll")
        scroll.performScrollToIndex(12)
        compose.onNodeWithTag("adaptive-list-fab").assertIsDisplayed()
        scroll.performTouchInput {
            down(center)
            moveBy(Offset(0f, -240f), delayMillis = 120)
        }
        compose.waitUntil(5_000) {
            compose.onAllNodesWithTag("adaptive-list-fab").fetchSemanticsNodes().isEmpty()
        }
        scroll.performTouchInput { up() }
        compose.waitUntil(5_000) {
            compose.onAllNodesWithTag("adaptive-list-fab").fetchSemanticsNodes().isNotEmpty()
        }
    }

    @OptIn(ExperimentalTestApi::class)
    @Test
    fun settledCacheSelectionKeepsCheckboxInPlaceDuringDirectoryRecovery() {
        val book = sourceBook()
        val directory = BookDirectory(book.identity, listOf(chapter("c1", "第一章", "正文"), chapter("c2", "第二章", "正文")))
        val metadata = BookScreenState.Content(bookDetail(book))
        var cache by mutableStateOf(DetailCacheState())
        var failure: BookScreenState.Failure? by mutableStateOf(null)
        val actions = mutableListOf<DetailCacheAction>()
        val opened = mutableListOf<ReaderNavigationTarget>()
        compose.setContent {
            DeviceConfigurationOverride(DeviceConfigurationOverride.ForcedSize(DpSize(420.dp, 900.dp))) {
                DisplayEnvironmentProvider(standardTestEnvironment) { MaterialTheme {
                    BookDetailScreen(
                        state = metadata, selectedSummary = book, directoryState = BookScreenState.Content(directory),
                        directoryRefreshFailure = failure, onRetryDirectory = { failure = null },
                        localState = DetailLocalState(), mutation = null,
                        coverState = CoverUiState.Fallback(FallbackSpec(book.title, null)),
                        unreadOnly = false, descending = false, selectedChapterId = null,
                        cacheState = cache, onCacheAction = { action ->
                            actions += action
                            if (action is DetailCacheAction.Toggle) {
                                val ids = cache.selectedChapterIds
                                cache = cache.copy(selectedChapterIds = if (action.chapterId in ids) ids - action.chapterId else ids + action.chapterId)
                            } else if (action == DetailCacheAction.Close) cache = DetailCacheState()
                        },
                        onSetRating = {}, onSearchAuthor = null, onToggleUnreadOnly = {}, onToggleOrder = {},
                        onSelectChapter = { opened += it }, onContinueReading = {}, onAddToLibrary = {},
                        onRequestRemoveFromLibrary = {}, onRetry = {}, onUseOfflineCache = {},
                        onOpenVerification = {}, onKeepDefaultLibrary = {},
                    )
                } }
            }
        }
        val ordinary = compose.onNodeWithTag("detail-chapter-c1")
        val initial = ordinary.assertIsDisplayed().fetchSemanticsNode().boundsInRoot
        compose.runOnIdle { cache = DetailCacheState(selecting = true) }
        compose.onNodeWithTag("detail-cache-toggle-all").assertIsFocused()
        val scroll = compose.onNodeWithTag("book-detail-scroll")
        val row = compose.onNodeWithTag("detail-cache-chapter-c1")
        val arrival = row.assertIsDisplayed().assertIsOff().fetchSemanticsNode().boundsInRoot
        val touch = arrival.center - scroll.fetchSemanticsNode().boundsInRoot.topLeft
        scroll.performTouchInput { down(touch) }
        compose.runOnIdle {
            failure = BookScreenState.Failure("目录刷新超时", offlineCacheAvailable = false, retryLabel = "重试目录")
        }
        compose.onNodeWithText("目录刷新超时").assertIsDisplayed()
        assertEquals(arrival, row.fetchSemanticsNode().boundsInRoot)
        scroll.performTouchInput { up() }
        row.assertIsOn()
        compose.runOnIdle { assertEquals(listOf(DetailCacheAction.Toggle("c1")), actions) }
        scroll.performTouchInput { click(touch) }
        row.assertIsOff()
        compose.onNodeWithText("重试目录").assertIsDisplayed().performClick()
        compose.onNodeWithText("目录刷新超时").assertDoesNotExist()
        assertEquals(arrival, row.fetchSemanticsNode().boundsInRoot)
        compose.onNodeWithContentDescription("关闭章节缓存选择").performClick()
        row.assertDoesNotExist()
        assertEquals(initial, ordinary.fetchSemanticsNode().boundsInRoot)
        compose.runOnIdle {
            assertEquals(listOf(DetailCacheAction.Toggle("c1"), DetailCacheAction.Toggle("c1"), DetailCacheAction.Close), actions)
            assertTrue(opened.isEmpty())
        }
    }

    @Test
    fun cacheSelectionTogglesChaptersWithoutOpeningReaderAndOnlyCancelsWhileWorking() {
        val book = sourceBook()
        val chapters = listOf(
            chapter("c1", "第一章", "第一卷"),
            chapter("c2", "第二章", "第一卷"),
        )
        var cacheState by mutableStateOf(DetailCacheState(selecting = true))
        var unreadOnly by mutableStateOf(false)
        var completedChapterIds by mutableStateOf(emptySet<String>())
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val cacheActions = mutableListOf<DetailCacheAction>()
        var openedChapterCount = 0
        compose.setContent {
            DisplayEnvironmentProvider(standardTestEnvironment) {
            DeviceConfigurationOverride(DeviceConfigurationOverride.FontScale(2f)) {
            MaterialTheme {
                StandardBookDetailScreen(
                    state = BookScreenState.Content(bookDetail(book, "简介", emptyList(), "连载")),
                    directoryState = BookScreenState.Content(BookDirectory(book.identity, chapters)),
                    localState = DetailLocalState(completedChapterIds = completedChapterIds),
                    mutation = null,
                    coverState = CoverUiState.Fallback(FallbackSpec(book.title, null)),
                    unreadOnly = unreadOnly,
                    descending = false,
                    selectedChapterId = null,
                    cacheState = cacheState,
                    onCacheAction = { action ->
                        cacheActions += action
                        when (action) {
                            is DetailCacheAction.Toggle -> {
                                cacheState = cacheState.copy(
                                    selectedChapterIds = cacheState.selectedChapterIds.let { selected ->
                                        if (action.chapterId in selected) selected - action.chapterId else selected + action.chapterId
                                    },
                                )
                            }
                            is DetailCacheAction.ToggleAll -> {
                                val scopedChapterIds = action.chapterIds
                                cacheState = cacheState.copy(
                                    selectedChapterIds = if (cacheState.selectedChapterIds.containsAll(scopedChapterIds)) {
                                        cacheState.selectedChapterIds - scopedChapterIds
                                    } else {
                                        cacheState.selectedChapterIds + scopedChapterIds
                                    },
                                )
                            }
                            else -> Unit
                        }
                    },
                    onSetRating = {},
                    onSearchAuthor = {},
                    onConfirmTag = {},
                    onToggleUnreadOnly = { unreadOnly = !unreadOnly },
                    onToggleOrder = {},
                    onSelectChapter = { openedChapterCount++ },
                    onContinueReading = {},
                    onAddToLibrary = {},
                    onRequestRemoveFromLibrary = {},
                    onRetry = {},
                    onUseOfflineCache = {},
                    onOpenVerification = {},
                    onKeepDefaultLibrary = {},
                )
            }
            }
            }
        }
        val cacheSelectAll = compose.onNodeWithTag("detail-cache-toggle-all")
        cacheSelectAll.assertIsFocused().assertIsOff()
        cacheSelectAll.assert(SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.Checkbox))
        compose.onNodeWithText(context.getString(R.string.book_cache_start_selected, 0), useUnmergedTree = true).assertIsDisplayed()
        val startBounds = compose.onNodeWithTag("detail-cache-start").fetchSemanticsNode().boundsInRoot
        val viewportBounds = compose.onNodeWithTag("book-detail-scroll").fetchSemanticsNode().boundsInRoot
        assertTrue("Cache action must retain intrinsic width", startBounds.width < viewportBounds.width)

        cacheSelectAll.performClick().assertIsOn()
        compose.runOnIdle {
            assertTrue(cacheActions.last() == DetailCacheAction.ToggleAll(setOf("c1", "c2")))
        }
        compose.onNodeWithTag("detail-cache-chapter-c1").assertIsOn()
        compose.onNodeWithTag("detail-cache-chapter-c2").assertIsOn()
        compose.runOnIdle {
            completedChapterIds = setOf("c1")
            unreadOnly = true
        }
        compose.onNodeWithTag("detail-cache-chapter-c1").assertDoesNotExist()
        compose.onNodeWithText(context.getString(R.string.book_cache_start_selected, 2), useUnmergedTree = true).assertIsDisplayed()
        cacheSelectAll.performClick().assertIsOff()
        compose.onNodeWithText(context.getString(R.string.book_cache_start_selected, 1), useUnmergedTree = true).assertIsDisplayed()
        compose.onNodeWithTag("detail-cache-start").assertIsEnabled()
        compose.runOnIdle {
            unreadOnly = false
            completedChapterIds = emptySet()
            cacheState = cacheState.copy(selectedChapterIds = setOf("c1", "c2"))
        }
        cacheSelectAll.performClick().assertIsOff()

        compose.onNodeWithTag("detail-cache-start").assertIsNotEnabled()
        compose.onNodeWithTag("detail-cache-chapter-c1").performClick()
        compose.onNodeWithTag("detail-cache-toggle-all").assert(
            SemanticsMatcher.expectValue(SemanticsProperties.ToggleableState, ToggleableState.Indeterminate),
        )
        compose.runOnIdle {
            assertTrue(cacheActions.last() == DetailCacheAction.Toggle("c1"))
            assertTrue(openedChapterCount == 0)
        }
        compose.onNodeWithTag("detail-cache-start").assertIsEnabled().performClick()
        compose.runOnIdle { assertTrue(cacheActions.last() == DetailCacheAction.Start) }
        compose.onNodeWithContentDescription("关闭章节缓存选择").performClick()
        compose.runOnIdle { assertTrue(cacheActions.last() == DetailCacheAction.Close) }
        compose.runOnIdle {
            cacheState = DetailCacheState(
                selecting = true,
                cachedChapterIds = setOf("c2"),
            )
        }
        compose.onNodeWithTag("detail-cache-chapter-c2").assertIsNotEnabled()
        compose.onNodeWithTag("detail-cache-toggle-all").assertIsOff().performClick().assertIsOn()
        compose.runOnIdle {
            assertTrue(cacheActions.last() == DetailCacheAction.ToggleAll(setOf("c1")))
        }

        compose.runOnIdle {
            cacheState = cacheState.copy(chapters = mapOf("c1" to DetailChapterCachePhase.CACHING), remaining = 1)
        }
        compose.onNodeWithTag("detail-cache-chapter-c1").assertIsNotEnabled()
        compose.onNodeWithTag("detail-cache-start").assertDoesNotExist()
        compose.onNodeWithTag("detail-cache-cancel").assertIsEnabled().performClick()
        compose.runOnIdle { assertTrue(cacheActions.last() == DetailCacheAction.Cancel) }
        compose.runOnIdle {
            cacheState = DetailCacheState(cachedChapterIds = setOf("c1"), chapters = mapOf("c1" to DetailChapterCachePhase.FAILED))
        }
        compose.onNodeWithTag("detail-chapter-c1").assert(hasStateDescription("未读，已下载"))
    }

    @OptIn(ExperimentalTestApi::class)
    @Test
    fun redownloadCountsHiddenSelectionsAndKeepsOrdinaryChoicesAtLargeType() {
        val book = sourceBook()
        val entries = listOf(chapter("A", "第一章", "卷"), chapter("B", "第二章", "卷"), chapter("C", "第三章", "卷"))
        val directory = BookScreenState.Content(BookDirectory(book.identity, entries))
        val detail = BookScreenState.Content(bookDetail(book))
        var state by mutableStateOf(DetailCacheState(selecting = true, cachedChapterIds = setOf("A", "B"),
            chapters = mapOf("B" to DetailChapterCachePhase.FAILED)))
        var unread by mutableStateOf(false)
        val started = mutableListOf<Pair<DetailCacheMode, Set<String>>>()
        lateinit var input: InputModeManager
        compose.setContent {
            DeviceConfigurationOverride(DeviceConfigurationOverride.ForcedSize(DpSize(320.dp, 1000.dp))) {
                DeviceConfigurationOverride(DeviceConfigurationOverride.FontScale(1.5f)) {
                    input = LocalInputModeManager.current
                    DisplayEnvironmentProvider(standardTestEnvironment) { MaterialTheme {
                        BookDetailScreen(
                            state = detail, selectedSummary = book, directoryState = directory,
                            localState = DetailLocalState(completedChapterIds = setOf("B", "C")), mutation = null,
                            coverState = CoverUiState.Fallback(FallbackSpec(book.title, null)),
                            unreadOnly = unread, descending = true, selectedChapterId = null,
                            cacheState = state, onCacheAction = { action ->
                                when (action) {
                                    is DetailCacheAction.SetMode -> state = state.switchTo(action.mode)
                                    is DetailCacheAction.Toggle -> state = state.toggle(setOf(action.chapterId))
                                    is DetailCacheAction.ToggleAll -> state = state.toggle(action.chapterIds)
                                    DetailCacheAction.Start -> started += state.mode to state.selectedChapterIds
                                    else -> error("Unexpected action: $action")
                                }
                            },
                            onSetRating = {}, onSearchAuthor = null, onToggleUnreadOnly = { unread = !unread }, onToggleOrder = {},
                            onSelectChapter = { error("Selection opened Reader") }, onContinueReading = {}, onAddToLibrary = {},
                            onRequestRemoveFromLibrary = {}, onRetry = {}, onUseOfflineCache = {},
                            onOpenVerification = {}, onKeepDefaultLibrary = {},
                        )
                    } }
                }
            }
        }
        val all = compose.onNodeWithTag("detail-cache-toggle-all")
        val missing = compose.onNodeWithText("缓存未下载")
        val replace = compose.onNodeWithText("重新下载")
        missing.assertIsSelected()
        compose.onNodeWithTag("detail-cache-chapter-C").performClick().assertIsOn()
        compose.runOnIdle { assertTrue(input.requestInputMode(InputMode.Keyboard)) }
        replace.assert(SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.RadioButton))
            .performSemanticsAction(SemanticsActions.RequestFocus) { it() }.assertIsFocused()
            .performKeyInput { pressKey(Key.Enter) }.assertIsSelected()
        compose.onNodeWithText("重新下载（0）").assertIsNotEnabled()
        compose.onNodeWithTag("detail-cache-chapter-C").assertIsNotEnabled().assertIsOff()
        compose.onNodeWithTag("detail-cache-chapter-B").assert(hasStateDescription("已读，已下载")).performClick()
        compose.onNodeWithContentDescription("缓存失败").assertIsDisplayed()
        all.assert(SemanticsMatcher.expectValue(SemanticsProperties.ToggleableState, ToggleableState.Indeterminate))
        compose.onNodeWithTag("detail-unread-filter").performClick()
        compose.onNodeWithTag("detail-cache-chapter-B").assertDoesNotExist()
        all.assertIsOff().performClick().assertIsOn()
        compose.onNodeWithText("重新下载（2）").assertIsDisplayed()
        all.performClick().assertIsOff()
        compose.onNodeWithText("重新下载（1）").assertIsEnabled().performClick()
        compose.runOnIdle { assertEquals(listOf(DetailCacheMode.REDOWNLOAD to setOf("B")), started) }
        missing.performClick().assertIsSelected()
        compose.onNodeWithText("缓存已选章节（1）").assertIsEnabled()
        compose.onNodeWithTag("detail-unread-filter").performClick()
        compose.onNodeWithTag("detail-cache-chapter-C").assertIsOn()
    }

    @OptIn(ExperimentalTestApi::class)
    @Test
    fun einkCacheControlsPageAtLargeTypeWithoutLosingSelection() {
        val eink = standardTestEnvironment.copy(effectiveProfile = DisplayProfile.EINK, motionPolicy = MotionPolicy.INSTANT)
        var state by mutableStateOf(DetailCacheState(selecting = true, cachedChapterIds = setOf("A")))
        compose.setContent {
            DeviceConfigurationOverride(DeviceConfigurationOverride.ForcedSize(DpSize(320.dp, 200.dp))) {
                DeviceConfigurationOverride(DeviceConfigurationOverride.FontScale(1.3f)) {
                    DisplayEnvironmentProvider(eink) { MaterialTheme {
                        TsuyomiMeasuredPager(
                            itemCount = 1, itemKey = { "cache-selection" }, alwaysShowPageControls = true,
                            modifier = Modifier.fillMaxSize(),
                            itemContent = {
                                DetailCacheSelectionToolbar(
                                    state, if (state.eligible("A")) setOf("A") else emptySet(),
                                    onCacheAction = { action ->
                                        state = when (action) {
                                            is DetailCacheAction.SetMode -> state.switchTo(action.mode)
                                            is DetailCacheAction.ToggleAll -> state.toggle(action.chapterIds)
                                            DetailCacheAction.Start -> state.copy(remaining = state.selectedChapterIds.size)
                                            DetailCacheAction.Cancel -> state.copy(remaining = 0)
                                            else -> error("Unexpected action: $action")
                                        }
                                    },
                                    focusRequester = remember { FocusRequester() }, hasReadableChapters = true,
                                )
                            },
                        )
                    } }
                }
            }
        }
        fun reach(tag: String) {
            repeat(4) {
                if (compose.onNodeWithTag(tag).isDisplayed()) return
                compose.onNodeWithText("下一页").assertIsEnabled().performClick()
            }
            error("Unreachable control: $tag")
        }
        compose.onNodeWithContentDescription("重新下载").performClick().assertIsSelected()
        compose.onNodeWithText("下一页").assertIsEnabled()
        reach("detail-cache-toggle-all")
        compose.onNodeWithTag("detail-cache-toggle-all").performClick().assertIsOn()
        reach("detail-cache-start")
        compose.onNodeWithTag("detail-cache-start").assertIsEnabled().performClick()
        reach("detail-cache-cancel")
        compose.onNodeWithTag("detail-cache-cancel").performClick()
        reach("detail-cache-toggle-all")
        compose.onNodeWithTag("detail-cache-toggle-all").assertIsOn()
    }

    @OptIn(ExperimentalTestApi::class)
    @Test
    fun einkFullyCachedDirectoryOffersExplicitReplacementAndRetainsFailedCopy() {
        val book = sourceBook()
        val directory = BookDirectory(book.identity, listOf(chapter("A", "第一章", "卷")))
        val eink = standardTestEnvironment.copy(effectiveProfile = DisplayProfile.EINK, motionPolicy = MotionPolicy.INSTANT)
        var state by mutableStateOf(DetailCacheState(selecting = true, cachedChapterIds = setOf("A"),
            chapters = mapOf("A" to DetailChapterCachePhase.FAILED)))
        compose.setContent {
            DeviceConfigurationOverride(DeviceConfigurationOverride.ForcedSize(DpSize(320.dp, 1000.dp))) {
                DisplayEnvironmentProvider(eink) { MaterialTheme {
                    BookDetailScreen(
                        state = BookScreenState.Content(bookDetail(book)), selectedSummary = book,
                        directoryState = BookScreenState.Content(directory), localState = DetailLocalState(), mutation = null,
                        coverState = CoverUiState.Fallback(FallbackSpec(book.title, null)),
                        unreadOnly = false, descending = false, selectedChapterId = null,
                        cacheState = state, onCacheAction = { action ->
                            state = when (action) {
                                is DetailCacheAction.SetMode -> state.switchTo(action.mode)
                                is DetailCacheAction.ToggleAll -> state.toggle(action.chapterIds)
                                DetailCacheAction.Close -> state.copy(selecting = false)
                                else -> error("Unexpected action: $action")
                            }
                        },
                        onSetRating = {}, onSearchAuthor = null, onToggleUnreadOnly = {}, onToggleOrder = {},
                        onSelectChapter = { error("Selection opened Reader") }, onContinueReading = {}, onAddToLibrary = {},
                        onRequestRemoveFromLibrary = {}, onRetry = {}, onUseOfflineCache = {},
                        onOpenVerification = {}, onKeepDefaultLibrary = {},
                    )
                } }
            }
        }
        val all = compose.onNodeWithTag("detail-cache-toggle-all")
        all.assertIsNotEnabled()
        compose.onNodeWithContentDescription("重新下载").assertIsNotSelected().performClick().assertIsSelected()
        all.assertIsOff().assertIsEnabled().performClick().assertIsOn()
        compose.onNodeWithTag("detail-cache-chapter-A").assertIsOn().assert(hasStateDescription("未读，已下载"))
        compose.onNodeWithContentDescription("缓存失败").assertIsDisplayed()
        compose.onNodeWithTag("detail-cache-close").performClick()
        compose.onNodeWithTag("detail-chapter-A").assert(hasStateDescription("未读，已下载"))
    }

    @OptIn(ExperimentalTestApi::class)
    @Test
    fun addTagTouchTargetActivatesOnceAcrossWrappedAndLargeFontFlows() {
        var tags by mutableStateOf(listOf("奇幻"))
        var fontScale by mutableStateOf(1f)
        var mutation by mutableStateOf<DetailMutationStatus?>(null)
        var tagEditorOpen by mutableStateOf(false)
        var tagDraft by mutableStateOf("")
        val submittedTags = mutableListOf<String>()
        var density = 1f
        val actionColor = Color(0xFFB000FF)
        val outlineColor = Color(0xFF007A35)
        val pageBackground = Color(0xFFF8F4F8)
        compose.setContent {
            DisplayEnvironmentProvider(standardTestEnvironment) {
                DeviceConfigurationOverride(DeviceConfigurationOverride.ForcedSize(DpSize(240.dp, 1000.dp))) {
                    DeviceConfigurationOverride(DeviceConfigurationOverride.FontScale(fontScale)) {
                        density = LocalDensity.current.density
                        MaterialTheme(
                            colorScheme = lightColorScheme(
                                onSurface = actionColor,
                                outlineVariant = outlineColor,
                                background = pageBackground,
                            ),
                            typography = TsuyomiTypography,
                        ) {
                            DetailTagActionsModule(
                                tags = tags,
                                enabled = true,
                                mutation = mutation,
                                tagEditorOpen = tagEditorOpen,
                                tagDraft = tagDraft,
                                onOpenTagEditor = { tagEditorOpen = true },
                                onTagDraftChange = { tagDraft = it },
                                onDismissTagEditor = { tagEditorOpen = false },
                                onConfirmTag = {
                                    submittedTags += tagDraft
                                    mutation = DetailMutationStatus(
                                        DetailMutationOperation.ADD_TAG,
                                        DetailMutationPhase.WORKING,
                                    )
                                },
                            )
                        }
                    }
                }
            }
        }

        fun mostDistinctPixel(tag: String): Color {
            val pixels = compose.onNodeWithTag(tag, useUnmergedTree = true).captureToImage().toPixelMap()
            var distinct = pixels[0, 0]
            var distance = -1f
            for (y in 0 until pixels.height) {
                for (x in 0 until pixels.width) {
                    val candidate = pixels[x, y]
                    val candidateDistance =
                        (candidate.red - pageBackground.red) * (candidate.red - pageBackground.red) +
                            (candidate.green - pageBackground.green) * (candidate.green - pageBackground.green) +
                            (candidate.blue - pageBackground.blue) * (candidate.blue - pageBackground.blue)
                    if (candidateDistance > distance) {
                        distinct = candidate
                        distance = candidateDistance
                    }
                }
            }
            return distinct
        }

        fun assertColorNear(expected: Color, actual: Color, label: String) {
            assertTrue(
                "$label must use its Material theme role: expected=$expected actual=$actual",
                abs(expected.red - actual.red) <= 0.03f &&
                    abs(expected.green - actual.green) <= 0.03f &&
                    abs(expected.blue - actual.blue) <= 0.03f,
            )
        }

        assertColorNear(actionColor, mostDistinctPixel("detail-tag-title"), "Tag header title")
        assertColorNear(actionColor, mostDistinctPixel("detail-add-tag-glyph"), "Add-tag action")

        fun submitFrom(offset: Offset, tag: String, outcome: DetailMutationPhase = DetailMutationPhase.SUCCESS) {
            compose.onNodeWithTag("detail-add-tag").performTouchInput { click(offset) }
            compose.onNodeWithTag("detail-add-tag-input").assertIsDisplayed().performTextInput(tag)
            compose.onAllNodesWithText("添加").filterToOne(hasClickAction()).performClick()
            compose.runOnIdle {
                assertTrue(submittedTags.lastOrNull() == tag)
                assertTrue(submittedTags.count { it == tag } == 1)
            }
            compose.onNodeWithTag("detail-add-tag-input").assertIsNotEnabled()
            compose.runOnIdle {
                if (outcome == DetailMutationPhase.SUCCESS) {
                    tags = tags + tag
                    tagDraft = ""
                    tagEditorOpen = false
                }
                mutation = DetailMutationStatus(DetailMutationOperation.ADD_TAG, outcome)
            }
            if (outcome == DetailMutationPhase.SUCCESS) {
                compose.waitUntil(5_000) {
                    compose.onAllNodesWithTag("detail-add-tag-input").fetchSemanticsNodes().isEmpty()
                }
            } else {
                compose.onNodeWithTag("detail-add-tag-input").assertIsEnabled()
                compose.onNodeWithText(tag).assertIsDisplayed()
                compose.onAllNodesWithText("取消").filterToOne(hasClickAction()).performClick()
            }
            compose.runOnIdle { mutation = null }
        }

        submitFrom(compose.onNodeWithTag("detail-add-tag").fetchSemanticsNode().size.let { size ->
            Offset(size.width / 2f, size.height / 2f)
        }, "中心")

        compose.runOnIdle {
            tags = listOf("第一标签", "第二标签", "第三标签", "第四标签", "第五标签")
        }
        compose.waitForIdle()
        val wrappedLabels = compose.onAllNodesWithTag("detail-tag-label", useUnmergedTree = true)
            .fetchSemanticsNodes()
        val wrappedLabelBounds = wrappedLabels.map { it.boundsInRoot }
        val wrappedFlow = compose.onNodeWithTag("detail-tag-module", useUnmergedTree = true)
            .fetchSemanticsNode().boundsInRoot
        val wrappedSurface = compose.onNodeWithTag("detail-tag-surface", useUnmergedTree = true)
            .fetchSemanticsNode().boundsInRoot
        val wrappedAddTarget = compose.onNodeWithTag("detail-add-tag", useUnmergedTree = true)
            .fetchSemanticsNode().touchBoundsInRoot
        assertTrue("Every tag must remain in the wrapping tag flow", wrappedLabels.size == tags.size)
        assertTrue("Tags must wrap within the full-width tag flow", wrappedLabelBounds.any { it.top > wrappedLabelBounds.first().top })
        val wrappedHeader = compose.onNodeWithTag("detail-tag-header", useUnmergedTree = true)
            .fetchSemanticsNode().boundsInRoot
        val wrappedTitle = compose.onNodeWithTag("detail-tag-title", useUnmergedTree = true)
            .fetchSemanticsNode().boundsInRoot
        val wrappedAddGlyph = compose.onNodeWithTag("detail-add-tag-glyph", useUnmergedTree = true)
            .fetchSemanticsNode().boundsInRoot
        compose.onAllNodesWithTag("detail-add-tag-gap", useUnmergedTree = true).assertCountEquals(0)
        assertTrue("Add action must be vertically centred in the tag header row",
            abs((wrappedAddTarget.top + wrappedAddTarget.bottom) / 2f - wrappedHeader.center.y) <= 1f)
        assertTrue("Tag title must be vertically centred in the tag header row",
            abs((wrappedTitle.top + wrappedTitle.bottom) / 2f - wrappedHeader.center.y) <= 1f)
        assertTrue("Tag flow must start below the borderless header row",
            wrappedFlow.top >= wrappedHeader.bottom - 1f)
        assertTrue("Tag flow must receive width inside the tag surface",
            wrappedFlow.left >= wrappedSurface.left && wrappedFlow.right <= wrappedSurface.right)
        assertTrue(abs(wrappedAddGlyph.width - 24f * density) <= 1f)
        assertTrue(abs(wrappedAddGlyph.height - 24f * density) <= 1f)
        assertTrue(wrappedAddTarget.width >= 48f * density - 1f && wrappedAddTarget.height >= 48f * density - 1f)
        submitFrom(Offset(2f, 2f), "边缘")

        compose.runOnIdle {
            tags = listOf("大型字体标签", "第二个标签")
            fontScale = 2f
        }
        compose.waitForIdle()
        val largeFontHeader = compose.onNodeWithTag("detail-tag-header", useUnmergedTree = true)
            .fetchSemanticsNode().boundsInRoot
        val largeFontAdd = compose.onNodeWithTag("detail-add-tag", useUnmergedTree = true).fetchSemanticsNode().touchBoundsInRoot
        assertTrue(abs((largeFontAdd.top + largeFontAdd.bottom) / 2f - largeFontHeader.center.y) <= 1f)
        submitFrom(compose.onNodeWithTag("detail-add-tag").fetchSemanticsNode().size.let { size ->
            Offset(size.width - 2f, size.height - 2f)
        }, "大字边缘")
        submitFrom(compose.onNodeWithTag("detail-add-tag").fetchSemanticsNode().size.let { size ->
            Offset(size.width / 2f, size.height / 2f)
        }, "失败后保留", DetailMutationPhase.ERROR)

        val submittedBeforeTagTouch = submittedTags.size
        compose.onNodeWithText("大型字体标签", useUnmergedTree = true).performTouchInput { click(center) }
        compose.onAllNodesWithTag("detail-add-tag-input").assertCountEquals(0)
        compose.runOnIdle { assertTrue(submittedTags.size == submittedBeforeTagTouch) }
    }

    @OptIn(ExperimentalTestApi::class)
    @Test
    fun fullTagRowsShareOneJustifiedGapWhileSparseRowsStayCompact() {
        var tags by mutableStateOf(listOf("奇幻"))
        var density = 1f
        val viewportWidth = 320.dp
        compose.setContent {
            DisplayEnvironmentProvider(standardTestEnvironment) {
                DeviceConfigurationOverride(DeviceConfigurationOverride.ForcedSize(DpSize(viewportWidth, 1000.dp))) {
                    MaterialTheme(typography = TsuyomiTypography) {
                        density = LocalDensity.current.density
                        DetailTagActionsModule(
                            tags = tags,
                            enabled = true,
                            tagEditorOpen = false,
                            tagDraft = "",
                            onOpenTagEditor = {},
                            onTagDraftChange = {},
                            onDismissTagEditor = {},
                            onConfirmTag = {},
                        )
                    }
                }
            }
        }
        compose.waitForIdle()

        fun rowBounds(): List<Pair<Float, List<androidx.compose.ui.geometry.Rect>>> {
            val labels = compose.onAllNodesWithTag("detail-tag-label", useUnmergedTree = true)
                .fetchSemanticsNodes()
                .map { it.boundsInRoot }
            val grouped = sortedMapOf<Float, MutableList<androidx.compose.ui.geometry.Rect>>()
            labels.forEach { grouped.getOrPut(it.top) { mutableListOf() } += it }
            return grouped.map { (top, rects) -> top to rects.sortedBy { it.left } }
        }

        fun gaps(row: List<androidx.compose.ui.geometry.Rect>): List<Float> =
            (1 until row.size).map { row[it].left - row[it - 1].right }

        val flow = compose.onNodeWithTag("detail-tag-module", useUnmergedTree = true)
            .fetchSemanticsNode().boundsInRoot
        val surface = compose.onNodeWithTag("detail-tag-surface", useUnmergedTree = true)
            .fetchSemanticsNode().boundsInRoot

        // Mixed widths. The packer only starts a new row when the next tag no longer fits,
        // so every row but the last is full by construction and must share one justified
        // gap. Per-row gaps are the reported defect: rows that share a leading edge drift
        // apart by the gap difference at every tag, visible by the fourth tag.
        compose.runOnIdle {
            tags = listOf(
                "奇幻冒险异世界", "热血穿越系统", "日常魔法机甲", "末世甜宠悬疑",
                "奇幻", "冒险", "异世", "热血", "穿越", "系统",
                "日常", "魔法", "机甲", "末世", "甜宠", "悬疑",
                "奇幻", "冒险", "异世", "热血",
            )
        }
        compose.waitForIdle()
        val mixedRows = rowBounds()
        assertTrue("Expected at least three rows, found ${mixedRows.size}", mixedRows.size >= 3)
        val mixedGaps = mixedRows.map { gaps(it.second) }
        val fullRowGaps = mixedGaps.dropLast(1).flatten().distinct()
        assertTrue(
            "Every full row must share one justified gap, found $mixedGaps",
            fullRowGaps.size == 1,
        )

        mixedRows.forEachIndexed { index, (_, row) ->
            assertTrue(
                "Row $index must start at the flow's leading edge: ${row.first().left} vs ${flow.left}",
                abs(row.first().left - flow.left) <= 1f,
            )
            assertTrue(
                "Row $index must stay inside the tag surface",
                row.first().left >= surface.left && row.last().right <= surface.right,
            )
        }

        // Integer placement retains one shared gap and column alignment across
        // equally packed rows; fractional leftover width is not a pixel contract.
        compose.runOnIdle {
            tags = listOf(
                "奇幻", "冒险", "异世", "热血", "穿越", "系统", "日常",
                "魔法", "机甲", "末世", "甜宠", "悬疑", "金丹", "剑修",
            )
        }
        compose.waitForIdle()
        val uniformRows = rowBounds()
        assertTrue("Expected two or more rows, found ${uniformRows.size}", uniformRows.size >= 2)
        val uniformGaps = uniformRows.map { gaps(it.second) }.flatten().distinct()
        assertTrue("Identical tags must share one gap, found $uniformGaps", uniformGaps.size == 1)

        // Two tags leave most of the row empty, so the row is not full. It keeps the
        // minimum gap on the leading edge; stretching it to both edges is not alignment,
        // and a wider default here would cost row capacity.
        compose.runOnIdle { tags = listOf("奇幻", "冒险") }
        compose.waitForIdle()
        val sparse = rowBounds().single().second
        val sparseGap = gaps(sparse).single()
        assertTrue(
            "A sparse row must use the minimum gap, found ${sparseGap / density}dp",
            abs(sparseGap / density - 8f) <= 1.5f,
        )
        assertTrue(
            "A sparse row must not be stretched to the trailing edge: ${sparse.last().right} vs ${flow.right}",
            sparse.last().right < flow.right - 1f,
        )

        // A single tag cannot be justified: it keeps the region's leading edge.
        compose.runOnIdle { tags = listOf("奇幻") }
        compose.waitForIdle()
        val single = rowBounds().single().second
        assertTrue("A single tag row must start at the flow's leading edge", abs(single.single().left - flow.left) <= 1f)
        assertTrue("A single tag must not be stretched", single.single().right < flow.right - 1f)
    }


    // Packing and placement must use the same gap. Packing at a smaller gap than the one
    // actually placed lets a row that only just fitted overflow once the wider gap is
    // applied, and since the wrap decision was already taken the row never wraps - the
    // tags run past the region edge. That regression shipped once; this sweep is the
    // guard, because a single fixture at one width does not reach the boundary.
    @OptIn(ExperimentalTestApi::class)
    @Test
    fun tagRowsNeverOverflowTheOutlinedRegionAcrossWidthsAndCounts() {
        var tags by mutableStateOf(listOf("奇幻"))
        var viewportWidthDp by mutableStateOf(320)
        compose.setContent {
            DisplayEnvironmentProvider(standardTestEnvironment) {
                DeviceConfigurationOverride(
                    DeviceConfigurationOverride.ForcedSize(DpSize(viewportWidthDp.dp, 1400.dp)),
                ) {
                    MaterialTheme(typography = TsuyomiTypography) {
                        DetailTagActionsModule(
                            tags = tags,
                            enabled = true,
                            tagEditorOpen = false,
                            tagDraft = "",
                            onOpenTagEditor = {},
                            onTagDraftChange = {},
                            onDismissTagEditor = {},
                            onConfirmTag = {},
                        )
                    }
                }
            }
        }
        compose.waitForIdle()

        val pool = listOf(
            "奇幻", "冒险", "异世", "热血", "穿越", "系统", "日常", "魔法",
            "机甲", "末世", "甜宠", "悬疑", "金丹", "剑修",
            "奇幻冒险异世界", "热血穿越系统流", "日常魔法机甲师",
        )
        var worst = 0f
        var worstCase = ""
        var worstPremature = 0f
        var worstPrematureCase = ""
        val minGapPx = org.tsuyomi.core.ui.theme.TsuyomiSpacing.Sm.value *
            InstrumentationRegistry.getInstrumentation().targetContext.resources.displayMetrics.density
        for (width in 300..430 step 5) {
            for (count in 2..14) {
                compose.runOnIdle { viewportWidthDp = width; tags = pool.take(count) }
                compose.waitForIdle()
                val flow = compose.onNodeWithTag("detail-tag-module", useUnmergedTree = true)
                    .fetchSemanticsNode().boundsInRoot
                val surface = compose.onNodeWithTag("detail-tag-surface", useUnmergedTree = true)
                    .fetchSemanticsNode().boundsInRoot
                val labels = compose.onAllNodesWithTag("detail-tag-label", useUnmergedTree = true)
                    .fetchSemanticsNodes().map { it.boundsInRoot }
                val grouped = sortedMapOf<Float, MutableList<androidx.compose.ui.geometry.Rect>>()
                labels.forEach { grouped.getOrPut(it.top) { mutableListOf() } += it }
                val rows = grouped.values.map { it.sortedBy { rect -> rect.left } }
                rows.forEachIndexed { index, row ->
                    val pastFlow = row.last().right - flow.right
                    val pastSurface = row.last().right - surface.right
                    if (pastFlow > 1f || pastSurface > 1f) {
                        val over = maxOf(pastFlow, pastSurface)
                        if (over > worst) {
                            worst = over
                            worstCase = "width=${width}dp count=$count row=$index members=${row.size}"
                        }
                    }
                }
                // A row may only be broken when its successor genuinely cannot fit at the
                // packing gap. Breaking a row while the next tag would still have fitted
                // costs capacity: a six-tag row wraps with a visible hole beside it.
                rows.dropLast(1).forEachIndexed { index, row ->
                    val content: Float = row.fold(0f) { acc, rect -> acc + rect.width }
                    val packingWidth: Float = content + minGapPx * (row.size - 1).toFloat()
                    val needed: Float = packingWidth + minGapPx + rows[index + 1].first().width
                    val slack: Float = flow.width - needed
                    if (slack > 1f && slack > worstPremature) {
                        worstPremature = slack
                        worstPrematureCase =
                            "width=${width}dp count=$count row=$index members=${row.size} slack=${slack}px"
                    }
                }
            }
        }
        assertTrue(
            "Tag rows must not overflow the flow or the outlined region, worst ${worst}px at $worstCase",
            worst <= 1f,
        )
        assertTrue(
            "A row must not wrap while its successor still fits: $worstPrematureCase",
            worstPremature <= 1f,
        )
    }

    @Test
    fun tagEditingIsAvailableForAnAdmittedDetailWithoutLibraryMembership() {
        val book = sourceBook()
        var localState by mutableStateOf(DetailLocalState())
        compose.setContent {
            DisplayEnvironmentProvider(standardTestEnvironment) {
                MaterialTheme {
                    StandardBookDetailScreen(
                        state = BookScreenState.Content(bookDetail(book, "简介", emptyList(), "连载")),
                        directoryState = BookScreenState.Loading,
                        localState = localState,
                        mutation = null,
                        coverState = CoverUiState.Fallback(FallbackSpec(book.title, null)),
                        unreadOnly = false,
                        descending = false,
                        selectedChapterId = null,
                        cacheState = DetailCacheState(),
                        onCacheAction = {},
                        onSetRating = {},
                        onSearchAuthor = {},
                        onConfirmTag = {},
                        onToggleUnreadOnly = {},
                        onToggleOrder = {},
                        onSelectChapter = {},
                        onContinueReading = {},
                        onAddToLibrary = {},
                        onRequestRemoveFromLibrary = {},
                        onRetry = {},
                        onUseOfflineCache = {},
                        onOpenVerification = {},
                        onKeepDefaultLibrary = {},
                    )
                }
            }
        }

        compose.onNodeWithTag("detail-add-tag").assertIsNotEnabled()
        compose.runOnIdle {
            assertTrue(!localState.inLibrary)
            localState = localState.copy(localTagsEditable = true)
        }
        compose.onNodeWithTag("detail-add-tag").assertIsEnabled()
    }

    @Test
    fun workingCacheKeepsUpButCannotRefreshOrRestartFromTopBar() {
        var working by mutableStateOf(true)
        var refreshed = false
        compose.setContent {
            DisplayEnvironmentProvider(standardTestEnvironment) { MaterialTheme {
                BookDetailTopBar(
                    title = "书籍详情", inLibrary = true, onNavigateUp = { working = false },
                    onCacheDetail = {}, onRefresh = { refreshed = true }, onRemoveFromLibrary = {},
                    cacheWorking = working,
                )
            } }
        }
        compose.onNodeWithContentDescription("缓存章节").assertDoesNotExist()
        compose.onNodeWithContentDescription("更多操作").assertDoesNotExist()
        compose.onNodeWithContentDescription("返回").performClick()
        compose.onNodeWithContentDescription("缓存章节").assertIsDisplayed()
        compose.onNodeWithContentDescription("更多操作").performClick()
        compose.onNodeWithText("刷新来源数据").performClick()
        compose.runOnIdle { assertTrue(refreshed) }
    }

    @Test
    fun detailTopBarExposesWebsiteMoveAndRemoveActions() {
        var moved = false
        var removed = false
        compose.setContent {
            DisplayEnvironmentProvider(standardTestEnvironment) {
            MaterialTheme {
                BookDetailTopBar(
                    title = "网站书籍",
                    inLibrary = true,
                    onNavigateUp = {},
                    onCacheDetail = {},
                    onRefresh = {},
                    onRemoveFromLibrary = {},
                    remoteRemoveAvailable = true,
                    remoteMoveAvailable = true,
                    onRemoveFromRemote = { removed = true },
                    onMoveRemote = { moved = true },
                )
            }
            }
        }

        compose.onNodeWithContentDescription("更多操作").performClick()
        compose.onNodeWithText("移动网站收藏").performClick()
        assertTrue(moved)
        compose.onNodeWithContentDescription("更多操作").performClick()
        compose.onNodeWithText("从网站取消收藏").performClick()
        assertTrue(removed)
    }

    @Test
    fun workingCacheMakesSourceAuthorAndTagReadOnlyUntilIdle() = cacheMetadataLinks(false)

    @Test
    fun einkWorkingCacheMakesSourceAuthorAndTagReadOnlyUntilIdle() = cacheMetadataLinks(true)

    @OptIn(ExperimentalTestApi::class)
    private fun cacheMetadataLinks(eink: Boolean) {
        val book = sourceBook()
        val detail = bookDetail(book, tags = listOf("来源标签"))
        val directory = BookDirectory(book.identity, listOf(chapter("c1", "第一章", "第一卷")))
        val environment = if (eink) standardTestEnvironment.copy(effectiveProfile = DisplayProfile.EINK,
            motionPolicy = MotionPolicy.INSTANT) else standardTestEnvironment
        var cache by mutableStateOf(DetailCacheState(selecting = true, remaining = 1))
        val authors = mutableListOf<SourceAuthorReference>()
        val tags = mutableListOf<Pair<BookIdentity.Remote, String>>()
        compose.setContent {
            DeviceConfigurationOverride(DeviceConfigurationOverride.ForcedSize(DpSize(360.dp, 1000.dp))) {
                DisplayEnvironmentProvider(environment) { MaterialTheme {
                    BookDetailScreen(
                        state = BookScreenState.Content(detail), directoryState = BookScreenState.Content(directory),
                        localState = DetailLocalState(), mutation = null, coverState = CoverUiState.Fallback(FallbackSpec(book.title, null)),
                        unreadOnly = false, descending = false, selectedChapterId = null, cacheState = cache,
                        onCacheAction = {}, onSetRating = {}, onSearchAuthor = null,
                        onSearchSourceAuthor = { authors += it }, onSearchSourceTag = { identity, tag -> tags += identity to tag },
                        onToggleUnreadOnly = {}, onToggleOrder = {}, onSelectChapter = {}, onContinueReading = {},
                        onAddToLibrary = {}, onRequestRemoveFromLibrary = {}, onRetry = {}, onUseOfflineCache = {},
                        onOpenVerification = {}, onKeepDefaultLibrary = {},
                    )
                } }
            }
        }
        val author = compose.onNodeWithTag("detail-author")
        val tag = compose.onNodeWithText("来源标签")
        if (eink) {
            if (!author.isDisplayed()) compose.onNodeWithText("首页").performClick()
        } else compose.onNodeWithTag("book-detail-scroll").performScrollToIndex(0)
        author.assertIsDisplayed().assert(hasClickAction().not())
        tag.assertIsDisplayed().assert(hasClickAction().not())
        compose.runOnIdle { cache = cache.copy(remaining = 0) }
        author.performClick()
        tag.performClick()
        compose.runOnIdle {
            assertEquals(listOf(requireNotNull(book.authorReference)), authors)
            assertEquals(listOf(book.identity to "来源标签"), tags)
        }
    }

    @Test
    fun sourceMetadataDetailUsesQualifiedActionsAndCapabilityNotSourceName() {
        val book = sourceBook()
        val author = requireNotNull(book.authorReference)
        var detail by mutableStateOf(bookDetail(book, "真实来源简介", listOf("来源标签")).copy(directoryAvailable = false))
        var sourceTagsSupported by mutableStateOf(true)
        var eink by mutableStateOf(false)
        val authors = mutableListOf<SourceAuthorReference>()
        val tags = mutableListOf<Pair<BookIdentity.Remote, String>>()
        var legacyAuthorCalls = 0
        var readingCalls = 0
        var addTagCalls = 0
        compose.setContent {
            val environment = if (eink) standardTestEnvironment.copy(
                preferences = DisplayPreferences(displayPreference = DisplayPreference.EINK),
                effectiveProfile = DisplayProfile.EINK, decisionReason = DisplayDecisionReason.MANUAL_EINK,
                motionPolicy = MotionPolicy.INSTANT) else standardTestEnvironment
            DisplayEnvironmentProvider(environment) {
                MaterialTheme(typography = TsuyomiTypography) {
                    BookDetailScreen(
                        state = BookScreenState.Content(detail),
                        // A previously cached directory must not manufacture current reading capability.
                        directoryState = BookScreenState.Content(BookDirectory(book.identity, listOf(chapter("c1", "第一章", "第一卷")))),
                        localState = DetailLocalState(localTags = listOf("本地标签"), localTagsEditable = true),
                        mutation = null, coverState = CoverUiState.Fallback(FallbackSpec(book.title, book.identity.sourceId)),
                        unreadOnly = false, descending = false, selectedChapterId = null, cacheState = DetailCacheState(),
                        onCacheAction = {}, onSetRating = {}, onSearchAuthor = { legacyAuthorCalls++ },
                        onSearchSourceAuthor = { authors += it },
                        onSearchSourceTag = if (sourceTagsSupported) { identity, tag -> tags += identity to tag } else null,
                        onToggleUnreadOnly = {}, onToggleOrder = {}, onSelectChapter = {},
                        onContinueReading = { readingCalls++ }, onAddToLibrary = {}, onRequestRemoveFromLibrary = {},
                        onRetry = {}, onUseOfflineCache = {}, onOpenVerification = {}, onKeepDefaultLibrary = {},
                        onOpenTagEditor = { addTagCalls++ },
                    )
                }
            }
        }
        compose.onNodeWithTag("detail-author").performClick()
        compose.onNodeWithText("来源标签").performClick()
        compose.onNodeWithText("本地标签").assert(hasClickAction().not())
        compose.onNodeWithTag("detail-add-tag").performClick()
        compose.runOnIdle {
            assertEquals(listOf(author), authors)
            assertEquals(listOf(book.identity to "来源标签"), tags)
            assertEquals(0, legacyAuthorCalls)
            assertEquals(1, addTagCalls)
        }
        for (profile in listOf(false, true)) {
            compose.runOnIdle { eink = profile }
            compose.onNodeWithTag("detail-reading-fab").assertDoesNotExist()
            compose.onNodeWithTag("detail-unread-filter").assertDoesNotExist()
            compose.onNodeWithTag("detail-chapter-c1").assertDoesNotExist()
            compose.onNodeWithText("真实来源简介").assertIsDisplayed()
        }
        compose.runOnIdle { eink = false; detail = detail.copy(authorReference = null); sourceTagsSupported = false }
        compose.onNodeWithTag("detail-author").assert(hasClickAction().not())
        compose.onNodeWithText("来源标签").assert(hasClickAction().not())
        compose.runOnIdle { assertEquals(0, readingCalls); assertEquals(0, legacyAuthorCalls) }
    }

    @Test
    fun metadataOnlyTopBarRetainsValidWebsiteActionButHasNoReadingCacheControl() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        var websiteCalls = 0
        var cacheCalls = 0
        compose.setContent {
            DisplayEnvironmentProvider(standardTestEnvironment) {
                MaterialTheme {
                    BookDetailTopBar(title = "来源作品", inLibrary = false, directoryAvailable = false,
                        onNavigateUp = {}, onCacheDetail = { cacheCalls++ }, onRefresh = {}, onRemoveFromLibrary = {},
                        onOpenWebsite = { websiteCalls++ })
                }
            }
        }
        compose.onNodeWithContentDescription(context.getString(R.string.book_cache_detail)).assertDoesNotExist()
        compose.onNodeWithContentDescription("更多操作").performClick()
        compose.onNodeWithText(context.getString(R.string.book_stop_update_checks)).assertDoesNotExist()
        compose.onNodeWithText(context.getString(R.string.book_open_source_website)).performClick()
        compose.runOnIdle { assertEquals(1, websiteCalls); assertEquals(0, cacheCalls) }
    }

    @OptIn(ExperimentalTestApi::class)
    @Test
    fun lateMetadataKeepsTheFirstVisibleForumTargetInPlace() {
        val book = sourceBook()
        val pages = (1..39).map { chapter("page-$it", "第${it}页", "同一目录") }
        val directory = BookDirectory(book.identity, pages, unit = SourceDirectoryUnit.PAGE)
        var metadata: BookScreenState<BookDetailContent> by mutableStateOf(BookScreenState.Loading)
        val selected = mutableListOf<ReaderNavigationTarget>()
        var refreshFailure: BookScreenState.Failure? by mutableStateOf(null)
        var retries = 0
        compose.setContent {
            DeviceConfigurationOverride(DeviceConfigurationOverride.ForcedSize(DpSize(420.dp, 900.dp))) {
                DisplayEnvironmentProvider(standardTestEnvironment) { MaterialTheme {
                    BookDetailScreen(
                        state = metadata, selectedSummary = book, directoryState = BookScreenState.Content(directory),
                        directoryRefreshFailure = refreshFailure, onRetryDirectory = { retries++; refreshFailure = null },
                        localState = DetailLocalState(), mutation = null,
                        coverState = CoverUiState.Fallback(FallbackSpec(book.title, null)),
                        unreadOnly = false, descending = false, selectedChapterId = null,
                        cacheState = DetailCacheState(), onCacheAction = {}, onSetRating = {},
                        onSearchAuthor = null, onToggleUnreadOnly = {}, onToggleOrder = {},
                        onSelectChapter = { selected += it }, onContinueReading = {}, onAddToLibrary = {},
                        onRequestRemoveFromLibrary = {}, onRetry = {}, onUseOfflineCache = {},
                        onOpenVerification = {}, onKeepDefaultLibrary = {},
                    )
                } }
            }
        }
        val target = directory.navigationTargets[2]
        val row = compose.onNodeWithTag("detail-chapter-${target.contentId}").assertIsDisplayed()
        val arrival = row.fetchSemanticsNode().boundsInRoot
        val scroll = compose.onNodeWithTag("book-detail-scroll")
        val touch = arrival.center - scroll.fetchSemanticsNode().boundsInRoot.topLeft
        scroll.performTouchInput { down(touch) }
        compose.runOnIdle { metadata = BookScreenState.Content(bookDetail(book, description = "完整简介", tags = listOf("标签"))) }
        assertEquals(arrival, row.fetchSemanticsNode().boundsInRoot)
        scroll.performTouchInput { up() }
        compose.runOnIdle { assertEquals(listOf(target), selected); selected.clear() }
        scroll.performTouchInput { click(touch) }
        compose.runOnIdle { assertEquals(listOf(target), selected) }
        compose.runOnIdle { selected.clear() }
        scroll.performTouchInput { down(touch) }
        compose.runOnIdle {
            refreshFailure = BookScreenState.Failure("目录刷新超时", offlineCacheAvailable = false, retryLabel = "重试目录")
        }
        compose.onNodeWithText("目录刷新超时").assertIsDisplayed()
        assertEquals(arrival, row.fetchSemanticsNode().boundsInRoot)
        scroll.performTouchInput { up() }
        compose.runOnIdle { assertEquals(listOf(target), selected); selected.clear() }
        scroll.performTouchInput { click(touch) }
        compose.runOnIdle { assertEquals(listOf(target), selected); selected.clear() }
        compose.onNodeWithText("重试目录").assertIsDisplayed().performClick()
        compose.onNodeWithText("目录刷新超时").assertDoesNotExist()
        assertEquals(arrival, row.fetchSemanticsNode().boundsInRoot)
        scroll.performTouchInput { click(touch) }
        compose.runOnIdle {
            assertEquals(1, retries)
            assertEquals(listOf(target), selected)
        }
    }

    @Test
    fun readyDirectoryRemainsUsableWhileMetadataLoadsFailsAndRecoversStandard() =
        assertReadyDirectoryMetadataRecovery(eink = false)

    @Ignore("E-ink execution deferred by the 2026-10-09 pause; requires explicit affected-scope authorization")
    @Test
    fun readyDirectoryRemainsUsableWhileMetadataLoadsFailsAndRecoversEink() =
        assertReadyDirectoryMetadataRecovery(eink = true)

    @OptIn(ExperimentalTestApi::class)
    private fun assertReadyDirectoryMetadataRecovery(eink: Boolean) {
        val book = sourceBook()
        val chapter = chapter("ready-chapter", "已缓存的真实章节", "正文")
        var metadata: BookScreenState<BookDetailContent> by mutableStateOf(BookScreenState.Loading)
        var metadataRetries = 0
        var metadataVerification = 0
        var directoryRetries = 0
        var directoryVerification = 0
        val selected = mutableListOf<ReaderNavigationTarget>()
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        compose.setContent {
            DeviceConfigurationOverride(DeviceConfigurationOverride.ForcedSize(DpSize(420.dp, 900.dp))) {
                val environment = if (eink) standardTestEnvironment.copy(
                    preferences = standardTestEnvironment.preferences.copy(displayPreference = DisplayPreference.EINK),
                    effectiveProfile = DisplayProfile.EINK, decisionReason = DisplayDecisionReason.MANUAL_EINK,
                    motionPolicy = MotionPolicy.INSTANT) else standardTestEnvironment
                DisplayEnvironmentProvider(environment) { MaterialTheme {
                    BookDetailScreen(state = metadata, selectedSummary = book,
                        directoryState = BookScreenState.Content(BookDirectory(book.identity, listOf(chapter))),
                        localState = DetailLocalState(progressChapterId = chapter.contentId), mutation = null,
                        coverState = CoverUiState.Fallback(FallbackSpec(book.title, null)), unreadOnly = false,
                        descending = false, selectedChapterId = chapter.contentId, cacheState = DetailCacheState(),
                        onCacheAction = {}, onSetRating = {}, onSearchAuthor = null, onToggleUnreadOnly = {}, onToggleOrder = {},
                        onSelectChapter = { selected += it }, onContinueReading = {}, onAddToLibrary = {}, onRequestRemoveFromLibrary = {},
                        onRetry = { metadataRetries++ }, onRetryDirectory = { directoryRetries++ }, onUseOfflineCache = {},
                        onOpenVerification = { metadataVerification++ }, onOpenDirectoryVerification = { directoryVerification++ },
                        onKeepDefaultLibrary = {})
                } }
            }
        }
        compose.onNodeWithText(book.title).assertIsDisplayed()
        compose.onNodeWithText(context.getString(R.string.book_loading_detail)).assertIsDisplayed()
        compose.onNodeWithText(chapter.title).assertIsDisplayed().performClick()
        compose.onNodeWithText(context.getString(R.string.book_introduction)).assertDoesNotExist()
        val scroll = compose.onNodeWithTag("book-detail-scroll")
        val row = compose.onNodeWithTag("detail-chapter-${chapter.contentId}")
        val arrival = if (eink) null else row.fetchSemanticsNode().boundsInRoot
        val touch = arrival?.let { it.center - scroll.fetchSemanticsNode().boundsInRoot.topLeft }
        if (touch != null) scroll.performTouchInput { down(touch) }
        compose.runOnIdle { metadata = BookScreenState.Failure("详情会话需要验证", verificationRequired = true,
            offlineCacheAvailable = false, retryLabel = "恢复详情会话") }
        compose.onNodeWithText("详情会话需要验证").assertIsDisplayed()
        if (touch != null) {
            assertEquals(arrival, row.fetchSemanticsNode().boundsInRoot)
            scroll.performTouchInput { up() }
        } else compose.onNodeWithText(chapter.title).assertIsDisplayed().performClick()
        compose.onNodeWithText("恢复详情会话").performClick()
        compose.runOnIdle { metadata = BookScreenState.Failure("详情请求超时", offlineCacheAvailable = false, retryLabel = "重试详情") }
        if (arrival != null) assertEquals(arrival, row.fetchSemanticsNode().boundsInRoot)
        compose.onNodeWithText("重试详情").performClick()
        compose.runOnIdle {
            assertEquals(1, metadataRetries)
            assertEquals(1, metadataVerification)
            assertEquals(0, directoryRetries)
            assertEquals(0, directoryVerification)
            assertEquals(listOf(chapter, chapter), selected)
            selected.clear()
            metadata = BookScreenState.Loading
        }
        if (arrival != null) assertEquals(arrival, row.fetchSemanticsNode().boundsInRoot)
        compose.runOnIdle {
            metadata = BookScreenState.Content(bookDetail(book, description = "真正取得的详情简介\n第二行简介\n第三行简介",
                tags = listOf("真实标签", "另一标签")))
        }
        compose.onNodeWithText("真实标签").assertIsDisplayed()
        compose.onNodeWithText(chapter.title).assertIsDisplayed()
        compose.onNodeWithText(context.getString(R.string.book_loading_detail)).assertDoesNotExist()
        if (touch != null) {
            assertEquals(arrival, row.fetchSemanticsNode().boundsInRoot)
            scroll.performTouchInput { click(touch) }
            compose.runOnIdle { assertEquals(listOf(chapter), selected) }
        }
    }

    @Test
    fun retainedDirectoryRefreshFailureOffersOnlyTargetedRecoveryStandard() =
        assertRetainedDirectoryTargetedRecovery(eink = false)

    @Ignore("E-ink execution deferred by the 2026-10-09 pause; requires explicit affected-scope authorization")
    @Test
    fun retainedDirectoryRefreshFailureOffersOnlyTargetedRecoveryEink() =
        assertRetainedDirectoryTargetedRecovery(eink = true)

    @OptIn(ExperimentalTestApi::class)
    private fun assertRetainedDirectoryTargetedRecovery(eink: Boolean) {
        val book = sourceBook()
        val chapter = chapter("retained-chapter", "刷新失败仍可阅读的章节", "正文")
        var metadata: BookScreenState<BookDetailContent> by mutableStateOf(BookScreenState.Content(bookDetail(book)))
        val timeout = BookScreenState.Failure("目录刷新超时", offlineCacheAvailable = false, retryLabel = "重试目录")
        var refreshFailure: BookScreenState.Failure? by mutableStateOf(if (eink) timeout else null)
        var metadataRetries = 0
        var metadataVerification = 0
        var directoryRetries = 0
        var directoryVerification = 0
        val selected = mutableListOf<ReaderNavigationTarget>()
        compose.setContent {
            DeviceConfigurationOverride(DeviceConfigurationOverride.ForcedSize(DpSize(420.dp, 900.dp))) {
                val environment = if (eink) standardTestEnvironment.copy(
                    preferences = standardTestEnvironment.preferences.copy(displayPreference = DisplayPreference.EINK),
                    effectiveProfile = DisplayProfile.EINK, decisionReason = DisplayDecisionReason.MANUAL_EINK,
                    motionPolicy = MotionPolicy.INSTANT) else standardTestEnvironment
                DisplayEnvironmentProvider(environment) { MaterialTheme {
                    BookDetailScreen(state = metadata, selectedSummary = book, directoryRefreshFailure = refreshFailure,
                        directoryState = BookScreenState.Content(BookDirectory(book.identity, listOf(chapter))),
                        localState = DetailLocalState(progressChapterId = chapter.contentId), mutation = null,
                        coverState = CoverUiState.Fallback(FallbackSpec(book.title, null)), unreadOnly = false,
                        descending = false, selectedChapterId = chapter.contentId, cacheState = DetailCacheState(),
                        onCacheAction = {}, onSetRating = {}, onSearchAuthor = null, onToggleUnreadOnly = {}, onToggleOrder = {},
                        onSelectChapter = { selected += it }, onContinueReading = {}, onAddToLibrary = {}, onRequestRemoveFromLibrary = {},
                        onRetry = { metadataRetries++ }, onRetryDirectory = { directoryRetries++; refreshFailure = null }, onUseOfflineCache = {},
                        onOpenVerification = { metadataVerification++ }, onOpenDirectoryVerification = { directoryVerification++ },
                        onKeepDefaultLibrary = {})
                } }
            }
        }
        val scroll = compose.onNodeWithTag("book-detail-scroll")
        val row = compose.onNodeWithTag("detail-chapter-${chapter.contentId}")
        val arrival = if (eink) null else row.assertIsDisplayed().fetchSemanticsNode().boundsInRoot
        val touch = arrival?.let { it.center - scroll.fetchSemanticsNode().boundsInRoot.topLeft }
        if (touch != null) {
            scroll.performTouchInput { down(touch) }
            compose.runOnIdle { refreshFailure = timeout }
            assertEquals(arrival, row.fetchSemanticsNode().boundsInRoot)
            scroll.performTouchInput { up() }
            compose.runOnIdle { assertEquals(listOf(chapter), selected); selected.clear() }
        }
        compose.onNodeWithText("目录刷新超时").assertIsDisplayed()
        if (touch != null) scroll.performTouchInput { click(touch) }
        else compose.onNodeWithText(chapter.title).assertIsDisplayed().performClick()
        compose.runOnIdle { assertEquals(listOf(chapter), selected) }
        compose.onNodeWithText("重试目录").performClick()
        compose.onNodeWithText("目录刷新超时").assertDoesNotExist()
        compose.onNodeWithText(chapter.title).assertIsDisplayed()
        if (touch != null) {
            assertEquals(arrival, row.fetchSemanticsNode().boundsInRoot)
            scroll.performTouchInput { click(touch) }
            compose.runOnIdle { assertEquals(listOf(chapter, chapter), selected) }
        }
        compose.runOnIdle {
            selected.clear()
            metadata = BookScreenState.Failure("详情验证尚未完成", verificationRequired = true, offlineCacheAvailable = false, retryLabel = "验证详情")
            refreshFailure = BookScreenState.Failure("目录需要单独验证", verificationRequired = true, offlineCacheAvailable = false, retryLabel = "验证目录")
        }
        compose.onNodeWithText("详情验证尚未完成").assertIsDisplayed()
        compose.onNodeWithText("目录需要单独验证").assertIsDisplayed()
        compose.onNodeWithText(chapter.title).assertIsDisplayed().performClick()
        compose.onNodeWithText("验证目录").performClick()
        compose.runOnIdle {
            assertEquals(1, directoryRetries)
            assertEquals(1, directoryVerification)
            assertEquals(0, metadataRetries)
            assertEquals(0, metadataVerification)
            assertEquals(listOf(chapter), selected)
        }
    }

    private companion object {
        val standardTestViewport = DpSize((1080f * 160f / 420f).dp, (2400f * 160f / 420f).dp)
        val standardTestEnvironment = DisplayEnvironment(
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
    }

    private fun sourceBook(): SourceBookSummary = SourceBookSummary(
        identity = BookIdentity.Remote("org.tsuyomi.fixture", "book-1"),
        title = "分卷目录测试",
        author = "作者",
        coverUrl = null,
        canonicalUrl = "https://example.com/book/1",
        authorReference = SourceAuthorReference("org.tsuyomi.fixture", "author-1", "作者"),
    )

    private fun bookDetail(
        book: SourceBookSummary,
        description: String? = null,
        tags: List<String> = emptyList(),
        status: String? = null,
        lastUpdatedDate: String? = null,
    ) = BookDetailContent(
        identity = book.identity,
        title = book.title,
        author = book.author,
        description = description,
        tags = tags,
        status = status,
        lastUpdatedDate = lastUpdatedDate,
        authorReference = book.authorReference,
    )

    private fun chapter(id: String, title: String, volume: String): ReaderNavigationTarget = ReaderNavigationTarget(
        contentId = id,
        title = title,
        sectionTitle = volume,
    )
}
