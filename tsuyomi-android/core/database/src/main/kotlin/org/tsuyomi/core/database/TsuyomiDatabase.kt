/*
 * SPDX-FileCopyrightText: 2026 Tsuyomi Contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package org.tsuyomi.core.database

import androidx.room.Database
import androidx.room.RoomDatabase
import androidx.room.TypeConverters
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase
import org.tsuyomi.core.database.room.BookEntity
import org.tsuyomi.core.database.room.BrowsingHistoryEntity
import org.tsuyomi.core.database.room.CollectionEntity
import org.tsuyomi.core.database.room.CompletedChapterEntity
import org.tsuyomi.core.database.room.ReaderBookmarkEntity
import org.tsuyomi.core.database.room.ReaderHistoryEntity
import org.tsuyomi.core.database.room.LibraryDao
import org.tsuyomi.core.database.room.LibraryEntryEntity
import org.tsuyomi.core.database.room.LocalBookTagEntity
import org.tsuyomi.core.database.room.ManualCollectionMembershipEntity
import org.tsuyomi.core.database.room.ImportSessionEntity
import org.tsuyomi.core.database.room.ImportWarningEntity
import org.tsuyomi.core.database.room.ImportIsolationEntity
import org.tsuyomi.core.database.room.ReadingProgressEntity
import org.tsuyomi.core.database.room.RemoteMirrorBindingEntity
import org.tsuyomi.core.database.room.RemoteMirrorItemEntity
import org.tsuyomi.core.database.room.RemoteMirrorTargetEntity
import org.tsuyomi.core.database.room.RemoteLibraryReconciliationEntity
import org.tsuyomi.core.database.room.RoomConverters
import org.tsuyomi.core.database.room.SearchHistoryEntity
import org.tsuyomi.core.database.room.SmartRuleEntity
import org.tsuyomi.core.database.room.SubscriptionDraftEntity
import org.tsuyomi.core.database.room.SourceAvailabilityEntity
import org.tsuyomi.core.database.room.SourceRemotePolicyEntity
import org.tsuyomi.core.database.room.UpdateBaselineEntity
import org.tsuyomi.core.database.room.UpdateBookExclusionEntity
import org.tsuyomi.core.database.room.UpdateDao
import org.tsuyomi.core.database.room.UnresolvedUpdateEntity
import org.tsuyomi.core.database.room.UpdatePolicyEntity
import org.tsuyomi.core.database.room.UpdateSessionEntity
import org.tsuyomi.core.database.room.UpdateSessionItemEntity
import org.tsuyomi.core.database.room.UpdateSourceExclusionEntity
import org.tsuyomi.core.database.room.UpdateUndoEntity

@Database(
    entities = [
        BookEntity::class,
        CollectionEntity::class,
        LibraryEntryEntity::class,
        LocalBookTagEntity::class,
        ManualCollectionMembershipEntity::class,
        CompletedChapterEntity::class,
        ReaderBookmarkEntity::class,
        ReadingProgressEntity::class,
        ReaderHistoryEntity::class,
        RemoteLibraryReconciliationEntity::class,
        SourceAvailabilityEntity::class,
        SourceRemotePolicyEntity::class,
        RemoteMirrorBindingEntity::class,
        RemoteMirrorTargetEntity::class,
        RemoteMirrorItemEntity::class,
        ProtectedSourceObservationEntity::class,
        BrowsingHistoryEntity::class,
        ImportSessionEntity::class,
        ImportWarningEntity::class,
        ImportIsolationEntity::class,
        SearchHistoryEntity::class,
        SmartRuleEntity::class,
        SubscriptionDraftEntity::class,
        UpdateSessionEntity::class,
        UpdateSessionItemEntity::class,
        UpdateBaselineEntity::class,
        UnresolvedUpdateEntity::class,
        UpdatePolicyEntity::class,
        UpdateBookExclusionEntity::class,
        UpdateSourceExclusionEntity::class,
        UpdateUndoEntity::class,
    ],
    version = 21,
    exportSchema = true,
)
@TypeConverters(RoomConverters::class)
abstract class TsuyomiDatabase : RoomDatabase() {
    /** The DAO is internal so Room implementation identifiers cannot become application contracts. */
    internal abstract fun libraryDao(): LibraryDao
    internal abstract fun updateDao(): UpdateDao
}

