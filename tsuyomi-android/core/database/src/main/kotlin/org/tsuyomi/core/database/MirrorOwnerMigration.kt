/*
 * SPDX-FileCopyrightText: 2026 Tsuyomi Contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package org.tsuyomi.core.database

import androidx.sqlite.db.SupportSQLiteDatabase
import org.json.JSONObject

internal const val LEGACY_UNOWNED_MIRROR_OWNER = "LEGACY_UNOWNED"

internal fun isQueryableMirrorOwner(owner: String): Boolean = owner.isNotBlank() &&
    owner != LEGACY_UNOWNED_MIRROR_OWNER && !owner.startsWith("$LEGACY_UNOWNED_MIRROR_OWNER:")

/** Runs inside Room's v20→v21 transaction; never reads the current installation or login. */
internal fun migrateMirrorOwnersToV21(database: SupportSQLiteDatabase) = with(database) {
    val mirrorTables = listOf("remote_mirror_bindings", "remote_mirror_targets", "remote_mirror_items", "protected_source_observations")
    mirrorTables.forEach { execSQL("ALTER TABLE $it RENAME TO v20_$it") }
    execSQL("""
        CREATE TABLE remote_mirror_bindings (
            source_id TEXT NOT NULL, durable_owner TEXT NOT NULL, display_name TEXT NOT NULL,
            frozen INTEGER NOT NULL, updated_at_epoch_second INTEGER NOT NULL, mirror_alignment TEXT,
            PRIMARY KEY(source_id, durable_owner)
        )
    """)
    execSQL("""
        CREATE TABLE remote_mirror_targets (
            source_id TEXT NOT NULL, durable_owner TEXT NOT NULL, target_id TEXT NOT NULL, display_name TEXT NOT NULL,
            parent_id TEXT, kind TEXT NOT NULL, frozen INTEGER NOT NULL, updated_at_epoch_second INTEGER NOT NULL,
            PRIMARY KEY(source_id, durable_owner, target_id),
            FOREIGN KEY(source_id, durable_owner) REFERENCES remote_mirror_bindings(source_id, durable_owner) ON DELETE CASCADE
        )
    """)
    execSQL("""
        CREATE TABLE remote_mirror_items (
            source_id TEXT NOT NULL, durable_owner TEXT NOT NULL, remote_book_id TEXT NOT NULL, target_id TEXT,
            updated_at_epoch_second INTEGER NOT NULL, first_observed_at_epoch_second INTEGER,
            PRIMARY KEY(source_id, durable_owner, remote_book_id),
            FOREIGN KEY(source_id, remote_book_id) REFERENCES books(source_id, remote_book_id) ON DELETE CASCADE,
            FOREIGN KEY(source_id, durable_owner) REFERENCES remote_mirror_bindings(source_id, durable_owner) ON DELETE CASCADE
        )
    """)
    execSQL("""
        CREATE TABLE protected_source_observations (
            source_id TEXT NOT NULL, durable_owner TEXT NOT NULL, kind TEXT NOT NULL, package_sha256 TEXT NOT NULL,
            effective_grant TEXT NOT NULL, credential_hmac TEXT NOT NULL, credential_revision TEXT NOT NULL,
            owner_generation INTEGER NOT NULL, account_id TEXT, normalized_json TEXT NOT NULL, observed_at_epoch_milli INTEGER NOT NULL,
            PRIMARY KEY(source_id, durable_owner, kind)
        )
    """)
    execSQL("""
        CREATE TEMP TABLE v21_mirror_proof (
            source_id TEXT PRIMARY KEY, durable_owner TEXT NOT NULL, mirror_alignment TEXT,
            complete_at_epoch_second INTEGER, mirror_usable INTEGER NOT NULL DEFAULT 1
        )
    """)
    collectV20MirrorProof()
    // A legacy ACK could patch ADD/MOVE or delete on REMOVE without a readback. Legacy marker
    // timestamps and partial actor stamps do not prove a later replacement repaired those rows.
    // Even at a proven complete publication, a same-second ACK has no recoverable ordering.
    execSQL("""
        UPDATE v21_mirror_proof SET mirror_usable = 0
        WHERE EXISTS (
            SELECT 1 FROM remote_library_reconciliation r
            WHERE r.source_id = v21_mirror_proof.source_id
                AND (r.durable_owner IS NULL OR r.durable_owner = v21_mirror_proof.durable_owner)
                AND r.state = 'CONFIRMED' AND upper(r.operation) IN ('ADD', 'REMOVE', 'MOVE')
                AND NOT COALESCE((${nativeV20Readback("r")}), 0)
                AND (v21_mirror_proof.complete_at_epoch_second IS NULL
                    OR r.updated_at_epoch_second >= v21_mirror_proof.complete_at_epoch_second)
        )
    """)

    val unknown = "'$LEGACY_UNOWNED_MIRROR_OWNER'"
    execSQL("""
        INSERT INTO remote_mirror_bindings
        SELECT b.source_id, COALESCE(p.durable_owner, $unknown), b.display_name,
            CASE WHEN p.durable_owner IS NULL THEN 1 ELSE b.frozen END,
            b.updated_at_epoch_second, p.mirror_alignment
        FROM v20_remote_mirror_bindings b LEFT JOIN v21_mirror_proof p ON p.source_id = b.source_id AND p.mirror_usable = 1
    """)
    // A v20 replacement froze old targets, even on a different owner's pull. No timestamp or
    // matching target ID can give those leftover targets provenance. Preserve them separately,
    // along with any v20 children whose source never had a binding.
    execSQL("""
        INSERT INTO remote_mirror_bindings
        SELECT retained.source_id, $unknown, COALESCE(b.display_name, retained.source_id), 1,
            COALESCE(b.updated_at_epoch_second, 0), NULL
        FROM (
            SELECT source_id FROM v20_remote_mirror_targets t
            WHERE t.frozen != 0 OR NOT EXISTS(SELECT 1 FROM v20_remote_mirror_bindings b WHERE b.source_id = t.source_id)
            UNION
            SELECT source_id FROM v20_remote_mirror_items i
            WHERE NOT EXISTS(SELECT 1 FROM v20_remote_mirror_bindings b WHERE b.source_id = i.source_id)
        ) retained
        LEFT JOIN v20_remote_mirror_bindings b USING(source_id)
        WHERE NOT EXISTS(SELECT 1 FROM remote_mirror_bindings bound WHERE bound.source_id = retained.source_id AND bound.durable_owner = $unknown)
    """)
    execSQL("""
        INSERT INTO remote_mirror_targets
        SELECT t.source_id, COALESCE(CASE WHEN t.frozen = 0 THEN p.durable_owner END, $unknown), t.target_id,
            t.display_name, t.parent_id, t.kind,
            CASE WHEN t.frozen = 0 AND p.durable_owner IS NOT NULL THEN 0 ELSE 1 END, t.updated_at_epoch_second
        FROM v20_remote_mirror_targets t LEFT JOIN v21_mirror_proof p ON p.source_id = t.source_id AND p.mirror_usable = 1
    """)
    // v20 overwrote the member's update time on pulls and target changes; none of its clocks
    // prove when a continuous membership was first observed.
    execSQL("""
        INSERT INTO remote_mirror_items
        SELECT i.source_id, COALESCE(p.durable_owner, $unknown), i.remote_book_id, i.target_id,
            i.updated_at_epoch_second, NULL
        FROM v20_remote_mirror_items i LEFT JOIN v21_mirror_proof p ON p.source_id = i.source_id AND p.mirror_usable = 1
    """)
    migrateV20ProtectedObservations(unknown)
    execSQL("DROP TABLE v21_mirror_proof")
    mirrorTables.asReversed().forEach { execSQL("DROP TABLE v20_$it") }
    execSQL("CREATE INDEX index_remote_mirror_items_source_id_remote_book_id ON remote_mirror_items(source_id, remote_book_id)")
}

