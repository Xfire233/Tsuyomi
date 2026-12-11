/*
 * SPDX-FileCopyrightText: 2026 Tsuyomi Contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package org.tsuyomi.android

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import java.net.URI
import java.nio.charset.Charset
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.tsuyomi.shared.sourcecontract.SourceChapter
import org.junit.runner.RunWith
import org.tsuyomi.core.network.DirectActionTokenRegistry
import org.tsuyomi.core.network.HostHttpResponse
import org.tsuyomi.core.network.HostHttpTransport
import org.tsuyomi.core.network.HostNetworkGateway
import org.tsuyomi.core.network.HostResponseHeaders
import org.tsuyomi.core.webview.CapturedVerifiedPage
import org.tsuyomi.source.extensionmanager.HxpArchiveVerifier
import org.tsuyomi.source.extensionmanager.InMemoryPublisherKeyStore
import org.tsuyomi.source.extensionmanager.SourceExtensionClient
import org.tsuyomi.source.extensiontestkit.Phase2TestPublisher
import org.tsuyomi.shared.sourcecontract.SourceErrorCode
import org.tsuyomi.shared.sourcecontract.SourceException

@RunWith(AndroidJUnit4::class)
class VerifiedPageRedirectInstrumentedTest {
    @Test
    fun preservesRequestIdentityAndExposesFinalPageToParser() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val fixture = File(context.cacheDir, "wenku8-redirect-${System.nanoTime()}.hxp")
        try {
            context.assets.open("wenku8-fixture.hxp").use { input ->
                fixture.outputStream().use(input::copyTo)
            }
            val packageInfo = HxpArchiveVerifier(
                InMemoryPublisherKeyStore(listOf(Phase2TestPublisher.key)),
            ).verify(fixture)
            val requestUrl =
                "https://www.wenku8.net/modules/article/search.php?searchtype=articlename&searchkey=%CE%C4%D1%A7%C9%D9%C5%AE&page=1"
            val finalPageUrl = "https://www.wenku8.net/modules/article/articleinfo.php?id=1234"
            val detailHtml = context.assets.open("detail.html").bufferedReader().use { it.readText() }

            val results = SourceExtensionClient.open(
                packageInfo,
                Phase2SourceGateway.createVerifiedPage(
                    context = context,
                    packageInfo = packageInfo,
                    snapshot = CapturedVerifiedPage(
                        requestUrl = requestUrl,
                        pageUrl = finalPageUrl,
                        html = detailHtml,
                    ),
                    directActionTokens = DirectActionTokenRegistry(),
                ),
            ).use { client ->
                assertEquals(requestUrl, client.searchRequestUrl("文学少女"))
                client.search("文学少女")
            }

            assertEquals(1, results.size)
            assertEquals("1234", results.single().identity.remoteBookId)
            assertEquals("雾港纪事", results.single().title)
        } finally {
            fixture.delete()
        }
    }

    @Test
    fun authorSearchUsesTheAuthorRequestForVerifiedPageParsing() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val fixture = File(context.cacheDir, "wenku8-author-search-${System.nanoTime()}.hxp")
        try {
            context.assets.open("wenku8-fixture.hxp").use { input ->
                fixture.outputStream().use(input::copyTo)
            }
            val packageInfo = HxpArchiveVerifier(
                InMemoryPublisherKeyStore(listOf(Phase2TestPublisher.key)),
            ).verify(fixture)
            val requestUrl =
                "https://www.wenku8.net/modules/article/search.php?searchtype=author&searchkey=author&page=1"
            val searchHtml = context.assets.open("search.html").bufferedReader().use { it.readText() }

            val results = SourceExtensionClient.open(
                packageInfo,
                Phase2SourceGateway.createVerifiedPage(
                    context = context,
                    packageInfo = packageInfo,
                    snapshot = CapturedVerifiedPage(
                        requestUrl = requestUrl,
                        pageUrl = requestUrl,
                        html = searchHtml,
                    ),
                    directActionTokens = DirectActionTokenRegistry(),
                ),
            ).use { client ->
                assertEquals(requestUrl, client.authorSearchRequestUrl("author"))
                client.authorSearch("author")
            }

            assertEquals(2, results.size)
            assertEquals("1234", results.first().identity.remoteBookId)
        } finally {
            fixture.delete()
        }
    }

    @Test
    fun legacyVerifiedPageStripsEphemeralCloudflareChallengeQueryParameters() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val fixture = File(context.cacheDir, "wenku8-cf-query-${System.nanoTime()}.hxp")
        try {
            context.assets.open("wenku8-fixture.hxp").use { input ->
                fixture.outputStream().use { it.write(input.readBytes()) }
            }
            val packageInfo = HxpArchiveVerifier(
                InMemoryPublisherKeyStore(listOf(Phase2TestPublisher.key)),
            ).verify(fixture)
            val requestUrl = "https://www.wenku8.net/modules/article/search.php?searchtype=author&searchkey=author&page=1"
            val tokenPageUrl = "$requestUrl&__cf_chl_tk=tok123&__cf_chl_rt_tk=tok456"
            val searchHtml = context.assets.open("search.html").bufferedReader().use { it.readText() }

            val results = SourceExtensionClient.open(
                packageInfo,
                Phase2SourceGateway.createVerifiedPage(
                    context = context,
                    packageInfo = packageInfo,
                    snapshot = CapturedVerifiedPage(
                        requestUrl = requestUrl,
                        pageUrl = tokenPageUrl,
                        html = searchHtml,
                    ),
                    directActionTokens = DirectActionTokenRegistry(),
                ),
            ).use { client ->
                client.authorSearch("author")
            }

            assertEquals(2, results.size)
        } finally {
            fixture.delete()
        }
    }

    @Test
    fun verifiedDetailUsesTheExactPausedGetAndSignedParser() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val fixture = File(context.cacheDir, "wenku8-detail-${System.nanoTime()}.hxp")
        try {
            context.assets.open("wenku8-fixture.hxp").use { input ->
                fixture.outputStream().use(input::copyTo)
            }
            val packageInfo = HxpArchiveVerifier(
                InMemoryPublisherKeyStore(listOf(Phase2TestPublisher.key)),
            ).verify(fixture)
            val requestUrl = "https://www.wenku8.net/book/1234.htm"
            val detailHtml = context.assets.open("detail.html").bufferedReader().use { it.readText() }

            val detail = SourceExtensionClient.open(
                packageInfo,
                Phase2SourceGateway.createVerifiedPage(
                    context = context,
                    packageInfo = packageInfo,
                    snapshot = CapturedVerifiedPage(
                        requestUrl = requestUrl,
                        pageUrl = "https://www.wenku8.net/book/1234.htm",
                        html = detailHtml,
                    ),
                    directActionTokens = DirectActionTokenRegistry(),
                ),
            ).use { client ->
                assertEquals(requestUrl, client.detailRequestUrl("1234"))
                client.detail("1234")
            }

            assertEquals("1234", detail.summary.identity.remoteBookId)
            assertEquals("雾港纪事", detail.summary.title)
            assertEquals("2026-02-03", detail.lastUpdatedDate)
        } finally {
            fixture.delete()
        }
    }

    @Test
    fun verifiedChapterUsesTheExactPausedGetAndSignedParser() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val fixture = File(context.cacheDir, "wenku8-chapter-${System.nanoTime()}.hxp")
        try {
            context.assets.open("wenku8-fixture.hxp").use { input ->
                fixture.outputStream().use(input::copyTo)
            }
            val packageInfo = HxpArchiveVerifier(
                InMemoryPublisherKeyStore(listOf(Phase2TestPublisher.key)),
            ).verify(fixture)
            val requestUrl = "https://www.wenku8.net/modules/article/reader.php?aid=1234&cid=10001"
            val chapter = SourceChapter(
                chapterId = "10001",
                title = "第一章 雾中的灯塔",
                url = requestUrl,
            )
            val chapterHtml = context.assets.open("chapter.html").bufferedReader().use { it.readText() }

            val document = SourceExtensionClient.open(
                packageInfo,
                Phase2SourceGateway.createVerifiedPage(
                    context = context,
                    packageInfo = packageInfo,
                    snapshot = CapturedVerifiedPage(
                        requestUrl = requestUrl,
                        pageUrl = requestUrl,
                        html = chapterHtml,
                    ),
                    directActionTokens = DirectActionTokenRegistry(),
                ),
            ).use { client ->
                assertEquals(requestUrl, client.chapterRequestUrl(chapter, "1234"))
                client.chapter(chapter, "1234")
            }

            assertEquals("10001", document.identity.contentId)
            assertEquals("第一章 雾中的灯塔", document.title)
            assertEquals(2, document.blocks.size)
        } finally {
            fixture.delete()
        }
    }

    @Test
    fun unauthenticatedHomeRedirectBecomesTypedLoginRecoveryWithoutLoadingHttp() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val fixture = File(context.cacheDir, "wenku8-home-login-${System.nanoTime()}.hxp")
        try {
            context.assets.open("wenku8-fixture.hxp").use { input ->
                fixture.outputStream().use(input::copyTo)
            }
            val packageInfo = HxpArchiveVerifier(
                InMemoryPublisherKeyStore(listOf(Phase2TestPublisher.key)),
            ).verify(fixture)
            val requests = mutableListOf<URI>()
            val gateway = HostNetworkGateway(HostHttpTransport { request ->
                requests += request.url
                when (request.url.path) {
                    "/index.php" -> HostHttpResponse(
                        status = 302,
                        finalUrl = request.url,
                        headers = HostResponseHeaders.of(
                            "location" to "http://www.wenku8.net/login.php?jumpurl=http%3A%2F%2Fwww.wenku8.net%2Findex.php#discard",
                        ),
                        bytes = byteArrayOf(),
                    )
                    "/login.php" -> HostHttpResponse(
                        status = 200,
                        finalUrl = request.url,
                        headers = HostResponseHeaders.of("content-type" to "text/html; charset=gb18030"),
                        bytes = "<html><body><form action='/login.php'>用户登录</form></body></html>"
                            .toByteArray(Charset.forName("GB18030")),
                    )
                    else -> error("Unexpected request: ${request.url}")
                }
            })

            val failure = SourceExtensionClient.open(packageInfo, gateway).use { client ->
                runCatching { client.home() }.exceptionOrNull()
            }

            assertEquals(SourceErrorCode.SESSION_REQUIRED, (failure as SourceException).code)
            assertEquals(
                listOf(
                    URI("https://www.wenku8.net/index.php"),
                    URI("https://www.wenku8.net/login.php?jumpurl=http%3A%2F%2Fwww.wenku8.net%2Findex.php"),
                ),
                requests,
            )
            assertTrue(requests.all { it.scheme == "https" })
        } finally {
            fixture.delete()
        }
    }
}
