/*
 * SPDX-FileCopyrightText: 2026 Tsuyomi Contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package org.tsuyomi.android

import android.content.Context
import android.provider.Settings
import android.webkit.WebSettings
import java.net.URI
import java.nio.charset.Charset
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import org.tsuyomi.core.network.HostResponseHeaders
import org.tsuyomi.core.network.HostHttpResponse
import org.tsuyomi.core.network.HostHttpTransport
import org.tsuyomi.core.network.HostHttpRequest
import org.tsuyomi.core.network.HostNativeSingleHandoffTransport
import org.tsuyomi.core.network.HostPublicResourceTransport
import org.tsuyomi.core.network.DirectActionTokenRegistry
import org.tsuyomi.core.network.HostNetworkGateway
import org.tsuyomi.core.network.HostNetworkError
import org.tsuyomi.core.network.HostNetworkException
import org.tsuyomi.core.network.OkHttpHostHttpTransport
import org.tsuyomi.shared.sourcecontract.NetworkMethod
import org.tsuyomi.core.webview.CapturedVerifiedPage
import org.tsuyomi.source.extensionmanager.VerifiedHxpPackage

/** Debug acceptance is deterministic: signed extension code parses sanitized fixture transport. */
internal object Phase2SourceGateway {
    private val sourceRequests = AtomicInteger()
    private val searchRequests = AtomicInteger()
    private val homeRequests = AtomicInteger()
    private val detailRequests = AtomicInteger()
    private val directoryRequests = AtomicInteger()
    private val chapterRequestsById = ConcurrentHashMap<String, AtomicInteger>()
    private val liveTransportRequests = AtomicInteger()
    private val remoteLibraryReads = AtomicInteger()
    private val requireNextHomeVerification = AtomicBoolean()
    private val requireNextDetailVerification = AtomicBoolean()
    private val requireNextChapterVerification = AtomicBoolean()
    private val websiteMutations = AtomicInteger()
    private val appendedUpdateDirectory = AtomicBoolean()
    private val shortUpdateBaselineDirectory = AtomicBoolean()
    private val credentialCoverFixture = AtomicReference<ByteArray?>()
    private val beforeCredentialCoverResponse = AtomicReference<(suspend () -> Unit)?>()
    private val acceptedCredentialCovers = AtomicInteger()

    /** Only the opt-in synthetic POST fixture is recorded; never stores credential headers. */
    data class SyntheticPostSearchRequest(val sourceId: String, val url: String, val method: NetworkMethod, val body: String?)
    private val syntheticPostSearchRequests = CopyOnWriteArrayList<SyntheticPostSearchRequest>()
    fun syntheticPostSearchRequests(): List<SyntheticPostSearchRequest> = syntheticPostSearchRequests.toList()

    fun useCredentialCoverFixture(png: ByteArray, beforeResponse: (suspend () -> Unit)? = null) {
        acceptedCredentialCovers.set(0)
        beforeCredentialCoverResponse.set(beforeResponse)
        credentialCoverFixture.set(png)
    }

    fun clearCredentialCoverFixture() {
        credentialCoverFixture.set(null)
        beforeCredentialCoverResponse.set(null)
    }
    fun acceptedCredentialCoverCount(): Int = acceptedCredentialCovers.get()

    fun resetOperationCounts() {
        sourceRequests.set(0)
        searchRequests.set(0)
        homeRequests.set(0)
        detailRequests.set(0)
        directoryRequests.set(0)
        chapterRequestsById.clear()
        liveTransportRequests.set(0)
        remoteLibraryReads.set(0)
        requireNextHomeVerification.set(false)
        requireNextDetailVerification.set(false)
        requireNextChapterVerification.set(false)
        websiteMutations.set(0)
        appendedUpdateDirectory.set(false)
        shortUpdateBaselineDirectory.set(false)
        syntheticPostSearchRequests.clear()
    }

    fun remoteLibraryReadCount(): Int = remoteLibraryReads.get()


