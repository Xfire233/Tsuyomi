/*
 * SPDX-FileCopyrightText: 2026 Tsuyomi Contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package org.tsuyomi.android

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipeLeft
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import org.junit.Rule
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
import org.tsuyomi.feature.browse.SourceHomeScreen
import org.tsuyomi.feature.browse.SourceHomeViewState
import androidx.test.ext.junit.runners.AndroidJUnit4
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
internal class SourceHomeInstrumentedTest : SourceFlowInstrumentedTestFixture() {
    @get:Rule val composeRule = createComposeRule()

    @Test
    fun primaryClickStartsReadBeforeMotionAndInterruptedAnimationRestoresQueryWithoutStaleSelection() {
        val packageInfo = runBlocking { installFixture() }
        val categoryRead = CompletableDeferred<Unit>()
        val releaseCategory = CompletableDeferred<Unit>()
        val factory = SourceSessionOwner.extensionClientFactory(context, directActionTokens)
        val flow = controller { candidate ->
            val session = factory(candidate)
            object : SourceFlowSession by session {
                override suspend fun home(selectedFilters: Map<String, String>, cursor: String?, offlineOnly: Boolean,
                    admission: (suspend () -> Unit)?): org.tsuyomi.shared.sourcecontract.SourceHomePage {
                    val page = session.home(selectedFilters, cursor, offlineOnly, admission)
                    if (selectedFilters["view"] == "category") {
                        categoryRead.complete(Unit)
                        withContext(NonCancellable) { releaseCategory.await() }
                    }
                    return page
                }
            }
        }
        val environment = DisplayEnvironment(
            preferences = DisplayPreferences(displayPreference = DisplayPreference.STANDARD),
            effectiveProfile = DisplayProfile.STANDARD, decisionReason = DisplayDecisionReason.MANUAL_STANDARD,
            detectedDeviceLabel = null, dynamicColorEligible = false, dynamicColorEffective = false,
            effectiveDarkTheme = false, motionPolicy = MotionPolicy.STANDARD, redrawEpoch = 0L,
        )
        try {
            Phase2SourceGateway.resetOperationCounts()
            runBlocking { flow.openHome(packageInfo) }
            composeRule.setContent {
                DisplayEnvironmentProvider(environment) { TsuyomiTheme(environment) {
                    SourceHomeScreen(
                        sourceName = "Wenku8", state = flow.homeState,
                        filtersExpanded = true, onFiltersExpandedChange = {},
                        onSelectPrimary = { flow.home.selectPrimary(it) { filters, cursor -> flow.loadHome(filters, cursor) } },
                        onSelectFilters = {}, onRefresh = {}, onLoadMore = {}, onRetryReplacement = {},
                        onUseOfflineCache = {}, onOpenBook = {}, onOpenFeature = {}, onOpenVerification = {},
                        onScrollPositionChanged = { _, _, _, _, _ -> },
                        coverState = { CoverUiState.Fallback(FallbackSpec(it.title, "Wenku8")) },
                    )
                } }
            }
            composeRule.runOnIdle {
                flow.home.ensureInitial(packageInfo.manifest.sourceId.value, packageInfo.packageSha256) { filters, cursor ->
                    flow.loadHome(filters, cursor)
                }
            }
            composeRule.waitUntil(10_000) { (flow.homeState as? SourceHomeViewState.Content)?.activePage != null }
            composeRule.waitForIdle()
            assertEquals(1, Phase2SourceGateway.sourceRequestCount())
            val initialQuery = (flow.homeState as SourceHomeViewState.Content).activePageState!!.queryKey
            composeRule.mainClock.autoAdvance = false

            composeRule.onNodeWithTag("tsuyomi-tab-category").performClick()
            // No animation frames are advanced: the signed producer must already have made its GET.
            composeRule.waitUntil(10_000) { categoryRead.isCompleted }
            composeRule.runOnIdle {
                assertEquals("category", (flow.homeState as SourceHomeViewState.Content).selectedPrimary)
                assertEquals(2, Phase2SourceGateway.sourceRequestCount())
            }
            composeRule.onNodeWithTag("tsuyomi-tab-category").performClick()
            val pager = composeRule.onNodeWithTag("source-home-pager")
            val pagerBounds = pager.getUnclippedBoundsInRoot()
            var movingPage = composeRule.onNodeWithTag("source-home-book-grid-recommend").getUnclippedBoundsInRoot()
            // Recomposition, remeasurement and the animation's first frame need not share a tick.
            // Observe unclipped geometry: clipped semantic bounds cannot show the departing edge.
            for (frame in 0 until 120) {
                composeRule.mainClock.advanceTimeByFrame()
                movingPage = composeRule.onNodeWithTag("source-home-book-grid-recommend").getUnclippedBoundsInRoot()
                if (movingPage.left < pagerBounds.left) break
            }
            assertTrue("The click animation must be moving before the drag interrupts it: $movingPage in $pagerBounds", movingPage.left < pagerBounds.left)
            assertTrue("Interrupt before the next page takes over", movingPage.right > pagerBounds.left + (pagerBounds.right - pagerBounds.left) / 2f)
            pager.performTouchInput {
                down(center)
                moveBy(Offset(width * 0.35f, 0f), delayMillis = 600)
            }
            composeRule.mainClock.advanceTimeByFrame()
            pager.performTouchInput { up() }
            composeRule.mainClock.advanceTimeBy(1_000)
            composeRule.runOnIdle {
                val restored = flow.homeState as SourceHomeViewState.Content
                assertEquals("A drag back must reconcile the unchanged settled index with the clicked selection", "recommend", restored.selectedPrimary)
                assertEquals(initialQuery, restored.activePageState!!.queryKey)
                assertEquals("recommend", flow.home.selectedFilters["view"])
                assertEquals(2, Phase2SourceGateway.sourceRequestCount())
            }
            composeRule.onNodeWithTag("tsuyomi-tab-recommend").assertIsSelected()
            releaseCategory.complete(Unit)
            composeRule.waitUntil(10_000) {
                (flow.homeState as? SourceHomeViewState.Content)?.pages?.get("category")?.page != null
            }
            composeRule.mainClock.advanceTimeBy(1_000)
            composeRule.runOnIdle {
                assertEquals("recommend", (flow.homeState as SourceHomeViewState.Content).selectedPrimary)
                assertEquals("recommend", flow.home.selectedFilters["view"])
                assertEquals("Reselection and pager settlement must not duplicate reads", 2, Phase2SourceGateway.sourceRequestCount())
                assertEquals(initialQuery, (flow.homeState as SourceHomeViewState.Content).activePageState!!.queryKey)
            }
            // A cancelled animation must not permanently suppress the settled-page observer.
            pager.performTouchInput { swipeLeft() }
            composeRule.mainClock.advanceTimeBy(1_000)
            composeRule.runOnIdle {
                assertEquals("category", (flow.homeState as SourceHomeViewState.Content).selectedPrimary)
                assertEquals("category", flow.home.selectedFilters["view"])
                assertEquals(2, Phase2SourceGateway.sourceRequestCount())
            }
            pager.performTouchInput { swipeLeft() }
            composeRule.mainClock.advanceTimeBy(1_000)
            composeRule.waitUntil(10_000) {
                val current = flow.homeState as? SourceHomeViewState.Content
                current?.selectedPrimary == "ranking" && current.activePageState?.replacing == false
            }
            composeRule.runOnIdle {
                assertEquals("ranking", flow.home.selectedFilters["view"])
                assertEquals("A later swipe must start exactly one new source read", 3, Phase2SourceGateway.sourceRequestCount())
            }
            composeRule.onNodeWithTag("tsuyomi-tab-ranking").assertIsSelected()
        } finally {
            releaseCategory.complete(Unit)
            composeRule.mainClock.autoAdvance = true
            composeRule.runOnIdle { flow.close() }
        }
    }

    @Test
    fun normalizedDefaultSelectionReturnsFromSortWithoutHttpAndKeepsCursorAndRefreshSeparate() = runBlocking {
        val packageInfo = installFixture()
        val flow = controller()
        Phase2SourceGateway.resetOperationCounts()
        try {
            flow.openHome(packageInfo)
            val initial = flow.loadHome(emptyMap()).getOrThrow()
            assertEquals(initial, flow.loadHome(initial.selectedFilters).getOrThrow())
            assertEquals(1, Phase2SourceGateway.sourceRequestCount())

            val requestedDefault = mapOf("view" to "category")
            val defaultPage = flow.loadHome(requestedDefault).getOrThrow()
            assertTrue("Producer must supply omitted defaults", defaultPage.selectedFilters != requestedDefault)
            val alternate = defaultPage.filters.first { it.id == "sort" }.options
                .first { it.value != defaultPage.selectedFilters["sort"] }.value
            flow.loadHome(defaultPage.selectedFilters + ("sort" to alternate)).getOrThrow()
            val afterSort = Phase2SourceGateway.sourceRequestCount()
            assertEquals(3, afterSort)
            assertEquals(defaultPage, flow.loadHome(defaultPage.selectedFilters).getOrThrow())
            assertEquals(defaultPage, flow.loadHome(requestedDefault).getOrThrow())
            assertEquals(afterSort, Phase2SourceGateway.sourceRequestCount())

            val cursor = requireNotNull(defaultPage.nextCursor)
            val next = flow.loadHome(defaultPage.selectedFilters, cursor).getOrThrow()
            assertEquals(afterSort + 1, Phase2SourceGateway.sourceRequestCount())
            assertFalse("Continuation cannot reuse the first page", next == defaultPage)
            assertEquals(next, flow.loadHome(defaultPage.selectedFilters, cursor).getOrThrow())
            assertEquals(defaultPage, flow.loadHome(defaultPage.selectedFilters).getOrThrow())
            assertEquals(afterSort + 1, Phase2SourceGateway.sourceRequestCount())
            flow.loadHome(defaultPage.selectedFilters, useNormalizedCache = false).getOrThrow()
            assertEquals(afterSort + 2, Phase2SourceGateway.sourceRequestCount())
            assertEquals(0, Phase2SourceGateway.websiteMutationCount())
        } finally { flow.close() }
    }

    @Test
    fun disabledAndAbaOrdinaryHomeKeepLocalCacheWhilePullOnlyChangeLeavesPendingReadValid() = runBlocking(kotlinx.coroutines.Dispatchers.Main) {
        val pkg = installFixture()
        val id = pkg.manifest.sourceId.value
        var entered = kotlinx.coroutines.CompletableDeferred<Unit>()
        var release = kotlinx.coroutines.CompletableDeferred<Unit>()
        var pause = false
        val factory = SourceSessionOwner.extensionClientFactory(context, directActionTokens)
        val flow = controller { packageInfo ->
            val session = factory(packageInfo)
            object : SourceFlowSession by session {
                override suspend fun home(selectedFilters: Map<String, String>, cursor: String?, offlineOnly: Boolean,
                    admission: (suspend () -> Unit)?): org.tsuyomi.shared.sourcecontract.SourceHomePage {
                    val page = session.home(selectedFilters, cursor, offlineOnly, admission)
                    if (pause) {
                        pause = false; entered.complete(Unit)
                        kotlinx.coroutines.withContext(kotlinx.coroutines.NonCancellable) { release.await() }
                    }
                    return page
                }
            }
        }
        Phase2SourceGateway.resetOperationCounts()
        try {
            flow.openHome(pkg)
            val baseline = flow.loadHome(emptyMap(), useNormalizedCache = false).getOrThrow()
            library.setSourceEnabled(id, false)
            flow.sourceOptionsChanged(id, sourceEnabledChanged = true, favoritesPullChanged = false)
            val before = Phase2SourceGateway.sourceRequestCount()
            val disabled = flow.loadHome(emptyMap(), useNormalizedCache = false)
            assertTrue(disabled.isFailure)
            assertEquals("source-disabled", (disabled.exceptionOrNull() as org.tsuyomi.shared.sourcecontract.SourceException).diagnostic?.safeCode)
            assertEquals(baseline, flow.loadHome(emptyMap(), offlineOnly = true).getOrThrow())
            assertEquals(before, Phase2SourceGateway.sourceRequestCount())
            library.setSourceEnabled(id, true)
            flow.sourceOptionsChanged(id, sourceEnabledChanged = true, favoritesPullChanged = false)
            assertEquals(before, Phase2SourceGateway.sourceRequestCount())

            pause = true
            val unaffected = async { flow.loadHome(emptyMap(), useNormalizedCache = false) }
            kotlinx.coroutines.withTimeout(10_000) { entered.await() }
            library.setFavoritesPullEnabled(id, false)
            flow.sourceOptionsChanged(id, sourceEnabledChanged = false, favoritesPullChanged = true)
            release.complete(Unit)
            assertEquals(baseline, unaffected.await().getOrThrow())

            entered = kotlinx.coroutines.CompletableDeferred(); release = kotlinx.coroutines.CompletableDeferred(); pause = true
            val filters = mapOf("view" to "category", "tag" to "fantasy", "sort" to "2")
            val retired = async { flow.loadHome(filters, useNormalizedCache = false) }
            kotlinx.coroutines.withTimeout(10_000) { entered.await() }
            library.setSourceEnabled(id, false); library.setSourceEnabled(id, true)
            release.complete(Unit)
            assertTrue(retired.await().isFailure)
            val partition = SourceGatewayFactory.mediaCredentialRevision(context, pkg)
            val late = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                NormalizedSourceStore(context).readHome(id, pkg.packageSha256, partition, filters, null)
            }
            org.junit.Assert.assertNull("Retired ordinary Home cannot durably replace the cache", late)
            assertEquals(baseline, flow.loadHome(emptyMap(), offlineOnly = true).getOrThrow())
        } finally { release.complete(Unit); flow.close() }
    }

    @Test
    fun routeOwnerCanStayIdleThenExplicitlyLoadBoundedHomePage() = runBlocking {
        val packageInfo = installFixture()
        val controller = controller()
        Phase2SourceGateway.resetOperationCounts()
        try {
            controller.open(packageInfo)
            assertEquals(0, Phase2SourceGateway.sourceRequestCount())

            val first = controller.loadHome(emptyMap()).getOrThrow()
            assertEquals(1, first.schemaVersion)
            assertEquals(mapOf("view" to "recommend"), first.selectedFilters)
            assertEquals(listOf("7月新番", "新书风云榜", "本周会员推荐榜"), first.sections.map { it.title })
            assertEquals(listOf("1234", "5678"), first.sections.first().items.map { it.identity.remoteBookId })
            val feature = first.features.single()
            assertEquals("sugoi-2026", feature.id)
            assertEquals(mapOf("view" to "recommend", "feature" to "sugoi-2026"), feature.selectedFilters)
            assertTrue(first.complete)
            assertEquals(1, Phase2SourceGateway.sourceRequestCount())
            assertEquals(0, Phase2SourceGateway.websiteMutationCount())
            val award = controller.loadHome(feature.selectedFilters).getOrThrow()
            assertEquals("这本轻小说真厉害！2026", award.title)
            assertEquals(
                listOf("文库部门 TOP10", "单行本部门 TOP10"),
                award.sections.map { it.title },
            )
            assertEquals(listOf("3988", "2580", "3057", "2930"), award.sections.first().items.map { it.identity.remoteBookId })
            assertEquals(2, Phase2SourceGateway.sourceRequestCount())
            assertEquals(0, Phase2SourceGateway.websiteMutationCount())


            val category = controller.loadHome(
                mapOf("view" to "category", "tag" to "fantasy", "sort" to "2"),
            ).getOrThrow()
            assertEquals("page-2", category.nextCursor)
            assertFalse(category.complete)
            val categorySecond = controller.loadHome(category.selectedFilters, category.nextCursor).getOrThrow()
            assertTrue(categorySecond.complete)
            assertEquals(4, Phase2SourceGateway.sourceRequestCount())
            assertEquals(0, Phase2SourceGateway.websiteMutationCount())
        } finally {
            controller.close()
        }
    }
}
