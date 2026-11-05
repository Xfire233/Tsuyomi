/*
 * SPDX-FileCopyrightText: 2026 Tsuyomi Contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package org.tsuyomi.android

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