    fun sourceRequestCount(): Int = sourceRequests.get()
    fun searchRequestCount(): Int = searchRequests.get()
    fun homeRequestCount(): Int = homeRequests.get()
    fun detailRequestCount(): Int = detailRequests.get()
    fun directoryRequestCount(): Int = directoryRequests.get()
    fun chapterRequestCount(): Int = chapterRequestsById.values.sumOf { it.get() }
    fun chapterRequestCount(chapterId: String): Int = chapterRequestsById[chapterId]?.get() ?: 0
    fun liveTransportRequestCount(): Int = liveTransportRequests.get()
    fun websiteMutationCount(): Int = websiteMutations.get()
    /** Test-only mode remains active through Detail and Reader until reset in the fixture teardown. */
    fun useAppendedUpdateDirectory() {
        shortUpdateBaselineDirectory.set(false)
        appendedUpdateDirectory.set(true)
    }

    /** Supplies one trusted chapter before [useAppendedUpdateDirectory] exercises an exact two-chapter delta. */
    fun useShortUpdateBaselineDirectory() {
        appendedUpdateDirectory.set(false)
        shortUpdateBaselineDirectory.set(true)
    }

    fun requireVerificationForNextHomeRequest() {
        requireNextHomeVerification.set(true)
    }

    fun requireVerificationForNextDetailRequest() {
        requireNextDetailVerification.set(true)
    }

    fun requireVerificationForNextChapterRequest() {
        requireNextChapterVerification.set(true)
    }

    fun preparePriorFailedSearchForLiveContinuation(context: Context, expectedUrl: String) {
        require(URI(expectedUrl).let { uri ->
            uri.scheme.equals("https", ignoreCase = true) && uri.host == "www.wenku8.net" &&
                uri.path == "/modules/article/search.php"
        })
        liveTransportMarker(context).writeText("enabled")
        priorFailedSearchMarker(context).writeText(expectedUrl)
    }

    fun clearLiveValidationMode(context: Context) {
        liveTransportMarker(context).delete()
        priorFailedSearchMarker(context).delete()
    }

    fun create(
        context: Context,
        packageInfo: VerifiedHxpPackage,
        directActionTokens: DirectActionTokenRegistry,
    ): HostNetworkGateway = SourceGatewayFactory.create(context, packageInfo, nativeTransport(context, packageInfo), directActionTokens)

