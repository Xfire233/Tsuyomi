/*
 * SPDX-FileCopyrightText: 2026 Tsuyomi Contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package org.tsuyomi.android

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.tsuyomi.shared.model.BookIdentity
import org.tsuyomi.shared.sourcecontract.SourceBookSummary
import org.tsuyomi.source.extensionmanager.SourceFavoriteItemV1

class ModernSourceFavoriteRevisionTest {
    private val book = BookIdentity.Remote("fixture.source", "book-42")
    private fun item(revision: String?, identity: BookIdentity.Remote = book) =
        SourceFavoriteItemV1(SourceBookSummary(identity, "Title", null, null, "https://source.example/${identity.remoteBookId}"), null, revision)

    @Test
    fun firstObservationOnlyEstablishesBaselineAndSameRevisionStaysUnmarked() {
        val first = compareFavoriteRevisions(emptyMap(), listOf(item("r1")))
        assertEquals(mapOf(book to FavoriteRevision("r1", false)), first)
        assertEquals(first, compareFavoriteRevisions(first, listOf(item("r1"))))
    }

    @Test
    fun changedRevisionMarksAndMarkSurvivesLaterIdenticalOrUnlistedPulls() {
        val changed = compareFavoriteRevisions(mapOf(book to FavoriteRevision("r1", false)), listOf(item("r2")))
        assertEquals(FavoriteRevision("r2", true), changed[book])
        assertEquals(FavoriteRevision("r2", true), compareFavoriteRevisions(changed, listOf(item("r2")))[book])
        assertEquals(FavoriteRevision("r2", true), compareFavoriteRevisions(changed, listOf(item(null)))[book])
    }

    @Test
    fun acknowledgedBookMarksAgainOnlyForAFurtherChange() {
        val acknowledged = mapOf(book to FavoriteRevision("r2", false))
        assertEquals(FavoriteRevision("r2", false), compareFavoriteRevisions(acknowledged, listOf(item("r2")))[book])
        assertEquals(FavoriteRevision("r3", true), compareFavoriteRevisions(acknowledged, listOf(item("r3")))[book])
    }

    @Test
    fun removedBooksDropTheirStateAndUnlistedNewBooksStoreNothing() {
        val other = BookIdentity.Remote(book.sourceId, "other")
        val result = compareFavoriteRevisions(mapOf(book to FavoriteRevision("r1", true)), listOf(item(null, other)))
        assertTrue(result.isEmpty())
    }

    @Test
    fun storedStateRoundTripsAndIsScopedToCurrentSourceAndMirror() {
        val state = mapOf(book to FavoriteRevision("\uD83D\uDE80".repeat(256), true),
            BookIdentity.Remote(book.sourceId, "kept") to FavoriteRevision(null, true))
        val encoded = encodeFavoriteRevisions(state)
        assertEquals(state, decodeFavoriteRevisions(book.sourceId, encoded, state.keys))
        assertTrue(decodeFavoriteRevisions(book.sourceId, encoded, setOf(BookIdentity.Remote("fixture.other", "book-42"))).isEmpty())
        assertTrue(decodeFavoriteRevisions(book.sourceId, encoded, emptySet()).isEmpty())
        assertTrue(decodeFavoriteRevisions(book.sourceId, "", setOf(book)).isEmpty())
    }

    @Test(expected = IllegalArgumentException::class)
    fun duplicateStoredStateCannotChooseAnArbitraryRevision() {
        decodeFavoriteRevisions(book.sourceId,
            "[{\"bookId\":\"book-42\",\"revision\":\"a\",\"marked\":false},{\"bookId\":\"book-42\",\"revision\":\"b\",\"marked\":true}]", setOf(book))
    }
}