val MIGRATION_1_2 = object : Migration(1, 2) {
    override fun migrate(db: SupportSQLiteDatabase) {
        db.execSQL("ALTER TABLE books ADD COLUMN authors_json TEXT NOT NULL DEFAULT '[]'")
        db.execSQL("ALTER TABLE books ADD COLUMN author_sort_key BLOB")
        db.execSQL("ALTER TABLE books ADD COLUMN cover_url TEXT")
        db.execSQL("ALTER TABLE books ADD COLUMN canonical_url TEXT")
        db.execSQL("ALTER TABLE books ADD COLUMN status TEXT")
        db.execSQL("ALTER TABLE books ADD COLUMN remote_tags_json TEXT NOT NULL DEFAULT '[]'")
        db.execSQL("ALTER TABLE books ADD COLUMN source_update_key TEXT")
        db.execSQL("ALTER TABLE books ADD COLUMN has_unread_update INTEGER NOT NULL DEFAULT 0")
        db.execSQL("ALTER TABLE collections ADD COLUMN created_at_epoch_second INTEGER NOT NULL DEFAULT 0")
        db.execSQL("ALTER TABLE collections ADD COLUMN created_at_nano INTEGER NOT NULL DEFAULT 0")
        db.execSQL("ALTER TABLE collections ADD COLUMN updated_at_epoch_second INTEGER NOT NULL DEFAULT 0")
        db.execSQL("ALTER TABLE collections ADD COLUMN updated_at_nano INTEGER NOT NULL DEFAULT 0")
        db.execSQL("CREATE TABLE IF NOT EXISTS library_entries (source_id TEXT NOT NULL, remote_book_id TEXT NOT NULL, added_at_epoch_second INTEGER NOT NULL, added_at_nano INTEGER NOT NULL, rating INTEGER, PRIMARY KEY(source_id, remote_book_id), FOREIGN KEY(source_id, remote_book_id) REFERENCES books(source_id, remote_book_id) ON UPDATE NO ACTION ON DELETE CASCADE)")
        db.execSQL("INSERT OR IGNORE INTO library_entries(source_id, remote_book_id, added_at_epoch_second, added_at_nano, rating) SELECT DISTINCT m.source_id, m.remote_book_id, b.added_at_epoch_second, b.added_at_nano, NULL FROM manual_collection_memberships m JOIN books b ON b.source_id=m.source_id AND b.remote_book_id=m.remote_book_id")
        db.execSQL("CREATE TABLE manual_collection_memberships_new (collection_id TEXT NOT NULL, source_id TEXT NOT NULL, remote_book_id TEXT NOT NULL, added_at_epoch_second INTEGER NOT NULL, added_at_nano INTEGER NOT NULL, display_order INTEGER NOT NULL, PRIMARY KEY(collection_id, source_id, remote_book_id), FOREIGN KEY(collection_id) REFERENCES collections(collection_id) ON UPDATE NO ACTION ON DELETE CASCADE, FOREIGN KEY(source_id, remote_book_id) REFERENCES library_entries(source_id, remote_book_id) ON UPDATE NO ACTION ON DELETE CASCADE)")
        db.execSQL("""INSERT INTO manual_collection_memberships_new(collection_id,source_id,remote_book_id,added_at_epoch_second,added_at_nano,display_order) SELECT m.collection_id,m.source_id,m.remote_book_id,b.added_at_epoch_second,b.added_at_nano,(SELECT COUNT(*) FROM manual_collection_memberships m2 JOIN books b2 ON b2.source_id=m2.source_id AND b2.remote_book_id=m2.remote_book_id WHERE m2.collection_id=m.collection_id AND (b2.added_at_epoch_second < b.added_at_epoch_second OR (b2.added_at_epoch_second=b.added_at_epoch_second AND b2.added_at_nano < b.added_at_nano) OR (b2.added_at_epoch_second=b.added_at_epoch_second AND b2.added_at_nano=b.added_at_nano AND (m2.source_id < m.source_id OR (m2.source_id=m.source_id AND m2.remote_book_id < m.remote_book_id))))) FROM manual_collection_memberships m JOIN books b ON b.source_id=m.source_id AND b.remote_book_id=m.remote_book_id""")
        db.execSQL("DROP TABLE manual_collection_memberships")
        db.execSQL("ALTER TABLE manual_collection_memberships_new RENAME TO manual_collection_memberships")
        db.execSQL("CREATE INDEX index_manual_collection_memberships_source_id_remote_book_id ON manual_collection_memberships(source_id, remote_book_id)")
        db.execSQL("CREATE TABLE IF NOT EXISTS local_book_tags (source_id TEXT NOT NULL, remote_book_id TEXT NOT NULL, normalized_tag TEXT NOT NULL, display_tag TEXT NOT NULL, PRIMARY KEY(source_id, remote_book_id, normalized_tag), FOREIGN KEY(source_id, remote_book_id) REFERENCES library_entries(source_id, remote_book_id) ON UPDATE NO ACTION ON DELETE CASCADE)")
        db.execSQL("CREATE TABLE IF NOT EXISTS source_availability (source_id TEXT NOT NULL, verified_version TEXT, available INTEGER NOT NULL, generation INTEGER NOT NULL, PRIMARY KEY(source_id))")
        db.execSQL("CREATE TABLE IF NOT EXISTS source_remote_policy (source_id TEXT NOT NULL, trusted_publisher_fingerprint TEXT NOT NULL, capability_set_fingerprint TEXT NOT NULL, approved_origin TEXT NOT NULL, add_writeback_enabled INTEGER NOT NULL, first_import_prompt_dismissed INTEGER NOT NULL, PRIMARY KEY(source_id))")
        db.execSQL("CREATE TABLE IF NOT EXISTS remote_library_reconciliation (id TEXT NOT NULL, source_id TEXT NOT NULL, remote_book_id TEXT NOT NULL, package_digest TEXT NOT NULL, package_version TEXT NOT NULL, capability_set_fingerprint TEXT NOT NULL, registry_generation INTEGER NOT NULL, state TEXT NOT NULL, created_at_epoch_second INTEGER NOT NULL, updated_at_epoch_second INTEGER NOT NULL, diagnostic_id TEXT, PRIMARY KEY(id))")
        db.execSQL("CREATE INDEX index_remote_library_reconciliation_source_id_remote_book_id ON remote_library_reconciliation(source_id, remote_book_id)")
        db.execSQL("CREATE TABLE IF NOT EXISTS smart_rules (collection_id TEXT NOT NULL, rule_version INTEGER NOT NULL, ast_json TEXT NOT NULL, compiled_projection_version INTEGER NOT NULL, PRIMARY KEY(collection_id), FOREIGN KEY(collection_id) REFERENCES collections(collection_id) ON UPDATE NO ACTION ON DELETE CASCADE)")
        db.execSQL("CREATE TABLE IF NOT EXISTS subscription_drafts (collection_id TEXT NOT NULL, mode TEXT NOT NULL, source_scope_json TEXT NOT NULL, query_json TEXT NOT NULL, enabled INTEGER NOT NULL, import_session_id TEXT, PRIMARY KEY(collection_id), FOREIGN KEY(collection_id) REFERENCES collections(collection_id) ON UPDATE NO ACTION ON DELETE CASCADE)")
        db.execSQL("CREATE TABLE IF NOT EXISTS search_history (source_id TEXT NOT NULL, normalized_query TEXT NOT NULL, display_query TEXT NOT NULL, last_used_at_epoch_second INTEGER NOT NULL, last_used_at_nano INTEGER NOT NULL, PRIMARY KEY(source_id, normalized_query))")
        db.execSQL("CREATE TABLE IF NOT EXISTS browsing_history (source_id TEXT NOT NULL, remote_book_id TEXT NOT NULL, last_viewed_at_epoch_second INTEGER NOT NULL, last_viewed_at_nano INTEGER NOT NULL, PRIMARY KEY(source_id, remote_book_id), FOREIGN KEY(source_id, remote_book_id) REFERENCES books(source_id, remote_book_id) ON UPDATE NO ACTION ON DELETE CASCADE)")
        db.execSQL("CREATE TABLE IF NOT EXISTS import_sessions (id TEXT NOT NULL, kind TEXT NOT NULL, plan_digest TEXT NOT NULL, normalized_plan_path TEXT NOT NULL, status TEXT NOT NULL, source_created_at_epoch_second INTEGER NOT NULL, started_at_epoch_second INTEGER NOT NULL, completed_at_epoch_second INTEGER, preference_patch_json TEXT NOT NULL, summary_json TEXT, PRIMARY KEY(id))")
        db.execSQL("CREATE TABLE IF NOT EXISTS import_warnings (session_id TEXT NOT NULL, ordinal INTEGER NOT NULL, safe_code TEXT NOT NULL, safe_record_ref TEXT, field_name TEXT, severity TEXT NOT NULL, PRIMARY KEY(session_id, ordinal), FOREIGN KEY(session_id) REFERENCES import_sessions(id) ON UPDATE NO ACTION ON DELETE CASCADE)")
    }
}

