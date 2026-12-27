/*
 * SPDX-FileCopyrightText: 2026 Tsuyomi Contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package org.tsuyomi.core.database

import androidx.room.withTransaction
import java.util.UUID
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.contentOrNull
import org.tsuyomi.core.database.room.UnresolvedUpdateEntity
import org.tsuyomi.core.database.room.UpdateBaselineEntity
import org.tsuyomi.core.database.room.UpdateBookExclusionEntity
import org.tsuyomi.core.database.room.UpdatePolicyEntity
import org.tsuyomi.core.database.room.UpdateSessionEntity
import org.tsuyomi.core.database.room.UpdateSessionItemEntity
import org.tsuyomi.core.database.room.UpdateSourceExclusionEntity
import org.tsuyomi.core.database.room.UpdateUndoEntity
import org.tsuyomi.shared.librarydomain.UnresolvedUpdate
import org.tsuyomi.shared.librarydomain.UpdateAccess
import org.tsuyomi.shared.librarydomain.UpdateCadence
import org.tsuyomi.shared.librarydomain.UpdateCandidate
import org.tsuyomi.shared.librarydomain.UpdateMirrorMembership
import org.tsuyomi.shared.librarydomain.UpdatePolicy
import org.tsuyomi.shared.librarydomain.UpdateProbeResult
import org.tsuyomi.shared.librarydomain.UpdatePublicationLease
import org.tsuyomi.shared.librarydomain.UpdateReadAuthority
import org.tsuyomi.shared.librarydomain.UpdateRequest
import org.tsuyomi.shared.librarydomain.UpdateResultScope
import org.tsuyomi.shared.librarydomain.UpdateSessionItemSummary
import org.tsuyomi.shared.librarydomain.UpdateSessionLease
import org.tsuyomi.shared.librarydomain.UpdateSessionStates
import org.tsuyomi.shared.librarydomain.UpdateSessionSummary
import org.tsuyomi.shared.librarydomain.UpdateSnapshot
import org.tsuyomi.shared.librarydomain.UpdateSourceAdmission
import org.tsuyomi.shared.librarydomain.UpdateStore
import org.tsuyomi.shared.librarydomain.UpdateUndo
import org.tsuyomi.shared.model.BookIdentity
import org.tsuyomi.shared.sourcecontract.SourceUpdateChapter
import org.tsuyomi.shared.sourcecontract.SourceUpdateOutcome
import org.tsuyomi.shared.sourcecontract.SourceUpdateProbeResult

/** The source-publication lock encloses the Room transaction, never a network operation. */
class RoomUpdateStore(
    private val database: TsuyomiDatabase,
    private val access: UpdateAccess,
    private val clock: () -> Long = { System.currentTimeMillis() },
) : UpdateStore {
    private val dao = database.updateDao()
    private val library = database.libraryDao()
    private val itemLimit = MutableStateFlow(PAGE_SIZE)

    private suspend fun <T> transaction(action: suspend () -> T): T = access.publish {
        database.withTransaction { action() }
    }

    override val snapshots: Flow<UpdateSnapshot> = combine(
        database.invalidationTracker.createFlow(
            "update_sessions", "update_session_items", "unresolved_updates", "update_policy",
            "update_book_exclusions", "update_source_exclusions", "source_availability", "source_remote_policy",
            "library_entries", "remote_mirror_bindings", "remote_mirror_items",
        ), access.changes, itemLimit,
    ) { _, _, limit -> transaction {
        val admissions = Admissions()
        val report = visibleReport(admissions)
        val items = report?.items.orEmpty()
        val updates = dao.unresolvedUpdates().mapNotNull { row ->
            val authority = admissions[row.sourceId]?.read ?: return@mapNotNull null
            if (authority.scope.key != row.resultScope) return@mapNotNull null
            row.toDomain(authority)
        }
        UpdateSnapshot(
            updates = updates,
            session = report?.summary,
            policy = dao.policy()?.let {
                UpdatePolicy(runCatching { UpdateCadence.valueOf(it.cadence) }.getOrDefault(UpdateCadence.OFF),
                    it.unmeteredOnly, it.requiresCharging, it.batteryNotLow, it.includeRemoteFavorites)
            } ?: UpdatePolicy(),
            excludedBooks = dao.bookExclusions().mapTo(linkedSetOf()) { BookIdentity.Remote(it.sourceId, it.remoteBookId) },
            excludedSources = dao.sourceExclusions().mapTo(linkedSetOf()) { it.sourceId },
            sessionItems = items.take(limit).map { UpdateSessionItemSummary(it.identity, it.capturedTitle, it.state, it.reason, it.anchor) },
            totalSessionItems = items.size,
            hasMoreSessionItems = items.size > limit,
            sourcePublicationStamps = (updates.map { it.identity.sourceId } + report?.summary?.reportSourceIds.orEmpty())
                .toSet().mapNotNull { source -> admissions[source]?.publicationStamp?.let { source to it } }.toMap(),
        )
    } }

    override suspend fun loadMoreSessionItems(): Boolean = transaction {
        val size = visibleReport(Admissions())?.items?.size ?: 0
        val old = itemLimit.value
        if (old >= size) false else {
            itemLimit.value = minOf(old + PAGE_SIZE, size)
            true
        }
    }

    override suspend fun recoverExpiredSessions(now: Long) = transaction {
        dao.queueExpiredSessions(now)
    }

    override suspend fun coversActiveSession(now: Long, request: UpdateRequest): Boolean = transaction {
        val running = dao.openSessions().firstOrNull { it.runningAt(now) } ?: return@transaction false
        running.covers(request, Admissions())
    }

    override suspend fun startSession(
        id: String,
        trigger: String,
        candidates: List<UpdateCandidate>,
        now: Long,
        leaseExpiresAt: Long,
        unavailableMirrors: Map<String, String>,
        request: UpdateRequest,
    ): UpdateSessionLease? = transaction {
        require(id.isNotBlank() && leaseExpiresAt > now)
        val admissions = Admissions()
        claim(now, leaseExpiresAt, request, admissions)?.let { return@transaction it }
        if (dao.openSessions().any { it.runningAt(now) }) return@transaction null

        val grouped = candidates.filter { request.includes(it.identity.sourceId) }.groupBy { it.identity }
        val items = grouped.mapNotNull { (identity, entries) ->
            val admission = admissions[identity.sourceId]
            val pinned = entries.any { it.localPin } && dao.isLocallyPinned(identity.sourceId, identity.remoteBookId)
            val mirror = admission?.mirror?.takeIf { mirror ->
                entries.any { it.mirror == mirror } && mirrorContains(identity, mirror)
            }
            if (!pinned && mirror == null) return@mapNotNull null
            val captured = if (pinned) entries.first { it.localPin } else entries.first { it.mirror == mirror }
            val capturedCurrent = captured.readAuthority == null || captured.readAuthority == admission?.read
            val supported = admission?.unavailableReason != "updates-not-supported"
            val candidateEligible = captured.eligible || !capturedCurrent
            val excluded = isExcluded(identity)
            val reason = when {
                excluded -> "excluded"
                !candidateEligible -> captured.reason ?: "ineligible"
                !supported -> "updates-not-supported"
                admission?.read == null -> admission?.unavailableReason ?: "source-authority-unavailable"
                else -> null
            }
            UpdateSessionItemEntity(
                sessionId = id,
                sourceId = identity.sourceId,
                remoteBookId = identity.remoteBookId,
                capturedTitle = if (pinned || (captured.readAuthority != null && capturedCurrent)) {
                    captured.title.ifBlank { identity.remoteBookId }
                } else identity.remoteBookId,
                localPin = pinned,
                mirrorOwner = mirror?.durableOwner,
                mirrorAlignment = mirror?.alignment,
                resultScope = admission?.read?.scope?.key,
                readGeneration = admission?.read?.generation,
                state = when {
                    excluded || !supported || !candidateEligible -> SKIPPED
                    admission?.read == null -> UNAVAILABLE
                    else -> PENDING
                },
                reason = reason,
                anchor = null,
            )
        }
        val includeRemoteFavorites = dao.policy()?.includeRemoteFavorites != false
        val mirrorReasons = unavailableMirrors.filter { (source, _) ->
            includeRemoteFavorites && request.includes(source) && !isSourceExcluded(source)
        }
        val bindings = (request.sourceIds.orEmpty() + items.map { it.sourceId } + mirrorReasons.keys).associateWith {
            admissions[it]?.read?.bindingKey
        }
        val lease = UpdateSessionLease(id, UUID.randomUUID().toString(), leaseExpiresAt)
        val session = UpdateSessionEntity(
            id = id, trigger = trigger, requestedSourcesJson = request.sourceIds?.let(::encodeIds),
            sourceBindingsJson = encodeMap(bindings), mirrorReasonsJson = encodeMap(mirrorReasons),
            state = UpdateSessionStates.RUNNING, total = items.size, completed = 0, updated = 0, failed = 0,
            reason = null, leaseExpiresAt = leaseExpiresAt, leaseOwnerToken = lease.ownerToken,
            cancellationRequested = false, startedAt = now, finishedAt = null,
        )
        itemLimit.value = PAGE_SIZE
        dao.insertSession(session)
        dao.insertSessionItems(items)
        lease
    }

    override suspend fun claimQueuedSession(now: Long, leaseExpiresAt: Long, request: UpdateRequest): UpdateSessionLease? =
        transaction { claim(now, leaseExpiresAt, request, Admissions()) }

    private suspend fun claim(now: Long, expiresAt: Long, request: UpdateRequest, admissions: Admissions): UpdateSessionLease? {
        require(expiresAt > now)
        dao.queueExpiredSessions(now)
        val open = dao.openSessions()
        if (open.any { it.runningAt(now) }) return null
        for (session in open) {
            // Re-admit every item independently even when this caller must not take the queue.
            val reconciled = refreshPending(session, now, admissions, dao.pendingItems(session.id, Int.MAX_VALUE))
            if (reconciled.state != UpdateSessionStates.QUEUED) continue
            val queuedRequest = UpdateRequest(reconciled.requestedSourcesJson?.let(::decodeIds)?.toSet())
            if (!queuedRequest.covers(request)) continue
            val pending = dao.pendingItems(reconciled.id, Int.MAX_VALUE)
            // A narrower request may observe a matching active run, but must not execute other sources.
            if (pending.any { !request.includes(it.sourceId) }) continue
            if (request.sourceIds != null && !reconciled.covers(request, admissions)) continue
            val lease = UpdateSessionLease(reconciled.id, UUID.randomUUID().toString(), expiresAt)
            dao.updateSession(reconciled.copy(state = UpdateSessionStates.RUNNING, leaseOwnerToken = lease.ownerToken, leaseExpiresAt = expiresAt))
            return lease
        }
        return null
    }

    override suspend fun renewLease(lease: UpdateSessionLease, now: Long, leaseExpiresAt: Long): Boolean = transaction {
        require(leaseExpiresAt > now)
        val active = active(lease, maxOf(now, clock())) ?: return@transaction false
        dao.updateSession(active.copy(leaseExpiresAt = leaseExpiresAt))
        true
    }

    override suspend fun pendingCandidates(lease: UpdateSessionLease, limit: Int): List<UpdateCandidate> = transaction {
        require(limit in 1..128)
        val now = clock()
        val active = active(lease, now) ?: return@transaction emptyList()
        val admissions = Admissions()
        var session = active
        while (session.runningAt(now)) {
            val rows = dao.pendingItems(lease.id, limit)
            val ready = ArrayList<UpdateCandidate>(rows.size)
            session = refreshPending(session, now, admissions, rows, ready)
            if (ready.isNotEmpty()) return@transaction ready
        }
        emptyList()
    }

    override suspend fun previousAnchor(candidate: UpdateCandidate): String? = transaction {
        val authority = candidate.readAuthority ?: return@transaction null
        val identity = candidate.identity
        if (access.current(identity.sourceId)?.read != authority) return@transaction null
        dao.baseline(identity.sourceId, identity.remoteBookId, authority.scope.key)?.anchor
    }

    override suspend fun canProbe(lease: UpdateSessionLease, candidate: UpdateCandidate, now: Long): Boolean = transaction {
        val active = active(lease, maxOf(now, clock())) ?: return@transaction false
        val item = pending(active.id, candidate) ?: return@transaction false
        val admission = access.current(item.sourceId)
        val authority = item.authority ?: return@transaction false
        admission != null && authority == admission.read && admission.unavailableReason == null && eligibleForExecution(item, admission) &&
            !isExcluded(item.identity) && !sourceRateLimited(active.id, item.sourceId, authority)
    }

    override suspend fun recordSkipped(lease: UpdateSessionLease, candidate: UpdateCandidate, reason: String, now: Long): Boolean =
        finish(lease, candidate, SKIPPED, reason, now)

    override suspend fun recordUnavailable(lease: UpdateSessionLease, candidate: UpdateCandidate, result: UpdateProbeResult.Unavailable, now: Long): Boolean =
        if (candidate.identity == result.identity) finish(lease, candidate, UNAVAILABLE, result.reason, now)
        else finish(lease, candidate, FAILED, INVALID_RESULT, now)

    override suspend fun recordFailure(lease: UpdateSessionLease, candidate: UpdateCandidate, reason: String?, now: Long): Boolean =
        finish(lease, candidate, FAILED, reason ?: "probe-failed", now)

    private suspend fun finish(lease: UpdateSessionLease, candidate: UpdateCandidate, state: String, reason: String, now: Long): Boolean = transaction {
        val active = active(lease, maxOf(now, clock())) ?: return@transaction false
        val row = pending(active.id, candidate) ?: return@transaction false
        val admission = access.current(row.sourceId)
        val refreshed = readmit(row, admission, sourceRateLimited(active.id, row.sourceId, admission?.read))
        if (refreshed != row) dao.updateItem(refreshed) else {
            dao.updateItem(row.copy(state = state, reason = reason.takeIf(SAFE_REASON::matches) ?: "probe-failed"))
        }
        settle(active, now)
        true
    }

    override suspend fun recordProbe(
        lease: UpdateSessionLease,
        candidate: UpdateCandidate,
        result: SourceUpdateProbeResult,
        now: Long,
        publication: UpdatePublicationLease,
    ): Boolean = publication.publish {
        try {
            database.withTransaction {
                val session = active(lease, maxOf(now, clock())) ?: return@withTransaction false
                val item = pending(session.id, candidate) ?: return@withTransaction false
                val admission = access.current(item.sourceId)
                val refreshed = readmit(item, admission, rateLimited = false)
                if (refreshed != item) {
                    dao.updateItem(refreshed)
                    settle(session, now)
                    return@withTransaction false
                }
                val authority = item.authority ?: return@withTransaction false
                val scope = authority.scope.key
                suspend fun admitPublication() {
                    currentCoroutineContext().ensureActive()
                    val availability = library.sourceAvailability(item.sourceId)
                    val policy = library.sourceRemotePolicy(item.sourceId)
                    if (!session.runningAt(maxOf(now, clock())) || publication.identity != item.identity ||
                        publication.readAuthority != authority || publication.sourceVersion != result.sourceVersion ||
                        publication.packageSha256 != result.packageSha256 || availability?.available != true ||
                        availability.verifiedVersion != publication.sourceVersion || availability.generation != publication.sourceGeneration ||
                        policy?.sourceEnabled != true || policy.capabilitySetFingerprint != publication.capabilitySetFingerprint ||
                        !publication.isCurrent()) throw RetiredPublication()
                    currentCoroutineContext().ensureActive()
                }
                admitPublication()
                val baseline = dao.baseline(item.sourceId, item.remoteBookId, scope)
                val expected = baseline?.anchor
                val valid = result.identity == item.identity && result.previousAnchor == expected &&
                    when (result.outcome) {
                        SourceUpdateOutcome.UPDATED -> expected != null && result.anchor != expected
                        SourceUpdateOutcome.UNCHANGED -> expected == null || result.anchor == expected
                        else -> true
                    }
                if (!valid) {
                    dao.updateItem(item.copy(state = FAILED, reason = INVALID_RESULT))
                    settle(session, now)
                    admitPublication()
                    return@withTransaction false
                }
                admitPublication()
                when (result.outcome) {
                    SourceUpdateOutcome.UNCHANGED -> dao.upsertBaseline(result.toBaseline(scope, now))
                    SourceUpdateOutcome.UPDATED -> {
                        val existing = dao.unresolved(item.sourceId, item.remoteBookId, scope)
                        val merged = (existing?.newChapterIds().orEmpty() + result.newChapterIds).distinct()
                        if (!result.chapters.mapTo(hashSetOf()) { it.chapterId }.containsAll(merged)) {
                            dao.updateItem(item.copy(state = FAILED, reason = INVALID_RESULT))
                            settle(session, now)
                            admitPublication()
                            return@withTransaction false
                        }
                        // Portable reading progress has no result scope; only scoped acknowledgements count.
                        val completed = existing?.completedIdsJson?.let(::decodeIds).orEmpty().toHashSet()
                        dao.upsertBaseline(result.toBaseline(scope, now))
                        dao.deleteScopedUndos(item.sourceId, item.remoteBookId, scope)
                        if (merged.any { it !in completed }) {
                            dao.upsertUnresolved(UnresolvedUpdateEntity(
                                item.sourceId, item.remoteBookId, scope, item.capturedTitle, requireNotNull(result.anchor),
                                encodeChapters(result.chapters), encodeIds(merged), encodeIds(completed), result.lastUpdatedDate,
                                now, (existing?.revision ?: -1L) + 1L,
                            ))
                        } else if (existing != null) delete(existing)
                    }
                    SourceUpdateOutcome.UNAVAILABLE, SourceUpdateOutcome.FAILED -> Unit
                }
                dao.updateItem(item.copy(state = result.outcome.name, reason = result.reason, anchor = result.anchor))
                settle(session, now)
                admitPublication()
                true
            }
        } catch (_: RetiredPublication) { false }
    }

    override suspend fun cancelActiveSession(now: Long): Boolean = transaction {
        dao.queueExpiredSessions(now)
        val report = visibleReport(Admissions()) ?: return@transaction false
        val session = dao.session(report.summary.id) ?: return@transaction false
        if (!session.isOpen) return@transaction false
        cancel(session, now)
    }

    override suspend fun cancelSession(expectedSessionId: String, now: Long): Boolean = transaction {
        dao.queueExpiredSessions(now)
        val session = dao.session(expectedSessionId) ?: return@transaction false
        if (!session.isOpen || reportFor(session, Admissions()) == null) return@transaction false
        cancel(session, now)
    }

    override suspend fun cancelLease(lease: UpdateSessionLease, now: Long): Boolean = transaction {
        val session = active(lease, maxOf(now, clock())) ?: return@transaction false
        cancel(session, now)
    }

    override suspend fun relinquishLease(lease: UpdateSessionLease, now: Long): Boolean = transaction {
        val session = dao.session(lease.id) ?: return@transaction false
        if (session.state != UpdateSessionStates.RUNNING || session.leaseOwnerToken != lease.ownerToken) return@transaction false
        settle(session.copy(state = UpdateSessionStates.QUEUED, leaseOwnerToken = null, leaseExpiresAt = null), now)
        true
    }

    override suspend fun ignore(update: UnresolvedUpdate, admit: () -> Unit): UpdateUndo? = transaction {
        val now = clock()
        val identity = update.identity
        val authority = access.current(identity.sourceId)?.read ?: return@transaction null
        if (authority.scope != update.scope || authority.generation != update.readGeneration) return@transaction null
        val scope = authority.scope.key
        val row = dao.unresolved(identity.sourceId, identity.remoteBookId, scope) ?: return@transaction null
        if (row.anchor != update.anchor || row.revision != update.revision || !delete(row)) return@transaction null
        dao.deleteExpiredUndos(now)
        val token = UUID.randomUUID().toString()
        dao.insertUndo(UpdateUndoEntity(
            token, row.sourceId, row.remoteBookId, scope, authority.generation, row.title, row.anchor,
            row.chaptersJson, row.newChapterIdsJson, row.completedIdsJson, row.lastUpdatedDate, row.detectedAt,
            row.revision + 1L, now + 30_000L,
        ))
        admit()
        UpdateUndo(token, identity)
    }

    override suspend fun undo(token: UpdateUndo, admit: () -> Unit): Boolean = transaction {
        val now = clock()
        dao.deleteExpiredUndos(now)
        val row = dao.undo(token.id) ?: return@transaction false
        if (row.sourceId != token.identity.sourceId || row.remoteBookId != token.identity.remoteBookId) return@transaction false
        val authority = access.current(row.sourceId)?.read ?: return@transaction false
        if (authority.scope.key != row.resultScope || authority.generation != row.readGeneration) return@transaction false
        val baseline = dao.baseline(row.sourceId, row.remoteBookId, row.resultScope)
        if (baseline?.anchor != row.anchor) return@transaction false
        val restored = dao.insertUnresolved(UnresolvedUpdateEntity(
            row.sourceId, row.remoteBookId, row.resultScope, row.title, row.anchor, row.chaptersJson, row.newChapterIdsJson,
            row.completedIdsJson, row.lastUpdatedDate, row.detectedAt, row.revision,
        )) != -1L
        dao.deleteUndo(token.id)
        admit()
        restored
    }

    override suspend fun reconcileCompleted(
        identity: BookIdentity.Remote,
        chapterIds: Set<String>,
        authority: UpdateReadAuthority,
        isCurrent: () -> Boolean,
    ): Boolean {
        if (chapterIds.isEmpty() || !isCurrent()) return false
        return try {
            transaction {
                if (access.current(identity.sourceId)?.read != authority || !isCurrent()) return@transaction false
                val scope = authority.scope.key
                val completed = dao.completedChapterIds(identity.sourceId, identity.remoteBookId).toHashSet()
                if (!completed.containsAll(chapterIds)) return@transaction false
                dao.deleteScopedUndos(identity.sourceId, identity.remoteBookId, scope)
                var removed = false
                dao.unresolved(identity.sourceId, identity.remoteBookId, scope)?.let { row ->
                    val newIds = row.newChapterIds()
                    val already = decodeIds(row.completedIdsJson)
                    val acknowledged = (already + newIds.filter { it in chapterIds }).distinct()
                    if (acknowledged.size > already.size) {
                        if (newIds.all(acknowledged::contains)) removed = delete(row) else {
                            dao.upsertUnresolved(row.copy(completedIdsJson = encodeIds(acknowledged), revision = row.revision + 1L))
                        }
                    }
                }
                if (!isCurrent()) throw RetiredPublication()
                removed
            }
        } catch (_: RetiredPublication) {
            false
        }
    }

    override suspend fun setPolicy(policy: UpdatePolicy) = dao.upsertPolicy(
        UpdatePolicyEntity("default", policy.cadence.name, policy.unmeteredOnly, policy.requiresCharging,
            policy.batteryNotLow, policy.includeRemoteFavorites),
    )

    override suspend fun excludeBook(identity: BookIdentity.Remote, excluded: Boolean) {
        if (excluded) dao.insertBookExclusion(UpdateBookExclusionEntity(identity.sourceId, identity.remoteBookId))
        else dao.deleteBookExclusion(identity.sourceId, identity.remoteBookId)
    }

    override suspend fun excludeSource(sourceId: String, excluded: Boolean) {
        require(sourceId.isNotBlank())
        if (excluded) dao.insertSourceExclusion(UpdateSourceExclusionEntity(sourceId)) else dao.deleteSourceExclusion(sourceId)
    }

    private suspend fun cancel(session: UpdateSessionEntity, now: Long): Boolean {
        dao.cancelPendingItems(session.id)
        settle(session.copy(state = UpdateSessionStates.CANCELLED, cancellationRequested = true), now)
        return true
    }

    private suspend fun active(lease: UpdateSessionLease, now: Long): UpdateSessionEntity? =
        dao.session(lease.id)?.takeIf { it.runningAt(now) && it.leaseOwnerToken == lease.ownerToken }

    private suspend fun pending(sessionId: String, candidate: UpdateCandidate): UpdateSessionItemEntity? =
        dao.pendingItem(sessionId, candidate.identity.sourceId, candidate.identity.remoteBookId)?.takeIf {
            it.authority != null && it.authority == candidate.readAuthority
        }

    private suspend fun settle(session: UpdateSessionEntity, now: Long): UpdateSessionEntity {
        val counts = Counts(dao.sessionItemCounts(session.id).associate { it.state to it.count })
        val terminal = counts.completed == counts.total || session.cancellationRequested
        val reasons = decodeMap(session.mirrorReasonsJson).values.filterNotNull()
        val updated = session.copy(
            state = when {
                session.cancellationRequested -> UpdateSessionStates.CANCELLED
                !terminal -> session.state
                else -> counts.terminalState(reasons)
            },
            total = counts.total, completed = counts.completed, updated = counts.updated, failed = counts.failed,
            reason = counts.reason(reasons), leaseExpiresAt = session.leaseExpiresAt.takeUnless { terminal },
            leaseOwnerToken = session.leaseOwnerToken.takeUnless { terminal }, finishedAt = now.takeIf { terminal },
        )
        dao.updateSession(updated)
        return updated
    }

    private suspend fun refreshPending(
        session: UpdateSessionEntity,
        now: Long,
        admissions: Admissions,
        rows: List<UpdateSessionItemEntity>,
        ready: MutableList<UpdateCandidate>? = null,
    ): UpdateSessionEntity {
        val bindings = decodeMap(session.sourceBindingsJson).toMutableMap()
        val mirrorReasons = decodeMap(session.mirrorReasonsJson).toMutableMap()
        val limited = mutableMapOf<String, Boolean>()
        for (row in rows) {
            val admission = admissions[row.sourceId]
            val rateLimited = limited.getOrPut(row.sourceId) {
                sourceRateLimited(session.id, row.sourceId, admission?.read)
            }
            val fresh = readmit(row, admission, rateLimited)
            if (fresh != row) dao.updateItem(fresh)
            if (fresh.localPin && fresh.state != RETIRED) {
                val nextBinding = admission?.read?.bindingKey
                if (bindings[row.sourceId] != nextBinding) {
                    bindings[row.sourceId] = nextBinding
                    mirrorReasons.remove(row.sourceId)
                }
            }
            if (fresh.state == PENDING) ready?.add(fresh.candidate())
        }
        return settle(
            session.copy(
                sourceBindingsJson = encodeMap(bindings),
                mirrorReasonsJson = encodeMap(mirrorReasons),
            ),
            now,
        )
    }

    private suspend fun readmit(row: UpdateSessionItemEntity, current: UpdateSourceAdmission?, rateLimited: Boolean): UpdateSessionItemEntity {
        val pinned = row.localPin && dao.isLocallyPinned(row.sourceId, row.remoteBookId)
        val mirror = row.mirror?.takeIf { current != null && it == current.mirror && row.authority == current.read && mirrorContains(row.identity, it) }
        if (!pinned && mirror == null) return row.copy(state = if (row.mirror != null) RETIRED else SKIPPED, reason = "ineligible")
        val currentRead = current?.read
        val changedScope = row.authority != currentRead
        val excluded = isExcluded(row.identity)
        val unsupported = current?.unavailableReason == "updates-not-supported"
        return row.copy(
            // Never carry an old scope's captured title into the new generation's report.
            capturedTitle = if (changedScope && !pinned) row.remoteBookId else row.capturedTitle,
            localPin = pinned,
            mirrorOwner = mirror?.durableOwner,
            mirrorAlignment = mirror?.alignment,
            resultScope = currentRead?.scope?.key,
            readGeneration = currentRead?.generation,
            state = when {
                excluded || unsupported || rateLimited -> SKIPPED
                currentRead == null -> UNAVAILABLE
                else -> PENDING
            },
            reason = when {
                rateLimited -> RATE_LIMITED_SKIPPED
                excluded -> "excluded"
                unsupported -> "updates-not-supported"
                currentRead == null -> current?.unavailableReason ?: "source-authority-unavailable"
                else -> null
            },
        )
    }

    private suspend fun eligibleForExecution(row: UpdateSessionItemEntity, admission: UpdateSourceAdmission?): Boolean =
        (row.localPin && dao.isLocallyPinned(row.sourceId, row.remoteBookId)) ||
            (row.mirror?.let { it == admission?.mirror && mirrorContains(row.identity, it) } == true)

    private suspend fun mirrorContains(identity: BookIdentity.Remote, membership: UpdateMirrorMembership): Boolean {
        if (dao.policy()?.includeRemoteFavorites == false) return false
        val binding = library.remoteMirrorBinding(identity.sourceId, membership.durableOwner) ?: return false
        return !binding.frozen && binding.mirrorAlignment == membership.alignment &&
            library.remoteMirrorContains(identity.sourceId, membership.durableOwner, identity.remoteBookId)
    }

    private suspend fun sourceRateLimited(sessionId: String, sourceId: String, authority: UpdateReadAuthority?): Boolean =
        authority != null && dao.sourceRateLimited(sessionId, sourceId, authority.scope.key, authority.generation)

    private suspend fun isSourceExcluded(sourceId: String) = dao.sourceExclusionCount(sourceId) != 0
    private suspend fun isExcluded(identity: BookIdentity.Remote) =
        isSourceExcluded(identity.sourceId) || dao.bookExclusionCount(identity.sourceId, identity.remoteBookId) != 0

    private suspend fun UpdateSessionEntity.covers(request: UpdateRequest, admissions: Admissions): Boolean {
        if (!UpdateRequest(requestedSourcesJson?.let(::decodeIds)?.toSet()).covers(request)) return false
        val bindings = decodeMap(sourceBindingsJson)
        val sources = request.sourceIds ?: bindings.keys
        if (sources.any { it !in bindings || bindings[it] != admissions[it]?.read?.bindingKey }) return false
        return dao.sessionItems(id).none { item ->
            if (!request.includes(item.sourceId) || item.state != PENDING) return@none false
            val admission = admissions[item.sourceId]
            item.authority == null || item.authority != admission?.read || !eligibleForExecution(item, admission)
        }
    }

    private suspend fun visibleReport(admissions: Admissions): Report? {
        var offset = 0
        while (true) {
            val sessions = dao.reportSessions(PAGE_SIZE, offset)
            for (session in sessions) reportFor(session, admissions)?.let { return it }
            if (sessions.size < PAGE_SIZE) return null
            offset += PAGE_SIZE
        }
    }

    private suspend fun reportFor(session: UpdateSessionEntity, admissions: Admissions): Report? {
        val rows = dao.sessionItems(session.id)
        val items = rows.filter { row ->
            if (row.state == RETIRED) return@filter false
            if (row.resultScope == null) return@filter row.localPin && dao.isLocallyPinned(row.sourceId, row.remoteBookId)
            val admission = admissions[row.sourceId] ?: return@filter false
            val read = admission.read ?: return@filter false
            // Completed evidence belongs to the durable scope; only pending progress needs the live fence.
            row.resultScope == read.scope.key && (row.state != PENDING || row.readGeneration == read.generation) && (row.localPin || row.mirror?.let {
                it == admission.mirror && mirrorContains(row.identity, it)
            } == true)
        }
        val bindings = decodeMap(session.sourceBindingsJson)
        val includeRemoteFavorites = dao.policy()?.includeRemoteFavorites != false
        val reasonsBySource = decodeMap(session.mirrorReasonsJson).filter { (source, reason) ->
            val current = admissions[source]
            includeRemoteFavorites && reason != null && source in bindings &&
                bindings[source] == current?.read?.bindingKey
        }
        val reasons = reasonsBySource.values.filterNotNull().distinct().sorted()
        if (items.isEmpty() && reasons.isEmpty() && (rows.isNotEmpty() || bindings.isNotEmpty() &&
                bindings.none { (source, binding) -> binding == admissions[source]?.read?.bindingKey })) return null
        val counts = Counts(items)
        return Report(UpdateSessionSummary(
            id = session.id,
            state = when {
                session.cancellationRequested -> UpdateSessionStates.CANCELLED
                session.isOpen && counts.completed != counts.total -> session.state
                else -> counts.terminalState(reasons)
            },
            total = counts.total, completed = counts.completed, updated = counts.updated, failed = counts.failed,
            finishedAt = session.finishedAt.takeIf { !session.isOpen }, reason = counts.reason(reasons),
            unavailableMirrorReasons = reasons, reportSourceIds = items.mapTo(linkedSetOf()) { it.sourceId } + reasonsBySource.keys,
        ), items)
    }

    private inner class Admissions {
        private val current = mutableMapOf<String, UpdateSourceAdmission?>()
        suspend operator fun get(sourceId: String): UpdateSourceAdmission? {
            if (sourceId !in current) current[sourceId] = access.current(sourceId)
            return current[sourceId]
        }
    }

    private class RetiredPublication : RuntimeException()
    private data class Report(val summary: UpdateSessionSummary, val items: List<UpdateSessionItemEntity>)

    private class Counts(states: Map<String, Int>) {
        constructor(items: List<UpdateSessionItemEntity>) : this(items.groupingBy { it.state }.eachCount())

        val total = states.values.sum()
        val completed = total - (states[PENDING] ?: 0)
        val updated = states["UPDATED"] ?: 0
        val failed = states[FAILED] ?: 0
        private val skipped = states[SKIPPED] ?: 0
        private val unavailable = states[UNAVAILABLE] ?: 0
        private val cancelled = states["CANCELLED"] ?: 0

        fun terminalState(reasons: List<String>): String = when {
            total != 0 && failed == total -> UpdateSessionStates.FAILED
            failed > 0 || unavailable > 0 || reasons.isNotEmpty() -> UpdateSessionStates.PARTIAL
            else -> UpdateSessionStates.COMPLETED
        }

        fun reason(mirrors: List<String>): String? = buildList {
            if (skipped > 0) add("skipped=$skipped")
            if (cancelled > 0) add("cancelled=$cancelled")
            if (unavailable > 0) add("unavailable=$unavailable")
            if (failed > 0) add("failed=$failed")
            mirrors.forEach { add("mirror:$it") }
        }.joinToString("; ").ifBlank { null }
    }

    private suspend fun delete(row: UnresolvedUpdateEntity) =
        dao.deleteUnresolved(row.sourceId, row.remoteBookId, row.resultScope, row.anchor, row.revision) == 1
}