private fun SupportSQLiteDatabase.collectV20MirrorProof() {
    query("""
        SELECT b.source_id, marker.kind, marker.normalized_json, marker.credential_revision, a.normalized_json,
            CASE WHEN marker.package_sha256 = '' AND marker.effective_grant = '' AND marker.credential_hmac = ''
                AND marker.owner_generation = 0 AND marker.account_id IS NULL THEN 1 ELSE 0 END AS valid_marker,
            CASE WHEN f.kind IS NULL AND a.kind IS NULL AND d.kind IS NULL THEN 1 ELSE 0 END AS legacy_only,
            CASE WHEN ${sameV20Authority("a", "f")} AND a.observed_at_epoch_milli = f.observed_at_epoch_milli
                AND f.package_sha256 <> '' AND f.effective_grant <> '' AND f.credential_hmac <> '' AND f.credential_revision <> ''
                AND (d.kind IS NULL OR (d.package_sha256 = f.package_sha256 AND d.effective_grant = f.effective_grant
                    AND d.observed_at_epoch_milli = f.observed_at_epoch_milli
                    AND d.normalized_json IN ('native', 'display-only', 'browser')))
                THEN 1 ELSE 0 END AS valid_actor, f.observed_at_epoch_milli
        FROM v20_remote_mirror_bindings b
        LEFT JOIN v20_protected_source_observations marker ON marker.source_id = b.source_id AND marker.kind = 'legacy-mirror-owner'
        LEFT JOIN v20_protected_source_observations a ON a.source_id = b.source_id AND a.kind = 'favorites-actor'
        LEFT JOIN v20_protected_source_observations f ON f.source_id = b.source_id AND f.kind = 'favorites'
        LEFT JOIN v20_protected_source_observations d ON d.source_id = b.source_id AND d.kind = 'favorites-display'
    """).use { rows ->
        while (rows.moveToNext()) {
            val markerPresent = !rows.isNull(1)
            val legacyOwner = if (rows.getInt(5) != 0) rows.getString(2).takeIf(::isQueryableMirrorOwner) else null
            if (markerPresent && legacyOwner == null) continue
            val actor = if (rows.getInt(7) != 0) parseV20FavoritesActor(rows.getString(4)) else null
            val owner = when {
                rows.getInt(6) != 0 -> legacyOwner
                actor != null -> actor.owner.takeIf {
                    legacyOwner == null || legacyOwner == it
                }
                // Conflicting or incomplete protected evidence blocks the whole projection; in
                // particular, don't hide a broken display proof while leaving native COPY enabled.
                else -> null
            } ?: continue
            val alignment = if (markerPresent) rows.getString(3).takeIf(String::isNotBlank) else null
            val completeAt = if (actor?.complete == true) Math.floorDiv(rows.getLong(8), 1_000L) else null
            execSQL("INSERT INTO v21_mirror_proof (source_id, durable_owner, mirror_alignment, complete_at_epoch_second) VALUES (?, ?, ?, ?)",
                arrayOf<Any?>(rows.getString(0), owner, alignment, completeAt))
        }
    }
}

