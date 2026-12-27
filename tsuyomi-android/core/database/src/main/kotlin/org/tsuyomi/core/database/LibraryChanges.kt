/*
 * SPDX-FileCopyrightText: 2026 Tsuyomi Contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package org.tsuyomi.core.database

import androidx.room.withTransaction
import androidx.sqlite.db.SupportSQLiteDatabase
import java.time.Instant
import java.util.WeakHashMap
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.withContext
import org.tsuyomi.shared.librarydomain.LibraryEntry
import org.tsuyomi.shared.librarydomain.UpdateResultScope
import org.tsuyomi.shared.smartshelf.SmartRuleCodec

private val identityTables = setOf("reading_progress", "reader_history")
internal val projectionTables = identityTables + setOf(
    "books", "library_entries", "local_book_tags", "source_availability",
    "collections", "manual_collection_memberships", "smart_rules", "unresolved_updates", "source_remote_policy",
    "remote_mirror_bindings", "remote_mirror_targets", "remote_mirror_items", "remote_library_reconciliation",
    "protected_source_observations",
)
private const val ChangeLogTable = "shelf_changed_log"
private const val ChangeLogActiveTable = "shelf_changed_active"
private const val ChangeLogTriggerPrefix = "shelf_changed_log_trg"

private class ChangeLogConnectionState {
    var installed = false
    val cursors = HashSet<AtomicLong>()
}

private val changeLogStates = WeakHashMap<SupportSQLiteDatabase, ChangeLogConnectionState>()

private fun connectionStateFor(db: SupportSQLiteDatabase): ChangeLogConnectionState =
    synchronized(changeLogStates) { changeLogStates.getOrPut(db) { ChangeLogConnectionState() } }

private val cachedTriggerSql: List<String> by lazy {
    buildList(projectionTables.size * 3) {
        for (source in projectionTables) {
            for (op in listOf("INSERT", "UPDATE", "DELETE")) {
                val name = "${ChangeLogTriggerPrefix}_${source}_${op.lowercase()}"
                val body = when {
                    source in identityTables -> when (op) {
                        "INSERT" -> "INSERT INTO $ChangeLogTable(scope, key) VALUES ('$source', NEW.identity_key);"
                        "DELETE" -> "INSERT INTO $ChangeLogTable(scope, key) VALUES ('$source', OLD.identity_key);"
                        else -> "INSERT INTO $ChangeLogTable(scope, key) VALUES ('$source', NEW.identity_key);" +
                            " INSERT INTO $ChangeLogTable(scope, key) SELECT '$source', OLD.identity_key WHERE OLD.identity_key IS NOT NEW.identity_key;"
                    }
                    source == "books" && op == "DELETE" ->
                        "INSERT INTO $ChangeLogTable(scope, key) VALUES ('books', NULL), ('library_entries', NULL), " +
                            "('manual_collection_memberships', NULL), ('local_book_tags', NULL), " +
                            "('reading_progress', OLD.identity_key), ('reader_history', OLD.identity_key);"
                    source == "library_entries" && op == "DELETE" ->
                        "INSERT INTO $ChangeLogTable(scope, key) VALUES ('library_entries', NULL), ('manual_collection_memberships', NULL);"
                    source == "collections" && op == "DELETE" ->
                        "INSERT INTO $ChangeLogTable(scope, key) VALUES ('collections', NULL), ('manual_collection_memberships', NULL), ('smart_rules', NULL);"
                    else -> "INSERT INTO $ChangeLogTable(scope, key) VALUES ('$source', NULL);"
                }
                add("CREATE TEMP TRIGGER IF NOT EXISTS $name AFTER $op ON $source WHEN EXISTS (SELECT 1 FROM $ChangeLogActiveTable) BEGIN $body END")
            }
        }
    }
}

/**
 * Room delivers table wakeups asynchronously. Record committed scopes and identity keys inside
 * SQLite's own transaction via connection-scoped TEMP triggers so rollbacks, cascades, and raw writes
 * stay exact without manual per-writer invalidation calls or per-navigation trigger DDL churn.
 */
class LibraryChanges internal constructor(private val database: TsuyomiDatabase) {
    private val cursorSeq = AtomicLong(0L)
    private var connectionState: ChangeLogConnectionState? = null

