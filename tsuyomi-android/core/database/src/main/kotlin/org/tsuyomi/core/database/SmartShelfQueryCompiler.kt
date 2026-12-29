/*
 * SPDX-FileCopyrightText: 2026 Tsuyomi Contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package org.tsuyomi.core.database

import androidx.sqlite.db.SimpleSQLiteQuery
import androidx.sqlite.db.SupportSQLiteDatabase
import androidx.sqlite.db.SupportSQLiteQuery
import java.text.Normalizer
import java.time.Instant
import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.serialization.json.JsonPrimitive
import org.tsuyomi.shared.librarydomain.UpdateResultScope
import org.tsuyomi.shared.smartshelf.MatchMode
import org.tsuyomi.shared.smartshelf.ProgressState
import org.tsuyomi.shared.smartshelf.SmartPredicate
import org.tsuyomi.shared.smartshelf.SmartRule
import org.tsuyomi.shared.smartshelf.SmartRuleNode

internal fun SupportSQLiteDatabase.libraryMatches(
    selection: SupportSQLiteQuery, context: CoroutineContext, onExcludedSource: ((String) -> Unit)? = null,
): List<LibraryMatch> =
    query(selection).use { cursor ->
        buildList {
            while (cursor.moveToNext()) {
                context.ensureActive()
                // A negated match withheld only by an admitted update is not a card.
                if (cursor.isNull(0)) {
                    onExcludedSource?.invoke(cursor.getString(4))
                    continue
                }
                add(LibraryMatch(cursor.getString(0), cursor.getInt(1) != 0,
                    if (cursor.isNull(2)) null else cursor.getLong(2), updateMatch = if (cursor.isNull(3)) null else cursor.getInt(3) != 0))
            }
            context.ensureActive()
        }
    }

internal object SmartShelfQueryCompiler {
    const val UPDATE_SCOPES_TABLE = "smart_shelf_update_scopes"
    const val ACTIVE_OWNERS_TABLE = "smart_shelf_active_owners"

    // One owner per source and one member per (source, owner, book). The pin branch wins
    // overlaps, but a retained non-pin never suppresses a readable mirror sighting.
    private const val MIRROR_KEYS = """
        SELECT b.identity_key, 1 AS in_mirror, i.first_observed_at_epoch_second AS observed
        FROM temp.$ACTIVE_OWNERS_TABLE ao
        CROSS JOIN remote_mirror_bindings r ON r.source_id = ao.source_id AND r.durable_owner = ao.durable_owner
        CROSS JOIN remote_mirror_items i ON i.source_id = r.source_id AND i.durable_owner = r.durable_owner
        CROSS JOIN books b ON b.source_id = i.source_id AND b.remote_book_id = i.remote_book_id
        WHERE r.frozen = 0 AND b.origin = 'remote'
    """
    private const val ELIGIBLE = """
        FROM (
            SELECT identity_key, 0 AS in_mirror, NULL AS observed FROM library_entries WHERE local_pin = 1
            UNION ALL
            $MIRROR_KEYS AND NOT EXISTS (
                SELECT 1 FROM library_entries pin WHERE pin.identity_key = b.identity_key AND pin.local_pin = 1
            )
        ) eligible
        CROSS JOIN books b ON b.identity_key = eligible.identity_key
        LEFT JOIN library_entries le ON le.identity_key = b.identity_key
    """
    private const val ADDED = "COALESCE(le.added_at_epoch_second, eligible.observed)"
    private const val METADATA = "b.metadata_updated_at_epoch_second"
    private const val LAST_READ = "p.updated_at_epoch_second"
    private const val ENTRY_COLUMNS = "b.identity_key, eligible.in_mirror, eligible.observed"
    private const val ENTRY_ORDER = "ORDER BY b.title COLLATE NOCASE, b.identity_key"

    val activeMirrorQuery = SimpleSQLiteQuery("SELECT *, NULL FROM ($MIRROR_KEYS $ENTRY_ORDER)")

    enum class Projection(val columns: String, val suffix: String) {
        ENTRIES("$ENTRY_COLUMNS, NULL", ENTRY_ORDER),
        COUNT("COUNT(*)", ""),
        COUNT_BY_SOURCE("COUNT(*), CASE WHEN eligible.in_mirror = 1 THEN b.source_id END AS mirror_source, 1, 0", "GROUP BY mirror_source"),
    }

    fun compile(rule: SmartRule, now: Instant, projection: Projection = Projection.ENTRIES): SupportSQLiteQuery {
        requireWithinArgumentLimit(rule)
        val arguments = ArrayList<Any>(32)
        val scoped = rule.root.usesUpdates()
        val predicate = compileNode(rule.root, arguments, now.epochSecond, scoped)
        if (scoped) return updateQuery(predicate, projection, arguments)
        check(arguments.size <= LIBRARY_BIND_LIMIT)
        return SimpleSQLiteQuery(
            """
            SELECT ${projection.columns}
            $ELIGIBLE
            LEFT JOIN source_availability sa ON sa.source_id = b.source_id
            WHERE $predicate
            ${projection.suffix}
            """.trimIndent(),
            arguments.toTypedArray(),
        )
    }

    fun requireWithinArgumentLimit(rule: SmartRule) {
        require(sqlArgumentCost(rule.root) <= LIBRARY_BIND_LIMIT) { "smart rule exceeds SQL argument limit" }
    }

    /** An inclusive day predicate can next change one second after its oldest still-matching date ages out. */
    fun expiryQueries(rules: Collection<SmartRule>, now: Instant): List<SupportSQLiteQuery> {
        val windows = linkedSetOf<Pair<String, Long>>()
        fun collect(node: SmartRuleNode) {
            when (node) {
                is SmartRuleNode.All -> node.children.forEach(::collect)
                is SmartRuleNode.Any -> node.children.forEach(::collect)
                is SmartRuleNode.Not -> collect(node.child)
                is SmartRuleNode.Predicate -> when (val p = node.value) {
                    is SmartPredicate.AddedWithinDays -> windows += ADDED to p.days
                    is SmartPredicate.LastReadWithinDays -> windows += LAST_READ to p.days
                    is SmartPredicate.MetadataUpdatedWithinDays -> windows += METADATA to p.days
                    else -> Unit
                }
            }
        }
        for (rule in rules) collect(rule.root)
        return windows.chunked(LIBRARY_BIND_LIMIT / 2).map { batch ->
            val args = ArrayList<Any>(batch.size * 2)
            val columns = batch.joinToString { (date, days) ->
                val duration = days * 86_400L
                args += now.epochSecond - duration
                args += duration + 1
                "MIN(CASE WHEN $date >= ? THEN $date END) + ?"
            }
            val progress = if (batch.any { it.first == LAST_READ })
                "LEFT JOIN reading_progress p ON p.identity_key = b.identity_key" else ""
            SimpleSQLiteQuery("SELECT $columns $ELIGIBLE $progress", args.toTypedArray())
        }
    }

    private fun sqlArgumentCost(node: SmartRuleNode): Int = when (node) {
        is SmartRuleNode.All -> node.children.sumOf(::sqlArgumentCost)
        is SmartRuleNode.Any -> node.children.sumOf(::sqlArgumentCost)
        is SmartRuleNode.Not -> sqlArgumentCost(node.child)
        is SmartRuleNode.Predicate -> when (val predicate = node.value) {
            is SmartPredicate.SourceIn -> predicate.sourceIds.size
            is SmartPredicate.InManualCollection -> predicate.collectionIds.size
            is SmartPredicate.TagContains -> predicate.tags.size * 2
            is SmartPredicate.FacetIn -> 1 + predicate.facetIds.size
            is SmartPredicate.TitleContains -> predicate.terms.size
            is SmartPredicate.AuthorContains -> predicate.terms.size
            is SmartPredicate.StatusIn -> predicate.statuses.size
            is SmartPredicate.RatingBetween -> (if (predicate.minimum != null) 1 else 0) + (if (predicate.maximum != null) 1 else 0)
            is SmartPredicate.AddedWithinDays, is SmartPredicate.LastReadWithinDays, is SmartPredicate.MetadataUpdatedWithinDays -> 1
            is SmartPredicate.ProgressIn, SmartPredicate.HasUnresolvedUpdate, SmartPredicate.IsDormantSource -> 0
        }
    }

    private fun SmartRuleNode.usesUpdates(): Boolean = when (this) {
        is SmartRuleNode.All -> children.any { it.usesUpdates() }
        is SmartRuleNode.Any -> children.any { it.usesUpdates() }
        is SmartRuleNode.Not -> child.usesUpdates()
        is SmartRuleNode.Predicate -> value == SmartPredicate.HasUnresolvedUpdate
    }

    // Evaluate the same rule for update=false (bit 0) and true (bit 1). All occurrences
    // refer to the same book, so even U OR NOT U is independent. Bind each atom once.
    private fun compileNode(node: SmartRuleNode, arguments: MutableList<Any>, now: Long, scoped: Boolean): String {
        fun child(n: SmartRuleNode) = compileNode(n, arguments, now, scoped)
        return when (node) {
            is SmartRuleNode.All -> balanced(node.children, if (scoped) "&" else "AND", ::child)
            is SmartRuleNode.Any -> balanced(node.children, if (scoped) "|" else "OR", ::child)
            is SmartRuleNode.Not -> if (scoped) "(3 - ${child(node.child)})" else "(NOT ${child(node.child)})"
            is SmartRuleNode.Predicate -> {
                val atom = compilePredicate(node.value, arguments, now)
                if (scoped && node.value != SmartPredicate.HasUnresolvedUpdate) "(CASE WHEN $atom THEN 3 ELSE 0 END)" else atom
            }
        }
    }

    private fun updateQuery(mask: String, projection: Projection, arguments: List<Any>): SupportSQLiteQuery {
        val rows = """
            SELECT $ENTRY_COLUMNS, b.title, b.source_id, $mask AS truth,
                EXISTS (
                    SELECT 1 FROM unresolved_updates u
                    JOIN temp.$UPDATE_SCOPES_TABLE scope
                      ON scope.source_id = u.source_id AND scope.result_scope = u.result_scope
                    WHERE b.origin = 'remote' AND u.source_id = b.source_id AND u.remote_book_id = b.remote_book_id
                ) AS updated
            $ELIGIBLE
            LEFT JOIN source_availability sa ON sa.source_id = b.source_id
        """.trimIndent()
        val matches = "(truth & (1 << updated)) != 0"
        val sql = when (projection) {
            Projection.ENTRIES -> """
                SELECT CASE WHEN $matches THEN identity_key END, in_mirror, observed,
                       CASE WHEN truth IN (1, 2) THEN updated END, source_id
                FROM ($rows) WHERE $matches OR (in_mirror = 0 AND updated AND truth = 1)
                ORDER BY title COLLATE NOCASE, identity_key
            """
            Projection.COUNT -> "SELECT COUNT(*) FROM ($rows) WHERE $matches"
            // Retirement removes mirror-only rows, but only clears the update bit for pins.
            // Include nonmatches: NOT U can gain a pin even when the current count is zero.
            Projection.COUNT_BY_SOURCE -> """
                SELECT SUM($matches), source_id,
                       MAX((in_mirror = 1 AND $matches) OR (in_mirror = 0 AND updated AND truth IN (1, 2))),
                       MAX(truth IN (1, 2))
                FROM ($rows) GROUP BY source_id
            """
        }
        return SimpleSQLiteQuery(sql.trimIndent(), arguments.toTypedArray())
    }

    private fun compilePredicate(predicate: SmartPredicate, arguments: MutableList<Any>, now: Long): String = when (predicate) {
        is SmartPredicate.SourceIn -> "(b.origin = 'remote' AND b.source_id IS NOT NULL AND ${inClause("b.source_id", predicate.sourceIds, arguments)})"
        is SmartPredicate.InManualCollection -> {
            arguments.addAll(predicate.collectionIds)
            "(le.local_pin = 1 AND EXISTS (SELECT 1 FROM manual_collection_memberships m WHERE m.identity_key = b.identity_key AND m.collection_id IN (${placeholders(predicate.collectionIds.size)})))"
        }
        is SmartPredicate.TagContains -> combine(predicate.mode, predicate.tags) { tag -> tagClause(tag, arguments) }
        is SmartPredicate.FacetIn -> {
            arguments += predicate.sourceId
            val facets = balanced(predicate.facetIds, "OR") { facet -> remoteTagClause(facet, arguments) }
            "(b.origin = 'remote' AND b.source_id IS NOT NULL AND b.source_id = ? AND $facets)"
        }
        is SmartPredicate.TitleContains -> combine(MatchMode.ANY, predicate.terms) { term -> likeClause("b.title", term, arguments) }
        is SmartPredicate.AuthorContains -> combine(MatchMode.ANY, predicate.terms) { term -> authorContainsClause(term, arguments) }
        is SmartPredicate.StatusIn -> inClause("LOWER(COALESCE(b.status, 'unknown'))", predicate.statuses.map { it.name.lowercase() }, arguments)
        is SmartPredicate.RatingBetween -> {
            val clauses = ArrayList<String>(3)
            clauses += "le.rating IS NOT NULL"
            predicate.minimum?.let { arguments += it; clauses += "le.rating >= ?" }
            predicate.maximum?.let { arguments += it; clauses += "le.rating <= ?" }
            clauses.joinToString(" AND ", "(", ")")
        }
        is SmartPredicate.AddedWithinDays -> withinDays(ADDED, predicate.days, arguments, now)
        is SmartPredicate.LastReadWithinDays -> {
            arguments += now - predicate.days * 86_400L
            "EXISTS (SELECT 1 FROM reading_progress p WHERE p.identity_key = b.identity_key AND $LAST_READ >= ?)"
        }
        is SmartPredicate.MetadataUpdatedWithinDays -> withinDays(METADATA, predicate.days, arguments, now)
        is SmartPredicate.ProgressIn -> progressClause(predicate.states)
        SmartPredicate.HasUnresolvedUpdate -> "2"
        SmartPredicate.IsDormantSource -> "(b.origin = 'remote' AND b.source_id IS NOT NULL AND sa.available IS NOT 1)"
    }

    private fun progressClause(states: Set<ProgressState>): String =
        states.joinToString(" OR ", "(", ")") { state ->
            val validProgress = validProgressClause("p")
            when (state) {
                ProgressState.UNSTARTED -> "NOT EXISTS (SELECT 1 FROM reading_progress p WHERE p.identity_key = b.identity_key AND $validProgress)"
                ProgressState.READING -> "EXISTS (SELECT 1 FROM reading_progress p WHERE p.identity_key = b.identity_key AND $validProgress AND COALESCE(p.book_progress, 0.0) < 1.0)"
                ProgressState.FINISHED -> "EXISTS (SELECT 1 FROM reading_progress p WHERE p.identity_key = b.identity_key AND $validProgress AND p.book_progress = 1.0)"
            }
        }

    private fun validProgressClause(alias: String): String =
        """
        $alias.content_id IS NOT NULL AND length($alias.content_id) BETWEEN 1 AND 1024
        AND ($alias.revision IS NULL OR length($alias.revision) BETWEEN 1 AND 256)
        AND ($alias.block_id IS NULL OR length($alias.block_id) BETWEEN 1 AND 1024)
        AND ($alias.text_anchor_digest IS NULL OR (
            $alias.block_id IS NOT NULL
            AND length($alias.text_anchor_digest) = 64
            AND $alias.text_anchor_digest NOT GLOB '*[^0-9a-f]*'
        ))
        AND ($alias.character_offset IS NULL OR ($alias.block_id IS NOT NULL AND $alias.character_offset >= 0))
        AND ($alias.chapter_progress IS NULL OR (
            typeof($alias.chapter_progress) IN ('integer', 'real')
            AND $alias.chapter_progress >= 0.0 AND $alias.chapter_progress <= 1.0
        ))
        AND ($alias.book_progress IS NULL OR (
            typeof($alias.book_progress) IN ('integer', 'real')
            AND $alias.book_progress >= 0.0 AND $alias.book_progress <= 1.0
        ))
        AND (
            ($alias.block_id IS NOT NULL AND $alias.character_offset IS NOT NULL)
            OR ($alias.block_id IS NOT NULL AND $alias.text_anchor_digest IS NOT NULL)
            OR $alias.chapter_progress IS NOT NULL
            OR $alias.book_progress IS NOT NULL
        )
        """.trimIndent().replace("\n", " ")

    private fun tagClause(tag: String, arguments: MutableList<Any>): String {
        val normalized = normalizeTagKey(tag)
        val remoteNormalized = normalizeRemoteTagFilter(tag)
        if (normalized == null || remoteNormalized == null) {
            arguments += ""
            arguments += ""
            return "(0 = 1 AND ? = ?)"
        }
        arguments += normalized
        return "(EXISTS (SELECT 1 FROM local_book_tags t WHERE t.identity_key = b.identity_key AND t.normalized_tag = ?) OR ${remoteTagClause(remoteNormalized, arguments)})"
    }

    private fun remoteTagClause(tag: String, arguments: MutableList<Any>): String = jsonArrayValueClause("b.remote_tags_json", tag, arguments)

    private fun authorContainsClause(term: String, arguments: MutableList<Any>): String {
        val normalized = Normalizer.normalize(term, Normalizer.Form.NFKC)
        if (normalized.isEmpty()) {
            arguments += ""
            return "(b.authors_json = ? AND 0 = 1)"
        }
        val encoded = JsonPrimitive(normalized).toString()
        val escapedInner = encoded.substring(1, encoded.length - 1)
        arguments += "%${escapeLike(escapedInner)}%"
        val elementsText = """
            CASE WHEN length(b.authors_json) >= 5 THEN
                REPLACE(REPLACE(REPLACE(REPLACE(REPLACE(
                    substr(b.authors_json, 3, length(b.authors_json) - 4),
                    '\\', char(1)),
                    '\"', char(2)),
                    '","', char(3)),
                    char(2), '\"'),
                    char(1), '\\')
            ELSE '' END
        """.trimIndent().replace("\n", " ")
        return "$elementsText LIKE ? ESCAPE '\\'"
    }

    private fun jsonArrayValueClause(column: String, value: String, arguments: MutableList<Any>): String {
        val jsonNeedle = JsonPrimitive(value).toString()
        arguments += "%${escapeLike(jsonNeedle)}%"
        return "$column LIKE ? ESCAPE '\\'"
    }

    private fun likeClause(column: String, value: String, arguments: MutableList<Any>): String {
        arguments += "%${escapeLike(value)}%"
        return "$column LIKE ? ESCAPE '\\'"
    }

    private fun withinDays(column: String, days: Long, arguments: MutableList<Any>, now: Long): String {
        arguments += now - days * 86_400L
        return "($column IS NOT NULL AND $column >= ?)"
    }

    private fun inClause(column: String, values: Collection<String>, arguments: MutableList<Any>): String {
        arguments.addAll(values)
        return "$column IN (${placeholders(values.size)})"
    }

    private fun combine(mode: MatchMode, values: Collection<String>, clause: (String) -> String): String =
        balanced(values, if (mode == MatchMode.ALL) "AND" else "OR", clause)

    // Keep wide boolean groups logarithmic without changing left-to-right bind order.
    private fun <T> balanced(values: Collection<T>, operator: String, clause: (T) -> String): String {
        val iterator = values.iterator()
        fun StringBuilder.appendGroup(count: Int) {
            if (count == 1) append(clause(iterator.next())) else {
                append('(')
                appendGroup(count / 2)
                append(' ').append(operator).append(' ')
                appendGroup(count - count / 2)
                append(')')
            }
        }
        require(values.isNotEmpty())
        return buildString { appendGroup(values.size) }
    }

    private fun placeholders(count: Int): String = List(count) { "?" }.joinToString(",")

    private fun escapeLike(value: String): String = value
        .replace("\\", "\\\\")
        .replace("%", "\\%")
        .replace("_", "\\_")
}

