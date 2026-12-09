/*
 * SPDX-FileCopyrightText: 2026 Tsuyomi Contributors
 * SPDX-License-Identifier: Apache-2.0
 */

package org.tsuyomi.core.database

import android.database.Cursor
import androidx.room.withTransaction
import androidx.sqlite.db.SimpleSQLiteQuery
import java.text.Normalizer
import java.time.Instant
import java.util.Locale
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import org.tsuyomi.core.database.room.BookEntity
import org.tsuyomi.core.database.room.BookIdentityRow
import org.tsuyomi.core.database.room.LibraryDao
import org.tsuyomi.core.database.room.LibraryEntryEntity
import org.tsuyomi.core.database.room.LocalBookTagEntity
import org.tsuyomi.core.database.room.ReadingProgressEntity
import org.tsuyomi.shared.model.BookIdentity
import org.tsuyomi.shared.librarydomain.LibraryBook
import org.tsuyomi.shared.librarydomain.LibraryEntry
import org.tsuyomi.shared.librarydomain.ReadingProgress
import org.tsuyomi.shared.librarydomain.LocalPublicationFormat
import org.tsuyomi.shared.librarydomain.LocalPublicationMetadata
import org.tsuyomi.shared.librarydomain.LocalTextHeading
import org.tsuyomi.shared.librarydomain.LocalTextParseOptions
import org.tsuyomi.shared.sourcecontract.MediaPurpose

