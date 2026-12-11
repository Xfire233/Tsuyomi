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
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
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
    private val savedApplied = savedState.get<String>(AppliedReceiptKey)?.let {
        runCatching { Json.parseToJsonElement(it).jsonObject }.getOrNull()
    }
    private val restoredResultSetId = (savedApplied?.get("id") as? JsonPrimitive)?.takeIf { it.isString }?.content
    var uiState by mutableStateOf(SearchUiState(draft = savedState.get<String>(DraftKey)
        ?.let { runCatching { SourceSearchStore.decodeDraft(Json.parseToJsonElement(it).jsonObject) }.getOrNull() }
        ?: SearchDraft(), layout = savedState[LayoutKey] ?: SearchLayout.LIST,
        sort = savedState[SortKey] ?: SearchLoadedSort.ARRIVAL, resultSetId = restoredResultSetId))
        private set
    val layout: StateFlow<SearchLayout> = savedState.getStateFlow(LayoutKey, SearchLayout.LIST)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val jobs = GlobalJobs
    private val admissionLock = Any()
    private val publicationMutex = Mutex()
    @Volatile private var revision = 0L
    @Volatile private var closed = false
    private var attempt = 0L
    private var submission = 0L
    private var operation: Job? = null
    private var applied: SearchDraft? = null
    private var appliedReceipt: AppliedReceipt? = null
    private val books = linkedMapOf<BookIdentity.Remote, SourceBookSummary>()
    private val normalizedSizes = hashMapOf<BookIdentity.Remote, Int>()
    private var normalizedBytes = 0
    private val children = linkedMapOf<String, Child>()
    private val retiredVerifications = mutableMapOf<String, RetiredVerification>()
    private val attemptFailures = linkedMapOf<String, AttemptFailure>()
    private val descriptorStamps = mutableMapOf<String, String?>()
    private var initialized = false
    private var initializeJob: Deferred<Unit>? = null
    @Volatile private var terminalPhase: SearchPhase? = null
    private var capMessage = "已达到结果上限，请缩小查询范围"

    private class AttemptFailure(val source: UpdateSource?, var status: SearchSourceStatus)

    private class RetiredVerification(
        val revision: Long,
        val requestId: String,
        val packageSha256: String,
        val sourceGeneration: Long,
        val paused: PausedSourceSearch,
        val request: SourceSearchRequest,
        val descriptor: SourceSearchDescriptor?,
        val name: String,
        val initialLegs: List<SourceSearchKind>,
    )

    // A new invocation starts with a new envelope even when it executes the same draft.
    private class AppliedReceipt(val draft: JsonObject, val resultSetId: String) {
        val children = linkedMapOf<String, JsonPrimitive>()
    }

    private class Child(val source: UpdateSource, val descriptor: SourceSearchDescriptor?, val name: String) {
        @Volatile var client: SourceSearchSession? = null
        var coverCache: SourceCoverCache? = null
        var coverPresenter by mutableStateOf<SourceCoverPresenter?>(null)
        var coverJob: Job? = null
        val initialLegs = ArrayDeque<SourceSearchKind>()
        val legCursors = ArrayDeque<Pair<SourceSearchKind, String>>()
        fun hasContinuation(): Boolean = initialLegs.isNotEmpty() || legCursors.isNotEmpty()
        fun takeNextContinuation(): Pair<SourceSearchKind, String?>? =
            initialLegs.removeFirstOrNull()?.let { it to null } ?: legCursors.removeFirstOrNull()
        val seenCursors = hashSetOf<String>()
        val admitted = linkedMapOf<BookIdentity.Remote, SourceBookSummary>()
        @Volatile var request: SourceSearchRequest? = null
        var paused: PausedSourceSearch? = null
        var failure: SourceException? = null
        var retryReady = false
        var pending = false
        var retryQueued = false
        var drainingInitialLegs = false
        var exhausted = false
        @Volatile var expired = false
        var offline = false
        var offlineAvailable = false
        @Volatile var cacheAllowed = true
        @Volatile var cacheVersion = 0L
        var cacheSave: Job? = null
        var cacheDirty = false
        var cacheProbe: Job? = null
        var cacheSaveFailed = false
        var message: String? = null
    }

    init {
        scope.launch { provider.handoverChanges.collectLatest { refreshHandoverOptions() } }
    }

    private suspend fun refreshHandoverOptions() {
        if (!initialized || closed) return
        val changed = descriptorStamps.mapNotNull { (sourceId, resolved) ->
            val observed = provider.handoverStamp(sourceId)
            if (observed == resolved) null else sourceId to observed
        }.toMap()
        if (changed.isNotEmpty()) {
            attemptFailures.keys.removeAll(changed.keys)
            uiState = uiState.copy(sources = uiState.sources.map { option ->
                if (option.sourceId !in changed) option
                else option.copy(descriptor = null, unavailableReason = "来源登录状态需要重新验证")
            })
        }
        refresh()
        if (changed.isEmpty()) return
        val installed = provider.installed().associateBy { it.manifest.sourceId.value }
        for ((sourceId, stamp) in changed) {
            val pkg = installed[sourceId]
            val option = if (pkg != null) jobs.withPermit { descriptorOption(pkg) }
                else SearchSourceOption(sourceId, sourceId, unavailableReason = "来源未安装或不再受信任")
            currentCoroutineContext().ensureActive()
            if (closed || provider.handoverStamp(sourceId) != stamp) continue
            descriptorStamps[sourceId] = stamp
            uiState = uiState.copy(sources = uiState.sources.map { if (it.sourceId == sourceId) option else it })
            refresh()
        }
    }

    private fun retireHandoverChildren(): Boolean {
        val retired = children.values.filterNot { provider.handoverCurrent(it.source) }
        if (retired.isEmpty()) return false
        val sourceIds = retired.mapTo(hashSetOf()) { child ->
            val sourceId = child.source.lease.sourceId
            val paused = child.paused
            val request = child.request
            if (paused != null && paused.step == 0 && request != null && request.cursor == null && child.legCursors.isEmpty() && !child.expired) {
                retiredVerifications[sourceId] = RetiredVerification(
                    revision = revision,
                    requestId = request.requestId,
                    packageSha256 = child.source.packageInfo.packageSha256,
                    sourceGeneration = child.source.lease.sourceGeneration,
                    paused = paused,
                    request = request,
                    descriptor = child.descriptor,
                    name = child.name,
                    initialLegs = child.initialLegs.toList(),
                )
            } else {
                retiredVerifications.remove(sourceId)
            }
            child.cacheProbe?.cancel()
            expire(child)
            children.remove(sourceId)
            attemptFailures.remove(sourceId)
            appliedReceipt?.children?.remove(sourceId)
            sourceId
        }
        books.keys.removeAll { it.sourceId in sourceIds }
        normalizedSizes.keys.removeAll { it.sourceId in sourceIds }
        normalizedBytes = normalizedSizes.values.sum()
        saveAppliedReceipt()
        return true
    }

    suspend fun initialize() {
        if (initialized || closed) return
        initializeJob?.let { it.await(); return }
        val task = scope.async {
            val packages = provider.installed()
            packages.forEach { pkg ->
                val sourceId = pkg.manifest.sourceId.value
                descriptorStamps[sourceId] = provider.handoverStamp(sourceId)
            }
            val options = coroutineScope { packages.map { packageInfo -> async {
                jobs.withPermit { descriptorOption(packageInfo) }
            } }.awaitAll() }
            if (closed) return@async
            val saved = store.readHistory()
            uiState = uiState.copy(sources = options, history = saved.orEmpty(),
                historyIssue = SearchHistoryIssue.READ.takeIf { saved == null })
            restoreApplied()
            initialized = true
            refreshHandoverOptions()
        }
        initializeJob = task
        try { task.await() } finally { initializeJob = null }
    }

    private suspend fun restoreApplied() {
        val expected = revision
        // A legacy draft never attests to result admission.
        savedState.remove<String>(LegacyAppliedDraftKey)
        val snapshot = savedApplied ?: return
        val encodedDraft = snapshot["draft"] as? JsonObject ?: return
        val draft = SourceSearchStore.decodeDraft(encodedDraft) ?: return
        val receipts = (snapshot["children"] as? JsonObject)?.takeIf { it.size <= MaxSavedChildren } ?: return
        val restored = AppliedReceipt(encodedDraft, restoredResultSetId ?: UUID.randomUUID().toString())
        uiState = uiState.copy(resultSetId = restored.resultSetId)
        applied = draft
        appliedReceipt = restored
        val options = uiState.sources.associateBy { it.sourceId }
        try {
            for ((sourceId, value) in receipts) {
                if (!current(expected)) return
                if (draft.selectedSourceIds?.contains(sourceId) == false) continue
                val option = options[sourceId] ?: continue
                val proof = (value as? JsonPrimitive)?.takeIf { it.isString } ?: continue
                val source = provider.retainedEvidence(sourceId) ?: continue
                val key = SourceSearchStore.cacheKey(draft, source)
                val authority = cacheReceiptAuthority(key, source)
                if (proof.content.substringBefore(':') != authority) continue
                val items = withContext(Dispatchers.IO) {
                    val cached = store.read(key) ?: return@withContext null
                    if (cacheProof(authority, cached) != proof.content) return@withContext null
                    provider.decorateSummaries(source, cached)
                } ?: continue
                if (items.any { it.identity.sourceId != sourceId }) continue
                val sizes = admissionSizes(items)
                if (!current(expected)) return
                try {
                    provider.publishRetainedPage(source) {
                        if (!current(expected) || appliedReceipt !== restored || !canAdmit(sizes)) return@publishRetainedPage
                        val child = Child(source, option.descriptor, option.name)
                        child.expired = true; child.offlineAvailable = true
                        child.message = option.unavailableReason ?: "已恢复结果；续页不会恢复，请重新搜索"
                        items.forEach { child.admitted[it.identity] = it }
                        children[sourceId] = child
                        admit(items, sizes)
                        restored.children[sourceId] = proof
                    }
                } catch (_: CancellationException) { currentCoroutineContext().ensureActive() }
            }
        } finally {
            if (current(expected) && children.isEmpty()) terminalPhase = SearchPhase.EXPIRED
            if (!closed && appliedReceipt === restored) saveAppliedReceipt()
        }
    }

    private suspend fun descriptorOption(packageInfo: VerifiedHxpPackage): SearchSourceOption {
        val id = packageInfo.manifest.sourceId.value
        val base = SearchSourceOption(id, packageInfo.manifest.displayName)
        return try {
            val source = provider.evidence(id) ?: return base.copy(unavailableReason = provider.unavailableReason(id) ?: "来源不可用或未受信任")
            if (source.lease.packageSha256 != packageInfo.packageSha256 ||
                source.packageInfo.effectiveGrantFingerprint != packageInfo.effectiveGrantFingerprint)
                return base.copy(unavailableReason = "来源已更新，请重新打开搜索")
            val probe = provider.open(source) { throw CancellationException("Descriptor cannot request transport") }
            val descriptor = try { probe.descriptor() } finally { probe.closeAndAwait() }
            if (!provider.isCurrent(source)) base.copy(unavailableReason = "来源已变化，请重新打开搜索")
            else if (descriptor == null) base.copy(unavailableReason = "来源需要升级以支持搜索")
            else base.copy(descriptor = descriptor)
        } catch (_: CancellationException) {
            currentCoroutineContext().ensureActive()
            base.copy(unavailableReason = "来源已变化，请重新打开搜索")
        }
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
            is SearchAction.DeleteHistory -> saveHistory(SearchHistoryIssue.DELETE) { entries -> entries.filterNot { it.id == action.id } }
            SearchAction.ClearHistory -> saveHistory(SearchHistoryIssue.CLEAR) { emptyList() }
            is SearchAction.SetLayout -> { savedState[LayoutKey] = action.layout; uiState = uiState.copy(layout = action.layout) }
            is SearchAction.SetSort -> if (action.sort != uiState.sort) {
                savedState[SortKey] = action.sort
                uiState = uiState.copy(sort = action.sort, items = orderedBooks(action.sort))
            }
            is SearchAction.Verify, is SearchAction.OpenBook -> Unit // Route-owned verification/navigation.
        }
    }

    private fun edit(draft: SearchDraft) {
        uiState = uiState.copy(draft = draft)
        SourceSearchStore.safeDraft(draft)?.let { savedState[DraftKey] = SourceSearchStore.encodeDraft(it).toString() }
            ?: savedState.remove<String>(DraftKey)
        refresh(updateItems = false)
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
        val authorKeywordFallback = usesAuthorKeywordFallback(descriptor, draft)
        if (!authorKeywordFallback && draft.kind !in descriptor.queryKinds) return "来源不支持此查询方式"
        if (draft.authorBindingInvalid) return "需要选择作者查询方式"
        if (draft.kind == SourceSearchKind.AUTHOR && !authorKeywordFallback) {
            val author = draft.authorReference
            if (author?.id != null && author.sourceId != option.sourceId) return "发帖者编号仅适用于原来源；可按作者名搜索"
            if (descriptor.authorRequiresId && (author?.id == null || author.sourceId != option.sourceId)) return "此来源需要来源绑定的发帖者编号"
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

    private fun invalid(draft: SearchDraft): SearchSubmitReason? {
        if (draft.query.isBlank()) return SearchSubmitReason.EMPTY_QUERY
        if (draft.query.codePointCount(0, draft.query.length) > 512 || draft.query.any(Char::isISOControl)) return SearchSubmitReason.INVALID_TEXT
        if (draft.authorBindingInvalid) return SearchSubmitReason.INVALID_AUTHOR_BINDING
        if (draft.kind == SourceSearchKind.BOOK_ID || draft.kind == SourceSearchKind.BOOK_URL) {
            if (draft.selectedSourceIds?.size != 1) return SearchSubmitReason.SINGLE_SOURCE_REQUIRED
            if (draft.kind == SourceSearchKind.BOOK_URL && SourceSearchStore.safeDraft(draft) == null) return SearchSubmitReason.INVALID_URL
        }
        if (uiState.sources.none { selected(it, draft) && exclusion(it, draft) == null }) return SearchSubmitReason.NO_ELIGIBLE_SOURCE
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
        val beforeInitialize = revision
        val submitted = ++submission
        val draft = normalizedDraft(intent ?: uiState.draft)
        initialize()
        if (!current(beforeInitialize) || submitted != submission) return
        val originalOptions = uiState.sources
        val options = originalOptions.associateWith { option ->
            when {
                !provider.sourceEnabled(option.sourceId) -> option.copy(unavailableReason = "来源已停用，请在已安装来源中启用")
                option.unavailableReason == "来源已停用，请在已安装来源中启用" ->
                    provider.installed().firstOrNull { it.manifest.sourceId.value == option.sourceId }?.let { descriptorOption(it) } ?: option
                else -> option
            }
        }
        if (!current(beforeInitialize) || submitted != submission) return
        uiState = uiState.copy(sources = uiState.sources.map { options[it] ?: it })
        invalid(draft)?.let { reason ->
            uiState = uiState.copy(submitEnabled = false, submitDisabledReason = reason, statusMessage = reason.message,
                phase = if (books.isEmpty() && uiState.sources.none { selected(it, draft) && exclusion(it, draft) == null }) SearchPhase.ZERO_ELIGIBLE else uiState.phase)
            return
        }
        if (!force && ownsAppliedSubmission(draft)) return
        val previousBooks = books.toMap()
        val previousSizes = normalizedSizes.toMap()
        val previousBytes = normalizedBytes
        val previousApplied = applied
        val previousResultSetId = uiState.resultSetId
        val previousReceipt = appliedReceipt
        val previousChildren = children.toMap()
        retire()
        val expected = revision
        applied = draft
        val resultSetId = UUID.randomUUID().toString()
        appliedReceipt = SourceSearchStore.safeDraft(draft)?.let { AppliedReceipt(SourceSearchStore.encodeDraft(it), resultSetId) }
        saveAppliedReceipt()
        terminalPhase = null
        capMessage = "已达到结果上限，请缩小查询范围"
        attemptFailures.clear()
        clearResults()
        val candidates = uiState.sources.filter { selected(it, draft) && exclusion(it, draft) == null }
        uiState = uiState.copy(phase = SearchPhase.WORKING, items = emptyList(), statuses = emptyList(), statusMessage = null,
            resultSetId = resultSetId)
        operation = currentCoroutineContext()[Job]
        val historySave = scope.launch { safeHistory(draft) }
        var saves = emptyList<Job>()
        try {
            if (tagSelection && draft.kind == SourceSearchKind.TAG) candidates.forEach {
                try { tagUsage.recordSelection(it.sourceId, draft.query) }
                catch (_: org.json.JSONException) { /* Corrupt optional usage, not a search failure. */ }
                catch (_: ClassCastException) { /* A malformed stored preference. */ }
            }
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
                    val descriptor = requireNotNull(option.descriptor)
                    val child = Child(source, descriptor, option.name)
                    child.initialLegs.addAll(initialSearchKinds(descriptor, draft))
                    children[option.sourceId] = child
                    drainInitialLegs(child, expected)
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
                children.values.forEach { it.client?.close(); it.cacheProbe?.cancel(); it.cacheSave?.cancel() }
                children.clear(); children.putAll(previousChildren)
                children.values.forEach { it.expired = true; it.pending = false; it.message = "保留上次结果；修改无效的编号或链接后重新搜索" }
                appliedReceipt = previousReceipt
                saveAppliedReceipt()
                uiState = uiState.copy(resultSetId = previousResultSetId, statusMessage = "编号或链接格式无效，请修改查询；上次结果已保留")
                terminalPhase = if (previousBooks.isEmpty()) SearchPhase.FAILED else SearchPhase.EXPIRED
            }
            if (current(expected)) saves = children.values.flatMap { listOfNotNull(it.cacheProbe, it.cacheSave) }
        } finally {
            if (current(expected)) { operation = null; refresh() }
        }
        saves.joinAll()
        historySave.join()
    }

    private fun compiled(child: Child, draft: SearchDraft): Map<String, String> = buildMap {
        requireNotNull(child.descriptor).filters.forEach { filter -> put(filter.id, filter.defaultValue) }
        putAll(draft.commonFilters.filterNot { it.key == "period" && it.value == "all" })
        putAll(draft.sourceFilters[child.source.lease.sourceId].orEmpty())
    }

    private suspend fun drainInitialLegs(child: Child, expected: Long) {
        child.drainingInitialLegs = true
        try {
            while (current(expected) && children[child.source.lease.sourceId] === child &&
                !child.expired && !child.pending && child.failure == null &&
                terminalPhase != SearchPhase.CAPPED && child.initialLegs.isNotEmpty()
            ) {
                execute(child, expected, cursor = null, requestKind = child.initialLegs.removeFirst())
            }
        } finally {
            child.drainingInitialLegs = false
        }
    }

    private suspend fun execute(
        child: Child,
        expected: Long,
        cursor: String?,
        requestKind: SourceSearchKind? = null,
        resume: PausedSourceSearch? = null,
        snapshot: CapturedVerifiedPage? = null,
    ) {
        if (!current(expected) || child.pending || child.expired || terminalPhase == SearchPhase.CAPPED) return
        val draft = applied ?: return
        val effectiveKind = requestKind ?: draft.kind
        val request = if (resume != null) resume.request else SourceSearchRequest(
            sourceId = child.source.lease.sourceId, requestId = "q${expected}-p${++attempt}", kind = effectiveKind,
            value = draft.query,
            authorId = if (effectiveKind == SourceSearchKind.AUTHOR) draft.authorReference?.takeIf { it.sourceId == child.source.lease.sourceId }?.id else null,
            filters = compiled(child, draft), cursor = cursor,
        )
        child.request = request
        if (resume != null) {
            synchronized(admissionLock) { child.cacheAllowed = false }
            child.cacheSave?.cancel()
        }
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
                    opened.closeAndAwait()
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
            if (publishSearchPage(child, expected, request, page) && current(expected) && child.cacheAllowed) {
                saveCache(child, draft, expected)
            }
        } catch (cancelled: CancellationException) {
            if (current(expected) && children[child.source.lease.sourceId] === child && child.request === request) expire(child)
            currentCoroutineContext().ensureActive()
        } catch (failure: SourceException) {
            if (!valid(child, expected) || child.request !== request || child.expired) return
            child.failure = failure
            child.paused = child.client?.paused(request.requestId)
            child.message = if (failure.code == SourceErrorCode.RATE_LIMITED &&
                draft.kind == SourceSearchKind.AUTHOR &&
                request.kind == SourceSearchKind.KEYWORD &&
                draft.authorReference?.id != null &&
                child.admitted.isNotEmpty()
            ) {
                "已加载发帖者结果；作者名关键词匹配触发来源频率限制，请稍后明确重试"
            } else {
                failureMessage(failure)
            }
            if (failure.code == SourceErrorCode.SEARCH_CURSOR_EXPIRED || failure.code == SourceErrorCode.SEARCH_RECOVERY_EXPIRED) expire(child)
        } catch (failure: SourceProjectionException) {
            if (!valid(child, expected) || child.request !== request || child.expired) return
            val code = when (failure.code) {
                SourceFailureCodeV1.LOGIN_REQUIRED, SourceFailureCodeV1.SESSION_EXPIRED -> SourceErrorCode.SESSION_REQUIRED
                SourceFailureCodeV1.VERIFICATION_REQUIRED -> SourceErrorCode.VERIFICATION_REQUIRED
                SourceFailureCodeV1.ACCESS_DENIED -> SourceErrorCode.ACCESS_DENIED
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
            if (current(expected) && children[child.source.lease.sourceId] === child && child.request === request) {
                child.pending = false
                if (child.failure != null && child.cacheProbe == null && !child.expired) probeOffline(child, draft, expected)
                refresh()
            }
        }
    }

    private suspend fun publishSearchPage(
        child: Child,
        expected: Long,
        request: SourceSearchRequest,
        page: SourceSearchPage,
        claimForeground: (() -> Boolean)? = null,
    ): Boolean {
        require(page.sourceId == request.sourceId && page.requestId == request.requestId)
        require(page.items.all { it.identity.sourceId == request.sourceId })
        require(page.items.size <= 100 && page.items.map { it.identity }.distinct().size == page.items.size)
        val sizes = admissionSizes(page.items)
        var published = false
        publicationMutex.withLock {
            val job = currentCoroutineContext()
            provider.publishPage(child.source) {
                job.ensureActive()
                if (!current(expected) || children[request.sourceId] !== child || child.expired ||
                    child.request !== request || terminalPhase == SearchPhase.CAPPED) return@publishPage
                if (!canAdmit(sizes)) {
                    if (claimForeground == null) {
                        terminalPhase = SearchPhase.CAPPED
                        child.initialLegs.clear(); child.legCursors.clear()
                        child.message = capMessage
                    }
                    return@publishPage
                }
                if (claimForeground != null) {
                    if (!claimForeground()) return@publishPage
                    synchronized(admissionLock) { child.cacheAllowed = false }
                    child.cacheSave?.cancel()
                    child.failure = null
                    child.retryReady = false
                    child.paused = null
                }
                synchronized(admissionLock) { child.cacheVersion++ }
                admit(page.items, sizes)
                page.items.forEach { child.admitted[it.identity] = it }
                // Only a matching committed snapshot may restore this source after recreation.
                recordAdmittedCache(request.sourceId, null)
                advance(child, request, page.nextCursor)
                child.pending = false
                refresh()
                published = true
            }
        }
        return published
    }

    private fun advance(child: Child, request: SourceSearchRequest, next: String?) {
        when {
            next == null -> Unit
            books.size == SourceSearchStore.MaxItems || normalizedBytes + 2 + (books.size - 1).coerceAtLeast(0) == SourceSearchStore.MaxBytes -> {
                terminalPhase = SearchPhase.CAPPED
                child.initialLegs.clear(); child.legCursors.clear()
                child.message = capMessage
                child.client?.close(); child.client = null
            }
            next == request.cursor || "${request.kind.wireValue}:$next" in child.seenCursors -> {
                child.initialLegs.clear(); child.legCursors.clear()
                child.expired = true; child.message = "来源返回重复续页，请重新搜索"
                child.client?.close(); child.client = null
            }
            child.seenCursors.size >= MaxContinuationCursors -> {
                terminalPhase = SearchPhase.CAPPED
                capMessage = "已达到来源分页上限，请重新搜索"
                child.initialLegs.clear(); child.legCursors.clear()
                child.message = capMessage
                child.client?.close(); child.client = null
            }
            else -> {
                child.seenCursors.add("${request.kind.wireValue}:$next")
                child.legCursors.addLast(request.kind to next)
            }
        }
        child.exhausted = !child.expired && terminalPhase != SearchPhase.CAPPED && !child.hasContinuation()
        if (next == null && child.exhausted) child.message = "已完成"
    }

    private fun probeOffline(child: Child, draft: SearchDraft, expected: Long) {
        val sourceId = child.source.lease.sourceId
        val key = SourceSearchStore.cacheKey(draft, child.source)
        child.cacheProbe = scope.launch {
            val found = withContext(Dispatchers.IO) { store.read(key)?.all { it.identity.sourceId == sourceId } == true }
            if (found && current(expected) && children[sourceId] === child && child.cacheAllowed) {
                child.offlineAvailable = true
                refresh(updateItems = false)
            }
        }
    }

    private fun saveCache(child: Child, draft: SearchDraft, expected: Long) {
        child.cacheDirty = true
        if (child.cacheSave?.isActive == true) return
        val sourceId = child.source.lease.sourceId
        val key = SourceSearchStore.cacheKey(draft, child.source)
        child.cacheSave = scope.launch {
            fun stillCurrent() = current(expected) && children[sourceId] === child && child.cacheAllowed
            while (child.cacheDirty && stillCurrent()) {
                child.cacheDirty = false
                val version = child.cacheVersion
                val items = child.admitted.values.toList()
                try {
                    fun checkSnapshot() {
                        if (!current(expected) || !child.cacheAllowed || child.cacheVersion != version) {
                            throw CancellationException("Search cache admission retired")
                        }
                    }
                    val digest = store.write(key, items, preflight = {
                        checkSnapshot()
                        if (!provider.cacheAuthorityMatches(child.source)) throw CancellationException("Search cache source retired")
                    }) { commit ->
                        provider.publishCache(child.source) {
                            synchronized(admissionLock) {
                                checkSnapshot()
                                commit()
                            }
                        }
                    }
                    if (!stillCurrent()) return@launch
                    if (child.cacheVersion != version) continue
                    child.cacheSaveFailed = digest == null
                    if (digest != null) {
                        recordAdmittedCache(sourceId, "${cacheReceiptAuthority(key, child.source)}:$digest")
                        child.offlineAvailable = true
                    }
                    if (digest == null && !child.offlineAvailable && child.cacheProbe == null) probeOffline(child, draft, expected)
                    refresh(updateItems = false)
                } catch (cancelled: CancellationException) {
                    currentCoroutineContext().ensureActive()
                    if (stillCurrent() && child.cacheVersion != version) continue
                    if (stillCurrent() && !valid(child, expected)) refresh()
                    return@launch
                }
            }
        }
    }

    suspend fun loadMore() {
        if (operation?.isActive == true) return
        if (!uiState.canLoadMore || uiState.loadingMore) return
        val expected = revision
        operation = currentCoroutineContext()[Job]
        var saves = emptyList<Job>()
        try {
            coroutineScope { children.values.filter { it.hasContinuation() && it.failure == null && !it.expired }.map { child -> launch {
                jobs.withPermit {
                    if (!current(expected) || children[child.source.lease.sourceId] !== child ||
                        child.pending || child.expired || child.failure != null || terminalPhase == SearchPhase.CAPPED
                    ) return@withPermit
                    val (nextKind, nextCursor) = child.takeNextContinuation() ?: return@withPermit
                    execute(child, expected, nextCursor, requestKind = nextKind)
                }
            } }.joinAll() }
            if (current(expected)) saves = children.values.mapNotNull { it.cacheSave }
        } finally {
            if (current(expected)) { operation = null; refresh() }
        }
        saves.joinAll()
    }

    suspend fun retry(sourceId: String) {
        val child = children[sourceId] ?: return
        if (!child.expired) {
            child.coverPresenter?.retryFailedVisible()
            ensureCoverRepository(child)
        }
        if (child.pending || child.retryQueued || child.expired || (child.failure == null && !child.retryReady) || terminalPhase == SearchPhase.CAPPED) return
        val expected = revision
        val failedRequest = child.request
        child.retryQueued = true
        refresh(updateItems = false)
        try {
            jobs.withPermit {
                if (current(expected) && child.request === failedRequest && (child.failure != null || child.retryReady)) {
                    if (child.failure != null && failedRequest?.cursor == null && child.admitted.isEmpty()) {
                        val stale = child.client
                        child.client = null
                        stale?.closeAndAwait()
                    }
                    child.drainingInitialLegs = true
                    try {
                        execute(child, expected, failedRequest?.cursor, requestKind = failedRequest?.kind ?: applied?.kind ?: SourceSearchKind.KEYWORD)
                        drainInitialLegs(child, expected)
                    } finally {
                        child.drainingInitialLegs = false
                    }
                }
            }
        } finally {
            child.retryQueued = false
            if (current(expected)) refresh(updateItems = false)
        }
        child.cacheSave?.join()
    }

    suspend fun useOffline(sourceId: String) {
        val child = children[sourceId] ?: return
        if (child.pending || !child.offlineAvailable) return
        val draft = applied ?: return
        val expected = revision
        if (!valid(child, expected)) { refresh(); return }
        val request = child.request
        val writer = child.cacheSave
        writer?.join()
        if (!current(expected) || child.pending || child.request !== request || child.cacheSave !== writer) return
        val key = SourceSearchStore.cacheKey(draft, child.source)
        val saveReceipt = appliedReceipt != null
        val snapshot = withContext(Dispatchers.IO) {
            val cached = store.read(key) ?: return@withContext null
            if (cached.any { it.identity.sourceId != sourceId }) return@withContext null
            val proof = if (saveReceipt) cacheProof(cacheReceiptAuthority(key, child.source), cached) else null
            provider.decorateSummaries(child.source, cached) to proof
        }
        if (!valid(child, expected)) { refresh(); return }
        if (child.pending || child.request !== request || child.cacheSave !== writer) return
        if (snapshot == null) { child.offlineAvailable = false; child.message = "此查询的离线缓存已不可用"; refresh(); return }
        val (cached, proof) = snapshot
        val sizes = admissionSizes(cached)
        try {
            publicationMutex.withLock {
                provider.publishPage(child.source) {
                    if (!current(expected) || children[sourceId] !== child || child.pending ||
                        child.request !== request || child.cacheSave !== writer) return@publishPage
                    if (!canAdmit(sizes, sourceId)) {
                        terminalPhase = SearchPhase.CAPPED
                        refresh()
                        return@publishPage
                    }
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
                    synchronized(admissionLock) { child.cacheAllowed = false }
                    child.cacheSave?.cancel()
                    recordAdmittedCache(sourceId, proof)
                    child.initialLegs.clear(); child.legCursors.clear(); child.paused = null; child.failure = null; child.offline = true; child.expired = true
                    child.client?.close(); child.client = null
                    child.message = "离线结果不含续页，请重新搜索以更新"
                    attemptFailures.remove(sourceId)
                    refresh()
                }
            }
        } catch (_: CancellationException) {
            currentCoroutineContext().ensureActive()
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

    suspend fun canAutoUseForegroundPage(binding: SearchVerificationBinding, snapshot: CapturedVerifiedPage): Boolean {
        val child = children[binding.sourceId] ?: return false
        val paused = binding.paused ?: return false
        val client = child.client ?: return false
        return foregroundBindingCurrent(binding, child, client) && client.canUseForegroundPage(paused, snapshot) &&
            foregroundBindingCurrent(binding, child, client)
    }

    private fun foregroundBindingCurrent(binding: SearchVerificationBinding, child: Child, client: SourceSearchSession): Boolean =
        bindingCurrent(binding, child) && child.failure?.code == SourceErrorCode.VERIFICATION_REQUIRED &&
            !child.pending && !child.expired && terminalPhase != SearchPhase.CAPPED && child.client === client

    suspend fun resume(
        binding: SearchVerificationBinding,
        snapshot: CapturedVerifiedPage,
        terminalPageOnly: Boolean = false,
        foregroundCurrent: (() -> Boolean)? = null,
    ): VerifiedPageUseResult {
        val child = children[binding.sourceId] ?: return VerifiedPageUseResult(false)
        val paused = child.paused ?: return VerifiedPageUseResult(false)
        if (!bindingCurrent(binding, child)) return VerifiedPageUseResult(false)
        if (terminalPageOnly) return useForegroundPage(binding, snapshot, child, paused, foregroundCurrent ?: return VerifiedPageUseResult(false))
        val sourceCurrent = provider.isCurrent(child.source)
        if (!bindingCurrent(binding, child)) return VerifiedPageUseResult(false)
        if (snapshot.requestUrl != paused.networkRequest.url || !sourceCurrent) {
            expire(child); refresh(); return VerifiedPageUseResult(false)
        }
        return jobs.withPermit {
            if (!bindingCurrent(binding, child)) return@withPermit VerifiedPageUseResult(false)
            val before = child.cacheVersion
            execute(child, binding.revision, child.request?.cursor, resume = paused, snapshot = snapshot)
            if (!current(binding.revision) || children[binding.sourceId] !== child) return@withPermit VerifiedPageUseResult(false)
            if (!child.expired) child.coverPresenter?.retryFailedVisible()
            VerifiedPageUseResult(child.cacheVersion != before && child.failure == null && !child.expired, child.failure?.diagnostic)
        }
    }

    private suspend fun useForegroundPage(
        binding: SearchVerificationBinding,
        snapshot: CapturedVerifiedPage,
        child: Child,
        paused: PausedSourceSearch,
        foregroundCurrent: () -> Boolean,
    ): VerifiedPageUseResult {
        val client = child.client ?: return VerifiedPageUseResult(false)
        val request = child.request ?: return VerifiedPageUseResult(false)
        fun current() = foregroundCurrent() && foregroundBindingCurrent(binding, child, client)
        if (!current()) return VerifiedPageUseResult(false)
        return try {
            val staged = client.prepareForegroundPage(paused, snapshot) ?: return VerifiedPageUseResult(false)
            if (!current()) return VerifiedPageUseResult(false)
            val accepted = publishSearchPage(child, binding.revision, request, staged.page) { current() && staged.claim() }
            VerifiedPageUseResult(accepted)
        } catch (cancelled: CancellationException) {
            currentCoroutineContext().ensureActive()
            VerifiedPageUseResult(false)
        }
    }

    suspend fun credentialsReturned(binding: SearchVerificationBinding, retainResults: Boolean = true) {
        val activeChild = children[binding.sourceId]?.takeIf { bindingCurrent(binding, it) }
        val retired = if (activeChild == null) {
            retiredVerifications[binding.sourceId]?.takeIf { retiredBindingCurrent(binding, it) }
        } else null
        if (activeChild == null && retired == null) return
        val replacement = provider.evidence(binding.sourceId)
        val currentActive = activeChild?.takeIf { bindingCurrent(binding, it) }
        val currentRetired = if (currentActive == null) {
            retiredVerifications[binding.sourceId]?.takeIf { retiredBindingCurrent(binding, it) }
        } else null
        if (currentActive == null && currentRetired == null) return
        retiredVerifications.remove(binding.sourceId)
        if (currentActive != null) {
            val presenter = currentActive.coverPresenter
            currentActive.coverPresenter = null
            currentActive.client?.close(); currentActive.client = null
            synchronized(admissionLock) { currentActive.cacheAllowed = false }
            currentActive.cacheSave?.cancel()
            closeCovers(currentActive)
            presenter?.configure(null, null, null, null)
            val keepResults = retainResults && provider.handoverCurrent(currentActive.source)
            if (currentActive.paused?.step?.let { it > 0 } == true || replacement == null ||
                replacement.lease.packageSha256 != currentActive.source.lease.packageSha256 ||
                replacement.lease.sourceGeneration != currentActive.source.lease.sourceGeneration ||
                currentActive.request?.cursor != null || currentActive.legCursors.isNotEmpty()) {
                expire(currentActive)
                presenter?.close()
            } else {
                val renewed = Child(replacement, currentActive.descriptor, currentActive.name)
                if (keepResults) {
                    renewed.admitted.putAll(currentActive.admitted)
                } else {
                    books.keys.removeAll { it.sourceId == binding.sourceId }
                    normalizedSizes.keys.removeAll { it.sourceId == binding.sourceId }
                    normalizedBytes = normalizedSizes.values.sum()
                    appliedReceipt?.children?.remove(binding.sourceId)
                    saveAppliedReceipt()
                    presenter?.close()
                }
                renewed.initialLegs.addAll(currentActive.initialLegs)
                renewed.request = currentActive.request
                renewed.retryReady = true
                renewed.message = "登录已返回，请重试此来源"
                if (keepResults) renewed.coverPresenter = presenter
                children[binding.sourceId] = renewed
                ensureCoverRepository(renewed)
            }
        } else if (currentRetired != null && replacement != null &&
            replacement.lease.packageSha256 == currentRetired.packageSha256 &&
            replacement.lease.sourceGeneration == currentRetired.sourceGeneration) {
            val renewed = Child(replacement, currentRetired.descriptor, currentRetired.name)
            renewed.initialLegs.addAll(currentRetired.initialLegs)
            renewed.request = currentRetired.request
            renewed.retryReady = true
            renewed.message = "登录已返回，请重试此来源"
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
        binding.owner === this && current(binding.revision) && children[binding.sourceId] === child && child.request?.requestId == binding.requestId &&
            child.source.packageInfo.packageSha256 == binding.packageInfo.packageSha256 && binding.paused === child.paused

    private fun retiredBindingCurrent(binding: SearchVerificationBinding, retired: RetiredVerification): Boolean =
        binding.owner === this && current(binding.revision) && retired.revision == binding.revision &&
            retired.requestId == binding.requestId && retired.packageSha256 == binding.packageInfo.packageSha256 &&
            retired.paused === binding.paused
    private suspend fun valid(child: Child, expected: Long): Boolean {
        if (!current(expected) || children[child.source.lease.sourceId] !== child) return false
        val stable = provider.isCurrent(child.source)
        if (!current(expected) || children[child.source.lease.sourceId] !== child) return false
        if (!stable) {
            val reason = provider.unavailableReason(child.source.lease.sourceId)
            if (!current(expected) || children[child.source.lease.sourceId] !== child) return false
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
            val lease = searchStorageOrNull { provider.covers(child.source) } ?: return@launch
            if (!provider.isCurrent(child.source) || !current(expected) || child.expired || children[child.source.lease.sourceId] !== child) {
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
        if (!provider.handoverCurrent(child.source)) return null
        val expected = revision
        val available = provider.evidence(book.identity.sourceId) ?: return null
        return child.source.packageInfo.takeIf {
            available.lease.packageSha256 == child.source.lease.packageSha256 &&
                available.lease.sourceGeneration == child.source.lease.sourceGeneration && current(expected) &&
                children[book.identity.sourceId] === child && books[book.identity] != null
        }
    }

    private fun expire(child: Child) {
        child.expired = true; child.initialLegs.clear(); child.legCursors.clear(); child.paused = null
        synchronized(admissionLock) { child.cacheAllowed = false }
        child.cacheSave?.cancel()
        child.client?.close(); child.client = null
        closeCovers(child)
        child.message = "查询会话已失效，请重新搜索"
    }

    fun cancel() {
        synchronized(admissionLock) { revision++ }
        operation?.cancel(); operation = null
        terminalPhase = SearchPhase.CANCELLED
        retiredVerifications.clear()
        attemptFailures.values.forEach { it.status = it.status.copy(failureReason = null) }
        children.values.forEach { it.pending = false; expire(it) }
        refresh()
    }

    private fun retire() {
        synchronized(admissionLock) { revision++ }
        operation?.cancel(); operation = null
        retiredVerifications.clear()
        children.values.forEach {
            it.cacheProbe?.cancel(); it.cacheSave?.cancel(); it.client?.close()
            it.client = null; it.paused = null; it.initialLegs.clear(); it.legCursors.clear(); closeCovers(it)
        }
        children.clear()
    }

    private suspend fun safeHistory(draft: SearchDraft) {
        val safe = SourceSearchStore.safeDraft(draft) ?: return
        saveHistory(SearchHistoryIssue.SAVE) { entries ->
            (listOf(SearchHistoryEntry(UUID.randomUUID().toString(), safe.query, safe)) + entries.filterNot { it.draft == safe }).take(20)
        }
    }
    private suspend fun saveHistory(issue: SearchHistoryIssue, update: (List<SearchHistoryEntry>) -> List<SearchHistoryEntry>) {
        if (closed) return
        val entries = store.updateHistory(update)
        if (!closed) uiState = if (entries == null) uiState.copy(historyIssue = issue)
            else uiState.copy(history = entries, historyIssue = null)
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

    // The cache key binds the draft, package, install generation and credential authority.
    // Disabled sources can retain admitted metadata, so live enablement counters are not part of this proof.
    private fun cacheReceiptAuthority(key: String, source: UpdateSource): String =
        SourceSearchStore.digest("$key\u0000${source.lease.effectiveGrantFingerprint}")

    private fun cacheProof(authority: String, items: List<SourceBookSummary>): String =
        "$authority:${SourceSearchStore.contentDigest(SourceSearchStore.encodeItems(items))}"

    private fun recordAdmittedCache(sourceId: String, proof: String?) {
        val receipts = appliedReceipt?.children ?: return
        if (proof == null) {
            if (receipts.remove(sourceId) == null) return
        } else {
            if (receipts[sourceId]?.content == proof || (sourceId !in receipts && receipts.size >= MaxSavedChildren)) return
            receipts[sourceId] = JsonPrimitive(proof)
        }
        saveAppliedReceipt()
    }

    private fun saveAppliedReceipt() {
        val receipt = appliedReceipt
        if (receipt == null) savedState.remove<String>(AppliedReceiptKey)
        else savedState[AppliedReceiptKey] = JsonObject(mapOf("draft" to receipt.draft, "id" to JsonPrimitive(receipt.resultSetId),
            "children" to JsonObject(receipt.children))).toString()
    }

    private fun orderedBooks(sort: SearchLoadedSort): List<SourceBookSummary> {
        if (sort == SearchLoadedSort.ARRIVAL) return books.values.toList()
        val identityTie = compareBy<SourceBookSummary> { it.identity.sourceId }.thenBy { it.identity.remoteBookId }
        val order = when (sort) {
            SearchLoadedSort.TITLE -> compareBy<SourceBookSummary> { it.title }.then(identityTie)
            SearchLoadedSort.AUTHOR -> compareBy<SourceBookSummary> { it.author.orEmpty() }.then(identityTie)
            SearchLoadedSort.SOURCE, SearchLoadedSort.ARRIVAL -> identityTie
        }
        return books.values.sortedWith(order)
    }

    private fun refresh(updateItems: Boolean = true) {
        if (closed) return
        val custodyChanged = retireHandoverChildren()
        val draft = uiState.draft
        val intent = normalizedDraft(draft)
        val missingSources = draft.selectedSourceIds.orEmpty().filter { id -> uiState.sources.none { it.sourceId == id } }
            .map { id -> SearchSourceOption(id, id, unavailableReason = "来源未安装或不再受信任") }
        val options = (uiState.sources + missingSources).map { option ->
            val reason = if (selected(option, draft)) exclusion(option, draft) else null
            val note = if (option.unavailableReason == null && reason == null) {
                option.descriptor?.let { searchSourceModeNote(it, draft) }
            } else null
            option.copy(exclusionReason = reason, modeNote = note)
        }
        val statuses = children.values.map { child ->
            val attemptedFailure = attemptFailures[child.source.lease.sourceId]?.status
            val failureReason = attemptedFailure?.failureReason ?: child.failure?.takeUnless { child.pending || child.expired }?.let { child.message ?: failureMessage(it) }
            SearchSourceStatus(
                sourceId = child.source.lease.sourceId, name = attemptedFailure?.name ?: child.name, itemCount = child.admitted.size,
                message = attemptedFailure?.message ?: failureReason ?: child.message,
                retryAvailable = terminalPhase != SearchPhase.CAPPED && (child.failure != null || child.retryReady) && !child.expired && !child.pending && !child.retryQueued,
                verificationAvailable = verification(child.source.lease.sourceId) != null,
                offlineAvailable = child.offlineAvailable && !child.pending && !child.retryQueued, actionPending = child.pending || child.retryQueued,
                failureReason = failureReason,
                cacheSaveFailed = child.cacheSaveFailed,
            )
        } + attemptFailures.values.mapNotNull { it.status.takeIf { status -> status.sourceId !in children } }
        val pending = children.values.any { it.pending || it.retryQueued }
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
        val reason = invalid(intent) ?: if (ownsAppliedSubmission(intent)) {
            if (pending || operation?.isActive == true) SearchSubmitReason.IN_FLIGHT else SearchSubmitReason.ALREADY_SEARCHED
        } else null
        uiState = uiState.copy(sources = options, items = if (updateItems || custodyChanged) orderedBooks(uiState.sort) else uiState.items,
            statuses = statuses, phase = phase,
            submitEnabled = reason == null, submitDisabledReason = reason, draftChanged = applied != null && applied != intent,
            loadingMore = pending && books.isNotEmpty(),
            canLoadMore = terminalPhase == null && !pending && operation?.isActive != true &&
                children.values.any { !it.drainingInitialLegs && it.hasContinuation() && !it.expired && it.failure == null },
            canResearch = applied != null && !pending && (phase in setOf(SearchPhase.FAILED, SearchPhase.CANCELLED, SearchPhase.EXPIRED, SearchPhase.OFFLINE, SearchPhase.CAPPED)),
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
        SourceErrorCode.VERIFICATION_REQUIRED -> "网站返回了验证页面"
        SourceErrorCode.ACCESS_DENIED -> "网站拒绝访问"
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
        retiredVerifications.clear()
        children.values.forEach { it.client?.close(); closeCovers(it) }
        children.clear(); clearResults(); scope.cancel()
    }

    companion object {
        private val GlobalJobs = Semaphore(3)
        internal const val MaxContinuationCursors = 256
        private const val DraftKey = "source.search.draft.v1"
        private const val LegacyAppliedDraftKey = "source.search.applied.v1"
        private const val AppliedReceiptKey = "source.search.applied.v2"
        private const val SortKey = "source.search.loaded-sort"
        private const val MaxSavedChildren = 16 // Installed extension quota.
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
    val foregroundPageEligible: Boolean get() = paused?.foregroundPageEligible == true
    override fun toString() = "SearchVerificationBinding(redacted)"
}

internal const val AUTHOR_KEYWORD_MODE_NOTE = "将按关键词搜索作者名"
internal const val AUTHOR_UID_AND_KEYWORD_MODE_NOTE = "将同时按发帖者编号与作者名关键词搜索"

/** Bound poster-UID author searches also run fuzzy keyword matching on sources supporting both. */
internal fun usesBoundAuthorWithKeyword(descriptor: SourceSearchDescriptor, draft: SearchDraft): Boolean {
    if (draft.kind != SourceSearchKind.AUTHOR || draft.authorBindingInvalid) return false
    val author = draft.authorReference ?: return false
    if (author.id == null || author.sourceId != descriptor.sourceId) return false
    return descriptor.authorRequiresId &&
        SourceSearchKind.AUTHOR in descriptor.queryKinds &&
        SourceSearchKind.KEYWORD in descriptor.queryKinds
}

/** Unbound work-author searches fall back to keyword search when a source has no name-based author mode. */
internal fun usesAuthorKeywordFallback(descriptor: SourceSearchDescriptor, draft: SearchDraft): Boolean {
    if (draft.kind != SourceSearchKind.AUTHOR || draft.authorBindingInvalid) return false
    if (draft.authorReference?.id != null) return false
    if (SourceSearchKind.KEYWORD !in descriptor.queryKinds) return false
    return SourceSearchKind.AUTHOR !in descriptor.queryKinds || descriptor.authorRequiresId
}

internal fun searchSourceModeNote(descriptor: SourceSearchDescriptor, draft: SearchDraft): String? = when {
    usesBoundAuthorWithKeyword(descriptor, draft) -> AUTHOR_UID_AND_KEYWORD_MODE_NOTE
    usesAuthorKeywordFallback(descriptor, draft) -> AUTHOR_KEYWORD_MODE_NOTE
    else -> null
}

/**
 * UID-bound forum author searches run the exact poster-UID `author` leg followed by `keyword`
 * matching for the display name so original authors who post directly and threads naming them
 * merge within one child and deduplicate by identity.
 */
internal fun initialSearchKinds(descriptor: SourceSearchDescriptor, draft: SearchDraft): List<SourceSearchKind> = when {
    usesBoundAuthorWithKeyword(descriptor, draft) -> listOf(SourceSearchKind.AUTHOR, SourceSearchKind.KEYWORD)
    usesAuthorKeywordFallback(descriptor, draft) -> listOf(SourceSearchKind.KEYWORD)
    else -> listOf(draft.kind)
}