    internal suspend fun observe(block: suspend (LibraryChanges) -> Unit) {
        var registeredDb: SupportSQLiteDatabase? = null
        var registeredState: ChangeLogConnectionState? = null
        try {
            database.withTransaction {
                val db = database.openHelper.writableDatabase
                val state = connectionStateFor(db)
                val needInstall = synchronized(state) { !state.installed }
                if (needInstall) {
                    db.execSQL("CREATE TEMP TABLE IF NOT EXISTS $ChangeLogTable (seq INTEGER PRIMARY KEY AUTOINCREMENT, scope TEXT NOT NULL, key TEXT)")
                    db.execSQL("CREATE TEMP TABLE IF NOT EXISTS $ChangeLogActiveTable (id INTEGER PRIMARY KEY)")
                    for (sql in cachedTriggerSql) db.execSQL(sql)
                }
                val startSeq = db.query("SELECT COALESCE(MAX(seq), 0) FROM $ChangeLogTable").use { cursor ->
                    if (cursor.moveToFirst()) cursor.getLong(0) else 0L
                }
                cursorSeq.set(startSeq)
                registeredDb = db
                registeredState = state
                synchronized(state) {
                    state.installed = true
                    state.cursors.add(cursorSeq)
                }
                connectionState = state
                db.execSQL("INSERT OR IGNORE INTO $ChangeLogActiveTable(id) VALUES (1)")
            }
            block(this)
        } finally {
            withContext(NonCancellable) {
                val state = registeredState
                val db = registeredDb
                if (state != null) {
                    synchronized(state) {
                        state.cursors.remove(cursorSeq)
                    }
                    if (database.isOpen && db != null) {
                        runCatching {
                            database.withTransaction {
                                val (installed, pruneLimit) = synchronized(state) {
                                    state.installed to (if (state.cursors.isEmpty()) null else state.cursors.minOf { it.get() })
                                }
                                if (!installed) return@withTransaction
                                if (pruneLimit == null) {
                                    db.execSQL("DELETE FROM $ChangeLogActiveTable")
                                    val hasRows = db.query("SELECT 1 FROM $ChangeLogTable LIMIT 1").use { it.moveToFirst() }
                                    if (hasRows) db.execSQL("DELETE FROM $ChangeLogTable")
                                } else if (pruneLimit > 0L) {
                                    val hasPrunable = db.query(
                                        "SELECT 1 FROM $ChangeLogTable WHERE seq <= ? LIMIT 1",
                                        arrayOf<Any>(pruneLimit),
                                    ).use { it.moveToFirst() }
                                    if (hasPrunable) db.execSQL("DELETE FROM $ChangeLogTable WHERE seq <= ?", arrayOf<Any>(pruneLimit))
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    suspend fun take(): Pair<Set<String>, Set<String>> = database.withTransaction {
        val db = database.openHelper.writableDatabase
        val since = cursorSeq.get()
        var maxSeq = since
        val scopes = HashSet<String>()
        val keys = HashSet<String>()
        db.query("SELECT seq, scope, key FROM $ChangeLogTable WHERE seq > ? ORDER BY seq ASC", arrayOf<Any>(since)).use { cursor ->
            while (cursor.moveToNext()) {
                val seq = cursor.getLong(0)
                if (seq > maxSeq) maxSeq = seq
                scopes += cursor.getString(1)
                if (!cursor.isNull(2)) {
                    cursor.getString(2).takeIf { it.isNotEmpty() }?.let(keys::add)
                }
            }
        }
        if (maxSeq > since) {
            cursorSeq.set(maxSeq)
            val pruneLimit = connectionState?.let { state ->
                synchronized(state) {
                    if (state.cursors.isEmpty()) null else state.cursors.minOf { it.get() }
                }
            }
            if (pruneLimit != null && pruneLimit > 0L) {
                db.execSQL("DELETE FROM $ChangeLogTable WHERE seq <= ?", arrayOf<Any>(pruneLimit))
            }
        }
        scopes to keys
    }

    suspend fun unchanged(): Boolean = database.withTransaction {
        database.openHelper.writableDatabase.query(
            "SELECT 1 FROM $ChangeLogTable WHERE seq > ? LIMIT 1",
            arrayOf<Any>(cursorSeq.get()),
        ).use { cursor ->
            !cursor.moveToFirst()
        }
    }
}

suspend fun RoomLibraryRepository.withLibraryChanges(block: suspend (LibraryChanges) -> Unit) =
    LibraryChanges(database).observe(block)

/** Hydrate only changed cards. An affected smart rule can change membership/order, not just the badge. */
suspend fun RoomLibraryRepository.refreshReaderCards(
    previous: List<LibraryEntry>, keys: Set<String>, history: Boolean, smartId: String?, now: Instant,
    scopes: Map<String, UpdateResultScope>, owners: Map<String, String>,
    onExcludedSource: (String) -> Unit,
): List<LibraryEntry> = database.withTransaction {
    val dao = database.libraryDao()
    val catalog = RoomLibraryCatalogStore(database, dao)
    if (smartId != null) {
        val rule = SmartRuleCodec.decode(requireNotNull(dao.smartRule(smartId)).astJson).getOrThrow()
        val db = database.openHelper.writableDatabase
        val context = currentCoroutineContext()
        val ordered = db.withSmartShelfTempTables(owners, scopes, context) {
            db.libraryMatches(SmartShelfQueryCompiler.compile(rule, now), context, onExcludedSource)
        }
        val prior = previous.associateBy { it.book.identity.storageKey }
        val fresh = catalog.entriesFor(ordered.filter { it.key in keys || it.key !in prior }).associateBy { it.book.identity.storageKey }
        return@withTransaction ordered.mapNotNull { match ->
            val entry = fresh[match.key] ?: prior[match.key] ?: return@mapNotNull null
            if (entry.smartUpdateMatch == match.updateMatch) entry
            else entry.copy(smartUpdateMatch = match.updateMatch)
        }
    }
    if (history) {
        val visits = keys.chunked(128).flatMap { dao.changedVisits(it) }.associateBy { it.identityKey }
        val changed = catalog.entriesFor(keys.map { key ->
            val visit = visits[key]?.let { Instant.ofEpochSecond(it.lastVisitedAtEpochSecond, it.lastVisitedAtNano.toLong()) }
            LibraryMatch(key, history = true, visitedAt = visit)
        })
        return@withTransaction (previous.filterNot { it.book.identity.storageKey in keys } + changed)
            .sortedWith(compareByDescending<LibraryEntry> { it.readerVisitedAt }.thenBy { it.book.identity.storageKey })
    }
    val visible = previous.filter { it.book.identity.storageKey in keys }
    if (visible.isEmpty()) return@withTransaction previous
    val positions = visible.map { it.book.identity.storageKey }.chunked(128).flatMap { dao.progressRows(it) }.associateBy { it.identityKey }
    previous.map { entry ->
        val id = entry.book.identity
        if (id.storageKey !in keys) entry else entry.copy(progress = positions[id.storageKey]?.toDomainOrNull(id))
    }
}
