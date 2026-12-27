/*
 * SPDX-FileCopyrightText: 2026 Tsuyomi Contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package org.tsuyomi.android

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import java.io.Closeable
import java.util.LinkedHashMap
import org.tsuyomi.core.ui.components.TsuyomiChromePosition
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import org.tsuyomi.feature.browse.SourceHomeFailure
import org.tsuyomi.feature.browse.SourceHomeGridGeometry
import org.tsuyomi.feature.browse.SourceHomePageViewState
import org.tsuyomi.feature.browse.SourceHomeViewState
import org.tsuyomi.shared.sourcecontract.SourceHomeFilter
import org.tsuyomi.shared.sourcecontract.SourceHomeFeature
import org.tsuyomi.shared.sourcecontract.SourceHomePage
import org.tsuyomi.shared.sourcecontract.SourceException

internal class SourceHomeController(
    private val retryVisibleCovers: () -> Unit = {},
    private val canReplayMediaPurpose: () -> Boolean = { false },
    private val replayMediaPurpose: (suspend (Map<String, String>, () -> Boolean) -> Result<SourceHomePage>)? = null,
) : Closeable {
    internal data class CacheEntry(
        val queryKey: String,
        val selectedFilters: Map<String, String>,
        val page: SourceHomePage? = null,
        val cursorPages: List<SourceHomePage> = emptyList(),
        val cursorIndex: Int = 0,
        val pageIsCurrent: Boolean = true,
        val pageEpoch: Long = 0L,
        val missingMediaPurpose: Boolean = false,
        val mediaPurposeReplayAttempted: Boolean = false,
        val mediaPurposeReplayAllowed: Boolean = true,
        val mediaPurposeReplayFilters: Map<String, String>? = null,
        val replacing: Boolean = false,
        val appending: Boolean = false,
        val replacementFailure: SourceHomeFailure? = null,
        val appendFailure: SourceHomeFailure? = null,
        val firstVisibleItemIndex: Int = 0,
        val firstVisibleItemScrollOffset: Int = 0,
        val gridGeometry: SourceHomeGridGeometry? = null,
    )

    internal class ParkedHome internal constructor(
        internal val sourceId: String,
        internal val revision: String?,
        internal val entries: Map<String, CacheEntry>,
        internal val queries: Map<String, String>,
        internal val committedKey: String,
        internal val returnKey: String?,
        internal val featureTitle: String?,
        internal val menuPosition: TsuyomiChromePosition,
    ) {
        // Cursor snapshots retain even the duplicate books omitted by the merged display.
        val cost = entries.size + entries.values.sumOf { entry ->
            if (!entry.pageIsCurrent) 0 else entry.cursorPages.sumOf { page ->
                1 + page.sections.sumOf { it.items.size }
            }
        }
    }

    private data class CachedMediaPurpose(
        val requestedFilters: Map<String, String>,
        val allowReplay: Boolean,
    )

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val cache = LinkedHashMap<String, CacheEntry>(MAX_CACHED_QUERIES, 0.75f, true)
    private val cachedPagesMissingMediaPurpose = java.util.WeakHashMap<SourceHomePage, CachedMediaPurpose>()
    private val lastQueryByPrimary = linkedMapOf<String, String>()
    private val appendJobs = mutableMapOf<String, Job>()
    private var replacementJob: Job? = null
    private var packageRevision: String? = null
    private var sourceIdentity: String? = null
    private var generation = 0L
    private var visit = 0L
    private var committedKey: String? = null
    private var nextPageEpoch = 0L
    private var title = ""
    private var primaryFilter: SourceHomeFilter? = null
    private var activePrimary = DEFAULT_PRIMARY
    private var activeQueryKey: String? = null
    private var featureReturnQueryKey: String? = null
    private var featureTitle: String? = null
    private var menuPosition = TsuyomiChromePosition()

    var state: SourceHomeViewState by mutableStateOf(SourceHomeViewState.Idle)
        private set

    val activePage: SourceHomePage?
        get() = (state as? SourceHomeViewState.Content)?.activePage

    val selectedFilters: Map<String, String>
        get() = activeEntry()?.selectedFilters.orEmpty()

    internal val activePageMissingMediaPurpose: Boolean
        get() = activeEntry()?.missingMediaPurpose == true

    /** Called before reset. A pending filter's borrowed page is not a successful query. */
    internal fun parkHome(): ParkedHome? {
        val source = sourceIdentity ?: return null
        if (state !is SourceHomeViewState.Content) return null
        val committed = committedKey ?: return null
        val entries = linkedMapOf<String, CacheEntry>()
        val queries = mutableMapOf<String, String>()
        cache.forEach { (key, entry) ->
            val current = entry.pageIsCurrent && entry.page != null
            // Verified feature renewal can leave a return selection without a page.
            if (current || key == featureReturnQueryKey) {
                entries[key] = if (entry.replacing || entry.appending) {
                    entry.copy(replacing = false, appending = false)
                } else entry
                if (current) queries[primaryValue(entry.selectedFilters)] = key
            }
        }
        val settled = entries[committed]?.takeIf { it.pageIsCurrent && it.page != null } ?: return null
        lastQueryByPrimary.forEach { (primary, key) -> if (key in entries) queries[primary] = key }
        // Keep an explicit retry against the committed display, not a second set of seed pages.
        val failed = activeEntry()?.takeIf { !it.pageIsCurrent && it.replacementFailure != null && it.page != null }
        val selected = if (failed == null) settled else failed.copy(
            page = settled.page,
            cursorPages = settled.cursorPages,
            cursorIndex = settled.cursorIndex,
            missingMediaPurpose = settled.missingMediaPurpose,
        ).also { entries[it.queryKey] = it }
        queries[primaryValue(settled.selectedFilters)] = selected.queryKey
        val back = featureReturnQueryKey?.takeIf { it != selected.queryKey && it in entries }
        return ParkedHome(source, packageRevision, entries, queries, committed, back,
            featureTitle.takeIf { back != null }, menuPosition.snapshot())
    }

    /** The caller has revalidated the session and bound its archive and cache partition. */
    fun restoreHome(saved: ParkedHome) {
        if (sourceIdentity != saved.sourceId || packageRevision != saved.revision || state !is SourceHomeViewState.Idle) return
        cache.putAll(saved.entries)
        lastQueryByPrimary.putAll(saved.queries)
        val committed = saved.entries.getValue(saved.committedKey)
        val page = requireNotNull(committed.page)
        title = page.title
        primaryFilter = page.filters.firstOrNull()
        committedKey = committed.queryKey
        activePrimary = primaryValue(committed.selectedFilters)
        activeQueryKey = lastQueryByPrimary.getValue(activePrimary)
        featureReturnQueryKey = saved.returnKey
        featureTitle = saved.featureTitle
        menuPosition = saved.menuPosition
        publish()
    }

    internal fun markCachedMediaPurposeMissing(
        page: SourceHomePage,
        requestedFilters: Map<String, String>,
        allowReplay: Boolean = true,
    ) {
        cachedPagesMissingMediaPurpose[page] = CachedMediaPurpose(requestedFilters, allowReplay)
    }

    internal fun markMediaPurposeVerified(page: SourceHomePage) {
        cachedPagesMissingMediaPurpose.remove(page)
    }

    /** One cache-first reparse per retained query; failure never discards the displayed page. */
    internal fun replayMissingMediaPurpose() {
        val replay = replayMediaPurpose ?: return
        val entry = activeEntry() ?: return
        val requestedFilters = entry.mediaPurposeReplayFilters ?: return
        if (!entry.missingMediaPurpose || entry.mediaPurposeReplayAttempted ||
            !entry.mediaPurposeReplayAllowed || !entry.pageIsCurrent || entry.replacing || entry.appending || !canReplayMediaPurpose()) return
        val requestGeneration = generation + 1L
        startReplacement(entry.selectedFilters, activePrimary, force = true, initial = false,
            mediaPurposeReplay = true, load = { _, _ ->
                // The displayed query is normalized; repair the exact alias that supplied it too.
                replay(requestedFilters) {
                    generation == requestGeneration && activeQueryKey == entry.queryKey
                }
            })
    }

    internal class AdoptedCoverPage(
        val selectedFilters: Map<String, String>,
        val cursor: String?,
        val page: SourceHomePage,
        val isCurrent: () -> Boolean,
    )

    fun adoptCover(summary: org.tsuyomi.shared.sourcecontract.SourceBookSummary): List<AdoptedCoverPage> {
        if (summary.coverUrl == null || summary.identity.sourceId != sourceIdentity) return emptyList()
        fun upgrade(page: SourceHomePage?): SourceHomePage? {
            if (page == null || page.sections.none { section -> section.items.any {
                    it.identity == summary.identity && (it.coverUrl != summary.coverUrl || it.coverPurpose != summary.coverPurpose)
                } }) return page
            return page.copy(sections = page.sections.map { section ->
                section.copy(items = section.items.map { item ->
                    if (item.identity == summary.identity) item.copy(coverUrl = summary.coverUrl, coverPurpose = summary.coverPurpose) else item
                })
            })
        }
        val adopted = ArrayList<AdoptedCoverPage>()
        cache.entries.forEach { entry ->
            val previous = entry.value
            val updated = previous.copy(page = upgrade(previous.page), cursorPages = previous.cursorPages.map { requireNotNull(upgrade(it)) })
            entry.setValue(updated)
            updated.cursorPages.forEachIndexed { index, page ->
                if (page !== previous.cursorPages[index]) {
                    val key = entry.key
                    val epoch = updated.pageEpoch
                    val owner = visit
                    adopted += AdoptedCoverPage(updated.selectedFilters,
                        if (index == 0) null else updated.cursorPages[index - 1].nextCursor, page) {
                        visit == owner && cache[key]?.let { current ->
                            current.pageEpoch == epoch && current.cursorPages.getOrNull(index) === page
                        } == true
                    }
                }
            }
        }
        if (state is SourceHomeViewState.Content) publish()
        return adopted
    }
    fun acceptVerifiedPage(page: SourceHomePage) {
        generation += 1L
        replacementJob?.cancel()
        replacementJob = null
        acceptReplacement(queryKey(selectedFilters), page, isActiveRequest = true)
    }

    /** Keeps the explicitly admitted page, never pages from the previous credential partition. */
    fun retainVerifiedPageAfterSessionRenewal() {
        val verified = activeEntry()?.takeIf { it.page != null && it.pageIsCurrent } ?: return invalidateSession()
        visit += 1L
        val returnEntry = featureReturnQueryKey?.let(cache::get)?.copy(
            page = null,
            cursorPages = emptyList(),
            cursorIndex = 0,
            replacing = false,
            appending = false,
            replacementFailure = null,
            appendFailure = null,
            missingMediaPurpose = false,
            mediaPurposeReplayAttempted = false,
        )
        generation += 1L
        replacementJob?.cancel()
        replacementJob = null
        val appends = appendJobs.values.toList()
        appendJobs.clear()
        appends.forEach(Job::cancel)
        cache.clear()
        lastQueryByPrimary.clear()
        returnEntry?.let { cache[it.queryKey] = it }
        cache[verified.queryKey] = verified.copy(replacing = false, appending = false)
        lastQueryByPrimary[activePrimary] = verified.queryKey
        publish()
    }

    fun rejectVerifiedPage(failure: SourceHomeFailure) {
        generation += 1L
        replacementJob?.cancel()
        replacementJob = null
        state = SourceHomeViewState.Failure(failure.code, failure.safeCode)
    }

    fun ensureInitial(
        sourceId: String,
        revision: String?,
        load: suspend (Map<String, String>, String?) -> Result<SourceHomePage>,
    ) {
        bindSource(sourceId, revision)
        if (state !is SourceHomeViewState.Idle) return
        state = SourceHomeViewState.Loading
        startReplacement(
            requestedFilters = emptyMap(),
            primary = DEFAULT_PRIMARY,
            force = true,
            initial = true,
            load = load,
        )
    }

    fun selectPrimary(
        value: String,
        load: suspend (Map<String, String>, String?) -> Result<SourceHomePage>,
    ) {
        val filter = primaryFilter ?: return
        if (filter.options.none { it.value == value }) return
        if (value == activePrimary && activeEntry()?.replacing == true) return
        activePrimary = value
        val cachedKey = lastQueryByPrimary[value]
        val cached = cachedKey?.let(cache::get)
        if (cached?.page != null && cached.pageIsCurrent) {
            activeQueryKey = cachedKey
            cache[cachedKey] = cached.copy(replacing = false, replacementFailure = null)
            publish()
            return
        }
        startReplacement(
            requestedFilters = cached?.selectedFilters ?: mapOf(filter.id to value),
            primary = value,
            force = false,
            initial = false,
            load = load,
        )
    }

    fun selectFilters(
        filters: Map<String, String>,
        load: suspend (Map<String, String>, String?) -> Result<SourceHomePage>,
    ) {
        val primary = primaryValue(filters)
        val key = queryKey(filters)
        val cached = cache[key]
        activePrimary = primary
        if (cached?.page != null && cached.pageIsCurrent) {
            activeQueryKey = key
            lastQueryByPrimary[primary] = key
            cache[key] = cached.copy(replacing = false, replacementFailure = null)
            publish()
            return
        }
        startReplacement(filters, primary, force = false, initial = false, load = load)
    }
    fun openFeature(
        feature: SourceHomeFeature,
        load: suspend (Map<String, String>, String?) -> Result<SourceHomePage>,
    ) {
        val current = activeEntry() ?: return
        if (featureReturnQueryKey != null) return
        if (current.page?.features?.none { it == feature } != false) return
        featureReturnQueryKey = current.queryKey
        featureTitle = feature.title
        startReplacement(
            requestedFilters = feature.selectedFilters,
            primary = activePrimary,
            force = false,
            initial = false,
            load = load,
        )
    }

    fun navigateBackFromFeature(load: suspend (Map<String, String>, String?) -> Result<SourceHomePage>): Boolean {
        val returnKey = featureReturnQueryKey ?: return false
        val returnEntry = cache[returnKey] ?: return false
        generation += 1L
        replacementJob?.cancel()
        replacementJob = null
        featureReturnQueryKey = null
        featureTitle = null
        activePrimary = primaryValue(returnEntry.selectedFilters)
        activeQueryKey = returnKey
        lastQueryByPrimary[activePrimary] = returnKey
        title = returnEntry.page?.title ?: title
        primaryFilter = returnEntry.page?.filters?.firstOrNull() ?: primaryFilter
        if (returnEntry.page == null || !returnEntry.pageIsCurrent) {
            startReplacement(returnEntry.selectedFilters, activePrimary, force = true, initial = true, load = load)
        } else {
            publish()
        }
        return true
    }


    fun refresh(load: suspend (Map<String, String>, String?) -> Result<SourceHomePage>) {
        retryVisibleCovers()
        val entry = activeEntry() ?: return
        startReplacement(
            requestedFilters = entry.selectedFilters,
            primary = activePrimary,
            force = true,
            initial = entry.page == null && primaryFilter == null,
            load = load,
        )
    }

    fun retryReplacement(load: suspend (Map<String, String>, String?) -> Result<SourceHomePage>) {
        retryVisibleCovers()
        val entry = activeEntry()
        if (entry == null) {
            if (sourceIdentity != null) {
                startReplacement(emptyMap(), DEFAULT_PRIMARY, force = true, initial = true, load = load)
            }
        } else {
            startReplacement(
                requestedFilters = entry.selectedFilters,
                primary = activePrimary,
                force = true,
                initial = entry.page == null && primaryFilter == null,
                load = load,
            )
        }
    }

    fun useOfflineCache(load: suspend (Map<String, String>, String?) -> Result<SourceHomePage>) {
        val entry = activeEntry()
        startReplacement(
            requestedFilters = entry?.selectedFilters.orEmpty(),
            primary = activePrimary,
            force = true,
            initial = entry?.page == null && primaryFilter == null,
            load = load,
        )
    }

    fun nextCursorPage(load: suspend (Map<String, String>, String?) -> Result<SourceHomePage>) {
        val key = activeQueryKey ?: return
        val entry = cache[key] ?: return
        if (entry.replacing || entry.appending || !entry.pageIsCurrent) return
        if (entry.cursorIndex + 1 < entry.cursorPages.size) {
            selectCursorPage(key, entry, entry.cursorIndex + 1)
            publish()
        } else {
            append(load, moveToNextCursorPage = true)
        }
    }

    fun previousCursorPage() {
        val key = activeQueryKey ?: return
        val entry = cache[key] ?: return
        if (entry.replacing || entry.appending || entry.cursorIndex == 0) return
        selectCursorPage(key, entry, entry.cursorIndex - 1)
        publish()
    }

    fun restoreCursorPageFromScrollPosition() {
        val key = activeQueryKey ?: return
        val entry = cache[key] ?: return
        val page = entry.page ?: return
        var index = entry.firstVisibleItemIndex
        var anchor: org.tsuyomi.shared.model.BookIdentity.Remote? = null
        for (section in page.sections) {
            if (index <= section.items.size) {
                anchor = section.items.getOrNull((index - 1).coerceAtLeast(0))?.identity
                break
            }
            index -= section.items.size + 1
        }
        anchor ?: return
        val cursorIndex = entry.cursorPages.indexOfFirst { snapshot ->
            snapshot.sections.any { section -> section.items.any { it.identity == anchor } }
        }
        if (cursorIndex >= 0 && cursorIndex != entry.cursorIndex) {
            cache[key] = entry.copy(cursorIndex = cursorIndex)
            publish()
        }
    }

    private fun selectCursorPage(key: String, entry: CacheEntry, cursorIndex: Int) {
        val anchor = entry.cursorPages[cursorIndex].sections.firstOrNull { it.items.isNotEmpty() }
            ?.items?.firstOrNull()?.identity
        var mergedIndex = 0
        for (section in entry.page?.sections.orEmpty()) {
            val bookIndex = section.items.indexOfFirst { it.identity == anchor }
            if (bookIndex >= 0) {
                mergedIndex += bookIndex + 1
                break
            }
            mergedIndex += section.items.size + 1
        }
        cache[key] = entry.copy(
            cursorIndex = cursorIndex,
            firstVisibleItemIndex = if (anchor == null) 0 else mergedIndex,
            firstVisibleItemScrollOffset = 0,
        )
    }

    fun append(load: suspend (Map<String, String>, String?) -> Result<SourceHomePage>) =
        append(load, moveToNextCursorPage = false)

    private fun append(
        load: suspend (Map<String, String>, String?) -> Result<SourceHomePage>,
        moveToNextCursorPage: Boolean,
    ) {
        val key = activeQueryKey ?: return
        val entry = cache[key] ?: return
        val page = entry.page ?: return
        val cursor = page.nextCursor ?: return
        if (!entry.pageIsCurrent || entry.replacing || page.complete || entry.appending || appendJobs[key]?.isActive == true) return
        cache[key] = entry.copy(appending = true, appendFailure = null)
        publish()
        val job = scope.launch(start = CoroutineStart.LAZY) {
            try {
                val result = try {
                    load(entry.selectedFilters, cursor)
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (error: Throwable) {
                    Result.failure(error)
                }
                if (appendJobs[key] !== coroutineContext[Job]) return@launch
                val current = cache[key] ?: return@launch
                if (current.pageEpoch != entry.pageEpoch) return@launch
                cache[key] = result.fold(
                    onSuccess = { incoming ->
                        val incomingMediaPurpose = cachedPagesMissingMediaPurpose.remove(incoming)
                        val merged = mergeHomePages(current.page ?: page, incoming)
                        val anchor = current.relocateIn(merged)
                        current.copy(
                            page = merged,
                            firstVisibleItemIndex = anchor ?: current.firstVisibleItemIndex,
                            firstVisibleItemScrollOffset = if (anchor != null) current.firstVisibleItemScrollOffset else 0,
                            cursorPages = current.cursorPages + incoming,
                            cursorIndex = if (moveToNextCursorPage) current.cursorPages.size else current.cursorIndex,
                            appending = false,
                            appendFailure = null,
                            selectedFilters = normalizedEntrySelection(incoming, current.selectedFilters),
                            missingMediaPurpose = current.missingMediaPurpose || incomingMediaPurpose != null,
                            mediaPurposeReplayAllowed = current.mediaPurposeReplayAllowed && incomingMediaPurpose?.allowReplay != false,
                            // Keep the first-page alias; cursor metadata is repaired at its own load.
                            mediaPurposeReplayFilters = current.mediaPurposeReplayFilters,
                        )
                    },
                    onFailure = { error ->
                        current.copy(appending = false, appendFailure = error.toHomeFailure())
                    },
                )
                if (moveToNextCursorPage && result.isSuccess) {
                    cache[key]?.let { updated -> selectCursorPage(key, updated, updated.cursorIndex) }
                }
                if (activeQueryKey == key) publish()
            } finally {
                if (appendJobs[key] === coroutineContext[Job]) {
                    appendJobs.remove(key)
                    val current = cache[key]
                    if (current != null && current.pageEpoch == entry.pageEpoch && current.appending) {
                        cache[key] = current.copy(appending = false)
                        if (activeQueryKey == key) publish()
                    }
                }
            }
        }
        appendJobs[key] = job
        job.start()
    }

    // A hidden tab has no grid observing its keys. Resolve the old item against both immutable
    // pages once at publication, not on every pixel of scrolling. Headings occupy one slot each.
    private fun CacheEntry.relocateIn(next: SourceHomePage): Int? {
        val previous = page ?: return null
        var index = firstVisibleItemIndex
        for (section in previous.sections) {
            if (index <= section.items.size) {
                var start = 0
                for (target in next.sections) {
                    if (target.id == section.id) {
                        if (index == 0) return start
                        val book = section.items[index - 1].identity
                        val position = target.items.indexOfFirst { it.identity == book }
                        return if (position < 0) null else start + 1 + position
                    }
                    start += target.items.size + 1
                }
                return null
            }
            index -= section.items.size + 1
        }
        val feature = previous.features.getOrNull(index) ?: return null
        val position = next.features.indexOfFirst { it.id == feature.id }
        return if (position < 0) null else next.sections.sumOf { it.items.size + 1 } + position
    }

    fun updateScrollPosition(
        primary: String, queryKey: String, index: Int, offset: Int, geometry: SourceHomeGridGeometry? = null,
    ) {
        val key = lastQueryByPrimary[primary] ?: return
        if ((state as? SourceHomeViewState.Content)?.pages?.get(primary)?.queryKey != queryKey) return
        val entry = cache[key] ?: return
        if (entry.firstVisibleItemIndex == index && entry.firstVisibleItemScrollOffset == offset && entry.gridGeometry == geometry) return
        cache[key] = entry.copy(
            firstVisibleItemIndex = index.coerceAtLeast(0),
            firstVisibleItemScrollOffset = offset.coerceAtLeast(0),
            gridGeometry = geometry,
        )
    }
    /**
     * Binds this bounded in-memory page cache to one trusted source archive. A new package may
     * change source parsing and content semantics, so it is a real cache boundary even when the
     * source ID is unchanged.
     */
    fun bindSource(sourceId: String, revision: String?) {
        if (sourceIdentity == sourceId && packageRevision == revision) {
            if (state is SourceHomeViewState.Content) publish()
            return
        }
        reset()
        sourceIdentity = sourceId
        packageRevision = revision
    }

    /** Discards credential-bound pages while retaining the selected archive identity. */
    fun invalidateSession() {
        visit += 1L
        committedKey = null
        generation += 1L
        replacementJob?.cancel()
        replacementJob = null
        val appends = appendJobs.values.toList()
        appendJobs.clear()
        appends.forEach(Job::cancel)
        cache.clear()
        cachedPagesMissingMediaPurpose.clear()
        lastQueryByPrimary.clear()
        title = ""
        primaryFilter = null
        activePrimary = DEFAULT_PRIMARY
        activeQueryKey = null
        featureReturnQueryKey = null
        featureTitle = null
        menuPosition = TsuyomiChromePosition()
        state = SourceHomeViewState.Idle
    }

    fun reset() {
        invalidateSession()
        sourceIdentity = null
        packageRevision = null
    }

    private fun startReplacement(
        requestedFilters: Map<String, String>,
        primary: String,
        force: Boolean,
        initial: Boolean,
        load: suspend (Map<String, String>, String?) -> Result<SourceHomePage>,
        mediaPurposeReplay: Boolean = false,
    ) {
        val key = queryKey(requestedFilters)
        val cached = cache[key]
        if (!force && cached?.page != null && cached.pageIsCurrent) {
            activePrimary = primary
            activeQueryKey = key
            lastQueryByPrimary[primary] = key
            publish()
            return
        }

        val previousKey = activeQueryKey
        val previous = previousKey?.let(cache::get)
        val seed = previous?.takeIf { primaryValue(it.selectedFilters) == primary }
        val preserveScroll = force && previousKey == key
        appendJobs.remove(key)?.cancel()
        generation += 1L
        val requestGeneration = generation
        val requestEntry = CacheEntry(
            queryKey = key,
            selectedFilters = requestedFilters,
            page = seed?.page,
            cursorPages = seed?.cursorPages.orEmpty(),
            cursorIndex = seed?.cursorIndex ?: 0,
            pageIsCurrent = seed?.let { it.pageIsCurrent && it.queryKey == key } == true,
            pageEpoch = ++nextPageEpoch,
            missingMediaPurpose = seed?.missingMediaPurpose == true,
            mediaPurposeReplayAttempted = mediaPurposeReplay || seed?.let { it.queryKey == key && it.mediaPurposeReplayAttempted } == true,
            mediaPurposeReplayAllowed = seed?.takeIf { it.queryKey == key }?.mediaPurposeReplayAllowed != false,
            mediaPurposeReplayFilters = seed?.takeIf { it.queryKey == key }?.mediaPurposeReplayFilters,
            replacing = true,
            firstVisibleItemIndex = if (preserveScroll) seed?.firstVisibleItemIndex ?: 0 else 0,
            firstVisibleItemScrollOffset = if (preserveScroll) seed?.firstVisibleItemScrollOffset ?: 0 else 0,
            gridGeometry = if (preserveScroll) seed?.gridGeometry else null,
        )
        activePrimary = primary
        activeQueryKey = key
        lastQueryByPrimary[primary] = key
        cache[key] = requestEntry
        trimCache()
        if (!initial || primaryFilter != null) publish() else state = SourceHomeViewState.Loading

        replacementJob?.cancel()
        replacementJob = scope.launch(start = CoroutineStart.LAZY) {
            val result = try {
                load(requestedFilters, null)
            } catch (cancelled: CancellationException) {
                if (mediaPurposeReplay && generation == requestGeneration) {
                    cache[key]?.let { cache[key] = it.copy(replacing = false) }
                    publish()
                }
                throw cancelled
            } catch (error: Throwable) {
                Result.failure(error)
            }
            result.fold(
                onSuccess = { incoming ->
                    if (generation != requestGeneration) return@fold
                    acceptReplacement(key, incoming)
                },
                onFailure = { error ->
                    if (generation != requestGeneration) return@fold
                    rejectReplacement(key, error.toHomeFailure(), initial)
                },
            )
        }
        replacementJob?.start()
    }

    private fun acceptReplacement(
        requestKey: String,
        incoming: SourceHomePage,
        isActiveRequest: Boolean = activeQueryKey == requestKey,
    ) {
        val incomingPrimaryFilter = incoming.filters.firstOrNull()
        val existing = cache[requestKey]
        val cachedMediaPurpose = cachedPagesMissingMediaPurpose.remove(incoming)
        val knownCovers = cache.values.asSequence().filterNot { it.missingMediaPurpose }
            .flatMap { (it.cursorPages + listOfNotNull(it.page)).asSequence() }
            .flatMap { it.sections.asSequence() }.flatMap { it.items.asSequence() }
            .filter { it.coverUrl != null }.associateBy { it.identity }
        val enriched = if (knownCovers.isEmpty()) incoming else incoming.copy(sections = incoming.sections.map { section ->
            section.copy(items = section.items.map { summary ->
                val known = knownCovers[summary.identity]
                if (summary.coverUrl == null && known != null) summary.copy(coverUrl = known.coverUrl, coverPurpose = known.coverPurpose) else summary
            })
        })
        val normalizedSelection = normalizedEntrySelection(incoming, existing?.selectedFilters.orEmpty())
        val normalizedPrimary = incomingPrimaryFilter
            ?.let { filter -> normalizedSelection[filter.id] }
            ?: DEFAULT_PRIMARY
        val normalizedKey = queryKey(normalizedSelection)
        appendJobs.remove(requestKey)?.cancel()
        if (!isActiveRequest && normalizedKey == activeQueryKey) {
            cache.remove(requestKey)
            publish()
            return
        }
        if (normalizedKey != requestKey) appendJobs.remove(normalizedKey)?.cancel()
        if (normalizedKey != requestKey) cache.remove(requestKey)
        if (isActiveRequest) {
            title = incoming.title
            if (featureReturnQueryKey != null) featureTitle = incoming.title
            primaryFilter = incomingPrimaryFilter
            activePrimary = normalizedPrimary
            activeQueryKey = normalizedKey
        }
        val anchor = existing?.relocateIn(enriched)
        cache[normalizedKey] = CacheEntry(
            queryKey = normalizedKey,
            selectedFilters = normalizedSelection,
            page = enriched,
            cursorPages = listOf(enriched),
            pageEpoch = ++nextPageEpoch,
            missingMediaPurpose = cachedMediaPurpose != null,
            mediaPurposeReplayAttempted = existing?.mediaPurposeReplayAttempted == true,
            mediaPurposeReplayAllowed = cachedMediaPurpose?.allowReplay != false,
            mediaPurposeReplayFilters = cachedMediaPurpose?.requestedFilters,
            firstVisibleItemIndex = anchor ?: existing?.firstVisibleItemIndex ?: 0,
            firstVisibleItemScrollOffset = if (anchor != null) existing.firstVisibleItemScrollOffset else 0,
            gridGeometry = existing?.gridGeometry,
        )
        if (isActiveRequest || lastQueryByPrimary[normalizedPrimary] == requestKey) {
            lastQueryByPrimary[normalizedPrimary] = normalizedKey
        }
        trimCache()
        publish()
    }

    private fun rejectReplacement(requestKey: String, failure: SourceHomeFailure, initial: Boolean) {
        val current = cache[requestKey]
        if (current == null || (initial && current.page == null && primaryFilter == null)) {
            cache.remove(requestKey)
            state = SourceHomeViewState.Failure(failure.code, failure.safeCode)
            return
        }
        // Reveal a new failure once. Remounting retained content is not a second failure.
        if (requestKey == activeQueryKey && featureReturnQueryKey == null) menuPosition.reveal()
        cache[requestKey] = current.copy(replacing = false, replacementFailure = failure)
        publish()
    }

    private fun publish() {
        activeEntry()?.takeIf { it.page != null && it.pageIsCurrent }?.let { committedKey = it.queryKey }
        val filter = primaryFilter
        val values = filter?.options?.map { it.value } ?: listOf(DEFAULT_PRIMARY)
        if (activePrimary !in values) activePrimary = values.first()
        val pages = values.associateWith { primary ->
            val key = lastQueryByPrimary[primary]
            val entry = key?.let(cache::get)
            entry?.toViewState() ?: SourceHomePageViewState(
                queryKey = viewportKey(queryKey(filter?.let { mapOf(it.id to primary) }.orEmpty())),
                selectedFilters = filter?.let { mapOf(it.id to primary) }.orEmpty(),
            )
        }
        state = SourceHomeViewState.Content(
            title = featureTitle ?: title,
            primaryFilter = filter,
            selectedPrimary = activePrimary,
            pages = pages,
            featureOpen = featureReturnQueryKey != null,
            menuPosition = menuPosition,
        )
        replayMissingMediaPurpose()
    }

    // Scrolling updates only the query cache, not observable state on every pixel. A remounted
    // destination must synchronously see that latest anchor, before its first layout or openHome.
    fun presentationState(): SourceHomeViewState {
        val current = state as? SourceHomeViewState.Content ?: return state
        val visible = current.activePageState ?: return current
        val entry = activeEntry() ?: return current
        if (visible.queryKey != viewportKey(entry.queryKey) ||
            visible.firstVisibleItemIndex == entry.firstVisibleItemIndex &&
            visible.firstVisibleItemScrollOffset == entry.firstVisibleItemScrollOffset && visible.gridGeometry == entry.gridGeometry
        ) return current
        return current.copy(pages = current.pages + (current.selectedPrimary to entry.toViewState()))
    }

    private fun activeEntry(): CacheEntry? = activeQueryKey?.let(cache::get)
    private fun normalizedEntrySelection(
        incoming: SourceHomePage,
        requested: Map<String, String>,
    ): Map<String, String> {
        val declaredFilterIds = incoming.filters.mapTo(mutableSetOf()) { it.id }
        return incoming.selectedFilters + requested.filterKeys { it !in declaredFilterIds }
    }

    private fun primaryValue(filters: Map<String, String>): String =
        primaryFilter?.let { filters[it.id] } ?: DEFAULT_PRIMARY

    private fun queryKey(filters: Map<String, String>): String = buildString {
        filters.toSortedMap().forEach { (id, value) ->
            append(id)
            append('=')
            append(value)
            append('&')
        }
    }

    private fun trimCache() {
        while (cache.size > MAX_CACHED_QUERIES) {
            val removable = cache.keys.firstOrNull {
                it != activeQueryKey && it != featureReturnQueryKey && it != committedKey
            } ?: break
            cache.remove(removable)
            lastQueryByPrimary.entries.removeAll { it.value == removable }
        }
    }

    // A disposed grid can report a final position even after A -> B -> A.
    private fun viewportKey(key: String) = "$visit:$key"

    private fun CacheEntry.toViewState() = SourceHomePageViewState(
        queryKey = viewportKey(queryKey),
        selectedFilters = selectedFilters,
        page = page,
        cursorPage = cursorPages.getOrNull(cursorIndex),
        cursorPageNumber = cursorIndex + 1,
        cursorPreviousAvailable = cursorIndex > 0,
        cursorNextAvailable = cursorIndex + 1 < cursorPages.size ||
            (pageIsCurrent && page?.nextCursor != null && page.complete == false),
        replacing = replacing,
        appending = appending,
        replacementFailure = replacementFailure,
        appendFailure = appendFailure,
        firstVisibleItemIndex = firstVisibleItemIndex,
        firstVisibleItemScrollOffset = firstVisibleItemScrollOffset,
        gridGeometry = gridGeometry,
    )

    private fun Throwable.toHomeFailure(): SourceHomeFailure {
        val sourceFailure = this as? SourceException
        return SourceHomeFailure(
            code = sourceFailure?.code,
            safeCode = sourceFailure?.diagnostic?.safeCode ?: "source-home-runtime-failure",
        )
    }

    override fun close() {
        scope.cancel()
    }

    private companion object {
        const val DEFAULT_PRIMARY = "__home__"
        const val MAX_CACHED_QUERIES = 12
    }
}

internal fun mergeHomePages(current: SourceHomePage, incoming: SourceHomePage): SourceHomePage {
    val incomingById = incoming.sections.associateBy { it.id }
    val mergedSections = current.sections.map { existing ->
        val next = incomingById[existing.id] ?: return@map existing
        existing.copy(
            title = next.title,
            items = (existing.items + next.items).distinctBy { it.identity },
        )
    } + incoming.sections.filter { next -> current.sections.none { it.id == next.id } }
    return incoming.copy(sections = mergedSections)
}
