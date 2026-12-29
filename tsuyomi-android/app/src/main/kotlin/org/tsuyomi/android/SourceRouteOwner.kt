/*
 * SPDX-FileCopyrightText: 2026 Tsuyomi Contributors
 * SPDX-License-Identifier: Apache-2.0
 */

package org.tsuyomi.android

import android.os.Bundle
import android.os.SystemClock
import androidx.activity.compose.LocalActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.Stable
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStoreOwner
import androidx.lifecycle.lifecycleScope
import androidx.navigation.NavHostController
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.launch
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.tsuyomi.shared.librarydomain.LibraryEntry
import org.tsuyomi.core.database.RoomLibraryRepository
import org.tsuyomi.core.webview.CapturedVerifiedPage
import org.tsuyomi.source.extensionmanager.RemoteOperation
import org.tsuyomi.source.extensionmanager.VerifiedHxpPackage
import org.tsuyomi.shared.sourcecontract.SourceDiagnostic
import org.tsuyomi.shared.sourcecontract.SourceBookSummary
import org.tsuyomi.shared.model.BookIdentity
import org.tsuyomi.feature.book.SourceBookState
import org.tsuyomi.feature.library.LibraryDropDestination
import org.tsuyomi.shared.sourcecontract.SourceChapter
import org.tsuyomi.shared.sourcecontract.SourceDirectory
import org.tsuyomi.shared.sourcecontract.SourceException


internal const val VerifiedDetailResultSequenceKey = "source.detail.verified-page-sequence"
internal const val VerifiedDirectoryResultSequenceKey = "source.directory.verified-page-sequence"
internal const val VerifiedChapterResultSequenceKey = "source.chapter.verified-page-sequence"
/** Null means no admitted current snapshot; false means absent from an admitted complete snapshot. */
internal const val RemoteBookMembershipKey = "source.detail.remote-book-membership"
/** The saved pending bit is only a hint; live same-Detail recovery owns metadata suppression. */
internal const val DetailFavoriteReadPendingKey = "source.detail.favorite-read-pending"
internal const val UpdateFocusChapterIdKey = "updates.detail.focus-chapter-id"
internal const val VerificationSourceIdKey = "source.verification.source-id"
internal const val VerificationPackageShaKey = "source.verification.package-sha"
internal const val NativeReadVerificationKey = "source.verification.native-read"
internal const val NativeReadSessionOnlyKey = "source.native-read.explicit-return"
internal const val NativeReadRenewalRetryKey = "source.native-read.renewal-retry"
internal const val CookieMetadataVerificationKey = "source.verification.cookie-metadata"
internal const val CookieReadPreviewKey = "source.verification.cookie-read-preview"
private const val CookieRecoverySessionOnlyKey = "source.verification.cookie-recovery-session-only"

private class CookieMetadataVerificationBinding(
    val entryId: String, val originId: String, val packageInfo: VerifiedHxpPackage,
    val ownerGeneration: Long, val retirement: Long, val current: () -> Boolean,
)

private class CookieReadPreviewBinding(val entryId: String, val originId: String, initialUrl: String,
    val current: () -> Boolean, val saveOwnerCurrent: () -> Boolean) {
    var url by mutableStateOf(initialUrl)
    var page = 1
    var cursor: String? = null
    val cursors = hashSetOf<String>()
    val books = linkedMapOf<BookIdentity.Remote, SourceBookSummary>()
    var bytes = 0
    var allRows = true
    var lastPage: org.tsuyomi.source.extensionmanager.SourceBrowserReadPreview? = null
    var pending: CookieReadPreviewResult? = null
    var saved = false
}

internal class CookieReadPreviewResult(val accountName: String?, val books: List<SourceBookSummary>, val allRows: Boolean)
private class CookieReadPreviewDisplay(val originId: String, val current: () -> Boolean, val data: CookieReadPreviewResult, val favorites: Boolean)

internal class NativeReadVerificationBinding(
    val entryId: String, val originId: String, val packageInfo: VerifiedHxpPackage,
    val capability: org.tsuyomi.source.extensionmanager.SourceReadVerification,
    val ownerGeneration: Long, val retirement: Long, val current: () -> Boolean, val clear: () -> Unit,
    automaticRenewal: Boolean,
    val originState: androidx.lifecycle.SavedStateHandle,
    val retry: (suspend () -> Unit)?,
) {
    var automaticRenewal by mutableStateOf(automaticRenewal)
    override fun toString(): String = "NativeReadVerificationBinding(redacted)"
}

private class NativeReadRenewalRetryAdmission(
    val originId: String, val token: Long, val packageInfo: VerifiedHxpPackage,
    val ownerGeneration: Long, val retirement: Long,
    val retry: (suspend () -> Unit)?,
    val capability: org.tsuyomi.source.extensionmanager.SourceReadVerification,
)


internal enum class SourceHomeSwitchResult {
    CURRENT_SOURCE,
    OPENED_HOME,
    OPENED_SEARCH,
    UNAVAILABLE,
}



data class VerifiedPageUseResult(
    val accepted: Boolean,
    val diagnostic: SourceDiagnostic? = null,
    val nextPreviewUrl: String? = null,
    val positivePreview: Boolean = false,
)

