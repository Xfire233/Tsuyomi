/*
 * SPDX-FileCopyrightText: 2026 Tsuyomi Contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package org.tsuyomi.android

import android.text.format.DateUtils

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.grid.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.Surface
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.SaveableStateHolder
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.type
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.input.nestedscroll.NestedScrollConnection
import androidx.compose.ui.input.nestedscroll.NestedScrollSource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.expand
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInRoot
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.repeatOnLifecycle
import androidx.navigation.NavGraphBuilder
import androidx.navigation.NavBackStackEntry
import androidx.navigation.NavHostController
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.launch
import org.tsuyomi.core.display.DisplayProfile
import org.tsuyomi.core.display.LocalDisplayEnvironment
import org.tsuyomi.core.network.HostNetworkError
import org.tsuyomi.core.ui.components.*
import org.tsuyomi.core.ui.icons.TsuyomiIcons
import org.tsuyomi.core.ui.theme.instantMotion
import org.tsuyomi.core.ui.theme.rememberSystemReducedMotion
import org.tsuyomi.source.extensionmanager.SourceHomePageV2
import org.tsuyomi.feature.browse.SourceHomeBookCard
import org.tsuyomi.feature.library.RemoteLibraryScreen
import org.tsuyomi.feature.library.RemoteLibraryViewState
import org.tsuyomi.feature.library.remoteLibrarySelectionId
import org.tsuyomi.shared.sourcecontract.SourceBookSummary
import org.tsuyomi.source.extensionmanager.SourceFailureCodeV1
import org.tsuyomi.source.extensionmanager.VerifiedHxpPackage
import org.tsuyomi.source.extensionmanager.SourceThreadMetadataV1
import java.time.OffsetDateTime

/* Selected direction: existing compact catalog / flat Library geometry + contextual account actions.
 * A dashboard of account tiles was rejected: duplicated chrome, less book density, second grammar.
 * All color/type/touch behavior comes from the Standard semantic wrappers and existing cover renderer. */
internal fun mirrorDisabledReason(owner: SourceRouteOwner, sourceId: String?): String? {
    val policy = sourceId?.let { owner.installer.sourcePolicies[it] } ?: return null
    return when {
        !policy.sourceEnabled -> "source-disabled"
        !policy.favoritesPullEnabled -> "favorites-pull-disabled"
        else -> null
    }
}

@Composable
internal fun SourceDisabledState(nav: NavHostController) {
    StateView(TsuyomiStateKind.ERROR, stringResource(R.string.source_disabled_reason),
        modifier = Modifier.fillMaxSize(), actionLabel = stringResource(R.string.source_options_manage),
        onAction = { nav.navigate(Routes.Browse) { launchSingleTop = true } })
}

/** Only the presentation is entry-scoped. Semantic positions follow committed source queries. */
private class ModernSourceHomeAnchors(private val modern: ModernSourceController, val nativeState: SaveableStateHolder) {
    private val generation = modern.homeCacheGeneration
    private val owner = Any()
    private val queries = modern.homeViewports
    private fun current(query: String) = queries[query]?.takeIf { generation == modern.homeCacheGeneration }
    private fun owned(query: String) = current(query)?.takeIf { it.owner === owner }

    fun retain(query: String, protected: Set<String>) {
        if (generation != modern.homeCacheGeneration) return
        val viewport = queries.remove(query) ?: ModernSourceController.HomeViewport()
        viewport.owner = owner
        queries[query] = viewport
        if (queries.size > MODERN_SOURCE_HOME_CACHE_LIMIT) {
            val evicted = queries.keys.firstOrNull { it != query && it !in protected } ?: queries.keys.first { it != query }
            queries.remove(evicted)?.nativePresentation?.let(nativeState::removeState)
        }
    }
    fun release(query: String) { owned(query)?.owner = null }
    fun retainNativePresentation(query: String, presentation: String) {
        val viewport = owned(query) ?: return
        if (viewport.nativePresentation == presentation) return
        viewport.nativePresentation?.let(nativeState::removeState)
        viewport.nativePresentation = presentation
    }
    fun grid(query: String) = current(query)?.grid
    fun native(query: String) = current(query)?.native
    fun saveGrid(query: String, anchor: ModernSourceController.HomeGridAnchor) { owned(query)?.grid = anchor }
    fun saveNative(query: String, anchor: String) { owned(query)?.native = anchor }
}

private fun modernSourceHomeQueryKey(packageInfo: VerifiedHxpPackage, selected: Map<String, String>): String =
    SourceSearchStore.digest(buildString {
        append(packageInfo.manifest.sourceId.value).append('\u0000')
        append(packageInfo.packageSha256)
        selected.toSortedMap().forEach { (id, value) ->
            append('\u0000').append(id.length).append(':').append(id)
            append(value.length).append(':').append(value)
        }
    })

