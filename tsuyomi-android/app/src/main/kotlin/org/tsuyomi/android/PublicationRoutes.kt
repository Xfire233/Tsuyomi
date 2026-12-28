/*
 * SPDX-FileCopyrightText: 2026 Tsuyomi Contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package org.tsuyomi.android

import android.content.Intent
import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.res.stringResource
import androidx.core.content.IntentCompat
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.createSavedStateHandle
import androidx.lifecycle.viewmodel.CreationExtras
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.navigation.NavBackStackEntry
import androidx.navigation.NavHostController
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.launch
import org.tsuyomi.core.preferences.RequestedReaderFlow
import org.tsuyomi.core.ui.components.StateView
import org.tsuyomi.core.ui.components.TsuyomiButton
import org.tsuyomi.core.ui.components.TsuyomiDialog
import org.tsuyomi.core.ui.components.TsuyomiMeasuredPager
import org.tsuyomi.core.ui.components.TsuyomiMeasuredTextPager
import org.tsuyomi.core.display.DisplayProfile
import org.tsuyomi.core.display.LocalDisplayEnvironment
import org.tsuyomi.core.publication.PublicationDeleteStatus
import org.tsuyomi.core.ui.components.TsuyomiOverflowAction
import org.tsuyomi.core.ui.components.TsuyomiStateKind
import org.tsuyomi.core.ui.components.TsuyomiTopBar
import org.tsuyomi.feature.book.BookDetailContent
import org.tsuyomi.feature.book.BookDetailScreen
import org.tsuyomi.feature.book.BookDestinationMenu
import org.tsuyomi.feature.book.bookDestinationMenuItemCount
import org.tsuyomi.feature.book.bookDestinationMenuItemKey
import org.tsuyomi.feature.book.BookDirectory
import org.tsuyomi.feature.book.BookScreenState
import org.tsuyomi.feature.book.DetailCacheState
import org.tsuyomi.feature.book.DetailCollectionDestination
import org.tsuyomi.feature.book.DetailMutationOperation
import org.tsuyomi.feature.library.LocalBookImportAction
import org.tsuyomi.feature.library.LocalBookImportScreen
import org.tsuyomi.feature.reader.ReaderScreen
import org.tsuyomi.shared.backup.PortableReaderPreferences
import org.tsuyomi.shared.librarydomain.CollectionKind
import org.tsuyomi.shared.model.BookIdentity
import org.tsuyomi.shared.sourcecontract.ReaderLinkTarget

internal const val LocalPublicationKey = "book.local.publication"
internal const val LocalContentKey = "book.local.content"
internal const val LocalFragmentKey = "book.local.fragment"
internal const val LocalSectionStartKey = "book.local.section.start"

internal class PublicationOwnerFactory(private val application: TsuyomiApplication) : ViewModelProvider.Factory {
    @Suppress("UNCHECKED_CAST")
    override fun <T : ViewModel> create(modelClass: Class<T>, extras: CreationExtras): T = when (modelClass) {
        PublicationImportCoordinator::class.java -> PublicationImportCoordinator(application, extras.createSavedStateHandle())
        LocalBookFlow::class.java -> LocalBookFlow(application, extras.createSavedStateHandle())
        else -> error("Unknown publication state owner")
    } as T
}

/** Bound work and accept only temporary content grants, never a provider path or arbitrary URL. */
internal fun publicationIntentUris(intent: Intent?): List<Uri> {
    if (intent == null || intent.action !in setOf(Intent.ACTION_VIEW, Intent.ACTION_SEND, Intent.ACTION_SEND_MULTIPLE)) return emptyList()
    val limit = PublicationImportCoordinator.MaxBatchFiles + 1
    val uris = linkedSetOf<Uri>()
    intent.data?.let(uris::add)
    when (intent.action) {
        Intent.ACTION_SEND -> IntentCompat.getParcelableExtra(intent, Intent.EXTRA_STREAM, Uri::class.java)?.let(uris::add)
        Intent.ACTION_SEND_MULTIPLE -> IntentCompat.getParcelableArrayListExtra(intent, Intent.EXTRA_STREAM, Uri::class.java)
            ?.take(limit)?.let(uris::addAll)
    }
    intent.clipData?.let { clips ->
        for (index in 0 until minOf(clips.itemCount, limit)) clips.getItemAt(index).uri?.let(uris::add)
    }
    return uris.take(limit)
}

