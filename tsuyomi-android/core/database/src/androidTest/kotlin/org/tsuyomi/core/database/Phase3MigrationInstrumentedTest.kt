/*
 * SPDX-FileCopyrightText: 2026 Tsuyomi Contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package org.tsuyomi.core.database

import androidx.room.testing.MigrationTestHelper
import androidx.sqlite.db.framework.FrameworkSQLiteOpenHelperFactory
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.time.Instant
import kotlinx.coroutines.runBlocking
import org.tsuyomi.shared.librarydomain.LibraryBook
import org.tsuyomi.shared.librarydomain.RemoteMirrorBookSnapshot
import org.junit.Assert.assertNull
import org.tsuyomi.shared.locator.DocumentIdentity
import org.tsuyomi.shared.locator.LocatorPrecision
import org.tsuyomi.shared.locator.ReaderLocator
import org.tsuyomi.shared.model.BookIdentity
import org.tsuyomi.shared.locator.bookmarkPositionKey
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class Phase3MigrationInstrumentedTest {
    @get:Rule
    val helper = MigrationTestHelper(
        InstrumentationRegistry.getInstrumentation(),
        requireNotNull(TsuyomiDatabase::class.java.canonicalName),
        FrameworkSQLiteOpenHelperFactory(),
    )

    @Test
    fun manual_membership_backfills_explicit_library_entry_before_new_foreign_key() {
        helper.createDatabase(DATABASE, 1).use { db ->
            db.execSQL("INSERT INTO books VALUES ('fixture.source','book-42','旧书名',10,1,20,2)")
            db.execSQL("INSERT INTO books VALUES ('fixture.source','book-7','更早的书',5,0,8,0)")
            db.execSQL("INSERT INTO collections VALUES ('favorites','MANUAL','收藏',NULL,0)")
            db.execSQL("INSERT INTO manual_collection_memberships VALUES ('favorites','fixture.source','book-42')")
            db.execSQL("INSERT INTO manual_collection_memberships VALUES ('favorites','fixture.source','book-7')")
            db.execSQL("INSERT INTO reading_progress VALUES ('fixture.source','book-42','chapter-9','rev-1','block-3','anchor',17,0.4,0.25,99,7)")
        }

        helper.runMigrationsAndValidate(DATABASE, 2, true, MIGRATION_1_2).use { db ->
            db.query("SELECT COUNT(*) FROM library_entries WHERE source_id='fixture.source' AND remote_book_id='book-42'").use { cursor ->
                cursor.moveToFirst()
                assertEquals(1, cursor.getInt(0))
            }
            db.query("SELECT COUNT(*) FROM manual_collection_memberships WHERE collection_id='favorites'").use { cursor ->
                cursor.moveToFirst()
                assertEquals(2, cursor.getInt(0))
            }
            db.query("SELECT authors_json, remote_tags_json, has_unread_update FROM books WHERE source_id='fixture.source' AND remote_book_id='book-42'").use { cursor ->
                cursor.moveToFirst()
                assertEquals("[]", cursor.getString(0))
                assertEquals("[]", cursor.getString(1))
                assertEquals(0, cursor.getInt(2))
            }
            db.query("SELECT remote_book_id, display_order FROM manual_collection_memberships WHERE collection_id='favorites' ORDER BY display_order").use { cursor ->
                cursor.moveToFirst()
                assertEquals("book-7", cursor.getString(0))
                assertEquals(0L, cursor.getLong(1))
                cursor.moveToNext()
                assertEquals("book-42", cursor.getString(0))
                assertEquals(1L, cursor.getLong(1))
            }
            db.query("SELECT content_id, revision, block_id, character_offset, updated_at_epoch_second, updated_at_nano FROM reading_progress WHERE source_id='fixture.source' AND remote_book_id='book-42'").use { cursor ->
                cursor.moveToFirst()
                assertEquals("chapter-9", cursor.getString(0))
                assertEquals("rev-1", cursor.getString(1))
                assertEquals("block-3", cursor.getString(2))
                assertEquals(17, cursor.getInt(3))
                assertEquals(99L, cursor.getLong(4))
                assertEquals(7, cursor.getInt(5))
            }
            db.query("SELECT created_at_epoch_second, updated_at_epoch_second FROM collections WHERE collection_id='favorites'").use { cursor ->
                cursor.moveToFirst()
                assertEquals(0L, cursor.getLong(0))
                assertEquals(0L, cursor.getLong(1))
            }
        }
    }

    @Test
    fun read_later_defaults_false_when_migrating_existing_library_entries() {
        helper.createDatabase(READ_LATER_DATABASE, 2).use { db ->
            db.execSQL(
                "INSERT INTO books(source_id,remote_book_id,title,authors_json,remote_tags_json,has_unread_update,added_at_epoch_second,added_at_nano,metadata_updated_at_epoch_second,metadata_updated_at_nano) " +
                    "VALUES ('fixture.source','book-42','旧书名','[]','[]',0,10,1,20,2)",
            )
            db.execSQL("INSERT INTO library_entries VALUES ('fixture.source','book-42',10,1,NULL)")
        }

        helper.runMigrationsAndValidate(READ_LATER_DATABASE, 3, true, MIGRATION_2_3).use { db ->
            db.query(
                "SELECT read_later FROM library_entries WHERE source_id='fixture.source' AND remote_book_id='book-42'",
            ).use { cursor ->
                cursor.moveToFirst()
                assertEquals(0, cursor.getInt(0))
            }
        }
    }

    @Test
    fun library_display_order_backfills_existing_row_order() {
        helper.createDatabase(LIBRARY_ORDER_DATABASE, 3).use { db ->
            db.execSQL(
                "INSERT INTO books(source_id,remote_book_id,title,authors_json,remote_tags_json,has_unread_update,added_at_epoch_second,added_at_nano,metadata_updated_at_epoch_second,metadata_updated_at_nano) " +
                    "VALUES ('fixture.source','book-b','第二本','[]','[]',0,20,0,20,0)",
            )
            db.execSQL(
                "INSERT INTO books(source_id,remote_book_id,title,authors_json,remote_tags_json,has_unread_update,added_at_epoch_second,added_at_nano,metadata_updated_at_epoch_second,metadata_updated_at_nano) " +
                    "VALUES ('fixture.source','book-a','第一本','[]','[]',0,10,0,10,0)",
            )
            db.execSQL("INSERT INTO library_entries VALUES ('fixture.source','book-b',20,0,NULL,0)")
            db.execSQL("INSERT INTO library_entries VALUES ('fixture.source','book-a',10,0,NULL,0)")
        }

        helper.runMigrationsAndValidate(LIBRARY_ORDER_DATABASE, 4, true, MIGRATION_3_4).use { db ->
            db.query("SELECT remote_book_id, display_order FROM library_entries ORDER BY display_order").use { cursor ->
                cursor.moveToFirst()
                assertEquals("book-b", cursor.getString(0))
                assertEquals(0, cursor.getInt(1))
                cursor.moveToNext()
                assertEquals("book-a", cursor.getString(0))
                assertEquals(1, cursor.getInt(1))
            }
        }
    }

    @Test
    fun migration_4_to_5_adds_remote_mutation_and_writeback_columns() {
        helper.createDatabase(PHASE4B_DATABASE, 4).use { db ->
            db.execSQL(
                "INSERT INTO source_remote_policy(source_id,trusted_publisher_fingerprint,capability_set_fingerprint,approved_origin,add_writeback_enabled,first_import_prompt_dismissed) " +
                    "VALUES ('fixture.source','pub-1','cap-1','https://example.com',1,0)",
            )
            db.execSQL(
                "INSERT INTO remote_library_reconciliation(id,source_id,remote_book_id,package_digest,package_version,capability_set_fingerprint,registry_generation,state,created_at_epoch_second,updated_at_epoch_second,diagnostic_id) " +
                    "VALUES ('rec-1','fixture.source','book-1','pkg-1','1.0.0','cap-1',1,'IN_FLIGHT',100,100,NULL)",
            )
        }

        helper.runMigrationsAndValidate(PHASE4B_DATABASE, 5, true, MIGRATION_4_5).use { db ->
            db.query("SELECT remove_writeback_enabled, move_writeback_enabled FROM source_remote_policy WHERE source_id='fixture.source'").use { cursor ->
                cursor.moveToFirst()
                assertEquals(0, cursor.getInt(0))
                assertEquals(0, cursor.getInt(1))
            }
            db.query("SELECT operation, target_id, target_name FROM remote_library_reconciliation WHERE id='rec-1'").use { cursor ->
                cursor.moveToFirst()
                assertEquals("ADD", cursor.getString(0))
                assertTrue(cursor.isNull(1))
                assertTrue(cursor.isNull(2))
            }
        }
    }

    @Test
    fun migration_5_to_6_adds_durable_remote_mirror_tables() {
        helper.createDatabase(REMOTE_MIRROR_DATABASE, 5).close()

        helper.runMigrationsAndValidate(REMOTE_MIRROR_DATABASE, 6, true, MIGRATION_5_6).use { db ->
            db.query(
                "SELECT name FROM sqlite_master WHERE type='table' AND name IN " +
                    "('remote_mirror_bindings','remote_mirror_targets','remote_mirror_items') ORDER BY name",
            ).use { cursor ->
                assertEquals(3, cursor.count)
            }
            db.execSQL(
                "INSERT INTO remote_mirror_bindings(source_id,display_name,frozen,updated_at_epoch_second) " +
                    "VALUES ('fixture.source','示例书架',0,100)",
            )
            db.execSQL(
                "INSERT INTO remote_mirror_targets(source_id,target_id,display_name,parent_id,kind,frozen,updated_at_epoch_second) " +
                    "VALUES ('fixture.source','folder-1','收藏夹',NULL,'folder',0,100)",
            )
            db.query("SELECT display_name, frozen FROM remote_mirror_targets WHERE target_id='folder-1'").use { cursor ->
                cursor.moveToFirst()
                assertEquals("收藏夹", cursor.getString(0))
                assertEquals(0, cursor.getInt(1))
            }
        }
    }

    @Test
    fun migration_6_to_7_never_infers_copy_consent_from_mirror_overlap() {
        helper.createDatabase(LOCAL_COPY_RECEIPT_DATABASE, 6).use { db ->
            db.execSQL(
                "INSERT INTO source_remote_policy VALUES " +
                    "('copied.source','pub-1','cap-1','https://example.com',0,0,0,0)," +
                    "('unused.source','pub-2','cap-2','https://example.org',0,0,0,0)",
            )
            db.execSQL(
                "INSERT INTO books(source_id,remote_book_id,title,authors_json,remote_tags_json,has_unread_update,added_at_epoch_second,added_at_nano,metadata_updated_at_epoch_second,metadata_updated_at_nano) " +
                    "VALUES ('copied.source','book-1','既有本地副本','[]','[]',0,10,0,10,0)",
            )
            db.execSQL(
                "INSERT INTO library_entries(source_id,remote_book_id,added_at_epoch_second,added_at_nano,rating,read_later,display_order) " +
                    "VALUES ('copied.source','book-1',10,0,NULL,0,0)",
            )
            db.execSQL(
                "INSERT INTO remote_mirror_items(source_id,remote_book_id,target_id,updated_at_epoch_second) " +
                    "VALUES ('copied.source','book-1',NULL,10)",
            )
        }

        helper.runMigrationsAndValidate(LOCAL_COPY_RECEIPT_DATABASE, 7, true, MIGRATION_6_7).use { db ->
            db.query(
                "SELECT source_id, first_import_prompt_dismissed FROM source_remote_policy ORDER BY source_id",
            ).use { cursor ->
                cursor.moveToFirst()
                assertEquals("copied.source", cursor.getString(0))
                assertEquals(0, cursor.getInt(1))
                cursor.moveToNext()
                assertEquals("unused.source", cursor.getString(0))
                assertEquals(0, cursor.getInt(1))
            }
        }
    }

    @Test
    fun migration_7_to_8_adds_exact_completed_chapter_state() {
        helper.createDatabase(EXACT_CHAPTER_STATE_DATABASE, 7).use { db ->
            db.execSQL(
                "INSERT INTO books(source_id,remote_book_id,title,authors_json,remote_tags_json,has_unread_update,added_at_epoch_second,added_at_nano,metadata_updated_at_epoch_second,metadata_updated_at_nano) " +
                    "VALUES ('fixture.source','book-42','章节状态','[]','[]',0,10,0,10,0)",
            )
        }

        helper.runMigrationsAndValidate(EXACT_CHAPTER_STATE_DATABASE, 8, true, MIGRATION_7_8).use { db ->
            db.execSQL(
                "INSERT INTO completed_chapters(source_id,remote_book_id,chapter_id,completed_at_epoch_second,completed_at_nano) " +
                    "VALUES ('fixture.source','book-42','chapter-2',20,0)",
            )
            db.query("SELECT chapter_id FROM completed_chapters WHERE source_id='fixture.source' AND remote_book_id='book-42'").use { cursor ->
                assertEquals(1, cursor.count)
                cursor.moveToFirst()
                assertEquals("chapter-2", cursor.getString(0))
            }
        }
    }

    @Test
    fun migration_8_to_9_adds_unresolved_update_state_without_mutating_existing_library_data() {
        helper.createDatabase(UPDATE_STATE_DATABASE, 8).use { db ->
            db.execSQL(
                "INSERT INTO books(source_id,remote_book_id,title,authors_json,remote_tags_json,has_unread_update,added_at_epoch_second,added_at_nano,metadata_updated_at_epoch_second,metadata_updated_at_nano) " +
                    "VALUES ('fixture.source','book-42','章节状态','[]','[]',0,10,0,10,0)",
            )
            db.execSQL(
                "INSERT INTO completed_chapters(source_id,remote_book_id,chapter_id,completed_at_epoch_second,completed_at_nano) " +
                    "VALUES ('fixture.source','book-42','chapter-2',20,0)",
            )
        }

        helper.runMigrationsAndValidate(UPDATE_STATE_DATABASE, 9, true, MIGRATION_8_9).use { db ->
            db.query(
                "SELECT name FROM sqlite_master WHERE type='table' AND name IN " +
                    "('update_sessions','update_session_items','update_baselines','unresolved_updates','update_policy','update_book_exclusions','update_source_exclusions','update_ignore_undos')",
            ).use { cursor -> assertEquals(8, cursor.count) }
            db.query(
                "SELECT name FROM sqlite_master WHERE type='table' AND name IN ('update_inbox_rows','update_ack_undos')",
            ).use { cursor -> assertEquals(0, cursor.count) }
            db.query("SELECT chapter_id FROM completed_chapters WHERE source_id='fixture.source' AND remote_book_id='book-42'").use { cursor ->
                assertEquals(1, cursor.count)
                cursor.moveToFirst()
                assertEquals("chapter-2", cursor.getString(0))
            }
            db.execSQL(
                "INSERT INTO update_sessions(session_id,trigger,state,total,completed,updated,failed,reason,lease_expires_at_millis,lease_owner_token,cancellation_requested,started_at_millis,finished_at_millis) " +
                    "VALUES ('session-1','manual','RUNNING',1,0,0,0,NULL,1000,'owner-1',0,1,NULL)",
            )
            db.query("SELECT lease_owner_token, cancellation_requested FROM update_sessions WHERE session_id='session-1'").use { cursor ->
                cursor.moveToFirst()
                assertEquals("owner-1", cursor.getString(0))
                assertEquals(0, cursor.getInt(1))
            }
        }
    }

    @Test
    fun migration_9_to_10_preserves_v9_library_data_and_validates_room_schema() {
        helper.createDatabase(LOCAL_PIN_DATABASE, 9).use { db ->
            db.execSQL(
                "INSERT INTO books(source_id,remote_book_id,title,authors_json,author_sort_key,cover_url,canonical_url,status,remote_tags_json,source_update_key,has_unread_update,added_at_epoch_second,added_at_nano,metadata_updated_at_epoch_second,metadata_updated_at_nano) " +
                    "VALUES ('fixture.source','retained-42','保留状态','[\"作者\"]',X'0102','https://example.com/cover','https://example.com/book','ongoing','[\"远程\"]','legacy-key',0,10,2,20,3)",
            )
            db.execSQL(
                "INSERT INTO library_entries(source_id,remote_book_id,added_at_epoch_second,added_at_nano,rating,read_later,display_order) " +
                    "VALUES ('fixture.source','retained-42',10,2,4,1,7)",
            )
            db.execSQL(
                "INSERT INTO collections(collection_id,kind,title,parent_collection_id,display_order,created_at_epoch_second,created_at_nano,updated_at_epoch_second,updated_at_nano) " +
                    "VALUES ('favorites','MANUAL','收藏',NULL,0,1,2,3,4)",
            )
            db.execSQL(
                "INSERT INTO manual_collection_memberships(collection_id,source_id,remote_book_id,added_at_epoch_second,added_at_nano,display_order) " +
                    "VALUES ('favorites','fixture.source','retained-42',10,2,0)",
            )
            db.execSQL(
                "INSERT INTO local_book_tags(source_id,remote_book_id,normalized_tag,display_tag) " +
                    "VALUES ('fixture.source','retained-42','保留','保留')",
            )
            db.execSQL(
                "INSERT INTO reading_progress(source_id,remote_book_id,content_id,revision,block_id,text_anchor_digest,character_offset,chapter_progress,book_progress,updated_at_epoch_second,updated_at_nano) " +
                    "VALUES ('fixture.source','retained-42','chapter-7','rev-1','block-7',NULL,23,0.4,0.4,30,4)",
            )
            db.execSQL(
                "INSERT INTO completed_chapters(source_id,remote_book_id,chapter_id,completed_at_epoch_second,completed_at_nano) " +
                    "VALUES ('fixture.source','retained-42','chapter-7',31,5)",
            )
        }

        helper.runMigrationsAndValidate(LOCAL_PIN_DATABASE, 10, true, MIGRATION_9_10).use { db ->
            db.query(
                "SELECT rating,read_later,display_order,local_pin FROM library_entries WHERE source_id='fixture.source' AND remote_book_id='retained-42'",
            ).use { cursor ->
                cursor.moveToFirst()
                assertEquals(4, cursor.getInt(0))
                assertEquals(1, cursor.getInt(1))
                assertEquals(7, cursor.getInt(2))
                assertEquals(1, cursor.getInt(3))
            }
            db.query(
                "SELECT title,authors_json,author_sort_key,cover_url,canonical_url,status,remote_tags_json,source_update_key,added_at_epoch_second,added_at_nano,metadata_updated_at_epoch_second,metadata_updated_at_nano FROM books WHERE source_id='fixture.source' AND remote_book_id='retained-42'",
            ).use { cursor ->
                cursor.moveToFirst()
                assertEquals("保留状态", cursor.getString(0))
                assertEquals("[\"作者\"]", cursor.getString(1))
                assertEquals(byteArrayOf(1, 2).toList(), cursor.getBlob(2).toList())
                assertEquals("https://example.com/cover", cursor.getString(3))
                assertEquals("https://example.com/book", cursor.getString(4))
                assertEquals("ongoing", cursor.getString(5))
                assertEquals("[\"远程\"]", cursor.getString(6))
                assertEquals("legacy-key", cursor.getString(7))
                assertEquals(10L, cursor.getLong(8))
                assertEquals(2, cursor.getInt(9))
                assertEquals(20L, cursor.getLong(10))
                assertEquals(3, cursor.getInt(11))
            }
            db.query("PRAGMA foreign_key_check").use { cursor -> assertEquals(0, cursor.count) }
            db.query("SELECT COUNT(*) FROM manual_collection_memberships WHERE collection_id='favorites'").use { cursor ->
                cursor.moveToFirst()
                assertEquals(1, cursor.getInt(0))
            }
            db.query("SELECT COUNT(*) FROM local_book_tags WHERE normalized_tag='保留'").use { cursor ->
                cursor.moveToFirst()
                assertEquals(1, cursor.getInt(0))
            }
            db.query("SELECT COUNT(*) FROM reading_progress WHERE content_id='chapter-7'").use { cursor ->
                cursor.moveToFirst()
                assertEquals(1, cursor.getInt(0))
            }
            db.query("SELECT COUNT(*) FROM completed_chapters WHERE chapter_id='chapter-7'").use { cursor ->
                cursor.moveToFirst()
                assertEquals(1, cursor.getInt(0))
            }
        }
    }


    @Test
    fun migration_10_to_11_adds_empty_bookmark_store_without_mutating_existing_data() {
        helper.createDatabase(BOOKMARK_DATABASE, 10).use { db ->
            db.execSQL(
                "INSERT INTO books(source_id,remote_book_id,title,authors_json,remote_tags_json,has_unread_update,added_at_epoch_second,added_at_nano,metadata_updated_at_epoch_second,metadata_updated_at_nano) " +
                    "VALUES ('fixture.source','retained-42','保留状态','[]','[]',0,10,0,20,0)",
            )
            db.execSQL(
                "INSERT INTO library_entries(source_id,remote_book_id,added_at_epoch_second,added_at_nano,rating,read_later,display_order,local_pin) " +
                    "VALUES ('fixture.source','retained-42',10,0,NULL,0,0,1)",
            )
            db.execSQL(
                "INSERT INTO completed_chapters(source_id,remote_book_id,chapter_id,completed_at_epoch_second,completed_at_nano) " +
                    "VALUES ('fixture.source','retained-42','completed',30,0)",
            )
        }

        helper.runMigrationsAndValidate(BOOKMARK_DATABASE, 11, true, MIGRATION_10_11).use { db ->
            db.query("SELECT COUNT(*) FROM chapter_bookmarks").use { cursor ->
                cursor.moveToFirst()
                assertEquals(0, cursor.getInt(0))
            }
            db.execSQL(
                "INSERT INTO chapter_bookmarks(source_id,remote_book_id,chapter_id) VALUES ('fixture.source','retained-42','bookmark')",
            )
            db.query("SELECT title FROM books WHERE source_id='fixture.source' AND remote_book_id='retained-42'").use { cursor ->
                cursor.moveToFirst()
                assertEquals("保留状态", cursor.getString(0))
            }
            db.query("SELECT chapter_id FROM completed_chapters WHERE source_id='fixture.source' AND remote_book_id='retained-42'").use { cursor ->
                cursor.moveToFirst()
                assertEquals("completed", cursor.getString(0))
            }
            db.query("PRAGMA foreign_key_check").use { cursor -> assertEquals(0, cursor.count) }
        }
    }
    @Test
    fun migration_11_to_12_converts_chapter_marks_to_degraded_chapter_start_locators() {
        helper.createDatabase(SEMANTIC_BOOKMARK_DATABASE, 11).use { db ->
            db.execSQL(
                "INSERT INTO books(source_id,remote_book_id,title,authors_json,remote_tags_json,has_unread_update,added_at_epoch_second,added_at_nano,metadata_updated_at_epoch_second,metadata_updated_at_nano) " +
                    "VALUES ('fixture.source','retained-42','保留状态','[]','[]',0,10,0,20,0)",
            )
            db.execSQL(
                "INSERT INTO chapter_bookmarks(source_id,remote_book_id,chapter_id) VALUES ('fixture.source','retained-42','bookmark')",
            )
        }

        helper.runMigrationsAndValidate(SEMANTIC_BOOKMARK_DATABASE, 12, true, MIGRATION_11_12).use { db ->
            db.query(
                "SELECT content_id,revision,block_id,text_anchor_digest,character_offset,chapter_progress,book_progress,captured_at_epoch_second,captured_at_nano " +
                    "FROM reader_bookmarks WHERE source_id='fixture.source' AND remote_book_id='retained-42'",
            ).use { cursor ->
                cursor.moveToFirst()
                assertEquals("bookmark", cursor.getString(0))
                assertTrue(cursor.isNull(1))
                assertTrue(cursor.isNull(2))
                assertTrue(cursor.isNull(3))
                assertTrue(cursor.isNull(4))
                assertEquals(0.0, cursor.getDouble(5), 0.0)
                assertTrue(cursor.isNull(6))
                assertEquals(0L, cursor.getLong(7))
                assertEquals(0, cursor.getInt(8))
                assertEquals(
                    LocatorPrecision.DEGRADED,
                    ReaderLocator(
                        document = DocumentIdentity(BookIdentity.Remote("fixture.source", "retained-42"), cursor.getString(0), cursor.getString(1)),
                        blockId = cursor.getString(2),
                        textAnchorDigest = cursor.getString(3),
                        characterOffset = if (cursor.isNull(4)) null else cursor.getInt(4),
                        chapterProgress = cursor.getDouble(5),
                        bookProgress = if (cursor.isNull(6)) null else cursor.getDouble(6),
                        capturedAt = Instant.ofEpochSecond(cursor.getLong(7), cursor.getInt(8).toLong()),
                    ).precision,
                )
            }
            db.query("SELECT bookmark_position_key FROM reader_bookmarks WHERE source_id='fixture.source' AND remote_book_id='retained-42'").use { cursor ->
                cursor.moveToFirst()
                assertEquals("v1|D|666978747572652E736F75726365|72657461696E65642D3432|626F6F6B6D61726B|-|P|-|0|-", cursor.getString(0))
            }

            db.query("SELECT COUNT(*) FROM sqlite_master WHERE type='table' AND name='chapter_bookmarks'").use { cursor ->
                cursor.moveToFirst()
                assertEquals(0, cursor.getInt(0))
            }
            db.query("SELECT title FROM books WHERE source_id='fixture.source' AND remote_book_id='retained-42'").use { cursor ->
                cursor.moveToFirst()
                assertEquals("保留状态", cursor.getString(0))
            }
        }
    }

    @Test
    fun migration_12_to_13_adds_empty_reader_history_without_inventing_visits() {
        helper.createDatabase(READER_HISTORY_DATABASE, 12).use { db ->
            db.execSQL(
                "INSERT INTO books(source_id,remote_book_id,title,authors_json,remote_tags_json,has_unread_update,added_at_epoch_second,added_at_nano,metadata_updated_at_epoch_second,metadata_updated_at_nano) " +
                    "VALUES ('fixture.source','retained-42','保留进度','[]','[]',0,10,0,20,0)",
            )
            db.execSQL(
                "INSERT INTO reading_progress(source_id,remote_book_id,content_id,revision,block_id,text_anchor_digest,character_offset,chapter_progress,book_progress,updated_at_epoch_second,updated_at_nano) " +
                    "VALUES ('fixture.source','retained-42','chapter-9',NULL,'block-1',NULL,12,NULL,1.0,99,7)",
            )
        }

        helper.runMigrationsAndValidate(READER_HISTORY_DATABASE, 13, true, MIGRATION_12_13).use { db ->
            db.query("SELECT COUNT(*) FROM reader_history").use { cursor ->
                cursor.moveToFirst()
                assertEquals(0, cursor.getInt(0))
            }
            db.query("SELECT content_id,book_progress,updated_at_epoch_second,updated_at_nano FROM reading_progress").use { cursor ->
                cursor.moveToFirst()
                assertEquals("chapter-9", cursor.getString(0))
                assertEquals(1.0, cursor.getDouble(1), 0.0)
                assertEquals(99L, cursor.getLong(2))
                assertEquals(7, cursor.getInt(3))
            }
            db.query("PRAGMA foreign_key_check").use { cursor -> assertEquals(0, cursor.count) }
        }
    }

    @Test
    fun migration_13_to_14_preserves_real_remote_relationships_and_durable_state() {
        val databaseName = "origin-qualified-room13-migration"
        val identity = BookIdentity.Remote("fixture.source", "书:42😀")
        val other = BookIdentity.Remote("other.source", identity.remoteBookId)
        val bookmark = ReaderLocator(
            DocumentIdentity(identity, "chapter-9", "revision-1"),
            blockId = "block-3", textAnchorDigest = "a".repeat(64), characterOffset = 17,
            chapterProgress = 0.4, bookProgress = 0.25, capturedAt = Instant.ofEpochSecond(99, 7),
        )
        val changedProjections = linkedMapOf(
            "books" to "source_id,remote_book_id,title,authors_json,author_sort_key,cover_url,canonical_url,status,remote_tags_json,source_update_key,has_unread_update,added_at_epoch_second,added_at_nano,metadata_updated_at_epoch_second,metadata_updated_at_nano",
            "library_entries" to "source_id,remote_book_id,added_at_epoch_second,added_at_nano,rating,read_later,display_order,local_pin",
            "manual_collection_memberships" to "collection_id,source_id,remote_book_id,added_at_epoch_second,added_at_nano,display_order",
            "local_book_tags" to "source_id,remote_book_id,normalized_tag,display_tag",
            "reading_progress" to "source_id,remote_book_id,content_id,revision,block_id,text_anchor_digest,character_offset,chapter_progress,book_progress,updated_at_epoch_second,updated_at_nano",
            "reader_history" to "source_id,remote_book_id,last_visited_at_epoch_second,last_visited_at_nano",
            "completed_chapters" to "source_id,remote_book_id,chapter_id,completed_at_epoch_second,completed_at_nano",
            "reader_bookmarks" to "source_id,remote_book_id,bookmark_position_key,content_id,revision,block_id,text_anchor_digest,character_offset,chapter_progress,book_progress,captured_at_epoch_second,captured_at_nano",
        )
        val unchangedTables = listOf(
            "collections", "remote_mirror_items", "browsing_history", "remote_mirror_bindings", "remote_mirror_targets",
            "source_availability", "source_remote_policy", "remote_library_reconciliation", "search_history",
            "smart_rules", "subscription_drafts", "import_sessions", "import_warnings", "update_sessions",
            "update_session_items", "update_baselines", "unresolved_updates", "update_policy",
            "update_book_exclusions", "update_source_exclusions", "update_ignore_undos",
        )
        val projections = changedProjections + unchangedTables.associateWith { "*" }
        val before = helper.createDatabase(databaseName, 13).use { db ->
            listOf(identity, other).forEach { remote ->
                db.execSQL(
                    "INSERT INTO books(source_id,remote_book_id,title,authors_json,author_sort_key,cover_url,canonical_url,status,remote_tags_json,source_update_key,has_unread_update,added_at_epoch_second,added_at_nano,metadata_updated_at_epoch_second,metadata_updated_at_nano) VALUES (?,?,'旧书名','[\"作者\"]',X'010203','https://example.test/cover','https://example.test/book','ongoing','[\"奇幻\"]','old-update',1,10,1,20,2)",
                    arrayOf(remote.sourceId, remote.remoteBookId),
                )
                db.execSQL("INSERT INTO library_entries VALUES (?,?,10,1,4,1,3,1)", arrayOf(remote.sourceId, remote.remoteBookId))
            }
            db.execSQL("INSERT INTO collections VALUES ('favorites','MANUAL','收藏',NULL,0,10,1,20,2),('smart','SMART','智能',NULL,1,10,1,20,2),('draft','SUBSCRIPTION','订阅草稿',NULL,2,10,1,20,2)")
            val tuple = arrayOf(identity.sourceId, identity.remoteBookId)
            db.execSQL("INSERT INTO manual_collection_memberships VALUES ('favorites',?,?,10,1,7)", tuple)
            db.execSQL("INSERT INTO local_book_tags VALUES (?,?,'收藏','收藏')", tuple)
            db.execSQL("INSERT INTO reading_progress VALUES (?,?,'chapter-9','revision-1','block-3',?,17,0.4,0.25,99,7)", tuple + "a".repeat(64))
            db.execSQL("INSERT INTO reader_history VALUES (?,?,101,9)", tuple)
            db.execSQL("INSERT INTO completed_chapters VALUES (?,?,'chapter-2',98,6)", tuple)
            db.execSQL("INSERT INTO reader_bookmarks VALUES (?,?,?,'chapter-9','revision-1','block-3',?,17,0.4,0.25,99,7)", tuple + arrayOf(bookmark.bookmarkPositionKey(), "a".repeat(64)))
            db.execSQL("INSERT INTO remote_mirror_bindings VALUES ('fixture.source','来源',0,100)")
            db.execSQL("INSERT INTO remote_mirror_targets VALUES ('fixture.source','folder','收藏夹',NULL,'folder',0,100)")
            db.execSQL("INSERT INTO remote_mirror_items VALUES (?,?,'folder',100)", tuple)
            db.execSQL("INSERT INTO browsing_history VALUES (?,?,102,10)", tuple)
            db.execSQL("INSERT INTO source_availability VALUES ('fixture.source','1.2.3',1,7)")
            db.execSQL("INSERT INTO source_remote_policy VALUES ('fixture.source','publisher','capabilities','https://example.test',1,1,1,1)")
            db.execSQL("INSERT INTO remote_library_reconciliation VALUES ('receipt',?,?,'package','1.2.3','capabilities',7,'UNRESOLVED',100,101,'diagnostic','MOVE','folder','收藏夹')", tuple)
            db.execSQL("INSERT INTO search_history VALUES ('fixture.source','查询','查询',103,11)")
            db.execSQL("INSERT INTO smart_rules VALUES ('smart',1,'{\"version\":1}',1)")
            db.execSQL("INSERT INTO subscription_drafts VALUES ('draft','saved','[]','{}',0,'session')")
            db.execSQL("INSERT INTO import_sessions VALUES ('session','TSUYOMI_TRANSFER','digest','plan.json','PREPARED',100,101,NULL,'{}',NULL)")
            db.execSQL("INSERT INTO import_warnings VALUES ('session',0,'existing-book-metadata-retained','book','metadata','CONFLICT')")
            db.execSQL("INSERT INTO update_sessions VALUES ('update','manual','QUEUED',1,0,0,0,NULL,NULL,NULL,0,104,NULL)")
            db.execSQL("INSERT INTO update_session_items VALUES ('update',?,?,'旧书名','PENDING',NULL,NULL)", tuple)
            db.execSQL("INSERT INTO update_baselines VALUES (?,?,'anchor','[]','2026-10-06',105)", tuple)
            db.execSQL("INSERT INTO unresolved_updates VALUES (?,?,'旧书名','anchor','[]','[\"chapter-3\"]','2026-10-06',106,3)", tuple)
            db.execSQL("INSERT INTO update_policy VALUES ('default','DAILY',1,1,1)")
            db.execSQL("INSERT INTO update_book_exclusions VALUES (?,?)", tuple)
            db.execSQL("INSERT INTO update_source_exclusions VALUES ('fixture.source')")
            db.execSQL("INSERT INTO update_ignore_undos VALUES ('undo',?,?,'旧书名','anchor','[]','[\"chapter-3\"]','2026-10-06',106,3,999999)", tuple)
            db.query("PRAGMA foreign_key_check").use { assertEquals(0, it.count) }
            projections.mapValues { (table, columns) -> migrationRows(db, table, columns) }
        }

        helper.runMigrationsAndValidate(databaseName, 14, true, MIGRATION_13_14).use { db ->
            projections.forEach { (table, columns) -> assertEquals(table, before.getValue(table), migrationRows(db, table, columns)) }
            changedProjections.keys.forEach { table ->
                db.query("SELECT identity_key,source_id,remote_book_id FROM $table").use { cursor ->
                    assertTrue(table, cursor.count > 0)
                    while (cursor.moveToNext()) {
                        assertEquals(BookIdentity.Remote(cursor.getString(1), cursor.getString(2)).storageKey, cursor.getString(0))
                    }
                }
            }
            db.query("SELECT origin,publication_id,local_format,local_original_sha256,local_original_size_bytes,local_original_available,local_txt_options_json,local_cover_resource_id FROM books").use { cursor ->
                assertEquals(2, cursor.count)
                while (cursor.moveToNext()) {
                    assertEquals("remote", cursor.getString(0))
                    (1 until cursor.columnCount).forEach { assertTrue(cursor.isNull(it)) }
                }
            }
            db.query("PRAGMA foreign_key_check").use { assertEquals(0, it.count) }
            db.execSQL("PRAGMA foreign_keys=ON")
            db.execSQL("DELETE FROM books WHERE identity_key=?", arrayOf(identity.storageKey))
            listOf("library_entries", "manual_collection_memberships", "local_book_tags", "reading_progress", "reader_history", "completed_chapters").forEach { table ->
                db.query("SELECT COUNT(*) FROM $table WHERE identity_key=?", arrayOf(identity.storageKey)).use { cursor ->
                    assertTrue(cursor.moveToFirst())
                    assertEquals(table, 0, cursor.getInt(0))
                }
            }
            listOf("remote_mirror_items", "browsing_history").forEach { table ->
                db.query("SELECT COUNT(*) FROM $table").use { cursor -> cursor.moveToFirst(); assertEquals(0, cursor.getInt(0)) }
            }
            db.query("SELECT bookmark_position_key FROM reader_bookmarks WHERE identity_key=?", arrayOf(identity.storageKey)).use { cursor ->
                assertTrue(cursor.moveToFirst())
                assertEquals(bookmark.bookmarkPositionKey(), cursor.getString(0))
            }
            db.query("SELECT title FROM books WHERE identity_key=?", arrayOf(other.storageKey)).use { cursor -> assertTrue(cursor.moveToFirst()); assertEquals("旧书名", cursor.getString(0)) }
            db.query("PRAGMA foreign_key_check").use { assertEquals(0, it.count) }
        }
    }

    @Test
    fun migration_14_to_15_keeps_legacy_mirror_but_cannot_adopt_it_into_new_credential_authority() = runBlocking {
        val databaseName = "protected-mirror-room14-migration"
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val legacy = BookIdentity.Remote("fixture.protected", "account-a-book")
        helper.createDatabase(databaseName, 14).use { db ->
            db.execSQL("INSERT INTO books(identity_key,origin,source_id,remote_book_id,title,added_at_epoch_second,added_at_nano,metadata_updated_at_epoch_second,metadata_updated_at_nano) VALUES (?,'remote',?,?,'Account A',10,0,20,0)",
                arrayOf(legacy.storageKey, legacy.sourceId, legacy.remoteBookId))
            db.execSQL("INSERT INTO remote_mirror_bindings VALUES (?,'Legacy source',0,30)", arrayOf(legacy.sourceId))
            db.execSQL("INSERT INTO remote_mirror_items VALUES (?,?,NULL,30)", arrayOf(legacy.sourceId, legacy.remoteBookId))
        }
        helper.runMigrationsAndValidate(databaseName, 15, true, MIGRATION_14_15).use { db ->
            db.query("SELECT COUNT(*) FROM protected_source_observations").use { cursor ->
                assertTrue(cursor.moveToFirst())
                assertEquals(0, cursor.getInt(0))
            }
        }
        val database = androidx.room.Room.databaseBuilder(context, TsuyomiDatabase::class.java, databaseName)
            .addMigrations(MIGRATION_14_15, MIGRATION_15_16, MIGRATION_16_17, MIGRATION_17_18, MIGRATION_18_19, MIGRATION_19_20, MIGRATION_20_21).allowMainThreadQueries().build()
        try {
            val repository = RoomLibraryRepository(database)
            val accountB = ProtectedSourceAuthority(legacy.sourceId, "a".repeat(64), "grant", "b".repeat(64), "revision-b", 4, "owner-b")
            assertNull(repository.remoteMirrorSnapshot(legacy.sourceId, accountB.durableOwner))
            assertNull(repository.protectedMirrorSnapshot(accountB) {})
            assertTrue(runCatching { repository.copyProtectedMirror(accountB, setOf(legacy)) {} }.isFailure)
            assertNull(repository.libraryEntry(legacy))
            assertEquals(legacy, repository.book(legacy)?.identity)
            database.openHelper.writableDatabase.query(
                "SELECT frozen FROM remote_mirror_bindings WHERE source_id = ? AND durable_owner = ?",
                arrayOf(legacy.sourceId, LEGACY_UNOWNED_MIRROR_OWNER),
            ).use { cursor ->
                assertTrue(cursor.moveToFirst())
                assertEquals(1, cursor.getInt(0))
            }
            val fresh = LibraryBook(BookIdentity.Remote(legacy.sourceId, "account-b-book"), "Account B", Instant.EPOCH, Instant.EPOCH)
            repository.publishProtectedMirror(RemoteMirrorReplaceRequest(legacy.sourceId, "Modern source",
                listOf(RemoteMirrorBookSnapshot(fresh, null)), emptyList(), Instant.ofEpochSecond(40), accountB.durableOwner), accountB) {}
            assertEquals(listOf(fresh.identity), repository.protectedMirrorSnapshot(accountB) {}?.books?.map { it.book.identity })
            assertEquals(1, repository.copyProtectedMirror(accountB, setOf(fresh.identity as BookIdentity.Remote)) {})
            assertTrue(repository.libraryEntry(fresh.identity)!!.localMembership)
            assertNull(repository.libraryEntry(legacy))
            assertNull(repository.remoteMirrorSnapshot(legacy.sourceId, LEGACY_UNOWNED_MIRROR_OWNER))
        } finally { database.close() }
    }

    @Test
    fun migration_15_to_16_preserves_legacy_mutation_and_leaves_native_identity_unclaimed() {
        val databaseName = "native-favorite-room15-migration"
        helper.createDatabase(databaseName, 15).use { db ->
            db.execSQL("INSERT INTO remote_library_reconciliation(id,source_id,remote_book_id,package_digest,package_version,capability_set_fingerprint,registry_generation,state,created_at_epoch_second,updated_at_epoch_second,diagnostic_id,operation,target_id,target_name) VALUES ('accepted','fixture.native','42','package','1','grant',4,'IN_FLIGHT',10,20,NULL,'ADD',NULL,NULL)")
        }
        helper.runMigrationsAndValidate(databaseName, 16, true, MIGRATION_15_16).use { db ->
            db.query("SELECT state,package_digest,capability_set_fingerprint,credential_authority,credential_storage_revision,account_id,write_identity_mode,captured_owner_generation FROM remote_library_reconciliation WHERE id='accepted'").use { cursor ->
                assertTrue(cursor.moveToFirst())
                assertEquals("IN_FLIGHT", cursor.getString(0))
                assertEquals("package", cursor.getString(1))
                assertEquals("grant", cursor.getString(2))
                (3 until cursor.columnCount).forEach { assertTrue(cursor.isNull(it)) }
            }
        }
    }

    @Test
    fun migration_16_to_17_defaults_options_on_and_preserves_policies_and_local_state() {
        val databaseName = "source-options-room16-migration"
        val remote = BookIdentity.Remote("fixture.options", "retained")
        val local = BookIdentity.Local("00000000-0000-4000-8000-000000000017")
        val retainedTables = listOf("books", "library_entries", "reading_progress", "source_availability",
            "remote_mirror_bindings", "remote_mirror_items", "protected_source_observations", "remote_library_reconciliation")
        val before = helper.createDatabase(databaseName, 16).use { db ->
            db.execSQL("INSERT INTO source_remote_policy VALUES ('fixture.options','publisher','grant','https://example.invalid',1,1,0,1)")
            db.execSQL("INSERT INTO source_remote_policy VALUES ('fixture.other','other-publisher','other-grant','https://other.invalid',0,0,1,0)")
            db.execSQL("INSERT INTO source_availability VALUES ('fixture.options','1',1,4)")
            db.execSQL("INSERT INTO books(identity_key,origin,source_id,remote_book_id,title,added_at_epoch_second,added_at_nano,metadata_updated_at_epoch_second,metadata_updated_at_nano) VALUES (?,'remote',?,?,'Retained remote',10,0,20,0)",
                arrayOf(remote.storageKey, remote.sourceId, remote.remoteBookId))
            db.execSQL("INSERT INTO books(identity_key,origin,publication_id,title,added_at_epoch_second,added_at_nano,metadata_updated_at_epoch_second,metadata_updated_at_nano,local_format,local_original_sha256,local_original_size_bytes,local_original_available) VALUES (?,'local',?,'Retained local',10,0,20,0,'TXT','digest',42,1)",
                arrayOf(local.storageKey, local.publicationId))
            db.execSQL("INSERT INTO library_entries(identity_key,source_id,remote_book_id,added_at_epoch_second,added_at_nano) VALUES (?,?,?,10,0)",
                arrayOf(remote.storageKey, remote.sourceId, remote.remoteBookId))
            db.execSQL("INSERT INTO library_entries(identity_key,added_at_epoch_second,added_at_nano) VALUES (?,10,0)", arrayOf(local.storageKey))
            db.execSQL("INSERT INTO reading_progress(identity_key,source_id,remote_book_id,content_id,block_id,character_offset,book_progress,updated_at_epoch_second,updated_at_nano) VALUES (?,?,?,'chapter','p-3',7,0.5,30,0)",
                arrayOf(remote.storageKey, remote.sourceId, remote.remoteBookId))
            db.execSQL("INSERT INTO remote_mirror_bindings VALUES ('fixture.options','Retained mirror',0,30)")
            db.execSQL("INSERT INTO remote_mirror_items VALUES ('fixture.options','retained',NULL,30)")
            db.execSQL("INSERT INTO protected_source_observations VALUES ('fixture.options','favorites','package','grant','authority','revision',4,NULL,'[]',30000)")
            db.execSQL("INSERT INTO remote_library_reconciliation(id,source_id,remote_book_id,package_digest,package_version,capability_set_fingerprint,registry_generation,state,created_at_epoch_second,updated_at_epoch_second,operation) VALUES ('accepted','fixture.options','retained','package','1','grant',4,'IN_FLIGHT',10,20,'ADD')")
            (retainedTables + "source_remote_policy").associateWith { migrationRows(db, it, "*") }
        }
        helper.runMigrationsAndValidate(databaseName, 17, true, MIGRATION_16_17).use { db ->
            retainedTables.forEach { table -> assertEquals(table, before.getValue(table), migrationRows(db, table, "*")) }
            db.query("SELECT source_id,trusted_publisher_fingerprint,capability_set_fingerprint,approved_origin,add_writeback_enabled,first_import_prompt_dismissed,remove_writeback_enabled,move_writeback_enabled FROM source_remote_policy ORDER BY rowid").use { cursor ->
                val after = buildList {
                    while (cursor.moveToNext()) add((0 until cursor.columnCount).map { cursor.getString(it) })
                }
                assertEquals(before.getValue("source_remote_policy"), after)
            }
            db.query("SELECT source_enabled,favorites_pull_enabled,source_enabled_revision,favorites_pull_revision FROM source_remote_policy").use { cursor ->
                assertEquals(2, cursor.count)
                while (cursor.moveToNext()) {
                    assertEquals(1, cursor.getInt(0))
                    assertEquals(1, cursor.getInt(1))
                    assertEquals(0L, cursor.getLong(2))
                    assertEquals(0L, cursor.getLong(3))
                }
            }
            db.query("PRAGMA foreign_key_check").use { assertEquals(0, it.count) }
        }
    }

    @Test
    fun migration_17_to_18_removes_consent_receipts_and_preserves_private_covers_options_and_attempts() {
        val databaseName = "ordinary-consent-room17-migration"
        val identity = BookIdentity.Remote("fixture.consent", "retained")
        val retainedTables = listOf("library_entries", "reading_progress", "source_availability",
            "remote_mirror_bindings", "remote_mirror_items", "remote_library_reconciliation")
        val before = helper.createDatabase(databaseName, 17).use { db ->
            db.execSQL("INSERT INTO source_remote_policy VALUES ('fixture.consent','publisher','grant','https://example.invalid',1,1,1,1,0,1,7,3)")
            db.execSQL("INSERT INTO source_availability VALUES ('fixture.consent','1',1,4)")
            db.execSQL("INSERT INTO books(identity_key,origin,source_id,remote_book_id,title,cover_url,added_at_epoch_second,added_at_nano,metadata_updated_at_epoch_second,metadata_updated_at_nano) VALUES (?,'remote',?,?,'Retained','https://example.invalid/private.png',10,0,20,0)",
                arrayOf(identity.storageKey, identity.sourceId, identity.remoteBookId))
            db.execSQL("INSERT INTO library_entries(identity_key,source_id,remote_book_id,added_at_epoch_second,added_at_nano) VALUES (?,?,?,10,0)",
                arrayOf(identity.storageKey, identity.sourceId, identity.remoteBookId))
            db.execSQL("INSERT INTO reading_progress(identity_key,source_id,remote_book_id,content_id,block_id,character_offset,updated_at_epoch_second,updated_at_nano) VALUES (?,?,?,'chapter','p-3',7,30,0)",
                arrayOf(identity.storageKey, identity.sourceId, identity.remoteBookId))
            db.execSQL("INSERT INTO remote_mirror_bindings VALUES ('fixture.consent','Retained mirror',0,30)")
            db.execSQL("INSERT INTO remote_mirror_items VALUES ('fixture.consent','retained',NULL,30)")
            db.execSQL("INSERT INTO remote_library_reconciliation(id,source_id,remote_book_id,package_digest,package_version,capability_set_fingerprint,registry_generation,state,created_at_epoch_second,updated_at_epoch_second,operation) VALUES ('accepted','fixture.consent','retained','package','1','grant',4,'UNRESOLVED',10,20,'REMOVE')")
            retainedTables.associateWith { migrationRows(db, it, "*") }
        }
        helper.runMigrationsAndValidate(databaseName, 18, true, MIGRATION_17_18).use { db ->
            retainedTables.forEach { table -> assertEquals(table, before.getValue(table), migrationRows(db, table, "*")) }
            db.query("SELECT source_id,trusted_publisher_fingerprint,capability_set_fingerprint,approved_origin,source_enabled,favorites_pull_enabled,source_enabled_revision,favorites_pull_revision FROM source_remote_policy").use { cursor ->
                assertTrue(cursor.moveToFirst())
                assertEquals(listOf("fixture.consent", "publisher", "grant", "https://example.invalid", "0", "1", "7", "3"),
                    (0 until cursor.columnCount).map { cursor.getString(it) })
            }
            db.query("PRAGMA table_info(source_remote_policy)").use { cursor ->
                val names = buildSet { while (cursor.moveToNext()) add(cursor.getString(cursor.getColumnIndexOrThrow("name"))) }
                assertEquals(8, names.size)
                assertTrue(names.none { it.contains("writeback") || it.contains("prompt") })
            }
            db.query("SELECT cover_url,cover_purpose FROM books").use { cursor ->
                assertTrue(cursor.moveToFirst())
                assertEquals("https://example.invalid/private.png", cursor.getString(0))
                assertEquals("SOURCE_AUTHENTICATED", cursor.getString(1))
            }
            db.query("PRAGMA foreign_key_check").use { assertEquals(0, it.count) }
        }
    }

    @Test
    fun migration_18_to_19_reconstructs_pending_scope_without_rewriting_user_objects() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val name = "import-isolation-room18-migration"
        val identity = org.tsuyomi.shared.model.BookIdentity.Remote("fixture.source", "pending-import")
        val plan = org.tsuyomi.shared.backup.ImportPlan(org.tsuyomi.shared.backup.ImportKind.TSUYOMI_TRANSFER, Instant.EPOCH,
            listOf(org.tsuyomi.shared.backup.TransferBook(identity, "Incoming", updatedAt = Instant.EPOCH)), emptyList(), null)
        val bytes = org.tsuyomi.shared.backup.ImportPlanCodec.encode(plan)
        val digest = org.tsuyomi.shared.backup.TransferCodec.digest(bytes)
        val file = java.io.File(context.noBackupFilesDir, "import-plans/migration-${java.util.UUID.randomUUID()}.json").apply {
            parentFile?.mkdirs()
            writeBytes(bytes)
        }
        try {
            helper.createDatabase(name, 18).use { db ->
                db.execSQL("INSERT INTO books(identity_key,origin,source_id,remote_book_id,title,added_at_epoch_second,added_at_nano,metadata_updated_at_epoch_second,metadata_updated_at_nano) VALUES (?,'remote',?,?,'Existing',0,0,0,0)",
                    arrayOf(identity.storageKey, identity.sourceId, identity.remoteBookId))
                db.execSQL("INSERT INTO import_sessions(id,kind,plan_digest,normalized_plan_path,status,source_created_at_epoch_second,started_at_epoch_second,preference_patch_json) VALUES ('pending','TSUYOMI_TRANSFER',?,?,'PREPARED',0,0,'{}')", arrayOf(digest, file.absolutePath))
            }
            helper.runMigrationsAndValidate(name, 19, true, MIGRATION_18_19).use { db ->
                db.query("SELECT title FROM books WHERE identity_key=?", arrayOf(identity.storageKey)).use { cursor ->
                    assertTrue(cursor.moveToFirst())
                    assertEquals("Existing", cursor.getString(0))
                }
                db.query("SELECT COUNT(*) FROM import_isolation WHERE session_id='pending'").use { cursor ->
                    assertTrue(cursor.moveToFirst())
                    assertEquals(3, cursor.getInt(0))
                }
                assertTrue(runCatching { db.execSQL("UPDATE books SET title='Forbidden' WHERE identity_key=?", arrayOf(identity.storageKey)) }.isFailure)
                db.execSQL("INSERT INTO books(identity_key,origin,source_id,remote_book_id,title,added_at_epoch_second,added_at_nano,metadata_updated_at_epoch_second,metadata_updated_at_nano) VALUES ('remote:unrelated','remote','fixture.source','unrelated','Usable',0,0,0,0)")
                db.execSQL("UPDATE books SET title='Still usable' WHERE remote_book_id='unrelated'")
                db.query("SELECT status,plan_digest,normalized_plan_path FROM import_sessions WHERE id='pending'").use { cursor ->
                    assertTrue(cursor.moveToFirst())
                    assertEquals("PREPARED", cursor.getString(0))
                    assertEquals(digest, cursor.getString(1))
                    assertEquals(file.absolutePath, cursor.getString(2))
                }
            }
        } finally { file.delete(); context.deleteDatabase(name) }
    }

    @Test
    fun migration_17_to_20_preserves_unknown_ledger_and_pending_import_isolation() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val name = "durable-owner-room17-to20"
        val identity = BookIdentity.Remote("fixture.stage3", "retained")
        val invalid = BookIdentity.Remote(identity.sourceId, "invalid-offset")
        val plan = org.tsuyomi.shared.backup.ImportPlan(org.tsuyomi.shared.backup.ImportKind.TSUYOMI_TRANSFER, Instant.EPOCH,
            listOf(org.tsuyomi.shared.backup.TransferBook(identity, "Incoming", updatedAt = Instant.EPOCH)), emptyList(), null)
        val bytes = org.tsuyomi.shared.backup.ImportPlanCodec.encode(plan)
        val file = java.io.File(context.noBackupFilesDir, "import-plans/stage3-${java.util.UUID.randomUUID()}.json").apply {
            parentFile?.mkdirs(); writeBytes(bytes)
        }
        try {
            helper.createDatabase(name, 17).use { db ->
                db.execSQL("INSERT INTO books(identity_key,origin,source_id,remote_book_id,title,added_at_epoch_second,added_at_nano,metadata_updated_at_epoch_second,metadata_updated_at_nano) VALUES (?,'remote',?,?,'Existing',10,0,20,0)", arrayOf(identity.storageKey, identity.sourceId, identity.remoteBookId))
                db.execSQL("INSERT INTO library_entries(identity_key,source_id,remote_book_id,added_at_epoch_second,added_at_nano) VALUES (?,?,?,10,0)", arrayOf(identity.storageKey, identity.sourceId, identity.remoteBookId))
                db.execSQL("INSERT INTO reading_progress(identity_key,source_id,remote_book_id,content_id,block_id,character_offset,updated_at_epoch_second,updated_at_nano) VALUES (?,?,?,'chapter','p-3',7,30,0)", arrayOf(identity.storageKey, identity.sourceId, identity.remoteBookId))
                // Unrelated corrupt legacy row: an offset without a block never identifies readable text.
                db.execSQL("INSERT INTO books(identity_key,origin,source_id,remote_book_id,title,added_at_epoch_second,added_at_nano,metadata_updated_at_epoch_second,metadata_updated_at_nano) VALUES (?,'remote',?,?,'Invalid',10,0,20,0)", arrayOf(invalid.storageKey, invalid.sourceId, invalid.remoteBookId))
                db.execSQL("INSERT INTO reading_progress(identity_key,source_id,remote_book_id,content_id,character_offset,updated_at_epoch_second,updated_at_nano) VALUES (?,?,?,'chapter',7,30,0)", arrayOf(invalid.storageKey, invalid.sourceId, invalid.remoteBookId))
                db.execSQL("INSERT INTO remote_library_reconciliation(id,source_id,remote_book_id,package_digest,package_version,capability_set_fingerprint,registry_generation,state,created_at_epoch_second,updated_at_epoch_second,operation,account_id) VALUES ('unknown',?,?,'old-package','1','old-grant',4,'UNRESOLVED',10,20,'REMOVE','42')", arrayOf(identity.sourceId, identity.remoteBookId))
                db.execSQL("INSERT INTO import_sessions(id,kind,plan_digest,normalized_plan_path,status,source_created_at_epoch_second,started_at_epoch_second,preference_patch_json) VALUES ('pending','TSUYOMI_TRANSFER',?,?,'PREPARED',0,0,'{}')", arrayOf(org.tsuyomi.shared.backup.TransferCodec.digest(bytes), file.absolutePath))
            }
            helper.runMigrationsAndValidate(name, 20, true, MIGRATION_17_18, MIGRATION_18_19, MIGRATION_19_20).use { db ->
                db.query("SELECT title FROM books WHERE identity_key=?", arrayOf(identity.storageKey)).use { cursor -> assertTrue(cursor.moveToFirst()); assertEquals("Existing", cursor.getString(0)) }
                db.query("SELECT state,package_digest,account_id,durable_owner,revision FROM remote_library_reconciliation WHERE id='unknown'").use { cursor ->
                    assertTrue(cursor.moveToFirst()); assertEquals("UNRESOLVED", cursor.getString(0)); assertEquals("old-package", cursor.getString(1)); assertEquals("42", cursor.getString(2)); assertTrue(cursor.isNull(3)); assertEquals(0L, cursor.getLong(4))
                }
                db.query("SELECT COUNT(*) FROM import_isolation WHERE session_id='pending'").use { cursor -> assertTrue(cursor.moveToFirst()); assertEquals(3, cursor.getInt(0)) }
                assertTrue(runCatching { db.execSQL("UPDATE books SET title='Forbidden' WHERE identity_key=?", arrayOf(identity.storageKey)) }.isFailure)
                db.query("PRAGMA foreign_key_check").use { assertEquals(0, it.count) }
            }
            val expected = ReaderLocator(DocumentIdentity(identity, "chapter"), blockId = "p-3", characterOffset = 7,
                capturedAt = Instant.ofEpochSecond(30))
            runBlocking {
                val migrated = androidx.room.Room.databaseBuilder(context, TsuyomiDatabase::class.java, name).addMigrations(MIGRATION_20_21).build()
                try {
                    val library = RoomLibraryRepository(migrated)
                    assertNull(library.progress(invalid))
                    assertEquals(expected, library.progress(identity)?.locator)
                } finally { migrated.close() }
            }
        } finally { file.delete(); context.deleteDatabase(name) }
    }

    private fun migrationRows(db: androidx.sqlite.db.SupportSQLiteDatabase, table: String, columns: String): List<List<String?>> =
        db.query(if (columns == "*") "SELECT * FROM $table ORDER BY rowid" else "SELECT $columns FROM $table ORDER BY source_id,remote_book_id").use { cursor ->
            buildList {
                while (cursor.moveToNext()) add((0 until cursor.columnCount).map { column ->
                    when (cursor.getType(column)) {
                        android.database.Cursor.FIELD_TYPE_NULL -> null
                        android.database.Cursor.FIELD_TYPE_BLOB -> cursor.getBlob(column).joinToString("") { "%02x".format(it) }
                        else -> cursor.getString(column)
                    }
                })
            }
        }

    private companion object {
        const val DATABASE = "phase3-migration"
        const val READ_LATER_DATABASE = "phase4a-read-later-migration"
        const val LIBRARY_ORDER_DATABASE = "phase4a-library-order-migration"
        const val PHASE4B_DATABASE = "phase4b-remote-writeback-migration"
        const val REMOTE_MIRROR_DATABASE = "phase4b-remote-mirror-migration"
        const val LOCAL_COPY_RECEIPT_DATABASE = "phase4b-local-copy-receipt-migration"
        const val EXACT_CHAPTER_STATE_DATABASE = "phase4b-exact-chapter-state-migration"
        const val UPDATE_STATE_DATABASE = "phase4c-update-state"
        const val LOCAL_PIN_DATABASE = "local-pin-migration"
        const val BOOKMARK_DATABASE = "chapter-bookmark-migration"
        const val SEMANTIC_BOOKMARK_DATABASE = "semantic-bookmark-migration"
        const val READER_HISTORY_DATABASE = "reader-history-migration"
    }
}