internal class RoomLibraryCatalogStore(
    private val database: TsuyomiDatabase,
    private val dao: LibraryDao,
) {
    suspend fun saveBook(book: LibraryBook) {
        val entity = book.toEntity()
        if (dao.insertBook(entity) == -1L) {
            check(
                dao.updateBookByIdentityKey(
                    identityKey = entity.identityKey,
                    title = entity.title,
                    authorsJson = entity.authorsJson,
                    authorSortKey = entity.authorSortKey,
                    coverUrl = entity.coverUrl,
                    coverPurpose = entity.coverPurpose,
                    canonicalUrl = entity.canonicalUrl,
                    status = entity.status,
                    remoteTagsJson = entity.remoteTagsJson,
                    metadataUpdatedAtEpochSecond = entity.metadataUpdatedAtEpochSecond,
                    metadataUpdatedAtNano = entity.metadataUpdatedAtNano,
                    localFormat = entity.localFormat,
                    localOriginalSha256 = entity.localOriginalSha256,
                    localOriginalSizeBytes = entity.localOriginalSizeBytes,
                    localOriginalAvailable = entity.localOriginalAvailable,
                    localTxtOptionsJson = entity.localTxtOptionsJson,
                    localCoverResourceId = entity.localCoverResourceId,
                ) == 1,
            ) { "Could not update book metadata" }
        }
    }

    suspend fun ensureRetainedLibraryEntry(book: LibraryBook): Boolean = database.withTransaction {
        saveBook(book)
        dao.insertLibraryEntry(
            LibraryEntryEntity(
                identityKey = book.identity.storageKey,
                sourceId = (book.identity as? BookIdentity.Remote)?.sourceId,
                remoteBookId = (book.identity as? BookIdentity.Remote)?.remoteBookId,
                addedAtEpochSecond = book.addedAt.epochSecond,
                addedAtNano = book.addedAt.nano,
                rating = null,
                locallyPinned = false,
            ),
        ) != -1L
    }

    suspend fun book(identity: BookIdentity): LibraryBook? =
        dao.bookByIdentityKey(identity.storageKey)?.toDomain()

    suspend fun localPublications(): List<LibraryBook> = dao.localPublicationBooks().map(BookEntity::toDomain)

    suspend fun setLocalOriginalAvailable(identity: BookIdentity.Local, available: Boolean): Boolean = database.withTransaction {
        val current = dao.bookByIdentityKey(identity.storageKey) ?: return@withTransaction false
        if (current.origin != "local") return@withTransaction false
        dao.setLocalOriginalAvailable(identity.storageKey, available) == 1
    }

    /** A cover repair changes no unrelated metadata or reading state and cannot insert a deleted book. */
    suspend fun compareAndSetLocalCoverResourceId(
        identity: BookIdentity.Local,
        format: LocalPublicationFormat,
        originalSha256: String,
        originalSizeBytes: Long,
        expectedResourceId: String?,
        resourceId: String,
    ): Boolean = database.withTransaction {
        BookIdentity.requireCanonicalUuid(resourceId, "resourceId")
        expectedResourceId?.let { BookIdentity.requireCanonicalUuid(it, "expectedResourceId") }
        val updated = dao.compareAndSetLocalCoverResourceId(identity.storageKey, format.name, originalSha256, originalSizeBytes, expectedResourceId, resourceId)
        currentCoroutineContext().ensureActive()
        updated == 1
    }

    suspend fun deleteLocalPublication(identity: BookIdentity.Local): Boolean = database.withTransaction {
        val current = dao.bookByIdentityKey(identity.storageKey) ?: return@withTransaction false
        if (current.origin != "local") return@withTransaction false
        dao.deleteReaderBookmarksByIdentityKey(identity.storageKey)
        dao.deleteLocalPublicationBook(identity.storageKey) == 1
    }

    suspend fun libraryEntries(): List<LibraryEntry> = dao.libraryBooks().mapNotNull { entryFor(it.toIdentity()) }

    suspend fun readLaterEntries(): List<LibraryEntry> = dao.readLaterBooks().mapNotNull { entryFor(it.toIdentity()) }

    suspend fun readerHistoryEntries(): List<LibraryEntry> = dao.readerHistoryRows().mapNotNull { row ->
        val identity = row.toIdentity()
        val fallbackProgress = if (row.explicitVisit) null else {
            dao.progressByIdentityKey(identity.storageKey)?.toDomainOrNull(identity) ?: return@mapNotNull null
        }
        entryFor(
            identity = identity,
            readerVisitedAt = Instant.ofEpochSecond(row.visitedAtEpochSecond, row.visitedAtNano.toLong()),
            knownProgress = fallbackProgress,
        )
    }

    suspend fun readerHistoryEntry(identity: BookIdentity): LibraryEntry? {
        val visit = dao.readerHistoryByIdentityKey(identity.storageKey)
        val fallbackProgress = if (visit == null) {
            dao.progressByIdentityKey(identity.storageKey)?.toDomainOrNull(identity) ?: return null
        } else null
        val visitedAt = visit?.let { Instant.ofEpochSecond(it.lastVisitedAtEpochSecond, it.lastVisitedAtNano.toLong()) }
            ?: requireNotNull(fallbackProgress).updatedAt
        return entryFor(identity, visitedAt, fallbackProgress)
    }

    suspend fun libraryEntry(identity: BookIdentity): LibraryEntry? = entryFor(identity)

    suspend fun entriesFor(identities: List<BookIdentityRow>): List<LibraryEntry> =
        identities.mapNotNull { entryFor(it.toIdentity()) }

    internal suspend fun smartShelfEntriesFor(rows: List<SmartShelfMatchRow>): List<LibraryEntry> =
        rows.mapNotNull { row ->
            entryFor(
                identity = row.identity.toIdentity(),
                mirrorObservedAt = row.firstObservedAtEpochSecond?.let(Instant::ofEpochSecond),
                inActiveMirror = row.inActiveMirror,
            )
        }

    internal suspend fun activeMirrorEntries(activeOwners: Map<String, String>): List<LibraryEntry> {
        if (activeOwners.none { (sourceId, owner) -> sourceId.isNotBlank() && isQueryableMirrorOwner(owner) }) {
            return emptyList()
        }
        val context = currentCoroutineContext()
        return database.withTransaction {
            database.openHelper.writableDatabase.withSmartShelfTempTables(
                activeMirrorOwners = activeOwners,
                context = context,
            ) {
                database.openHelper.writableDatabase.query(ACTIVE_MIRROR_ENTRIES_QUERY).use { cursor ->
                    val entries = ArrayList<LibraryEntry>()
                    var currentKey: String? = null
                    var currentEntry: LibraryEntry? = null
                    var currentTags: LinkedHashSet<String>? = null
                    while (cursor.moveToNext()) {
                        context.ensureActive()
                        val key = cursor.getString(0)
                        if (key != currentKey) {
                            currentEntry?.let { entries += it.copy(localTags = currentTags.orEmpty()) }
                            currentKey = key
                            currentTags = linkedSetOf()
                            currentEntry = cursor.toActiveMirrorLibraryEntry()
                        }
                        if (!cursor.isNull(41)) {
                            currentTags?.add(cursor.getString(41))
                        }
                    }
                    currentEntry?.let { entries += it.copy(localTags = currentTags.orEmpty()) }
                    context.ensureActive()
                    entries
                }
            }
        }
    }

    private suspend fun entryFor(
        identity: BookIdentity,
        readerVisitedAt: Instant? = null,
        knownProgress: ReadingProgress? = null,
        mirrorObservedAt: Instant? = null,
        inActiveMirror: Boolean = false,
    ): LibraryEntry? {
        val stored = dao.bookByIdentityKey(identity.storageKey) ?: return null
        val domainBook = stored.toDomain()
        val entry = dao.libraryEntryByIdentityKey(identity.storageKey)
        if (entry == null && readerVisitedAt == null && !inActiveMirror) return null
        val remote = identity as? BookIdentity.Remote
        val availability = remote?.let { dao.sourceAvailability(it.sourceId)?.available == true } ?: false
        val tags = dao.localTagsByIdentityKey(identity.storageKey).mapTo(linkedSetOf()) { it.displayTag }
        val locallyPinned = entry?.locallyPinned ?: false
        val entryAddedAt = entry?.let { Instant.ofEpochSecond(it.addedAtEpochSecond, it.addedAtNano.toLong()) }
        val addedAt = when {
            locallyPinned && entryAddedAt != null -> entryAddedAt
            inActiveMirror -> mirrorObservedAt ?: entryAddedAt ?: domainBook.addedAt
            else -> entryAddedAt ?: domainBook.addedAt
        }
        return LibraryEntry(
            book = domainBook,
            libraryAddedAt = addedAt,
            rating = entry?.rating,
            readLater = entry?.readLater ?: false,
            progress = knownProgress ?: dao.progressByIdentityKey(identity.storageKey)?.toDomainOrNull(identity),
            localTags = tags,
            sourceAvailable = availability,
            reconciliation = null,
            readerVisitedAt = readerVisitedAt,
            localMembership = locallyPinned,
        )
    }

    suspend fun addToLibrary(book: LibraryBook): Boolean = database.withTransaction {
        saveBook(book)
        pinLibraryEntry(book.identity, book.addedAt)
    }

    suspend fun pinPreviewBook(identity: BookIdentity.Remote, title: String, author: String?, canonicalUrl: String?,
        now: Instant, admission: suspend () -> Unit): Boolean = database.withTransaction {
        admission()
        // INSERT OR IGNORE preserves authoritative metadata already known for this book.
        dao.insertBook(LibraryBook(identity, title, now, now, author = author, canonicalUrl = canonicalUrl).toEntity())
        val added = pinLibraryEntry(identity, now)
        admission()
        added
    }

    private suspend fun pinLibraryEntry(identity: BookIdentity, addedAt: Instant): Boolean {
        val inserted = dao.insertLibraryEntry(
            LibraryEntryEntity(
                identityKey = identity.storageKey,
                sourceId = (identity as? BookIdentity.Remote)?.sourceId,
                remoteBookId = (identity as? BookIdentity.Remote)?.remoteBookId,
                addedAtEpochSecond = addedAt.epochSecond,
                addedAtNano = addedAt.nano,
                rating = null,
            ),
        )
        return inserted != -1L || dao.pinLibraryEntryByIdentityKey(identity.storageKey) != 0
    }

    internal suspend fun ensurePinnedEntry(identity: BookIdentity, now: Instant = Instant.now()): LibraryEntryEntity =
        database.withTransaction {
            checkNotNull(dao.bookByIdentityKey(identity.storageKey)) { "Book is not in library" }
            val existing = dao.libraryEntryByIdentityKey(identity.storageKey)
            if (existing != null) {
                if (existing.locallyPinned) return@withTransaction existing
                dao.pinLibraryEntryByIdentityKey(identity.storageKey)
            } else {
                dao.insertLibraryEntry(
                    LibraryEntryEntity(
                        identityKey = identity.storageKey,
                        sourceId = (identity as? BookIdentity.Remote)?.sourceId,
                        remoteBookId = (identity as? BookIdentity.Remote)?.remoteBookId,
                        addedAtEpochSecond = now.epochSecond,
                        addedAtNano = now.nano,
                        rating = null,
                        locallyPinned = true,
                    ),
                )
            }
            checkNotNull(dao.libraryEntryByIdentityKey(identity.storageKey)?.takeIf { it.locallyPinned }) {
                "Book is not in library"
            }
        }

    private suspend fun ensureUnpinnedEntry(identity: BookIdentity, now: Instant = Instant.now()) {
        checkNotNull(dao.bookByIdentityKey(identity.storageKey)) { "Book is not in library" }
        if (dao.libraryEntryByIdentityKey(identity.storageKey) != null) return
        dao.insertLibraryEntry(
            LibraryEntryEntity(
                identityKey = identity.storageKey,
                sourceId = (identity as? BookIdentity.Remote)?.sourceId,
                remoteBookId = (identity as? BookIdentity.Remote)?.remoteBookId,
                addedAtEpochSecond = now.epochSecond,
                addedAtNano = now.nano,
                rating = null,
                locallyPinned = false,
            ),
        )
    }

    suspend fun removeFromLibrary(identity: BookIdentity): Boolean = database.withTransaction {
        if (dao.unpinLibraryEntryByIdentityKey(identity.storageKey) == 0) return@withTransaction false
        dao.deleteManualMembershipsByIdentityKey(identity.storageKey)
        true
    }

    suspend fun removeFromLibrary(identities: Set<BookIdentity>): Int = database.withTransaction {
        identities.count { identity ->
            if (dao.unpinLibraryEntryByIdentityKey(identity.storageKey) == 0) false else {
                dao.deleteManualMembershipsByIdentityKey(identity.storageKey)
                true
            }
        }
    }

    suspend fun reorderLibrary(identities: List<BookIdentity>) = database.withTransaction {
        val current = dao.libraryBooks().map(BookEntity::toIdentity)
        require(identities.size == current.size && identities.toSet() == current.toSet()) {
            "Library reorder must contain every current entry exactly once"
        }
        identities.forEachIndexed { index, identity ->
            check(dao.updateLibraryDisplayOrderByIdentityKey(identity.storageKey, index) == 1)
        }
    }

    suspend fun setRating(identity: BookIdentity, rating: Int?) = database.withTransaction {
        require(rating == null || rating in 1..5)
        if (dao.libraryEntryByIdentityKey(identity.storageKey) == null) {
            checkNotNull(dao.bookByIdentityKey(identity.storageKey)) { "Book is not in library" }
            if (rating == null) return@withTransaction
            ensureUnpinnedEntry(identity)
        }
        check(dao.updateRatingByIdentityKey(identity.storageKey, rating) == 1) { "Book is not in library" }
    }

    suspend fun setReadLater(identity: BookIdentity, readLater: Boolean) = database.withTransaction {
        if (dao.libraryEntryByIdentityKey(identity.storageKey) == null) {
            checkNotNull(dao.bookByIdentityKey(identity.storageKey)) { "Book is not in library" }
            if (!readLater) return@withTransaction
            ensureUnpinnedEntry(identity)
        }
        check(dao.updateReadLaterByIdentityKey(identity.storageKey, readLater) == 1) { "Book is not in library" }
    }

    suspend fun setLocalTags(identity: BookIdentity, tags: Collection<String>) = database.withTransaction {
        val existing = dao.libraryEntryByIdentityKey(identity.storageKey)
        val normalized = tags.mapNotNull { raw ->
            val key = normalizeTagKey(raw) ?: return@mapNotNull null
            val display = raw.trim().replace(Regex("\\s+"), " ")
            key to display
        }.distinctBy { it.first }
        require(normalized.size <= 64)
        if (existing == null) {
            checkNotNull(dao.bookByIdentityKey(identity.storageKey)) { "Book is not in library" }
            if (normalized.isNotEmpty()) {
                ensureUnpinnedEntry(identity)
            }
        }
        dao.deleteLocalTagsByIdentityKey(identity.storageKey)
        if (normalized.isNotEmpty()) {
            val remote = identity as? BookIdentity.Remote
            dao.insertLocalTags(normalized.map { (key, display) ->
                LocalBookTagEntity(identity.storageKey, remote?.sourceId, remote?.remoteBookId, key, display)
            })
        }
    }
}