internal fun NavHostController.openLocalBook(publicationId: String, reader: Boolean = false, contentId: String? = null, fragment: String? = null, sectionStart: Boolean = false) {
    BookIdentity.Local(publicationId)
    navigateToBookRoute(if (reader) Routes.Reader else Routes.Detail)
    checkNotNull(currentBackStackEntry).savedStateHandle.apply {
        set(LocalPublicationKey, publicationId)
        contentId?.let { set(LocalContentKey, it) }
        fragment?.let { set(LocalFragmentKey, it) }
        if (sectionStart) set(LocalSectionStartKey, true)
    }
}

/** Remove only invalid book entries; unrelated callers retain their own saved state and anchors. */
internal fun NavHostController.pruneLocalBookRoutes(publicationId: String) {
    val callerRoot = currentBackStackEntry?.savedStateHandle?.get<String>(BookCallerRootKey) ?: Routes.Library
    while (currentBackStackEntry?.let { entry ->
        (entry.destination.route == Routes.Detail || entry.destination.route == Routes.Reader) &&
            entry.savedStateHandle.get<String>(LocalPublicationKey) == publicationId
    } == true) {
        if (!popBackStack()) {
            navigate(callerRoot) { launchSingleTop = true }
            return
        }
    }
}

@Composable
internal fun PublicationImportRoute(imports: PublicationImportCoordinator, navController: NavHostController) {
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenMultipleDocuments(), imports::enqueue)
    LocalBookImportScreen(imports.state, { action ->
        when (action) {
            LocalBookImportAction.ChooseFiles -> picker.launch(arrayOf("*/*"))
            is LocalBookImportAction.OpenBook -> navController.openLocalBook(action.publicationId)
            else -> imports.edit(action)
        }
    })
}

