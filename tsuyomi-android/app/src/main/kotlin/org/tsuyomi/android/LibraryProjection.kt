/*
 * SPDX-FileCopyrightText: 2026 Tsuyomi Contributors
 * SPDX-License-Identifier: Apache-2.0
 */

package org.tsuyomi.android

import java.time.Instant
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import org.tsuyomi.shared.librarydomain.CollectionKind
import org.tsuyomi.shared.librarydomain.LibraryCollection
import org.tsuyomi.shared.librarydomain.LibraryEntry
import org.tsuyomi.shared.librarydomain.ReadingProgress
import org.tsuyomi.shared.smartshelf.SmartPredicate
import org.tsuyomi.shared.smartshelf.SmartRuleNode

internal val LibraryProjectionRoutes = setOf(
    Routes.Library, Routes.LibraryCollection, Routes.LibrarySearch, Routes.LibraryTags, Routes.LibraryTagBooks,
    Routes.CollectionBookPicker, Routes.NewCollection, Routes.CollectionRule, Routes.UpdateSettings, Routes.Detail,
    Routes.LibraryMirror, Routes.LibraryMirrorFolder,
)

internal val libraryBookTables = setOf("books", "library_entries", "local_book_tags", "reading_progress", "source_availability")
internal val libraryMirrorTables = setOf("remote_mirror_items", "remote_mirror_bindings", "remote_mirror_targets",
    "source_remote_policy", "protected_source_observations", "source_authority")
internal const val LibraryClock = "smart_clock"
internal const val LibraryAll = "all"

/** Only a complete snapshot withdraws books absent from the incoming set. */
internal enum class MirrorPublication { REPLACE, MERGE, COPY }

internal sealed interface ShelfChange {
    data object Delete : ShelfChange
    data object OriginalRemoved : ShelfChange
    data object Unpin : ShelfChange
    data object Membership : ShelfChange
    data class Manual(val added: Set<String> = emptySet(), val removed: Set<String> = emptySet()) : ShelfChange {
        fun affects(id: String) = id in added || id in removed
        fun affectsRule(dependencies: Set<String>?) = dependencies == null ||
            added.any { "manual:$it" in dependencies } || removed.any { "manual:$it" in dependencies }
    }
    data object ReadLater : ShelfChange
    data object Metadata : ShelfChange
    data class Reader(val visit: Instant?, val progress: ReadingProgress?) : ShelfChange
}

/** Retained pages usually don't contain the changed book. Copy only from the first change. */
internal inline fun List<LibraryEntry>.reconcileCards(transform: (LibraryEntry) -> LibraryEntry?): List<LibraryEntry> {
    var result: ArrayList<LibraryEntry>? = null
    for ((index, entry) in withIndex()) {
        val next = transform(entry)
        if (result == null) {
            if (next === entry) continue
            result = ArrayList(size)
            for (i in 0 until index) result.add(this[i])
        }
        if (next != null) result.add(next)
    }
    return result ?: this
}

/** Main-confined. Only wake-ups conflate; dirty dependencies survive until a successful read. */
internal class LibrarySubscription(
    val route: String,
    private val scope: CoroutineScope,
    val current: () -> Boolean,
) {
    private val wake = Channel<Unit>(Channel.CONFLATED)
    private val pending = mutableSetOf<String>()
    private var registered = false
    private var timer: Job? = null
    val dirty get() = pending.isNotEmpty()

    fun invalidate(changes: Set<String>) {
        pending.addAll(changes)
        if (registered) wake.trySend(Unit)
    }

    fun onTables(tables: Set<String>) {
        if (!registered) {
            registered = true
            invalidate(setOf(LibraryAll))
        } else invalidate(tables)
    }

    suspend fun consume(read: suspend (Set<String>) -> Boolean) {
        for (signal in wake) {
            if (!current()) return
            val changed = pending.toSet()
            pending.clear()
            if (!read(changed) || dirty) pending.addAll(changed)
        }
    }

    fun schedule(expiry: Instant?) {
        timer?.cancel()
        timer = expiry?.let {
            scope.launch {
                delay((it.toEpochMilli() - System.currentTimeMillis()).coerceAtLeast(1L))
                invalidate(setOf(LibraryClock))
            }
        }
    }
}

/** Missing rows mean zero only for groups whose counts were actually read. */
internal fun MutableMap<String, Int>.recordCollectionCounts(
    visible: List<LibraryCollection>, manual: Map<String, Int>?, smartIds: Set<String>, smart: Map<String, Int>?,
) {
    for (folder in visible) {
        val id = folder.collectionId
        when (folder.kind) {
            CollectionKind.MANUAL -> if (manual != null) this[id] = manual[id] ?: 0
            CollectionKind.SMART -> if (smart != null && id in smartIds) this[id] = smart[id] ?: 0
            CollectionKind.SUBSCRIPTION -> this[id] = 0
        }
    }
}

internal fun SmartRuleNode.dependencies(): Set<String> = buildSet {
    fun visit(node: SmartRuleNode) {
        when (node) {
            is SmartRuleNode.All -> node.children.forEach(::visit)
            is SmartRuleNode.Any -> node.children.forEach(::visit)
            is SmartRuleNode.Not -> visit(node.child)
            is SmartRuleNode.Predicate -> when (val predicate = node.value) {
                is SmartPredicate.ProgressIn -> add("reading_progress")
                is SmartPredicate.LastReadWithinDays -> { add("reading_progress"); add(LibraryClock) }
                is SmartPredicate.MetadataUpdatedWithinDays, is SmartPredicate.AddedWithinDays -> add(LibraryClock)
                is SmartPredicate.InManualCollection -> {
                    add("manual_collection_memberships")
                    predicate.collectionIds.forEach { add("manual:$it") }
                }
                is SmartPredicate.TagContains -> add("local_book_tags")
                SmartPredicate.HasUnresolvedUpdate -> add("unresolved_updates")
                SmartPredicate.IsDormantSource -> add("source_availability")
                else -> Unit
            }
        }
    }
    add("books")
    add("library_entries")
    addAll(libraryMirrorTables)
    visit(this@dependencies)
}