private val ACTIVE_MIRROR_ENTRIES_QUERY = SimpleSQLiteQuery(
    """
    SELECT
        b.identity_key, b.origin, b.source_id, b.remote_book_id, b.publication_id,
        b.title, b.authors_json, b.author_sort_key, b.cover_url, b.cover_purpose,
        b.canonical_url, b.status, b.remote_tags_json,
        b.source_update_key, b.has_unread_update,
        b.added_at_epoch_second, b.added_at_nano,
        b.metadata_updated_at_epoch_second, b.metadata_updated_at_nano,
        b.local_format, b.local_original_sha256, b.local_original_size_bytes,
        b.local_original_available, b.local_txt_options_json, b.local_cover_resource_id,
        active_rm.first_observed_at_epoch_second,
        le.local_pin, le.added_at_epoch_second, le.added_at_nano, le.rating, le.read_later,
        COALESCE(sa.available, 0),
        rp.content_id, rp.revision, rp.block_id, rp.text_anchor_digest,
        rp.character_offset, rp.chapter_progress, rp.book_progress,
        rp.updated_at_epoch_second, rp.updated_at_nano,
        lbt.display_tag
    FROM (
        SELECT rmi.source_id, rmi.remote_book_id,
               MIN(rmi.first_observed_at_epoch_second) AS first_observed_at_epoch_second
        FROM remote_mirror_items rmi
        JOIN remote_mirror_bindings rmb
          ON rmb.source_id = rmi.source_id AND rmb.durable_owner = rmi.durable_owner
        JOIN temp.${SmartShelfQueryCompiler.ACTIVE_OWNERS_TABLE} ao
          ON ao.source_id = rmi.source_id AND ao.durable_owner = rmi.durable_owner
        WHERE rmb.frozen = 0
        GROUP BY rmi.source_id, rmi.remote_book_id
    ) active_rm
    JOIN books b
      ON b.origin = 'remote' AND b.source_id = active_rm.source_id AND b.remote_book_id = active_rm.remote_book_id
    LEFT JOIN library_entries le ON le.identity_key = b.identity_key
    LEFT JOIN source_availability sa ON sa.source_id = b.source_id
    LEFT JOIN reading_progress rp ON rp.identity_key = b.identity_key
    LEFT JOIN local_book_tags lbt ON lbt.identity_key = b.identity_key
    ORDER BY b.title COLLATE NOCASE, b.identity_key, lbt.normalized_tag
    """.trimIndent(),
)