val MIGRATION_2_3 = object : Migration(2, 3) {
    override fun migrate(db: SupportSQLiteDatabase) {
        db.execSQL("ALTER TABLE library_entries ADD COLUMN read_later INTEGER NOT NULL DEFAULT 0")
    }
}

val MIGRATION_3_4 = object : Migration(3, 4) {
    override fun migrate(db: SupportSQLiteDatabase) {
        db.execSQL(
            "ALTER TABLE library_entries ADD COLUMN display_order INTEGER NOT NULL DEFAULT 2147483647",
        )
        db.execSQL("UPDATE library_entries SET display_order = rowid - 1")
    }
}

val MIGRATION_4_5 = object : Migration(4, 5) {
    override fun migrate(db: SupportSQLiteDatabase) {
        db.execSQL("ALTER TABLE source_remote_policy ADD COLUMN remove_writeback_enabled INTEGER NOT NULL DEFAULT 0")
        db.execSQL("ALTER TABLE source_remote_policy ADD COLUMN move_writeback_enabled INTEGER NOT NULL DEFAULT 0")
        db.execSQL("ALTER TABLE remote_library_reconciliation ADD COLUMN operation TEXT NOT NULL DEFAULT 'ADD'")
        db.execSQL("ALTER TABLE remote_library_reconciliation ADD COLUMN target_id TEXT")
        db.execSQL("ALTER TABLE remote_library_reconciliation ADD COLUMN target_name TEXT")
    }
}

val MIGRATION_5_6 = object : Migration(5, 6) {
    override fun migrate(db: SupportSQLiteDatabase) {
        db.execSQL("CREATE TABLE IF NOT EXISTS remote_mirror_bindings (source_id TEXT NOT NULL, display_name TEXT NOT NULL, frozen INTEGER NOT NULL, updated_at_epoch_second INTEGER NOT NULL, PRIMARY KEY(source_id))")
        db.execSQL("CREATE TABLE IF NOT EXISTS remote_mirror_targets (source_id TEXT NOT NULL, target_id TEXT NOT NULL, display_name TEXT NOT NULL, parent_id TEXT, kind TEXT NOT NULL, frozen INTEGER NOT NULL, updated_at_epoch_second INTEGER NOT NULL, PRIMARY KEY(source_id, target_id))")
        db.execSQL("CREATE TABLE IF NOT EXISTS remote_mirror_items (source_id TEXT NOT NULL, remote_book_id TEXT NOT NULL, target_id TEXT, updated_at_epoch_second INTEGER NOT NULL, PRIMARY KEY(source_id, remote_book_id), FOREIGN KEY(source_id, remote_book_id) REFERENCES books(source_id, remote_book_id) ON UPDATE NO ACTION ON DELETE CASCADE)")
        db.execSQL("CREATE INDEX IF NOT EXISTS index_remote_mirror_items_source_id_remote_book_id ON remote_mirror_items(source_id, remote_book_id)")
    }
}

