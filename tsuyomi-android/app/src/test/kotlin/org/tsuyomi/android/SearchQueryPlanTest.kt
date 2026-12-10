/*
 * SPDX-FileCopyrightText: 2026 Tsuyomi Contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package org.tsuyomi.android

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.tsuyomi.feature.search.SearchDraft
import org.tsuyomi.shared.sourcecontract.SourceAuthorReference
import org.tsuyomi.shared.sourcecontract.SourceSearchDescriptor
import org.tsuyomi.shared.sourcecontract.SourceSearchKind
import org.tsuyomi.source.extensionmanager.WENKU8_SOURCE_ID

class SearchQueryPlanTest {
    private val wenku8 = SourceSearchDescriptor(
        sourceId = WENKU8_SOURCE_ID,
        queryKinds = listOf(
            SourceSearchKind.KEYWORD,
            SourceSearchKind.TITLE,
            SourceSearchKind.AUTHOR,
            SourceSearchKind.BOOK_ID,
            SourceSearchKind.BOOK_URL,
        ),
        filters = emptyList(),
        authorRequiresId = false,
        directoryAvailable = true,
    )
    private val esj = SourceSearchDescriptor(
        sourceId = "org.tsuyomi.esjzone",
        queryKinds = listOf(SourceSearchKind.KEYWORD, SourceSearchKind.TAG),
        filters = emptyList(),
        authorRequiresId = false,
        directoryAvailable = true,
    )
    private val yamibo = SourceSearchDescriptor(
        sourceId = "org.tsuyomi.yamibo",
        queryKinds = listOf(SourceSearchKind.KEYWORD, SourceSearchKind.TITLE, SourceSearchKind.FULL_TEXT, SourceSearchKind.AUTHOR),
        filters = emptyList(),
        authorRequiresId = true,
        directoryAvailable = true,
    )
    private val idOnly = SourceSearchDescriptor(
        sourceId = "org.tsuyomi.idonly",
        queryKinds = listOf(SourceSearchKind.BOOK_ID),
        filters = emptyList(),
        authorRequiresId = false,
        directoryAvailable = false,
    )

    @Test
    fun unbound_author_search_maps_forum_sources_to_keyword_with_mode_note() {
        val draft = SearchDraft(query = "林川", kind = SourceSearchKind.AUTHOR)
        assertFalse(usesAuthorKeywordFallback(wenku8, draft))
        assertNull(searchSourceModeNote(wenku8, draft))
        assertEquals(listOf(SourceSearchKind.AUTHOR), initialSearchKinds(wenku8, draft))

        assertTrue(usesAuthorKeywordFallback(esj, draft))
        assertEquals(AUTHOR_KEYWORD_MODE_NOTE, searchSourceModeNote(esj, draft))
        assertEquals(listOf(SourceSearchKind.KEYWORD), initialSearchKinds(esj, draft))

        assertTrue(usesAuthorKeywordFallback(yamibo, draft))
        assertEquals(AUTHOR_KEYWORD_MODE_NOTE, searchSourceModeNote(yamibo, draft))
        assertEquals(listOf(SourceSearchKind.KEYWORD), initialSearchKinds(yamibo, draft))

        assertFalse(usesAuthorKeywordFallback(idOnly, draft))
        assertNull(searchSourceModeNote(idOnly, draft))
    }

    @Test
    fun bound_poster_uid_combines_uid_and_keyword_for_matching_forum_source_only_and_invalidated_stops() {
        val bound = SearchDraft(
            query = "搬运组",
            kind = SourceSearchKind.AUTHOR,
            authorReference = SourceAuthorReference(yamibo.sourceId, "42", "搬运组"),
        )
        assertTrue(usesBoundAuthorWithKeyword(yamibo, bound))
        assertFalse(usesAuthorKeywordFallback(yamibo, bound))
        assertEquals(AUTHOR_UID_AND_KEYWORD_MODE_NOTE, searchSourceModeNote(yamibo, bound))
        assertEquals(listOf(SourceSearchKind.AUTHOR, SourceSearchKind.KEYWORD), initialSearchKinds(yamibo, bound))

        val futureForum = yamibo.copy(sourceId = "org.tsuyomi.futureforum")
        val futureBound = bound.copy(authorReference = SourceAuthorReference(futureForum.sourceId, "u-99", "原创作者"))
        assertTrue(usesBoundAuthorWithKeyword(futureForum, futureBound))
        assertEquals(listOf(SourceSearchKind.AUTHOR, SourceSearchKind.KEYWORD), initialSearchKinds(futureForum, futureBound))

        val authorIdOnly = yamibo.copy(queryKinds = listOf(SourceSearchKind.AUTHOR))
        assertFalse(usesBoundAuthorWithKeyword(authorIdOnly, bound))
        assertNull(searchSourceModeNote(authorIdOnly, bound))
        assertEquals(listOf(SourceSearchKind.AUTHOR), initialSearchKinds(authorIdOnly, bound))

        assertFalse(usesBoundAuthorWithKeyword(futureForum, bound))
        assertFalse(usesAuthorKeywordFallback(futureForum, bound))
        assertFalse(usesBoundAuthorWithKeyword(esj, bound))
        assertFalse(usesAuthorKeywordFallback(esj, bound))

        val invalidated = bound.copy(query = "另一位作者", authorBindingInvalid = true)
        assertFalse(usesBoundAuthorWithKeyword(yamibo, invalidated))
        assertFalse(usesAuthorKeywordFallback(yamibo, invalidated))
        assertFalse(usesAuthorKeywordFallback(esj, invalidated))
        assertNull(searchSourceModeNote(yamibo, invalidated))
    }

    @Test
    fun default_keyword_stays_single_leg_for_all_sources_including_wenku8() {
        val keyword = SearchDraft(query = "林川", kind = SourceSearchKind.KEYWORD)
        assertEquals(listOf(SourceSearchKind.KEYWORD), initialSearchKinds(wenku8, keyword))
        assertEquals(listOf(SourceSearchKind.KEYWORD), initialSearchKinds(esj, keyword))
        assertEquals(listOf(SourceSearchKind.KEYWORD), initialSearchKinds(yamibo, keyword))

        val explicitTitle = SearchDraft(query = "林川", kind = SourceSearchKind.TITLE)
        assertEquals(listOf(SourceSearchKind.TITLE), initialSearchKinds(wenku8, explicitTitle))
    }
}