private fun Cursor.toActiveMirrorLibraryEntry(): LibraryEntry {
    val bookEntity = BookEntity(
        identityKey = getString(0),
        origin = getString(1),
        sourceId = if (isNull(2)) null else getString(2),
        remoteBookId = if (isNull(3)) null else getString(3),
        publicationId = if (isNull(4)) null else getString(4),
        title = getString(5),
        authorsJson = getString(6),
        authorSortKey = if (isNull(7)) null else getBlob(7),
        coverUrl = if (isNull(8)) null else getString(8),
        coverPurpose = getString(9),
        canonicalUrl = if (isNull(10)) null else getString(10),
        status = if (isNull(11)) null else getString(11),
        remoteTagsJson = getString(12),
        legacySourceUpdateKey = if (isNull(13)) null else getString(13),
        legacyHasUnreadUpdate = getInt(14) != 0,
        addedAtEpochSecond = getLong(15),
        addedAtNano = getInt(16),
        metadataUpdatedAtEpochSecond = getLong(17),
        metadataUpdatedAtNano = getInt(18),
        localFormat = if (isNull(19)) null else getString(19),
        localOriginalSha256 = if (isNull(20)) null else getString(20),
        localOriginalSizeBytes = if (isNull(21)) null else getLong(21),
        localOriginalAvailable = if (isNull(22)) null else getInt(22) != 0,
        localTxtOptionsJson = if (isNull(23)) null else getString(23),
        localCoverResourceId = if (isNull(24)) null else getString(24),
    )
    val domainBook = bookEntity.toDomain()
    val identity = domainBook.identity
    val localMembership = !isNull(26) && getInt(26) == 1
    val entryAddedAt = if (!isNull(27) && !isNull(28)) {
        Instant.ofEpochSecond(getLong(27), getInt(28).toLong())
    } else null
    val libraryAddedAt = when {
        localMembership && entryAddedAt != null -> entryAddedAt
        !isNull(25) -> Instant.ofEpochSecond(getLong(25))
        entryAddedAt != null -> entryAddedAt
        else -> domainBook.addedAt
    }
    val progress = if (isNull(32)) null else {
        val remote = identity as? BookIdentity.Remote
        ReadingProgressEntity(
            identityKey = identity.storageKey,
            sourceId = remote?.sourceId,
            remoteBookId = remote?.remoteBookId,
            contentId = getString(32),
            revision = if (isNull(33)) null else getString(33),
            blockId = if (isNull(34)) null else getString(34),
            textAnchorDigest = if (isNull(35)) null else getString(35),
            characterOffset = if (isNull(36)) null else getInt(36),
            chapterProgress = if (isNull(37)) null else getDouble(37),
            bookProgress = if (isNull(38)) null else getDouble(38),
            updatedAtEpochSecond = getLong(39),
            updatedAtNano = getInt(40),
        ).toDomainOrNull(identity)
    }
    return LibraryEntry(
        book = domainBook,
        libraryAddedAt = libraryAddedAt,
        rating = if (isNull(29)) null else getInt(29),
        readLater = !isNull(30) && getInt(30) != 0,
        progress = progress,
        localTags = emptySet(),
        sourceAvailable = getInt(31) != 0,
        reconciliation = null,
        readerVisitedAt = null,
        localMembership = localMembership,
    )
}