val MIGRATION_6_7 = object : Migration(6, 7) {
    override fun migrate(db: SupportSQLiteDatabase) = Unit
}

val MIGRATION_7_8 = object : Migration(7, 8) {
    override fun migrate(db: SupportSQLiteDatabase) {
        db.execSQL(
            "CREATE TABLE IF NOT EXISTS completed_chapters (source_id TEXT NOT NULL, remote_book_id TEXT NOT NULL, chapter_id TEXT NOT NULL, completed_at_epoch_second INTEGER NOT NULL, completed_at_nano INTEGER NOT NULL, PRIMARY KEY(source_id, remote_book_id, chapter_id), FOREIGN KEY(source_id, remote_book_id) REFERENCES books(source_id, remote_book_id) ON UPDATE NO ACTION ON DELETE CASCADE)",
        )
    }
}

val MIGRATION_8_9 = object : Migration(8, 9) {
    override fun migrate(db: SupportSQLiteDatabase) {
        db.execSQL("CREATE TABLE IF NOT EXISTS update_sessions (session_id TEXT NOT NULL, trigger TEXT NOT NULL, state TEXT NOT NULL, total INTEGER NOT NULL, completed INTEGER NOT NULL, updated INTEGER NOT NULL, failed INTEGER NOT NULL, reason TEXT, lease_expires_at_millis INTEGER, lease_owner_token TEXT, cancellation_requested INTEGER NOT NULL, started_at_millis INTEGER NOT NULL, finished_at_millis INTEGER, PRIMARY KEY(session_id))")
        db.execSQL("CREATE INDEX IF NOT EXISTS index_update_sessions_state_lease_expires_at_millis ON update_sessions(state, lease_expires_at_millis)")
        db.execSQL("CREATE TABLE IF NOT EXISTS update_session_items (session_id TEXT NOT NULL, source_id TEXT NOT NULL, remote_book_id TEXT NOT NULL, captured_title TEXT NOT NULL, state TEXT NOT NULL, reason TEXT, anchor TEXT, PRIMARY KEY(session_id, source_id, remote_book_id))")
        db.execSQL("CREATE INDEX IF NOT EXISTS index_update_session_items_session_id_state ON update_session_items(session_id, state)")
        db.execSQL("CREATE TABLE IF NOT EXISTS update_baselines (source_id TEXT NOT NULL, remote_book_id TEXT NOT NULL, anchor TEXT NOT NULL, chapters_json TEXT NOT NULL, last_updated_date TEXT, updated_at_millis INTEGER NOT NULL, PRIMARY KEY(source_id, remote_book_id))")
        db.execSQL("CREATE TABLE IF NOT EXISTS unresolved_updates (source_id TEXT NOT NULL, remote_book_id TEXT NOT NULL, title TEXT NOT NULL, anchor TEXT NOT NULL, chapters_json TEXT NOT NULL, new_chapter_ids_json TEXT NOT NULL, last_updated_date TEXT, detected_at_millis INTEGER NOT NULL, revision INTEGER NOT NULL, PRIMARY KEY(source_id, remote_book_id))")
        db.execSQL("CREATE INDEX IF NOT EXISTS index_unresolved_updates_detected_at_millis ON unresolved_updates(detected_at_millis)")
        db.execSQL("CREATE TABLE IF NOT EXISTS update_policy (id TEXT NOT NULL, cadence TEXT NOT NULL, unmetered_only INTEGER NOT NULL, requires_charging INTEGER NOT NULL, battery_not_low INTEGER NOT NULL, PRIMARY KEY(id))")
        db.execSQL("CREATE TABLE IF NOT EXISTS update_book_exclusions (source_id TEXT NOT NULL, remote_book_id TEXT NOT NULL, PRIMARY KEY(source_id, remote_book_id))")
        db.execSQL("CREATE TABLE IF NOT EXISTS update_source_exclusions (source_id TEXT NOT NULL, PRIMARY KEY(source_id))")
        db.execSQL("CREATE TABLE IF NOT EXISTS update_ignore_undos (token_id TEXT NOT NULL, source_id TEXT NOT NULL, remote_book_id TEXT NOT NULL, title TEXT NOT NULL, anchor TEXT NOT NULL, chapters_json TEXT NOT NULL, new_chapter_ids_json TEXT NOT NULL, last_updated_date TEXT, detected_at_millis INTEGER NOT NULL, revision INTEGER NOT NULL, expires_at_millis INTEGER NOT NULL, PRIMARY KEY(token_id))")
        db.execSQL("CREATE INDEX IF NOT EXISTS index_update_ignore_undos_expires_at_millis ON update_ignore_undos(expires_at_millis)")
        db.execSQL("UPDATE smart_rules SET ast_json = REPLACE(REPLACE(ast_json, '\"field\":\"hasUnreadUpdate\"', '\"field\":\"hasUnresolvedUpdate\"'), '\"field\":\"hasSourceUpdate\"', '\"field\":\"hasUnresolvedUpdate\"')")
    }
}

