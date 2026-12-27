/*
 * SPDX-FileCopyrightText: 2026 Tsuyomi Contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package org.tsuyomi.shared.librarydomain

import kotlinx.coroutines.flow.Flow
import org.tsuyomi.shared.model.BookIdentity
import org.tsuyomi.shared.sourcecontract.SourceUpdateChapter
import org.tsuyomi.shared.sourcecontract.SourceUpdateProbeResult

/** Stable ownership of a result; not a live grant and never inferred from book membership. */
sealed interface UpdateResultScope {
    data object Public : UpdateResultScope
    data class Owner(val durableOwner: String) : UpdateResultScope {
        init { require(durableOwner.isNotBlank()) }
    }
}

data class UpdateReadAuthority(val scope: UpdateResultScope, val generation: String) {
    init { require(generation.isNotBlank()) }
}

/** An aligned mirror is an eligibility input, not authority to read chapters. */
data class UpdateMirrorMembership(val durableOwner: String, val alignment: String) {
    init { require(durableOwner.isNotBlank() && alignment.isNotBlank()) }
}

data class UpdateSourceAdmission(
    val read: UpdateReadAuthority?,
    val mirror: UpdateMirrorMembership? = null,
    val publicationStamp: String? = null,
    val unavailableReason: String? = null,
)

/** The app owns live admission and serializes it with source/credential retirement. */
interface UpdateAccess {
    val changes: Flow<Long>
    suspend fun current(sourceId: String): UpdateSourceAdmission?
    suspend fun <T> publish(action: suspend () -> T): T
}

/** null means all sources; an empty explicit set means none, never global. */
data class UpdateRequest(val sourceIds: Set<String>? = null) {
    fun includes(sourceId: String): Boolean = sourceIds?.contains(sourceId) ?: true
    fun covers(other: UpdateRequest): Boolean = sourceIds == null ||
        (other.sourceIds != null && sourceIds.containsAll(other.sourceIds))
}

/** A remote book captured at the beginning of an update session. */
data class UpdateCandidate(
    val identity: BookIdentity.Remote,
    val title: String,
    val eligible: Boolean = true,
    val reason: String? = null,
    val localPin: Boolean = true,
    val mirror: UpdateMirrorMembership? = null,
    val readAuthority: UpdateReadAuthority? = null,
)

/** Mirror discovery may be unavailable without invalidating independently pinned books. */
data class UpdateCandidateCapture(
    val books: List<UpdateCandidate>,
    val unavailableMirrors: Map<String, String> = emptyMap(),
) {
    init {
        require(unavailableMirrors.values.all(SAFE_UPDATE_REASON::matches)) { "Invalid mirror unavailable reason" }
    }
}

enum class UpdateCadence {
    OFF,
    HOURS_12,
    DAILY,
    DAYS_3,
    WEEKLY,
}

data class UpdatePolicy(
    val cadence: UpdateCadence = UpdateCadence.OFF,
    val unmeteredOnly: Boolean = false,
    val requiresCharging: Boolean = false,
    val batteryNotLow: Boolean = true,
    val includeRemoteFavorites: Boolean = true,
)

/** Exact unresolved chapter delta for one current trusted source anchor. */
data class UnresolvedUpdate(
    val identity: BookIdentity.Remote,
    val title: String,
    val anchor: String,
    val chapters: List<SourceUpdateChapter>,
    val newChapterIds: List<String>,
    val lastUpdatedDate: String?,
    val detectedAt: Long,
    val scope: UpdateResultScope = UpdateResultScope.Public,
    val revision: Long = 0L,
    val readGeneration: String = "",
)

data class UpdateSessionSummary(
    val id: String,
    val state: String,
    val total: Int,
    val completed: Int,
    val updated: Int,
    val failed: Int,
    val finishedAt: Long?,
    val reason: String? = null,
    val unavailableMirrorReasons: List<String> = emptyList(),
    /** All contributing sources, not just the currently loaded report page. */
    val reportSourceIds: Set<String> = emptySet(),
)
data class UpdateSessionItemSummary(
    val identity: BookIdentity.Remote,
    val title: String,
    val state: String,
    val reason: String?,
    val anchor: String?,
)


object UpdateSessionStates {
    const val QUEUED = "QUEUED"
    const val RUNNING = "RUNNING"
    const val COMPLETED = "COMPLETED"
    const val PARTIAL = "PARTIAL"
    const val FAILED = "FAILED"
    const val CANCELLED = "CANCELLED"
}
enum class UpdateRunOutcome {
    COMPLETED,
    /** A durable owner may be orphaned; retry after its lease can be recovered. */
    BUSY,
    RELINQUISHED,
    /** This process already owns the scan; finish this request without a follow-on retry. */
    COALESCED,
}


data class UpdateSnapshot(
    val updates: List<UnresolvedUpdate>,
    val session: UpdateSessionSummary?,
    val policy: UpdatePolicy,
    val excludedBooks: Set<BookIdentity.Remote>,
    val excludedSources: Set<String>,
    val sessionItems: List<UpdateSessionItemSummary> = emptyList(),
    val totalSessionItems: Int = sessionItems.size,
    val hasMoreSessionItems: Boolean = false,
    val sourcePublicationStamps: Map<String, String> = emptyMap(),
)
private val SAFE_UPDATE_REASON = Regex("^[a-z][a-z0-9._-]{0,127}$")

/** A source check either has signed-source evidence or a safe terminal source-unavailable reason. */
sealed interface UpdateProbeResult {
    data class Checked(val evidence: SourceUpdateProbeResult, val publication: UpdatePublicationLease) : UpdateProbeResult