private fun LibraryBook.toEntity(): BookEntity {
    val canonicalAuthors = canonicalStringSet(authors.ifEmpty { author?.let(::setOf).orEmpty() })
    val remote = identity as? BookIdentity.Remote
    val local = localPublication
    return BookEntity(
        identityKey = identity.storageKey,
        origin = if (remote != null) "remote" else "local",
        sourceId = remote?.sourceId,
        remoteBookId = remote?.remoteBookId,
        publicationId = (identity as? BookIdentity.Local)?.publicationId,
        title = title,
        authorsJson = encodeStringSet(canonicalAuthors),
        authorSortKey = authorSortKey(canonicalAuthors),
        coverUrl = coverUrl,
        coverPurpose = coverPurpose.name,
        canonicalUrl = canonicalUrl,
        status = status,
        remoteTagsJson = encodeStringSet(canonicalStringSet(remoteTags)),
        legacySourceUpdateKey = null,
        legacyHasUnreadUpdate = false,
        addedAtEpochSecond = addedAt.epochSecond,
        addedAtNano = addedAt.nano,
        metadataUpdatedAtEpochSecond = metadataUpdatedAt.epochSecond,
        metadataUpdatedAtNano = metadataUpdatedAt.nano,
        localFormat = local?.format?.name,
        localOriginalSha256 = local?.originalSha256,
        localOriginalSizeBytes = local?.originalSizeBytes,
        localOriginalAvailable = local?.originalAvailable,
        localTxtOptionsJson = local?.txtOptions?.toStorageJson(),
        localCoverResourceId = local?.coverResourceId,
    )
}

