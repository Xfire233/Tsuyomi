/*
 * SPDX-FileCopyrightText: 2026 Tsuyomi Contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package org.tsuyomi.core.library

import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.onStart
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.withContext
import org.tsuyomi.shared.librarydomain.UnresolvedUpdate
import org.tsuyomi.shared.librarydomain.UpdateReadAuthority
import org.tsuyomi.shared.librarydomain.UpdateRequest
import org.tsuyomi.shared.librarydomain.UpdateCandidate
import org.tsuyomi.shared.librarydomain.UpdateCandidateCapture
import org.tsuyomi.shared.librarydomain.UpdatePolicy
import org.tsuyomi.shared.librarydomain.UpdateProbe
import org.tsuyomi.shared.librarydomain.UpdateProbeResult
import org.tsuyomi.shared.librarydomain.UpdateSnapshot
import org.tsuyomi.shared.librarydomain.UpdateStore
import org.tsuyomi.shared.librarydomain.UpdateUndo
import org.tsuyomi.shared.librarydomain.UpdateSessionLease
import org.tsuyomi.shared.librarydomain.UpdateRunOutcome
import org.tsuyomi.shared.model.BookIdentity

/**
 * Serializes source checks through one durable session lane. The store remains the authority for
 * cross-process deduplication, expiry recovery, cancellation, and every commit boundary.
 */