@Composable
internal fun ModernSourceHome(
    owner: SourceRouteOwner, nav: NavHostController, packageInfo: VerifiedHxpPackage,
    entry: NavBackStackEntry, list: Boolean,
) {
    val scope = rememberCoroutineScope()
    val flow = owner.flow
    val modern = flow.modern
    val foreground = nav.isCurrentSourceEntry(entry)
    ModernReadRecoveryLifetime(owner, entry)
    // Append in the route scope remembered above: departure must release the cursor
    // before scope disposal, independently of the page and RESUMED listener lifetimes.
    DisposableEffect(entry, modern) {
        val observer = androidx.lifecycle.LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_PAUSE) modern.leaveHomeViewport(entry.id)
        }
        entry.lifecycle.addObserver(observer)
        onDispose {
            entry.lifecycle.removeObserver(observer)
            modern.leaveHomeViewport(entry.id)
        }
    }
    val readVerification = modern.readVerification("home", entry.id)
    LaunchedEffect(packageInfo, readVerification) {
        if (readVerification != null && !modern.verificationNavigationBlocked) owner.autoRenewNativeRead(packageInfo, readVerification,
            { modern.readVerification("home", entry.id) === readVerification }, modern::clearReadVerification, entry.id)
    }
    val renewalPending = rememberSourceEntryRenewal(owner, entry, packageInfo, foreground) {
        owner.beginExplicitNativeRead()
        modern.loadHome(selected = modern.home?.selectedFilters, recoveryOwnerId = entry.id)
    }
    val credential = owner.credentialGeneration
    LaunchedEffect(entry, packageInfo, credential, foreground) {
        fun current() = nav.currentBackStackEntry === entry && owner.credentialGeneration == credential &&
            !owner.requiresExplicitNativeRead(packageInfo)
        if (!foreground || renewalPending || !current()) return@LaunchedEffect
        if (flow.open(packageInfo) !in setOf(SourceSessionOpenResult.UNAVAILABLE, SourceSessionOpenResult.SUPERSEDED) &&
            current() && modern.home?.sourceId != packageInfo.manifest.sourceId.value) modern.loadHome(recoveryOwnerId = entry.id)
    }
    val navigation = modern.homeNavigation?.takeIf { it.sourceId == packageInfo.manifest.sourceId.value }
    val currentNavigation by rememberUpdatedState(navigation)
    val primary = navigation?.filters?.firstOrNull()
    val values = primary?.options?.map { it.value }.orEmpty()
    val eink = LocalDisplayEnvironment.current.effectiveProfile == DisplayProfile.EINK
    val instant = LocalDisplayEnvironment.current.instantMotion || rememberSystemReducedMotion()
    val pager = key(navigation?.sourceId, values) {
        rememberPagerState(initialPage = values.indexOf(modern.homePrimary).coerceAtLeast(0), pageCount = { values.size })
    }
    var primarySelectionRevision by remember(pager) { mutableIntStateOf(0) }
    var primaryTransitionPending by remember(pager) { mutableStateOf(false) }
    var primaryTransitionOwner by remember(pager) { mutableIntStateOf(0) }
    // A business update cannot turn the old stationary page into a gesture before motion claims its target.
    var primaryMotionSelection by remember(pager) { mutableStateOf(modern.homePrimary) }
    var expandedId by remember(modern.homePrimary, eink) { mutableStateOf<String?>(null) }
    var secondaryHeight by remember { mutableIntStateOf(0) }
    var panelHeight by remember { mutableIntStateOf(0) }
    var einkFiltersExpanded by remember(modern.homePrimary, eink) { mutableStateOf(false) }
    var nativeControlsHeight by remember(modern.homePrimary, modern.home?.selectedFilters) { mutableIntStateOf(0) }
    val collapseNativeFilters = { einkFiltersExpanded = false; expandedId = null }
    val density = LocalDensity.current
    val nativeState = key(modern.homeCacheGeneration) { rememberSaveableStateHolder() }
    val anchors = remember(entry, modern, nativeState) { ModernSourceHomeAnchors(modern, nativeState) }
    val chrome = rememberTsuyomiEnterAlwaysChromeState(modern.homeMenuPosition) {
        expandedId == null && !modern.working && modern.home != null &&
            pager.currentPage == pager.settledPage && pager.currentPageOffsetFraction == 0f
    }
    LaunchedEffect(pager, modern.homePrimary) {
        snapshotFlow { pager.currentPageOffsetFraction != 0f || pager.currentPage != pager.settledPage }
            .collect { if (it) { expandedId = null; chrome.reveal() } }
    }
    LaunchedEffect(pager, modern.homePrimary, primarySelectionRevision, values, instant, eink) {
        if (eink) return@LaunchedEffect
        val transitionOwner = ++primaryTransitionOwner
        primaryTransitionPending = true
        primaryMotionSelection = modern.homePrimary
        try {
            val target = values.indexOf(modern.homePrimary)
            if (target >= 0 && (pager.settledPage != target || pager.isScrollInProgress)) {
                TsuyomiTextTabPagerDefaults.animateScrollToTab(pager, target, instant)
            }
        } finally {
            if (primaryTransitionOwner == transitionOwner) primaryTransitionPending = false
        }
    }
    LaunchedEffect(pager, values, eink) {
        if (!eink) snapshotFlow {
            values.getOrNull(pager.settledPage)?.takeIf { settled ->
                !primaryTransitionPending && !pager.isScrollInProgress && pager.currentPageOffsetFraction == 0f &&
                    settled != primaryMotionSelection
            }
        }.filterNotNull().collect { selected ->
            val expected = currentNavigation
            if (primaryMotionSelection == modern.homePrimary && selected != modern.homePrimary &&
                nav.currentBackStackEntry === entry && expected?.sourceId == packageInfo.manifest.sourceId.value &&
                modern.homeNavigation === expected && flow.operationPackage?.packageSha256 == packageInfo.packageSha256 &&
                flow.operationPackage?.effectiveGrantFingerprint == packageInfo.effectiveGrantFingerprint) {
                owner.beginExplicitNativeRead()
                scope.launch(start = kotlinx.coroutines.CoroutineStart.UNDISPATCHED) {
                    modern.selectHomePrimary(selected, entry.id, expected)
                }
            }
        }
    }
    val showMenus = stringResource(org.tsuyomi.feature.browse.R.string.source_home_show_menus)
    Column(Modifier.fillMaxSize().nestedScroll(chrome.nestedScrollConnection).onPreviewKeyEvent { event ->
        if (event.type == KeyEventType.KeyDown && event.key == Key.DirectionUp && !chrome.isFullyExpanded) {
            chrome.reveal(); true
        } else false
    }) {
        TsuyomiCollapsibleChrome(chrome, onExpandedHeightChanged = chrome::updateExpandedHeight) {
            Column {
                primary?.let { filter ->
                    TsuyomiTextTabRow(
                        options = filter.options.map { TsuyomiTabOption(it.value, it.label) },
                        selectedKey = if (eink) modern.homePrimary else values.getOrNull(pager.currentPage),
                        onSelect = { selected ->
                            chrome.reveal()
                            if (values.indexOf(selected) >= 0 && nav.currentBackStackEntry === entry &&
                                modern.homeNavigation === navigation && flow.operationPackage?.packageSha256 == packageInfo.packageSha256 &&
                                flow.operationPackage?.effectiveGrantFingerprint == packageInfo.effectiveGrantFingerprint) {
                                if (!eink) {
                                    // Intent owns the read now; Pager motion only follows that business selection.
                                    primaryTransitionPending = true
                                    primaryTransitionOwner += 1
                                    primarySelectionRevision += 1
                                }
                                owner.beginExplicitNativeRead()
                                scope.launch(start = kotlinx.coroutines.CoroutineStart.UNDISPATCHED) {
                                    modern.selectHomePrimary(selected, entry.id, navigation)
                                }
                            }
                        },
                        modifier = Modifier.padding(horizontal = 16.dp).testTag("source-home-primary-tabs"),
                        pagerState = if (eink) null else pager,
                        lockedTargetIndex = if (primaryTransitionPending) values.indexOf(modern.homePrimary).takeIf { it >= 0 } else null,
                    )
                }
                modern.home?.takeIf { !eink && it.sourceId == packageInfo.manifest.sourceId.value }?.let { page ->
                    if (values.getOrNull(pager.currentPage) == modern.homePrimary) {
                        Box(Modifier.onSizeChanged { secondaryHeight = it.height }) {
                            key(modern.homePrimary) {
                                ModernSourceHomeFilters(owner, page, entry, expandedId, onExpandedChange = { expandedId = it; panelHeight = 0 })
                            }
                        }
                    } else Spacer(Modifier.height(with(density) { secondaryHeight.toDp() }))
                }
            }
        }
        if (eink && modern.home?.filters?.size?.let { it > 1 } == true) {
            TsuyomiToggleChip(
                text = stringResource(if (einkFiltersExpanded) org.tsuyomi.feature.browse.R.string.source_home_collapse_filters
                    else org.tsuyomi.feature.browse.R.string.source_home_expand_filters),
                selected = einkFiltersExpanded,
                stateDescription = stringResource(if (einkFiltersExpanded) org.tsuyomi.feature.browse.R.string.source_home_filters_expanded
                    else org.tsuyomi.feature.browse.R.string.source_home_filters_collapsed),
                onClick = { einkFiltersExpanded = !einkFiltersExpanded; panelHeight = 0 },
                leadingIcon = if (einkFiltersExpanded) TsuyomiIcons.ToTop else TsuyomiIcons.ToBottom,
                role = Role.Button,
                modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp).testTag("source-home-toggle-filters"),
            )
        }
        val contentModifier = Modifier.fillMaxWidth().weight(1f).semantics {
            if (!chrome.isFullyExpanded) expand(showMenus) { chrome.reveal(); true }
        }
        BoxWithConstraints(contentModifier) {
            val panelOpen = if (eink) einkFiltersExpanded else expandedId != null
            val obscuredHeight = if (!panelOpen) 0 else panelHeight.takeIf { it > 0 } ?: Int.MAX_VALUE
            if (eink || values.isEmpty()) {
                ModernSourceHomePage(owner, nav, packageInfo, entry, list, obscuredHeight, anchors, scope,
                    { !panelOpen && !renewalPending }, collapseNativeFilters, { nativeControlsHeight = it })
            } else {
                HorizontalPager(state = pager, flingBehavior = TsuyomiTextTabPagerDefaults.flingBehavior(pager),
                    key = { values[it] }, modifier = Modifier.fillMaxSize().testTag("source-home-pager")) { index ->
                    // Never relabel the mounted board as an adjacent/pending page. Activation admits its own cache.
                    if (values[index] == modern.homePrimary) ModernSourceHomePage(owner, nav, packageInfo, entry, list, obscuredHeight, anchors, scope,
                        { !panelOpen && !renewalPending && !pager.isScrollInProgress && pager.currentPage == pager.settledPage &&
                            pager.currentPageOffsetFraction == 0f && values.getOrNull(pager.settledPage) == modern.homePrimary },
                        collapseNativeFilters, { nativeControlsHeight = it })
                    else StateView(TsuyomiStateKind.LOADING, stringResource(R.string.modern_source_loading), Modifier.fillMaxSize())
                }
            }
            val page = modern.home
            val filter = page?.filters?.drop(1)?.singleOrNull { it.id == expandedId }
            if (eink && einkFiltersExpanded && page != null) {
                val catalogHeight = (maxHeight - with(density) { nativeControlsHeight.toDp() }).coerceAtLeast(0.dp)
                Surface(Modifier.fillMaxWidth().heightIn(max = catalogHeight)
                    .onSizeChanged { panelHeight = it.height }.testTag("source-home-eink-filter-panel"),
                    color = MaterialTheme.colorScheme.surface) {
                    ModernSourceHomeEinkFilters(owner, page, collapseNativeFilters) { filterId, value ->
                        owner.beginExplicitNativeRead()
                        scope.launch { modern.selectHomeFilter(page, filterId, value, entry.id) }
                    }
                }
            } else if (!eink && page != null && filter != null) {
                val revision = modern.tagUsage.revision
                val options = remember(filter, revision) {
                    val ordered = if (filter.id == "tag") modern.tagUsage.orderedOptions(page.sourceId, filter) else filter.options
                    ordered.map { TsuyomiFilterCapsuleOption(it.value, it.label) }
                }
            val displayedSelection = modern.homeActiveFilterSelections?.takeIf { modern.working } ?: page.selectedFilters
            val selected = displayedSelection[filter.id] ?: filter.defaultValue
            TsuyomiFilterCapsulePanel(options, selected,
                onSelect = { value ->
                    expandedId = null
                    if (value != selected) {
                        owner.beginExplicitNativeRead()
                        scope.launch(start = kotlinx.coroutines.CoroutineStart.UNDISPATCHED) {
                            modern.selectHomeFilter(page, filter.id, value, recoveryOwnerId = entry.id)
                        }
                    }
                }, modifier = Modifier.padding(horizontal = 16.dp).heightIn(max = minOf(320.dp, maxHeight)).onSizeChanged { panelHeight = it.height })
            }
        }
    }
}

@Composable
private fun ModernSourceHomeFilters(owner: SourceRouteOwner, page: SourceHomePageV2, entry: NavBackStackEntry,
    expandedId: String?, onExpandedChange: (String?) -> Unit) {
    val modern = owner.flow.modern
    val scope = rememberCoroutineScope()
    val revision = modern.tagUsage.revision
    val filters = remember(page, revision) {
        page.filters.drop(1).map { filter ->
            if (filter.id == "tag") filter.copy(options = modern.tagUsage.orderedOptions(page.sourceId, filter)) else filter
        }
    }
    Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp)) {
        filters.forEach { filter ->
            val options = remember(filter.options) { filter.options.map { TsuyomiFilterCapsuleOption(it.value, it.label) } }
            val displayedSelection = modern.homeActiveFilterSelections?.takeIf { modern.working } ?: page.selectedFilters
            val selected = displayedSelection[filter.id] ?: filter.defaultValue
            fun select(value: String) {
                onExpandedChange(null)
                if (value != selected) {
                    owner.beginExplicitNativeRead()
                    scope.launch(start = kotlinx.coroutines.CoroutineStart.UNDISPATCHED) {
                        modern.selectHomeFilter(page, filter.id, value, recoveryOwnerId = entry.id)
                    }
                }
            }
            Text(filter.label, style = MaterialTheme.typography.labelLarge)
            TsuyomiFilterCapsuleOptionRow(options, selected, expandedId == filter.id,
                stringResource(R.string.modern_source_filters_expanded), stringResource(R.string.modern_source_filters_collapsed),
                onToggleExpanded = { onExpandedChange(if (expandedId == filter.id) null else filter.id) }, onSelect = { value -> select(value) },
                modifier = Modifier.testTag("source-home-v2-filter-${filter.id}"))
        }
    }
}

