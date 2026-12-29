/*
 * SPDX-FileCopyrightText: 2026 Tsuyomi Contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package org.tsuyomi.android

import android.graphics.Bitmap
import android.net.Uri
import android.os.SystemClock
import android.view.InputDevice
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.ViewTreeObserver
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotDisplayed
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.isDisplayed
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToIndex
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipeDown
import androidx.compose.ui.test.swipeUp
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.filters.SdkSuppress
import androidx.test.platform.app.InstrumentationRegistry
import java.io.ByteArrayOutputStream
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.ExternalResource
import org.junit.rules.RuleChain
import org.junit.runner.RunWith
import org.tsuyomi.core.preferences.DisplayPreference
import org.tsuyomi.core.security.SourceCredentialPartition
import org.tsuyomi.core.security.VerifiedBrowserSession
import org.tsuyomi.core.security.VerifiedBrowserSessionStore
import org.tsuyomi.feature.browse.BrowseUiState
import org.tsuyomi.shared.model.BookIdentity
import org.tsuyomi.shared.sourcecontract.HttpsOrigin
import org.tsuyomi.shared.sourcecontract.SourceBookDetail
import org.tsuyomi.shared.sourcecontract.SourceBookSummary
import org.tsuyomi.shared.sourcecontract.SourceChapter
import org.tsuyomi.shared.sourcecontract.SourceDirectory
import org.tsuyomi.shared.sourcecontract.SourceHomeFilter
import org.tsuyomi.shared.sourcecontract.SourceHomeFilterOption
import org.tsuyomi.shared.sourcecontract.SourceHomePage
import org.tsuyomi.shared.sourcecontract.SourceHomeSection

@RunWith(AndroidJUnit4::class)
class SourceHomeReturnJourneyInstrumentedTest {
    private val rule = createAndroidComposeRule<MainActivity>()
    private val inst = InstrumentationRegistry.getInstrumentation()
    private val application = inst.targetContext.applicationContext as TsuyomiApplication
    private val source = "org.tsuyomi.test.wenku8.return"
    private val row = "browse-source-identity-$source"
    private val grid = "source-home-book-grid-recommend"
    private val detail = "detail-identity-module"
    private val books = (8100..8147).map { id ->
        SourceBookSummary(BookIdentity.Remote(source, id.toString()), when (id) {
            8118 -> "雾港纪事"
            8119 -> "星环邮差"
            else -> "文库选集 $id"
        }, "测试作者", null, "https://www.wenku8.net/book/$id.htm")
    }
    private val testName = org.junit.rules.TestName()
    private val first = books[18]
    private val next = books[19]
    private fun SourceBookSummary.tag() = "source-home-book-${identity.remoteBookId}"

    // Admit a distinct legacy replay before MainActivity reads its installer. The built-in HTML
    // is too short for a deep grid and serves one Detail title for every id, so seed the real store.
    @get:Rule
    val journey: RuleChain = RuleChain.outerRule(testName).around(object : ExternalResource() {
        private val installer = SourceInstallController(application, application.libraryRepository)
        private lateinit var previous: DisplayPreference
        private val coverPartition = SourceCredentialPartition(source, HttpsOrigin("https://www.wenku8.net"))
        private val slowCover get() = testName.methodName == "slowCoverSurvivesPredictiveReturn"

        override fun before() {
            check(application.packageName == "org.tsuyomi.android.fixture")
            Phase2SourceGateway.clearLiveValidationMode(application)
            Phase2SourceGateway.resetOperationCounts()
            previous = runBlocking { application.displayController.preferences.first().displayPreference }
            val archive = AggregateSearchFixtureArchive.assemble(application, source)
            try {
                runBlocking {
                    application.displayController.setDisplayPreference(DisplayPreference.STANDARD)
                    withContext(Dispatchers.Main) {
                        installer.prepare(Uri.fromFile(archive), application.contentResolver)
                        check(installer.state is BrowseUiState.Approval)
                        installer.approve(allowDowngrade = false, allowUnsignedRisk = true)
                    }
                    val pkg = checkNotNull(installer.activePackage)
                    if (slowCover) VerifiedBrowserSessionStore(application).put(
                        coverPartition, VerifiedBrowserSession("fixture_session=accepted", "fixture-webview-agent/1"),
                        renewCachePartition = true,
                    )
                    val owner = SourceGatewayFactory.durableOwner(application, pkg)
                    val revision = SourceGatewayFactory.mediaCredentialRevision(application, pkg)
                    val store = NormalizedSourceStore(application)
                    val seeded = if (slowCover) books.map { book ->
                        if (book == first) book.copy(coverUrl = "https://www.wenku8.net/files/article/image/12/1234/1234s.jpg") else book
                    } else books
                    val page = SourceHomePage(
                        title = "Wenku8 书库", schemaVersion = 1,
                        filters = listOf(SourceHomeFilter("view", "栏目", listOf(
                            SourceHomeFilterOption("recommend", "推荐"), SourceHomeFilterOption("category", "分类"),
                        ))),
                        selectedFilters = mapOf("view" to "recommend"),
                        sections = listOf(SourceHomeSection("seasonal", "新书风云榜", seeded)),
                        nextCursor = null, complete = true,
                    )
                    store.bindHomeOwner(source, pkg.packageSha256, revision, owner)
                    store.writeHome(source, pkg.packageSha256, revision, emptyMap(), null, page)
                    for (book in seeded.slice(18..19)) {
                        store.writeDetail(SourceBookDetail(book, "${book.title}简介", emptyList(), null), owner, pkg.packageSha256)
                        val chapter = SourceChapter("91", "第一章", "https://www.wenku8.net/novel/8/${book.identity.remoteBookId}/91.htm")
                        store.writeDirectory(SourceDirectory(book.identity, listOf(chapter)), owner)
                    }
                }
            } catch (failure: Throwable) {
                after()
                throw failure
            } finally {
                archive.delete()
            }
        }

        override fun after() {
            if (slowCover) VerifiedBrowserSessionStore(application).delete(coverPartition)
            runBlocking {
                application.displayController.setDisplayPreference(previous)
                withContext(Dispatchers.Main) {
                    installer.refreshInstalled()
                    if (installer.installedPackages.any { it.manifest.sourceId.value == source }) {
                        check(installer.uninstall(source, installer.managementRevision))
                    }
                }
            }
        }
    }).around(rule)

    private enum class Action { BACK, UP, EDGE }

    @Test fun systemBack() = journey(Action.BACK)
    @Test fun toolbarUp() = journey(Action.UP)

    @Test
    @SdkSuppress(minSdkVersion = 36)
    fun edgeCommitAndCancel() = journey(Action.EDGE)

    @Test
    @SdkSuppress(minSdkVersion = 36)
    fun slowCoverSurvivesPredictiveReturn() {
        val release = kotlinx.coroutines.CompletableDeferred<Unit>()
        val started = java.util.concurrent.atomic.AtomicInteger()
        val png = ByteArrayOutputStream().use { output ->
            val bitmap = Bitmap.createBitmap(20, 28, Bitmap.Config.ARGB_8888)
            bitmap.eraseColor(android.graphics.Color.MAGENTA)
            check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, output))
            bitmap.recycle()
            output.toByteArray()
        }
        Phase2SourceGateway.useCredentialCoverFixture(png) {
            started.incrementAndGet()
            release.await()
        }
        try {
            openGrid()
            rule.waitUntil(5_000) { started.get() == 1 }
            val card = rule.onNodeWithTag(first.tag())
            val original = card.fetchSemanticsNode()
            val root = requireNotNull(original.root)
            val position = original.positionInRoot
            rule.onNodeWithText(first.title, useUnmergedTree = true).assertIsDisplayed()
            card.performClick()
            expectDetail(first)
            val observer = rule.activity.window.decorView.viewTreeObserver
            var missing = false
            var observed = false
            fun SemanticsNode.hasTitle(): Boolean =
                config.getOrNull(SemanticsProperties.Text)?.any { it.text == first.title } == true || children.any { it.hasTitle() }
            val listener = ViewTreeObserver.OnPreDrawListener {
                root.semanticsOwner.unmergedRootSemanticsNode.tagged(grid)?.tagged(first.tag())
                    ?.takeUnless { it.boundsInWindow.isEmpty }?.let {
                        observed = true
                        if (!it.hasTitle()) missing = true
                    }
                true
            }
            inst.runOnMainSync { observer.addOnPreDrawListener(listener) }
            try {
                edge(cancel = true, preview = grid)
                expectDetail(first)
                rule.runOnUiThread { assertTrue("Jacket lost on preview", observed && !missing) }
                handoff(Action.EDGE, detail, grid, first.tag(), position)
                rule.onNodeWithText(first.title, useUnmergedTree = true).assertIsDisplayed()
                rule.runOnUiThread { assertTrue("Jacket lost on return", !missing) }
                assertEquals(1, Phase2SourceGateway.acceptedCredentialCoverCount())
                release.complete(Unit)
                rule.waitUntil(5_000) {
                    val pixels = card.captureToImage().toPixelMap()
                    pixels[pixels.width / 2, pixels.height / 4] == Color.Magenta
                }
                assertEquals("Only the original request may supply the returned card", 1, started.get())
            } finally {
                inst.runOnMainSync { observer.removeOnPreDrawListener(listener) }
            }
        } finally {
            release.complete(Unit)
            Phase2SourceGateway.clearCredentialCoverFixture()
        }
    }

    @Test
    fun rapidBack() {
        openGrid()
        val card = rule.onNodeWithTag(first.tag()).fetchSemanticsNode()
        val root = requireNotNull(card.root)
        val top = card.positionInRoot.y
        tap(card.centerOnScreen())
        // No synchronized semantics lookup between the tap and Back: catch the entering page.
        rule.waitUntil(5_000) {
            rule.runOnUiThread { root.semanticsOwner.unmergedRootSemanticsNode.tagged(detail) != null }
        }
        inst.sendKeyDownUpSync(KeyEvent.KEYCODE_BACK)
        rule.waitUntil(5_000) { rule.onNodeWithTag(first.tag()).isDisplayed() }
        rule.onNodeWithTag(detail).assertDoesNotExist()
        assertEquals(top, rule.onNodeWithTag(first.tag()).fetchSemanticsNode().positionInRoot.y, 1f)
        rule.onNodeWithContentDescription("返回").performClick()
        rule.onNodeWithTag(row).assertIsDisplayed()
    }

    @Test fun collapsedMenuStaysPutAfterReturn() {
        openGrid()
        val list = rule.onNodeWithTag(grid)
        val menus = rule.onNodeWithTag("source-home-primary-tabs")
        list.performTouchInput { swipeUp() }
        rule.waitForIdle()
        // Do not send a reverse scroll here: it would explicitly reopen the menus.
        list.performScrollToIndex(19)
        menus.assertDoesNotExist()
        val card = rule.onNodeWithTag(first.tag())
        val before = card.fetchSemanticsNode().positionInRoot
        tap(card.fetchSemanticsNode().centerOnScreen())
        expectDetail(first)
        handoff(Action.UP, detail, grid, first.tag(), before)
        // The first frame alone misses a remount effect that pushes the entire grid down.
        assertEquals(before.y, card.fetchSemanticsNode().positionInRoot.y, 1f)
        menus.assertDoesNotExist()
        list.performTouchInput { swipeDown() }
        menus.assertIsDisplayed()
    }

    private fun openGrid() {
        rule.waitUntil(15_000) { rule.onNodeWithText("浏览").isDisplayed() }
        rule.onNodeWithText("浏览").performClick()
        rule.waitUntil(15_000) { rule.onNodeWithTag(row).isDisplayed() }
        rule.onNodeWithTag(row).performClick()
        positionGrid()
    }

    private fun positionGrid() {
        val list = rule.onNodeWithTag(grid)
        rule.waitUntil(15_000) { list.isDisplayed() }
        list.performScrollToIndex(19) // One full-span header, then 18 books.
        list.performSemanticsAction(SemanticsActions.ScrollBy) { it(0f, -143f) }
        rule.onNodeWithTag(books.first().tag()).assertIsNotDisplayed()
        rule.onNodeWithTag(first.tag()).assertIsDisplayed()
        rule.onNodeWithTag(next.tag()).assertIsDisplayed()
        rule.onNodeWithContentDescription("搜索此来源").assertIsDisplayed()
    }

    private fun expectDetail(book: SourceBookSummary) {
        rule.waitUntil(10_000) { rule.onNodeWithTag(detail, useUnmergedTree = true).isDisplayed() }
        rule.onNodeWithTag("detail-title-flow", useUnmergedTree = true).assertTextEquals(book.title)
        rule.onNodeWithText("书籍详情").assertIsDisplayed()
        rule.onNodeWithTag(grid).assertDoesNotExist()
        rule.onNodeWithTag(grid, useUnmergedTree = true).assertIsNotDisplayed()
        rule.waitUntil(5_000) { rule.onNodeWithContentDescription("缓存章节").isDisplayed() }
    }

    private fun journey(action: Action) {
        openGrid()
        repeat(2) { round ->
            val book = rule.onNodeWithTag(next.tag())
            val original = book.fetchSemanticsNode()
            val root = requireNotNull(original.root)
            val position = original.positionInRoot
            val point = original.centerOnScreen()
            rule.onNodeWithTag(first.tag()).performClick()
            expectDetail(first)
            if (action == Action.EDGE && round == 0) {
                edge(cancel = true, preview = grid)
                expectDetail(first)
                rule.onNodeWithContentDescription("更多操作").performClick()
                rule.onNodeWithText("刷新来源数据").assertIsDisplayed()
                inst.sendKeyDownUpSync(KeyEvent.KEYCODE_BACK)
                rule.waitUntil(5_000) { !rule.onNodeWithText("刷新来源数据").isDisplayed() }
            }
            handoff(action, detail, grid, next.tag(), position)
            tap(point)
            expectDetail(next)
            // Exactly one pop must restore the grid, not a duplicate Detail entry.
            handoff(action, detail, grid, next.tag(), position)
            var middle = 0f
            val down = SystemClock.uptimeMillis()
            send(down, MotionEvent.ACTION_DOWN, point)
            for (step in 1..8) {
                SystemClock.sleep(16)
                send(down, MotionEvent.ACTION_MOVE, point + Offset(0f, step * 20f))
                rule.mainClock.advanceTimeByFrame()
                if (step == 4) middle = rule.runOnUiThread {
                    requireNotNull(root.semanticsOwner.unmergedRootSemanticsNode.tagged(next.tag())).positionInRoot.y
                }
            }
            val end = point + Offset(0f, 160f)
            SystemClock.sleep(64)
            send(down, MotionEvent.ACTION_MOVE, end)
            send(down, MotionEvent.ACTION_UP, end)
            val after = book.fetchSemanticsNode().positionInRoot.y
            assertTrue("Lost drag or restored stale position", middle > position.y + 10 && after > middle)
            if (action == Action.EDGE && round == 0) {
                edge(cancel = true, preview = row)
                rule.onNodeWithContentDescription("搜索此来源").assertIsDisplayed()
                assertEquals(after, book.fetchSemanticsNode().positionInRoot.y, 1f)
                rule.onNodeWithContentDescription("更多操作").performClick()
                rule.onNodeWithText("登录验证").assertIsDisplayed()
                inst.sendKeyDownUpSync(KeyEvent.KEYCODE_BACK)
                rule.waitUntil(5_000) { !rule.onNodeWithText("登录验证").isDisplayed() }
            }
            val browsePoint = handoff(action, grid, row, row, null)
            if (round == 0) {
                tap(browsePoint)
                positionGrid()
            }
        }
        rule.onNodeWithTag(row).assertIsDisplayed()
        rule.onNodeWithContentDescription("聚合搜索").assertIsDisplayed()
        assertEquals(0, Phase2SourceGateway.liveTransportRequestCount())
        assertEquals(0, Phase2SourceGateway.websiteMutationCount())
    }

    /** Observe the first submitted target, never wait for a specific card to eventually appear. */
    private fun handoff(action: Action, from: String, to: String, tag: String, expected: Offset?): Offset {
        val up = rule.onNodeWithContentDescription("返回").assertIsDisplayed().fetchSemanticsNode()
        val root = requireNotNull(up.root)
        val observer = rule.activity.window.decorView.viewTreeObserver
        val result = AtomicReference<Pair<Offset, Offset>>()
        val controller = rule.runOnUiThread { androidx.navigation.Navigation.findNavController(root as android.view.View) }
        val origin = rule.runOnUiThread { requireNotNull(controller.currentBackStackEntry) }
        val destination = if (from == detail) Routes.SourceHome else Routes.Browse
        var lostCacheAction = false
        var firstDraw = true
        var overlap = false
        val draw = object : ViewTreeObserver.OnPreDrawListener {
            override fun onPreDraw(): Boolean {
                val tree = root.semanticsOwner.unmergedRootSemanticsNode
                val outgoing = tree.tagged(from) != null
                if (outgoing && from == detail && !tree.hasCacheAction()) lostCacheAction = true
                // A zero-sized, unplaced catalog is not a return frame. Any visible overlap still fails.
                val incoming = tree.tagged(to)?.takeUnless { it.boundsInWindow.isEmpty }
                // A predictive seek may draw both pages, but only while the origin owns the stack.
                val onOrigin = controller.currentBackStackEntry === origin
                if (onOrigin && outgoing && (action == Action.EDGE || incoming == null)) return true
                // Ordinary pop may invalidate the existing opaque window before Navigation has
                // recomposed. Predictive commit has already composed its target.
                if (action != Action.EDGE && firstDraw && !onOrigin && outgoing && incoming == null) return true
                if (outgoing || controller.currentDestination?.route != destination) overlap = true
                if (!firstDraw) return true
                firstDraw = false
                val node = incoming?.tagged(tag)?.takeUnless { outgoing || it.boundsInWindow.isEmpty }
                val position = node?.positionInRoot ?: Offset.Unspecified
                val point = node?.centerOnScreen() ?: Offset.Unspecified
                observer.registerFrameCommitCallback { result.set(position to point) }
                return true
            }
        }
        inst.runOnMainSync { observer.addOnPreDrawListener(draw) }
        try {
            when (action) {
                Action.BACK -> inst.sendKeyDownUpSync(KeyEvent.KEYCODE_BACK)
                Action.UP -> tap(up.centerOnScreen())
                Action.EDGE -> edge(cancel = false)
            }
            rule.waitUntil(5_000) { result.get() != null }
            val (position, point) = result.get()
            assertTrue("$from still mounted after stack commit to $to", !overlap)
            assertTrue("Cache action disappeared before the detail toolbar left", !lostCacheAction)
            assertTrue("$tag missing from first $to frame", position != Offset.Unspecified)
            if (expected != null) {
                assertEquals("$tag column", expected.x, position.x, 1f)
                assertEquals("$tag row", expected.y, position.y, 1f)
            }
            return point
        } finally {
            inst.runOnMainSync { observer.removeOnPreDrawListener(draw) }
        }
    }

    private fun edge(cancel: Boolean, preview: String? = null) {
        val root = if (preview != null) requireNotNull(
            rule.onNodeWithContentDescription("返回").fetchSemanticsNode().root,
        ) else null
        val decor = rule.activity.window.decorView
        val y = decor.height * .55f
        val down = SystemClock.uptimeMillis()
        send(down, MotionEvent.ACTION_DOWN, Offset(1f, y))
        var point = Offset.Zero
        for (step in 1..24) {
            val progress = if (cancel && step > 12) 24 - step else step
            point = Offset(1f + decor.width * progress / 32f, y)
            SystemClock.sleep(16)
            send(down, MotionEvent.ACTION_MOVE, point)
            rule.mainClock.advanceTimeByFrame()
            if (step == 12 && root != null && preview != null) {
                val composed = rule.runOnUiThread {
                    if (preview == grid) {
                        assertTrue("Preview exposed Home actions before commit",
                            root.semanticsOwner.rootSemanticsNode.tagged(preview) == null)
                    }
                    root.semanticsOwner.unmergedRootSemanticsNode.tagged(preview)?.boundsInWindow?.isEmpty == false
                }
                assertTrue("No predictive preview of $preview", composed)
            }
        }
        send(down, MotionEvent.ACTION_UP, point)
        if (cancel) rule.waitForIdle()
    }

    private fun tap(point: Offset) {
        val down = SystemClock.uptimeMillis()
        send(down, MotionEvent.ACTION_DOWN, point)
        send(down, MotionEvent.ACTION_UP, point)
    }

    private fun send(down: Long, action: Int, point: Offset) {
        val event = MotionEvent.obtain(down, SystemClock.uptimeMillis(), action, point.x, point.y, 0)
        event.source = InputDevice.SOURCE_TOUCHSCREEN
        try { check(requireNotNull(inst.uiAutomation).injectInputEvent(event, true)) } finally { event.recycle() }
    }

    private fun SemanticsNode.centerOnScreen() = positionOnScreen + (boundsInRoot.center - positionInRoot)

    private fun SemanticsNode.hasCacheAction(): Boolean =
        config.getOrNull(SemanticsProperties.ContentDescription)?.contains("缓存章节") == true ||
            children.any { it.hasCacheAction() }

    private fun SemanticsNode.tagged(tag: String): SemanticsNode? {
        if (config.getOrNull(SemanticsProperties.TestTag) == tag) return this
        return children.firstNotNullOfOrNull { it.tagged(tag) }
    }
}
