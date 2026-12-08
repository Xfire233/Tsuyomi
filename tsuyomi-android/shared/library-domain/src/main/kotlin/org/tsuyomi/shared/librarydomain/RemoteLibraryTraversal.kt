/*
 * SPDX-FileCopyrightText: 2026 Tsuyomi Contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package org.tsuyomi.shared.librarydomain

import org.tsuyomi.shared.model.BookIdentity
import org.tsuyomi.shared.sourcecontract.RemoteLibraryPage
import org.tsuyomi.shared.sourcecontract.SourceBookSummary

/** Accumulates one traversal; the caller stops at the first [Decision.Complete] or [Decision.Failure]. */
class RemoteLibraryTraversal(
    private val sourceId: String,
    private val aggregateLimitBytes: Long,
    private val recordLimit: Int,
) {
    sealed interface Decision {
        data class Continue(val cursor: String) : Decision
        data class Complete(val books: List<SourceBookSummary>, val membershipComplete: Boolean = true) : Decision
        data class Failure(val safeCode: String) : Decision
    }

    private val seenCursors = hashSetOf<String>()
    private val summaries = linkedMapOf<BookIdentity.Remote, SourceBookSummary>()
    private var aggregateBytes = 0L
    private var membershipComplete = true

    fun accept(page: RemoteLibraryPage): Decision {
        membershipComplete = membershipComplete && page.membershipComplete
        for (item in page.items) {
            if (item.identity.sourceId != sourceId) return Decision.Failure("source-identity-mismatch")
            // Every received summary consumes bytes, including identities already retained.
            aggregateBytes += normalizedSize(item)
            if (aggregateBytes > aggregateLimitBytes) return Decision.Failure("aggregate-limit")
            summaries.putIfAbsent(item.identity, item)
            if (summaries.size > recordLimit) return Decision.Failure("record-limit")
        }
        if (page.complete) {
            if (page.nextCursor != null) return Decision.Failure("complete-with-cursor")
            return Decision.Complete(summaries.values.toList(), membershipComplete)
        }
        val next = page.nextCursor ?: return Decision.Failure("incomplete-page")
        if (!seenCursors.add(next)) return Decision.Failure("duplicate-cursor")
        // A new cursor is progress even when this page lists no new books. Bound empty traversals too.
        if (seenCursors.size >= recordLimit.coerceAtLeast(1_000)) return Decision.Failure("page-limit")
        return Decision.Continue(next)
    }

    private fun normalizedSize(item: SourceBookSummary): Long =
        utf8Length(item.title) + utf8Length(item.identity.remoteBookId) + utf8Length(item.canonicalUrl) +
            (item.author?.let(::utf8Length) ?: 0L) + (item.coverUrl?.let(::utf8Length) ?: 0L) +
            (item.remoteTargetId?.let(::utf8Length) ?: 0L)

    // Match String.encodeToByteArray(), including its one-byte replacement for unpaired surrogates,
    // without allocating encoded copies of every field solely to count their bytes.
    private fun utf8Length(value: String): Long {
        var bytes = 0L
        var index = 0
        while (index < value.length) {
            val current = value[index]
            bytes += when {
                current.code <= 0x7f -> 1
                current.code <= 0x7ff -> 2
                current.isHighSurrogate() && index + 1 < value.length && value[index + 1].isLowSurrogate() -> {
                    index++
                    4
                }
                current.isSurrogate() -> 1
                else -> 3
            }
            index++
        }
        return bytes
    }
}
