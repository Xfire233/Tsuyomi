/*
 * SPDX-FileCopyrightText: 2026 Tsuyomi Contributors
 * SPDX-License-Identifier: Apache-2.0
 */

package org.tsuyomi.android

import android.content.Context
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import java.io.File
import java.io.FileOutputStream
import java.io.InputStream
import kotlinx.coroutines.CancellationException
import org.json.JSONArray
import org.json.JSONObject
import org.tsuyomi.shared.model.BookIdentity
import org.tsuyomi.core.publication.OriginalCatalogState
import org.tsuyomi.core.publication.PublicationArchiveOriginal
import org.tsuyomi.core.publication.PublicationOriginalStore
import java.time.Instant
import java.util.UUID
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import org.tsuyomi.core.database.ImportSession
import org.tsuyomi.core.database.ImportSessionStatus
import org.tsuyomi.core.database.RoomTransferRepository
import org.tsuyomi.feature.backup.TransferCompletion
import org.tsuyomi.feature.backup.TransferFailureKind
import org.tsuyomi.feature.backup.TransferReview
import org.tsuyomi.feature.backup.TransferUiState
import org.tsuyomi.shared.backup.ImportKind
import org.tsuyomi.shared.backup.ImportParseResult
import org.tsuyomi.shared.backup.ImportPlan
import org.tsuyomi.shared.backup.ImportPlanCodec
import org.tsuyomi.shared.backup.ImportSeverity
import org.tsuyomi.shared.backup.ImportSummary
import org.tsuyomi.shared.backup.ImportWarning
import org.tsuyomi.shared.backup.MAX_TRANSFER_BYTES
import org.tsuyomi.shared.backup.PortableReaderPreferences
import org.tsuyomi.shared.backup.TransferCodec

@Stable
internal class TransferPresentationState {
    internal val startupGate = kotlinx.coroutines.CompletableDeferred<Unit>()
    private var _state by mutableStateOf<TransferUiState>(TransferUiState.Idle)
    var state: TransferUiState
        get() = _state
        set(value) {
            _state = value
            if (value !is TransferUiState.Idle && value !is TransferUiState.Recovery) {
                startupGate.complete(Unit)
            }
        }
    var recoveryReady: Boolean by mutableStateOf(false)
    @Volatile
    var isolationMutated: Boolean = false
    private var _isolationReady by mutableStateOf(false)
    var isolationReady: Boolean
        get() = _isolationReady
        set(value) {
            _isolationReady = value
            if (value) startupGate.complete(Unit)
        }
}

