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
import org.tsuyomi.core.database.room.BookIdentityRow
import org.tsuyomi.shared.librarydomain.UpdateResultScope
import org.tsuyomi.shared.smartshelf.MatchMode
import org.tsuyomi.shared.smartshelf.ProgressState
import org.tsuyomi.shared.smartshelf.SmartPredicate
import org.tsuyomi.shared.smartshelf.SmartRule
import org.tsuyomi.shared.smartshelf.SmartRuleNode

internal data class SmartShelfMatchRow(
    val identity: BookIdentityRow,
    val firstObservedAtEpochSecond: Long?,
    val inActiveMirror: Boolean,
)

internal object SmartShelfQueryCompiler {
    private const val MAX_SQL_ARGUMENTS = 900
    const val UPDATE_SCOPES_TABLE = "smart_shelf_update_scopes"
    const val ACTIVE_OWNERS_TABLE = "smart_shelf_active_owners"

    fun compile(rule: SmartRule, now: Instant): SupportSQLiteQuery {
        requireWithinArgumentLimit(rule)
        val arguments = ArrayList<Any>(32)
        val predicate = compileNode(rule.root, arguments, now.epochSecond)
        check(arguments.size <= MAX_SQL_ARGUMENTS)
        return SimpleSQLiteQuery(
            """
            SELECT b.identity_key, b.origin, b.source_id, b.remote_book_id,
                   active_rm.first_observed_at_epoch_second,
                   CASE WHEN active_rm.remote_book_id IS NOT NULL THEN 1 ELSE 0 END AS is_active_mirror
            FROM books b
            LEFT JOIN library_entries le ON le.identity_key = b.identity_key
            LEFT JOIN (
                SELECT rmi.source_id, rmi.remote_book_id,
                       MIN(rmi.first_observed_at_epoch_second) AS first_observed_at_epoch_second
                FROM remote_mirror_items rmi
                JOIN remote_mirror_bindings rmb
                  ON rmb.source_id = rmi.source_id AND rmb.durable_owner = rmi.durable_owner
                JOIN temp.$ACTIVE_OWNERS_TABLE ao
                  ON ao.source_id = rmi.source_id AND ao.durable_owner = rmi.durable_owner
                WHERE rmb.frozen = 0
                GROUP BY rmi.source_id, rmi.remote_book_id
            ) active_rm
              ON b.origin = 'remote'
             AND active_rm.source_id = b.source_id
             AND active_rm.remote_book_id = b.remote_book_id
            LEFT JOIN source_availability sa ON sa.source_id = b.source_id
            WHERE (le.local_pin = 1 OR active_rm.remote_book_id IS NOT NULL) AND ($predicate)
            ORDER BY b.title COLLATE NOCASE, b.identity_key
            """.trimIndent(),
            arguments.toTypedArray(),
        )
    }

    fun requireWithinArgumentLimit(rule: SmartRule) {
        require(sqlArgumentCost(rule.root) <= MAX_SQL_ARGUMENTS) { "smart rule exceeds SQL argument limit" }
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

    private fun compileNode(node: SmartRuleNode, arguments: MutableList<Any>, now: Long): String = when (node) {
        is SmartRuleNode.All -> node.children.joinToString(" AND ", "(", ")") { compileNode(it, arguments, now) }
        is SmartRuleNode.Any -> node.children.joinToString(" OR ", "(", ")") { compileNode(it, arguments, now) }
        is SmartRuleNode.Not -> "(NOT ${compileNode(node.child, arguments, now)})"
        is SmartRuleNode.Predicate -> compilePredicate(node.value, arguments, now)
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
            val facets = predicate.facetIds.joinToString(" OR ", "(", ")") { facet -> remoteTagClause(facet, arguments) }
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
        is SmartPredicate.AddedWithinDays -> withinDays(
            "CASE WHEN le.local_pin = 1 THEN le.added_at_epoch_second ELSE active_rm.first_observed_at_epoch_second END",
            predicate.days,
            arguments,
            now,
        )
        is SmartPredicate.LastReadWithinDays -> {
            arguments += now - predicate.days * 86_400L
            "EXISTS (SELECT 1 FROM reading_progress p WHERE p.identity_key = b.identity_key AND p.updated_at_epoch_second >= ?)"
        }
        is SmartPredicate.MetadataUpdatedWithinDays -> withinDays("b.metadata_updated_at_epoch_second", predicate.days, arguments, now)
        is SmartPredicate.ProgressIn -> progressClause(predicate.states)
        SmartPredicate.HasUnresolvedUpdate -> """
            EXISTS (
                SELECT 1 FROM unresolved_updates u
                JOIN temp.$UPDATE_SCOPES_TABLE scope
                  ON scope.source_id = u.source_id AND scope.result_scope = u.result_scope
                WHERE b.origin = 'remote' AND u.source_id = b.source_id AND u.remote_book_id = b.remote_book_id
            )
        """.trimIndent()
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
        values.joinToString(if (mode == MatchMode.ALL) " AND " else " OR ", "(", ")", transform = clause)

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
        val validOwners = activeMirrorOwners.entries.filter { (sourceId, owner) ->
            sourceId.isNotBlank() && isQueryableMirrorOwner(owner)
        }
        if (validOwners.isNotEmpty()) {
            compileStatement("INSERT INTO $ownerTable (source_id, durable_owner) VALUES (?, ?)").use { insert ->
                validOwners.forEach { (sourceId, owner) ->
                    context.ensureActive()
                    insert.bindString(1, sourceId)
                    insert.bindString(2, owner)
                    insert.executeInsert()
                }
            }
        }
        if (!updateScopes.isNullOrEmpty() && scopeTable != null) {
            compileStatement("INSERT INTO $scopeTable (source_id, result_scope) VALUES (?, ?)").use { insert ->
                updateScopes.forEach { (sourceId, scope) ->
                    context.ensureActive()
                    insert.bindString(1, sourceId)
                    insert.bindString(2, scope.key)
                    insert.executeInsert()
                }
            }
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