@Composable
private fun ModernSourceHomeEinkFilters(owner: SourceRouteOwner, page: SourceHomePageV2,
    close: () -> Unit, onSelect: (String, String) -> Unit) {
    val modern = owner.flow.modern
    val revision = modern.tagUsage.revision
    val filters = remember(page, revision) {
        page.filters.drop(1).map { if (it.id == "tag") it.copy(options = modern.tagUsage.orderedOptions(page.sourceId, it)) else it }
    }
    TsuyomiMeasuredPager(itemCount = filters.size, itemKey = { "filter:${filters[it].id}" },
        verticalSpacing = 8.dp, fillViewport = false, modifier = Modifier.fillMaxWidth(), itemContent = { index ->
            val filter = filters[index]
            TsuyomiMeasuredPager(itemCount = filter.options.size + 1,
                itemKey = { if (it == 0) "${filter.id}:heading" else "${filter.id}:${filter.options[it - 1].value}" },
                fillViewport = false, wrapItems = true, horizontalSpacing = 8.dp, verticalSpacing = 8.dp,
                modifier = Modifier.fillMaxWidth(), itemContent = { optionIndex ->
                    if (optionIndex == 0) TsuyomiMeasuredTextPager(filter.label, Modifier.fillMaxWidth(),
                        fillViewport = false, alwaysShowPageControls = false)
                    else {
                        val option = filter.options[optionIndex - 1]
                        val selected = (page.selectedFilters[filter.id] ?: filter.defaultValue) == option.value
                        TsuyomiToggleChip(option.label, selected, option.label, {
                            close()
                            if (!selected) onSelect(filter.id, option.value)
                        }, modifier = Modifier.testTag("source-home-filter-choice-${filter.id}-${option.value}"), role = Role.RadioButton)
                    }
                })
        }, pageControls = { number, previousAvailable, nextAvailable, previous, next, count, _, _ ->
            // The overlay shares the catalog's finite lane, not its footer. Keep a complete compact footer.
            PaginationBar(page = number, pageCount = count, onPrevious = previous, onNext = next,
                hasPreviousPage = previousAvailable, hasNextPage = nextAvailable)
        })
}

private const val MODERN_SOURCE_HOME_METADATA_PREFIX = "thread-metadata:"
private fun modernSourceHomeMetadataAnchor(book: String) = "$MODERN_SOURCE_HOME_METADATA_PREFIX${book.length}:$book"


private data class ModernSourceHomeRow(val keys: List<String>, val metadata: Boolean = false) {
    val key: String = if (metadata) modernSourceHomeMetadataAnchor(keys.first()) else keys.first()
}

private fun modernSourceHomeBookAnchor(key: String): String {
    if (!key.startsWith(MODERN_SOURCE_HOME_METADATA_PREFIX)) return key
    val separator = key.indexOf(':', MODERN_SOURCE_HOME_METADATA_PREFIX.length)
    if (separator < 0) return key
    val book = key.substring(separator + 1)
    return if (key.substring(MODERN_SOURCE_HOME_METADATA_PREFIX.length, separator).toIntOrNull() == book.length) book else key
}

private fun SourceThreadMetadataV1.hasDisplayContent(): Boolean = authorReference != null || typeLabel != null ||
    replyCount != null || viewCount != null || lastActivity != null || pinned || digest

