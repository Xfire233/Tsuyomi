/*
 * SPDX-FileCopyrightText: 2026 Tsuyomi Contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package org.tsuyomi.core.database

import android.database.sqlite.SQLiteConstraintException
import androidx.room.Room
import androidx.room.testing.MigrationTestHelper
import androidx.sqlite.db.SupportSQLiteDatabase
import androidx.sqlite.db.framework.FrameworkSQLiteOpenHelperFactory
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.tsuyomi.core.database.room.RemoteMirrorBindingEntity
import org.tsuyomi.core.database.room.RemoteMirrorItemEntity
import org.tsuyomi.core.database.room.RemoteMirrorTargetEntity

@RunWith(AndroidJUnit4::class)
class MirrorOwnershipInstrumentedTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()

    @get:Rule
    val helper = MigrationTestHelper(
        instrumentation,
        requireNotNull(TsuyomiDatabase::class.java.canonicalName),
        FrameworkSQLiteOpenHelperFactory(),
    )

    @Test fun v20MigratesOnlyProvenProjectionAndRetainsIndependentWritePointers() {
        val name = "mirror-owner-v21"
        helper.createDatabase(name, 20).use { db ->
            for (source in listOf("legacy", "actor", "agree", "conflict", "bad-display", "unknown",
                "ack-add", "ack-move", "ack-remove", "ack-overwritten", "ack-tied", "ack-partial")) {
                db.seedBook(source)
                db.execSQL("INSERT INTO remote_mirror_bindings VALUES (?, ?, 0, 8)", arrayOf(source, source))
                db.execSQL("INSERT INTO remote_mirror_items VALUES (?, 'book', 'folder', 8)", arrayOf(source))
                db.execSQL("INSERT INTO remote_mirror_targets VALUES (?, 'folder', 'Current', NULL, 'folder', 0, 8)", arrayOf(source))
            }
            db.seedBook("orphan")
            db.execSQL("INSERT INTO remote_mirror_items VALUES ('orphan', 'book', NULL, 3)")
            db.execSQL("INSERT INTO remote_mirror_targets VALUES ('legacy', 'retired', 'Prior account', NULL, 'folder', 1, 7)")
            for (source in listOf("legacy", "agree", "conflict", "ack-add", "ack-move", "ack-remove")) {
                db.seedMarker(source, "a", "legacy-alignment")
            }
            for (source in listOf("actor", "agree", "conflict", "bad-display", "ack-overwritten", "ack-tied", "ack-partial")) {
                val owner = if (source == "conflict") "b" else "a"
                db.seedObservation(source, "favorites", "{}")
                val complete = source == "ack-overwritten" || source == "ack-tied"
                db.seedObservation(source, "favorites-actor", """{"durableOwner":"$owner","membershipComplete":$complete}""")
                if (source == "bad-display") db.seedObservation(source, "favorites-display", "browser", stamp = 7_000)
            }
            db.seedObservation("actor", "history", "owned-history", stamp = 4_000)
            db.seedObservation("agree", "history", "different-account", account = "other")
            db.seedObservation("unknown", "history", "unknown-history")
            db.seedObservation("actor", "favorite-target:a:book", "confirmed-add")
            db.seedObservation("legacy", "favorite-target:b:book", "ack-other-owner")
            db.seedObservation("legacy", "favorite-target:c:book", "native-cookie", stamp = 9_999, account = null)
            db.seedObservation("legacy", "favorite-target:c:wrong-book", "native-cookie", stamp = 9_999, account = null)
            db.seedObservation("legacy", "favorite-target:d:book", "native-account", stamp = 9_200)
            db.seedObservation("legacy", "favorite-target:e:book", "native-account-missing-uid", stamp = 9_200, account = null)
            db.seedConfirmation("legacy", "b", "ack-other-owner", "REMOVE", 9)
            db.seedConfirmation("legacy", "c", "native-cookie", "ADD", 9, "credential-bound", credential = "c".repeat(64))
            db.seedConfirmation("legacy", "d", "native-account", "REMOVE", 9, "stable-site-account", account = "account")
            db.seedConfirmation("legacy", "e", "native-account-missing-uid", "REMOVE", 9, "stable-site-account")
            db.seedConfirmation("ack-add", "a", "old-ack-add", "ADD", 9)
            db.seedObservation("ack-add", "favorite-target:a:book", "old-ack-add", stamp = 9_000)
            db.execSQL("UPDATE remote_mirror_items SET updated_at_epoch_second = 9 WHERE source_id = 'ack-add'")
            db.seedConfirmation("ack-move", "a", "old-ack-move", "MOVE", 9)
            db.execSQL("UPDATE remote_mirror_items SET target_id = 'destination', updated_at_epoch_second = 9 WHERE source_id = 'ack-move'")
            db.seedConfirmation("ack-remove", null, "old-ack-remove", "REMOVE", 9)
            db.execSQL("DELETE FROM remote_mirror_items WHERE source_id = 'ack-remove'")
            db.seedConfirmation("ack-overwritten", "a", "older-ack", "ADD", 7)
            db.seedConfirmation("ack-tied", "a", "tied-ack", "ADD", 8)
            db.seedConfirmation("ack-partial", "a", "older-ack-still-uncertain", "REMOVE", 7)
            db.seedObservation("ack-partial", "history", "independently-attributed-history")
            db.execSQL("INSERT INTO update_sessions VALUES ('v20-scan','manual','RUNNING',1,0,0,0,NULL,999999,'v20-lease',0,8,NULL)")
            db.execSQL("INSERT INTO update_session_items VALUES ('v20-scan','actor','book','Old title','PENDING',NULL,NULL)")
            db.execSQL("INSERT INTO update_baselines VALUES ('actor','book','old-anchor','[]',NULL,8)")
            db.execSQL("INSERT INTO unresolved_updates VALUES ('actor','book','Old title','old-anchor','[]','[\"chapter\"]',NULL,8,4)")
            db.execSQL("INSERT INTO update_ignore_undos VALUES ('v20-token','actor','book','Old title','old-anchor','[]','[\"chapter\"]',NULL,8,4,999999)")
            db.execSQL("INSERT INTO update_policy VALUES ('default','DAILY',1,0,1)")
            db.execSQL("INSERT INTO update_book_exclusions VALUES ('legacy','book')")
            db.execSQL("INSERT INTO update_source_exclusions VALUES ('unknown')")
        }
        helper.runMigrationsAndValidate(name, 21, true, MIGRATION_20_21).use { db ->
            val unknown = LEGACY_UNOWNED_MIRROR_OWNER
            assertEquals(listOf("ack-overwritten", "actor", "agree", "legacy"), db.texts(
                "SELECT source_id FROM remote_mirror_bindings WHERE durable_owner = 'a' ORDER BY source_id",
            ))
            assertEquals(listOf("legacy-alignment", null), db.texts(
                "SELECT mirror_alignment FROM remote_mirror_bindings WHERE durable_owner = 'a' AND source_id IN ('actor','agree') ORDER BY source_id DESC",
            ))
            assertEquals(12, db.count("remote_mirror_items"))
            assertEquals(0, db.count("remote_mirror_items WHERE first_observed_at_epoch_second IS NOT NULL"))
            assertEquals(listOf("ack-add", "ack-move", "ack-partial", "ack-tied", "bad-display", "conflict", "orphan", "unknown"), db.texts(
                "SELECT source_id FROM remote_mirror_items WHERE durable_owner = '$unknown' ORDER BY source_id",
            ))
            assertEquals(listOf(unknown), db.texts("SELECT durable_owner FROM remote_mirror_bindings WHERE source_id = 'ack-remove'"))
            assertEquals(listOf(unknown), db.texts("SELECT durable_owner FROM remote_mirror_targets WHERE source_id = 'ack-move'"))
            assertEquals(listOf("destination"), db.texts(
                "SELECT target_id FROM remote_mirror_items WHERE source_id = 'ack-move' AND durable_owner = '$unknown'",
            ))
            assertEquals(listOf(unknown), db.texts("SELECT durable_owner FROM protected_source_observations WHERE source_id = 'ack-partial' AND kind = 'favorites-actor'"))
            assertEquals(listOf(unknown), db.texts("SELECT durable_owner FROM remote_mirror_targets WHERE target_id = 'retired'"))
            assertEquals(listOf("a", "a", unknown, unknown), db.texts(
                "SELECT durable_owner FROM protected_source_observations WHERE kind = 'history' ORDER BY source_id",
            ))
            assertTrue(db.texts(
                "SELECT DISTINCT durable_owner FROM protected_source_observations WHERE kind = 'legacy-mirror-owner'",
            ).isEmpty())
            assertEquals(listOf(unknown), db.texts(
                "SELECT durable_owner FROM protected_source_observations WHERE source_id = 'actor' AND kind = 'favorite-target:a:book'",
            ))
            assertEquals(listOf(unknown, "c", unknown, "d", unknown), db.texts(
                "SELECT durable_owner FROM protected_source_observations WHERE source_id = 'legacy' AND kind LIKE 'favorite-target:%' ORDER BY kind",
            ))
            assertEquals(listOf(unknown), db.texts("SELECT durable_owner FROM protected_source_observations WHERE source_id = 'ack-add' AND kind = 'favorite-target:a:book'"))
            assertEquals(listOf("CONFIRMED:4"), db.texts("SELECT state || ':' || revision FROM remote_library_reconciliation WHERE id = 'old-ack-add'"))
            assertEquals(listOf("LEGACY_UNOWNED"), db.texts(
                "SELECT state FROM update_sessions WHERE lease_expires_at_millis IS NULL AND lease_owner_token IS NULL",
            ))
            assertEquals(listOf("LEGACY_UNOWNED:Old title"), db.texts(
                "SELECT result_scope || ':' || captured_title FROM update_session_items WHERE local_pin = 0 AND mirror_owner IS NULL AND read_generation IS NULL",
            ))
            assertEquals(listOf("LEGACY_UNOWNED:old-anchor"), db.texts("SELECT result_scope || ':' || anchor FROM update_baselines"))
            assertEquals(listOf("LEGACY_UNOWNED:[\"chapter\"]"), db.texts("SELECT result_scope || ':' || new_chapter_ids_json FROM unresolved_updates"))
            assertEquals(listOf("LEGACY_UNOWNED:v20-token"), db.texts("SELECT result_scope || ':' || token_id FROM update_ignore_undos"))
            assertEquals(listOf("DAILY:1:0:1:1"), db.texts(
                "SELECT cadence || ':' || unmetered_only || ':' || requires_charging || ':' || battery_not_low || ':' || include_remote_favorites FROM update_policy",
            ))
            assertEquals(listOf("legacy:book"), db.texts("SELECT source_id || ':' || remote_book_id FROM update_book_exclusions"))
            assertEquals(listOf("unknown"), db.texts("SELECT source_id FROM update_source_exclusions"))
            assertTrue(db.texts("PRAGMA foreign_key_check").isEmpty())
        }
    }

    @Test fun sameSourceOwnersShareOnlyTheCatalogueAndQuarantineIsNotAnActiveScope() = runBlocking {
        val database = Room.inMemoryDatabaseBuilder(instrumentation.targetContext, TsuyomiDatabase::class.java).build()
        try {
            val dao = database.libraryDao()
            val source = "source"
            val raw = database.openHelper.writableDatabase
            raw.seedBook(source)
            val a = RemoteMirrorBindingEntity(source, "a", "Source", false, 10, "era-a")
            val b = a.copy(durableOwner = "b", mirrorAlignment = "era-b")
            val target = RemoteMirrorTargetEntity(source, "a", "folder", "Folder A", null, "folder", false, 10)
            val member = RemoteMirrorItemEntity(source, "a", "book", "folder", 10, null)
            dao.upsertRemoteMirrorBinding(a)
            assertTrue(runCatching { dao.upsertRemoteMirrorTargets(listOf(target.copy(durableOwner = "b"))) }
                .exceptionOrNull() is SQLiteConstraintException)
            assertTrue(runCatching { dao.upsertRemoteMirrorItems(listOf(member.copy(durableOwner = "b"))) }
                .exceptionOrNull() is SQLiteConstraintException)
            dao.upsertRemoteMirrorBinding(b)
            dao.upsertRemoteMirrorTargets(listOf(target, target.copy(durableOwner = "b")))
            dao.upsertRemoteMirrorItems(listOf(member, member.copy(durableOwner = "b", firstObservedAtEpochSecond = 12)))
            dao.upsertRemoteMirrorBinding(a.copy(displayName = "Renamed manifest source"))
            dao.freezeRemoteMirrorTargets(source, "a")
            assertTrue(dao.remoteMirrorTargets(source, "a").single().frozen)
            assertFalse(dao.remoteMirrorTargets(source, "b").single().frozen)
            assertEquals(1, dao.remoteMirrorTargetCount(source, "a", "folder"))
            dao.updateRemoteMirrorBookTarget(source, "a", "book", "not-yet-observed-folder", 13)
            assertNull(dao.remoteMirrorBooks(source, "a").single().firstObservedAtEpochSecond)
            assertEquals(12L, dao.remoteMirrorBooks(source, "b").single().firstObservedAtEpochSecond)
            dao.deleteRemoteMirrorBinding(source, "a")
            assertFalse(dao.remoteMirrorContains(source, "a", "book"))
            assertTrue(dao.remoteMirrorTargets(source, "a").isEmpty())
            assertTrue(dao.remoteMirrorContains(source, "b", "book"))
            assertEquals(1, raw.count("books"))

            val authority = ProtectedSourceAuthority(source, "a".repeat(64), "grant", "b".repeat(64), "revision", 0, "a")
            val kind = "favorite-target:with_%:book"
            val sameSourceOtherKind = "favorite-target:with-xyz:book"
            val row = authority.observation(kind, "write-pointer", 15_000)
            dao.upsertProtectedObservation(row)
            dao.upsertProtectedObservation(row.copy(durableOwner = "b"))
            dao.upsertProtectedObservation(row.copy(kind = sameSourceOtherKind))
            dao.deleteProtectedObservationPrefix(source, "a", "favorite-target:with_%:")
            assertNull(dao.protectedObservation(source, "a", kind))
            assertEquals(row.normalizedJson, dao.protectedObservation(source, "a", sameSourceOtherKind)?.normalizedJson)
            assertEquals(row.normalizedJson, dao.protectedObservation(source, "b", kind)?.normalizedJson)

            for (owner in listOf(LEGACY_UNOWNED_MIRROR_OWNER, "$LEGACY_UNOWNED_MIRROR_OWNER:quarantine")) {
                dao.upsertRemoteMirrorBinding(a.copy(durableOwner = owner))
                dao.upsertRemoteMirrorItems(listOf(member.copy(durableOwner = owner)))
                dao.upsertProtectedObservation(row.copy(durableOwner = owner))
                assertNull(dao.remoteMirrorBinding(source, owner))
                assertTrue(dao.remoteMirrorBooks(source, owner).isEmpty())
                assertFalse(dao.remoteMirrorContains(source, owner, "book"))
                assertTrue(dao.protectedObservationsWithPrefix(source, owner, "").isEmpty())
                dao.deleteProtectedObservations(source, owner)
                dao.deleteRemoteMirrorBinding(source, owner)
            }
            dao.upsertRemoteMirrorBinding(a.copy(sourceId = "unknown-source", durableOwner = LEGACY_UNOWNED_MIRROR_OWNER))
            assertEquals(listOf(source), dao.remoteMirrorSourceRoots().map { it.sourceId })
            assertEquals(3, raw.count("remote_mirror_items"))
            assertEquals(4, raw.count("protected_source_observations"))
        } finally {
            database.close()
        }
    }

    private fun SupportSQLiteDatabase.seedBook(source: String) = execSQL("""
        INSERT INTO books(identity_key, origin, source_id, remote_book_id, title, added_at_epoch_second,
            added_at_nano, metadata_updated_at_epoch_second, metadata_updated_at_nano)
        VALUES (?, 'remote', ?, 'book', 'Shared catalogue', 1, 0, 1, 0)
    """, arrayOf("remote:$source:book", source))

    private fun SupportSQLiteDatabase.seedMarker(source: String, owner: String, alignment: String) = execSQL(
        "INSERT INTO protected_source_observations VALUES (?, 'legacy-mirror-owner', '', '', '', ?, 0, NULL, ?, 8000)",
        arrayOf(source, alignment, owner),
    )

    private fun SupportSQLiteDatabase.seedObservation(
        source: String, kind: String, payload: String, stamp: Long = 8_000, account: String? = "account",
    ) = execSQL(
        "INSERT INTO protected_source_observations VALUES (?, ?, ?, 'grant', ?, 'revision', 3, ?, ?, ?)",
        arrayOf<Any?>(source, kind, "a".repeat(64), "b".repeat(64), account, payload, stamp),
    )

    private fun SupportSQLiteDatabase.seedConfirmation(
        source: String, owner: String?, id: String, operation: String, updatedAt: Long,
        mode: String? = null, account: String? = null, credential: String = "b".repeat(64),
    ) = execSQL("""
        INSERT INTO remote_library_reconciliation (
            id, source_id, remote_book_id, package_digest, package_version, capability_set_fingerprint,
            registry_generation, state, created_at_epoch_second, updated_at_epoch_second, operation, durable_owner,
            revision, credential_authority, credential_storage_revision, account_id, write_identity_mode, captured_owner_generation
        ) VALUES (?, ?, 'book', ?, '1', 'grant', 3, 'CONFIRMED', 1, ?, ?, ?, 4, ?, ?, ?, ?, ?)
    """, arrayOf<Any?>(id, source, "a".repeat(64), updatedAt, operation, owner, credential.takeIf { mode != null },
        mode?.let { "revision" }, account, mode, mode?.let { 3 }))

    private fun SupportSQLiteDatabase.texts(sql: String): List<String?> = query(sql).use { rows ->
        buildList { while (rows.moveToNext()) add(rows.getString(0)) }
    }

    private fun SupportSQLiteDatabase.count(from: String): Int = query("SELECT COUNT(*) FROM $from").use {
        check(it.moveToFirst())
        it.getInt(0)
    }
}
