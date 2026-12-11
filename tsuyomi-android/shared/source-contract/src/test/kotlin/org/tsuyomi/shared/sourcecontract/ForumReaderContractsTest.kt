/*
 * SPDX-FileCopyrightText: 2026 Tsuyomi Contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package org.tsuyomi.shared.sourcecontract

import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test
import org.tsuyomi.shared.locator.DocumentIdentity
import org.tsuyomi.shared.model.BookIdentity

class ForumReaderContractsTest {
    @Test
    fun singleEntryCatalogueBudgetIsValidButZeroIsNot() {
        assertEquals(1, ForumReaderLimits(candidateStarts = 1).candidateStarts)
        assertEquals(256, ForumReaderLimits().candidateStarts)
        assertEquals(4096, ForumReaderLimits(candidateStarts = 4096).candidateStarts)
        assertThrows(IllegalArgumentException::class.java) { ForumReaderLimits(candidateStarts = 0) }
        assertThrows(IllegalArgumentException::class.java) { ForumReaderLimits(candidateStarts = 4097) }
        assertThrows(IllegalArgumentException::class.java) { ForumReaderLimits(cataloguePages = 257) }
        assertThrows(IllegalArgumentException::class.java) { ForumReaderLimits(spanPages = 129) }
    }

    @Test fun enlargedTypedPageRequiresAdmittedSelectedSourceAndRetainsV1DefaultCeiling() {
        val book = BookIdentity.Remote("org.tsuyomi.fixture", "thread")
        val document = ReaderDocument(DocumentIdentity(book, "page-1", "revision"), "Thread", listOf(
            ReaderBlock.Post("source", "source", authorId = "owner", blocks = listOf(ReaderBlock.Paragraph("body", "Directory"))),
        ), kind = ReaderDocumentKind.THREAD_PAGE)
        val candidates = (0..4095).map { index -> ForumCatalogueCandidate("entry-$index", "Chapter $index", "pid-$index", "source", index,
            if (index == 4095) null else "pid-${index + 1}") }
        val page = ForumPageResult(book, "thread", 1, "owner", true, null, true, document,
            ForumThreadNavigation(book, "thread", "navigation", listOf(
                ForumNavigationEntry("page-1", "Page 1", "page-1", 1, 0, ForumSelectionRole.CANONICAL))),
            emptyList(), candidates, true, ForumCatalogueSource(ForumCatalogueSourceKind.FIRST, "source", "owner", 0, 1),
            ForumCoverEvidence.Absent, 1000)
        assertEquals(candidates, page.candidates)
        assertThrows(IllegalArgumentException::class.java) { page.copy(catalogueSource = null) }
        assertThrows(IllegalArgumentException::class.java) { page.copy(candidates = candidates.take(257), catalogueSource = null) }
        assertEquals(256, page.copy(candidates = candidates.take(256), catalogueSource = null).candidates.size)
        assertThrows(IllegalArgumentException::class.java) { page.copy(candidates = candidates + candidates.last()) }
    }
}