val MIGRATION_9_10 = object : Migration(9, 10) {
    override fun migrate(db: SupportSQLiteDatabase) {
        db.execSQL("ALTER TABLE library_entries ADD COLUMN local_pin INTEGER NOT NULL DEFAULT 1")
    }
}

val MIGRATION_10_11 = object : Migration(10, 11) {
    override fun migrate(db: SupportSQLiteDatabase) {
        db.execSQL(
            "CREATE TABLE IF NOT EXISTS chapter_bookmarks (source_id TEXT NOT NULL, remote_book_id TEXT NOT NULL, chapter_id TEXT NOT NULL, PRIMARY KEY(source_id, remote_book_id, chapter_id))",
        )
    }
}

/** Migrates Room11 chapter marks to honest degraded chapter-start semantic locators. */
val MIGRATION_11_12 = object : Migration(11, 12) {
    override fun migrate(db: SupportSQLiteDatabase) {
        db.execSQL(
            "CREATE TABLE IF NOT EXISTS reader_bookmarks (source_id TEXT NOT NULL, remote_book_id TEXT NOT NULL, bookmark_position_key TEXT NOT NULL, content_id TEXT NOT NULL, revision TEXT, block_id TEXT, text_anchor_digest TEXT, character_offset INTEGER, chapter_progress REAL, book_progress REAL, captured_at_epoch_second INTEGER NOT NULL, captured_at_nano INTEGER NOT NULL, PRIMARY KEY(source_id, remote_book_id, bookmark_position_key))",
        )
        db.execSQL(
            "INSERT INTO reader_bookmarks(source_id,remote_book_id,bookmark_position_key,content_id,revision,block_id,text_anchor_digest,character_offset,chapter_progress,book_progress,captured_at_epoch_second,captured_at_nano) " +
                "SELECT source_id,remote_book_id,'v1|D|' || hex(source_id) || '|' || hex(remote_book_id) || '|' || hex(chapter_id) || '|-|P|-|0|-',chapter_id,NULL,NULL,NULL,NULL,0.0,NULL,0,0 FROM chapter_bookmarks",
        )
        db.execSQL("DROP TABLE chapter_bookmarks")
    }
}

/** Adds explicit Reader admissions without inferring visits from browsing metadata. */
val MIGRATION_12_13 = object : Migration(12, 13) {
    override fun migrate(db: SupportSQLiteDatabase) {
        db.execSQL(
            "CREATE TABLE IF NOT EXISTS reader_history (source_id TEXT NOT NULL, remote_book_id TEXT NOT NULL, last_visited_at_epoch_second INTEGER NOT NULL, last_visited_at_nano INTEGER NOT NULL, PRIMARY KEY(source_id, remote_book_id), FOREIGN KEY(source_id, remote_book_id) REFERENCES books(source_id, remote_book_id) ON UPDATE NO ACTION ON DELETE CASCADE)",
        )
    }
}