internal fun BookEntity.toIdentity(): BookIdentity = when (origin) {
    "remote" -> BookIdentity.Remote(requireNotNull(sourceId), requireNotNull(remoteBookId)).also { check(publicationId == null) }
    "local" -> BookIdentity.Local(requireNotNull(publicationId)).also { check(sourceId == null && remoteBookId == null) }
    else -> error("Invalid stored book origin")
}.also { check(it.storageKey == identityKey) }

internal fun BookIdentityRow.toIdentity(): BookIdentity = storedIdentity(identityKey, origin, sourceId, remoteBookId)

internal fun org.tsuyomi.core.database.room.ReaderHistoryRow.toIdentity(): BookIdentity =
    storedIdentity(identityKey, origin, sourceId, remoteBookId)

private fun storedIdentity(identityKey: String, origin: String, sourceId: String?, remoteBookId: String?): BookIdentity =
    when (origin) {
        "remote" -> BookIdentity.Remote(requireNotNull(sourceId), requireNotNull(remoteBookId))
        "local" -> BookIdentity.Local(identityKey.substringAfter(':')).also { check(sourceId == null && remoteBookId == null) }
        else -> error("Invalid stored book origin")
    }.also { check(it.storageKey == identityKey) }

internal fun BookEntity.toDomain(): LibraryBook {
    val authors = decodeStringSet(authorsJson)
    val identity = toIdentity()
    val localPublication = if (identity is BookIdentity.Local) {
        val format = LocalPublicationFormat.valueOf(requireNotNull(localFormat))
        check((format == LocalPublicationFormat.TXT) == (localTxtOptionsJson != null))
        LocalPublicationMetadata(
            format = format,
            originalSha256 = requireNotNull(localOriginalSha256),
            originalSizeBytes = requireNotNull(localOriginalSizeBytes),
            originalAvailable = requireNotNull(localOriginalAvailable),
            coverResourceId = localCoverResourceId,
            txtOptions = if (format == LocalPublicationFormat.TXT) {
                requireNotNull(localTxtOptionsJson).parseTextOptions()
            } else null,
        )
    } else {
        check(localFormat == null && localOriginalSha256 == null && localOriginalSizeBytes == null && localOriginalAvailable == null && localTxtOptionsJson == null && localCoverResourceId == null)
        null
    }
    return LibraryBook(
        identity = identity,
        title = title,
        author = authors.firstOrNull(),
        authors = authors,
        coverUrl = coverUrl,
        coverPurpose = MediaPurpose.valueOf(coverPurpose),
        canonicalUrl = canonicalUrl,
        status = status,
        remoteTags = decodeStringSet(remoteTagsJson),
        localPublication = localPublication,
        addedAt = Instant.ofEpochSecond(addedAtEpochSecond, addedAtNano.toLong()),
        metadataUpdatedAt = Instant.ofEpochSecond(metadataUpdatedAtEpochSecond, metadataUpdatedAtNano.toLong()),
    )
}