@Stable
internal class SourceRouteOwner(
    val installer: SourceInstallController,
    val flow: SourceFlowController,
    private val coverCache: SourceCoverCache,
    private val navController: NavHostController,
    private val requestImportAction: () -> Unit,
    private val library: RoomLibraryRepository,
    private val onLibraryChanged: suspend () -> Unit,
    val searchProvider: SourceSearchSessionProvider = flow.searchProvider(installer),
    val searchStore: SourceSearchStore = flow.searchStore,
    private val automaticRenewalStarted: MutableMap<String, Long> = mutableMapOf(),
) {
    init {
        coverCache.setStateListener(flow::configureCoverRepository)
    }

    private val sourceHomeSwitchMutex = Mutex()
    internal val catalog = androidx.compose.runtime.movableContentOf { entry: androidx.navigation.NavBackStackEntry, visible: Boolean ->
        // Restored Detail, a second hop, or a released slot must never prebuild a hidden Home.
        val mounted = remember(entry) { mutableStateOf(visible) }
        if (visible && !mounted.value) androidx.compose.runtime.SideEffect { mounted.value = true }
        if (visible || mounted.value) LegacyHome(this, navController, entry, visible)
    }
    internal fun homeCaller() = navController.previousBackStackEntry?.takeIf { it.destination.route == Routes.SourceHome }
    @Composable
    internal fun ownsHome(entry: androidx.navigation.NavBackStackEntry) = navController.isCurrentSourceEntry(entry)
    private var searchVerification by mutableStateOf<SearchVerificationBinding?>(null)
    val verificationSearchBinding: SearchVerificationBinding? get() = searchVerification
    private var nativeVerification by mutableStateOf<NativeReadVerificationBinding?>(null)
    private var renewalRetryAdmission: NativeReadRenewalRetryAdmission? = null
    private var cookieMetadataVerification by mutableStateOf<CookieMetadataVerificationBinding?>(null)
    private var cookiePreviewBinding by mutableStateOf<CookieReadPreviewBinding?>(null)
    private var cookiePreviewDisplay by mutableStateOf<CookieReadPreviewDisplay?>(null)
    private class VerifiedChapterHandoff(
        val entryId: String, val originId: String, val packageInfo: VerifiedHxpPackage,
        val originState: androidx.lifecycle.SavedStateHandle, val sourceCurrent: () -> Boolean,
    )
    private var verifiedChapterHandoff: VerifiedChapterHandoff? = null

    private fun verifiedChapterHandoffCurrent(handoff: VerifiedChapterHandoff): Boolean =
        verifiedChapterHandoff === handoff && navController.currentBackStackEntry?.id == handoff.entryId &&
            navController.previousBackStackEntry?.id == handoff.originId &&
            navController.currentDestination?.route == Routes.VerifiedChapterPage &&
            installer.isCurrentInstallation(handoff.packageInfo)

    private fun chapterVerifiedPageHandoff(): VerifiedChapterHandoff? {
        val entry = navController.currentBackStackEntry?.takeIf { it.destination.route == Routes.VerifiedChapterPage } ?: return null
        val origin = navController.previousBackStackEntry?.takeIf { it.destination.route == Routes.Reader } ?: return null
        verifiedChapterHandoff?.takeIf { it.entryId == entry.id && it.originId == origin.id }?.let { return it }
        val packageInfo = flow.operationPackage?.takeIf { it.sourcePolicy == null } ?: return null
        if (origin.savedStateHandle.get<String>(ReaderSourceIdKey) != packageInfo.manifest.sourceId.value ||
            origin.savedStateHandle.get<String>(ReaderPackageShaKey) != packageInfo.packageSha256 ||
            origin.savedStateHandle.get<String>(ReaderGrantKey) != packageInfo.effectiveGrantFingerprint.orEmpty()) return null
        val current = flow.controlledBrowserOwner(packageInfo)
        val selection = flow.chapterVerifiedPageSelectionOwner()
        return VerifiedChapterHandoff(entry.id, origin.id, packageInfo, origin.savedStateHandle,
            { current() && selection() }).also { verifiedChapterHandoff = it }
    }
    fun cookieMetadataVerificationIsCurrent(entryId: String): Boolean = cookieMetadataVerification?.let {
        it.entryId == entryId && navController.currentBackStackEntry?.id == entryId &&
            navController.previousBackStackEntry?.id == it.originId && it.current() &&
            installer.isCurrentInstallation(it.packageInfo)
    } == true
    fun clearCookieMetadataVerification(entryId: String) {
        if (cookieMetadataVerification?.entryId == entryId) cookieMetadataVerification = null
    }
    fun cookieReadPreviewAvailable(): Boolean = navController.currentBackStackEntry?.id
        ?.let { flow.modern.cookieReadPreviewUrl(it) } != null

    fun navigateToCookieReadPreviewOrLogin() {
        val modern = flow.modern
        val source = modern.cookieMetadataRequiredPackage ?: return
        val origin = navController.currentBackStackEntry ?: return
        val current = flow.controlledBrowserOwner(source)
        if (!current()) return
        val url = modern.cookieReadPreviewUrl(origin.id)
        val previewCurrent = modern.cookieReadPreviewOwner(origin.id)
        if (url != null && !installer.isSourceEnabled(source.manifest.sourceId.value)) return
        if (url != null && origin.destination.route == Routes.LibraryMirror &&
            installer.sourcePolicies[source.manifest.sourceId.value]?.favoritesPullEnabled == false) return
        clearCookieReadPreviewDisplay(origin.id)
        modern.dismissCookieMetadataPrompt()
        nativeVerification?.let { clearNativeReadVerification(it.entryId) }
        renewalRetryAdmission = null
        origin.savedStateHandle[NativeReadSessionOnlyKey] = source.packageSha256
        openOrdinaryVerification(source)
        val entry = navController.currentBackStackEntry ?: return
        entry.savedStateHandle[CookieRecoverySessionOnlyKey] = true
        if (url != null) {
            entry.savedStateHandle[CookieReadPreviewKey] = true
            val sourceStillCurrent = flow.sourceMediaCurrent(source, flow.sourceMediaSession(source))
            fun previewStillCurrent() = previewCurrent() && installer.isSourceEnabled(source.manifest.sourceId.value) &&
                installer.isCurrentInstallation(source)
            cookiePreviewBinding = CookieReadPreviewBinding(entry.id, origin.id, url,
                current = { current() && previewStillCurrent() },
                // Saving replaces the captured credential revision, not the preview owner.
                saveOwnerCurrent = { sourceStillCurrent() && previewStillCurrent() },
            )
        }
    }

    fun cookieReadPreviewUrl(entryId: String): String? = cookiePreviewBinding?.takeIf {
        it.entryId == entryId && navController.currentBackStackEntry?.id == entryId &&
            navController.previousBackStackEntry?.id == it.originId && it.current()
    }?.url

    suspend fun admitCookieReadPreviewUrl(entryId: String): String? {
        val binding = cookiePreviewBinding ?: return null
        val url = cookieReadPreviewUrl(entryId) ?: return null
        if (flow.modern.admitCookieReadPreview(binding.originId, binding.cursor, binding.page) != url || cookiePreviewBinding !== binding) return null
        return cookieReadPreviewUrl(entryId)
    }

    fun clearCookieReadPreviewBinding(entryId: String) {
        if (cookiePreviewBinding?.entryId == entryId) cookiePreviewBinding = null
    }

    suspend fun useCookieReadPreview(entryId: String, snapshot: CapturedVerifiedPage, currentPage: () -> Boolean): VerifiedPageUseResult {
        val binding = cookiePreviewBinding ?: return VerifiedPageUseResult(false)
        if (cookieReadPreviewUrl(entryId) != snapshot.requestUrl || !currentPage()) return VerifiedPageUseResult(false)
        val data = flow.modern.parseCookieReadPreview(binding.originId, snapshot, binding.cursor, binding.page)
        if (cookiePreviewBinding !== binding || cookieReadPreviewUrl(entryId) != snapshot.requestUrl || !currentPage())
            return VerifiedPageUseResult(false)
        if (binding.lastPage?.hasSameDisplayActor(data) == false || data.books.any { it.identity in binding.books })
            return VerifiedPageUseResult(false)
        val bytes = binding.bytes + data.books.sumOf { SourceSearchStore.itemBytes(it) }
        if (binding.books.size + data.books.size > 2000 || bytes > 4 * 1024 * 1024) return VerifiedPageUseResult(false)
        val next = data.nextCursor
        val nextUrl = if (next == null) null else {
            if (binding.page >= 1000 || next in binding.cursors) return VerifiedPageUseResult(false)
            flow.modern.cookieReadPreviewUrl(binding.originId, next, binding.page + 1)?.takeIf { it != binding.url }
                ?: return VerifiedPageUseResult(false)
        }
        data.books.forEach { binding.books[it.identity] = it }
        binding.bytes = bytes
        binding.allRows = binding.allRows && data.membershipComplete
        binding.lastPage = data
        if (next != null && nextUrl != null) {
            binding.page++
            binding.cursor = next
            binding.cursors += next
            binding.url = nextUrl
            return VerifiedPageUseResult(true, nextPreviewUrl = nextUrl)
        }
        binding.pending = CookieReadPreviewResult(data.accountName, binding.books.values.toList(), binding.allRows)
        return VerifiedPageUseResult(true, positivePreview = binding.books.isNotEmpty())
    }

    fun isFavoriteCookiePreview(entryId: String): Boolean = cookiePreviewBinding?.let {
        it.entryId == entryId && flow.modern.ownsFavoriteCookieRecovery(it.originId)
    } == true

    suspend fun saveFavoriteCookiePreview(entryId: String, recordRevision: String, current: () -> Boolean): Boolean {
        val binding = cookiePreviewBinding?.takeIf { it.entryId == entryId } ?: return false
        val data = binding.pending ?: return false
        val lastPage = binding.lastPage ?: return false
        fun ownsPreview() = cookiePreviewBinding === binding && navController.currentBackStackEntry?.id == entryId &&
            navController.previousBackStackEntry?.id == binding.originId && binding.saveOwnerCurrent() && current()
        if (!ownsPreview()) return false
        val saved = try {
            flow.modern.cacheBrowserFavorites(binding.originId, recordRevision, data.books, lastPage, ::ownsPreview)
        } catch (_: org.tsuyomi.core.security.CredentialStorageException) { false }
        if (saved) {
            binding.saved = true
            flow.modern.restoreFavorites()
            notifyLibraryChanged()
        }
        return saved
    }

    fun completeCookieReadPreview(entryId: String) {
        val binding = cookiePreviewBinding ?: return
        val data = binding.pending ?: return
        if (cookieReadPreviewUrl(entryId) == null) return
        val favorites = isFavoriteCookiePreview(entryId)
        cookiePreviewBinding = null
        if (!binding.saved) cookiePreviewDisplay = CookieReadPreviewDisplay(binding.originId, binding.current, data, favorites)
        if (!navController.navigateUp()) clearCookieReadPreviewDisplay(binding.originId)
        if (binding.saved) flow.modern.completeSavedFavoritePreview(binding.originId)
    }

    fun cookieReadPreviewDisplay(originId: String): CookieReadPreviewResult? =
        cookiePreviewDisplay?.takeIf { navController.currentBackStackEntry?.id == originId && it.originId == originId && it.current() }?.data

    /** Explicit local pin; never transfers preview membership, artwork, or website authority. */
    suspend fun keepFavoritePreviewBook(originId: String, preview: CookieReadPreviewResult, book: SourceBookSummary): Boolean {
        fun current() = cookiePreviewDisplay?.favorites == true && cookieReadPreviewDisplay(originId) === preview && book in preview.books
        if (!current()) return false
        val now = java.time.Instant.now()
        val added = try {
            commitAdmittedShelfWrite({ checkActive ->
                library.pinPreviewBook(book.identity, book.title, book.author, book.canonicalUrl, now) {
                    if (!withContext(Dispatchers.Main.immediate) { current() }) throw CancellationException("Preview retired")
                    checkActive()
                }
            }) { pinned -> if (pinned) flow.remoteLibrary.shelfChanged(book.identity, ShelfChange.Membership) }
        } catch (_: CancellationException) {
            kotlinx.coroutines.currentCoroutineContext().ensureActive()
            return false
        } catch (_: android.database.sqlite.SQLiteException) { return false }
        if (added) notifyLibraryChanged()
        return true
    }

    fun clearCookieReadPreviewDisplay(originId: String) {
        if (cookiePreviewDisplay?.originId == originId) cookiePreviewDisplay = null
    }

    fun navigateToCookieMetadataCompletion() {
        val modern = flow.modern
        val packageInfo = modern.cookieMetadataRequiredPackage ?: return
        val origin = navController.currentBackStackEntry ?: return
        val current = flow.controlledBrowserOwner(packageInfo)
        if (!current() || !installer.isCurrentInstallation(packageInfo)) return
        if (!org.tsuyomi.core.webview.ControlledWebLoginSession.isCookieMetadataSupported()) {
            modern.cookieMetadataProviderUnavailable()
            return
        }
        nativeVerification?.let { clearNativeReadVerification(it.entryId) }
        renewalRetryAdmission = null
        origin.savedStateHandle[NativeReadSessionOnlyKey] = packageInfo.packageSha256
        modern.dismissCookieMetadataPrompt()
        navController.navigate(Routes.Verification)
        val entry = navController.currentBackStackEntry ?: return
        entry.savedStateHandle[CookieMetadataVerificationKey] = true
        entry.savedStateHandle[VerificationSourceIdKey] = packageInfo.manifest.sourceId.value
        entry.savedStateHandle[VerificationPackageShaKey] = packageInfo.packageSha256
        cookieMetadataVerification = CookieMetadataVerificationBinding(entry.id, origin.id, packageInfo,
            flow.mediaOwnerGeneration, flow.mediaRetirement, current)
    }
    fun nativeReadVerification(entryId: String): NativeReadVerificationBinding? = nativeVerification?.takeIf { it.entryId == entryId }
    fun nativeReadVerificationIsCurrent(entryId: String): Boolean = nativeReadVerification(entryId)?.let { nativeReadVerificationCurrent(it) } == true
    fun hasNativeReadVerificationFrom(originId: String): Boolean = nativeVerification?.let {
        it.originId == originId && it.entryId == navController.currentBackStackEntry?.id
    } == true
    fun hasCurrentNativeReadRecoveryFrom(originId: String, packageInfo: VerifiedHxpPackage?): Boolean {
        if (packageInfo == null) return false
        val verification = nativeVerification?.takeIf { it.originId == originId }
        if (verification != null && verification.packageInfo.packageSha256 == packageInfo.packageSha256 &&
            verification.packageInfo.effectiveGrantFingerprint == packageInfo.effectiveGrantFingerprint && nativeReadVerificationCurrent(verification)) return true
        return hasNativeReadRenewalRetry(originId, packageInfo)
    }

    fun hasNativeReadRenewalRetry(originId: String, packageInfo: VerifiedHxpPackage): Boolean {
        val admitted = renewalRetryAdmission ?: return false
        return navController.currentBackStackEntry?.savedStateHandle?.get<Long>(NativeReadRenewalRetryKey) == admitted.token &&
            nativeReadRenewalRetryIsCurrent(admitted, originId, packageInfo)
    }

    private fun nativeReadRenewalRetryIsCurrent(admitted: NativeReadRenewalRetryAdmission, originId: String, packageInfo: VerifiedHxpPackage): Boolean =
        admitted.originId == originId && navController.currentBackStackEntry?.id == originId &&
            admitted.packageInfo.manifest.sourceId == packageInfo.manifest.sourceId &&
            admitted.packageInfo.packageSha256 == packageInfo.packageSha256 &&
            admitted.packageInfo.effectiveGrantFingerprint == packageInfo.effectiveGrantFingerprint &&
            flow.mediaOwnerGeneration == admitted.ownerGeneration && flow.mediaRetirement == admitted.retirement &&
            flow.operationPackage?.packageSha256 == packageInfo.packageSha256 &&
            flow.operationPackage?.effectiveGrantFingerprint == packageInfo.effectiveGrantFingerprint &&
            installer.isCurrentInstallation(admitted.packageInfo)

    fun requiresExplicitNativeRead(packageInfo: VerifiedHxpPackage? = flow.operationPackage): Boolean = packageInfo != null &&
        navController.currentBackStackEntry?.savedStateHandle?.get<String>(NativeReadSessionOnlyKey) == packageInfo.packageSha256
    fun beginExplicitNativeRead() { navController.currentBackStackEntry?.savedStateHandle?.remove<String>(NativeReadSessionOnlyKey) }

    fun consumeNativeReadRenewalRetry(originId: String, token: Long, packageInfo: VerifiedHxpPackage,
        fallback: suspend () -> Unit): (suspend () -> Unit)? {
        val admitted = renewalRetryAdmission?.takeIf { it.originId == originId && it.token == token } ?: return null
        renewalRetryAdmission = null
        if (!nativeReadRenewalRetryIsCurrent(admitted, originId, packageInfo)) return null
        return admitted.retry ?: {
            admitted.capability.withRetryBudget(packageInfo.manifest.sourceId.value, packageInfo.packageSha256,
                packageInfo.effectiveGrantFingerprint, admission = {
                    kotlinx.coroutines.currentCoroutineContext().ensureActive()
                    if (!nativeReadRenewalRetryIsCurrent(admitted, originId, packageInfo)) {
                        throw CancellationException("Native read renewal retired")
                    }
                }) { fallback() }
        }
    }

    fun clearNativeReadVerification(entryId: String, completed: Boolean = false) {
        verifiedChapterHandoff?.takeIf { it.entryId == entryId }?.let { handoff ->
            handoff.originState[NativeReadSessionOnlyKey] = handoff.packageInfo.packageSha256
            verifiedChapterHandoff = null
            flow.discardChapterVerifiedPage()
        }
        val binding = nativeReadVerification(entryId) ?: return
        val ownsSource = flow.mediaOwnerGeneration == binding.ownerGeneration && flow.mediaRetirement == binding.retirement &&
            flow.operationPackage?.packageSha256 == binding.packageInfo.packageSha256 &&
            flow.operationPackage?.effectiveGrantFingerprint == binding.packageInfo.effectiveGrantFingerprint
        if (!completed && ownsSource) downgradeAutomaticNativeReadRenewal(binding)
        nativeVerification = null
        if (ownsSource && binding.current()) binding.clear()
    }

    fun navigateToModernReadVerification(surface: String, fallbackPackage: VerifiedHxpPackage? = null) {
        val originId = navController.currentBackStackEntry?.id ?: return
        if (flow.modern.cookieMetadataRequiredPackage != null) {
            if (flow.modern.cookieMetadataProviderUnsupported) navigateToCookieReadPreviewOrLogin()
            else navigateToCookieMetadataCompletion()
            return
        }
        val modern = flow.modern
        if (modern.verificationNavigationBlocked) {
            (flow.operationPackage ?: fallbackPackage)?.let { navController.currentBackStackEntry?.savedStateHandle?.set(NativeReadSessionOnlyKey, it.packageSha256) }
            if (fallbackPackage != null && flow.operationPackage?.manifest?.sourceId != fallbackPackage.manifest.sourceId) {
                openOrdinaryVerification(fallbackPackage)
            } else navigateToVerification()
            return
        }
        val capability = modern.readVerification(surface, originId)
        if (capability == null) {
            if (modern.failure == "verification-required") (flow.operationPackage ?: fallbackPackage)?.let {
                navController.currentBackStackEntry?.savedStateHandle?.set(NativeReadSessionOnlyKey, it.packageSha256)
            }
            if (fallbackPackage != null && flow.operationPackage?.manifest?.sourceId != fallbackPackage.manifest.sourceId) {
                openOrdinaryVerification(fallbackPackage)
            } else navigateToVerification()
            return
        }
        val packageInfo = flow.operationPackage ?: fallbackPackage ?: return
        navigateToNativeReadVerification(packageInfo, capability,
            { modern.readVerification(surface, originId) === capability }, modern::clearReadVerification)
    }

    fun autoRenewNativeRead(packageInfo: VerifiedHxpPackage,
        capability: org.tsuyomi.source.extensionmanager.SourceReadVerification,
        current: () -> Boolean, clear: () -> Unit, originId: String,
        route: String = Routes.Verification): Boolean {
        val origin = navController.currentBackStackEntry ?: return false
        if (!capability.automaticResumeAllowed || !SourceGatewayFactory.automaticVerifiedGetAllowed(packageInfo)) return false
        if (origin.id != originId || !origin.lifecycle.currentState.isAtLeast(androidx.lifecycle.Lifecycle.State.RESUMED) ||
            nativeVerification != null || !current() ||
            flow.operationPackage?.packageSha256 != packageInfo.packageSha256 ||
            flow.operationPackage?.effectiveGrantFingerprint != packageInfo.effectiveGrantFingerprint) return false
        val sourceId = packageInfo.manifest.sourceId.value
        val now = SystemClock.elapsedRealtime()
        if (automaticRenewalStarted[sourceId]?.let { now - it < 10 * 60_000L } == true) return false
        automaticRenewalStarted[sourceId] = now
        navigateToNativeReadVerification(packageInfo, capability, current, clear, route, automaticRenewal = true)
        return true
    }

    fun abortAutomaticNativeReadRenewal(entryId: String) {
        nativeReadVerification(entryId)?.takeIf(::nativeReadVerificationCurrent)?.let(::downgradeAutomaticNativeReadRenewal)
    }

    private fun downgradeAutomaticNativeReadRenewal(binding: NativeReadVerificationBinding) {
        if (!binding.automaticRenewal) return
        // This handle was captured with originId, so Back/pop/disposal cannot redirect the downgrade.
        binding.originState[NativeReadSessionOnlyKey] = binding.packageInfo.packageSha256
        binding.automaticRenewal = false
    }

    fun navigateToNativeReadVerification(packageInfo: VerifiedHxpPackage,
        capability: org.tsuyomi.source.extensionmanager.SourceReadVerification,
        current: () -> Boolean, clear: () -> Unit, route: String = Routes.Verification, automaticRenewal: Boolean = false) {
        val origin = navController.currentBackStackEntry ?: return
        if (!current() || flow.operationPackage?.packageSha256 != packageInfo.packageSha256 ||
            flow.operationPackage?.effectiveGrantFingerprint != packageInfo.effectiveGrantFingerprint) return
        val automatic = automaticRenewal && capability.automaticResumeAllowed
        nativeVerification?.let { clearNativeReadVerification(it.entryId) }
        if (!automatic) origin.savedStateHandle[NativeReadSessionOnlyKey] = packageInfo.packageSha256
        navController.navigate(route)
        val entry = navController.currentBackStackEntry ?: return
        entry.savedStateHandle.apply {
            set(NativeReadVerificationKey, true)
            set(VerificationSourceIdKey, packageInfo.manifest.sourceId.value)
            set(VerificationPackageShaKey, packageInfo.packageSha256)
        }
        nativeVerification = NativeReadVerificationBinding(entry.id, origin.id, packageInfo, capability,
            flow.mediaOwnerGeneration, flow.mediaRetirement, current, clear, automatic, origin.savedStateHandle,
            flow.modern.renewalReadRetry(capability, origin.id) { navController.currentBackStackEntry?.id == origin.id })
    }

    suspend fun nativeReadVerificationUrl(entryId: String): String? {
        val binding = nativeReadVerification(entryId) ?: return null
        if (!nativeReadVerificationCurrent(binding)) { clearNativeReadVerification(entryId); return null }
        return try {
            val requested = binding.capability.requestUrl(binding.packageInfo.manifest.sourceId.value,
                binding.packageInfo.packageSha256, binding.packageInfo.effectiveGrantFingerprint)
            val url = if (binding.capability.automaticResumeAllowed) requested else {
                // A semantic POST challenge opens login, never a GET substituted for its body.
                val origins = binding.packageInfo.manifest.capabilities.webLogin.origins
                binding.packageInfo.manifest.homepage?.takeIf { homepage ->
                    val uri = java.net.URI(homepage)
                    origins.any { origin ->
                        val allowed = java.net.URI(origin.canonical)
                        uri.scheme.equals(allowed.scheme, true) && uri.host.equals(allowed.host, true) &&
                            (if (uri.port == -1) 443 else uri.port) == (if (allowed.port == -1) 443 else allowed.port)
                    }
                } ?: origins.firstOrNull()?.canonical
            }
            if (nativeReadVerificationCurrent(binding)) url else { clearNativeReadVerification(entryId); null }
        } catch (cancelled: CancellationException) {
            clearNativeReadVerification(entryId)
            kotlinx.coroutines.currentCoroutineContext().ensureActive()
            null
        } catch (_: org.tsuyomi.source.extensionmanager.SourceProjectionException) { clearNativeReadVerification(entryId); null }
    }

    suspend fun classifyNativeReadRenewal(entryId: String, snapshot: CapturedVerifiedPage): Boolean {
        val binding = nativeReadVerification(entryId) ?: return false
        if (!binding.automaticRenewal || !nativeReadVerificationCurrent(binding)) return false
        val accepted = flow.classifyNativeReadVerification(binding.packageInfo, binding.capability, snapshot)
        return accepted && binding.automaticRenewal && nativeReadVerificationCurrent(binding)
    }

    private fun nativeReadVerificationCurrent(binding: NativeReadVerificationBinding): Boolean =
        nativeVerification === binding && navController.currentBackStackEntry?.id == binding.entryId &&
            navController.previousBackStackEntry?.id == binding.originId && binding.current() &&
            flow.mediaOwnerGeneration == binding.ownerGeneration &&
            flow.mediaRetirement == binding.retirement &&
            flow.operationPackage?.packageSha256 == binding.packageInfo.packageSha256 &&
            flow.operationPackage?.effectiveGrantFingerprint == binding.packageInfo.effectiveGrantFingerprint &&
            installer.isCurrentInstallation(binding.packageInfo)

    fun openSearchVerification(search: SourceSearchRouteOwner, sourceId: String) {
        val binding = search.verification(sourceId) ?: return
        searchVerification = binding
        navController.navigate(Routes.VerifiedPage)
    }

    private var openingRequest = 0L
    private var activeOpeningSourceId: String? = null
    internal var libraryOpeningTitle by mutableStateOf<String?>(null)
        private set
    internal enum class OpeningFailure(val message: String) {
        SOURCE("来源当前不可用，请检查安装与授权。"),
        SUMMARY("无法恢复这本书的地址，请检查本地记录。"),
        CONTENT("无法恢复上次阅读的位置，请检查来源或本地缓存。"),
    }
    internal class FailedOpening(
        val cause: OpeningFailure,
        val entry: LibraryEntry,
        val resume: Boolean,
        val origin: androidx.navigation.NavBackStackEntry?,
        val sourceId: String,
        val authority: Triple<Long?, String?, String?>,
    )
    internal var failedOpening by mutableStateOf<FailedOpening?>(null)
        private set

    private suspend fun currentOpeningAuthority(sourceId: String): Triple<Long?, String?, String?> {
        val credentials = (flow.applicationContext as? TsuyomiApplication)?.sourceCredentials
        val handoverRevision = credentials?.handoverChanges?.value
        val pkg = installer.trustedInstalledPackage(sourceId)
        val (ownerGeneration, credentialRevision) = withContext(Dispatchers.IO) {
            val gen = pkg?.let {
                try { SourceGatewayFactory.ownerGeneration(flow.applicationContext, it) }
                catch (_: org.tsuyomi.core.security.CredentialStorageException) { null }
            }
            val rev = pkg?.let {
                try { SourceGatewayFactory.credentialStorageRevision(flow.applicationContext, it) }
                catch (_: org.tsuyomi.core.security.CredentialStorageException) { null }
            }
            gen to rev
        }
        return Triple(handoverRevision, ownerGeneration, credentialRevision)
    }

    internal fun retireLibraryOpening() {
        openingRequest++
        activeOpeningSourceId = null
        libraryOpeningTitle = null
        failedOpening = null
    }

    internal fun retireLibraryOpeningForSources(sourceIds: Set<String>) {
        if (activeOpeningSourceId in sourceIds) {
            openingRequest++
            activeOpeningSourceId = null
            libraryOpeningTitle = null
        }
        if (failedOpening?.sourceId in sourceIds) {
            failedOpening = null
        }
    }

    internal suspend fun retryLibraryOpening(failure: FailedOpening) {
        if (failedOpening !== failure || navController.currentBackStackEntry !== failure.origin) return
        if (currentOpeningAuthority(failure.sourceId) != failure.authority) {
            retireLibraryOpening()
            return
        }
        if (failure.resume && resumeReading(failure.entry)) return
        if (navController.currentBackStackEntry === failure.origin) openLibraryDetail(failure.entry)
    }

    /** No suspension between admitting the mounted summary, selecting it and installing its entry. */
    private fun navigateDetail(packageInfo: VerifiedHxpPackage, book: SourceBookSummary, args: Bundle = Bundle(),
        entry: LibraryEntry? = null, fromCatalog: Boolean = false, selectionAlreadyBegun: Boolean = false): Boolean {
        if (packageInfo.manifest.sourceId.value != book.identity.sourceId) return false
        if (fromCatalog || entry != null) {
            if (!installer.isCurrentInstallation(packageInfo)) return false
        } else if (!flow.controlledBrowserOwner(packageInfo)()) return false
        if (!SourceGatewayFactory.canUseOwner(flow.applicationContext, packageInfo)) return false
        val generation = SourceGatewayFactory.savedNavigationGeneration(flow.applicationContext, packageInfo)
        args.putString(DetailSourceIdKey, book.identity.sourceId)
        args.putString(DetailPackageShaKey, packageInfo.packageSha256)
        args.putString(DetailGrantKey, packageInfo.effectiveGrantFingerprint.orEmpty())
        args.putString(DetailHandoverKey, generation)
        args.putString(DetailSummaryKey, SourceValueCodec.encodeSummary(book).toString())
        if (!selectionAlreadyBegun) {
            if (fromCatalog || entry != null) flow.beginSummarySelection(book, packageInfo, entry?.progress)
            else flow.beginDetailSelection(book)
        }
        navController.navigateToBookRoute(Routes.Detail, args)
        return true
    }

    suspend fun openHomeBook(packageInfo: VerifiedHxpPackage, book: SourceBookSummary, origin: androidx.navigation.NavBackStackEntry): Boolean {
        fun ownsOrigin() = navController.currentBackStackEntry === origin &&
            origin.destination.route != Routes.Detail && installer.isCurrentInstallation(packageInfo) &&
            (origin.destination.route != Routes.SourceHome || isStillOnSourceHome(packageInfo, origin.id))
        if (book.identity.sourceId != packageInfo.manifest.sourceId.value || !ownsOrigin()) return false
        kotlinx.coroutines.currentCoroutineContext().ensureActive()
        val request = ++openingRequest
        flow.beginSummarySelection(book, packageInfo, null)
        flow.seedCachedDetailForNavigation(book, packageInfo) { request == openingRequest && ownsOrigin() }
        if (request != openingRequest || !ownsOrigin()) return false
        return navigateDetail(packageInfo, book, fromCatalog = true, selectionAlreadyBegun = true)
    }

    suspend fun openSearchBook(search: SourceSearchRouteOwner, book: SourceBookSummary): Boolean {
        val origin = navController.currentBackStackEntry ?: return false
        val request = ++openingRequest
        return withContext(Dispatchers.Main.immediate) {
            val packageInfo = search.packageFor(book) ?: return@withContext false
            if (request != openingRequest || navController.currentBackStackEntry !== origin ||
                !installer.isCurrentInstallation(packageInfo)) return@withContext false
            flow.beginSummarySelection(book, packageInfo, null)
            flow.seedCachedDetailForNavigation(book, packageInfo) {
                request == openingRequest && navController.currentBackStackEntry === origin &&
                    installer.isCurrentInstallation(packageInfo)
            }
            if (request != openingRequest || navController.currentBackStackEntry !== origin ||
                !installer.isCurrentInstallation(packageInfo)) return@withContext false
            navigateDetail(packageInfo, book, fromCatalog = true, selectionAlreadyBegun = true)
        }
    }

    var credentialGeneration by mutableLongStateOf(0L)
        private set

    val remoteLibraryAvailable: Boolean
        get() = installer.activePackage?.let { it.hasWebsiteFavorites && installer.isSourceEnabled(it.manifest.sourceId.value) } == true
    val sourceHomeAvailable: Boolean
        get() = installer.activePackage?.let { it.hasSourceHome && installer.isSourceEnabled(it.manifest.sourceId.value) } == true

    suspend fun setSourceOption(sourceId: String, enabled: Boolean, favoritesPull: Boolean) {
        kotlinx.coroutines.withContext(kotlinx.coroutines.NonCancellable) {
            val before = library.sourceRemotePolicy(sourceId) ?: return@withContext
            val saved = installer.setSourceOption(sourceId, enabled, favoritesPull) ?: return@withContext
            flow.sourceOptionsChanged(sourceId,
                sourceEnabledChanged = before.sourceEnabledRevision != saved.sourceEnabledRevision,
                favoritesPullChanged = before.favoritesPullRevision != saved.favoritesPullRevision)
        }
    }

    /** Covers use the requested Detail/Reader package without changing the Browse preference. */
    fun coverCacheState(packageInfo: VerifiedHxpPackage? = installer.activePackage, capturedCredentialPartition: String? = null): SourceCoverCacheState =
        coverCache.resolve(packageInfo, capturedCredentialPartition, flow.mediaOwnerGeneration, flow.mediaRetirement)

    /** Canonical ordinary Reader entry retains its source independently of the Browse preference. */
    fun openReader(
        packageInfo: VerifiedHxpPackage, book: SourceBookSummary, chapter: SourceChapter, offlineOnly: Boolean,
    ): Boolean = navigateReader(packageInfo, book, chapter, offlineOnly, preparedResume = null)

    private fun navigateReader(
        packageInfo: VerifiedHxpPackage, book: SourceBookSummary, chapter: SourceChapter, offlineOnly: Boolean,
        preparedResume: SourceFlowController.PreparedResume?,
    ): Boolean {
        if (packageInfo.manifest.sourceId.value != book.identity.sourceId ||
            flow.selectedBook?.identity != book.identity || flow.selectedChapter != chapter ||
            !flow.controlledBrowserOwner(packageInfo)() || preparedResume?.load?.sourceOwner?.invoke() == false) {
            preparedResume?.inFlightChapter?.cancel()
            return false
        }
        val arguments = Bundle().apply {
            putString(ReaderSourceIdKey, book.identity.sourceId)
            putString(ReaderPackageShaKey, packageInfo.packageSha256)
            putString(ReaderGrantKey, packageInfo.effectiveGrantFingerprint.orEmpty())
            putString(ReaderHandoverGenerationKey, SourceGatewayFactory.savedNavigationGeneration(flow.applicationContext, packageInfo))
            putString(ReaderSummaryKey, SourceValueCodec.encodeSummary(book).toString())
            putByteArray(ReaderChapterKey, SourceValueCodec.encodeDirectory(SourceDirectory(book.identity, listOf(chapter))))
            putString(ReaderNavigationSessionKey, flow.navigationSession)
            putString(ReaderSelectionIdKey, flow.readerSelectionId)
            putBoolean(ReaderOfflineKey, offlineOnly)
        }
        val preparedToken = preparedResume?.let { resume ->
            flow.stagePreparedResumeLoad(resume, packageInfo, book, chapter, arguments) { state ->
                val entry = navController.currentBackStackEntry
                entry?.destination?.route == Routes.Reader && entry.savedStateHandle === state &&
                    installer.isCurrentInstallation(packageInfo)
            }
        }
        preparedToken?.let { arguments.putString(ReaderPreparedResumeKey, it) }
        try {
            navController.navigateToBookRoute(Routes.Reader, arguments)
        } catch (error: Exception) {
            preparedToken?.let(flow::discardPreparedResumeLoad)
            throw error
        }
        return true
    }

    fun navigateBackFromHomeFeature(): Boolean = flow.home.navigateBackFromFeature { filters, cursor ->
        flow.loadHome(filters, cursor)
    }


    fun requestImport() {
        requestImportAction()
    }
    suspend fun navigateToSourceHome() = sourceHomeSwitchMutex.withLock {
        val packageInfo = installer.activePackage ?: return@withLock
        if (!installer.isSourceEnabled(packageInfo.manifest.sourceId.value)) return@withLock
        val origin = navController.currentBackStackEntry ?: return@withLock
        fun current() = navController.currentBackStackEntry === origin &&
            installer.activePackage?.packageSha256 == packageInfo.packageSha256 &&
            installer.activePackage?.effectiveGrantFingerprint == packageInfo.effectiveGrantFingerprint
        val active = flow.operationPackage
        if (active?.packageSha256 != packageInfo.packageSha256 ||
            active.effectiveGrantFingerprint != packageInfo.effectiveGrantFingerprint
        ) {
            val prepared = prepareSourceSession(packageInfo) ?: return@withLock
            try {
                val preRead = if (prepared.borrowed == null) flow.readHomeSeedForNavigation(packageInfo) else null
                if (!current() || !installer.isSourceEnabled(packageInfo.manifest.sourceId.value) ||
                    !flow.commitPreparedSourceSession(prepared)) return@withLock
                if (current() && preRead != null) flow.applyHomeSeedForNavigation(packageInfo, preRead)
            } finally {
                flow.discardPreparedSourceSession(prepared)
            }
        } else {
            flow.commitHomeSource(packageInfo)
            if (current()) flow.seedCachedHomeForNavigation(packageInfo)
        }
        if (current()) navController.navigate(Routes.SourceHome)
    }
    fun navigateToRemoteLibrary() {
        val sourceId = (flow.operationPackage ?: installer.activePackage)?.manifest?.sourceId?.value ?: return
        navController.navigate(Routes.libraryMirror(sourceId))
    }
    fun navigateToVerification() {
        if (navController.currentDestination?.route == Routes.SourceHome && flow.operationPackage?.sourcePolicy?.home != null &&
            navController.currentBackStackEntry?.id?.let { flow.modern.ownsReadFailure("home", it) } == true) {
            val modern = flow.modern
            if (!modern.verificationNavigationBlocked && navController.currentBackStackEntry?.id?.let { modern.readVerification("home", it) } != null) {
                navigateToModernReadVerification("home")
                return
            }
            // A retired paused handle blocks replay, not an explicit session-only login visit.
            if (modern.failure == "verification-required" || modern.verificationNavigationBlocked)
                flow.operationPackage?.let { navController.currentBackStackEntry?.savedStateHandle?.set(NativeReadSessionOnlyKey, it.packageSha256) }
        }
        val packageInfo = flow.operationPackage ?: installer.activePackage ?: return
        openOrdinaryVerification(packageInfo)
    }

    fun navigateToVerificationFor(packageInfo: VerifiedHxpPackage) = openOrdinaryVerification(packageInfo)

    private fun openOrdinaryVerification(packageInfo: VerifiedHxpPackage) {
        navController.navigate(Routes.Verification)
        navController.currentBackStackEntry?.savedStateHandle?.apply {
            set(VerificationSourceIdKey, packageInfo.manifest.sourceId.value)
            set(VerificationPackageShaKey, packageInfo.packageSha256)
        }
    }

    suspend fun refreshInstalledSources() {
        if (installer.mutationPending) return
        if ((installer.state as? org.tsuyomi.feature.browse.BrowseUiState.Failure)?.inventory == true) {
            installer.restoreInstalled()
        } else if (installer.catalog.state.status == org.tsuyomi.feature.browse.BrowseCatalogStatus.UNAVAILABLE) {
            installer.refreshInstalled()
        } else {
            installer.catalog.refresh()
        }
    }

    suspend fun uninstallSource(sourceId: String, managementRevision: Long): Boolean = sourceHomeSwitchMutex.withLock {
        val removedForegroundSource = flow.operationPackage?.manifest?.sourceId?.value == sourceId ||
            flow.selectedBook?.identity?.sourceId == sourceId
        val removalEntryId = navController.currentBackStackEntry?.id
        installer.uninstall(sourceId, managementRevision) {
            // The installer's committed NonCancellable tail owns all mandatory removal cleanup.
            try {
                flow.removeSource(sourceId)
            } finally {
                if (removedForegroundSource) coverCache.clear()
                try {
                    if (removedForegroundSource && navController.currentBackStackEntry?.id == removalEntryId &&
                        navController.currentDestination?.route != Routes.Browse) {
                        navController.navigate(Routes.Browse) {
                            popUpTo(Routes.Browse) { inclusive = true }
                            launchSingleTop = true
                        }
                    }
                } finally {
                    onLibraryChanged()
                }
            }
        }
    }


    fun openInstalledSource() {
        installer.activePackage?.let { openSourceSearch(it.manifest.sourceId.value) }
    }

    // A restored stack may still name Home after search-only selection was persisted.
    // Resolve the committed stack change without waiting for that empty parent to draw.
    @Composable
    fun RecoverSearchOnlyHome() {
        val target = installer.activePackage?.takeUnless { it.hasSourceHome } ?: return
        LaunchedEffect(navController, target) {
            navController.currentBackStackEntryFlow.collect { entry ->
                if (entry.destination.route == Routes.SourceHome && navController.currentBackStackEntry === entry &&
                    installer.activePackage === target
                ) openSourceSearch(target.manifest.sourceId.value, replaceHome = true)
            }
        }
    }

    fun openSourceSearch(sourceId: String, replaceHome: Boolean = false) {
        navController.navigate(Routes.Search) {
            if (replaceHome) {
                popUpTo(Routes.SourceHome) { inclusive = true }
                launchSingleTop = true
            }
        }
        navController.currentBackStackEntry?.let { sourceSearchRouteOwner(it, this).enterSource(sourceId) }
    }

    suspend fun openModernTagSearch(sourceId: String, tag: String) {
        navController.navigate(Routes.Search)
        val entry = navController.currentBackStackEntry ?: return
        val search = sourceSearchRouteOwner(entry, this)
        search.submitTag(sourceId, tag)
    }

    suspend fun switchSourceHome(sourceId: String): SourceHomeSwitchResult = sourceHomeSwitchMutex.withLock {
        if (!installer.isSourceEnabled(sourceId)) return@withLock SourceHomeSwitchResult.UNAVAILABLE
        val current = installer.activePackage ?: return@withLock SourceHomeSwitchResult.UNAVAILABLE
        val originId = navController.currentBackStackEntry?.id ?: return@withLock SourceHomeSwitchResult.UNAVAILABLE
        if (current.manifest.sourceId.value == sourceId) return@withLock SourceHomeSwitchResult.CURRENT_SOURCE
        if (installer.mutationPending || !isStillOnSourceHome(current, originId)) return@withLock SourceHomeSwitchResult.UNAVAILABLE
        // The new choice supersedes an earlier book tap before even archive resolution can suspend.
        openingRequest++
        val stagedPackage = installer.resolveInstalledSource(sourceId)
            ?.takeIf { it.manifest.sourceId.value == sourceId }
            ?: return@withLock SourceHomeSwitchResult.UNAVAILABLE
        val prepared = prepareSourceSession(stagedPackage)
            ?: return@withLock SourceHomeSwitchResult.UNAVAILABLE
        try {
            if (!isStillOnSourceHome(current, originId)) return@withLock SourceHomeSwitchResult.UNAVAILABLE

            val selected = installer.activateInstalledSource(sourceId, stagedPackage.packageSha256) { candidate ->
                isStillOnSourceHome(current, originId) && installer.isSourceEnabled(sourceId) &&
                    candidate.effectiveGrantFingerprint == stagedPackage.effectiveGrantFingerprint &&
                    flow.commitPreparedSourceSession(prepared)
            } ?: return@withLock SourceHomeSwitchResult.UNAVAILABLE
            // Retire taps made during preparation too: A → B → A reuses the Home entry.
            openingRequest++
            if (selected.hasSourceHome) {
                SourceHomeSwitchResult.OPENED_HOME
            } else {
                openSourceSearch(sourceId, replaceHome = true)
                SourceHomeSwitchResult.OPENED_SEARCH
            }
        } catch (_: java.io.IOException) {
            SourceHomeSwitchResult.UNAVAILABLE
        } finally {
            flow.discardPreparedSourceSession(prepared)
        }
    }

    private suspend fun prepareSourceSession(packageInfo: VerifiedHxpPackage): PreparedSourceSession? = try {
        flow.prepareSourceSession(packageInfo)
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (_: SourceException) {
        null
    } catch (_: IllegalStateException) {
        null
    }

    private fun isStillOnSourceHome(packageInfo: VerifiedHxpPackage, entryId: String): Boolean =
        navController.currentDestination?.route == Routes.SourceHome &&
            navController.currentBackStackEntry?.id == entryId &&
            installer.activePackage?.packageSha256 == packageInfo.packageSha256

    suspend fun refreshSourceHome() {
        if (installer.activePackage == null) return
        if (installer.activePackage?.sourcePolicy?.home != null) {
            beginExplicitNativeRead()
            flow.modern.loadHome(selected = flow.modern.home?.selectedFilters, recoveryOwnerId = navController.currentBackStackEntry?.id)
            return
        }
        flow.home.refresh { filters, cursor ->
            flow.loadHome(filters, cursor)
        }
    }
    private var openingFavorite = false
    private var pendingFavoriteOpen: ((androidx.navigation.NavBackStackEntry, String) -> Boolean)? = null

    fun consumeFavoriteOpen(entry: androidx.navigation.NavBackStackEntry, bookKey: String): Boolean {
        val pending = pendingFavoriteOpen ?: return false
        pendingFavoriteOpen = null
        return pending(entry, bookKey)
    }

    suspend fun openFavoriteDetail(packageInfo: VerifiedHxpPackage, book: SourceBookSummary, origin: androidx.navigation.NavBackStackEntry): Boolean {
        if (openingFavorite || navController.currentBackStackEntry !== origin ||
            packageInfo.manifest.sourceId.value != book.identity.sourceId) return false
        openingFavorite = true
        try {
            // The visible mirror already mounted a session. Do not reopen under a new actor for an old row.
            val owner = flow.controlledBrowserOwner(packageInfo)
            fun current() = owner() && navController.currentBackStackEntry === origin
            if (!current()) return false
            kotlinx.coroutines.currentCoroutineContext().ensureActive()
            openingRequest++
            pendingFavoriteOpen = { entry, key ->
                navController.currentBackStackEntry === entry && navController.previousBackStackEntry === origin &&
                    key == book.identity.storageKey && flow.selectedBook?.identity == book.identity && owner()
            }
            return navigateDetail(packageInfo, book, Bundle().apply {
                putString(DetailFavoriteBookOpenKey, book.identity.storageKey)
            }).also { opened -> if (!opened) pendingFavoriteOpen = null }
        } finally { openingFavorite = false }
    }

    private enum class OpeningResult { OPENED, NOT_APPLICABLE, FAILED, SUPERSEDED }

    suspend fun openLibraryDetail(entry: LibraryEntry): Boolean =
        openLibraryTarget(entry, resume = false) == OpeningResult.OPENED

    /** The shelf callback reports consumption, not navigation. Only an inapplicable Continue may open Detail. */
    suspend fun resumeReading(entry: LibraryEntry): Boolean =
        openLibraryTarget(entry, resume = true) != OpeningResult.NOT_APPLICABLE

    private suspend fun openLibraryTarget(entry: LibraryEntry, resume: Boolean): OpeningResult {
        val identity = entry.book.identity as? BookIdentity.Remote ?: return OpeningResult.NOT_APPLICABLE
        val origin = navController.currentBackStackEntry
        val request = ++openingRequest
        activeOpeningSourceId = identity.sourceId
        fun current() = request == openingRequest && navController.currentBackStackEntry === origin
        failedOpening = null
        var cause = OpeningFailure.SOURCE
        suspend fun failed(): OpeningResult {
            val authority = currentOpeningAuthority(identity.sourceId)
            if (!current()) return OpeningResult.SUPERSEDED
            failedOpening = FailedOpening(cause, entry, resume, origin, identity.sourceId, authority)
            return OpeningResult.FAILED
        }
        return try {
            kotlinx.coroutines.coroutineScope {
                val openingIndicator = launch {
                    kotlinx.coroutines.delay(100L)
                    if (current()) libraryOpeningTitle = entry.book.title
                }
                try {
                    // An already validated local summary can enter Detail immediately. Its destination
                    // still resolves the exact installation before opening a client or accepting reads.
                    val canonicalUrl = entry.book.canonicalUrl
                    val installed = installer.trustedInstalledPackage(identity.sourceId)
                    val pkg = installed ?: installer.resolveInstalledSource(identity.sourceId) ?: return@coroutineScope failed()
                    if (!current()) return@coroutineScope OpeningResult.SUPERSEDED
                    if (resume && pkg.sourcePolicy?.forum != null) return@coroutineScope OpeningResult.NOT_APPLICABLE
                    if (resume) {
                        val openDeferred = if (flow.controlledBrowserOwner(pkg)()) null else async { flow.open(pkg) }
                        val archiveCurrentDeferred = async(Dispatchers.IO) {
                            if (installed === pkg) installer.matchesCurrentArchiveFast(pkg)
                            else installer.resolveInstalledSource(identity.sourceId) === pkg
                        }
                        val historyDeferred = async { library.readerHistoryEntry(identity) }
                        val bookmarksDeferred = async { flow.bookmarks(identity) }
                        val preferences = (flow.applicationContext as TsuyomiApplication).readerPreferencesRepository
                        val defaultPreferences = org.tsuyomi.shared.backup.PortableReaderPreferences()
                        val cachedFlow = preferences.cachedRequestedFlow(identity, defaultPreferences)
                        val requestedFlowDeferred = if (cachedFlow != null) null else async {
                            preferences.requestedFlow(identity, defaultPreferences).first()
                        }
                        val preloadedSavedId = entry.progress?.locator?.takeIf { it.document.book == identity }?.document?.contentId
                        val preloadedResumeDeferred = if (openDeferred != null || preloadedSavedId != null) {
                            async(Dispatchers.IO) {
                                val authority = try {
                                    SourceGatewayFactory.durableOwner(flow.applicationContext, pkg)
                                } catch (_: org.tsuyomi.core.security.CredentialStorageException) {
                                    null
                                } ?: return@async null
                                val enabledTask = if (!entry.sourceAvailable) null else async {
                                    library.sourceRemotePolicy(identity.sourceId)?.sourceEnabled == true
                                }
                                val doc = preloadedSavedId?.let {
                                    flow.readPreloadedResumeDocument(identity, it, authority)
                                }
                                SourceFlowController.PreloadedResumeRead(
                                    authority = authority,
                                    savedId = preloadedSavedId,
                                    document = doc,
                                    sourceEnabled = enabledTask?.await(),
                                )
                            }
                        } else null
                        if (openDeferred != null && openDeferred.await() in setOf(SourceSessionOpenResult.UNAVAILABLE, SourceSessionOpenResult.SUPERSEDED)) {
                            archiveCurrentDeferred.cancel()
                            historyDeferred.cancel()
                            bookmarksDeferred.cancel()
                            requestedFlowDeferred?.cancel()
                            preloadedResumeDeferred?.cancel()
                            return@coroutineScope failed()
                        }
                        if (!current()) {
                            archiveCurrentDeferred.cancel()
                            historyDeferred.cancel()
                            bookmarksDeferred.cancel()
                            requestedFlowDeferred?.cancel()
                            preloadedResumeDeferred?.cancel()
                            return@coroutineScope OpeningResult.SUPERSEDED
                        }
                        cause = OpeningFailure.CONTENT
                        val session = flow.controlledBrowserOwner(pkg)
                        fun admitted() = current() && session() && installer.isCurrentInstallation(pkg)
                        val history = historyDeferred.await()
                        if (!admitted()) {
                            archiveCurrentDeferred.cancel()
                            bookmarksDeferred.cancel()
                            requestedFlowDeferred?.cancel()
                            preloadedResumeDeferred?.cancel()
                            return@coroutineScope failed()
                        }
                        if (history == null) {
                            archiveCurrentDeferred.cancel()
                            bookmarksDeferred.cancel()
                            requestedFlowDeferred?.cancel()
                            preloadedResumeDeferred?.cancel()
                            return@coroutineScope OpeningResult.NOT_APPLICABLE
                        }
                        val preloadedResume = preloadedResumeDeferred?.await()
                        val prepared = flow.prepareResumeLoad(
                            history,
                            routeCurrent = ::current,
                            preloaded = preloadedResume,
                        ) ?: run {
                            archiveCurrentDeferred.cancel()
                            bookmarksDeferred.cancel()
                            requestedFlowDeferred?.cancel()
                            return@coroutineScope failed()
                        }
                        if (!admitted()) {
                            archiveCurrentDeferred.cancel()
                            bookmarksDeferred.cancel()
                            requestedFlowDeferred?.cancel()
                            return@coroutineScope failed()
                        }
                        if (prepared.document == null && !prepared.offlineOnly) {
                            flow.prewarmActiveRuntime(identity.sourceId)
                        }
                        val book = flow.selectedBook?.takeIf { it.identity == identity } ?: run {
                            archiveCurrentDeferred.cancel()
                            bookmarksDeferred.cancel()
                            requestedFlowDeferred?.cancel()
                            return@coroutineScope failed()
                        }
                        val chapter = flow.selectedChapter ?: run {
                            archiveCurrentDeferred.cancel()
                            bookmarksDeferred.cancel()
                            requestedFlowDeferred?.cancel()
                            return@coroutineScope failed()
                        }
                        val generation = flow.selectionGeneration
                        val presentation = if (prepared.offlineOnly) {
                            bookmarksDeferred.cancel()
                            requestedFlowDeferred?.cancel()
                            null
                        } else {
                            SourceFlowController.ReaderPresentation(
                                pkg,
                                bookmarksDeferred.await(),
                                cachedFlow ?: requireNotNull(requestedFlowDeferred).await(),
                            )
                        }
                        // Recheck the archive after all cache and presentation IO. A replacement with
                        // the same digest is not the installation that admitted this selection.
                        cause = OpeningFailure.SOURCE
                        val archiveCurrent = archiveCurrentDeferred.await()
                        if (!archiveCurrent || !admitted() || generation != flow.selectionGeneration) {
                            return@coroutineScope failed()
                        }
                        kotlinx.coroutines.currentCoroutineContext().ensureActive()
                        val needsLiveFetch = prepared.document == null && !prepared.offlineOnly
                        val preparedResume = SourceFlowController.PreparedResume(
                            load = prepared,
                            presentation = presentation,
                            cacheChecked = needsLiveFetch,
                        )
                        if (needsLiveFetch) {
                            preparedResume.inFlightChapter = flow.startPreparedChapter(book, chapter, cacheChecked = true)
                        }
                        return@coroutineScope if (navigateReader(pkg, book, chapter, preparedResume.load.offlineOnly, preparedResume)) {
                            OpeningResult.OPENED
                        } else {
                            preparedResume.inFlightChapter?.cancel()
                            failed()
                        }
                    }
                    if (canonicalUrl == null && !flow.controlledBrowserOwner(pkg)() &&
                        flow.open(pkg) in setOf(SourceSessionOpenResult.UNAVAILABLE, SourceSessionOpenResult.SUPERSEDED)) return@coroutineScope failed()
                    if (!current()) return@coroutineScope OpeningResult.SUPERSEDED
                    cause = OpeningFailure.SUMMARY
                    val book = if (canonicalUrl == null) flow.retainedSummary(identity) ?: return@coroutineScope failed()
                        else SourceBookSummary(identity, entry.book.title, entry.book.author, entry.book.coverUrl,
                            canonicalUrl, coverPurpose = entry.book.coverPurpose)
                    kotlinx.coroutines.currentCoroutineContext().ensureActive()
                    cause = OpeningFailure.SOURCE
                    if (!current()) return@coroutineScope OpeningResult.SUPERSEDED
                    flow.beginSummarySelection(book, pkg, entry.progress)
                    if (!current() || !installer.isCurrentInstallation(pkg)) return@coroutineScope OpeningResult.SUPERSEDED
                    if (navigateDetail(pkg, book, entry = entry, selectionAlreadyBegun = true)) OpeningResult.OPENED else failed()
                } finally {
                    openingIndicator.cancel()
                }
            }
        } catch (cancelled: CancellationException) {
            kotlinx.coroutines.currentCoroutineContext().ensureActive()
            return failed()
        } catch (_: SourceException) {
            return failed()
        } catch (_: java.io.IOException) {
            return failed()
        } catch (_: IllegalArgumentException) {
            return failed()
        } finally {
            if (request == openingRequest) {
                libraryOpeningTitle = null
                activeOpeningSourceId = null
            }
        }
    }

    suspend fun openUpdateDetail(identity: BookIdentity, focusChapterId: String?): Boolean {
        val origin = navController.currentBackStackEntry
        val request = ++openingRequest
        return try {
            val (packageInfo, book) = resolveUpdateBook(identity) ?: return false
            if (request != openingRequest || navController.currentBackStackEntry !== origin) return false
            val chapters = prepareUpdateDirectory(packageInfo, book, focusChapterId) ?: return false
            if (focusChapterId != null && chapters.none { it.chapterId == focusChapterId }) return false
            if (request != openingRequest || navController.currentBackStackEntry !== origin || flow.selectedBook?.identity != book.identity ||
                !flow.controlledBrowserOwner(packageInfo)()) return false
            navigateDetail(packageInfo, book, Bundle().apply {
                focusChapterId?.let { putString(UpdateFocusChapterIdKey, it) }
            })
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            false
        }
    }

    suspend fun openUpdateChapter(identity: BookIdentity, newChapterIds: List<String>): Boolean {
        val origin = navController.currentBackStackEntry
        val request = ++openingRequest
        return try {
            val (packageInfo, book) = resolveUpdateBook(identity) ?: return false
            val completed = library.completedChapterIds(identity)
            val targetChapterId = newChapterIds.firstOrNull { it !in completed } ?: return false
            if (request != openingRequest || navController.currentBackStackEntry !== origin) return false
            val chapters = prepareUpdateDirectory(packageInfo, book, targetChapterId) ?: return false
            val current = flow.controlledBrowserOwner(packageInfo)
            val target = chapters.firstOrNull { it.chapterId == targetChapterId } ?: return false
            if (request != openingRequest || !current() || navController.currentBackStackEntry !== origin) return false
            flow.beginReaderSelection(target)
            openReader(packageInfo, book, target, offlineOnly = false)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            false
        }
    }

    private suspend fun resolveUpdateBook(identity: BookIdentity): Pair<VerifiedHxpPackage, SourceBookSummary>? {
        val remote = identity as? BookIdentity.Remote ?: return null
        val packageInfo = installer.resolveInstalledSource(remote.sourceId) ?: return null
        if (flow.open(packageInfo) in setOf(SourceSessionOpenResult.UNAVAILABLE, SourceSessionOpenResult.SUPERSEDED)) return null
        val current = flow.controlledBrowserOwner(packageInfo)
        val book = library.libraryEntry(identity)?.takeIf { it.localMembership }?.book
            ?: flow.remoteMirrorSnapshot(packageInfo)
                ?.books
                ?.firstOrNull { it.book.identity == identity }
                ?.book
            ?: return null
        if (!current()) return null
        val canonicalUrl = book.canonicalUrl?.takeIf(String::isNotBlank) ?: return null
        return packageInfo to SourceBookSummary(
            identity = remote,
            title = book.title,
            author = book.author,
            coverUrl = book.coverUrl,
            coverPurpose = book.coverPurpose,
            canonicalUrl = canonicalUrl,
        )
    }

    private suspend fun prepareUpdateDirectory(packageInfo: VerifiedHxpPackage, book: SourceBookSummary, exactChapterId: String?): List<SourceChapter>? {
        if (packageInfo.manifest.sourceId.value != book.identity.sourceId) return null
        val current = flow.controlledBrowserOwner(packageInfo)
        if (!current()) return null
        flow.beginDetailSelection(book)
        if (!current()) return null
        flow.prepareDetail(book.identity)
        val cachedDirectory = (flow.directoryState as? SourceBookState.Content)?.value?.takeIf { it.bookIdentity == book.identity }
        val cachedChapters = cachedDirectory?.chapters.orEmpty()
        if (!current()) return null
        if (cachedDirectory != null && (exactChapterId == null || cachedChapters.any { it.chapterId == exactChapterId })) {
            return cachedChapters
        }
        if (!current()) return null
        val refreshed = flow.requestDirectory(current = current)
        if (!current() || flow.selectedBook?.identity != book.identity) return null
        return (refreshed as? SourceBookState.Content)?.value?.chapters
    }




    suspend fun openRemoteLibrary() {
        installer.activePackage?.let { packageInfo ->
            flow.open(packageInfo)
            navController.navigate(Routes.libraryMirror(packageInfo.manifest.sourceId.value))
        }
    }

    internal fun remoteDestinationUnavailableReason(packageInfo: VerifiedHxpPackage): String? =
        if (!installer.isSourceEnabled(packageInfo.manifest.sourceId.value)) "source-disabled"
        else if (packageInfo.sourcePolicy != null) flow.modern.favoriteWriteUnavailableReason(packageInfo, true)
            .takeUnless { it == "account-unconfirmed" } // The bound action runs its own account prerequisite.
        else if (RemoteOperation.ADD !in packageInfo.manifest.capabilities.remoteLibrary.policies) "unsupported" else null

    // A saved navigation request can wake Detail, but cannot recreate the user's drop.
    private var pendingLegacyDrop: (() -> Boolean)? = null

    fun takeLegacyDrop(): (() -> Boolean)? = pendingLegacyDrop.also { pendingLegacyDrop = null }

    fun prepareRemoteDestination(entry: LibraryEntry, destination: LibraryDropDestination.RemoteMirror): suspend () -> String? {
        val identity = entry.book.identity as? BookIdentity.Remote ?: return { "source-identity-mismatch" }
        if (identity.sourceId != destination.sourceId) return { "source-identity-mismatch" }
        val options = installer.sourcePolicies[identity.sourceId] ?: return { "source-changed" }
        if (!options.sourceEnabled) return { "source-disabled" }
        val requestedPackage = installer.trustedInstalledPackage(identity.sourceId)
            ?: return { "source-not-installed" }
        if (requestedPackage.sourcePolicy != null && destination.targetId != null) return { "unsupported" }
        val origin = navController.currentBackStackEntry
        val book = org.tsuyomi.shared.sourcecontract.SourceBookSummary(
            identity = identity,
            title = entry.book.title,
            author = entry.book.author,
            coverUrl = entry.book.coverUrl,
            coverPurpose = entry.book.coverPurpose,
            canonicalUrl = entry.book.canonicalUrl.orEmpty(),
        )
        // Capture the exact option/source/package/grant/credential owner before the drag queues work.
        val favoritePreparation = if (requestedPackage.sourcePolicy != null) {
            flow.modern.prepareFavoriteAction(requestedPackage, book, true, options) ?: run {
                val reason = flow.modern.failure ?: "favorite-owner-retired"
                return { reason }
            }
        } else null
        val unavailable = remoteDestinationUnavailableReason(requestedPackage)
        if (unavailable != null) return { unavailable }
        val nativeOwner = if (requestedPackage.sourcePolicy != null) flow.controlledBrowserOwner(requestedPackage) else null
        val credential = credentialGeneration
        fun legacyRevision() = try {
            SourceGatewayFactory.credentialStorageRevision(flow.applicationContext, requestedPackage)
        } catch (_: org.tsuyomi.core.security.CredentialStorageException) { null }
        val revision = if (nativeOwner == null) legacyRevision() ?: return { "favorite-owner-retired" } else null
        fun ownsDrop() = nativeOwner?.invoke() ?: (credentialGeneration == credential &&
            installer.sourcePolicies[identity.sourceId] == options && legacyRevision() == revision)
        return open@ {
            val request = ++openingRequest
            val packageInfo = installer.resolveInstalledSource(identity.sourceId)?.takeIf {
                installer.isCurrentInstallation(requestedPackage) && it.packageSha256 == requestedPackage.packageSha256 &&
                    it.effectiveGrantFingerprint == requestedPackage.effectiveGrantFingerprint
            } ?: return@open "source-changed"
            if (request != openingRequest || navController.currentBackStackEntry !== origin || !ownsDrop()) return@open "favorite-owner-retired"
            if (flow.open(packageInfo) in setOf(SourceSessionOpenResult.UNAVAILABLE, SourceSessionOpenResult.SUPERSEDED)) return@open "source-changed"
            val current = flow.controlledBrowserOwner(packageInfo)
            val favoriteLease = if (favoritePreparation != null) favoritePreparation()
                ?: return@open flow.modern.failure ?: "favorite-owner-retired" else null
            kotlinx.coroutines.currentCoroutineContext().ensureActive()
            if (request != openingRequest || !current() || !ownsDrop() || navController.currentBackStackEntry !== origin) return@open "favorite-owner-retired"
            if (favoriteLease != null) flow.rememberFavoriteAction(favoriteLease)
            if (!navigateDetail(packageInfo, book)) {
                flow.rememberFavoriteAction(null)
                return@open "favorite-owner-retired"
            }
            val detail = navController.currentBackStackEntry ?: return@open "favorite-owner-retired"
            if (packageInfo.sourcePolicy == null && destination.targetId == null && entry.localMembership) {
                val selection = flow.favoriteSelectionOwner(book)
                val detailId = detail.id
                pendingLegacyDrop = {
                    request == openingRequest && navController.currentBackStackEntry?.id == detailId &&
                        selection() && current() && ownsDrop()
                }
            }
            detail.savedStateHandle.apply {
                set(RemoteDestinationRequestKey, (get<Long>(RemoteDestinationRequestKey) ?: 0L) + 1L)
            }
            null
        }
    }




    suspend fun removeSelectedBook() {
        flow.removeSelectedBook()
        onLibraryChanged()
    }
    suspend fun notifyLibraryChanged() {
        onLibraryChanged()
    }

    fun controlledBrowserRouteOwner(entryId: String, packageInfo: VerifiedHxpPackage): () -> Boolean {
        val browsePackage = installer.activePackage
        val sourceId = packageInfo.manifest.sourceId.value
        val enabledRevision = installer.sourcePolicies[sourceId]?.sourceEnabledRevision
        return {
            navController.currentBackStackEntry?.id == entryId &&
                installer.isSourceEnabled(sourceId) && sourceId !in installer.sourceOptionsWorking &&
                enabledRevision == installer.sourcePolicies[sourceId]?.sourceEnabledRevision &&
                installer.activePackage?.packageSha256 == browsePackage?.packageSha256 &&
                installer.activePackage?.effectiveGrantFingerprint == browsePackage?.effectiveGrantFingerprint &&
                installer.isCurrentInstallation(packageInfo)
        }
    }

    suspend fun openControlledBrowserBook(
        packageInfo: VerifiedHxpPackage,
        url: String,
        current: () -> Boolean,
        saveSession: suspend () -> Unit,
    ): Boolean = flow.openControlledBrowserBook(packageInfo, url, current, saveSession) {
        credentialGeneration++
        searchVerification = null
        navController.popBackStack()
        navController.navigateToBookRoute(Routes.Detail)
        navController.currentBackStackEntry?.savedStateHandle?.apply {
            set(DetailSourceIdKey, packageInfo.manifest.sourceId.value)
            set(DetailPackageShaKey, packageInfo.packageSha256)
        }
    }

    /** Bind once per verification screen. UID retry may follow retirement of the source client;
     * only the normalized selection survives, never the failed operation or a credential lease. */
    fun interactiveVerificationCompletion(
        entry: androidx.navigation.NavBackStackEntry,
        packageInfo: VerifiedHxpPackage,
        current: () -> Boolean,
    ): suspend (suspend () -> Unit) -> Boolean {
        val origin = navController.previousBackStackEntry
        val ordinary = entry.savedStateHandle.get<Boolean>(CookieMetadataVerificationKey) != true &&
            entry.savedStateHandle.get<Boolean>(CookieRecoverySessionOnlyKey) != true
        val returningHome = ordinary && origin?.destination?.route == Routes.SourceHome && packageInfo.sourcePolicy?.home != null
        val selection = if (returningHome && flow.operationPackage?.packageSha256 == packageInfo.packageSha256 &&
            flow.operationPackage?.effectiveGrantFingerprint == packageInfo.effectiveGrantFingerprint
        ) flow.modern.verificationHomeSelection() else null
        return complete@{ saveSession ->
            if (origin == null) return@complete false
            fun admitted() = current() && navController.currentBackStackEntry === entry &&
                navController.previousBackStackEntry === origin
            if (!admitted()) return@complete false
            val searchBinding = searchVerification.takeIf { entry.destination.route == Routes.VerifiedPage }
            saveSession()
            if (!admitted()) return@complete false
            withContext(Dispatchers.IO) {
                SourceGatewayFactory.recordExplicitForegroundVerification(navController.context, packageInfo)
            }
            clearCookieMetadataVerification(entry.id)
            clearNativeReadVerification(entry.id)
            searchBinding?.owner?.credentialsReturned(searchBinding, retainResults = false)
            if (!admitted()) return@complete false
            // Reopening is not a replay of the originating paused read. That lease is gone.
            if (searchBinding == null || flow.operationPackage?.manifest?.sourceId == packageInfo.manifest.sourceId) {
                if (flow.operationPackage?.packageSha256 != packageInfo.packageSha256 || !flow.reopenWithStoredCredentials()) {
                    flow.open(packageInfo)
                }
            }
            if (!admitted()) return@complete false
            if (returningHome) {
                if (flow.operationPackage?.packageSha256 != packageInfo.packageSha256 ||
                    flow.operationPackage?.effectiveGrantFingerprint != packageInfo.effectiveGrantFingerprint) return@complete false
                flow.modern.retire(selection)
            }
            if (ordinary && (returningHome || packageInfo.sourcePolicy == null &&
                    entry.savedStateHandle.get<Boolean>(NativeReadVerificationKey) != true) &&
                origin.savedStateHandle.get<String>(NativeReadSessionOnlyKey) == packageInfo.packageSha256) {
                origin.savedStateHandle.remove<String>(NativeReadSessionOnlyKey)
            }
            if (searchVerification === searchBinding) searchVerification = null
            credentialGeneration++
            onLibraryChanged()
            admitted() && navController.navigateUp()
        }
    }

    suspend fun completeVerification(
        entryId: String,
        current: () -> Boolean,
        saveSession: suspend () -> Unit,
    ): Boolean {
        val entry = navController.currentBackStackEntry?.takeIf { it.id == entryId } ?: return false
        if (!current()) return false
        if (entry.destination.route == Routes.VerifiedPage) {
            return completeSearchVerification(acceptedPage = false, saveSession = saveSession)
        }
        val origin = navController.previousBackStackEntry ?: return false
        val metadata = entry.savedStateHandle.get<Boolean>(CookieMetadataVerificationKey) == true
        val metadataBinding = cookieMetadataVerification
        val nativeRequest = entry.savedStateHandle.get<Boolean>(NativeReadVerificationKey) == true
        val native = nativeReadVerification(entry.id)
        val packageInfo = when {
            metadata -> metadataBinding?.takeIf {
                it.originId == origin.id && cookieMetadataVerificationIsCurrent(entry.id)
            }?.packageInfo ?: return false
            nativeRequest -> native?.takeIf {
                it.originId == origin.id && nativeReadVerificationCurrent(it)
            }?.packageInfo ?: return false
            else -> flow.operationPackage ?: return false
        }
        fun routeBindingCurrent() = entry.destination.route != Routes.Verification ||
            entry.savedStateHandle.get<String>(VerificationSourceIdKey) == packageInfo.manifest.sourceId.value &&
                entry.savedStateHandle.get<String>(VerificationPackageShaKey) == packageInfo.packageSha256
        if (!routeBindingCurrent() || !flow.controlledBrowserOwner(packageInfo)()) return false
        val sourceCurrent = flow.sourceMediaCurrent(packageInfo, flow.sourceMediaSession(packageInfo))
        val browserCurrent = controlledBrowserRouteOwner(entry.id, packageInfo)
        fun ownsBrowser() = browserCurrent() && navController.previousBackStackEntry === origin && routeBindingCurrent()
        val expected = ActiveSourceSession(packageInfo, flow.mediaOwnerGeneration)
        if (!ownsBrowser()) return false
        // Admission uses the old credential revision; this intentional save replaces it.
        // The captured memory owner still rejects replacement, retirement, package and grant changes.
        saveSession()
        if (!ownsBrowser() || !sourceCurrent() ||
            metadata && cookieMetadataVerification !== metadataBinding ||
            nativeRequest && (nativeVerification !== native || native?.current?.invoke() != true)) return false
        if (native?.automaticRenewal != true) {
            withContext(Dispatchers.IO) {
                SourceGatewayFactory.recordExplicitForegroundVerification(navController.context, packageInfo)
            }
        }
        if (metadata) clearCookieMetadataVerification(entry.id)
        if (nativeRequest) clearNativeReadVerification(entry.id, completed = true)
        // Keep only normalized filter intent; old pages, paused handles and writes stay retired.
        flow.modern.retire(if (origin.destination.route == Routes.SourceHome) flow.modern.verificationHomeSelection() else null)
        val retirement = flow.mediaRetirement
        var retryIssued = false
        try {
            val reopened = flow.reopenAfterVerifiedPage(false, expected) {
                ownsBrowser() && flow.mediaRetirement == retirement
            }
            if (!reopened) return false
            credentialGeneration++
            onLibraryChanged()
            return kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Main.immediate) {
                if (!ownsBrowser() || flow.mediaRetirement != retirement ||
                    flow.mediaOwnerGeneration != expected.ownerGeneration + 1 ||
                    flow.operationPackage?.packageSha256 != packageInfo.packageSha256 ||
                    flow.operationPackage?.effectiveGrantFingerprint != packageInfo.effectiveGrantFingerprint ||
                    native?.automaticRenewal == true && !entry.lifecycle.currentState.isAtLeast(androidx.lifecycle.Lifecycle.State.RESUMED)) return@withContext false
                if (native?.automaticRenewal == true) {
                    val token = SystemClock.elapsedRealtimeNanos()
                    renewalRetryAdmission = NativeReadRenewalRetryAdmission(origin.id, token, packageInfo,
                        flow.mediaOwnerGeneration, flow.mediaRetirement, native.retry, native.capability)
                    origin.savedStateHandle[NativeReadRenewalRetryKey] = token
                    retryIssued = true
                } else if (!metadata && entry.savedStateHandle.get<Boolean>(CookieRecoverySessionOnlyKey) != true &&
                    origin.savedStateHandle.get<String>(NativeReadSessionOnlyKey) == packageInfo.packageSha256) {
                    origin.savedStateHandle.remove<String>(NativeReadSessionOnlyKey)
                }
                navController.navigateUp()
            }
        } finally {
            if (!retryIssued && native != null && flow.mediaRetirement == retirement &&
                flow.mediaOwnerGeneration in expected.ownerGeneration..(expected.ownerGeneration + 1) &&
                flow.operationPackage?.packageSha256 == packageInfo.packageSha256 &&
                flow.operationPackage?.effectiveGrantFingerprint == packageInfo.effectiveGrantFingerprint)
                downgradeAutomaticNativeReadRenewal(native)
        }
    }

    private suspend fun completeSearchVerification(acceptedPage: Boolean, saveSession: suspend () -> Unit): Boolean {
        val entry = navController.currentBackStackEntry?.takeIf { it.destination.route == Routes.VerifiedPage } ?: return false
        val origin = navController.previousBackStackEntry?.takeIf { it.destination.route == Routes.Search } ?: return false
        val binding = searchVerification ?: return false
        val expected = flow.operationPackage?.takeIf {
            it.manifest.sourceId == binding.packageInfo.manifest.sourceId &&
                it.packageSha256 == binding.packageInfo.packageSha256 &&
                it.effectiveGrantFingerprint == binding.packageInfo.effectiveGrantFingerprint
        }?.let { ActiveSourceSession(it, flow.mediaOwnerGeneration) }
        val retirement = flow.mediaRetirement
        val browserCurrent = controlledBrowserRouteOwner(entry.id, binding.packageInfo)
        val sourceCurrent = expected?.let { flow.sourceMediaCurrent(it.packageInfo, flow.sourceMediaSession(it.packageInfo)) }
        fun ownsBrowser() = searchVerification === binding && navController.currentBackStackEntry === entry &&
            navController.previousBackStackEntry === origin && browserCurrent()
        fun ownsForeground(active: ActiveSourceSession): Boolean {
            val packageInfo = flow.operationPackage ?: return false
            return flow.mediaOwnerGeneration == active.ownerGeneration &&
                packageInfo.manifest.sourceId == active.packageInfo.manifest.sourceId &&
                packageInfo.packageSha256 == active.packageInfo.packageSha256 &&
                packageInfo.effectiveGrantFingerprint == active.packageInfo.effectiveGrantFingerprint
        }
        if (!ownsBrowser()) return false
        saveSession()
        if (!ownsBrowser() || sourceCurrent?.invoke() == false) return false
        withContext(Dispatchers.IO) {
            SourceGatewayFactory.recordExplicitForegroundVerification(navController.context, binding.packageInfo)
        }
        if (acceptedPage) binding.owner.revalidateLeases() else binding.owner.credentialsReturned(binding)
        if (!ownsBrowser()) return false
        if (expected != null && ownsForeground(expected) && flow.mediaRetirement == retirement) {
            flow.modern.retire()
            val postRetirement = flow.mediaRetirement
            val reopened = flow.reopenAfterVerifiedPage(false, expected) {
                ownsBrowser() && flow.mediaRetirement == postRetirement
            }
            val replacement = ActiveSourceSession(expected.packageInfo, expected.ownerGeneration + 1)
            if (reopened && ownsBrowser() && ownsForeground(replacement) && flow.mediaRetirement == postRetirement)
                credentialGeneration++
        }
        if (!ownsBrowser()) return false
        onLibraryChanged()
        return kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Main.immediate) {
            if (ownsBrowser()) {
                searchVerification = null
                navController.navigateUp()
            } else false
        }
    }

    suspend fun completeVerifiedPage(explicitPageReturn: Boolean = true) {
        if (navController.currentDestination?.route == Routes.VerifiedChapterPage) {
            val entry = navController.currentBackStackEntry ?: return
            val origin = navController.previousBackStackEntry?.takeIf { it.destination.route == Routes.Reader } ?: return
            val handoff = verifiedChapterHandoff
            var completed = false
            var returnToReader = false
            try {
                if (handoff != null && verifiedChapterHandoffCurrent(handoff)) {
                    withContext(Dispatchers.IO) {
                        SourceGatewayFactory.recordExplicitForegroundVerification(navController.context, handoff.packageInfo)
                    }
                    completed = flow.completeChapterVerifiedPage()
                    if (completed) credentialGeneration++
                }
            } finally {
                if (verifiedChapterHandoff === handoff) {
                    verifiedChapterHandoff = null
                    if (!completed) flow.discardChapterVerifiedPage()
                    if (navController.currentBackStackEntry === entry && navController.previousBackStackEntry === origin) {
                        returnToReader = true
                        if (completed) {
                            origin.savedStateHandle[VerifiedChapterResultSequenceKey] =
                                (origin.savedStateHandle[VerifiedChapterResultSequenceKey] ?: 0L) + 1L
                        } else {
                            // A missing or retired completion is explicit recovery, never ordinary reload.
                            origin.savedStateHandle[NativeReadSessionOnlyKey] =
                                handoff?.packageInfo?.packageSha256 ?: origin.savedStateHandle.get<String>(ReaderPackageShaKey)
                        }
                    }
                }
            }
            if (returnToReader) navController.navigateUp()
            return
        }
        if (navController.currentDestination?.route == Routes.VerifiedPage) {
            if (explicitPageReturn) {
                completeSearchVerification(acceptedPage = true, saveSession = {})
            } else if (navController.previousBackStackEntry?.destination?.route == Routes.Search) {
                // No credentials changed; keep the existing Search lease and restore the in-memory verified-GET grant.
                val binding = searchVerification
                val entry = navController.currentBackStackEntry
                val origin = navController.previousBackStackEntry
                val browserCurrent = if (entry?.destination?.route == Routes.VerifiedPage && binding != null) {
                    controlledBrowserRouteOwner(entry.id, binding.packageInfo)
                } else null
                if (binding != null && browserCurrent != null) {
                    if (browserCurrent()) {
                        withContext(Dispatchers.IO) {
                            SourceGatewayFactory.recordExplicitForegroundVerification(navController.context, binding.packageInfo)
                        }
                        if (searchVerification === binding && navController.currentBackStackEntry === entry &&
                            navController.previousBackStackEntry === origin && browserCurrent()) {
                            searchVerification = null
                            navController.navigateUp()
                        }
                    }
                } else if (binding == null) {
                    searchVerification = null
                    navController.navigateUp()
                }
            }
            return
        }
        flow.operationPackage?.let { activePackage ->
            withContext(Dispatchers.IO) {
                SourceGatewayFactory.recordExplicitForegroundVerification(navController.context, activePackage)
            }
        }
        if (flow.reopenAfterVerifiedPage(
                retainVerifiedHome = navController.currentDestination?.route == Routes.VerifiedHomePage,
            )
        ) credentialGeneration++
        navController.navigateUp()
    }

    suspend fun homeVerifiedPageRequestUrl(): String? = flow.homeVerifiedPageRequestUrl()

    suspend fun useHomeVerifiedPage(snapshot: CapturedVerifiedPage): VerifiedPageUseResult {
        if (navController.previousBackStackEntry?.destination?.route != Routes.SourceHome) {
            return VerifiedPageUseResult(accepted = false)
        }
        val accepted = flow.homeVerifiedPage(snapshot)
        return VerifiedPageUseResult(
            accepted = accepted,
            diagnostic = (flow.homeState as? org.tsuyomi.feature.browse.SourceHomeViewState.Failure)?.let {
                SourceDiagnostic(
                    correlationId = "verified-home-rejected",
                    stage = "home-parse",
                    safeCode = it.safeCode,
                )
            },
        )
    }


    suspend fun useSearchVerifiedPage(
        binding: SearchVerificationBinding,
        snapshot: CapturedVerifiedPage,
        foregroundCurrent: (() -> Boolean)?,
        current: () -> Boolean,
    ): VerifiedPageUseResult {
        val origin = navController.previousBackStackEntry?.takeIf { it.destination.route == Routes.Search }
            ?: return VerifiedPageUseResult(false)
        fun ownsBrowser() = searchVerification === binding && navController.previousBackStackEntry === origin && current()
        if (!ownsBrowser() || foregroundCurrent?.invoke() == false) return VerifiedPageUseResult(false)
        val result = binding.owner.resume(
            binding, snapshot, terminalPageOnly = foregroundCurrent != null,
            foregroundCurrent = foregroundCurrent?.let { { ownsBrowser() && it() } },
        )
        if (!result.accepted && ownsBrowser()) searchVerification = binding.owner.verification(binding.sourceId)?.takeIf {
            it.revision == binding.revision && it.requestId == binding.requestId
        }
        return result
    }
    suspend fun detailVerifiedPageRequestUrl(): String? = flow.detailVerifiedPageRequestUrl()

    suspend fun useDetailVerifiedPage(snapshot: CapturedVerifiedPage): VerifiedPageUseResult {
        val previous = navController.previousBackStackEntry
            ?.takeIf { it.destination.route == Routes.Detail }
            ?: return VerifiedPageUseResult(accepted = false)
        val accepted = flow.detailVerifiedPage(snapshot)
        if (accepted) {
            previous.savedStateHandle[VerifiedDetailResultSequenceKey] =
                (previous.savedStateHandle[VerifiedDetailResultSequenceKey] ?: 0L) + 1L
        }
        return VerifiedPageUseResult(
            accepted = accepted,
            diagnostic = (flow.detailState as? org.tsuyomi.feature.book.SourceBookState.Failure)?.diagnostic,
        )
    }

    suspend fun directoryVerifiedPageRequestUrl(): String? = flow.directoryVerifiedPageRequestUrl()

    suspend fun useDirectoryVerifiedPage(snapshot: CapturedVerifiedPage): VerifiedPageUseResult {
        val previous = navController.previousBackStackEntry
            ?.takeIf { it.destination.route == Routes.Detail }
            ?: return VerifiedPageUseResult(accepted = false)
        val accepted = flow.directoryVerifiedPage(snapshot)
        if (accepted) {
            previous.savedStateHandle[VerifiedDirectoryResultSequenceKey] =
                (previous.savedStateHandle[VerifiedDirectoryResultSequenceKey] ?: 0L) + 1L
        }
        return VerifiedPageUseResult(
            accepted = accepted,
            diagnostic = (flow.directoryState as? org.tsuyomi.feature.book.SourceBookState.Failure)?.diagnostic,
        )
    }
    suspend fun chapterVerifiedPageRequestUrl(chapter: org.tsuyomi.shared.sourcecontract.SourceChapter? = flow.selectedChapter): String? {
        val handoff = chapterVerifiedPageHandoff() ?: return null
        if (!verifiedChapterHandoffCurrent(handoff) || !handoff.sourceCurrent()) return null
        return flow.chapterVerifiedPageRequestUrl(chapter)
    }

    suspend fun useChapterVerifiedPage(snapshot: CapturedVerifiedPage, chapter: org.tsuyomi.shared.sourcecontract.SourceChapter? = flow.selectedChapter): VerifiedPageUseResult {
        val original = chapterVerifiedPageHandoff() ?: return VerifiedPageUseResult(accepted = false)
        if (!verifiedChapterHandoffCurrent(original) || !original.sourceCurrent()) {
            flow.discardChapterVerifiedPage()
            return VerifiedPageUseResult(accepted = false)
        }
        val handoff = VerifiedChapterHandoff(original.entryId, original.originId, original.packageInfo,
            original.originState, original.sourceCurrent)
        verifiedChapterHandoff = handoff
        val accepted = flow.chapterVerifiedPage(snapshot, chapter) { verifiedChapterHandoffCurrent(handoff) }
        return VerifiedPageUseResult(accepted = accepted, diagnostic = flow.chapterVerifiedPageDiagnostic())
    }




}