/** Adds origin-qualified identities and local original metadata without discarding Room13 state. */
val MIGRATION_13_14 = object : Migration(13, 14) {
    override fun migrate(db: SupportSQLiteDatabase) {
        val stagedSchemas = linkedMapOf<String, String>()
        fun stage(table: String, schema: String) {
            stagedSchemas[table] = schema
            db.execSQL(schema)
        }
        stage("books", """CREATE TABLE books_new (identity_key TEXT NOT NULL, origin TEXT NOT NULL, source_id TEXT, remote_book_id TEXT, publication_id TEXT, title TEXT NOT NULL, authors_json TEXT NOT NULL DEFAULT '[]', author_sort_key BLOB, cover_url TEXT, canonical_url TEXT, status TEXT, remote_tags_json TEXT NOT NULL DEFAULT '[]', source_update_key TEXT, has_unread_update INTEGER NOT NULL DEFAULT 0, added_at_epoch_second INTEGER NOT NULL, added_at_nano INTEGER NOT NULL, metadata_updated_at_epoch_second INTEGER NOT NULL, metadata_updated_at_nano INTEGER NOT NULL, local_format TEXT, local_original_sha256 TEXT, local_original_size_bytes INTEGER, local_original_available INTEGER, local_txt_options_json TEXT, local_cover_resource_id TEXT, PRIMARY KEY(identity_key))""")
        db.execSQL("CREATE UNIQUE INDEX index_books_new_source_id_remote_book_id ON books_new(source_id, remote_book_id)")
        db.execSQL("INSERT INTO books_new(identity_key,origin,source_id,remote_book_id,title,authors_json,author_sort_key,cover_url,canonical_url,status,remote_tags_json,source_update_key,has_unread_update,added_at_epoch_second,added_at_nano,metadata_updated_at_epoch_second,metadata_updated_at_nano) SELECT 'r'||length(CAST(source_id AS BLOB))||':'||source_id||length(CAST(remote_book_id AS BLOB))||':'||remote_book_id,'remote',source_id,remote_book_id,title,authors_json,author_sort_key,cover_url,canonical_url,status,remote_tags_json,source_update_key,has_unread_update,added_at_epoch_second,added_at_nano,metadata_updated_at_epoch_second,metadata_updated_at_nano FROM books")

        stage("library_entries", """CREATE TABLE library_entries_new (identity_key TEXT NOT NULL, source_id TEXT, remote_book_id TEXT, added_at_epoch_second INTEGER NOT NULL, added_at_nano INTEGER NOT NULL, rating INTEGER, read_later INTEGER NOT NULL DEFAULT 0, display_order INTEGER NOT NULL DEFAULT 2147483647, local_pin INTEGER NOT NULL DEFAULT 1, PRIMARY KEY(identity_key), FOREIGN KEY(identity_key) REFERENCES books_new(identity_key) ON UPDATE NO ACTION ON DELETE CASCADE)""")
        db.execSQL("INSERT INTO library_entries_new(identity_key,source_id,remote_book_id,added_at_epoch_second,added_at_nano,rating,read_later,display_order,local_pin) SELECT 'r'||length(CAST(source_id AS BLOB))||':'||source_id||length(CAST(remote_book_id AS BLOB))||':'||remote_book_id,source_id,remote_book_id,added_at_epoch_second,added_at_nano,rating,read_later,display_order,local_pin FROM library_entries")

        stage("manual_collection_memberships", """CREATE TABLE manual_collection_memberships_new (collection_id TEXT NOT NULL, identity_key TEXT NOT NULL, source_id TEXT, remote_book_id TEXT, added_at_epoch_second INTEGER NOT NULL, added_at_nano INTEGER NOT NULL, display_order INTEGER NOT NULL, PRIMARY KEY(collection_id,identity_key), FOREIGN KEY(collection_id) REFERENCES collections(collection_id) ON UPDATE NO ACTION ON DELETE CASCADE, FOREIGN KEY(identity_key) REFERENCES library_entries_new(identity_key) ON UPDATE NO ACTION ON DELETE CASCADE)""")
        db.execSQL("INSERT INTO manual_collection_memberships_new(collection_id,identity_key,source_id,remote_book_id,added_at_epoch_second,added_at_nano,display_order) SELECT collection_id,'r'||length(CAST(source_id AS BLOB))||':'||source_id||length(CAST(remote_book_id AS BLOB))||':'||remote_book_id,source_id,remote_book_id,added_at_epoch_second,added_at_nano,display_order FROM manual_collection_memberships")

        stage("local_book_tags", """CREATE TABLE local_book_tags_new (identity_key TEXT NOT NULL, source_id TEXT, remote_book_id TEXT, normalized_tag TEXT NOT NULL, display_tag TEXT NOT NULL, PRIMARY KEY(identity_key,normalized_tag), FOREIGN KEY(identity_key) REFERENCES library_entries_new(identity_key) ON UPDATE NO ACTION ON DELETE CASCADE)""")
        db.execSQL("INSERT INTO local_book_tags_new(identity_key,source_id,remote_book_id,normalized_tag,display_tag) SELECT 'r'||length(CAST(source_id AS BLOB))||':'||source_id||length(CAST(remote_book_id AS BLOB))||':'||remote_book_id,source_id,remote_book_id,normalized_tag,display_tag FROM local_book_tags")

        stage("reading_progress", """CREATE TABLE reading_progress_new (identity_key TEXT NOT NULL, source_id TEXT, remote_book_id TEXT, content_id TEXT NOT NULL, revision TEXT, block_id TEXT, text_anchor_digest TEXT, character_offset INTEGER, chapter_progress REAL, book_progress REAL, updated_at_epoch_second INTEGER NOT NULL, updated_at_nano INTEGER NOT NULL, PRIMARY KEY(identity_key), FOREIGN KEY(identity_key) REFERENCES books_new(identity_key) ON UPDATE NO ACTION ON DELETE CASCADE)""")
        db.execSQL("INSERT INTO reading_progress_new(identity_key,source_id,remote_book_id,content_id,revision,block_id,text_anchor_digest,character_offset,chapter_progress,book_progress,updated_at_epoch_second,updated_at_nano) SELECT 'r'||length(CAST(source_id AS BLOB))||':'||source_id||length(CAST(remote_book_id AS BLOB))||':'||remote_book_id,source_id,remote_book_id,content_id,revision,block_id,text_anchor_digest,character_offset,chapter_progress,book_progress,updated_at_epoch_second,updated_at_nano FROM reading_progress")

        stage("reader_history", """CREATE TABLE reader_history_new (identity_key TEXT NOT NULL, source_id TEXT, remote_book_id TEXT, last_visited_at_epoch_second INTEGER NOT NULL, last_visited_at_nano INTEGER NOT NULL, PRIMARY KEY(identity_key), FOREIGN KEY(identity_key) REFERENCES books_new(identity_key) ON UPDATE NO ACTION ON DELETE CASCADE)""")
        db.execSQL("INSERT INTO reader_history_new(identity_key,source_id,remote_book_id,last_visited_at_epoch_second,last_visited_at_nano) SELECT 'r'||length(CAST(source_id AS BLOB))||':'||source_id||length(CAST(remote_book_id AS BLOB))||':'||remote_book_id,source_id,remote_book_id,last_visited_at_epoch_second,last_visited_at_nano FROM reader_history")

        stage("completed_chapters", """CREATE TABLE completed_chapters_new (identity_key TEXT NOT NULL, source_id TEXT, remote_book_id TEXT, chapter_id TEXT NOT NULL, completed_at_epoch_second INTEGER NOT NULL, completed_at_nano INTEGER NOT NULL, PRIMARY KEY(identity_key,chapter_id), FOREIGN KEY(identity_key) REFERENCES books_new(identity_key) ON UPDATE NO ACTION ON DELETE CASCADE)""")
        db.execSQL("INSERT INTO completed_chapters_new(identity_key,source_id,remote_book_id,chapter_id,completed_at_epoch_second,completed_at_nano) SELECT 'r'||length(CAST(source_id AS BLOB))||':'||source_id||length(CAST(remote_book_id AS BLOB))||':'||remote_book_id,source_id,remote_book_id,chapter_id,completed_at_epoch_second,completed_at_nano FROM completed_chapters")

        stage("reader_bookmarks", """CREATE TABLE reader_bookmarks_new (identity_key TEXT NOT NULL, source_id TEXT, remote_book_id TEXT, bookmark_position_key TEXT NOT NULL, content_id TEXT NOT NULL, revision TEXT, block_id TEXT, text_anchor_digest TEXT, character_offset INTEGER, chapter_progress REAL, book_progress REAL, captured_at_epoch_second INTEGER NOT NULL, captured_at_nano INTEGER NOT NULL, PRIMARY KEY(identity_key,bookmark_position_key))""")
        db.execSQL("INSERT INTO reader_bookmarks_new(identity_key,source_id,remote_book_id,bookmark_position_key,content_id,revision,block_id,text_anchor_digest,character_offset,chapter_progress,book_progress,captured_at_epoch_second,captured_at_nano) SELECT 'r'||length(CAST(source_id AS BLOB))||':'||source_id||length(CAST(remote_book_id AS BLOB))||':'||remote_book_id,source_id,remote_book_id,bookmark_position_key,content_id,revision,block_id,text_anchor_digest,character_offset,chapter_progress,book_progress,captured_at_epoch_second,captured_at_nano FROM reader_bookmarks")

        stage("remote_mirror_items", "CREATE TABLE remote_mirror_items_new (source_id TEXT NOT NULL, remote_book_id TEXT NOT NULL, target_id TEXT, updated_at_epoch_second INTEGER NOT NULL, PRIMARY KEY(source_id,remote_book_id), FOREIGN KEY(source_id,remote_book_id) REFERENCES books_new(source_id,remote_book_id) ON UPDATE NO ACTION ON DELETE CASCADE)")
        db.execSQL("INSERT INTO remote_mirror_items_new SELECT * FROM remote_mirror_items")
        stage("browsing_history", "CREATE TABLE browsing_history_new (source_id TEXT NOT NULL, remote_book_id TEXT NOT NULL, last_viewed_at_epoch_second INTEGER NOT NULL, last_viewed_at_nano INTEGER NOT NULL, PRIMARY KEY(source_id,remote_book_id), FOREIGN KEY(source_id,remote_book_id) REFERENCES books_new(source_id,remote_book_id) ON UPDATE NO ACTION ON DELETE CASCADE)")
        db.execSQL("INSERT INTO browsing_history_new SELECT * FROM browsing_history")

        db.execSQL("DROP TABLE local_book_tags")
        db.execSQL("DROP TABLE manual_collection_memberships")
        db.execSQL("DROP TABLE reader_bookmarks")
        db.execSQL("DROP TABLE reading_progress")
        db.execSQL("DROP TABLE reader_history")
        db.execSQL("DROP TABLE completed_chapters")
        db.execSQL("DROP TABLE remote_mirror_items")
        db.execSQL("DROP TABLE browsing_history")
        db.execSQL("DROP TABLE library_entries")
        db.execSQL("DROP TABLE books")

        // Final names are explicit; older Android SQLite may not rewrite foreign-key targets on rename.
        stagedSchemas.forEach { (table, schema) ->
            db.execSQL(schema.replace("_new", ""))
            db.execSQL("INSERT INTO $table SELECT * FROM ${table}_new")
            if (table == "books") {
                db.execSQL("CREATE UNIQUE INDEX index_books_source_id_remote_book_id ON books(source_id,remote_book_id)")
            }
        }
        stagedSchemas.keys.toList().asReversed().forEach { table -> db.execSQL("DROP TABLE ${table}_new") }
        db.execSQL("CREATE INDEX index_manual_collection_memberships_identity_key ON manual_collection_memberships(identity_key)")
        db.execSQL("CREATE INDEX index_local_book_tags_identity_key ON local_book_tags(identity_key)")
        db.execSQL("CREATE INDEX index_remote_mirror_items_source_id_remote_book_id ON remote_mirror_items(source_id,remote_book_id)")
    }
}