    fun nativeTransport(context: Context, packageInfo: VerifiedHxpPackage): HostHttpTransport {
        val liveTransport = OkHttpHostHttpTransport()
        val transport = HostHttpTransport { request ->
            sourceRequests.incrementAndGet()
            if (request.url.path == "/modules/article/search.php") searchRequests.incrementAndGet()
            val syntheticPostSearch = packageInfo.manifest.sourceId.value.startsWith("org.tsuyomi.test.wenku8.search") &&
                request.url.path == "/modules/article/search.php" && request.url.rawQuery == "fixture=read-only-post"
            if (syntheticPostSearch) syntheticPostSearchRequests += SyntheticPostSearchRequest(
                packageInfo.manifest.sourceId.value, request.url.toString(), request.method, request.body?.toString(Charsets.UTF_8),
            )
            if (
                request.url.path in setOf("/index.php", "/modules/article/toplist.php", "/modules/article/tags.php") ||
                request.url.path.startsWith("/zt/sugoi/")
            ) homeRequests.incrementAndGet()
            if (request.url.path.startsWith("/book/")) detailRequests.incrementAndGet()
            if (
                request.url.path.endsWith("/index.htm") ||
                request.url.path == "/modules/article/reader.php" &&
                !request.url.rawQuery.orEmpty().contains("cid=")
            ) {
                directoryRequests.incrementAndGet()
            }
            val chapterId = if (request.url.path == "/modules/article/reader.php") {
                request.url.rawQuery.orEmpty().split('&').firstOrNull { it.startsWith("cid=") }?.removePrefix("cid=")
            } else null
            val chapterRequest = chapterId != null
            if (chapterId != null) chapterRequestsById.computeIfAbsent(chapterId) { AtomicInteger() }.incrementAndGet()
            val priorFailedSearch = priorFailedSearchMarker(context).takeIf { it.isFile }
            if (priorFailedSearch != null) {
                if (request.method != NetworkMethod.GET || priorFailedSearch.readText() != request.url.toString()) {
                    throw HostNetworkException(HostNetworkError.INVALID_REQUEST)
                }
                check(priorFailedSearch.delete()) { "Prior failed search continuation was already consumed" }
                return@HostHttpTransport fixtureResponse(context, request.url, "login.html")
            }
            if (liveTransportMarker(context).isFile) {
                liveTransportRequests.incrementAndGet()
                return@HostHttpTransport if (request.nativeAcceptance != null) liveTransport.executeSingleHandoff(request)
                    else liveTransport.execute(request)
            }
            val coverBytes = credentialCoverFixture.get()
            if (coverBytes != null && request.url.path == "/files/article/image/12/1234/1234s.jpg") {
                // The signed fixture's CDN has no cookie grant; authenticate only at the declared source origin.
                if (request.url.host != "www.wenku8.net") {
                    return@HostHttpTransport HostHttpResponse(
                        status = 302,
                        finalUrl = request.url,
                        headers = HostResponseHeaders.of("location" to "https://www.wenku8.net${request.url.path}"),
                        bytes = byteArrayOf(),
                    )
                }
                val accepted = request.headers["cookie"].orEmpty().contains("fixture_session=accepted")
                if (accepted) acceptedCredentialCovers.incrementAndGet()
                beforeCredentialCoverResponse.get()?.invoke()
                return@HostHttpTransport HostHttpResponse(
                    status = if (accepted) 200 else 401,
                    finalUrl = request.url,
                    headers = HostResponseHeaders.of("content-type" to "image/png"),
                    bytes = if (accepted) coverBytes else byteArrayOf(),
                )
            }
            when {
                request.url.path == "/modules/article/addbookcase.php" -> websiteMutations.incrementAndGet()
                request.url.path == "/modules/article/bookcase.php" && request.method == NetworkMethod.POST ->
                    websiteMutations.incrementAndGet()
                request.url.path == "/modules/article/bookcase.php" -> remoteLibraryReads.incrementAndGet()
            }
            if (Settings.Global.getInt(context.contentResolver, Settings.Global.AIRPLANE_MODE_ON, 0) == 1) {
                throw HostNetworkException(HostNetworkError.OFFLINE)
            }
            if (
                request.url.path == "/index.php" &&
                requireNextHomeVerification.compareAndSet(true, false)
            ) {
                return@HostHttpTransport fixtureResponse(context, request.url, "challenge.html")
            }
            if (
                request.url.path.startsWith("/book/") &&
                requireNextDetailVerification.compareAndSet(true, false)
            ) {
                return@HostHttpTransport fixtureResponse(context, request.url, "challenge.html")
            }
            if (chapterRequest && requireNextChapterVerification.compareAndSet(true, false)) {
                return@HostHttpTransport fixtureResponse(context, request.url, "challenge.html")
            }
            val appendedDirectoryRequest = request.method == NetworkMethod.GET &&
                request.url.toString() == APPENDED_DIRECTORY_URL
            val appendedChapterRequest = request.method == NetworkMethod.GET &&
                request.url.toString() == APPENDED_CHAPTER_URL
            val shortBaselineDirectoryRequest = request.method == NetworkMethod.GET &&
                request.url.toString() == APPENDED_DIRECTORY_URL
            val fixture = when {
                syntheticPostSearch -> if (request.method == NetworkMethod.POST &&
                    request.headers["cookie"].orEmpty().contains("fixture_session=accepted")) "search.html" else "challenge.html"
                request.url.path == "/modules/article/addbookcase.php" -> "remote-add-applied.html"
                request.url.path == "/modules/article/bookcase.php" && request.method == NetworkMethod.POST ->
                    "remote-add-applied.html"
                request.url.path == "/modules/article/bookcase.php" &&
                    request.url.rawQuery.orEmpty().contains("cursor=page-2") ->
                    "remote-library-page-2.html"
                request.url.path == "/modules/article/bookcase.php" -> "remote-library-page-1.html"
                request.method == NetworkMethod.GET && request.url.path == "/modules/article/search.php" &&
                    request.url.rawQuery.orEmpty().split('&').contains("searchkey=fixture-login-session") ->
                    if (request.headers["cookie"].orEmpty().contains("fixture_session=accepted")) "search.html" else "login.html"
                request.url.rawQuery.orEmpty().contains("searchkey=login") -> "login.html"
                request.url.rawQuery.orEmpty().contains("searchkey=challenge") &&
                    (request.headers["cookie"].isNullOrBlank() ||
                        if (SourceGatewayFactory.replayCapturedUserAgentOnNativeTransport(packageInfo)) {
                            request.headers["User-Agent"] != WebSettings.getDefaultUserAgent(context)
                        } else {
                            request.headers["User-Agent"] != null
                        }) -> "challenge.html"
                request.url.path == "/index.php" -> "home-index.html"
                request.url.path == "/zt/sugoi/2026.php" -> "home-sugoi-2026.html"
                request.url.path in setOf("/modules/article/toplist.php", "/modules/article/tags.php") -> "home.html"
                request.url.path.contains("search.php") &&
                    request.url.rawQuery.orEmpty().split('&').contains("searchtype=author") -> "search-author.html"
                request.url.path.contains("search.php") -> "search.html"
                request.url.path == "/modules/article/articleinfo.php" -> "detail.html"
                appendedChapterRequest && appendedUpdateDirectory.get() -> "update-chapter-appended.html"
                request.url.path == "/modules/article/reader.php" &&
                    request.url.rawQuery.orEmpty().split('&').any { it == "cid=10002" } -> "chapter-2.html"
                request.url.path == "/modules/article/reader.php" &&
                    request.url.rawQuery.orEmpty().contains("cid=") -> "chapter.html"
                appendedDirectoryRequest && appendedUpdateDirectory.get() -> "update-directory-appended.html"
                shortBaselineDirectoryRequest && shortUpdateBaselineDirectory.get() -> "update-directory-first-chapter.html"
                request.url.path == "/modules/article/reader.php" &&
                    request.url.rawQuery.orEmpty().split('&').none { it.startsWith("cid=") } -> "directory.html"
                request.url.path.startsWith("/book/") -> "detail.html"
                request.url.path.endsWith("/index.htm") -> "directory.html"
                else -> "chapter.html"
            }
            fixtureResponse(context, request.url, fixture)
        }
        return object : HostHttpTransport, HostNativeSingleHandoffTransport, HostPublicResourceTransport {
            override suspend fun execute(request: HostHttpRequest): HostHttpResponse = transport.execute(request)
            override suspend fun executeSingleHandoff(request: HostHttpRequest): HostHttpResponse {
                if (!liveTransportMarker(context).isFile) requireNotNull(request.nativeAcceptance).invoke()
                return transport.execute(request)
            }
            override suspend fun executePublicResource(request: HostHttpRequest): HostHttpResponse {
                require(request.method == NetworkMethod.GET && request.body == null && request.referrer == null &&
                    request.headers.keys.all { it.equals("Accept", ignoreCase = true) })
                return if (liveTransportMarker(context).isFile) liveTransport.executePublicResource(request)
                    else transport.execute(request)
            }
        }
    }