private class SourceRuntimeOwner(private val application: TsuyomiApplication) : ViewModel() {
    private val normalizedStore = NormalizedSourceStore(application.applicationContext)
    val installer = SourceInstallController(application.applicationContext, application.libraryRepository)
    val flow = SourceFlowController(
        context = application.applicationContext,
        library = application.libraryRepository,
        snapshotStore = SourceFlowSnapshotStore(application.preferencesDataStore),
        remoteCapabilitySetFingerprint = installer::remoteCapabilitySetFingerprint,
        normalizedStore = normalizedStore,
    )
    val searchProvider = application.sourceSearchProviderFactory?.invoke(installer) ?: flow.searchProvider(installer)
    val coverCache = SourceCoverCache(application.applicationContext, sourceSession = flow::sourceMediaSession,
        sourceLease = flow::sourceMediaLease, sourceCurrent = flow::sourceMediaCurrent)
    val automaticRenewalStarted = mutableMapOf<String, Long>()

    init { application.sourceRuntimes.add(flow) }

    override fun onCleared() {
        application.sourceRuntimes.remove(flow)
        coverCache.clear()
        flow.close()
        super.onCleared()
    }
}

private class SourceRuntimeOwnerFactory(
    private val application: TsuyomiApplication,
) : ViewModelProvider.Factory {
    override fun <T : ViewModel> create(modelClass: Class<T>): T {
        require(modelClass == SourceRuntimeOwner::class.java)
        @Suppress("UNCHECKED_CAST")
        return SourceRuntimeOwner(application) as T
    }
}

