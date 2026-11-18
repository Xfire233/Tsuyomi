/*
 * SPDX-FileCopyrightText: 2026 Tsuyomi Contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package org.tsuyomi.android

import androidx.compose.runtime.*
import androidx.lifecycle.SavedStateHandle
import java.io.Closeable
import java.util.UUID
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import org.tsuyomi.feature.search.*
import org.tsuyomi.shared.model.BookIdentity
import org.tsuyomi.shared.sourcecontract.*
import org.tsuyomi.source.extensionmanager.PausedSourceSearch
import org.tsuyomi.source.extensionmanager.VerifiedHxpPackage
import org.tsuyomi.source.extensionmanager.SourceProjectionException
import org.tsuyomi.source.extensionmanager.SourceFailureCodeV1
import org.tsuyomi.core.webview.CapturedVerifiedPage

/** One route owns immutable form/result state and independently leased source clients. */
@Stable
internal class SourceSearchRouteOwner(
    private val provider: SourceSearchSessionProvider,
    private val savedState: SavedStateHandle,
    private val store: SourceSearchStore,
    private val tagUsage: SourceHomeTagUsage,
) : Closeable {
    var uiState by mutableStateOf(SearchUiState(draft = savedState.get<String>(DraftKey)
        ?.let { runCatching { SourceSearchStore.decodeDraft(kotlinx.serialization.json.Json.parseToJsonElement(it) as kotlinx.serialization.json.JsonObject) }.getOrNull() }
        ?: SearchDraft(), layout = savedState[LayoutKey] ?: SearchLayout.LIST))
        private set
    val layout: StateFlow<SearchLayout> = savedState.getStateFlow(LayoutKey, SearchLayout.LIST)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val jobs = GlobalJobs
    private val admissionLock = Any()
    private val publicationMutex = Mutex()
    private val historyMutex = Mutex()
    @Volatile private var revision = 0L
    @Volatile private var closed = false
    private var attempt = 0L
    private var operation: Job? = null
    private var applied: SearchDraft? = null
    private val books = linkedMapOf<BookIdentity.Remote, SourceBookSummary>()
    private val normalizedSizes = hashMapOf<BookIdentity.Remote, Int>()
    private var normalizedBytes = 0
    private val children = linkedMapOf<String, Child>()
    private val attemptFailures = linkedMapOf<String, AttemptFailure>()
    private var initialized = false
    private var initializeJob: Deferred<Unit>? = null
    @Volatile private var terminalPhase: SearchPhase? = null
    private var capMessage = "已达到结果上限，请缩小查询范围"

    private class AttemptFailure(val source: UpdateSource?, var status: SearchSourceStatus)

    private class Child(val source: UpdateSource, val descriptor: SourceSearchDescriptor?, val name: String) {
        @Volatile var client: SourceSearchSession? = null
        var coverCache: SourceCoverCache? = null
        var coverPresenter by mutableStateOf<SourceCoverPresenter?>(null)
        var coverJob: Job? = null
        var cursor: String? = null
        val seenCursors = hashSetOf<String>()
        val admitted = linkedMapOf<BookIdentity.Remote, SourceBookSummary>()
        @Volatile var request: SourceSearchRequest? = null
        var paused: PausedSourceSearch? = null
        var failure: SourceException? = null
        var retryReady = false
        var pending = false
        var exhausted = false
        @Volatile var expired = false
        var offline = false
        var offlineAvailable = false
        var cacheAllowed = true
        var message: String? = null
    }

    suspend fun initialize() {
        if (initialized || closed) return
        initializeJob?.let { it.await(); return }
        val task = scope.async {
            val packages = provider.installed()
            val options = coroutineScope { packages.map { packageInfo -> async {
                jobs.withPermit { descriptorOption(packageInfo) }
            } }.awaitAll() }
            if (closed) return@async
            val saved = withContext(Dispatchers.IO) { store.readHistory() }
            uiState = uiState.copy(sources = options, history = saved)
            restoreApplied()
            initialized = true
            refresh()
        }
        initializeJob = task
        try { task.await() } finally { initializeJob = null }
    }

    private suspend fun restoreApplied() {
        val expected = revision
        val serialized = savedState.get<String>(AppliedDraftKey) ?: return
        val draft = runCatching { SourceSearchStore.decodeDraft(kotlinx.serialization.json.Json.parseToJsonElement(serialized) as kotlinx.serialization.json.JsonObject) }.getOrNull() ?: return
        for (option in uiState.sources.filter { draft.selectedSourceIds?.contains(it.sourceId) != false }) {
            val source = provider.retainedEvidence(option.sourceId) ?: continue
            val items = withContext(Dispatchers.IO) { store.read(SourceSearchStore.cacheKey(draft, source))?.let { provider.decorateSummaries(source, it) } } ?: continue
            val sizes = admissionSizes(items)
            if (!current(expected) || provider.retainedEvidence(option.sourceId)?.lease != source.lease) continue
            if (!current(expected)) return
            if (items.any { it.identity.sourceId != option.sourceId } || !canAdmit(sizes)) continue
            val child = Child(source, option.descriptor, option.name)
            child.expired = true; child.offlineAvailable = true
            child.message = option.unavailableReason ?: "已恢复结果；续页不会恢复，请重新搜索"
            items.forEach { child.admitted[it.identity] = it }
            children[option.sourceId] = child
            admit(items, sizes)
        }
        if (children.isNotEmpty()) applied = draft
    }

    private suspend fun descriptorOption(packageInfo: VerifiedHxpPackage): SearchSourceOption {
        val id = packageInfo.manifest.sourceId.value
        val base = SearchSourceOption(id, packageInfo.manifest.displayName)
        return try {
            val source = provider.evidence(id) ?: return base.copy(unavailableReason = provider.unavailableReason(id) ?: "来源不可用或未受信任")
            if (source.lease.packageSha256 != packageInfo.packageSha256) return base.copy(unavailableReason = "来源已更新，请重新打开搜索")
            val descriptor = provider.open(source) { throw CancellationException("Descriptor cannot request transport") }.use { it.descriptor() }
            if (!provider.isCurrent(source)) base.copy(unavailableReason = "来源已变化，请重新打开搜索")
            else if (descriptor == null) base.copy(unavailableReason = "来源需要升级以支持搜索")
            else base.copy(descriptor = descriptor)
        } catch (cancelled: CancellationException) { throw cancelled }
        catch (_: Throwable) { base.copy(unavailableReason = "来源搜索能力读取失败") }
    }

    suspend fun handle(action: SearchAction) {
        when (action) {
            is SearchAction.EditQuery -> edit(uiState.draft.copy(query = action.value.take(1024),
                authorReference = uiState.draft.authorReference?.takeUnless { it.id == null && it.name != action.value },
                authorBindingInvalid = uiState.draft.authorBindingInvalid ||
                    (uiState.draft.authorReference?.id != null && action.value != uiState.draft.authorReference?.name)))
            is SearchAction.SelectKind -> edit(uiState.draft.copy(kind = action.kind, authorReference = null, authorBindingInvalid = false))
            is SearchAction.ToggleSource -> {
                val selected = uiState.draft.selectedSourceIds ?: uiState.sources.filter { it.unavailableReason == null }.mapTo(linkedSetOf()) { it.sourceId }
                edit(uiState.draft.copy(selectedSourceIds = if (action.sourceId in selected) selected - action.sourceId else selected + action.sourceId))
            }
            is SearchAction.SetCommonFilter -> edit(uiState.draft.copy(commonFilters = uiState.draft.commonFilters + (action.id to action.value)))
            is SearchAction.SetSourceFilter -> edit(uiState.draft.copy(sourceFilters = uiState.draft.sourceFilters +
                (action.sourceId to (uiState.draft.sourceFilters[action.sourceId].orEmpty() + (action.id to action.value)))))
            is SearchAction.RemoveCommonFilter -> edit(uiState.draft.copy(commonFilters = uiState.draft.commonFilters - action.id))
            is SearchAction.RemoveSourceFilter -> edit(uiState.draft.copy(sourceFilters = uiState.draft.sourceFilters +
                (action.sourceId to (uiState.draft.sourceFilters[action.sourceId].orEmpty() - action.id))))
            SearchAction.AuthorNameMode -> edit(uiState.draft.copy(kind = SourceSearchKind.AUTHOR, authorReference = null, authorBindingInvalid = false))
            SearchAction.Submit -> submit(tagSelection = true)
            SearchAction.Research -> applied?.let { retryFailedVisibleCovers(); edit(it); submit(force = true, intent = it) }
            SearchAction.Cancel -> cancel()
            is SearchAction.Retry -> retry(action.sourceId)
            SearchAction.LoadMore -> loadMore()
            is SearchAction.UseOffline -> useOffline(action.sourceId)
            is SearchAction.RestoreHistory -> uiState.history.firstOrNull { it.id == action.id }?.let { edit(it.draft) }
            is SearchAction.DeleteHistory -> saveHistory { entries -> entries.filterNot { it.id == action.id } }
            SearchAction.ClearHistory -> saveHistory { emptyList() }
            is SearchAction.SetLayout -> { savedState[LayoutKey] = action.layout; uiState = uiState.copy(layout = action.layout) }
            is SearchAction.SetSort -> { uiState = uiState.copy(sort = action.sort); refresh() }
            is SearchAction.Verify, is SearchAction.OpenBook -> Unit // Route-owned verification/navigation.
        }
    }

    private fun edit(draft: SearchDraft) {
        uiState = uiState.copy(draft = draft)
        SourceSearchStore.safeDraft(draft)?.let { savedState[DraftKey] = SourceSearchStore.encodeDraft(it).toString() }
            ?: savedState.remove<String>(DraftKey)
        refresh()
    }

    fun enterSource(sourceId: String) = edit(uiState.draft.copy(selectedSourceIds = setOf(sourceId)))

    suspend fun submitAuthor(reference: SourceAuthorReference) {
        edit(SearchDraft(reference.name, SourceSearchKind.AUTHOR, setOf(reference.sourceId), authorReference = reference))
        submit(force = true)
    }

    suspend fun submitTag(identity: BookIdentity.Remote, tag: String) = submitTag(identity.sourceId, tag)

    suspend fun submitTag(sourceId: String, tag: String) {
        edit(SearchDraft(tag, SourceSearchKind.TAG, setOf(sourceId)))
        submit(force = true, tagSelection = true)
    }

    private fun selected(option: SearchSourceOption, draft: SearchDraft): Boolean =
        draft.selectedSourceIds?.contains(option.sourceId) ?: (option.unavailableReason == null)

    private fun exclusion(option: SearchSourceOption, draft: SearchDraft): String? {
        option.unavailableReason?.let { return it }
        val descriptor = option.descriptor ?: return "来源需要升级以支持搜索"
        if (draft.kind !in descriptor.queryKinds) return "来源不支持此查询方式"
        if (draft.authorBindingInvalid) return "需要选择作者查询方式"
        if (draft.kind == SourceSearchKind.AUTHOR) {
            val author = draft.authorReference
            if (author?.id != null && author.sourceId != option.sourceId) return "作者编号仅适用于原来源；可按作者名搜索"
            if (descriptor.authorRequiresId && (author?.id == null || author.sourceId != option.sourceId)) return "此来源需要来源绑定的作者编号"
        }
        val common = draft.commonFilters.filterNot { it.key == "period" && it.value == "all" }
        for ((id, value) in common) {
            val filter = descriptor.filters.firstOrNull { it.id == id && it.scope == SourceSearchFilterScope.COMMON }
                ?: return "来源不支持所选公共条件"
            if (filter.options.none { it.value == value }) return "所选公共条件已失效"
        }
        for ((id, value) in draft.sourceFilters[option.sourceId].orEmpty()) {
            val filter = descriptor.filters.firstOrNull { it.id == id && it.scope == SourceSearchFilterScope.SOURCE }
                ?: return "所选来源条件已失效"
            if (filter.options.none { it.value == value }) return "所选来源条件已失效"
        }
        return null
    }

    private fun invalid(draft: SearchDraft): String? {
        if (draft.query.isBlank()) return "请输入查询内容"
        if (draft.query.codePointCount(0, draft.query.length) > 512 || draft.query.any(Char::isISOControl)) return "查询内容过长或包含无效字符"
        if (draft.authorBindingInvalid) return "需要选择作者查询方式"
        if (draft.kind == SourceSearchKind.BOOK_ID || draft.kind == SourceSearchKind.BOOK_URL) {
            if (draft.selectedSourceIds?.size != 1) return "请选择一个来源以查找编号或链接"
            if (draft.kind == SourceSearchKind.BOOK_URL && SourceSearchStore.safeDraft(draft) == null) return "请使用不含凭据的来源规范书籍链接"
        }
        if (uiState.sources.none { selected(it, draft) && exclusion(it, draft) == null }) return "没有适用来源，请调整来源或条件"
        return null
    }

    private fun normalizedDraft(draft: SearchDraft): SearchDraft {
        val query = draft.query.trim()
        return if (query == draft.query) draft else draft.copy(query = query)
    }

    /** Live child plans retain submission ownership after their worker Job completes; restored pages do not. */
    private fun ownsAppliedSubmission(draft: SearchDraft): Boolean = applied == draft &&
        (operation?.isActive == true || children.values.any { !it.expired })

    suspend fun submit(force: Boolean = false, intent: SearchDraft? = null, tagSelection: Boolean = false) {
        initialize()
        uiState = uiState.copy(sources = uiState.sources.map { option ->
            when {
                !provider.sourceEnabled(option.sourceId) -> option.copy(unavailableReason = "来源已停用，请在已安装来源中启用")
                option.unavailableReason == "来源已停用，请在已安装来源中启用" ->
                    provider.installed().firstOrNull { it.manifest.sourceId.value == option.sourceId }?.let { descriptorOption(it) } ?: option
                else -> option
            }
        })
        val draft = normalizedDraft(intent ?: uiState.draft)
        invalid(draft)?.let { reason ->
            uiState = uiState.copy(submitDisabledReason = reason, statusMessage = reason,
                phase = if (books.isEmpty() && uiState.sources.none { selected(it, draft) && exclusion(it, draft) == null }) SearchPhase.ZERO_ELIGIBLE else uiState.phase)
            return
        }
        if (!force && ownsAppliedSubmission(draft)) return
        val previousBooks = books.toMap()
        val previousSizes = normalizedSizes.toMap()
        val previousBytes = normalizedBytes
        val previousApplied = applied
        val previousChildren = children.toMap()
        retire()
        val expected = revision
        applied = draft
        terminalPhase = null
        capMessage = "已达到结果上限，请缩小查询范围"
        attemptFailures.clear()
        clearResults()
        val candidates = uiState.sources.filter { selected(it, draft) && exclusion(it, draft) == null }
        if (tagSelection && draft.kind == SourceSearchKind.TAG) {
            candidates.forEach { tagUsage.recordSelection(it.sourceId, draft.query) }
        }
        uiState = uiState.copy(phase = SearchPhase.WORKING, items = emptyList(), statuses = emptyList(), statusMessage = null)
        operation = currentCoroutineContext()[Job]
        safeHistory(draft)
        if (!current(expected)) return
        SourceSearchStore.safeDraft(draft)?.let { savedState[AppliedDraftKey] = SourceSearchStore.encodeDraft(it).toString() }
        try {
            coroutineScope { candidates.map { option -> launch {
                val source = provider.evidence(option.sourceId)
                jobs.withPermit {
                    if (!current(expected)) return@withPermit
                    if (source == null) {
                        val reason = "来源已不可用，请重新搜索"
                        attemptFailures[option.sourceId] = AttemptFailure(null,
                            SearchSourceStatus(option.sourceId, option.name, message = reason, failureReason = reason))
                        refresh()
                        return@withPermit
                    }
                    val child = Child(source, requireNotNull(option.descriptor), option.name)
                    children[option.sourceId] = child
                    val key = SourceSearchStore.cacheKey(draft, source)
                    child.offlineAvailable = withContext(Dispatchers.IO) { store.read(key) != null }
                    if (!current(expected)) return@withPermit
                    execute(child, expected, cursor = null)
                }
            } }.joinAll() }
            if (current(expected) && children.isNotEmpty() && children.values.all { it.failure?.code == SourceErrorCode.INVALID_SEARCH_INPUT }) {
                children.values.forEach { child ->
                    val reason = failureMessage(requireNotNull(child.failure))
                    attemptFailures[child.source.lease.sourceId] = AttemptFailure(child.source,
                        SearchSourceStatus(child.source.lease.sourceId, child.name, message = reason, failureReason = reason))
                }
                books.clear(); books.putAll(previousBooks)
                normalizedSizes.clear(); normalizedSizes.putAll(previousSizes); normalizedBytes = previousBytes
                applied = previousApplied
                children.values.forEach { it.client?.close() }
                children.clear(); children.putAll(previousChildren)
                children.values.forEach { it.expired = true; it.pending = false; it.message = "保留上次结果；修改无效的编号或链接后重新搜索" }
                previousApplied?.let { savedState[AppliedDraftKey] = SourceSearchStore.encodeDraft(it).toString() }
                    ?: savedState.remove<String>(AppliedDraftKey)
                uiState = uiState.copy(statusMessage = "编号或链接格式无效，请修改查询；上次结果已保留")
                terminalPhase = if (previousBooks.isEmpty()) SearchPhase.FAILED else SearchPhase.EXPIRED
            }
        } finally {
            if (current(expected)) { operation = null; refresh() }
        }
    }

    private fun compiled(child: Child, draft: SearchDraft): Map<String, String> = buildMap {
        requireNotNull(child.descriptor).filters.forEach { filter -> put(filter.id, filter.defaultValue) }
        putAll(draft.commonFilters.filterNot { it.key == "period" && it.value == "all" })
        putAll(draft.sourceFilters[child.source.lease.sourceId].orEmpty())
    }

    private suspend fun execute(child: Child, expected: Long, cursor: String?, resume: PausedSourceSearch? = null, snapshot: CapturedVerifiedPage? = null) {
        if (!current(expected) || child.pending || child.expired || terminalPhase == SearchPhase.CAPPED) return
        val draft = applied ?: return
        val request = if (resume != null) resume.request else SourceSearchRequest(
            sourceId = child.source.lease.sourceId, requestId = "q${expected}-p${++attempt}", kind = draft.kind,
            value = draft.query, authorId = draft.authorReference?.takeIf { it.sourceId == child.source.lease.sourceId }?.id,
            filters = compiled(child, draft), cursor = cursor,
        )
        child.request = request
        if (resume != null) child.cacheAllowed = false
        child.pending = true
        child.failure = null
        child.retryReady = false
        child.paused = null
        refresh()
        try {
            if (!valid(child, expected)) return
            if (child.client == null) {
                val opened = provider.open(child.source) { admitted ->
                    if (!current(expected) || terminalPhase == SearchPhase.CAPPED || child.request?.requestId != admitted.requestId || admitted.sourceId != child.source.lease.sourceId) {
                        throw CancellationException("Search page attempt retired")
                    }
                }
                if (!current(expected) || children[child.source.lease.sourceId] !== child || child.expired) {
                    opened.close()
                    return
                }
                child.client = opened
            }
            if (!valid(child, expected)) return
            val page = withContext(Dispatchers.IO) {
                if (resume == null) requireNotNull(child.client).page(request)
                else requireNotNull(child.client).resume(resume, requireNotNull(snapshot))
            }
            if (!valid(child, expected) || child.request !== request) return
            require(page.sourceId == request.sourceId && page.requestId == request.requestId)
            require(page.items.all { it.identity.sourceId == request.sourceId })
            require(page.items.size <= 100 && page.items.map { it.identity }.distinct().size == page.items.size)
            publicationMutex.withLock {
            if (!valid(child, expected) || child.request !== request || terminalPhase == SearchPhase.CAPPED) return@withLock
            val sizes = admissionSizes(page.items)
            if (!valid(child, expected) || child.request !== request) return@withLock
            if (!canAdmit(sizes)) {
                terminalPhase = SearchPhase.CAPPED
                child.cursor = null
                child.message = "已达到结果上限，请缩小查询范围"
                return@withLock
            }
            // Captured authentication and every later page in its lineage remain memory-only.
            // Browser completion can persist a new credential authority only after this callback.
            if (child.cacheAllowed) {
                val sourceItems = LinkedHashMap(child.admitted).apply { page.items.forEach { put(it.identity, it) } }
                val key = SourceSearchStore.cacheKey(draft, child.source)
                withContext(Dispatchers.IO) {
                    store.write(key, sourceItems.values.toList()) { commit ->
                        if (!provider.cacheAuthorityMatches(child.source)) throw CancellationException("Search cache source retired")
                        provider.publishCache(child.source) {
                            if (child.expired) throw CancellationException("Search child retired")
                            synchronized(admissionLock) {
                                if (!current(expected) || child.request !== request) throw CancellationException("Search cache admission retired")
                                commit()
                            }
                        }
                    }
                }
            }
            if (!valid(child, expected) || child.request !== request) return@withLock
            admit(page.items, sizes)
            page.items.forEach { child.admitted[it.identity] = it }
            if (child.cacheAllowed) child.offlineAvailable = true
            child.exhausted = page.nextCursor == null
            val next = page.nextCursor
            if (next != null && (books.size == SourceSearchStore.MaxItems || normalizedBytes + 2 + (books.size - 1).coerceAtLeast(0) == SourceSearchStore.MaxBytes)) {
                terminalPhase = SearchPhase.CAPPED
                child.cursor = null; child.message = capMessage
                child.client?.close(); child.client = null; child.paused = null
            } else if (next != null && (next == request.cursor || next in child.seenCursors)) {
                child.cursor = null; child.expired = true; child.message = "来源返回重复续页，请重新搜索"
                child.client?.close(); child.client = null; child.paused = null
            } else if (next != null && child.seenCursors.size >= MaxContinuationCursors) {
                terminalPhase = SearchPhase.CAPPED
                capMessage = "已达到来源分页上限，请重新搜索"
                child.cursor = null; child.message = capMessage
                child.client?.close(); child.client = null; child.paused = null
            } else {
                next?.let { child.seenCursors.add(it) }
                child.cursor = next
            }
            child.message = if (child.exhausted) "已完成" else child.message
            }
        } catch (cancelled: CancellationException) {
            if (current(expected) && children[child.source.lease.sourceId] === child && child.request === request) expire(child)
            currentCoroutineContext().ensureActive()
        } catch (failure: SourceException) {
            if (!valid(child, expected) || child.request !== request || child.expired) return
            child.failure = failure
            child.paused = child.client?.paused(request.requestId)
            child.message = failureMessage(failure)
            if (failure.code == SourceErrorCode.SEARCH_CURSOR_EXPIRED || failure.code == SourceErrorCode.SEARCH_RECOVERY_EXPIRED) expire(child)
        } catch (failure: SourceProjectionException) {
            if (!valid(child, expected) || child.request !== request || child.expired) return
            val code = when (failure.code) {
                SourceFailureCodeV1.LOGIN_REQUIRED, SourceFailureCodeV1.SESSION_EXPIRED -> SourceErrorCode.SESSION_REQUIRED
                SourceFailureCodeV1.VERIFICATION_REQUIRED -> SourceErrorCode.VERIFICATION_REQUIRED
                SourceFailureCodeV1.RATE_LIMITED -> SourceErrorCode.RATE_LIMITED
                SourceFailureCodeV1.CURSOR_EXPIRED -> SourceErrorCode.SEARCH_CURSOR_EXPIRED
                SourceFailureCodeV1.INVALID_INPUT -> SourceErrorCode.INVALID_SEARCH_INPUT
                SourceFailureCodeV1.UNSUPPORTED, SourceFailureCodeV1.UPGRADE_REQUIRED -> SourceErrorCode.SEARCH_UPGRADE_REQUIRED
                SourceFailureCodeV1.MALFORMED, SourceFailureCodeV1.INCOMPLETE -> SourceErrorCode.MALFORMED_SOURCE_RESPONSE
                SourceFailureCodeV1.EMPTY_CONTENT -> SourceErrorCode.EMPTY_SOURCE_RESPONSE
                SourceFailureCodeV1.CANCELLED -> SourceErrorCode.EXTENSION_CANCELLED
                else -> SourceErrorCode.EXTENSION_RUNTIME_FAILURE
            }
            child.failure = SourceException(code, SourceDiagnostic("aggregate-search-projection", "search-v1-projection", failure.code.wireValue))
            child.message = failureMessage(requireNotNull(child.failure))
            if (code == SourceErrorCode.SEARCH_CURSOR_EXPIRED) expire(child)
        } catch (_: Throwable) {
            if (!valid(child, expected) || child.request !== request || child.expired) return
            child.failure = SourceException(SourceErrorCode.EXTENSION_RUNTIME_FAILURE,
                SourceDiagnostic("aggregate-search-failed", "search", "source-search-failed"))
            child.message = "来源搜索失败"
        } finally {
            if (current(expected) && children[child.source.lease.sourceId] === child && child.request === request) { child.pending = false; refresh() }
        }
    }

    suspend fun loadMore() {
        if (!uiState.canLoadMore || uiState.loadingMore) return
        val expected = revision
        operation = currentCoroutineContext()[Job]
        try { coroutineScope { children.values.filter { it.cursor != null && it.failure == null && !it.expired }.map { child -> launch {
            jobs.withPermit { execute(child, expected, child.cursor) }
        } }.joinAll() } } finally { if (current(expected)) { operation = null; refresh() } }
    }

    suspend fun retry(sourceId: String) {
        val child = children[sourceId] ?: return
        if (!child.expired) {
            child.coverPresenter?.retryFailedVisible()
            ensureCoverRepository(child)
        }
        if (child.pending || child.expired || (child.failure == null && !child.retryReady) || terminalPhase == SearchPhase.CAPPED) return
        val expected = revision
        val failedRequest = child.request
        jobs.withPermit {
            if (child.request === failedRequest && (child.failure != null || child.retryReady))
                execute(child, expected, failedRequest?.cursor)
        }
    }

    suspend fun useOffline(sourceId: String) {
        val child = children[sourceId] ?: return
        if (child.pending || !child.offlineAvailable) return
        val draft = applied ?: return
        val expected = revision
        if (!valid(child, expected)) { refresh(); return }
        val cached = withContext(Dispatchers.IO) { store.read(SourceSearchStore.cacheKey(draft, child.source))?.let { provider.decorateSummaries(child.source, it) } }
        if (!valid(child, expected)) { refresh(); return }
        if (cached == null) { child.offlineAvailable = false; child.message = "此查询的离线缓存已不可用"; refresh(); return }
        require(cached.all { it.identity.sourceId == sourceId })
        val sizes = admissionSizes(cached)
        publicationMutex.withLock {
            if (!valid(child, expected)) { refresh(); return@withLock }
            if (!canAdmit(sizes, sourceId)) { terminalPhase = SearchPhase.CAPPED; refresh(); return@withLock }
            val previous = books.iterator()
            while (previous.hasNext()) {
                val item = previous.next()
                if (item.key.sourceId == sourceId && item.key !in sizes) {
                    previous.remove()
                    normalizedBytes -= normalizedSizes.remove(item.key) ?: 0
                }
            }
            admit(cached, sizes)
            child.admitted.clear(); cached.forEach { child.admitted[it.identity] = it }
            child.cursor = null; child.paused = null; child.failure = null; child.offline = true; child.expired = true
            child.client?.close(); child.client = null
            child.message = "离线结果不含续页，请重新搜索以更新"
            attemptFailures.remove(sourceId)
            refresh()
        }
    }

    fun verification(sourceId: String): SearchVerificationBinding? {
        val child = children[sourceId] ?: return null
        if (child.pending || child.expired || terminalPhase == SearchPhase.CAPPED || child.failure?.code !in setOf(SourceErrorCode.SESSION_REQUIRED, SourceErrorCode.VERIFICATION_REQUIRED) ||
            !child.source.packageInfo.manifest.capabilities.webLogin.enabled) return null
        return SearchVerificationBinding(this, sourceId, child.source.packageInfo, revision, child.request?.requestId ?: return null,
            child.paused)
    }

    suspend fun resume(binding: SearchVerificationBinding, snapshot: CapturedVerifiedPage): VerifiedPageUseResult {
        val child = children[binding.sourceId] ?: return VerifiedPageUseResult(false)
        val paused = child.paused ?: return VerifiedPageUseResult(false)
        if (!bindingCurrent(binding, child) || snapshot.requestUrl != paused.networkRequest.url || !provider.isCurrent(child.source)) {
            expire(child); refresh(); return VerifiedPageUseResult(false)
        }
        jobs.withPermit { execute(child, binding.revision, child.request?.cursor, paused, snapshot) }
        if (!child.expired) child.coverPresenter?.retryFailedVisible()
        return VerifiedPageUseResult(child.failure == null && !child.expired, child.failure?.diagnostic)
    }

    suspend fun credentialsReturned(binding: SearchVerificationBinding) {
        val child = children[binding.sourceId] ?: return
        if (!bindingCurrent(binding, child)) return
        val replacement = provider.evidence(binding.sourceId)
        if (!bindingCurrent(binding, child)) return
        val presenter = child.coverPresenter
        child.coverPresenter = null
        child.client?.close(); child.client = null
        closeCovers(child)
        presenter?.configure(null, null, null, null)
        if (child.paused?.step?.let { it > 0 } == true || replacement == null ||
            replacement.lease.packageSha256 != child.source.lease.packageSha256 ||
            replacement.lease.sourceGeneration != child.source.lease.sourceGeneration || child.request?.cursor != null) {
            expire(child)
            presenter?.close()
        } else {
            val renewed = Child(replacement, child.descriptor, child.name)
            renewed.admitted.putAll(child.admitted)
            renewed.request = child.request
            renewed.retryReady = true
            renewed.message = "登录已返回，请重试此来源"
            renewed.coverPresenter = presenter
            children[binding.sourceId] = renewed
            ensureCoverRepository(renewed)
        }
        refresh()
    }
    suspend fun revalidateLeases() {
        val expected = revision
        uiState = uiState.copy(sources = uiState.sources.map { option ->
            if (!provider.sourceEnabled(option.sourceId)) option.copy(unavailableReason = "来源已停用，请在已安装来源中启用") else option
        })
        for (child in children.values.toList()) {
            if (!valid(child, expected)) { if (!current(expected)) return }
        }
        for (sourceId in attemptFailures.keys.toList()) {
            if (!current(expected)) return
            revalidateAttemptFailure(sourceId, expected)
        }
        refresh()
    }

    private suspend fun revalidateAttemptFailure(sourceId: String, expected: Long) {
        if (!current(expected)) return
        val failure = attemptFailures[sourceId] ?: return
        val stable = failure.source?.let { provider.isCurrent(it) } ?: (provider.evidence(sourceId) == null)
        if (current(expected) && attemptFailures[sourceId] === failure && !stable) attemptFailures.remove(sourceId)
    }


    private fun bindingCurrent(binding: SearchVerificationBinding, child: Child): Boolean =
        binding.owner === this && current(binding.revision) && child.request?.requestId == binding.requestId &&
            child.source.packageInfo.packageSha256 == binding.packageInfo.packageSha256 && binding.paused === child.paused

    private suspend fun valid(child: Child, expected: Long): Boolean {
        if (!current(expected) || children[child.source.lease.sourceId] !== child) return false
        val stable = provider.isCurrent(child.source)
        if (!current(expected) || children[child.source.lease.sourceId] !== child) return false
        if (!stable) {
            val reason = provider.unavailableReason(child.source.lease.sourceId)
            expire(child)
            if (reason != null) child.message = reason
            revalidateAttemptFailure(child.source.lease.sourceId, expected)
        }
        return stable
    }

    fun coverState(book: SourceBookSummary): org.tsuyomi.core.media.api.CoverUiState =
        children[book.identity.sourceId]?.coverPresenter?.state(book)
            ?: org.tsuyomi.core.media.api.CoverUiState.Fallback(org.tsuyomi.core.media.api.FallbackSpec(book.title, book.identity.sourceId))

    private fun retryFailedVisibleCovers() {
        children.values.filterNot { it.expired }.forEach { child ->
            child.coverPresenter?.retryFailedVisible()
            ensureCoverRepository(child)
        }
    }

    fun setCoverVisible(book: SourceBookSummary, visible: Boolean) {
        val child = children[book.identity.sourceId] ?: return
        val presenter = child.coverPresenter ?: if (visible) SourceCoverPresenter().also { child.coverPresenter = it } else return
        presenter.setVisible(book, visible)
        if (visible && book.coverUrl != null) ensureCoverRepository(child)
    }

    private fun ensureCoverRepository(child: Child) {
        val presenter = child.coverPresenter ?: return
        if (child.expired || child.coverCache != null || child.coverJob?.isActive == true) return
        val expected = revision
        child.coverJob = scope.launch {
            val lease = provider.covers(child.source) ?: return@launch
            if (!current(expected) || !provider.isCurrent(child.source) || children[child.source.lease.sourceId] !== child) {
                lease.first.clear(); return@launch
            }
            child.coverCache = lease.first
            presenter.configure(lease.second.repository, lease.second.sourceId, lease.second.packageRevision, lease.second.credentialRevision)
        }
    }

    private fun closeCovers(child: Child) {
        child.coverJob?.cancel(); child.coverJob = null
        child.coverPresenter?.close(); child.coverPresenter = null
        child.coverCache?.clear(); child.coverCache = null
    }

    suspend fun packageFor(book: SourceBookSummary): VerifiedHxpPackage? {
        val child = children[book.identity.sourceId] ?: return null
        val expected = revision
        val available = provider.evidence(book.identity.sourceId) ?: return null
        return child.source.packageInfo.takeIf {
            available.lease.packageSha256 == child.source.lease.packageSha256 &&
                available.lease.sourceGeneration == child.source.lease.sourceGeneration && current(expected) &&
                children[book.identity.sourceId] === child && books[book.identity] != null
        }
    }

    private fun expire(child: Child) {
        child.expired = true; child.cursor = null; child.paused = null
        child.client?.close(); child.client = null
        closeCovers(child)
        child.message = "查询会话已失效，请重新搜索"
    }

    fun cancel() {
        synchronized(admissionLock) { revision++ }
        operation?.cancel(); operation = null
        terminalPhase = SearchPhase.CANCELLED
        attemptFailures.values.forEach { it.status = it.status.copy(failureReason = null) }
        children.values.forEach { it.pending = false; expire(it) }
        refresh()
    }

    private fun retire() {
        synchronized(admissionLock) { revision++ }
        operation?.cancel(); operation = null
        children.values.forEach { it.client?.close(); it.client = null; it.paused = null; it.cursor = null; closeCovers(it) }
        children.clear()
    }

    private suspend fun safeHistory(draft: SearchDraft) {
        val safe = SourceSearchStore.safeDraft(draft) ?: return
        saveHistory { entries ->
            (listOf(SearchHistoryEntry(UUID.randomUUID().toString(), safe.query, safe)) + entries.filterNot { it.draft == safe }).take(20)
        }
    }
    private suspend fun saveHistory(update: (List<SearchHistoryEntry>) -> List<SearchHistoryEntry>) {
        historyMutex.withLock {
            if (closed) return@withLock
            val entries = update(uiState.history)
            withContext(NonCancellable) {
                withContext(Dispatchers.IO) { store.writeHistory(entries) }
                if (!closed) uiState = uiState.copy(history = entries)
            }
        }
    }

    private suspend fun admissionSizes(items: List<SourceBookSummary>): Map<BookIdentity.Remote, Int> =
        withContext(Dispatchers.IO) { items.associate { it.identity to SourceSearchStore.itemBytes(it) } }

    private fun canAdmit(sizes: Map<BookIdentity.Remote, Int>, replacingSourceId: String? = null): Boolean {
        var count = books.size
        var bytes = normalizedBytes
        if (replacingSourceId != null) normalizedSizes.forEach { (identity, size) ->
            if (identity.sourceId == replacingSourceId) { count--; bytes -= size }
        }
        sizes.forEach { (identity, size) ->
            val previous = normalizedSizes[identity].takeUnless { identity.sourceId == replacingSourceId }
            if (previous == null) count++
            bytes += size - (previous ?: 0)
        }
        return count <= SourceSearchStore.MaxItems && bytes + 2 + (count - 1).coerceAtLeast(0) <= SourceSearchStore.MaxBytes
    }

    private fun admit(items: List<SourceBookSummary>, sizes: Map<BookIdentity.Remote, Int>) {
        items.forEach { item ->
            val size = requireNotNull(sizes[item.identity])
            normalizedBytes += size - (normalizedSizes.put(item.identity, size) ?: 0)
            books[item.identity] = item
        }
    }

    private fun clearResults() {
        books.clear(); normalizedSizes.clear(); normalizedBytes = 0
    }

    private fun current(expected: Long) = !closed && revision == expected

    private fun refresh() {
        if (closed) return
        val draft = uiState.draft
        val intent = normalizedDraft(draft)
        val missingSources = draft.selectedSourceIds.orEmpty().filter { id -> uiState.sources.none { it.sourceId == id } }
            .map { id -> SearchSourceOption(id, id, unavailableReason = "来源未安装或不再受信任") }
        val options = (uiState.sources + missingSources).map { it.copy(exclusionReason = if (selected(it, draft)) exclusion(it, draft) else null) }
        val statuses = children.values.map { child ->
            val attemptedFailure = attemptFailures[child.source.lease.sourceId]?.status
            val failureReason = attemptedFailure?.failureReason ?: child.failure?.takeUnless { child.pending || child.expired }?.let(::failureMessage)
            SearchSourceStatus(
                sourceId = child.source.lease.sourceId, name = attemptedFailure?.name ?: child.name, itemCount = child.admitted.size,
                message = attemptedFailure?.message ?: failureReason ?: child.message,
                retryAvailable = terminalPhase != SearchPhase.CAPPED && (child.failure != null || child.retryReady) && !child.expired && !child.pending,
                verificationAvailable = verification(child.source.lease.sourceId) != null,
                offlineAvailable = child.offlineAvailable && !child.pending, actionPending = child.pending,
                failureReason = failureReason,
            )
        } + attemptFailures.values.mapNotNull { it.status.takeIf { status -> status.sourceId !in children } }
        val pending = children.values.any { it.pending }
        val phase = terminalPhase ?: when {
            pending || operation?.isActive == true -> SearchPhase.WORKING
            applied == null -> SearchPhase.IDLE
            children.values.any { it.offline } -> SearchPhase.OFFLINE
            children.values.any { it.expired } -> SearchPhase.EXPIRED
            children.values.any { it.failure != null || it.retryReady } || attemptFailures.isNotEmpty() -> if (books.isEmpty()) SearchPhase.FAILED else SearchPhase.PARTIAL
            books.isEmpty() -> SearchPhase.EMPTY
            children.values.all { it.exhausted } -> SearchPhase.COMPLETE
            else -> SearchPhase.PARTIAL
        }
        val items = books.values.toList()
        val identityTie = compareBy<SourceBookSummary> { it.identity.sourceId }.thenBy { it.identity.remoteBookId }
        val ordered = when (uiState.sort) {
            SearchLoadedSort.ARRIVAL -> items
            SearchLoadedSort.TITLE -> items.sortedWith(compareBy<SourceBookSummary> { it.title }.then(identityTie))
            SearchLoadedSort.AUTHOR -> items.sortedWith(compareBy<SourceBookSummary> { it.author.orEmpty() }.then(identityTie))
            SearchLoadedSort.SOURCE -> items.sortedWith(identityTie)
        }
        val reason = invalid(intent) ?: if (ownsAppliedSubmission(intent)) {
            if (pending || operation?.isActive == true) "相同查询正在执行" else "当前条件已搜索；请修改条件或使用恢复操作"
        } else null
        uiState = uiState.copy(sources = options, items = ordered, statuses = statuses, phase = phase,
            submitEnabled = reason == null, submitDisabledReason = reason, draftChanged = applied != null && applied != intent,
            loadingMore = pending && books.isNotEmpty(),
            canLoadMore = terminalPhase == null && children.values.any { it.cursor != null && !it.expired && it.failure == null },
            canResearch = applied != null && !pending && (phase in setOf(SearchPhase.CANCELLED, SearchPhase.EXPIRED, SearchPhase.OFFLINE, SearchPhase.CAPPED)),
            statusMessage = when (phase) {
                SearchPhase.CAPPED -> capMessage
                SearchPhase.EXPIRED -> "续页或验证会话已失效，请重新搜索"
                SearchPhase.CANCELLED -> "搜索已取消，保留已加载结果"
                else -> uiState.statusMessage
            })
    }

    private fun failureMessage(failure: SourceException): String {
        if (failure.diagnostic.stage == "search-v1-network") return when (failure.diagnostic.safeCode) {
            "disallowed_origin" -> "网络目标不符合来源的安全约束，请检查来源地址与网络设置"
            "transport" -> "来源连接失败，请检查网络或系统代理后重试"
            "header_disallowed", "invalid_request", "body_limit" -> "来源请求不符合安全约束"
            "decode" -> "来源响应解码失败"
            "response_limit" -> "来源响应超过大小限制"
            "redirect_disallowed", "redirect_limit" -> "来源跳转不符合安全约束"
            "cancelled" -> "来源请求已取消，请明确重试"
            else -> failureMessage(failure.code)
        }
        if (failure.diagnostic.stage == "search-v1-projection") return when (failure.diagnostic.safeCode) {
            "access-denied" -> "来源拒绝访问，请检查账号权限"
            "method-rejected" -> "来源拒绝此请求方式"
            "server-unavailable" -> "来源服务暂不可用"
            "maintenance" -> "来源正在维护"
            "unsupported", "upgrade-required" -> "来源需要升级以支持此操作"
            "malformed", "incomplete" -> "来源响应结构不完整"
            "empty-content" -> "来源返回异常空内容"
            "cancelled" -> "来源请求已取消，请明确重试"
            "capped" -> "来源结果超过限制，请缩小查询范围"
            else -> failureMessage(failure.code)
        }
        return failureMessage(failure.code)
    }

    private fun failureMessage(code: SourceErrorCode): String = when (code) {
        SourceErrorCode.SESSION_REQUIRED -> "来源需要登录"
        SourceErrorCode.VERIFICATION_REQUIRED -> "来源需要人工验证"
        SourceErrorCode.NETWORK_OFFLINE -> "网络不可用，可使用已有离线结果"
        SourceErrorCode.NETWORK_TIMEOUT -> "来源请求超时"
        SourceErrorCode.ORIGIN_NOT_GRANTED -> "目标网址不在来源允许范围内"
        SourceErrorCode.NETWORK_REDIRECT_DISALLOWED -> "网站跳转超出允许范围"
        SourceErrorCode.NETWORK_RESPONSE_TOO_LARGE -> "网站返回内容超过大小上限"
        SourceErrorCode.MALFORMED_SOURCE_RESPONSE -> "无法解析网站返回的内容"
        SourceErrorCode.EMPTY_SOURCE_RESPONSE -> "网站未返回有效内容"
        SourceErrorCode.EXTENSION_TIMEOUT -> "插件解析超时"
        SourceErrorCode.EXTENSION_CANCELLED -> "搜索请求已取消，可点击重试"
        SourceErrorCode.SEARCH_UPGRADE_REQUIRED -> "来源需要升级以支持搜索"
        SourceErrorCode.INVALID_SEARCH_INPUT -> "查询条件或编号／链接无效，请修改后搜索"
        SourceErrorCode.SEARCH_CURSOR_EXPIRED, SourceErrorCode.SEARCH_RECOVERY_EXPIRED -> "查询会话已失效，请重新搜索"
        SourceErrorCode.RATE_LIMITED -> "来源限制请求，请稍后明确重试"
        else -> "来源搜索失败"
    }

    override fun close() {
        synchronized(admissionLock) { closed = true; revision++ }
        operation?.cancel()
        children.values.forEach { it.client?.close(); closeCovers(it) }
        children.clear(); clearResults(); scope.cancel()
    }

    companion object {
        private val GlobalJobs = Semaphore(3)
        internal const val MaxContinuationCursors = 256
        private const val DraftKey = "source.search.draft.v1"
        private const val AppliedDraftKey = "source.search.applied.v1"
        internal const val LayoutKey = "source.search.layout"
    }
}

/** In-memory only: never a Bundle argument, persisted key, URL log or reconstructed request. */
internal class SearchVerificationBinding(
    val owner: SourceSearchRouteOwner,
    val sourceId: String,
    val packageInfo: VerifiedHxpPackage,
    val revision: Long,
    val requestId: String,
    val paused: PausedSourceSearch?,
) {
    val requestUrl: String? get() = paused?.takeIf { it.automaticResumeAllowed }?.networkRequest?.url
    override fun toString() = "SearchVerificationBinding(redacted)"
}