private fun LocalTextParseOptions.toStorageJson(): String = JsonObject(
    mapOf(
        "charsetName" to (charsetName?.let(::JsonPrimitive) ?: JsonNull),
        "headingSelections" to JsonArray(headingSelections.map { heading ->
            JsonObject(
                mapOf(
                    "paragraphOrdinal" to JsonPrimitive(heading.paragraphOrdinal),
                    "title" to JsonPrimitive(heading.title),
                ),
            )
        }),
        "paragraphsPerSection" to JsonPrimitive(paragraphsPerSection),
    ),
).toString()

private fun String.parseTextOptions(): LocalTextParseOptions {
    val root = storageJson.parseToJsonElement(this) as? JsonObject ?: error("Invalid TXT options")
    require(root.keys == setOf("charsetName", "headingSelections", "paragraphsPerSection")) { "Invalid TXT options fields" }
    val charsetElement = requireNotNull(root["charsetName"])
    val charsetName = if (charsetElement == JsonNull) null else {
        (charsetElement as? JsonPrimitive)?.takeIf { it.isString }?.content ?: error("Invalid TXT charset")
    }
    val headings = (root["headingSelections"] as? JsonArray ?: error("Invalid TXT headings" )).map { item ->
        val heading = item as? JsonObject ?: error("Invalid TXT heading")
        require(heading.keys == setOf("paragraphOrdinal", "title")) { "Invalid TXT heading fields" }
        val ordinal = (heading["paragraphOrdinal"] as? JsonPrimitive)?.takeIf { !it.isString }
            ?.content?.toIntOrNull() ?: error("Invalid TXT heading ordinal")
        val title = (heading["title"] as? JsonPrimitive)?.takeIf { it.isString }?.content
            ?: error("Invalid TXT heading title")
        LocalTextHeading(ordinal, title)
    }
    val perSection = (root["paragraphsPerSection"] as? JsonPrimitive)?.takeIf { !it.isString }
        ?.content?.toIntOrNull() ?: error("Invalid TXT section size")
    return LocalTextParseOptions(charsetName, headings, perSection)
}