    fun createSession(
        context: Context,
        packageInfo: VerifiedHxpPackage,
        directActionTokens: DirectActionTokenRegistry,
    ): Pair<HostNetworkGateway, HostNetworkGateway?> = create(context, packageInfo, directActionTokens) to null

    fun createVerifiedPage(
        context: Context,
        packageInfo: VerifiedHxpPackage,
        snapshot: CapturedVerifiedPage,
        directActionTokens: DirectActionTokenRegistry,
    ): HostNetworkGateway = SourceGatewayFactory.createVerifiedPage(
        context = context,
        packageInfo = packageInfo,
        snapshot = snapshot,
        directActionTokens = directActionTokens,
    )

    private fun fixtureResponse(context: Context, url: URI, fixture: String): HostHttpResponse {
        val text = context.assets.open(fixture).bufferedReader().use { it.readText() }
        return HostHttpResponse(
            status = 200,
            finalUrl = url,
            headers = org.tsuyomi.core.network.HostResponseHeaders.of("content-type" to "text/html; charset=gb18030"),
            bytes = text.toByteArray(Charset.forName("GB18030")),
        )
    }

    private fun liveTransportMarker(context: Context) =
        context.noBackupFilesDir.resolve(LIVE_TRANSPORT_MARKER)

    private fun priorFailedSearchMarker(context: Context) =
        context.noBackupFilesDir.resolve(PRIOR_FAILED_SEARCH_MARKER)

    private const val LIVE_TRANSPORT_MARKER = "live-wenku8-transport.enabled"
    private const val PRIOR_FAILED_SEARCH_MARKER = "live-wenku8-prior-search.url"
    private const val APPENDED_DIRECTORY_URL = "https://www.wenku8.net/modules/article/reader.php?aid=1234"
    private const val APPENDED_CHAPTER_URL = "https://www.wenku8.net/modules/article/reader.php?aid=1234&cid=10003"
}
