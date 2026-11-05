/*
 * SPDX-FileCopyrightText: 2026 Tsuyomi Contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package org.tsuyomi.android

import android.content.Context
import android.content.SharedPreferences
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.setValue
import androidx.core.content.edit
import java.time.Instant
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import org.tsuyomi.core.database.ProtectedHistoryImport
import org.tsuyomi.core.database.ProtectedHistoryImportOutcome
import org.tsuyomi.core.database.ProtectedSourceAuthority
import org.tsuyomi.core.database.ProtectedSourceObservation
import org.tsuyomi.core.database.RemoteMirrorReplaceRequest
import org.tsuyomi.core.database.RoomLibraryRepository
import org.tsuyomi.core.database.RemoteMutationRequest
import org.tsuyomi.core.network.HostNetworkException
import org.tsuyomi.core.network.HostCookieMetadataRequiredException
import org.tsuyomi.core.network.SourceReadTrace
import org.tsuyomi.core.network.ProtectedSourceCookieCustody
import org.tsuyomi.shared.librarydomain.RemoteReconciliationState
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.tsuyomi.core.security.SourceCredentialPartition
import org.tsuyomi.core.security.VerifiedBrowserSessionStore
import org.tsuyomi.shared.librarydomain.RemoteMirrorBookSnapshot
import org.tsuyomi.shared.librarydomain.SourceRemotePolicy
import org.tsuyomi.shared.locator.DocumentIdentity
import org.tsuyomi.shared.locator.ReaderLocator
import org.tsuyomi.shared.model.BookIdentity
import org.tsuyomi.shared.sourcecontract.SourceBookSummary
import org.tsuyomi.shared.sourcecontract.SourceErrorCode
import org.tsuyomi.shared.sourcecontract.SourceException
import org.tsuyomi.source.extensionmanager.*

internal const val MODERN_SOURCE_HOME_CACHE_LIMIT = 12

internal enum class HistoryImportOutcome { IMPORTED, PRESERVED, NOT_LISTED }

internal data class HistoryImportResult(
    val outcomes: Map<BookIdentity.Remote, HistoryImportOutcome>,
    val adoptedBook: BookIdentity.Remote?,
    val changed: Boolean,
) {
    val importedCount = outcomes.values.count { it == HistoryImportOutcome.IMPORTED }
    val preservedCount = outcomes.values.count { it == HistoryImportOutcome.PRESERVED }
    val notListedCount = outcomes.size - importedCount - preservedCount
}

/** Host-owned normalized state. No cursor, account proof or browser state is persisted in navigation. */
internal class ModernSourceController(
    context: Context,
    private val library: RoomLibraryRepository,
    private val sessions: SourceSessionOwner,
    private val mergeLibraryBook: (org.tsuyomi.shared.librarydomain.LibraryBook?, SourceBookSummary, Instant) -> org.tsuyomi.shared.librarydomain.LibraryBook,
) {
    private val context = context.applicationContext
    private val browser = VerifiedBrowserSessionStore(this.context)
    private val preferences = this.context.getSharedPreferences("source-home-v2", Context.MODE_PRIVATE)
    val tagUsage = SourceHomeTagUsage(preferences)
    private val epoch = System.currentTimeMillis() * 1024
    private var retirement by mutableLongStateOf(0L)
    private var homeGeneration = 0L
    private var readGeneration = 0L
    private var operationSerial = 0L
    private var operationJob: kotlinx.coroutines.Job? = null
    private var visibleAuthority: ProtectedSourceAuthority? = null
    private var operationSourceId: String? = null
    private var operationIsPull = false
    private var operationIsMutation = false
    private var operationIsHome = false
    private val favoriteActionRevisions = java.util.WeakHashMap<SourceFavoriteWriteLease, Long>()
    private val credentialRevisions = mutableMapOf<String, Pair<String, Long>>()
    private var statusAuthority: ProtectedSourceAuthority? = null
    private var favoriteSnapshotAuthority: ProtectedSourceAuthority? = null
    private var favoriteSnapshotCookieAdmission: SnapshotCookieAdmission? by mutableStateOf(null)
    private var historySnapshotAuthority: ProtectedSourceAuthority? = null
    private var historySnapshotCookieAdmission: SnapshotCookieAdmission? by mutableStateOf(null)
    private val directoryRequests = mutableMapOf<BookIdentity.Remote, Captured>()
    private val nativeDirectories = mutableMapOf<BookIdentity.Remote, Pair<Captured, org.tsuyomi.shared.sourcecontract.SourceDirectory>>()
    private var normalizedPartition: Pair<ActiveSourceSession, String>? = null
    private var homeRead: Pair<Captured, SourceHomeTraversal>? = null
    private class HomeTab(
        val selected: Map<String, String>, var page: SourceHomePageV2? = null,
        var read: Pair<Captured, SourceHomeTraversal>? = null, var failure: String? = null,
        var appendFailure: Boolean = false,
        val owner: Captured? = read?.first,
    )
    private val homeTabs = LinkedHashMap<String, HomeTab>(MODERN_SOURCE_HOME_CACHE_LIMIT, 0.75f, true)
    var homeNavigation: SourceHomePageV2? by mutableStateOf(null); private set
    var homeCacheGeneration by mutableLongStateOf(0L); private set
    fun cachedHomeSelections(): List<Map<String, String>> = homeTabs.values.mapNotNull { it.page?.selectedFilters }
    private fun trimHomeTabs() {
        while (homeTabs.size > MODERN_SOURCE_HOME_CACHE_LIMIT) homeTabs.remove(homeTabs.keys.first { it != homePrimary })
    }
    var homePrimary: String? by mutableStateOf(null); private set
    private var homePendingSelections: Map<String, String>? = null
    private var homeEvidence: Captured? = null
    private var boundSource: String? = null
    private val favoriteMutationMutex = Mutex()
    private val favoriteWrites = mutableMapOf<String, Pair<SourceFavoriteWriteLease, Captured>>()
    var unresolvedFavoriteOperations: Map<String, String> by mutableStateOf(emptyMap()); private set
    var localPublicationGeneration: Long by mutableStateOf(0L); private set
    private var localPublicationAuthority: ProtectedSourceAuthority? = null
    var home: SourceHomePageV2? by mutableStateOf(null); private set
    var homeAppendFailure: Boolean by mutableStateOf(false); private set
    private var favoriteSnapshotBooks: List<SourceBookSummary> by mutableStateOf(emptyList())
    val favorites: List<SourceBookSummary>
        get() = if (hasCurrentFavoriteSnapshot()) favoriteSnapshotBooks else emptyList()
    private var favoriteSnapshotRevisions: Map<BookIdentity.Remote, FavoriteRevision> by mutableStateOf(emptyMap())
    /** Host-compared listed-revision changes; never appended-chapter evidence. */
    val favoriteMetadataChanged: Set<BookIdentity.Remote>
        get() = if (hasCurrentFavoriteSnapshot()) favoriteSnapshotRevisions.filterValues { it.marked }.keys else emptySet()
    var favoriteWritePermissions: SourceRemotePolicy? by mutableStateOf(null); private set
    private var historySnapshotItems: List<SourceHistoryItemV1> by mutableStateOf(emptyList())
    val history: List<SourceHistoryItemV1>
        get() = if (hasCurrentHistorySnapshot()) historySnapshotItems else emptyList()
    private class HistoryImportPublication(
        val captured: Captured,
        val authority: ProtectedSourceAuthority,
        val items: List<SourceHistoryItemV1>,
        val cookieAdmission: SnapshotCookieAdmission?,
        val result: HistoryImportResult,
    )
    private var historyImportPublication: HistoryImportPublication? by mutableStateOf(null)
    val historyImportResult: HistoryImportResult?
        get() {
            val published = historyImportPublication ?: return null
            val captured = published.captured
            return published.result.takeIf {
                !working && failure == null && captured.retirement == retirement &&
                    published.authority == historySnapshotAuthority && published.items === historySnapshotItems &&
                    published.cookieAdmission === historySnapshotCookieAdmission && hasCurrentHistorySnapshot() &&
                    sessions.active() == captured.active && sessions.clientFor(captured.active)?.projections === captured.client &&
                    canPublishSourceResult(published.authority.sourceId)
            }
        }
    var accountName: String? by mutableStateOf(null); private set
    var accountState: String? by mutableStateOf(null); private set
    var authenticated: Boolean by mutableStateOf(false); private set
    var authorityGeneration: Long by mutableStateOf(0L); private set
    var working: Boolean by mutableStateOf(false); private set
    var failure: String? by mutableStateOf(null); private set
    var receipt: String? by mutableStateOf(null); private set
    private enum class HomeReadPhase { BOOTSTRAP, RESULT }
    private class HomeReadRetry(
        val append: Boolean, val selected: Map<String, String>, val phase: HomeReadPhase,
        val continuation: SourceHomeContinuation?, val previousPage: SourceHomePageV2?,
        val bootstraps: Set<Map<String, String>>, val selectedFilter: Pair<String, String>?,
        val renewalVerification: SourceReadVerification? = null,
    )
    private class ReadRecovery(val surface: String, val ownerId: String, val capability: SourceReadVerification,
        val homeRetry: HomeReadRetry?)
    private var readRecovery by mutableStateOf<ReadRecovery?>(null)
    private var pendingHomeReadRetry: HomeReadRetry? = null
    private var readFailureOwner by mutableStateOf<Pair<String, String>?>(null)
    fun ownsReadFailure(surface: String, ownerId: String): Boolean = failure != null &&
        readFailureOwner?.let { it.first == surface && it.second == ownerId } == true
    var verificationNavigationBlocked by mutableStateOf(false); private set
    private class CookieMetadataRequirement(val active: ActiveSourceSession, val client: SourceExtensionClient)
    private var cookieMetadataRequirement by mutableStateOf<CookieMetadataRequirement?>(null)
    var cookieMetadataPromptVisible by mutableStateOf(false); private set
    var cookieMetadataProviderUnsupported by mutableStateOf(false); private set
    val cookieMetadataRequiredPackage: VerifiedHxpPackage?
        get() = cookieMetadataRequirement?.takeIf { sessions.active() == it.active &&
            sessions.clientFor(it.active)?.projections === it.client }?.active?.packageInfo
    fun dismissCookieMetadataPrompt() { cookieMetadataPromptVisible = false }
    fun showCookieMetadataPrompt() {
        if (cookieMetadataRequiredPackage != null) cookieMetadataPromptVisible = true
    }
    fun cookieMetadataProviderUnavailable() {
        cookieMetadataProviderUnsupported = true
        failure = "cookie-metadata-provider-unsupported"
        showCookieMetadataPrompt()
    }
    private fun requireCookieMetadataCompletion() {
        val active = sessions.active() ?: return
        val client = sessions.clientFor(active)?.projections ?: return
        cookieMetadataRequirement = CookieMetadataRequirement(active, client)
        cookieMetadataProviderUnsupported = false
        cookieMetadataPromptVisible = true
        failure = "cookie-metadata-required"
        receipt = null
        clearReadVerification()
        verificationNavigationBlocked = false
    }
    fun readVerification(surface: String, ownerId: String): SourceReadVerification? =
        readRecovery?.takeIf { it.surface == surface && it.ownerId == ownerId }?.capability
    fun renewalReadRetry(capability: SourceReadVerification, ownerId: String): (suspend () -> Unit)? {
        val retry = readRecovery?.takeIf { it.surface == "home" && it.ownerId == ownerId && it.capability === capability }
            ?.homeRetry ?: return null
        val bound = HomeReadRetry(retry.append, retry.selected, retry.phase, retry.continuation,
            retry.previousPage, retry.bootstraps, retry.selectedFilter, capability)
        return { readHome(bound.append, bound.selected, bound.selectedFilter, ownerId, bound) }
    }
    fun clearReadVerification() {
        if (readRecovery != null && failure == "verification-required") verificationNavigationBlocked = true
        readRecovery = null
    }
    fun clearReadVerificationForOwner(ownerId: String) { if (readRecovery?.ownerId == ownerId) clearReadVerification() }
    private var favoriteSnapshotObservedAt: Instant? by mutableStateOf(null)
    val favoritesObservedAt: Instant?
        get() = if (hasCurrentFavoriteSnapshot()) favoriteSnapshotObservedAt else null
    private var historySnapshotObservedAt: Instant? by mutableStateOf(null)
    val historyObservedAt: Instant?
        get() = if (hasCurrentHistorySnapshot()) historySnapshotObservedAt else null
    val historySnapshotUnavailableReason: String?
        get() = if (hasCurrentHistorySnapshot()) null else "incomplete"
    val favoriteSnapshotUnavailableReason: String?
        get() = if (hasCurrentFavoriteSnapshot()) null else "incomplete"

    /** Display-only membership requires a complete live snapshot, never retained mirror rows. */
    internal fun favoritePresence(packageInfo: VerifiedHxpPackage, identity: BookIdentity.Remote): Boolean? {
        val generation = authorityGeneration
        val observedAt = favoriteSnapshotObservedAt ?: return null
        val authority = favoriteSnapshotAuthority ?: return null
        val account = statusAuthority ?: return null
        val session = sessions.clientForDisplayOnly(packageInfo, account.ownerGeneration - epoch) ?: return null
        if (!authenticated || packageInfo.sourcePolicy?.favorites == null ||
            packageInfo.manifest.sourceId.value != identity.sourceId || authority.sourceId != identity.sourceId || account.sourceId != identity.sourceId ||
            authority.packageSha256 != packageInfo.packageSha256 || account.packageSha256 != packageInfo.packageSha256 ||
            authority.effectiveGrantFingerprint != packageInfo.effectiveGrantFingerprint || account.effectiveGrantFingerprint != packageInfo.effectiveGrantFingerprint ||
            authority.ownerGeneration != account.ownerGeneration || authority.credentialRevision != account.credentialRevision ||
            authority.accountId != account.accountId || account.credentialAuthorityHmac != session.credentialAuthority ||
            account.credentialRevision != session.credentialStorageRevision) return null
        val present = favoriteSnapshotBooks.any { it.identity == identity }
        return if (generation == authorityGeneration && favoritesObservedAt == observedAt) present else null
    }

    /** A mounted snapshot keeps its identity when its own subsequent operation evolves native cookies. */
    private class SnapshotCookieAdmission(admission: () -> Unit) {
        var admission: () -> Unit by mutableStateOf(admission)
        // Only retained COPY-owner callbacks may probe an uncommitted handoff; display stays fail-closed.
        var copyOwnerAdmission: (() -> Unit)? = null
        operator fun invoke(forCopyOwner: Boolean = false) =
            (if (forCopyOwner) copyOwnerAdmission ?: admission else admission)()
    }

    /** Generic mirror consumers retain this exact mounted owner; COPY cannot recapture it. */
    internal fun favoriteSnapshotOwner(): () -> Boolean {
        val authority = favoriteSnapshotAuthority
        val admission = favoriteSnapshotCookieAdmission
        val books = favoriteSnapshotBooks
        return {
            authority != null && favoriteSnapshotAuthority == authority && favoriteSnapshotCookieAdmission === admission &&
                favoriteSnapshotBooks === books && hasCurrentSnapshot(admission, forCopyOwner = true) && canPublishSourceResult(authority.sourceId)
        }
    }

    /** Retired native authority cannot expose an already mounted saved-favorites partition. */
    private fun hasCurrentFavoriteSnapshot(): Boolean = hasCurrentSnapshot(favoriteSnapshotCookieAdmission)
    private fun hasCurrentHistorySnapshot(): Boolean = hasCurrentSnapshot(historySnapshotCookieAdmission)
    private fun hasCurrentSnapshot(admission: SnapshotCookieAdmission?, forCopyOwner: Boolean = false): Boolean = try {
        admission?.invoke(forCopyOwner)
        true
    } catch (_: CancellationException) { false }
    catch (_: SourceProjectionException) { false }

    /** Opening a mirrored book's Detail clears its mark in the mounted complete mirror only. */
    suspend fun acknowledgeFavoriteMetadata(book: BookIdentity.Remote) {
        val authority = favoriteSnapshotAuthority ?: return
        val admission = favoriteSnapshotCookieAdmission
        val current = favoriteSnapshotRevisions[book]?.takeIf { it.marked && hasCurrentFavoriteSnapshot() } ?: return
        val next = favoriteSnapshotRevisions + (book to current.copy(marked = false))
        val written = try {
            library.replaceProtectedFavoritesObservation(authority, encodeFavoriteRevisions(next)) { admission?.invoke() }
        } catch (_: SourceProjectionException) { false }
        if (written && favoriteSnapshotAuthority == authority) favoriteSnapshotRevisions = next
    }

    /**
     * Re-reads only the selected mirrored books' native Detail, sequentially under one captured session, and
     * replaces their title/author/cover. Membership, revisions and marks are untouched; failures stay per book.
     */
    suspend fun refreshFavoriteMetadata(selected: Set<BookIdentity.Remote>) = action {
        if (selected.isEmpty() || selected.size > org.tsuyomi.feature.library.RemoteMetadataRefreshLimit) throw SourceProjectionException(SourceFailureCodeV1.INVALID_INPUT)
        val authority = favoriteSnapshotAuthority ?: throw SourceProjectionException(SourceFailureCodeV1.INCOMPLETE)
        val admission = favoriteSnapshotCookieAdmission
        val books = favoriteSnapshotBooks.filter { it.identity in selected }
        if (books.size != selected.size) throw SourceProjectionException(SourceFailureCodeV1.INVALID_INPUT)
        val captured = capture()
        if (captured.lease.sourceId != authority.sourceId) throw CancellationException("Favorites owner retired")
        val owner: suspend () -> Unit = {
            admission?.invoke()
            captured.admit()
            if (favoriteSnapshotAuthority != authority) throw CancellationException("Favorites owner retired")
        }
        val refreshed = linkedMapOf<BookIdentity.Remote, SourceBookSummary>()
        books.forEach { book ->
            owner()
            val detail = try {
                withContext(Dispatchers.IO) { captured.client.detail(book.identity.remoteBookId) }
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (_: Exception) { null }
            owner()
            if (detail != null && detail.summary.identity == book.identity) {
                refreshed[book.identity] = book.copy(title = detail.summary.title, author = detail.summary.author,
                    coverUrl = detail.summary.coverUrl, canonicalUrl = detail.summary.canonicalUrl)
            }
        }
        val now = Instant.now()
        val merged = refreshed.values.map { mergeLibraryBook(library.book(it.identity), it, now) }
        val committed = SourceGatewayFactory.withSourcePublication(context) {
            library.updateProtectedMirrorBooks(authority, merged, expectedSourceEnabledRevision = captured.sourceEnabledRevision, admission = owner)
            requireNotNull(library.protectedMirrorSnapshot(authority, owner)).books
        }
        owner()
        if (favoriteSnapshotAuthority != authority) throw CancellationException("Favorites owner retired")
        val summaries = buildMap {
            committed.forEach { entry ->
                val book = entry.book
                val identity = book.identity as BookIdentity.Remote
                if (identity in refreshed) put(identity,
                    SourceBookSummary(identity, book.title, book.author, book.coverUrl, requireNotNull(book.canonicalUrl)))
            }
        }
        favoriteSnapshotBooks = favoriteSnapshotBooks.map { summaries[it.identity] ?: it }
        receipt = context.getString(R.string.modern_source_metadata_refreshed, refreshed.size, books.size - refreshed.size)
    }

    /** Display projection from captured policy/session/account authority; never authorizes a write. */
    fun favoriteWriteUnavailableReason(packageInfo: VerifiedHxpPackage, present: Boolean): String? {
        val readinessGeneration = authorityGeneration
        val account = statusAuthority
        val session = sessions.clientForDisplayOnly(packageInfo, account?.ownerGeneration?.minus(epoch))
        val reason = when {
            favoriteWritePermissions?.sourceEnabled == false -> "source-disabled"
            cookieMetadataRequiredPackage?.packageSha256 == packageInfo.packageSha256 ->
                if (cookieMetadataProviderUnsupported) "cookie-metadata-provider-unsupported" else "cookie-metadata-required"
            packageInfo.publisherIdentity !is HxpPublisherIdentity.Signed -> "favorite-signed-package-required"
            (if (present) packageInfo.sourcePolicy?.favorites?.add else packageInfo.sourcePolicy?.favorites?.remove) == null ->
                if (present) "favorite-add-policy-unverified" else "favorite-remove-policy-unverified"
            (if (present) "remote-library:write:add" else "remote-library:write:remove") !in packageInfo.effectiveCapabilities -> "favorite-grant-unavailable"
            session == null || session.credentialAuthority == null || session.credentialStorageRevision == null -> "favorite-owner-retired"
            !authenticated || account == null || account.packageSha256 != packageInfo.packageSha256 -> when {
                failure == "session-expired" -> "session-expired"
                accountState == "anonymous" -> "login-required"
                else -> "account-unconfirmed"
            }
            account.effectiveGrantFingerprint != packageInfo.effectiveGrantFingerprint ||
                account.credentialAuthorityHmac != session.credentialAuthority ||
                account.credentialRevision != session.credentialStorageRevision -> "favorite-owner-retired"
            packageInfo.sourcePolicy?.favorites?.writeIdentity == null && account.accountId == null -> "favorite-account-identity-missing"
            packageInfo.sourcePolicy?.favorites?.writeIdentity != null -> {
                val client = session.projections
                if (client == null) "favorite-owner-retired" else client.favoriteCookieCustodyUnavailableReason?.wireValue
            }
            else -> null
        }
        return if (readinessGeneration == authorityGeneration) reason else "favorite-owner-retired"
    }


    /** Preference retirement never revokes website authority or an accepted write's settlement. */
    suspend fun sourceOptionsChanged(sourceId: String, sourceEnabledChanged: Boolean, favoritesPullChanged: Boolean) {
        val policy = withContext(Dispatchers.IO) { library.sourceRemotePolicy(sourceId) }
        if (sessions.active()?.packageInfo?.manifest?.sourceId?.value == sourceId) {
            favoriteWritePermissions = policy
            if (sourceEnabledChanged) {
                historyImportPublication = null
                home = null
                homeNavigation = null
                homePrimary = null
                homePendingSelections = null
                homeRead = null
                homeTabs.clear()
                homeCacheGeneration++
                homeEvidence = null
                clearReadVerification()
            }
        }
        if (operationSourceId == sourceId && !operationIsMutation &&
            (sourceEnabledChanged || favoritesPullChanged && operationIsPull)) {
            operationJob?.cancel(SourceOptionRetired(if (sourceEnabledChanged) "source-disabled" else "favorites-pull-disabled"))
        }
    }
    /** Native intent captured synchronously by the visible user control, before permission/IO suspension. */
    fun captureFavoriteAction(packageInfo: VerifiedHxpPackage, book: SourceBookSummary, present: Boolean,
        options: SourceRemotePolicy, capturedCookieCustody: ProtectedSourceCookieCustody? = null): SourceFavoriteWriteLease? {
        if (options.sourceId != book.identity.sourceId || !options.sourceEnabled) return null
        if (book.identity.sourceId != packageInfo.manifest.sourceId.value) return null
        val client = sessions.active()?.takeIf { it.packageInfo.packageSha256 == packageInfo.packageSha256 &&
            it.packageInfo.effectiveGrantFingerprint == packageInfo.effectiveGrantFingerprint }
            ?.let { sessions.clientFor(it)?.projections } ?: return null
        val cookieCustody = try { capturedCookieCustody ?: client.captureFavoriteCookieCustody() }
        catch (_: HostCookieMetadataRequiredException) { requireCookieMetadataCompletion(); return null }
        catch (_: SourceProjectionException) { return null }
        catch (_: CancellationException) { return null }
        if (favoriteWriteUnavailableReason(packageInfo, present) != null || !canPublishFavoriteResult(book.identity)) return null
        val authority = statusAuthority ?: return null
        val revision = synchronized(credentialRevisions) { credentialRevisions[book.identity.sourceId] }
            ?.takeIf { it.first == authority.credentialRevision }?.second ?: return null
        if (packageInfo.sourcePolicy?.favorites?.writeIdentity != null && cookieCustody == null) return null
        return SourceFavoriteWriteLease(book.identity.sourceId, book.identity.remoteBookId, authority.accountId, present,
            packageInfo.packageSha256, packageInfo.manifest.version.original, authority.effectiveGrantFingerprint,
            revision, authority.ownerGeneration, authority.credentialAuthorityHmac, nativeCookieCustody = cookieCustody).also {
            synchronized(favoriteActionRevisions) { favoriteActionRevisions[it] = options.sourceEnabledRevision }
        }
    }

    /** Capture the real native owner before a root drag suspends for account/read/navigation work. */
    fun prepareFavoriteAction(packageInfo: VerifiedHxpPackage, book: SourceBookSummary, present: Boolean,
        options: SourceRemotePolicy): (suspend () -> SourceFavoriteWriteLease?)? {
        if (options.sourceId != book.identity.sourceId || !options.sourceEnabled) return null
        val active = sessions.active() ?: return null
        val session = sessions.clientFor(active) ?: return null
        val grant = packageInfo.effectiveGrantFingerprint ?: return null
        val authority = session.credentialAuthority ?: return null
        val revision = session.credentialStorageRevision ?: return null
        if (active.packageInfo.packageSha256 != packageInfo.packageSha256 || active.packageInfo.effectiveGrantFingerprint != grant ||
            book.identity.sourceId != packageInfo.manifest.sourceId.value || authority == "anonymous" ||
            packageInfo.publisherIdentity !is HxpPublisherIdentity.Signed ||
            "remote-library:write:${if (present) "add" else "remove"}" !in packageInfo.effectiveCapabilities) return null
        if (authority != SourceGatewayFactory.searchCredentialAuthority(context, packageInfo) || revision != revisions(packageInfo)) return null
        val client = session.projections ?: return null
        val cookieCustody = try { client.captureFavoriteCookieCustody() }
        catch (_: HostCookieMetadataRequiredException) { requireCookieMetadataCompletion(); return null }
        catch (_: SourceProjectionException) { return null }
        catch (_: CancellationException) { return null }
        if (packageInfo.sourcePolicy?.favorites?.writeIdentity != null && cookieCustody == null) return null
        val prepare: suspend () -> SourceFavoriteWriteLease? = {
            var lease: SourceFavoriteWriteLease? = null
            action {
                val captured = capture()
                if (captured.sourceEnabledRevision != options.sourceEnabledRevision) throw SourceOptionRetired("source-disabled")
                if (captured.active != active || captured.client !== session.projections || captured.hmac != authority || captured.revisions != revision)
                    throw SourceProjectionException(SourceFailureCodeV1.CANCELLED)
                cookieCustody?.admit()
                freshAccount(captured, cookieCustody = cookieCustody)
                loadFavoriteWritePermissions(captured)
                cookieCustody?.admit()
                lease = captureFavoriteAction(packageInfo, book, present, options, cookieCustody) ?: throw SourceProjectionException(SourceFailureCodeV1.UNSUPPORTED)
            }
            lease
        }
        return prepare
    }

    private fun matchesFavoriteAction(captured: Captured, lease: SourceFavoriteWriteLease): Boolean =
        synchronized(favoriteActionRevisions) { favoriteActionRevisions[lease] } == captured.sourceEnabledRevision &&
        lease.sourceId == captured.lease.sourceId && lease.packageSha256 == captured.lease.packageSha256 &&
            lease.effectiveGrantFingerprint == captured.lease.effectiveGrantFingerprint && lease.ownerGeneration == captured.lease.ownerGeneration &&
            lease.credentialRevision == captured.lease.credentialRevision && lease.matchesCredentialAuthority(captured.hmac) &&
            captured.authenticatedAuthority != null && lease.accountId == captured.authenticatedAuthority?.accountId &&
            (captured.active.packageInfo.sourcePolicy?.favorites?.writeIdentity == null || lease.nativeCookieCustody != null)

    fun canPublishFavoriteResult(book: BookIdentity.Remote): Boolean = canPublishSourceResult(book.sourceId)

    fun canPublishSourceResult(sourceId: String): Boolean {
        val active = sessions.active() ?: return false
        if (active.packageInfo.manifest.sourceId.value != sourceId) return false
        val session = sessions.clientFor(active) ?: return false
        val authority = statusAuthority ?: return false
        return authority.packageSha256 == active.packageInfo.packageSha256 && authority.ownerGeneration == epoch + active.ownerGeneration &&
            session.credentialAuthority == authority.credentialAuthorityHmac && session.credentialStorageRevision == authority.credentialRevision &&
            session.credentialAuthority == SourceGatewayFactory.searchCredentialAuthority(context, active.packageInfo) &&
            session.credentialStorageRevision == revisions(active.packageInfo)
    }

    fun canNotifyLocalPublication(sourceId: String): Boolean =
        canPublishSourceResult(sourceId) && localPublicationAuthority == statusAuthority

    private fun markLocalPublication(captured: Captured) {
        val session = sessions.clientFor(captured.active) ?: throw CancellationException("Publication owner retired")
        if (!sessions.performWithCurrentClient(captured.active, session) {
                if (captured.retirement != retirement || captured.authenticatedAuthority != statusAuthority)
                    throw CancellationException("Publication authority retired")
                localPublicationAuthority = captured.authenticatedAuthority
                localPublicationGeneration++
            }) throw CancellationException("Publication owner retired")
    }

    suspend fun admitFavoriteWrite(packageInfo: VerifiedHxpPackage, lease: SourceFavoriteWriteLease) {
        val registered = synchronized(favoriteWrites) { favoriteWrites[lease.requestId] }
            ?: throw SourceProjectionException(SourceFailureCodeV1.CANCELLED)
        val captured = registered.second
        captured.admit()
        if (registered.first !== lease || captured.active.packageInfo.packageSha256 != packageInfo.packageSha256 ||
            packageInfo.publisherIdentity !is HxpPublisherIdentity.Signed || lease.packageSha256 != captured.lease.packageSha256 ||
            lease.effectiveGrantFingerprint != captured.lease.effectiveGrantFingerprint || lease.ownerGeneration != captured.lease.ownerGeneration ||
            lease.credentialRevision != captured.lease.credentialRevision || !lease.matchesCredentialAuthority(captured.hmac) ||
            lease.accountId != captured.authenticatedAuthority?.accountId || captured.authenticatedAuthority == null ||
            statusAuthority != captured.authenticatedAuthority ||
            (packageInfo.sourcePolicy?.favorites?.writeIdentity == null && lease.accountId == null) ||
            (packageInfo.sourcePolicy?.favorites?.writeIdentity != null && lease.nativeCookieCustody == null) ||
            (if (lease.desiredPresent) packageInfo.sourcePolicy?.favorites?.add else packageInfo.sourcePolicy?.favorites?.remove) == null ||
            "remote-library:write:${if (lease.desiredPresent) "add" else "remove"}" !in packageInfo.effectiveCapabilities
        ) throw SourceProjectionException(SourceFailureCodeV1.CANCELLED)
        lease.nativeCookieCustody?.admit()
        val policy = withContext(Dispatchers.IO) { library.sourceRemotePolicy(lease.sourceId) }
        captured.admit()
        lease.nativeCookieCustody?.admit()
        if (policy == null || policy.trustedPublisherFingerprint != packageInfo.publisherFingerprint ||
            policy.capabilitySetFingerprint != lease.effectiveGrantFingerprint ||
            (if (lease.desiredPresent) !policy.addWritebackEnabled else !policy.removeWritebackEnabled))
            throw SourceProjectionException(SourceFailureCodeV1.ACCESS_DENIED)
    }

    /** Called only from the confirmation of the captured direct-user request. Account refresh never enables it. */
    suspend fun authorizeFavoriteWrite(expectedPackage: VerifiedHxpPackage, present: Boolean, directUserLease: SourceFavoriteWriteLease): Boolean {
        var allowed = false
        action {
            val captured = capture()
            if (synchronized(favoriteActionRevisions) { favoriteActionRevisions[directUserLease] } != captured.sourceEnabledRevision)
                throw SourceOptionRetired("source-disabled")
            if (captured.lease.packageSha256 != expectedPackage.packageSha256 ||
                captured.lease.effectiveGrantFingerprint != expectedPackage.effectiveGrantFingerprint)
                throw SourceProjectionException(SourceFailureCodeV1.CANCELLED)
            if (captured.active.packageInfo.sourcePolicy?.favorites?.writeIdentity != null && directUserLease.nativeCookieCustody == null)
                throw SourceProjectionException(SourceFailureCodeV1.CANCELLED)
            directUserLease.nativeCookieCustody?.admit()
            freshAccount(captured, cookieCustody = directUserLease.nativeCookieCustody)
            directUserLease.nativeCookieCustody?.admit()
            if (!matchesFavoriteAction(captured, directUserLease) || directUserLease.desiredPresent != present)
                throw SourceProjectionException(SourceFailureCodeV1.CANCELLED)
            if (favoriteWriteUnavailableReason(expectedPackage, present) != null) throw SourceProjectionException(SourceFailureCodeV1.UNSUPPORTED)
            captured.admit()
            allowed = withContext(NonCancellable + Dispatchers.IO) {
                SourceGatewayFactory.withSourcePublication(context) {
                    library.authorizeNativeFavoriteWrite(captured.lease.sourceId, requireNotNull(expectedPackage.publisherFingerprint),
                        captured.lease.effectiveGrantFingerprint, present) {
                        captured.admit()
                        directUserLease.nativeCookieCustody?.admit()
                        if (statusAuthority != captured.authenticatedAuthority) throw SourceProjectionException(SourceFailureCodeV1.CANCELLED)
                    }
                }
            }
            captured.admit()
            loadFavoriteWritePermissions(captured)
            if (!allowed) throw SourceProjectionException(SourceFailureCodeV1.ACCESS_DENIED)
        }
        return allowed
    }

    suspend fun favoriteWriteAuthorized(sourceId: String, present: Boolean): Boolean {
        return try {
            val captured = capture()
            if (captured.lease.sourceId != sourceId) return false
            freshAccount(captured)
            loadFavoriteWritePermissions(captured)
            favoriteWriteUnavailableReason(captured.active.packageInfo, present) == null &&
                (if (present) favoriteWritePermissions?.addWritebackEnabled else favoriteWritePermissions?.removeWritebackEnabled) == true
        } catch (_: HostCookieMetadataRequiredException) {
            requireCookieMetadataCompletion()
            false
        }
    }

    suspend fun setFavorite(book: SourceBookSummary, present: Boolean, directUserLease: SourceFavoriteWriteLease): RemoteMutationUiResult {
        val lease = directUserLease
        if (lease.sourceId != book.identity.sourceId || lease.bookId != book.identity.remoteBookId || lease.desiredPresent != present)
            return RemoteMutationUiResult.Failure("favorite-owner-retired")
        return favoriteMutationMutex.withLock {
        var outcome: RemoteMutationUiResult = RemoteMutationUiResult.Cancelled
        action(mutation = true) {
            val captured = capture()
            if (synchronized(favoriteActionRevisions) { favoriteActionRevisions[lease] } != captured.sourceEnabledRevision)
                throw SourceOptionRetired("source-disabled")
            if (captured.lease.sourceId != book.identity.sourceId) throw SourceProjectionException(SourceFailureCodeV1.CANCELLED)
            if (captured.active.packageInfo.sourcePolicy?.favorites?.writeIdentity != null && lease.nativeCookieCustody == null)
                throw SourceProjectionException(SourceFailureCodeV1.CANCELLED)
            lease.nativeCookieCustody?.admit()
            val observation = freshAccount(captured, cookieCustody = lease.nativeCookieCustody)
            lease.nativeCookieCustody?.admit()
            if (!matchesFavoriteAction(captured, lease)) throw SourceProjectionException(SourceFailureCodeV1.CANCELLED)
            loadFavoriteWritePermissions(captured)
            favoriteWriteUnavailableReason(captured.active.packageInfo, present)?.let {
                throw SourceProjectionException(SourceFailureCodeV1.UNSUPPORTED)
            }
            val existing = library.bookReconciliation(book.identity.sourceId, book.identity.remoteBookId)
            captured.admit()
            if (existing?.state in setOf(RemoteReconciliationState.PENDING_USER_ACTION, RemoteReconciliationState.IN_FLIGHT, RemoteReconciliationState.UNRESOLVED)) {
                outcome = RemoteMutationUiResult.Unresolved
                return@action
            }
            if (observation.accountId != lease.accountId) throw SourceProjectionException(SourceFailureCodeV1.CANCELLED)
            synchronized(favoriteWrites) { favoriteWrites[lease.requestId] = lease to captured }
            var recordId: String? = null
            var accepted = false
            var settled = false
            suspend fun settle(result: SourceFavoriteWriteResult?) = withContext(NonCancellable + Dispatchers.IO) {
                if (settled) return@withContext
                val id = recordId ?: return@withContext
                require(result == null || result.lease === lease)
                var confirmed = false
                if (result is SourceFavoriteWriteResult.Confirmed) {
                    confirmed = try {
                        SourceGatewayFactory.withSourcePublication(context) {
                            library.confirmNativeFavoriteMutation(id, book.identity, if (present) "ADD" else "REMOVE", accepted, Instant.now()) {
                                admitFavoriteWrite(captured.active.packageInfo, lease)
                                result.admit()
                            }
                        }
                    } catch (_: CancellationException) { false }
                    catch (_: SourceProjectionException) { false }
                }
                if (confirmed) outcome = RemoteMutationUiResult.Confirmed
                else if (accepted || result is SourceFavoriteWriteResult.Unresolved || (result is SourceFavoriteWriteResult.Confirmed && result.changed)) {
                    if (!accepted) check(library.transitionRemoteMutation(id, RemoteReconciliationState.PENDING_USER_ACTION, RemoteReconciliationState.IN_FLIGHT, Instant.now()))
                    accepted = true
                    check(library.transitionRemoteMutation(id, RemoteReconciliationState.IN_FLIGHT, RemoteReconciliationState.UNRESOLVED, Instant.now(),
                        (result as? SourceFavoriteWriteResult.Unresolved)?.reason?.wireValue ?: "captured-owner-retired"))
                    outcome = RemoteMutationUiResult.Unresolved
                } else {
                    check(library.transitionRemoteMutation(id, RemoteReconciliationState.PENDING_USER_ACTION, RemoteReconciliationState.CANCELLED, Instant.now()))
                }
                settled = true
            }
            try {
                admitFavoriteWrite(captured.active.packageInfo, lease)
                withContext(NonCancellable + Dispatchers.IO) {
                    captured.admit()
                    recordId = library.beginRemoteMutation(RemoteMutationRequest(mergeLibraryBook(library.book(book.identity), book, Instant.now()),
                        operation = if (present) "ADD" else "REMOVE", packageDigest = lease.packageSha256,
                        packageVersion = lease.packageVersion, capabilitySetFingerprint = lease.effectiveGrantFingerprint,
                        registryGeneration = lease.ownerGeneration, startedAt = Instant.now(), pinLocalBook = false,
                        credentialAuthority = favoriteRecordAuthority(captured, lease.nativeCookieCustody?.authority), credentialStorageRevision = captured.revisions, accountId = lease.accountId,
                        writeIdentityMode = captured.active.packageInfo.sourcePolicy?.favorites?.writeIdentity?.mode ?: "stable-site-account",
                        capturedOwnerGeneration = lease.ownerGeneration))
                }
                val token = lease.directActionToken(onAccept = {
                    withContext(NonCancellable + Dispatchers.IO) {
                        val recorded = try {
                            SourceGatewayFactory.withSourcePublication(context) {
                                library.transitionNativeFavoriteMutation(requireNotNull(recordId), RemoteReconciliationState.PENDING_USER_ACTION,
                                    RemoteReconciliationState.IN_FLIGHT, Instant.now(),
                                    expectedSourceEnabledRevision = captured.sourceEnabledRevision) { admitFavoriteWrite(captured.active.packageInfo, lease) }
                            }
                        } catch (_: SourceOptionRetired) { false }
                        if (recorded) {
                            accepted = true
                            captured.mutationAccepted = true
                        }
                        recorded
                    }
                }, onSettle = ::settle)
                withContext(Dispatchers.IO) { captured.client.setFavorite(book.identity, present, token) }
                // Settlement is unconditional; mirror publication is a separate current-owner read.
                val options = withContext(Dispatchers.IO) { library.sourceRemotePolicy(book.identity.sourceId) }
                if (outcome == RemoteMutationUiResult.Confirmed) {
                    if (options?.sourceEnabled != false && options?.favoritesPullEnabled != false &&
                        (options?.sourceEnabledRevision ?: 0L) == captured.sourceEnabledRevision &&
                        (options?.favoritesPullRevision ?: 0L) == captured.favoritesPullRevision) {
                        pullFavorites(captured, cookieCustody = lease.nativeCookieCustody)
                    }
                    receipt = context.getString(if (present) R.string.modern_source_favorite_added else R.string.modern_source_favorite_removed)
                } else receipt = context.getString(R.string.modern_source_favorite_unresolved)
            } finally {
                settle(null)
                synchronized(favoriteWrites) { favoriteWrites.remove(lease.requestId) }
                withContext(NonCancellable) {
                    if (canPublishFavoriteResult(book.identity)) {
                        reloadUnresolvedFavorites(captured)
                        if (recordId != null) markLocalPublication(captured)
                    }
                }
            }
        }
        if (failure != null && outcome != RemoteMutationUiResult.Unresolved && outcome != RemoteMutationUiResult.Confirmed)
            RemoteMutationUiResult.Failure(requireNotNull(failure)) else outcome
    }
    }

    /** Safe user-requested reconciliation never mints a token or calls a mutation API. */
    suspend fun reconcileFavorite(book: SourceBookSummary, options: SourceRemotePolicy): RemoteMutationUiResult {
        if (options.sourceId != book.identity.sourceId) return RemoteMutationUiResult.Failure("favorite-owner-retired")
        if (!options.sourceEnabled) return RemoteMutationUiResult.Failure("source-disabled")
        if (!options.favoritesPullEnabled) return RemoteMutationUiResult.Failure("favorites-pull-disabled")
        val active = sessions.active()
        return favoriteMutationMutex.withLock {
            var outcome: RemoteMutationUiResult = RemoteMutationUiResult.Unresolved
            action(favoritesPull = true) {
                val captured = capture()
                if (captured.active != active || captured.lease.sourceId != book.identity.sourceId)
                    throw SourceProjectionException(SourceFailureCodeV1.CANCELLED)
                if (captured.sourceEnabledRevision != options.sourceEnabledRevision)
                    throw SourceOptionRetired("source-disabled")
                if (captured.favoritesPullRevision != options.favoritesPullRevision)
                    throw SourceOptionRetired("favorites-pull-disabled")
                pullFavorites(captured)
                if (reconcileFavoriteRecords(captured, book.identity.remoteBookId) == 0) return@action
                outcome = RemoteMutationUiResult.Confirmed
                receipt = context.getString(R.string.modern_source_favorite_reconciled)
            }
            if (failure != null) RemoteMutationUiResult.Failure(requireNotNull(failure)) else outcome
        }
    }

    private suspend fun reconcileFavoriteRecords(captured: Captured, bookId: String? = null): Int {
        val authority = captured.authenticatedAuthority ?: throw SourceProjectionException(SourceFailureCodeV1.LOGIN_REQUIRED)
        val packageInfo = captured.active.packageInfo
        val mode = packageInfo.sourcePolicy?.favorites?.writeIdentity?.mode ?: "stable-site-account"
        if (packageInfo.publisherIdentity !is HxpPublisherIdentity.Signed || (mode == "stable-site-account" && authority.accountId == null)) return 0
        val admitReadback = captured.favoriteReadbackAdmission ?: throw SourceProjectionException(SourceFailureCodeV1.INCOMPLETE)
        admitReadback()
        val recordAuthority = captured.favoriteReadbackAuthority ?: throw SourceProjectionException(SourceFailureCodeV1.INCOMPLETE)
        val records = withContext(Dispatchers.IO) { library.unresolvedReconciliationsForSource(captured.lease.sourceId) }
        var confirmed = 0
        for (record in records) {
            if ((bookId != null && record.remoteBookId != bookId) || record.packageDigest != captured.lease.packageSha256 ||
                record.capabilitySetFingerprint != captured.lease.effectiveGrantFingerprint || record.credentialAuthority != recordAuthority ||
                record.credentialStorageRevision != captured.revisions || record.accountId != authority.accountId || record.writeIdentityMode != mode ||
                record.capturedOwnerGeneration == null) continue
            val desired = when (record.operation.uppercase()) { "ADD" -> true; "REMOVE" -> false; else -> continue }
            if (favorites.any { it.identity.remoteBookId == record.remoteBookId } != desired) continue
            captured.admit()
            withContext(NonCancellable + Dispatchers.IO) {
                SourceGatewayFactory.withSourcePublication(context) {
                    check(library.transitionNativeFavoriteMutation(record.id, RemoteReconciliationState.UNRESOLVED, RemoteReconciliationState.CONFIRMED, Instant.now()) {
                        captured.admit()
                        admitReadback()
                        if (statusAuthority != authority) throw SourceProjectionException(SourceFailureCodeV1.CANCELLED)
                    })
                }
            }
            confirmed++
        }
        captured.admit()
        reloadUnresolvedFavorites(captured)
        return confirmed
    }

    private suspend fun reloadUnresolvedFavorites(captured: Captured) {
        val records = withContext(Dispatchers.IO) { library.unresolvedReconciliationsForSource(captured.lease.sourceId) }
        captured.admit()
        unresolvedFavoriteOperations = records.associate { it.remoteBookId to it.operation }
    }

    fun retire() {
        operationJob?.cancel()
        operationJob = null
        operationSerial++
        clearReadVerification()
        cookieMetadataRequirement = null
        cookieMetadataPromptVisible = false
        cookieMetadataProviderUnsupported = false
        verificationNavigationBlocked = false
        readFailureOwner = null
        visibleAuthority = null
        statusAuthority = null
        favoriteSnapshotAuthority = null
        favoriteSnapshotCookieAdmission = null
        historySnapshotAuthority = null
        historySnapshotCookieAdmission = null
        historyImportPublication = null
        authorityGeneration++
        synchronized(nativeDirectories) { nativeDirectories.clear(); directoryRequests.clear() }
        normalizedPartition = null
        retirement++
        homeGeneration++
        readGeneration++
        homeRead = null
        homeTabs.clear()
        homeCacheGeneration++
        homeNavigation = null
        homePrimary = null
        homePendingSelections = null
        homeEvidence = null
        pendingHomeReadRetry = null
        home = null
        favoriteSnapshotBooks = emptyList()
        favoriteSnapshotRevisions = emptyMap()
        favoriteWritePermissions = null
        unresolvedFavoriteOperations = emptyMap()
        historySnapshotItems = emptyList()
        accountName = null
        authenticated = false
        accountState = null
        working = false
        failure = null
        receipt = null
        favoriteSnapshotObservedAt = null
        historySnapshotObservedAt = null
        boundSource = null
    }

    private data class Captured(
        val active: ActiveSourceSession, val client: SourceExtensionClient,
        val hmac: String, val revisions: String, val retirement: Long,
        val authority: ProtectedSourceAuthority?, val lease: SourceReadLease,
        val admit: suspend () -> Unit,
        var authenticatedAuthority: ProtectedSourceAuthority? = null,
        var favoriteReadbackAdmission: (suspend () -> Unit)? = null,
        var favoriteReadbackAuthority: String? = null,
        val sourceEnabledRevision: Long,
        val favoritesPullRevision: Long,
        var mutationAccepted: Boolean = false,
        var favoritesPullRequired: Boolean = false,
    )

    private fun revisions(packageInfo: VerifiedHxpPackage): String = SourceGatewayFactory.credentialStorageRevision(context, packageInfo)

    private fun favoriteRecordAuthority(captured: Captured, wireAuthority: String?): String {
        if (captured.active.packageInfo.sourcePolicy?.favorites?.writeIdentity == null) return captured.hmac
        val wire = wireAuthority ?: throw SourceProjectionException(SourceFailureCodeV1.INCOMPLETE)
        return SourceSearchStore.digest("native-favorite-session-v3\u0000${captured.hmac}\u0000$wire")
    }

    private fun historyRecordAuthority(captured: Captured, wireAuthority: String?): String {
        if (captured.active.packageInfo.sourcePolicy?.favorites?.writeIdentity == null) return captured.hmac
        val wire = wireAuthority ?: throw SourceProjectionException(SourceFailureCodeV1.INCOMPLETE)
        return SourceSearchStore.digest("native-history-session-v3\u0000${captured.hmac}\u0000$wire")
    }

    /** Saved-data ownership is separate from generic browser-backed account/status authority. */
    private suspend fun captureSavedData(captureNative: (SourceExtensionClient) -> ProtectedSourceCookieCustody?,
        requireSourceEnabled: Boolean = true): Pair<Captured, ProtectedSourceCookieCustody?> {
        val active = sessions.active() ?: throw CancellationException("Source owner retired")
        val client = sessions.clientFor(active)?.projections ?: throw SourceProjectionException(SourceFailureCodeV1.UNSUPPORTED)
        // Synchronous native capture precedes generic capture IO and any account refresh.
        val custody = captureNative(client)
        val captured = capture(requireSourceEnabled)
        if (captured.active != active || captured.client !== client) throw CancellationException("Saved source owner retired")
        admitSavedData(captured, custody)
        return captured to custody
    }

    private suspend fun admitSavedData(captured: Captured, custody: ProtectedSourceCookieCustody?) {
        if (captured.active.packageInfo.sourcePolicy?.favorites?.writeIdentity != null && custody == null)
            throw SourceProjectionException(SourceFailureCodeV1.INCOMPLETE)
        custody?.admit()
        captured.admit()
        custody?.admit()
    }

    private suspend fun capture(requireSourceEnabled: Boolean = true): Captured = withContext(Dispatchers.IO) {
        val trace = SourceReadTrace.current()
        trace?.begin(SourceReadTrace.Stage.AUTHORITY_CAPTURE)
        val active = sessions.active() ?: throw CancellationException("Source owner retired")
        val packageInfo = active.packageInfo
        val client = sessions.clientFor(active)?.projections ?: throw SourceProjectionException(SourceFailureCodeV1.UNSUPPORTED)
        val grant = packageInfo.effectiveGrantFingerprint ?: throw SourceProjectionException(SourceFailureCodeV1.UNSUPPORTED)
        val sourceId = packageInfo.manifest.sourceId.value
        operationSourceId = sourceId
        val options = library.sourceRemotePolicy(sourceId)
        if (requireSourceEnabled && options?.sourceEnabled == false) throw SourceOptionRetired("source-disabled")
        val sourceRevision = options?.sourceEnabledRevision ?: 0L
        val pullRevision = options?.favoritesPullRevision ?: 0L
        val hmac = SourceGatewayFactory.searchCredentialAuthority(context, packageInfo)
        val revision = revisions(packageInfo)
        val session = sessions.clientFor(active)
        if (session?.credentialAuthority != hmac || session?.credentialStorageRevision != revision) {
            withContext(Dispatchers.Main.immediate) {
                home = null; favoriteSnapshotBooks = emptyList(); historySnapshotItems = emptyList(); statusAuthority = null
                homeRead = null; homeTabs.clear(); homeNavigation = null; homePrimary = null
                homeCacheGeneration++
                homeEvidence = null
                clearReadVerification()
                favoriteSnapshotRevisions = emptyMap()
                favoriteSnapshotAuthority = null; favoriteSnapshotCookieAdmission = null
                historySnapshotAuthority = null; historySnapshotCookieAdmission = null
                historyImportPublication = null
                favoriteSnapshotObservedAt = null; historySnapshotObservedAt = null; accountName = null; accountState = null; authenticated = false
            }
            throw SourceProjectionException(SourceFailureCodeV1.SESSION_EXPIRED)
        }
        val nativeRevision = synchronized(credentialRevisions) {
            val old = credentialRevisions[sourceId]
            if (old?.first == revision) old.second else ((old?.second ?: 0L) + 1L).also {
                credentialRevisions[sourceId] = revision to it
            }
        }
        val capturedRetirement = retirement
        val availability = library.sourceAvailability(sourceId) ?: throw CancellationException("Source unavailable")
        val owner = epoch + active.ownerGeneration
        var captured: Captured? = null
        val admission: suspend () -> Unit = {
            SourceReadTrace.current()?.begin(SourceReadTrace.Stage.AUTHORITY_ADMISSION)
            currentCoroutineContext().ensureActive()
            withContext(Dispatchers.IO) {
                if (requireSourceEnabled && (captured?.mutationAccepted != true || captured?.favoritesPullRequired == true)) {
                    val current = library.sourceRemotePolicy(sourceId)
                    if (current?.sourceEnabled == false || (current?.sourceEnabledRevision ?: 0L) != sourceRevision)
                        throw SourceOptionRetired("source-disabled")
                    if (captured?.favoritesPullRequired == true &&
                        (current?.favoritesPullEnabled == false || (current?.favoritesPullRevision ?: 0L) != pullRevision))
                        throw SourceOptionRetired("favorites-pull-disabled")
                }
                if (retirement != capturedRetirement || sessions.clientFor(active)?.projections !== client ||
                    SourceGatewayFactory.searchCredentialAuthority(context, packageInfo) != hmac || revisions(packageInfo) != revision ||
                    library.sourceAvailability(sourceId) != availability || !availability.available ||
                    packageInfo.effectiveGrantFingerprint != grant
                ) throw CancellationException("Source authority retired")
            }
            SourceReadTrace.current()?.pass(SourceReadTrace.Stage.AUTHORITY_ADMISSION)
        }
        admission()
        val authority = hmac.takeIf { it != "anonymous" }?.let {
            ProtectedSourceAuthority(sourceId, packageInfo.packageSha256, grant, it, revision, owner)
        }
        withContext(Dispatchers.Main.immediate) {
            if (visibleAuthority != authority) {
                authorityGeneration++
                clearReadVerification()
                favoriteSnapshotBooks = emptyList()
                favoriteSnapshotRevisions = emptyMap()
                favoriteSnapshotAuthority = null; favoriteSnapshotCookieAdmission = null
                historySnapshotAuthority = null; historySnapshotCookieAdmission = null
                historyImportPublication = null
                historySnapshotItems = emptyList()
                accountName = null
                accountState = null
                authenticated = false
                favoriteSnapshotObservedAt = null
                historySnapshotObservedAt = null
                visibleAuthority = authority
                statusAuthority = null
            }
        }
        trace?.pass(SourceReadTrace.Stage.AUTHORITY_CAPTURE)
        Captured(active, client, hmac, revision, capturedRetirement, authority,
            SourceReadLease(sourceId, packageInfo.packageSha256, grant, nativeRevision, owner, hmac, admission), admission,
            sourceEnabledRevision = sourceRevision, favoritesPullRevision = pullRevision).also { captured = it }
    }

    /** Local normalized mirror read: no network request and no unowned legacy row fallback. */
    suspend fun libraryMirrorSnapshot(sourceId: String): org.tsuyomi.shared.librarydomain.RemoteMirrorSnapshot? {
        val active = sessions.active()
        if (active == null || active.packageInfo.manifest.sourceId.value != sourceId || active.packageInfo.sourcePolicy == null)
            return null
        return try {
            val (captured, custody) = captureSavedData(SourceExtensionClient::captureFavoriteCookieCustody, requireSourceEnabled = false)
            val proof = captured.authority?.copy(
                credentialAuthorityHmac = favoriteRecordAuthority(captured, custody?.authority)) ?: return null
            val snapshot = SourceGatewayFactory.withSourcePublication(context) {
                library.retainedProtectedFavoritesSnapshot(proof) { admitSavedData(captured, custody) }
            }?.second
            admitSavedData(captured, custody)
            snapshot
        } catch (_: HostCookieMetadataRequiredException) {
            withContext(Dispatchers.Main.immediate) { requireCookieMetadataCompletion() }
            null
        } catch (_: CancellationException) {
            currentCoroutineContext().ensureActive()
            null
        } catch (_: SourceProjectionException) { null }
    }

    /** Durable package/grant/credential partition; live owner and credential admission remains separate. */
    fun normalizedAuthority(active: ActiveSourceSession): String? {
        val packageInfo = active.packageInfo
        if (packageInfo.sourcePolicy == null) return null
        val session = sessions.clientFor(active) ?: throw CancellationException("Source cache owner retired")
        if (session.credentialAuthority != SourceGatewayFactory.searchCredentialAuthority(context, packageInfo) ||
            session.credentialStorageRevision != revisions(packageInfo)) throw CancellationException("Source cache credentials retired")
        normalizedPartition?.takeIf { it.first == active }?.let { return it.second }
        val digest = java.security.MessageDigest.getInstance("SHA-256").digest(
            "${packageInfo.packageSha256}\u0000${packageInfo.effectiveGrantFingerprint}\u0000${session.credentialAuthority}\u0000${session.credentialStorageRevision}".encodeToByteArray())
            .joinToString("") { "%02x".format(it.toInt() and 255) }
        normalizedPartition = active to digest
        return digest
    }

    /** Shared real lease seam for the separate forum adapter. */
    internal val readRetirement: Long get() = retirement
    suspend fun sourceReadLease(expectedPackage: VerifiedHxpPackage, requireSourceEnabledAtCapture: Boolean = true,
        additionalAdmission: suspend () -> Unit = {}): SourceReadLease {
        val captured = capture(requireSourceEnabled = requireSourceEnabledAtCapture)
        if (captured.active.packageInfo.packageSha256 != expectedPackage.packageSha256 ||
            captured.active.packageInfo.effectiveGrantFingerprint != expectedPackage.effectiveGrantFingerprint)
            throw SourceProjectionException(SourceFailureCodeV1.CANCELLED)
        val admission: suspend () -> Unit = {
            captured.admit()
            if (!requireSourceEnabledAtCapture) {
                val options = library.sourceRemotePolicy(captured.lease.sourceId)
                if (options?.sourceEnabled == false || (options?.sourceEnabledRevision ?: 0L) != captured.sourceEnabledRevision)
                    throw SourceOptionRetired("source-disabled")
            }
            additionalAdmission()
        }
        // A local forum cache owner may be captured while disabled; its first network use may not.
        if (requireSourceEnabledAtCapture) admission() else captured.admit()
        return SourceReadLease(captured.lease.sourceId, captured.lease.packageSha256,
            captured.lease.effectiveGrantFingerprint, captured.lease.credentialRevision,
            captured.lease.ownerGeneration, captured.hmac, admission)
    }

    suspend fun recognizedBookUrlV1(expectedPackage: VerifiedHxpPackage, url: String): org.tsuyomi.source.extensionmanager.SourceRecognizedBookUrlV1? {
        val captured = capture()
        if (captured.active.packageInfo.packageSha256 != expectedPackage.packageSha256 ||
            captured.active.packageInfo.effectiveGrantFingerprint != expectedPackage.effectiveGrantFingerprint) return null
        val recognized = captured.client.recognizedBookUrlV1(url)
        captured.admit()
        return recognized
    }

    suspend fun nativeReadLease(expectedPackage: VerifiedHxpPackage, operation: SourcePolicyNativeReadOperation,
        remoteBookId: String, chapter: org.tsuyomi.shared.sourcecontract.SourceChapter?): SourceReadLease {
        val captured = capture()
        if (captured.active.packageInfo.packageSha256 != expectedPackage.packageSha256 ||
            captured.active.packageInfo.effectiveGrantFingerprint != expectedPackage.effectiveGrantFingerprint)
            throw SourceProjectionException(SourceFailureCodeV1.CANCELLED)
        if (operation == SourcePolicyNativeReadOperation.SEARCH || operation == SourcePolicyNativeReadOperation.SEARCH_AUTHOR) {
            if (remoteBookId.isNotEmpty() || chapter != null) throw SourceProjectionException(SourceFailureCodeV1.INVALID_INPUT)
            captured.admit()
            return captured.lease
        }
        val book = BookIdentity.Remote(expectedPackage.manifest.sourceId.value, remoteBookId)
        when (operation) {
            SourcePolicyNativeReadOperation.DIRECTORY -> synchronized(nativeDirectories) { directoryRequests[book] = captured }
            SourcePolicyNativeReadOperation.CHAPTER -> {
                val admitted = synchronized(nativeDirectories) { nativeDirectories[book] }
                    ?: throw SourceProjectionException(SourceFailureCodeV1.INCOMPLETE)
                admitted.first.admit()
                if (chapter == null || admitted.second.chapters.none { it == chapter })
                    throw SourceProjectionException(SourceFailureCodeV1.INVALID_INPUT)
            }
            SourcePolicyNativeReadOperation.DETAIL, SourcePolicyNativeReadOperation.UPDATE_CHECK -> Unit
            else -> throw SourceProjectionException(SourceFailureCodeV1.UNSUPPORTED)
        }
        captured.admit()
        return captured.lease
    }

    suspend fun recordNativeDirectory(directory: org.tsuyomi.shared.sourcecontract.SourceDirectory) {
        val captured = synchronized(nativeDirectories) { directoryRequests.remove(directory.bookIdentity) } ?: return
        captured.admit()
        synchronized(nativeDirectories) { nativeDirectories[directory.bookIdentity] = captured to directory }
    }

    suspend fun ensureNativeChapter(book: BookIdentity.Remote, chapter: org.tsuyomi.shared.sourcecontract.SourceChapter) = nativeProjection {
        val captured = capture()
        if (captured.active.packageInfo.manifest.sourceId.value != book.sourceId) throw SourceProjectionException(SourceFailureCodeV1.INVALID_INPUT)
        val declared = captured.active.packageInfo.sourcePolicy?.nativeReads?.routes
            ?.any { it.operation == SourcePolicyNativeReadOperation.CHAPTER } == true
        if (!declared) return@nativeProjection
        val retained = synchronized(nativeDirectories) { nativeDirectories[book] }
        if (retained != null) { retained.first.admit(); if (retained.second.chapters.any { it == chapter }) return@nativeProjection }
        val directory = withContext(Dispatchers.IO) { captured.client.directory(book.remoteBookId, offlineOnly = false) }
        captured.admit()
        if (directory.bookIdentity != book) throw SourceProjectionException(SourceFailureCodeV1.MALFORMED)
        recordNativeDirectory(directory)
        if (directory.chapters.none { it == chapter }) throw SourceProjectionException(SourceFailureCodeV1.INVALID_INPUT)
    }

    private fun acceptAccount(captured: Captured, observation: SourceAccountObservation) {
        val proof = captured.authority?.takeIf { observation.state == "authenticated" }?.copy(accountId = observation.accountId)
        if (statusAuthority != proof) authorityGeneration++
        if (statusAuthority != null && statusAuthority != proof) {
            favoriteSnapshotBooks = emptyList(); historySnapshotItems = emptyList(); favoriteSnapshotObservedAt = null; historySnapshotObservedAt = null
            favoriteSnapshotRevisions = emptyMap()
            favoriteSnapshotAuthority = null; favoriteSnapshotCookieAdmission = null
            historySnapshotAuthority = null; historySnapshotCookieAdmission = null
            historyImportPublication = null
        }
        captured.authenticatedAuthority = proof
        statusAuthority = proof
        accountName = observation.displayName
        accountState = observation.state
        authenticated = observation.state == "authenticated"
    }

    private suspend fun freshAccount(captured: Captured, allowReadVerification: Boolean = false,
        cookieCustody: ProtectedSourceCookieCustody? = null): SourceAccountObservation {
        val trace = SourceReadTrace.current()
        trace?.begin(SourceReadTrace.Stage.ACCOUNT_PREREQUISITE)
        val observation = withContext(Dispatchers.IO) { captured.client.accountStatusV1(captured.lease, allowReadVerification, cookieCustody) }
        captured.admit()
        cookieCustody?.admit()
        trace?.begin(SourceReadTrace.Stage.ACCOUNT_PUBLICATION)
        acceptAccount(captured, observation)
        trace?.pass(SourceReadTrace.Stage.ACCOUNT_PUBLICATION)
        trace?.begin(SourceReadTrace.Stage.ACCOUNT_PREREQUISITE)
        if (!authenticated || captured.authority == null) throw SourceProjectionException(SourceFailureCodeV1.LOGIN_REQUIRED)
        trace?.pass(SourceReadTrace.Stage.ACCOUNT_PREREQUISITE)
        return observation
    }

    private suspend fun action(failureCode: String? = null, recoverySurface: String? = null, recoveryOwnerId: String? = null,
        mutation: Boolean = false, favoritesPull: Boolean = false, block: suspend () -> Unit) {
        val job = currentCoroutineContext()[kotlinx.coroutines.Job]
        val previous = operationJob
        val serial = ++operationSerial
        operationJob = job
        operationSourceId = sessions.active()?.packageInfo?.manifest?.sourceId?.value
        operationIsPull = favoritesPull
        operationIsMutation = mutation
        operationIsHome = recoverySurface == "home"
        if (previous !== job) previous?.cancel()
        working = true
        failure = null
        cookieMetadataRequirement = null
        cookieMetadataPromptVisible = false
        cookieMetadataProviderUnsupported = false
        pendingHomeReadRetry = null
        readFailureOwner = null
        clearReadVerification()
        verificationNavigationBlocked = false
        receipt = null
        try {
            val traceOperation = when (recoverySurface) {
                "account" -> SourceReadTrace.Operation.ACCOUNT
                "favorites" -> SourceReadTrace.Operation.FAVORITES
                "history" -> SourceReadTrace.Operation.HISTORY
                "home" -> SourceReadTrace.Operation.HOME
                else -> null
            }
            // Capture the actual controller job above, outside the diagnostic coroutine scope.
            if (traceOperation == null) block() else SourceReadTrace.operation(traceOperation) {
                try { block() }
                catch (error: SourceProjectionException) {
                    SourceReadTrace.current()?.failure(SourceReadTrace.sourceReason(error.code.wireValue))
                    throw error
                }
            }
        }
        catch (retired: SourceOptionRetired) {
            if (serial == operationSerial) failure = retired.reason
        }
        catch (cancelled: CancellationException) {
            if (serial == operationSerial) failure = failureCode ?: "cancelled"
            throw cancelled
        }
        catch (_: HostCookieMetadataRequiredException) {
            if (serial == operationSerial) requireCookieMetadataCompletion()
        }
        catch (error: HostNetworkException) { if (serial == operationSerial) failure = failureCode ?: "network:${error.error.name}" }
        catch (error: SourceProjectionException) {
            if (serial == operationSerial) {
                failure = failureCode ?: error.code.wireValue
                verificationNavigationBlocked = recoverySurface == null ||
                    (error.code == SourceFailureCodeV1.VERIFICATION_REQUIRED && (error.readVerification == null || recoveryOwnerId == null))
                if (recoverySurface != null && recoveryOwnerId != null)
                    error.readVerification?.let { readRecovery = ReadRecovery(recoverySurface, recoveryOwnerId, it,
                        pendingHomeReadRetry.takeIf { recoverySurface == "home" }) }
            }
        }
        catch (error: SourceException) {
            if (serial == operationSerial) failure = failureCode ?: when (error.code) {
                SourceErrorCode.NETWORK_TIMEOUT -> "network:TIMEOUT"
                SourceErrorCode.NETWORK_OFFLINE -> "network:OFFLINE"
                SourceErrorCode.NETWORK_REDIRECT_DISALLOWED -> "network:REDIRECT_DISALLOWED"
                SourceErrorCode.NETWORK_RESPONSE_TOO_LARGE -> "network:RESPONSE_LIMIT"
                SourceErrorCode.ORIGIN_NOT_GRANTED -> "network:DISALLOWED_ORIGIN"
                else -> "source-failure"
            }
        }
        catch (_: Exception) { if (serial == operationSerial) failure = failureCode ?: "source-failure" }
        finally {
            if (serial == operationSerial) {
                if (failure != null) historyImportPublication = null
                if (failure != null && recoverySurface != null && recoveryOwnerId != null)
                    readFailureOwner = recoverySurface to recoveryOwnerId
                if (failure != null && recoverySurface == null) verificationNavigationBlocked = true
                if (recoverySurface == "home") {
                    if (pendingHomeReadRetry != null) homeAppendFailure = failure != null && pendingHomeReadRetry?.append == true && homeRead != null
                    else if (failure == null || homeRead == null) homeAppendFailure = false
                    homePrimary?.let { homeTabs[it]?.let { tab -> tab.failure = failure; tab.appendFailure = homeAppendFailure } }
                }
                pendingHomeReadRetry = null
                working = false
                operationJob = null
            }
        }
    }

    suspend fun loadHome(append: Boolean = false, selected: Map<String, String>? = null, recoveryOwnerId: String? = null) =
        readHome(append, selected ?: if (!append) homePendingSelections else null, recoveryOwnerId = recoveryOwnerId)

    /** Check before action: an obsolete viewport must not cancel the current foreground operation. */
    suspend fun appendHomeIfCurrent(page: SourceHomePageV2, recoveryOwnerId: String) {
        if (working || failure != null || home !== page || page.complete || page.nextCursor == null) return
        readHome(append = true, selected = page.selectedFilters, recoveryOwnerId = recoveryOwnerId)
    }

    /** Navigation survives a cold tab's loading/failure; only the active tab may own mounted content. */
    suspend fun selectHomePrimary(value: String, recoveryOwnerId: String? = null,
        expectedNavigation: SourceHomePageV2? = homeNavigation) {
        val navigation = expectedNavigation?.takeIf { homeNavigation === it } ?: return
        val primary = navigation.filters.firstOrNull() ?: return
        if (primary.options.none { it.value == value } || value == homePrimary) return
        val selected = resetHomeSelection(home ?: navigation, primary.id, value)
        if (working && operationIsHome && home == null) homePrimary?.let { key ->
            homeTabs[key]?.takeIf { it.page == null }?.failure = "cancelled"
        }
        homePrimary = value
        home = null
        homeRead = null
        homePendingSelections = homeTabs[value]?.selected ?: selected
        val cached = homeTabs[value]
        if (cached == null) {
            homeTabs[value] = HomeTab(selected)
            trimHomeTabs()
        }
        if (cached != null && (cached.page != null || cached.failure != null)) {
            action(recoverySurface = "home", recoveryOwnerId = recoveryOwnerId) {
                val serial = operationSerial
                val captured = cached.owner ?: homeEvidence ?: throw CancellationException("Home tab authority retired")
                val job = currentCoroutineContext()[kotlinx.coroutines.Job]
                captured.admit()
                val session = sessions.clientFor(captured.active) ?: throw CancellationException("Home source retired")
                if (!sessions.performWithCurrentClient(captured.active, session) {
                    job?.ensureActive()
                    if (session.projections !== captured.client || serial != operationSerial || homePrimary != value ||
                        captured.retirement != retirement) throw CancellationException("Home tab replaced")
                    homeRead = cached.read
                    home = cached.page
                    cached.page?.let { homeNavigation = it }
                    homePendingSelections = cached.selected
                    homeEvidence = captured
                    verificationNavigationBlocked = cached.failure == "verification-required"
                    failure = cached.failure
                    homeAppendFailure = cached.appendFailure
                    cached.page?.let { admitted ->
                        preferences.edit { putString(navigation.sourceId, JSONObject(admitted.selectedFilters).toString()) }
                    }
                }) throw CancellationException("Home source retired")
            }
        } else {
            readHome(false, homePendingSelections, navigation.sourceId to primary.id, recoveryOwnerId)
        }
    }

    private fun resetHomeSelection(page: SourceHomePageV2, filterId: String, value: String): Map<String, String> {
        val selected = (page.selectedFilters + (filterId to value)).toMutableMap()
        val reset = mutableSetOf<String>()
        fun applyResets(id: String) {
            page.filters.single { it.id == id }.resetFilters.forEach { target ->
                if (reset.add(target)) {
                    selected[target] = page.filters.single { it.id == target }.defaultValue
                    applyResets(target)
                }
            }
        }
        val filter = page.filters.single { it.id == filterId }
        if (value != (page.selectedFilters[filterId] ?: filter.defaultValue)) applyResets(filterId)
        return selected
    }

    suspend fun selectHomeFilter(page: SourceHomePageV2, filterId: String, value: String, recoveryOwnerId: String? = null) {
        if (home !== page) return
        if (page.filters.firstOrNull()?.id == filterId) {
            selectHomePrimary(value, recoveryOwnerId)
            return
        }
        val selected = resetHomeSelection(page, filterId, value)
        readHome(false, selected, page.sourceId to filterId, recoveryOwnerId)
    }

    private suspend fun readHome(append: Boolean, selected: Map<String, String>?, selectedFilter: Pair<String, String>? = null,
        recoveryOwnerId: String? = null, renewalRetry: HomeReadRetry? = null) = action(recoverySurface = "home", recoveryOwnerId = recoveryOwnerId) {
        homeAppendFailure = false
        val serial = operationSerial
        val previous = homeRead
        val evidence = homeRead?.first ?: homeEvidence
        if (append && renewalRetry == null && (previous == null || home == null)) throw SourceProjectionException(SourceFailureCodeV1.CURSOR_EXPIRED)
        if (append && renewalRetry == null && selected != null && selected != home?.selectedFilters) throw SourceProjectionException(SourceFailureCodeV1.INVALID_INPUT)
        val captured = if (append && renewalRetry == null) previous!!.first else capture()
        val sourceId = captured.active.packageInfo.manifest.sourceId.value
        if (selectedFilter != null && selectedFilter.first != sourceId) throw CancellationException("Home selection source retired")
        val generation = ++homeGeneration
        val job = currentCoroutineContext()[kotlinx.coroutines.Job]
        suspend fun admitCurrent() {
            captured.admit()
            currentCoroutineContext().ensureActive()
            if (serial != operationSerial || generation != homeGeneration || captured.retirement != retirement) throw CancellationException("Home query replaced")
        }
        val sameProof = evidence != null && evidence.client === captured.client &&
            evidence.active == captured.active && evidence.retirement == captured.retirement &&
            evidence.hmac == captured.hmac && evidence.revisions == captured.revisions &&
            evidence.lease.packageSha256 == captured.lease.packageSha256 &&
            evidence.lease.effectiveGrantFingerprint == captured.lease.effectiveGrantFingerprint &&
            evidence.lease.credentialRevision == captured.lease.credentialRevision &&
            evidence.lease.ownerGeneration == captured.lease.ownerGeneration &&
            evidence.sourceEnabledRevision == captured.sourceEnabledRevision
        var proof = (home ?: homeNavigation).takeIf { sameProof && renewalRetry == null }
        if (append && renewalRetry == null && (!sameProof || home?.sourceId != sourceId)) throw SourceProjectionException(SourceFailureCodeV1.CURSOR_EXPIRED)
        if (boundSource != sourceId) {
            home = null; homeRead = null; homeTabs.clear(); homeNavigation = null; homePrimary = null; homeEvidence = null; boundSource = sourceId
            homeCacheGeneration++
        } else if (!sameProof) homeRead = null
        if (selected != null && selected.size > 16) throw SourceProjectionException(SourceFailureCodeV1.INVALID_INPUT)
        val filters = selected?.toMap() ?: home?.takeIf { it.sourceId == sourceId }?.selectedFilters ?: savedFilters(sourceId)
        if (filters.size > 16) throw SourceProjectionException(SourceFailureCodeV1.INVALID_INPUT)
        var advancingPrevious = false
        val previousPage = if (append) renewalRetry?.previousPage ?: home else null
        val bootstraps = renewalRetry?.bootstraps?.toMutableSet() ?: mutableSetOf()
        suspend fun readPhysical(traversal: SourceHomeTraversal, phase: HomeReadPhase,
            consumesPrevious: Boolean = false): SourceHomePageV2 {
            admitCurrent()
            // The browser capability belongs to this physical probe/result, never its later intended query.
            pendingHomeReadRetry = HomeReadRetry(append, filters, phase,
                captured.client.homeContinuationV2(traversal), previousPage, bootstraps.toSet(), selectedFilter)
            val page = withContext(Dispatchers.IO) {
                if (consumesPrevious) advancingPrevious = true
                captured.client.homePageV2(traversal)
            }
            admitCurrent()
            return page
        }
        try {
            admitCurrent()
            var renewedTraversal: SourceHomeTraversal? = null
            var renewedPage: SourceHomePageV2? = null
            if (renewalRetry != null) {
                val traversal = captured.client.renewHomeV2(captured.lease, renewalRetry.continuation,
                    renewalRetry.renewalVerification ?: throw SourceProjectionException(SourceFailureCodeV1.CURSOR_EXPIRED))
                val page = readPhysical(traversal, renewalRetry.phase)
                if (renewalRetry.phase == HomeReadPhase.BOOTSTRAP) proof = page
                else { renewedTraversal = traversal; renewedPage = page }
            }
            if (renewedPage == null && filters.isNotEmpty() && proof == null) {
                // Cold restoration obtains choices without sending saved values to JS or publishing probes.
                val defaults = captured.client.beginHomeV2(captured.lease, emptyMap())
                proof = readPhysical(defaults, HomeReadPhase.BOOTSTRAP)
            }
            // Resume after the failed probe, retaining the bounded history so no earlier probe is repeated.
            while (renewedPage == null && filters.isNotEmpty()) {
                val observed = proof ?: throw SourceProjectionException(SourceFailureCodeV1.INVALID_INPUT)
                val declared = observed.filters.associateBy { it.id }
                if (!declared.keys.containsAll(filters.keys)) throw SourceProjectionException(SourceFailureCodeV1.INVALID_INPUT)
                val bootstrap = filters.toMutableMap()
                val contexts = filters.keys.associateWith(observed::optionContext)
                var changed: Boolean
                do {
                    changed = false
                    filters.forEach { (id, value) ->
                        val filter = declared.getValue(id)
                        if (value != filter.defaultValue && bootstrap[id] != filter.defaultValue &&
                            contexts.getValue(id).any { (parent, actual) ->
                                (bootstrap[parent] ?: declared.getValue(parent).defaultValue) != actual
                            }) { bootstrap[id] = filter.defaultValue; changed = true }
                    }
                } while (changed)
                if (bootstrap.any { (id, value) -> declared.getValue(id).options.none { it.value == value } })
                    throw SourceProjectionException(SourceFailureCodeV1.INVALID_INPUT)
                if (bootstrap == filters) break
                if (append && renewalRetry == null || bootstraps.size >= 15 || !bootstraps.add(bootstrap.toMap()))
                    throw SourceProjectionException(SourceFailureCodeV1.INVALID_INPUT)
                val coherent = captured.client.beginHomeV2(captured.lease, bootstrap)
                proof = readPhysical(coherent, HomeReadPhase.BOOTSTRAP)
            }
            if (append && renewalRetry == null && filters != home?.selectedFilters) throw SourceProjectionException(SourceFailureCodeV1.INVALID_INPUT)
            admitCurrent()
            if (renewedPage == null && selectedFilter?.second == "tag") {
                val option = proof?.filters?.singleOrNull { it.id == "tag" }?.options
                    ?.singleOrNull { it.value == filters["tag"] }
                    ?: throw SourceProjectionException(SourceFailureCodeV1.INVALID_INPUT)
                if (option.value.isNotBlank() && option.value != "all") tagUsage.recordSelection(sourceId, option.label)
            }
            val traversal = renewedTraversal ?: if (append) previous!!.second else
                captured.client.beginHomeV2(captured.lease, filters)
            val page = renewedPage ?: readPhysical(traversal, HomeReadPhase.RESULT,
                consumesPrevious = append && renewalRetry == null)
            val next = if (append) mergeHome(previousPage, page) else page
            val session = sessions.clientFor(captured.active) ?: throw CancellationException("Home source retired")
            if (session.projections !== captured.client || !sessions.performWithCurrentClient(captured.active, session) {
                job?.ensureActive()
                if (serial != operationSerial || generation != homeGeneration || captured.retirement != retirement) throw CancellationException("Home publication retired")
                // No suspension or bootstrap publication between final admission, saved choice and mounted Home.
                preferences.edit { putString(sourceId, JSONObject(page.selectedFilters).toString()) }
                homeRead = captured to traversal
                home = next
                homeNavigation = next
                homeEvidence = captured
                homePrimary = next.filters.firstOrNull()?.let { next.selectedFilters[it.id] ?: it.defaultValue }
                homePendingSelections = next.selectedFilters
                homePrimary?.let { homeTabs[it] = HomeTab(next.selectedFilters, next, homeRead) }
                trimHomeTabs()
            }) throw CancellationException("Home source retired")
        } catch (cancelled: CancellationException) {
            if (append && advancingPrevious) retireHomeTraversal(previous)
            // A live caller with retired cursor authority gets explicit refresh recovery, never page 1.
            currentCoroutineContext().ensureActive()
            if (append) {
                retireHomeTraversal(previous)
                throw SourceProjectionException(SourceFailureCodeV1.CURSOR_EXPIRED)
            }
            throw cancelled
        } catch (expired: SourceProjectionException) {
            if (append && expired.code in setOf(SourceFailureCodeV1.INVALID_INPUT, SourceFailureCodeV1.SESSION_EXPIRED,
                    SourceFailureCodeV1.CANCELLED, SourceFailureCodeV1.INCOMPLETE, SourceFailureCodeV1.CAPPED)) retireHomeTraversal(previous)
            if (append && (expired.code == SourceFailureCodeV1.INVALID_INPUT || expired.code == SourceFailureCodeV1.CANCELLED))
                throw SourceProjectionException(SourceFailureCodeV1.CURSOR_EXPIRED)
            throw expired
        }
    }

    private fun retireHomeTraversal(previous: Pair<Captured, SourceHomeTraversal>?) {
        if (previous == null) return
        if (homeRead === previous) homeRead = null
        homeTabs.values.forEach { if (it.read === previous) it.read = null }
    }

    private fun savedFilters(sourceId: String): Map<String, String> {
        val json = preferences.getString(sourceId, null) ?: return emptyMap()
        return try {
            JSONObject(json).let { obj -> obj.keys().asSequence().associateWith { key ->
                obj.get(key) as? String ?: throw SourceProjectionException(SourceFailureCodeV1.INVALID_INPUT)
            } }
        } catch (error: SourceProjectionException) { throw error }
        catch (_: Exception) { throw SourceProjectionException(SourceFailureCodeV1.INVALID_INPUT) }
    }

    private fun mergeHome(previous: SourceHomePageV2?, next: SourceHomePageV2): SourceHomePageV2 {
        if (previous == null) return next
        val sections = previous.sections.map { section ->
            val incoming = next.sections.firstOrNull { it.id == section.id }
            if (incoming == null) section else incoming.copy(items = (section.items + incoming.items).distinctBy { it.summary.identity })
        } + next.sections.filter { incoming -> previous.sections.none { it.id == incoming.id } }
        if (sections.sumOf { it.items.size } > 2000) throw SourceProjectionException(SourceFailureCodeV1.CAPPED)
        if (!next.complete) {
            val known = buildSet { previous.sections.forEach { section -> section.items.forEach { add(it.summary.identity) } } }
            if (next.sections.none { section -> section.items.any { it.summary.identity !in known } })
                throw SourceProjectionException(SourceFailureCodeV1.INCOMPLETE)
        }
        return next.copy(sections = sections)
    }

    suspend fun checkAccount(recoveryOwnerId: String? = null) = action(recoverySurface = "account", recoveryOwnerId = recoveryOwnerId) {
        val captured = capture()
        captured.client.requireProtectedCookieMetadata()
        loadFavoriteWritePermissions(captured)
        val observation = withContext(Dispatchers.IO) { captured.client.accountStatusV1(captured.lease, allowReadVerification = recoveryOwnerId != null) }
        captured.admit()
        val trace = SourceReadTrace.current()
        trace?.begin(SourceReadTrace.Stage.ACCOUNT_PUBLICATION)
        acceptAccount(captured, observation)
        trace?.pass(SourceReadTrace.Stage.ACCOUNT_PUBLICATION)
    }

    private suspend fun loadFavoriteWritePermissions(captured: Captured) {
        val packageInfo = captured.active.packageInfo
        val policy = withContext(Dispatchers.IO) { library.sourceRemotePolicy(captured.lease.sourceId) }
        captured.admit()
        favoriteWritePermissions = policy?.takeIf {
            it.trustedPublisherFingerprint == packageInfo.publisherFingerprint &&
                it.capabilitySetFingerprint == captured.lease.effectiveGrantFingerprint
        }
    }

    /** Revocation is effective immediately; missing live proof never grants an enabling action. */
    suspend fun revokeFavoriteWritePermission(expectedPackage: VerifiedHxpPackage, present: Boolean) = action("favorite-permission-revoke-failed") {
        val active = sessions.active() ?: throw SourceProjectionException(SourceFailureCodeV1.CANCELLED)
        val packageInfo = active.packageInfo
        val sourceId = packageInfo.manifest.sourceId.value
        val grant = packageInfo.effectiveGrantFingerprint ?: throw SourceProjectionException(SourceFailureCodeV1.CANCELLED)
        val session = sessions.clientFor(active) ?: throw SourceProjectionException(SourceFailureCodeV1.CANCELLED)
        if (packageInfo.packageSha256 != expectedPackage.packageSha256 || grant != expectedPackage.effectiveGrantFingerprint)
            throw SourceProjectionException(SourceFailureCodeV1.CANCELLED)
        val serial = operationSerial
        val capturedRetirement = retirement
        // Revocation needs no live website login and cannot turn an unapproved operation on.
        withContext(NonCancellable) {
            val disabled = withContext(Dispatchers.IO) {
                if (present) library.setAddWritebackEnabled(sourceId, grant, false)
                else library.setRemoveWritebackEnabled(sourceId, grant, false)
            }
            if (!disabled) throw SourceProjectionException(SourceFailureCodeV1.CANCELLED)
            if (serial == operationSerial && capturedRetirement == retirement) {
                sessions.performWithCurrentClient(active, session) {
                    // No cancellable read/admission after the SQL commit and no replacement-owner publication.
                    favoriteWritePermissions = favoriteWritePermissions?.let {
                        if (present) it.copy(addWritebackEnabled = false) else it.copy(removeWritebackEnabled = false)
                    }
                    receipt = context.getString(if (present) R.string.modern_source_add_permission_revoked else R.string.modern_source_remove_permission_revoked)
                }
            }
        }
    }

    suspend fun pullFavorites(recoveryOwnerId: String? = null) = action(recoverySurface = "favorites", recoveryOwnerId = recoveryOwnerId, favoritesPull = true) {
        val captured = capture()
        pullFavorites(captured, allowReadVerification = recoveryOwnerId != null)
        if (reconcileFavoriteRecords(captured) != 0) receipt = context.getString(R.string.modern_source_favorite_reconciled)
    }

    private suspend fun pullFavorites(captured: Captured, allowReadVerification: Boolean = false,
        cookieCustody: ProtectedSourceCookieCustody? = null) {
        val trace = SourceReadTrace.current()
        captured.favoritesPullRequired = true
        suspend fun admitPull() {
            val options = withContext(Dispatchers.IO) { library.sourceRemotePolicy(captured.lease.sourceId) }
            if (options?.sourceEnabled == false || (options?.sourceEnabledRevision ?: 0L) != captured.sourceEnabledRevision)
                throw SourceOptionRetired("source-disabled")
            if (options?.favoritesPullEnabled == false || (options?.favoritesPullRevision ?: 0L) != captured.favoritesPullRevision)
                throw SourceOptionRetired("favorites-pull-disabled")
            captured.admit()
        }
        admitPull()
        captured.client.requireProtectedCookieMetadata()
        loadFavoriteWritePermissions(captured)
        val generation = ++readGeneration
        val observation = freshAccount(captured, allowReadVerification, cookieCustody)
        val traversal = captured.client.beginFavoritesV1(observation)
        val items = mutableListOf<SourceFavoriteItemV1>()
        var normalizedBytes = 0
        var complete: Boolean
        do {
            admitPull()
            val page = withContext(Dispatchers.IO) { captured.client.favoritesPageV1(traversal) }
            admitPull()
            trace?.begin(SourceReadTrace.Stage.LIST_VALIDATION)
            items.addAll(page.items)
            normalizedBytes += page.items.sumOf { SourceSearchStore.itemBytes(it.summary) + (it.metadataRevision?.encodeToByteArray()?.size ?: 0) }
            if (items.size > 2000 || normalizedBytes > 4 * 1024 * 1024)
                throw SourceProjectionException(SourceFailureCodeV1.CAPPED)
            complete = page.complete
        } while (!complete)
        trace?.pass(SourceReadTrace.Stage.LIST_COMPLETE, count = items.size)
        val admitReadback: suspend () -> Unit = {
            SourceReadTrace.current()?.begin(SourceReadTrace.Stage.PUBLICATION_ADMISSION)
            admitPull()
            captured.client.admitListPublication(traversal)
            captured.admit()
            if (generation != readGeneration) throw CancellationException("Favorites readback retired")
            SourceReadTrace.current()?.pass(SourceReadTrace.Stage.PUBLICATION_ADMISSION)
        }
        captured.favoriteReadbackAdmission = admitReadback
        captured.client.admitListPublication(traversal)
        captured.favoriteReadbackAuthority = favoriteRecordAuthority(captured, captured.client.favoriteCookieAuthority(traversal))
        if (generation != readGeneration) throw CancellationException("Favorites pull retired")
        val now = Instant.now()
        val books = items.map { it.summary }
        val mirrorAuthority = requireNotNull(captured.authenticatedAuthority).copy(
            credentialAuthorityHmac = requireNotNull(captured.favoriteReadbackAuthority))
        // Read just before publication so a concurrent Detail acknowledgement is not resurrected.
        val baseline = SourceGatewayFactory.withSourcePublication(context) {
            library.protectedFavoritesBaseline(mirrorAuthority) { admitReadback() }
        }
        val mirrored = items.mapTo(hashSetOf()) { it.summary.identity }
        // An unreadable earlier baseline only re-establishes the baseline; it never marks or blocks the pull.
        val previous = runCatching { decodeFavoriteRevisions(observation.sourceId, baseline.orEmpty(), mirrored) }.getOrDefault(emptyMap())
        val revisions = compareFavoriteRevisions(previous, items)
        val normalized = withContext(Dispatchers.IO) { encodeFavoriteRevisions(revisions) }
        trace?.begin(SourceReadTrace.Stage.MIRROR_PUBLICATION)
        val committed = SourceGatewayFactory.withSourcePublication(context) {
            val merged = books.map { RemoteMirrorBookSnapshot(mergeLibraryBook(library.book(it.identity), it, now), null) }
            library.publishProtectedMirror(RemoteMirrorReplaceRequest(observation.sourceId,
                captured.active.packageInfo.manifest.displayName, merged, emptyList(), now),
                mirrorAuthority, ProtectedSourceObservation(normalized, now.toEpochMilli()),
                expectedSourceEnabledRevision = captured.sourceEnabledRevision,
                expectedFavoritesPullRevision = captured.favoritesPullRevision) {
                admitReadback()
                trace?.begin(SourceReadTrace.Stage.MIRROR_PUBLICATION)
            }
            requireNotNull(library.protectedMirrorSnapshot(mirrorAuthority, admitReadback)).books.associateBy({ it.book.identity }, { it.book })
        }
        trace?.pass(SourceReadTrace.Stage.MIRROR_PUBLICATION, count = books.size)
        admitReadback()
        reloadUnresolvedFavorites(captured)
        admitReadback()
        trace?.begin(SourceReadTrace.Stage.SNAPSHOT_PUBLICATION)
        favoriteSnapshotAuthority = mirrorAuthority
        favoriteSnapshotCookieAdmission = if (captured.active.packageInfo.sourcePolicy?.favorites?.writeIdentity != null) {
            SnapshotCookieAdmission { captured.client.favoriteCookieAuthority(traversal); Unit }
        } else null
        favoriteSnapshotBooks = books.map { summary ->
            val book = committed.getValue(summary.identity)
            SourceBookSummary(book.identity as BookIdentity.Remote, book.title, book.author, book.coverUrl, requireNotNull(book.canonicalUrl))
        }
        favoriteSnapshotRevisions = revisions
        favoriteSnapshotObservedAt = now
        markLocalPublication(captured)
        trace?.pass(SourceReadTrace.Stage.SNAPSHOT_PUBLICATION, count = books.size)
    }

    suspend fun restoreFavorites(recoveryOwnerId: String? = null) = action(recoverySurface = "favorites", recoveryOwnerId = recoveryOwnerId) {
        val active = sessions.active() ?: throw SourceProjectionException(SourceFailureCodeV1.CANCELLED)
        val options = withContext(Dispatchers.IO) { library.sourceRemotePolicy(active.packageInfo.manifest.sourceId.value) }
        val disabled = options?.sourceEnabled == false
        val (captured, custody) = captureSavedData(SourceExtensionClient::captureFavoriteCookieCustody, requireSourceEnabled = !disabled)
        if (captured.active != active) throw SourceProjectionException(SourceFailureCodeV1.CANCELLED)
        val saved = if (disabled) {
            val proof = captured.authority?.copy(
                credentialAuthorityHmac = favoriteRecordAuthority(captured, custody?.authority)) ?: return@action
            // This stored authority is cache-only: never install it as current account/write authority.
            SourceGatewayFactory.withSourcePublication(context) {
                library.retainedProtectedFavoritesSnapshot(proof) { admitSavedData(captured, custody) }
            }
        } else {
            freshAccount(captured, allowReadVerification = recoveryOwnerId != null, cookieCustody = custody)
            val authority = requireNotNull(captured.authenticatedAuthority).copy(
                credentialAuthorityHmac = favoriteRecordAuthority(captured, custody?.authority))
            SourceGatewayFactory.withSourcePublication(context) {
                library.protectedFavoritesSnapshot(authority) { admitSavedData(captured, custody) }
            }?.let { Triple(authority, it.first, it.second) }
        }
        admitSavedData(captured, custody)
        loadFavoriteWritePermissions(captured)
        val authority = saved?.first
        val snapshot = saved?.second
        val observation = saved?.third
        val books = snapshot?.books?.map { entry ->
            val book = entry.book
            SourceBookSummary(book.identity as BookIdentity.Remote, book.title, book.author, book.coverUrl, requireNotNull(book.canonicalUrl))
        }.orEmpty()
        val revisions = runCatching { decodeFavoriteRevisions(captured.lease.sourceId,
            observation?.normalizedJson.orEmpty(), books.mapTo(hashSetOf()) { it.identity }) }.getOrDefault(emptyMap())
        reloadUnresolvedFavorites(captured)
        admitSavedData(captured, custody)
        favoriteSnapshotAuthority = authority
        favoriteSnapshotCookieAdmission = if (snapshot != null && custody != null) { SnapshotCookieAdmission { custody.admit() } } else null
        favoriteSnapshotBooks = books
        favoriteSnapshotRevisions = revisions
        favoriteSnapshotObservedAt = snapshot?.binding?.updatedAtEpochSecond?.let(Instant::ofEpochSecond)
    }

    suspend fun copyFavorites(selected: Set<BookIdentity.Remote>, additionalAdmission: (suspend () -> Unit)? = null): Int {
        var copied = 0
        action {
            additionalAdmission?.invoke()
            val displayedAuthority = favoriteSnapshotAuthority
            val displayedAdmission = favoriteSnapshotCookieAdmission
            val displayedBooks = favoriteSnapshotBooks
            displayedAdmission?.invoke()
            val (captured, custody) = captureSavedData(SourceExtensionClient::captureFavoriteCookieCustody)
            freshAccount(captured, cookieCustody = custody)
            val authority = requireNotNull(captured.authenticatedAuthority).copy(
                credentialAuthorityHmac = favoriteRecordAuthority(captured, custody?.authority))
            val nativeIdentity = captured.active.packageInfo.sourcePolicy?.favorites?.writeIdentity != null
            val admitDisplayed = {
                if (nativeIdentity && (displayedAuthority != authority || displayedAdmission == null ||
                        favoriteSnapshotAuthority != displayedAuthority || favoriteSnapshotCookieAdmission !== displayedAdmission ||
                        favoriteSnapshotBooks !== displayedBooks))
                    throw SourceProjectionException(SourceFailureCodeV1.CANCELLED)
            }
            val admitCopy: suspend () -> Unit = {
                additionalAdmission?.invoke()
                admitSavedData(captured, custody)
                admitDisplayed()
                additionalAdmission?.invoke()
                admitSavedData(captured, custody)
                admitDisplayed()
            }
            admitSavedData(captured, custody)
            admitDisplayed()
            if (nativeIdentity) {
                val mounted = requireNotNull(displayedAdmission)
                val nextAdmission = { requireNotNull(custody).admit() }
                val candidateAdmission = { nextAdmission(); admitDisplayed() }
                if (mounted.copyOwnerAdmission != null) throw SourceProjectionException(SourceFailureCodeV1.CANCELLED)
                mounted.copyOwnerAdmission = candidateAdmission
                try {
                    // The callback keeps its exact mounted owner/selection while probing this operation's custody.
                    admitCopy()
                    nextAdmission()
                    admitDisplayed()
                    mounted.admission = nextAdmission
                } finally {
                    if (mounted.copyOwnerAdmission === candidateAdmission) mounted.copyOwnerAdmission = null
                }
            }
            admitCopy()
            copied = SourceGatewayFactory.withSourcePublication(context) {
                library.copyProtectedMirror(authority, selected, admitCopy)
            }
            admitCopy()
            receipt = context.getString(R.string.modern_source_copied_count, copied)
            if (copied != 0) markLocalPublication(captured)
        }
        return copied
    }

    suspend fun pullHistory(recoveryOwnerId: String? = null) = action(recoverySurface = "history", recoveryOwnerId = recoveryOwnerId) {
        historyImportPublication = null
        val trace = SourceReadTrace.current()
        val captured = capture()
        val generation = ++readGeneration
        val observation = freshAccount(captured, allowReadVerification = recoveryOwnerId != null)
        val traversal = captured.client.beginHistoryV1(observation)
        val items = mutableListOf<SourceHistoryItemV1>()
        var complete: Boolean
        do {
            captured.admit()
            val page = withContext(Dispatchers.IO) { captured.client.readHistoryPageV1(traversal) }
            captured.admit()
            trace?.begin(SourceReadTrace.Stage.LIST_VALIDATION)
            items.addAll(page.items)
            if (items.size > 2000) throw SourceProjectionException(SourceFailureCodeV1.CAPPED)
            complete = page.complete
        } while (!complete)
        trace?.pass(SourceReadTrace.Stage.LIST_COMPLETE, count = items.size)
        val admitHistory: suspend () -> Unit = {
            captured.client.admitListPublication(traversal)
            captured.admit()
            if (generation != readGeneration) throw CancellationException("History publication retired")
        }
        admitHistory()
        val authority = requireNotNull(captured.authenticatedAuthority).copy(
            credentialAuthorityHmac = historyRecordAuthority(captured, captured.client.historyCookieAuthority(traversal)))
        val now = Instant.now()
        val normalized = withContext(Dispatchers.IO) { encodeHistory(items) }
        SourceGatewayFactory.withSourcePublication(context) {
            library.publishProtectedHistory(authority, ProtectedSourceObservation(normalized, now.toEpochMilli()),
                expectedSourceEnabledRevision = captured.sourceEnabledRevision, admission = admitHistory)
        }
        admitHistory()
        historySnapshotAuthority = authority
        historySnapshotCookieAdmission = if (captured.active.packageInfo.sourcePolicy?.favorites?.writeIdentity != null) {
            SnapshotCookieAdmission { captured.client.historyCookieAuthority(traversal); Unit }
        } else null
        historySnapshotItems = items
        historySnapshotObservedAt = now
    }

    suspend fun importHistory(adopt: BookIdentity.Remote? = null, onCommittedLocalChange: suspend () -> Unit): Int {
        var imported = 0
        action {
            historyImportPublication = null
            val serial = operationSerial
            val job = currentCoroutineContext()[kotlinx.coroutines.Job]
            val displayedAuthority = historySnapshotAuthority ?: throw SourceProjectionException(SourceFailureCodeV1.INCOMPLETE)
            val displayedAdmission = historySnapshotCookieAdmission
            val displayedItems = historySnapshotItems
            val displayedObservedAt = historySnapshotObservedAt ?: throw SourceProjectionException(SourceFailureCodeV1.INCOMPLETE)
            displayedAdmission?.invoke()
            val (captured, custody) = captureSavedData(SourceExtensionClient::captureHistoryCookieCustody)
            freshAccount(captured, cookieCustody = custody)
            val authority = requireNotNull(captured.authenticatedAuthority).copy(
                credentialAuthorityHmac = historyRecordAuthority(captured, custody?.authority))
            val nativeIdentity = captured.active.packageInfo.sourcePolicy?.favorites?.writeIdentity != null
            val admitDisplayed = {
                if (serial != operationSerial || displayedAuthority != authority || nativeIdentity && displayedAdmission == null ||
                    historySnapshotAuthority != displayedAuthority || historySnapshotCookieAdmission !== displayedAdmission ||
                    historySnapshotItems !== displayedItems || historySnapshotObservedAt != displayedObservedAt)
                    throw SourceProjectionException(SourceFailureCodeV1.CANCELLED)
            }
            val admitImport: suspend () -> Unit = {
                job?.ensureActive()
                admitSavedData(captured, custody)
                admitDisplayed()
                job?.ensureActive()
            }
            admitImport()
            // Only this exact mounted observation can adopt the operation's admitted native custody.
            if (nativeIdentity) {
                val nextAdmission = { requireNotNull(custody).admit() }
                nextAdmission()
                admitDisplayed()
                requireNotNull(displayedAdmission).admission = nextAdmission
            }
            val stored = SourceGatewayFactory.withSourcePublication(context) {
                library.protectedHistory(authority, admitImport)
            } ?: throw SourceProjectionException(SourceFailureCodeV1.INCOMPLETE)
            val storedItems = withContext(Dispatchers.IO) { decodeHistory(stored.normalizedJson) }
            if (stored.observedAtEpochMilli != displayedObservedAt.toEpochMilli() || storedItems != displayedItems)
                throw SourceProjectionException(SourceFailureCodeV1.CANCELLED)
            val items = if (adopt == null) displayedItems else listOf(displayedItems.singleOrNull { it.summary.identity == adopt }
                ?: throw SourceProjectionException(SourceFailureCodeV1.INVALID_INPUT))
            val now = Instant.now()
            val imports = ArrayList<ProtectedHistoryImport>(items.size)
            val notListed = mutableSetOf<BookIdentity.Remote>()
            for (item in items) {
                admitImport()
                val book = item.summary.identity
                if (book.sourceId != authority.sourceId) throw SourceProjectionException(SourceFailureCodeV1.MALFORMED)
                // A fresh directory belongs to this selected History row, never to another book or a retained UI cache.
                val directory = withContext(Dispatchers.IO) {
                    captured.client.directory(book.remoteBookId, offlineOnly = false, admission = admitImport, cookieCustody = custody)
                }
                admitImport()
                if (directory.bookIdentity != book) throw SourceProjectionException(SourceFailureCodeV1.MALFORMED)
                if (directory.chapters.none { it.chapterId == item.chapter.chapterId }) {
                    captured.client.admitHistoryChapterAbsence(book.remoteBookId, item.chapter, directory)
                    admitImport()
                    notListed += book
                    continue
                }
                if (directory.chapters.none { chapter -> captured.client.matchesHistoryChapter(book.remoteBookId, item.chapter, chapter) })
                    throw SourceProjectionException(SourceFailureCodeV1.INCOMPLETE)
                imports += ProtectedHistoryImport(mergeLibraryBook(library.book(book), item.summary, now),
                    ReaderLocator(DocumentIdentity(book, item.chapter.chapterId), chapterProgress = 0.0, capturedAt = now),
                    adopt = adopt != null)
            }
            // Nothing local is written until every selected row has either matched or proved exact-ID absence.
            val committed = withContext(NonCancellable) {
                val result = SourceGatewayFactory.withSourcePublication(context) {
                    admitImport()
                    library.importProtectedHistory(authority, imports, admitImport)
                }
                // The transaction has committed and its publication mutex is released. Local invalidation
                // must finish even if cancellation or owner retirement now suppresses the History receipt.
                if (result.changed) {
                    try { markLocalPublication(captured) }
                    finally { onCommittedLocalChange() }
                }
                result
            }
            admitImport()
            val outcomes = items.associate { item ->
                val book = item.summary.identity
                book to if (book in notListed) HistoryImportOutcome.NOT_LISTED else when (committed.outcomes[book]) {
                    ProtectedHistoryImportOutcome.IMPORTED -> HistoryImportOutcome.IMPORTED
                    ProtectedHistoryImportOutcome.PRESERVED -> HistoryImportOutcome.PRESERVED
                    null -> throw SourceProjectionException(SourceFailureCodeV1.INCOMPLETE)
                }
            }
            val result = HistoryImportResult(outcomes, adopt, committed.changed)
            val session = sessions.clientFor(captured.active) ?: throw CancellationException("History import owner retired")
            if (!sessions.performWithCurrentClient(captured.active, session) {
                job?.ensureActive()
                admitDisplayed()
                if (session.projections !== captured.client || captured.retirement != retirement || captured.authenticatedAuthority != statusAuthority)
                    throw CancellationException("History import publication retired")
                historyImportPublication = HistoryImportPublication(captured, authority, displayedItems, displayedAdmission, result)
                imported = result.importedCount
            }) throw CancellationException("History import owner retired")
        }
        return imported
    }

    private fun encodeHistory(items: List<SourceHistoryItemV1>): String = JSONArray(items.map { item ->
        JSONObject().put("summary", JSONObject(SourceValueCodec.encodeSummary(item.summary).toString()))
            .put("chapterId", item.chapter.chapterId).put("chapterTitle", item.chapter.title).put("chapterUrl", item.chapter.canonicalUrl)
            .put("remoteReadAt", JSONObject.NULL)
    }).toString()

    private fun decodeHistory(json: String): List<SourceHistoryItemV1> = JSONArray(json).let { array ->
        (0 until array.length()).map { index ->
            val item = array.getJSONObject(index)
            val summary = SourceValueCodec.decodeSummary(kotlinx.serialization.json.Json.parseToJsonElement(item.getJSONObject("summary").toString()) as kotlinx.serialization.json.JsonObject)
            SourceHistoryItemV1(summary, SourceHistoryChapterV1(item.getString("chapterId"), item.getString("chapterTitle"), item.getString("chapterUrl")))
        }
    }
}

internal class SourceOptionRetired(val reason: String) : CancellationException(reason)

/** Last admitted listed revision plus the unresolved `source metadata changed` mark for one mirrored book. */
internal data class FavoriteRevision(val revision: String?, val marked: Boolean)

/**
 * Host-side comparison with the previous complete mirror of the same credential: a different non-null revision
 * marks; a first/absent previous revision only sets the baseline; a page listing none keeps the previous state.
 * An unresolved mark persists until Detail acknowledges it.
 */
internal fun compareFavoriteRevisions(
    previous: Map<BookIdentity.Remote, FavoriteRevision>,
    items: List<SourceFavoriteItemV1>,
): Map<BookIdentity.Remote, FavoriteRevision> = items.mapNotNull { item ->
    val old = previous[item.summary.identity]
    val revision = item.metadataRevision ?: old?.revision
    val marked = old?.marked == true || (old?.revision != null && revision != old.revision)
    if (revision == null && !marked) null else item.summary.identity to FavoriteRevision(revision, marked)
}.toMap()

internal fun encodeFavoriteRevisions(revisions: Map<BookIdentity.Remote, FavoriteRevision>): String =
    kotlinx.serialization.json.buildJsonArray {
        revisions.forEach { (book, value) -> add(kotlinx.serialization.json.buildJsonObject {
            put("bookId", kotlinx.serialization.json.JsonPrimitive(book.remoteBookId))
            put("revision", kotlinx.serialization.json.JsonPrimitive(value.revision))
            put("marked", kotlinx.serialization.json.JsonPrimitive(value.marked))
        }) }
    }.toString()

internal fun decodeFavoriteRevisions(sourceId: String, json: String,
    mirrorBooks: Set<BookIdentity.Remote>): Map<BookIdentity.Remote, FavoriteRevision> {
    if (json.isEmpty()) return emptyMap() // Previously published complete mirrors carried no revisions.
    val array = kotlinx.serialization.json.Json.parseToJsonElement(json) as kotlinx.serialization.json.JsonArray
    require(array.size <= 2000)
    val revisions = linkedMapOf<BookIdentity.Remote, FavoriteRevision>()
    val seen = hashSetOf<BookIdentity.Remote>()
    array.forEach { element ->
        val item = element as kotlinx.serialization.json.JsonObject
        require(item.keys == setOf("bookId", "revision", "marked"))
        val id = item.getValue("bookId") as kotlinx.serialization.json.JsonPrimitive
        val revision = (item.getValue("revision") as? kotlinx.serialization.json.JsonPrimitive)
            ?.takeUnless { it is kotlinx.serialization.json.JsonNull }
        val marked = item.getValue("marked") as kotlinx.serialization.json.JsonPrimitive
        require(id.isString && !marked.isString && marked.content in setOf("true", "false"))
        require(revision == null || revision.isString && revision.content.isNotBlank() &&
            revision.content.codePointCount(0, revision.content.length) <= 256)
        val book = BookIdentity.Remote(sourceId, id.content)
        require(seen.add(book))
        if (book in mirrorBooks) revisions[book] = FavoriteRevision(revision?.content, marked.content == "true")
    }
    return revisions
}

/** User selections only; source option values and admitted Home pages remain untouched. */
internal class SourceHomeTagUsage(private val preferences: SharedPreferences) {
    var revision: Long by mutableStateOf(0L)
        private set

    fun recordSelection(sourceId: String, tag: String) {
        if (tag.isBlank() || tag == "all") return
        synchronized(preferences) {
            val counts = JSONObject(preferences.getString(key(sourceId), null) ?: "{}")
            val count = counts.optLong(tag, 0L)
            counts.put(tag, if (count == Long.MAX_VALUE) count else count + 1L)
            preferences.edit { putString(key(sourceId), counts.toString()) }
        }
        revision++
    }

    fun orderedOptions(sourceId: String, filter: SourceHomeFilterV2): List<SourceHomeOptionV2> {
        if (filter.id != "tag") return filter.options
        val counts = counts(sourceId)
        // Blank/all remains the neutral choice; stable sort leaves tied tags in advertised order.
        return filter.options.sortedWith(compareBy<SourceHomeOptionV2> {
            if (it.value.isBlank() || it.value == "all") 0 else 1
        }.thenByDescending { if (it.value.isBlank() || it.value == "all") 0L else counts[it.label] ?: 0L })
    }

    fun orderedReferences(sourceId: String, tags: List<SourceTagReferenceV1>): List<SourceTagReferenceV1> {
        val counts = counts(sourceId)
        return tags.sortedByDescending { counts[it.name] ?: 0L }
    }

    private fun counts(sourceId: String): Map<String, Long> {
        val counts = JSONObject(preferences.getString(key(sourceId), null) ?: "{}")
        return counts.keys().asSequence().associateWith { counts.getLong(it) }
    }

    private fun key(sourceId: String): String = "tag-use:$sourceId"
}