@Composable
internal fun LocalBookDetailRoute(
    flow: LocalBookFlow,
    navController: NavHostController,
    imports: PublicationImportCoordinator,
    library: LibraryFlowController,
) {
    val context = LocalContext.current
    val resources = LocalResources.current
    val application = context.applicationContext as TsuyomiApplication
    val scope = rememberCoroutineScope()
    val id = flow.identity?.publicationId
    val owner = flow.lifecycleOwner
    var unread by rememberSaveable(id) { mutableStateOf(false) }
    var descending by rememberSaveable(id) { mutableStateOf(false) }
    var tagEditor by rememberSaveable(id) { mutableStateOf(false) }
    var tagDraft by rememberSaveable(id) { mutableStateOf("") }
    var destinations by rememberSaveable(id) { mutableStateOf(false) }
    var selectedCollections by remember(id) { mutableStateOf<Set<String>?>(null) }
    var pendingDelete by rememberSaveable(id) { mutableStateOf<Boolean?>(null) }
    var working by remember(id) { mutableStateOf(false) }
    var result by rememberSaveable(id) { mutableStateOf<String?>(null) }
    LaunchedEffect(id, flow.catalogGeneration, library.collections) {
        flow.identity?.let { targetIdentity ->
            selectedCollections = application.libraryRepository.manualCollectionIds(targetIdentity)
        }
    }
    fun open(contentId: String, fragment: String? = null, sectionStart: Boolean = false) {
        id?.let {
            if (flow.publication?.publicationId == it) {
                flow.read(contentId, fragment = fragment, sectionStart = sectionStart, owner = owner, clearMountedBeforeLoad = true)
            }
            navController.openLocalBook(it, reader = true, contentId = contentId, fragment = fragment, sectionStart = sectionStart)
            navController.currentBackStackEntry?.let { entry ->
                flow.admitActiveRoute(entry.id, it)
            }
        }
    }
    Column(Modifier.fillMaxSize()) {
        TsuyomiTopBar(
            title = stringResource(R.string.title_book_detail),
            onNavigateUp = { navController.navigateUp() },
            overflow = buildList {
                if (flow.localState.inLibrary) add(TsuyomiOverflowAction(resources.getString(R.string.publication_remove_from_library), {
                    pendingDelete = null
                    flow.removeFromLibrary(owner)
                }))
                if (flow.book?.localPublication?.originalAvailable == true) {
                    add(TsuyomiOverflowAction(resources.getString(R.string.publication_remove_original), { pendingDelete = true }, destructive = true))
                } else add(TsuyomiOverflowAction(resources.getString(R.string.publication_reassociate), imports::show))
                if (flow.book != null) add(TsuyomiOverflowAction(resources.getString(R.string.publication_delete_all), { pendingDelete = false }, destructive = true))
            },
        )
        result?.let { Text(it) }
        val book = flow.book
        val parsed = flow.publication
        val findings = parsed?.compatibility?.findings.orEmpty()
        val compatibility = remember(findings, resources.configuration) {
            publicationCompatibilityMessages(resources, findings)
        }
        val originalMissing = book?.localPublication?.originalAvailable == false
        val retryLabel = resources.getString(if (originalMissing) R.string.publication_reassociate else R.string.publication_retry)
        val state: BookScreenState<BookDetailContent> = if (book != null) {
            BookScreenState.Content(BookDetailContent(
                identity = book.identity,
                title = book.title,
                author = book.authors.joinToString("、"),
                status = resources.getString(R.string.publication_local_status, book.localPublication?.format?.name.orEmpty()),
                description = buildString {
                    append(resources.getString(if (book.localPublication?.originalAvailable == true) R.string.publication_cache_owned else R.string.publication_original_missing))
                    compatibility.forEach { append('\n').append(it) }
                },
            ))
        } else if (flow.loading) BookScreenState.Loading else BookScreenState.Failure(flow.failure, offlineCacheAvailable = false, retryLabel = retryLabel)
        val directory: BookScreenState<BookDirectory> = if (parsed != null) {
            BookScreenState.Content(BookDirectory(book!!.identity, flow.navigationTargets, authoredNavigation = parsed.tableOfContents.isNotEmpty()))
        } else if (flow.loading) BookScreenState.Loading else BookScreenState.Failure(flow.failure, offlineCacheAvailable = false, retryLabel = retryLabel)
        val destinationCollections = remember(library.collections, selectedCollections) {
            val selected = selectedCollections ?: return@remember emptyList<DetailCollectionDestination>()
            library.collections.filter { it.kind == CollectionKind.MANUAL }.map {
                DetailCollectionDestination(it.collectionId, it.title, it.collectionId in selected)
            }
        }
        val createCollection = BookDestinationMenu.rememberCreateAction(book?.identity?.storageKey.orEmpty(), book?.title.orEmpty()) { title, draftId ->
            val target = book ?: return@rememberCreateAction false
            val request = kotlinx.coroutines.currentCoroutineContext()[kotlinx.coroutines.Job] ?: return@rememberCreateAction false
            var committed = false
            val operation = flow.runMutation(DetailMutationOperation.ADD_TO_LIBRARY, owner) { current ->
                check(current.identity == target.identity && navController.currentBackStackEntry?.id == flow.admittedRouteEntryId)
                committed = library.createManualCollection(title, setOf(current.identity),
                    resources.getString(R.string.library_read_failure_safe), draftId, admission = {
                        if (!request.isActive || owner?.valid != true) throw CancellationException("Publication detail retired")
                    })
                check(committed)
            } ?: return@rememberCreateAction false
            operation.join()
            committed
        }
        val menu = BookDestinationMenu(
            readLater = flow.localState.readLater,
            collections = destinationCollections,
            onToggleReadLater = { enabled -> flow.setReadLater(enabled, owner) },
            onToggleCollection = { collection ->
                val selected = selectedCollections?.contains(collection) == true
                flow.runMutation(DetailMutationOperation.ADD_TO_LIBRARY, owner) { current ->
                    val repository = application.libraryRepository
                    repository.commitShelfWrite<Boolean>({
                        if (selected) repository.removeManualMembership(collection, current.identity)
                        else repository.addManualMembership(collection, current.identity)
                    }) { changed ->
                        if (changed) {
                            val change = if (selected) ShelfChange.Manual(removed = setOf(collection))
                                else ShelfChange.Manual(added = setOf(collection))
                            library.bookChanged(current.identity, change)
                        }
                    }
                }
            },
            onCreateCollection = createCollection,
        )
        BookDetailScreen(
            state = state, directoryState = directory, localState = flow.localState,
            mutation = flow.mutation, coverState = flow.coverState, unreadOnly = unread, descending = descending,
            selectedChapterId = flow.document?.identity?.contentId,
            cacheState = DetailCacheState(), onCacheAction = { imports.show() },
            onSetRating = { flow.rate(it, owner) }, onSearchAuthor = null,
            onToggleUnreadOnly = { unread = !unread }, onToggleOrder = { descending = !descending },
            onSelectChapter = { open(it.contentId, it.fragment, sectionStart = true) }, onContinueReading = { open(it.contentId) },
            onAddToLibrary = { flow.addToLibrary(owner) }, onRequestRemoveFromLibrary = { pendingDelete = null; flow.removeFromLibrary(owner) },
            onRetry = { if (originalMissing) imports.show() else id?.let { flow.open(it, force = true) } },
            onUseOfflineCache = imports::show, onOpenVerification = imports::show,
            tagEditorOpen = tagEditor, tagDraft = tagDraft,
            onOpenTagEditor = { tagDraft = flow.localState.localTags.joinToString("，"); tagEditor = true },
            onTagDraftChange = { tagDraft = it }, onDismissTagEditor = { tagEditor = false },
            onConfirmTag = {
                val tags = tagDraft.split(',', '，', '\n').map(String::trim).filter(String::isNotEmpty).distinct()
                if (tags.any { it.codePointCount(0, it.length) > 128 }) result = resources.getString(R.string.publication_tag_failed)
                else { flow.tags(tags, owner); tagEditor = false }
            },
            onOpenDestinations = { destinations = true }, destinationMenuExpanded = destinations,
            onDestinationMenuExpandedChange = { destinations = it },
            destinationMenuItemCount = bookDestinationMenuItemCount(menu),
            destinationMenuItemKey = { bookDestinationMenuItemKey(it, menu) },
            destinationMenuItemContent = { index, dismiss -> menu.Item(index, dismiss) },
            onKeepDefaultLibrary = { result = null },
            modifier = Modifier.weight(1f),
        )
    }
    pendingDelete?.let { originalOnly ->
        TsuyomiDialog(
            title = stringResource(if (originalOnly) R.string.publication_remove_original else R.string.publication_delete_all),
            text = stringResource(if (originalOnly) R.string.publication_remove_original_scope else R.string.publication_delete_all_scope),
            destructive = true,
            onDismissRequest = { if (!working) pendingDelete = null },
            dismissLabel = stringResource(R.string.publication_cancel),
            confirmLabel = stringResource(R.string.publication_confirm), confirmEnabled = !working,
            onConfirm = {
                working = true
                scope.launch {
                    try {
                        val outcome = flow.delete(originalOnly, owner, onDeleted = if (originalOnly) null else { deleted ->
                            imports.removeDeletedBookActions(deleted.publicationId)
                            navController.pruneLocalBookRoutes(deleted.publicationId)
                        })
                        pendingDelete = null
                        if (outcome != PublicationDeleteStatus.COMPLETED) {
                            result = resources.getString(R.string.publication_mutation_failed)
                        } else if (originalOnly) result = resources.getString(R.string.publication_delete_complete)
                    } catch (cancelled: CancellationException) { throw cancelled }
                    catch (_: Exception) {
                        pendingDelete = null
                        result = resources.getString(R.string.publication_mutation_failed)
                    }
                    finally { working = false }
                }
            },
        )
    }
}

