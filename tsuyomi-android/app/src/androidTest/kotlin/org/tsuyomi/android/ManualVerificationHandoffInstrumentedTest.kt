/*
 * SPDX-FileCopyrightText: 2026 Tsuyomi Contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package org.tsuyomi.android

import android.content.pm.ActivityInfo
import android.net.Uri
import android.webkit.CookieManager
import android.webkit.WebResourceRequest
import android.webkit.RenderProcessGoneDetail
import android.webkit.WebResourceResponse
import android.view.View
import android.view.ViewGroup
import android.webkit.WebView
import android.webkit.WebViewClient
import android.view.MotionEvent
import android.os.SystemClock
import org.json.JSONObject
import org.json.JSONTokener
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.printToString
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.click
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasStateDescription
import androidx.compose.ui.test.longClick
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.isDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.ComposeTimeoutException
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performImeAction
import androidx.compose.ui.test.performScrollToIndex
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.assertIsNotDisplayed
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipe
import androidx.compose.ui.test.swipeUp
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.text.TextRange
import android.content.Context
import android.graphics.Rect
import android.view.inputmethod.InputMethodManager
import org.tsuyomi.core.ui.components.TSUYOMI_NAVIGATION_TAG_PREFIX
import androidx.compose.ui.test.performTextInput
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.test.espresso.Espresso.pressBack
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import java.io.ByteArrayInputStream
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.test.captureToImage
import org.tsuyomi.core.preferences.ColorSchemePreference
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.AfterClass
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Ignore
import org.junit.BeforeClass
import org.junit.Before
import org.junit.Rule
import org.tsuyomi.core.preferences.LibraryPreferencesRepository
import org.tsuyomi.feature.library.projectedEntries
import org.junit.Test
import org.junit.runner.RunWith
import org.tsuyomi.core.preferences.DisplayPreference
import org.tsuyomi.core.security.SourceCredentialPartition
import org.tsuyomi.shared.backup.PortableReaderPreferences
import org.tsuyomi.shared.model.BookIdentity
import org.tsuyomi.core.security.VerifiedBrowserSessionStore
import org.tsuyomi.core.security.VerifiedBrowserSession
import org.tsuyomi.feature.browse.BrowseUiState
import org.tsuyomi.shared.sourcecontract.HttpsOrigin
import kotlin.math.abs

@RunWith(AndroidJUnit4::class)
class ManualVerificationHandoffInstrumentedTest {
    @get:Rule
    val composeRule = createAndroidComposeRule<MainActivity>()

    @Before
    fun awaitPreviousSourceRuntimeCleanup() {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(30)
        while (quickJsLaneCount() != 0 && System.nanoTime() < deadline) {
            Thread.sleep(50)
        }
        assertEquals(0, quickJsLaneCount())
    }

    @Test
    fun standard_root_navigation_returns_to_native_bottom_after_real_ime_and_search_sheet() {
        cleanSessionState()
        Phase2SourceGateway.resetOperationCounts()
        val activity = composeRule.activity
        val window = activity.window
        val displayController = (activity.application as TsuyomiApplication).displayController
        val previousDisplay = runBlocking { displayController.preferences.first().displayPreference }
        val tolerance = activity.resources.displayMetrics.density * 2f
        val ime = activity.getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager
        data class NativeViewport(
            val width: Int,
            val height: Int,
            val content: Rect,
            val visible: Rect,
            val safeBottom: Int,
            val imeVisible: Boolean,
            val imeBottom: Int,
            val softInputMode: Int,
        )
        fun nativeViewport(): NativeViewport = composeRule.runOnUiThread {
            val decor = window.decorView
            val insets = requireNotNull(ViewCompat.getRootWindowInsets(decor))
            val content = activity.findViewById<View>(android.R.id.content)
            val location = IntArray(2)
            content.getLocationInWindow(location)
            NativeViewport(
                decor.width,
                decor.height,
                Rect(location[0], location[1], location[0] + content.width, location[1] + content.height),
                Rect().also(decor::getWindowVisibleDisplayFrame),
                decor.height - insets.getInsets(
                    WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout(),
                ).bottom,
                insets.isVisible(WindowInsetsCompat.Type.ime()),
                insets.getInsets(WindowInsetsCompat.Type.ime()).bottom,
                window.attributes.softInputMode,
            )
        }
        fun navigationBounds() = composeRule.onNode(
            hasText("浏览") and hasClickAction() and hasAnyAncestor(
                hasTestTag("${TSUYOMI_NAVIGATION_TAG_PREFIX}bottom_bar") or
                    hasTestTag("${TSUYOMI_NAVIGATION_TAG_PREFIX}compact_bottom_bar"),
            ),
        ).assertIsDisplayed().fetchSemanticsNode().boundsInWindow
        fun query() = composeRule.onNode(hasSetTextAction())
        fun waitForComposeText(text: String, present: Boolean = true) {
            composeRule.waitUntil(15_000) {
                composeRule.onAllNodesWithText(text).fetchSemanticsNodes().isNotEmpty() == present
            }
        }
        fun assertQueryRetained(expectedSearchRequests: Int = 0, checkIdleState: Boolean = true) {
            val config = query().fetchSemanticsNode().config
            assertEquals("雨狐", config[SemanticsProperties.EditableText].text)
            assertEquals("The middle caret must survive IME and modal return", TextRange(1), config[SemanticsProperties.TextSelectionRange])
            if (checkIdleState && expectedSearchRequests == 0) composeRule.onNodeWithText("输入查询后搜索").assertExists()
            assertEquals("Only the explicit fixture submission may dispatch a search", expectedSearchRequests, Phase2SourceGateway.searchRequestCount())
            assertEquals("The regression must never use external transport", 0, Phase2SourceGateway.liveTransportRequestCount())
            assertEquals(0, Phase2SourceGateway.websiteMutationCount())
        }
        try {
            runBlocking { displayController.setDisplayPreference(DisplayPreference.STANDARD) }
            waitForComposeText("书架")
            composeRule.onNodeWithText("浏览").performClick()
            composeRule.onNodeWithContentDescription("聚合搜索").performClick()
            waitForComposeText("输入查询后搜索")
            waitForComposeText("全部可用来源（1）")
            composeRule.waitUntil(10_000) { !nativeViewport().imeVisible }
            val baseline = nativeViewport()
            val baselineRoot = composeRule.onRoot(useUnmergedTree = true).fetchSemanticsNode().boundsInWindow
            val baselineNavigation = navigationBounds()
            assertEquals("Native edge-to-edge root must start full-height", Rect(0, 0, baseline.width, baseline.height), baseline.content)
            assertEquals(0f, baselineRoot.left, tolerance)
            assertEquals(baseline.width.toFloat(), baselineRoot.right, tolerance)
            assertEquals(0f, baselineRoot.top, tolerance)
            assertEquals(baseline.height.toFloat(), baselineRoot.bottom, tolerance)
            assertTrue(
                "Navigation baseline must sit immediately above the native system bar: $baselineNavigation, $baseline",
                baselineNavigation.bottom <= baseline.safeBottom + tolerance &&
                    baseline.safeBottom - baselineNavigation.bottom <= baselineNavigation.height / 4f,
            )

            // A real focused Compose text editor and InputMethodManager, not synthetic IME insets.
            query().performTouchInput { click() }
            query().performTextReplacement("雨狐")
            query().performSemanticsAction(SemanticsActions.SetSelection) { it(1, 1, false) }
            composeRule.runOnUiThread {
                val editor = requireNotNull(activity.currentFocus) { "Search query has no native focused editor" }
                ime.showSoftInput(editor, InputMethodManager.SHOW_IMPLICIT)
            }
            composeRule.waitUntil(10_000) {
                val native = nativeViewport()
                native.imeVisible && native.imeBottom > native.height - native.safeBottom &&
                    native.visible.bottom < baseline.visible.bottom - tolerance
            }
            var shown = nativeViewport()
            assertTrue("The native IME must actually be shown: $shown", shown.imeVisible)
            assertQueryRetained(checkIdleState = false)

            // Check each return independently: opening a sheet must not repair a failed IME return.
            // Check the clickable item, not the padded outer bar which still reaches the bottom.
            var beforeStatusGeometry: String? = null
            var beforeStatusDone: NativeViewport? = null
            var firstStatusDoneReturn: String? = null
            fun assertViewportRestored(checkpoint: String, expectedSearchRequests: Int = 0) {
                var stableSince = 0L
                try {
                    composeRule.waitUntil(10_000) {
                        val native = nativeViewport()
                        val root = composeRule.onRoot(useUnmergedTree = true).fetchSemanticsNode().boundsInWindow
                        val navigation = navigationBounds()
                        val restored = !native.imeVisible && native.width == baseline.width && native.height == baseline.height &&
                            native.content == baseline.content && abs(root.top - baselineRoot.top) <= tolerance &&
                            abs(root.bottom - baselineRoot.bottom) <= tolerance &&
                            abs(root.left - baselineRoot.left) <= tolerance && abs(root.right - baselineRoot.right) <= tolerance &&
                            abs(native.safeBottom - baseline.safeBottom) <= tolerance &&
                            abs((native.safeBottom - navigation.bottom) - (baseline.safeBottom - baselineNavigation.bottom)) <= tolerance &&
                            abs(navigation.center.y - baselineNavigation.center.y) <= tolerance &&
                            abs(native.visible.bottom - baseline.visible.bottom) <= tolerance
                        if (!restored) stableSince = 0L
                        else if (stableSince == 0L) stableSince = SystemClock.uptimeMillis()
                        restored && SystemClock.uptimeMillis() - stableSince >= 300L
                    }
                } catch (failure: ComposeTimeoutException) {
                    val returned = nativeViewport()
                    val discriminator = if (returned.imeVisible) {
                        "Native IME is still shown at $checkpoint; this is not the hidden-IME root-gap discriminator. "
                    } else {
                        "Native IME is hidden but root/navigation geometry was not restored at $checkpoint. "
                    }
                    throw AssertionError(
                        discriminator +
                            "baseline=$baseline nav=$baselineNavigation root=$baselineRoot; " +
                            "shown=$shown; beforeStatus=$beforeStatusGeometry; beforeDone=$beforeStatusDone; " +
                            "firstDoneReturn=$firstStatusDoneReturn; returned=$returned nav=${navigationBounds()} " +
                            "root=${composeRule.onRoot(useUnmergedTree = true).fetchSemanticsNode().boundsInWindow}",
                        failure,
                    )
                }
                assertTrue("The original root Activity and Window must remain mounted at $checkpoint", composeRule.activity === activity && composeRule.activity.window === window)
                assertQueryRetained(expectedSearchRequests)
            }

            // Native Back must restore the original viewport before any modal interaction.
            pressBack()
            assertViewportRestored("native keyboard Back, before opening any sheet")
            composeRule.onNodeWithText("条件").performClick()
            waitForComposeText("查询方式")
            pressBack()
            waitForComposeText("查询方式", present = false)
            assertViewportRestored("Conditions sheet Back")
            composeRule.onNodeWithText("输入查询后搜索").assertIsDisplayed()

            // Repeat on an applied result, not just the idle/Conditions negative control above.
            // The sole installed synthetic V1 source maps this keyword to search.html (two books).
            query().performTouchInput { click() }
            query().performSemanticsAction(SemanticsActions.SetSelection) { it(1, 1, false) }
            composeRule.runOnUiThread {
                ime.showSoftInput(requireNotNull(activity.currentFocus), 0)
            }
            composeRule.waitUntil(10_000) {
                val native = nativeViewport()
                native.imeVisible && native.imeBottom > native.height - native.safeBottom &&
                    native.visible.bottom < baseline.visible.bottom - tolerance
            }
            shown = nativeViewport()
            assertQueryRetained(checkIdleState = false)
            composeRule.onNodeWithContentDescription("提交搜索").assertIsEnabled().performTouchInput { click() }
            waitForComposeText("搜索完成")
            composeRule.onNodeWithText("搜索完成").assertIsDisplayed()
            val results = composeRule.onNodeWithTag("search-results-scroll")
            val fixtureTitles = listOf("雾港纪事", "星环邮差")
            val appliedSearchRequests = Phase2SourceGateway.searchRequestCount()
            assertEquals("One keyword submission to the sole fixture source must issue exactly one search", 1, appliedSearchRequests)
            assertQueryRetained(appliedSearchRequests)
            beforeStatusGeometry = "native=${nativeViewport()} nav=${navigationBounds()} " +
                "root=${composeRule.onRoot(useUnmergedTree = true).fetchSemanticsNode().boundsInWindow}"
            assertTrue("Status must be opened while the real keyboard remains shown: $beforeStatusGeometry", nativeViewport().imeVisible)
            // No Back, hide request or result-list scroll may precede this first Status/Done return.
            composeRule.onNodeWithText("搜索完成").assertIsDisplayed().performTouchInput { click() }
            waitForComposeText("来源状态")
            composeRule.onNodeWithText("Wenku8 搜索测试：已加载 2 项").assertIsDisplayed()
            val appliedSourceCount = composeRule.onAllNodesWithText("：已加载", substring = true).fetchSemanticsNodes().size
            assertEquals("The applied status sheet must describe the one installed fixture source", 1, appliedSourceCount)
            assertEquals(appliedSearchRequests, Phase2SourceGateway.searchRequestCount())
            beforeStatusDone = nativeViewport()
            composeRule.onNodeWithText("完成").assertIsDisplayed().performTouchInput { click() }
            waitForComposeText("来源状态", present = false)
            firstStatusDoneReturn = "native=${nativeViewport()} nav=${navigationBounds()} " +
                "root=${composeRule.onRoot(useUnmergedTree = true).fetchSemanticsNode().boundsInWindow}"
            // Observe the unmodified first return before even a semantic list scroll can repair it.
            // If Done leaves the IME shown, the oracle reports that distinct outcome; it never hides it.
            assertViewportRestored("applied SourceStatus visible Done, without prior keyboard Back or hide", appliedSearchRequests)

            fun assertAppliedResultsRetained() {
                fixtureTitles.forEach { title ->
                    results.performScrollToNode(hasText(title))
                    composeRule.onNodeWithText(title).assertIsDisplayed()
                    assertEquals(1, composeRule.onAllNodesWithText(title).fetchSemanticsNodes().size)
                }
                val retainedSourceCountLabel = "全部可用来源（$appliedSourceCount）"
                results.performScrollToNode(hasText(retainedSourceCountLabel))
                composeRule.onNodeWithText(retainedSourceCountLabel).assertIsDisplayed()
                assertQueryRetained(appliedSearchRequests)
            }
            assertAppliedResultsRetained()

            // Keep the independent applied-query Back control, after the untouched Done checkpoint.
            query().performTouchInput { click() }
            query().performSemanticsAction(SemanticsActions.SetSelection) { it(1, 1, false) }
            composeRule.runOnUiThread {
                ime.showSoftInput(requireNotNull(activity.currentFocus), InputMethodManager.SHOW_IMPLICIT)
            }
            composeRule.waitUntil(10_000) {
                val native = nativeViewport()
                native.imeVisible && native.imeBottom > native.height - native.safeBottom &&
                    native.visible.bottom < baseline.visible.bottom - tolerance
            }
            shown = nativeViewport()
            assertQueryRetained(appliedSearchRequests)
            pressBack()
            assertViewportRestored("applied query native keyboard Back, before reopening Status", appliedSearchRequests)
            assertAppliedResultsRetained()

            // Retain the original already-hidden-IME Status/Back negative control as well.
            composeRule.onNodeWithText("搜索完成").performScrollTo()
            composeRule.onNodeWithText("搜索完成").performClick()
            waitForComposeText("来源状态")
            composeRule.onNodeWithText("Wenku8 搜索测试：已加载 2 项").assertIsDisplayed()
            assertEquals(appliedSearchRequests, Phase2SourceGateway.searchRequestCount())
            pressBack()
            waitForComposeText("来源状态", present = false)
            assertViewportRestored("applied SourceStatus sheet Back", appliedSearchRequests)
            assertAppliedResultsRetained()
        } finally {
            try {
                composeRule.runOnUiThread {
                    activity.currentFocus?.clearFocus()
                    ime.hideSoftInputFromWindow(window.decorView.windowToken, 0)
                }
                composeRule.waitUntil(10_000) { !nativeViewport().imeVisible }
            } finally {
                runBlocking { displayController.setDisplayPreference(previousDisplay) }
            }
        }
    }

    @Test
    fun standard_settings_dialogs_restore_with_their_route_and_dismiss_without_popping_it() {
        cleanSessionState()
        runBlocking {
            (composeRule.activity.application as TsuyomiApplication).displayController
                .setDisplayPreference(DisplayPreference.STANDARD)
        }
        waitForText("书架")
        composeRule.onNodeWithText("更多").performClick()
        composeRule.onNodeWithText("关于").performClick()
        composeRule.onNodeWithText("开源许可证").performClick()
        waitForText("关闭")
        composeRule.activityRule.scenario.recreate()
        waitForText("关闭")
        composeRule.onNodeWithText("关闭").performClick()
        waitForTextGone("关闭")
        composeRule.onNodeWithText("开源许可证").assertIsDisplayed()
        pressBack()
        composeRule.onNodeWithText("帮助").performClick()
        waitForText("搜索帮助")
        assertTrue(composeRule.onAllNodesWithText("知道了").fetchSemanticsNodes().isEmpty())
        composeRule.onNodeWithText("更新检查如何工作？").performScrollTo().performClick()
        composeRule.waitUntil(timeoutMillis = 15_000) {
            composeRule.onAllNodesWithText("读完本批新章或“忽略当前更新”后会清除标记", substring = true)
                .fetchSemanticsNodes().isNotEmpty()
        }
        composeRule.activityRule.scenario.recreate()
        composeRule.waitUntil(timeoutMillis = 15_000) {
            composeRule.onAllNodesWithText("读完本批新章或“忽略当前更新”后会清除标记", substring = true)
                .fetchSemanticsNodes().isNotEmpty()
        }
        assertTrue(composeRule.onAllNodesWithText("知道了").fetchSemanticsNodes().isEmpty())
        composeRule.onNodeWithText("更新检查如何工作？").performClick()
        composeRule.waitUntil(timeoutMillis = 15_000) {
            composeRule.onAllNodesWithText("读完本批新章或“忽略当前更新”后会清除标记", substring = true)
                .fetchSemanticsNodes().isEmpty()
        }
        composeRule.onNodeWithText("搜索帮助").assertExists()
    }

    @Test
    fun standard_profile_completes_blocked_navigation_and_browser_session_handoff() {
        exerciseVerificationHandoff(DisplayPreference.STANDARD)
    }

    @Test
    fun standard_search_auto_returns_from_one_explicit_open_without_saving_cookies() {
        pauseStandardSearchForVerification()
        val mainFrames = AtomicInteger()
        val imageStarted = CountDownLatch(1)
        val releaseImage = CountDownLatch(1)
        val imageUrl = "https://www.wenku8.net/held-search-image.png"
        val html = searchFixture("search.html").replace(
            "<body>",
            """<body><script>document.cookie='foreground_probe=browser_only; Path=/; Secure';
                if(document.cookie.includes('foreground_probe=browser_only')){
                    var image=document.createElement('img');image.src='$imageUrl';document.body.appendChild(image);
                }
                </script>""",
        )
        try {
            openInitialSearchFixture(html, onMainFrameRequest = { mainFrames.incrementAndGet() }, onSubresourceRequest = { url ->
                if (url == imageUrl) {
                    imageStarted.countDown()
                    releaseImage.await(90, TimeUnit.SECONDS)
                }
            })
            waitForVerifiedOutcome("雾港纪事", targetContext.getString(R.string.verification_snapshot_unbound))
            assertEquals("The result must return while the cookie-gated image request is held", 0L, imageStarted.count)
        } finally {
            releaseImage.countDown()
        }
        composeRule.onNode(hasSetTextAction()).assertTextContains("challenge")
        assertEquals(null, VerifiedBrowserSessionStore(targetContext).getSnapshot(
            SourceCredentialPartition(WENKU8_SOURCE_ID, WENKU8_ORIGIN),
        ))
        assertEquals(1, mainFrames.get())
        assertEquals(1, Phase2SourceGateway.searchRequestCount())
        assertEquals(0, Phase2SourceGateway.websiteMutationCount())
    }

    @Test
    fun standard_search_challenge_keeps_manual_controls() {
        pauseStandardSearchForVerification()
        val html = searchFixture("challenge.html")
        val mainFrames = AtomicInteger()
        openInitialSearchFixture(html, onMainFrameRequest = { mainFrames.incrementAndGet() })
        waitForWebViewSettled(searchFixtureUrl("challenge"), html)
        assertSearchVerificationRemainsManual()
        assertEquals(1, mainFrames.get())
        composeRule.onNodeWithContentDescription("取消验证").performClick()
        waitForTextGone(targetContext.getString(R.string.verification_complete_action))
    }

    @Test
    fun standard_search_session_required_stays_manual_even_on_normal_page() {
        pauseStandardSearchForVerification("login")
        val html = searchFixture("search.html")
        val url = searchFixtureUrl("login")
        val mainFrames = AtomicInteger()
        openInitialSearchFixture(html, url, onMainFrameRequest = { mainFrames.incrementAndGet() })
        waitForWebViewSettled(url, html)
        assertSearchVerificationRemainsManual()
        composeRule.onNodeWithText("使用当前页面").performClick()
        waitForVerifiedOutcome("雾港纪事", targetContext.getString(R.string.verification_snapshot_unbound))
        assertEquals(1, mainFrames.get())
        assertEquals(1, Phase2SourceGateway.searchRequestCount())
    }

    @Test
    fun standard_search_touching_webview_keeps_an_exact_normal_page_manual() {
        pauseStandardSearchForVerification()
        val mainFrames = AtomicInteger()
        val allowResponse = CountDownLatch(1)
        val html = searchFixture("search.html")
        try {
            openInitialSearchFixture(html, onMainFrameRequest = {
                mainFrames.incrementAndGet()
                allowResponse.await(15, TimeUnit.SECONDS)
            })
            composeRule.onNodeWithTag("verification-webview", useUnmergedTree = true)
                .assertIsDisplayed().performTouchInput { click(center) }
        } finally {
            allowResponse.countDown()
        }
        waitForWebViewSettled(searchFixtureUrl("challenge"), html)
        assertSearchVerificationRemainsManual()
        composeRule.onNodeWithText("使用当前页面").performClick()
        waitForVerifiedOutcome("雾港纪事", targetContext.getString(R.string.verification_snapshot_unbound))
        assertEquals(1, mainFrames.get())
        assertEquals(1, Phase2SourceGateway.searchRequestCount())
    }
    private fun submitSearchQuery(text: String, replace: Boolean = false) {
        val query = composeRule.onNodeWithTag("search-query")
        composeRule.waitUntil(timeoutMillis = 15_000) { query.isDisplayed() }
        if (replace) query.performTextReplacement(text) else query.performTextInput(text)
        composeRule.waitUntil(timeoutMillis = 15_000) {
            runCatching {
                query.assertTextContains(text)
                composeRule.onNodeWithContentDescription("提交搜索").assertIsEnabled()
                true
            }.getOrDefault(false)
        }
        // Submit from the editor instead of clicking a trailing icon that can detach during IME relayout.
        query.performImeAction()
    }

    private fun pauseStandardSearchForVerification(query: String = "challenge") {
        cleanSessionState()
        Phase2SourceGateway.resetOperationCounts()
        runBlocking {
            (composeRule.activity.application as TsuyomiApplication).displayController
                .setDisplayPreference(DisplayPreference.STANDARD)
        }
        waitForText("书架")
        performPlatformClick("浏览")
        waitForText("聚合搜索")
        performPlatformClick("聚合搜索")
        waitForText("输入查询后搜索")
        submitSearchQuery(query)
        waitForText("来源请求未完成")
        assertEquals(1, Phase2SourceGateway.searchRequestCount())
        composeRule.onNodeWithTag("verification-webview", useUnmergedTree = true).assertDoesNotExist()
    }

    private fun assertSearchVerificationRemainsManual() {
        val observeUntil = SystemClock.elapsedRealtime() + 3_000L
        composeRule.waitUntil(5_000) {
            composeRule.onNodeWithText("使用当前页面").assertIsDisplayed()
            composeRule.onNodeWithText("保存会话并返回").assertIsDisplayed()
            assertEquals(1, Phase2SourceGateway.searchRequestCount())
            SystemClock.elapsedRealtime() >= observeUntil
        }
    }

    private fun openSearchStatus() {
        // The failure heading isn't the status trigger and per-source actions may be offscreen.
        val trigger = composeRule.onNode(hasText("来源状态") and hasClickAction())
        composeRule.waitUntil(15_000) { trigger.isDisplayed() }
        trigger.performClick()
        waitForText("完成")
    }

    private fun waitForRequestPageAction(label: String) {
        val control = composeRule.onNodeWithContentDescription(label)
        composeRule.waitUntil("Verification route did not expose $label", 15_000) { control.isDisplayed() }
        control.assertIsEnabled()
    }

    private fun searchFixtureUrl(query: String) =
        "https://www.wenku8.net/modules/article/search.php?searchtype=articlename&searchkey=$query&page=1"

    private fun searchFixture(asset: String): String = targetContext.assets.open(asset).bufferedReader().use { it.readText() }

    private fun openInitialSearchFixture(
        html: String,
        url: String = searchFixtureUrl("challenge"),
        profile: DisplayPreference = DisplayPreference.STANDARD,
        expectedReason: String? = null,
        onMainFrameRequest: (String) -> Unit = {},
        onSubresourceRequest: (String) -> Unit = {},
    ) {
        waitForText("来源请求未完成")
        val openPage = if (profile == DisplayPreference.EINK) {
            openSearchStatus()
            expectedReason?.let { waitForText(it) }
            targetContext.getString(org.tsuyomi.feature.search.R.string.search_open_verification).also { waitForText(it) }
        } else {
            val label = targetContext.getString(
                org.tsuyomi.feature.search.R.string.search_verify_source_action, "Wenku8 搜索测试",
            )
            composeRule.onNodeWithTag("search-results-scroll").performScrollToNode(hasText(label))
            label
        }
        val requested = CountDownLatch(1)
        composeRule.runOnUiThread {
            verificationFixtureOnWebViewCreated = { view ->
                interceptVerifiedPages(view, mapOf(url to html), onMainFrameRequest = { requestedUrl ->
                    if (requestedUrl == url) requested.countDown()
                    onMainFrameRequest(requestedUrl)
                }, onSubresourceRequest = onSubresourceRequest)
            }
        }
        try {
            composeRule.onNodeWithText(openPage).assertIsDisplayed().assertIsEnabled().performClick()
            composeRule.waitUntil("Initial fixture page was requested", 15_000) { requested.count == 0L }
        } finally {
            composeRule.runOnUiThread { verificationFixtureOnWebViewCreated = null }
        }
    }

    @Test
    fun standard_search_consumes_one_explicit_verified_page_without_native_retry() {
        pauseStandardSearchForVerification("login")
        openInitialSearchFixture(searchFixture("login.html"), searchFixtureUrl("login"))
        composeRule.onNodeWithContentDescription("打开对应搜索页面").assertIsDisplayed()
        waitForWebViewSettled()
        composeRule.onNodeWithTag("verification-host-identity", useUnmergedTree = true).assertIsDisplayed()
        val identityBounds = composeRule.onNodeWithTag("verification-host-identity", useUnmergedTree = true)
            .fetchSemanticsNode()
            .boundsInWindow
        val dockBounds = composeRule.onNodeWithTag("verification-action-dock", useUnmergedTree = true)
            .assertIsDisplayed()
            .fetchSemanticsNode()
            .boundsInWindow
        val webViewBounds = composeRule.onNodeWithTag("verification-webview", useUnmergedTree = true)
            .assertIsDisplayed()
            .fetchSemanticsNode()
            .boundsInWindow
        val safeBounds = composeRule.runOnUiThread {
            val view = composeRule.activity.window.decorView
            val insets = requireNotNull(ViewCompat.getRootWindowInsets(view)).getInsets(
                WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout() or WindowInsetsCompat.Type.ime(),
            )
            android.graphics.Rect(insets.left, insets.top, view.width - insets.right, view.height - insets.bottom)
        }
        val windowWidth = composeRule.runOnUiThread { composeRule.activity.window.decorView.width.toFloat() }
        assertTrue("Verification WebView overlaps the status/cutout area: $webViewBounds", webViewBounds.top >= safeBounds.top)
        assertTrue("Verification WebView overlaps the left unsafe area: $webViewBounds", webViewBounds.left >= safeBounds.left)
        assertTrue("Verification WebView overlaps the right unsafe area: $webViewBounds", webViewBounds.right <= safeBounds.right)
        assertTrue("Verification WebView overlaps navigation or the IME: $webViewBounds", webViewBounds.bottom <= safeBounds.bottom)
        assertTrue(
            "Verification host identity should stay away from common left-aligned site titles: $identityBounds",
            identityBounds.center.x > windowWidth * 0.5f,
        )
        val actionBounds = listOf(
            composeRule.onNodeWithContentDescription("取消验证").fetchSemanticsNode().boundsInWindow,
            composeRule.onNodeWithContentDescription("打开对应搜索页面").fetchSemanticsNode().boundsInWindow,
            composeRule.onNodeWithText("使用当前页面").fetchSemanticsNode().boundsInWindow,
            composeRule.onNodeWithText("保存会话并返回").fetchSemanticsNode().boundsInWindow,
        )
        val actionCenters = actionBounds.map { it.center.y }
        assertTrue(
            "Verification actions are not one compact horizontal group: $actionCenters",
            requireNotNull(actionCenters.maxOrNull()) - requireNotNull(actionCenters.minOrNull()) < 2f,
        )
        assertTrue(
            "Verification action row must not add enclosing toolbar gutters: $dockBounds, $actionBounds",
            kotlin.math.abs(dockBounds.left - actionBounds.minOf { it.left }) < 1f &&
                kotlin.math.abs(dockBounds.top - actionBounds.minOf { it.top }) < 1f &&
                kotlin.math.abs(dockBounds.right - actionBounds.maxOf { it.right }) < 1f &&
                kotlin.math.abs(dockBounds.bottom - actionBounds.maxOf { it.bottom }) < 1f,
        )
        val displayController = (composeRule.activity.application as TsuyomiApplication).displayController
        val previousScheme = runBlocking { displayController.preferences.first().colorSchemePreference }
        try {
            runBlocking { displayController.setColorSchemePreference(ColorSchemePreference.DARK) }
            composeRule.waitForIdle()
            for (label in listOf("取消验证", "打开对应搜索页面")) {
                val pixels = composeRule.onNodeWithContentDescription(label).captureToImage().toPixelMap()
                var minimum = 1f
                var maximum = 0f
                for (y in 0 until pixels.height) {
                    for (x in 0 until pixels.width) {
                        val luminance = pixels[x, y].luminance()
                        minimum = minOf(minimum, luminance)
                        maximum = maxOf(maximum, luminance)
                    }
                }
                val contrast = (maximum + 0.05f) / (minimum + 0.05f)
                assertTrue("Floating night action is unreadable over the webpage: $label contrast=$contrast", contrast >= 3f)
            }
        } finally {
            runBlocking { displayController.setColorSchemePreference(previousScheme) }
        }
        composeRule.onNodeWithText("此验证由宿主应用发起。", substring = true).assertDoesNotExist()
        val searchHtml = targetContext.assets.open("search.html").bufferedReader().use { it.readText() }
        val searchUrl =
            "https://www.wenku8.net/modules/article/search.php?searchtype=articlename&searchkey=login&page=1"
        val searchFixtureRequested = installVerifiedPageFixture(searchUrl, searchHtml)
        composeRule.onNodeWithContentDescription("打开对应搜索页面").performClick()
        assertTrue("Verified search fixture was not requested", searchFixtureRequested.await(15, TimeUnit.SECONDS))
        waitForText("使用当前页面")
        waitForWebViewSettled(searchUrl, searchHtml)
        composeRule.onNodeWithText("使用当前页面").performClick()
        composeRule.waitUntil(15_000) {
            runCatching {
                composeRule.onNodeWithTag("verification-action-dock", useUnmergedTree = true).assertDoesNotExist()
            }.isSuccess
        }
        waitForVerifiedOutcome(
            successText = "雾港纪事",
            unboundText = "当前页面未与暂停的搜索请求绑定。请点击“打开对应搜索页面”，等待自动跳转和页面加载完成后重试。",
        )
        assertEquals(1, Phase2SourceGateway.searchRequestCount())
        performPlatformClick("雾港纪事")
        waitForText("简介")
    }

    @Test
    fun e_ink_search_consumes_exact_second_step_without_replaying_native_search() {
        cleanSessionState()
        Phase2SourceGateway.resetOperationCounts()
        runBlocking {
            (composeRule.activity.application as TsuyomiApplication).displayController
                .setDisplayPreference(DisplayPreference.EINK)
        }
        waitForText("书架")
        performPlatformClick("浏览")
        performPlatformClick("聚合搜索")
        submitSearchQuery("two-step")
        waitForText("来源请求未完成")
        assertEquals(2, Phase2SourceGateway.searchRequestCount())
        openInitialSearchFixture(
            searchFixture("login.html"), searchFixtureUrl("fixture-login-session"),
            profile = DisplayPreference.EINK, expectedReason = "来源需要登录",
        )
        waitForWebViewSettled()

        val cookieSet = CountDownLatch(1)
        val cookieAccepted = AtomicBoolean(false)
        composeRule.runOnUiThread {
            CookieManager.getInstance().setCookie(
                WENKU8_ORIGIN.canonical,
                "fixture_session=accepted; Path=/; Secure",
            ) {
                cookieAccepted.set(it)
                cookieSet.countDown()
            }
        }
        assertTrue(cookieSet.await(5, TimeUnit.SECONDS))
        assertTrue(cookieAccepted.get())
        val searchHtml = targetContext.assets.open("search.html").bufferedReader().use { it.readText() }
        val searchUrl =
            "https://www.wenku8.net/modules/article/search.php?searchtype=articlename&searchkey=fixture-login-session&page=1"
        val searchRequested = installVerifiedPageFixture(searchUrl, searchHtml)
        composeRule.onNodeWithContentDescription("打开对应搜索页面").assertIsDisplayed().performClick()
        assertTrue(searchRequested.await(15, TimeUnit.SECONDS))
        waitForWebViewSettled(searchUrl, searchHtml)
        composeRule.onNodeWithText("使用当前页面").assertIsDisplayed().performClick()
        waitForVerifiedOutcome(
            successText = "雾港纪事",
            unboundText = targetContext.getString(R.string.verification_snapshot_unbound),
        )
        composeRule.onNode(hasSetTextAction()).assertTextContains("two-step")
        assertEquals(2, Phase2SourceGateway.searchRequestCount())
        assertEquals(0, Phase2SourceGateway.websiteMutationCount())
        // ADR 0017: explicit user-confirmed page return on unbroken opening lineage saves first-time
        // non-UID cookies without replaying the native search request.
        val savedSession = requireNotNull(VerifiedBrowserSessionStore(targetContext).getSnapshot(
            SourceCredentialPartition(WENKU8_SOURCE_ID, WENKU8_ORIGIN),
        )).session
        assertTrue(savedSession.requestCookies.contains("fixture_session=accepted"))
        assertTrue(savedSession.userAgent.isNotBlank())
        performPlatformClick("雾港纪事")
        waitForText("书籍详情")
        waitForDirectoryChapterIndex()
        waitForText("第一章 雾中的灯塔")
        assertEquals(1, Phase2SourceGateway.directoryRequestCount())
        pressBack()
        waitForText("雾港纪事")
        assertEquals(2, Phase2SourceGateway.searchRequestCount())
    }

    @Test
    fun standard_detail_controls_stay_inside_landscape_system_bars() {
        cleanSessionState()
        runBlocking {
            (composeRule.activity.application as TsuyomiApplication).displayController
                .setDisplayPreference(DisplayPreference.STANDARD)
        }
        waitForText("书架")
        performPlatformClick("浏览")
        waitForText("聚合搜索")
        performPlatformClick("聚合搜索")
        waitForText("输入查询后搜索")
        submitSearchQuery("fixture")
        waitForText("雾港纪事")
        performPlatformClick("雾港纪事")
        waitForText("上次更新：2026-02-03")
        composeRule.onNodeWithTag("book-detail-scroll", useUnmergedTree = true).performScrollToIndex(0)
        try {
            composeRule.runOnUiThread {
                composeRule.activity.requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE
            }
            composeRule.waitUntil(15_000) {
                composeRule.runOnUiThread {
                    val view = composeRule.activity.window.decorView
                    view.width > view.height
                }
            }
            waitForText("上次更新：2026-02-03", timeoutMillis = 30_000)
            val (safeLeft, safeRight) = composeRule.runOnUiThread {
                val view = composeRule.activity.window.decorView
                val insets = requireNotNull(ViewCompat.getRootWindowInsets(view)).getInsets(
                    WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout(),
                )
                insets.left.toFloat() to (view.width - insets.right).toFloat()
            }
            listOf("detail-rating-row", "detail-library-action").forEach { tag ->
                val node = composeRule.onNodeWithTag(tag, useUnmergedTree = true)
                node.performScrollTo()
                val bounds = node.assertIsDisplayed().fetchSemanticsNode().boundsInWindow
                assertTrue("$tag extends beneath the left system bar: $bounds", bounds.left >= safeLeft)
                assertTrue("$tag extends beneath the right system bar: $bounds > $safeRight", bounds.right <= safeRight)
            }
            composeRule.onNodeWithContentDescription("更多加入选项").performClick()
            waitForText("稍后再读")
            pressBack()
        } finally {
            composeRule.runOnUiThread {
                composeRule.activity.requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_PORTRAIT
            }
            composeRule.waitUntil(15_000) {
                composeRule.runOnUiThread {
                    val view = composeRule.activity.window.decorView
                    view.width < view.height
                }
            }
        }
    }

    @Test
    fun standard_detail_author_link_submits_once_and_restores_applied_results() {
        cleanSessionState()
        runBlocking {
            (composeRule.activity.application as TsuyomiApplication).displayController
                .setDisplayPreference(DisplayPreference.STANDARD)
        }
        waitForText("书架")
        performPlatformClick("浏览")
        waitForText("聚合搜索")
        performPlatformClick("聚合搜索")
        waitForText("输入查询后搜索")
        submitSearchQuery("fixture")
        waitForText("雾港纪事")
        composeRule.onNodeWithText("星环邮差").assertIsDisplayed()
        performPlatformClick("雾港纪事")
        waitForText("上次更新：2026-02-03")
        composeRule.onNodeWithText("尚未开始").assertDoesNotExist()
        composeRule.onNodeWithText("已有阅读进度").assertDoesNotExist()
        Phase2SourceGateway.resetOperationCounts()

        composeRule.onNodeWithTag("detail-author").performClick()
        waitForText("聚合搜索")
        waitForText("雾港纪事")
        composeRule.onNode(hasSetTextAction()).assertTextContains("林川")
        composeRule.onNodeWithText("星环邮差").assertDoesNotExist()
        assertEquals(1, Phase2SourceGateway.searchRequestCount())

        performPlatformClick("雾港纪事")
        waitForText("上次更新：2026-02-03")
        pressBack()
        try {
            waitForText("聚合搜索")
        } catch (failure: androidx.compose.ui.test.ComposeTimeoutException) {
            System.err.println(composeRule.onRoot(useUnmergedTree = true).printToString())
            throw failure
        }
        composeRule.onNodeWithText("雾港纪事").assertIsDisplayed()
        composeRule.onNodeWithText("星环邮差").assertDoesNotExist()
        assertEquals(1, Phase2SourceGateway.searchRequestCount())
        composeRule.activityRule.scenario.recreate()
        waitForText("聚合搜索")
        composeRule.onNodeWithText("雾港纪事").assertIsDisplayed()
        assertEquals(1, Phase2SourceGateway.searchRequestCount())
        performPlatformClick("条件")
        waitForText("查询方式")
        performPlatformClick("关键词")
        performPlatformClick("完成")
        submitSearchQuery("fixture", replace = true)
        waitForText("星环邮差")
        assertEquals(2, Phase2SourceGateway.searchRequestCount())
        assertEquals(0, Phase2SourceGateway.websiteMutationCount())
    }

    @Test
    fun standard_detail_consumes_one_explicit_verified_page_without_native_replay() {
        cleanSessionState()
        Phase2SourceGateway.resetOperationCounts()
        runBlocking {
            (composeRule.activity.application as TsuyomiApplication).displayController
                .setDisplayPreference(DisplayPreference.STANDARD)
        }
        waitForText("书架")
        performPlatformClick("浏览")
        waitForText("聚合搜索")
        performPlatformClick("聚合搜索")
        waitForText("输入查询后搜索")
        submitSearchQuery("fixture")
        waitForText("雾港纪事")
        Phase2SourceGateway.requireVerificationForNextDetailRequest()
        performPlatformClick("雾港纪事")
        waitForText("打开手动登录或验证")
        assertEquals(1, Phase2SourceGateway.detailRequestCount())
        assertEquals(1, Phase2SourceGateway.directoryRequestCount())

        composeRule.onNodeWithText("打开手动登录或验证").performClick()
        waitForRequestPageAction("打开对应详情页面")
        waitForWebViewSettled()
        val detailHtml = targetContext.assets.open("detail.html").bufferedReader().use { it.readText() }
        val detailUrl = "https://www.wenku8.net/book/1234.htm"
        val detailFixtureRequested = installVerifiedPageFixture(detailUrl, detailHtml)
        composeRule.onNodeWithContentDescription("打开对应详情页面").performClick()
        assertTrue("Verified detail fixture was not requested", detailFixtureRequested.await(15, TimeUnit.SECONDS))
        waitForText("使用当前页面")
        waitForWebViewSettled(detailUrl, detailHtml)
        composeRule.onNodeWithText("使用当前页面").performClick()
        waitForVerifiedOutcome(
            successText = "简介",
            unboundText = "当前页面未与暂停的详情请求绑定。请点击“打开对应详情页面”，等待自动跳转和页面加载完成后重试。",
        )
        waitForText("第一章 雾中的灯塔")
        assertEquals(1, Phase2SourceGateway.detailRequestCount())
        assertEquals(1, Phase2SourceGateway.directoryRequestCount())
    }

    @Test
    fun standard_chapter_handoff_retains_directory_for_adjacent_navigation() {
        cleanSessionState()
        Phase2SourceGateway.resetOperationCounts()
        runBlocking {
            (composeRule.activity.application as TsuyomiApplication).displayController
                .setDisplayPreference(DisplayPreference.STANDARD)
        }
        waitForText("书架")
        performPlatformClick("浏览")
        waitForText("聚合搜索")
        performPlatformClick("聚合搜索")
        waitForText("输入查询后搜索")
        submitSearchQuery("fixture")
        waitForText("雾港纪事")
        performPlatformClick("雾港纪事")
        waitForText("简介")
        waitForDirectoryChapterIndex()
        waitForText("第一章 雾中的灯塔")
        Phase2SourceGateway.requireVerificationForNextChapterRequest()
        performPlatformClick("第一章 雾中的灯塔")
        waitForText("打开手动登录或验证")
        assertEquals(1, Phase2SourceGateway.chapterRequestCount())
        assertEquals(1, Phase2SourceGateway.directoryRequestCount())

        performPlatformClick("打开手动登录或验证")
        waitForRequestPageAction("打开对应章节页面")
        waitForWebViewSettled()
        val chapterHtml = targetContext.assets.open("chapter.html").bufferedReader().use { it.readText() }
        val chapterUrl = "https://www.wenku8.net/modules/article/reader.php?aid=1234&cid=10001"
        val chapterFixtureRequested = installVerifiedPageFixture(chapterUrl, chapterHtml)
        composeRule.onNodeWithContentDescription("打开对应章节页面").performClick()
        assertTrue("Verified chapter fixture was not requested", chapterFixtureRequested.await(15, TimeUnit.SECONDS))
        waitForText("使用当前页面")
        waitForWebViewSettled(chapterUrl, chapterHtml)
        composeRule.onNodeWithText("使用当前页面").performClick()
        waitForVerifiedOutcome(
            successText = "第一章 雾中的灯塔",
            unboundText = "当前页面未与暂停的章节请求绑定。请点击“打开对应章节页面”，等待自动跳转和页面加载完成后重试。",
        )
        assertEquals(1, Phase2SourceGateway.chapterRequestCount("10001"))
        assertEquals(1, Phase2SourceGateway.directoryRequestCount())

        composeRule.onNodeWithText("下一章").assertIsEnabled().performClick()
        waitForText("第二章 旧船票")
        assertEquals(1, Phase2SourceGateway.chapterRequestCount("10001"))
        assertEquals(1, Phase2SourceGateway.chapterRequestCount("10002"))
    }


    @Test
    fun e_ink_profile_completes_blocked_navigation_and_browser_session_handoff() {
        exerciseVerificationHandoff(DisplayPreference.EINK)
    }

    @Test
    fun standard_verification_identity_leaves_top_controls_and_same_origin_login_usable() {
        cleanSessionState()
        Phase2SourceGateway.resetOperationCounts()
        val displayController = (composeRule.activity.application as TsuyomiApplication).displayController
        runBlocking { displayController.setDisplayPreference(DisplayPreference.STANDARD) }
        waitForText("书架")
        performPlatformClick("浏览")
        performPlatformClick("聚合搜索")
        submitSearchQuery("challenge")
        openInitialSearchFixture(searchFixture("challenge.html"))
        waitForWebViewSettled()

        val homeUrl = "${WENKU8_ORIGIN.canonical}/fixture-verification-home.php"
        val loginUrl = "${WENKU8_ORIGIN.canonical}/fixture-verification-login.php"
        val homeHtml = """
            <!doctype html><html><head>
            <meta name="viewport" content="width=device-width,initial-scale=1">
            <style>body{margin:0}#target{position:fixed;top:0;left:16px;width:56px;height:80px}
            #target.open{left:auto;right:16px}#login{position:fixed;top:96px;right:16px;
            display:block;padding:16px;font-size:18px}</style></head><body>
            <button id="target" type="button" data-clicks="0" aria-label="Fixture menu"
            onclick="this.dataset.clicks=String(Number(this.dataset.clicks)+1);this.classList.toggle('open');document.getElementById('menu').hidden=!this.classList.contains('open')">Menu</button>
            <nav id="menu" hidden><a id="login" href="$loginUrl">Login</a></nav>
            <input id="draft" type="hidden" value="homepage">
            </body></html>
        """.trimIndent()
        val loginHtml = """
            <!doctype html><html><head>
            <meta name="viewport" content="width=device-width,initial-scale=1">
            <style>body{margin:0}#draft{position:absolute;left:24px;top:120px;
            width:220px;height:48px;font-size:18px}</style></head><body>
            <label for="draft">Fixture username</label><input id="draft" value="" autocomplete="off">
            <button id="target" type="button" data-clicks="0">Continue</button>
            </body></html>
        """.trimIndent()
        val requested = installVerifiedPageFixture(homeUrl, homeHtml, mapOf(loginUrl to loginHtml))
        val originalWebView = composeRule.runOnUiThread {
            requireNotNull(findWebView(composeRule.activity.window.decorView)).also { it.loadUrl(homeUrl) }
        }
        assertTrue("The homepage fixture was not requested", requested.await(15, TimeUnit.SECONDS))
        waitForWebViewSettled(homeUrl, homeHtml)
        waitForWebViewVisualState()

        fun assertIdentityOutsideWebViewport() {
            val identity = composeRule.onNodeWithTag("verification-host-identity")
                .assertIsDisplayed().fetchSemanticsNode()
            assertTrue("Trusted source identity must not offer a click action", !identity.config.contains(SemanticsActions.OnClick))
            composeRule.onNodeWithText(targetContext.getString(R.string.verification_host_identity, "Wenku8 搜索测试"))
                .assertIsDisplayed()
            val bounds = identity.boundsInWindow
            composeRule.runOnUiThread {
                val view = requireNotNull(findWebView(composeRule.activity.window.decorView))
                assertTrue("Reflow must keep the existing controlled WebView", view === originalWebView)
                assertEquals(ViewGroup.LayoutParams.MATCH_PARENT, view.layoutParams.width)
                assertEquals(ViewGroup.LayoutParams.MATCH_PARENT, view.layoutParams.height)
                val location = IntArray(2).also(view::getLocationInWindow)
                val density = view.resources.displayMetrics.density
                val spacing = org.tsuyomi.core.ui.theme.TsuyomiSpacing.Sm.value * density
                val tolerance = density * 2f
                val safeTop = requireNotNull(ViewCompat.getRootWindowInsets(view)).getInsets(
                    WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout(),
                ).top
                assertEquals("Safe top must be applied only once to the host strip", safeTop + spacing, bounds.top, tolerance)
                assertTrue("Host identity must not overlap the native website viewport", bounds.bottom <= location[1] + tolerance)
                assertEquals("No second safe-top padding belongs inside the WebView", bounds.bottom + spacing, location[1].toFloat(), tolerance)
            }
        }
        assertIdentityOutsideWebViewport()
        tapWebViewProbe(readWebViewTouchProbe(), "target")
        composeRule.waitUntil(5_000) { readWebViewTouchProbe().getInt("clicks") == 1 }
        waitForWebViewVisualState()
        // The open menu moves its real close control to the top right, underneath the old overlay.
        tapWebViewProbe(readWebViewTouchProbe(), "target")
        composeRule.waitUntil(5_000) { readWebViewTouchProbe().getInt("clicks") == 2 }
        waitForWebViewVisualState()
        tapWebViewProbe(readWebViewTouchProbe(), "target")
        composeRule.waitUntil(5_000) { readWebViewTouchProbe().getInt("clicks") == 3 }
        waitForWebViewVisualState()
        tapWebViewProbe(readWebViewTouchProbe(targetId = "login"), "target")
        waitForWebViewSettled(loginUrl, loginHtml)
        waitForWebViewVisualState()
        assertIdentityOutsideWebViewport()
        composeRule.onNodeWithTag("verification-feedback").assertDoesNotExist()
        tapWebViewProbe(readWebViewTouchProbe(), "draft")
        composeRule.waitUntil(5_000) { readWebViewTouchProbe().getString("focused") == "draft" }
        InstrumentationRegistry.getInstrumentation().sendStringSync("fixture-user")
        composeRule.waitUntil(5_000) { readWebViewTouchProbe().getString("draft") == "fixture-user" }
        val ime = composeRule.activity.getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager
        composeRule.runOnUiThread { ime.showSoftInput(originalWebView, InputMethodManager.SHOW_IMPLICIT) }
        composeRule.waitUntil(10_000) {
            composeRule.runOnUiThread {
                ViewCompat.getRootWindowInsets(originalWebView)?.isVisible(WindowInsetsCompat.Type.ime()) == true
            }
        }
        composeRule.onNodeWithTag("verification-action-dock").assertIsDisplayed()
        assertIdentityOutsideWebViewport()
        assertEquals("fixture-user", readWebViewTouchProbe().getString("draft"))
        pressBack()
        composeRule.waitUntil(10_000) {
            composeRule.runOnUiThread {
                ViewCompat.getRootWindowInsets(originalWebView)?.isVisible(WindowInsetsCompat.Type.ime()) == false
            }
        }
        assertIdentityOutsideWebViewport()
        assertEquals("fixture-user", readWebViewTouchProbe().getString("draft"))
        performPlatformClick(targetContext.getString(R.string.verification_cancel_action))
        waitForText("challenge")
        assertEquals(0, Phase2SourceGateway.liveTransportRequestCount())
        assertEquals(0, Phase2SourceGateway.websiteMutationCount())
    }

    @Test
    fun e_ink_webview_pixels_match_native_taps_and_profile_switch_preserves_form() {
        cleanSessionState()
        val displayController = (composeRule.activity.application as TsuyomiApplication).displayController
        runBlocking { displayController.setDisplayPreference(DisplayPreference.EINK) }
        waitForText("书架")
        performPlatformClick("浏览")
        performPlatformClick("聚合搜索")
        submitSearchQuery("challenge")
        openInitialSearchFixture(searchFixture("challenge.html"), profile = DisplayPreference.EINK)
        waitForWebViewSettled()
        val url = "https://www.wenku8.net/login.php"
        // Keep viewport-relative content: a WRAP_CONTENT native binding incorrectly collapses vh.
        val html = """
            <!doctype html><html><head>
            <meta name="viewport" content="width=device-width,initial-scale=1">
            <style>body{margin:0;background:white}#target{position:absolute;left:40px;top:140px;
            width:120px;height:72px;border:0;background:#ff0000}#draft{position:absolute;
            left:40px;top:250px;width:180px;height:42px;font-size:16px}</style></head><body>
            <button type="button" id="target" aria-label="Fixture action" data-clicks="0"
            onclick="this.dataset.clicks=String(Number(this.dataset.clicks)+1);document.getElementById('draft').value='edited-'+this.dataset.clicks"></button>
            <input id="draft" value="initial"><div style="height:1000vh"></div>
            </body></html>
        """.trimIndent()
        val requested = installVerifiedPageFixture(url, html)
        composeRule.runOnUiThread { requireNotNull(findWebView(composeRule.activity.window.decorView)).loadUrl(url) }
        assertTrue(requested.await(15, TimeUnit.SECONDS))
        waitForWebViewSettled(url, html)
        waitForWebViewVisualState()
        val viewportHeight = composeRule.runOnUiThread {
            requireNotNull(findWebView(composeRule.activity.window.decorView)).height
        }
        val renderedHeight = composeRule.runOnUiThread {
            val view = requireNotNull(findWebView(composeRule.activity.window.decorView))
            assertEquals(ViewGroup.LayoutParams.MATCH_PARENT, view.layoutParams.height)
            @Suppress("DEPRECATION")
            view.contentHeight * view.scale
        }
        assertTrue("Viewport-relative HTML must render beyond five native viewports", renderedHeight > viewportHeight * 5f)
        composeRule.onNodeWithContentDescription("首页").assertIsNotEnabled()
        composeRule.onNodeWithContentDescription("末页").assertIsEnabled()
        composeRule.onNodeWithContentDescription("下一页").assertIsEnabled().performClick()
        composeRule.waitUntil(5_000) {
            composeRule.runOnUiThread {
                requireNotNull(findWebView(composeRule.activity.window.decorView)).scrollY > 0
            }
        }
        val pageOffset = composeRule.runOnUiThread {
            requireNotNull(findWebView(composeRule.activity.window.decorView)).scrollY
        }
        assertTrue("Native paging must not skip content beyond one viewport", pageOffset in 1..viewportHeight)
        assertEquals("initial", readWebViewTouchProbe().getString("draft"))
        composeRule.onNodeWithContentDescription("上一页").assertIsEnabled().performClick()
        composeRule.waitUntil(5_000) {
            composeRule.runOnUiThread {
                requireNotNull(findWebView(composeRule.activity.window.decorView)).scrollY == 0
            }
        }
        composeRule.onNodeWithContentDescription("首页").assertIsNotEnabled()
        composeRule.onNodeWithContentDescription("末页").assertIsEnabled().performClick()
        composeRule.waitUntil(5_000) {
            composeRule.runOnUiThread {
                val webView = requireNotNull(findWebView(composeRule.activity.window.decorView))
                webView.scrollY > viewportHeight * 5 && !webView.canScrollVertically(1)
            }
        }
        composeRule.onNodeWithContentDescription("末页").assertIsNotEnabled()
        assertEquals("initial", readWebViewTouchProbe().getString("draft"))
        composeRule.onNodeWithContentDescription("首页").assertIsEnabled().performClick()
        composeRule.waitUntil(5_000) {
            composeRule.runOnUiThread {
                requireNotNull(findWebView(composeRule.activity.window.decorView)).scrollY == 0
            }
        }
        composeRule.onNodeWithContentDescription("首页").assertIsNotEnabled()
        assertEquals("initial", readWebViewTouchProbe().getString("draft"))
        waitForWebViewVisualState()
        val initial = readWebViewTouchProbe()
        assertWebViewTargetPixel(initial, grayscale = true)
        tapWebViewProbe(initial, "target")
        composeRule.waitUntil(5_000) { readWebViewTouchProbe().getInt("clicks") == 1 }
        assertEquals("edited-1", readWebViewTouchProbe().getString("draft"))
        tapWebViewProbe(readWebViewTouchProbe(), "draft")
        composeRule.waitUntil(5_000) { readWebViewTouchProbe().getString("focused") == "draft" }
        InstrumentationRegistry.getInstrumentation().sendStringSync("x")
        composeRule.waitUntil(5_000) { readWebViewTouchProbe().getString("draft") == "edited-1x" }
        val imeVisible = composeRule.runOnUiThread {
            ViewCompat.getRootWindowInsets(composeRule.activity.window.decorView)
                ?.isVisible(WindowInsetsCompat.Type.ime()) == true
        }
        if (imeVisible) pressBack()
        runBlocking { displayController.setDisplayPreference(DisplayPreference.STANDARD) }
        waitForText(targetContext.getString(R.string.verification_complete_action))
        waitForWebViewVisualState()
        val standard = readWebViewTouchProbe()
        assertEquals("edited-1x", standard.getString("draft"))
        assertEquals(1, standard.getInt("clicks"))
        assertWebViewTargetPixel(standard, grayscale = false)
        tapWebViewProbe(standard, "target")
        composeRule.waitUntil(5_000) { readWebViewTouchProbe().getInt("clicks") == 2 }
        runBlocking { displayController.setDisplayPreference(DisplayPreference.EINK) }
        waitForText(targetContext.getString(R.string.verification_done))
        waitForWebViewVisualState()
        val restored = readWebViewTouchProbe()
        assertEquals("edited-2", restored.getString("draft"))
        assertEquals(2, restored.getInt("clicks"))
        assertWebViewTargetPixel(restored, grayscale = true)
        tapWebViewProbe(restored, "target")
        composeRule.waitUntil(5_000) { readWebViewTouchProbe().getInt("clicks") == 3 }
        performPlatformClick("取消")
        waitForText("challenge")
        assertTrue(VerifiedBrowserSessionStore(targetContext).getSnapshot(
            SourceCredentialPartition(WENKU8_SOURCE_ID, WENKU8_ORIGIN),
        ) == null)
    }

    private fun waitForWebViewVisualState() {
        val visualStateReady = CountDownLatch(1)
        composeRule.runOnUiThread {
            requireNotNull(findWebView(composeRule.activity.window.decorView)).postVisualStateCallback(
                1L,
                object : WebView.VisualStateCallback() {
                    override fun onComplete(requestId: Long) {
                        val view = requireNotNull(findWebView(composeRule.activity.window.decorView))
                        view.viewTreeObserver.registerFrameCommitCallback { visualStateReady.countDown() }
                        view.postInvalidateOnAnimation()
                    }
                },
            )
        }
        assertTrue("The WebView must commit its native drawing frame", visualStateReady.await(15, TimeUnit.SECONDS))
        composeRule.waitForIdle()
    }

    private fun readWebViewTouchProbe(targetId: String = "target"): JSONObject {
        val completed = CountDownLatch(1)
        var result: JSONObject? = null
        composeRule.runOnUiThread {
            val view = requireNotNull(findWebView(composeRule.activity.window.decorView))
            val location = IntArray(2).also(view::getLocationOnScreen)
            view.evaluateJavascript("""
                (function(){var v=visualViewport,s=devicePixelRatio*v.scale;
                function point(id){var r=document.getElementById(id).getBoundingClientRect();
                return {x:${location[0]}+(r.left+r.width/2-v.offsetLeft)*s,
                y:${location[1]}+(r.top+r.height/2-v.offsetTop)*s};}
                return JSON.stringify({target:point(${JSONObject.quote(targetId)}),draftPoint:point('draft'),
                clicks:Number(document.getElementById('target').dataset.clicks),
                draft:document.getElementById('draft').value,focused:document.activeElement.id});})()
            """.trimIndent()) { value ->
                result = JSONObject(JSONTokener(value).nextValue() as String)
                completed.countDown()
            }
        }
        assertTrue("Native WebView probe did not finish", completed.await(5, TimeUnit.SECONDS))
        return requireNotNull(result)
    }

    private fun assertWebViewTargetPixel(probe: JSONObject, grayscale: Boolean) {
        val point = probe.getJSONObject("target")
        val decor = composeRule.activity.window.decorView
        val origin = IntArray(2)
        val bitmap = composeRule.runOnUiThread {
            decor.getLocationOnScreen(origin)
            android.graphics.Bitmap.createBitmap(decor.width, decor.height, android.graphics.Bitmap.Config.ARGB_8888)
        }
        val copied = CountDownLatch(1)
        var copyResult = -1
        try {
            composeRule.runOnUiThread {
                android.view.PixelCopy.request(composeRule.activity.window, bitmap, { result ->
                    copyResult = result
                    copied.countDown()
                }, android.os.Handler(android.os.Looper.getMainLooper()))
            }
            assertTrue("The native window frame was not copied", copied.await(5, TimeUnit.SECONDS))
            assertEquals(android.view.PixelCopy.SUCCESS, copyResult)
            val pixel = bitmap.getPixel(point.getDouble("x").toInt() - origin[0], point.getDouble("y").toInt() - origin[1])
            val red = android.graphics.Color.red(pixel)
            val green = android.graphics.Color.green(pixel)
            val blue = android.graphics.Color.blue(pixel)
            if (grayscale) {
                assertEquals("The visible WebView target must be grayscale", red, green)
                assertEquals(red, blue)
                assertTrue("The target must be drawn at its native hit coordinates, not blank paper", red in 1..200)
            } else {
                assertTrue("Standard must restore the same target's original red; RGB=$red,$green,$blue at $point", red > 200 && green < 40 && blue < 40)
            }
        } finally {
            bitmap.recycle()
        }
    }

    private fun tapWebViewProbe(probe: JSONObject, target: String) {
        val point = probe.getJSONObject(if (target == "draft") "draftPoint" else "target")
        val x = point.getDouble("x").toFloat()
        val y = point.getDouble("y").toFloat()
        val downTime = SystemClock.uptimeMillis()
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val down = MotionEvent.obtain(downTime, downTime, MotionEvent.ACTION_DOWN, x, y, 0)
        val up = MotionEvent.obtain(downTime, downTime + 80, MotionEvent.ACTION_UP, x, y, 0)
        try {
            instrumentation.sendPointerSync(down)
            instrumentation.sendPointerSync(up)
        } finally {
            down.recycle()
            up.recycle()
        }
    }

    @Test
    fun source_search_remains_usable_after_activity_recreation() {
        cleanSessionState()
        Phase2SourceGateway.resetOperationCounts()
        runBlocking {
            (composeRule.activity.application as TsuyomiApplication).displayController
                .setDisplayPreference(DisplayPreference.STANDARD)
        }
        waitForText("书架")
        performPlatformClick("浏览")
        waitForText("聚合搜索")
        performPlatformClick("聚合搜索")
        waitForText("输入查询后搜索")
        waitForText("全部可用来源（1）")
        assertSingleSourcePrewarmedWithoutSearch()

        composeRule.activityRule.scenario.recreate()

        waitForText("输入查询后搜索")
        waitForText("全部可用来源（1）")
        assertSingleSourcePrewarmedWithoutSearch()
        submitSearchQuery("fixture")
        waitForText("雾港纪事")
        assertEquals(1, Phase2SourceGateway.searchRequestCount())
    }


    @Test
    fun standard_detail_uses_stable_app_bar_title_and_visible_cache_action() {
        cleanSessionState()
        runBlocking {
            val application = composeRule.activity.application as TsuyomiApplication
            clearFixtureShelfMembership(application)
            application.displayController.setDisplayPreference(DisplayPreference.STANDARD)
        }
        waitForText("书架")
        performPlatformClick("浏览")
        waitForText("聚合搜索")
        performPlatformClick("聚合搜索")
        waitForText("输入查询后搜索")
        submitSearchQuery("fixture")
        waitForText("雾港纪事")
        performPlatformClick("雾港纪事")

        waitForText("书籍详情")
        waitForText("简介")
        composeRule.onNodeWithContentDescription("更多加入选项").performClick()
        waitForText("稍后再读")
        composeRule.onNodeWithText("稍后再读").performClick()
        waitForText("已完成：更新稍后再读")
        composeRule.onNodeWithContentDescription("更多加入选项").performClick()
        waitForStateDescription("detail-read-later-action", "已稍后再读")
        composeRule.onNodeWithText("稍后再读").performClick()
        composeRule.onNodeWithContentDescription("更多加入选项").performClick()
        waitForStateDescription("detail-read-later-action", "未稍后再读")
    }

    @Test
    fun standard_detail_tag_action_uses_theme_primary_while_legend_keeps_outline() {
        cleanSessionState()
        val application = composeRule.activity.application as TsuyomiApplication
        runBlocking {
            application.displayController.setDisplayPreference(DisplayPreference.STANDARD)
            application.displayController.setColorSchemePreference(ColorSchemePreference.LIGHT)
        }
        waitForText("书架")
        performPlatformClick("浏览")
        waitForText("聚合搜索")
        performPlatformClick("聚合搜索")
        waitForText("输入查询后搜索")
        submitSearchQuery("fixture")
        waitForText("雾港纪事")
        performPlatformClick("雾港纪事")
        waitForText("书籍详情")
        waitForText("简介")

        fun mostDistinctPixel(
            tag: String,
            background: androidx.compose.ui.graphics.Color,
            topBandOnly: Boolean = false,
        ): androidx.compose.ui.graphics.Color {
            val pixels = composeRule.onNodeWithTag(tag, useUnmergedTree = true).captureToImage().toPixelMap()
            var distinct = pixels[0, 0]
            var distinctDistance = -1f
            val startX = if (topBandOnly) pixels.width / 3 else 0
            val endX = if (topBandOnly) pixels.width * 2 / 3 else pixels.width
            val endY = if (topBandOnly) minOf(6, pixels.height) else pixels.height
            for (y in 0 until endY) {
                for (x in startX until endX) {
                    val candidate = pixels[x, y]
                    val distance =
                        (candidate.red - background.red) * (candidate.red - background.red) +
                            (candidate.green - background.green) * (candidate.green - background.green) +
                            (candidate.blue - background.blue) * (candidate.blue - background.blue)
                    if (distance > distinctDistance) {
                        distinct = candidate
                        distinctDistance = distance
                    }
                }
            }
            return distinct
        }
        fun assertColorNear(
            expected: androidx.compose.ui.graphics.Color,
            actual: androidx.compose.ui.graphics.Color,
            message: String,
            tolerance: Float = 0.03f,
        ) {
            assertTrue(
                "$message: expected=$expected actual=$actual",
                abs(expected.red - actual.red) <= tolerance &&
                    abs(expected.green - actual.green) <= tolerance &&
                    abs(expected.blue - actual.blue) <= tolerance,
            )
        }

        fun assertLegendColors() {
            val surfacePixels = composeRule.onNodeWithTag("detail-tag-surface", useUnmergedTree = true)
                .captureToImage().toPixelMap()
            val pageBackground = surfacePixels[0, 0]
            composeRule.onAllNodesWithTag("detail-add-tag-gap", useUnmergedTree = true).assertCountEquals(0)
            val title = mostDistinctPixel("detail-tag-title", pageBackground)
            val action = mostDistinctPixel("detail-add-tag-glyph", pageBackground)
            assertColorNear(
                expected = title,
                actual = action,
                message = "The borderless tag title and add-tag action must both use the theme onSurface role",
                tolerance = 0.08f,
            )
            val contrastDistance =
                abs(action.red - pageBackground.red) + abs(action.green - pageBackground.green) + abs(action.blue - pageBackground.blue)
            assertTrue(
                "The add-tag action must remain clearly visible against the Detail background: action=$action bg=$pageBackground",
                contrastDistance >= 0.4f,
            )
        }

        assertLegendColors()
        try {
            runBlocking { application.displayController.setColorSchemePreference(ColorSchemePreference.DARK) }
            composeRule.waitForIdle()
            assertLegendColors()
        } finally {
            runBlocking { application.displayController.setColorSchemePreference(ColorSchemePreference.LIGHT) }
            composeRule.waitForIdle()
        }
    }

    @Test
    fun standard_library_book_reopens_canonical_source_detail_without_browse_anchor() {
        cleanSessionState()
        runBlocking {
            val application = composeRule.activity.application as TsuyomiApplication
            clearFixtureShelfMembership(application)
            application.displayController.setDisplayPreference(DisplayPreference.STANDARD)
        }
        waitForText("书架")
        performPlatformClick("浏览")
        waitForText("聚合搜索")
        performPlatformClick("聚合搜索")
        waitForText("输入查询后搜索")
        submitSearchQuery("fixture")
        waitForText("雾港纪事")
        performPlatformClick("雾港纪事")
        waitForText("简介")
        // SHELVES.md: Read Later no longer creates a root pin; pin locally to appear in ALL.
        performPlatformClick("加入书架")
        waitForText("已在书架")

        pressBack()
        waitForText("雾港纪事")
        pressBack()
        waitForText("聚合搜索")
        performPlatformClick("书架")
        composeRule.waitUntil(timeoutMillis = 15_000) {
            val page = composeRule.onNodeWithTag("library-primary-page-ALL")
            page.isDisplayed() && composeRule.onNode(librarySurface("ALL")).isDisplayed() &&
                page.fetchSemanticsNode().boundsInRoot.let { bounds ->
                    val viewport = composeRule.onNodeWithTag("library-primary-pager").fetchSemanticsNode().boundsInRoot
                    bounds.left == viewport.left && bounds.right == viewport.right
                }
        }
        waitForText("雾港纪事")
        composeRule.onNode(hasText("雾港纪事") and hasAnyAncestor(librarySurface("ALL"))).performClick()
        waitForText("简介")
        composeRule.onNodeWithTag("detail-cover").fetchSemanticsNode()
        composeRule.activityRule.scenario.recreate()
        waitForText("简介")
        pressBack()
        // Recreation restores the route before its asynchronously reloaded Library body.
        composeRule.waitUntil(timeoutMillis = 15_000) {
            val page = composeRule.onNodeWithTag("library-primary-page-ALL")
            page.isDisplayed() && composeRule.onNode(librarySurface("ALL")).isDisplayed() &&
                page.fetchSemanticsNode().boundsInRoot.let { bounds ->
                    val viewport = composeRule.onNodeWithTag("library-primary-pager").fetchSemanticsNode().boundsInRoot
                    bounds.left == viewport.left && bounds.right == viewport.right
                }
        }
        composeRule.onNodeWithTag("tsuyomi-tab-ALL").assertIsSelected()
        assertEquals(0, Phase2SourceGateway.websiteMutationCount())

        runBlocking {
            val application = composeRule.activity.application as TsuyomiApplication
            clearFixtureShelfMembership(application)
        }
    }
    @Test
    fun standard_library_continue_reader_preserves_caller_and_root_navigation() {
        cleanSessionState()
        val application = composeRule.activity.application as TsuyomiApplication
        runBlocking {
            application.libraryRepository.libraryEntries()
                .filter { it.book.title == "雾港纪事" }
                .forEach { application.libraryRepository.removeFromLibrary(it.book.identity) }
            application.displayController.setDisplayPreference(DisplayPreference.STANDARD)
            prepareFixtureScrollReader(application)
        }
        try {
            waitForText("书架")
            performPlatformClick("浏览")
            waitForText("聚合搜索")
            performPlatformClick("聚合搜索")
            waitForText("输入查询后搜索")
            submitSearchQuery("fixture")
            waitForText("雾港纪事")
            performPlatformClick("雾港纪事")
            waitForText("简介")
            performPlatformClick("加入书架")
            waitForText("已在书架")
            waitForDirectoryChapterIndex()
            composeRule.onNodeWithText("第一章 雾中的灯塔").performClick()
            waitForText("设置")
            composeRule.onNodeWithTag("reader-chapter-progress-slider").performTouchInput { click(center) }
            waitForText("邮差把未署名的信收入防水袋，沿着旧轨道继续前行。")
            composeRule.onNodeWithContentDescription("返回").performClick()
            waitForText("简介")
            runBlocking {
                // Seed unfinished reading state independently of fixture text length.
                val saved = application.libraryRepository.libraryEntries()
                    .single { it.book.title == "雾港纪事" }.progress
                requireNotNull(saved)
                val capturedAt = saved.updatedAt.plusMillis(1)
                application.libraryRepository.saveProgress(
                    saved.copy(
                        updatedAt = capturedAt,
                        locator = saved.locator.copy(bookProgress = 0.25, chapterProgress = 0.5, capturedAt = capturedAt),
                    ),
                )
                check(application.libraryRepository.progress(saved.identity)?.locator?.bookProgress == 0.25)
            }
            pressBack()
            waitForText("雾港纪事")
            pressBack()
            waitForText("聚合搜索")
            performPlatformClick("书架")
            composeRule.waitUntil(timeoutMillis = 15_000) {
                val page = composeRule.onNodeWithTag("library-primary-page-ALL")
                page.isDisplayed() && composeRule.onNode(librarySurface("ALL")).isDisplayed() &&
                    page.fetchSemanticsNode().boundsInRoot.let { bounds ->
                        val viewport = composeRule.onNodeWithTag("library-primary-pager").fetchSemanticsNode().boundsInRoot
                        bounds.left == viewport.left && bounds.right == viewport.right
                    }
            }
            composeRule.onNodeWithTag("tsuyomi-tab-CONTINUE").performClick()
            // The Continue tab lists every book with reading progress, including records the user
            // removed from the shelf, so the row is not guaranteed to be inside the first window of
            // the lazy surface. Scroll to it instead of assuming it is already rendered.
            val continueSurface = librarySurface("CONTINUE")
            val continueBook = hasText("雾港纪事") and hasAnyAncestor(continueSurface)
            composeRule.waitUntil(timeoutMillis = 15_000) {
                val page = composeRule.onAllNodesWithTag("library-primary-page-CONTINUE").fetchSemanticsNodes().singleOrNull()
                    ?: return@waitUntil false
                val viewport = composeRule.onAllNodesWithTag("library-primary-pager").fetchSemanticsNodes().singleOrNull()
                    ?: return@waitUntil false
                if (page.boundsInRoot.left != viewport.boundsInRoot.left || page.boundsInRoot.right != viewport.boundsInRoot.right) {
                    return@waitUntil false
                }
                // Reopening Library displays the cached projection while controller.reload refreshes asynchronously.
                runCatching {
                    val surface = composeRule.onNode(continueSurface)
                    surface.performScrollToIndex(0)
                    surface.performScrollToNode(hasText("雾港纪事"))
                    composeRule.onNode(continueBook).assertIsDisplayed()
                }.isSuccess
            }
            composeRule.onNode(continueBook).performClick()
            waitForText("设置")
            composeRule.onNodeWithContentDescription("返回").performClick()
            composeRule.waitUntil(timeoutMillis = 15_000) {
                val page = composeRule.onNodeWithTag("library-primary-page-CONTINUE")
                page.isDisplayed() && composeRule.onNode(librarySurface("CONTINUE")).isDisplayed() &&
                    page.fetchSemanticsNode().boundsInRoot.let { bounds ->
                        val viewport = composeRule.onNodeWithTag("library-primary-pager").fetchSemanticsNode().boundsInRoot
                        bounds.left == viewport.left && bounds.right == viewport.right
                    }
            }
            composeRule.onNodeWithTag("tsuyomi-tab-CONTINUE").assertIsSelected()
            performPlatformClick("更多")
            waitForText("显示")
            performPlatformClick("书架")
            try {
                composeRule.waitUntil(timeoutMillis = 15_000) {
                    val page = composeRule.onNodeWithTag("library-primary-page-ALL")
                    page.isDisplayed() && composeRule.onNode(librarySurface("ALL")).isDisplayed() &&
                        page.fetchSemanticsNode().boundsInRoot.let { bounds ->
                            val viewport = composeRule.onNodeWithTag("library-primary-pager").fetchSemanticsNode().boundsInRoot
                            bounds.left == viewport.left && bounds.right == viewport.right
                        }
                }
                composeRule.onNodeWithTag("tsuyomi-tab-ALL").assertIsSelected()
                composeRule.onNode(librarySurface("ALL")).performScrollToNode(hasText("雾港纪事"))
                composeRule.onNode(hasText("雾港纪事") and hasAnyAncestor(librarySurface("ALL"))).assertIsDisplayed()
            } catch (failure: AssertionError) {
                throw AssertionError("The root list did not show the book\n" + rootDiagnostics(), failure)
            }
        } finally {
            runBlocking {
                application.libraryRepository.libraryEntries()
                    .filter { it.book.title == "雾港纪事" }
                    .forEach { application.libraryRepository.removeFromLibrary(it.book.identity) }
            }
        }
    }

    @Test
    fun standard_reader_promotes_atlas_chrome_and_adjacent_chapter_navigation() {
        cleanSessionState()
        runBlocking {
            val application = composeRule.activity.application as TsuyomiApplication
            application.displayController.setDisplayPreference(DisplayPreference.STANDARD)
            application.libraryRepository.libraryEntries()
                .filter { it.book.title == "雾港纪事" }
                .forEach { application.libraryRepository.removeFromLibrary(it.book.identity) }
            prepareFixtureScrollReader(application)
        }
        waitForText("书架")
        performPlatformClick("浏览")
        waitForText("聚合搜索")
        performPlatformClick("聚合搜索")
        waitForText("输入查询后搜索")
        submitSearchQuery("fixture")
        waitForText("雾港纪事")
        performPlatformClick("雾港纪事")
        waitForText("简介")
        waitForDirectoryChapterIndex()
        waitForText("第一章 雾中的灯塔")
        composeRule.onNodeWithText("第一章 雾中的灯塔").performClick()

        waitForText("第一章 雾中的灯塔")
        waitForText("设置")
        val readerSafeBounds = composeRule.runOnUiThread {
            val view = composeRule.activity.window.decorView
            val insets = requireNotNull(ViewCompat.getRootWindowInsets(view)).getInsets(
                WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout(),
            )
            android.graphics.Rect(insets.left, insets.top, view.width - insets.right, view.height - insets.bottom)
        }
        val readerContentBounds = composeRule.onNodeWithTag("reader-content-surface")
            .fetchSemanticsNode().boundsInWindow
        assertTrue("Reader content extends beneath the status/cutout area: $readerContentBounds", readerContentBounds.top >= readerSafeBounds.top)
        assertTrue("Reader content extends beneath the left unsafe area: $readerContentBounds", readerContentBounds.left >= readerSafeBounds.left)
        assertTrue("Reader content extends beneath the right unsafe area: $readerContentBounds", readerContentBounds.right <= readerSafeBounds.right)
        assertTrue("Reader content extends beneath the navigation area: $readerContentBounds", readerContentBounds.bottom <= readerSafeBounds.bottom)
        composeRule.onNodeWithText("书架").assertDoesNotExist()
        val progressSlider = composeRule.onNodeWithTag("reader-chapter-progress-slider")
        progressSlider.performTouchInput { click(center) }
        waitForText("邮差把未署名的信收入防水袋，沿着旧轨道继续前行。")

        composeRule.onNodeWithTag("reader-content-surface").performTouchInput { click(center) }
        waitForTextGone("设置")
        composeRule.onNodeWithTag("reader-content-surface").performTouchInput { click(center) }
        waitForText("设置")
        composeRule.onNodeWithTag("reader-content-surface").performTouchInput { click(center) }
        waitForTextGone("设置")
        composeRule.onNodeWithTag("reader-content-surface").performTouchInput { click(center) }
        waitForText("设置")

        composeRule.onNodeWithText("设置").performClick()
        val quickActionTags = listOf(
            "reader-quick-lock-portrait",
            "reader-quick-reading-info",
            "reader-quick-immersive",
            "reader-quick-flow",
        )
        val typographySliderTags = listOf(
            "reader-typography-font-size-slider",
            "reader-typography-line-spacing-slider",
            "reader-typography-margin-slider",
            "reader-typography-paragraph-spacing-slider",
        )
        val quickActionBounds = quickActionTags.map { tag ->
            composeRule.onNodeWithTag(tag).assertIsDisplayed().fetchSemanticsNode().touchBoundsInRoot
        }
        val density = composeRule.activity.resources.displayMetrics.density
        quickActionBounds.forEach { bounds ->
            assertTrue(bounds.width >= 48f * density - 1f)
            assertTrue(bounds.height >= 48f * density - 1f)
        }
        val compactSliderWidths = typographySliderTags.map { tag ->
            val sliderBounds = composeRule.onNodeWithTag(tag).assertIsDisplayed().fetchSemanticsNode().boundsInRoot
            assertTrue(sliderBounds.width >= 220f * density - 1f)
            sliderBounds.width
        }
        assertEquals(quickActionBounds[0].top, quickActionBounds[1].top, 1f)
        assertEquals(quickActionBounds[1].top, quickActionBounds[2].top, 1f)
        assertTrue(quickActionBounds[0].top > quickActionBounds[3].top)
        val readerPreferencesRepository = (composeRule.activity.application as TsuyomiApplication).readerPreferencesRepository
        val beforeQueuedTypography = runBlocking { readerPreferencesRepository.preferences.first() }
        val otherBook = BookIdentity.Remote("org.tsuyomi.reader.test", "queued-global-flow")
        val changeFontSize = composeRule.onNodeWithTag("reader-typography-font-size-slider")
            .fetchSemanticsNode().config[SemanticsActions.SetProgress].action!!
        try {
            // Persist a newer explicit choice before this mounted frame receives its preference echo.
            composeRule.mainClock.autoAdvance = false
            try {
                runBlocking { readerPreferencesRepository.setFlowOverride(otherBook, "dual") }
                composeRule.runOnUiThread { changeFontSize(24f) }
            } finally {
                composeRule.mainClock.autoAdvance = true
            }
            composeRule.waitUntil(5_000) {
                runBlocking { (readerPreferencesRepository.preferences.first().fontScale ?: 1.0) > 1.1 }
            }
            assertEquals("dual", runBlocking { readerPreferencesRepository.preferences.first().flow })
        } finally {
            runBlocking {
                readerPreferencesRepository.setFlowOverride(otherBook, null)
                readerPreferencesRepository.update(beforeQueuedTypography)
            }
        }
        waitForText("连续滚动")
        waitForText("展开全部设置")
        composeRule.onNodeWithText("连续滚动").assertIsSelected()
        composeRule.onNodeWithText("分页").performClick()
        composeRule.onNodeWithText("分页").assertIsSelected()
        composeRule.onNodeWithText("展开全部设置").performClick()
        waitForText("排版")
        waitForText("页面")
        assertEquals(1, composeRule.onAllNodesWithText("排版").fetchSemanticsNodes().size)
        quickActionTags.forEach { tag -> composeRule.onNodeWithTag(tag).assertDoesNotExist() }
        val expandedSliderWidths = typographySliderTags.map { tag ->
            composeRule.onNodeWithTag(tag).assertIsDisplayed().fetchSemanticsNode().boundsInRoot.width
        }
        expandedSliderWidths.forEachIndexed { index, width ->
            assertTrue(width >= compactSliderWidths[index] + 32f * density)
        }
        // Custom hex inputs moved under 页面 (theme == custom), so scroll to the bottom 设备 group.
        composeRule.onNodeWithText("设备").performScrollTo().assertIsDisplayed()
        composeRule.onNodeWithTag(typographySliderTags.first()).assertIsNotDisplayed()
        composeRule.onNodeWithText("排版").performScrollTo().assertIsDisplayed()
        composeRule.onNodeWithTag("reader-settings-content").performTouchInput {
            swipe(
                start = center,
                end = Offset(center.x, bottom + 400f),
                durationMillis = 500,
            )
        }
        composeRule.waitUntil(5_000) {
            composeRule.onAllNodesWithTag("reader-settings-sheet").fetchSemanticsNodes().isEmpty()
        }
        composeRule.onNodeWithTag("reader-settings-sheet").assertDoesNotExist()
        waitForText("设置")

        composeRule.onNodeWithText("设置").performClick()
        waitForText("展开全部设置")
        composeRule.onNodeWithText("展开全部设置").performClick()
        waitForText("排版")
        composeRule.onNodeWithText("页面").performScrollTo().assertIsDisplayed()

        pressBack()
        waitForText("展开全部设置")
        composeRule.onNodeWithText("分页").assertIsSelected()
        quickActionTags.forEach { tag -> composeRule.onNodeWithTag(tag).assertIsDisplayed() }
        typographySliderTags.forEach { tag -> composeRule.onNodeWithTag(tag).assertIsDisplayed() }
        composeRule.onNodeWithTag("reader-full-settings-groups").assertDoesNotExist()
        pressBack()
        waitForTextGone("展开全部设置")
        waitForText("邮差把未署名的信收入防水袋，沿着旧轨道继续前行。")
        composeRule.onNodeWithTag("reader-content-surface").performTouchInput {
            click(centerRight)
        }
        waitForText("第二章 旧船票")

        composeRule.onNodeWithText("目录").performClick()
        waitForText("第一章 雾中的灯塔")
        composeRule.onNodeWithText("第一章 雾中的灯塔").performClick()
        waitForText("第一章 雾中的灯塔")
        waitForText("邮差把未署名的信收入防水袋，沿着旧轨道继续前行。")

        composeRule.activityRule.scenario.recreate()

        waitForText("第一章 雾中的灯塔")
        waitForText("邮差把未署名的信收入防水袋，沿着旧轨道继续前行。")
        pressBack()
        waitForTextGone("设置")
        pressBack()
        waitForText("简介")
    }


    @Test
    fun standard_source_home_consumes_one_explicit_verified_page_without_native_retry() {
        cleanSessionState()
        Phase2SourceGateway.resetOperationCounts()
        runBlocking {
            (composeRule.activity.application as TsuyomiApplication).displayController
                .setDisplayPreference(DisplayPreference.STANDARD)
        }

        waitForText("书架")
        performPlatformClick("浏览")
        waitForFixtureSourceRow()
        Phase2SourceGateway.requireVerificationForNextHomeRequest()
        fixtureSourceRow().performClick()
        waitForText("网站返回了验证页面")
        assertEquals(1, Phase2SourceGateway.homeRequestCount())

        composeRule.onNodeWithText("前往登录验证").performClick()
        waitForRequestPageAction("打开对应主页")
        waitForWebViewSettled()
        val homeHtml = targetContext.assets.open("home-index.html").bufferedReader().use { it.readText() }
        val homeUrl = "https://www.wenku8.net/index.php"
        val homeFixtureRequested = installVerifiedPageFixture(homeUrl, homeHtml)
        composeRule.onNodeWithContentDescription("打开对应主页").performClick()
        assertTrue("Verified home fixture was not requested", homeFixtureRequested.await(15, TimeUnit.SECONDS))
        waitForText("使用当前页面")
        waitForWebViewSettled(homeUrl, homeHtml)
        composeRule.onNodeWithText("使用当前页面").performClick()

        waitForVerifiedOutcome(
            successText = "Wenku8 书库",
            unboundText = "当前页面未与暂停的搜索请求绑定。请点击“打开对应搜索页面”，等待自动跳转和页面加载完成后重试。",
        )
        waitForText("推荐")
        assertEquals(1, Phase2SourceGateway.homeRequestCount())
    }

    @Test
    fun standard_source_home_uses_cached_tab_pager_and_automatic_append() {
        cleanSessionState()
        Phase2SourceGateway.resetOperationCounts()
        runBlocking {
            (composeRule.activity.application as TsuyomiApplication).displayController
                .setDisplayPreference(DisplayPreference.STANDARD)
        }

        waitForText("书架")
        performPlatformClick("浏览")
        waitForFixtureSourceRow()
        fixtureSourceRow().performClick()
        waitForText("Wenku8 书库")
        assertTrue(composeRule.onAllNodesWithText("来源主页").fetchSemanticsNodes().isEmpty())
        assertTrue(composeRule.onAllNodesWithText("Wenku8 · 本页 2 本").fetchSemanticsNodes().isEmpty())
        assertEquals(1, composeRule.onAllNodesWithText("Wenku8 书库").fetchSemanticsNodes().size)
        composeRule.onNodeWithContentDescription("搜索此来源").assertIsDisplayed()

        listOf("推荐", "分类", "排行", "完结").forEach(::waitForText)
        composeRule.onNodeWithTag("source-home-pager").assertIsDisplayed()
        composeRule.onNodeWithTag("source-home-book-grid-recommend").assertIsDisplayed()
        assertTrue(composeRule.onAllNodesWithTag("source-home-quick-actions").fetchSemanticsNodes().isEmpty())
        assertTrue(composeRule.onAllNodesWithText("加载下一页").fetchSemanticsNodes().isEmpty())
        listOf("7月新番", "新书风云榜", "本周会员推荐榜").forEach(::waitForText)
        assertTrue(composeRule.onAllNodesWithTag("source-home-primary-filter-capsule").fetchSemanticsNodes().isEmpty())
        composeRule.waitUntil(timeoutMillis = 15_000) { Phase2SourceGateway.homeRequestCount() == 1 }
        val first = composeRule.onNodeWithTag("source-home-book-1234").fetchSemanticsNode().boundsInRoot
        val second = composeRule.onNodeWithTag("source-home-book-5678").fetchSemanticsNode().boundsInRoot
        assertTrue(kotlin.math.abs(first.top - second.top) < 1f)
        assertTrue(first.left < second.left)
        composeRule.onNodeWithTag("source-home-book-grid-recommend").performScrollToIndex(9)
        composeRule.onNodeWithTag("source-home-feature-sugoi-2026").assertIsDisplayed().performClick()
        waitForText("文库部门 TOP10")
        waitForText("单行本部门 TOP10")
        assertTrue(composeRule.onAllNodesWithTag("source-home-primary-tabs").fetchSemanticsNodes().isEmpty())
        composeRule.waitUntil(timeoutMillis = 15_000) { Phase2SourceGateway.homeRequestCount() == 2 }
        pressBack()
        waitForText("Wenku8 书库")
        composeRule.onNodeWithTag("source-home-feature-sugoi-2026").assertIsDisplayed()
        assertEquals(2, Phase2SourceGateway.homeRequestCount())

        // The transport counter advances while the old grid can still be visible. This
        // two-book page exposes its next-page action only once it accepts a forward drag.
        val category = composeRule.onNode(hasTestTag("source-home-book-grid-category") and
            SemanticsMatcher.keyIsDefined(SemanticsActions.CustomActions))
        fun swipeForNextPage(firstPageRequests: Int) {
            composeRule.waitUntil(timeoutMillis = 15_000) { category.isDisplayed() }
            assertEquals(firstPageRequests, Phase2SourceGateway.homeRequestCount())
            category.performTouchInput { swipeUp() }
            composeRule.waitUntil(timeoutMillis = 15_000) { Phase2SourceGateway.homeRequestCount() == firstPageRequests + 1 }
        }

        composeRule.onNodeWithText("分类").performClick()
        waitForText("按更新")
        swipeForNextPage(firstPageRequests = 3)
        val pager = composeRule.onNodeWithTag("source-home-pager")
        pager.performSemanticsAction(SemanticsActions.Expand)
        composeRule.onNodeWithContentDescription("题材，展开选项").assertIsDisplayed().performClick()
        waitForText("奇幻")
        composeRule.onNode(hasText("奇幻") and hasAnyAncestor(hasTestTag("source-home-filter-panel"))).performClick()
        swipeForNextPage(firstPageRequests = 5)
        pager.performSemanticsAction(SemanticsActions.Expand)
        composeRule.onNodeWithText("推荐").performClick()
        composeRule.onNodeWithTag("source-home-book-grid-recommend").assertIsDisplayed()
        assertEquals(6, Phase2SourceGateway.homeRequestCount())
        composeRule.onNodeWithText("分类").performClick()
        composeRule.onNodeWithTag("source-home-book-grid-category").assertIsDisplayed()
        assertEquals(6, Phase2SourceGateway.homeRequestCount())

        composeRule.onNode(hasTestTag("source-home-book-1234") and
            hasAnyAncestor(hasTestTag("source-home-book-grid-category"))).assertIsDisplayed().performClick()
        waitForText("简介")
        assertEquals(6, Phase2SourceGateway.homeRequestCount())
        pressBack()
        waitForText("Wenku8 书库")
        composeRule.onNodeWithTag("source-home-book-grid-category").assertIsDisplayed()
        assertEquals(6, Phase2SourceGateway.homeRequestCount())
    }

    @Test
    fun standard_source_home_keeps_settled_tabs_across_library_theme_and_activity_recreation() {
        cleanSessionState()
        Phase2SourceGateway.resetOperationCounts()
        val displayController = (composeRule.activity.application as TsuyomiApplication).displayController
        val previousScheme = runBlocking { displayController.preferences.first().colorSchemePreference }
        try {
            runBlocking { displayController.setDisplayPreference(DisplayPreference.STANDARD) }
            waitForText("书架")
            performPlatformClick("浏览")
            waitForFixtureSourceRow()
            fixtureSourceRow().performClick()
            waitForText("Wenku8 书库")
            composeRule.waitUntil(timeoutMillis = 15_000) { Phase2SourceGateway.homeRequestCount() == 1 }

            composeRule.onNodeWithText("分类").performClick()
            waitForText("按更新")
            composeRule.waitUntil(timeoutMillis = 15_000) { Phase2SourceGateway.homeRequestCount() > 1 }
            val categoryRequestCount = Phase2SourceGateway.homeRequestCount()
            composeRule.onNodeWithText("推荐").performClick()
            composeRule.onNodeWithTag("source-home-book-grid-recommend").assertIsDisplayed()
            assertEquals(categoryRequestCount, Phase2SourceGateway.homeRequestCount())

            performPlatformClick("书架")
            composeRule.waitUntil(timeoutMillis = 15_000) {
                val page = composeRule.onNodeWithTag("library-primary-page-ALL")
                page.isDisplayed() && composeRule.onNode(librarySurface("ALL")).isDisplayed() &&
                    page.fetchSemanticsNode().boundsInRoot.let { bounds ->
                        val viewport = composeRule.onNodeWithTag("library-primary-pager").fetchSemanticsNode().boundsInRoot
                        bounds.left == viewport.left && bounds.right == viewport.right
                    }
            }
            performPlatformClick("浏览")
            waitForText("Wenku8 书库")
            composeRule.onNodeWithTag("source-home-book-grid-recommend").assertIsDisplayed()
            assertEquals(categoryRequestCount, Phase2SourceGateway.homeRequestCount())

            pressBack()
            waitForFixtureSourceRow()
            fixtureSourceRow().performClick()
            waitForText("Wenku8 书库")
            assertEquals(categoryRequestCount, Phase2SourceGateway.homeRequestCount())

            runBlocking { displayController.setColorSchemePreference(ColorSchemePreference.DARK) }
            composeRule.waitForIdle()
            composeRule.onNodeWithTag("source-home-book-grid-recommend").assertIsDisplayed()
            assertEquals(categoryRequestCount, Phase2SourceGateway.homeRequestCount())

            composeRule.activityRule.scenario.recreate()
            waitForText("Wenku8 书库")
            composeRule.onNodeWithTag("source-home-book-grid-recommend").assertIsDisplayed()
            assertEquals(categoryRequestCount, Phase2SourceGateway.homeRequestCount())
        } finally {
            runBlocking { displayController.setColorSchemePreference(previousScheme) }
        }
    }

    @Test
    fun standard_remote_library_requires_explicit_refresh_and_copies_locally_only() {
        cleanSessionState()
        Phase2SourceGateway.resetOperationCounts()
        runBlocking {
            val application = composeRule.activity.application as TsuyomiApplication
            application.displayController.setDisplayPreference(DisplayPreference.STANDARD)
            application.libraryRepository.libraryEntries()
                .filter { (it.book.identity as? BookIdentity.Remote)?.sourceId == WENKU8_SOURCE_ID }
                .forEach { application.libraryRepository.removeFromLibrary(it.book.identity) }
            VerifiedBrowserSessionStore(composeRule.activity).put(
                SourceCredentialPartition(WENKU8_SOURCE_ID, WENKU8_ORIGIN),
                VerifiedBrowserSession("fixture_session=accepted", "fixture-webview-agent/1"),
            )
        }

        waitForText("书架")
        performPlatformClick("浏览")
        waitForFixtureSourceRow()
        val actions = targetContext.getString(org.tsuyomi.feature.browse.R.string.browse_source_more_actions, "Wenku8 搜索测试")
        waitForText(actions)
        composeRule.onNodeWithContentDescription(actions).assertIsDisplayed().performClick()
        waitForText("网站收藏")
        composeRule.onNodeWithText("网站收藏").performClick()
        composeRule.waitUntil(timeoutMillis = 15_000) {
            composeRule.onAllNodesWithTag("remote-library-surface").fetchSemanticsNodes().isNotEmpty()
        }
        composeRule.onNodeWithTag("remote-library-surface").assertIsDisplayed()
        if (platformHasText("网站镜像")) {
            composeRule.onNodeWithText("知道了").performClick()
            waitForTextGone("网站镜像")
        }
        assertEquals(0, Phase2SourceGateway.remoteLibraryReadCount())
        assertEquals(0, Phase2SourceGateway.websiteMutationCount())
        runBlocking {
            val application = composeRule.activity.application as TsuyomiApplication
            assertTrue(application.libraryRepository.libraryEntries().none { (it.book.identity as? BookIdentity.Remote)?.sourceId == WENKU8_SOURCE_ID })
        }

        composeRule.onNodeWithContentDescription("刷新列表").performClick()
        waitForText("雾港纪事")
        waitForText("星环邮差")
        val readCountAfterRefresh = Phase2SourceGateway.remoteLibraryReadCount()
        assertTrue(readCountAfterRefresh > 0)
        assertEquals(0, Phase2SourceGateway.websiteMutationCount())

        composeRule.onNodeWithTag("library-book-${BookIdentity.Remote(WENKU8_SOURCE_ID, "1234").storageKey}").performTouchInput { longClick() }
        waitForText("已选择 1 项")
        composeRule.onNodeWithContentDescription("复制所选到本地书架").performClick()
        composeRule.waitUntil(15_000) {
            runBlocking {
                (composeRule.activity.application as TsuyomiApplication).libraryRepository.libraryEntries()
                    .filter { (it.book.identity as? BookIdentity.Remote)?.sourceId == WENKU8_SOURCE_ID }
                    .map { (it.book.identity as BookIdentity.Remote).remoteBookId }.toSet() == setOf("1234")
            }
        }
        assertEquals(0, Phase2SourceGateway.websiteMutationCount())

        composeRule.onNodeWithContentDescription("更多操作").performClick()
        composeRule.onNodeWithText("全部复制到本地书架").performClick()
        assertEquals(0, Phase2SourceGateway.websiteMutationCount())
        composeRule.waitUntil(15_000) {
            runBlocking {
                (composeRule.activity.application as TsuyomiApplication).libraryRepository.libraryEntries()
                    .filter { (it.book.identity as? BookIdentity.Remote)?.sourceId == WENKU8_SOURCE_ID }
                    .map { (it.book.identity as BookIdentity.Remote).remoteBookId }.toSet() == setOf("1234", "5678")
            }
        }

        composeRule.activityRule.scenario.recreate()
        waitForText("雾港纪事")
        waitForText("星环邮差")
        assertEquals(readCountAfterRefresh, Phase2SourceGateway.remoteLibraryReadCount())
        assertEquals(0, Phase2SourceGateway.websiteMutationCount())
    }


    @Test
    fun renderer_loss_returns_failure_preserves_saved_sessions_and_requires_explicit_reentry() {
        cleanSessionState()
        Phase2SourceGateway.resetOperationCounts()
        runBlocking {
            (composeRule.activity.application as TsuyomiApplication).displayController
                .setDisplayPreference(DisplayPreference.STANDARD)
        }
        val partition = SourceCredentialPartition(WENKU8_SOURCE_ID, WENKU8_ORIGIN)
        val otherPartition = SourceCredentialPartition("fixture.other.renderer", WENKU8_ORIGIN)
        val store = VerifiedBrowserSessionStore(targetContext)
        val saved = VerifiedBrowserSession("fixture_session=accepted", "fixture-renderer/1")
        val otherSaved = VerifiedBrowserSession("other=retained", "fixture-other/1")
        store.put(partition, saved)
        store.put(otherPartition, otherSaved)
        waitForText("书架")
        performPlatformClick("浏览")
        composeRule.waitUntil(15_000) {
            composeRule.onAllNodesWithTag("browse-source-identity-$WENKU8_SOURCE_ID").fetchSemanticsNodes().isNotEmpty()
        }
        composeRule.onNodeWithTag("browse-source-identity-$WENKU8_SOURCE_ID").performClick()
        waitForText("Wenku8 书库")
        composeRule.onNodeWithContentDescription("更多操作").performClick()
        composeRule.onNodeWithText("登录验证").performClick()
        waitForWebViewSettled()
        val pageUrl = "https://www.wenku8.net/index.php"
        val html = "<html><body>Renderer lifecycle fixture</body></html>"
        val requested = installVerifiedPageFixture(pageUrl, html)
        composeRule.runOnUiThread {
            requireNotNull(findWebView(composeRule.activity.window.decorView)).loadUrl(pageUrl)
        }
        assertTrue(requested.await(15, TimeUnit.SECONDS))
        waitForWebViewSettled(pageUrl, html)
        val changed = CountDownLatch(1)
        composeRule.runOnUiThread {
            CookieManager.getInstance().setCookie(
                WENKU8_ORIGIN.canonical,
                "fixture_session=incomplete; Path=/; Secure",
            ) { accepted ->
                assertTrue(accepted)
                changed.countDown()
            }
        }
        assertTrue(changed.await(5, TimeUnit.SECONDS))
        val deadView = composeRule.runOnUiThread {
            val view = requireNotNull(findWebView(composeRule.activity.window.decorView))
            assertTrue(requireNotNull(view.webViewRenderProcess).terminate())
            view
        }
        waitForText(targetContext.getString(R.string.verification_start_failed))
        composeRule.runOnUiThread {
            assertTrue(findWebView(composeRule.activity.window.decorView) == null)
            assertTrue(deadView.parent == null)
        }
        assertEquals(saved, requireNotNull(store.getSnapshot(partition)).session)
        assertEquals(otherSaved, requireNotNull(store.getSnapshot(otherPartition)).session)
        composeRule.onNodeWithText(targetContext.getString(R.string.verification_complete_action))
            .assertDoesNotExist()
        composeRule.onNodeWithText(targetContext.getString(R.string.verification_back)).performClick()
        waitForText("Wenku8 书库")
        composeRule.runOnUiThread { assertTrue(findWebView(composeRule.activity.window.decorView) == null) }
        composeRule.onNodeWithContentDescription("更多操作").performClick()
        composeRule.onNodeWithText("登录验证").performClick()
        composeRule.waitUntil(15_000) {
            composeRule.runOnUiThread {
                val view = findWebView(composeRule.activity.window.decorView)
                val cookies = CookieManager.getInstance().getCookie(WENKU8_ORIGIN.canonical).orEmpty()
                view != null && view !== deadView && view.settings.userAgentString == saved.userAgent &&
                    cookies.contains("fixture_session=accepted") && !cookies.contains("incomplete")
            }
        }
        performPlatformClick(targetContext.getString(R.string.verification_cancel_action))
        assertEquals(saved, requireNotNull(store.getSnapshot(partition)).session)
        assertEquals(otherSaved, requireNotNull(store.getSnapshot(otherPartition)).session)
        assertEquals(0, Phase2SourceGateway.websiteMutationCount())
        assertEquals(0, Phase2SourceGateway.liveTransportRequestCount())
    }

    private fun exerciseVerificationHandoff(profile: DisplayPreference) {
        cleanSessionState()
        Phase2SourceGateway.resetOperationCounts()
        runBlocking {
            (composeRule.activity.application as TsuyomiApplication).displayController
                .setDisplayPreference(profile)
        }
        waitForText("书架")
        performPlatformClick("浏览")
        composeRule.waitUntil(15_000) {
            composeRule.onAllNodesWithContentDescription("聚合搜索").fetchSemanticsNodes().isNotEmpty()
        }
        composeRule.onNodeWithContentDescription("聚合搜索").performClick()
        submitSearchQuery("challenge")
        openInitialSearchFixture(searchFixture("challenge.html"), profile = profile)
        val searchRequestsBeforeLogin = Phase2SourceGateway.searchRequestCount()
        assertEquals(1, searchRequestsBeforeLogin)
        val completionLabel = targetContext.getString(
            if (profile == DisplayPreference.EINK) R.string.verification_done else R.string.verification_complete_action,
        )
        waitForWebViewSettled()
        composeRule.runOnUiThread {
            requireNotNull(findWebView(composeRule.activity.window.decorView))
                .loadUrl("https://outside.example/blocked")
        }
        waitForText("已阻止跳转到未授权站点。仅允许此内容源声明的 HTTPS 站点。")


        val cookieAccepted = AtomicBoolean(false)
        val cookieSet = CountDownLatch(1)
        composeRule.runOnUiThread {
            CookieManager.getInstance().setCookie(
                WENKU8_ORIGIN.canonical,
                "fixture_session=accepted; Path=/; Secure",
            ) { accepted ->
                cookieAccepted.set(accepted)
                cookieSet.countDown()
            }
        }
        assertTrue(cookieSet.await(5, TimeUnit.SECONDS))
        assertTrue(cookieAccepted.get())

        composeRule.onNodeWithText(completionLabel).performClick()
        waitForTextGone(completionLabel)
        waitForTextGone("手动登录或验证")
        composeRule.waitUntil(15_000) {
            composeRule.onAllNodes(hasSetTextAction()).fetchSemanticsNodes().size == 1
        }
        composeRule.onNode(hasSetTextAction()).assertTextContains("challenge")
        assertEquals(searchRequestsBeforeLogin, Phase2SourceGateway.searchRequestCount())

        val storedSession = requireNotNull(
            VerifiedBrowserSessionStore(targetContext).getSnapshot(
                SourceCredentialPartition(WENKU8_SOURCE_ID, WENKU8_ORIGIN),
            ),
        ).session
        assertTrue(storedSession.requestCookies.contains("fixture_session=accepted"))
        assertTrue(storedSession.userAgent.isNotBlank())
        waitForText("challenge")
        openSearchStatus()
        waitForText("登录已返回，请重试此来源")
        performPlatformClick("重试此来源")
        performPlatformClick("完成")
        waitForText("雾港纪事")
        assertEquals(searchRequestsBeforeLogin + 1, Phase2SourceGateway.searchRequestCount())
        performPlatformClick("雾港纪事")
        waitForText("书籍详情")
        waitForDirectoryChapterIndex()
        waitForText("第一章 雾中的灯塔")
        assertEquals(1, Phase2SourceGateway.directoryRequestCount())
        assertEquals(0, Phase2SourceGateway.websiteMutationCount())
        pressBack()
        waitForText("雾港纪事")


        pressBack()
        waitForFixtureSourceRow()
        fixtureSourceRow().performClick()
        waitForText("Wenku8 书库")
        composeRule.onNodeWithContentDescription("更多操作").performClick()
        waitForText("登录验证")
        composeRule.onNodeWithText("登录验证").performClick()
        waitForText(targetContext.getString(R.string.verification_start_new_sign_in))
        composeRule.waitUntil(timeoutMillis = 15_000) {
            composeRule.runOnUiThread {
                val view = findWebView(composeRule.activity.window.decorView)
                val restoredCookies = CookieManager.getInstance().getCookie(WENKU8_ORIGIN.canonical).orEmpty()
                view?.settings?.userAgentString == storedSession.userAgent &&
                    restoredCookies.contains("fixture_session=accepted")
            }
        }

        performPlatformClick(targetContext.getString(
            if (profile == DisplayPreference.EINK) R.string.verification_cancel else R.string.verification_cancel_action,
        ))
        waitForText("搜索此来源")
        val preservedSession = requireNotNull(
            VerifiedBrowserSessionStore(targetContext).getSnapshot(
                SourceCredentialPartition(WENKU8_SOURCE_ID, WENKU8_ORIGIN),
            ),
        ).session
        assertTrue(preservedSession.requestCookies.contains("fixture_session=accepted"))
        assertEquals(storedSession.userAgent, preservedSession.userAgent)
    }

    private fun fixtureSourceRow() = composeRule.onNodeWithTag("browse-source-identity-$WENKU8_SOURCE_ID")

    private fun waitForFixtureSourceRow() {
        composeRule.waitUntil(15_000) { fixtureSourceRow().isDisplayed() }
    }

    private fun findWebView(view: View): WebView? = when (view) {
        is WebView -> view
        is ViewGroup -> (0 until view.childCount).firstNotNullOfOrNull { index ->
            findWebView(view.getChildAt(index))
        }
        else -> null
    }


    private fun waitForWebViewSettled(expectedUrl: String? = null, expectedHtml: String? = null) {
        var documentMatches = expectedHtml == null
        var evaluationPending = false
        val documentCheck = expectedHtml?.let { html ->
            """(function(){var expected=new DOMParser().parseFromString(${org.json.JSONObject.quote(html)},'text/html');return document.readyState==='complete'&&document.documentElement.outerHTML===expected.documentElement.outerHTML;})()"""
        }
        composeRule.waitUntil(timeoutMillis = 30_000) {
            composeRule.runOnUiThread {
                val webView = findWebView(composeRule.activity.window.decorView)
                val settled = webView != null &&
                    !webView.url.isNullOrBlank() &&
                    (expectedUrl == null || webView.url == expectedUrl) &&
                    webView.progress == 100
                // Same-URL reloads can still expose the old document at progress 100.
                if (settled && !documentMatches && !evaluationPending && documentCheck != null) {
                    evaluationPending = true
                    requireNotNull(webView).evaluateJavascript(documentCheck) { value ->
                        documentMatches = value == "true"
                        evaluationPending = false
                    }
                }
                settled && documentMatches
            }
        }
    }


    private fun installVerifiedPageFixture(
        url: String,
        html: String,
        additionalPages: Map<String, String> = emptyMap(),
    ): CountDownLatch {
        val pages = mapOf(url to html) + additionalPages
        val fixtureRequested = CountDownLatch(1)
        composeRule.runOnUiThread {
            val webView = requireNotNull(findWebView(composeRule.activity.window.decorView))
            interceptVerifiedPages(webView, pages, onMainFrameRequest = { requestedUrl ->
                if (requestedUrl == url) fixtureRequested.countDown()
            })
        }
        return fixtureRequested
    }

    private fun interceptVerifiedPages(
        webView: WebView,
        pages: Map<String, String>,
        onMainFrameRequest: (String) -> Unit,
        onSubresourceRequest: (String) -> Unit = {},
    ) {
        val delegate = webView.webViewClient
        webView.webViewClient = object : WebViewClient() {
            override fun onRenderProcessGone(view: WebView, detail: RenderProcessGoneDetail): Boolean =
                delegate.onRenderProcessGone(view, detail)

            override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean =
                delegate.shouldOverrideUrlLoading(view, request)

            override fun shouldInterceptRequest(
                view: WebView,
                request: WebResourceRequest,
            ): WebResourceResponse? {
                val url = request.url.toString()
                val page = if (request.isForMainFrame) {
                    onMainFrameRequest(url)
                    pages[url]
                } else {
                    onSubresourceRequest(url)
                    null
                }
                return when {
                    page != null -> WebResourceResponse(
                        "text/html",
                        "utf-8",
                        200,
                        "OK",
                        emptyMap(),
                        ByteArrayInputStream(page.encodeToByteArray()),
                    )
                    request.url.host == "www.wenku8.net" -> WebResourceResponse(
                        "text/plain",
                        "utf-8",
                        ByteArrayInputStream(ByteArray(0)),
                    )
                    else -> delegate.shouldInterceptRequest(view, request)
                }
            }

            override fun onPageStarted(view: WebView, url: String, favicon: android.graphics.Bitmap?) {
                delegate.onPageStarted(view, url, favicon)
            }

            override fun onPageCommitVisible(view: WebView, url: String) {
                delegate.onPageCommitVisible(view, url)
            }

            override fun onPageFinished(view: WebView, url: String) {
                delegate.onPageFinished(view, url)
            }
        }
    }

    private fun waitForVerifiedOutcome(successText: String, unboundText: String) {
        val rejectedText = "当前页面与刚才请求不一致，请重新打开对应页面"
        val parseRejectedText = targetContext.getString(R.string.verification_snapshot_rejected)
        var failure: String? = null
        try {
        composeRule.waitUntil(timeoutMillis = 60_000) {
            when {
                composeHasText(parseRejectedText) -> {
                    failure = "Verified page parsing rejected: ${platformTextSnapshot()}"
                    true
                }
                composeHasText(rejectedText) -> {
                    failure = rejectedText
                    true
                }
                composeHasText(unboundText) -> {
                    failure = unboundText
                    true
                }
                !composeHasText("使用当前页面") && composeHasText(successText) -> true
                else -> false
            }
        }
        } catch (error: androidx.compose.ui.test.ComposeTimeoutException) {
            throw AssertionError(
                "Verified handoff timed out: success=$successText; " +
                    "usePage=${composeHasText("使用当前页面")}; " +
                    "detailRequests=${Phase2SourceGateway.detailRequestCount()}; " +
                    "directoryRequests=${Phase2SourceGateway.directoryRequestCount()}; " +
                    "fixtureUi=${platformTextSnapshot()}",
                error,
            )
        }
        failure?.let(::error)
    }

    private suspend fun clearFixtureShelfMembership(application: TsuyomiApplication) {
        val identity = BookIdentity.Remote(WENKU8_SOURCE_ID, "1234")
        val library = application.libraryRepository
        val entry = library.libraryEntry(identity) ?: return
        // Unpinning preserves the Read Later bit and reading history.
        if (entry.readLater) library.setReadLater(identity, false)
        if (entry.localMembership) library.removeFromLibrary(identity)
    }

    private suspend fun prepareFixtureScrollReader(application: TsuyomiApplication) {
        // A prior Reader method may have persisted a different flow for this exact fixture book.
        val preferences = application.readerPreferencesRepository
        preferences.setFlowOverride(BookIdentity.Remote(WENKU8_SOURCE_ID, "1234"), null)
        preferences.update(
            PortableReaderPreferences(flow = "scroll", fontScale = 1.0, lineHeight = 1.5, theme = "paper"),
        )
    }

    private fun waitForDirectoryChapterIndex() {
        // For this directory-backed fixture, both profiles expose this non-lazy control after chapters load.
        composeRule.waitUntil(timeoutMillis = 15_000) {
            composeRule.onAllNodesWithTag("detail-reading-fab").fetchSemanticsNodes().isNotEmpty()
        }
        val firstChapter = composeRule.onNodeWithTag("detail-chapter-10001")
        if (composeRule.onAllNodesWithTag("book-detail-scroll").fetchSemanticsNodes().isNotEmpty()) {
            composeRule.onNodeWithTag("book-detail-scroll").performScrollToNode(hasTestTag("detail-chapter-10001"))
        } else {
            composeRule.waitUntil(timeoutMillis = 15_000) {
                if (firstChapter.isDisplayed()) {
                    true
                } else {
                    composeRule.onNodeWithText("下一页").assertIsEnabled().performClick()
                    firstChapter.isDisplayed()
                }
            }
        }
        firstChapter.assertTextContains("第一章 雾中的灯塔").assertIsDisplayed()
    }

    private fun rootDiagnostics(): String = runBlocking {
        val application = composeRule.activity.application as TsuyomiApplication
        val pinned = runCatching {
            application.libraryRepository.libraryEntries().map { it.book.title }
        }.getOrElse { listOf("error=${it::class.java.simpleName}") }
        val history = runCatching {
            application.libraryRepository.readerHistoryEntries().map { it.book.title }
        }.getOrElse { listOf("error=${it::class.java.simpleName}") }
        val replayed = runCatching {
            val scopeJob = kotlinx.coroutines.SupervisorJob()
            val preferenceFile = java.io.File(composeRule.activity.cacheDir, "probe-${java.util.UUID.randomUUID()}.preferences_pb")
            val store = androidx.datastore.preferences.core.PreferenceDataStoreFactory.create(
                scope = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.IO + scopeJob),
                produceFile = { preferenceFile },
            )
            try {
                val controller = LibraryFlowController(
                    application.libraryRepository,
                    LibraryPreferencesRepository(store),
                    "PROBE_ALL",
                )
                controller.reload("probe")
                controller.selectTab(org.tsuyomi.feature.library.SystemLibraryFilter.ALL)
                controller.state.projectedEntries().map { it.book.title }
            } finally {
                scopeJob.cancel()
                preferenceFile.delete()
            }
        }.getOrElse { listOf("error=${it::class.java.simpleName}:${it.message}") }
        buildString {
            appendLine("pinned titles = ${ascii(pinned.toString())}")
            appendLine("replayed ALL projection = ${ascii(replayed.toString())}")
            appendLine("history titles = ${ascii(history.toString())}")
            appendLine("ALL surfaces = ${composeRule.onAllNodes(librarySurface("ALL")).fetchSemanticsNodes().size}")
            append("platform: ")
            append(ascii(platformTextSnapshot()))
        }
    }

    /** The pager pre-composes neighbouring pages, so the surface tag alone is ambiguous. */
    private fun librarySurface(filterName: String) =
        hasTestTag("library-book-surface") and
            hasAnyAncestor(hasTestTag("library-primary-page-$filterName"))

    private fun waitForText(text: String, timeoutMillis: Long = 15_000) {
        try {
            composeRule.waitUntil(timeoutMillis = timeoutMillis) {
                platformHasText(text)
            }
        } catch (failure: ComposeTimeoutException) {
            throw AssertionError("Missing text: ${ascii(text)}\n" + textDiagnostics(text), failure)
        }
    }

    /**
     * A text timeout used to surface as a bare `ComposeTimeoutException`, so a failure carried no
     * evidence of what was actually on screen. Report the persisted titles, the Continue list's own
     * source, the Compose matches, the tab row and the platform accessibility snapshot instead. Every
     * value is escaped because this host's Gradle output encoding drops non-ASCII characters.
     */
    private fun textDiagnostics(text: String): String = runBlocking {
        val application = composeRule.activity.application as TsuyomiApplication
        val libraryTitles = runCatching {
            application.libraryRepository.libraryEntries().map { it.book.title }
        }.getOrElse { error -> listOf("error=${error::class.java.simpleName}:${error.message}") }
        val historyTitles = runCatching {
            application.libraryRepository.readerHistoryEntries().map { it.book.title }
        }.getOrElse { error -> listOf("error=${error::class.java.simpleName}:${error.message}") }
        val showUpdatesOnly = runCatching {
            application.libraryPreferencesRepository.preferences.first().showUpdatesOnly
        }.getOrElse { error -> "error=${error::class.java.simpleName}:${error.message}" }
        buildString {
            appendLine("library titles = ${ascii(libraryTitles.toString())}")
            appendLine("reader history titles = ${ascii(historyTitles.toString())}")
            appendLine("persisted showUpdatesOnly = $showUpdatesOnly")
            appendLine("compose nodes for the text = ${nodesWithText(text)}")
            appendLine("nodes 'tsuyomi-tab-CONTINUE' = ${nodesWithTag("tsuyomi-tab-CONTINUE")}")
            appendLine("nodes 'tsuyomi-tab-ALL' = ${nodesWithTag("tsuyomi-tab-ALL")}")
            appendLine("nodes 'library-filter-summary' = ${nodesWithTag("library-filter-summary")}")
            append("platform snapshot: ")
            append(ascii(platformTextSnapshot()))
        }
    }

    private fun ascii(value: String): String = value.map { character ->
        if (character.code in 0x20..0x7e) character.toString() else "\\u%04x".format(character.code)
    }.joinToString("")

    private fun nodesWithText(text: String): String = runCatching {
        composeRule.onAllNodesWithText(text, useUnmergedTree = true).fetchSemanticsNodes().size.toString()
    }.getOrElse { error -> "error=${error::class.java.simpleName}" }

    private fun nodesWithTag(tag: String): String = runCatching {
        composeRule.onAllNodesWithTag(tag, useUnmergedTree = true).fetchSemanticsNodes().size.toString()
    }.getOrElse { error -> "error=${error::class.java.simpleName}" }

    private fun waitForTextGone(text: String) {
        composeRule.waitUntil(timeoutMillis = 15_000) {
            !platformHasText(text)
        }
    }

    private fun composeHasText(text: String): Boolean = runCatching {
        composeRule.onAllNodesWithText(text, useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty() ||
            composeRule.onAllNodesWithContentDescription(text, useUnmergedTree = true)
                .fetchSemanticsNodes().isNotEmpty()
    }.getOrDefault(false)

    private fun platformHasText(text: String): Boolean = composeHasText(text) || runCatching {
        traversePlatformNodes { node ->
            node.text?.toString() == text || node.contentDescription?.toString() == text
        }
    }.getOrDefault(false)

    private fun performPlatformClick(text: String) {
        val composeClicked = runCatching {
            composeRule.onNodeWithText(text).performClick()
            true
        }.getOrDefault(false) || runCatching {
            composeRule.onNodeWithContentDescription(text).performClick()
            true
        }.getOrDefault(false)
        if (composeClicked) return

        val clicked = runCatching {
            traversePlatformNodes { node ->
                val matches =
                    node.text?.toString() == text || node.contentDescription?.toString() == text
                matches && performPlatformNodeClick(node)
            }
        }.getOrDefault(false)
        check(clicked) { "Could not click platform node: $text; accessibility=${platformTextSnapshot()}" }
    }

    private fun performPlatformNodeClick(
        node: android.view.accessibility.AccessibilityNodeInfo,
    ): Boolean {
        var candidate = node
        var ownsCandidate = false
        return try {
            while (!candidate.isClickable) {
                val parent = candidate.parent ?: return false
                if (ownsCandidate) candidate.recycle()
                candidate = parent
                ownsCandidate = true
            }
            candidate.performAction(android.view.accessibility.AccessibilityNodeInfo.ACTION_CLICK)
        } finally {
            if (ownsCandidate) candidate.recycle()
        }
    }

    private inline fun traversePlatformNodes(
        visit: (android.view.accessibility.AccessibilityNodeInfo) -> Boolean,
    ): Boolean {
        val root = InstrumentationRegistry.getInstrumentation().uiAutomation.rootInActiveWindow ?: return false
        val pending = ArrayDeque<android.view.accessibility.AccessibilityNodeInfo>()
        pending.add(root)
        var visited = 0
        while (pending.isNotEmpty() && visited++ < 512) {
            val node = pending.removeFirst()
            val matched = try {
                if (visit(node)) {
                    true
                } else {
                    repeat(node.childCount) { index -> node.getChild(index)?.let(pending::addLast) }
                    false
                }
            } finally {
                node.recycle()
            }
            if (matched) {
                pending.forEach(android.view.accessibility.AccessibilityNodeInfo::recycle)
                return true
            }
        }
        pending.forEach(android.view.accessibility.AccessibilityNodeInfo::recycle)
        return false
    }

    private fun platformTextSnapshot(): String = runCatching {
        val values = mutableListOf<String>()
        traversePlatformNodes { node ->
            node.text?.toString()?.let(values::add)
            node.contentDescription?.toString()?.let(values::add)
            false
        }
        "texts=${values.distinct().joinToString(" | ")}"
    }.getOrElse { error -> "error=${error::class.java.simpleName}:${error.message}" }

    private fun waitForStateDescription(tag: String, stateDescription: String) {
        composeRule.waitUntil(timeoutMillis = 15_000) {
            runCatching {
                composeRule.onNodeWithTag(tag).assert(hasStateDescription(stateDescription))
            }.isSuccess
        }
    }

    private fun assertSingleSourcePrewarmedWithoutSearch() {
        composeRule.waitUntil(timeoutMillis = 15_000) { quickJsLaneCount() == 1 }
        assertEquals(0, Phase2SourceGateway.searchRequestCount())
    }

    private fun quickJsLaneCount(): Int = Thread.getAllStackTraces().keys.count { thread ->
        thread.isAlive && thread.name.startsWith("tsuyomi-quickjs-")
    }

    companion object {
        private const val WENKU8_SOURCE_ID = AggregateSearchFixtureArchive.SourceId
        private val WENKU8_ORIGIN = HttpsOrigin("https://www.wenku8.net")
        private val targetContext
            get() = InstrumentationRegistry.getInstrumentation().targetContext

        @BeforeClass
        @JvmStatic
        fun installFixtureSource(): Unit = runBlocking {
            cleanPrivateState()
            val fixture = AggregateSearchFixtureArchive.assemble(targetContext)
            val application = targetContext.applicationContext as TsuyomiApplication
            val controller = SourceInstallController(targetContext, application.libraryRepository)
            controller.prepare(Uri.fromFile(fixture), targetContext.contentResolver)
            check(controller.state is BrowseUiState.Approval) { "Fixture source was not prepared" }
            controller.approve(allowDowngrade = false, allowUnsignedRisk = true)
            check(controller.state is BrowseUiState.Installed) { "Fixture source was not installed" }
            fixture.delete()
        }

        @AfterClass
        @JvmStatic
        fun cleanUpFixtureSource() {
            if (InstrumentationRegistry.getArguments().getString("keep_p4c_review_state") == "true") return
            cleanPrivateState()
        }

        private fun cleanSessionState() {
            Phase2SourceGateway.clearCredentialCoverFixture()
            Phase2SourceGateway.clearLiveValidationMode(targetContext)
            File(targetContext.noBackupFilesDir, "normalized-source-content").deleteRecursively()
            File(targetContext.cacheDir, "chapter-acquisition").deleteRecursively()
            val credentials = org.tsuyomi.core.security.SourceCredentialStore(targetContext)
            credentials.restoreHandoverActivationSnapshot(WENKU8_SOURCE_ID, null)
            credentials.delete(SourceCredentialPartition(WENKU8_SOURCE_ID, WENKU8_ORIGIN))
            File(targetContext.cacheDir, "source-network-cache").deleteRecursively()
            File(targetContext.cacheDir, "normalized-aggregate-search").deleteRecursively()
            File(targetContext.noBackupFilesDir, "aggregate-search-history").deleteRecursively()
        }

        private fun cleanPrivateState() {
            File(targetContext.noBackupFilesDir, "extensions").deleteRecursively()
            cleanSessionState()
            File(targetContext.cacheDir, "hxp-staging").deleteRecursively()
        }
    }
}