    data class Unavailable(val identity: BookIdentity.Remote, val reason: String) : UpdateProbeResult {
        init {
            require(SAFE_UPDATE_REASON.matches(reason)) { "Invalid unavailable source reason" }
        }
    }
}


/** Host-only captured authority, never serialized or passed to a source extension. */
class UpdatePublicationLease(
    val identity: BookIdentity.Remote,
    val sourceVersion: String,
    val packageSha256: String,
    val sourceGeneration: Long,
    val capabilitySetFingerprint: String,
    val readAuthority: UpdateReadAuthority,
    private val publication: suspend (suspend () -> Boolean) -> Boolean,
    private val admission: suspend () -> Boolean,
) {
    init {
        require(sourceVersion.isNotBlank() && packageSha256.length == 64 && packageSha256.all { it in 'a'..'f' || it in '0'..'9' })
        require(sourceGeneration >= 0 && capabilitySetFingerprint.isNotBlank())
    }
    /** Checked inside the commit owner's transaction, including after the last staged write. */
    suspend fun isCurrent(): Boolean = admission()
    /** The application lifecycle owner surrounds the entire short durable commit, never transport. */
    suspend fun publish(commit: suspend () -> Boolean): Boolean = publication(commit)
    override fun toString(): String = "UpdatePublicationLease(redacted)"
}

/** Every checked result owns a captured publication lease; no detached validity Boolean. */
interface UpdateProbe {
    suspend fun check(candidate: UpdateCandidate, previousAnchor: String?): UpdateProbeResult
}

/** Opaque, short-lived, durable compare-and-set token returned after acknowledgement. */
data class UpdateUndo(val id: String, val identity: BookIdentity.Remote)

/** A fenced durable lease owned by one coordinator invocation. */
data class UpdateSessionLease(
    val id: String,
    val ownerToken: String,
    val expiresAt: Long,
)

/**
 * Durable storage protocol for trusted update baselines, current unresolved batches, bounded Undo,
 * and fenced scan reports. Implementations keep every state transition transactional.
 */
interface UpdateStore {
    val snapshots: Flow<UpdateSnapshot>

    /** Expands the bounded report for the current/recent session without hiding item outcomes. */
    suspend fun loadMoreSessionItems(): Boolean

    /** Queues abandoned running work; terminal sessions are never resumed. */
    suspend fun recoverExpiredSessions(now: Long)

    /** Returns null when another durable running session still owns the lane. */
    suspend fun startSession(
        id: String,
        trigger: String,
        candidates: List<UpdateCandidate>,
        now: Long,
        leaseExpiresAt: Long,
        unavailableMirrors: Map<String, String> = emptyMap(),
        request: UpdateRequest = UpdateRequest(),
    ): UpdateSessionLease?
    /** Claims only related pending work after current eligibility and scope admission. */
    suspend fun claimQueuedSession(now: Long, leaseExpiresAt: Long, request: UpdateRequest = UpdateRequest()): UpdateSessionLease?
    suspend fun coversActiveSession(now: Long, request: UpdateRequest): Boolean


    suspend fun previousAnchor(candidate: UpdateCandidate): String?
    suspend fun renewLease(lease: UpdateSessionLease, now: Long, leaseExpiresAt: Long): Boolean
    suspend fun canProbe(lease: UpdateSessionLease, candidate: UpdateCandidate, now: Long): Boolean
    suspend fun pendingCandidates(lease: UpdateSessionLease, limit: Int): List<UpdateCandidate>


    /** Records a candidate that became ineligible or excluded after the session was captured. */
    suspend fun recordSkipped(lease: UpdateSessionLease, candidate: UpdateCandidate, reason: String, now: Long): Boolean

    /**
     * Commits only while session/candidate and the captured publication authority remain current.
     * Admission runs inside the commit transaction before writes and after its final staged write;
     * retirement rolls all staged evidence back. False means deliberate discard, never replay.
     */
    suspend fun recordProbe(
        lease: UpdateSessionLease,
        candidate: UpdateCandidate,
        result: SourceUpdateProbeResult,
        now: Long,
        publication: UpdatePublicationLease,
    ): Boolean

    /** Records source unavailability without requiring package/version evidence that no longer exists. */
    suspend fun recordUnavailable(
        lease: UpdateSessionLease,
        candidate: UpdateCandidate,
        result: UpdateProbeResult.Unavailable,
        now: Long,
    ): Boolean

    suspend fun recordFailure(lease: UpdateSessionLease, candidate: UpdateCandidate, reason: String?, now: Long): Boolean
    /** Cancels the current running or queued session as an explicit user action. */
    suspend fun cancelActiveSession(now: Long): Boolean
    /** Cancels only the matching fenced lease; stale owners cannot cancel recovered work. */
    suspend fun cancelLease(lease: UpdateSessionLease, now: Long): Boolean
    /** Releases only the matching owner token, retaining pending items for a later claim. */
    suspend fun relinquishLease(lease: UpdateSessionLease, now: Long): Boolean
    /** Atomically cancels only the running or queued session with the advertised identifier. */
    suspend fun cancelSession(expectedSessionId: String, now: Long): Boolean
    suspend fun ignore(update: UnresolvedUpdate, admit: () -> Unit = {}): UpdateUndo?
    suspend fun undo(token: UpdateUndo, admit: () -> Unit = {}): Boolean
    /** True only if this acknowledgement removed the final pending chapter. */
    suspend fun reconcileCompleted(
        identity: BookIdentity.Remote,
        chapterIds: Set<String>,
        authority: UpdateReadAuthority,
        isCurrent: () -> Boolean = { true },
    ): Boolean

    suspend fun setPolicy(policy: UpdatePolicy)
    suspend fun excludeBook(identity: BookIdentity.Remote, excluded: Boolean)
    suspend fun excludeSource(sourceId: String, excluded: Boolean)
}