@Composable
private fun ModernSourceHomePage(owner: SourceRouteOwner, nav: NavHostController, packageInfo: VerifiedHxpPackage,
    entry: NavBackStackEntry, list: Boolean, obscuredHeight: Int, anchors: ModernSourceHomeAnchors,
    appendScope: CoroutineScope, isActive: () -> Boolean, onNativePageTurn: () -> Unit, onNativeControlsHeight: (Int) -> Unit) {
    val scope = rememberCoroutineScope()
    val flow = owner.flow
    val modern = flow.modern
    val page = modern.home?.takeIf { it.sourceId == packageInfo.manifest.sourceId.value }
    if (page == null) {
        ModernSourceState(modern, {
            owner.beginExplicitNativeRead()
            scope.launch {
                if (flow.open(packageInfo) !in setOf(SourceSessionOpenResult.UNAVAILABLE, SourceSessionOpenResult.SUPERSEDED)) {
                    modern.loadHome(recoveryOwnerId = entry.id)
                }
            }
        }, { owner.navigateToModernReadVerification("home") })
        return
    }
    val eink = LocalDisplayEnvironment.current.effectiveProfile == DisplayProfile.EINK
    val tagUsageRevision = modern.tagUsage.revision
    val displayedTags = remember(page, tagUsageRevision) { modern.tagUsage.orderedReferences(page.sourceId, page.tagReferences) }
    val queryKey = remember(packageInfo.packageSha256, page.selectedFilters) {
        modernSourceHomeQueryKey(packageInfo, page.selectedFilters)
    }
    DisposableEffect(anchors, queryKey) {
        anchors.retain(queryKey, modern.cachedHomeSelections().mapTo(hashSetOf()) { modernSourceHomeQueryKey(packageInfo, it) })
        onDispose { anchors.release(queryKey) }
    }
    val showTopStatus = !eink && ((modern.working && !modern.homeAppending) || (modern.failure != null && !modern.homeAppendFailure))
    val showBottomStatus = !eink && ((modern.working && modern.homeAppending) || (modern.failure != null && modern.homeAppendFailure))
    val itemKeys = remember(page, modern.working, modern.failure, modern.homeAppending, modern.homeAppendFailure, eink) {
        buildList {
            // Navigation and secondary controls belong to context chrome, never catalogue items.
            if (eink && (modern.working || modern.failure != null)) add("status")
            page.sections.forEach { section ->
                add("section:${section.id}")
                section.items.forEach { add("${section.id}:${it.summary.identity.remoteBookId}") }
            }
            page.features.forEach { add("feature:${it.id}") }
            if (page.tagReferences.isNotEmpty()) add("tags")
            if (page.sections.all { it.items.isEmpty() }) add("empty")
            if (eink && !page.complete) add("next")
            if (showBottomStatus) add("status")
        }
    }
    var catalogTop by remember { mutableFloatStateOf(0f) }
    BoxWithConstraints(Modifier.fillMaxSize().onGloballyPositioned { catalogTop = it.positionInRoot().y }) {
        val wide = maxWidth >= 600.dp
        val density = LocalDensity.current
        val ratio = if (list) null else org.tsuyomi.core.ui.components.currentCoverCardLayout().gridAspectRatio
        val presentation = "$list:${constraints.maxWidth}:${density.density}:${density.fontScale}:$ratio"
        fun savedAnchor() = anchors.grid(queryKey) ?: anchors.native(queryKey)?.let {
            ModernSourceController.HomeGridAnchor(modernSourceHomeBookAnchor(it), 0, presentation, 0)
        }
        fun position(saved: ModernSourceController.HomeGridAnchor?): Pair<Int, Int> {
            if (saved == null) return 0 to 0
            val index = itemKeys.indexOf(saved.key)
            if (index < 0) return saved.index.coerceAtMost(itemKeys.lastIndex) to 0
            // Never let a pixel offset from a taller card scroll past the restored topic.
            return index to if (saved.presentation == presentation) saved.offset else 0
        }
        val grid = remember(anchors, queryKey) {
            val (index, offset) = position(savedAnchor())
            LazyGridState(index, offset)
        }
        var forwardInput by remember(grid) { mutableLongStateOf(0L) }
        val appendScroll = remember(grid) {
            object : NestedScrollConnection {
                override fun onPostScroll(consumed: Offset, available: Offset, source: NestedScrollSource): Offset {
                    // Even a short page has a forward-scroll intent; never consume the catalog/chrome gesture.
                    if (source == NestedScrollSource.UserInput && (consumed.y < 0f || available.y < 0f)) forwardInput++
                    return Offset.Zero
                }
            }
        }
        fun currentAnchor(mode: String): ModernSourceController.HomeGridAnchor? {
            val layout = grid.layoutInfo
            fun visible(item: LazyGridItemInfo): Boolean =
                item.offset.y < layout.viewportEndOffset && item.offset.y + item.size.height > layout.viewportStartOffset
            val first = layout.visibleItemsInfo.firstOrNull(::visible) ?: return null
            val retainedKey = anchors.grid(queryKey)?.key
            // Reflow may place earlier siblings beside the topic; keep that topic, not the row's left tile.
            val retained = layout.visibleItemsInfo.firstOrNull {
                it.key == retainedKey && it.offset.y == first.offset.y && visible(it)
            } ?: first
            // Keep the chosen topic's own offset, including a leading gap before its row.
            return ModernSourceController.HomeGridAnchor(retained.key.toString(), -retained.offset.y, mode, retained.index)
        }
        val anchor = remember(grid, presentation, eink) {
            // Only a mounted reflow has an old layout. Sample it before the new columns measure.
            currentAnchor("") ?: savedAnchor()
        }
        // Let the first measure align a restored topic even in the last row. Keep only the
        // measured shortfall below that row, never a scrollable blank viewport on append.
        var bottom by remember(grid, presentation, eink) {
            mutableStateOf(if (anchor == null) 96.dp else maxOf(96.dp, maxHeight))
        }
        DisposableEffect(grid, presentation, eink) {
            if (!eink && grid.layoutInfo.totalItemsCount > 0) {
                val (index, offset) = position(anchor)
                grid.requestScrollToItem(index, offset)
            }
            onDispose { if (!eink) currentAnchor(presentation)?.let { anchors.saveGrid(queryKey, it) } }
        }
        LaunchedEffect(grid, presentation, eink) {
            if (eink) return@LaunchedEffect
            snapshotFlow { currentAnchor(presentation) }.filterNotNull().distinctUntilChanged()
                .collect { anchors.saveGrid(queryKey, it) }
        }
        val activeNow by rememberUpdatedState(isActive)
        val pageNow by rememberUpdatedState(page)
        val keysNow by rememberUpdatedState(itemKeys)
        LaunchedEffect(grid, eink, owner, entry) {
            if (eink) return@LaunchedEffect
            entry.lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
                var pendingPage: SourceHomePageV2? = null
                var previousPosition: Pair<Int, Int>? = null
                var previousInput = forwardInput
                snapshotFlow {
                    Triple(grid.layoutInfo, forwardInput, activeNow() &&
                        nav.currentBackStackEntry === entry && !owner.requiresExplicitNativeRead(packageInfo) &&
                        !modern.working && modern.failure == null)
                }.collect { (layout, input, ready) ->
                    val position = grid.firstVisibleItemIndex to grid.firstVisibleItemScrollOffset
                    val previous = previousPosition
                    val advanced = grid.isScrollInProgress && previous != null &&
                        (position.first > previous.first || position.first == previous.first && position.second > previous.second)
                    val forward = input != previousInput
                    previousPosition = position
                    previousInput = input
                    if (!ready || layout.totalItemsCount == 0 || layout.totalItemsCount != keysNow.size) {
                        previousPosition = null
                        return@collect
                    }
                    val expected = pageNow
                    // At most one viewport ahead, and only new forward progress can trigger.
                    // Cursor publication / loading completion alone never drives another request.
                    val nearEnd = layout.visibleItemsInfo.lastOrNull()?.index?.let {
                        it >= layout.totalItemsCount - layout.visibleItemsInfo.size
                    } == true
                    val cursor = expected.nextCursor
                    if (!(advanced || forward) || !nearEnd || expected.complete || cursor == null || expected === pendingPage) return@collect
                    pendingPage = expected
                    appendScope.launch {
                        try {
                            if (activeNow() && nav.currentBackStackEntry === entry &&
                                entry.lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED) && !owner.requiresExplicitNativeRead(packageInfo))
                                modern.appendHomeIfCurrent(expected, entry.id)
                        } finally {
                            if (pendingPage === expected) pendingPage = null
                        }
                    }
                }
            }
        }
        val books = remember(page) {
            page.sections.flatMap { section -> section.items.map { "${section.id}:${it.summary.identity.remoteBookId}" to it } }.toMap()
        }
        val statusContent: @Composable () -> Unit = {
            Column {
                ModernSourceStatus(modern)
                if (modern.failure != null && !modern.working) {
                    val loginRequired = modern.failure in setOf("login-required", "session-expired", "verification-required")
                    val retryAppend = modern.homeAppendFailure
                    TsuyomiButton(stringResource(if (loginRequired) R.string.title_verification
                        else if (retryAppend) org.tsuyomi.core.ui.R.string.coreui_retry else R.string.modern_source_refresh),
                        onClick = {
                            if (loginRequired) owner.navigateToModernReadVerification("home")
                            else appendScope.launch {
                                if (modern.home !== page || nav.currentBackStackEntry !== entry ||
                                    entry.lifecycle.currentState != Lifecycle.State.RESUMED || modern.working ||
                                    modern.failure == null || retryAppend != modern.homeAppendFailure) return@launch
                                owner.beginExplicitNativeRead()
                                if (retryAppend) {
                                    flow.retryFailedVisibleCovers()
                                    modern.appendHomeIfCurrent(page, entry.id, retry = true)
                                } else modern.loadHome(selected = modern.homeFailedFilterSelections ?: page.selectedFilters, recoveryOwnerId = entry.id)
                            }
                        }, style = TsuyomiButtonStyle.TEXT)
                }
            }
        }
        val content: @Composable (String, Boolean) -> Unit = { itemKey, metadata ->
            var itemTop by remember(itemKey) { mutableFloatStateOf(Float.NEGATIVE_INFINITY) }
            val covered = obscuredHeight > 0 && itemTop < catalogTop + obscuredHeight.toFloat()
            Box(Modifier.fillMaxWidth().onGloballyPositioned { itemTop = it.positionInRoot().y }
                .focusProperties { canFocus = !covered }
                .then(if (covered) Modifier.clearAndSetSemantics {} else Modifier)) {
                when {
                    itemKey == "status" -> statusContent()
                    itemKey in books -> {
                        val item = books.getValue(itemKey)
                        if (metadata) {
                            TsuyomiSelectableRow(selected = false,
                                onClick = { scope.launch(Dispatchers.Main.immediate) { openModernBook(owner, nav, item.summary, packageInfo) } },
                                onLongClick = null,
                                modifier = Modifier.heightIn(max = requireNotNull(LocalTsuyomiPagerMaxContentHeight.current))
                                    .testTag("source-home-book-${item.summary.identity.remoteBookId}-metadata"),
                                contentModifier = Modifier.padding(8.dp)) {
                                item.thread?.let { thread -> ModernSourceThreadMetadata(thread, pageContent = true, title = item.summary.title) }
                                    ?: TsuyomiMeasuredTextPager(item.summary.title, fillViewport = true, alwaysShowPageControls = false)
                            }
                        } else SourceHomeBookCard(item.summary, true, { book -> flow.coverState(book) }, flow::setCoverVisible,
                            supportingContent = item.thread?.takeIf { !eink && it.hasDisplayContent() }
                                ?.let { thread -> { ModernSourceThreadMetadata(thread, compact = list) } }, list = list,
                        ) { book -> scope.launch(Dispatchers.Main.immediate) { openModernBook(owner, nav, book, packageInfo) } }
                    }
                    itemKey.startsWith("section:") -> Text(page.sections.single { "section:${it.id}" == itemKey }.title,
                        style = MaterialTheme.typography.titleMedium)
                    itemKey.startsWith("feature:") -> {
                        val feature = page.features.single { "feature:${it.id}" == itemKey }
                        TsuyomiNavigationCard(feature.title, supportingText = null, onClick = {
                            owner.beginExplicitNativeRead()
                            scope.launch {
                                if (modern.home === page && nav.currentBackStackEntry === entry)
                                    modern.loadHome(selected = feature.selectedFilters, recoveryOwnerId = entry.id)
                            }
                        })
                    }
                    itemKey == "tags" -> if (LocalDisplayEnvironment.current.effectiveProfile == DisplayProfile.EINK) {
                        TsuyomiMeasuredPager(itemCount = displayedTags.size, itemKey = { displayedTags[it].name },
                            wrapItems = true, fillViewport = false, horizontalSpacing = 8.dp, verticalSpacing = 8.dp,
                            itemContent = { index ->
                                val tag = displayedTags[index]
                                TsuyomiButton(tag.name, onClick = { scope.launch { owner.openModernTagSearch(packageInfo.manifest.sourceId.value, tag.name) } }, style = TsuyomiButtonStyle.TEXT)
                            })
                    } else FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        displayedTags.forEach { tag ->
                            TsuyomiButton(tag.name, onClick = { scope.launch { owner.openModernTagSearch(packageInfo.manifest.sourceId.value, tag.name) } }, style = TsuyomiButtonStyle.TEXT)
                        }
                    }
                    itemKey == "empty" -> StateView(TsuyomiStateKind.EMPTY, stringResource(R.string.modern_source_empty),
                        Modifier.fillMaxWidth().heightIn(max = LocalTsuyomiPagerMaxContentHeight.current ?: this@BoxWithConstraints.maxHeight))
                    itemKey == "next" -> TsuyomiButton(stringResource(R.string.modern_source_next), onClick = {
                        onNativePageTurn()
                        owner.beginExplicitNativeRead(); appendScope.launch {
                            if (nav.currentBackStackEntry === entry && entry.lifecycle.currentState == Lifecycle.State.RESUMED)
                                modern.appendHomeIfCurrent(page, entry.id)
                        }
                    }, enabled = !modern.working && modern.failure == null)
                }
            }
        }
        if (eink) {
            val columns = if (list) 1 else if (wide) ((maxWidth - 24.dp) / 158.dp).toInt().coerceAtLeast(1) else 3
            val rows = remember(itemKeys, columns, books) {
                buildList<ModernSourceHomeRow> {
                    var row = mutableListOf<String>()
                    fun addBooks() {
                        if (row.isEmpty()) return
                        val keys = row.toList()
                        add(ModernSourceHomeRow(keys))
                        if (keys.any { books.getValue(it).thread?.hasDisplayContent() == true }) add(ModernSourceHomeRow(keys, metadata = true))
                        row = mutableListOf()
                    }
                    itemKeys.forEach { itemKey ->
                        if (itemKey in books) {
                            row.add(itemKey)
                            if (row.size == columns) addBooks()
                        } else {
                            addBooks()
                            add(ModernSourceHomeRow(listOf(itemKey)))
                        }
                    }
                    addBooks()
                }
            }
            val presentation = remember(queryKey, list, columns) { "$queryKey:$list:$columns" }
            SideEffect { anchors.retainNativePresentation(queryKey, presentation) }
            anchors.nativeState.SaveableStateProvider(presentation) {
                key(queryKey, list, columns) {
                    val saved = anchors.native(queryKey) ?: anchors.grid(queryKey)?.key
                    val book = saved?.let(::modernSourceHomeBookAnchor)
                    val metadata = saved != null && saved != book
                    val initialAnchor = rows.firstOrNull { book != null && it.metadata == metadata && book in it.keys }?.key
                        ?: rows.firstOrNull { book != null && book in it.keys }?.key
                    val nativePager = rememberTsuyomiMeasuredPagerState(initialAnchor)
                    fun saveRow(key: String) {
                        val row = rows.firstOrNull { it.key == key } ?: return
                        val retainedBook = anchors.native(queryKey)?.let(::modernSourceHomeBookAnchor)
                            ?: anchors.grid(queryKey)?.key
                        // A regrouped row may start before the semantic topic; its restoration echo must not replace that topic.
                        val topic = retainedBook?.takeIf { it in row.keys } ?: row.keys.first()
                        anchors.saveNative(queryKey, if (row.metadata) modernSourceHomeMetadataAnchor(topic) else topic)
                    }
                    LaunchedEffect(nativePager, rows) {
                        snapshotFlow { nativePager.currentAnchorKey }.filterNotNull().distinctUntilChanged().collect(::saveRow)
                    }
                    DisposableEffect(nativePager, rows) {
                        onDispose { nativePager.currentAnchorKey?.let(::saveRow) }
                    }
                    TsuyomiMeasuredPager(itemCount = rows.size, itemKey = { rows[it].key }, state = nativePager,
                        modifier = Modifier.fillMaxSize().padding(horizontal = 16.dp, vertical = 4.dp).testTag("source-home-v2"),
                        verticalSpacing = 8.dp, itemContent = { index ->
                            val row = rows[index]
                            if (row.metadata) {
                                // Each horizontal cell owns its text continuation; the indexed grid plans row height with MAX.
                                TsuyomiMeasuredPager(itemCount = row.keys.size, itemKey = { row.keys[it] },
                                    columns = columns, horizontalSpacing = 8.dp, fillViewport = false,
                                    modifier = Modifier.fillMaxWidth(), itemContent = { cell -> content(row.keys[cell], true) })
                            } else if (row.keys.first() in books) Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                repeat(columns) { column -> Box(Modifier.weight(1f)) { row.keys.getOrNull(column)?.let { content(it, false) } } }
                            } else content(row.keys.first(), false)
                        }, pageControls = { pageNumber, previousAvailable, nextAvailable, previous, next, count, first, last ->
                            Column(Modifier.fillMaxWidth().testTag("source-home-content-page-controls")
                                .onSizeChanged { onNativeControlsHeight(it.height) }) {
                                PaginationBar(page = pageNumber, pageCount = count,
                                    onPrevious = { onNativePageTurn(); previous() }, onNext = { onNativePageTurn(); next() },
                                    hasPreviousPage = previousAvailable, hasNextPage = nextAvailable,
                                    onFirst = { onNativePageTurn(); first() }, onLast = { onNativePageTurn(); last() })
                            }
                        })
                }
            }
        } else Column(Modifier.fillMaxSize()) {
            if (showTopStatus) Box(Modifier.fillMaxWidth()
                .focusProperties { canFocus = obscuredHeight == 0 }
                .then(if (obscuredHeight > 0) Modifier.clearAndSetSemantics {} else Modifier)) {
                statusContent()
            }
            LazyVerticalGrid(
                columns = if (list) GridCells.Fixed(1) else if (wide) GridCells.Adaptive(150.dp) else GridCells.Fixed(3),
                state = grid, modifier = Modifier.fillMaxWidth().weight(1f).nestedScroll(appendScroll)
                    .testTag("source-home-v2").onGloballyPositioned {
                        if (bottom > 96.dp) {
                            val layout = grid.layoutInfo
                            // A transient load/retry footer is not another row of topics. Only actual
                            // content can consume the extra room, including a short appended page.
                            val last = itemKeys.lastIndex - if (showBottomStatus) 1 else 0
                            val items = layout.visibleItemsInfo
                            val gap = if (last >= 0 && items.any { it.index == last }) {
                                val end = items.maxOf { if (it.index > last) 0 else it.offset.y + it.size.height }
                                layout.viewportEndOffset - end
                            } else 0
                            bottom = with(density) { gap.toDp() }.coerceIn(96.dp, bottom)
                        }
                    },
                contentPadding = PaddingValues(16.dp, 4.dp, 16.dp, bottom),
                horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                items(itemKeys, key = { it }, span = { GridItemSpan(if (it in books) 1 else maxLineSpan) }) { content(it, false) }
            }
        }
    }
}

