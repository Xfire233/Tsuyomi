/*
 * SPDX-FileCopyrightText: 2026 Tsuyomi Contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package org.tsuyomi.core.security

import android.content.Context
import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Semaphore
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.ThreadContextElement
import kotlinx.coroutines.job
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.tsuyomi.shared.sourcecontract.HttpsOrigin
import org.tsuyomi.shared.sourcecontract.SourceId

/**
 * Source/origin-partitioned protected credential store. Files are rooted in noBackupFilesDir, are
 * opaque by name, and hold only a versioned AEAD record. It never uses Room, DataStore, or logs.
 */
class SourceCredentialStore(
    context: Context,
    private val aead: AeadPort = defaultAead,
    private val readPort: ReadPort = defaultRead,
) {
    private val directory: File = File(context.noBackupFilesDir, DIRECTORY_NAME).canonicalFile
    private val random = SecureRandom()
    private val lifecycle = lifecycles.computeIfAbsent(directory.path) { CredentialLifecycle() }
    private val privatePartitions = context.getSharedPreferences("source-private-partitions", Context.MODE_PRIVATE)

    private val handoverEnvelope = HandoverEnvelope(aead)
    val handoverChanges: StateFlow<Long> get() = lifecycle.handoverChanges

    fun privatePartition(sourceId: String): String = synchronized(lifecycle) {
        val state = handoverState(sourceId)
        if (state.kind != SourceCredentialHandoverKind.READY) unavailable()
        state.privatePartition ?: legacyPrivatePartition(sourceId)
    }

    /** Installer rollback preserves the old preference separately from the authenticated journal. */
    fun activationPrivatePartition(sourceId: String): String = withSnapshotAccess { legacyPrivatePartition(sourceId) }

    private fun legacyPrivatePartition(sourceId: String): String =
        privatePartitions.getString(sourceId, null) ?: freshGeneration().also { writeLegacyPrivatePartition(sourceId, it) }

    private fun writeLegacyPrivatePartition(sourceId: String, partition: String) {
        check(privatePartitions.edit().putString(sourceId, partition).commit())
        lifecycle.mutationCounter.incrementAndGet()
    }

    fun restorePrivatePartition(sourceId: String, partition: String) = withExclusiveAccess {
        writeLegacyPrivatePartition(sourceId, partition)
        advanceLegacyFence(sourceId)
    }

    fun retirePrivatePartition(sourceId: String) = withExclusiveAccess {
        if (legacyJournalAbsent(sourceId)) restorePrivatePartition(sourceId, freshGeneration())
    }

    /** UI status never waits for a publication/installer permit held across a suspension. */
    fun handoverState(sourceId: String): SourceCredentialHandoverState = synchronized(lifecycle) {
        val ownPermit = lifecycle.access.get()?.active == true
        val onMain = isMainThread()
        memoizedHandover(sourceId)?.takeIf { onMain || !it.needsRecovery }?.let {
            return@synchronized stateOf(sourceId, it)
        }
        val acquired = !ownPermit && lifecycle.permit.tryAcquire()
        if (!ownPermit && !acquired) {
            lifecycle.pendingContentionNotify = true
            return@synchronized SourceCredentialHandoverState(
                SourceCredentialHandoverKind.HANDOVER_PENDING,
                lifecycle.legacyFences.getOrPut(sourceId, ::freshGeneration),
                null,
                null,
                null,
            )
        }
        try { stateOf(sourceId, loadHandover(sourceId, recover = !onMain && (ownPermit || acquired))) }
        finally { if (acquired) releasePermit(wasMutating = false) }
    }

    fun beginHandover(binding: SourceCredentialHandoverBinding, expectedGeneration: String): String? = withExclusiveAccess {
        val state = currentHandoverState(binding.sourceId)
        if (state.generation != expectedGeneration || state.kind == SourceCredentialHandoverKind.PROMOTING) return@withExclusiveAccess null
        val generation = freshGeneration()
        saveHandover(HandoverJournal(binding.frozen(), freshGeneration(), SourceCredentialHandoverKind.HANDOVER_PENDING, generation))
        binding.origins.forEach { deleteTransportRefreshQuietly(handoverPartition(binding.sourceId, it)) }
        generation
    }

    fun completeHandover(
        binding: SourceCredentialHandoverBinding,
        generation: String,
        credentials: Map<String, ByteArray?>,
        requiresStableUid: Boolean,
    ): Boolean = withExclusiveAccess {
        val pending = matchingJournal(binding, generation, SourceCredentialHandoverKind.HANDOVER_PENDING)
            ?: return@withExclusiveAccess false
        // An interrupted plan can be recovered as-is or superseded, never edited into a new one.
        if (pending.target != null) return@withExclusiveAccess false
        require(credentials.keys == pending.binding.origins && credentials.values.any { it != null })
        stageHandover(pending, credentials, emptyMap(), requiresStableUid, renewCachePartition = true)
        true
    }

    fun requireReverification(binding: SourceCredentialHandoverBinding, expectedGeneration: String): Boolean = withExclusiveAccess {
        val memo = loadHandover(binding.sourceId)
        val state = stateOf(binding.sourceId, memo)
        if (state.generation != expectedGeneration || state.kind == SourceCredentialHandoverKind.PROMOTING) return@withExclusiveAccess false
        val previous = memo.journal
        saveHandover(HandoverJournal(previous?.binding ?: binding.frozen(),
            previous?.privatePartition ?: legacyPrivatePartition(binding.sourceId),
            SourceCredentialHandoverKind.REVERIFICATION_REQUIRED, freshGeneration()))
        (previous?.binding?.origins ?: binding.origins).forEach { deleteTransportRefreshQuietly(handoverPartition(binding.sourceId, it)) }
        true
    }

    fun clearHandover(
        binding: SourceCredentialHandoverBinding,
        expectedGeneration: String,
        additionalOrigins: Set<String> = emptySet(),
    ): Boolean = withExclusiveAccess {
        val current = currentHandoverState(binding.sourceId)
        if (current.generation != expectedGeneration || current.kind == SourceCredentialHandoverKind.PROMOTING) return@withExclusiveAccess false
        val origins = (current.binding?.origins.orEmpty() + binding.origins + additionalOrigins).map {
            require(HttpsOrigin(it).canonical == it)
            handoverPartition(binding.sourceId, it)
        }
        val generation = freshGeneration()
        val frozen = binding.frozen()
        saveHandover(HandoverJournal(frozen, freshGeneration(), SourceCredentialHandoverKind.READY, generation,
            target = HandoverTarget(generation, false, frozen.origins.associateWith { null })))
        origins.forEach {
            deleteLocked(it, retireLegacyPartition = false)
            invalidate(stagingFile(it))
        }
        syncHandoverDirectory()
        true
    }

    internal fun readySnapshots(
        sourceId: String,
        generation: String,
        origins: Set<HttpsOrigin>,
        publisher: String? = null,
    ): Map<HttpsOrigin, SourceCredentialSnapshot?>? =
        withSnapshotAccess {
            val memo = loadHandover(sourceId)
            val state = stateOf(sourceId, memo)
            if (state.kind != SourceCredentialHandoverKind.READY || state.generation != generation ||
                state.binding?.origins?.let { expected -> origins.size != expected.size || origins.any { it.canonical !in expected } } == true) {
                return@withSnapshotAccess null
            }
            var seenLegacyAccount: String? = null
            readSnapshotSet(origins) { origin ->
                val partition = SourceCredentialPartition(sourceId, origin)
                if (memo.missing) {
                    val snapshot = authenticatedSnapshot(partition) ?: return@readSnapshotSet null
                    if (publisher != null) {
                        val owner = readOwner(partition, snapshot.cachePartitionId)
                        if (owner != null) {
                            if (owner.publisher != publisher) unavailable()
                            if (seenLegacyAccount != null && seenLegacyAccount != owner.account) unavailable()
                            seenLegacyAccount = owner.account
                        }
                    }
                    copySnapshot(snapshot)
                } else readyRevision(memo, partition)?.let { checkedSnapshot(handoverPartition(sourceId, origin.canonical), it) }
            }
        }

    /** Only confirms an existing derivation over the caller's complete declared origin set.
     * A revision probe, an absent memo, or bytes authenticated by another AEAD never suffice. */
    fun matchesReadySnapshots(sourceId: String, generation: String, versions: Map<HttpsOrigin, String?>): Boolean =
        synchronized(lifecycle) {
            val memo = memoizedHandover(sourceId) ?: return@synchronized false
            if (memo.needsRecovery || memo.blocked || lifecycle.mutatingActive && lifecycle.access.get()?.active != true)
                return@synchronized false
            val state = stateOf(sourceId, memo)
            if (state.kind != SourceCredentialHandoverKind.READY || state.generation != generation) return@synchronized false
            val target = memo.journal?.target?.revisions
            if (!memo.missing && target?.size != versions.size) return@synchronized false
            versions.all { (origin, revision) ->
                val partition = SourceCredentialPartition(sourceId, origin)
                if (target != null && (!target.containsKey(origin.canonical) || target[origin.canonical] != revision)) false
                else if (revision != null) cachedSnapshot(partition)?.storageRevision == revision
                else target != null || lifecycle.snapshots[fileFor(partition).name] === CachedSnapshot.Absent
            }
        }

    /** Called only by the foreground account verifier; no ordinary lookup opens AWAITING_UID. */
    internal fun verificationSnapshots(binding: SourceCredentialHandoverBinding, generation: String): Map<String, SourceCredentialSnapshot?>? =
        withSnapshotAccess {
            val journal = matchingJournal(binding, generation, SourceCredentialHandoverKind.AWAITING_UID)
                ?: return@withSnapshotAccess null
            val revisions = requireNotNull(journal.target).revisions
            readSnapshotSet(revisions.keys) { origin ->
                revisions[origin]?.let { checkedSnapshot(handoverPartition(binding.sourceId, origin), it) }
            }
        }

    private fun checkedSnapshot(partition: SourceCredentialPartition, revision: String): SourceCredentialSnapshot = try {
        val snapshot = authenticatedSnapshot(partition)
        if (snapshot == null || snapshot.storageRevision != revision) unavailable()
        copySnapshot(snapshot)
    } catch (failure: CredentialStorageException) {
        forgetUnavailableHandover(partition.sourceId)
        throw failure
    }

    private fun forgetUnavailableHandover(sourceId: String) {
        lifecycle.handovers.remove(sourceId)
        markHandoverUnavailable(sourceId)
    }

    private inline fun <K> readSnapshotSet(keys: Set<K>, read: (K) -> SourceCredentialSnapshot?): Map<K, SourceCredentialSnapshot?> {
        val result = LinkedHashMap<K, SourceCredentialSnapshot?>()
        var complete = false
        try {
            for (key in keys) result[key] = read(key)
            complete = true
            return result
        } finally {
            if (!complete) result.values.forEach { it?.plaintext?.fill(0) }
        }
    }

    fun commitVerifiedUid(binding: SourceCredentialHandoverBinding, generation: String, uid: String): Boolean = withExclusiveAccess {
        require(validHandoverText(uid))
        val journal = matchingJournal(binding, generation, SourceCredentialHandoverKind.AWAITING_UID)
            ?: return@withExclusiveAccess false
        val target = requireNotNull(journal.target)
        if (!installed(target, binding.sourceId)) {
            forgetUnavailableHandover(binding.sourceId)
            return@withExclusiveAccess false
        }
        val next = freshGeneration()
        saveHandover(journal.copy(kind = SourceCredentialHandoverKind.READY, generation = next, stableUid = uid,
            target = target.copy(generation = next, requiresStableUid = false)))
        true
    }

    /** Renew the current credential generation without changing its authenticated ownership. */
    internal fun refreshReady(
        binding: SourceCredentialHandoverBinding,
        generation: String,
        credentials: Map<String, ByteArray?>,
    ): Boolean = withExclusiveAccess {
        val memo = loadHandover(binding.sourceId)
        val state = stateOf(binding.sourceId, memo)
        if (state.kind != SourceCredentialHandoverKind.READY || state.generation != generation ||
            state.binding != null && state.binding != binding) return@withExclusiveAccess false
        require(credentials.keys == binding.origins)
        if (credentials.values.none { it != null }) return@withExclusiveAccess false
        refreshReadyLocked(state, memo.journal, binding.sourceId, credentials)
    }

    private fun refreshReadyLocked(state: SourceCredentialHandoverState, existing: HandoverJournal?, sourceId: String,
        credentials: Map<String, ByteArray?>): Boolean {
        if (existing == null) {
            // Legacy maintenance remains legacy. Absence cannot delete a previously usable record.
            for ((origin, plaintext) in credentials) {
                if (plaintext == null && rawRevision(fileFor(handoverPartition(sourceId, origin))) != null) return false
            }
            credentials.forEach { (origin, plaintext) ->
                if (plaintext != null) {
                    val partition = handoverPartition(sourceId, origin)
                    if (authenticatedSnapshot(partition)?.plaintext?.contentEquals(plaintext) != true) {
                        writeHandoverFile(fileFor(partition), encryptCredential(partition, plaintext, existingCachePartitionId(partition)))
                        deleteTransportRefreshQuietly(partition)
                    }
                }
            }
            return true
        }
        val target = requireNotNull(existing.target)
        if (credentials.any { (origin, replacement) -> replacement == null && target.revisions[origin] != null }) return false
        val changed = credentials.filter { (origin, plaintext) ->
            plaintext != null && (target.revisions[origin] == null ||
                authenticatedSnapshot(handoverPartition(sourceId, origin))?.plaintext?.contentEquals(plaintext) != true)
        }
        if (changed.isEmpty()) return true
        val pending = existing.copy(kind = SourceCredentialHandoverKind.HANDOVER_PENDING, generation = freshGeneration(), target = null)
        stageHandover(pending, changed, target.revisions, requiresStableUid = false, renewCachePartition = false,
            uninterruptedGeneration = state.generation)
        return true
    }

    /** Installer-only, after verifying compatible same-publisher activation and capturing rollback. */
    fun rebindReadyHandover(binding: SourceCredentialHandoverBinding, expectedGeneration: String): Boolean = withExclusiveAccess {
        val memo = loadHandover(binding.sourceId)
        val current = memo.journal ?: return@withExclusiveAccess false
        val state = stateOf(binding.sourceId, memo)
        if (state.kind != SourceCredentialHandoverKind.READY || state.generation != expectedGeneration ||
            binding.publisherSha256 != current.binding.publisherSha256 || binding.origins != current.binding.origins) {
            return@withExclusiveAccess false
        }
        if (binding == current.binding) return@withExclusiveAccess true
        val generation = freshGeneration()
        saveHandover(current.copy(binding = binding.frozen(), generation = generation,
            target = requireNotNull(current.target).copy(generation = generation)))
        true
    }

    /** Called by the installer after capturing rollback and before its sole commit decision. */
    fun prepareSignerTransfer(
        oldBinding: SourceCredentialHandoverBinding,
        newBinding: SourceCredentialHandoverBinding,
        expectedGeneration: String,
        installationId: String,
        oldOwner: String,
        newOwner: String? = null,
    ): SourceCredentialTransferIntent? {
        require(oldBinding.sourceId == newBinding.sourceId && oldBinding.publisherSha256 != newBinding.publisherSha256 &&
            oldBinding.packageSha256 != newBinding.packageSha256 && validHandoverText(installationId))
        return prepareOwnerMove(oldBinding, newBinding, expectedGeneration, installationId, oldOwner, newOwner, null)
    }

    /** An admitted account read may promote this exact READY private session, never an interactive UID wait. */
    fun prepareAccountPromotion(binding: SourceCredentialHandoverBinding, expectedGeneration: String,
        privateOwner: String, verifiedUid: String): SourceCredentialTransferIntent? {
        require(validHandoverText(verifiedUid))
        return prepareOwnerMove(binding, binding, expectedGeneration, binding.packageSha256, privateOwner, null, verifiedUid)
    }

    private fun prepareOwnerMove(oldBinding: SourceCredentialHandoverBinding, newBinding: SourceCredentialHandoverBinding,
        expectedGeneration: String, installationId: String, oldOwner: String, newOwner: String?, verifiedUid: String?
    ): SourceCredentialTransferIntent? = withExclusiveAccess {
        val sourceId = oldBinding.sourceId
        val memo = loadHandover(sourceId)
        val state = stateOf(sourceId, memo)
        if (state.kind != SourceCredentialHandoverKind.READY || state.generation != expectedGeneration ||
            state.binding != null && state.binding != oldBinding) return@withExclusiveAccess null

        val old = oldBinding.frozen()
        val next = newBinding.frozen()
        val privatePartition = memo.journal?.privatePartition ?: legacyPrivatePartition(sourceId)
        val revisions = LinkedHashMap<String, String?>()
        var stableUid = memo.journal?.stableUid
        if (memo.missing) {
            // Only the exact old active package's declared set is eligible. A competing owner
            // binding is not absence and cannot be transferred under the active owner's ID.
            for (origin in old.origins) {
                val partition = handoverPartition(sourceId, origin)
                val snapshot = authenticatedSnapshot(partition)
                revisions[origin] = snapshot?.storageRevision
                if (snapshot == null) continue
                val ownerFile = File(directory, fileFor(partition).name + ".owner")
                if (Files.notExists(ownerFile.toPath(), NOFOLLOW_LINKS)) continue
                val owner = readOwner(partition, snapshot.cachePartitionId) ?: return@withExclusiveAccess null
                if (owner.publisher != old.publisherSha256 || stableUid != null && stableUid != owner.account) {
                    return@withExclusiveAccess null
                }
                stableUid = owner.account
            }
        } else revisions.putAll(requireNotNull(memo.journal?.target).revisions)

        val identity = stableUid?.let { "account:$it" } ?: "private:$privatePartition"
        if (oldOwner != transferOwner(old, identity)) return@withExclusiveAccess null
        if (verifiedUid != null && (stableUid != null || revisions.values.none { it != null })) return@withExclusiveAccess null
        val destinationOwner = transferOwner(next, verifiedUid?.let { "account:$it" } ?: identity)
        if (newOwner != null && newOwner != destinationOwner) return@withExclusiveAccess null
        val generation = freshGeneration()
        val target = HandoverTarget(generation, false, revisions)
        if (!installed(target, sourceId)) return@withExclusiveAccess null
        val plan = SignerTransferPlan(installationId, next, oldOwner, destinationOwner, SourceCredentialTransferStep.ROOM, memo.missing)
        saveHandover(HandoverJournal(old, privatePartition, SourceCredentialHandoverKind.PROMOTING, generation, verifiedUid ?: stableUid, target, plan))
        plan.intent(old, privatePartition, generation)
    }

    /** Discovery only; the installer must resolve rollback and verify the exact committed binding first. */
    fun pendingSignerTransfer(sourceId: String): SourceCredentialTransferIntent? = withSnapshotAccess {
        val memo = loadHandover(sourceId)
        val state = stateOf(sourceId, memo)
        signerIntent(memo.journal, state)
    }

    /** Advance the exact intent after the installer completes its current idempotent step. */
    fun advanceSignerTransfer(intent: SourceCredentialTransferIntent): SourceCredentialTransferIntent? = withExclusiveAccess {
        val journal = matchingSignerTransfer(intent) ?: return@withExclusiveAccess null
        val step = when (intent.step) {
            SourceCredentialTransferStep.ROOM -> SourceCredentialTransferStep.NORMALIZED
            SourceCredentialTransferStep.NORMALIZED -> SourceCredentialTransferStep.COVERS
            SourceCredentialTransferStep.COVERS -> SourceCredentialTransferStep.CREDENTIALS
            SourceCredentialTransferStep.CREDENTIALS -> return@withExclusiveAccess null
        }
        val plan = requireNotNull(journal.transfer).copy(step = step)
        val generation = freshGeneration()
        saveHandover(journal.copy(generation = generation, target = requireNotNull(journal.target).copy(generation = generation), transfer = plan))
        plan.intent(journal.binding, journal.privatePartition, generation)
    }

    /** Publish only the old authenticated origin set still declared by the committed successor. */
    fun finishSignerTransfer(
        intent: SourceCredentialTransferIntent,
        uninterruptedGeneration: String? = null,
    ): Boolean = withExclusiveAccess {
        if (intent.step != SourceCredentialTransferStep.CREDENTIALS) return@withExclusiveAccess false
        val journal = matchingSignerTransfer(intent) ?: return@withExclusiveAccess false
        val previous = requireNotNull(journal.target)
        val next = requireNotNull(journal.transfer).newBinding
        val generation = if (uninterruptedGeneration != null) {
            require(validHandoverText(uninterruptedGeneration) && next == journal.binding)
            uninterruptedGeneration
        } else freshGeneration()
        val target = HandoverTarget(generation, false, next.origins.associateWith { previous.revisions[it] })
        if (!installed(target, next.sourceId)) return@withExclusiveAccess false
        saveHandover(HandoverJournal(next, journal.privatePartition, SourceCredentialHandoverKind.READY,
            generation, journal.stableUid, target))
        true
    }

    private fun matchingSignerTransfer(intent: SourceCredentialTransferIntent): HandoverJournal? {
        val sourceId = intent.oldBinding.sourceId
        val memo = loadHandover(sourceId)
        return memo.journal.takeIf { signerIntent(it, stateOf(sourceId, memo)) == intent }
    }

    private fun signerIntent(journal: HandoverJournal?, state: SourceCredentialHandoverState): SourceCredentialTransferIntent? {
        if (state.kind != SourceCredentialHandoverKind.PROMOTING || journal == null) return null
        return journal.transfer?.intent(journal.binding, journal.privatePartition, state.generation)
    }

    private fun transferOwner(binding: SourceCredentialHandoverBinding, identity: String): String =
        sha256("source-owner-v1\u0000${binding.sourceId}\u0000${binding.publisherSha256}\u0000$identity".encodeToByteArray())

    /** Raw encrypted installer custody only. Null means the source really has no journal. */
    fun handoverActivationSnapshot(
        sourceId: String,
        fallbackBinding: SourceCredentialHandoverBinding? = null,
    ): ByteArray? = withSnapshotAccess {
        SourceId(sourceId)
        val memo = loadHandover(sourceId)
        if (memo.missing) return@withSnapshotAccess null
        val journal = memo.journal
        if (journal == null) {
            if (!memo.corrupt || fallbackBinding == null) unavailable()
            return@withSnapshotAccess handoverEnvelope.encode(
                HandoverJournal(
                    fallbackBinding.frozen(),
                    legacyPrivatePartition(sourceId),
                    SourceCredentialHandoverKind.REVERIFICATION_REQUIRED,
                    freshGeneration(),
                ),
            )
        }
        if (journal.kind == SourceCredentialHandoverKind.PROMOTING) unavailable()
        // Installer snapshots omit stage files. If a staged plan could not recover under the
        // permit, its stage files are absent; downgrade the rollback snapshot to fail-closed
        // REVERIFICATION_REQUIRED so install/update/clear recovery is never permanently blocked.
        if (journal.kind == SourceCredentialHandoverKind.HANDOVER_PENDING && journal.target != null) {
            return@withSnapshotAccess handoverEnvelope.encode(
                HandoverJournal(
                    journal.binding,
                    journal.privatePartition,
                    SourceCredentialHandoverKind.REVERIFICATION_REQUIRED,
                    freshGeneration(),
                ),
            )
        }
        val encoded = readIfPresent(handoverFile(sourceId), HandoverEnvelope.MAX_BYTES) ?: unavailable()
        handoverEnvelope.decode(sourceId, encoded)
        encoded
    }

    /** Uninstall recovery: removes only a corrupt or unrecoverably stuck journal and its records. */
    fun clearCorruptHandoverIfNeeded(sourceId: String, origins: Collection<HttpsOrigin>): Boolean = withExclusiveAccess {
        SourceId(sourceId)
        val memo = loadHandover(sourceId, recover = true)
        val stuckPending = memo.journal?.let {
            it.kind == SourceCredentialHandoverKind.HANDOVER_PENDING && it.target != null
        } == true
        if (!memo.corrupt && !stuckPending) return@withExclusiveAccess false
        val allOrigins = (memo.journal?.binding?.origins.orEmpty().map(::HttpsOrigin) + origins)
        allOrigins.distinctBy { it.value }.forEach { origin ->
            val partition = SourceCredentialPartition(sourceId, origin)
            deleteLocked(partition, retireLegacyPartition = false)
            invalidate(stagingFile(partition))
        }
        allOrigins.map { it.canonical }.distinct().forEach { canonical ->
            val partition = handoverPartition(sourceId, canonical)
            deleteLocked(partition, retireLegacyPartition = false)
            invalidate(stagingFile(partition))
        }
        invalidate(handoverFile(sourceId))
        lifecycle.handovers.remove(sourceId)
        lifecycle.unavailableHandovers.remove(sourceId)
        lifecycle.reboundFences.remove(sourceId)
        writeLegacyPrivatePartition(sourceId, freshGeneration())
        advanceLegacyFence(sourceId)
        syncHandoverDirectory()
        true
    }

    /** Restore the journal last, after restoring its origin records; never restore a live fence. */
    fun restoreHandoverActivationSnapshot(sourceId: String, snapshot: ByteArray?) = withExclusiveAccess {
        SourceId(sourceId)
        if (snapshot == null) {
            invalidate(handoverFile(sourceId))
            lifecycle.handovers.remove(sourceId)
            lifecycle.unavailableHandovers.remove(sourceId)
            lifecycle.reboundFences.remove(sourceId)
            advanceLegacyFence(sourceId)
            syncHandoverDirectory()
        } else {
            val saved = handoverEnvelope.decode(sourceId, snapshot)
            val generation = freshGeneration()
            val target = saved.target?.let {
                it.copy(generation = if (saved.kind == SourceCredentialHandoverKind.HANDOVER_PENDING) freshGeneration() else generation)
            }
            saveHandover(saved.copy(generation = generation, target = target), checkInstalled = true)
        }
    }

    private class HandoverMemo(
        val aead: AeadPort,
        val journal: HandoverJournal? = null,
        val missing: Boolean = false,
        val blocked: Boolean = false,
        val corrupt: Boolean = false,
        val needsRecovery: Boolean = false,
    )

    private fun memoizedHandover(sourceId: String): HandoverMemo? = lifecycle.handovers[sourceId]
        ?.takeIf { readPort === defaultRead && (it.missing || it.aead === aead) }

    private fun currentHandoverState(sourceId: String): SourceCredentialHandoverState = stateOf(sourceId, loadHandover(sourceId))

    private fun stateOf(sourceId: String, memo: HandoverMemo): SourceCredentialHandoverState {
        if (memo.blocked) {
            markHandoverUnavailable(sourceId)
            return SourceCredentialHandoverState(SourceCredentialHandoverKind.REVERIFICATION_REQUIRED,
                lifecycle.legacyFences.getValue(sourceId), memo.journal?.binding, null, null)
        }
        val recovered = lifecycle.unavailableHandovers.remove(sourceId)
        return memo.journal?.let { journal ->
            if (recovered) {
                // A read/authentication failure may disappear without changing the disk bytes.
                // Do not revive any lease that predated the observed denial.
                lifecycle.reboundFences[sourceId] = journal.generation to freshGeneration()
                advanceLegacyFence(sourceId)
            }
            val issued = lifecycle.reboundFences[sourceId]?.takeIf { it.first == journal.generation }?.second
            if (issued != null) journal.state.copy(generation = issued) else journal.state
        } ?: run {
            if (recovered) advanceLegacyFence(sourceId)
            SourceCredentialHandoverState(SourceCredentialHandoverKind.READY,
                lifecycle.legacyFences.getOrPut(sourceId, ::freshGeneration), null, null, null)
        }
    }

    private fun loadHandover(sourceId: String, recover: Boolean = true): HandoverMemo {
        SourceId(sourceId)
        val cached = memoizedHandover(sourceId)
        if (cached != null && (!recover || !cached.needsRecovery)) return cached
        val journal = cached?.journal ?: try {
            val bytes = readIfPresent(handoverFile(sourceId), HandoverEnvelope.MAX_BYTES)
            if (bytes == null) return HandoverMemo(aead, missing = true).also { rememberHandover(sourceId, it) }
            handoverEnvelope.decode(sourceId, bytes)
        } catch (failure: CredentialStorageException) {
            // Never delete the denial record or infer legacy from failed IO/authentication.
            return HandoverMemo(
                aead,
                blocked = true,
                corrupt = failure.error == CredentialStorageError.CORRUPT_OR_UNAUTHENTICATED,
            ).also { markHandoverUnavailable(sourceId) }
        }
        val target = journal.target
        var recoveryStillNeeded = journal.kind == SourceCredentialHandoverKind.HANDOVER_PENDING && target != null
        if (recover && recoveryStillNeeded) {
            try {
                if (installStaged(journal)) return HandoverMemo(aead, journal.activate())
                recoveryStillNeeded = false
            } catch (_: CredentialStorageException) {
                // The authenticated pending journal still prohibits normal reads and writes.
            }
        }
        val blocked = target != null && (journal.kind == SourceCredentialHandoverKind.READY ||
            journal.kind == SourceCredentialHandoverKind.AWAITING_UID) && !installed(target, sourceId)
        return HandoverMemo(aead, journal, blocked = blocked, needsRecovery = recoveryStillNeeded).also {
            if (blocked) markHandoverUnavailable(sourceId)
            else rememberHandover(sourceId, it)
        }
    }

    private fun matchingJournal(binding: SourceCredentialHandoverBinding, generation: String, kind: SourceCredentialHandoverKind): HandoverJournal? {
        val memo = loadHandover(binding.sourceId)
        val state = stateOf(binding.sourceId, memo)
        return memo.journal.takeIf { state.kind == kind && state.generation == generation && state.binding == binding }
    }

    private fun markHandoverUnavailable(sourceId: String) {
        if (lifecycle.unavailableHandovers.add(sourceId)) advanceLegacyFence(sourceId)
    }

    private fun legacyOwnerAllowed(partition: SourceCredentialPartition): Boolean = legacyJournalAbsent(partition.sourceId)

    private fun legacyJournalAbsent(sourceId: String): Boolean {
        memoizedHandover(sourceId)?.let { return it.missing }
        if (!Files.notExists(handoverFile(sourceId).toPath(), NOFOLLOW_LINKS)) return false
        rememberHandover(sourceId, HandoverMemo(aead, missing = true))
        return true
    }

    private fun rememberHandover(sourceId: String, memo: HandoverMemo) {
        if (readPort === defaultRead) lifecycle.handovers[sourceId] = memo
    }

    private fun stageHandover(
        pending: HandoverJournal,
        changes: Map<String, ByteArray?>,
        oldRevisions: Map<String, String?>,
        requiresStableUid: Boolean,
        renewCachePartition: Boolean,
        uninterruptedGeneration: String? = null,
    ) {
        val revisions = pending.binding.origins.associateWith { origin ->
            if (origin !in changes) oldRevisions[origin] else changes[origin]?.let { plaintext ->
                val partition = handoverPartition(pending.binding.sourceId, origin)
                val cacheId = if (renewCachePartition || oldRevisions[origin] == null) null else existingCachePartitionId(partition)
                val encoded = encryptCredential(partition, plaintext, cacheId)
                writeHandoverFile(stagingFile(partition), encoded)
                sha256(encoded)
            }
        }
        val staged = pending.copy(target = HandoverTarget(freshGeneration(), requiresStableUid, revisions))
        saveHandover(staged, memoize = false)
        if (!installStaged(staged, uninterruptedGeneration)) unavailable()
    }

    /** Authenticate the entire planned file set before installing any of its staged origins. */
    private fun installStaged(journal: HandoverJournal, uninterruptedGeneration: String? = null): Boolean {
        val target = requireNotNull(journal.target)
        val moves = ArrayList<Pair<File, File>>()
        for ((origin, revision) in target.revisions) {
            if (revision == null) continue
            val partition = handoverPartition(journal.binding.sourceId, origin)
            val destination = fileFor(partition)
            if (rawRevision(destination) == revision) continue
            val stage = stagingFile(partition)
            if (rawRevision(stage) != revision) return false
            moves += stage to destination
        }
        for ((stage, destination) in moves) {
            forget(destination)
            try {
                Files.move(stage.toPath(), destination.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
            } catch (_: IOException) { unavailable() }
            deleteQuietly(File(directory, destination.name + ".refresh"))
        }
        val active = journal.activate()
        // An uninterrupted refresh is invisible as an ownership handover. If it was interrupted,
        // recovery uses the fresh generation in the journal rather than resurrecting the old fence.
        saveHandover(if (uninterruptedGeneration == null) active else active.copy(generation = uninterruptedGeneration,
            target = target.copy(generation = uninterruptedGeneration)))
        return true
    }

    private fun installed(target: HandoverTarget, sourceId: String): Boolean = try {
        target.revisions.all { (origin, revision) -> revision == null || rawRevision(fileFor(handoverPartition(sourceId, origin))) == revision }
    } catch (_: CredentialStorageException) { false }

    private fun saveHandover(journal: HandoverJournal, memoize: Boolean = true, checkInstalled: Boolean = false) {
        val sourceId = journal.binding.sourceId
        val encoded = handoverEnvelope.encode(journal)
        lifecycle.handovers.remove(sourceId)
        try {
            writeHandoverFile(handoverFile(sourceId), encoded)
            syncHandoverDirectory()
            lifecycle.unavailableHandovers.remove(sourceId)
            lifecycle.reboundFences.remove(sourceId)
            if (memoize && (!checkInstalled || journal.target == null ||
                    journal.kind != SourceCredentialHandoverKind.HANDOVER_PENDING && installed(journal.target, sourceId))) {
                rememberHandover(sourceId, HandoverMemo(aead, journal))
            }
        } finally {
            lifecycle.mutationCounter.incrementAndGet()
            advanceLegacyFence(sourceId)
        }
    }

    private fun writeHandoverFile(file: File, bytes: ByteArray) {
        try { writeAtomically(file, bytes) } catch (_: IOException) { unavailable() }
    }

    private fun syncHandoverDirectory() {
        val androidRuntime = System.getProperty("java.vm.name", "")?.contains("Dalvik", ignoreCase = true) == true ||
            System.getProperty("java.runtime.name", "")?.contains("Android", ignoreCase = true) == true
        if (!androidRuntime) return
        try {
            val descriptor = Os.open(directory.path, OsConstants.O_RDONLY, 0)
            try {
                if (!OsConstants.S_ISDIR(Os.fstat(descriptor).st_mode)) unavailable()
                Os.fsync(descriptor)
            } finally { Os.close(descriptor) }
        } catch (_: ErrnoException) { unavailable() }
    }

    private fun stagingFile(partition: SourceCredentialPartition): File = File(directory, fileFor(partition).name + ".stage")
    private fun handoverFile(sourceId: String): File = File(directory, sha256(sourceId.encodeToByteArray()) + ".handover")
    private fun handoverPartition(sourceId: String, origin: String) = SourceCredentialPartition(sourceId, HttpsOrigin(origin))
    private fun rawRevision(file: File): String? = readIfPresent(file, MAX_RECORD_BYTES)?.let(::sha256)

    private fun readIfPresent(file: File, maxBytes: Int): ByteArray? {
        val path = file.toPath()
        if (Files.notExists(path, NOFOLLOW_LINKS)) return null
        if (Files.isSymbolicLink(path)) throw CredentialStorageException(CredentialStorageError.CORRUPT_OR_UNAUTHENTICATED)
        val length = try { Files.size(path) } catch (_: IOException) { unavailable() }
        if (length !in 1L..maxBytes.toLong()) throw CredentialStorageException(CredentialStorageError.CORRUPT_OR_UNAUTHENTICATED)
        return readRecord(file).also { if (it.size.toLong() != length) unavailable() }
    }

    private fun freshGeneration(): String = UUID.randomUUID().toString()
    private fun advanceLegacyFence(sourceId: String) {
        lifecycle.legacyFences[sourceId] = freshGeneration()
        lifecycle.mutationCounter.incrementAndGet()
        lifecycle.handoverUpdates.value += 1
    }

    private fun unavailable(): Nothing = throw CredentialStorageException(CredentialStorageError.UNAVAILABLE)

    /** All store instances share this directory owner, including replacement and corrupt deletion. */
    fun <T> withExclusiveAccess(block: () -> T): T {
        val current = lifecycle.access.get()
        if (current?.active == true) {
            check(current.mutating) { "Cannot acquire exclusive credential mutation inside snapshot or publication access" }
            return synchronized(lifecycle) { block() }
        }
        lifecycle.permit.acquire()
        synchronized(lifecycle) { lifecycle.mutatingActive = true }
        lifecycle.access.set(lifecycle.synchronousAccess)
        try { return synchronized(lifecycle) { block() } }
        finally { lifecycle.access.remove(); releasePermit(wasMutating = true) }
    }
    /** Cold reads and corrupt cleanup share the directory's IO exclusion with credential writers. */
    internal fun <T> withSnapshotAccess(block: () -> T): T {
        if (lifecycle.access.get()?.active == true) return synchronized(lifecycle) { block() }
        lifecycle.permit.acquire()
        lifecycle.access.set(CredentialAccess())
        try { return synchronized(lifecycle) { block() } }
        finally { lifecycle.access.remove(); releasePermit(wasMutating = false) }
    }


    /** Acquire/release on IO so a synchronous browser writer cannot block the releasing UI thread. */
    suspend fun <T> withPublication(block: suspend () -> T): T = withAccess(false, block)

    /** Existing custody owner also serializes the installer snapshot/activation/rollback window. */
    suspend fun <T> withMutation(block: suspend () -> T): T = withAccess(true, block)

    private suspend fun <T> withAccess(mutating: Boolean, block: suspend () -> T): T {
        return withContext(Dispatchers.IO) {
            currentCoroutineContext().ensureActive()
            val access = CredentialAccess(currentCoroutineContext().job, mutating)
            lifecycle.permit.acquire()
            if (mutating) synchronized(lifecycle) { lifecycle.mutatingActive = true }
            try {
                currentCoroutineContext().ensureActive()
                withContext(PublicationContext(lifecycle, access)) { block() }
            } finally {
                access.active = false
                releasePermit(wasMutating = mutating)
            }
        }
    }

    private fun releasePermit(wasMutating: Boolean) {
        val notify = synchronized(lifecycle) {
            if (wasMutating) {
                lifecycle.mutatingActive = false
                lifecycle.mutationCounter.incrementAndGet()
            }
            lifecycle.pendingContentionNotify.also { if (it) lifecycle.pendingContentionNotify = false }
        }
        lifecycle.permit.release()
        if (notify) lifecycle.handoverUpdates.value += 1
    }

    private fun isMainThread(): Boolean = try {
        android.os.Looper.myLooper() === android.os.Looper.getMainLooper()
    } catch (_: Throwable) {
        false
    }

    private class CredentialAccess(val owner: Job? = null, val mutating: Boolean = false) {
        @Volatile
        var active = true
    }
    private class CredentialLifecycle : CoroutineContext.Key<PublicationContext> {
        val permit = Semaphore(1)
        val access = ThreadLocal<CredentialAccess?>()
        val synchronousAccess = CredentialAccess(mutating = true)
        @Volatile var mutatingActive = false
        @Volatile var pendingContentionNotify = false
        val snapshots = HashMap<String, CachedSnapshot>()
        val owners = HashMap<String, CachedOwner>()
        val revisions = HashMap<String, String?>()
        val files = HashMap<SourceCredentialPartition, File>()
        val handovers = HashMap<String, HandoverMemo>()
        val legacyFences = HashMap<String, String>()
        val unavailableHandovers = HashSet<String>()
        val reboundFences = HashMap<String, Pair<String, String>>()
        val handoverUpdates = MutableStateFlow(0L)
        val handoverChanges = handoverUpdates.asStateFlow()
        val mutationCounter = AtomicLong(0L)
    }

    val mutationEpoch: Long get() = lifecycle.mutationCounter.get()

    /** A copied context on a foreign writer Job has no snapshot/cleanup access to this owner. */
    private class PublicationContext(private val lifecycle: CredentialLifecycle, private val access: CredentialAccess) :
        ThreadContextElement<CredentialAccess?>, AbstractCoroutineContextElement(lifecycle) {
        @OptIn(ExperimentalCoroutinesApi::class)
        override fun updateThreadContext(context: CoroutineContext): CredentialAccess? {
            val previous = lifecycle.access.get()
            var job = context[Job]
            while (job != null && job !== access.owner) job = job.parent
            lifecycle.access.set(access.takeIf { it.active && job === it.owner })
            return previous
        }
        override fun restoreThreadContext(context: CoroutineContext, oldState: CredentialAccess?) {
            lifecycle.access.set(oldState)
        }
    }

    private sealed interface CachedSnapshot {
        class Present(val aead: AeadPort, val snapshot: SourceCredentialSnapshot) : CachedSnapshot
        data object Absent : CachedSnapshot
    }
    private sealed interface CachedOwner {
        class Present(
            val aead: AeadPort,
            val custody: String,
            val publisher: String,
            val account: String,
            val legacy: Boolean,
        ) : CachedOwner
        data object Absent : CachedOwner
    }

    /** Custom read ports deliberately bypass memoization so injected IO failures stay observable. */
    fun interface ReadPort { fun readBytes(file: File): ByteArray }

    private fun clearMemo() {
        lifecycle.snapshots.values.forEach { (it as? CachedSnapshot.Present)?.snapshot?.plaintext?.fill(0) }
        lifecycle.snapshots.clear()
        lifecycle.owners.clear()
        lifecycle.revisions.clear()
        lifecycle.handovers.clear()
    }

    /** Invalidate shared memos after an out-of-band credential-file change, without touching files. */
    fun invalidateMemoryCache(partition: SourceCredentialPartition? = null) = withSnapshotAccess {
        if (partition == null) clearMemo() else {
            forget(fileFor(partition))
            lifecycle.handovers.remove(partition.sourceId)
        }
        lifecycle.mutationCounter.incrementAndGet()
    }

    private fun forget(file: File) {
        (lifecycle.snapshots.remove(file.name) as? CachedSnapshot.Present)?.snapshot?.plaintext?.fill(0)
        lifecycle.revisions.remove(file.name)
        lifecycle.owners.remove(file.name)
        lifecycle.owners.remove(file.name + ".owner")
    }

    init {
        require(directory.isDirectory || directory.mkdirs() || directory.isDirectory) { "Credential storage is unavailable" }
        require(isInside(context.noBackupFilesDir.canonicalFile, directory)) { "Credential storage is unavailable" }
    }

    /**
     * Writes one partition. The record carries a stable cache partition id that every later write
     * reuses, so a credential refresh (for example a rotated challenge cookie) can no longer orphan
     * credential-bound caches. [renewCachePartition] mints a fresh id when the credential identity
     * itself changed, which keeps partitions isolated across logins.
     */
    fun put(
        partition: SourceCredentialPartition,
        plaintext: ByteArray,
        renewCachePartition: Boolean = false,
    ): Unit = withExclusiveAccess {
        if (!legacyJournalAbsent(partition.sourceId)) unavailable()
        val cacheId = if (renewCachePartition) null else existingCachePartitionId(partition)
        writeHandoverFile(fileFor(partition), encryptCredential(partition, plaintext, cacheId))
        deleteTransportRefreshQuietly(partition)
        if (renewCachePartition) {
            writeLegacyPrivatePartition(partition.sourceId, freshGeneration())
            advanceLegacyFence(partition.sourceId)
        }
    }

    private fun encryptCredential(partition: SourceCredentialPartition, plaintext: ByteArray, cacheId: ByteArray?): ByteArray {
        require(plaintext.size <= MAX_PLAINTEXT_BYTES) { "Credential payload exceeds storage limit" }
        val cachePartitionId = cacheId ?: ByteArray(CREDENTIAL_CACHE_PARTITION_BYTES).also(random::nextBytes)
        val encrypted = aead.encrypt(plaintext, partition.aad(CREDENTIAL_PARTITIONED_SCHEMA_VERSION, cachePartitionId))
        if (encrypted.iv.size != GCM_IV_BYTES || encrypted.ciphertext.size !in 16..MAX_CIPHERTEXT_BYTES) unavailable()
        return CredentialRecord(CREDENTIAL_PARTITIONED_SCHEMA_VERSION, encrypted.iv, encrypted.ciphertext, cachePartitionId).encode()
    }

    private fun existingCachePartitionId(partition: SourceCredentialPartition): ByteArray? {
        val source = fileFor(partition)
        if (!source.exists()) return null
        return runCatching { CredentialRecord.decode(readRecord(source)) }
            .getOrNull()
            ?.cachePartitionId
    }

    /** Returns the decrypted value together with an opaque revision for credential-bound caches. */
    fun getSnapshot(partition: SourceCredentialPartition): SourceCredentialSnapshot? {
        synchronized(lifecycle) {
            val memo = memoizedHandover(partition.sourceId)
            if (memo != null) {
                val revision = readyRevision(memo, partition)
                if (!memo.missing && revision == null) return null
                val lookup = if (memo.missing) partition else handoverPartition(partition.sourceId, partition.origin.canonical)
                cachedSnapshot(lookup)?.let { if (memo.missing || it.storageRevision == revision) return copySnapshot(it) }
                if (memo.missing && lifecycle.snapshots[fileFor(partition).name] === CachedSnapshot.Absent) return null
            }
        }
        return withSnapshotAccess {
            val memo = loadHandover(partition.sourceId)
            if (memo.missing) authenticatedSnapshot(partition)?.let(::copySnapshot)
            else readyRevision(memo, partition)?.let { checkedSnapshot(handoverPartition(partition.sourceId, partition.origin.canonical), it) }
        }
    }

    /**
     * Stores an encrypted same-session transport cookie refresh (e.g. rotated WAF clearance)
     * bound by AAD to the current authenticated handover generation and base `.record` revision,
     * without modifying `.record` or retiring active live sessions.
     */
    fun putTransportRefresh(
        partition: SourceCredentialPartition,
        expectedGeneration: String,
        expectedBaseRevision: String,
        plaintext: ByteArray,
    ): Boolean = withExclusiveAccess {
        require(plaintext.size <= MAX_PLAINTEXT_BYTES) { "Credential payload exceeds storage limit" }
        val memo = loadHandover(partition.sourceId)
        val state = stateOf(partition.sourceId, memo)
        if (state.kind != SourceCredentialHandoverKind.READY || state.generation != expectedGeneration) {
            return@withExclusiveAccess false
        }
        val lookup = if (memo.missing) partition else handoverPartition(partition.sourceId, partition.origin.canonical)
        val currentBaseRevision = if (memo.missing) rawRevision(fileFor(lookup)) else readyRevision(memo, partition)
        if (currentBaseRevision == null || currentBaseRevision != expectedBaseRevision) {
            return@withExclusiveAccess false
        }
        val scopeKey = transportRefreshScopeKey(memo, partition.sourceId)
        val encrypted = aead.encrypt(plaintext, lookup.transportRefreshAad(scopeKey, expectedBaseRevision))
        if (encrypted.iv.size != GCM_IV_BYTES || encrypted.ciphertext.size !in 16..MAX_CIPHERTEXT_BYTES) unavailable()
        val encoded = CredentialRecord(CREDENTIAL_SCHEMA_VERSION, encrypted.iv, encrypted.ciphertext, null).encode()
        writeHandoverFile(transportRefreshFile(lookup), encoded)
        true
    }

    /**
     * Returns the decrypted same-session transport cookie refresh if authenticated against the
     * active generation and base `.record` revision; clears stale/unauthenticatable sidecars
     * without touching the base `.record`.
     */
    fun getTransportRefresh(partition: SourceCredentialPartition): ByteArray? = withSnapshotAccess {
        val memo = loadHandover(partition.sourceId)
        val state = stateOf(partition.sourceId, memo)
        if (state.kind != SourceCredentialHandoverKind.READY) return@withSnapshotAccess null
        val lookup = if (memo.missing) partition else handoverPartition(partition.sourceId, partition.origin.canonical)
        val baseRevision = (if (memo.missing) rawRevision(fileFor(lookup)) else readyRevision(memo, partition))
            ?: return@withSnapshotAccess null
        val refreshFile = transportRefreshFile(lookup)
        if (Files.notExists(refreshFile.toPath())) return@withSnapshotAccess null
        val scopeKey = transportRefreshScopeKey(memo, partition.sourceId)
        try {
            val encoded = readRecord(refreshFile)
            val record = CredentialRecord.decode(encoded)
            if (record.schemaVersion != CREDENTIAL_SCHEMA_VERSION || record.cachePartitionId != null) {
                deleteQuietly(refreshFile)
                return@withSnapshotAccess null
            }
            aead.decrypt(AeadCiphertext(record.iv, record.ciphertext), lookup.transportRefreshAad(scopeKey, baseRevision))
        } catch (_: IOException) {
            deleteQuietly(refreshFile)
            null
        } catch (failure: CredentialStorageException) {
            if (failure.error == CredentialStorageError.CORRUPT_OR_UNAUTHENTICATED) {
                deleteQuietly(refreshFile)
                null
            } else throw failure
        }
    }

    private fun transportRefreshScopeKey(memo: HandoverMemo, sourceId: String): String =
        memo.journal?.let { "journal:${it.generation}" } ?: "legacy:${legacyPrivatePartition(sourceId)}"

    private fun transportRefreshFile(partition: SourceCredentialPartition): File =
        File(directory, fileFor(partition).name + ".refresh")

    private fun deleteTransportRefreshQuietly(partition: SourceCredentialPartition) {
        deleteQuietly(transportRefreshFile(partition))
    }

    private fun deleteQuietly(file: File) {
        if (file.exists() && file.delete()) {
            lifecycle.mutationCounter.incrementAndGet()
        }
    }

    private fun readyRevision(memo: HandoverMemo, partition: SourceCredentialPartition): String? =
        memo.takeUnless { it.blocked }?.journal?.takeIf { it.kind == SourceCredentialHandoverKind.READY }
            ?.target?.revisions?.get(partition.origin.canonical)
    private fun copySnapshot(snapshot: SourceCredentialSnapshot) = SourceCredentialSnapshot(
        snapshot.plaintext.copyOf(), snapshot.cachePartitionId, snapshot.storageRevision,
    )

    private fun cachedSnapshot(partition: SourceCredentialPartition): SourceCredentialSnapshot? =
        if (readPort !== defaultRead) null else
            (lifecycle.snapshots[fileFor(partition).name] as? CachedSnapshot.Present)
                ?.takeIf { it.aead === aead }?.snapshot

    private fun authenticatedSnapshot(partition: SourceCredentialPartition): SourceCredentialSnapshot? {
        cachedSnapshot(partition)?.let { return it }
        val source = fileFor(partition)
        if (readPort === defaultRead && lifecycle.snapshots[source.name] === CachedSnapshot.Absent) return null
        if (Files.notExists(source.toPath())) {
            forget(source)
            if (readPort === defaultRead) {
                lifecycle.snapshots[source.name] = CachedSnapshot.Absent
                lifecycle.revisions[source.name] = null
            }
            return null
        }
        val encoded = readRecord(source)
        val record = try {
            CredentialRecord.decode(encoded)
        } catch (_: IOException) {
            invalidate(source)
            throw CredentialStorageException(CredentialStorageError.CORRUPT_OR_UNAUTHENTICATED)
        }
        val plaintext = try {
            aead.decrypt(AeadCiphertext(record.iv, record.ciphertext), partition.aad(record.schemaVersion, record.cachePartitionId))
        } catch (failure: CredentialStorageException) {
            if (failure.error == CredentialStorageError.CORRUPT_OR_UNAUTHENTICATED) invalidate(source)
            throw failure
        }
        val revision = sha256(encoded)
        val snapshot = SourceCredentialSnapshot(plaintext, record.cachePartitionId?.toHex() ?: revision, revision)
        if (readPort === defaultRead) {
            forget(source)
            lifecycle.snapshots[source.name] = CachedSnapshot.Present(aead, snapshot)
            lifecycle.revisions[source.name] = revision
        }
        return snapshot
    }

    /** Live change detection only: this fingerprint does not decode or authenticate the record. */
    fun recordRevision(partition: SourceCredentialPartition): String? {
        synchronized(lifecycle) {
            val memo = memoizedHandover(partition.sourceId)
            if (memo != null && !memo.missing) return readyRevision(memo, partition)
            val name = fileFor(partition).name
            if (memo?.missing == true && lifecycle.revisions.containsKey(name)) return lifecycle.revisions[name]
        }
        return withSnapshotAccess {
            val memo = loadHandover(partition.sourceId)
            if (!memo.missing) return@withSnapshotAccess readyRevision(memo, partition)
            val source = fileFor(partition)
            if (readPort === defaultRead && lifecycle.revisions.containsKey(source.name)) return@withSnapshotAccess lifecycle.revisions[source.name]
            val revision = if (Files.notExists(source.toPath(), NOFOLLOW_LINKS)) null else sha256(readRecord(source))
            if (readPort === defaultRead) lifecycle.revisions[source.name] = revision
            revision
        }
    }

    private fun readRecord(source: File): ByteArray = try {
        readPort.readBytes(source).also {
            if (it.size > MAX_RECORD_BYTES) throw IOException("Credential record exceeds size limit")
        }
    } catch (_: IOException) {
        throw CredentialStorageException(CredentialStorageError.UNAVAILABLE)
    }

    /** Returns null for absence or a fenced credential; confirmed corrupt legacy records are cleared. */
    fun get(partition: SourceCredentialPartition): ByteArray? = getSnapshot(partition)?.plaintext

    /** Legacy removal only. A journal generation must be explicitly cleared at source scope. */
    fun delete(partition: SourceCredentialPartition): Boolean = withExclusiveAccess {
        if (!legacyJournalAbsent(partition.sourceId)) unavailable()
        deleteLocked(partition)
    }

    internal fun discardCorruptSnapshot(partition: SourceCredentialPartition, storageRevision: String): Boolean =
        withSnapshotAccess {
            if (recordRevision(partition) != storageRevision) return@withSnapshotAccess false
            if (legacyJournalAbsent(partition.sourceId)) deleteLocked(partition) else {
                invalidate(fileFor(handoverPartition(partition.sourceId, partition.origin.canonical)))
                deleteTransportRefreshQuietly(handoverPartition(partition.sourceId, partition.origin.canonical))
                lifecycle.handovers.remove(partition.sourceId)
                advanceLegacyFence(partition.sourceId)
                true
            }
        }

    private fun deleteLocked(partition: SourceCredentialPartition, retireLegacyPartition: Boolean = true): Boolean {
        val target = fileFor(partition)
        val owner = File(directory, target.name + ".owner")
        val refresh = File(directory, target.name + ".refresh")
        forget(target)
        forget(owner)
        val existed = target.exists() || owner.exists() || refresh.exists()
        if (target.exists() && !target.delete() || owner.exists() && !owner.delete() || refresh.exists() && !refresh.delete())
            throw CredentialStorageException(CredentialStorageError.DELETE_FAILED)
        if (existed && retireLegacyPartition) {
            writeLegacyPrivatePartition(partition.sourceId, freshGeneration())
            advanceLegacyFence(partition.sourceId)
        } else if (existed) {
            lifecycle.mutationCounter.incrementAndGet()
        }
        return existed
    }

    /** Installer rollback only: encrypted envelopes, not a portable session export or history vault. */
    fun activationSnapshot(partition: SourceCredentialPartition): ByteArray = withSnapshotAccess {
        ByteArrayOutputStream().use { bytes ->
            DataOutputStream(bytes).use { output ->
                val target = fileFor(partition)
                for (file in listOf(target, File(directory, target.name + ".owner"))) {
                    val record = if (file.exists()) readRecord(file) else null
                    output.writeInt(record?.size ?: -1)
                    if (record != null) output.write(record)
                }
            }
            bytes.toByteArray()
        }
    }

    fun restoreActivationSnapshot(partition: SourceCredentialPartition, bytes: ByteArray) = withExclusiveAccess {
        val records = DataInputStream(ByteArrayInputStream(bytes)).use { input ->
            List(2) { index ->
                val size = input.readInt()
                if (size == -1) null else {
                    require(size in MIN_RECORD_BYTES..MAX_RECORD_BYTES)
                    ByteArray(size).also {
                        input.readFully(it)
                        if (index == 0) CredentialRecord.decode(it) else decodeOwnerRecord(it)
                    }
                }
            }.also { require(input.read() == -1) }
        }
        lifecycle.handovers.remove(partition.sourceId)
        advanceLegacyFence(partition.sourceId)
        val target = fileFor(partition)
        listOf(target, File(directory, target.name + ".owner")).zip(records).forEach { (file, record) ->
            forget(file)
            if (record == null) {
                if (file.exists() && !file.delete()) throw CredentialStorageException(CredentialStorageError.DELETE_FAILED)
            } else writeAtomically(file, record)
        }
        deleteQuietly(File(directory, target.name + ".refresh"))
    }

    sealed interface DurableAccountStatus {
        data object Absent : DurableAccountStatus
        data class Matched(val account: String) : DurableAccountStatus
        data object Conflict : DurableAccountStatus
    }

    /** Account ownership metadata has a separate encrypted envelope, never a live request revision. */
    fun durableAccountStatus(partition: SourceCredentialPartition, publisher: String): DurableAccountStatus {
        synchronized(lifecycle) {
            if (!legacyOwnerAllowed(partition)) return DurableAccountStatus.Absent
            if (readPort === defaultRead) {
                val name = fileFor(partition).name
                if (lifecycle.snapshots[name] === CachedSnapshot.Absent) return DurableAccountStatus.Absent
                val custody = cachedSnapshot(partition)?.cachePartitionId
                when (val owner = lifecycle.owners[name + ".owner"]) {
                    CachedOwner.Absent -> if (custody != null) return DurableAccountStatus.Absent
                    is CachedOwner.Present -> if (owner.aead === aead && owner.custody == custody) {
                        return if (owner.publisher == publisher) DurableAccountStatus.Matched(owner.account)
                        else DurableAccountStatus.Conflict
                    }
                    null -> Unit
                }
            }
        }
        return withSnapshotAccess {
            if (!legacyOwnerAllowed(partition)) return@withSnapshotAccess DurableAccountStatus.Absent
            val custody = authenticatedSnapshot(partition)?.cachePartitionId ?: return@withSnapshotAccess DurableAccountStatus.Absent
            val owner = readOwner(partition, custody) ?: return@withSnapshotAccess DurableAccountStatus.Absent
            if (owner.publisher != publisher) return@withSnapshotAccess DurableAccountStatus.Conflict
            // The same directory permit protects both authentication and the atomic replacement.
            if (owner.legacy) writeDurableAccount(partition, publisher, custody, owner.account)
            DurableAccountStatus.Matched(owner.account)
        }
    }

    /** Account ownership metadata has a separate encrypted envelope, never a live request revision. */
    fun durableAccount(partition: SourceCredentialPartition, publisher: String): String? =
        (durableAccountStatus(partition, publisher) as? DurableAccountStatus.Matched)?.account

    fun observeDurableAccount(partition: SourceCredentialPartition, publisher: String, accountId: String) = withExclusiveAccess {
        if (!legacyOwnerAllowed(partition)) return@withExclusiveAccess
        validateOwnerPublisher(publisher)
        validateOwnerAccount(accountId)
        val custody = authenticatedSnapshot(partition)?.cachePartitionId ?: return@withExclusiveAccess
        val owner = readOwner(partition, custody)
        if (owner != null && (owner.publisher != publisher || !owner.legacy && owner.account == accountId)) return@withExclusiveAccess
        writeDurableAccount(partition, publisher, custody, accountId)
    }

    /** Explicit signer transfer only. Cookies, UA and metadata remain in their original envelope. */
    fun transferDurableAccount(partition: SourceCredentialPartition, oldPublisher: String, newPublisher: String) = withExclusiveAccess {
        if (!legacyOwnerAllowed(partition)) return@withExclusiveAccess
        val custody = authenticatedSnapshot(partition)?.cachePartitionId ?: return@withExclusiveAccess
        val owner = readOwner(partition, custody)?.takeIf { it.publisher == oldPublisher } ?: return@withExclusiveAccess
        if (oldPublisher == newPublisher && !owner.legacy) return@withExclusiveAccess
        validateOwnerPublisher(newPublisher)
        writeDurableAccount(partition, newPublisher, custody, owner.account)
    }

    /** Legacy owner metadata only; a journal-backed source must transition at source scope. */
    fun clearDurableAccount(partition: SourceCredentialPartition, renewPrivatePartition: Boolean = true) = withExclusiveAccess {
        if (!legacyOwnerAllowed(partition)) return@withExclusiveAccess
        val file = File(directory, fileFor(partition).name + ".owner")
        val existed = file.exists()
        invalidate(file)
        if (existed || renewPrivatePartition) retirePrivatePartition(partition.sourceId)
    }

    fun clearDurableAccounts(partitions: Collection<SourceCredentialPartition>) = withExclusiveAccess {
        val legacy = partitions.filter(::legacyOwnerAllowed)
        legacy.forEach { invalidate(File(directory, fileFor(it).name + ".owner")) }
        legacy.map { it.sourceId }.distinct().forEach(::retirePrivatePartition)
    }

    private fun readOwner(partition: SourceCredentialPartition, custody: String): CachedOwner.Present? {
        val file = File(directory, fileFor(partition).name + ".owner")
        if (readPort === defaultRead) when (val owner = lifecycle.owners[file.name]) {
            CachedOwner.Absent -> return null
            is CachedOwner.Present -> if (owner.aead === aead && owner.custody == custody) return owner
            null -> Unit
        }
        if (Files.notExists(file.toPath())) {
            if (readPort === defaultRead) lifecycle.owners[file.name] = CachedOwner.Absent
            return null
        }
        val encoded = readRecord(file)
        try {
            val record = decodeOwnerRecord(encoded)
            val aad = if (record.publisher == null) {
                partition.aad() + "durable-owner:$custody".encodeToByteArray()
            } else {
                ownerAad(partition, record.publisher, custody)
            }
            val bytes = aead.decrypt(record.ciphertext, aad)
            val owner = try {
                DataInputStream(ByteArrayInputStream(bytes)).use { input ->
                    val savedPublisher = record.publisher ?: input.readUTF().also(::validateOwnerPublisher)
                    val account = input.readUTF().also(::validateOwnerAccount)
                    require(input.read() == -1)
                    CachedOwner.Present(aead, custody, savedPublisher, account, legacy = record.publisher == null)
                }
            } finally { bytes.fill(0) }
            // A wrong-publisher lookup must not populate a memo that skips a later v1 upgrade.
            if (!owner.legacy && readPort === defaultRead) lifecycle.owners[file.name] = owner
            return owner
        } catch (failure: CredentialStorageException) {
            if (failure.error != CredentialStorageError.CORRUPT_OR_UNAUTHENTICATED) throw failure
        } catch (_: IOException) {
            // Bad structure, including malformed authenticated payloads.
        } catch (_: IllegalArgumentException) {
            // Invalid authenticated ownership metadata.
        }
        invalidate(file)
        if (readPort === defaultRead) lifecycle.owners[file.name] = CachedOwner.Absent
        return null
    }

    private fun writeDurableAccount(partition: SourceCredentialPartition, publisher: String, custody: String, account: String) {
        try {
            val bytes = ByteArrayOutputStream().use { output ->
                DataOutputStream(output).use { it.writeUTF(account) }
                output.toByteArray()
            }
            val encrypted = try { aead.encrypt(bytes, ownerAad(partition, publisher, custody)) }
            finally { bytes.fill(0) }
            if (encrypted.iv.size != GCM_IV_BYTES || encrypted.ciphertext.size !in 16..MAX_CIPHERTEXT_BYTES) {
                throw CredentialStorageException(CredentialStorageError.UNAVAILABLE)
            }
            val record = ByteArrayOutputStream().use { bytes ->
                DataOutputStream(bytes).use { output ->
                    output.writeInt(OWNER_RECORD_MAGIC)
                    output.writeShort(OWNER_SCHEMA_VERSION)
                    output.writeShort(CREDENTIAL_KEY_VERSION)
                    // Publisher is nonsecret and must be available before decrypt to select the AAD.
                    output.writeUTF(publisher)
                    output.write(encrypted.iv)
                    output.write(encrypted.ciphertext)
                }
                bytes.toByteArray()
            }
            if (record.size > MAX_RECORD_BYTES) throw CredentialStorageException(CredentialStorageError.UNAVAILABLE)
            writeAtomically(File(directory, fileFor(partition).name + ".owner"), record)
        } catch (_: IOException) {
            throw CredentialStorageException(CredentialStorageError.UNAVAILABLE)
        }
    }

    private class OwnerRecord(val publisher: String?, val ciphertext: AeadCiphertext)

    private fun decodeOwnerRecord(encoded: ByteArray): OwnerRecord {
        if (encoded.size !in MIN_RECORD_BYTES..MAX_RECORD_BYTES) throw IOException("Invalid ownership record")
        return DataInputStream(ByteArrayInputStream(encoded)).use { input ->
            if (input.readInt() != OWNER_RECORD_MAGIC) {
                val legacy = CredentialRecord.decode(encoded)
                if (legacy.schemaVersion != CREDENTIAL_SCHEMA_VERSION) throw IOException("Invalid ownership record")
                return OwnerRecord(null, AeadCiphertext(legacy.iv, legacy.ciphertext))
            }
            if (input.readUnsignedShort() != OWNER_SCHEMA_VERSION || input.readUnsignedShort() != CREDENTIAL_KEY_VERSION) {
                throw IOException("Invalid ownership record")
            }
            val publisher = input.readUTF().also(::validateOwnerPublisher)
            val iv = ByteArray(GCM_IV_BYTES).also(input::readFully)
            val length = input.available()
            if (length !in 16..MAX_CIPHERTEXT_BYTES) throw IOException("Invalid ownership record")
            OwnerRecord(publisher, AeadCiphertext(iv, ByteArray(length).also(input::readFully)))
        }
    }

    private fun ownerAad(partition: SourceCredentialPartition, publisher: String, custody: String): ByteArray =
        ByteArrayOutputStream().use { bytes ->
            DataOutputStream(bytes).use { output ->
                output.writeUTF("tsuyomi-durable-owner")
                output.writeInt(OWNER_SCHEMA_VERSION)
                output.writeInt(CREDENTIAL_KEY_VERSION)
                output.writeUTF(partition.sourceId)
                output.writeUTF(partition.origin.value)
                output.writeUTF(publisher)
                output.writeUTF(custody)
            }
            bytes.toByteArray()
        }

    private fun validateOwnerPublisher(publisher: String) = validateOwnerText(publisher)

    private fun validateOwnerAccount(account: String) {
        require(account.length <= 4096)
        validateOwnerText(account)
    }

    private fun validateOwnerText(value: String) {
        require(value.isNotBlank())
        var index = 0
        while (index < value.length) {
            val codePoint = value.codePointAt(index)
            // readUTF accepts unpaired surrogate code units; they are not valid ownership text.
            require(!Character.isISOControl(codePoint) && codePoint !in 0xD800..0xDFFF)
            index += Character.charCount(codePoint)
        }
    }

    /** The credential directory is itself below [Context.noBackupFilesDir]. */
    fun noBackupDirectory(): File = directory

    private fun invalidate(file: File) {
        forget(file)
        // Failure remains scoped to this file. Do not scan or clear adjacent source partitions.
        if (file.exists() && !file.delete()) {
            throw CredentialStorageException(CredentialStorageError.DELETE_FAILED)
        }
        if (readPort === defaultRead && file.name.endsWith(".record")) {
            lifecycle.snapshots[file.name] = CachedSnapshot.Absent
            lifecycle.revisions[file.name] = null
        }
        lifecycle.mutationCounter.incrementAndGet()
    }

    private fun fileFor(partition: SourceCredentialPartition): File = lifecycle.files.getOrPut(partition) {
        val digest = sha256("${partition.sourceId}\u0000${partition.origin.value}".toByteArray(StandardCharsets.UTF_8))
        File(directory, "$digest.record")
    }

    private fun writeAtomically(destination: File, content: ByteArray) {
        forget(destination)
        val temporary = File(directory, ".${destination.name}.${UUID.randomUUID()}.tmp")
        try {
            FileOutputStream(temporary).use { output ->
                output.write(content)
                output.fd.sync()
            }
            Files.move(
                temporary.toPath(),
                destination.toPath(),
                StandardCopyOption.ATOMIC_MOVE,
                StandardCopyOption.REPLACE_EXISTING,
            )
            lifecycle.mutationCounter.incrementAndGet()
        } finally {
            if (temporary.exists()) temporary.delete()
        }
    }

    private data class CredentialRecord(
        val schemaVersion: Int,
        val iv: ByteArray,
        val ciphertext: ByteArray,
        val cachePartitionId: ByteArray?,
    ) {
        fun encode(): ByteArray = ByteArrayOutputStream().use { bytes ->
            DataOutputStream(bytes).use { output ->
                output.writeInt(RECORD_MAGIC)
                output.writeShort(schemaVersion)
                output.writeShort(CREDENTIAL_KEY_VERSION)
                output.writeByte(iv.size)
                output.writeInt(ciphertext.size)
                cachePartitionId?.let(output::write)
                output.write(iv)
                output.write(ciphertext)
            }
            bytes.toByteArray()
        }

        companion object {
            fun decode(encoded: ByteArray): CredentialRecord {
                if (encoded.size !in MIN_RECORD_BYTES..MAX_RECORD_BYTES) throw IOException("Invalid credential record")
                return DataInputStream(ByteArrayInputStream(encoded)).use { input ->
                    if (input.readInt() != RECORD_MAGIC) throw IOException("Invalid credential record")
                    val schemaVersion = input.readUnsignedShort()
                    if (schemaVersion != CREDENTIAL_SCHEMA_VERSION &&
                        schemaVersion != CREDENTIAL_PARTITIONED_SCHEMA_VERSION
                    ) {
                        throw IOException("Invalid credential record")
                    }
                    if (input.readUnsignedShort() != CREDENTIAL_KEY_VERSION) throw IOException("Invalid credential record")
                    val ivLength = input.readUnsignedByte()
                    val ciphertextLength = input.readInt()
                    if (ivLength != GCM_IV_BYTES || ciphertextLength !in 16..MAX_CIPHERTEXT_BYTES) {
                        throw IOException("Invalid credential record")
                    }
                    val cachePartitionId = if (schemaVersion == CREDENTIAL_PARTITIONED_SCHEMA_VERSION) {
                        ByteArray(CREDENTIAL_CACHE_PARTITION_BYTES).also(input::readFully)
                    } else {
                        null
                    }
                    if (encoded.size != recordHeaderBytes(schemaVersion) + ivLength + ciphertextLength) {
                        throw IOException("Invalid credential record")
                    }
                    val iv = ByteArray(ivLength).also(input::readFully)
                    val ciphertext = ByteArray(ciphertextLength).also(input::readFully)
                    if (input.read() != -1) throw IOException("Invalid credential record")
                    CredentialRecord(schemaVersion, iv, ciphertext, cachePartitionId)
                }
            }

            private fun recordHeaderBytes(schemaVersion: Int): Int =
                RECORD_HEADER_BYTES +
                    if (schemaVersion == CREDENTIAL_PARTITIONED_SCHEMA_VERSION) CREDENTIAL_CACHE_PARTITION_BYTES else 0
        }
    }

    private companion object {
        val defaultAead: AeadPort = AndroidKeyStoreAesGcm()
        val defaultRead = ReadPort { readBoundedRegularFile(it, MAX_RECORD_BYTES) }

        private fun readBoundedRegularFile(file: File, maxBytes: Int): ByteArray {
            val path = file.toPath()
            if (!Files.isRegularFile(path, NOFOLLOW_LINKS)) throw IOException("Credential file is not a regular file")
            Files.newInputStream(path, NOFOLLOW_LINKS).use { input ->
                val output = ByteArrayOutputStream()
                val buffer = ByteArray(8192)
                var total = 0
                while (true) {
                    val read = input.read(buffer)
                    if (read == -1) break
                    total += read
                    if (total > maxBytes) throw IOException("Credential record exceeds size limit")
                    output.write(buffer, 0, read)
                }
                return output.toByteArray()
            }
        }
        val lifecycles = ConcurrentHashMap<String, CredentialLifecycle>()
        const val DIRECTORY_NAME = "source-credentials"
        const val RECORD_MAGIC = 0x54534352 // TSCR
        const val OWNER_RECORD_MAGIC = 0x54534F57 // TSOW
        const val OWNER_SCHEMA_VERSION = 2
        const val RECORD_HEADER_BYTES = 4 + 2 + 2 + 1 + 4
        const val MIN_RECORD_BYTES = RECORD_HEADER_BYTES + GCM_IV_BYTES + 16
        const val MAX_PLAINTEXT_BYTES = 1024 * 1024
        const val MAX_CIPHERTEXT_BYTES = MAX_PLAINTEXT_BYTES + 16
        const val MAX_RECORD_BYTES = RECORD_HEADER_BYTES + CREDENTIAL_CACHE_PARTITION_BYTES +
            GCM_IV_BYTES + MAX_CIPHERTEXT_BYTES
    }
}

/**
 * Decrypted credentials. [cachePartitionId] remains stable across refreshes; [storageRevision] is
 * the opaque SHA-256 fingerprint of the complete authenticated encrypted record. It is only a
 * memoization invalidator, never a credential authority or cache partition; callers must not parse it.
 */
class SourceCredentialSnapshot internal constructor(
    val plaintext: ByteArray,
    val cachePartitionId: String,
    val storageRevision: String,
)

internal fun SourceCredentialPartition.aad(
    schemaVersion: Int = CREDENTIAL_SCHEMA_VERSION,
    cachePartitionId: ByteArray? = null,
): ByteArray = ByteArrayOutputStream().use { bytes ->
    DataOutputStream(bytes).use { output ->
        output.writeUTF("tsuyomi-source-credentials")
        output.writeInt(schemaVersion)
        output.writeInt(CREDENTIAL_KEY_VERSION)
        output.writeUTF(sourceId)
        output.writeUTF(origin.value)
        if (cachePartitionId != null) output.write(cachePartitionId)
    }
    bytes.toByteArray()
}

internal fun SourceCredentialPartition.transportRefreshAad(
    scopeKey: String,
    baseRecordRevision: String,
): ByteArray = ByteArrayOutputStream().use { bytes ->
    DataOutputStream(bytes).use { output ->
        output.writeUTF("tsuyomi-source-transport-refresh-v1")
        output.writeInt(CREDENTIAL_KEY_VERSION)
        output.writeUTF(sourceId)
        output.writeUTF(origin.canonical)
        output.writeUTF(scopeKey)
        output.writeUTF(baseRecordRevision)
    }
    bytes.toByteArray()
}

private fun ByteArray.toHex(): String = toHexString()

private fun sha256(bytes: ByteArray): String = MessageDigest.getInstance("SHA-256").digest(bytes).toHex()

private fun isInside(parent: File, child: File): Boolean {
    val prefix = parent.path.trimEnd(File.separatorChar) + File.separatorChar
    return child.path.startsWith(prefix)
}
