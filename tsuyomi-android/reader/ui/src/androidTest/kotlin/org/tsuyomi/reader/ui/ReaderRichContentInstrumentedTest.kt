/*
 * SPDX-FileCopyrightText: 2026 Tsuyomi Contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package org.tsuyomi.reader.ui

import android.graphics.Bitmap
import androidx.compose.runtime.Composable
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalInputModeManager
import androidx.compose.ui.input.InputMode
import androidx.compose.ui.input.InputModeManager
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.DeviceConfigurationOverride
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.ForcedSize
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertHasClickAction
import androidx.compose.ui.test.assertHeightIsAtLeast
import androidx.compose.ui.test.assertWidthIsAtLeast
import androidx.compose.ui.test.assertHasNoClickAction
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.isDisplayed
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.click
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performScrollToIndex
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipeDown
import androidx.compose.ui.test.doubleClick
import androidx.compose.ui.test.longClick
import androidx.compose.ui.test.swipeLeft
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.swipeUp
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.test.espresso.Espresso.pressBack
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.tsuyomi.core.display.DisplayDecisionReason
import org.tsuyomi.core.display.DisplayEnvironment
import org.tsuyomi.core.display.DisplayEnvironmentProvider
import org.tsuyomi.core.display.DisplayProfile
import org.tsuyomi.core.display.MotionPolicy
import org.tsuyomi.core.media.api.CoverUiState
import org.tsuyomi.core.media.api.CoverFailureReason
import org.tsuyomi.core.media.api.FallbackSpec
import org.tsuyomi.core.preferences.DisplayPreference
import org.tsuyomi.core.preferences.DisplayPreferences
import org.tsuyomi.core.ui.theme.TsuyomiTheme
import org.tsuyomi.reader.engine.ReaderDocumentSession
import org.tsuyomi.reader.engine.ReaderAdjacentNavigation
import org.tsuyomi.reader.engine.ReaderPresentation
import org.tsuyomi.shared.backup.PortableReaderPreferences
import org.tsuyomi.shared.locator.DocumentIdentity
import org.tsuyomi.shared.locator.LocatorPrecision
import org.tsuyomi.shared.locator.ReaderLocator
import org.tsuyomi.shared.locator.bookmarkPositionKey
import org.tsuyomi.shared.model.BookIdentity
import org.tsuyomi.shared.sourcecontract.ReaderBlock
import org.tsuyomi.shared.sourcecontract.ReaderDocument
import org.tsuyomi.shared.sourcecontract.ReaderInlineKind
import org.tsuyomi.shared.sourcecontract.ReaderLinkTarget
import org.tsuyomi.shared.sourcecontract.ReaderListItem
import org.tsuyomi.shared.sourcecontract.ReaderNavigationTarget
import org.tsuyomi.shared.sourcecontract.ReaderResourceRef
import org.tsuyomi.shared.sourcecontract.ReaderSpan
import org.tsuyomi.shared.sourcecontract.ReaderTableCell
import org.tsuyomi.shared.sourcecontract.canonicalAnchorText
import org.tsuyomi.shared.sourcecontract.ReaderTableRow
import org.tsuyomi.shared.sourcecontract.ReaderDocumentPresentation

/** Production renderer seams, not a second proof surface or screenshot-only approval. */
@OptIn(ExperimentalTestApi::class)
class ReaderRichContentInstrumentedTest {
    @get:Rule val composeRule = createComposeRule()
    @Test
    fun repeatedScrollCommandsCommitEachMeasuredLineBeforeAdvancing() {
        val doc = document(listOf(ReaderBlock.Paragraph("body", "A measured reader line.\n".repeat(280))))
        val writes = mutableListOf<Int>()
        composeRule.setContent { ReaderTestTheme {
            DeviceConfigurationOverride(DeviceConfigurationOverride.ForcedSize(DpSize(420.dp, 720.dp))) {
                TestReader(doc, requestedFlow = "scroll", onLocatorChanged = { writes += requireNotNull(it.characterOffset) })
            }
        } }
        composeRule.onNodeWithTag("reader-content-surface").performKeyInput {
            keyDown(Key.VolumeDown); keyUp(Key.VolumeDown)
            keyDown(Key.PageDown); keyUp(Key.PageDown)
            keyDown(Key.PageUp); keyUp(Key.PageUp)
        }
        composeRule.waitUntil { writes.size >= 3 }
        composeRule.runOnIdle {
            assertEquals(3, writes.size)
            assertTrue(writes.first() > 0 && writes[1] > writes.first())
            assertEquals(writes.first(), writes.last())
        }
    }

    @Test
    fun scrollEdgeKeysKeepTheReverseTurnQueuedUntilTheNextChapterMounts() {
        val book = BookIdentity.Remote("org.tsuyomi.fixture", "edge-keys")
        fun chapter(id: String) = ReaderDocument(DocumentIdentity(book, id), id,
            listOf(ReaderBlock.Paragraph("body-$id", "Body of $id")),
            kind = org.tsuyomi.shared.sourcecontract.ReaderDocumentKind.CHAPTER)
        val first = chapter("first")
        val second = chapter("second")
        val targets = listOf(ReaderNavigationTarget("first", "First"), ReaderNavigationTarget("second", "Second"))
        val active = mutableStateOf(first)
        val anchor = ReaderReturnAnchorState()
        val events = mutableListOf<String>()
        composeRule.setContent { ReaderTestTheme {
            TestReader(active.value, requestedFlow = "scroll", returnAnchorState = anchor, navigationTargets = targets,
                onSelectAdjacentContent = { target, end -> events += "request:${target.contentId}:$end" },
                onMountedLocator = { locator, _ -> events += "mount:${locator.document.contentId}" },
                onLocatorChanged = { events += "unexpected scroll" })
        } }
        composeRule.onNodeWithText("Body of first").assertIsDisplayed()
        composeRule.onNodeWithTag("reader-content-surface").performKeyInput {
            keyDown(Key.PageDown); keyUp(Key.PageDown)
            keyDown(Key.PageUp); keyUp(Key.PageUp)
        }
        composeRule.runOnIdle {
            assertEquals(listOf("mount:first", "request:second:false"), events)
            assertEquals(2, anchor.commands.size)
            active.value = second
        }
        composeRule.onNodeWithText("Body of second").assertIsDisplayed()
        composeRule.runOnIdle {
            assertEquals(listOf("mount:first", "request:second:false", "mount:second", "request:first:true"), events)
            assertEquals(1, anchor.commands.size)
            active.value = first
        }
        composeRule.onNodeWithText("Body of first").assertIsDisplayed()
        composeRule.runOnIdle {
            assertEquals(listOf("mount:first", "request:second:false", "mount:second", "request:first:true", "mount:first"), events)
            assertEquals(0, anchor.commands.size)
        }
    }

    @Test
    fun distantRubyRowsDoNotMaterializeBeforeTheAddressedWindow() {
        val layered = List(10) { ReaderSpan(0, 1, ReaderInlineKind.Ruby("reading")) }
        val doc = document((0 until 50).map { index ->
            if (index == 25) ReaderBlock.Paragraph("plain", "A measured reader line.\n".repeat(160))
            else if (index % 2 == 0) ReaderBlock.Paragraph("ruby-$index", "字", layered)
            else ReaderBlock.Table("row-$index", listOf(ReaderTableRow(listOf(ReaderTableCell("字", spans = layered)))))
        })
        val measured = AtomicReference<ReaderPageLayout>()
        composeRule.setContent { ReaderTestTheme {
            val items = rememberReaderLayoutItems(doc).items
            val layout = rememberReaderPageLayout(doc, items, emptyMap(), ReaderSettingsUiState(),
                IntSize(720, 640), false, true)
            SideEffect { measured.set(layout) }
        } }
        composeRule.runOnIdle {
            val layout = measured.get()
            val window = requireNotNull(layout.window)
            val middle = window.resolve(layout.itemIndexFor(25, 100), 100)
            assertEquals(25, middle.first.startBlockIndex)
            assertEquals(0, window.preparedRubyCount)
            val target = window.resolve(layout.itemIndexFor(30, 0), 0)
            assertEquals(30, target.first.startBlockIndex)
            assertTrue(target.first.segments.first().projectedItem?.richText?.rubies?.isNotEmpty() == true)
            assertTrue(window.preparedRubyCount in 1..8)
            val next = requireNotNull(window.adjacent(target, 1))
            window.trimMemory()
            assertEquals(0, window.preparedRubyCount)
            val previous = requireNotNull(window.adjacent(next, -1))
            assertEquals(next.start, previous.end)
            assertTrue(previous.start < previous.end)
        }
    }

    @Test
    fun unmountedImageAtChapterEndCannotReportCompletionUntilPixelsMount() {
        val image = ReaderBlock.Image("only", ReaderResourceRef.RemoteHttps("https://reader.example/only.png"),
            "Only illustration", 100, 180)
        val doc = ReaderDocument(DocumentIdentity(BookIdentity.Remote("org.tsuyomi.fixture", "image-only"), "chapter"),
            "Only image", listOf(ReaderBlock.Post("post", "9004", authorId = "author", blocks = listOf(image))),
            kind = org.tsuyomi.shared.sourcecontract.ReaderDocumentKind.CHAPTER)
        val states = mutableStateOf<Map<String, CoverUiState>>(emptyMap())
        val completed = mutableListOf<String>()
        val mounted = mutableListOf<ReaderLocator>()
        composeRule.setContent { ReaderTestTheme {
            TestReader(doc, imageStates = states.value, showPostHeaders = false, onChapterCompleted = { completed += it },
                onMountedLocator = { locator, _ -> mounted += locator },
                adjacentNavigation = ReaderAdjacentNavigation(false, true) { _, _ -> })
        } }
        composeRule.onNodeWithText("下一章").performClick()
        composeRule.runOnIdle {
            assertTrue(mounted.isEmpty() && completed.isEmpty())
            states.value = mapOf(image.blockId to CoverUiState.Failed(CoverFailureReason.DECODE_FAILED, FallbackSpec("Art", null)))
        }
        composeRule.onNodeWithText("下一章").performClick()
        composeRule.runOnIdle {
            assertTrue(mounted.isEmpty() && completed.isEmpty())
            states.value = mapOf(image.blockId to CoverUiState.Ready(Bitmap.createBitmap(100, 180, Bitmap.Config.ARGB_8888)))
        }
        composeRule.waitUntil { mounted.isNotEmpty() }
        composeRule.onNodeWithText("下一章").performClick()
        composeRule.runOnIdle { assertEquals(listOf("chapter"), completed) }
    }

    @Test
    fun narrowFailedImageKeepsIndependentRetryAndFullscreenTargets() {
        val image = ReaderBlock.Image("small", ReaderResourceRef.RemoteHttps("https://reader.example/fail.png"),
            "Narrow art", 80, 900)
        val doc = document(listOf(ReaderBlock.Paragraph("intro", "Before"), image))
        val origin = ReaderDocumentSession(doc, null, ReaderPresentation.PAGED).navigateToBlock(1).locator
        composeRule.setContent { ReaderTestTheme {
            DeviceConfigurationOverride(DeviceConfigurationOverride.ForcedSize(DpSize(92.dp, 420.dp))) {
                TestReader(doc, restoredLocator = origin, imageStates = mapOf("small" to
                    CoverUiState.Failed(CoverFailureReason.NETWORK, FallbackSpec("Narrow art", null))))
            }
        } }
        val retry = composeRule.onNodeWithContentDescription("重试图片").assertWidthIsAtLeast(48.dp)
            .assertHeightIsAtLeast(48.dp).assertHasClickAction().fetchSemanticsNode().boundsInRoot
        val open = composeRule.onNodeWithContentDescription("全屏查看插图 1").assertWidthIsAtLeast(48.dp)
            .assertHeightIsAtLeast(48.dp).assertHasClickAction().fetchSemanticsNode().boundsInRoot
        assertTrue(retry.bottom <= open.top)
    }

    @Test
    fun shortNarrowImageUsesMarginsBeforeAllowingScrollableOverflow() {
        val image = ReaderBlock.Image("narrow", ReaderResourceRef.RemoteHttps("https://reader.example/tall.png"),
            "Tall art", 80, 900)
        val doc = document(listOf(image, ReaderBlock.Paragraph("after", "Following prose")))
        val fitted = AtomicReference<ReaderPageLayout>()
        val tiny = AtomicReference<ReaderPageLayout>()
        val minimum = AtomicInteger()
        composeRule.setContent { ReaderTestTheme {
            val items = rememberReaderLayoutItems(doc).items
            val density = LocalDensity.current
            val side = with(density) { 48.dp.roundToPx() }
            val width = with(density) { 92.dp.roundToPx() }
            val shortHeight = with(density) { 108.dp.roundToPx() }
            val settings = ReaderSettingsUiState(verticalMargin = 24f)
            val shortLayout = rememberReaderPageLayout(doc, items, emptyMap(), settings, IntSize(width, shortHeight), false, true)
            val tinyLayout = rememberReaderPageLayout(doc, items, emptyMap(), settings, IntSize(width, side), false, true)
            SideEffect {
                minimum.set(2 * side + 1)
                fitted.set(shortLayout)
                tiny.set(tinyLayout)
            }
        } }
        composeRule.runOnIdle {
            val fit = fitted.get().pages.first().segments.first()
            assertTrue(fit.measuredHeightPx >= minimum.get() && !fit.oversized)
            assertEquals(0.dp, tiny.get().marginVertical)
            val overflow = tiny.get().pages.first().segments.single()
            assertTrue(overflow.measuredHeightPx >= minimum.get() && overflow.oversized)
            assertEquals(1, tiny.get().pages[1].startBlockIndex)
        }
    }

    @Test
    fun incompleteDualSeekCommitsAddressedSecondImageOnlyAfterRetry() {
        val image = ReaderBlock.Image("second", ReaderResourceRef.RemoteHttps("https://reader.example/second.png"),
            "Figure ".repeat(90), 100, 1500)
        val doc = document(listOf(ReaderBlock.Paragraph("first", "First side"), image,
            ReaderBlock.Paragraph("tail", "unmeasured line\n".repeat(800))))
        val expected = ReaderDocumentSession(doc, null, ReaderPresentation.DUAL_PAGE).chapterTarget(2)
        assertEquals(1, expected.first)
        val states = mutableStateOf<Map<String, CoverUiState>>(emptyMap())
        val writes = mutableListOf<ReaderLocator>()
        val retries = mutableListOf<String>()
        composeRule.mainClock.autoAdvance = false
        try {
            composeRule.setContent { ReaderTestTheme {
                DeviceConfigurationOverride(DeviceConfigurationOverride.ForcedSize(DpSize(840.dp, 680.dp))) {
                    TestReader(doc, requestedFlow = "dual", imageStates = states.value,
                        onLocatorChanged = { writes += it }, onRetryImage = { retries += it.blockId })
                }
            } }
            composeRule.mainClock.advanceTimeBy(160)
            composeRule.onNodeWithText("First side").assertIsDisplayed()
            composeRule.onNodeWithTag("reader-chapter-progress-slider")
                .performSemanticsAction(SemanticsActions.SetProgress) { it(2f) }
            composeRule.mainClock.advanceTimeBy(64)
            composeRule.runOnIdle {
                assertTrue(writes.isEmpty())
                states.value = mapOf("second" to CoverUiState.Failed(CoverFailureReason.NETWORK, FallbackSpec("image", null)))
            }
            composeRule.mainClock.advanceTimeBy(96)
            composeRule.onNodeWithTag("reader-target-retry").performSemanticsAction(SemanticsActions.OnClick) { it() }
            composeRule.runOnIdle {
                assertEquals(listOf("second"), retries)
                assertTrue(writes.isEmpty())
                states.value = mapOf("second" to CoverUiState.Ready(Bitmap.createBitmap(100, 1500, Bitmap.Config.ARGB_8888)))
            }
            composeRule.mainClock.advanceTimeBy(96)
            composeRule.runOnIdle {
                assertEquals("second", writes.single().blockId)
                assertEquals(expected.second, writes.single().characterOffset)
            }
        } finally {
            composeRule.mainClock.autoAdvance = true
        }
    }

    @Test
    fun adjacentTurnsAreNotAppliedToAnOriginOrPlaceholderAndFailureRetiresOnlyTheTail() {
        val anchor = ReaderReturnAnchorState()
        val session = ReaderDocumentSession(document(listOf(ReaderBlock.Paragraph("first", "origin"),
            ReaderBlock.Paragraph("next", "destination"))), null, ReaderPresentation.PAGED)
        val origin = session.navigateToBlock(0).locator
        val destination = session.navigateToBlock(1).locator
        anchor.commitInternalJump(origin, destination)
        repeat(2) { anchor.ordinaryAdvance() }
        var matched = false
        anchor.beginAdjacent(Any(), true)
        val staleRetry = requireNotNull(anchor.captureAdjacentRetry { matched })
        anchor.navigationFailed()
        staleRetry()
        anchor.navigationMounted(origin)
        assertEquals(origin, anchor.anchor)
        matched = true
        val source = Any()
        anchor.beginAdjacent(source, true, anchor.commands.turn(1))
        anchor.commands.turn(1)
        anchor.commands.turn(-1)
        val retry = requireNotNull(anchor.captureAdjacentRetry { matched })
        anchor.navigationFailed()
        assertEquals(2, anchor.unfinishedTurns)
        assertEquals(origin, anchor.anchor)
        assertEquals(null, anchor.pendingHead)
        assertEquals(null, anchor.adjacentFrom)
        retry()
        assertTrue(anchor.adjacentFrom === source)
        assertEquals(null, anchor.pendingHead)
        assertEquals(0, anchor.unfinishedTurns)
        assertEquals(origin, anchor.anchor)
        val next = anchor.commands.turn(-1)
        anchor.navigationMounted(destination)
        assertEquals(null, anchor.anchor)
        assertEquals(next, anchor.pendingHead)
    }

    @Test
    fun longReplyHeaderIsTraversableButOnlyTheFirstImageAndButtonAreOneCanonicalLanding() {
        val image = ReaderBlock.Image("nested", ReaderResourceRef.RemoteHttps("https://forum.example/nested.png"),
            "Inside reply", 60, 1200)
        val author = "AuthorName ".repeat(80)
        val doc = document(listOf(ReaderBlock.Post("post", "306", authorName = author, floor = 306, replyToPostId = "305",
            blocks = listOf(image))))
        val measured = AtomicReference<ReaderPageLayout>()
        composeRule.setContent { ReaderTestTheme {
            val items = rememberReaderLayoutItems(doc).items
            val viewport = with(LocalDensity.current) { IntSize(320.dp.roundToPx(), 200.dp.roundToPx()) }
            val layout = rememberReaderPageLayout(doc, items, emptyMap(), ReaderSettingsUiState(), viewport, false, true)
            SideEffect { measured.set(layout) }
        } }
        composeRule.runOnIdle {
            val layout = measured.get()
            val window = requireNotNull(layout.window)
            var spread = window.resolve(layout.itemIndexFor(0, 0, includeLeadingDecoration = true), 0)
            assertTrue(!spread.first.hasCanonicalContent)
            val header = StringBuilder()
            var pictures = 0
            while (true) {
                spread.first.segments.forEach { segment ->
                    val item = layout.items[segment.itemIndex]
                    if (item.postHeader) header.append(requireNotNull(item.richText).accessibleText(
                        segment.startCharacterIndex, segment.endCharacterIndex))
                    if (item.block == image) {
                        assertTrue(spread.first.hasCanonicalContent)
                        assertEquals(0, segment.startCodePointOffset)
                        pictures++
                    }
                }
                if (window.atEnd(spread)) break
                val next = requireNotNull(window.adjacent(spread, 1))
                assertEquals(spread.end, next.start)
                assertTrue(next.end > next.start)
                spread = next
            }
            assertTrue(header.toString().startsWith(author))
            assertEquals(1, pictures)
        }
    }

    @Test
    fun chapterMiddleWindowStitchesNativeLinesInBothDirectionsWithoutCountingThePrefix() {
        val text = "𠮷野家に行った。自然な改行を測る。".repeat(200)
        val doc = document((0..69).map { ReaderBlock.Paragraph("p-$it", if (it == 49) text else "Block $it") })
        val measured = AtomicReference<ReaderPageLayout>()
        composeRule.setContent { ReaderTestTheme {
            val items = rememberReaderLayoutItems(doc).items
            val layout = rememberReaderPageLayout(doc, items, emptyMap(), ReaderSettingsUiState(),
                IntSize(800, 680), dual = true, enabled = true)
            SideEffect { measured.set(layout) }
        } }
        composeRule.runOnIdle {
            val layout = measured.get()
            val window = requireNotNull(layout.window)
            val anchor = text.codePointCount(0, text.length) / 2
            val spread = window.resolve(layout.itemIndexFor(49, anchor), anchor)
            assertEquals(null, window.number(spread))
            assertEquals(0, window.count)
            val before = requireNotNull(window.adjacent(spread, -1))
            val after = requireNotNull(window.adjacent(spread, 1))
            assertEquals(spread.start, before.end)
            assertEquals(spread.end, after.start)
            val segments = (before.pages + spread.pages + after.pages).flatMap { it.segments }
            val actual = segments.joinToString("") { segment ->
                requireNotNull(layout.items[segment.itemIndex].richText)
                    .accessibleText(segment.startCharacterIndex, segment.endCharacterIndex)
            }
            val start = text.offsetByCodePoints(0, segments.first().startCodePointOffset)
            assertEquals(text.substring(start, start + actual.length), actual)
            assertTrue(spread.first.startCodePointOffset <= anchor && anchor < after.first.startCodePointOffset)
            window.pin(before, spread)
            assertEquals(spread, window.adjacent(before, 1))
            window.trimMemory()
            val rebuilt = requireNotNull(window.adjacent(spread, -1))
            assertEquals(before.start, rebuilt.start)
            assertEquals(spread.start, rebuilt.end)
            assertEquals(after.end, requireNotNull(window.adjacent(spread, 1)).end)
        }
    }