/** Native source observation ownership is private and never part of portable transfer. */
val MIGRATION_14_15 = object : Migration(14, 15) {
    override fun migrate(db: SupportSQLiteDatabase) {
        db.execSQL("CREATE TABLE IF NOT EXISTS protected_source_observations (source_id TEXT NOT NULL, kind TEXT NOT NULL, package_sha256 TEXT NOT NULL, effective_grant TEXT NOT NULL, credential_hmac TEXT NOT NULL, credential_revision TEXT NOT NULL, owner_generation INTEGER NOT NULL, account_id TEXT, normalized_json TEXT NOT NULL, observed_at_epoch_milli INTEGER NOT NULL, PRIMARY KEY(source_id,kind))")
    }
}

/** Captured native identity is private ledger state, never portable account data. */
val MIGRATION_15_16 = object : Migration(15, 16) {
    override fun migrate(db: SupportSQLiteDatabase) {
        db.execSQL("ALTER TABLE remote_library_reconciliation ADD COLUMN credential_authority TEXT")
        db.execSQL("ALTER TABLE remote_library_reconciliation ADD COLUMN credential_storage_revision TEXT")
        db.execSQL("ALTER TABLE remote_library_reconciliation ADD COLUMN account_id TEXT")
        db.execSQL("ALTER TABLE remote_library_reconciliation ADD COLUMN write_identity_mode TEXT")
        db.execSQL("ALTER TABLE remote_library_reconciliation ADD COLUMN captured_owner_generation INTEGER")
    }
}

