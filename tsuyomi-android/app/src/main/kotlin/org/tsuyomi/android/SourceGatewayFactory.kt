/*
 * SPDX-FileCopyrightText: 2026 Tsuyomi Contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package org.tsuyomi.android

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import java.security.KeyStore
import javax.crypto.KeyGenerator
import javax.crypto.Mac
import javax.crypto.SecretKey
import java.net.URI
import java.io.File
import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.Charset
import java.nio.charset.CodingErrorAction
import java.nio.charset.StandardCharsets
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import java.security.MessageDigest
import org.tsuyomi.core.files.QuotaFileStore
import org.tsuyomi.core.files.StorageQuota
import org.tsuyomi.core.files.StorageRoot
import org.tsuyomi.core.files.StorageRoots
import org.tsuyomi.shared.sourcecontract.DecodeMode
import org.tsuyomi.shared.sourcecontract.HttpsOrigin
import org.tsuyomi.shared.sourcecontract.NetworkMethod
import org.tsuyomi.core.network.DirectActionTokenRegistry
import org.tsuyomi.core.network.FileHostNetworkCache
import org.tsuyomi.core.network.HostHttpResponse
import org.tsuyomi.core.network.HostResponseHeaders
import org.tsuyomi.core.network.HostHttpTransport
import org.tsuyomi.core.network.HostHttpRequest
import org.tsuyomi.core.network.HostNativeSingleHandoffTransport
import org.tsuyomi.core.network.HostPublicResourceTransport
import org.tsuyomi.core.network.HostNetworkCache
import org.tsuyomi.core.network.HostNetworkError
import org.tsuyomi.core.network.HostNetworkException
import org.tsuyomi.core.network.HostNetworkGateway
import org.tsuyomi.core.network.SourceNetworkGrant
import org.tsuyomi.core.network.RemoteOperationRedirectPolicy
import org.tsuyomi.core.network.RemoteOperationRequestPolicy
import org.tsuyomi.core.webview.CapturedVerifiedPage
import org.tsuyomi.shared.sourcecontract.SourceCookieMode
import org.tsuyomi.core.security.SourceCredentialPartition
import org.tsuyomi.core.security.VerifiedBrowserSessionStore
import org.tsuyomi.source.extensionmanager.VerifiedHxpPackage
import org.tsuyomi.source.extensionmanager.WENKU8_SOURCE_ID
import org.tsuyomi.source.extensionmanager.HxpRemoteOperationPolicy
import org.tsuyomi.source.extensionmanager.HxpRemoteParameter
import org.tsuyomi.source.extensionmanager.HxpUpdateCheckPolicy
import org.tsuyomi.source.extensionmanager.RemoteOperation
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.job
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

internal object SourceGatewayFactory {
    private val rawCaches = ConcurrentHashMap<File, FileHostNetworkCache>()

    private fun rawCache(context: Context, partition: String): HostNetworkCache {
        return rawCaches.computeIfAbsent(context.cacheDir.canonicalFile) {
            FileHostNetworkCache(
                QuotaFileStore(
                    roots = StorageRoots.from(context),
                    root = StorageRoot.CACHE,
                    namespace = "source-network-cache",
                    quota = StorageQuota(maxBytes = 64L * 1024 * 1024, maxEntries = 512),
                ),
            )
        }.forPartition(partition)
    }

    private class PublicationScope(val application: TsuyomiApplication, val owner: Job) :
        AbstractCoroutineContextElement(Key) {
        companion object Key : CoroutineContext.Key<PublicationScope>
        @Volatile var active = true

        @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
        fun owns(job: Job?): Boolean {
            var candidate = job
            while (candidate != null && candidate !== owner) candidate = candidate.parent
            return active && candidate === owner
        }
    }

    /** Serialize source-owned Room/cache operations with package mutation and background publication. */
    suspend fun <T> withSourcePublication(context: Context, action: suspend () -> T): T {
        val application = context.applicationContext as TsuyomiApplication
        val coroutine = currentCoroutineContext()
        val inherited = coroutine[PublicationScope]
        if (inherited != null && inherited.application === application && inherited.owns(coroutine[Job])) return action()
        return application.extensionMutationMutex.withLock {
            val scope = PublicationScope(application, currentCoroutineContext().job)
            try { withContext(scope) { action() } }
            finally { scope.active = false }
        }
    }

    /** Only the already-on-Main final check and atomic move/put may run in this non-suspending scope. */
    fun <T> withSourceCredentialPublication(context: Context, action: () -> T): T {
        check(android.os.Looper.myLooper() === android.os.Looper.getMainLooper())
        return (context.applicationContext as TsuyomiApplication).sourceCredentials.withExclusiveAccess(action)
    }

    private data class SearchAuthority(val storageVersions: List<Pair<String, String?>>, val credentialAuthority: String)
    private val searchAuthorities = java.util.concurrent.ConcurrentHashMap<String, SearchAuthority>()
    private val searchAuthorityKey: SecretKey by lazy(LazyThreadSafetyMode.SYNCHRONIZED) {
        val alias = "tsuyomi-search-credential-authority-v1"
        val keyStore = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (keyStore.getKey(alias, null) as? SecretKey) ?: KeyGenerator.getInstance(
            KeyProperties.KEY_ALGORITHM_HMAC_SHA256, "AndroidKeyStore",
        ).run {
            init(KeyGenParameterSpec.Builder(alias, KeyProperties.PURPOSE_SIGN or KeyProperties.PURPOSE_VERIFY)
                .setKeySize(256).setDigests(KeyProperties.DIGEST_SHA256).setUserAuthenticationRequired(false).build())
            generateKey()
        }
    }
    fun create(
        context: Context,
        packageInfo: VerifiedHxpPackage,
        transport: HostHttpTransport,
        directActionTokens: DirectActionTokenRegistry,
        cache: HostNetworkCache? = null,
    ): HostNetworkGateway {
        val manifest = packageInfo.manifest
        val grant = networkGrant(packageInfo)
        val browserSessions = VerifiedBrowserSessionStore(context)
        val credentialSnapshots = manifest.capabilities.cookies.origins.mapNotNull { origin ->
            browserSessions.getSnapshot(SourceCredentialPartition(manifest.sourceId.value, origin))
                ?.let { snapshot -> origin to snapshot }
        }
        val verifiedUserAgents = credentialSnapshots.associate { (origin, snapshot) ->
            origin.canonical to snapshot.session.userAgent
        }
        val sourceUserAgent = verifiedUserAgents.values.distinct().singleOrNull()
        fun withCapturedUserAgent(request: HostHttpRequest): HostHttpRequest {
            val userAgent = verifiedUserAgents[request.url.httpsOrigin()] ?: sourceUserAgent
            if (userAgent == null) return request
            return request.copy(headers = request.headers + ("User-Agent" to userAgent))
        }
        val sessionTransport = object : HostHttpTransport, java.io.Closeable {
            override suspend fun execute(request: HostHttpRequest): HostHttpResponse =
                transport.execute(withCapturedUserAgent(request))

            override fun close() { (transport as? java.io.Closeable)?.close() }
        }
        val singleHandoff = (transport as? HostNativeSingleHandoffTransport)?.let { native ->
            HostNativeSingleHandoffTransport { request -> native.executeSingleHandoff(withCapturedUserAgent(request)) }
        }
        val cachePartition = if (credentialSnapshots.isEmpty()) {
            "anonymous"
        } else {
            sha256(
                buildString {
                    credentialSnapshots.sortedBy { it.first.canonical }.forEach { (origin, snapshot) ->
                        append(origin.canonical)
                        append('\u0000')
                        append(snapshot.cachePartitionId)
                        append('\n')
                    }
                }.encodeToByteArray(),
            )
        }
        val gateway = HostNetworkGateway(
            transport = sessionTransport,
            cache = cache ?: rawCache(context, cachePartition),
            directActionTokens = directActionTokens,
            nativeSingleHandoff = singleHandoff,
            nativeCookieAuthorityKey = if (packageInfo.sourcePolicy?.favorites?.writeIdentity != null) searchAuthorityKey else null,
            publicResourceTransport = transport as? HostPublicResourceTransport,
        )
        credentialSnapshots.forEach { (origin, snapshot) ->
            gateway.importSourceCookies(
                grant,
                origin,
                snapshot.session.requestCookies,
                snapshot.session.cookieInfo,
            )
        }
        return gateway
    }

    fun automaticVerifiedGetAllowed(packageInfo: VerifiedHxpPackage): Boolean =
        packageInfo.manifest.sourceId.value != WENKU8_SOURCE_ID

    fun createSessionGateways(
        context: Context,
        packageInfo: VerifiedHxpPackage,
        nativeTransport: HostHttpTransport,
        verifiedGetTransport: HostHttpTransport?,
        directActionTokens: DirectActionTokenRegistry,
    ): Pair<HostNetworkGateway, HostNetworkGateway?> {
        val native = create(context, packageInfo, nativeTransport, directActionTokens)
        val verifiedGet = verifiedGetTransport?.let { transport ->
            create(context, packageInfo, transport, directActionTokens)
        }
        return native to verifiedGet
    }

    fun networkGrant(packageInfo: VerifiedHxpPackage): SourceNetworkGrant {
        val manifest = packageInfo.manifest
        return SourceNetworkGrant(
            sourceId = manifest.sourceId.value,
            extensionVersion = manifest.version.original,
            origins = manifest.capabilities.network.origins,
            cookieMode = if (manifest.capabilities.cookies.sourceScoped) SourceCookieMode.SOURCE_SCOPED else SourceCookieMode.NONE,
            cookieOrigins = manifest.capabilities.cookies.origins,
            legacyHttpRedirectOrigins = manifest.capabilities.webLogin.origins
                .takeIf { manifest.capabilities.webLogin.enabled }
                .orEmpty(),
            maxConcurrentRequests = manifest.capabilities.network.maxConcurrentRequests,
            requestTimeoutMs = manifest.capabilities.network.requestTimeoutMs,
            maxResponseBytes = manifest.capabilities.network.maxResponseBytes,
            remoteReadPolicy = manifest.capabilities.remoteLibrary.policies[RemoteOperation.READ]?.toNetworkPolicy(),
            remoteTargetsPolicy = manifest.capabilities.remoteLibrary.policies[RemoteOperation.TARGETS]?.toNetworkPolicy(),
            remoteAddPolicy = manifest.capabilities.remoteLibrary.policies[RemoteOperation.ADD]?.toNetworkPolicy(),
            remoteRemovePolicy = manifest.capabilities.remoteLibrary.policies[RemoteOperation.REMOVE]?.toNetworkPolicy(),
            remoteMovePolicy = manifest.capabilities.remoteLibrary.policies[RemoteOperation.MOVE]?.toNetworkPolicy(),
            updateCheckPolicy = manifest.capabilities.updateCheck?.policy?.toNetworkPolicy(),
            protectedSurfaces = org.tsuyomi.source.extensionmanager.sourcePolicyProtectedSurfaces(packageInfo.sourcePolicy),
            protectedReadRootReferrers = org.tsuyomi.source.extensionmanager.sourcePolicyProtectedRootReferrers(packageInfo.sourcePolicy),
        )
    }

    private fun HxpRemoteOperationPolicy.toNetworkPolicy(): RemoteOperationRequestPolicy = RemoteOperationRequestPolicy(
        origin = origin,
        method = method,
        path = path,
        fixedParameters = parameters.filterIsInstance<HxpRemoteParameter.Fixed>().associate { it.name to it.value },
        remoteBookIdParameter = parameters.filterIsInstance<HxpRemoteParameter.RemoteBookId>().singleOrNull()?.name,
        targetIdParameter = parameters.filterIsInstance<HxpRemoteParameter.TargetId>().singleOrNull()?.name,
        cursorParameter = parameters.filterIsInstance<HxpRemoteParameter.Cursor>().singleOrNull()?.name,
        referrerPath = referrerPath,
        redirects = redirects.map { redirect ->
            RemoteOperationRedirectPolicy(
                origin = redirect.origin,
                method = redirect.method,
                path = redirect.path,
                fixedParameters = redirect.parameters.associate { it.name to it.value },
                referrerPath = redirect.referrerPath,
            )
        },
    )

    private fun HxpUpdateCheckPolicy.toNetworkPolicy(): RemoteOperationRequestPolicy = RemoteOperationRequestPolicy(
        origin = origin,
        method = NetworkMethod.GET,
        path = path,
        fixedParameters = parameters.filterIsInstance<HxpRemoteParameter.Fixed>().associate { it.name to it.value },
        remoteBookIdParameter = parameters.filterIsInstance<HxpRemoteParameter.RemoteBookId>().singleOrNull()?.name,
        referrerPath = referrerPath,
    )

    fun privatePartition(context: Context, sourceId: String): String = VerifiedBrowserSessionStore(context).privatePartition(sourceId)

    fun restorePrivatePartition(context: Context, sourceId: String, partition: String) = VerifiedBrowserSessionStore(context).restorePrivatePartition(sourceId, partition)

    fun retirePrivatePartition(context: Context, sourceId: String) = VerifiedBrowserSessionStore(context).retirePrivatePartition(sourceId)

    internal data class RetainedSessionOwner(val publisher: String, val owner: String, val origins: Set<HttpsOrigin>)

    fun sessionOwnerSnapshot(context: Context, sourceId: String): String? =
        context.getSharedPreferences("source-session-owners", Context.MODE_PRIVATE).getString(sourceId, null)

    fun restoreSessionOwnerSnapshot(context: Context, sourceId: String, value: String?) {
        // Null removes the key. Use the platform editor because KTX drops the commit result.
        val preferences = context.getSharedPreferences("source-session-owners", Context.MODE_PRIVATE)
        val editor = preferences.edit()
        val committed = editor.putString(sourceId, value).commit()
        check(committed) { "Could not persist the source session owner" }
    }

    fun retainedSessionOrigins(context: Context, sourceId: String): Set<HttpsOrigin> = sessionOwnerSnapshot(context, sourceId)?.let { raw ->
        val values = org.json.JSONObject(raw).getJSONArray("origins")
        (0 until values.length()).mapTo(linkedSetOf()) { HttpsOrigin(values.getString(it)) }
    }.orEmpty()

    internal fun retainedSessionOwner(context: Context, sourceId: String): RetainedSessionOwner? =
        sessionOwnerSnapshot(context, sourceId)?.let { raw ->
            val value = org.json.JSONObject(raw)
            if (value.getString("partition") != privatePartition(context, sourceId)) null else
                RetainedSessionOwner(value.getString("publisher"), value.getString("owner"), retainedSessionOrigins(context, sourceId))
        }

    fun rememberSessionOwner(context: Context, packageInfo: VerifiedHxpPackage) {
        val source = packageInfo.manifest.sourceId.value
        val origins = retainedSessionOrigins(context, source) + packageInfo.manifest.capabilities.cookies.origins
        restoreSessionOwnerSnapshot(context, source, org.json.JSONObject()
            .put("publisher", packageInfo.publisherFingerprint ?: "local-unsigned")
            .put("owner", durableOwner(context, packageInfo)).put("partition", privatePartition(context, source))
            .put("origins", org.json.JSONArray(origins.sortedBy { it.canonical }.map { it.canonical })).toString())
    }

    /** Stable credential custody, independent of the live encrypted-record revision. */
    fun mediaCredentialRevision(context: Context, packageInfo: VerifiedHxpPackage): String {
        val manifest = packageInfo.manifest
        val sessions = VerifiedBrowserSessionStore(context)
        val partitions = manifest.capabilities.cookies.origins.sortedBy { it.canonical }.map { origin ->
            origin.canonical + ":" + (sessions.getSnapshot(SourceCredentialPartition(manifest.sourceId.value, origin))?.cachePartitionId ?: privatePartition(context, manifest.sourceId.value))
        }
        return SourceSearchStore.digest(partitions.ifEmpty { listOf(privatePartition(context, manifest.sourceId.value)) }.joinToString("\u0000"))
    }

    /** Exact pre-cutover key, used only to move bytes proven to belong to this installed session. */
    fun legacyMediaCredentialRevision(context: Context, packageInfo: VerifiedHxpPackage): String {
        if (packageInfo.sourcePolicy != null) return SourceSearchStore.digest(
            "${searchCredentialAuthority(context, packageInfo)}\u0000${credentialStorageRevision(context, packageInfo)}")
        val sessions = VerifiedBrowserSessionStore(context)
        val values = packageInfo.manifest.capabilities.cookies.origins.mapNotNull { origin ->
            sessions.getSnapshot(SourceCredentialPartition(packageInfo.manifest.sourceId.value, origin))?.let { origin.canonical to it.cachePartitionId }
        }
        return if (values.isEmpty()) "anonymous" else SourceSearchStore.digest(values.sortedBy { it.first }
            .joinToString("\n") { (origin, partition) -> "$origin\u0000$partition" })
    }

    /** Persistence only: this value never admits a request or revives a retired live lease. */
    fun durableOwner(context: Context, packageInfo: VerifiedHxpPackage, provenAccountId: String? = null): String {
        val publisher = packageInfo.publisherFingerprint ?: "local-unsigned"
        val sessions = VerifiedBrowserSessionStore(context)
        val accounts = packageInfo.manifest.capabilities.cookies.origins.mapNotNull { origin ->
            sessions.durableAccount(SourceCredentialPartition(packageInfo.manifest.sourceId.value, origin), publisher)
        }.distinct()
        val account = provenAccountId ?: accounts.singleOrNull()
        return SourceSearchStore.digest("source-owner-v1\u0000${packageInfo.manifest.sourceId.value}\u0000$publisher\u0000" +
            (account?.let { "account:$it" } ?: "private:${privatePartition(context, packageInfo.manifest.sourceId.value)}"))
    }

    fun observeDurableAccount(context: Context, packageInfo: VerifiedHxpPackage, accountId: String) {
        val sessions = VerifiedBrowserSessionStore(context)
        val publisher = packageInfo.publisherFingerprint ?: "local-unsigned"
        val source = packageInfo.manifest.sourceId.value
        var wasPrivate = true
        var accountChanged = false
        for (origin in packageInfo.manifest.capabilities.cookies.origins) {
            sessions.durableAccount(SourceCredentialPartition(source, origin), publisher)?.let { previous ->
                wasPrivate = false
                if (previous != accountId) accountChanged = true
            }
        }
        val previousOwner = if (wasPrivate) durableOwner(context, packageInfo) else null
        packageInfo.manifest.capabilities.cookies.origins.forEach { origin ->
            sessions.observeDurableAccount(SourceCredentialPartition(packageInfo.manifest.sourceId.value, origin), publisher, accountId)
        }
        if (previousOwner != null) {
            val owner = durableOwner(context, packageInfo, accountId)
            NormalizedSourceStore(context).bindAuthority(owner, previousOwner)
            NormalizedSourceStore(context).migrateForumOwner(source, owner, previousOwner = previousOwner)
            org.tsuyomi.core.media.api.CoverRepositoryFactory.migrateOwnedBytes(context, source, "", "", owner, previousOwner)
        }
        if (wasPrivate || accountChanged) rememberSessionOwner(context, packageInfo)
    }

    /** Live opaque change detection, not credential authentication; no cookie values or UA. */
    fun credentialStorageRevision(context: Context, packageInfo: VerifiedHxpPackage): String {
        val sessions = VerifiedBrowserSessionStore(context)
        return packageInfo.manifest.capabilities.cookies.origins.sortedBy { it.canonical }.joinToString("|") { origin ->
            origin.canonical + ":" + (sessions.recordRevision(SourceCredentialPartition(packageInfo.manifest.sourceId.value, origin)) ?: "missing")
        }.ifEmpty { "missing" }
    }

    /** Search authority binds actual stored session values; it is not the legacy cookie-name partition. */
    fun searchCredentialAuthority(context: Context, packageInfo: VerifiedHxpPackage): String {
        val sourceId = packageInfo.manifest.sourceId.value
        val sessions = VerifiedBrowserSessionStore(context)
        val origins = packageInfo.manifest.capabilities.cookies.origins.sortedBy { it.canonical }
        val currentVersions = origins.map { origin ->
            origin.canonical to sessions.recordRevision(SourceCredentialPartition(sourceId, origin))
        }
        searchAuthorities[sourceId]?.takeIf { it.storageVersions == currentVersions }?.let { return it.credentialAuthority }
        val snapshots = origins.map { origin ->
            origin.canonical to sessions.getSnapshot(SourceCredentialPartition(sourceId, origin))
        }
        if (snapshots.all { it.second == null }) {
            searchAuthorities.remove(sourceId)
            return "anonymous"
        }
        // A writer may replace a record after the probe. Key only by the bytes actually authenticated.
        val versions = snapshots.map { (origin, snapshot) -> origin to snapshot?.storageRevision }
        val mac = Mac.getInstance("HmacSHA256").apply { init(searchAuthorityKey) }
        fun field(value: String) {
            val bytes = value.encodeToByteArray()
            for (shift in 24 downTo 0 step 8) mac.update((bytes.size ushr shift).toByte())
            mac.update(bytes)
        }
        field("tsuyomi-search-credential-authority-v1")
        field(sourceId)
        snapshots.forEach { (origin, snapshot) ->
            if (snapshot != null) {
                field(origin); field(snapshot.session.requestCookies); field(snapshot.session.userAgent)
            }
        }
        val authority = mac.doFinal().joinToString("") { "%02x".format(it.toInt() and 0xff) }
        searchAuthorities[sourceId] = SearchAuthority(versions, authority)
        return authority
    }

    fun createVerifiedPage(
        context: Context,
        packageInfo: VerifiedHxpPackage,
        snapshot: CapturedVerifiedPage,
        directActionTokens: DirectActionTokenRegistry,
    ): HostNetworkGateway {
        val requestUrl = runCatching { URI(snapshot.requestUrl).withoutFragment() }
            .getOrElse { throw HostNetworkException(HostNetworkError.INVALID_REQUEST) }
        val pageUrl = runCatching { URI(snapshot.pageUrl).withoutFragment() }
            .getOrElse { throw HostNetworkException(HostNetworkError.INVALID_REQUEST) }
        val transportState = AtomicInteger(0)
        val transport = HostHttpTransport { request ->
            if (request.method != org.tsuyomi.shared.sourcecontract.NetworkMethod.GET) {
                throw HostNetworkException(HostNetworkError.INVALID_REQUEST)
            }
            val currentUrl = request.url.withoutFragment()
            if (requestUrl != pageUrl && currentUrl == requestUrl && transportState.compareAndSet(0, 1)) {
                return@HostHttpTransport HostHttpResponse(
                    status = 302,
                    finalUrl = requestUrl,
                    headers = HostResponseHeaders.of("location" to pageUrl.toString()),
                    bytes = ByteArray(0),
                )
            }
            val expectedState = if (requestUrl == pageUrl) 0 else 1
            if (currentUrl != pageUrl || !transportState.compareAndSet(expectedState, 2)) {
                throw HostNetworkException(HostNetworkError.INVALID_REQUEST)
            }
            val (charset, contentTypeCharset) = request.decode.snapshotCharset()
            val bytes = snapshot.html.encodeStrict(charset)
            if (bytes.size > request.maxResponseBytes) {
                throw HostNetworkException(HostNetworkError.RESPONSE_LIMIT)
            }
            HostHttpResponse(
                status = 200,
                finalUrl = pageUrl,
                headers = HostResponseHeaders.of("content-type" to "text/html; charset=$contentTypeCharset"),
                bytes = bytes,
            )
        }
        return create(
            context = context,
            packageInfo = packageInfo,
            transport = transport,
            directActionTokens = directActionTokens,
        )
    }

    private fun URI.httpsOrigin(): String = buildString {
        append("https://")
        append(host.lowercase())
        if (port in 1..65535 && port != 443) append(":$port")
    }

    private fun URI.withoutFragment(): URI = if (rawFragment == null) this else URI(toASCIIString().substringBefore('#'))

    private fun DecodeMode.snapshotCharset(): Pair<Charset, String> = when (this) {
        DecodeMode.AUTO, DecodeMode.UTF8 -> StandardCharsets.UTF_8 to "utf-8"
        DecodeMode.GB18030 -> Charset.forName("GB18030") to "gb18030"
        DecodeMode.BIG5_HKSCS -> Charset.forName("Big5-HKSCS") to "big5-hkscs"
    }

    private fun String.encodeStrict(charset: Charset): ByteArray = try {
        val encoded: ByteBuffer = charset.newEncoder()
            .onMalformedInput(CodingErrorAction.REPORT)
            .onUnmappableCharacter(CodingErrorAction.REPORT)
            .encode(java.nio.CharBuffer.wrap(this))
        ByteArray(encoded.remaining()).also(encoded::get)
    } catch (_: CharacterCodingException) {
        throw HostNetworkException(HostNetworkError.DECODE)
    }

    private fun sha256(bytes: ByteArray): String = MessageDigest.getInstance("SHA-256")
        .digest(bytes)
        .joinToString(separator = "") { byte -> "%02x".format(byte) }
}
