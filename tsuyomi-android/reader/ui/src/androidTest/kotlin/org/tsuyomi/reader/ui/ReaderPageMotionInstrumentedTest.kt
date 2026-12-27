/*
 * SPDX-FileCopyrightText: 2026 Tsuyomi Contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package org.tsuyomi.reader.ui
import android.app.Application
import android.content.ComponentCallbacks2
import android.graphics.Bitmap
import android.media.AudioManager
import android.view.KeyEvent

import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.test.DeviceConfigurationOverride
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.ForcedSize
import androidx.compose.ui.test.click
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.swipeLeft
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.dp
import androidx.test.platform.app.InstrumentationRegistry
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
import org.tsuyomi.core.media.api.FallbackSpec
import org.tsuyomi.core.preferences.DisplayPreference
import org.tsuyomi.core.preferences.DisplayPreferences
import org.tsuyomi.core.ui.theme.TsuyomiTheme
import org.tsuyomi.shared.backup.PortableReaderPreferences
import org.tsuyomi.shared.locator.DocumentIdentity
import org.tsuyomi.shared.locator.ReaderLocator
import org.tsuyomi.shared.sourcecontract.ReaderBlock
import org.tsuyomi.shared.sourcecontract.ReaderDocument
import org.tsuyomi.shared.sourcecontract.ReaderInlineKind
import org.tsuyomi.shared.sourcecontract.ReaderLinkTarget
import org.tsuyomi.shared.sourcecontract.ReaderNavigationTarget
import org.tsuyomi.shared.sourcecontract.ReaderResourceRef
import org.tsuyomi.shared.sourcecontract.ReaderSpan
import org.tsuyomi.shared.model.BookIdentity

@OptIn(ExperimentalTestApi::class)
class ReaderPageMotionInstrumentedTest {
    @get:Rule
    val composeRule = createComposeRule()

    @Test
    fun tapPageTurnShowsIntermediateDirectionalPositionsAndLandsOnce() {
        val commits = AtomicInteger()
        val locator = AtomicReference<ReaderLocator>()
        mountReader(onLocatorChanged = {
            locator.set(it)
            commits.incrementAndGet()
        })

        val content = composeRule.onNodeWithTag("reader-content-surface")
        val initialLeft = pageColumnLefts().single()
        composeRule.mainClock.autoAdvance = false
        try {
            content.performTouchInput { click(Offset(width * 0.85f, center.y)) }
            assertIntermediateDirectionalFrame(initialLeft)
        } finally {
            composeRule.mainClock.autoAdvance = true
        }

        composeRule.waitForIdle()
        assertEquals(1, pageColumnLefts().size)
        assertEquals(1, commits.get())
        assertTrue(requireNotNull(locator.get()?.characterOffset) > 0)
    }

    @Test
    fun rapidTextTapsWithAnIllustrationOnAnotherPageCommitAtUpAndReverseDuringMotion() {
        val writes = mutableListOf<Int>()
        val illustrated = motionDocument.copy(blocks = motionDocument.blocks + ReaderBlock.Image("later-image",
            ReaderResourceRef.RemoteHttps("https://reader.example/later.png"), width = 200, height = 300))
        mountReader(document = illustrated, onLocatorChanged = { writes += requireNotNull(it.characterOffset) })
        val content = composeRule.onNodeWithTag("reader-content-surface")
        content.performTouchInput { click(Offset(width * 0.5f, center.y)) }
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("reader-top-chrome").assertDoesNotExist()
        composeRule.mainClock.autoAdvance = false
        try {
            content.performTouchInput {
                click(Offset(width * 0.85f, centerY))
                advanceEventTime(60)
                click(Offset(width * 0.85f, centerY))
            }
            composeRule.runOnIdle {
                assertEquals(2, writes.size)
                assertTrue(writes[0] > 0 && writes[1] > writes[0])
            }
            composeRule.mainClock.advanceTimeBy(110)
            content.performTouchInput { click(Offset(width * 0.15f, centerY)) }
            composeRule.runOnIdle { assertEquals(listOf(writes[0], writes[1], writes[0]), writes) }
        } finally {
            composeRule.mainClock.autoAdvance = true
        }
        composeRule.waitForIdle()
        assertEquals(3, writes.size)
        assertEquals(1, pageColumnLefts().size)
    }

    @Test
    fun swipePageTurnFollowsTheFingerAndLandsOnceFromTheReleasePosition() {
        val commits = AtomicInteger()
        val locator = AtomicReference<ReaderLocator>()
        mountReader(onLocatorChanged = {
            locator.set(it)
            commits.incrementAndGet()
        })

        val content = composeRule.onNodeWithTag("reader-content-surface")
        val initialLeft = pageColumnLefts().single()
        content.performTouchInput {
            down(Offset(width * 0.85f, center.y))
            moveTo(Offset(width * 0.45f, center.y))
        }
        composeRule.waitForIdle()
        val draggedLefts = pageColumnLefts()
        assertEquals(2, draggedLefts.size)
        assertTrue(draggedLefts.any { it < initialLeft - 20f })
        assertTrue(draggedLefts.any { it > initialLeft + 20f })
        assertEquals(0, commits.get())

        content.performTouchInput { up() }
        composeRule.runOnIdle { assertEquals(1, commits.get()) }
        composeRule.waitForIdle()
        assertEquals(1, pageColumnLefts().size)
        assertEquals(1, commits.get())
        assertTrue(requireNotNull(locator.get()?.characterOffset) > 0)
    }

    @Test
    fun volumePagingConsumesTheSystemKeyPressAndTurnsExactlyOnce() {
        val commits = AtomicInteger()
        mountReader(onLocatorChanged = { commits.incrementAndGet() })
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val audioManager = instrumentation.targetContext.getSystemService(AudioManager::class.java)
        val initialVolume = (audioManager.getStreamMaxVolume(AudioManager.STREAM_MUSIC) / 2).coerceAtLeast(1)
        audioManager.setStreamVolume(AudioManager.STREAM_MUSIC, initialVolume, 0)

        instrumentation.sendKeyDownUpSync(KeyEvent.KEYCODE_VOLUME_DOWN)

        composeRule.waitForIdle()
        assertEquals(initialVolume, audioManager.getStreamVolume(AudioManager.STREAM_MUSIC))
        assertEquals(1, commits.get())
    }

    @Test
    fun disabledVolumePagingDoesNotTurnTheReaderPage() {
        val commits = AtomicInteger()
        mountReader(
            preferences = PortableReaderPreferences(flow = "paged", volumePaging = false),
            onLocatorChanged = { commits.incrementAndGet() },
        )

        composeRule.onNodeWithTag("reader-content-surface").performKeyInput {
            keyDown(Key.VolumeDown)
            keyUp(Key.VolumeDown)
        }

        composeRule.waitForIdle()
        assertEquals(0, commits.get())
    }

    @Test
    fun instantMotionPageTurnHasNoIntermediatePage() {
        val commits = AtomicInteger()
        mountReader(
            environment = standardEnvironment.copy(motionPolicy = MotionPolicy.INSTANT),
            onLocatorChanged = { commits.incrementAndGet() },
        )

        val content = composeRule.onNodeWithTag("reader-content-surface")
        content.performTouchInput { click(Offset(width * 0.5f, center.y)) }
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("reader-top-chrome").assertDoesNotExist()
        composeRule.mainClock.autoAdvance = false
        try {
            content.performTouchInput { click(Offset(width * 0.85f, center.y)) }
            composeRule.mainClock.advanceTimeByFrame()
            assertEquals(1, pageColumnLefts().size)
        } finally {
            composeRule.mainClock.autoAdvance = true
        }

        composeRule.waitForIdle()
        assertEquals(1, commits.get())
    }

    @Test
    fun pagedSeekPreviewSwapsImmediatelyAndCancellationDoesNotWriteProgress() {
        val commits = AtomicInteger()
        mountReader(onLocatorChanged = { commits.incrementAndGet() })

        val slider = composeRule.onNodeWithTag("reader-chapter-progress-slider")
        composeRule.mainClock.autoAdvance = false
        try {
            slider.performTouchInput {
                down(Offset(width * 0.20f, center.y))
                moveTo(Offset(width * 0.80f, center.y))
            }
            composeRule.mainClock.advanceTimeByFrame()
            assertEquals(1, pageColumnLefts().size)
            assertEquals(0, commits.get())
            pressBack()
            slider.performTouchInput { cancel() }
        } finally {
            composeRule.mainClock.autoAdvance = true
        }

        composeRule.waitForIdle()
        assertEquals(1, pageColumnLefts().size)
        assertEquals(0, commits.get())
    }

    @Test
    fun cancelledAndReversedPageGesturesDoNotCreatePhantomProgressOrCompletion() {
        val commits = AtomicInteger()
        val completed = mutableListOf<String>()
        val locator = AtomicReference<ReaderLocator>()
        mountReader(
            onLocatorChanged = {
                locator.set(it)
                commits.incrementAndGet()
            },
            onChapterCompleted = { completed += it },
        )

        val content = composeRule.onNodeWithTag("reader-content-surface")
        content.performTouchInput {
            down(Offset(width * 0.70f, center.y))
            moveTo(Offset(width * 0.60f, center.y))
            cancel()
        }
        composeRule.runOnIdle {
            assertEquals(0, commits.get())
            assertTrue(completed.isEmpty())
        }

        composeRule.mainClock.autoAdvance = false
        try {
            content.performTouchInput { click(Offset(width * 0.85f, center.y)) }
            composeRule.mainClock.advanceTimeBy(110)
            content.performTouchInput { click(Offset(width * 0.15f, center.y)) }
            composeRule.mainClock.advanceTimeBy(250)
        } finally {
            composeRule.mainClock.autoAdvance = true
        }

        composeRule.waitForIdle()
        assertEquals(1, pageColumnLefts().size)
        assertEquals(2, commits.get())
        assertEquals(0, requireNotNull(locator.get()).characterOffset)
        assertTrue(completed.isEmpty())
    }

    @Test
    fun nonlinearSeekReturnsToFirstOriginAndExpiresAfterThreeOrdinaryTurns() {
        val restored = mutableStateOf<ReaderLocator?>(null)
        val restorationGeneration = mutableStateOf(0L)
        val returned = AtomicReference<ReaderLocator>()
        val current = AtomicReference<ReaderLocator>()
        val mounted = AtomicInteger()
        val preferences = mutableStateOf(PortableReaderPreferences(flow = "paged"))
        composeRule.setContent {
            DeviceConfigurationOverride(DeviceConfigurationOverride.ForcedSize(DpSize(420.dp, 760.dp))) {
                DisplayEnvironmentProvider(standardEnvironment) {
                    TsuyomiTheme(standardEnvironment) {
                        ReaderSurface(
                            document = motionDocument,
                            auxiliarySheetState = rememberReaderAuxiliarySheetState(motionDocument.identity.book),
                            restoredLocator = restored.value,
                            restorationGeneration = restorationGeneration.value,
                            onLocatorChanged = { locator, _ -> current.set(locator) },
                            onMountedLocator = { locator, _ -> current.set(locator); mounted.incrementAndGet() },
                            navigationTargets = listOf(motionChapter),
                            currentContentId = motionChapter.contentId,
                            bookmarks = emptyList(),
                            onToggleBookmark = {},
                            onRemoveBookmark = {},
                            onSelectBookmark = {},
                            requestedFlow = preferences.value.flow ?: "paged",
                            hasFlowOverride = false,
                            onFlowOverrideChanged = {},
                            onSelectContent = {},
                            onNavigateUp = {},
                            onNavigateLink = {},
                            onReturnToOrigin = { locator ->
                                returned.set(locator)
                                restored.value = locator
                                restorationGeneration.value += 1L
                            },
                            preferences = preferences.value,
                        )
                    }
                }
            }
        }
        composeRule.waitForIdle()

        fun seek(fraction: Float) {
            composeRule.onNodeWithTag("reader-chapter-progress-slider").performTouchInput {
                click(Offset(width * fraction, centerY))
            }
            composeRule.waitForIdle()
        }

        seek(0.75f)
        composeRule.onNodeWithTag("reader-return-origin").assertIsDisplayed()
        seek(0.4f)
        composeRule.onNodeWithTag("reader-return-origin").performTouchInput { click(center) }
        composeRule.waitForIdle()
        assertEquals(0, requireNotNull(returned.get()).characterOffset)
        composeRule.onNodeWithTag("reader-return-origin").assertDoesNotExist()

        seek(0.8f)
        val beforeRemount = mounted.get()
        composeRule.runOnIdle {
            restored.value = requireNotNull(current.get())
            restorationGeneration.value += 1L
        }
        composeRule.waitUntil { mounted.get() == beforeRemount + 1 }
        composeRule.onNodeWithTag("reader-return-origin").assertIsDisplayed()
        composeRule.runOnIdle { preferences.value = preferences.value.copy(flow = "scroll", fontScale = 1.2) }
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("reader-document-scroll").assertIsDisplayed()
        composeRule.onNodeWithTag("reader-return-origin").assertIsDisplayed()
        assertEquals(beforeRemount + 1, mounted.get()) // Flow/reflow is not a second admission or advance.
        composeRule.runOnIdle {
            restored.value = requireNotNull(current.get())
            restorationGeneration.value += 1L
        }
        composeRule.waitUntil { mounted.get() == beforeRemount + 2 }
        val preview = composeRule.onNodeWithTag("reader-chapter-progress-slider")
        preview.performTouchInput { down(Offset(width * 0.2f, centerY)); moveTo(Offset(width * 0.5f, centerY)) }
        pressBack()
        preview.performTouchInput { cancel() }
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("reader-return-origin").assertIsDisplayed()
        repeat(2) {
            composeRule.onNodeWithTag("reader-content-surface").performKeyInput {
                keyDown(Key.VolumeUp); keyUp(Key.VolumeUp)
            }
            composeRule.waitForIdle()
            composeRule.onNodeWithTag("reader-return-origin").assertIsDisplayed()
        }
        composeRule.onNodeWithTag("reader-content-surface").performKeyInput {
            keyDown(Key.VolumeUp); keyUp(Key.VolumeUp)
        }
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("reader-return-origin").assertIsDisplayed()
        // Reverse turns do not spend the three successful forward advances.
        repeat(3) { step ->
            composeRule.onNodeWithTag("reader-content-surface").performKeyInput {
                keyDown(Key.VolumeDown); keyUp(Key.VolumeDown)
            }
            composeRule.waitForIdle()
            if (step < 2) composeRule.onNodeWithTag("reader-return-origin").assertIsDisplayed()
        }
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("reader-return-origin").assertDoesNotExist()
    }

    @Test
    fun tapPageTurnAdvancesContinuouslyAcrossFramesWithoutStall() {
        val commits = AtomicInteger()
        mountReader(onLocatorChanged = { commits.incrementAndGet() })

        fun columnPositionsX(): List<Float> = composeRule
            .onAllNodesWithTag("reader-page-column-0")
            .fetchSemanticsNodes()
            .map { it.positionInRoot.x }
            .sorted()

        val content = composeRule.onNodeWithTag("reader-content-surface")
        val initialX = columnPositionsX().single()
        val viewportWidth = content.fetchSemanticsNode().size.width.toFloat()
        composeRule.mainClock.autoAdvance = false
        try {
            content.performTouchInput { click(Offset(width * 0.85f, center.y)) }
            composeRule.mainClock.advanceTimeByFrame()
            assertEquals(2, columnPositionsX().size)

            val samples = listOf(48L, 48L, 48L).map { dt ->
                composeRule.mainClock.advanceTimeBy(dt)
                val xs = columnPositionsX()
                assertEquals(2, xs.size)
                assertTrue("Expected lockstep gap ~${viewportWidth}px, got $xs",
                    kotlin.math.abs((xs[1] - xs[0]) - viewportWidth) <= 4f)
                xs[0]
            }
            assertTrue("Expected meaningful displacement by 32ms: ${samples[0]} vs initial=$initialX",
                samples[0] < initialX - viewportWidth * 0.08f)
            assertTrue("Expected monotonic leftward progress across frames: $samples",
                samples[2] < samples[1] && samples[1] < samples[0] && samples[0] < initialX)
        } finally {
            composeRule.mainClock.autoAdvance = true
        }
        composeRule.waitForIdle()
        assertEquals(1, commits.get())
        assertEquals(1, pageColumnLefts().size)
    }

    @Test
    fun threeRapidRightZoneTapsAdvanceThreePagesWithoutChromeToggle() {
        val writes = mutableListOf<Int>()
        mountReader(onLocatorChanged = { writes += requireNotNull(it.characterOffset) })

        val content = composeRule.onNodeWithTag("reader-content-surface")
        content.performTouchInput { click(Offset(width * 0.5f, center.y)) }
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("reader-top-chrome").assertDoesNotExist()
        composeRule.mainClock.autoAdvance = false
        try {
            content.performTouchInput { click(Offset(width * 0.85f, centerY)) }
            composeRule.mainClock.advanceTimeByFrame()
            content.performTouchInput { click(Offset(width * 0.85f, centerY)) }
            composeRule.mainClock.advanceTimeByFrame()
            content.performTouchInput { click(Offset(width * 0.85f, centerY)) }
            composeRule.runOnIdle {
                assertEquals(3, writes.size)
                assertTrue(writes[0] > 0 && writes[1] > writes[0] && writes[2] > writes[1])
            }
            composeRule.onNodeWithTag("reader-top-chrome").assertDoesNotExist()
        } finally {
            composeRule.mainClock.autoAdvance = true
        }
        composeRule.waitForIdle()
        assertEquals(3, writes.size)
        assertEquals(1, pageColumnLefts().size)
    }

    @Test
    fun rightZoneTapOverReadyImageAndNonLinkProseAdvancesWhileLinkTapTriggersLink() {
        val external = ReaderLinkTarget.ExternalHttps("https://example.test/link")
        val linkText = "链接 正文尾端可点击翻页。"
        val doc = ReaderDocument(
            identity = DocumentIdentity(BookIdentity.Remote("org.tsuyomi.reader.test", "tap-admission"), motionChapter.contentId, null),
            title = motionChapter.title,
            blocks = listOf(
                ReaderBlock.Image("ready-img", ReaderResourceRef.RemoteHttps("https://example.test/ready.png"), "Ready Artwork", 100, 120),
                ReaderBlock.Paragraph("link-para", linkText, listOf(ReaderSpan(0, 2, ReaderInlineKind.Link(external)))),
                ReaderBlock.Paragraph("tail", "下一页继续阅读。".repeat(300)),
            ),
        )
        val ready = CoverUiState.Ready(Bitmap.createBitmap(100, 120, Bitmap.Config.ARGB_8888))
        val writes = mutableListOf<ReaderLocator>()
        val links = mutableListOf<ReaderLinkTarget>()
        composeRule.setContent {
            DeviceConfigurationOverride(DeviceConfigurationOverride.ForcedSize(DpSize(420.dp, 760.dp))) {
                DisplayEnvironmentProvider(standardEnvironment) {
                    TsuyomiTheme(standardEnvironment) {
                        ReaderSurface(
                            document = doc,
                            auxiliarySheetState = rememberReaderAuxiliarySheetState(doc.identity.book),
                            restoredLocator = null,
                            restorationGeneration = 0L,
                            onLocatorChanged = { locator, _ -> writes += locator },
                            navigationTargets = listOf(motionChapter),
                            currentContentId = motionChapter.contentId,
                            bookmarks = emptyList(),
                            onToggleBookmark = {},
                            onRemoveBookmark = {},
                            onSelectBookmark = {},
                            requestedFlow = "paged",
                            hasFlowOverride = false,
                            onFlowOverrideChanged = {},
                            onSelectContent = {},
                            onNavigateUp = {},
                            onNavigateLink = { links += it },
                            onReturnToOrigin = {},
                            imageStates = mapOf("ready-img" to ready),
                            preferences = PortableReaderPreferences(flow = "paged"),
                        )
                    }
                }
            }
        }
        composeRule.waitForIdle()
        // Wait: ready-img height 120px fits on page 1 alongside link-para!
        composeRule.onNodeWithContentDescription("Ready Artwork")
            .performTouchInput { click(Offset(width * 0.85f, centerY)) }
        composeRule.waitForIdle()
        assertEquals(1, writes.size)
        assertTrue(links.isEmpty())

        // Navigate back to page 1 so we tap link-para cleanly: first tap outside link (right edge) advances without triggering link,
        // then return to page 1 and tap directly on the inline link text on the left edge.
        val surface = composeRule.onNodeWithTag("reader-content-surface")
        surface.performTouchInput { click(Offset(width * 0.15f, centerY)) }
        composeRule.waitForIdle()
        assertEquals(2, writes.size)
        composeRule.onNodeWithTag("reader-page-column-0")
            .performTouchInput { click(Offset(width * 0.85f, height * 0.5f)) }
        composeRule.waitForIdle()
        assertEquals(3, writes.size)
        assertTrue(links.isEmpty())

        // Return to page 1 and tap directly on the inline link span at the left of link-para.
        surface.performTouchInput { click(Offset(width * 0.15f, centerY)) }
        composeRule.waitForIdle()
        composeRule.onNodeWithText(linkText, substring = true)
            .performTouchInput { click(Offset(12f, centerY)) }
        composeRule.waitForIdle()
        assertEquals(listOf(external), links)
    }

    @Test
    fun tappingInlineLinkDuringSettlingAnimationDoesNotAccidentallyTurnPage() {
        val external = ReaderLinkTarget.ExternalHttps("https://example.test/link")
        val linkText = "点击跳转链接内容".repeat(12)
        val doc = ReaderDocument(
            identity = DocumentIdentity(BookIdentity.Remote("org.tsuyomi.reader.test", "link-during-motion"), motionChapter.contentId, null),
            title = motionChapter.title,
            blocks = listOf(
                ReaderBlock.Paragraph("link-para", linkText, listOf(ReaderSpan(0, linkText.length, ReaderInlineKind.Link(external)))),
                ReaderBlock.Paragraph("tail", "分页动画保留段落。" + "连续正文用于验证动画期间点击链接。".repeat(800)),
            ),
        )
        val writes = mutableListOf<ReaderLocator>()
        val links = mutableListOf<ReaderLinkTarget>()
        composeRule.setContent {
            DeviceConfigurationOverride(DeviceConfigurationOverride.ForcedSize(DpSize(420.dp, 760.dp))) {
                DisplayEnvironmentProvider(standardEnvironment) {
                    TsuyomiTheme(standardEnvironment) {
                        ReaderSurface(
                            document = doc,
                            auxiliarySheetState = rememberReaderAuxiliarySheetState(doc.identity.book),
                            restoredLocator = null,
                            restorationGeneration = 0L,
                            onLocatorChanged = { locator, _ -> writes += locator },
                            navigationTargets = listOf(motionChapter),
                            currentContentId = motionChapter.contentId,
                            bookmarks = emptyList(),
                            onToggleBookmark = {},
                            onRemoveBookmark = {},
                            onSelectBookmark = {},
                            requestedFlow = "paged",
                            hasFlowOverride = false,
                            onFlowOverrideChanged = {},
                            onSelectContent = {},
                            onNavigateUp = {},
                            onNavigateLink = { links += it },
                            onReturnToOrigin = {},
                            preferences = PortableReaderPreferences(flow = "paged"),
                        )
                    }
                }
            }
        }
        composeRule.waitForIdle()
        val surface = composeRule.onNodeWithTag("reader-content-surface")
        surface.performTouchInput { click(Offset(width * 0.5f, centerY)) }
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("reader-top-chrome").assertDoesNotExist()
        val linkBounds = composeRule.onNodeWithText(linkText, substring = true).fetchSemanticsNode().boundsInRoot

        composeRule.mainClock.autoAdvance = false
        try {
            // Start page 1 -> 2 tap turn from bottom-right non-link area.
            surface.performTouchInput { click(Offset(width * 0.85f, height * 0.85f)) }
            composeRule.mainClock.advanceTimeBy(32)
            assertEquals(2, pageColumnLefts().size)

            // Tap right tap zone over the outgoing page's multi-line link while settling is active.
            surface.performTouchInput { click(Offset(width * 0.72f, linkBounds.center.y)) }
            composeRule.mainClock.advanceTimeByFrame()
        } finally {
            composeRule.mainClock.autoAdvance = true
        }
        composeRule.waitForIdle()
        assertEquals(1, writes.size)
        assertTrue(links.isEmpty())
        composeRule.onNodeWithTag("reader-top-chrome").assertDoesNotExist()
    }

    @Test
    fun secondaryDragDuringSettlingAnimationTracksFingerImmediately() {
        val writes = mutableListOf<ReaderLocator>()
        mountReader(onLocatorChanged = { writes += it })
        val surface = composeRule.onNodeWithTag("reader-content-surface")
        val widthPx = surface.fetchSemanticsNode().size.width.toFloat()
        fun columnPositionsX(): List<Float> = composeRule
            .onAllNodesWithTag("reader-page-column-0")
            .fetchSemanticsNodes()
            .map { it.positionInRoot.x }
            .sorted()

        composeRule.mainClock.autoAdvance = false
        try {
            surface.performTouchInput { click(Offset(width * 0.85f, centerY)) }
            composeRule.mainClock.advanceTimeBy(48)
            assertEquals(2, columnPositionsX().size)

            // Begin a second horizontal drag immediately without waiting for the 220ms settle to finish.
            surface.performTouchInput {
                down(Offset(width * 0.85f, centerY))
                moveBy(Offset(-width * 0.14f, 0f))
            }
            composeRule.mainClock.advanceTimeByFrame()
            val afterFirstMove = columnPositionsX().firstOrNull() ?: 0f
            assertTrue("Expected secondary drag to render adjacent spread immediately, got ${columnPositionsX()}",
                columnPositionsX().size == 2 && afterFirstMove < -10f && afterFirstMove > -widthPx * 0.30f)

            surface.performTouchInput { moveBy(Offset(-width * 0.14f, 0f)) }
            composeRule.mainClock.advanceTimeByFrame()
            val afterSecondMove = columnPositionsX().firstOrNull() ?: 0f
            assertTrue("Expected secondary drag to keep tracking finger: first=$afterFirstMove second=$afterSecondMove",
                afterSecondMove < afterFirstMove - 30f)

            surface.performTouchInput { up() }
        } finally {
            composeRule.mainClock.autoAdvance = true
        }
        composeRule.waitForIdle()
        assertEquals(2, writes.size)
        assertEquals(1, pageColumnLefts().size)
    }

    @Test
    fun consecutiveDualPageTapsVolumeKeysAndTrimmedReverseRebuildStayAccurate() {
        val writes = mutableListOf<ReaderLocator>()
        val dualDoc = ReaderDocument(
            identity = DocumentIdentity(BookIdentity.Remote("org.tsuyomi.reader.test", "dual-consecutive"), motionChapter.contentId, null),
            title = motionChapter.title,
            blocks = listOf(
                ReaderBlock.Paragraph(
                    blockId = "dual-body",
                    text = (1..260).joinToString("\n") { "第 $it 节双页连翻与反向重建测试正文内容。" },
                ),
            ),
        )
        composeRule.setContent {
            DeviceConfigurationOverride(DeviceConfigurationOverride.ForcedSize(DpSize(840.dp, 760.dp))) {
                DisplayEnvironmentProvider(standardEnvironment) {
                    TsuyomiTheme(standardEnvironment) {
                        ReaderSurface(
                            document = dualDoc,
                            auxiliarySheetState = rememberReaderAuxiliarySheetState(dualDoc.identity.book),
                            restoredLocator = null,
                            restorationGeneration = 0L,
                            onLocatorChanged = { locator, _ -> writes += locator },
                            navigationTargets = listOf(motionChapter),
                            currentContentId = motionChapter.contentId,
                            bookmarks = emptyList(),
                            onToggleBookmark = {},
                            onRemoveBookmark = {},
                            onSelectBookmark = {},
                            requestedFlow = "dual",
                            hasFlowOverride = false,
                            onFlowOverrideChanged = {},
                            onSelectContent = {},
                            onNavigateUp = {},
                            onNavigateLink = {},
                            onReturnToOrigin = {},
                            preferences = PortableReaderPreferences(flow = "dual"),
                        )
                    }
                }
            }
        }
        composeRule.waitForIdle()
        val surface = composeRule.onNodeWithTag("reader-content-surface")
        composeRule.onNodeWithTag("reader-page-column-0").assertIsDisplayed()
        composeRule.onNodeWithTag("reader-page-column-1").assertIsDisplayed()

        // 1. Rapid consecutive taps in dual-page mode advance cleanly across two spreads without swallowing.
        composeRule.mainClock.autoAdvance = false
        try {
            surface.performTouchInput { click(Offset(width * 0.85f, centerY)) }
            composeRule.mainClock.advanceTimeBy(48)
            surface.performTouchInput { click(Offset(width * 0.85f, centerY)) }
            composeRule.mainClock.advanceTimeBy(48)
        } finally {
            composeRule.mainClock.autoAdvance = true
        }
        composeRule.waitForIdle()
        assertEquals(2, writes.size)
        val firstOffset = requireNotNull(writes[0].characterOffset)
        val secondOffset = requireNotNull(writes[1].characterOffset)
        assertTrue("Expected monotonic dual-page forward progress: $writes", firstOffset > 0 && secondOffset > firstOffset)

        // 2. Rapid forward-then-back tap lands cleanly back at the prior spread.
        composeRule.mainClock.autoAdvance = false
        try {
            surface.performTouchInput { click(Offset(width * 0.85f, centerY)) }
            composeRule.mainClock.advanceTimeBy(48)
            surface.performTouchInput { click(Offset(width * 0.15f, centerY)) }
        } finally {
            composeRule.mainClock.autoAdvance = true
        }
        composeRule.waitForIdle()
        assertEquals(4, writes.size)
        assertEquals(secondOffset, writes[3].characterOffset)

        // 3. Volume key advances cleanly just like tap, and tap followed by swipe keeps tracking cleanly.
        surface.performKeyInput {
            keyDown(Key.VolumeDown); keyUp(Key.VolumeDown)
        }
        composeRule.waitForIdle()
        assertEquals(5, writes.size)
        val afterVolume = requireNotNull(writes[4].characterOffset)
        assertTrue(afterVolume > secondOffset)

        composeRule.mainClock.autoAdvance = false
        try {
            surface.performTouchInput { click(Offset(width * 0.85f, centerY)) }
            composeRule.mainClock.advanceTimeBy(32)
            surface.performTouchInput { swipeLeft(startX = width * 0.85f, endX = width * 0.15f) }
        } finally {
            composeRule.mainClock.autoAdvance = true
        }
        composeRule.waitForIdle()
        assertTrue("Expected both tap and follow-up swipe to advance: $writes", writes.size >= 7 &&
            requireNotNull(writes.last().characterOffset) > afterVolume)

        // 4. Simulate low-memory trim and verify reverse tap rebuild remains lossless.
        composeRule.runOnUiThread {
            (InstrumentationRegistry.getInstrumentation().targetContext.applicationContext as Application)
                .onTrimMemory(ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW)
        }
        composeRule.waitForIdle()
        surface.performTouchInput { click(Offset(width * 0.15f, centerY)) }
        composeRule.waitForIdle()
        assertEquals(writes[writes.size - 3].characterOffset, writes.last().characterOffset)
    }

    @Test
    fun mixedKnownDimensionImageTurnsImmediatelyWhileExplicitSeekStillBlocks() {
        val readyBitmap = Bitmap.createBitmap(100, 100, Bitmap.Config.ARGB_8888)
        val hero = ReaderBlock.Image("page1-hero", ReaderResourceRef.RemoteHttps("https://example.test/hero.png"), "首屏插图", 900, 2000)
        val knownMixed = ReaderBlock.Image("known-mixed", ReaderResourceRef.RemoteHttps("https://example.test/known.png"), "已知尺寸插图", 120, 100)
        val mixedText = ReaderBlock.Paragraph("mixed-text", "混合图文正文可以立即阅读。")

        val docKnownMixed = ReaderDocument(
            DocumentIdentity(BookIdentity.Remote("org.tsuyomi.reader.test", "mixed-known"), motionChapter.contentId, null),
            motionChapter.title,
            listOf(hero, knownMixed, mixedText),
        )
        val statesA = mutableStateOf<Map<String, CoverUiState>>(
            mapOf(
                hero.blockId to CoverUiState.Ready(readyBitmap),
                knownMixed.blockId to CoverUiState.Loading(FallbackSpec(motionChapter.title, null)),
            ),
        )
        val writesA = mutableListOf<ReaderLocator>()
        composeRule.setContent {
            DeviceConfigurationOverride(DeviceConfigurationOverride.ForcedSize(DpSize(420.dp, 760.dp))) {
                DisplayEnvironmentProvider(standardEnvironment) {
                    TsuyomiTheme(standardEnvironment) {
                        ReaderSurface(
                            document = docKnownMixed,
                            auxiliarySheetState = rememberReaderAuxiliarySheetState(docKnownMixed.identity.book),
                            restoredLocator = null,
                            restorationGeneration = 0L,
                            onLocatorChanged = { locator, _ -> writesA += locator },
                            navigationTargets = listOf(motionChapter),
                            currentContentId = motionChapter.contentId,
                            bookmarks = emptyList(),
                            onToggleBookmark = {},
                            onRemoveBookmark = {},
                            onSelectBookmark = {},
                            requestedFlow = "paged",
                            hasFlowOverride = false,
                            onFlowOverrideChanged = {},
                            onSelectContent = {},
                            onNavigateUp = {},
                            onNavigateLink = {},
                            onReturnToOrigin = {},
                            imageStates = statesA.value,
                            preferences = PortableReaderPreferences(flow = "paged"),
                        )
                    }
                }
            }
        }
        composeRule.waitForIdle()
        val surface = composeRule.onNodeWithTag("reader-content-surface")
        surface.performTouchInput { click(Offset(width * 0.85f, centerY)) }
        composeRule.waitForIdle()
        assertEquals("Known-dimension mixed text+image page must turn immediately", 1, writesA.size)
        composeRule.onNodeWithText("混合图文正文可以立即阅读。", substring = true).assertIsDisplayed()

        // Seek back to page 1, then explicitly seek onto page 2 (knownMixed) -> still waits for pixels.
        composeRule.onNodeWithTag("reader-chapter-progress-slider").performTouchInput { click(Offset(width * 0.02f, centerY)) }
        composeRule.waitForIdle()
        val countBeforeSeek = writesA.size
        composeRule.onNodeWithTag("reader-chapter-progress-slider").performTouchInput { click(Offset(width * 0.90f, centerY)) }
        composeRule.waitForIdle()
        assertEquals("Explicit image seek must stay pending until pixels load", countBeforeSeek, writesA.size)
        composeRule.runOnIdle {
            statesA.value = statesA.value + (knownMixed.blockId to CoverUiState.Ready(readyBitmap))
        }
        composeRule.waitForIdle()
        assertEquals(countBeforeSeek + 1, writesA.size)
    }

    @Test
    fun unknownDimensionMixedImageStillBlocksUntilPixelsArrive() {
        assertSecondPageImageBlocksUntilReady(
            id = "unknown-case",
            image = ReaderBlock.Image("unknown-mixed", ReaderResourceRef.RemoteHttps("https://example.test/unknown.png"), "未知尺寸插图", null, null),
            trailing = listOf(ReaderBlock.Paragraph("unknown-text", "未知尺寸插图后正文。" + "尾段文本。".repeat(250))),
        )
    }

    @Test
    fun knownDimensionImageOnlyPageStillBlocksUntilPixelsArrive() {
        assertSecondPageImageBlocksUntilReady(
            id = "image-only-case",
            image = ReaderBlock.Image("pure-known", ReaderResourceRef.RemoteHttps("https://example.test/pure.png"), "纯插图页", 900, 2000),
            trailing = emptyList(),
        )
    }

    private fun assertSecondPageImageBlocksUntilReady(
        id: String,
        image: ReaderBlock.Image,
        trailing: List<ReaderBlock>,
    ) {
        val readyBitmap = Bitmap.createBitmap(100, 100, Bitmap.Config.ARGB_8888)
        val hero = ReaderBlock.Image("page1-hero", ReaderResourceRef.RemoteHttps("https://example.test/hero.png"), "首屏插图", 900, 2000)
        val caseDoc = ReaderDocument(
            DocumentIdentity(BookIdentity.Remote("org.tsuyomi.reader.test", id), motionChapter.contentId, null),
            motionChapter.title,
            listOf(hero, image) + trailing,
        )
        val caseStates = mutableStateOf<Map<String, CoverUiState>>(
            mapOf(
                hero.blockId to CoverUiState.Ready(readyBitmap),
                image.blockId to CoverUiState.Loading(FallbackSpec(motionChapter.title, null)),
            ),
        )
        val caseWrites = mutableListOf<ReaderLocator>()
        composeRule.setContent {
            DeviceConfigurationOverride(DeviceConfigurationOverride.ForcedSize(DpSize(420.dp, 760.dp))) {
                DisplayEnvironmentProvider(standardEnvironment) {
                    TsuyomiTheme(standardEnvironment) {
                        ReaderSurface(
                            document = caseDoc,
                            auxiliarySheetState = rememberReaderAuxiliarySheetState(caseDoc.identity.book),
                            restoredLocator = null,
                            restorationGeneration = 0L,
                            onLocatorChanged = { locator, _ -> caseWrites += locator },
                            navigationTargets = listOf(motionChapter),
                            currentContentId = motionChapter.contentId,
                            bookmarks = emptyList(),
                            onToggleBookmark = {},
                            onRemoveBookmark = {},
                            onSelectBookmark = {},
                            requestedFlow = "paged",
                            hasFlowOverride = false,
                            onFlowOverrideChanged = {},
                            onSelectContent = {},
                            onNavigateUp = {},
                            onNavigateLink = {},
                            onReturnToOrigin = {},
                            imageStates = caseStates.value,
                            preferences = PortableReaderPreferences(flow = "paged"),
                        )
                    }
                }
            }
        }
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("reader-content-surface").performTouchInput { click(Offset(width * 0.85f, centerY)) }
        composeRule.waitForIdle()
        assertEquals("Expected $id to wait in pending until pixels load", 0, caseWrites.size)
        composeRule.runOnIdle {
            caseStates.value = caseStates.value + (image.blockId to CoverUiState.Ready(readyBitmap))
        }
        composeRule.waitForIdle()
        assertEquals("Expected $id to commit once pixels become Ready", 1, caseWrites.size)
    }

    private fun assertIntermediateDirectionalFrame(initialLeft: Float) {
        composeRule.mainClock.advanceTimeBy(110)
        val intermediateLefts = pageColumnLefts()
        assertEquals(2, intermediateLefts.size)
        assertTrue(intermediateLefts.any { it < initialLeft - 1f })
        assertTrue(intermediateLefts.any { it > initialLeft + 1f })
        composeRule.mainClock.advanceTimeBy(250)
    }

    private fun pageColumnLefts(): List<Float> = composeRule
        .onAllNodesWithTag("reader-page-column-0")
        .fetchSemanticsNodes()
        .map { it.boundsInRoot.left }

    private fun mountReader(
        environment: DisplayEnvironment = standardEnvironment,
        preferences: PortableReaderPreferences = PortableReaderPreferences(flow = "paged"),
        onLocatorChanged: (ReaderLocator) -> Unit = {},
        onChapterCompleted: (String) -> Unit = {},
        document: ReaderDocument = motionDocument,
    ) {
        composeRule.setContent {
            DeviceConfigurationOverride(DeviceConfigurationOverride.ForcedSize(DpSize(420.dp, 760.dp))) {
                DisplayEnvironmentProvider(environment) {
                    TsuyomiTheme(environment) {
                        ReaderSurface(
                            document = document,
                            auxiliarySheetState = rememberReaderAuxiliarySheetState(document.identity.book),
                            restoredLocator = null,
                            restorationGeneration = 0L,
                            onLocatorChanged = { locator, _ -> onLocatorChanged(locator) },
                            navigationTargets = listOf(motionChapter),
                            currentContentId = motionChapter.contentId,
                            bookmarks = emptyList(),
                            onToggleBookmark = {},
                            onRemoveBookmark = {},
                            onSelectBookmark = {},
                            requestedFlow = "paged",
                            hasFlowOverride = false,
                            onFlowOverrideChanged = {},
                            onSelectContent = {},
                            onNavigateUp = {},
                            onNavigateLink = {},
                            onReturnToOrigin = {},
                            onChapterCompleted = onChapterCompleted,
                            preferences = preferences,
                        )
                    }
                }
            }
        }
        composeRule.waitForIdle()
    }

    private companion object {
        val motionChapter = ReaderNavigationTarget(
            contentId = "chapter-motion",
            title = "分页动画",

        )
        val motionDocument = ReaderDocument(
            identity = DocumentIdentity(BookIdentity.Remote("org.tsuyomi.reader.test", "page-motion"), motionChapter.contentId, null),
            title = motionChapter.title,
            blocks = listOf(
                ReaderBlock.Paragraph(
                    blockId = "page-segment",
                    text = "分页动画保留段落切片。" + "连续正文用于验证整页过渡。".repeat(1000),
                ),
            ),
        )
        val standardEnvironment = DisplayEnvironment(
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
    }
}