private val storageJson = Json

internal fun normalizeRemoteTagFilter(raw: String): String? =
    Normalizer.normalize(raw, Normalizer.Form.NFKC).replace(Regex("\\s+"), " ").trim().takeIf(String::isNotEmpty)

internal fun normalizeTagKey(raw: String): String? =
    normalizeRemoteTagFilter(raw)?.lowercase(Locale.ROOT)

private fun canonicalStringSet(values: Collection<String>): Set<String> = values.mapNotNull(::normalizeRemoteTagFilter)
    .distinct().sortedWith(::compareUnicodeScalars).toCollection(linkedSetOf())

private fun compareUnicodeScalars(left: String, right: String): Int {
    val leftPoints = left.codePoints().iterator()
    val rightPoints = right.codePoints().iterator()
    while (leftPoints.hasNext() && rightPoints.hasNext()) {
        val comparison = leftPoints.nextInt().compareTo(rightPoints.nextInt())
        if (comparison != 0) return comparison
    }
    return leftPoints.hasNext().compareTo(rightPoints.hasNext())
}

private fun encodeStringSet(values: Set<String>): String = storageJson.encodeToString(
    JsonArray.serializer(),
    JsonArray(values.map(::JsonPrimitive)),
)

private fun decodeStringSet(value: String): Set<String> = runCatching {
    storageJson.parseToJsonElement(value).let { it as JsonArray }.mapTo(linkedSetOf()) { (it as JsonPrimitive).content }
}.getOrDefault(emptySet())

private fun authorSortKey(authors: Set<String>): ByteArray? {
    if (authors.isEmpty()) return null
    val bytes = ArrayList<Byte>()
    authors.forEach { author ->
        author.lowercase(Locale.ROOT).toByteArray(Charsets.UTF_8).forEach { byte ->
            if (byte == 0.toByte()) {
                bytes += 0
                bytes += 0xFF.toByte()
            } else {
                bytes += byte
            }
        }
        bytes += 0
        bytes += 0
    }
    return bytes.toByteArray()
}