class UpdateCoordinator(
    private val store: UpdateStore,
    private val probe: UpdateProbe,
    private val candidates: suspend (UpdateRequest) -> UpdateCandidateCapture,
    private val clock: () -> Long = { System.currentTimeMillis() },
    private val sessionId: () -> String = { UUID.randomUUID().toString() },
    private val leaseDurationMillis: Long = DEFAULT_LEASE_DURATION_MILLIS,
    private val leaseHeartbeatMillis: Long = leaseDurationMillis / 3,
    private val sourceProbeIntervalMillis: Long = SOURCE_PROBE_INTERVAL_MILLIS,
) {
    init {
        require(leaseDurationMillis > 0) { "Update lease duration must be positive" }
        require(sourceProbeIntervalMillis >= 0)
        require(leaseHeartbeatMillis in 1 until leaseDurationMillis) {
            "Update lease heartbeat must occur before expiry"
        }
    }
    val snapshots: Flow<UpdateSnapshot> = store.snapshots.onStart { store.recoverExpiredSessions(clock()) }

    private val sourceLane = Mutex()

    suspend fun run(trigger: String = "manual", request: UpdateRequest = UpdateRequest()) {
        runDetailed(trigger, request)
    }


    suspend fun runDetailed(
        trigger: String = "manual",
        request: UpdateRequest = UpdateRequest(),
        onSessionStarted: suspend (UpdateSessionLease) -> Boolean = { true },
    ): UpdateRunOutcome {
        if (!sourceLane.tryLock()) return if (store.coversActiveSession(clock(), request)) {
            UpdateRunOutcome.COALESCED
        } else UpdateRunOutcome.BUSY
        try {
            val now = clock()
            store.recoverExpiredSessions(now)
            val leaseExpiresAt = now + leaseDurationMillis
            val lease = store.claimQueuedSession(now, leaseExpiresAt, request) ?: run {
                val capture = candidates(request)
                store.startSession(
                    id = sessionId(),
                    trigger = trigger,
                    candidates = capture.books,
                    now = now,
                    leaseExpiresAt = leaseExpiresAt,
                    unavailableMirrors = capture.unavailableMirrors,
                    request = request,
                ) ?: return if (store.coversActiveSession(clock(), request)) UpdateRunOutcome.COALESCED else UpdateRunOutcome.BUSY
            }

            try {
                if (!onSessionStarted(lease)) {
                    store.relinquishLease(lease, clock())
                    return UpdateRunOutcome.RELINQUISHED
                }
                val lastProbeAt = mutableMapOf<String, Long>()
                while (true) {
                    val page = store.pendingCandidates(lease, CANDIDATE_PAGE_SIZE)
                    if (page.isEmpty()) return UpdateRunOutcome.COMPLETED
                    for (candidate in page) {
                        val sourceId = candidate.identity.sourceId
                        var beforeProbe = clock()
                        if (!store.renewLease(lease, beforeProbe, beforeProbe + leaseDurationMillis)) {
                            return UpdateRunOutcome.RELINQUISHED
                        }
                        if (!store.canProbe(lease, candidate, beforeProbe)) {
                            if (!store.recordSkipped(lease, candidate, EXCLUDED_OR_INELIGIBLE, beforeProbe)) {
                                return UpdateRunOutcome.RELINQUISHED
                            }
                            continue
                        }
                        val waitMillis = lastProbeAt[sourceId]?.let { previous ->
                            (sourceProbeIntervalMillis - (beforeProbe - previous)).coerceAtLeast(0L)
                        } ?: 0L
                        if (waitMillis > 0L) {
                            delay(waitMillis)
                            beforeProbe = clock()
                            if (!store.renewLease(lease, beforeProbe, beforeProbe + leaseDurationMillis)) {
                                return UpdateRunOutcome.RELINQUISHED
                            }
                            if (!store.canProbe(lease, candidate, beforeProbe)) {
                                if (!store.recordSkipped(lease, candidate, EXCLUDED_OR_INELIGIBLE, beforeProbe)) {
                                    return UpdateRunOutcome.RELINQUISHED
                                }
                                continue
                            }
                        }

                        val probeResult = try {
                            lastProbeAt[sourceId] = beforeProbe
                            probeWithLeaseHeartbeat(lease, candidate) ?: return UpdateRunOutcome.RELINQUISHED
                        } catch (cancelled: CancellationException) {
                            throw cancelled
                        } catch (_: Throwable) {
                            if (!store.recordFailure(lease, candidate, PROBE_FAILED, clock())) {
                                return UpdateRunOutcome.RELINQUISHED
                            }
                            continue
                        }

                        when (probeResult) {
                            is UpdateProbeResult.Unavailable -> {
                                val beforeCommit = clock()
                                if (!store.renewLease(lease, beforeCommit, beforeCommit + leaseDurationMillis)) {
                                    return UpdateRunOutcome.RELINQUISHED
                                }
                                if (!store.recordUnavailable(lease, candidate, probeResult, beforeCommit)) {
                                    return UpdateRunOutcome.RELINQUISHED
                                }
                            }
                            is UpdateProbeResult.Checked -> {
                                val beforeCommit = clock()
                                if (!store.renewLease(lease, beforeCommit, beforeCommit + leaseDurationMillis)) {
                                    return UpdateRunOutcome.RELINQUISHED
                                }
                                if (!store.recordProbe(lease, candidate, probeResult.evidence, beforeCommit, probeResult.publication)) {
                                    store.recordFailure(lease, candidate, STALE_SOURCE_LEASE, clock())
                                }
                            }
                        }
                    }
                }
            } catch (cancelled: CancellationException) {
                withContext(NonCancellable) { store.relinquishLease(lease, clock()) }
                throw cancelled
            } catch (failure: Throwable) {
                withContext(NonCancellable) { store.relinquishLease(lease, clock()) }
                throw failure
            }
        } finally {
            sourceLane.unlock()
        }
    }

    /** Durable cancellation is visible before the active source call is allowed to stop. */
    suspend fun cancel() {
        store.cancelActiveSession(clock())
    }
    suspend fun cancel(expectedSessionId: String): Boolean = store.cancelSession(expectedSessionId, clock())
    suspend fun cancel(expectedLease: UpdateSessionLease): Boolean = store.cancelLease(expectedLease, clock())

    /** Reports an unrecoverable execution prerequisite failure without calling it user cancellation. */
    suspend fun failPending(lease: UpdateSessionLease, reason: String) {
        while (true) {
            val pending = store.pendingCandidates(lease, CANDIDATE_PAGE_SIZE)
            if (pending.isEmpty()) return
            for (candidate in pending) {
                if (!store.recordFailure(lease, candidate, reason, clock())) return
            }
        }
    }

    suspend fun loadMoreSessionItems(): Boolean = store.loadMoreSessionItems()

    suspend fun ignore(update: UnresolvedUpdate, admit: () -> Unit = {}): UpdateUndo? = store.ignore(update, admit)

    suspend fun undo(token: UpdateUndo, admit: () -> Unit = {}): Boolean = store.undo(token, admit)

    suspend fun reconcileCompleted(
        identity: BookIdentity.Remote,
        chapterIds: Set<String>,
        authority: UpdateReadAuthority,
        isCurrent: () -> Boolean = { true },
    ): Boolean = store.reconcileCompleted(identity, chapterIds, authority, isCurrent)

    suspend fun setPolicy(policy: UpdatePolicy) {
        store.setPolicy(policy)
    }

    private suspend fun probeWithLeaseHeartbeat(
        lease: UpdateSessionLease,
        candidate: UpdateCandidate,
    ) = try {
        coroutineScope {
            val heartbeat = launch {
                while (true) {
                    delay(leaseHeartbeatMillis)
                    val now = clock()
                    if (!store.renewLease(lease, now, now + leaseDurationMillis)) {
                        throw UpdateLeaseLostException()
                    }
                }
            }
            try {
                probe.check(candidate, store.previousAnchor(candidate))
            } finally {
                heartbeat.cancelAndJoin()
            }
        }
    } catch (_: UpdateLeaseLostException) {
        null
    }

    suspend fun excludeBook(identity: BookIdentity.Remote, excluded: Boolean) {
        store.excludeBook(identity, excluded)
    }

    suspend fun excludeSource(sourceId: String, excluded: Boolean) {
        store.excludeSource(sourceId, excluded)
    }



    private class UpdateLeaseLostException : RuntimeException()

    private companion object {
        const val DEFAULT_LEASE_DURATION_MILLIS = 2 * 60 * 1000L
        const val EXCLUDED_OR_INELIGIBLE = "excluded-or-ineligible"
        const val PROBE_FAILED = "probe-failed"
        const val STALE_SOURCE_LEASE = "stale-source-lease"
        const val CANDIDATE_PAGE_SIZE = 32
        const val SOURCE_PROBE_INTERVAL_MILLIS = 400L
    }
}