@Composable
internal fun rememberSourceRouteOwner(
    application: TsuyomiApplication,
    navController: NavHostController,
    onLibraryChanged: suspend () -> Unit,
): SourceRouteOwner {
    val context = LocalContext.current
    val activity = checkNotNull(LocalActivity.current as? ViewModelStoreOwner) { "Source routes require an activity ViewModel owner" }
    val runtime = remember(activity, application) {
        ViewModelProvider(activity, SourceRuntimeOwnerFactory(application)).get(SourceRuntimeOwner::class.java)
    }
    val scope = rememberCoroutineScope()
    val installer = runtime.installer
    val extensionPicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        uri?.let { document -> scope.launch { installer.prepare(document, context.contentResolver) } }
    }
    LaunchedEffect(installer) { installer.restoreInstalled() }
    LaunchedEffect(installer.activePackage, installer.managementRevision, runtime.flow.mediaOwnerGeneration) {
        // Browse is not the owner of a Library or aggregate-search session. A pending or empty
        // Browse selection alone cannot retire an independently admitted target.
        runtime.flow.revalidateSourceAuthority()
        if (installer.activePackage == null && runtime.flow.operationPackage == null) runtime.coverCache.clear()
    }

    val currentOnLibraryChanged by rememberUpdatedState(onLibraryChanged)
    val owner = remember(installer, runtime, navController) {
        SourceRouteOwner(
            installer = installer,
            flow = runtime.flow,
            coverCache = runtime.coverCache,
            navController = navController,
            requestImportAction = { extensionPicker.launch(arrayOf("application/zip", "application/octet-stream")) },
            library = application.libraryRepository,
            onLibraryChanged = { currentOnLibraryChanged() },
            searchProvider = runtime.searchProvider,
            automaticRenewalStarted = runtime.automaticRenewalStarted,
        )
    }
    owner.failedOpening?.let { failure ->
        org.tsuyomi.core.ui.components.TsuyomiDialog(
            title = "无法打开《${failure.entry.book.title}》",
            text = failure.cause.message,
            onDismissRequest = owner::retireLibraryOpening,
            confirmLabel = "重试",
            onConfirm = { scope.launch(Dispatchers.Main.immediate) { owner.retryLibraryOpening(failure) } },
            dismissLabel = "关闭",
        )
    }
    return owner
}

