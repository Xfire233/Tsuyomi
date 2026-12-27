/*
 * SPDX-FileCopyrightText: 2026 Tsuyomi Contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package org.tsuyomi.core.database

import androidx.room.withTransaction
import org.tsuyomi.shared.librarydomain.LibraryBook
import org.tsuyomi.shared.librarydomain.RemoteMirrorBinding
import org.tsuyomi.shared.librarydomain.RemoteMirrorTargetSnapshot
import org.tsuyomi.shared.model.BookIdentity

/** Counts are display evidence only. This is deliberately not a snapshot usable for COPY. */
data class LibraryMirrorSummary(
    val binding: RemoteMirrorBinding,
    val targets: List<RemoteMirrorTargetSnapshot>,
    val count: Int?,
    val targetCounts: Map<String, Int>,
    val durableOwner: String,
) {
    override fun toString() = "LibraryMirrorSummary(redacted)"
}

suspend fun RoomLibraryRepository.libraryMirrorSummary(
    sourceId: String, owner: String, alignment: String? = null,
    proof: ProtectedSourceAuthority? = null, historical: Boolean = false,
): LibraryMirrorSummary? = database.withTransaction {
    val dao = database.libraryDao()
    val remote = RoomRemoteLibraryStore(database, dao, RoomLibraryCatalogStore(database, dao))
    val binding = remote.alignedBinding(sourceId, owner, alignment) ?: return@withTransaction null
    val saved = dao.mirrorEvidence(sourceId, owner, "favorites")
    if (proof == null) {
        if (saved != null) return@withTransaction null
    } else {
        require(proof.sourceId == sourceId && proof.durableOwner == owner && proof.mirrorAlignment == alignment)
        if (saved == null) return@withTransaction null
        val display = dao.mirrorEvidence(sourceId, owner, "favorites-display")
        if (historical) {
            if (display != null || proof.accountId != null || !saved.sameCredentialCustody(proof)) return@withTransaction null
        } else {
            if (display == null || (alignment == null && !display.sameCredentialCustody(proof)) ||
                display.packageSha256 != saved.packageSha256 || display.effectiveGrant != saved.effectiveGrant ||
                display.observedAtEpochMilli != saved.observedAtEpochMilli ||
                (alignment == null && saved.credentialRevision != proof.credentialRevision)) return@withTransaction null
        }
    }
    val complete = remote.hasCompleteMirrorEvidence(sourceId, owner, saved)
    if (!complete && proof != null && !dao.hasMirrorItems(sourceId, owner)) return@withTransaction null
    val targets = if (proof != null) emptyList() else dao.remoteMirrorTargets(sourceId, owner).filterNot { it.frozen }.map {
        RemoteMirrorTargetSnapshot(sourceId, it.targetId, it.displayName, it.parentId, it.kind, false, it.updatedAtEpochSecond)
    }
    val groups = if (!complete) emptyList() else dao.mirrorGroupCounts(sourceId, owner)
    LibraryMirrorSummary(RemoteMirrorBinding(sourceId, binding.displayName, false, binding.updatedAtEpochSecond),
        targets, if (complete) groups.sumOf { it.memberCount } else null,
        groups.mapNotNull { group -> group.targetId?.let { it to group.memberCount } }.toMap(), owner)
}

suspend fun RoomLibraryRepository.mirrorUpdateBooks(owners: Map<String, String>, ids: Collection<BookIdentity>): List<LibraryBook> =
    database.withTransaction {
        val dao = database.libraryDao()
        buildList {
            for ((source, updates) in ids.filterIsInstance<BookIdentity.Remote>().groupBy { it.sourceId }) {
                val owner = owners[source] ?: continue
                for (batch in updates.chunked(128)) {
                    dao.mirrorUpdateBooks(source, owner, batch.map { it.remoteBookId }).mapTo(this) { it.toDomain() }
                }
            }
        }
    }