@Composable
private fun ModernSourceThreadMetadata(thread: SourceThreadMetadataV1, compact: Boolean = false,
    pageContent: Boolean = false, title: String? = null) {
    val context = LocalContext.current
    val configuration = LocalConfiguration.current
    val lastActivity = remember(thread.lastActivity) {
        thread.lastActivity?.let { value ->
            runCatching { formatModernLocalTimestamp(OffsetDateTime.parse(value).toInstant()) }.getOrDefault(value)
        }
    }
    val style = MaterialTheme.typography.bodySmall
    val color = MaterialTheme.colorScheme.onSurfaceVariant
    val typeText = thread.typeLabel?.let { stringResource(R.string.modern_source_thread_type, it) }
    if (pageContent) {
        val lines = listOfNotNull(
            title,
            thread.authorReference?.name?.let { stringResource(R.string.modern_source_thread_poster, it) },
            typeText,
            if (thread.pinned) stringResource(R.string.modern_source_thread_pinned) else null,
            if (thread.digest) stringResource(R.string.modern_source_thread_digest) else null,
            thread.replyCount?.let { stringResource(R.string.modern_source_thread_replies, it) },
            thread.viewCount?.let { stringResource(R.string.modern_source_thread_views, it) },
            lastActivity?.let { stringResource(R.string.modern_source_thread_last_activity, it) },
        )
        TsuyomiMeasuredTextPager(lines.joinToString("\n"), style = style, color = color,
            fillViewport = true, alwaysShowPageControls = false)
        return
    }
    val content: @Composable () -> Unit = {
        thread.authorReference?.name?.let { name ->
            Text(stringResource(R.string.modern_source_thread_poster, name), style = style, color = color)
        }
        typeText?.let { Text(it, style = style, color = color) }
        if (thread.pinned || thread.digest) {
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                if (thread.pinned) Text(stringResource(R.string.modern_source_thread_pinned), style = style, color = color)
                if (thread.digest) Text(stringResource(R.string.modern_source_thread_digest), style = style, color = color)
            }
        }
        thread.replyCount?.let { Text(stringResource(R.string.modern_source_thread_replies, it), style = style, color = color) }
        thread.viewCount?.let { Text(stringResource(R.string.modern_source_thread_views, it), style = style, color = color) }
        lastActivity?.let { Text(stringResource(R.string.modern_source_thread_last_activity, it), style = style, color = color) }
    }
    if (compact) {
        FlowRow(horizontalArrangement = Arrangement.spacedBy(12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            content()
        }
    } else content()
}

