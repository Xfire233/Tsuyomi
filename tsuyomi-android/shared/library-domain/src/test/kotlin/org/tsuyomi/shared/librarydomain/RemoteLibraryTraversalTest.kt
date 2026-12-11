/*
 * SPDX-FileCopyrightText: 2026 Tsuyomi Contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package org.tsuyomi.shared.librarydomain

import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Test
import org.tsuyomi.shared.model.BookIdentity
import org.tsuyomi.shared.sourcecontract.MediaPurpose
import org.tsuyomi.shared.sourcecontract.RemoteLibraryPage
import org.tsuyomi.shared.sourcecontract.SourceAuthorReference
import org.tsuyomi.shared.sourcecontract.SourceBookSummary

class RemoteLibraryTraversalTest {
    @Test
    fun exactlyFiveThousandDistinctBooksAndDuplicatesAreAccepted() {
        val books = (1..5_000).map { book(it.toString()) }
        val traversal = traversal()
        assertEquals(
            RemoteLibraryTraversal.Decision.Continue("last"),
            traversal.accept(RemoteLibraryPage(books, "last", complete = false)),
        )
        assertEquals(
            RemoteLibraryTraversal.Decision.Complete(books),
            traversal.accept(RemoteLibraryPage(listOf(books.first(), books.last()), null, complete = true)),
        )
    }

    @Test
    fun fiveThousandAndFirstDistinctBookIsRejected() {
        val traversal = traversal()
        assertEquals(
            RemoteLibraryTraversal.Decision.Continue("last"),
            traversal.accept(RemoteLibraryPage((1..5_000).map { book(it.toString()) }, "last", complete = false)),
        )
        assertFailure("record-limit", traversal.accept(RemoteLibraryPage(listOf(book("5001")), null, complete = true)))
    }

    @Test
    fun exactEightMiBAggregateIsAcceptedAndOneByteOverIsRejected() {
        val prefix = "https://example.test/"
        // One ASCII byte each for title and remote ID; all remaining bytes are the canonical URL.
        val exact = book("1").copy(canonicalUrl = prefix + "x".repeat(AGGREGATE_LIMIT.toInt() - 2 - prefix.length))
        assertEquals(
            RemoteLibraryTraversal.Decision.Complete(listOf(exact)),
            traversal().accept(RemoteLibraryPage(listOf(exact), null, complete = true)),
        )
        val over = exact.copy(canonicalUrl = exact.canonicalUrl + "x")
        assertFailure("aggregate-limit", traversal().accept(RemoteLibraryPage(listOf(over), null, complete = true)))
    }

    @Test
    fun multibyteFieldsAndDuplicateSummariesConsumeBytesAcrossPages() {
        val summary = SourceBookSummary(
            identity = BookIdentity.Remote(SOURCE, "書"),
            title = "é界😀",
            author = "作",
            coverUrl = "https://a/絵",
            canonicalUrl = "https://a/頁",
            remoteTargetId = "棚",
        )
        // title 9 + ID 3 + author 3 + cover URL 13 + canonical URL 13 + target ID 3 = 44 bytes.
        for (limit in listOf(88L, 87L)) {
            val traversal = traversal(aggregateLimitBytes = limit, recordLimit = 1)
            assertEquals(
                RemoteLibraryTraversal.Decision.Continue("next"),
                traversal.accept(RemoteLibraryPage(listOf(summary), "next", complete = false)),
            )
            val decision = traversal.accept(RemoteLibraryPage(listOf(summary), null, complete = true))
            if (limit == 88L) assertEquals(RemoteLibraryTraversal.Decision.Complete(listOf(summary)), decision)
            else assertFailure("aggregate-limit", decision)
        }
    }

    @Test
    fun byteCountMatchesUtf8EncodingIncludingSupplementaryAndMalformedSurrogates() {
        val values = listOf("\u0000", "\u007f", "\u0080", "\u07ff", "\u0800", "\uffff", "😀", "\ud800", "\udc00", "\ud800A\udc00", "\ud800😀")
        for (title in values) {
            val summary = book("1").copy(title = title)
            val bytes = title.encodeToByteArray().size + 2L
            val page = RemoteLibraryPage(listOf(summary), null, complete = true)
            assertEquals(RemoteLibraryTraversal.Decision.Complete(listOf(summary)), traversal(bytes).accept(page))
            assertFailure("aggregate-limit", traversal(bytes - 1).accept(page))
        }
    }

    @Test
    fun nullableFieldsContributeZeroAndUncountedMetadataDoesNotConsumeBudget() {
        val summary = book("1").copy(
            authorReference = SourceAuthorReference(SOURCE, "author-id", "An author reference"),
            coverPurpose = MediaPurpose.PUBLIC,
        )
        assertEquals(
            RemoteLibraryTraversal.Decision.Complete(listOf(summary)),
            traversal(aggregateLimitBytes = 3).accept(RemoteLibraryPage(listOf(summary), null, complete = true)),
        )
    }

    @Test
    fun firstSeenValuesAndInsertionOrderSurviveDuplicatesWithinAndAcrossPages() {
        val first = book("b")
        val second = book("a")
        val third = book("c")
        val replacement = first.copy(title = "Changed", author = "Changed author", remoteTargetId = "other")
        val traversal = traversal()
        assertEquals(
            RemoteLibraryTraversal.Decision.Continue("next"),
            traversal.accept(RemoteLibraryPage(listOf(first, second, replacement), "next", complete = false)),
        )
        val complete = traversal.accept(RemoteLibraryPage(listOf(replacement, third, second), null, complete = true))
            as RemoteLibraryTraversal.Decision.Complete
        assertEquals(listOf(first, second, third), complete.books)
        assertSame(first, complete.books[0])
        assertSame(second, complete.books[1])
    }

    @Test
    fun progressingPagesCannotRepeatAContinuationCursor() {
        val traversal = traversal()
        assertEquals(RemoteLibraryTraversal.Decision.Continue("same"), traversal.accept(page("1", "same")))
        assertFailure("duplicate-cursor", traversal.accept(page("2", "same")))
    }

    @Test
    fun nonAdjacentCursorCycleIsRejected() {
        val traversal = traversal()
        assertEquals(RemoteLibraryTraversal.Decision.Continue("a"), traversal.accept(page("1", "a")))
        assertEquals(RemoteLibraryTraversal.Decision.Continue("b"), traversal.accept(page("2", "b")))
        assertFailure("duplicate-cursor", traversal.accept(page("3", "a")))
    }

    @Test
    fun emptyIntermediatePageWithDistinctCursorIsNotExhaustion() {
        val traversal = traversal()
        assertEquals(RemoteLibraryTraversal.Decision.Continue("next"), traversal.accept(RemoteLibraryPage(emptyList(), "next", complete = false)))
        assertEquals(RemoteLibraryTraversal.Decision.Complete(listOf(book("1"))),
            traversal.accept(RemoteLibraryPage(listOf(book("1")), null, complete = true)))
    }

    @Test
    fun duplicateOnlyPageCannotReuseACursor() {
        val traversal = traversal()
        assertEquals(RemoteLibraryTraversal.Decision.Continue("same"), traversal.accept(page("1", "same")))
        assertFailure("duplicate-cursor", traversal.accept(page("1", "same")))
    }

    @Test
    fun terminalPageCannotUpgradeEarlierWeakMembershipEvidence() {
        val traversal = traversal()
        assertEquals(RemoteLibraryTraversal.Decision.Continue("next"),
            traversal.accept(RemoteLibraryPage(listOf(book("1")), "next", complete = false, membershipComplete = false)))
        assertEquals(RemoteLibraryTraversal.Decision.Complete(listOf(book("1"), book("2")), membershipComplete = false),
            traversal.accept(RemoteLibraryPage(listOf(book("2")), null, complete = true)))
    }

    @Test
    fun emptyCompleteFirstPageSucceeds() {
        assertEquals(
            RemoteLibraryTraversal.Decision.Complete(emptyList<SourceBookSummary>()),
            traversal().accept(RemoteLibraryPage(emptyList(), null, complete = true)),
        )
    }

    @Test
    fun emptyCompleteFinalPageSucceedsWithoutProgress() {
        val traversal = traversal()
        assertEquals(RemoteLibraryTraversal.Decision.Continue("next"), traversal.accept(page("1", "next")))
        assertEquals(
            RemoteLibraryTraversal.Decision.Complete(listOf(book("1"))),
            traversal.accept(RemoteLibraryPage(emptyList(), null, complete = true)),
        )
    }

    @Test
    fun completeWithCursorPrecedesNoProgressAndRepeatedCursor() {
        val traversal = traversal()
        assertEquals(RemoteLibraryTraversal.Decision.Continue("same"), traversal.accept(page("1", "same")))
        assertFailure("complete-with-cursor", traversal.accept(RemoteLibraryPage(emptyList(), "same", complete = true)))
    }

    @Test
    fun sourceIdentityMismatchPrecedesCountingRecordAndCompletionChecks() {
        val foreign = book("1").copy(identity = BookIdentity.Remote("org.tsuyomi.other", "1"))
        assertFailure(
            "source-identity-mismatch",
            traversal(aggregateLimitBytes = 1, recordLimit = 0).accept(RemoteLibraryPage(listOf(foreign), "next", complete = true)),
        )
    }

    @Test
    fun earlierItemFailurePrecedesLaterSourceMismatch() {
        val foreign = book("2").copy(identity = BookIdentity.Remote("org.tsuyomi.other", "2"))
        assertFailure(
            "aggregate-limit",
            traversal(aggregateLimitBytes = 2).accept(RemoteLibraryPage(listOf(book("1"), foreign), null, complete = true)),
        )
    }

    @Test
    fun aggregateLimitPrecedesDistinctRecordAndCompletionChecks() {
        assertFailure(
            "aggregate-limit",
            traversal(aggregateLimitBytes = 2, recordLimit = 0).accept(RemoteLibraryPage(listOf(book("1")), "next", complete = true)),
        )
    }

    @Test
    fun distinctRecordLimitPrecedesCompletionChecks() {
        assertFailure(
            "record-limit",
            traversal(recordLimit = 0).accept(RemoteLibraryPage(listOf(book("1")), "next", complete = true)),
        )
    }

    @Test
    fun duplicateBytesExceedingLimitPrecedeNoProgressAndRepeatedCursor() {
        val traversal = traversal(aggregateLimitBytes = 5)
        assertEquals(RemoteLibraryTraversal.Decision.Continue("same"), traversal.accept(page("1", "same")))
        assertFailure("aggregate-limit", traversal.accept(page("1", "same")))
    }

    @Test
    fun typedIncompletePageRequiresCursorBeforeTraversal() {
        assertThrows(IllegalArgumentException::class.java) {
            RemoteLibraryPage(listOf(book("1")), null, complete = false)
        }
    }

    private fun traversal(aggregateLimitBytes: Long = AGGREGATE_LIMIT, recordLimit: Int = 5_000) =
        RemoteLibraryTraversal(SOURCE, aggregateLimitBytes, recordLimit)

    private fun book(id: String) = SourceBookSummary(BookIdentity.Remote(SOURCE, id), "T", null, null, "u")

    private fun page(id: String, cursor: String) = RemoteLibraryPage(listOf(book(id)), cursor, complete = false)

    private fun assertFailure(code: String, decision: RemoteLibraryTraversal.Decision) {
        assertEquals(RemoteLibraryTraversal.Decision.Failure(code), decision)
    }

    private companion object {
        const val SOURCE = "org.tsuyomi.fixture"
        const val AGGREGATE_LIMIT = 8L * 1024 * 1024
    }
}