internal class TransferImportSessionOwner(
    context: Context,
    private val repository: RoomTransferRepository,
    private val applyPreferenceImport: suspend (PortableReaderPreferences?, Boolean, String, String) -> Unit,
    private val presentation: TransferPresentationState,
    private val originals: () -> PublicationOriginalStore,
    private val preferences: org.tsuyomi.core.preferences.PortableReaderPreferencesRepository? = null,
    private val restoreArchive: (suspend (File, ImportPlan, suspend (Set<BookIdentity.Local>) -> Boolean) -> Unit)? = null,
    private val journalCleanup: ((File) -> Boolean)? = null,
) {
    private val appContext = context.applicationContext
    private val planDirectory = File(appContext.noBackupFilesDir, "import-plans")
    private var pendingPlan: ImportPlan? = null
    private var pendingBasePlan: ImportPlan? = null
    private var pendingPlanBytes: ByteArray? = null
    private var pendingPlanDigest: String? = null
    private var confirming: ConfirmedImport? = null

    private data class ConfirmedImport(val id: String, val digest: String, val plan: ImportPlan, val file: File)
    val reviewedOriginals: Map<String, PublicationArchiveOriginal>
        get() = pendingBasePlan?.books.orEmpty().mapNotNull { book ->
            val identity = book.identity as? BookIdentity.Local ?: return@mapNotNull null
            val metadata = checkNotNull(book.localPublication)
            identity.publicationId to PublicationArchiveOriginal(identity.publicationId, metadata.format,
                metadata.originalSha256, metadata.originalSizeBytes)
        }.toMap()

    suspend fun recoverPendingImport() {
        if (presentation.recoveryReady) return
        recoverCurrentImport()
    }

    /** Rows and preference receipts published with the journal isolate only the affected
     * objects. A legacy PREPARED plan must establish its actual scope before opening reads. */
    private suspend fun identifyPendingImport(session: ImportSession, explicitRetry: Boolean): ConfirmedImport? {
        presentation.isolationMutated = true
        val preferencesPending = session.status == ImportSessionStatus.PREPARED || session.status == ImportSessionStatus.ROOM_APPLIED
        preferences?.releaseOrphanedImport(session.id.takeIf { preferencesPending }, session.planDigest.takeIf { preferencesPending })
        if (JSONObject(session.preferencePatchJson).optInt("isolationVersion") == 1 || !preferencesPending) {
            presentation.isolationReady = true
        }
        sweepOrphanedJournals(session)
        if (session.status == ImportSessionStatus.ABORTED_CLEANUP_PENDING) return null
        val confirmed = withContext(Dispatchers.IO) {
            val file = checkedPlanFile(session.normalizedPlanPath)
            val bytes = file.readBytes()
            require(TransferCodec.digest(bytes) == session.planDigest) { "Normalized plan digest mismatch" }
            ConfirmedImport(session.id, session.planDigest, ImportPlanCodec.decode(bytes).getOrThrow(), file)
        }
        if (preferencesPending) {
            val plan = confirmed.plan
            if (session.status == ImportSessionStatus.PREPARED) repository.restoreIsolation(session, plan)
            preferences?.beginImport(session.id, session.planDigest, plan.readerPreferences, plan.forceManualEInk, recovering = !explicitRetry)
        }
        presentation.isolationReady = true
        return confirmed
    }

    suspend fun retryRecovery() {
        recoverCurrentImport(explicitRetry = true)
    }

    suspend fun showPendingRecovery(): Boolean {
        val session = repository.pending() ?: return false
        exposeRecoveryFailure(session)
        return true
    }

    suspend fun pendingPreparedPublicationIds(): Set<String>? {
        val session = repository.pending()?.takeIf { it.status == ImportSessionStatus.PREPARED } ?: return null
        val archive = JSONObject(session.preferencePatchJson).optJSONArray("archiveOriginals")
        return restoredPublicationIds(session).mapTo(linkedSetOf()) { it.publicationId }.apply {
            if (archive != null) for (index in 0 until archive.length()) add(archive.getString(index))
        }
    }

    suspend fun abortRecovery() {
        val session = repository.pending() ?: run {
            presentation.state = TransferUiState.Idle
            presentation.recoveryReady = true
            presentation.isolationReady = true
            return
        }
        if (session.status != ImportSessionStatus.PREPARED) return

        presentation.state = TransferUiState.Recovery(appContext.getString(R.string.transfer_recovery_working))
        val removed = try {
            abortAndCleanup(session, checkedPlanPath(session.normalizedPlanPath))
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) { false }
        if (repository.pending()?.status == ImportSessionStatus.PREPARED) {
            exposeRecoveryFailure(session)
            return
        }
        presentation.recoveryReady = true
        presentation.isolationReady = true
        presentation.state = if (removed) {
            TransferUiState.Idle
        } else {
            TransferUiState.RecoveryFailure(
                safeMessage = appContext.getString(R.string.transfer_recovery_blocked),
                canAbort = false,
                canRetryCleanup = true,
            )
        }
    }

    suspend fun readForReview(input: InputStream) {
        presentation.state = TransferUiState.Working(appContext.getString(R.string.transfer_reading_file))
        val parse = try {
            withContext(Dispatchers.IO) {
                val bytes = readBounded(input)
                TransferCodec.parse(bytes)
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            clearPendingPlan()
            presentation.state = TransferUiState.Failure(
                transferFailureMessage(appContext, "invalid-transfer"),
                TransferFailureKind.IMPORT_READ,
            )
            return
        }
        when (parse) {
            is ImportParseResult.Fatal -> {
                clearPendingPlan()
                presentation.state = TransferUiState.Failure(
                    transferFailureMessage(appContext, parse.safeCode),
                    TransferFailureKind.IMPORT_READ,
                )
            }
            is ImportParseResult.Ready -> prepareReview(parse)
        }
    }

    /** Only publication of PREPARED joins the existing original-file mutation boundary. */
    suspend fun prepareConfirmation(
        archive: org.tsuyomi.core.publication.PublicationArchiveInspection? = null,
        publish: suspend (suspend () -> Unit) -> Unit,
    ): Boolean {
        val basePlan = pendingBasePlan ?: return false
        val reviewedPlan = pendingPlan ?: return false
        val refreshedPlan = try {
            repository.withDatabaseConflicts(basePlan)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            clearPendingPlan()
            presentation.state = TransferUiState.Failure(
                transferFailureMessage(appContext, "conflict-review-failed"),
                TransferFailureKind.IMPORT_APPLY,
            )
            return false
        }
        if (refreshedPlan != reviewedPlan) { stageReview(refreshedPlan); return false }
        val bytes = pendingPlanBytes ?: return false
        val digest = pendingPlanDigest ?: return false
        val sessionId = UUID.randomUUID().toString()
        val file = File(planDirectory, "$sessionId.json")
        presentation.state = TransferUiState.Working(appContext.getString(R.string.transfer_applying_file))
        try {
            withContext(Dispatchers.IO) { writeNormalizedPlan(sessionId, bytes) }
            val patch = JSONObject(preferencePatch(reviewedPlan, emptySet()))
            if (archive != null) {
                val archiveDigest = withContext(Dispatchers.IO) { writeArchive(file, archive) }
                patch.put("archiveDigest", archiveDigest)
                patch.put("archiveOriginals", JSONArray(archive.originals.map { it.publicationId }))
            }
            withContext(NonCancellable) {
                publish {
                    preferences?.beginImport(sessionId, digest, reviewedPlan.readerPreferences, reviewedPlan.forceManualEInk)
                    repository.prepare(sessionId, reviewedPlan, digest, file.absolutePath, patch.toString(), Instant.now(), basePlan)
                    confirming = ConfirmedImport(sessionId, digest, reviewedPlan, file)
                }
            }
            return true
        } catch (error: Exception) {
            withContext(NonCancellable) {
                settleFailedConfirmation(sessionId, digest, file)
                preferences?.abandonImport(sessionId, digest)
            }
            if (error is org.tsuyomi.core.database.ImportReviewChanged) stageReview(error.reviewedPlan)
            if (error is CancellationException) throw error
            return false
        }
    }

    suspend fun applyConfirmation(): Boolean {
        val active = confirming ?: return false
        try {
            applyPrepared(active.id, active.digest, active.plan, active.file)
            return true
        } catch (error: Exception) {
            val roomApplied = withContext(NonCancellable) {
                val status = repository.pending()?.takeIf { it.id == active.id }?.status
                settleFailedConfirmation(active.id, active.digest, active.file)
                status == ImportSessionStatus.ROOM_APPLIED || status == ImportSessionStatus.PREFERENCES_APPLIED
            }
            if (error is CancellationException) throw error
            return roomApplied
        } finally {
            confirming = null
            clearPendingPlan()
        }
    }

    suspend fun cancelConfirmation() {
        val active = confirming ?: return
        withContext(NonCancellable) { settleFailedConfirmation(active.id, active.digest, active.file) }
        confirming = null
        clearPendingPlan()
    }

    fun cancelReview() {
        clearPendingPlan()
        presentation.state = TransferUiState.Idle
    }

    fun dismissResult() {
        clearPendingPlan()
        presentation.state = TransferUiState.Idle
    }

    private suspend fun prepareReview(parse: ImportParseResult.Ready) {
        val reviewed = try {
            val plan = repository.withDatabaseConflicts(parse.plan)
            plan to withContext(Dispatchers.IO) { ImportPlanCodec.encode(plan) }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            clearPendingPlan()
            presentation.state = TransferUiState.Failure(
                transferFailureMessage(appContext, "conflict-review-failed"),
                TransferFailureKind.IMPORT_APPLY,
            )
            return
        }
        val (reviewedPlan, normalized) = reviewed
        pendingBasePlan = parse.plan
        pendingPlan = reviewedPlan
        pendingPlanBytes = normalized
        pendingPlanDigest = TransferCodec.digest(normalized)
        presentation.state = TransferUiState.Review(reviewedPlan.toReview())
    }

    private suspend fun stageReview(plan: ImportPlan) {
        val normalized = withContext(Dispatchers.IO) { ImportPlanCodec.encode(plan) }
        pendingPlan = plan
        pendingPlanBytes = normalized
        pendingPlanDigest = TransferCodec.digest(normalized)
        presentation.state = TransferUiState.Review(plan.toReview())
    }

    private suspend fun settleFailedConfirmation(sessionId: String, digest: String, file: File) {
        val active = repository.pending()?.takeIf { it.id == sessionId && it.planDigest == digest }
        when (active?.status) {
            ImportSessionStatus.PREPARED -> {
                val removed = abortAndCleanup(active, file)
                if (removed) {
                    presentation.state = TransferUiState.Failure(appContext.getString(R.string.transfer_apply_failed), TransferFailureKind.IMPORT_APPLY)
                } else {
                    exposeRecoveryFailure(repository.pending()?.takeIf { it.id == sessionId } ?: active)
                }
            }
            ImportSessionStatus.ROOM_APPLIED,
            ImportSessionStatus.PREFERENCES_APPLIED,
            ImportSessionStatus.ABORTED_CLEANUP_PENDING,
            -> exposeRecoveryFailure(active)
            ImportSessionStatus.COMPLETED,
            ImportSessionStatus.ABORTED,
            null,
            -> {
                preferences?.abandonImport(sessionId, digest)
                withContext(Dispatchers.IO) { deleteJournal(file) }
                presentation.state = TransferUiState.Failure(appContext.getString(R.string.transfer_apply_failed), TransferFailureKind.IMPORT_APPLY)
            }
        }
    }

    /** Caller holds the coordinator mutex. Durable outcome and scope release precede file cleanup. */
    private suspend fun abortAndCleanup(session: ImportSession, file: File): Boolean {
        if (!repository.abort(session.id, session.planDigest, cleanupPending = true)) return false
        preferences?.abandonImport(session.id, session.planDigest)
        return cleanupAborted(session, file)
    }

    private suspend fun cleanupAborted(session: ImportSession, file: File): Boolean {
        val removed = withContext(Dispatchers.IO) { journalCleanup?.invoke(file) ?: deleteJournal(file) }
        return removed && repository.markAbortCleanupComplete(session.id, session.planDigest)
    }

    private suspend fun recoverCurrentImport(explicitRetry: Boolean = false) {
        val pending = withContext(Dispatchers.IO) { repository.pending() }
        if (pending == null) {
            withContext(Dispatchers.IO) {
                preferences?.releaseOrphanedImport(null, null)
            }
            withContext(Dispatchers.Main.immediate) {
                presentation.isolationReady = true
            }
            sweepOrphanedJournals(null)
            kotlinx.coroutines.currentCoroutineContext().ensureActive()
            withContext(Dispatchers.Main.immediate) {
                presentation.recoveryReady = true
                if (presentation.state is TransferUiState.Recovery || presentation.state is TransferUiState.RecoveryFailure) {
                    presentation.state = TransferUiState.Idle
                }
            }
            return
        }
        withContext(Dispatchers.Main.immediate) {
            presentation.state = TransferUiState.Recovery(appContext.getString(R.string.transfer_recovery_working))
        }
        try {
            val confirmed = identifyPendingImport(pending, explicitRetry)
            resume(pending, confirmed)
            kotlinx.coroutines.currentCoroutineContext().ensureActive()
            presentation.recoveryReady = true
            if (presentation.state is TransferUiState.Recovery) presentation.state = TransferUiState.Idle
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            val current = repository.pending()
            if (current == null) {
                presentation.recoveryReady = true
                presentation.state = TransferUiState.Idle
            } else {
                exposeRecoveryFailure(current)
            }
        }
    }

    private suspend fun exposeRecoveryFailure(session: ImportSession) {
        presentation.recoveryReady = false
        presentation.state = TransferUiState.RecoveryFailure(
            safeMessage = appContext.getString(if (preferences?.legacyImportOutcomeUnknown() == true)
                R.string.transfer_recovery_legacy_preferences else R.string.transfer_recovery_blocked),
            canAbort = session.status == ImportSessionStatus.PREPARED,
            canRetryCleanup = session.status == ImportSessionStatus.ABORTED_CLEANUP_PENDING,
        )
    }

    private suspend fun resume(session: ImportSession, confirmed: ConfirmedImport?) {
        if (session.status == ImportSessionStatus.ABORTED_CLEANUP_PENDING) {
            val file = checkedPlanPath(session.normalizedPlanPath)
            preferences?.abandonImport(session.id, session.planDigest)
            check(cleanupAborted(session, file))
            return
        }
        val (_, _, plan, file) = checkNotNull(confirmed)
        when (session.status) {
            ImportSessionStatus.PREPARED -> applyPrepared(session.id, session.planDigest, plan, file)
            ImportSessionStatus.ROOM_APPLIED -> applyPreferencesAndComplete(session.id, session.planDigest, plan, file)
            ImportSessionStatus.PREFERENCES_APPLIED -> finish(session.id, session.planDigest, plan, file)
            ImportSessionStatus.COMPLETED,
            ImportSessionStatus.ABORTED,
            -> withContext(Dispatchers.IO) { deleteJournal(file) }
            ImportSessionStatus.ABORTED_CLEANUP_PENDING -> Unit
        }
    }

    private suspend fun applyPrepared(sessionId: String, digest: String, plan: ImportPlan, file: File) {
        val session = checkNotNull(repository.pending()?.takeIf { it.id == sessionId })
        val patch = JSONObject(session.preferencePatchJson)
        val archiveDigest = patch.optString("archiveDigest").takeIf { it.isNotEmpty() }
        if (archiveDigest != null) {
            val archive = archiveFile(file)
            require(archive.isFile && withContext(Dispatchers.IO) { fileDigest(archive) } == archiveDigest) { "Recovery archive is missing or changed" }
            checkNotNull(restoreArchive)(archive, plan) { restored ->
                patch.put("restoredPublications", JSONArray(restored.map { it.publicationId }.sorted()))
                repository.recordRestoredOriginals(sessionId, digest, patch.toString())
                applyRestoredPlan(checkNotNull(repository.pending()), plan, file)
                true
            }
        } else applyRestoredPlan(session, plan, file)
    }

    private suspend fun applyRestoredPlan(session: ImportSession, plan: ImportPlan, file: File) {
        val restored = restoredPublicationIds(session)
        val verifiedRestored = withContext(Dispatchers.IO) {
            plan.books.mapNotNullTo(linkedSetOf()) { book ->
                val identity = book.identity as? BookIdentity.Local ?: return@mapNotNullTo null
                if (identity !in restored) return@mapNotNullTo null
                val metadata = book.localPublication ?: return@mapNotNullTo null
                val expected = OriginalCatalogState(
                    metadata.format,
                    metadata.originalSha256,
                    metadata.originalSizeBytes,
                    originalAvailable = false,
                )
                identity.takeIf { originals().verifyOriginalForTransferRecovery(identity.publicationId, expected) }
            }
        }
        check(verifiedRestored == restored) { "Prepared transfer originals no longer match reviewed metadata" }
        repository.applyRoomPlan(session.id, session.planDigest, plan, verifiedRestored)
        applyPreferencesAndComplete(session.id, session.planDigest, plan, file)
    }

    private suspend fun applyPreferencesAndComplete(sessionId: String, digest: String, plan: ImportPlan, file: File) {
        applyPreferenceImport(plan.readerPreferences, plan.forceManualEInk, sessionId, digest)
        val status = repository.pending()?.takeIf { it.id == sessionId }?.status
        if (status == ImportSessionStatus.ROOM_APPLIED) check(repository.markPreferencesApplied(sessionId, digest))
        finish(sessionId, digest, plan, file)
    }

    private suspend fun finish(sessionId: String, digest: String, plan: ImportPlan, file: File) {
        val completedAt = Instant.now()
        val summary = ImportSummary(
            sessionId,
            plan.kind,
            plan.books.size,
            plan.shelves.size,
            plan.warnings.size,
            completedAt,
        )
        val status = repository.pending()?.takeIf { it.id == sessionId }?.status
        if (status == ImportSessionStatus.PREFERENCES_APPLIED) check(repository.complete(sessionId, digest, summary))
        withContext(Dispatchers.IO) { deleteJournal(file) }
        clearPendingPlan()
        presentation.state = TransferUiState.Completed(
            TransferCompletion(plan.books.size, plan.shelves.size, plan.warnings.size),
        )
    }

    private fun checkedPlanPath(path: String): File {
        require(planDirectory.isDirectory || planDirectory.mkdirs())
        val directory = planDirectory.canonicalFile
        val file = File(path).canonicalFile
        require(file.parentFile == directory && file.name.endsWith(".json")) { "Invalid normalized plan path" }
        return file
    }

    private fun checkedPlanFile(path: String): File = checkedPlanPath(path).also {
        require(it.isFile) { "Normalized plan missing" }
    }

    private fun writeNormalizedPlan(sessionId: String, bytes: ByteArray): File {
        require(planDirectory.isDirectory || planDirectory.mkdirs())
        val target = File(planDirectory, "$sessionId.json")
        val temporary = File(planDirectory, "$sessionId.tmp")
        try {
            FileOutputStream(temporary).use { output ->
                output.write(bytes)
                output.fd.sync()
            }
            require(temporary.renameTo(target)) { "Unable to commit normalized plan" }
        } finally { temporary.delete() }
        return target
    }

    private fun archiveFile(plan: File) = File(plan.parentFile, plan.name.removeSuffix(".json") + ".zip")
    private fun deleteJournal(plan: File): Boolean {
        val archive = archiveFile(plan)
        val archiveRemoved = archive.delete() || !archive.exists()
        val planRemoved = plan.delete() || !plan.exists()
        return archiveRemoved && planRemoved
    }

    private suspend fun sweepOrphanedJournals(session: ImportSession?) = withContext(Dispatchers.IO) {
        val active = session?.let { checkedPlanPath(it.normalizedPlanPath) }
        val retained = active?.let { setOf(it.name, archiveFile(it).name, it.name.removeSuffix(".json") + ".tmp", archiveFile(it).name + ".tmp") }.orEmpty()
        planDirectory.listFiles()?.forEach { file ->
            if (file.name !in retained && file.isFile && file.extension in setOf("json", "zip", "tmp")) file.delete()
        }
    }

    private suspend fun writeArchive(plan: File, archive: org.tsuyomi.core.publication.PublicationArchiveInspection): String {
        val target = archiveFile(plan)
        val temporary = File(target.parentFile, target.name + ".tmp")
        try {
            archive.openArchive().use { input ->
                FileOutputStream(temporary).use { output ->
                    val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
                    while (true) {
                        kotlinx.coroutines.currentCoroutineContext().ensureActive()
                        val count = input.read(buffer)
                        if (count < 0) break
                        output.write(buffer, 0, count)
                    }
                    output.fd.sync()
                }
            }
            require(temporary.renameTo(target))
            return fileDigest(target)
        } finally { temporary.delete() }
    }

    private fun fileDigest(file: File): String {
        val digest = java.security.MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
            while (true) {
                val count = input.read(buffer)
                if (count < 0) break
                digest.update(buffer, 0, count)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it.toInt() and 0xff) }
    }

    private fun readBounded(input: InputStream): ByteArray {
            val output = java.io.ByteArrayOutputStream(minOf(64 * 1024, MAX_TRANSFER_BYTES))
            val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
            var total = 0
            while (true) {
                val count = input.read(buffer)
                if (count < 0) break
                total += count
                if (total > MAX_TRANSFER_BYTES) return ByteArray(MAX_TRANSFER_BYTES + 1)
                output.write(buffer, 0, count)
            }
            return output.toByteArray()
        }

    private fun clearPendingPlan() {
        pendingBasePlan = null
        pendingPlan = null
        pendingPlanBytes = null
        pendingPlanDigest = null
    }

    private fun restoredPublicationIds(session: ImportSession): Set<BookIdentity.Local> {
        val ids = JSONObject(session.preferencePatchJson).optJSONArray("restoredPublications") ?: return emptySet()
        return (0 until ids.length()).mapTo(linkedSetOf()) { BookIdentity.Local(ids.getString(it)) }
    }

    private fun preferencePatch(plan: ImportPlan, restoredPublications: Set<BookIdentity.Local>): String = JSONObject().apply {
        put("isolationVersion", 1)
        put("reader", plan.readerPreferences != null)
        put("forceManualEInk", plan.forceManualEInk)
        put("restoredPublications", JSONArray(restoredPublications.map { it.publicationId }.sorted()))
    }.toString()

    private fun ImportPlan.toReview(): TransferReview {
        fun ImportWarning.safeLabel(): String =
            listOfNotNull(safeCode, safeRecordRef, fieldName).joinToString(" · ")
        return TransferReview(
            formatLabel = if (kind == ImportKind.HIKARI_BACKUP) "Hikari Novel" else "Tsuyomi JSON",
            bookCount = books.size,
            shelfCount = shelves.size,
            smartCollectionCount = smartCollections.size,
            disabledDraftCount = subscriptionDrafts.size,
            warningCodes = warnings.filter { it.severity == ImportSeverity.WARNING }
                .sortedBy { it.ordinal }
                .map(ImportWarning::safeLabel),
            conflictCodes = warnings.filter { it.severity == ImportSeverity.CONFLICT }
                .sortedBy { it.ordinal }
                .map(ImportWarning::safeLabel),
        )
    }
}

internal fun transferFailureMessage(context: Context, safeCode: String): String {
    val reasonRes = when (safeCode) {
        "unsupported-version" -> R.string.transfer_fail_reason_version
        "transfer-too-large", "record-limit", "warning-limit" -> R.string.transfer_fail_reason_limit
        "dangling-shelf-reference", "shelf-parent-cycle" -> R.string.transfer_fail_reason_reference
        "conflict-review-failed" -> R.string.transfer_fail_reason_conflict
        else -> R.string.transfer_fail_reason_invalid
    }
    return context.getString(R.string.transfer_import_failed_code, context.getString(reasonRes))
}
