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
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import java.security.MessageDigest
import org.tsuyomi.core.files.QuotaFileStore
import org.tsuyomi.core.files.StorageQuota
import org.tsuyomi.core.files.StorageRoot
import org.tsuyomi.core.files.StorageRoots
import org.tsuyomi.shared.sourcecontract.HttpsOrigin
import org.tsuyomi.shared.sourcecontract.NetworkMethod
import org.tsuyomi.core.network.DirectActionTokenRegistry
import org.tsuyomi.core.network.FileHostNetworkCache
import org.tsuyomi.core.network.HostBrowserTextResponse
import org.tsuyomi.core.network.HostHttpResponse
import org.tsuyomi.core.network.HostResponseHeaders
import org.tsuyomi.core.network.HostHttpTransport
import org.tsuyomi.core.network.HostSourceTransport
import org.tsuyomi.core.network.HostTransportResponse
import org.tsuyomi.core.network.HostHttpRequest
import org.tsuyomi.core.network.HostNativeSingleHandoffTransport
import org.tsuyomi.core.network.HostPublicResourceTransport
import org.tsuyomi.core.network.HostNetworkCache
import org.tsuyomi.core.network.HostNetworkError
import org.tsuyomi.core.network.HostNetworkCacheKey
import org.tsuyomi.core.network.HostNetworkException
import org.tsuyomi.core.network.HostNetworkGateway
import org.tsuyomi.core.network.SourceNetworkGrant
import org.tsuyomi.core.network.RemoteOperationRedirectPolicy
import org.tsuyomi.core.network.RemoteOperationRequestPolicy
import org.tsuyomi.core.webview.CapturedVerifiedPage
import org.tsuyomi.core.webview.ControlledWebLoginSession
import org.tsuyomi.core.webview.stripCloudflareChallengeQuery
import org.tsuyomi.shared.sourcecontract.SourceCookieMode
import org.tsuyomi.core.security.CredentialStorageError
import org.tsuyomi.core.security.CredentialStorageException
import org.tsuyomi.core.security.SourceCredentialHandoverBinding
import org.tsuyomi.core.security.SourceCredentialHandoverKind
import org.tsuyomi.core.security.SourceCredentialHandoverState
import org.tsuyomi.core.security.SourceCredentialStore
import org.tsuyomi.core.security.SourceCredentialPartition
import org.tsuyomi.core.security.VerifiedBrowserSessionSnapshot
import org.tsuyomi.core.security.VerifiedBrowserSessionStore
import org.tsuyomi.source.extensionmanager.VerifiedHxpPackage
import org.tsuyomi.source.extensionmanager.WENKU8_SOURCE_ID
import org.tsuyomi.source.extensionmanager.HxpRemoteOperationPolicy
import org.tsuyomi.source.extensionmanager.SourceExtensionClient
import org.tsuyomi.source.extensionmanager.SourceProjectionException
import org.tsuyomi.source.extensionmanager.SourceReadLease
import org.tsuyomi.source.extensionmanager.installedRemoteCapabilityFingerprint
import org.tsuyomi.shared.sourcecontract.SourceNetworkResponse
import org.tsuyomi.shared.sourcecontract.SourceException
import org.tsuyomi.source.extensionmanager.HxpRemoteParameter
import org.tsuyomi.source.extensionmanager.HxpUpdateCheckPolicy
import org.tsuyomi.source.extensionmanager.RemoteOperation
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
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
        return withContext(Dispatchers.IO) {
            application.extensionMutationMutex.withLock {
                val scope = PublicationScope(application, currentCoroutineContext().job)
                try { withContext(scope) { action() } }
                finally { scope.active = false }
            }
        }
    }

    /** Only the already-on-Main final check and atomic move/put may run in this non-suspending scope. */
    fun <T> withSourceCredentialPublication(context: Context, action: () -> T): T {
        check(android.os.Looper.myLooper() === android.os.Looper.getMainLooper())
        return (context.applicationContext as TsuyomiApplication).sourceCredentials.withExclusiveAccess(action)
    }

    private data class BindingMemoKey(
        val sourceId: String,
        val packageSha256: String,
        val grantFingerprint: String,
        val publisherFingerprint: String?,
    )

    private data class AuthorityMemoKey(
        val storeIdentity: Int,
        val sourceId: String,
        val packageSha256: String,
        val grantFingerprint: String,
        val publisherFingerprint: String?,
        val handoverGeneration: String,
        val stableUid: String?,
        val privatePartition: String?,
        val handoverRevision: Long,
        val mutationEpoch: Long,
    )

    private class AuthorityMemoEntry(
        val ownerState: SourceCredentialHandoverState,
        @Volatile var durableOwnerDefault: String? = null,
        @Volatile var credentialStorageRevision: String? = null,
        @Volatile var mirrorAlignmentResolved: Boolean = false,
        @Volatile var mirrorAlignment: String? = null,
        @Volatile var searchCredentialAuthority: String? = null,
    )

    private val bindingMemos = ConcurrentHashMap<BindingMemoKey, SourceCredentialHandoverBinding>()
    private val authorityMemos = ConcurrentHashMap<AuthorityMemoKey, AuthorityMemoEntry>()

    private fun appStoreOrNull(context: Context): SourceCredentialStore? =
        (context.applicationContext as? TsuyomiApplication)?.sourceCredentials

    private fun memoKey(
        store: SourceCredentialStore,
        packageInfo: VerifiedHxpPackage,
        state: SourceCredentialHandoverState,
    ): AuthorityMemoKey =
        AuthorityMemoKey(
            storeIdentity = System.identityHashCode(store),
            sourceId = packageInfo.manifest.sourceId.value,
            packageSha256 = packageInfo.packageSha256,
            grantFingerprint = packageInfo.effectiveGrantFingerprint.orEmpty(),
            publisherFingerprint = packageInfo.publisherFingerprint,
            handoverGeneration = state.generation,
            stableUid = state.stableUid,
            privatePartition = state.privatePartition,
            handoverRevision = store.handoverChanges.value,
            mutationEpoch = store.mutationEpoch,
        )

    private fun memoEntry(
        context: Context,
        packageInfo: VerifiedHxpPackage,
        store: SourceCredentialStore,
    ): Pair<AuthorityMemoKey, AuthorityMemoEntry> {
        val state = store.handoverState(packageInfo.manifest.sourceId.value)
        if (state.kind != SourceCredentialHandoverKind.READY ||
            (state.binding != null && state.binding != handoverBinding(packageInfo)))
            throw CredentialStorageException(CredentialStorageError.UNAVAILABLE)
        val key = memoKey(store, packageInfo, state)
        authorityMemos[key]?.let { return key to it }
        val created = AuthorityMemoEntry(state)
        if (store.handoverChanges.value == key.handoverRevision && store.mutationEpoch == key.mutationEpoch) {
            if (authorityMemos.size >= 32) authorityMemos.clear()
            authorityMemos.putIfAbsent(key, created)
        }
        return key to (authorityMemos[key] ?: created)
    }

    fun handoverBinding(packageInfo: VerifiedHxpPackage): SourceCredentialHandoverBinding {
        val key = BindingMemoKey(
            sourceId = packageInfo.manifest.sourceId.value,
            packageSha256 = packageInfo.packageSha256,
            grantFingerprint = packageInfo.effectiveGrantFingerprint.orEmpty(),
            publisherFingerprint = packageInfo.publisherFingerprint,
        )
        bindingMemos[key]?.let { return it }
        val publisher = packageInfo.publisherFingerprint ?: "local-unsigned"
        val authorization = installedRemoteCapabilityFingerprint(packageInfo)
        return SourceCredentialHandoverBinding(
            packageInfo.manifest.sourceId.value,
            publisher,
            packageInfo.packageSha256,
            authorization,
            packageInfo.manifest.capabilities.cookies.origins.mapTo(linkedSetOf()) { it.canonical },
        ).also {
            if (bindingMemos.size >= 32) bindingMemos.clear()
            bindingMemos.putIfAbsent(key, it)
        }
    }

    fun requiresStableHandoverUid(packageInfo: VerifiedHxpPackage): Boolean =
        SourceExtensionClient.canVerifyHandoverUid(packageInfo)

    private fun credentials(context: Context): SourceCredentialStore =
        (context.applicationContext as? TsuyomiApplication)?.sourceCredentials ?: SourceCredentialStore(context)

    private fun ownerState(context: Context, packageInfo: VerifiedHxpPackage): SourceCredentialHandoverState {
        val appStore = appStoreOrNull(context)
        if (appStore != null) return memoEntry(context, packageInfo, appStore).second.ownerState
        val state = credentials(context).handoverState(packageInfo.manifest.sourceId.value)
        if (state.kind != SourceCredentialHandoverKind.READY ||
            (state.binding != null && state.binding != handoverBinding(packageInfo)))
            throw CredentialStorageException(CredentialStorageError.UNAVAILABLE)
        return state
    }

    fun canUseOwner(context: Context, packageInfo: VerifiedHxpPackage): Boolean = ownerGeneration(context, packageInfo) != null

    fun ownerGeneration(context: Context, packageInfo: VerifiedHxpPackage): String? = try {
        ownerState(context, packageInfo).generation
    } catch (_: CredentialStorageException) { null }

    /** Legacy navigation never had a persisted fence; journaled navigation must carry this generation. */
    fun savedNavigationGeneration(context: Context, packageInfo: VerifiedHxpPackage): String? = try {
        ownerState(context, packageInfo).let { state -> state.generation.takeIf { state.binding != null } }
    } catch (_: CredentialStorageException) { null }

    /** A new interactive login changes alignment, while compatible rebind/renewal preserves it. */
    fun mirrorAlignment(context: Context, packageInfo: VerifiedHxpPackage): String? {
        val appStore = appStoreOrNull(context)
        if (appStore != null) {
            val (key, entry) = memoEntry(context, packageInfo, appStore)
            if (entry.mirrorAlignmentResolved) return entry.mirrorAlignment
            val resolved = mirrorAlignment(entry.ownerState)
            if (appStore.handoverChanges.value == key.handoverRevision && appStore.mutationEpoch == key.mutationEpoch) {
                entry.mirrorAlignment = resolved
                entry.mirrorAlignmentResolved = true
            }
            return resolved
        }
        return mirrorAlignment(ownerState(context, packageInfo))
    }

    private fun mirrorAlignment(state: SourceCredentialHandoverState): String? {
        if (state.binding == null) return null
        val partition = state.privatePartition ?: throw CredentialStorageException(CredentialStorageError.UNAVAILABLE)
        return sha256("source-mirror-alignment-v1\u0000$partition".encodeToByteArray())
    }

    fun admitsSavedNavigation(context: Context, packageInfo: VerifiedHxpPackage, generation: String?): Boolean = try {
        ownerState(context, packageInfo).let { state -> state.generation.takeIf { state.binding != null } } == generation
    } catch (_: CredentialStorageException) { false }

    /** A resumed verification route owns the exact package/grant and generation, not a general source session. */
    suspend fun verifyHandoverUid(context: Context, packageInfo: VerifiedHxpPackage, generation: String,
        current: () -> Boolean): Boolean = withContext(Dispatchers.IO) {
        if (!requiresStableHandoverUid(packageInfo)) return@withContext false
        val binding = handoverBinding(packageInfo)
        val credentials = credentials(context)
        val trusted = OfficialRepositoryConfiguration.admission(context)
        val state = try { credentials.handoverState(binding.sourceId) } catch (_: CredentialStorageException) { return@withContext false }
        if (state.kind != SourceCredentialHandoverKind.AWAITING_UID || state.binding != binding ||
            state.generation != generation || state.privatePartition == null) return@withContext false
        suspend fun admit() {
            currentCoroutineContext().ensureActive()
            val admitted = withSourcePublication(context) {
                val routeCurrent = withContext(Dispatchers.Main.immediate) { current() }
                routeCurrent && trusted(packageInfo) && credentials.handoverState(binding.sourceId) == state
            }
            if (!admitted) throw HostNetworkException(HostNetworkError.CANCELLED)
        }
        try {
            admit()
            val saved = VerifiedBrowserSessionStore(credentials).verificationSnapshots(binding, generation) ?: return@withContext false
            val snapshots = packageInfo.manifest.capabilities.cookies.origins.mapNotNull { origin ->
                saved[origin.canonical]?.let { origin to it }
            }
            val lease = SourceReadLease(binding.sourceId, binding.packageSha256, binding.authorization, 0L, 0L,
                generation, ::admit)
            val tokens = DirectActionTokenRegistry()
            val gateway = createWithSnapshots(context, packageInfo, Phase2SourceGateway.nativeTransport(context, packageInfo),
                tokens, snapshots, cache = null, persistRawResponses = false, admit = ::admit, verificationOnly = true)
            val uid = gateway.use {
                SourceExtensionClient.verifyHandoverUid(packageInfo, gateway, lease)
            } ?: return@withContext false
            withSourcePublication(context) {
                credentials.withMutation {
                    val operation = currentCoroutineContext()
                    operation.ensureActive()
                    val routeCurrent = withContext(Dispatchers.Main.immediate) { current() }
                    operation.ensureActive()
                    if (!routeCurrent || !trusted(packageInfo) || credentials.handoverState(binding.sourceId) != state) false
                    else credentials.commitVerifiedUid(binding, generation, uid)
                }
            }
        } catch (_: SourceProjectionException) { false }
        catch (_: HostNetworkException) { false }
        catch (_: SourceException) { false }
        catch (_: CredentialStorageException) { false }
    }

    private data class SearchAuthority(
        val publisher: String,
        val generation: String,
        val storageVersions: Map<HttpsOrigin, String?>,
        val credentialAuthority: String,
    )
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
        transport: HostSourceTransport,
        directActionTokens: DirectActionTokenRegistry,
        cache: HostNetworkCache? = null,
        persistRawResponses: Boolean = true,
    ): HostNetworkGateway {
        val state = ownerState(context, packageInfo)
        val publisher = packageInfo.publisherFingerprint ?: "local-unsigned"
        val browserSessions = VerifiedBrowserSessionStore(credentials(context))
        val snapshots = browserSessions.readySnapshots(
            packageInfo.manifest.sourceId.value,
            state.generation,
            packageInfo.manifest.capabilities.cookies.origins,
            publisher = publisher,
        )?.mapNotNull { (origin, snapshot) ->
            snapshot?.let {
                val effective = if (packageInfo.sourcePolicy == null) {
                    browserSessions.getEffectiveSession(SourceCredentialPartition(packageInfo.manifest.sourceId.value, origin))
                        ?: it.session
                } else it.session
                origin to it.copy(session = effective)
            }
        } ?: throw CredentialStorageException(CredentialStorageError.UNAVAILABLE)
        fun admitOwner() {
            if (try {
                val current = ownerState(context, packageInfo)
                current.generation != state.generation ||
                    (state.stableUid != null && current.stableUid != state.stableUid)
            } catch (_: CredentialStorageException) { true })
                throw HostNetworkException(HostNetworkError.CANCELLED)
        }
        admitOwner()
        return createWithSnapshots(context, packageInfo, transport, directActionTokens, snapshots, cache,
            persistRawResponses, ::admitOwner, admitCache = ::admitOwner, rawCacheScope = mirrorAlignment(state))
    }

    private fun createWithSnapshots(
        context: Context,
        packageInfo: VerifiedHxpPackage,
        transport: HostSourceTransport,
        directActionTokens: DirectActionTokenRegistry,
        credentialSnapshots: List<Pair<HttpsOrigin, VerifiedBrowserSessionSnapshot>>,
        cache: HostNetworkCache?,
        persistRawResponses: Boolean,
        admit: suspend () -> Unit,
        admitCache: () -> Unit = {},
        verificationOnly: Boolean = false,
        rawCacheScope: String? = null,
    ): HostNetworkGateway {
        val grant = networkGrant(packageInfo)
        val replayNativeUserAgent = replayCapturedUserAgentOnNativeTransport(packageInfo)
        val verifiedUserAgents = credentialSnapshots.associate { (origin, snapshot) ->
            origin.canonical to snapshot.session.userAgent
        }
        val sourceUserAgent = verifiedUserAgents.values.distinct().singleOrNull()
        fun withCapturedUserAgent(request: HostHttpRequest): HostHttpRequest {
            if (!replayNativeUserAgent) return request
            val userAgent = verifiedUserAgents[request.url.httpsOrigin()] ?: sourceUserAgent
            if (userAgent == null) return request
            return request.copy(headers = request.headers + ("User-Agent" to userAgent))
        }
        val sessionTransport = object : HostSourceTransport, java.io.Closeable {
            override suspend fun execute(request: HostHttpRequest): HostTransportResponse {
                if (verificationOnly) throw HostNetworkException(HostNetworkError.INVALID_REQUEST)
                admit()
                return transport.execute(withCapturedUserAgent(request)).also { admit() }
            }

            override fun close() { (transport as? java.io.Closeable)?.close() }
        }
        val singleHandoff = (transport as? HostNativeSingleHandoffTransport)?.let { native ->
            HostNativeSingleHandoffTransport { request ->
                if (verificationOnly && request.method != NetworkMethod.GET)
                    throw HostNetworkException(HostNetworkError.INVALID_REQUEST)
                admit()
                val actual = withCapturedUserAgent(request)
                native.executeSingleHandoff(actual.copy(nativeAcceptance = {
                    admit()
                    requireNotNull(actual.nativeAcceptance).invoke()
                }))
            }
        }
        val backing = if (!persistRawResponses) null else cache ?: run {
            val cachePartition = if (credentialSnapshots.isEmpty() && rawCacheScope == null) "anonymous" else sha256(
                buildString {
                    // Equal Cookie bytes do not link independently authenticated interactive sessions.
                    if (rawCacheScope != null) append("owner-era\u0000").append(rawCacheScope).append('\n')
                    credentialSnapshots.sortedBy { it.first.canonical }.forEach { (origin, snapshot) ->
                        append(origin.canonical)
                        append('\u0000')
                        append(snapshot.cachePartitionId)
                        append('\n')
                    }
                }.encodeToByteArray(),
            )
            // Cover repositories can be mounted before a first actual read, including on Main.
            // Opening the shared backing belongs to that first request, not composition.
            object : HostNetworkCache {
                private val disk by lazy { rawCache(context, cachePartition) }
                override fun beginRefresh(key: HostNetworkCacheKey) = disk.beginRefresh(key)
                override fun get(key: HostNetworkCacheKey) = disk.get(key)
                override fun put(key: HostNetworkCacheKey, response: SourceNetworkResponse) = disk.put(key, response)
                override fun remove(key: HostNetworkCacheKey) = disk.remove(key)
                override fun putIfAbsent(key: HostNetworkCacheKey, response: SourceNetworkResponse) = disk.putIfAbsent(key, response)
                override fun removeIfSame(key: HostNetworkCacheKey, response: SourceNetworkResponse) = disk.removeIfSame(key, response)
            }
        }
        val gateway = HostNetworkGateway(
            transport = sessionTransport,
            cache = backing?.let { delegate -> object : HostNetworkCache {
                override fun beginRefresh(key: HostNetworkCacheKey) = delegate.beginRefresh(key)
                override fun get(key: HostNetworkCacheKey): SourceNetworkResponse? {
                    admitCache()
                    return delegate.get(key).also { admitCache() }
                }
                override fun put(key: HostNetworkCacheKey, response: SourceNetworkResponse) {
                    admitCache()
                    delegate.put(key, response)
                }
                override fun remove(key: HostNetworkCacheKey) = delegate.remove(key)
                override fun putIfAbsent(key: HostNetworkCacheKey, response: SourceNetworkResponse) {
                    admitCache()
                    delegate.putIfAbsent(key, response)
                }
                override fun removeIfSame(key: HostNetworkCacheKey, response: SourceNetworkResponse) = delegate.removeIfSame(key, response)
            } },
            directActionTokens = directActionTokens,
            nativeSingleHandoff = singleHandoff,
            nativeCookieAuthorityKey = if (packageInfo.sourcePolicy?.favorites?.writeIdentity != null) searchAuthorityKey else null,
            publicResourceTransport = (transport as? HostPublicResourceTransport)?.takeUnless { verificationOnly }?.let { public ->
                HostPublicResourceTransport { request ->
                    admit()
                    public.executePublicResource(request).also { admit() }
                }
            },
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

    private const val REVOKED_ALL_REVISION = "*"

    private data class ForegroundVerificationGrant(
        val packageSha256: String,
        val effectiveGrantFingerprint: String?,
        val ownerGeneration: String,
    )

    private val explicitForegroundVerificationGrants = ConcurrentHashMap<String, ForegroundVerificationGrant>()
    private val challengeRevokedRevisions = ConcurrentHashMap<String, String>()

    /**
     * Wenku8 sits behind Cloudflare TLS/JA4 vs User-Agent consistency enforcement: sending WebView's
     * Chromium User-Agent over OkHttp's Java/Android TLS stack triggers HTTP 403 `cf-mitigated: challenge`
     * on every endpoint, whereas OkHttp's own native User-Agent passes directly. WebView re-entry still
     * restores the encrypted captured User-Agent.
     */
    internal fun replayCapturedUserAgentOnNativeTransport(packageInfo: VerifiedHxpPackage): Boolean =
        packageInfo.manifest.sourceId.value != WENKU8_SOURCE_ID

    /** Unprompted visible verification route auto-open remains disabled for Wenku8. */
    fun automaticVerifiedGetAllowed(packageInfo: VerifiedHxpPackage): Boolean =
        packageInfo.manifest.sourceId.value != WENKU8_SOURCE_ID

    fun recordExplicitForegroundVerification(
        context: Context,
        packageInfo: VerifiedHxpPackage,
    ) {
        val sourceId = packageInfo.manifest.sourceId.value
        val generation = ownerGeneration(context, packageInfo) ?: return
        challengeRevokedRevisions.remove(sourceId)
        explicitForegroundVerificationGrants[sourceId] = ForegroundVerificationGrant(
            packageSha256 = packageInfo.packageSha256,
            effectiveGrantFingerprint = packageInfo.effectiveGrantFingerprint,
            ownerGeneration = generation,
        )
    }

    fun revokeExplicitForegroundVerification(sourceId: String) {
        explicitForegroundVerificationGrants.remove(sourceId)
        challengeRevokedRevisions[sourceId] = REVOKED_ALL_REVISION
    }

    fun revokeExplicitForegroundVerification(context: Context, packageInfo: VerifiedHxpPackage) {
        val sourceId = packageInfo.manifest.sourceId.value
        explicitForegroundVerificationGrants.remove(sourceId)
        val revision = try {
            credentialStorageRevision(context, packageInfo)
        } catch (_: CredentialStorageException) {
            REVOKED_ALL_REVISION
        }
        challengeRevokedRevisions[sourceId] = revision
    }

    fun resetVerificationFallbackState(sourceId: String) {
        explicitForegroundVerificationGrants.remove(sourceId)
        challengeRevokedRevisions.remove(sourceId)
    }

    fun hasExplicitForegroundVerification(
        context: Context,
        packageInfo: VerifiedHxpPackage,
    ): Boolean {
        val sourceId = packageInfo.manifest.sourceId.value
        val grant = explicitForegroundVerificationGrants[sourceId] ?: return false
        val valid = grant.packageSha256 == packageInfo.packageSha256 &&
            grant.effectiveGrantFingerprint == packageInfo.effectiveGrantFingerprint &&
            ownerGeneration(context, packageInfo) == grant.ownerGeneration
        if (!valid) explicitForegroundVerificationGrants.remove(sourceId, grant)
        return valid
    }

    private fun hasSavedSessionForFallback(context: Context, packageInfo: VerifiedHxpPackage): Boolean {
        val sourceId = packageInfo.manifest.sourceId.value
        val revoked = challengeRevokedRevisions[sourceId]
        if (revoked == REVOKED_ALL_REVISION) return false
        val currentRevision = try {
            credentialStorageRevision(context, packageInfo)
        } catch (_: CredentialStorageException) {
            return false
        }
        if (revoked != null) {
            if (revoked == currentRevision) return false
            challengeRevokedRevisions.remove(sourceId, revoked)
        }
        val store = credentials(context)
        return packageInfo.manifest.capabilities.cookies.origins.any { origin ->
            store.recordRevision(SourceCredentialPartition(sourceId, origin)) != null
        }
    }

    fun verifiedGetAllowed(
        context: Context,
        packageInfo: VerifiedHxpPackage,
    ): Boolean = automaticVerifiedGetAllowed(packageInfo) ||
        hasExplicitForegroundVerification(context, packageInfo) ||
        hasSavedSessionForFallback(context, packageInfo)

    fun createSessionGateways(
        context: Context,
        packageInfo: VerifiedHxpPackage,
        nativeTransport: HostHttpTransport,
        verifiedGetTransport: HostSourceTransport?,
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

    fun sessionOwnerSnapshot(context: Context, sourceId: String): String? =
        context.getSharedPreferences("source-session-owners", Context.MODE_PRIVATE).getString(sourceId, null)

    fun restoreSessionOwnerSnapshot(context: Context, sourceId: String, value: String?) {
        // Null removes the key. Use the platform editor because KTX drops the commit result.
        val preferences = context.getSharedPreferences("source-session-owners", Context.MODE_PRIVATE)
        val editor = preferences.edit()
        val committed = editor.putString(sourceId, value).commit()
        check(committed) { "Could not persist the source session owner" }
    }

    /** Retained origins are cleanup hints, not transfer ownership proof. */
    fun retainedSessionOrigins(context: Context, sourceId: String): Set<HttpsOrigin> = sessionOwnerSnapshot(context, sourceId)?.let { raw ->
        val values = org.json.JSONObject(raw).getJSONArray("origins")
        (0 until values.length()).mapTo(linkedSetOf()) { HttpsOrigin(values.getString(it)) }
    }.orEmpty()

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
        val state = ownerState(context, packageInfo)
        if (state.binding != null) return durableOwner(context, packageInfo)
        val manifest = packageInfo.manifest
        val sessions = VerifiedBrowserSessionStore(context)
        val partitions = manifest.capabilities.cookies.origins.sortedBy { it.canonical }.map { origin ->
            origin.canonical + ":" + (sessions.getSnapshot(SourceCredentialPartition(manifest.sourceId.value, origin))?.cachePartitionId ?: privatePartition(context, manifest.sourceId.value))
        }
        return SourceSearchStore.digest(partitions.ifEmpty { listOf(privatePartition(context, manifest.sourceId.value)) }.joinToString("\u0000"))
    }

    /** Exact pre-cutover key, used only to move bytes proven to belong to this installed session. */
    fun legacyMediaCredentialRevision(context: Context, packageInfo: VerifiedHxpPackage): String {
        ownerState(context, packageInfo)
        if (packageInfo.sourcePolicy != null) return SourceSearchStore.digest(
            "${searchCredentialAuthority(context, packageInfo)}\u0000${credentialStorageRevision(context, packageInfo)}")
        val sessions = VerifiedBrowserSessionStore(context)
        val values = packageInfo.manifest.capabilities.cookies.origins.mapNotNull { origin ->
            sessions.getSnapshot(SourceCredentialPartition(packageInfo.manifest.sourceId.value, origin))?.let { origin.canonical to it.cachePartitionId }
        }
        return if (values.isEmpty()) "anonymous" else SourceSearchStore.digest(values.sortedBy { it.first }
            .joinToString("\n") { (origin, partition) -> "$origin\u0000$partition" })
    }

    /** Only for identities already authenticated by the owner of the current or migrated state. */
    fun deriveDurableOwner(sourceId: String, publisher: String, stableUid: String?, privatePartition: String?): String {
        val identity = stableUid?.let { "account:$it" }
            ?: "private:${privatePartition ?: throw CredentialStorageException(CredentialStorageError.UNAVAILABLE)}"
        return SourceSearchStore.digest("source-owner-v1\u0000$sourceId\u0000$publisher\u0000$identity")
    }

    private fun legacyDurableAccount(
        sessions: VerifiedBrowserSessionStore,
        sourceId: String,
        origins: Collection<HttpsOrigin>,
        publisher: String,
    ): String? {
        var matched: String? = null
        for (origin in origins) {
            when (val status = sessions.durableAccountStatus(SourceCredentialPartition(sourceId, origin), publisher)) {
                SourceCredentialStore.DurableAccountStatus.Absent -> Unit
                SourceCredentialStore.DurableAccountStatus.Conflict ->
                    throw CredentialStorageException(CredentialStorageError.UNAVAILABLE)
                is SourceCredentialStore.DurableAccountStatus.Matched -> {
                    if (matched != null && matched != status.account) {
                        throw CredentialStorageException(CredentialStorageError.UNAVAILABLE)
                    }
                    matched = status.account
                }
            }
        }
        return matched
    }

    /** Persistence only: this value never admits a request or revives a retired live lease. */
    fun durableOwner(context: Context, packageInfo: VerifiedHxpPackage, provenAccountId: String? = null): String {
        val appStore = appStoreOrNull(context)
        val memo = if (provenAccountId == null && appStore != null) {
            memoEntry(context, packageInfo, appStore).also { (_, entry) ->
                entry.durableOwnerDefault?.let { return it }
            }
        } else null
        val publisher = packageInfo.publisherFingerprint ?: "local-unsigned"
        val state = memo?.second?.ownerState ?: ownerState(context, packageInfo)
        if (state.binding != null) {
            if (provenAccountId != null && provenAccountId != state.stableUid &&
                (state.stableUid != null || requiresStableHandoverUid(packageInfo)))
                throw CredentialStorageException(CredentialStorageError.UNAVAILABLE)
            return deriveDurableOwner(packageInfo.manifest.sourceId.value, publisher, state.stableUid, state.privatePartition)
                .also { owner ->
                    if (memo != null && appStore != null &&
                        appStore.handoverChanges.value == memo.first.handoverRevision &&
                        appStore.mutationEpoch == memo.first.mutationEpoch) {
                        memo.second.durableOwnerDefault = owner
                    }
                }
        }
        val source = packageInfo.manifest.sourceId.value
        val sessions = VerifiedBrowserSessionStore(credentials(context))
        val legacyAccount = legacyDurableAccount(sessions, source, packageInfo.manifest.capabilities.cookies.origins, publisher)
        if (provenAccountId != null && legacyAccount != null && provenAccountId != legacyAccount) {
            throw CredentialStorageException(CredentialStorageError.UNAVAILABLE)
        }
        val account = provenAccountId ?: legacyAccount
        if (ownerState(context, packageInfo) != state) throw CredentialStorageException(CredentialStorageError.UNAVAILABLE)
        return deriveDurableOwner(source, publisher, account, if (account == null) sessions.privatePartition(source) else null)
            .also { owner ->
                if (memo != null && appStore != null &&
                    appStore.handoverChanges.value == memo.first.handoverRevision &&
                    appStore.mutationEpoch == memo.first.mutationEpoch) {
                    memo.second.durableOwnerDefault = owner
                }
            }
    }

    /** Browser evidence can contradict an existing UID, but cannot choose one. */
    fun displayAccountId(context: Context, packageInfo: VerifiedHxpPackage, origin: HttpsOrigin): String? {
        val state = ownerState(context, packageInfo)
        if (state.binding != null) return state.stableUid
        val publisher = packageInfo.publisherFingerprint ?: "local-unsigned"
        val origins = (packageInfo.manifest.capabilities.cookies.origins + origin).distinctBy { it.canonical }
        val matched = legacyDurableAccount(VerifiedBrowserSessionStore(context), packageInfo.manifest.sourceId.value, origins, publisher)
        return matched.takeIf { packageInfo.publisherFingerprint != null }
    }

    suspend fun observeDurableAccount(context: Context, packageInfo: VerifiedHxpPackage, accountId: String): Boolean {
        val state = ownerState(context, packageInfo)
        val binding = handoverBinding(packageInfo)
        val store = credentials(context)
        val sessions = VerifiedBrowserSessionStore(store)
        val known = if (state.binding != null) listOfNotNull(state.stableUid) else listOfNotNull(
            legacyDurableAccount(sessions, binding.sourceId, packageInfo.manifest.capabilities.cookies.origins, binding.publisherSha256),
        )
        if (known.any { it != accountId }) {
            store.requireReverification(binding, state.generation)
            throw CredentialStorageException(CredentialStorageError.UNAVAILABLE)
        }
        if (known.isNotEmpty()) return false
        // A READY session without a stable-ID capability must remain a private session, even if a page supplies a name.
        if (!requiresStableHandoverUid(packageInfo)) return false
        val previous = durableOwner(context, packageInfo)
        val intent = store.prepareAccountPromotion(binding, state.generation, previous, accountId)
            ?: throw CredentialStorageException(CredentialStorageError.UNAVAILABLE)
        completeOwnerMigration(
            context,
            store,
            (context.applicationContext as TsuyomiApplication).libraryRepository,
            intent,
            uninterruptedGeneration = state.generation,
        )
        rememberSessionOwner(context, packageInfo)
        return true
    }

    /** Live opaque change detection, not credential authentication; no cookie values or UA. */
    fun credentialStorageRevision(context: Context, packageInfo: VerifiedHxpPackage): String {
        val appStore = appStoreOrNull(context)
        val memo = if (appStore != null) {
            memoEntry(context, packageInfo, appStore).also { (_, entry) ->
                entry.credentialStorageRevision?.let { return it }
            }
        } else null
        val state = memo?.second?.ownerState ?: ownerState(context, packageInfo)
        val credentials = credentials(context)
        val revision = packageInfo.manifest.capabilities.cookies.origins.sortedBy { it.canonical }.joinToString("|") { origin ->
            origin.canonical + ":" + (credentials.recordRevision(SourceCredentialPartition(packageInfo.manifest.sourceId.value, origin)) ?: "missing")
        }.ifEmpty { "missing" }
        if (ownerState(context, packageInfo) != state) throw CredentialStorageException(CredentialStorageError.UNAVAILABLE)
        val resolved = if (state.binding == null) revision else "${state.generation}|$revision"
        if (memo != null && appStore != null &&
            appStore.handoverChanges.value == memo.first.handoverRevision &&
            appStore.mutationEpoch == memo.first.mutationEpoch) {
            memo.second.credentialStorageRevision = resolved
        }
        return resolved
    }

    /** Search authority binds actual stored session values; it is not the legacy cookie-name partition. */
    fun searchCredentialAuthority(context: Context, packageInfo: VerifiedHxpPackage): String {
        val appStore = appStoreOrNull(context)
        val memo = if (appStore != null) {
            memoEntry(context, packageInfo, appStore).also { (_, entry) ->
                entry.searchCredentialAuthority?.let { return it }
            }
        } else null
        val sourceId = packageInfo.manifest.sourceId.value
        val publisher = packageInfo.publisherFingerprint ?: "local-unsigned"
        val state = memo?.second?.ownerState ?: ownerState(context, packageInfo)
        val credentials = appStore ?: credentials(context)
        val sessions = VerifiedBrowserSessionStore(credentials)
        val declared = packageInfo.manifest.capabilities.cookies.origins
        if (state.binding == null) {
            // Enforce legacy publisher/multi-origin conflict fail-closed even on cache hits.
            legacyDurableAccount(sessions, sourceId, declared, publisher)
        }
        searchAuthorities[sourceId]?.let { cached ->
            if (cached.publisher == publisher && cached.generation == state.generation &&
                cached.storageVersions.keys == declared && credentials.matchesReadySnapshots(sourceId, state.generation, cached.storageVersions)) {
                if (memo != null && appStore != null &&
                    appStore.handoverChanges.value == memo.first.handoverRevision &&
                    appStore.mutationEpoch == memo.first.mutationEpoch) {
                    memo.second.searchCredentialAuthority = cached.credentialAuthority
                }
                return cached.credentialAuthority
            }
        }
        val authenticated = sessions.readySnapshots(
            sourceId,
            state.generation,
            packageInfo.manifest.capabilities.cookies.origins,
            publisher = publisher,
        ) ?: throw CredentialStorageException(CredentialStorageError.UNAVAILABLE)
        val versions = authenticated.mapValues { it.value?.storageRevision }
        if (ownerState(context, packageInfo) != state) throw CredentialStorageException(CredentialStorageError.UNAVAILABLE)
        // Absence is reusable only while the store still proves the entire origin set
        // under this publisher and handover generation, just like authenticated hits.
        if (authenticated.values.all { it == null }) {
            searchAuthorities[sourceId] = SearchAuthority(publisher, state.generation, versions, "anonymous")
            if (memo != null && appStore != null &&
                appStore.handoverChanges.value == memo.first.handoverRevision &&
                appStore.mutationEpoch == memo.first.mutationEpoch) {
                memo.second.searchCredentialAuthority = "anonymous"
            }
            return "anonymous"
        }
        // A writer may replace a record after the probe. Key only by the bytes actually authenticated.
        val snapshots = declared.sortedBy { it.canonical }.map { origin -> origin.canonical to authenticated[origin] }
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
        val authority = mac.doFinal().toHexString()
        searchAuthorities[sourceId] = SearchAuthority(publisher, state.generation, versions, authority)
        if (memo != null && appStore != null &&
            appStore.handoverChanges.value == memo.first.handoverRevision &&
            appStore.mutationEpoch == memo.first.mutationEpoch) {
            memo.second.searchCredentialAuthority = authority
        }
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
        val rawPageUrl = runCatching { URI(snapshot.pageUrl).withoutFragment() }
            .getOrElse { throw HostNetworkException(HostNetworkError.INVALID_REQUEST) }
        val pageUrl = if (packageInfo.sourcePolicy == null && rawPageUrl != requestUrl) {
            val raw = rawPageUrl.toASCIIString()
            val stripped = stripCloudflareChallengeQuery(raw)
            if (stripped == raw) rawPageUrl else URI(stripped)
        } else rawPageUrl
        val transportState = AtomicInteger(0)
        val transport = HostSourceTransport { request ->
            if (request.method != org.tsuyomi.shared.sourcecontract.NetworkMethod.GET) {
                throw HostNetworkException(HostNetworkError.INVALID_REQUEST)
            }
            val currentUrl = request.url.withoutFragment()
            if (requestUrl != pageUrl && currentUrl == requestUrl && transportState.compareAndSet(0, 1)) {
                return@HostSourceTransport HostHttpResponse(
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
            HostBrowserTextResponse(
                status = 200,
                finalUrl = pageUrl,
                headers = HostResponseHeaders.of("content-type" to "${snapshot.contentType}; charset=utf-8"),
                text = snapshot.html,
            ).also { it.requireWithin(minOf(request.maxResponseBytes, ControlledWebLoginSession.MAX_SNAPSHOT_BYTES)) }
        }
        return create(
            context = context,
            packageInfo = packageInfo,
            transport = transport,
            directActionTokens = directActionTokens,
            persistRawResponses = false,
        )
    }

    private fun URI.httpsOrigin(): String = buildString {
        append("https://")
        append(host.lowercase())
        if (port in 1..65535 && port != 443) append(":$port")
    }

    private fun URI.withoutFragment(): URI = if (rawFragment == null) this else URI(toASCIIString().substringBefore('#'))

    private fun sha256(bytes: ByteArray): String = MessageDigest.getInstance("SHA-256")
        .digest(bytes).toHexString()
}