internal fun NavGraphBuilder.modernAccountRoutes(owner: SourceRouteOwner, nav: NavHostController) {
    appDestination(Routes.SourceAccount) { entry ->
        if (owner.installer.activePackage?.let { !owner.installer.isSourceEnabled(it.manifest.sourceId.value) } == true) {
            Scaffold(topBar = { TsuyomiTopBar(stringResource(R.string.modern_source_account), onNavigateUp = { nav.navigateUp() }) }) { padding ->
                Box(Modifier.padding(padding)) { SourceDisabledState(nav) }
            }
            return@appDestination
        }
        val scope = rememberCoroutineScope()
        val modern = owner.flow.modern
        val renewalToken by entry.savedStateHandle.getStateFlow(NativeReadRenewalRetryKey, 0L).collectAsState()
        val renewalPending = renewalToken > 0L
        ModernReadRecoveryLifetime(owner, entry)
        LaunchedEffect(owner.credentialGeneration) {
            if (nav.currentBackStackEntry !== entry || renewalPending) return@LaunchedEffect
            if (owner.requiresExplicitNativeRead(owner.installer.activePackage)) return@LaunchedEffect
            owner.installer.activePackage?.let { packageInfo ->
                if (owner.flow.open(packageInfo) !in setOf(SourceSessionOpenResult.UNAVAILABLE, SourceSessionOpenResult.SUPERSEDED)) modern.checkAccount(recoveryOwnerId = entry.id)
            }
        }
        val packageInfo = owner.installer.activePackage
        val readVerification = modern.readVerification("account", entry.id)
        LaunchedEffect(packageInfo, readVerification) {
            if (packageInfo != null && readVerification != null && !modern.verificationNavigationBlocked) owner.autoRenewNativeRead(packageInfo, readVerification,
                { modern.readVerification("account", entry.id) === readVerification }, modern::clearReadVerification, entry.id)
        }
        NativeReadRenewalRetry(owner, entry, packageInfo) {
            owner.beginExplicitNativeRead()
            modern.checkAccount(recoveryOwnerId = entry.id)
        }
        val preview = owner.cookieReadPreviewDisplay(entry.id)
        val statusText = when {
            modern.working -> stringResource(R.string.modern_source_loading)
            preview != null -> stringResource(R.string.cookie_read_preview_only)
            modern.failure != null -> modernFailureMessage(requireNotNull(modern.failure))
            else -> modern.receipt
        }
        val accountItems = buildList {
            add("account")
            if (statusText != null) add("status")
            add("refresh"); add("verification")
            if (packageInfo?.hasWebsiteFavorites == true) add("favorites")
            if ("source-history:read" in packageInfo?.effectiveCapabilities.orEmpty()) add("history")
            if (packageInfo?.sourcePolicy?.favorites != null) {
                add("write-status"); add("add-status"); add("remove-status")
            }
        }
        val accountContent: @Composable (Int) -> Unit = { index ->
            when (accountItems[index]) {
                "account" -> ModernAccountText(if (preview != null) preview.accountName ?: stringResource(R.string.modern_source_signed_in)
                    else if (modern.authenticated) modern.accountName ?: stringResource(R.string.modern_source_signed_in)
                    else stringResource(if (modern.accountState == "anonymous") R.string.modern_source_signed_out else R.string.modern_source_account_unknown), title = true)
                "status" -> ModernAccountText(requireNotNull(statusText), Modifier.padding(16.dp).testTag("modern-source-status"), error = preview == null && modern.failure != null)
                "refresh" -> TsuyomiButton(stringResource(R.string.modern_source_status_refresh), onClick = { owner.beginExplicitNativeRead(); scope.launch { modern.checkAccount(recoveryOwnerId = entry.id) } }, enabled = !modern.working)
                "verification" -> TsuyomiButton(stringResource(cookieRecoveryLabel(owner)), onClick = { owner.navigateToModernReadVerification("account") }, enabled = !modern.working)
                "favorites" -> TsuyomiButton(stringResource(R.string.title_remote_library), onClick = owner::navigateToRemoteLibrary)
                "history" -> TsuyomiButton(stringResource(R.string.modern_source_history), onClick = { nav.navigate(Routes.SourceHistory) })
                "write-status" -> ModernAccountText(stringResource(R.string.modern_source_write_status), title = true)
                "add-status" -> ModernAccountText(modern.favoriteWriteUnavailableReason(requireNotNull(packageInfo), true)?.let { favoriteWriteUnavailableMessage(it) }
                    ?: stringResource(R.string.modern_source_write_add_allowed))
                "remove-status" -> ModernAccountText(modern.favoriteWriteUnavailableReason(requireNotNull(packageInfo), false)?.let { favoriteWriteUnavailableMessage(it) }
                    ?: stringResource(R.string.modern_source_write_remove_confirmation))
            }
        }
        Scaffold(topBar = { TsuyomiTopBar(stringResource(R.string.modern_source_account), onNavigateUp = { nav.navigateUp() }) }) { padding ->
            if (LocalDisplayEnvironment.current.effectiveProfile == DisplayProfile.EINK) {
                TsuyomiMeasuredPager(itemCount = accountItems.size, itemKey = { accountItems[it] }, itemContent = accountContent,
                    modifier = Modifier.fillMaxSize().padding(padding).padding(16.dp), verticalSpacing = 8.dp)
            } else {
                Column(Modifier.fillMaxSize().padding(padding).verticalScroll(rememberScrollState()).padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    repeat(accountItems.size) { accountContent(it) }
                }
            }
        }
    }
    appDestination(Routes.SourceHistory) { entry ->
        if (owner.installer.activePackage?.let { !owner.installer.isSourceEnabled(it.manifest.sourceId.value) } == true) {
            Scaffold(topBar = { TsuyomiTopBar(stringResource(R.string.modern_source_history), onNavigateUp = { nav.navigateUp() }) }) { padding ->
                Box(Modifier.padding(padding)) { SourceDisabledState(nav) }
            }
            return@appDestination
        }
        val scope = rememberCoroutineScope()
        val modern = owner.flow.modern
        ModernReadRecoveryLifetime(owner, entry)
        val historyFailure = modern.failure ?: modern.historySnapshotUnavailableReason
        val historyImportResult = modern.historyImportResult
        LaunchedEffect(owner.credentialGeneration) {
            if (owner.requiresExplicitNativeRead(owner.installer.activePackage)) return@LaunchedEffect
            owner.installer.activePackage?.let { packageInfo ->
                if (owner.flow.open(packageInfo) !in setOf(SourceSessionOpenResult.UNAVAILABLE, SourceSessionOpenResult.SUPERSEDED)) modern.pullHistory(recoveryOwnerId = entry.id)
            }
        }
        val preview = owner.cookieReadPreviewDisplay(entry.id)
        val previewPackage = owner.installer.activePackage
        if (preview != null && previewPackage != null) {
            CookieReadPreviewList(preview, stringResource(R.string.modern_source_history), nav,
                onReadAgain = { owner.navigateToCookieReadPreviewOrLogin() },
                onOpen = { book -> scope.launch { openModernBook(owner, nav, book, previewPackage) } })
            return@appDestination
        }
        Scaffold(topBar = { TsuyomiTopBar(stringResource(R.string.modern_source_history), onNavigateUp = { nav.navigateUp() },
            actions = listOf(TsuyomiTopBarAction(TsuyomiIcons.Refresh, stringResource(R.string.modern_source_refresh), { owner.beginExplicitNativeRead(); scope.launch { modern.pullHistory(recoveryOwnerId = entry.id) } }))) }) { padding ->
            Column(Modifier.fillMaxSize().padding(padding)) {
                val receipt = historyImportResult?.let {
                    stringResource(R.string.modern_source_imported_count, it.importedCount, it.preservedCount, it.notListedCount)
                }
                val observed = modern.historyObservedAt?.let { stringResource(R.string.modern_source_observed_at, formatModernLocalTimestamp(it)) }
                if (modern.history.isEmpty()) {
                    ModernSourceStatus(modern, historyFailure, receipt)
                    CookieMetadataRecovery(owner)
                    observed?.let { Text(it, Modifier.padding(16.dp)) }
                } else {
                    // Reuse the sync line instead of inserting a banner above the user's tap target.
                    val status = when {
                        modern.working -> stringResource(R.string.modern_source_loading)
                        historyFailure != null -> modernFailureMessage(historyFailure)
                        else -> receipt ?: observed.orEmpty()
                    }
                    val style = MaterialTheme.typography.bodyMedium
                    val height = with(LocalDensity.current) { style.lineHeight.toDp() * 2 }
                    Text(status, Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp)
                        .height(height).verticalScroll(key(status) { rememberScrollState() })
                        .semantics { liveRegion = LiveRegionMode.Polite }.testTag("modern-source-status"),
                        style = style, color = if (historyFailure != null && !modern.working) MaterialTheme.colorScheme.error
                            else MaterialTheme.colorScheme.onSurface)
                }
                TsuyomiButton(stringResource(R.string.modern_source_import_missing), onClick = { scope.launch {
                    modern.importHistory(onCommittedLocalChange = owner::notifyLibraryChanged)
                } }, enabled = modern.history.isNotEmpty() && !modern.working)
                if (modern.history.isEmpty()) ModernSourceState(modern, { owner.beginExplicitNativeRead(); scope.launch { modern.pullHistory(recoveryOwnerId = entry.id) } }, { owner.navigateToModernReadVerification("history") }, historyFailure)
                else LazyColumn(Modifier.weight(1f).testTag("source-history-v1")) {
                    items(modern.history, key = { remoteLibrarySelectionId(it.summary) }) { item ->
                        TsuyomiNavigationCard(title = item.summary.title, supportingText = item.chapter.title, onClick = {
                            scope.launch { owner.installer.activePackage?.let { openModernBook(owner, nav, item.summary, it) } }
                        })
                        val outcomeText = when (historyImportResult?.outcomes?.get(item.summary.identity)) {
                            HistoryImportOutcome.IMPORTED -> stringResource(if (historyImportResult?.adoptedBook == item.summary.identity)
                                R.string.modern_source_adopted else R.string.modern_source_history_imported)
                            HistoryImportOutcome.PRESERVED -> stringResource(R.string.modern_source_history_preserved)
                            HistoryImportOutcome.NOT_LISTED -> stringResource(R.string.modern_source_history_not_listed)
                            null -> null
                        }
                        // Retiring a receipt during refresh must not move the next book under a tap.
                        val outcomeStyle = MaterialTheme.typography.bodyMedium
                        Box(Modifier.fillMaxWidth().padding(horizontal = 16.dp)
                            .height(with(LocalDensity.current) { outcomeStyle.lineHeight.toDp() * 2 })) {
                            if (outcomeText != null) Text(outcomeText,
                                Modifier.verticalScroll(key(outcomeText) { rememberScrollState() }),
                                style = outcomeStyle, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                        TsuyomiButton(stringResource(R.string.modern_source_adopt_chapter), onClick = { scope.launch {
                            modern.importHistory(
                                adopt = item.summary.identity,
                                onCommittedLocalChange = owner::notifyLibraryChanged,
                                confirmIfNotStrictlyLater = true,
                            )
                        } }, enabled = !modern.working, style = TsuyomiButtonStyle.TEXT)
                    }
                }
                if (modern.history.isNotEmpty()) CookieMetadataRecovery(owner)
            }
        }
        modern.pendingHistoryAdoptConfirmation?.let { item ->
            TsuyomiDialog(title = stringResource(R.string.modern_source_adopt_chapter),
                onDismissRequest = modern::dismissPendingHistoryAdoptConfirmation,
                confirmLabel = stringResource(R.string.modern_source_adopt),
                onConfirm = {
                    modern.dismissPendingHistoryAdoptConfirmation()
                    scope.launch {
                        modern.importHistory(
                            adopt = item.summary.identity,
                            onCommittedLocalChange = owner::notifyLibraryChanged,
                            confirmIfNotStrictlyLater = false,
                        )
                    }
                },
                dismissLabel = stringResource(R.string.modern_source_cancel),
                text = stringResource(R.string.modern_source_adopt_scope, item.chapter.title))
        }
    }
}

@Composable
internal fun ModernReadRecoveryLifetime(owner: SourceRouteOwner, entry: NavBackStackEntry) {
    val modern = owner.flow.modern
    DisposableEffect(owner, entry) {
        onDispose { if (!owner.hasNativeReadVerificationFrom(entry.id)) modern.clearReadVerificationForOwner(entry.id) }
    }
}

@Composable
internal fun ModernSourceMirror(owner: SourceRouteOwner, nav: NavHostController, packageInfo: VerifiedHxpPackage, entry: NavBackStackEntry, handoverGeneration: String?) {
    val scope = rememberCoroutineScope()
    val modern = owner.flow.modern
    val pullDisabled = mirrorDisabledReason(owner, packageInfo.manifest.sourceId.value)
    ModernReadRecoveryLifetime(owner, entry)
    val readVerification = modern.readVerification("favorites", entry.id)
    LaunchedEffect(packageInfo, readVerification, pullDisabled) {
        if (pullDisabled == null && readVerification != null && !modern.verificationNavigationBlocked) owner.autoRenewNativeRead(packageInfo, readVerification,
            { modern.readVerification("favorites", entry.id) === readVerification }, modern::clearReadVerification, entry.id)
    }
    val foreground = nav.isCurrentSourceEntry(entry)
    val renewalPending = rememberSourceEntryRenewal(owner, entry, packageInfo, foreground) {
        // Only the bound list retry may resume a pull. The fallback is a Room-only restore.
        modern.restoreFavorites()
    }
    var selection by remember(packageInfo.packageSha256, owner.credentialGeneration, handoverGeneration, modern.authorityGeneration) { mutableStateOf(emptySet<String>()) }
    var removeBook by remember(packageInfo.packageSha256, owner.credentialGeneration, handoverGeneration, modern.authorityGeneration) { mutableStateOf<SourceBookSummary?>(null) }
    var removeLease by remember(packageInfo.packageSha256, owner.credentialGeneration, handoverGeneration, modern.authorityGeneration) {
        mutableStateOf<org.tsuyomi.source.extensionmanager.SourceFavoriteWriteLease?>(null)
    }
    val credential = owner.credentialGeneration
    LaunchedEffect(entry, packageInfo, credential, handoverGeneration, foreground, pullDisabled) {
        fun current() = nav.currentBackStackEntry === entry && owner.credentialGeneration == credential
        if (!foreground || renewalPending || !current()) return@LaunchedEffect
        if (owner.flow.open(packageInfo) !in setOf(SourceSessionOpenResult.UNAVAILABLE, SourceSessionOpenResult.SUPERSEDED) && current()) {
            modern.restoreFavorites()
            if (!current()) return@LaunchedEffect
            val hasRetainedCache = modern.favorites.isNotEmpty() || modern.favoritesKnownEmpty || modern.favoritesObservedAt != null
            if (hasRetainedCache && pullDisabled == null && handoverGeneration != null &&
                !owner.requiresExplicitNativeRead(packageInfo) &&
                modern.shouldAutoRefreshFavorites(packageInfo) && current() &&
                SourceGatewayFactory.ownerGeneration(owner.flow.applicationContext, packageInfo) == handoverGeneration
            ) {
                val before = modern.localPublicationGeneration
                modern.pullFavorites(recoveryOwnerId = entry.id, manual = false) { nav.currentBackStackEntry === entry }
                if (modern.localPublicationGeneration != before && modern.canNotifyLocalPublication(packageInfo.manifest.sourceId.value)) {
                    owner.notifyLibraryChanged()
                }
            }
        }
    }
    val bound = owner.flow.operationPackage?.let {
        it.manifest.sourceId == packageInfo.manifest.sourceId && it.packageSha256 == packageInfo.packageSha256 &&
            it.effectiveGrantFingerprint == packageInfo.effectiveGrantFingerprint
    } == true
    val books = if (bound) modern.favorites else emptyList()
    fun mounted() = bound && books === modern.favorites
    val selected = if (selection.isEmpty()) selection else remember(books, selection) { selection.retainedMirrorIds(books) }
    if (selected !== selection) SideEffect { selection = selected }
    val confirmation = removeBook?.takeIf { it in books }
    if (removeBook != null && confirmation == null) SideEffect { removeBook = null; removeLease = null }
    val preview = owner.cookieReadPreviewDisplay(entry.id)?.takeIf { pullDisabled == null }
    if (preview != null && books.isEmpty()) {
        CookieReadPreviewList(preview, stringResource(R.string.title_remote_library), nav,
            onReadAgain = { owner.navigateToCookieReadPreviewOrLogin() },
            onOpen = { book -> scope.launch(Dispatchers.Main.immediate) {
                if (owner.cookieReadPreviewDisplay(entry.id) == preview) owner.openFavoriteDetail(packageInfo, book, entry)
            } }, onKeep = { book -> owner.keepFavoritePreviewBook(entry.id, preview, book) })
        return
    }
    val metadataChanged = if (bound) modern.favoriteMetadataChanged else emptySet()
    val artwork = remember(packageInfo, owner.credentialGeneration, handoverGeneration, owner.flow.mediaRetirement) { FavoriteMirrorArtwork() }
    var statusNotice by remember(packageInfo, owner.credentialGeneration, handoverGeneration) { mutableStateOf<String?>(null) }
    val deviceOnline = modern.isOnlineCheck()
    val canRefreshBooks = bound && owner.installer.isSourceEnabled(packageInfo.manifest.sourceId.value)
    val resources = LocalResources.current
    val favoriteFailure = pullDisabled ?: modern.failure?.takeIf { bound && modern.ownsReadFailure("favorites", entry.id) }
    val state = when {
        handoverGeneration == null -> RemoteLibraryViewState.VERIFICATION_REQUIRED
        books.isEmpty() && favoriteFailure in setOf("login-required", "session-expired") -> RemoteLibraryViewState.LOGIN_REQUIRED
        books.isEmpty() && favoriteFailure == "verification-required" -> RemoteLibraryViewState.VERIFICATION_REQUIRED
        modern.isReadingFavorites(entry.id) && books.isEmpty() -> RemoteLibraryViewState.LOADING
        favoriteFailure != null && books.isEmpty() -> RemoteLibraryViewState.ERROR
        books.isNotEmpty() -> RemoteLibraryViewState.CONTENT
        bound && modern.favoritesKnownEmpty -> RemoteLibraryViewState.EMPTY
        else -> RemoteLibraryViewState.IDLE
    }
    BackHandler(enabled = foreground && selected.isNotEmpty()) {
        selection = emptySet()
    }
    RemoteLibraryScreen(sourceId = packageInfo.manifest.sourceId.value, sourceName = packageInfo.manifest.displayName,
        books = books, selectedIds = selected, state = state,
        message = if (modern.isReadingFavorites(entry.id)) stringResource(R.string.modern_source_loading)
            else statusNotice ?: preview?.let { stringResource(R.string.cookie_favorite_preview_retained) }
            ?: favoriteFailure?.let { modernFailureMessage(it) }
            ?: if (!deviceOnline && books.isNotEmpty()) stringResource(R.string.source_mirror_offline_cache_notice)
            else modern.favoritesObservedAt?.takeIf { bound }?.let { stringResource(R.string.modern_source_observed_at, formatModernLocalTimestamp(it)) },
        refreshFailure = favoriteFailure != null && books.isNotEmpty(),
        failureRecovery = if (bound && pullDisabled == null && modern.ownsFavoriteCookieRecovery(entry.id)) {
            { CookieMetadataRecovery(owner) }
        } else null,
        onNavigateUp = { nav.navigateUp() }, onRefresh = if (!bound || pullDisabled != null || modern.working) null else ({ scope.launch(Dispatchers.Main.immediate) {
            if (nav.currentBackStackEntry !== entry || !owner.flow.controlledBrowserOwner(packageInfo)()) return@launch
            statusNotice = null
            owner.beginExplicitNativeRead()
            val before = modern.localPublicationGeneration
            modern.pullFavorites(recoveryOwnerId = entry.id) { nav.currentBackStackEntry === entry }
            if (modern.localPublicationGeneration != before && modern.canNotifyLocalPublication(packageInfo.manifest.sourceId.value)) owner.notifyLibraryChanged()
        } }),
        onToggleSelection = { book ->
            val id = remoteLibrarySelectionId(book)
            selection = if (id in selection) selection - id else selection + id
        },
        onClearSelection = { selection = emptySet() }, onRequestCopy = if (!modern.canCopyFavoriteShelf()) null else ({ scope.launch(Dispatchers.Main.immediate) {
            if (nav.currentBackStackEntry !== entry || !mounted() || selection != selected) return@launch
            val payload = books.mapNotNullTo(linkedSetOf()) { book ->
                book.identity.takeIf { selected.isEmpty() || remoteLibrarySelectionId(book) in selected }
            }
            if (payload.isEmpty() || selected.isNotEmpty() && payload.size != selected.size) return@launch
            val before = modern.localPublicationGeneration
            modern.copyFavorites(payload) {
                if (selection !== selected) throw org.tsuyomi.source.extensionmanager.SourceProjectionException(SourceFailureCodeV1.CANCELLED)
            }
            if (selection === selected) selection = emptySet()
            if (modern.localPublicationGeneration != before && modern.canNotifyLocalPublication(packageInfo.manifest.sourceId.value)) owner.notifyLibraryChanged()
        } }), onOpenVerification = {
            if (handoverGeneration == null) owner.navigateToVerificationFor(packageInfo)
            else owner.navigateToModernReadVerification("favorites", packageInfo)
        },
        onOpenBook = { book -> scope.launch(Dispatchers.Main.immediate) {
            if (!mounted()) return@launch
            if (owner.openFavoriteDetail(packageInfo, book, entry) && book.identity in metadataChanged)
                modern.acknowledgeFavoriteMetadata(book.identity)
        } },
        metadataChangedBooks = metadataChanged,
        onCheckUpdates = if (!canRefreshBooks || handoverGeneration == null) null else ({
            val app = owner.flow.applicationContext as TsuyomiApplication
            app.updateScheduler.enqueueManual(packageInfo.manifest.sourceId.value)
            statusNotice = resources.getString(R.string.source_mirror_updates_enqueued, packageInfo.manifest.displayName)
        }),
        coverState = { book -> artwork.coverState(owner.flow, book, packageInfo, nav, entry,
            foreground = foreground, resolveMissing = canRefreshBooks && !modern.working && deviceOnline,
            mounted = ::mounted) },
        websiteRemovalAvailable = modern.favoritesCompleteForDisplay && modern.favoriteWriteUnavailableReason(packageInfo, false) == null,
        unresolvedBookOperations = modern.unresolvedFavoriteOperations,
        removeConfirmationBook = confirmation?.takeIf { modern.favoritesCompleteForDisplay },
        onRequestRemoveBook = { book ->
            if (!mounted() || !modern.favoritesCompleteForDisplay || selection.singleOrNull() != remoteLibrarySelectionId(book)) return@RemoteLibraryScreen
            val options = owner.installer.sourcePolicies[book.identity.sourceId]
            removeLease = options?.let { modern.captureFavoriteAction(packageInfo, book, false, it) }
            removeBook = book.takeIf { removeLease != null }
        },
        onDismissRemoveConfirmation = { removeBook = null; removeLease = null },
        onConfirmRemove = { book ->
            val lease = removeLease
            removeBook = null; removeLease = null
            if (lease != null) scope.launch {
                fun current() = nav.currentBackStackEntry === entry && mounted() && modern.favoritesCompleteForDisplay
                if (!current()) return@launch
                val before = modern.localPublicationGeneration
                val result = modern.setFavorite(book, false, lease, ::current)
                if (modern.localPublicationGeneration != before && modern.canNotifyLocalPublication(book.identity.sourceId)) {
                    if (result == RemoteMutationUiResult.Confirmed) selection = selection - remoteLibrarySelectionId(book)
                    owner.notifyLibraryChanged()
                }
            }
        },
    )
}

@Composable
private fun CookieReadPreviewList(preview: CookieReadPreviewResult,
    title: String, nav: NavHostController, onReadAgain: () -> Unit, onOpen: (SourceBookSummary) -> Unit,
    onKeep: (suspend (SourceBookSummary) -> Boolean)? = null) {
    val scope = rememberCoroutineScope()
    var keepResults by remember(preview) { mutableStateOf(emptyMap<String, Boolean>()) }
    Scaffold(topBar = { TsuyomiTopBar(title, onNavigateUp = { nav.navigateUp() }, actions = listOf(
        TsuyomiTopBarAction(TsuyomiIcons.Refresh, stringResource(R.string.cookie_read_preview), onReadAgain))) }) { padding ->
        val eInk = LocalDisplayEnvironment.current.effectiveProfile == DisplayProfile.EINK
        val headerNotice = stringResource(if (preview.allRows) R.string.cookie_read_preview_only else R.string.cookie_read_preview_partial)
        if (eInk) {
            val totalItems = 1 + maxOf(1, preview.books.size)
            TsuyomiMeasuredPager(
                itemCount = totalItems,
                itemKey = { idx ->
                    when {
                        idx == 0 -> "preview-header"
                        preview.books.isEmpty() -> "preview-empty"
                        else -> "preview:${remoteLibrarySelectionId(preview.books[idx - 1])}"
                    }
                },
                modifier = Modifier.fillMaxSize().padding(padding),
                itemContent = { idx ->
                    when {
                        idx == 0 -> TsuyomiMeasuredTextPager(headerNotice, fillViewport = false, alwaysShowPageControls = false)
                        preview.books.isEmpty() -> TsuyomiMeasuredTextPager(stringResource(R.string.cookie_read_preview_no_rows), fillViewport = false, alwaysShowPageControls = false)
                        else -> {
                            val book = preview.books[idx - 1]
                            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                TsuyomiNavigationCard(title = book.title, supportingText = book.author, onClick = { onOpen(book) })
                                if (onKeep != null) {
                                    val key = remoteLibrarySelectionId(book)
                                    val kept = keepResults[key]
                                    TsuyomiButton(
                                        text = stringResource(if (kept == true) R.string.cookie_preview_book_kept else R.string.cookie_preview_keep_book),
                                        style = TsuyomiButtonStyle.TEXT,
                                        enabled = kept != true,
                                        onClick = { scope.launch { keepResults = keepResults + (key to onKeep(book)) } },
                                    )
                                    if (kept == false) ModernAccountText(stringResource(R.string.cookie_preview_keep_failed))
                                }
                            }
                        }
                    }
                },
            )
        } else {
            LazyColumn(Modifier.fillMaxSize().padding(padding), contentPadding = PaddingValues(16.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp)) {
                item { ModernAccountText(headerNotice) }
                if (preview.books.isEmpty()) item { ModernAccountText(stringResource(R.string.cookie_read_preview_no_rows)) }
                items(preview.books, key = ::remoteLibrarySelectionId) { book ->
                    TsuyomiNavigationCard(title = book.title, supportingText = book.author, onClick = { onOpen(book) })
                    if (onKeep != null) {
                        val key = remoteLibrarySelectionId(book)
                        val kept = keepResults[key]
                        TsuyomiButton(
                            text = stringResource(if (kept == true) R.string.cookie_preview_book_kept else R.string.cookie_preview_keep_book),
                            style = TsuyomiButtonStyle.TEXT,
                            enabled = kept != true,
                            onClick = { scope.launch { keepResults = keepResults + (key to onKeep(book)) } },
                        )
                        if (kept == false) ModernAccountText(stringResource(R.string.cookie_preview_keep_failed))
                    }
                }
            }
        }
    }
}