    @Test
    fun distantSeekRetainsShortLeadingBlockAcrossTrimInSingleAndDualWindows() {
        val doc = document((0..39).map { ReaderBlock.Paragraph("prefix-$it", "Prefix") } + listOf(
            ReaderBlock.Paragraph("b", "B"), ReaderBlock.Paragraph("c", "C"),
            ReaderBlock.Image("d", ReaderResourceRef.RemoteHttps("https://reader.example/d.png"), "D", 100, 4000),
            ReaderBlock.Image("e", ReaderResourceRef.RemoteHttps("https://reader.example/e.png"), "E", 100, 4000),
        ))
        val windows = AtomicReference<List<ReaderPageLayout>>()
        composeRule.setContent { ReaderTestTheme {
            val items = rememberReaderLayoutItems(doc).items
            val single = rememberReaderPageLayout(doc, items, emptyMap(), ReaderSettingsUiState(),
                IntSize(800, 900), dual = false, enabled = true)
            val dual = rememberReaderPageLayout(doc, items, emptyMap(), ReaderSettingsUiState(),
                IntSize(1600, 900), dual = true, enabled = true)
            SideEffect { windows.set(listOf(single, dual)) }
        } }
        composeRule.runOnIdle {
            for (layout in windows.get()) {
                val window = requireNotNull(layout.window)
                val b = layout.itemIndexFor(40, 0)
                val c = layout.itemIndexFor(41, 0)
                assertTrue(window.resolve(b, 0).first.segments.any { it.itemIndex == c })
                val sought = window.resolve(c, 0)
                assertEquals(41, sought.first.startBlockIndex)
                val next = requireNotNull(window.adjacent(sought, 1))
                window.pin(next, sought)
                window.trimMemory()
                window.finish()
                val rebuilt = requireNotNull(window.adjacent(next, -1))
                assertEquals(sought.start, rebuilt.start)
                assertEquals(next.start, rebuilt.end)
                assertEquals(sought.pages.map { it.startBlockIndex }, rebuilt.pages.map { it.startBlockIndex })
            }
        }
    }

    @Test
    fun dualMountWaitsForExplicitImageNotReadableNeighbourAndPaintCannotMoveTheSpread() {
        val art = ReaderBlock.Image("art", ReaderResourceRef.RemoteHttps("https://reader.example/dual.png"),
            "Dual artwork", 100, 800)
        val doc = document(listOf(ReaderBlock.Paragraph("first", "Measured neighbour"), art))
        val origin = ReaderDocumentSession(doc, null, ReaderPresentation.DUAL_PAGE).navigateToBlock(1).locator
        val images = mutableStateOf<Map<String, CoverUiState>>(emptyMap())
        val observed = mutableListOf<ReaderLocator>()
        val writes = mutableListOf<ReaderLocator>()
        composeRule.setContent { ReaderTestTheme {
            DeviceConfigurationOverride(DeviceConfigurationOverride.ForcedSize(DpSize(840.dp, 680.dp))) {
                TestReader(doc, requestedFlow = "dual", restoredLocator = origin, imageStates = images.value,
                    onMountedLocator = { locator, _ -> observed += locator }, onLocatorChanged = { writes += it })
            }
        } }
        val entry = composeRule.onNodeWithContentDescription("全屏查看插图 1")
        val slot = entry.assertHeightIsAtLeast(48.dp).fetchSemanticsNode().boundsInRoot
        composeRule.runOnIdle {
            assertTrue(observed.isEmpty())
            images.value = mapOf("art" to CoverUiState.Ready(Bitmap.createBitmap(420, 60, Bitmap.Config.ARGB_8888)))
        }
        composeRule.waitUntil { observed.isNotEmpty() }
        assertEquals(slot, entry.fetchSemanticsNode().boundsInRoot)
        composeRule.onNodeWithText("Measured neighbour").assertIsDisplayed()
        composeRule.runOnIdle {
            assertEquals(origin.bookmarkPositionKey(), observed.single().bookmarkPositionKey())
            assertTrue(writes.isEmpty())
        }
    }

    @Test
    fun segmentedFixedAppendKeepsCanonicalLocatorAndDisplaysCrossSpineDualPair() {
        val identity = DocumentIdentity(BookIdentity.Local("00000000-0000-4000-8000-000000000001"), "epub:0:fixed", "fixed-revision")
        val reference = ReaderResourceRef.Local("00000000-0000-4000-8000-000000000001", "00000000-0000-4000-8000-000000000002", "image/png", "a".repeat(64))
        val first = ReaderBlock.Image("image:0:0", reference, "Fixed page one", 240, 240, "page:0:0")
        val second = ReaderBlock.Image("image:1:0", reference, "Fixed page two", 240, 240, "page:1:0")
        val initial = ReaderDocument(identity, "Fixed sequence", listOf(first), presentation = ReaderDocumentPresentation.FIXED_IMAGE)
        val pair = initial.copy(blocks = listOf(first, second))
        val current = mutableStateOf(initial)
        val origin = ReaderDocumentSession(initial, null, ReaderPresentation.DUAL_PAGE).capture()
        val captured = AtomicReference<ReaderLocator>()
        val navigation = AtomicInteger()
        val bitmap = Bitmap.createBitmap(240, 240, Bitmap.Config.ARGB_8888).apply { eraseColor(android.graphics.Color.BLUE) }
        composeRule.setContent { ReaderTestTheme {
            DeviceConfigurationOverride(DeviceConfigurationOverride.ForcedSize(DpSize(840.dp, 680.dp))) {
                TestReader(current.value, requestedFlow = "dual", restoredLocator = origin,
                    imageStates = mapOf(first.blockId to CoverUiState.Ready(bitmap), second.blockId to CoverUiState.Ready(bitmap)),
                    segmentedContent = true, chapterContentComplete = false,
                    onToggleBookmark = captured::set,
                    adjacentNavigation = ReaderAdjacentNavigation(false, true) { _, _ -> navigation.incrementAndGet() },
                    onMountedLocator = { _, _ -> if (current.value.blocks.size == 1) current.value = pair })
            }
        } }
        composeRule.onNodeWithContentDescription("Fixed page one").assertIsDisplayed()
        composeRule.onNodeWithContentDescription("Fixed page two").assertIsDisplayed()
        composeRule.onNodeWithContentDescription("添加书签").performClick()
        assertEquals(identity, captured.get().document)
        assertEquals("image:0:0", captured.get().blockId)
        assertEquals(0, navigation.get())
    }

    @Test
    fun boundedScrollIdentityFollowsViewportPreviewCancellationAndRestoredWindowWithoutGlobalProgress() {
        val initial = document((0..8).map { ReaderBlock.Paragraph("segment-$it", "第${it}段正文。".repeat(220)) })
        val current = mutableStateOf(initial)
        val restored = mutableStateOf<ReaderLocator?>(null)
        val restoration = mutableStateOf(0L)
        val known = mutableStateOf(true)
        val committed = AtomicReference<ReaderLocator>()
        val writes = AtomicInteger()
        fun label(locator: ReaderLocator) = "目录 ${locator.blockId}"
        composeRule.setContent { ReaderTestTheme {
            TestReader(current.value, requestedFlow = "scroll", restoredLocator = restored.value,
                restorationGeneration = restoration.value, chapterContentComplete = false, segmentedContent = true,
                contentPositionLabel = { locator -> if (known.value) label(locator) else null },
                onLocatorChanged = { committed.set(it); writes.incrementAndGet() })
        } }
        fun identity() = composeRule.onNodeWithTag("reader-reading-info").fetchSemanticsNode()
            .config[SemanticsProperties.StateDescription]
        fun assertChromeIdentity(expected: String) {
            val label = composeRule.onNode(
                hasText(expected) and hasAnyAncestor(hasTestTag("reader-bottom-chrome")),
                useUnmergedTree = true,
            )
            // This fixture uses STANDARD: reader-page-progress belongs only to EINK page controls.
            // Wait for the actual bounded label, then prove both visible chrome and slider identity.
            composeRule.waitUntil(5_000) { label.isDisplayed() }
            label.assertIsDisplayed()
            composeRule.onNodeWithTag("reader-chapter-progress-slider").assert(
                SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, expected))
        }
        composeRule.waitUntil(5_000) { identity() == "目录 segment-0" }
        val body = composeRule.onNodeWithTag("reader-document-scroll")
        body.performScrollToIndex(2)
        composeRule.waitUntil(5_000) { committed.get()?.blockId != null && committed.get().blockId != "segment-0" }
        val origin = committed.get()
        assertEquals(label(origin), identity())
        assertChromeIdentity(label(origin))
        val originViewport = body.fetchSemanticsNode().config[SemanticsProperties.VerticalScrollAxisRange].value()
        composeRule.runOnIdle { writes.set(0) }
        val slider = composeRule.onNodeWithTag("reader-chapter-progress-slider")
        slider.performTouchInput {
            down(Offset(width * 0.3f, centerY))
            moveTo(Offset(width * 0.85f, centerY))
        }
        composeRule.waitUntil(5_000) { identity().startsWith("目录 segment-") && identity() != label(origin) }
        assertChromeIdentity(identity())
        assertEquals(0, writes.get())
        pressBack()
        slider.performTouchInput { cancel() }
        composeRule.waitForIdle()
        assertEquals(label(origin), identity())
        assertChromeIdentity(label(origin))
        assertEquals(originViewport, body.fetchSemanticsNode().config[SemanticsProperties.VerticalScrollAxisRange].value(), 0f)
        assertEquals(0, writes.get())

