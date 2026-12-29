/*
 * SPDX-FileCopyrightText: 2026 Tsuyomi Contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package org.tsuyomi.source.extensionmanager

import org.tsuyomi.core.files.QuotaFileStore
import org.tsuyomi.core.files.StorageException
import org.tsuyomi.shared.sourcecontract.SourceId

/** Stores only the active verified archive for each source. Replacements are atomic in [QuotaFileStore]. */
class InstalledExtensionStore(private val files: QuotaFileStore) {
    // One immutable value per active file, bounded by the existing store quota. Never seed
    // this from a caller's candidate; only verifier output over privately owned bytes qualifies.
    private class Resident(val verified: VerifiedHxpPackage, verifier: HxpArchiveVerifier) {
        val api = verifier.hostApiVersion
        val limits = verifier.limits
    }
    private val active = java.util.concurrent.ConcurrentHashMap<SourceId, Resident>()

    /** A retirement check only. This neither reads disk nor authorizes execution. */
    fun isCurrent(verified: VerifiedHxpPackage): Boolean = active[verified.manifest.sourceId]?.verified === verified

    /** Check already verified bytes without waiting for another archive's verifier. The
     * comparison buffer is only used inside QuotaFileStore's serialized stream callback.
     * As with isCurrent, the caller still owns journal, transfer and trust admission. */
    fun matchesCurrentArchive(verified: VerifiedHxpPackage): Boolean {
        val sourceId = verified.manifest.sourceId
        val resident = active[sourceId] ?: return false
        if (resident.verified !== verified) return false
        val matches = try {
            compareArchive(sourceId, verified)
        } catch (_: StorageException) {
            false
        }
        if (!matches) active.remove(sourceId, resident)
        return matches && isCurrent(verified)
    }

    @Synchronized
    internal fun readVerified(sourceId: SourceId, verifier: HxpArchiveVerifier): VerifiedHxpPackage? {
        val resident = active[sourceId]
        val reusable = resident != null && resident.api == verifier.hostApiVersion && resident.limits == verifier.limits &&
            verifier.matchesCurrentPublisher(resident.verified)
        if (resident != null && reusable && matchesActive(sourceId, resident.verified)) return resident.verified
        active.remove(sourceId)
        val bytes = readActive(sourceId) ?: return null
        val verified = verifier.verify(bytes)
        if (verified.manifest.sourceId != sourceId || !verifier.matchesCurrentPublisher(verified) ||
            !matchesActive(sourceId, verified)) {
            throw HxpVerificationException(HxpVerificationError.INTEGRITY_MISMATCH)
        }
        active[sourceId] = Resident(verified, verifier)
        return verified
    }

    private fun matchesActive(sourceId: SourceId, verified: VerifiedHxpPackage): Boolean = try {
        compareArchive(sourceId, verified)
    } catch (error: StorageException) {
        active.remove(sourceId)
        throw ExtensionInstallException(ExtensionInstallError.STORAGE_UNAVAILABLE, error)
    }

    private fun compareArchive(sourceId: SourceId, verified: VerifiedHxpPackage): Boolean =
        files.readStream(path(sourceId)) { verified.matchesArchive(it, ByteArray(16 * 1024)) } == true

    @Synchronized
    internal fun replaceActive(verified: VerifiedHxpPackage, verifier: HxpArchiveVerifier) {
        writeActive(verified)
        active[verified.manifest.sourceId] = Resident(verified, verifier)
    }

    @Synchronized
    fun writeActive(verified: VerifiedHxpPackage) {
        try {
            files.write(path(verified.manifest.sourceId), verified.archiveBytes)
            active.remove(verified.manifest.sourceId)
        } catch (error: StorageException) {
            throw ExtensionInstallException(ExtensionInstallError.STORAGE_UNAVAILABLE, error)
        }
    }
    /** Reinstates exact prior bytes if the post-write trust commit fails. */
    @Synchronized
    internal fun restoreActive(sourceId: SourceId, prior: ByteArray?) {
        try {
            if (prior == null) files.delete(path(sourceId)) else files.write(path(sourceId), prior)
            active.remove(sourceId)
        } catch (error: StorageException) {
            throw ExtensionInstallException(ExtensionInstallError.STORAGE_UNAVAILABLE, error)
        }
    }

    fun readActive(sourceId: SourceId): ByteArray? = try {
        files.read(path(sourceId))
    } catch (error: StorageException) {
        throw ExtensionInstallException(ExtensionInstallError.STORAGE_UNAVAILABLE, error)
    }

    @Synchronized
    fun remove(sourceId: SourceId): Boolean = files.delete(path(sourceId)).also { active.remove(sourceId) }

    @Synchronized
    fun installedSourceIds(): List<SourceId> = files.entries()
        .mapNotNull { stored ->
            stored.relativePath.removePrefix("active/")
                .removeSuffix(".hxp")
                .takeIf { stored.relativePath == "active/$it.hxp" }
                ?.let { runCatching { SourceId(it) }.getOrNull() }
        }
        .sortedBy { it.value }
        .also { ids -> active.keys.retainAll(ids.toSet()) }

    fun recoveryPending(): Boolean = files.inspect("activation/rollback") { true } == true

    internal fun writeActivationJournal(bytes: ByteArray) {
        try {
            files.write("activation/rollback", bytes)
        } catch (error: StorageException) {
            throw ExtensionInstallException(ExtensionInstallError.STORAGE_UNAVAILABLE, error)
        }
    }
    internal fun readActivationJournal(): ByteArray? = files.read("activation/rollback")
    internal fun clearActivationJournal() { check(files.delete("activation/rollback")) }

    private fun path(sourceId: SourceId): String = "active/${sourceId.value}.hxp"
}

enum class ExtensionInstallError {
    STORAGE_UNAVAILABLE,
    APPROVAL_MISMATCH,
    DOWNGRADE_REQUIRES_CONFIRMATION,
    LEGACY_MIGRATION_REQUIRES_CONFIRMATION,
    REPLAY_REJECTED,
    REPOSITORY_VERSION_REJECTED,
    KEY_ROTATION_NOT_AUTHORIZED,
    REPOSITORY_BINDING_MISMATCH,
    UNSIGNED_REPOSITORY_REJECTED,
    REPOSITORY_ACTIVE_UNVERIFIABLE,
    CANDIDATE_RECHECK_FAILED,
    CAPABILITY_GRANT_REQUIRED,
    PACKAGE_GRANT_REQUIRED,
    INSTALLED_PACKAGE_INVALID,
}

class ExtensionInstallException(
    val error: ExtensionInstallError,
    cause: Throwable? = null,
) : Exception(error.name, cause)