internal fun cookieRecoveryLabel(owner: SourceRouteOwner): Int = when {
    owner.cookieReadPreviewAvailable() -> R.string.cookie_read_preview
    owner.flow.modern.cookieMetadataRequiredPackage != null && !owner.flow.modern.cookieMetadataProviderUnsupported -> R.string.cookie_metadata_complete
    else -> R.string.title_verification
}

/** Returns whether Detail was actually opened for [book]. */
private suspend fun openModernBook(owner: SourceRouteOwner, nav: NavHostController, book: SourceBookSummary, packageInfo: VerifiedHxpPackage): Boolean {
    val origin = nav.currentBackStackEntry ?: return false
    return owner.openHomeBook(packageInfo, book, origin)
}

@Composable
private fun ModernSourceState(modern: ModernSourceController, retry: () -> Unit, login: () -> Unit, failureCode: String? = modern.failure) {
    val metadata = modern.cookieMetadataRequiredPackage != null
    val authentication = metadata || failureCode in setOf("login-required", "session-expired", "verification-required")
    StateView(kind = if (modern.working) TsuyomiStateKind.LOADING else if (failureCode != null) TsuyomiStateKind.ERROR else TsuyomiStateKind.EMPTY,
        title = stringResource(if (modern.working) R.string.modern_source_loading else if (failureCode != null) R.string.modern_source_error_title else R.string.modern_source_empty),
        message = if (modern.working) stringResource(R.string.modern_source_first_load_hint) else failureCode?.let { modernFailureMessage(it) },
        actionLabel = if (modern.working) null else stringResource(if (metadata) R.string.cookie_metadata_complete else if (authentication) R.string.title_verification else R.string.modern_source_refresh),
        onAction = if (authentication) login else retry, modifier = Modifier.fillMaxSize())
}