private const val PAGE_SIZE = 100
private const val PENDING = "PENDING"
private const val SKIPPED = "SKIPPED"
private const val UNAVAILABLE = "UNAVAILABLE"
private const val FAILED = "FAILED"
private const val RETIRED = "RETIRED"
private const val INVALID_RESULT = "invalid-probe-result"
private const val RATE_LIMITED_SKIPPED = "source-rate-limited-skipped"
private val SAFE_REASON = Regex("[a-z][a-z0-9._-]{0,127}")

private val UpdateSessionEntity.isOpen get() = state == UpdateSessionStates.RUNNING || state == UpdateSessionStates.QUEUED
private fun UpdateSessionEntity.runningAt(now: Long) = state == UpdateSessionStates.RUNNING &&
    !cancellationRequested && leaseExpiresAt?.let { it > now } == true
internal val UpdateResultScope.key get() = when (this) {
    UpdateResultScope.Public -> "PUBLIC"
    is UpdateResultScope.Owner -> "OWNER:$durableOwner"
}
private fun String.toScope(): UpdateResultScope? = when {
    this == "PUBLIC" -> UpdateResultScope.Public
    startsWith("OWNER:") && length > 6 -> UpdateResultScope.Owner(removePrefix("OWNER:"))
    else -> null
}
private val UpdateReadAuthority.bindingKey get() = "${scope.key}\u0000$generation"
private val UpdateSessionItemEntity.identity get() = BookIdentity.Remote(sourceId, remoteBookId)
private val UpdateSessionItemEntity.authority get() = resultScope?.toScope()?.let { scope ->
    readGeneration?.let { UpdateReadAuthority(scope, it) }
}
private val UpdateSessionItemEntity.mirror get() = mirrorOwner?.let { owner ->
    mirrorAlignment?.let { alignment -> UpdateMirrorMembership(owner, alignment) }
}
private fun UpdateSessionItemEntity.candidate() = UpdateCandidate(identity, capturedTitle, localPin = localPin, mirror = mirror, readAuthority = authority)
private fun SourceUpdateProbeResult.toBaseline(scope: String, now: Long) = UpdateBaselineEntity(
    identity.sourceId, identity.remoteBookId, scope, requireNotNull(anchor), encodeChapters(chapters), lastUpdatedDate, now,
)
private fun UnresolvedUpdateEntity.newChapterIds() = decodeIds(newChapterIdsJson)
private fun UnresolvedUpdateEntity.toDomain(authority: UpdateReadAuthority) = runCatching {
    val completed = decodeIds(completedIdsJson).toHashSet()
    UnresolvedUpdate(
        BookIdentity.Remote(sourceId, remoteBookId), title, anchor, decodeChapters(chaptersJson),
        newChapterIds().filterNot(completed::contains), lastUpdatedDate, detectedAt, authority.scope, revision, authority.generation,
    )
}.getOrNull()
private fun encodeChapters(chapters: List<SourceUpdateChapter>) = JsonArray(chapters.map {
    JsonObject(mapOf("id" to JsonPrimitive(it.chapterId), "title" to JsonPrimitive(it.title)))
}).toString()
private fun decodeChapters(encoded: String) = Json.parseToJsonElement(encoded).jsonArray.map {
    SourceUpdateChapter(it.jsonObject.getValue("id").jsonPrimitive.content, it.jsonObject.getValue("title").jsonPrimitive.content)
}
private fun encodeIds(ids: Iterable<String>) = JsonArray(ids.map(::JsonPrimitive)).toString()
private fun decodeIds(encoded: String) = Json.parseToJsonElement(encoded).jsonArray.map { it.jsonPrimitive.content }
private fun encodeMap(values: Map<String, String?>) = JsonObject(values.mapValues { (_, value) ->
    value?.let(::JsonPrimitive) ?: JsonNull
}).toString()
private fun decodeMap(encoded: String) = Json.parseToJsonElement(encoded).jsonObject.mapValues { it.value.jsonPrimitive.contentOrNull }
