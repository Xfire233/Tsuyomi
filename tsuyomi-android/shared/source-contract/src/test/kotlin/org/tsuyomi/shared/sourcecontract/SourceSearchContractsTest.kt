/*
 * SPDX-FileCopyrightText: 2026 Tsuyomi Contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package org.tsuyomi.shared.sourcecontract

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import org.tsuyomi.shared.model.BookIdentity

class SourceSearchContractsTest {
    private val source = "org.tsuyomi.yamibo"
    private val filter = SourceSearchFilter("board", "版面", SourceSearchFilterScope.SOURCE,
        listOf(SourceSearchFilterOption("all", "全部"), SourceSearchFilterOption("49", "小说")), "all")
    private val descriptor = SourceSearchDescriptor(sourceId = source,
        queryKinds = listOf(SourceSearchKind.KEYWORD, SourceSearchKind.AUTHOR), filters = listOf(filter),
        authorRequiresId = true, directoryAvailable = false)
    private val request = SourceSearchRequest(source, "attempt-1", SourceSearchKind.KEYWORD, "小说")
    private val book = SourceBookSummary(BookIdentity.Remote(source, "123"), "小说", "作者", null,
        "https://bbs.yamibo.com/thread-123-1-1.html")

    @Test fun selectionsAreExactAndAuthorIdentityCannotLeakToAnotherKindOrSource() {
        descriptor.validate(request.copy(filters = mapOf("board" to "49")))
        rejected { descriptor.validate(request.copy(sourceId = "org.tsuyomi.esjzone")) }
        rejected { descriptor.validate(request.copy(kind = SourceSearchKind.TAG)) }
        rejected { descriptor.validate(request.copy(filters = mapOf("other" to "49"))) }
        rejected { descriptor.validate(request.copy(filters = mapOf("board" to "50"))) }
        rejected { descriptor.validate(request.copy(kind = SourceSearchKind.AUTHOR)) }
        rejected { request.copy(authorId = "42") }
        descriptor.validate(request.copy(kind = SourceSearchKind.AUTHOR, authorId = "42"))
    }

    @Test fun descriptorsRejectDuplicateOrUnownedSemantics() {
        rejected { descriptor.copy(schemaVersion = 2) }
        rejected { descriptor.copy(queryKinds = emptyList()) }
        rejected { descriptor.copy(queryKinds = listOf(SourceSearchKind.AUTHOR, SourceSearchKind.AUTHOR)) }
        rejected { descriptor.copy(queryKinds = listOf(SourceSearchKind.KEYWORD)) }
        rejected { descriptor.copy(filters = listOf(filter, filter)) }
        rejected { descriptor.copy(filters = List(17) { filter.copy(id = "filter-$it") }) }
        rejected { filter.copy(options = List(33) { SourceSearchFilterOption("option-$it", "选择") }) }
        rejected { filter.copy(options = listOf(filter.options[0], filter.options[0])) }
        rejected { filter.copy(defaultValue = "missing") }
        rejected { filter.copy(scope = SourceSearchFilterScope.COMMON) }
        val period = SourceSearchFilter("period", "期间", SourceSearchFilterScope.COMMON,
            listOf("all", "day", "week", "month", "year").map { SourceSearchFilterOption(it, it) }, "all")
        rejected { period.copy(defaultValue = "day") }
        rejected { period.copy(options = period.options.dropLast(1)) }
    }

    @Test fun unicodeLimitsAreCodePointsAndCursorsAreUtf8Bytes() {
        request.copy(value = "😀".repeat(512), cursor = "界".repeat(341))
        rejected { request.copy(value = "😀".repeat(513)) }
        rejected { request.copy(value = " ") }
        rejected { request.copy(cursor = "界".repeat(342)) }
        rejected { request.copy(cursor = "") }
        rejected { request.copy(requestId = "x".repeat(129)) }
        rejected { request.copy(filters = mapOf("board" to "unsafe value")) }
        rejected { request.copy(filters = (1..17).associate { "filter-$it" to "all" }) }
    }

    @Test fun pagesAreSourceQualifiedDuplicateFreeAndEmptyContinuationIsNotExhaustion() {
        val page = SourceSearchPage(source, request.requestId, listOf(book), "next")
        assertEquals("next", page.nextCursor)
        assertEquals("next", page.copy(items = emptyList()).nextCursor)
        rejected { page.copy(items = listOf(book, book)) }
        rejected { page.copy(items = List(101) { book.copy(identity = BookIdentity.Remote(source, "$it")) }) }
        rejected { page.copy(sourceId = "org.tsuyomi.esjzone") }
        rejected { page.copy(nextCursor = "界".repeat(342)) }
        rejected { book.copy(authorReference = SourceAuthorReference("org.tsuyomi.esjzone", "42", "作者")) }
        val reference = SourceAuthorReference(source, "42", "作者")
        assertEquals(reference, book.copy(authorReference = reference).authorReference)
    }

    @Test fun oldReaderDefaultAndRedactedSearchRepresentationsRemainCompatible() {
        assertTrue(SourceBookDetail(book, null, emptyList(), null).directoryAvailable)
        assertFalse(SourceBookDetail(book, null, emptyList(), null, directoryAvailable = false).directoryAvailable)
        val sensitive = request.copy(value = "private-query", cursor = "server-token")
        assertFalse(sensitive.toString().contains("private-query"))
        assertFalse(sensitive.toString().contains("server-token"))
        assertFalse(SourceSearchPage(source, request.requestId, listOf(book), "server-token").toString().contains("server-token"))
    }

    private fun rejected(block: () -> Unit) {
        assertThrows(IllegalArgumentException::class.java) { block() }
    }
}