/** Source-use choices remain app-local and independent of website-write authorization. */
val MIGRATION_16_17 = object : Migration(16, 17) {
    override fun migrate(db: SupportSQLiteDatabase) {
        db.execSQL("ALTER TABLE source_remote_policy ADD COLUMN source_enabled INTEGER NOT NULL DEFAULT 1")
        db.execSQL("ALTER TABLE source_remote_policy ADD COLUMN favorites_pull_enabled INTEGER NOT NULL DEFAULT 1")
        db.execSQL("ALTER TABLE source_remote_policy ADD COLUMN source_enabled_revision INTEGER NOT NULL DEFAULT 0")
        db.execSQL("ALTER TABLE source_remote_policy ADD COLUMN favorites_pull_revision INTEGER NOT NULL DEFAULT 0")
    }
}

/** Removes obsolete operation consent receipts while preserving source choices and private media provenance. */
val MIGRATION_17_18 = object : Migration(17, 18) {
    override fun migrate(db: SupportSQLiteDatabase) {
        db.execSQL("CREATE TABLE source_remote_policy_new (source_id TEXT NOT NULL, trusted_publisher_fingerprint TEXT NOT NULL, capability_set_fingerprint TEXT NOT NULL, approved_origin TEXT NOT NULL, source_enabled INTEGER NOT NULL DEFAULT 1, favorites_pull_enabled INTEGER NOT NULL DEFAULT 1, source_enabled_revision INTEGER NOT NULL DEFAULT 0, favorites_pull_revision INTEGER NOT NULL DEFAULT 0, PRIMARY KEY(source_id))")
        db.execSQL("INSERT INTO source_remote_policy_new SELECT source_id, trusted_publisher_fingerprint, capability_set_fingerprint, approved_origin, source_enabled, favorites_pull_enabled, source_enabled_revision, favorites_pull_revision FROM source_remote_policy")
        db.execSQL("DROP TABLE source_remote_policy")
        db.execSQL("ALTER TABLE source_remote_policy_new RENAME TO source_remote_policy")
        db.execSQL("ALTER TABLE books ADD COLUMN cover_purpose TEXT NOT NULL DEFAULT 'SOURCE_AUTHENTICATED'")
    }
}

/** Pending transfer scope survives process death; Room object guards retire with its transaction. */
val MIGRATION_18_19 = object : Migration(18, 19) {
    override fun migrate(db: SupportSQLiteDatabase) {
        db.execSQL("CREATE TABLE IF NOT EXISTS import_isolation (session_id TEXT NOT NULL, kind TEXT NOT NULL, key_one TEXT NOT NULL, key_two TEXT NOT NULL, PRIMARY KEY(session_id,kind,key_one,key_two))")
        // Reconstruct valid pre-isolation journals during the schema transaction, before a DAO or
        // background writer can open the upgraded database. Invalid journals remain recoverable
        // failures; no unchecked input becomes a mutation scope or an applied import.
        db.query("SELECT id,plan_digest,normalized_plan_path FROM import_sessions WHERE status='PREPARED'").use { cursor ->
            while (cursor.moveToNext()) {
                val id = cursor.getString(0)
                val digest = cursor.getString(1)
                val plan = runCatching {
                    val file = java.io.File(cursor.getString(2)).canonicalFile
                    require(file.parentFile?.name == "import-plans" && file.extension == "json")
                    require(file.length() in 1..org.tsuyomi.shared.backup.MAX_TRANSFER_BYTES.toLong())
                    val bytes = file.readBytes()
                    require(bytes.size <= org.tsuyomi.shared.backup.MAX_TRANSFER_BYTES && org.tsuyomi.shared.backup.TransferCodec.digest(bytes) == digest)
                    org.tsuyomi.shared.backup.ImportPlanCodec.decode(bytes).getOrThrow()
                }.getOrNull() ?: continue
                importIsolationRows(id, plan).forEach { row ->
                    db.execSQL("INSERT OR IGNORE INTO import_isolation(session_id,kind,key_one,key_two) VALUES (?,?,?,?)",
                        arrayOf(row.sessionId, row.kind, row.keyOne, row.keyTwo))
                }
            }
        }
        installImportIsolationTriggers(db)
    }
}

/** Never infer the publisher/account of legacy ledger rows from the active installation. */
val MIGRATION_19_20 = object : Migration(19, 20) {
    override fun migrate(db: SupportSQLiteDatabase) {
        db.execSQL("ALTER TABLE remote_library_reconciliation ADD COLUMN revision INTEGER NOT NULL DEFAULT 0")
        db.execSQL("ALTER TABLE remote_library_reconciliation ADD COLUMN durable_owner TEXT")
    }
}

/** Historical rows are attributed solely from v20 evidence, never from a currently installed session. */
val MIGRATION_20_21 = object : Migration(20, 21) {
    override fun migrate(db: SupportSQLiteDatabase) {
        migrateUpdates20To21(db)
        migrateMirrorOwnersToV21(db)
    }
}