@Composable
internal fun LocalBookReaderRoute(
    entry: NavBackStackEntry,
    flow: LocalBookFlow,
    navController: NavHostController,
    imports: PublicationImportCoordinator,
    preferences: PortableReaderPreferences,
    onPreferencesChanged: (PortableReaderPreferences) -> Unit,
) {
    val context = LocalContext.current
    val resources = LocalResources.current
    val application = context.applicationContext as TsuyomiApplication
    val uriHandler = LocalUriHandler.current
    val scope = rememberCoroutineScope()
    val owner = flow.lifecycleOwner
    val publicationId by remember(entry) {
        entry.savedStateHandle.getStateFlow<String?>(LocalPublicationKey, null)
    }.collectAsStateWithLifecycle()
    val id = publicationId ?: return
    val requestedContent by remember(entry) {
        entry.savedStateHandle.getStateFlow<String?>(LocalContentKey, null)
    }.collectAsStateWithLifecycle()
    val requestedFragment by remember(entry) {
        entry.savedStateHandle.getStateFlow<String?>(LocalFragmentKey, null)
    }.collectAsStateWithLifecycle()
    val requestedSectionStart by remember(entry) {
        entry.savedStateHandle.getStateFlow(LocalSectionStartKey, false)
    }.collectAsStateWithLifecycle()
    var linkFailure by rememberSaveable(id) { mutableStateOf<String?>(null) }
    LaunchedEffect(id, owner, flow.publication, requestedContent, requestedFragment, requestedSectionStart) {
        val hasRequestedTarget = requestedContent != null || requestedFragment != null || requestedSectionStart
        // Consuming the entry must not replay older progress or cancel an in-flight mounted selection.
        if (flow.publication?.publicationId == id && (hasRequestedTarget || flow.document == null)) {
            val request = flow.read(requestedContent, fragment = requestedFragment, sectionStart = requestedSectionStart, owner = owner, clearMountedBeforeLoad = hasRequestedTarget)
            request?.join()
            val document = flow.document
            if (hasRequestedTarget && request?.isCancelled != true && owner?.valid == true && owner.job.isActive &&
                flow.lifecycleOwner === owner && flow.identity?.publicationId == id && !flow.loading && flow.failure == null &&
                document != null && document.identity.book == flow.identity &&
                (requestedContent == null || document.identity.contentId == requestedContent)) {
                // Every successful entry target is one-shot; recreation resumes the durable locator.
                entry.savedStateHandle[LocalContentKey] = null
                entry.savedStateHandle[LocalFragmentKey] = null
                entry.savedStateHandle[LocalSectionStartKey] = false
            }
        }
    }
    val identity = flow.identity
    val requestedFlowState = remember(identity, preferences.flow) {
        identity?.let { application.readerPreferencesRepository.requestedFlow(it, preferences) }
            ?: flowOf(RequestedReaderFlow(preferences.flow ?: "scroll", false))
    }
    val initialRequestedFlow = remember(identity, preferences.flow) {
        identity?.let { application.readerPreferencesRepository.cachedRequestedFlow(it, preferences) }
            ?: if (identity == null) RequestedReaderFlow(preferences.flow ?: "scroll", false) else null
    }
    val requestedFlow by requestedFlowState.collectAsStateWithLifecycle(initialValue = initialRequestedFlow)
    val epoch = flow.documentGeneration
    val mountedDocument = flow.document?.takeIf { requestedContent == null || it.identity.contentId == requestedContent }
    val imageEpoch = flow.imageGeneration
    if (flow.failure != null && !flow.loading && mountedDocument == null) {
        val originalMissing = flow.book?.localPublication?.originalAvailable == false
        StateView(
            kind = TsuyomiStateKind.ERROR, title = stringResource(R.string.publication_unknown_file), message = flow.failure,
            actionLabel = stringResource(if (originalMissing) R.string.publication_reassociate else R.string.publication_retry), onAction = {
                if (originalMissing) imports.show()
                else scope.launch { flow.open(id, force = true)?.join(); flow.read(requestedContent, fragment = requestedFragment, sectionStart = requestedSectionStart) }
            },
            secondaryActionLabel = if (originalMissing) null else stringResource(R.string.publication_reassociate),
            onSecondaryAction = if (originalMissing) null else imports::show,
        )
    } else ReaderScreen(
        document = mountedDocument, bookIdentity = identity, loading = flow.loading || mountedDocument == null || requestedFlow == null,
        failure = null, restoredLocator = if (mountedDocument != null) flow.restoredLocator else null, restorationGeneration = flow.restorationGeneration,
        navigationTargets = flow.navigationTargets, currentContentId = mountedDocument?.identity?.contentId.orEmpty(),
        bookmarks = flow.bookmarks, onToggleBookmark = { scope.launch { flow.toggleBookmark(it, owner, epoch) } },
        onSelectBookmark = { flow.read(it.document.contentId, it, owner = owner) }, onReturnToOrigin = { flow.read(it.document.contentId, it, owner = owner) },
        onRemoveBookmark = { scope.launch { flow.removeBookmark(it, owner, epoch) } },
        requestedFlow = requestedFlow?.flow ?: preferences.flow ?: "scroll", hasFlowOverride = requestedFlow?.overridden == true,
        onFlowOverrideChanged = { value -> scope.launch { flow.setFlowOverride(value, owner) } },
        onSelectContent = { selected -> flow.read(selected.contentId, fragment = selected.fragment, sectionStart = true, owner = owner) },
        onSelectAdjacentContent = { selected, end -> flow.read(selected.contentId, fragment = if (end) null else selected.fragment,
            sectionStart = !end, sectionEnd = end, adjacentBoundary = true, owner = owner) },
        onCancelAdjacent = { flow.cancelAdjacent(owner) },
        onNavigateLink = { target -> when (target) {
            is ReaderLinkTarget.Internal -> flow.read(target.contentId, fragment = target.fragment, sectionStart = true, owner = owner)
            is ReaderLinkTarget.ExternalHttps -> try { uriHandler.openUri(target.url) }
                catch (_: Exception) { linkFailure = resources.getString(R.string.publication_external_unavailable) }
        } },
        onNavigateUp = { navController.navigateUp() }, imageStates = flow.imageStates,
        imageVisibilityGeneration = imageEpoch,
        adjacentNavigation = flow.adjacentSegments,
        chapterContentComplete = flow.chapterContentComplete,
        chapterCompletionEnabled = flow.chapterCompletionEnabled,
        segmentedContent = flow.segmentedContent,
        dualPageLeadingSkip = flow.dualPageLeadingSkip,
        contentPositionLabel = if (flow.segmentedContent) ({ locator -> flow.contentPositionLabel(locator, owner, mountedDocument) }) else null,
        onMountedLocator = { locator, precision -> scope.launch {
            if (flow.mounted(locator, precision, epoch, owner)) flow.observeSegment(locator, owner, mountedDocument)
        } },
        onImageVisible = { flow.loadImage(it, expectedGeneration = imageEpoch, owner = owner) },
        onImageHidden = { flow.releaseImage(it, imageEpoch) },
        onRetryImage = { flow.loadImage(it, retry = true, expectedGeneration = imageEpoch, owner = owner) },
        onLocatorChanged = { locator, precision ->
            scope.launch {
                flow.saveProgress(locator, precision, epoch, owner)
                flow.observeSegment(locator, owner, mountedDocument)
            }
        },
        onChapterCompleted = { scope.launch { flow.complete(it, epoch, owner) } }, preferences = preferences, onPreferencesChanged = onPreferencesChanged,
        onRetry = { flow.read(requestedContent, fragment = requestedFragment, sectionStart = requestedSectionStart, owner = owner) }, onUseOfflineCache = { flow.read(requestedContent, fragment = requestedFragment, sectionStart = requestedSectionStart, owner = owner) }, onOpenVerification = imports::show,
    )
    if (flow.failure != null && !flow.loading && mountedDocument != null) {
        TsuyomiDialog(
            title = stringResource(R.string.publication_unknown_file),
            text = flow.failure,
            onDismissRequest = flow::dismissReaderFailure,
            dismissLabel = stringResource(R.string.publication_cancel),
            confirmLabel = stringResource(R.string.publication_retry),
            onConfirm = { flow.retryRead() },
        )
    }
    linkFailure?.let { message -> TsuyomiDialog(
        title = stringResource(R.string.publication_external_link_title), text = message, onDismissRequest = { linkFailure = null },
        confirmLabel = stringResource(R.string.publication_close), onConfirm = { linkFailure = null },
    ) }
}