@Composable
private fun CookieMetadataRecovery(owner: SourceRouteOwner) {
    if (owner.flow.modern.cookieMetadataRequiredPackage != null) {
        TsuyomiButton(stringResource(cookieRecoveryLabel(owner)), onClick = {
            if (owner.flow.modern.cookieMetadataProviderUnsupported) owner.navigateToCookieReadPreviewOrLogin()
            else owner.navigateToCookieMetadataCompletion()
        },
            enabled = !owner.flow.modern.working, modifier = Modifier.padding(horizontal = 20.dp, vertical = 8.dp))
    }
}

@Composable
private fun ModernSourceStatus(modern: ModernSourceController, failureCode: String? = modern.failure, receipt: String? = modern.receipt) {
    val text = when { modern.working -> stringResource(R.string.modern_source_loading)
        failureCode != null -> modernFailureMessage(failureCode)
        else -> receipt }
    text?.let { Text(it, Modifier.padding(16.dp).testTag("modern-source-status"), style = MaterialTheme.typography.bodyMedium,
        color = if (failureCode != null) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurface) }
}

/** Only the closed native enum is admitted; unknown strings never become diagnostics. */
private fun modernNetworkFailure(code: String): HostNetworkError? {
    val prefix = "network:"
    if (!code.startsWith(prefix)) return null
    return HostNetworkError.entries.firstOrNull { error ->
        code.length == prefix.length + error.name.length &&
            code.regionMatches(prefix.length, error.name, 0, error.name.length)
    }
}

private fun modernNetworkFailureMessageResource(error: HostNetworkError): Int = when (error) {
    HostNetworkError.DISALLOWED_ORIGIN -> R.string.modern_source_network_target_blocked
    HostNetworkError.CANCELLED -> R.string.modern_source_cancelled
    HostNetworkError.TIMEOUT -> R.string.modern_source_timeout
    else -> R.string.modern_source_failed
}

@Composable
internal fun modernFailureMessage(code: String): String {
    val networkFailure = modernNetworkFailure(code)
    val message = stringResource(if (networkFailure != null) modernNetworkFailureMessageResource(networkFailure) else when (code) {
        "source-disabled" -> R.string.source_disabled_reason
        "favorites-pull-disabled" -> R.string.source_favorites_pull_disabled_reason
        "cookie-metadata-required" -> R.string.cookie_metadata_required
        "cookie-metadata-provider-unsupported" -> R.string.cookie_metadata_provider_unsupported
        "account-unconfirmed" -> R.string.modern_source_account_unknown
        "login-required" -> R.string.modern_source_login_required
        "session-expired", "source-reverification-required" -> R.string.modern_source_login_failure
        "verification-required" -> R.string.modern_source_verification_failure
        "cancelled" -> R.string.modern_source_cancelled
        "incomplete", "capped", "cursor-expired", "incomplete-page", "page-limit" -> R.string.modern_source_incomplete
        "access-denied", "method-rejected" -> R.string.modern_source_denied
        "rate-limited" -> R.string.modern_source_rate_limit
        "server-unavailable", "maintenance" -> R.string.modern_source_unavailable
        "unsupported", "upgrade-required" -> R.string.modern_source_upgrade
        else -> R.string.modern_source_failed
    })
    return message
}

private val MODERN_LOCAL_TIMESTAMP_FORMATTER =
    java.time.format.DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm", java.util.Locale.CHINA)

private fun formatModernLocalTimestamp(instant: java.time.Instant): String =
    instant.atZone(java.time.ZoneId.systemDefault()).format(MODERN_LOCAL_TIMESTAMP_FORMATTER)

@Composable
internal fun favoriteWriteUnavailableMessage(code: String): String = stringResource(favoriteWriteUnavailableMessageResource(code))

internal fun favoriteWriteUnavailableMessageResource(code: String): Int {
    val networkFailure = modernNetworkFailure(code)
    if (networkFailure != null) return modernNetworkFailureMessageResource(networkFailure)
    return when (code) {
        "source-disabled" -> R.string.source_disabled_reason
        "favorites-pull-disabled" -> R.string.source_favorites_pull_disabled_reason
        "cookie-metadata-required" -> R.string.cookie_metadata_required
        "cookie-metadata-provider-unsupported" -> R.string.cookie_metadata_provider_unsupported
        "favorite-signed-package-required" -> R.string.modern_source_write_signed_required
        "favorite-add-policy-unverified" -> R.string.modern_source_write_add_policy_missing
        "favorite-remove-policy-unverified" -> R.string.modern_source_write_remove_policy_missing
        "account-unconfirmed" -> R.string.modern_source_account_unknown
        "login-required" -> R.string.modern_source_login_required
        "session-expired", "source-reverification-required" -> R.string.modern_source_login_failure
        "favorite-account-identity-missing" -> R.string.modern_source_write_account_missing
        "favorite-owner-retired", "cancelled" -> R.string.modern_source_write_owner_retired
        "source-not-installed" -> R.string.remote_destination_source_missing
        "source-changed" -> R.string.modern_source_write_owner_retired
        "source-identity-mismatch" -> R.string.remote_destination_source_mismatch
        "unsupported", "upgrade-required" -> R.string.modern_source_upgrade
        "favorite-grant-unavailable" -> R.string.modern_source_write_grant_missing
        else -> R.string.modern_source_failed
    }
}

@Composable
private fun ModernAccountText(text: String, modifier: Modifier = Modifier, title: Boolean = false, error: Boolean = false) {
    val style = if (title) MaterialTheme.typography.titleMedium else MaterialTheme.typography.bodyMedium
    val color = if (error) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurface
    if (LocalDisplayEnvironment.current.effectiveProfile == DisplayProfile.EINK)
        TsuyomiMeasuredTextPager(text, modifier, style = style, color = color, fillViewport = false, alwaysShowPageControls = false)
    else Text(text, modifier, style = style, color = color)
}