        val next = initial.copy(blocks = (9..14).map { ReaderBlock.Paragraph("segment-$it", "第${it}段正文。".repeat(220)) })
        val target = ReaderDocumentSession(next, null, ReaderPresentation.SCROLL).navigateToBlock(2).locator
        composeRule.runOnIdle { current.value = next; restored.value = target; restoration.value++ }
        composeRule.waitUntil(5_000) { identity() == label(target) }
        assertChromeIdentity(label(target))
        assertEquals(0, writes.get())
        composeRule.runOnIdle { known.value = false }
        composeRule.onNodeWithTag("reader-reading-info").assert(
            SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, "当前位置未确认"))
        assertChromeIdentity("当前位置未确认")
        composeRule.onNodeWithTag("reader-content-surface").assertIsDisplayed()
        assertEquals(0, writes.get())
    }

    @Test
    fun evictedFixedPrefixRemainsPreviousPagedAndScrollTargetWhileDualKeepsCrossSpinePair() {
        val identity = DocumentIdentity(BookIdentity.Local("00000000-0000-4000-8000-000000000001"), "epub:0:fixed", "fixed-revision")
        val reference = ReaderResourceRef.Local("00000000-0000-4000-8000-000000000001", "00000000-0000-4000-8000-000000000002", "image/png", "a".repeat(64))
        val images = (1..3).map { index -> ReaderBlock.Image("image:$index:0", reference, "Window page $index", 240, 240, "page:$index:0") }
        val document = ReaderDocument(identity, "Evicted fixed window", images, presentation = ReaderDocumentPresentation.FIXED_IMAGE)
        val origin = ReaderDocumentSession(document, null, ReaderPresentation.PAGED).navigateToBlock(1).locator
        val prefix = ReaderDocumentSession(document, null, ReaderPresentation.PAGED).navigateToBlock(0).locator
        val restored = mutableStateOf(origin)
        val leadingSkip = mutableStateOf(1)
        val prefixTarget = ReaderNavigationTarget(identity.contentId, "Excluded prefix page", fragment = "page:1:0")
        val selected = AtomicReference<ReaderNavigationTarget>()
        val reprojected = AtomicReference<ReaderLocator>()
        val committed = AtomicReference<ReaderLocator>()
        val mounted = AtomicReference<ReaderLocator>()
        val flow = mutableStateOf("paged")
        val restoration = mutableStateOf(0L)
        val captured = AtomicReference<ReaderLocator>()
        val adjacent = AtomicInteger()
        val bitmap = Bitmap.createBitmap(240, 240, Bitmap.Config.ARGB_8888).apply { eraseColor(android.graphics.Color.BLUE) }
        composeRule.setContent { ReaderTestTheme {
            DeviceConfigurationOverride(DeviceConfigurationOverride.ForcedSize(DpSize(840.dp, 680.dp))) {
                TestReader(document, requestedFlow = flow.value, restoredLocator = restored.value,
                    restorationGeneration = restoration.value,
                    imageStates = images.associate { it.blockId to CoverUiState.Ready(bitmap) },
                    segmentedContent = true, chapterContentComplete = false, dualPageLeadingSkip = leadingSkip.value,
                    navigationTargets = listOf(prefixTarget), onSelectContent = selected::set,
                    onLocatorChanged = committed::set, onMountedLocator = { locator, _ -> mounted.set(locator) },
                    onToggleBookmark = captured::set, onSelectBookmark = reprojected::set,
                    adjacentNavigation = ReaderAdjacentNavigation(true, true) { _, _ -> adjacent.incrementAndGet() })
            }
        } }
        for (presentation in listOf("paged", "scroll", "dual")) {
            composeRule.runOnIdle { flow.value = presentation; restoration.value++ }
            composeRule.onNodeWithContentDescription("Window page 2").assertIsDisplayed()
            if (presentation == "dual") {
                composeRule.onNodeWithContentDescription("Window page 3").assertIsDisplayed()
                composeRule.onNodeWithContentDescription("Window page 1").assertDoesNotExist()
            } else {
                val content = composeRule.onNodeWithTag("reader-content-surface")
                if (presentation == "paged") {
                    composeRule.runOnIdle { committed.set(null) }
                    content.performTouchInput {
                        down(Offset(width * 0.1f, centerY))
                        moveTo(Offset(width * 0.9f, centerY))
                    }
                    // Keep the pointer down across a composed frame: drawing the adjacent page
                    // must not cancel its own drag or write progress before release.
                    composeRule.onNodeWithContentDescription("Window page 1").assertIsDisplayed()
                    composeRule.runOnIdle { assertEquals(null, committed.get()) }
                    content.performTouchInput { up() }
                } else {
                    // Start inside the scroll body, not under the overlapping top chrome.
                    content.performTouchInput { swipeDown(startY = height * 0.3f, endY = height * 0.75f) }
                }
                composeRule.waitForIdle()
                composeRule.onNodeWithContentDescription("Window page 1").assertIsDisplayed()
                composeRule.onNodeWithContentDescription("添加书签").performClick()
                composeRule.runOnIdle { assertEquals("image:1:0", captured.get().blockId) }
                if (presentation == "paged") {
                    for (sheet in listOf("目录", "设置")) for (released in listOf(false, true)) {
                        composeRule.runOnIdle { committed.set(null) }
                        content.performTouchInput {
                            down(Offset(width * 0.9f, centerY))
                            moveTo(Offset(width * 0.1f, centerY))
                        }
                        composeRule.onNodeWithContentDescription("Window page 2").assertIsDisplayed()
                        try {
                            if (released) {
                                composeRule.mainClock.autoAdvance = false
                                content.performTouchInput { up() }
                                composeRule.mainClock.advanceTimeByFrame()
                                composeRule.runOnIdle { assertEquals(origin.blockId, committed.get().blockId) }
                            }
                            // Accessibility/keyboard activation interrupts the still-held pointer;
                            // a second injected touch click would reuse pointer 0's active gesture.
                            composeRule.onNodeWithTag("reader-bottom-action-$sheet")
                                .performSemanticsAction(SemanticsActions.OnClick) { assertTrue(it()) }
                            if (!released) content.performTouchInput { up() }
                        } finally {
                            composeRule.mainClock.autoAdvance = true
                        }
                        composeRule.waitForIdle()
                        pressBack()
                        composeRule.waitForIdle()
                        val landed = if (released) origin else prefix
                        composeRule.onNodeWithContentDescription(if (released) "Window page 2" else "Window page 1").assertIsDisplayed()
                        composeRule.onNodeWithContentDescription(if (released) "Window page 1" else "Window page 2").assertDoesNotExist()
                        val restingColumn = composeRule.onNodeWithTag("reader-page-column-0").fetchSemanticsNode()
                        assertEquals("Dismissed $sheet must not retain a drag offset (released=$released)",
                            content.fetchSemanticsNode().boundsInRoot, restingColumn.boundsInRoot)
                        composeRule.runOnIdle { assertEquals(if (released) origin.blockId else null, committed.get()?.blockId) }
                        composeRule.onNodeWithContentDescription("添加书签").performClick()
                        composeRule.runOnIdle { assertEquals(landed.blockId, captured.get().blockId) }
                        if (released) {
                            content.performTouchInput { click(Offset(width * 0.15f, centerY)) }
                            composeRule.onNodeWithContentDescription("Window page 1").assertIsDisplayed()
                        }
                    }
                }
            }
            composeRule.runOnIdle { assertEquals(0, adjacent.get()) }
        }
        composeRule.runOnIdle { committed.set(null); mounted.set(null) }
        composeRule.onNodeWithText("目录").performClick()
        composeRule.onNodeWithText(prefixTarget.title).performClick()
        composeRule.runOnIdle {
            assertEquals(prefixTarget, selected.get())
            assertEquals(null, committed.get())
        }
        // Host loading may be asynchronous: the origin remains visible and no hidden target commits.
        composeRule.onNodeWithContentDescription("Window page 2").assertIsDisplayed()
        composeRule.onNodeWithContentDescription("Window page 1").assertDoesNotExist()
        composeRule.runOnIdle {
            leadingSkip.value = 0
            restored.value = prefix
            restoration.value++
        }
        composeRule.onNodeWithContentDescription("Window page 1").assertIsDisplayed()
        composeRule.waitUntil(5_000) { mounted.get()?.blockId == prefix.blockId }
        composeRule.onNodeWithContentDescription("添加书签").performClick()
        composeRule.runOnIdle { assertEquals(prefix.blockId, captured.get().blockId) }

        // A prefix locator retained by PAGED cannot become a different visible page on switching to DUAL.
        composeRule.runOnIdle { flow.value = "paged"; leadingSkip.value = 1; reprojected.set(null) }
        composeRule.onNodeWithContentDescription("Window page 1").assertIsDisplayed()
        composeRule.runOnIdle { flow.value = "dual" }
        composeRule.onNodeWithContentDescription("Window page 1").assertIsDisplayed()
        composeRule.waitUntil(5_000) { reprojected.get()?.blockId == prefix.blockId }
        composeRule.onNodeWithContentDescription("添加书签").performClick()
        composeRule.runOnIdle { assertEquals(prefix.blockId, captured.get().blockId); leadingSkip.value = 0 }

        // The same owner reset is requested for an explicitly restored prefix locator.
        composeRule.runOnIdle { leadingSkip.value = 1; restoration.value++; reprojected.set(null) }
        composeRule.onNodeWithContentDescription("Window page 1").assertIsDisplayed()
        composeRule.waitUntil(5_000) { reprojected.get()?.blockId == prefix.blockId }
        composeRule.runOnIdle { leadingSkip.value = 0 }
    }


    @Test
    fun unloadedSameCanonicalDirectoryFragmentRequestsHostSelection() {
        val document = ReaderDocument(DocumentIdentity(BookIdentity.Remote("org.tsuyomi.fixture", "lazy"), "canonical", "r1"),
            "Loaded window", listOf(ReaderBlock.Paragraph("opening", "Retained readable origin")))
        val selected = AtomicReference<ReaderNavigationTarget>()
        val unloaded = ReaderNavigationTarget("canonical", "Unloaded later page", fragment = "page:4:0")
        composeRule.setContent { ReaderTestTheme {
            TestReader(document, navigationTargets = listOf(unloaded), onSelectContent = selected::set)
        } }
        composeRule.onNodeWithText("目录").performClick()
        composeRule.onNodeWithText("Unloaded later page").performClick()
        composeRule.runOnIdle { assertEquals(unloaded, selected.get()) }
    }


    @Test
    fun visibleIllustrationLetterboxAndLoadingSlotPageAtUpButOldImageTapCannotCrossOwners() {
        val image = ReaderBlock.Image("wide-slot", ReaderResourceRef.RemoteHttps("https://reader.example/square.png"),
            "Square art", 200, 200)
        val mixed = ReaderDocument(DocumentIdentity(BookIdentity.Remote("org.tsuyomi.fixture", "gallery-book"), "chapter", "r1"),
            "A mixed chapter", listOf(image, ReaderBlock.Paragraph("text", "Body after picture. ".repeat(400))))
        val states = mutableStateOf<Map<String, CoverUiState>>(mapOf(image.blockId to
            CoverUiState.Ready(Bitmap.createBitmap(200, 200, Bitmap.Config.ARGB_8888))))
        val generation = mutableStateOf(0L)
        val writes = mutableListOf<ReaderLocator>()
        composeRule.setContent { ReaderTestTheme {
            DeviceConfigurationOverride(DeviceConfigurationOverride.ForcedSize(DpSize(840.dp, 680.dp))) {
                TestReader(mixed, imageStates = states.value, restorationGeneration = generation.value,
                    onLocatorChanged = { writes += it })
            }
        } }
        val canvas = composeRule.onNodeWithTag("reader-content-surface")
        val picture = composeRule.onNodeWithContentDescription("Square art")
        val bounds = picture.fetchSemanticsNode().boundsInRoot
        assertTrue(bounds.width > bounds.height)
        composeRule.mainClock.autoAdvance = false
        try {
            picture.performTouchInput { click(Offset(width - 2f, centerY)) }
            composeRule.runOnIdle { assertEquals("text", writes.single().blockId); generation.value++ }
            composeRule.mainClock.advanceTimeBy(400)
            picture.performTouchInput { down(Offset(width * 0.75f, centerY)) }
            composeRule.runOnIdle { generation.value++ }
            composeRule.mainClock.advanceTimeBy(400)
            canvas.performTouchInput { up() }
            composeRule.runOnIdle { assertEquals(1, writes.size); states.value = emptyMap() }
            composeRule.mainClock.advanceTimeByFrame()
            canvas.performTouchInput { click(Offset(width * 0.75f, centerY)) }
            composeRule.runOnIdle { assertEquals(2, writes.size) }
        } finally {
            composeRule.mainClock.autoAdvance = true
        }
        composeRule.onNodeWithTag("reader-illustration-gallery").assertDoesNotExist()
    }

    @Test
    fun illustrationAndReplyAtUpDoNotArbitrateAcrossPresses() {
        val image = ReaderBlock.Image("e7", ReaderResourceRef.RemoteHttps("https://reader.example/e7.png"),
            "Artwork", 100, 400)
        val post = ReaderBlock.Post("post", "102", authorName = "Author", floor = 2, replyToPostId = "101",
            blocks = listOf(ReaderBlock.Paragraph("prose", "Body")))
        val doc = ReaderDocument(DocumentIdentity(BookIdentity.Remote("org.tsuyomi.fixture", "e7"), "chapter"),
            "E7", listOf(image, post))
        val generation = mutableStateOf(0L)
        val onlyReply = mutableStateOf(false)
        val bitmap = mutableStateOf(Bitmap.createBitmap(100, 400, Bitmap.Config.ARGB_8888))
        val events = mutableListOf<String>()
        composeRule.setContent { ReaderTestTheme(environment(DisplayProfile.STANDARD).copy(motionPolicy = MotionPolicy.INSTANT)) {
            DeviceConfigurationOverride(DeviceConfigurationOverride.ForcedSize(DpSize(420.dp, 720.dp))) {
                TestReader(if (onlyReply.value) doc.copy(blocks = listOf(post)) else doc,
                    restorationGeneration = generation.value, imageStates = mapOf("e7" to CoverUiState.Ready(bitmap.value)),
                    onLocatorChanged = { events += "turn:${it.blockId}" }, onSelectPost = { events += "reply:$it" })
            }
        } }
        val picture = composeRule.onNodeWithContentDescription("Artwork")
        val reply = composeRule.onNodeWithText("回复 101")
        picture.performTouchInput { click(center) }
        composeRule.onNodeWithTag("reader-top-chrome").assertDoesNotExist()
        repeat(8) { repetition ->
            val arm = repetition % 4
            composeRule.runOnIdle { generation.value++; onlyReply.value = arm == 3; events.clear() }
            composeRule.waitForIdle()
            composeRule.mainClock.autoAdvance = false
            try {
                if (arm != 3) {
                    // The explicit reference in the next header lies in this same physical strip.
                    picture.assertHasNoClickAction().performTouchInput { click(Offset(width * 0.85f, 24.dp.toPx())) }
                    composeRule.runOnIdle {
                        assertEquals(listOf("turn:102"), events)
                        if (arm == 1) bitmap.value = Bitmap.createBitmap(100, 400, Bitmap.Config.ARGB_8888)
                    }
                    composeRule.mainClock.advanceTimeBy(64)
                }
                if (arm >= 2) {
                    reply.assertHasClickAction().performTouchInput { click(center) }
                }
                composeRule.mainClock.advanceTimeBy(400)
                composeRule.runOnIdle {
                    assertEquals(when (arm) {
                        2 -> listOf("turn:102", "reply:101")
                        3 -> listOf("reply:101")
                        else -> listOf("turn:102")
                    }, events)
                }
            } finally {
                composeRule.mainClock.autoAdvance = true
            }
        }
    }

    @Test
    fun blockedImageTapQueuesReleasedSwipesButNotCancellationAndFailureDropsFollowers() {
        val images = (0..3).map { ReaderBlock.Image("page-$it",
            ReaderResourceRef.RemoteHttps("https://reader.example/$it.png"), "Art $it", 100, 400) }
        val doc = ReaderDocument(DocumentIdentity(BookIdentity.Remote("org.tsuyomi.fixture", "swipes"), "chapter"),
            "Image chapter", images)
        val ready = CoverUiState.Ready(Bitmap.createBitmap(100, 400, Bitmap.Config.ARGB_8888))
        val states = mutableStateOf<Map<String, CoverUiState>>(mapOf("page-0" to ready, "page-2" to ready))
        val writes = mutableListOf<ReaderLocator>()
        composeRule.setContent { ReaderTestTheme {
            TestReader(doc, imageStates = states.value, onLocatorChanged = { writes += it })
        } }
        val canvas = composeRule.onNodeWithTag("reader-content-surface")
        canvas.performTouchInput {
            click(Offset(width * 0.85f, centerY))
            down(Offset(width * 0.8f, centerY))
            moveTo(Offset(width * 0.2f, centerY))
            cancel()
            swipeLeft()
            down(Offset(width * 0.2f, centerY))
            moveTo(Offset(width * 0.8f, centerY))
            up()
        }
        composeRule.onNodeWithContentDescription("Art 0").assertIsDisplayed()
        composeRule.runOnIdle { assertTrue(writes.isEmpty()); states.value += "page-1" to ready }
        composeRule.waitUntil { writes.size == 3 }
        composeRule.onNodeWithContentDescription("Art 1").assertIsDisplayed()
        composeRule.runOnIdle { assertEquals(listOf("page-1", "page-2", "page-1"), writes.map { it.blockId }) }
        canvas.performTouchInput {
            click(Offset(width * 0.85f, centerY))
            click(Offset(width * 0.85f, centerY))
            down(Offset(width * 0.2f, centerY))
            moveTo(Offset(width * 0.8f, centerY))
            up()
        }
        composeRule.runOnIdle { states.value += "page-3" to CoverUiState.Failed(CoverFailureReason.NETWORK, FallbackSpec("Art 3", null)) }
        composeRule.onNodeWithContentDescription("Art 2").assertIsDisplayed()
        composeRule.onNodeWithText("另有 1 次操作未执行").assertIsDisplayed()
        composeRule.runOnIdle {
            assertEquals(listOf("page-1", "page-2", "page-1", "page-2"), writes.map { it.blockId })
            assertEquals(2, ReaderDocumentSession(doc, writes.last(), ReaderPresentation.PAGED).position.blockIndex)
        }
    }

    @Test
    fun imageStopHoldsOriginUntilReadyThenDrainsOrderedTurnsAndRetryDoesNotReplayDependents() {
        val images = (0..3).map { ReaderBlock.Image("page-$it", ReaderResourceRef.RemoteHttps("https://reader.example/$it.png"),
            "Art $it", 100, 400) }
        val doc = ReaderDocument(DocumentIdentity(BookIdentity.Remote("org.tsuyomi.fixture", "ordered"), "chapter"),
            "Image chapter", images)
        val ready = CoverUiState.Ready(Bitmap.createBitmap(100, 400, Bitmap.Config.ARGB_8888))
        val states = mutableStateOf<Map<String, CoverUiState>>(mapOf("page-0" to ready, "page-2" to ready))
        val writes = mutableListOf<ReaderLocator>()
        val retries = mutableListOf<String>()
        composeRule.setContent { ReaderTestTheme {
            TestReader(doc, imageStates = states.value, onLocatorChanged = { writes += it },
                onRetryImage = { retries += it.blockId })
        } }
        val canvas = composeRule.onNodeWithTag("reader-content-surface")
        canvas.performTouchInput {
            doubleClick(Offset(width * 0.85f, centerY))
            click(Offset(width * 0.15f, centerY))
        }
        composeRule.onNodeWithContentDescription("Art 0").assertIsDisplayed()
        composeRule.runOnIdle { assertTrue(writes.isEmpty()); states.value += "page-1" to ready }
        composeRule.waitUntil { writes.size == 3 }
        composeRule.onNodeWithContentDescription("Art 1").assertIsDisplayed()
        composeRule.runOnIdle { assertEquals(listOf("page-1", "page-2", "page-1"), writes.map { it.blockId }) }
        val slider = composeRule.onNodeWithTag("reader-chapter-progress-slider")
        slider.performTouchInput { click(Offset(width - 1f, centerY)) }
        canvas.performTouchInput { click(Offset(width * 0.15f, centerY)) }
        composeRule.runOnIdle { states.value += "page-3" to CoverUiState.Failed(CoverFailureReason.NETWORK, FallbackSpec("Art 3", null)) }
        composeRule.onNodeWithContentDescription("Art 1").assertIsDisplayed()
        composeRule.onNodeWithText("另有 1 次操作未执行").assertIsDisplayed()
        composeRule.onNodeWithTag("reader-target-retry").performClick()
        composeRule.runOnIdle {
            assertEquals(3, writes.size)
            assertEquals(listOf("page-3"), retries)
            states.value += "page-3" to ready
        }
        composeRule.waitUntil { writes.size == 4 }
        composeRule.onNodeWithContentDescription("Art 3").assertIsDisplayed()
        composeRule.runOnIdle {
            assertEquals("page-3", writes.last().blockId)
            val restored = ReaderDocumentSession(doc, writes.last(), ReaderPresentation.PAGED)
            assertEquals(3, restored.position.blockIndex)
        }
    }

    @Test
    fun seekReleaseWaitsForPixelsAndBackInvalidatesTheWholeDependentSequence() {
        val art = (0..4).map { ReaderBlock.Image("art-$it", ReaderResourceRef.RemoteHttps("https://reader.example/$it.png"),
            "Frame $it", 100, 1200) }
        val doc = ReaderDocument(DocumentIdentity(BookIdentity.Remote("org.tsuyomi.fixture", "barrier"), "image-run"),
            "Ordered images", art)
        val ready = CoverUiState.Ready(Bitmap.createBitmap(100, 1200, Bitmap.Config.ARGB_8888))
        val states = mutableStateOf(mapOf("art-0" to ready, "art-3" to ready))
        val writes = mutableListOf<String?>()
        val requests = mutableSetOf<String>()
        composeRule.setContent { ReaderTestTheme {
            TestReader(doc, imageStates = states.value, onLocatorChanged = { writes += it.blockId },
                onImageVisible = { requests += it.blockId })
        } }
        val slider = composeRule.onNodeWithTag("reader-chapter-progress-slider")
        val canvas = composeRule.onNodeWithTag("reader-content-surface")
        fun releaseAtEnd() {
            slider.performTouchInput { click(Offset(width - 1f, centerY)) }
            canvas.performKeyInput { keyDown(Key.PageUp); keyUp(Key.PageUp) }
            composeRule.onNodeWithContentDescription("Frame 0").assertIsDisplayed()
            composeRule.runOnIdle { assertTrue("art-4" in requests); assertTrue(writes.isEmpty()) }
        }
        releaseAtEnd()
        pressBack()
        composeRule.runOnIdle { states.value += "art-4" to ready }
        composeRule.onNodeWithContentDescription("Frame 0").assertIsDisplayed()
        composeRule.runOnIdle { states.value -= "art-4" }
        releaseAtEnd()
        composeRule.runOnIdle { states.value += "art-4" to ready }
        composeRule.waitUntil { writes.size == 2 }
        composeRule.onNodeWithContentDescription("Frame 3").assertIsDisplayed()
        composeRule.runOnIdle { assertEquals(listOf("art-4", "art-3"), writes) }
    }

    @Test
    fun mixedRemoteGalleryUsesMeasuredPagedAndDualImagesWithoutReadingNavigation() {
        val images = (1..3).map { index -> ReaderBlock.Image("gallery-$index",
            ReaderResourceRef.RemoteHttps("https://reader.example/$index.png"), "Illustration $index", 240, 240) }
        val document = ReaderDocument(DocumentIdentity(BookIdentity.Remote("org.tsuyomi.fixture", "gallery-book"), "chapter", "r1"),
            "Mixed illustration chapter", listOf(ReaderBlock.Paragraph("intro", "Readable mixed prose")) + images)
        val origin = ReaderDocumentSession(document, null, ReaderPresentation.PAGED).navigateToBlock(2).locator
        val flow = mutableStateOf("paged")
        val restoration = mutableStateOf(0L)
        val writes = AtomicInteger()
        val chapters = AtomicInteger()
        val captured = AtomicReference<ReaderLocator>()
        val bitmap = Bitmap.createBitmap(240, 240, Bitmap.Config.ARGB_8888).apply { eraseColor(android.graphics.Color.BLUE) }
        val states = images.associate { it.blockId to CoverUiState.Ready(bitmap) }
        composeRule.setContent { ReaderTestTheme {
            DeviceConfigurationOverride(DeviceConfigurationOverride.ForcedSize(DpSize(840.dp, 680.dp))) {
                TestReader(document, requestedFlow = flow.value, restoredLocator = origin,
                    restorationGeneration = restoration.value, imageStates = states,
                    onLocatorChanged = { writes.incrementAndGet() }, onToggleBookmark = captured::set,
                    adjacentNavigation = ReaderAdjacentNavigation(true, true) { _, _ -> chapters.incrementAndGet() })
            }
        } }
        for (presentation in listOf("paged", "dual")) {
            composeRule.runOnIdle { flow.value = presentation }
            composeRule.onNodeWithContentDescription("Illustration 2").assertIsDisplayed()
            composeRule.onNodeWithContentDescription("添加书签").performClick()
            if (presentation == "paged") {
                val bounds = composeRule.onNodeWithContentDescription("Illustration 2").fetchSemanticsNode().boundsInRoot
                assertTrue("Square fitted bitmap must leave measured side letterboxing", bounds.width > bounds.height)
                composeRule.onNodeWithContentDescription("Illustration 2").performTouchInput {
                    longClick(center)
                }
                composeRule.onNodeWithTag("reader-illustration-gallery").assertDoesNotExist()
            }
            val before = captured.get().bookmarkPositionKey()
            val beforeWrites = writes.get()
            val fullscreen = composeRule.onNodeWithContentDescription("全屏查看插图 2")
                .assertHasClickAction().assertWidthIsAtLeast(48.dp).assertHeightIsAtLeast(48.dp)
            val illustration = composeRule.onNodeWithContentDescription("Illustration 2").assertHasNoClickAction()
            val controlBounds = fullscreen.fetchSemanticsNode().boundsInRoot
            assertTrue(controlBounds.top >= illustration.fetchSemanticsNode().boundsInRoot.bottom)
            // The full-height illustration puts its button behind the expanded command bar.
            // A long press must not dismiss that overlay. Expose the real hit target by tapping
            // the canvas, without changing the measured page or invoking a semantics shortcut.
            val canvas = composeRule.onNodeWithTag("reader-content-surface")
            val commands = composeRule.onNodeWithTag("reader-bottom-chrome")
            commands.assertIsDisplayed()
            canvas.performTouchInput { click(center) }
            commands.assertDoesNotExist()
            assertEquals(controlBounds, fullscreen.assertIsDisplayed().fetchSemanticsNode().boundsInRoot)
            fullscreen.performClick()
            composeRule.onNodeWithText("插图 2 / 3").assertIsDisplayed()
            // Same-document locator/restoration work is not document-content replacement.
            composeRule.runOnIdle { restoration.value += 1L }
            composeRule.onNodeWithText("插图 2 / 3").assertIsDisplayed()
            composeRule.onNodeWithText("下一张").performClick()
            composeRule.onNodeWithText("插图 3 / 3").assertIsDisplayed()
            composeRule.onNodeWithText("上一张").performClick()
            composeRule.onNodeWithText("放大图片").performClick()
            composeRule.onNodeWithTag("reader-gallery-image").assert(
                SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, "缩放 125%"))
            // A zoomed horizontal gesture pans; it cannot select another image or turn Reader pages.
            composeRule.onNodeWithTag("reader-gallery-image").performTouchInput { swipeLeft() }
            composeRule.onNodeWithText("插图 2 / 3").assertIsDisplayed()
            composeRule.onNodeWithText("还原图片").performClick()
            composeRule.onNodeWithTag("reader-gallery-image").assert(
                SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, "缩放 100%"))
            composeRule.onNodeWithTag("reader-gallery-image").performKeyInput {
                keyDown(Key.DirectionLeft); keyUp(Key.DirectionLeft)
            }
            composeRule.onNodeWithText("插图 1 / 3").assertIsDisplayed()
            pressBack()
            composeRule.onNodeWithTag("reader-illustration-gallery").assertDoesNotExist()
            composeRule.onNodeWithContentDescription("Illustration 2").assertIsDisplayed()
            canvas.performTouchInput { click(center) }
            commands.assertIsDisplayed()
            composeRule.onNodeWithContentDescription("添加书签").performClick()
            composeRule.runOnIdle {
                assertEquals(before, captured.get().bookmarkPositionKey())
                assertEquals(beforeWrites, writes.get())
                assertEquals(0, chapters.get())
            }
            composeRule.onNodeWithTag("reader-content-surface").performTouchInput { click(center) }
            composeRule.waitUntil(timeoutMillis = 5_000) {
                composeRule.onAllNodesWithTag("reader-top-chrome").fetchSemanticsNodes().isEmpty()
            }
            composeRule.onNodeWithTag("reader-top-chrome").assertDoesNotExist()
            composeRule.onNodeWithTag("reader-content-surface").performTouchInput { click(center) }
            composeRule.waitUntil(timeoutMillis = 5_000) { composeRule.onNodeWithTag("reader-top-chrome").isDisplayed() }
            composeRule.onNodeWithTag("reader-top-chrome").assertIsDisplayed()
            composeRule.onNodeWithTag("reader-illustration-gallery").assertDoesNotExist()
        }
    }

    @Test
    fun pagedGalleryLateImageReflowPreservesNonzeroAnchorAndRetainsLearnedGeometry() {
        val opening = ReaderBlock.Image("reflow-opening", ReaderResourceRef.RemoteHttps("https://reader.example/opening.png"),
            "Opening illustration", 240, 40)
        val separator = ReaderBlock.Image("reflow-separator", ReaderResourceRef.RemoteHttps("https://reader.example/separator.png"),
            "Full-page illustration", 240, 1600)
        val late = ReaderBlock.Image("reflow-late", ReaderResourceRef.RemoteHttps("https://reader.example/late.png"),
            "Late tall illustration")
        val document = ReaderDocument(DocumentIdentity(BookIdentity.Remote("org.tsuyomi.fixture", "gallery-reflow"), "chapter", "r1"),
            "Late illustration geometry", listOf(ReaderBlock.Paragraph("intro", "Before gallery"), opening,
                ReaderBlock.Paragraph("exact-anchor", "Prefix 😀 canonical anchor."), separator, late,
                ReaderBlock.Paragraph("trailing", "Measured trailing prose.")))
        val session = ReaderDocumentSession(document, null, ReaderPresentation.PAGED)
        val origin = session.previewPositionAtBlock(2, 12).locator
        val returnOrigin = session.previewPositionAtBlock(0, 1).locator
        val returnAnchor = ReaderReturnAnchorState().apply {
            commitInternalJump(returnOrigin, origin)
            // Any accidental ordinary advance during the gallery would now discard this anchor.
            repeat(2) { ordinaryAdvance() }
        }
        val smallBitmap = Bitmap.createBitmap(240, 40, Bitmap.Config.ARGB_8888)
        val tallBitmap = Bitmap.createBitmap(240, 1600, Bitmap.Config.ARGB_8888)
        val states = mutableStateOf<Map<String, CoverUiState>>(mapOf(
            opening.blockId to CoverUiState.Ready(smallBitmap),
            separator.blockId to CoverUiState.Ready(tallBitmap),
            late.blockId to CoverUiState.Loading(FallbackSpec("Late tall illustration", null))))
        val requested = mutableMapOf<String, Int>()
        val lateReleases = AtomicInteger()
        val writes = AtomicInteger()
        val chapters = AtomicInteger()
        val captured = AtomicReference<ReaderLocator>()
        val returned = AtomicReference<ReaderLocator>()
        composeRule.setContent { ReaderTestTheme {
            DeviceConfigurationOverride(DeviceConfigurationOverride.ForcedSize(DpSize(840.dp, 680.dp))) {
                TestReader(document, restoredLocator = origin, imageStates = states.value,
                    onLocatorChanged = { writes.incrementAndGet() }, onToggleBookmark = captured::set,
                    adjacentNavigation = ReaderAdjacentNavigation(true, true) { _, _ -> chapters.incrementAndGet() },
                    returnAnchorState = returnAnchor, onReturnToOrigin = returned::set,
                    onImageVisible = { requested[it.blockId] = (requested[it.blockId] ?: 0) + 1 },
                    onImageHidden = { image ->
                        if (image.blockId == late.blockId) {
                            lateReleases.incrementAndGet()
                            states.value = states.value - late.blockId
                        }
                    })
            }
        } }
        val pageNumbers = Regex("""(\d+)\s*/\s*(\d+)""")
        fun measuredPosition(): Pair<Int, Int> {
            // The reading-info state exposes the actual page/count in Standard, not just EINK chrome.
            val label = composeRule.onNodeWithTag("reader-reading-info").fetchSemanticsNode()
                .config[SemanticsProperties.StateDescription]
            val match = requireNotNull(pageNumbers.find(label)) { "Missing measured paged position: $label" }
            val position = match.groupValues[1].toInt() to match.groupValues[2].toInt()
            assertTrue("Measured page must belong to its current plan", position.first in 1..position.second)
            return position
        }
        composeRule.onNodeWithContentDescription(opening.altText!!).assertIsDisplayed()
        composeRule.onNodeWithText("Prefix 😀 canonical anchor.").assertIsDisplayed()
        composeRule.onNodeWithContentDescription("添加书签").performClick()
        val before = captured.get()
        val beforePages = measuredPosition()
        composeRule.runOnIdle {
            assertEquals(LocatorPrecision.EXACT, before.precision)
            assertEquals(12, before.characterOffset)
            assertEquals(origin.bookmarkPositionKey(), before.bookmarkPositionKey())
            assertEquals(null, requested[late.blockId])
            assertEquals(0, writes.get())
        }
        composeRule.onNodeWithContentDescription("全屏查看插图 1").performClick()
        composeRule.onNodeWithText("插图 1 / 3").assertIsDisplayed()
        composeRule.onNodeWithText("下一张").performClick()
        composeRule.onNodeWithText("下一张").performClick()
        composeRule.onNodeWithText("插图 3 / 3").assertIsDisplayed()
        composeRule.runOnIdle {
            assertEquals(1, requested[late.blockId])
            // Only the selected offscreen image becomes ready; its canonical document stays unchanged.
            states.value = states.value + (late.blockId to CoverUiState.Ready(tallBitmap))
        }
        composeRule.onNodeWithContentDescription(late.altText!!).assertIsDisplayed()
        // The preceding full-page illustration isolates the placeholder and trailing prose on one page.
        // A decoded full-height image must cause real reflow, without fixing an incidental page total.
        composeRule.waitUntil(5_000) { measuredPosition().second > beforePages.second }
        val learnedPages = measuredPosition()
        composeRule.runOnIdle {
            assertEquals(0, writes.get())
            assertEquals(0, chapters.get())
            assertEquals(null, returned.get())
            assertEquals(returnOrigin.bookmarkPositionKey(), returnAnchor.anchor?.bookmarkPositionKey())
        }
        pressBack()
        composeRule.onNodeWithTag("reader-illustration-gallery").assertDoesNotExist()
        composeRule.waitUntil(5_000) { lateReleases.get() == 1 && late.blockId !in states.value }
        assertEquals("Releasing gallery-only pixels must retain the learned valid page plan", learnedPages, measuredPosition())
        composeRule.onNodeWithText("Prefix 😀 canonical anchor.").assertIsDisplayed()
        composeRule.onNodeWithContentDescription("添加书签").performClick()
        composeRule.runOnIdle {
            assertEquals(LocatorPrecision.EXACT, captured.get().precision)
            assertEquals(before.bookmarkPositionKey(), captured.get().bookmarkPositionKey())
            assertEquals(0, writes.get())
            assertEquals(0, chapters.get())
            assertEquals(1, requested[late.blockId])
            assertEquals(null, returned.get())
            assertEquals(returnOrigin.bookmarkPositionKey(), returnAnchor.anchor?.bookmarkPositionKey())
        }
        composeRule.onNodeWithContentDescription("返回原进度").performClick()
        composeRule.runOnIdle {
            assertEquals(returnOrigin.bookmarkPositionKey(), returned.get().bookmarkPositionKey())
            assertEquals(0, writes.get())
            assertEquals(0, chapters.get())
        }
    }

    @Test
    fun nestedForumGalleryExcludesDecorationsSharesVisibilityAndRetiresOnReplacement() {
        val images = (1..3).map { index -> ReaderBlock.Image("body-image-$index",
            ReaderResourceRef.RemoteHttps("https://forum.example/body-$index.png"), "Body illustration $index", 200, 40) }
        val post = ReaderBlock.Post("gallery-post", "pid-gallery", authorId = "author", authorName = "Author", blocks = listOf(
            ReaderBlock.Paragraph("body-intro", "Canonical gallery prose"), images[0],
            ReaderBlock.Listing("nested-list", false, items = listOf(ReaderListItem("nested-item", listOf(
                ReaderBlock.Note("nested-note", "gallery-note", null, listOf(images[1])))))),
            ReaderBlock.Paragraph("long-body", "Long canonical forum prose. ".repeat(200)), images[2]))
        val document = ReaderDocument(DocumentIdentity(BookIdentity.Remote("org.tsuyomi.fixture", "gallery-thread"), "physical-1", "r1"),
            "Forum gallery", listOf(post), kind = org.tsuyomi.shared.sourcecontract.ReaderDocumentKind.THREAD_PAGE)
        val decoration = org.tsuyomi.shared.sourcecontract.ForumPostPresentation(post.postId, "https://forum.example/avatar.png",
            listOf(ReaderBlock.Image("signature-image", ReaderResourceRef.RemoteHttps("https://forum.example/signature.png"), "Signature")))
        val active = mutableStateOf(document)
        val requested = mutableMapOf<String, Int>()
        val hidden = mutableMapOf<String, Int>()
        val writes = AtomicInteger()
        val retries = AtomicInteger()
        val bitmap = Bitmap.createBitmap(200, 40, Bitmap.Config.ARGB_8888)
        val readyStates = images.associate { it.blockId to CoverUiState.Ready(bitmap) }
        val states = mutableStateOf<Map<String, CoverUiState>>(readyStates)
        lateinit var inputModeManager: InputModeManager
        composeRule.setContent { ReaderTestTheme {
            inputModeManager = LocalInputModeManager.current
            TestReader(active.value, requestedFlow = "scroll", imageStates = states.value, postPresentation = listOf(decoration),
                onLocatorChanged = { writes.incrementAndGet() },
                onImageVisible = { requested[it.blockId] = (requested[it.blockId] ?: 0) + 1 },
                onImageHidden = { hidden[it.blockId] = (hidden[it.blockId] ?: 0) + 1 },
                onRetryImage = { retries.incrementAndGet() })
        } }
        composeRule.onNodeWithContentDescription("Body illustration 2").assertIsDisplayed()
        val beforeWrites = writes.get()
        composeRule.onNodeWithContentDescription("Body illustration 2").performTouchInput { longClick() }
        composeRule.onNodeWithTag("reader-illustration-gallery").assertDoesNotExist()
        composeRule.onNodeWithContentDescription("全屏查看插图 2").performTouchInput { click(center) }
        composeRule.onNodeWithText("插图 2 / 3").assertIsDisplayed()
        composeRule.onNodeWithText("上一张").performClick()
        composeRule.onNodeWithText("插图 1 / 3").assertIsDisplayed()
        composeRule.onNodeWithText("下一张").performClick()
        composeRule.onNodeWithTag("reader-gallery-image").performTouchInput { swipeLeft() }
        composeRule.onNodeWithText("插图 3 / 3").assertIsDisplayed()
        composeRule.onNodeWithText("放大图片").performClick()
        composeRule.runOnIdle {
            states.value = readyStates + (images[2].blockId to CoverUiState.Failed(
                CoverFailureReason.NETWORK, FallbackSpec("Body illustration 3", null)))
        }
        composeRule.onNodeWithTag("reader-gallery-image").assert(
            SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, "缩放 100%"))
        composeRule.onNodeWithText("重试图片").performTouchInput { click(center) }
        composeRule.runOnIdle { assertEquals(1, retries.get()); states.value = readyStates }
        composeRule.onNodeWithContentDescription("退出全屏").performClick()
        composeRule.waitUntil { hidden[images[2].blockId] == 1 }
        composeRule.runOnIdle {
            assertEquals(1, requested[images[0].blockId])
            assertEquals(1, requested[images[1].blockId])
            assertEquals(null, hidden[images[0].blockId])
            assertEquals(null, hidden[images[1].blockId])
            assertEquals(beforeWrites, writes.get())
        }
        composeRule.runOnIdle {
            states.value = readyStates + (images[1].blockId to CoverUiState.Failed(
                CoverFailureReason.NETWORK, FallbackSpec("Body illustration 2", null)))
        }
        // Material buttons acquire keyboard focus in keyboard mode, not the preceding touch mode.
        composeRule.runOnIdle { inputModeManager.requestInputMode(InputMode.Keyboard) }
        composeRule.onNodeWithContentDescription("重试图片").performSemanticsAction(SemanticsActions.RequestFocus) { assertTrue(it()) }
        composeRule.onNodeWithContentDescription("重试图片").assertIsFocused()
            .performKeyInput { keyDown(Key.Enter); keyUp(Key.Enter) }
        composeRule.onNodeWithTag("reader-illustration-gallery").assertDoesNotExist()
        composeRule.runOnIdle { assertEquals(2, retries.get()); states.value = readyStates }
        // The labelled semantic action opens the same real image without requiring a gesture.
        composeRule.onNodeWithContentDescription("Body illustration 2").assertHasNoClickAction()
        composeRule.onNodeWithContentDescription("全屏查看插图 2")
            .performSemanticsAction(SemanticsActions.OnClick) { assertTrue(it()) }
        composeRule.onNodeWithText("插图 2 / 3").assertIsDisplayed()
        composeRule.onNodeWithText("下一张").performClick()
        composeRule.onNodeWithText("插图 3 / 3").assertIsDisplayed()
        composeRule.runOnIdle {
            active.value = document.copy(identity = document.identity.copy(contentId = "physical-2"),
                blocks = listOf(ReaderBlock.Paragraph("replacement", "Replacement canonical document")))
        }
        composeRule.onNodeWithTag("reader-illustration-gallery").assertDoesNotExist()
        composeRule.onNodeWithText("Replacement canonical document").assertIsDisplayed()
        composeRule.waitUntil { hidden[images[2].blockId] == 2 }
        composeRule.runOnIdle {
            assertEquals(1, hidden[images[0].blockId])
            assertEquals(1, hidden[images[1].blockId])
            assertEquals(2, requested[images[2].blockId])
            assertEquals(beforeWrites, writes.get())
        }
    }

    @Test
    fun forumOwnerHeaderChangesOnlyPresentationAndKeepsCanonicalPostBody() {
        val post = ReaderBlock.Post("post-stable-pid", "stable-pid", authorId = "owner", authorName = "Owner",
            blocks = listOf(ReaderBlock.Paragraph("post-body", "持续可读的楼主正文"), ReaderBlock.Quote("post-quote", "按顺序保留的引用")))
        val forum = ReaderDocument(DocumentIdentity(BookIdentity.Remote("org.tsuyomi.fixture", "forum-book"), "physical-1", "r1"),
            "论坛正文", listOf(post), kind = org.tsuyomi.shared.sourcecontract.ReaderDocumentKind.THREAD_PAGE)
        val headers = mutableStateOf(false)
        val hiddenItems = readerLayoutItems(forum.blocks, showPostHeaders = false)
        val visibleItems = readerLayoutItems(forum.blocks, showPostHeaders = true)
        assertTrue(hiddenItems.none { it.kind == ReaderLayoutItemKind.POST_HEADER })
        assertEquals(1, visibleItems.count { it.kind == ReaderLayoutItemKind.POST_HEADER })
        assertEquals(hiddenItems.map { it.key to it.rootCodePointStart },
            visibleItems.filter { it.kind != ReaderLayoutItemKind.POST_HEADER }.map { it.key to it.rootCodePointStart })
        val locator = ReaderDocumentSession(forum, null, ReaderPresentation.SCROLL).navigateToBlock(0).locator
        assertEquals(post.postId, locator.blockId)
        val captured = AtomicReference<ReaderLocator>()
        val writes = AtomicInteger()
        composeRule.setContent { ReaderTestTheme { TestReader(forum, requestedFlow = "scroll", restoredLocator = locator,
            showPostHeaders = headers.value, onLocatorChanged = { writes.incrementAndGet() }, onToggleBookmark = captured::set) } }
        // Mounting a restored scroll position is not a progress change; capture it through the real bookmark action.
        composeRule.waitUntil { composeRule.onNodeWithText("持续可读的楼主正文").isDisplayed() }
        composeRule.onNodeWithText("持续可读的楼主正文").assertIsDisplayed()
        assertEquals(0, composeRule.onAllNodes(hasText("Owner", substring = true)).fetchSemanticsNodes().size)
        composeRule.onNodeWithText("按顺序保留的引用").assertIsDisplayed()
        composeRule.onNodeWithContentDescription("添加书签").performClick()
        assertEquals(locator.bookmarkPositionKey(), captured.get().bookmarkPositionKey())
        assertEquals(0, writes.get())
        composeRule.runOnIdle { headers.value = true }
        composeRule.waitUntil { composeRule.onAllNodes(hasText("Owner", substring = true)).fetchSemanticsNodes().isNotEmpty() }
        composeRule.onNodeWithText("持续可读的楼主正文").assertIsDisplayed()
        composeRule.onNodeWithText("按顺序保留的引用").assertIsDisplayed()
        composeRule.onNodeWithContentDescription("添加书签").performClick()
        assertEquals(locator.bookmarkPositionKey(), captured.get().bookmarkPositionKey())
        assertEquals("持续可读的楼主正文\n按顺序保留的引用", post.canonicalAnchorText())
        assertEquals(locator.textAnchorDigest, ReaderDocumentSession(forum, locator, ReaderPresentation.PAGED).position.locator.textAnchorDigest)
        composeRule.runOnIdle {
            assertEquals("stable-pid", captured.get().blockId)
            assertEquals(0, writes.get())
            assertEquals("post-stable-pid", forum.blocks.single().blockId)
        }
    }

    @Test
    fun mixedForumProjectionKeepsStoryBareAndMakesOnlySuppliedDiscussionPidsActionableCards() {
        fun post(pid: String, author: String, reference: String? = null) = ReaderBlock.Post("p-$pid", pid,
            authorId = author, authorName = author, floor = pid.toInt(), replyToPostId = reference,
            blocks = listOf(ReaderBlock.Paragraph("body-$pid", "Body $pid")))
        val story = post("101", "Owner")
        val reader = post("102", "Reader", "101")
        val continuation = post("103", "Owner")
        val ownerReply = post("104", "Owner", "102")
        val forum = ReaderDocument(DocumentIdentity(BookIdentity.Remote("org.tsuyomi.fixture", "forum-book"), "mixed", "r1"),
            "Mixed discussion", listOf(story, reader, continuation, ownerReply))
        val cards = setOf(reader.postId, ownerReply.postId)
        for (ownerHeaders in listOf(false, true)) {
            val items = readerLayoutItems(forum.blocks, showPostHeaders = ownerHeaders, replyPostIds = cards)
            assertEquals(listOf(null, "102", null, "104"), items.filter { it.canonical }.map { it.postGroup?.postId })
            assertEquals(cards, items.filter { it.postGroupEnd }.map { it.postGroup?.postId }.toSet())
        }
        val jumps = mutableListOf<String>()
        val writes = mutableListOf<ReaderLocator>()
        composeRule.setContent { ReaderTestTheme {
            TestReader(forum, requestedFlow = "scroll", showPostHeaders = false, replyPostIds = cards,
                onSelectPost = jumps::add, onLocatorChanged = { writes += it })
        } }
        val storyBounds = composeRule.onNodeWithText("Body 101").fetchSemanticsNode().boundsInRoot
        val cardBounds = composeRule.onNodeWithText("Body 102").fetchSemanticsNode().boundsInRoot
        assertTrue(cardBounds.left > storyBounds.left && cardBounds.right < storyBounds.right)
        composeRule.onNodeWithText("Body 103").assertIsDisplayed()
        composeRule.onNodeWithText("104 楼", substring = true).assertHasNoClickAction()
        composeRule.onNodeWithText("回复 102", substring = true).assertHasClickAction().assertHeightIsAtLeast(48.dp)
            .performTouchInput { click(center) }
        composeRule.runOnIdle {
            assertEquals("102", writes.single().blockId)
            assertTrue(jumps.isEmpty())
        }
    }

    @Test
    fun longReplyFragmentsRestoreSupplementaryCharactersWithoutMountingTheWholePost() {
        val prose = "开头" + "一段很长的讨论𠮷".repeat(3000) + "末尾"
        val post = ReaderBlock.Post("long-reply", "105", authorName = "Reader",
            blocks = listOf(ReaderBlock.Paragraph("long-text", prose)))
        val forum = ReaderDocument(DocumentIdentity(BookIdentity.Remote("org.tsuyomi.fixture", "forum-book"), "page", "r1"),
            "Discussion", listOf(post))
        val items = readerLayoutItems(forum.blocks, replyPostIds = setOf(post.postId))
        val fragments = items.filter { it.canonical }
        assertEquals(prose, fragments.joinToString("") { requireNotNull(it.richText).displayText.text })
        assertTrue(fragments.last().postGroupEnd && fragments.dropLast(1).none { it.postGroupEnd })
        val lastOffset = prose.codePointCount(0, prose.indexOf("末尾"))
        val last = ReaderDocumentSession(forum, null, ReaderPresentation.SCROLL).navigateToBlock(0, lastOffset).locator
        val captured = AtomicReference<ReaderLocator>()
        composeRule.setContent { ReaderTestTheme {
            TestReader(forum, requestedFlow = "scroll", restoredLocator = last, replyPostIds = setOf(post.postId),
                onToggleBookmark = captured::set)
        } }
        composeRule.onNodeWithText("末尾", substring = true).assertIsDisplayed()
        composeRule.onNodeWithText("开头", substring = true).assertDoesNotExist()
        composeRule.onNodeWithContentDescription("添加书签").performClick()
        assertEquals(last.bookmarkPositionKey(), captured.get().bookmarkPositionKey())
    }

    @Test
    fun forumDirectionalChromeUsesHostDistinctPageAvailabilityNotDirectoryAliasCount() {
        val calls = AtomicInteger(0)
        val forum = ReaderDocument(DocumentIdentity(BookIdentity.Remote("org.tsuyomi.fixture", "forum-book"), "physical-1", "r1"),
            "物理页", listOf(ReaderBlock.Post("pid", "pid", authorId = "owner", blocks = listOf(ReaderBlock.Paragraph("body", "物理页正文")))),
            kind = org.tsuyomi.shared.sourcecontract.ReaderDocumentKind.THREAD_PAGE)
        composeRule.setContent { ReaderTestTheme { TestReader(forum, adjacentNavigation = ReaderAdjacentNavigation(false, true, scrollContinuationEnabled = false) { forward, landAtEnd ->
            assertTrue(forward); assertTrue(!landAtEnd); calls.incrementAndGet()
        }) } }
        composeRule.onNodeWithText("下一章").performClick()
        composeRule.runOnIdle { assertEquals(1, calls.get()) }
    }

    @Test
    fun confirmedTailScrollEdgesUseOneAdjacentIntentAndRetainFragmentIdentityAndPosition() {
        val forum = ReaderDocument(DocumentIdentity(BookIdentity.Remote("org.tsuyomi.fixture", "forum-book"), "forum-replies:thread", "tail-fragment-1"),
            "后续回复", listOf(
                ReaderBlock.Post("post-first", "pid-first", authorId = "reader", blocks = listOf(ReaderBlock.Paragraph("first-body", "Earlier reply prose. ".repeat(180)))),
                ReaderBlock.Post("post-last", "pid-last", authorId = "reader", blocks = listOf(ReaderBlock.Paragraph("last-body", "Last bounded reply body 😀"))),
            ), kind = org.tsuyomi.shared.sourcecontract.ReaderDocumentKind.THREAD_PAGE)
        val origin = ReaderDocumentSession(forum, null, ReaderPresentation.SCROLL).navigateToBlock(1, 4).locator
        val captured = AtomicReference<ReaderLocator>()
        val confirmed = mutableStateOf(false)
        val navigationEnabled = mutableStateOf(true)
        val forwardCalls = AtomicInteger()
        val previousCalls = AtomicInteger()
        composeRule.setContent { ReaderTestTheme {
            TestReader(forum, requestedFlow = "scroll", restoredLocator = origin, showPostHeaders = false,
                chapterNavigationEnabled = navigationEnabled.value, onToggleBookmark = captured::set,
                chapterContentComplete = false,
                adjacentNavigation = ReaderAdjacentNavigation(true, true, scrollContinuationEnabled = confirmed.value) { forward, landAtEnd ->
                    assertEquals(!forward, landAtEnd)
                    if (forward) forwardCalls.incrementAndGet() else previousCalls.incrementAndGet()
                })
        } }
        val body = composeRule.onNodeWithTag("reader-document-scroll")
        val edgeCue = composeRule.onNodeWithTag("reader-chapter-edge-cue")
        val contents = composeRule.onNodeWithTag("reader-bottom-action-目录")
        val sheet = composeRule.onNodeWithTag("reader-auxiliary-sheet")
        fun openContentsWhileHeld() {
            // Activate the real accessible control without reusing the held touch pointer.
            contents.performSemanticsAction(SemanticsActions.OnClick) { assertTrue(it()) }
            sheet.assertIsDisplayed()
        }
        fun dismissContents() {
            // Material exposes dismissal on the sheet's drag handle, even with no exposed scrim.
            composeRule.onNode(
                SemanticsMatcher.keyIsDefined(SemanticsActions.Dismiss) and
                    hasAnyAncestor(hasTestTag("reader-auxiliary-sheet")),
                useUnmergedTree = true,
            ).performSemanticsAction(SemanticsActions.Dismiss) { assertTrue(it()) }
            sheet.assertDoesNotExist()
        }
        composeRule.onNodeWithText("Last bounded reply body 😀").assertIsDisplayed()
        composeRule.onNodeWithContentDescription("添加书签").performClick()
        assertEquals(origin.bookmarkPositionKey(), captured.getAndSet(null)?.bookmarkPositionKey())
        body.performTouchInput { swipeUp(startY = height * 0.75f, endY = height * 0.2f) }
        composeRule.runOnIdle { assertEquals(0, forwardCalls.get()); confirmed.value = true; navigationEnabled.value = false }
        body.performTouchInput { swipeUp(startY = height * 0.75f, endY = height * 0.2f) }
        composeRule.runOnIdle { assertEquals(0, forwardCalls.get()); navigationEnabled.value = true }
        body.performTouchInput {
            down(Offset(centerX, height * 0.75f))
            moveTo(Offset(centerX, height * 0.2f))
            cancel()
        }
        composeRule.runOnIdle { assertEquals(0, forwardCalls.get()) }
        // A modal appearing after a ready drag cancels that gesture instead of publishing a tail intent.
        body.performTouchInput { down(Offset(centerX, height * 0.75f)); moveTo(Offset(centerX, height * 0.2f)) }
        edgeCue.assertIsDisplayed()
        composeRule.runOnIdle { assertEquals(0, forwardCalls.get()) }
        openContentsWhileHeld()
        body.performTouchInput { up() }
        composeRule.runOnIdle { assertEquals(0, forwardCalls.get()) }
        dismissContents()
        val slider = composeRule.onNodeWithTag("reader-chapter-progress-slider")
        val openingProgress = slider.fetchSemanticsNode().config[SemanticsProperties.ProgressBarRangeInfo].current
        slider.performTouchInput {
            down(Offset(width * 0.2f, centerY))
            moveTo(Offset(width * 0.55f, centerY))
            moveTo(Offset(width * 0.9f, centerY))
        }
        val heldProgress = slider.fetchSemanticsNode().config[SemanticsProperties.ProgressBarRangeInfo].current
        assertTrue("The held slider must start a seek preview", heldProgress != openingProgress)
        body.performTouchInput {
            down(pointerId = 1, position = Offset(centerX, height * 0.75f))
            moveTo(pointerId = 1, position = Offset(centerX, height * 0.2f))
            up(pointerId = 1)
        }
        edgeCue.assertDoesNotExist()
        assertEquals(heldProgress, slider.fetchSemanticsNode().config[SemanticsProperties.ProgressBarRangeInfo].current, 0f)
        // Opening contents cancels the preview before the original slider pointer is released.
        openContentsWhileHeld()
        // The modal unmounts the slider. The original pointer belongs to the Reader window.
        body.performTouchInput { up() }
        dismissContents()
        composeRule.runOnIdle {
            assertEquals(0, forwardCalls.get())
            assertEquals(0, previousCalls.get())
        }
        composeRule.onNodeWithContentDescription("添加书签").performClick()
        assertEquals(origin.bookmarkPositionKey(), captured.get().bookmarkPositionKey())
        body.performTouchInput { swipeUp(startY = height * 0.75f, endY = height * 0.2f) }
        composeRule.runOnIdle {
            assertEquals(1, forwardCalls.get())
            assertEquals(0, previousCalls.get())
            assertEquals(forum.identity, captured.get().document)
        }
        body.performScrollToIndex(0)
        body.performTouchInput { swipeDown(startY = height * 0.2f, endY = height * 0.75f) }
        composeRule.runOnIdle { assertEquals(1, forwardCalls.get()); assertEquals(1, previousCalls.get()) }
    }

    @Test
    fun forumAvatarAndSignatureUseNativeLayoutWithoutChangingCanonicalTextOrImageSlots() {
        val post = ReaderBlock.Post("decorated-post", "decorated-post", authorId = "owner", authorName = "Owner",
            blocks = listOf(ReaderBlock.Paragraph("canonical-body", "Canonical owner prose")))
        val document = ReaderDocument(DocumentIdentity(BookIdentity.Remote("org.tsuyomi.fixture", "forum-book"), "physical-1", "r1"),
            "Forum", listOf(post), kind = org.tsuyomi.shared.sourcecontract.ReaderDocumentKind.THREAD_PAGE)
        val decoration = org.tsuyomi.shared.sourcecontract.ForumPostPresentation("decorated-post", "https://forum.example/avatar.png", listOf(
            ReaderBlock.Paragraph("signature-body", "Actual source signature"),
            ReaderBlock.Image("signature-image", ReaderResourceRef.RemoteHttps("https://forum.example/signature.png"))))
        val visible = readerLayoutItems(document.blocks, postPresentation = listOf(decoration), avatarLabel = "作者头像", signatureLabel = "签名")
        val hidden = readerLayoutItems(document.blocks, showPostHeaders = false, postPresentation = listOf(decoration))
        assertEquals("Canonical owner prose", post.canonicalAnchorText())
        assertEquals(1, visible.count { it.canonical })
        val header = visible.single { it.postHeader }
        assertTrue(!header.canonical)
        assertEquals(org.tsuyomi.shared.sourcecontract.forumDecorationImageId(post.postId), header.avatar?.blockId)
        assertEquals(org.tsuyomi.shared.sourcecontract.forumDecorationImageId(post.postId, "signature-image"),
            visible.single { it.signature && it.block is ReaderBlock.Image }.block.blockId)
        assertTrue(hidden.all { it.canonical })
        assertEquals(visible.filter { it.canonical }.map { it.key to it.rootCodePointStart }, hidden.map { it.key to it.rootCodePointStart })
        val headers = mutableStateOf(true)
        val requestedImages = mutableSetOf<String>()
        composeRule.setContent { ReaderTestTheme {
            TestReader(document, requestedFlow = "scroll", showPostHeaders = headers.value,
                postPresentation = listOf(decoration), onImageVisible = { requestedImages += it.blockId })
        } }
        composeRule.onNodeWithText("Canonical owner prose").assertIsDisplayed()
        composeRule.onNodeWithText("Actual source signature").assertIsDisplayed()
        composeRule.waitUntil { requestedImages.contains(org.tsuyomi.shared.sourcecontract.forumDecorationImageId(post.postId)) }
        composeRule.runOnIdle { headers.value = false }
        composeRule.waitUntil { composeRule.onAllNodes(hasText("Actual source signature")).fetchSemanticsNodes().isEmpty() }
        composeRule.onNodeWithText("Canonical owner prose").assertIsDisplayed()
        assertEquals("Canonical owner prose", document.blocks.single().canonicalAnchorText())
    }

    @Test
    fun decorationOnlyPagesCannotReplaceCanonicalBodyRestoreTargets() {
        val post = ReaderBlock.Post("post", "post", authorId = "owner", blocks = listOf(ReaderBlock.Paragraph("body", "Body")))
        val header = ReaderLayoutItem("header", 0, post, 0, ReaderLayoutItemKind.POST_HEADER,
            ReaderRichText.create("Header", emptyList()), canonical = false)
        val body = readerLayoutItems(listOf(post), showPostHeaders = false).single()
        val signature = header.copy(key = "signature", rootCodePointStart = 4)
        val layout = ReaderPageLayout(listOf(header, body, signature), listOf(
            ReaderPage(listOf(ReaderPageSegment(0, 0, 6, 0, 20)), 0, 0, positionIsExact = false, hasCanonicalContent = false),
            ReaderPage(listOf(ReaderPageSegment(1, 0, 4, 0, 20)), 0, 0),
            ReaderPage(listOf(ReaderPageSegment(2, 0, 6, 4, 20)), 0, 4, positionIsExact = false, hasCanonicalContent = false)))
        assertEquals(1, layout.pageIndexFor(0, 0))
        assertEquals(1, layout.pageIndexFor(0, 4))
    }

    @Test
    fun oversizedRubyScrollSeekMountsCanonicalBaseForProseAndTableCells() {
        val readings = List(40) { "層${it.toString().padStart(2, '0')}" + "注".repeat(240) }
        val spans = readings.map { ReaderSpan(0, 2, ReaderInlineKind.Ruby(it)) }
        val bodies = listOf<ReaderBlock>(
            ReaderBlock.Paragraph("overflow-body", "漢字", spans),
            ReaderBlock.Table("overflow-table", listOf(ReaderTableRow(listOf(ReaderTableCell("漢字", spans))))),
        )
        fun forum(body: ReaderBlock) = ReaderDocument(
            DocumentIdentity(BookIdentity.Remote("org.tsuyomi.fixture", "ruby-seek"), "physical-1", "r1"),
            "Oversized ruby body seek", listOf(ReaderBlock.Post("ruby-post", "ruby-pid", authorName = "Ruby author", blocks = listOf(body))),
            kind = org.tsuyomi.shared.sourcecontract.ReaderDocumentKind.THREAD_PAGE)
        val current = mutableStateOf(forum(bodies.first()))
        val generation = mutableStateOf(0L)
        val writes = mutableListOf<ReaderLocator>()
        composeRule.setContent { ReaderTestTheme {
            val doc = current.value
            val origin = remember(doc) { ReaderDocumentSession(doc, null, ReaderPresentation.SCROLL).navigateToBlock(0, 2).locator }
            TestReader(doc, requestedFlow = "scroll", restoredLocator = origin, restorationGeneration = generation.value,
                onLocatorChanged = { writes += it })
        } }
        for (body in bodies) {
            composeRule.runOnIdle {
                current.value = forum(body)
                generation.value++
                writes.clear()
            }
            val slider = composeRule.onNodeWithTag("reader-chapter-progress-slider")
            slider.performTouchInput { down(Offset(0f, centerY)) }
            composeRule.onNodeWithText("漢字").assertIsDisplayed()
            composeRule.runOnIdle { assertTrue("Ruby base preview must not write while held", writes.isEmpty()) }
            slider.performTouchInput { up() }
            composeRule.waitUntil { writes.size == 1 }
            composeRule.runOnIdle {
                val committed = writes.single()
                assertEquals("ruby-pid", committed.blockId)
                assertEquals(0, committed.characterOffset)
                assertEquals(LocatorPrecision.EXACT, committed.precision)
                assertTrue(committed.textAnchorDigest != null)
            }
            composeRule.onNodeWithText("漢字").assertIsDisplayed()
        }
    }

    @Test
    fun pagedAndDualInitialRubyMountReportsActualTargetPagePrecision() {
        val readings = List(40) { "層${it.toString().padStart(2, '0')}" + "注".repeat(240) }
        val leading = ReaderBlock.Image("exact-leading-page", ReaderResourceRef.RemoteHttps("https://forum.example/mounted-leading.png"),
            altText = "Exact leading page", width = 1, height = 2000)
        val body = ReaderBlock.Paragraph("mounted-overflow-body", "漢字", readings.map { ReaderSpan(0, 2, ReaderInlineKind.Ruby(it)) })
        val doc = document(listOf(leading, body))
        data class MountCase(val flow: String, val targetBlock: Int, val exact: Boolean)
        val cases = listOf(MountCase("paged", 1, false), MountCase("dual", 0, true), MountCase("dual", 1, false))
        val origins = cases.map { case -> ReaderDocumentSession(doc, null,
            if (case.flow == "dual") ReaderPresentation.DUAL_PAGE else ReaderPresentation.PAGED).navigateToBlock(case.targetBlock, 0).locator }
        val activeCase = mutableStateOf(0)
        val mounted = mutableListOf<Triple<Int, ReaderLocator, LocatorPrecision>>()
        val writes = mutableListOf<ReaderLocator>()
        val bitmap = Bitmap.createBitmap(1, 2000, Bitmap.Config.ARGB_8888).apply { eraseColor(android.graphics.Color.BLUE) }
        composeRule.setContent { ReaderTestTheme {
            DeviceConfigurationOverride(DeviceConfigurationOverride.ForcedSize(DpSize(840.dp, 680.dp))) {
                val index = activeCase.value
                TestReader(doc, requestedFlow = cases[index].flow, restoredLocator = origins[index],
                    restorationGeneration = index.toLong(), imageStates = mapOf(leading.blockId to CoverUiState.Ready(bitmap)),
                    onLocatorChanged = { writes += it },
                    onMountedLocator = { locator, precision -> mounted += Triple(index, locator, precision) })
            }
        } }
        for ((index, case) in cases.withIndex()) {
            composeRule.runOnIdle { activeCase.value = index }
            composeRule.waitUntil { mounted.any { it.first == index } }
            val annotation = composeRule.onNodeWithContentDescription(readings.first())
            annotation.assertIsDisplayed().assert(hasAnyAncestor(hasTestTag(
                if (case.flow == "dual") "reader-page-column-1" else "reader-page-column-0")))
            composeRule.onNodeWithText("漢字").assertDoesNotExist()
            if (case.flow == "dual") {
                composeRule.onNodeWithContentDescription("Exact leading page").assertIsDisplayed()
                    .assert(hasAnyAncestor(hasTestTag("reader-page-column-0")))
            }
            composeRule.runOnIdle {
                val result = mounted.filter { it.first == index }.single()
                val locator = result.second
                val expected = if (case.exact) LocatorPrecision.EXACT else LocatorPrecision.DEGRADED
                assertEquals(doc.blocks[case.targetBlock].blockId, locator.blockId)
                assertEquals(expected, result.third)
                assertEquals(expected, locator.precision)
                if (case.exact) {
                    assertEquals(0, locator.characterOffset)
                    assertTrue(locator.textAnchorDigest != null)
                } else {
                    assertEquals(null, locator.characterOffset)
                    assertEquals(null, locator.textAnchorDigest)
                }
                assertTrue("Initial mounted observation must not persist reading progress", writes.isEmpty())
            }
        }
    }

    @Test
    fun measuredReplyClosingBoundariesUseFinalTextImageTableAndDividerSlices() {
        val text = (1..40).joinToString("\n") { "Measured body line $it" }
        val endings = listOf<ReaderBlock>(
            ReaderBlock.Paragraph("text-ending", text),
            ReaderBlock.Image("image-ending", ReaderResourceRef.RemoteHttps("https://forum.example/ending.png"), width = 100, height = 100),
            ReaderBlock.Table("table-ending", listOf(ReaderTableRow(listOf(ReaderTableCell(text))))),
            ReaderBlock.Divider("divider-ending"),
        )
        val forum = ReaderDocument(
            DocumentIdentity(BookIdentity.Remote("org.tsuyomi.fixture", "closing-boundaries"), "physical-1", "r1"),
            "Measured post boundaries", endings.mapIndexed { index, block ->
                ReaderBlock.Post("ending-post-$index", "ending-pid-$index", authorName = "Author $index", blocks = listOf(block))
            }, kind = org.tsuyomi.shared.sourcecontract.ReaderDocumentKind.THREAD_PAGE)
        val plans = AtomicReference<List<ReaderPageLayout>>()
        composeRule.setContent { ReaderTestTheme {
            val items = rememberReaderLayoutItems(forum)?.items ?: return@ReaderTestTheme
            val settings = ReaderSettingsUiState(horizontalMargin = 0f, verticalMargin = 0f, paragraphSpacing = 0f)
            val measured = listOf(false, true).map { dual ->
                rememberReaderPageLayout(forum, items, emptyMap(), settings,
                    IntSize(if (dual) 384 else 192, 128), dual = dual, enabled = true)
            }
            SideEffect { plans.set(measured) }
            TestReader(forum)
        } }
        composeRule.waitUntil(5_000) { plans.get() != null }
        for (layout in composeRule.runOnIdle { requireNotNull(plans.get()) }) {
            for (root in endings.indices) {
                val index = layout.items.indexOfLast { it.rootBlockIndex == root && it.postGroupEnd }
                assertTrue("Every complete post must retain its final virtualized item", index >= 0)
                val item = layout.items[index]
                val slices = layout.pages.flatMap { it.segments }.filter { it.itemIndex == index }
                assertTrue(slices.isNotEmpty())
                if (item.richText != null || item.kind == ReaderLayoutItemKind.TABLE_ROW) {
                    assertTrue("Native long text/table must really span multiple slices", slices.size > 1)
                }
                assertTrue("The last measured slice must close the post", slices.last().completes(item))
                assertTrue("Intermediate native slices must leave the same post open", slices.dropLast(1).none { it.completes(item) })
            }
        }
    }

    @Test
    fun rubyAndSupplementaryCharactersKeepCanonicalAnchorsAndNativePlaceholderGeometry() {
        val source = "甲😀漢字乙"
        val rich = ReaderRichText.create(source, listOf(ReaderSpan(2, 4, ReaderInlineKind.Ruby("かんじ"))))
        assertEquals(source, rich.accessibleText(0, rich.displayText.length))
        assertEquals(2, rich.codePointOffsetAt(rich.displayOffsetAt(2)))
        assertEquals(4, rich.codePointOffsetAt(rich.displayOffsetAt(4)))
        assertEquals(5, rich.codePointOffsetAt(rich.displayText.length))
        val initialDocument = document(listOf(ReaderBlock.Paragraph("ruby", source, listOf(
            ReaderSpan(0, 2, ReaderInlineKind.Strong), ReaderSpan(2, 4, ReaderInlineKind.Ruby("かんじ")),
        ))))
        val link = ReaderInlineKind.Link(ReaderLinkTarget.ExternalHttps("https://example.com/ruby"))
        val layeredSpans = listOf(
            ReaderSpan(0, 2, ReaderInlineKind.Strong),
            ReaderSpan(2, 4, ReaderInlineKind.Ruby("外読")),
            ReaderSpan(2, 4, ReaderInlineKind.Ruby("同読")),
            ReaderSpan(2, 4, link),
            ReaderSpan(2, 3, ReaderInlineKind.Ruby("内")),
            ReaderSpan(4, 5, ReaderInlineKind.Ruby("おつ")),
        )
        val layeredDocument = document(listOf(ReaderBlock.Paragraph("ruby", source, layeredSpans)))
        val layeredRich = ReaderRichText.create(source, layeredSpans)
        assertEquals(listOf("外読", "同読", "内", "おつ"), layeredRich.rubies.flatMap { it.annotations }.map { it.text })
        assertEquals(source, layeredRich.accessibleText(0, layeredRich.displayText.length))
        val readings = List(40) { "層${it.toString().padStart(2, '0')}" + "注".repeat(240) }
        val overflowDocument = document(listOf(ReaderBlock.Paragraph("overflow", "漢字",
            readings.map { ReaderSpan(0, 2, ReaderInlineKind.Ruby(it)) } + ReaderSpan(0, 2, link))))
        val maximumSpans = List(20_000) { ReaderSpan(0, 1, ReaderInlineKind.Ruby("注")) }
        ReaderBlock.Paragraph("maximum", "漢", maximumSpans)
        val targetA = ReaderLinkTarget.ExternalHttps("https://example.com/ruby-a")
        val targetB = ReaderLinkTarget.ExternalHttps("https://example.com/ruby-b")
        val dualActions = listOf(ReaderSpan(0, 1, ReaderInlineKind.Strong),
            ReaderSpan(0, 1, ReaderInlineKind.Link(targetA)), ReaderSpan(1, 2, ReaderInlineKind.Emphasis),
            ReaderSpan(1, 2, ReaderInlineKind.Link(targetB)))
        val dualSpans = listOf(ReaderSpan(0, 2, ReaderInlineKind.Ruby("よみ"))) + dualActions
        val dualRich = ReaderRichText.create("AB", dualSpans)
        val dualDocument = document(listOf(ReaderBlock.Paragraph("dual-links", "AB", dualSpans)))
        val dualOverflowSpans = readings.map { ReaderSpan(0, 2, ReaderInlineKind.Ruby(it)) } + dualActions
        val dualOverflowDocument = document(listOf(ReaderBlock.Paragraph("dual-links", "AB", dualOverflowSpans)))
        val styled = ReaderRichText.create("abcd", listOf(ReaderSpan(0, 4, ReaderInlineKind.Strong),
            ReaderSpan(0, 4, ReaderInlineKind.Strong), ReaderSpan(0, 1, ReaderInlineKind.Ruby("a")),
            ReaderSpan(0, 1, ReaderInlineKind.Emphasis), ReaderSpan(2, 3, ReaderInlineKind.Ruby("c")),
            ReaderSpan(2, 3, ReaderInlineKind.Strike)))
        assertEquals("abcd", styled.accessibleText(0, styled.displayText.length))
        assertTrue(styled.rubies.all { it.base.spanStyles.single().item.fontWeight == androidx.compose.ui.text.font.FontWeight.Bold })
        assertEquals(androidx.compose.ui.text.font.FontStyle.Italic, styled.rubies.first().base.spanStyles.single().item.fontStyle)
        assertEquals(androidx.compose.ui.text.style.TextDecoration.LineThrough, styled.rubies.last().base.spanStyles.single().item.textDecoration)
        val activeDocument = mutableStateOf(initialDocument)
        val activeFlow = mutableStateOf("paged")
        val restoredLocator = mutableStateOf<ReaderLocator?>(null)
        val layeredMeasurement = AtomicReference<MeasuredReaderText>()
        val overflowLayout = AtomicReference<ReaderPageLayout>()
        val maximumFragments = AtomicReference<List<ReaderRichText>>()
        val dualProof = AtomicReference<Pair<ReaderRichText, MeasuredReaderText>>()
        val dualOverflowProof = AtomicReference<Pair<ReaderRichText, MeasuredReaderText>>()
        val emojiProof = AtomicReference<Pair<ReaderRichText, MeasuredReaderText>>()
        val lastTarget = AtomicReference<ReaderLinkTarget>()
        val captured = AtomicReference<ReaderLocator>()
        val precision = AtomicReference<LocatorPrecision>()
        val links = AtomicInteger()
        val nativeSize = IntSize(192, 128)
        val settings = ReaderSettingsUiState(horizontalMargin = 0f, verticalMargin = 0f, paragraphSpacing = 0f)
        composeRule.setContent {
            ReaderTestTheme {
                val measurer = rememberTextMeasurer()
                val density = LocalDensity.current
                val style = readerBodyStyle(settings)
                val layered = remember(style, density) {
                    val prepared = readerRubyFragments(layeredRich, style, measurer, nativeSize.width, 512).single()
                    measureReaderText(prepared, 0, prepared.displayText.length, style, measurer, density, nativeSize.width)
                }
                val maximum = remember(style, density) {
                    readerRubyFragments(ReaderRichText.create("漢", maximumSpans), style, measurer, nativeSize.width, nativeSize.height)
                }
                val dual = remember(style, density) {
                    val prepared = readerRubyFragments(dualRich, style, measurer, nativeSize.width, 512).single()
                    prepared to measureReaderText(prepared, 0, prepared.displayText.length, style, measurer, density, nativeSize.width)
                }
                val dualOverflow = remember(style, density) {
                    val first = readerRubyFragments(ReaderRichText.create("AB", dualOverflowSpans), style, measurer,
                        nativeSize.width, nativeSize.height).first()
                    first to measureReaderText(first, 0, first.displayText.length, style, measurer, density, nativeSize.width)
                }
                val emoji = remember(style, density) {
                    val prepared = readerRubyFragments(ReaderRichText.create("😀B", dualSpans), style, measurer,
                        nativeSize.width, 512).single()
                    prepared to measureReaderText(prepared, 0, prepared.displayText.length, style, measurer, density, nativeSize.width)
                }
                val items = rememberReaderLayoutItems(overflowDocument)?.items ?: return@ReaderTestTheme
                val layout = rememberReaderPageLayout(overflowDocument, items, emptyMap(), settings, nativeSize, dual = false, enabled = true)
                SideEffect {
                    layeredMeasurement.set(layered)
                    overflowLayout.set(layout)
                    maximumFragments.set(maximum)
                    dualProof.set(dual)
                    dualOverflowProof.set(dualOverflow)
                    emojiProof.set(emoji)
                }
                TestReader(activeDocument.value, requestedFlow = activeFlow.value, restoredLocator = restoredLocator.value,
                    restorationGeneration = if (restoredLocator.value == null) 0L else 1L,
                    onLocatorChanged = captured::set, onLocatorPrecisionChanged = precision::set,
                    onNavigateLink = { target -> lastTarget.set(target); links.incrementAndGet() })
            }
        }
        composeRule.waitUntil(5_000) { overflowLayout.get() != null }
        val results = mutableListOf<androidx.compose.ui.text.TextLayoutResult>()
        composeRule.onNodeWithText(source).performSemanticsAction(SemanticsActions.GetTextLayoutResult) { it(results) }
        val layout = results.single()
        val rubyBounds = requireNotNull(layout.placeholderRects.single())
        assertTrue("Ruby bounds=$rubyBounds body=${layout.size} constraints=${layout.layoutInput.constraints}",
            rubyBounds.width > 0f && rubyBounds.height > 0f)
        assertTrue("Ruby bounds=$rubyBounds body=${layout.size} constraints=${layout.layoutInput.constraints}",
            rubyBounds.left >= 0f && rubyBounds.right <= layout.size.width)
        assertEquals(androidx.compose.ui.text.font.FontWeight.Bold, layout.layoutInput.text.spanStyles.first().item.fontWeight)
        val layered = composeRule.runOnIdle { requireNotNull(layeredMeasurement.get()) }
        assertEquals(2, layered.rubies.size)
        assertEquals(listOf(1, 2, 4), layered.rubies.first().annotations.map { it.sourceIndex })
        assertTrue(layered.rubies.first().annotations.zipWithNext().all { (first, next) ->
            first.y + first.layout.size.height <= next.y })
        assertEquals(layered.rubies.first().annotations.sumOf { it.layout.size.height }, layered.rubies.first().baseTopPx)
        layered.body.placeholderRects.filterNotNull().forEach { bounds ->
            assertTrue("Ruby bounds=$bounds body=${layered.body.size} constraints=${layered.body.layoutInput.constraints}",
                bounds.left >= 0 && bounds.right <= layered.body.size.width)
            assertTrue("Ruby bounds=$bounds body=${layered.body.size} constraints=${layered.body.layoutInput.constraints} lineHeight=${layered.body.layoutInput.style.lineHeight} " +
                "lineHeightStyle=${layered.body.layoutInput.style.lineHeightStyle} nativeHeights=${layered.rubies.map { it.heightPx }} " +
                "lines=${(0 until layered.body.lineCount).map { line -> Triple(layered.body.getLineTop(line), layered.body.getLineBaseline(line), layered.body.getLineBottom(line)) }}",
                bounds.top >= 0 && bounds.bottom <= layered.body.size.height)
        }
        val continued = composeRule.runOnIdle { requireNotNull(overflowLayout.get()) }
        val parts = continued.pages.flatMap { it.segments }.distinctBy { it.itemIndex to it.part }
            .mapNotNull { (it.projectedItem ?: continued.items[it.itemIndex]).richText }
        val rebuiltReadings = Array(readings.size) { StringBuilder() }
        val readingOrder = ArrayList<Int>()
        parts.forEach { part ->
            part.rubies.forEach { ruby -> ruby.measured!!.annotations.forEach { annotation ->
                rebuiltReadings[annotation.sourceIndex].append(annotation.layout.layoutInput.text.text)
                readingOrder += annotation.sourceIndex
                assertEquals(annotation.endCharacterIndex - annotation.startCharacterIndex, annotation.layout.layoutInput.text.length)
            } }
        }
        assertEquals(readings, rebuiltReadings.map { it.toString() })
        assertEquals(readings.indices.toList(), readingOrder.distinct())
        assertTrue(readingOrder.zipWithNext().all { (first, next) -> first <= next })
        assertEquals("漢字", parts.joinToString("") { it.accessibleText(0, it.displayText.length) })
        assertTrue(parts.filter { it.annotationOnly }.all { !it.hasExactPositionAt(0) })
        assertTrue(continued.pages.size > 1)
        assertTrue(continued.pages.first().positionIsExact.not())
        continued.pages.forEach { page -> page.segments.forEach { segment ->
            assertTrue(segment.measuredHeightPx in 1..nativeSize.height)
            val measurement = requireNotNull(segment.measuredText)
            val part = requireNotNull((segment.projectedItem ?: continued.items[segment.itemIndex]).richText)
            if (part.annotationOnly) {
                val bounds = requireNotNull(measurement.body.placeholderRects.single())
                val layer = measurement.rubies.single().annotations.single()
                val glyph = layer.layout.getBoundingBox(0)
                assertEquals(link, part.actionAt(Offset(bounds.left + layer.x + glyph.center.x,
                    bounds.top + layer.y + glyph.center.y), measurement, segment.startCharacterIndex))
            }
            measurement.body.placeholderRects.filterNotNull().forEach { bounds ->
                val geometry = "Ruby continuation bounds=$bounds body=${measurement.body.size} " +
                    "constraints=${measurement.body.layoutInput.constraints} viewport=$nativeSize " +
                    "item=${segment.itemIndex} range=${segment.startCharacterIndex}..${segment.endCharacterIndex} " +
                    "annotationOnly=${part.annotationOnly} nativeSizes=${measurement.rubies.map { it.widthPx to it.heightPx }} " +
                    "placeholders=${measurement.body.layoutInput.placeholders} density=${measurement.body.layoutInput.density}"
                assertTrue(geometry, bounds.left >= 0 && bounds.right <= nativeSize.width)
                assertTrue(geometry, bounds.top >= 0 && bounds.bottom <= measurement.body.size.height)
            }
        } }
        val maximum = composeRule.runOnIdle { requireNotNull(maximumFragments.get()) }
        var maximumLayerCount = 0
        var maximumHeightsFit = true
        for (partIndex in maximum.indices) {
            val rubies = maximum[partIndex].rubies
            for (rubyIndex in rubies.indices) {
                val measured = rubies[rubyIndex].measured!!
                maximumHeightsFit = maximumHeightsFit && measured.heightPx in 1..nativeSize.height
                for (annotationIndex in measured.annotations.indices) {
                    assertEquals(maximumLayerCount, measured.annotations[annotationIndex].sourceIndex)
                    maximumLayerCount++
                }
            }
        }
        assertEquals(20_000, maximumLayerCount)
        assertEquals("漢", maximum.joinToString("") { it.accessibleText(0, it.displayText.length) })
        assertTrue(maximumHeightsFit)
        composeRule.runOnIdle { activeDocument.value = layeredDocument }
        activate(source, "漢字")
        assertEquals(1, links.get())
        composeRule.runOnIdle { activeDocument.value = overflowDocument }
        val firstReading = composeRule.onNodeWithContentDescription(readings.first())
        firstReading.assertIsDisplayed()
        val action = firstReading.fetchSemanticsNode().config[SemanticsActions.CustomActions].single { it.label == "漢字" }
        composeRule.runOnIdle { assertTrue(action.action()) }
        assertEquals(2, links.get())
        composeRule.onNodeWithTag("reader-content-surface").performKeyInput { keyDown(Key.DirectionRight); keyUp(Key.DirectionRight) }
        composeRule.waitUntil { precision.get() == LocatorPrecision.DEGRADED }
        val continuationLocator = captured.get()
        assertEquals(null, continuationLocator.characterOffset)
        assertEquals(null, continuationLocator.textAnchorDigest)
        assertEquals(LocatorPrecision.DEGRADED,
            ReaderDocumentSession(overflowDocument, continuationLocator, ReaderPresentation.PAGED).position.precision)
        composeRule.runOnIdle {
            restoredLocator.value = continuationLocator
            activeFlow.value = "scroll"
        }
        composeRule.onNodeWithContentDescription(readings.first()).assertIsDisplayed()
        composeRule.onNodeWithTag("reader-document-scroll").performScrollToNode(hasText("漢字"))
        composeRule.onNodeWithText("漢字").assertIsDisplayed()
        activate("漢字", "漢字")
        assertEquals(3, links.get())
        assertEquals(LocatorPrecision.DEGRADED, precision.get())
        val (dualPrepared, dualMeasured) = composeRule.runOnIdle { requireNotNull(dualProof.get()) }
        assertEquals(listOf("A", "B"), dualPrepared.actions(0, dualPrepared.displayText.length).map { it.first })
        val readingBounds = requireNotNull(dualMeasured.body.placeholderRects.single())
        val reading = dualMeasured.rubies.single().annotations.single()
        val readingGlyph = reading.layout.getBoundingBox(0)
        assertEquals(null, dualPrepared.actionAt(Offset(readingBounds.left + reading.x + readingGlyph.center.x,
            readingBounds.top + reading.y + readingGlyph.center.y), dualMeasured))
        val (firstReadingPart, firstReadingMeasured) = composeRule.runOnIdle { requireNotNull(dualOverflowProof.get()) }
        val firstBounds = requireNotNull(firstReadingMeasured.body.placeholderRects.single())
        val firstLayer = firstReadingMeasured.rubies.single().annotations.single()
        val firstGlyph = firstLayer.layout.getBoundingBox(0)
        assertEquals(null, firstReadingPart.actionAt(Offset(firstBounds.left + firstLayer.x + firstGlyph.center.x,
            firstBounds.top + firstLayer.y + firstGlyph.center.y), firstReadingMeasured))
        assertEquals(listOf("A", "B"), firstReadingPart.actions(0, firstReadingPart.displayText.length).map { it.first })
        val (emojiPrepared, emojiMeasured) = composeRule.runOnIdle { requireNotNull(emojiProof.get()) }
        val emojiBounds = requireNotNull(emojiMeasured.body.placeholderRects.single())
        val emojiBase = requireNotNull(emojiMeasured.rubies.single().base)
        for (codePoint in 0..1) {
            val glyph = emojiBase.getBoundingBox(emojiBase.layoutInput.text.text.offsetByCodePoints(0, codePoint))
            val hit = Offset(emojiBounds.left + (emojiBounds.width - emojiBase.size.width) / 2f + glyph.center.x,
                emojiBounds.top + emojiMeasured.rubies.single().baseTopPx + glyph.center.y)
            assertEquals(ReaderInlineKind.Link(if (codePoint == 0) targetA else targetB), emojiPrepared.actionAt(hit, emojiMeasured))
        }
        fun tapDualBase(codePoint: Int, expected: ReaderLinkTarget) {
            composeRule.onNodeWithTag("reader-top-chrome").assertDoesNotExist()
            val node = composeRule.onNodeWithText("AB")
            val nativeLayouts = mutableListOf<androidx.compose.ui.text.TextLayoutResult>()
            node.performSemanticsAction(SemanticsActions.GetTextLayoutResult) { it(nativeLayouts) }
            val bounds = requireNotNull(nativeLayouts.single().placeholderRects.single())
            val base = requireNotNull(dualMeasured.rubies.single().base)
            val glyph = base.getBoundingBox(base.layoutInput.text.text.offsetByCodePoints(0, codePoint))
            node.performTouchInput { click(Offset(bounds.left + (bounds.width - base.size.width) / 2f + glyph.center.x,
                bounds.bottom - base.size.height + glyph.center.y)) }
            composeRule.runOnIdle { assertEquals(expected, lastTarget.get()) }
        }
        composeRule.runOnIdle {
            restoredLocator.value = null
            activeFlow.value = "paged"
            activeDocument.value = dualDocument
        }
        // Prepare unobstructed native hits without tapping linked overflow content.
        composeRule.onNodeWithTag("reader-content-surface").performSemanticsAction(SemanticsActions.OnClick) {
            it()
        }
        tapDualBase(0, targetA)
        tapDualBase(1, targetB)
        assertEquals(5, links.get())
        composeRule.runOnIdle {
            activeFlow.value = "scroll"
            activeDocument.value = dualOverflowDocument
        }
        composeRule.onNodeWithTag("reader-document-scroll").performScrollToNode(hasText("AB"))
        tapDualBase(0, targetA)
        tapDualBase(1, targetB)
        assertEquals(7, links.get())
    }

    @Test
    fun measuredPagesPackRichBlocksAndSplitTallTableRowsWithoutLosingCellText() {
        val firstCell = (1..80).joinToString("\n") { "甲😀第${it}行" }
        val secondCell = (1..100).joinToString("\n") { "第二列${it}行" }
        val blocks = listOf(
            ReaderBlock.Paragraph("short-a", "短段一"),
            ReaderBlock.Paragraph("short-b", "短段二"),
            ReaderBlock.Quote("quote", "引用 " + "甲😀乙".repeat(30), attribution = "作者"),
            ReaderBlock.Listing("list", ordered = true, items = listOf(
                ReaderListItem("item", listOf(ReaderBlock.Paragraph("listed", "列表正文"))),
            )),
            ReaderBlock.Table("table", listOf(ReaderTableRow(listOf(
                ReaderTableCell(firstCell), ReaderTableCell(secondCell),
            )))),
            ReaderBlock.Paragraph("after-table", "表格后的完整正文"),
        )
        val document = document(blocks)
        val measured = AtomicReference<ReaderPageLayout>()
        val pageSize = IntSize(360, 240)
        val settings = ReaderSettingsUiState(horizontalMargin = 16f, verticalMargin = 12f, paragraphSpacing = 8f)
        composeRule.setContent {
            ReaderTestTheme {
                val items = rememberReaderLayoutItems(document)?.items ?: return@ReaderTestTheme
                val layout = rememberReaderPageLayout(document, items, emptyMap(), settings, pageSize, dual = false, enabled = true)
                SideEffect { measured.set(layout) }
            }
        }
        composeRule.waitUntil(5_000) { measured.get() != null }
        val layout = composeRule.runOnIdle { requireNotNull(measured.get()) }
        val allSegments = layout.pages.flatMap { it.segments }
        assertTrue(layout.pages.first().segments.size >= 2)
        val tableSegments = allSegments.filter { layout.items[it.itemIndex].kind == ReaderLayoutItemKind.TABLE_ROW }
        assertTrue("A tall row must continue over real pages rather than be clipped", tableSegments.size > 1)
        for ((column, expected) in listOf(firstCell, secondCell).withIndex()) {
            val actual = tableSegments.joinToString("") { segment ->
                val cell = segment.tableCells[column]
                cell.richText.accessibleText(cell.start, cell.end)
            }
            assertEquals(expected, actual)
        }
        val density = androidx.test.platform.app.InstrumentationRegistry.getInstrumentation().targetContext.resources.displayMetrics.density
        val height = pageSize.height - (settings.verticalMargin * density).toInt() * 2
        val spacing = (settings.paragraphSpacing * density).toInt()
        layout.pages.forEach { page ->
            assertTrue("The measured content must fit its page", page.segments.sumOf { it.measuredHeightPx } +
                spacing * (page.segments.size - 1) <= height + 2)
            page.segments.forEach { segment ->
                segment.measuredText?.let { assertTrue(it.body.size.height <= segment.measuredHeightPx) }
                val text = layout.items[segment.itemIndex].richText?.displayText?.text ?: return@forEach
                assertTrue(segment.startCharacterIndex == text.length || !Character.isLowSurrogate(text[segment.startCharacterIndex]))
                assertTrue(segment.endCharacterIndex == text.length || !Character.isLowSurrogate(text[segment.endCharacterIndex]))
            }
        }
        assertTrue(allSegments.any { layout.items[it.itemIndex].block.blockId == "after-table" })
        val firstTablePage = layout.pages.indexOfFirst { page -> page.segments.any { it.tableCells.isNotEmpty() } }
        val secondColumnStart = firstCell.codePointCount(0, firstCell.length) + 1
        assertEquals("A second-column anchor must not jump to the page where column one ends",
            firstTablePage, layout.pageIndexFor(4, secondColumnStart))
    }

    @Test
    fun duplicateMetadataAnchorsRestoreTheFirstPageAndOrdinaryPageBoundariesRemainDistinct() {
        val layout = ReaderPageLayout(emptyList(), listOf(
            ReaderPage(emptyList(), 0, 0), ReaderPage(emptyList(), 0, 0),
            ReaderPage(emptyList(), 0, 20), ReaderPage(emptyList(), 1, 0),
        ))
        assertEquals(0, layout.pageIndexFor(0, 0))
        assertEquals(1, layout.pageIndexFor(0, 19))
        assertEquals(2, layout.pageIndexFor(0, 20))
        assertEquals(3, layout.pageIndexFor(1, 0))
        val position = ReaderPosition.fromPageIndex(4, 5, 2)
        assertEquals(5, position.page)
        assertEquals(null, position.adjacentPage(1))
        assertEquals(3, position.adjacentPage(-1)?.page)
        val oddRestoredPosition = ReaderPosition.fromPageIndex(1, 5, 2)
        assertEquals(1, oddRestoredPosition.adjacentPage(-1)?.page)
    }

    @Test
    fun notePreviewReturnsToItsExactOriginWithoutProgressWritesAndHostLinksDispatchOnce() {
        val text = "正文 注释 外链 跨章 内部"
        val external = ReaderLinkTarget.ExternalHttps("https://example.test/reference")
        val crossContent = ReaderLinkTarget.Internal("next", "opening")
        val spans = listOf(
            span(text, "注释", ReaderInlineKind.NoteReference("note-1")),
            span(text, "外链", ReaderInlineKind.Link(external)),
            span(text, "跨章", ReaderInlineKind.Link(crossContent)),
            span(text, "内部", ReaderInlineKind.Link(ReaderLinkTarget.Internal("section", "ending"))),
        )
        val document = document(listOf(ReaderBlock.Paragraph("origin", text, spans)) +
            (1..30).map { ReaderBlock.Paragraph("filler-$it", "段落 $it " + "正文".repeat(100)) } + listOf(
                ReaderBlock.Note("note", "note-1", "1", listOf(ReaderBlock.Paragraph("note-body", "注释的完整正文"))),
                ReaderBlock.Paragraph("ending", "内部锚点正文", anchorId = "ending"),
            ))
        val origin = ReaderDocumentSession(document, null, ReaderPresentation.PAGED).navigateToBlock(0).locator
        val restored = mutableStateOf(origin)
        val generation = mutableStateOf(0L)
        val writes = AtomicInteger()
        val links = mutableListOf<ReaderLinkTarget>()
        val returned = AtomicReference<ReaderLocator>()
        composeRule.setContent {
            ReaderTestTheme {
                TestReader(document, restoredLocator = restored.value, restorationGeneration = generation.value,
                    onLocatorChanged = { writes.incrementAndGet() }, onNavigateLink = { links += it },
                    onReturnToOrigin = { target -> returned.set(target); restored.value = target; generation.value++ })
            }
        }
        activate(text, "注释")
        composeRule.onNodeWithText("注释的完整正文").assertIsDisplayed()
        assertEquals(0, writes.get())
        composeRule.onNodeWithTag("reader-return-origin").performClick()
        composeRule.onNodeWithText(text).assertIsDisplayed()
        assertEquals(origin.bookmarkPositionKey(), returned.get().bookmarkPositionKey())
        assertEquals(0, writes.get())
        activate(text, "外链")
        activate(text, "跨章")
        composeRule.runOnIdle { assertEquals(listOf(external, crossContent), links) }
        activate(text, "内部")
        composeRule.onNodeWithText("内部锚点正文").assertIsDisplayed()
        assertEquals(1, writes.get())
        composeRule.onNodeWithTag("reader-return-origin").performClick()
        composeRule.onNodeWithText(text).assertIsDisplayed()
        assertEquals(origin.bookmarkPositionKey(), returned.get().bookmarkPositionKey())
    }

    @Test
    fun einkMeasuredPagesAndDualPreserveLocatorAndStandardRequestedFlow() {
        val document = document(listOf(ReaderBlock.Paragraph("long", "甲😀乙正文。".repeat(1500))))
        val initial = ReaderDocumentSession(document, null, ReaderPresentation.SCROLL).navigateToBlock(0, 250).locator
        val environment = mutableStateOf(environment(DisplayProfile.STANDARD))
        val writes = AtomicInteger()
        val flowWrites = AtomicInteger()
        val current = AtomicReference<ReaderLocator>()
        val captured = AtomicReference<ReaderLocator>()
        composeRule.setContent {
            DeviceConfigurationOverride(DeviceConfigurationOverride.ForcedSize(DpSize(840.dp, 760.dp))) {
                ReaderTestTheme(environment.value) {
                    TestReader(document, requestedFlow = "scroll", restoredLocator = initial,
                        onLocatorChanged = { current.set(it); writes.incrementAndGet() },
                        onToggleBookmark = captured::set, onFlowOverrideChanged = { flowWrites.incrementAndGet() })
                }
            }
        }
        composeRule.onNodeWithTag("reader-document-scroll").assertIsDisplayed()
        composeRule.runOnIdle { environment.value = environment(DisplayProfile.EINK) }
        composeRule.onNodeWithTag("reader-page-column-0").assertIsDisplayed()
        composeRule.onNodeWithContentDescription("添加书签").performClick()
        assertEquals(initial.bookmarkPositionKey(), captured.get().bookmarkPositionKey())
        assertEquals(0, writes.get())
        composeRule.onNodeWithTag("reader-content-surface").performKeyInput { keyDown(Key.VolumeDown); keyUp(Key.VolumeDown) }
        composeRule.waitUntil { writes.get() == 1 }
        assertTrue(requireNotNull(current.get().characterOffset) > 250)
        assertEquals(1, composeRule.onAllNodesWithTag("reader-page-column-0").fetchSemanticsNodes().size)
        composeRule.onNodeWithTag("reader-bottom-action-设置").performClick()
        composeRule.onNodeWithTag("reader-settings-page").assertIsDisplayed()
        composeRule.onNodeWithTag("reader-eink-project-page").assertIsDisplayed().performClick()
        composeRule.onNodeWithTag("reader-eink-option-dual").assertIsDisplayed().performClick()
        pressBack()
        composeRule.onNodeWithTag("reader-page-column-1").assertIsDisplayed()
        assertEquals(1, writes.get())
        val before = requireNotNull(current.get().characterOffset)
        composeRule.onNodeWithTag("reader-content-surface").performKeyInput { keyDown(Key.VolumeDown); keyUp(Key.VolumeDown) }
        composeRule.waitUntil { writes.get() == 2 }
        assertTrue(requireNotNull(current.get().characterOffset) > before)
        composeRule.runOnIdle { environment.value = environment(DisplayProfile.STANDARD) }
        composeRule.onNodeWithTag("reader-document-scroll").assertIsDisplayed()
        composeRule.onNodeWithContentDescription("添加书签").performClick()
        assertEquals(current.get().bookmarkPositionKey(), captured.get().bookmarkPositionKey())
        assertEquals(0, flowWrites.get())
        assertEquals(2, writes.get())
    }

    @Test
    fun publicationIllustrationsUsePublicGrayscaleFilterOnlyForEink() {
        val bitmap = Bitmap.createBitmap(16, 16, Bitmap.Config.ARGB_8888).apply { eraseColor(android.graphics.Color.RED) }
        val image = ReaderBlock.Image("illustration", ReaderResourceRef.Local(
            publicationId, "87654321-4321-4321-4321-cba987654321", "image/png", "a".repeat(64),
        ), altText = "colour illustration", width = 16, height = 16)
        val document = document(listOf(image))
        val environment = mutableStateOf(environment(DisplayProfile.EINK))
        composeRule.setContent {
            ReaderTestTheme(environment.value) { TestReader(document, imageStates = mapOf(image.blockId to CoverUiState.Ready(bitmap))) }
        }
        val imageNode = composeRule.onNodeWithContentDescription("colour illustration")
        val monochrome = imageNode.captureToImage().toPixelMap()
        val gray = monochrome[monochrome.width / 2, monochrome.height / 2]
        assertEquals(gray.red, gray.green, 0.01f)
        assertEquals(gray.green, gray.blue, 0.01f)
        composeRule.runOnIdle { environment.value = environment(DisplayProfile.STANDARD) }
        val coloured = imageNode.captureToImage().toPixelMap()
        val red = coloured[coloured.width / 2, coloured.height / 2]
        assertTrue(red.red > red.green + 0.5f && red.red > red.blue + 0.5f)
    }

    @Test
    fun singleLongPostScrollSeekUsesLiveBodyLinesAndPreservesCancelAndSingleCommit() {
        val prose = (1..180).joinToString("\n") { "𠮷第${it}行：正文语义位置必须跟随实际显示的这一行，不计作者、楼层或时间。" }
        val paragraph = ReaderBlock.Paragraph("long-post-body", prose)
        val post = ReaderBlock.Post("long-post", "long-pid", authorId = "owner", authorName = "Long-post author",
            floor = 12, createdAt = "2026-11-06T12:34:00+08:00", blocks = listOf(paragraph))
        val forum = ReaderDocument(
            DocumentIdentity(BookIdentity.Remote("org.tsuyomi.fixture", "single-long-preview"), "physical-1", "r1"),
            "Mounted single-post preview", listOf(post), kind = org.tsuyomi.shared.sourcecontract.ReaderDocumentKind.THREAD_PAGE)
        val originOffset = prose.codePointCount(0, prose.indexOf("𠮷第16行"))
        val origin = ReaderDocumentSession(forum, null, ReaderPresentation.SCROLL).navigateToBlock(0, originOffset).locator
        val writes = mutableListOf<ReaderLocator>()
        val captured = AtomicReference<ReaderLocator>()
        composeRule.setContent { ReaderTestTheme {
            TestReader(forum, requestedFlow = "scroll", restoredLocator = origin,
                onLocatorChanged = { writes += it }, onToggleBookmark = captured::set)
        } }
        val body = composeRule.onNodeWithTag("reader-document-scroll")
        val originViewport = body.fetchSemanticsNode().config[SemanticsProperties.VerticalScrollAxisRange].value()
        val originLine = mountedForumLine(forum)
        val slider = composeRule.onNodeWithTag("reader-chapter-progress-slider")
        slider.performTouchInput { down(Offset(width * 0.2f, centerY)); moveTo(Offset(width * 0.35f, centerY)) }
        val earlyLine = mountedForumLine(forum)
        slider.performTouchInput { moveTo(Offset(width * 0.75f, centerY)) }
        val laterLine = mountedForumLine(forum)
        assertTrue("One post must expose different live body lines during scrub", laterLine.startCodePoint > earlyLine.endCodePoint)
        composeRule.onNodeWithContentDescription("添加书签").performSemanticsAction(SemanticsActions.OnClick) { assertTrue(it()) }
        assertEquals(origin.bookmarkPositionKey(), captured.get().bookmarkPositionKey())
        composeRule.runOnIdle { assertTrue("Holding seek must not write progress", writes.isEmpty()) }
        pressBack()
        slider.performTouchInput { up() }
        assertEquals(originViewport, body.fetchSemanticsNode().config[SemanticsProperties.VerticalScrollAxisRange].value(), 0f)
        assertEquals(originLine, mountedForumLine(forum))
        composeRule.onNodeWithContentDescription("添加书签").performClick()
        assertEquals(origin.bookmarkPositionKey(), captured.get().bookmarkPositionKey())
        composeRule.runOnIdle { assertTrue(writes.isEmpty()) }

        slider.performTouchInput { down(Offset(width * 0.2f, centerY)); moveTo(Offset(width * 0.75f, centerY)) }
        val releasedLine = mountedForumLine(forum)
        composeRule.runOnIdle { assertTrue(writes.isEmpty()) }
        slider.performTouchInput { up() }
        composeRule.waitUntil { writes.size == 1 }
        assertLocatorOnMountedLine(writes.single(), releasedLine)
        assertEquals(releasedLine, mountedForumLine(forum))

        // Real direct track taps also release exactly once, without needing a hold/drag.
        slider.performTouchInput { click(Offset(width * 0.25f, centerY)) }
        composeRule.waitUntil { writes.size == 2 }
        val tappedEarly = mountedForumLine(forum)
        val earlyLocator = composeRule.runOnIdle { writes.last() }
        assertLocatorOnMountedLine(earlyLocator, tappedEarly)
        slider.performTouchInput { click(Offset(width * 0.75f, centerY)) }
        composeRule.waitUntil { writes.size == 3 }
        val tappedLater = mountedForumLine(forum)
        composeRule.runOnIdle {
            assertLocatorOnMountedLine(writes.last(), tappedLater)
            assertTrue(requireNotNull(writes.last().characterOffset) > requireNotNull(earlyLocator.characterOffset))
            assertTrue(tappedLater.startCodePoint > tappedEarly.endCodePoint)
            assertEquals(3, writes.size)
        }
    }

    @Test
    fun forumScrollReplyPreviewReusesMountedBodyAcrossImageReadinessAndCommitsOnce() {
        val forum = forumPreviewDocument()
        val states = mutableStateOf<Map<String, CoverUiState>>(emptyMap())
        val writes = mutableListOf<ReaderLocator>()
        val requests = mutableMapOf<String, Int>()
        val captured = AtomicReference<ReaderLocator>()
        val origin = ReaderDocumentSession(forum, null, ReaderPresentation.SCROLL).navigateToBlock(2).locator
        composeRule.setContent { ReaderTestTheme {
            TestReader(forum, requestedFlow = "scroll", restoredLocator = origin, imageStates = states.value,
                onLocatorChanged = { writes += it }, onToggleBookmark = captured::set,
                onImageVisible = { requests[it.blockId] = (requests[it.blockId] ?: 0) + 1 })
        } }
        val slider = composeRule.onNodeWithTag("reader-chapter-progress-slider")
        slider.performTouchInput { down(Offset(width * 0.15f, centerY)) }
        var previewLine: MountedForumLine? = null
        for (fraction in listOf(0.35f, 0.65f, 0.85f)) {
            slider.performTouchInput { moveTo(Offset(width * fraction, centerY)) }
            val line = mountedForumLine(forum)
            previewLine = line
            val bodyNode = composeRule.onNodeWithText(line.paragraph.text).assertIsDisplayed()
            val mountedBodyId = bodyNode.fetchSemanticsNode().id
            val requestedImages = composeRule.runOnIdle { requests.keys.toList() }
            assertTrue("The real mounted stream must have requested an illustration", requestedImages.isNotEmpty())
            val mountCounts = composeRule.runOnIdle { requests.toMap() }
            val bitmap = Bitmap.createBitmap(100, 180, Bitmap.Config.ARGB_8888)
            composeRule.runOnIdle {
                states.value = states.value + requestedImages.associateWith { CoverUiState.Ready(bitmap) }
            }
            assertEquals(mountedBodyId, bodyNode.assertIsDisplayed().fetchSemanticsNode().id)
            assertEquals(line, mountedForumLine(forum))
            composeRule.runOnIdle {
                states.value = states.value + requestedImages.associateWith { CoverUiState.StaleReady(bitmap, "fixture") }
            }
            assertEquals(mountedBodyId, bodyNode.assertIsDisplayed().fetchSemanticsNode().id)
            composeRule.runOnIdle {
                mountCounts.forEach { (id, count) -> assertEquals(count, requests.getValue(id)) }
                assertTrue(writes.isEmpty())
            }
        }
        // The slider still owns pointer 0; invoke the bookmark's accessible action without a second DOWN.
        composeRule.onNodeWithContentDescription("添加书签").performSemanticsAction(SemanticsActions.OnClick) { assertTrue(it()) }
        assertEquals(origin.bookmarkPositionKey(), captured.get().bookmarkPositionKey())
        slider.performTouchInput { up() }
        composeRule.waitUntil { writes.size == 1 }
        composeRule.onNodeWithContentDescription("添加书签").performClick()
        composeRule.runOnIdle {
            assertLocatorOnMountedLine(writes.single(), requireNotNull(previewLine))
            assertEquals(writes.single().bookmarkPositionKey(), captured.get().bookmarkPositionKey())
            assertTrue("Mounted preview must not request every admitted reply image", requests.size < forum.blocks.size)
        }
    }

    @Test
    fun forumScrollReplyPreviewCancelRestoresExactViewportAndFlowRebuildRejectsRelease() {
        val forum = forumPreviewDocument()
        val flow = mutableStateOf("scroll")
        val writes = mutableListOf<ReaderLocator>()
        val captured = AtomicReference<ReaderLocator>()
        val origin = ReaderDocumentSession(forum, null, ReaderPresentation.SCROLL).navigateToBlock(2, 180).locator
        val originBody = ((forum.blocks[2] as ReaderBlock.Post).blocks.last() as ReaderBlock.Paragraph).text
        composeRule.setContent { ReaderTestTheme {
            TestReader(forum, requestedFlow = flow.value, restoredLocator = origin,
                onLocatorChanged = { writes += it }, onToggleBookmark = captured::set)
        } }
        val originTop = composeRule.onNodeWithText(originBody).fetchSemanticsNode().positionInRoot.y
        val slider = composeRule.onNodeWithTag("reader-chapter-progress-slider")
        repeat(2) {
            slider.performTouchInput { down(Offset(width * 0.2f, centerY)); moveTo(Offset(width * 0.75f, centerY)) }
            val previewLine = mountedForumLine(forum)
            assertTrue("Preview must move to another post's canonical body", previewLine.post.postId != origin.blockId)
            pressBack()
            slider.performTouchInput { up() }
            assertEquals(originTop, composeRule.onNodeWithText(originBody).fetchSemanticsNode().positionInRoot.y, 0.5f)
            composeRule.onNodeWithContentDescription("添加书签").performClick()
            assertEquals(origin.bookmarkPositionKey(), captured.get().bookmarkPositionKey())
            composeRule.runOnIdle { assertTrue(writes.isEmpty()) }
        }
        slider.performTouchInput { down(Offset(width * 0.2f, centerY)); moveTo(Offset(width * 0.75f, centerY)) }
        composeRule.runOnIdle { flow.value = "paged" }
        composeRule.onNodeWithTag("reader-page-column-0").assertIsDisplayed()
        slider.performTouchInput { up() }
        composeRule.onNodeWithContentDescription("添加书签").performClick()
        assertEquals(origin.bookmarkPositionKey(), captured.get().bookmarkPositionKey())
        composeRule.runOnIdle { assertTrue(writes.isEmpty()) }
    }

    @Test
    fun forumPagedReplyPreviewSurvivesFixedAvatarDecodeWithoutRetiringRelease() {
        val forum = forumPreviewDocument()
        val presentation = forum.blocks.map { block ->
            val post = block as ReaderBlock.Post
            org.tsuyomi.shared.sourcecontract.ForumPostPresentation(post.postId, "https://forum.example/${post.postId}/avatar.png", null)
        }
        val states = mutableStateOf<Map<String, CoverUiState>>(emptyMap())
        val writes = mutableListOf<ReaderLocator>()
        composeRule.setContent { ReaderTestTheme {
            TestReader(forum, postPresentation = presentation, imageStates = states.value, onLocatorChanged = { writes += it })
        } }
        val slider = composeRule.onNodeWithTag("reader-chapter-progress-slider")
        slider.performTouchInput { down(Offset(width * 0.2f, centerY)); moveTo(Offset(width * 0.75f, centerY)) }
        val heldProgress = slider.fetchSemanticsNode().config[SemanticsProperties.ProgressBarRangeInfo].current
        composeRule.runOnIdle {
            states.value = presentation.associate { decoration ->
                org.tsuyomi.shared.sourcecontract.forumDecorationImageId(decoration.postId) to
                    CoverUiState.Ready(Bitmap.createBitmap(100, 180, Bitmap.Config.ARGB_8888))
            } + ("image-0" to CoverUiState.Ready(Bitmap.createBitmap(200, 200, Bitmap.Config.ARGB_8888)))
        }
        assertEquals(heldProgress, slider.fetchSemanticsNode().config[SemanticsProperties.ProgressBarRangeInfo].current, 0f)
        composeRule.runOnIdle { assertTrue(writes.isEmpty()) }
        slider.performTouchInput { up() }
        composeRule.waitUntil { writes.size == 1 }
    }

    @Test
    fun forumStoryEndLabelRequiresMountedEndAndNeverChangesCanonicalPosition() {
        val forum = forumPreviewDocument()
        val label = mutableStateOf<String?>("正文已完结")
        val writes = mutableListOf<ReaderLocator>()
        val captured = AtomicReference<ReaderLocator>()
        composeRule.setContent { ReaderTestTheme {
            TestReader(forum, storyEndLabel = label.value, onLocatorChanged = { writes += it }, onToggleBookmark = captured::set)
        } }
        assertEquals(0, composeRule.onAllNodes(hasText("正文已完结")).fetchSemanticsNodes().size)
        composeRule.onNodeWithTag("reader-chapter-progress-slider")
            .performSemanticsAction(SemanticsActions.SetProgress) { it(100f) }
        composeRule.onNodeWithText("正文已完结").assertIsDisplayed()
        composeRule.onNodeWithContentDescription("添加书签").performClick()
        val committed = captured.get()
        val mountedPageId = composeRule.onNodeWithTag("reader-page-column-0").fetchSemanticsNode().id
        composeRule.runOnIdle {
            assertEquals(1, writes.size)
            assertEquals((forum.blocks.last() as ReaderBlock.Post).postId, committed.blockId)
            label.value = null
        }
        assertEquals(0, composeRule.onAllNodes(hasText("正文已完结")).fetchSemanticsNodes().size)
        assertEquals(mountedPageId, composeRule.onNodeWithTag("reader-page-column-0").fetchSemanticsNode().id)
        composeRule.onNodeWithContentDescription("添加书签").performClick()
        assertEquals(committed.bookmarkPositionKey(), captured.get().bookmarkPositionKey())
        composeRule.runOnIdle { assertEquals(1, writes.size) }
    }

    @Test
    fun latePixelsKeepTheHeldMappingAndReleaseTheMeasuredTargetOnce() {
        val image = ReaderBlock.Image("illustration", ReaderResourceRef.RemoteHttps("https://example.test/image.png"), width = 100, height = 100)
        val document = document(listOf(image) + (1..40).map { ReaderBlock.Paragraph("p-$it", "正文".repeat(100)) })
        val states = mutableStateOf<Map<String, CoverUiState>>(emptyMap())
        val writes = AtomicInteger()
        val captured = AtomicReference<ReaderLocator>()
        composeRule.setContent { ReaderTestTheme {
            TestReader(document, imageStates = states.value, onLocatorChanged = { writes.incrementAndGet() }, onToggleBookmark = captured::set)
        } }
        val slider = composeRule.onNodeWithTag("reader-chapter-progress-slider")
        slider.performTouchInput { down(Offset(width * 0.2f, centerY)); moveTo(Offset(width * 0.8f, centerY)) }
        val held = slider.fetchSemanticsNode().config[SemanticsProperties.ProgressBarRangeInfo].current
        composeRule.runOnIdle {
            states.value = mapOf(image.blockId to CoverUiState.Ready(Bitmap.createBitmap(100, 500, Bitmap.Config.ARGB_8888)))
        }
        composeRule.waitForIdle()
        assertEquals(held, slider.fetchSemanticsNode().config[SemanticsProperties.ProgressBarRangeInfo].current, 0f)
        slider.performTouchInput { up() }
        composeRule.onNodeWithContentDescription("添加书签").performClick()
        assertEquals(1, writes.get())
        assertTrue(requireNotNull(captured.get().chapterProgress) > 0.5)
    }

    @Test
    fun offPageImageStateDoesNotRemountMountedPageAndSameSizePreservesSizes() {
        val store = ReaderImageStore()
        val offPageImage = ReaderBlock.Image("off-page-image", ReaderResourceRef.RemoteHttps("https://example.test/offpage.png"),
            width = 100, height = 120)
        val doc = document(listOf(
            ReaderBlock.Paragraph("opening", "首页固定正文。".repeat(40)),
            ReaderBlock.Paragraph("gap", "填充翻页内容。".repeat(120)),
            offPageImage,
        ))
        val initialBitmap = Bitmap.createBitmap(100, 120, Bitmap.Config.ARGB_8888)
        store.replaceAll(mapOf("off-page-image" to CoverUiState.Loading(FallbackSpec("Off-page", null))))
        composeRule.setContent { ReaderTestTheme {
            ReaderSurface(
                document = doc,
                auxiliarySheetState = rememberReaderAuxiliarySheetState(doc.identity.book),
                restoredLocator = null,
                restorationGeneration = 0L,
                onLocatorChanged = { _, _ -> },
                navigationTargets = listOf(ReaderNavigationTarget(doc.identity.contentId, doc.title)),
                currentContentId = doc.identity.contentId,
                bookmarks = emptyList(),
                onToggleBookmark = {},
                onRemoveBookmark = {},
                onSelectBookmark = {},
                requestedFlow = "paged",
                hasFlowOverride = false,
                onFlowOverrideChanged = {},
                onSelectContent = {},
                onNavigateLink = {},
                onNavigateUp = {},
                onReturnToOrigin = {},
                imageStore = store,
                preferences = PortableReaderPreferences(flow = "paged"),
            )
        } }
        composeRule.waitForIdle()
        val columnIdBefore = composeRule.onNodeWithTag("reader-page-column-0").fetchSemanticsNode().id
        composeRule.runOnIdle {
            store.replaceAll(mapOf("off-page-image" to CoverUiState.Ready(initialBitmap)))
        }
        composeRule.waitForIdle()
        val sizesAfterFirstReady = store.sizes
        assertEquals(1, sizesAfterFirstReady.size)
        assertEquals(columnIdBefore, composeRule.onNodeWithTag("reader-page-column-0").fetchSemanticsNode().id)

        val sameSizeReplacement = Bitmap.createBitmap(100, 120, Bitmap.Config.ARGB_8888)
        composeRule.runOnIdle {
            store.replaceAll(mapOf("off-page-image" to CoverUiState.Ready(sameSizeReplacement)))
        }
        composeRule.waitForIdle()
        org.junit.Assert.assertSame(sizesAfterFirstReady, store.sizes)
        assertEquals(columnIdBefore, composeRule.onNodeWithTag("reader-page-column-0").fetchSemanticsNode().id)

        // O(1) put/remove and clear() reset sizes and slots cleanly.
        val nextBitmap = Bitmap.createBitmap(140, 180, Bitmap.Config.ARGB_8888)
        composeRule.runOnIdle {
            store.clear()
            assertTrue(store.sizes.isEmpty())
            assertEquals(null, store["off-page-image"])
            store.put("off-page-image", CoverUiState.Ready(nextBitmap))
            assertEquals(IntSize(140, 180), store.sizes["off-page-image"])
            store.remove("off-page-image")
            assertEquals(null, store["off-page-image"])
            assertEquals(IntSize(140, 180), store.sizes["off-page-image"])
        }
    }

    @Test
    fun compatMapImageStatesScopeResetsAcrossDocumentReplacement() {
        val compatDoc1 = document(listOf(
            ReaderBlock.Image("shared-img", ReaderResourceRef.RemoteHttps("https://example.test/1.png"), "Compat Art"),
            ReaderBlock.Paragraph("tail", "尾巴正文紧随其后。"),
        ))
        val compatDoc2 = compatDoc1.copy(identity = compatDoc1.identity.copy(contentId = "chapter-2"))
        val compatDoc = mutableStateOf(compatDoc1)
        val tallBitmap = Bitmap.createBitmap(200, 1600, Bitmap.Config.ARGB_8888)
        val compatStates = mutableStateOf<Map<String, CoverUiState>>(mapOf("shared-img" to CoverUiState.Ready(tallBitmap)))
        composeRule.setContent {
            ReaderTestTheme {
                TestReader(compatDoc.value, requestedFlow = "paged", imageStates = compatStates.value)
            }
        }
        composeRule.waitUntil(5_000) {
            composeRule.onNodeWithTag("reader-reading-info").fetchSemanticsNode()
                .config[SemanticsProperties.StateDescription].contains("1 / 2 页")
        }
        composeRule.runOnIdle {
            compatDoc.value = compatDoc2
            compatStates.value = emptyMap()
        }
        composeRule.onNodeWithText("尾巴正文紧随其后。").assertIsDisplayed()
    }
    @Test
    fun replacingTheDocumentDuringADragRejectsRetiredReleaseCallbacks() {
        val first = document(listOf(ReaderBlock.Paragraph("old", "正文".repeat(6000))))
        val replacement = first.copy(identity = first.identity.copy(contentId = "replacement"),
            blocks = listOf(ReaderBlock.Paragraph("new", "替换后的正文")))
        val active = mutableStateOf(first)
        val writes = mutableListOf<ReaderLocator>()
        composeRule.setContent { ReaderTestTheme { TestReader(active.value, onLocatorChanged = { writes += it }) } }
        val body = composeRule.onNodeWithTag("reader-content-surface")
        composeRule.mainClock.autoAdvance = false
        try {
            body.performTouchInput {
                down(Offset(width * 0.85f, centerY))
                moveTo(Offset(width * 0.45f, centerY))
            }
            androidx.test.platform.app.InstrumentationRegistry.getInstrumentation().runOnMainSync { active.value = replacement }
            composeRule.mainClock.advanceTimeByFrame()
            body.performTouchInput { up() }
            composeRule.mainClock.advanceTimeBy(500)
        } finally {
            composeRule.mainClock.autoAdvance = true
        }
        composeRule.onNodeWithText("替换后的正文").assertIsDisplayed()
        composeRule.runOnIdle { assertTrue(writes.isEmpty()) }
    }

    @Test
    fun tableBookmarksRestoreTheSecondColumnLineWithoutAProgressWrite() {
        val left = (1..80).joinToString("\n") { "左列${it}行" }
        val right = (1..100).joinToString("\n") { "右列${it}行" }
        val table = ReaderBlock.Table("table", listOf(ReaderTableRow(listOf(ReaderTableCell(left), ReaderTableCell(right)))))
        val document = document(listOf(table))
        val offset = left.codePointCount(0, left.length) + 1 + right.codePointCount(0, right.indexOf("右列60行"))
        val locator = ReaderDocumentSession(document, null, ReaderPresentation.SCROLL).navigateToBlock(0, offset).locator
        val writes = AtomicInteger()
        val captured = AtomicReference<ReaderLocator>()
        composeRule.setContent {
            DeviceConfigurationOverride(DeviceConfigurationOverride.ForcedSize(DpSize(420.dp, 760.dp))) {
                ReaderTestTheme { TestReader(document, requestedFlow = "scroll", restoredLocator = locator,
                    onLocatorChanged = { writes.incrementAndGet() }, onToggleBookmark = captured::set) }
            }
        }
        val cell = composeRule.onNodeWithText(right)
        val layouts = mutableListOf<androidx.compose.ui.text.TextLayoutResult>()
        cell.performSemanticsAction(SemanticsActions.GetTextLayoutResult) { it(layouts) }
        val layout = layouts.single()
        val line = layout.getLineForOffset(right.indexOf("右列60行"))
        val position = cell.fetchSemanticsNode().positionInRoot.y + layout.getLineTop(line)
        val viewport = composeRule.onNodeWithTag("reader-document-scroll").fetchSemanticsNode().boundsInRoot
        assertTrue(position >= viewport.top - 1f && position + layout.getLineBottom(line) - layout.getLineTop(line) <= viewport.bottom + 1f)
        composeRule.onNodeWithContentDescription("添加书签").performClick()
        assertEquals(locator.bookmarkPositionKey(), captured.get().bookmarkPositionKey())
        assertEquals(0, writes.get())
    }

    @Test
    fun wideTablesKeepReadableColumnsAndRestoreTheSameColumnAcrossRowsAndProfiles() {
        val table = ReaderBlock.Table("wide", listOf(
            ReaderTableRow((0..15).map { ReaderTableCell(if (it == 15) "头尾" else "表头$it", header = true) }),
            ReaderTableRow((0..15).map { ReaderTableCell(if (it == 15) "末列😀" else "数据$it") }),
        ))
        val document = document(listOf(table))
        val canonical = table.canonicalAnchorText()
        val offset = canonical.codePointCount(0, canonical.indexOf("末列😀"))
        val locator = ReaderDocumentSession(document, null, ReaderPresentation.PAGED).navigateToBlock(0, offset).locator
        val profile = mutableStateOf(DisplayProfile.STANDARD)
        val captured = AtomicReference<ReaderLocator>()
        val writes = AtomicInteger()
        composeRule.setContent {
            DeviceConfigurationOverride(DeviceConfigurationOverride.ForcedSize(DpSize(360.dp, 760.dp))) {
                ReaderTestTheme(environment(profile.value)) { TestReader(document, restoredLocator = locator,
                    onLocatorChanged = { writes.incrementAndGet() }, onToggleBookmark = captured::set) }
            }
        }
        fun assertColumns() {
            composeRule.onNodeWithText("头尾").assertIsDisplayed()
            val cell = composeRule.onNodeWithText("末列😀").assertIsDisplayed()
            val layouts = mutableListOf<androidx.compose.ui.text.TextLayoutResult>()
            cell.performSemanticsAction(SemanticsActions.GetTextLayoutResult) { it(layouts) }
            val layout = layouts.single()
            val readableWidth = with(layout.layoutInput.density) { layout.layoutInput.style.fontSize.toPx() * 2 }
            assertTrue(layout.size.width >= readableWidth - 1)
        }
        assertColumns()
        composeRule.runOnIdle { profile.value = DisplayProfile.EINK }
        assertColumns()
        composeRule.onNodeWithContentDescription("添加书签").performClick()
        assertEquals(locator.bookmarkPositionKey(), captured.get().bookmarkPositionKey())
        assertEquals(0, writes.get())
    }

    @Test
    fun einkWideTableSeekPreviewsAndReleasesTheSameRestoredVisibleColumns() {
        val table = ReaderBlock.Table("wide-seek", (0..47).map { row ->
            ReaderTableRow((0..15).map { column ->
                ReaderTableCell(if (column == 15) "行${row}末列😀" else "行${row}列$column")
            })
        })
        val document = document(listOf(table))
        val canonical = table.canonicalAnchorText()
        val offset = canonical.codePointCount(0, canonical.indexOf("行0末列😀"))
        val locator = ReaderDocumentSession(document, null, ReaderPresentation.PAGED).navigateToBlock(0, offset).locator
        val writes = AtomicInteger()
        composeRule.setContent {
            DeviceConfigurationOverride(DeviceConfigurationOverride.ForcedSize(DpSize(360.dp, 760.dp))) {
                ReaderTestTheme(environment(DisplayProfile.EINK)) {
                    TestReader(document, restoredLocator = locator, onLocatorChanged = { writes.incrementAndGet() })
                }
            }
        }
        fun visibleCells(tag: String): List<String> {
            val cells = composeRule.onAllNodes(
                hasText("行", substring = true) and hasAnyAncestor(hasTestTag(tag)), useUnmergedTree = true,
            )
            return cells.fetchSemanticsNodes().filterIndexed { index, _ -> cells[index].isDisplayed() }
                .flatMap { node -> node.config[SemanticsProperties.Text].map { it.text } }
        }
        val opening = visibleCells("reader-content-surface")
        assertTrue("Restoration must expose the actual late table column", opening.any { "末列" in it })
        val slider = composeRule.onNodeWithTag("reader-chapter-progress-slider")
        slider.performTouchInput { down(Offset(width * 0.05f, centerY)); moveTo(Offset(width * 0.7f, centerY)) }
        val target = visibleCells("reader-content-surface")
        assertTrue(target.isNotEmpty() && target != opening)
        assertTrue("The actual target preview must retain the restored late table column", target.any { "末列" in it })
        assertEquals(0, writes.get())
        slider.performTouchInput { up() }
        composeRule.waitUntil(5_000) { writes.get() == 1 }
        assertEquals("The released page must display exactly the cells shown in its preview", target, visibleCells("reader-content-surface"))
        assertEquals(1, writes.get())
    }

    @Test
    fun sameChapterJumpRetainsImageVisibilityAndRetryCallbacks() {
        val linkText = "正文 跳转"
        val linkBlock = ReaderBlock.Paragraph(
            "origin",
            linkText,
            listOf(span(linkText, "跳转", ReaderInlineKind.Link(ReaderLinkTarget.Internal("physical-1", "ending")))),
        )
        val img0 = ReaderBlock.Image("img-0", ReaderResourceRef.RemoteHttps("https://reader.example/0.png"), "Art 0", 200, 100)
        val filler = (1..20).map { ReaderBlock.Paragraph("gap-$it", "翻页间距内容 $it " + "正文".repeat(60)) }
        val img1 = ReaderBlock.Image("img-1", ReaderResourceRef.RemoteHttps("https://reader.example/1.png"), "Art 1", 200, 100, anchorId = "ending")
        val doc = ReaderDocument(
            DocumentIdentity(BookIdentity.Remote("org.tsuyomi.fixture", "jump-img"), "physical-1"),
            "Same chapter jump image",
            listOf(linkBlock, img0) + filler + listOf(img1),
            kind = org.tsuyomi.shared.sourcecontract.ReaderDocumentKind.THREAD_PAGE,
        )
        val ready = CoverUiState.Ready(Bitmap.createBitmap(200, 100, Bitmap.Config.ARGB_8888))
        val states = mutableStateOf<Map<String, CoverUiState>>(mapOf("img-0" to ready, "img-1" to ready))
        val restoration = mutableStateOf(0L)
        val restored = mutableStateOf<ReaderLocator?>(null)
        val visible = java.util.concurrent.CopyOnWriteArrayList<String>()
        val retried = java.util.concurrent.CopyOnWriteArrayList<String>()
        composeRule.setContent { ReaderTestTheme {
            TestReader(
                doc,
                restoredLocator = restored.value,
                restorationGeneration = restoration.value,
                imageStates = states.value,
                segmentedContent = true,
                onImageVisible = { visible += it.blockId },
                onRetryImage = { retried += it.blockId },
            )
        } }
        composeRule.waitUntil(5_000) { "img-0" in visible }
        composeRule.waitForIdle()
        visible.clear()
        // Same-chapter anchor jump increments internalNavigationGeneration without replacing the key(...) body.
        activate(linkText, "跳转")
        composeRule.waitUntil(5_000) { "img-1" in visible }
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("reader-content-surface").performTouchInput { click(center) }
        composeRule.waitUntil(5_000) {
            composeRule.onAllNodesWithTag("reader-top-chrome").fetchSemanticsNodes().isEmpty() &&
                composeRule.onAllNodesWithTag("reader-bottom-chrome").fetchSemanticsNodes().isEmpty()
        }
        composeRule.runOnIdle {
            states.value = states.value + ("img-1" to CoverUiState.Failed(CoverFailureReason.NETWORK, FallbackSpec("Art 1", null)))
        }
        composeRule.onNodeWithContentDescription("重试图片")
            .assertIsDisplayed()
            .assert(androidx.compose.ui.test.isEnabled())
            .assertHasClickAction()
            .performClick()
        composeRule.runOnIdle {
            assertTrue("Retry callback must still fire after same-chapter jump", "img-1" in retried)
        }
        // Also simulate external selectLocator (restorationGeneration++) back to img-0 after leaving it.
        val originTarget = ReaderDocumentSession(doc, null, ReaderPresentation.PAGED).navigateToBlock(0).locator
        visible.clear()
        composeRule.runOnIdle {
            restored.value = originTarget
            restoration.value += 1L
        }
        composeRule.waitUntil(5_000) { "img-0" in visible }
    }

    @Test
    fun failedReturnRetainsTheFirstOriginUntilThreeOrdinaryAdvances() {
        val session = ReaderDocumentSession(document(listOf(ReaderBlock.Paragraph("text", "甲😀乙丙丁"))), null, ReaderPresentation.PAGED)
        val first = session.previewPositionAtBlock(0, 1).locator
        val second = session.previewPositionAtBlock(0, 3).locator
        val state = ReaderReturnAnchorState()
        state.commitInternalJump(first, second)
        state.commitInternalJump(second, session.previewPositionAtBlock(0, 4).locator)
        assertEquals(first, state.anchor)
        state.returnToOrigin { state.navigationFailed() }
        state.navigationMounted()
        assertEquals(first, state.anchor)
        repeat(2) { state.ordinaryAdvance() }
        assertEquals(first, state.anchor)
        state.ordinaryAdvance()
        assertEquals(null, state.anchor)
    }


    private fun activate(text: String, label: String) {
        val action = composeRule.onNodeWithText(text).fetchSemanticsNode().config[SemanticsActions.CustomActions]
            .single { it.label == label }
        composeRule.runOnIdle { assertTrue(action.action()) }
    }

    @Composable
    private fun TestReader(
        document: ReaderDocument,
        requestedFlow: String = "paged",
        restoredLocator: ReaderLocator? = null,
        restorationGeneration: Long = 0L,
        imageStates: Map<String, CoverUiState> = emptyMap(),
        onLocatorChanged: (ReaderLocator) -> Unit = {},
        onNavigateLink: (ReaderLinkTarget) -> Unit = {},
        onReturnToOrigin: (ReaderLocator) -> Unit = {},
        onToggleBookmark: (ReaderLocator) -> Unit = {},
        onSelectBookmark: (ReaderLocator) -> Unit = {},
        onFlowOverrideChanged: (String?) -> Unit = {},
        onLocatorPrecisionChanged: (LocatorPrecision) -> Unit = {},
        showPostHeaders: Boolean = true,
        adjacentNavigation: ReaderAdjacentNavigation? = null,
        chapterNavigationEnabled: Boolean = true,
        postPresentation: List<org.tsuyomi.shared.sourcecontract.ForumPostPresentation> = emptyList(),
        onImageVisible: (ReaderBlock.Image) -> Unit = {},
        onImageHidden: (ReaderBlock.Image) -> Unit = {},
        onRetryImage: (ReaderBlock.Image) -> Unit = {},
        storyEndLabel: String? = null,
        returnAnchorState: ReaderReturnAnchorState? = null,
        navigationTargets: List<ReaderNavigationTarget> = listOf(ReaderNavigationTarget(document.identity.contentId, document.title)),
        onSelectContent: (ReaderNavigationTarget) -> Unit = {},
        onSelectAdjacentContent: ((ReaderNavigationTarget, Boolean) -> Unit)? = null,
        onChapterCompleted: (String) -> Unit = {},
        chapterContentComplete: Boolean = true,
        segmentedContent: Boolean = false,
        dualPageLeadingSkip: Int = 0,
        onMountedLocator: ((ReaderLocator, LocatorPrecision) -> Unit)? = null,
        contentPositionLabel: ((ReaderLocator) -> String?)? = null,
        replyPostIds: Set<String>? = null,
        onSelectPost: ((String) -> Unit)? = null,
    ) {
        ReaderSurface(
            document = document, auxiliarySheetState = rememberReaderAuxiliarySheetState(document.identity.book),
            restoredLocator = restoredLocator, restorationGeneration = restorationGeneration,
            onLocatorChanged = { locator, precision -> onLocatorChanged(locator); onLocatorPrecisionChanged(precision) },
            navigationTargets = navigationTargets,
            currentContentId = document.identity.contentId, bookmarks = emptyList(),
            onToggleBookmark = onToggleBookmark, onRemoveBookmark = {}, onSelectBookmark = onSelectBookmark,
            requestedFlow = requestedFlow, hasFlowOverride = false, onFlowOverrideChanged = onFlowOverrideChanged,
            onSelectContent = onSelectContent, onNavigateLink = onNavigateLink, onNavigateUp = {},
            onSelectAdjacentContent = onSelectAdjacentContent,
            onChapterCompleted = onChapterCompleted,
            onReturnToOrigin = onReturnToOrigin, imageStates = imageStates,
            returnAnchorState = returnAnchorState,
            preferences = PortableReaderPreferences(flow = requestedFlow),
            showPostHeaders = showPostHeaders,
            replyPostIds = replyPostIds,
            onSelectPost = onSelectPost,
            adjacentNavigation = adjacentNavigation,
            chapterNavigationEnabled = chapterNavigationEnabled,
            storyEndLabel = storyEndLabel,
            postPresentation = postPresentation,
            onImageVisible = onImageVisible,
            onImageHidden = onImageHidden,
            onRetryImage = onRetryImage,
            chapterContentComplete = chapterContentComplete,
            segmentedContent = segmentedContent,
            dualPageLeadingSkip = dualPageLeadingSkip,
            onMountedLocator = onMountedLocator,
            contentPositionLabel = contentPositionLabel,
        )
    }

    @Composable
    private fun ReaderTestTheme(environment: DisplayEnvironment = environment(DisplayProfile.STANDARD), content: @Composable () -> Unit) {
        DisplayEnvironmentProvider(environment) { TsuyomiTheme(environment, content = content) }
    }

    private fun span(text: String, value: String, kind: ReaderInlineKind): ReaderSpan {
        val start = text.indexOf(value)
        return ReaderSpan(text.codePointCount(0, start), text.codePointCount(0, start + value.length), kind)
    }

    private data class MountedForumLine(
        val post: ReaderBlock.Post,
        val paragraph: ReaderBlock.Paragraph,
        val startCodePoint: Int,
        val endCodePoint: Int,
    )

    /** Observe the native mounted line, independently of the slider's target mapping. */
    private fun mountedForumLine(forum: ReaderDocument): MountedForumLine {
        val viewport = composeRule.onNodeWithTag("reader-document-scroll").fetchSemanticsNode().boundsInRoot
        for (post in forum.blocks.filterIsInstance<ReaderBlock.Post>()) {
            var bodyOffset = 0
            for (block in post.blocks) {
                if (block is ReaderBlock.Paragraph) {
                    val node = composeRule.onAllNodes(hasText(block.text)).fetchSemanticsNodes().firstOrNull { node ->
                        node.boundsInRoot.bottom > viewport.top && node.boundsInRoot.top < viewport.bottom
                    }
                    if (node != null) {
                        val layouts = mutableListOf<androidx.compose.ui.text.TextLayoutResult>()
                        composeRule.onNodeWithText(block.text).performSemanticsAction(SemanticsActions.GetTextLayoutResult) { it(layouts) }
                        val layout = layouts.single()
                        val line = layout.getLineForVerticalPosition((viewport.top - node.positionInRoot.y).coerceAtLeast(0f))
                        return MountedForumLine(post, block,
                            bodyOffset + block.text.codePointCount(0, layout.getLineStart(line)),
                            bodyOffset + block.text.codePointCount(0, layout.getLineEnd(line, visibleEnd = false)))
                    }
                }
                val text = block.canonicalAnchorText()
                bodyOffset += text.codePointCount(0, text.length) + 1
            }
        }
        error("Expected an actually visible canonical forum body line")
    }

    private fun assertLocatorOnMountedLine(locator: ReaderLocator, line: MountedForumLine) {
        assertEquals(line.post.postId, locator.blockId)
        assertEquals(LocatorPrecision.EXACT, locator.precision)
        val offset = requireNotNull(locator.characterOffset)
        assertTrue("Committed canonical offset $offset must name the previewed native line ${line.startCodePoint}..${line.endCodePoint}",
            offset in line.startCodePoint..line.endCodePoint)
    }

    private fun forumPreviewDocument() = ReaderDocument(
        DocumentIdentity(BookIdentity.Remote("org.tsuyomi.fixture", "preview-thread"), "physical-1", "r1"),
        "Mounted reply preview",
        (0..20).map { index ->
            ReaderBlock.Post("post-$index", "pid-$index", authorId = "author-$index", authorName = "Author $index", floor = index + 1,
                blocks = listOf(
                    ReaderBlock.Paragraph("title-$index", "Reply body $index"),
                    ReaderBlock.Image("image-$index", ReaderResourceRef.RemoteHttps("https://forum.example/$index/body.png"),
                        altText = "Reply illustration $index", width = 100, height = 100),
                    ReaderBlock.Paragraph("continuation-$index", "Continuation $index " + "Canonical reply prose. ".repeat(160)),
                ))
        },
        kind = org.tsuyomi.shared.sourcecontract.ReaderDocumentKind.THREAD_PAGE,
    )

    private fun document(blocks: List<ReaderBlock>) = ReaderDocument(
        DocumentIdentity(BookIdentity.Local(publicationId), "section", "normalizer-1"), "本地语义阅读", blocks,
    )

    private fun environment(profile: DisplayProfile) = DisplayEnvironment(
        preferences = DisplayPreferences(displayPreference = if (profile == DisplayProfile.EINK) DisplayPreference.EINK else DisplayPreference.STANDARD),
        effectiveProfile = profile,
        decisionReason = if (profile == DisplayProfile.EINK) DisplayDecisionReason.MANUAL_EINK else DisplayDecisionReason.MANUAL_STANDARD,
        detectedDeviceLabel = null, dynamicColorEligible = false, dynamicColorEffective = false, effectiveDarkTheme = false,
        // Deliberately inconsistent policy proves the renderer itself never animates EINK page turns.
        motionPolicy = MotionPolicy.STANDARD, redrawEpoch = 0L,
    )

    private companion object { const val publicationId = "12345678-1234-1234-1234-123456789abc" }
}
