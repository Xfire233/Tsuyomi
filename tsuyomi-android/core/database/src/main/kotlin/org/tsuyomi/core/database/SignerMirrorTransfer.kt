/*
 * SPDX-FileCopyrightText: 2026 Tsuyomi Contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package org.tsuyomi.core.database

import java.security.MessageDigest
import org.tsuyomi.core.database.room.LibraryDao

/** Room step of committed installer rollforward; the caller holds the transaction. */
internal suspend fun LibraryDao.transferSignerMirror(
    sourceId: String, oldOwner: String, newOwner: String, privatePartition: String,
    fromLegacySession: Boolean,
) {
    val digest = Regex("[a-f0-9]{64}")
    require(sourceId.isNotBlank() && privatePartition.isNotBlank())
    require(oldOwner.matches(digest) && newOwner.matches(digest) && oldOwner != newOwner)

    val oldBinding = remoteMirrorBinding(sourceId, oldOwner)
    val observations = protectedObservationsWithPrefix(sourceId, oldOwner, "")
    val records = reconciliationsForOwner(sourceId, oldOwner)
    if (oldBinding == null && observations.isEmpty() && records.isEmpty()) return

    val newBinding = remoteMirrorBinding(sourceId, newOwner)
    val destinationObservations = protectedObservationsWithPrefix(sourceId, newOwner, "")
    val conflict = (oldBinding != null || observations.isNotEmpty()) &&
        (newBinding != null || destinationObservations.isNotEmpty())
    val destination = if (conflict) {
        val scope = "$LEGACY_UNOWNED_MIRROR_OWNER:${sha256("signer-mirror-conflict-v1\u0000$sourceId\u0000$oldOwner\u0000$newOwner")}"
        if (newBinding != null) upsertRemoteMirrorBinding(newBinding.copy(frozen = true))
        // Preserve destination evidence in place. Even a destination with pointers but no binding
        // must wait for complete same-owner traversal before using its old mirror assertions.
        upsertProtectedObservation(ProtectedSourceObservationEntity(
            sourceId, newOwner, "mirror-conflict", "", "", "", "", 0, null, "", 0,
        ))
        scope
    } else newOwner
    val currentAlignment = sha256("source-mirror-alignment-v1\u0000$privatePartition")
    val admitLegacyAlignment = fromLegacySession && !conflict && oldBinding != null &&
        !oldBinding.frozen && oldBinding.mirrorAlignment == null

    if (oldBinding != null) {
        upsertRemoteMirrorBinding(oldBinding.copy(durableOwner = destination, frozen = conflict || oldBinding.frozen,
            mirrorAlignment = if (admitLegacyAlignment) currentAlignment else oldBinding.mirrorAlignment))
        val targets = remoteMirrorTargets(sourceId, oldOwner).map { it.copy(durableOwner = destination) }
        if (targets.isNotEmpty()) upsertRemoteMirrorTargets(targets)
        val members = remoteMirrorItems(sourceId, oldOwner).map { it.copy(durableOwner = destination) }
        if (members.isNotEmpty()) upsertRemoteMirrorItems(members)
        deleteRemoteMirrorBinding(sourceId, oldOwner)
    }

    val oldPrefix = "favorite-target:$oldOwner:"
    val nextPrefix = "favorite-target:$destination:"
    val byId = records.associateBy { it.id }
    val existingDestinationBooks = reconciliationsForOwner(sourceId, newOwner).mapTo(hashSetOf()) { it.remoteBookId }
    val favorites = observations.firstOrNull { it.kind == "favorites" }
    val display = observations.firstOrNull { it.kind == "favorites-display" }
    for (row in observations) {
        val moved = when {
            conflict -> row.copy(durableOwner = destination)
            row.kind == "favorites-actor" -> row.copy(durableOwner = destination,
                normalizedJson = rekeyMirrorCompleteness(row.normalizedJson, oldOwner, destination))
            row.kind == "favorites-display" -> row.copy(durableOwner = destination,
                normalizedJson = if (row.normalizedJson == "browser") "browser" else "display-only")
            row.kind.startsWith(oldPrefix) -> {
                val book = row.kind.removePrefix(oldPrefix)
                val record = byId[row.normalizedJson] ?: continue
                if (book.isBlank() || book in existingDestinationBooks || record.remoteBookId != book || record.state != "CONFIRMED" ||
                    !record.hasNativeFavoriteWriteProof()) continue
                val aligned = if (row.packageSha256.isBlank()) row.credentialRevision == currentAlignment
                    else admitLegacyAlignment || oldBinding?.mirrorAlignment == currentAlignment
                if (!aligned) continue
                // A transferred target remains display knowledge, not a new native credential proof.
                row.copy(durableOwner = destination, kind = "$nextPrefix$book", packageSha256 = "",
                    effectiveGrant = "", credentialHmac = "", credentialRevision = currentAlignment, ownerGeneration = 0, accountId = null)
            }
            else -> row.copy(durableOwner = destination)
        }
        upsertProtectedObservation(moved)
    }
    if (!conflict && favorites != null && display == null) {
        upsertProtectedObservation(favorites.copy(durableOwner = destination, kind = "favorites-display", normalizedJson = "display-only"))
    }
    deleteProtectedObservations(sourceId, oldOwner)

    for (record in records) {
        val next = when (record.state) {
            "PENDING_USER_ACTION" -> "CANCELLED"
            "IN_FLIGHT" -> "UNRESOLVED"
            else -> record.state
        }
        val diagnostic = if (next != record.state) "signer-owner-retired" else record.diagnosticId
        // Every old revision is retired, including already unresolved/confirmed records. Never
        // merge a predecessor with an independent destination ledger for the same target.
        val ledgerDestination = if (conflict || record.remoteBookId !in existingDestinationBooks) destination else
            "$LEGACY_UNOWNED_MIRROR_OWNER:${sha256("signer-ledger-conflict-v1\u0000$sourceId\u0000$oldOwner\u0000$newOwner") }"
        check(moveRetiredReconciliation(record.id, sourceId, oldOwner, record.state, record.revision,
            ledgerDestination, next, diagnostic) == 1)
    }
}

private fun sha256(value: String): String = MessageDigest.getInstance("SHA-256")
    .digest(value.encodeToByteArray()).joinToString("") { "%02x".format(it.toInt() and 255) }

private fun rekeyMirrorCompleteness(payload: String, oldOwner: String, newOwner: String): String =
    if (payload == oldOwner) newOwner else runCatching {
        val actor = org.json.JSONObject(payload)
        if (actor.optString("durableOwner") == oldOwner) actor.put("durableOwner", newOwner).toString() else payload
    }.getOrDefault(payload)
