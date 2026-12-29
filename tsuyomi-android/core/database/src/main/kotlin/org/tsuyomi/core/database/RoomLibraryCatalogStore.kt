/*
 * SPDX-FileCopyrightText: 2026 Tsuyomi Contributors
 * SPDX-License-Identifier: Apache-2.0
 */

package org.tsuyomi.core.database

import androidx.room.withTransaction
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
import org.tsuyomi.shared.model.BookIdentity
import org.tsuyomi.shared.librarydomain.LibraryBook
import org.tsuyomi.shared.librarydomain.LibraryEntry
import org.tsuyomi.shared.librarydomain.LocalPublicationFormat
import org.tsuyomi.shared.librarydomain.LocalPublicationMetadata
import org.tsuyomi.shared.librarydomain.LocalTextHeading
import org.tsuyomi.shared.librarydomain.LocalTextParseOptions
import org.tsuyomi.shared.sourcecontract.MediaPurpose

internal const val LIBRARY_BIND_LIMIT = 900
private const val ENTRY_BATCH_SIZE = 256

internal data class LibraryMatch(
    val key: String,
    val inActiveMirror: Boolean = false,
    val firstObservedAtEpochSecond: Long? = null,
    val history: Boolean = false,
    val visitedAt: Instant? = null,
    val updateMatch: Boolean? = null,
)

internal class RoomLibraryCatalogStore(
    private val database: TsuyomiDatabase,
    private val dao: LibraryDao,
) {
    suspend fun saveBook(book: LibraryBook) {
        val entity = book.toEntity()
        database.withTransaction {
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

    suspend fun libraryEntries(): List<LibraryEntry> = database.withTransaction {
        entriesFor(dao.libraryKeys().map { LibraryMatch(it) })
    }

    suspend fun readLaterEntries(): List<LibraryEntry> = database.withTransaction {
        entriesFor(dao.readLaterKeys().map { LibraryMatch(it) })
    }

    suspend fun readerHistoryEntries(): List<LibraryEntry> = database.withTransaction {
        entriesFor(dao.readerHistoryRows().map { row ->
            LibraryMatch(row.identityKey, history = true, visitedAt = if (row.explicitVisit) {
                Instant.ofEpochSecond(row.visitedAtEpochSecond, row.visitedAtNano.toLong())
            } else null)
        })
    }

    suspend fun readerHistoryEntry(identity: BookIdentity): LibraryEntry? = database.withTransaction {
        val remote = identity as? BookIdentity.Remote
        val visit = dao.readerHistoryByIdentityKey(identity.storageKey)?.let {
            if (it.sourceId != remote?.sourceId || it.remoteBookId != remote?.remoteBookId) return@withTransaction null
            Instant.ofEpochSecond(it.lastVisitedAtEpochSecond, it.lastVisitedAtNano.toLong())
        }
        entriesFor(listOf(LibraryMatch(identity.storageKey, history = true, visitedAt = visit))).singleOrNull()
    }

    suspend fun libraryEntry(identity: BookIdentity): LibraryEntry? = database.withTransaction {
        entriesFor(listOf(LibraryMatch(identity.storageKey))).singleOrNull()
    }

    internal suspend fun activeMirrorEntries(activeOwners: Map<String, String>): List<LibraryEntry> {
        if (activeOwners.none { (sourceId, owner) -> sourceId.isNotBlank() && isQueryableMirrorOwner(owner) }) {
            return emptyList()
        }
        val context = currentCoroutineContext()
        return database.withTransaction {
            val db = database.openHelper.writableDatabase
            val matches = db.withSmartShelfTempTables(activeMirrorOwners = activeOwners, context = context) {
                db.libraryMatches(SmartShelfQueryCompiler.activeMirrorQuery, context)
            }
            entriesFor(matches)
        }
    }

    /** The caller holds the selection transaction. Only the ordered keys determine output order. */
    internal suspend fun entriesFor(matches: List<LibraryMatch>): List<LibraryEntry> {
        val context = currentCoroutineContext()
        val result = ArrayList<LibraryEntry>(matches.size)
        // Bound wide book/locator rows separately from the maximum SQLite argument budget.
        for (start in matches.indices step ENTRY_BATCH_SIZE) {
            context.ensureActive()
            val batch = matches.subList(start, minOf(start + ENTRY_BATCH_SIZE, matches.size))
            val keys = batch.map { it.key }
            val books = dao.libraryRows(keys).associateBy { it.book.identityKey }
            val progress = dao.progressRows(keys).associateBy { it.identityKey }
            val tags = HashMap<String, LinkedHashSet<String>>()
            for (tag in dao.tagRows(keys)) tags.getOrPut(tag.identityKey) { linkedSetOf() }.add(tag.displayTag)
            for (match in batch) {
                context.ensureActive()
                val row = books[match.key] ?: continue
                if (row.pinned == null && !match.history && !match.inActiveMirror) continue
                val book = row.book.toDomain()
                val position = progress[match.key]?.toDomainOrNull(book.identity)
                // Only a validated locator can substitute for an absent explicit visit.
                val visit = if (match.history) match.visitedAt ?: position?.updatedAt ?: continue else null
                val localDate = row.entrySecond?.let { Instant.ofEpochSecond(it, requireNotNull(row.entryNano).toLong()) }
                val observed = match.firstObservedAtEpochSecond?.let(Instant::ofEpochSecond)
                result += LibraryEntry(
                    book = book,
                    libraryAddedAt = localDate ?: observed ?: book.addedAt,
                    rating = row.rating,
                    readLater = row.readLater == true,
                    progress = position,
                    localTags = tags[match.key].orEmpty(),
                    sourceAvailable = row.available == true,
                    reconciliation = null,
                    readerVisitedAt = visit,
                    localMembership = row.pinned == true,
                    smartUpdateMatch = match.updateMatch,
                )
            }
        }
        return result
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
        val insertedEntry = dao.insertLibraryEntry(
            LibraryEntryEntity(
                identityKey = identity.storageKey,
                sourceId = identity.sourceId,
                remoteBookId = identity.remoteBookId,
                addedAtEpochSecond = now.epochSecond,
                addedAtNano = now.nano,
                rating = null,
            ),
        )
        val pinnedEntry = insertedEntry != -1L || dao.pinLibraryEntryByIdentityKey(identity.storageKey) != 0
        admission()
        pinnedEntry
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
        val current = dao.libraryKeys()
        require(identities.size == current.size && identities.mapTo(hashSetOf()) { it.storageKey } == current.toSet()) {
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