// SupportSQLite reserves the writer for the transaction. No suspension or DAO query may
// move TEMP setup, SELECT consumption or cleanup off that connection.
internal fun <T> SupportSQLiteDatabase.withSmartShelfTempTables(
    activeMirrorOwners: Map<String, String>,
    updateScopes: Map<String, UpdateResultScope>? = null,
    context: CoroutineContext,
    block: () -> T,
): T {
    context.ensureActive()
    val ownerTable = "temp.${SmartShelfQueryCompiler.ACTIVE_OWNERS_TABLE}"
    val scopeTable = updateScopes?.let { "temp.${SmartShelfQueryCompiler.UPDATE_SCOPES_TABLE}" }
    execSQL("CREATE TEMP TABLE IF NOT EXISTS $ownerTable (source_id TEXT PRIMARY KEY NOT NULL, durable_owner TEXT NOT NULL)")
    execSQL("DELETE FROM $ownerTable") // Never trust contents restored by a rollback on this connection.
    if (scopeTable != null) {
        execSQL("CREATE TEMP TABLE IF NOT EXISTS $scopeTable (source_id TEXT PRIMARY KEY NOT NULL, result_scope TEXT NOT NULL)")
        execSQL("DELETE FROM $scopeTable")
    }
    try {
        fun load(table: String, pairs: Sequence<Pair<String, String>>) {
            for (batch in pairs.chunked(LIBRARY_BIND_LIMIT / 2)) {
                context.ensureActive()
                val values = batch.joinToString { "(?, ?)" }
                compileStatement("INSERT INTO $table VALUES $values").use { insert ->
                    batch.forEachIndexed { index, (key, value) ->
                        insert.bindString(index * 2 + 1, key)
                        insert.bindString(index * 2 + 2, value)
                    }
                    insert.executeInsert()
                }
            }
        }
        load(ownerTable, activeMirrorOwners.asSequence().filter { (sourceId, owner) ->
            sourceId.isNotBlank() && isQueryableMirrorOwner(owner)
        }.map { it.toPair() })
        if (scopeTable != null && updateScopes != null) {
            load(scopeTable, updateScopes.asSequence().map { (sourceId, scope) -> sourceId to scope.key })
        }
        context.ensureActive()
        return block()
    } finally {
        try {
            execSQL("DELETE FROM $ownerTable")
        } finally {
            if (scopeTable != null) execSQL("DELETE FROM $scopeTable")
        }
    }
}
