/*
 * SPDX-FileCopyrightText: 2026 Tsuyomi Contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package org.tsuyomi.android

import android.net.Uri
import android.os.SystemClock
import android.view.InputDevice
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.ViewTreeObserver
import androidx.compose.runtime.DisposableEffect
import androidx.compose.ui.semantics.SemanticsNode
import org.tsuyomi.core.media.api.CoverUiState
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.click
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModelStore
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.DeviceConfigurationOverride
import androidx.compose.ui.test.ForcedSize
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.isDisplayed
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performScrollToIndex
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipeUp
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.dp
import androidx.navigation.NavHostController
import androidx.navigation.compose.NavHost
import androidx.test.runner.lifecycle.ActivityLifecycleMonitorRegistry
import androidx.test.runner.lifecycle.Stage
import java.util.concurrent.atomic.AtomicBoolean
import org.tsuyomi.shared.backup.PortableReaderPreferences
import androidx.navigation.compose.rememberNavController
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import java.nio.charset.Charset
import java.util.Base64
import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.tsuyomi.core.display.DisplayDecisionReason
import org.tsuyomi.core.display.DisplayEnvironment
import org.tsuyomi.core.display.DisplayEnvironmentProvider
import org.tsuyomi.core.display.DisplayProfile
import org.tsuyomi.core.display.MotionPolicy
import org.tsuyomi.core.network.HostHttpRequest
import org.tsuyomi.core.network.HostHttpResponse
import org.tsuyomi.core.network.HostHttpTransport
import org.tsuyomi.core.network.HostNativeSingleHandoffTransport
import org.tsuyomi.core.network.HostResponseHeaders
import org.tsuyomi.core.preferences.DisplayPreference
import org.tsuyomi.core.preferences.DisplayPreferences
import org.tsuyomi.core.ui.layout.TsuyomiWindowSize
import org.tsuyomi.core.ui.theme.TsuyomiTheme
import org.tsuyomi.feature.browse.BrowseUiState
import org.tsuyomi.shared.sourcecontract.NetworkMethod
import org.tsuyomi.source.extensionmanager.SourceExtensionClient

@RunWith(AndroidJUnit4::class)
internal class MixedSourceHomeInstrumentedTest : SourceFlowInstrumentedTestFixture() {
    @get:Rule val compose = createComposeRule()

    private enum class Home(val id: String, val base: Int, val filters: Map<String, String>) {
        ESJ("org.tsuyomi.esjzone", 31000, mapOf("category" to "3", "sort" to "2")),
        WENKU(SOURCE_FLOW_TEST_SOURCE_ID, 41000, mapOf("view" to "category", "tag" to "youth", "sort" to "1")),
        YAMIBO("org.tsuyomi.yamibo", 51000, mapOf("board" to "55", "type" to "120")),
    }

    private val args = InstrumentationRegistry.getArguments()
    private val reads = CopyOnWriteArrayList<Pair<Home, Int>>()
    private val opened = CopyOnWriteArrayList<String>()
    private lateinit var flow: SourceFlowController
    private lateinit var nav: NavHostController
    private lateinit var routes: SourceRouteOwner
    private var expectYamiboList = false
    private val pageSize = 36
    private val inst = InstrumentationRegistry.getInstrumentation()
    private val positions = mutableMapOf<Home, Float>()
    private val gridTops = mutableMapOf<Home, Float>()
    private var mountedHome: Pair<String, String?>? = null
    private val chapterReads = CopyOnWriteArrayList<String>()

    private fun input(name: String): ByteArray {
        val file = File(requireNotNull(args.getString(name)))
        require(file.isFile && file.length() in 1..2_097_152)
        return file.readBytes().also { assertEquals(name, args.getString("${name}Sha256"), SourceSearchStore.contentDigest(it)) }
    }

    private suspend fun installSigned(home: Home, name: String) {
        val archive = File(context.cacheDir, "mixed-$name.hxp")
        val key = requireNotNull(args.getString("sourceHistoryPublisherPublicKeyBase64"))
        try {
            withContext(Dispatchers.IO) { archive.writeBytes(input(name)) }
            fixtureInstaller.prepare(Uri.fromFile(archive), context.contentResolver)
            if (fixtureInstaller.state is BrowseUiState.PublisherKeyRequired) fixtureInstaller.providePublisherKey(key)
            val approval = fixtureInstaller.state as? BrowseUiState.Approval ?: error(fixtureInstaller.state.toString())
            assertEquals(SourceSearchStore.contentDigest(Base64.getDecoder().decode(key)), approval.publisherFingerprint)
            assertEquals(args.getString("${name}Sha256"), approval.packageSha256)
            fixtureInstaller.approve(allowDowngrade = false, allowNonOfficial = approval.requiresNonOfficialConsent,
                expectedPackageSha256 = approval.packageSha256)
            assertEquals(home.id, fixtureInstaller.activePackage?.manifest?.sourceId?.value)
            assertEquals(approval.packageSha256, fixtureInstaller.activePackage?.packageSha256)
        } finally {
            archive.delete()
        }
    }

    /** Only HTTP responses are authored here. Each signed producer builds and parses its own requests and cursors. */
    private inner class Wire : HostHttpTransport, HostNativeSingleHandoffTransport {
        private val board = JSONObject(input("forumProviderHome").decodeToString()).getJSONObject("board49").toString()

        override suspend fun executeSingleHandoff(request: HostHttpRequest): HostHttpResponse {
            requireNotNull(request.nativeAcceptance).invoke()
            return execute(request)
        }

        override suspend fun execute(request: HostHttpRequest): HostHttpResponse {
            require(request.method == NetworkMethod.GET)
            val url = request.url
            val query = url.rawQuery.orEmpty().split('&').associate { it.substringBefore('=') to it.substringAfter('=') }
            val home = when (url.host) {
                "www.esjzone.one" -> Home.ESJ
                "www.wenku8.net" -> Home.WENKU
                "bbs.yamibo.com" -> Home.YAMIBO
                else -> error("Unexpected provider")
            }
            if (home == Home.WENKU && (url.path.startsWith("/book/") || url.path == "/modules/article/reader.php")) {
                val book = query["aid"] ?: url.path.substringAfterLast('/').removeSuffix(".htm")
                require(book.toInt() in home.base until home.base + 3 * pageSize)
                val html = when {
                    url.path.startsWith("/book/") -> """<h1>Wenku $book</h1><div class="meta">小说作者：林川<br>文章状态：连载中</div><div id="intro">Book $book</div>"""
                    query["cid"] == null -> """<div id="list"><table><tr><td class="ccss"><a href="/modules/article/reader.php?aid=$book&amp;cid=10001">Chapter $book</a></td></tr></table></div>"""
                    else -> {
                        require(query["cid"] == "10001")
                        chapterReads += book
                        """<h1>Chapter $book</h1><div id="content"><p>Wenku $book chapter body.</p></div>"""
                    }
                }
                return HostHttpResponse(200, url, HostResponseHeaders.of("Content-Type" to "text/html; charset=gb18030"),
                    "<!doctype html><html><body>$html</body></html>".toByteArray(Charset.forName("GB18030")))
            }
            val page = when (home) {
                Home.ESJ -> url.path.substringAfterLast('/').removeSuffix(".html").toInt()
                Home.WENKU, Home.YAMIBO -> query["page"]?.toInt() ?: 1
            }
            reads += home to page
            require(page in 1..3)
            // Never let a default/partially selected catalogue masquerade as the intended first page.
            val selected = when (home) {
                Home.ESJ -> url.path.startsWith("/list-32/")
                Home.WENKU -> url.path == "/modules/article/tags.php" && query["v"] == "1"
                Home.YAMIBO -> query["fid"] == "55" && query["typeid"] == "120"
            }
            require(page == 1 || selected)
            val start = home.base + if (selected) (page - 1) * pageSize else 500
            val charset = if (home == Home.WENKU) Charset.forName("GB18030") else Charsets.UTF_8
            val body = when (home) {
                Home.ESJ -> {
                    val prefix = url.path.substringBeforeLast('/')
                    require(prefix in setOf("/list-21", "/list-31", "/list-32"))
                    buildString {
                        append("""<!doctype html><html><head><title>ESJ</title><link rel="canonical" href="$url"></head><body><div class="offcanvas-wrapper">""")
                        repeat(pageSize) { append("""<a class="card-title" href="/detail/${start + it}.html">ESJ ${start + it}</a>""") }
                        append("""<ul class="pagination"><li class="active">$page</li>""")
                        if (page < 3) append("""<li><a href="$prefix/${page + 1}.html">Next</a></li>""")
                        else append("""<li class="disabled">Next</li>""")
                        append("</ul></div></body></html>")
                    }
                }
                Home.WENKU -> if (url.path == "/index.php") {
                    context.assets.open("home-index.html").bufferedReader().use { it.readText() }
                } else {
                    require(url.path == "/modules/article/tags.php" && query["v"] in setOf("0", "1"))
                    buildString {
                        append("<!doctype html><html><body>")
                        repeat(pageSize) { append("""<div><a href="/book/${start + it}.htm">Wenku ${start + it}</a></div>""") }
                        if (page < 3) append("""<a href="?page=${page + 1}">Next</a>""")
                        append("</body></html>")
                    }
                }
                Home.YAMIBO -> {
                    val fid = query.getValue("fid")
                    require(query["module"] == "forumdisplay" && fid in setOf("49", "55"))
                    val type = if (fid == "49") "119" else "120"
                    val response = JSONObject(board)
                    val variables = response.getJSONObject("Variables")
                    val thread = variables.getJSONArray("forum_threadlist").getJSONObject(0).toString()
                    variables.put("page", page.toString()).put("tpp", pageSize.toString())
                    variables.getJSONObject("forum").put("fid", fid).put("name", "Board $fid").put("threads", (3 * pageSize).toString())
                    variables.getJSONObject("threadtypes").put("types", JSONObject().put(type, "Type $type"))
                    variables.put("forum_threadlist", JSONArray().apply {
                        repeat(pageSize) { put(JSONObject(thread).put("tid", (start + it).toString()).put("fid", fid)
                            .put("typeid", type).put("subject", "Topic ${start + it}")) }
                    })
                    response.toString()
                }
            }
            val mime = if (home == Home.YAMIBO) "application/json" else "text/html"
            return HostHttpResponse(200, url, HostResponseHeaders.of("Content-Type" to "$mime; charset=${charset.name()}"), body.toByteArray(charset))
        }
    }

    private fun main(block: suspend () -> Unit) = runBlocking { withContext(Dispatchers.Main.immediate) { block() } }

    private fun SemanticsNode.tagged(tag: String): SemanticsNode? {
        if (config.getOrNull(SemanticsProperties.TestTag) == tag) return this
        return children.firstNotNullOfOrNull { it.tagged(tag) }
    }

    // Observe the first draw of the target composition, never poll until the desired card happens to appear.
    private fun firstFrame(home: Home, action: String, start: () -> Unit) {
        val root = requireNotNull(compose.onRoot().fetchSemanticsNode().root)
        val observer = compose.runOnIdle {
            ActivityLifecycleMonitorRegistry.getInstance().getActivitiesInStage(Stage.RESUMED).single().window.decorView.viewTreeObserver
        }
        val committed = AtomicBoolean()
        var top: Float? = null
        val draw = object : ViewTreeObserver.OnPreDrawListener {
            override fun onPreDraw(): Boolean {
                val entry = nav.currentBackStackEntry ?: return true
                if (entry.destination.route != Routes.SourceHome || mountedHome != (entry.id to home.id)) return true
                observer.removeOnPreDrawListener(this)
                val tree = root.semanticsOwner.unmergedRootSemanticsNode
                val grid = tree.tagged(gridTag(home))
                val card = grid?.tagged("source-home-book-${home.base + pageSize + 3}")
                val next = grid?.tagged("source-home-book-${home.base + pageSize + 4}")
                top = if (grid != null && grid.positionInRoot.y == gridTops.getValue(home) &&
                    card != null && next != null && !card.boundsInWindow.isEmpty &&
                    !next.boundsInWindow.isEmpty && correctLayout(home, card, next) && tree.tagged("detail-identity-module") == null)
                    card.positionInRoot.y - grid.positionInRoot.y else null
                observer.registerFrameCommitCallback { committed.set(true) }
                return true
            }
        }
        inst.runOnMainSync { observer.addOnPreDrawListener(draw) }
        try {
            start()
            compose.waitUntil(5_000) { committed.get() }
            assertEquals("$home $action first frame", positions.getValue(home), checkNotNull(top) {
                "$home $action missing card or incorrect first-frame layout, list=${home == Home.YAMIBO && expectYamiboList}"
            }, 1f)
        } finally {
            inst.runOnMainSync { observer.removeOnPreDrawListener(draw) }
        }
    }

    private fun enter(home: Home, browse: Boolean, restoring: Boolean) {
        if (browse && compose.runOnIdle { nav.currentDestination?.route == Routes.SourceHome }) {
            compose.runOnIdle { assertTrue(nav.popBackStack()) }
            compose.waitForIdle()
        }
        fun switch() = main {
            if (browse) {
                assertEquals(Routes.Browse, nav.currentDestination?.route)
                checkNotNull(fixtureInstaller.activateInstalledSource(home.id))
                routes.navigateToSourceHome()
            } else {
                val entry = nav.currentBackStackEntry
                assertEquals(SourceHomeSwitchResult.OPENED_HOME, routes.switchSourceHome(home.id))
                assertSame(entry, nav.currentBackStackEntry)
            }
            assertEquals(Routes.SourceHome, nav.currentDestination?.route)
            if (restoring) assertPage(home, 2)
        }
        if (restoring) firstFrame(home, if (browse) "browse" else "title", ::switch) else switch()
        compose.waitForIdle()
        if (restoring) assertEquals("$home menu moved the restored grid", gridTops.getValue(home), grid(home).fetchSemanticsNode().positionInRoot.y, 1f)
    }

    private fun gridTag(home: Home) = if (home == Home.WENKU) "source-home-book-grid-category" else "source-home-v2"
    private fun grid(home: Home) = compose.onNodeWithTag(gridTag(home))
    private fun card(home: Home, index: Int) = compose.onNodeWithTag("source-home-book-${home.base + index}")

    private fun assertPage(home: Home, pages: Int) {
        assertEquals(home.id, flow.operationPackage?.manifest?.sourceId?.value)
        val ids = if (home == Home.WENKU) {
            val page = requireNotNull(flow.home.activePage)
            assertEquals(home.filters, page.selectedFilters)
            assertEquals(pages == 3, page.complete)
            page.sections.single().items.map { it.identity.remoteBookId }
        } else {
            assertNull(flow.modern.failure)
            val page = requireNotNull(flow.modern.home)
            assertEquals(home.id, page.sourceId)
            assertEquals(home.filters.values.first(), flow.modern.homePrimary)
            home.filters.forEach { (key, value) -> assertEquals(value, page.selectedFilters[key]) }
            assertEquals(pages == 3, page.complete)
            page.sections.single().items.map { it.summary.identity.remoteBookId }
        }
        assertEquals(List(pageSize * pages) { (home.base + it).toString() }, ids)
    }

    private fun append(home: Home, page: Int) {
        val before = reads.size
        val count = (page - 1) * pageSize
        grid(home).performScrollToIndex(count - 2)
        if (home != Home.WENKU) grid(home).performTouchInput { swipeUp() }
        compose.waitUntil(10_000) {
            if (home == Home.WENKU) flow.home.activePage?.sections?.singleOrNull()?.items?.size == count + pageSize
            else !flow.modern.working && (flow.modern.failure != null || flow.modern.home?.sections?.singleOrNull()?.items?.size == count + pageSize)
        }
        compose.waitForIdle()
        assertPage(home, page)
        assertEquals(listOf(home to page), reads.drop(before))
    }

    private fun correctLayout(home: Home, first: SemanticsNode, next: SemanticsNode): Boolean {
        val a = first.positionInRoot
        val b = next.positionInRoot
        return if (home == Home.YAMIBO && expectYamiboList) b.x == a.x && b.y > a.y else b.x > a.x && b.y == a.y
    }

    private fun position(home: Home): Float {
        val index = pageSize + 3
        val first = card(home, index).assertIsDisplayed().fetchSemanticsNode()
        val next = card(home, index + 1).assertIsDisplayed().fetchSemanticsNode()
        assertTrue(correctLayout(home, first, next))
        return first.positionInRoot.y - grid(home).fetchSemanticsNode().positionInRoot.y
    }

    private fun anchor(home: Home): Float {
        grid(home).performScrollToIndex(1 + pageSize + 3)
        grid(home).performSemanticsAction(SemanticsActions.ScrollBy) { it(0f, 25f + home.ordinal * 12f) }
        compose.waitForIdle()
        gridTops[home] = grid(home).fetchSemanticsNode().positionInRoot.y
        return position(home)
    }

    private fun openDetail(index: Int) {
        val id = (Home.WENKU.base + index).toString()
        card(Home.WENKU, index).assertIsDisplayed().performTouchInput { click() }
        val title = compose.onNodeWithTag("detail-title-flow", useUnmergedTree = true)
        compose.waitUntil(10_000) { title.isDisplayed() && compose.onNodeWithTag("detail-reading-fab").isDisplayed() }
        title.assertTextEquals("Wenku $id")
        compose.runOnIdle {
            assertEquals(Routes.Detail, nav.currentDestination?.route)
            assertEquals(id, flow.selectedBook?.identity?.remoteBookId)
        }
    }

    private fun returnAndDrag() {
        val home = Home.WENKU
        val original = card(home, pageSize + 3).fetchSemanticsNode()
        val point = original.positionOnScreen + (original.boundsInRoot.center - original.positionInRoot)
        openDetail(pageSize + 3)
        firstFrame(home, "detail-pop") { inst.sendKeyDownUpSync(KeyEvent.KEYCODE_BACK) }
        // Dispatch real DOWN before any Compose synchronization or additional position lookup.
        val down = SystemClock.uptimeMillis()
        fun send(kind: Int, dy: Float) {
            val event = MotionEvent.obtain(down, SystemClock.uptimeMillis(), kind, point.x, point.y + dy, 0)
            event.source = InputDevice.SOURCE_TOUCHSCREEN
            try { inst.sendPointerSync(event) } finally { event.recycle() }
        }
        send(MotionEvent.ACTION_DOWN, 0f)
        for (step in 1..8) {
            SystemClock.sleep(16)
            send(MotionEvent.ACTION_MOVE, step * 20f)
            compose.mainClock.advanceTimeByFrame()
        }
        SystemClock.sleep(64)
        send(MotionEvent.ACTION_MOVE, 160f)
        send(MotionEvent.ACTION_UP, 160f)
        val moved = position(home)
        assertTrue("Immediate drag lost", moved > positions.getValue(home) + 10f)
        positions[home] = moved
        gridTops[home] = grid(home).fetchSemanticsNode().positionInRoot.y
    }

    // This fixture has no artwork response. Once a title is on screen, even the frame
    // that subscribes all nine covers must keep it, not just the final failed fetch.
    private fun returnToJackets() {
        val root = requireNotNull(compose.onRoot().fetchSemanticsNode().root)
        val observer = compose.runOnIdle {
            ActivityLifecycleMonitorRegistry.getInstance().getActivitiesInStage(Stage.RESUMED).single().window.decorView.viewTreeObserver
        }
        val first = 2 * pageSize + 3
        val books = compose.runOnIdle { flow.home.activePage!!.sections.single().items.slice(first until first + 9) }
        fun SemanticsNode.hasTitle(title: String): Boolean =
            config.getOrNull(SemanticsProperties.Text)?.any { it.text == title } == true || children.any { it.hasTitle(title) }
        val seen = mutableSetOf<String>()
        val lost = mutableSetOf<String>()
        val draw = ViewTreeObserver.OnPreDrawListener {
            val grid = root.semanticsOwner.unmergedRootSemanticsNode.tagged(gridTag(Home.WENKU))
            for (book in books) {
                val card = grid?.tagged("source-home-book-${book.identity.remoteBookId}")
                if (card?.hasTitle(book.title) == true) seen += book.title
                else if (book.title in seen) lost += book.title
            }
            true
        }
        try {
            main { observer.addOnPreDrawListener(draw); assertTrue(nav.popBackStack(Routes.SourceHome, false)) }
            compose.waitUntil(5_000) { books.all { flow.coverState(it) is CoverUiState.Failed } }
            grid(Home.WENKU).assertIsDisplayed()
            compose.runOnIdle {
                assertEquals(books.map { it.title }.toSet(), seen)
                assertTrue("Visible jackets disappeared during subscription: $lost", lost.isEmpty())
            }
        } finally {
            main { observer.removeOnPreDrawListener(draw) }
        }
    }

    private fun readThirdPage() {
        val index = 2 * pageSize + 3
        grid(Home.WENKU).performScrollToIndex(1 + index)
        openDetail(index)
        compose.onNodeWithTag("detail-reading-fab").performClick()
        compose.waitUntil(10_000) { compose.onNodeWithTag("reader-document-scroll").isDisplayed() }
        assertEquals(Routes.Reader, compose.runOnIdle { nav.currentDestination?.route })
        assertEquals(listOf((Home.WENKU.base + index).toString()), chapterReads.toList())
    }

    private fun prepare(home: Home) {
        enter(home, browse = true, restoring = false)
        if (home == Home.WENKU) {
            compose.waitUntil(10_000) { compose.onNodeWithTag("source-home-book-grid-recommend").isDisplayed() }
            compose.onNodeWithTag("tsuyomi-tab-category").performClick()
            compose.waitUntil(10_000) { grid(home).isDisplayed() && flow.home.activePage?.selectedFilters?.get("sort") == "0" }
            compose.onNodeWithTag("tsuyomi-tab-category").assertIsSelected()
            main { flow.home.selectFilters(home.filters) { filters, cursor -> flow.loadHome(filters, cursor) } }
        } else {
            compose.waitUntil(10_000) { !flow.modern.working && flow.modern.home?.sourceId == home.id }
            main {
                val entry = requireNotNull(nav.currentBackStackEntry)
                flow.modern.selectHomePrimary(home.filters.values.first(), entry.id)
                assertNull(flow.modern.failure)
                val secondary = home.filters.entries.last()
                flow.modern.selectHomeFilter(requireNotNull(flow.modern.home), secondary.key, secondary.value, entry.id)
            }
        }
        compose.waitUntil(10_000) { card(home, 0).isDisplayed() }
        compose.waitForIdle()
        assertPage(home, 1)
        append(home, 2)
        positions[home] = anchor(home)
        val before = reads.size
        if (home == Home.WENKU) returnAndDrag()
        enter(home, browse = true, restoring = true)
        assertEquals(positions.getValue(home), position(home), 1f)
        assertEquals(before, reads.size)
    }

    @Test
    fun signedHomesResumeAcrossBrowseAndTitle() {
        assumeTrue("Requires signed ESJ and Yamibo archives and Yamibo Home response",
            args.containsKey("sourceHistoryArchive") && args.containsKey("forumProviderArchive"))
        val wire = Wire()
        val prefs = context.getSharedPreferences("source-home-v2", android.content.Context.MODE_PRIVATE)
        val saved = listOf(Home.ESJ, Home.YAMIBO).associate { it.id to prefs.getString(it.id, null) }
        val mounted = mutableStateOf(true)
        val application = context.applicationContext as TsuyomiApplication
        val covers = SourceCoverCache(context, library = library)
        val models = ViewModelStore()
        val layouts = application.libraryPreferencesRepository
        val profile = DisplayProfile.STANDARD.name
        val originalLayout = runBlocking { layouts.preferences.first().sourceHomeList(Home.YAMIBO.id, profile) }
        lateinit var sourceHomeList: () -> Boolean
        val libraryFlow = LibraryFlowController(library, layouts)
        lateinit var local: LocalBookFlow
        lateinit var imports: PublicationImportCoordinator
        lateinit var searchOnly: String
        var searchMountedAsHome = false
        val environment = DisplayEnvironment(
            preferences = DisplayPreferences(displayPreference = DisplayPreference.STANDARD),
            effectiveProfile = DisplayProfile.STANDARD, decisionReason = DisplayDecisionReason.MANUAL_STANDARD,
            detectedDeviceLabel = null, dynamicColorEligible = false, dynamicColorEffective = false,
            effectiveDarkTheme = false, motionPolicy = MotionPolicy.STANDARD, redrawEpoch = 0L,
        )
        Phase2SourceGateway.clearLiveValidationMode(context)
        Phase2SourceGateway.resetOperationCounts()
        flow = controller { pkg ->
            val generation = checkNotNull(SourceGatewayFactory.ownerGeneration(context, pkg))
            val authority = if (pkg.sourcePolicy == null) "legacy" else SourceGatewayFactory.searchCredentialAuthority(context, pkg)
            val revision = SourceGatewayFactory.credentialStorageRevision(context, pkg)
            val gateway = SourceGatewayFactory.create(context, pkg, wire, directActionTokens)
            val client = SourceExtensionClient.open(pkg, gateway,
                nativeReadLease = { operation, book, chapter -> flow.modern.nativeReadLease(pkg, operation, book, chapter) })
            opened += pkg.manifest.sourceId.value
            ExtensionSourceFlowSession(client, { error("Unexpected verification") }, authority, revision,
                durableIdentity = { SourceGatewayFactory.durableOwner(context, pkg) }, handoverGeneration = generation,
                handoverCurrent = { SourceGatewayFactory.ownerGeneration(context, pkg) == generation })
        }
        try {
            prefs.edit().apply { saved.keys.forEach { remove(it) } }.commit()
            runBlocking { layouts.updateSourceHomeList(Home.YAMIBO.id, profile, false) }
            main {
                installFixture()
                searchOnly = installSignedSwitchOverlay(fixtureInstaller, "source-switch-search").manifest.sourceId.value
                installSigned(Home.YAMIBO, "forumProviderArchive")
                installSigned(Home.ESJ, "sourceHistoryArchive")
                local = LocalBookFlow(application, SavedStateHandle()).also { models.put("local", it) }
                imports = PublicationImportCoordinator(application, SavedStateHandle()).also { models.put("imports", it) }
            }
            compose.setContent {
                if (mounted.value) DeviceConfigurationOverride(DeviceConfigurationOverride.ForcedSize(DpSize(360.dp, 640.dp))) {
                    DisplayEnvironmentProvider(environment) { TsuyomiTheme(environment) {
                        nav = rememberNavController()
                        routes = remember(nav) { SourceRouteOwner(fixtureInstaller, flow, covers, nav, {}, library, {}) }
                        routes.RecoverSearchOnlyHome()
                        sourceHomeList = rememberSourceHomeList(application, fixtureInstaller.activePackage, profile)
                        CompositionLocalProvider(LocalDestinationScaffold provides DestinationScaffold(
                            TsuyomiWindowSize(360, 640), { route, entry ->
                                if (route == Routes.SourceHome) {
                                    val target = entry.id to fixtureInstaller.activePackage?.manifest?.sourceId?.value
                                    DisposableEffect(target) {
                                        if (target.second == searchOnly) searchMountedAsHome = true
                                        mountedHome = target
                                        onDispose { if (mountedHome == target) mountedHome = null }
                                    }
                                }
                            }, { _, _, _ -> },
                        )) {
                            NavHost(nav, startDestination = Routes.Browse,
                                enterTransition = { org.tsuyomi.core.ui.components.TsuyomiNavigationEnter },
                                exitTransition = { org.tsuyomi.core.ui.components.TsuyomiNavigationExit },
                                popEnterTransition = { androidx.compose.animation.EnterTransition.None },
                                popExitTransition = { androidx.compose.animation.ExitTransition.None }) {
                                sourceRoutes(nav, routes, libraryFlow, PortableReaderPreferences(flow = "scroll"), {},
                                    { _, _, _, _, _ -> }, { _, _, _ -> }, {}, local, imports, sourceHomeList = sourceHomeList)
                            }
                        }
                    } }
                }
            }
            Home.entries.forEach(::prepare)
            val baseline = reads.toList()
            for (browse in listOf(false, true)) {
                if (browse) {
                    runBlocking { layouts.updateSourceHomeList(Home.YAMIBO.id, profile, true) }
                    expectYamiboList = true
                    compose.waitUntil(5_000) { sourceHomeList() }
                    compose.waitForIdle()
                    positions[Home.YAMIBO] = anchor(Home.YAMIBO)
                }
                for (home in Home.entries) {
                    enter(home, browse, restoring = true)
                    val primary = home.filters.values.first()
                    if (!compose.onNodeWithTag("source-home-primary-tabs").isDisplayed()) {
                        compose.onNode(androidx.compose.ui.test.SemanticsMatcher.keyIsDefined(SemanticsActions.Expand))
                            .performSemanticsAction(SemanticsActions.Expand)
                        gridTops[home] = grid(home).fetchSemanticsNode().positionInRoot.y
                    }
                    compose.onNodeWithTag("tsuyomi-tab-$primary").assertIsSelected()
                    assertEquals(positions.getValue(home), position(home), 1f)
                    assertPage(home, 2)
                    assertEquals(baseline, reads.toList())
                }
            }
            for (home in listOf(Home.ESJ, Home.YAMIBO, Home.WENKU)) {
                val before = reads.size
                enter(home, browse = false, restoring = true)
                assertEquals(positions.getValue(home), position(home), 1f)
                assertEquals(before, reads.size)
                append(home, 3)
            }
            readThirdPage()
            assertEquals(Home.entries.map { it.id }, opened.toList())
            returnToJackets()
            main { assertEquals(SourceHomeSwitchResult.OPENED_SEARCH, routes.switchSourceHome(searchOnly)) }
            compose.onNodeWithTag("search-query").assertIsDisplayed()
            main {
                assertTrue("The outgoing Home toolbar mounted the search-only source", !searchMountedAsHome)
                assertTrue("Search-only source started Home: ${flow.homeState}", flow.homeState is org.tsuyomi.feature.browse.SourceHomeViewState.Idle)
                val search = sourceSearchRouteOwner(requireNotNull(nav.currentBackStackEntry), routes)
                assertEquals(setOf(searchOnly), search.uiState.draft.selectedSourceIds)
                search.initialize()
                // This signed switch overlay predates aggregate search. It is installed, not missing.
                val target = search.uiState.sources.single { it.sourceId == searchOnly }
                assertEquals("仅搜索测试来源", target.name)
                assertEquals("来源需要升级以支持搜索", target.unavailableReason)
                assertEquals(Routes.Browse, nav.previousBackStackEntry?.destination?.route)
            }
            // The saved stack can still name Home when the search-only selection is already durable.
            main { assertTrue(nav.popBackStack()); nav.navigate(Routes.SourceHome) }
            compose.waitUntil(5_000) { nav.currentDestination?.route == Routes.Search }
            compose.onNodeWithTag("search-query").assertIsDisplayed()
            main {
                assertTrue(!searchMountedAsHome)
                assertTrue(flow.homeState is org.tsuyomi.feature.browse.SourceHomeViewState.Idle)
                assertEquals(setOf(searchOnly), sourceSearchRouteOwner(requireNotNull(nav.currentBackStackEntry), routes).uiState.draft.selectedSourceIds)
                assertTrue(nav.popBackStack())
                assertEquals(Routes.Browse, nav.currentDestination?.route)
            }
            // If a child is still current, do not redirect its parent until the child pops.
            main { nav.navigate(Routes.SourceHome); nav.navigate(Routes.Search) }
            compose.onNodeWithTag("search-query").assertIsDisplayed()
            val root = requireNotNull(compose.onRoot().fetchSemanticsNode().root)
            val observer = compose.runOnIdle {
                ActivityLifecycleMonitorRegistry.getInstance().getActivitiesInStage(Stage.RESUMED).single().window.decorView.viewTreeObserver
            }
            var missingSearch = false
            val draw = ViewTreeObserver.OnPreDrawListener {
                if (root.semanticsOwner.unmergedRootSemanticsNode.tagged("search-query") == null) missingSearch = true
                true
            }
            try {
                main {
                    assertEquals(Routes.SourceHome, nav.previousBackStackEntry?.destination?.route)
                    observer.addOnPreDrawListener(draw)
                    assertTrue(nav.popBackStack())
                }
                compose.waitUntil(5_000) { nav.currentDestination?.route == Routes.Search }
                compose.onNodeWithTag("search-query").assertIsDisplayed()
                compose.runOnIdle { assertTrue("Empty frame while recovering search-only parent", !missingSearch) }
            } finally {
                main { observer.removeOnPreDrawListener(draw) }
            }
            main {
                assertEquals(Routes.Browse, nav.previousBackStackEntry?.destination?.route)
                assertTrue(!searchMountedAsHome)
                assertTrue(flow.homeState is org.tsuyomi.feature.browse.SourceHomeViewState.Idle)
                assertEquals(setOf(searchOnly), sourceSearchRouteOwner(requireNotNull(nav.currentBackStackEntry), routes).uiState.draft.selectedSourceIds)
            }
            assertEquals(0, Phase2SourceGateway.liveTransportRequestCount())
        } finally {
            try {
                main { mounted.value = false }
                compose.waitForIdle()
            } finally {
                main { models.clear(); flow.close(); covers.clear() }
                prefs.edit().apply { saved.forEach { (id, value) -> putString(id, value) } }.commit()
                runBlocking { layouts.updateSourceHomeList(Home.YAMIBO.id, profile, originalLayout) }
            }
        }
    }
}