internal const val RemoteDestinationRequestKey = "remote-destination-request"
internal const val RemoteRemoveRequestKey = "remote-remove-request"
internal const val RemoteMoveRequestKey = "remote-move-request"
internal const val DetailSourceIdKey = "source.detail.requested-source-id"
internal const val DetailPackageShaKey = "source.detail.requested-package-sha"
internal const val DetailSummaryKey = "source.detail.summary"
internal const val DetailGrantKey = "source.detail.grant"
internal const val DetailHandoverKey = "source.detail.handover"
internal const val DetailFavoriteBookOpenKey = "source.detail.favorite-book-open"
internal const val ReaderSourceIdKey = "source.reader.requested-source-id"
internal const val ReaderPackageShaKey = "source.reader.requested-package-sha"
internal const val ReaderGrantKey = "source.reader.requested-grant"
internal const val ReaderHandoverGenerationKey = "source.reader.handover-generation"
internal const val ReaderSummaryKey = "source.reader.summary"
internal const val ReaderChapterKey = "source.reader.chapter"
internal const val ReaderFragmentKey = "source.reader.fragment"
internal const val ReaderSelectionIdKey = "source.reader.selection-id"
internal const val ReaderLandedIdKey = "source.reader.landed-selection-id"
internal const val ReaderOfflineKey = "source.reader.offline"
internal const val ReaderNavigationSessionKey = "source.reader.navigation-session"
internal const val ReaderPreparedResumeKey = "source.reader.prepared-resume"