private data class V20FavoritesActor(val owner: String, val complete: Boolean)

private fun parseV20FavoritesActor(payload: String): V20FavoritesActor? {
    if (!payload.trimStart().startsWith('{')) {
        return payload.takeIf(::isQueryableMirrorOwner)?.let { V20FavoritesActor(it, complete = false) }
    }
    val actor = runCatching { JSONObject(payload) }.getOrNull() ?: return null
    val owner = (actor.opt("durableOwner") as? String)?.takeIf(::isQueryableMirrorOwner) ?: return null
    return V20FavoritesActor(owner, complete = actor.opt("membershipComplete") == true)
}

// The old SDK ACK writer omitted these fields; Modern wrote both generations from its lease.
// Only native ADD/REMOVE reached CONFIRMED through the exact independent readback path.
private fun nativeV20Readback(r: String): String = """
    upper($r.operation) IN ('ADD', 'REMOVE')
    AND length($r.credential_authority) = 64 AND $r.credential_authority NOT GLOB '*[^0-9a-f]*'
    AND trim($r.credential_storage_revision) <> ''
    AND $r.captured_owner_generation >= 0 AND $r.captured_owner_generation = $r.registry_generation
    AND ($r.write_identity_mode = 'credential-bound'
        OR ($r.write_identity_mode = 'stable-site-account' AND trim($r.account_id) <> ''))
"""

private fun sameV20Authority(a: String, b: String): String = """
    $a.package_sha256 = $b.package_sha256 AND $a.effective_grant = $b.effective_grant
    AND $a.credential_hmac = $b.credential_hmac AND $a.credential_revision = $b.credential_revision
    AND $a.owner_generation = $b.owner_generation AND $a.account_id IS $b.account_id
"""

private fun SupportSQLiteDatabase.migrateV20ProtectedObservations(unknown: String) {
    // Keep an exact native readback pointer, not an ACK ledger pointer or a literal list sighting.
    // The ledger's credential-bound HMAC can differ from the source display HMAC on its pointer.
    execSQL("""
        INSERT INTO protected_source_observations
        SELECT o.source_id, COALESCE(CASE
            WHEN p.mirror_usable = 1 AND o.kind IN ('favorites', 'favorites-display', 'favorites-actor') THEN p.durable_owner
            WHEN o.kind = 'history' AND ${sameV20Authority("o", "f")} THEN p.durable_owner
            WHEN r.id IS NOT NULL AND r.durable_owner IS NOT NULL AND trim(r.durable_owner) <> ''
                AND r.durable_owner <> $unknown AND r.durable_owner NOT GLOB '$LEGACY_UNOWNED_MIRROR_OWNER:*'
                AND o.kind = 'favorite-target:' || r.durable_owner || ':' || r.remote_book_id
                AND r.state = 'CONFIRMED' AND ${nativeV20Readback("r")}
                AND o.package_sha256 = r.package_digest AND o.effective_grant = r.capability_set_fingerprint
                AND o.credential_revision = r.credential_storage_revision AND o.owner_generation = r.captured_owner_generation
                AND o.account_id IS r.account_id AND o.observed_at_epoch_milli >= 1000 * r.updated_at_epoch_second
                AND o.observed_at_epoch_milli < 1000 * (r.updated_at_epoch_second + 1)
                AND length(o.credential_hmac) = 64 AND o.credential_hmac NOT GLOB '*[^0-9a-f]*'
                AND (r.write_identity_mode = 'credential-bound' OR o.credential_hmac = r.credential_authority) THEN r.durable_owner
            END, $unknown), o.kind, o.package_sha256, o.effective_grant, o.credential_hmac, o.credential_revision,
            o.owner_generation, o.account_id, o.normalized_json, o.observed_at_epoch_milli
        FROM v20_protected_source_observations o
        LEFT JOIN v21_mirror_proof p USING(source_id)
        LEFT JOIN v20_protected_source_observations f ON f.source_id = o.source_id AND f.kind = 'favorites'
        LEFT JOIN remote_library_reconciliation r ON r.source_id = o.source_id AND r.id =
            CASE WHEN substr(o.kind, 1, 16) = 'favorite-target:' THEN o.normalized_json END
        WHERE o.kind <> 'legacy-mirror-owner'
    """)
}
