/*
 * SPDX-FileCopyrightText: 2026 Tsuyomi Contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package org.tsuyomi.core.database

import androidx.room.ColumnInfo
import androidx.room.Entity
import org.tsuyomi.core.database.room.RemoteLibraryReconciliationEntity
import org.tsuyomi.shared.librarydomain.LibraryBook
import org.tsuyomi.shared.locator.ReaderLocator
import org.tsuyomi.shared.model.BookIdentity

/** Native ownership only; excluded from portable transfer. Never contains browser session bytes. */
data class ProtectedSourceAuthority(
    val sourceId: String,
    val packageSha256: String,
    val effectiveGrantFingerprint: String,
    val credentialAuthorityHmac: String,
    val credentialRevision: String,
    val ownerGeneration: Long,
    val durableOwner: String,
    val accountId: String? = null,
    val mirrorAlignment: String? = null,
) {
    init {
        require(sourceId.isNotBlank() && packageSha256.matches(Regex("[a-f0-9]{64}")))
        require(effectiveGrantFingerprint.isNotBlank() && credentialAuthorityHmac.matches(Regex("[a-f0-9]{64}")))
        require(credentialRevision.isNotBlank() && ownerGeneration >= 0)
        require(isQueryableMirrorOwner(durableOwner))
    }
    override fun toString(): String = "ProtectedSourceAuthority(redacted)"
}

data class ProtectedSourceObservation(val normalizedJson: String, val observedAtEpochMilli: Long)
data class ProtectedHistoryImport(
    val book: LibraryBook,
    val locator: ReaderLocator,
    val adopt: Boolean = false,
    val strictlyLaterDirectoryOrder: List<String>? = null,
    val autoAdoptOnlyIfStrictlyLaterOrMissing: Boolean = false,
)

enum class ProtectedHistoryImportOutcome { IMPORTED, PRESERVED }

data class ProtectedHistoryImportResult(
    val outcomes: Map<BookIdentity.Remote, ProtectedHistoryImportOutcome>,
    /** Committed metadata or progress writes, including metadata-only updates for preserved progress. */
    val changed: Boolean,
    val skippedDueToLocalProgress: Int = 0,
)

@Entity(tableName = "protected_source_observations", primaryKeys = ["source_id", "durable_owner", "kind"])
internal data class ProtectedSourceObservationEntity(
    @ColumnInfo(name = "source_id") val sourceId: String,
    @ColumnInfo(name = "durable_owner") val durableOwner: String,
    val kind: String,
    @ColumnInfo(name = "package_sha256") val packageSha256: String,
    @ColumnInfo(name = "effective_grant") val effectiveGrant: String,
    @ColumnInfo(name = "credential_hmac") val credentialHmac: String,
    @ColumnInfo(name = "credential_revision") val credentialRevision: String,
    @ColumnInfo(name = "owner_generation") val ownerGeneration: Long,
    @ColumnInfo(name = "account_id") val accountId: String?,
    @ColumnInfo(name = "normalized_json") val normalizedJson: String,
    @ColumnInfo(name = "observed_at_epoch_milli") val observedAtEpochMilli: Long,
) {
    fun ownedBy(authority: ProtectedSourceAuthority): Boolean = sameCredential(authority) &&
        ownerGeneration == authority.ownerGeneration

    /** Same site credential/account regardless of the process-scoped owner generation. */
    fun sameCredential(authority: ProtectedSourceAuthority): Boolean = sameCredentialCustody(authority) &&
        accountId == authority.accountId

    /** Stable custody proof only; does not establish a live account or process owner. */
    fun sameCredentialCustody(authority: ProtectedSourceAuthority): Boolean = sourceId == authority.sourceId &&
        durableOwner == authority.durableOwner &&
        packageSha256 == authority.packageSha256 && effectiveGrant == authority.effectiveGrantFingerprint &&
        credentialHmac == authority.credentialAuthorityHmac && credentialRevision == authority.credentialRevision
}

internal fun ProtectedSourceAuthority.observation(kind: String, json: String, observedAt: Long) =
    ProtectedSourceObservationEntity(sourceId, durableOwner, kind, packageSha256, effectiveGrantFingerprint,
        credentialAuthorityHmac, credentialRevision, ownerGeneration, accountId, json, observedAt)

private val favoriteCredentialDigest = Regex("[a-f0-9]{64}")

/** Only the Modern writer captures this identity and native custody before the operation. */
internal fun RemoteLibraryReconciliationEntity.hasNativeFavoriteWriteProof(): Boolean =
    (operation.equals("ADD", true) || operation.equals("REMOVE", true)) &&
        capturedOwnerGeneration == registryGeneration && registryGeneration >= 0 &&
        credentialAuthority?.matches(favoriteCredentialDigest) == true && !credentialStorageRevision.isNullOrBlank() &&
        (writeIdentityMode == "credential-bound" || writeIdentityMode == "stable-site-account" && !accountId.isNullOrBlank())
