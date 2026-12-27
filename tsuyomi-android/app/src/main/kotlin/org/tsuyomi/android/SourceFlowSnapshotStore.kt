/*
 * SPDX-FileCopyrightText: 2026 Tsuyomi Contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package org.tsuyomi.android

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import org.tsuyomi.shared.model.BookIdentity
import org.tsuyomi.shared.sourcecontract.SourceBookSummary
import org.tsuyomi.shared.sourcecontract.SourceChapter

data class SourceFlowSnapshot(
    val book: SourceBookSummary,
    val chapter: SourceChapter?,
    val handoverGeneration: String? = null,
    val fragment: String? = null,
    val selectionId: String? = null,
)

/** Non-secret navigation target. Content and progress remain in their dedicated stores. */
class SourceFlowSnapshotStore(private val dataStore: DataStore<Preferences>) {
    /** Publish a single complete selection, never a transient book without its known chapter. */
    suspend fun saveBook(
        book: SourceBookSummary,
        handoverGeneration: String? = null,
        chapter: SourceChapter? = null,
        fragment: String? = null,
        selectionId: String? = null,
        current: () -> Boolean = { true },
    ) {
        dataStore.edit { values ->
            if (!current()) return@edit
            values[SourceId] = book.identity.sourceId
            values[RemoteBookId] = book.identity.remoteBookId
            putOptional(values, HandoverGeneration, handoverGeneration)
            values[BookTitle] = book.title
            putOptional(values, BookAuthor, book.author)
            putOptional(values, AuthorReferenceId, book.authorReference?.id)
            putOptional(values, AuthorReferenceName, book.authorReference?.name)
            putOptional(values, CoverUrl, book.coverUrl)
            values[CoverPurpose] = book.coverPurpose.name
            values[CanonicalUrl] = book.canonicalUrl
            putOptional(values, ChapterId, chapter?.chapterId)
            putOptional(values, ChapterTitle, chapter?.title)
            putOptional(values, ChapterUrl, chapter?.url)
            putOptional(values, ChapterFragment, fragment)
            putOptional(values, SelectionId, selectionId)
            if (!current()) throw kotlinx.coroutines.CancellationException("Navigation target retired")
        }
    }

    suspend fun read(sourceId: String): SourceFlowSnapshot? = dataStore.data.map { values ->
        if (values[SourceId] != sourceId) return@map null
        val remoteBookId = values[RemoteBookId] ?: return@map null
        val title = values[BookTitle] ?: return@map null
        val canonicalUrl = values[CanonicalUrl] ?: return@map null
        val book = SourceBookSummary(
            identity = BookIdentity.Remote(sourceId, remoteBookId),
            title = title,
            author = values[BookAuthor],
            coverUrl = values[CoverUrl],
            coverPurpose = values[CoverPurpose]?.let(org.tsuyomi.shared.sourcecontract.MediaPurpose::valueOf)
                ?: org.tsuyomi.shared.sourcecontract.MediaPurpose.SOURCE_AUTHENTICATED,
            canonicalUrl = canonicalUrl,
            authorReference = values[AuthorReferenceName]?.let { name ->
                org.tsuyomi.shared.sourcecontract.SourceAuthorReference(sourceId, values[AuthorReferenceId], name)
            },
        )
        val chapterId = values[ChapterId]
        val chapter = if (chapterId == null) null else SourceChapter(
            chapterId = chapterId,
            title = values[ChapterTitle] ?: return@map null,
            url = values[ChapterUrl] ?: return@map null,
        )
        SourceFlowSnapshot(book, chapter, values[HandoverGeneration], values[ChapterFragment], values[SelectionId])
    }.first()

    suspend fun removeSource(sourceId: String) {
        dataStore.edit { values ->
            if (values[SourceId] == sourceId) {
                listOf(SourceId, RemoteBookId, BookTitle, BookAuthor, CoverUrl, CoverPurpose, CanonicalUrl,
                    ChapterId, ChapterTitle, ChapterUrl, ChapterFragment, SelectionId,
                    AuthorReferenceId, AuthorReferenceName, HandoverGeneration).forEach(values::remove)
            }
        }
    }

    private fun putOptional(values: androidx.datastore.preferences.core.MutablePreferences, key: Preferences.Key<String>, value: String?) {
        if (value == null) values.remove(key) else values[key] = value
    }

    private companion object {
        val SourceId = stringPreferencesKey("source_flow_source_id")
        val RemoteBookId = stringPreferencesKey("source_flow_remote_book_id")
        val HandoverGeneration = stringPreferencesKey("source_flow_handover_generation")
        val BookTitle = stringPreferencesKey("source_flow_book_title")
        val BookAuthor = stringPreferencesKey("source_flow_book_author")
        val AuthorReferenceId = stringPreferencesKey("source_flow_author_reference_id")
        val AuthorReferenceName = stringPreferencesKey("source_flow_author_reference_name")
        val CoverUrl = stringPreferencesKey("source_flow_cover_url")
        val CoverPurpose = stringPreferencesKey("source_flow_cover_purpose")
        val CanonicalUrl = stringPreferencesKey("source_flow_canonical_url")
        val ChapterId = stringPreferencesKey("source_flow_chapter_id")
        val ChapterTitle = stringPreferencesKey("source_flow_chapter_title")
        val ChapterUrl = stringPreferencesKey("source_flow_chapter_url")
        val ChapterFragment = stringPreferencesKey("source_flow_chapter_fragment")
        val SelectionId = stringPreferencesKey("source_flow_selection_id")
    }
}
