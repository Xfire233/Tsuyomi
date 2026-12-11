/*
 * SPDX-FileCopyrightText: 2026 Tsuyomi Contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package org.tsuyomi.core.database

import androidx.sqlite.db.SupportSQLiteDatabase

/** v20 has no read provenance. Retain its payloads inline so both migration and fresh install have the same Room tables. */
internal fun migrateUpdates20To21(db: SupportSQLiteDatabase) {
    val indexes = mapOf(
        "update_sessions" to "index_update_sessions_state_lease_expires_at_millis",
        "update_session_items" to "index_update_session_items_session_id_state",
        "update_baselines" to null,
        "unresolved_updates" to "index_unresolved_updates_detected_at_millis",
        "update_ignore_undos" to "index_update_ignore_undos_expires_at_millis",
    )
    indexes.forEach { (table, index) ->
        db.execSQL("ALTER TABLE $table RENAME TO ${table}_legacy_unowned")
        if (index != null) db.execSQL("DROP INDEX IF EXISTS $index")
    }
    db.execSQL("""
        CREATE TABLE update_sessions (
            session_id TEXT NOT NULL PRIMARY KEY, trigger TEXT NOT NULL, requested_sources_json TEXT,
            source_bindings_json TEXT NOT NULL, mirror_reasons_json TEXT NOT NULL, state TEXT NOT NULL,
            total INTEGER NOT NULL, completed INTEGER NOT NULL, updated INTEGER NOT NULL, failed INTEGER NOT NULL,
            reason TEXT, lease_expires_at_millis INTEGER, lease_owner_token TEXT,
            cancellation_requested INTEGER NOT NULL, started_at_millis INTEGER NOT NULL, finished_at_millis INTEGER
        )
    """.trimIndent())
    db.execSQL("CREATE INDEX index_update_sessions_state_lease_expires_at_millis ON update_sessions(state, lease_expires_at_millis)")
    db.execSQL("""
        CREATE TABLE update_session_items (
            session_id TEXT NOT NULL, source_id TEXT NOT NULL, remote_book_id TEXT NOT NULL,
            captured_title TEXT NOT NULL, local_pin INTEGER NOT NULL, mirror_owner TEXT, mirror_alignment TEXT,
            result_scope TEXT, read_generation TEXT, state TEXT NOT NULL, reason TEXT, anchor TEXT,
            PRIMARY KEY(session_id, source_id, remote_book_id)
        )
    """.trimIndent())
    db.execSQL("CREATE INDEX index_update_session_items_session_id_state ON update_session_items(session_id, state)")
    db.execSQL("""
        CREATE TABLE update_baselines (
            source_id TEXT NOT NULL, remote_book_id TEXT NOT NULL, result_scope TEXT NOT NULL,
            anchor TEXT NOT NULL, chapters_json TEXT NOT NULL, last_updated_date TEXT, updated_at_millis INTEGER NOT NULL,
            PRIMARY KEY(source_id, remote_book_id, result_scope)
        )
    """.trimIndent())
    db.execSQL("""
        CREATE TABLE unresolved_updates (
            source_id TEXT NOT NULL, remote_book_id TEXT NOT NULL, result_scope TEXT NOT NULL,
            title TEXT NOT NULL, anchor TEXT NOT NULL, chapters_json TEXT NOT NULL, new_chapter_ids_json TEXT NOT NULL,
            completed_ids_json TEXT NOT NULL, last_updated_date TEXT, detected_at_millis INTEGER NOT NULL, revision INTEGER NOT NULL,
            PRIMARY KEY(source_id, remote_book_id, result_scope)
        )
    """.trimIndent())
    db.execSQL("CREATE INDEX index_unresolved_updates_detected_at_millis ON unresolved_updates(detected_at_millis)")
    db.execSQL("""
        CREATE TABLE update_ignore_undos (
            token_id TEXT NOT NULL PRIMARY KEY, source_id TEXT NOT NULL, remote_book_id TEXT NOT NULL,
            result_scope TEXT NOT NULL, read_generation TEXT NOT NULL, title TEXT NOT NULL, anchor TEXT NOT NULL,
            chapters_json TEXT NOT NULL, new_chapter_ids_json TEXT NOT NULL, completed_ids_json TEXT NOT NULL,
            last_updated_date TEXT, detected_at_millis INTEGER NOT NULL, revision INTEGER NOT NULL, expires_at_millis INTEGER NOT NULL
        )
    """.trimIndent())
    db.execSQL("CREATE INDEX index_update_ignore_undos_expires_at_millis ON update_ignore_undos(expires_at_millis)")

    db.execSQL("""
        INSERT INTO update_sessions
        SELECT session_id, trigger, NULL, '{}', '{}', 'LEGACY_UNOWNED', total, completed, updated, failed,
               reason, NULL, NULL, cancellation_requested, started_at_millis, finished_at_millis
        FROM update_sessions_legacy_unowned
    """.trimIndent())
    db.execSQL("""
        INSERT INTO update_session_items
        SELECT session_id, source_id, remote_book_id, captured_title, 0, NULL, NULL, 'LEGACY_UNOWNED', NULL,
               state, reason, anchor FROM update_session_items_legacy_unowned
    """.trimIndent())
    db.execSQL("""
        INSERT INTO update_baselines
        SELECT source_id, remote_book_id, 'LEGACY_UNOWNED', anchor, chapters_json, last_updated_date, updated_at_millis
        FROM update_baselines_legacy_unowned
    """.trimIndent())
    db.execSQL("""
        INSERT INTO unresolved_updates
        SELECT source_id, remote_book_id, 'LEGACY_UNOWNED', title, anchor, chapters_json, new_chapter_ids_json,
               '[]', last_updated_date, detected_at_millis, revision FROM unresolved_updates_legacy_unowned
    """.trimIndent())
    db.execSQL("""
        INSERT INTO update_ignore_undos
        SELECT token_id, source_id, remote_book_id, 'LEGACY_UNOWNED', 'LEGACY_UNOWNED', title, anchor,
               chapters_json, new_chapter_ids_json, '[]', last_updated_date, detected_at_millis, revision, expires_at_millis
        FROM update_ignore_undos_legacy_unowned
    """.trimIndent())
    indexes.keys.reversed().forEach { table -> db.execSQL("DROP TABLE ${table}_legacy_unowned") }
    db.execSQL("ALTER TABLE update_policy ADD COLUMN include_remote_favorites INTEGER NOT NULL DEFAULT 1")
}
