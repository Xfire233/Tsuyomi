/*
 * SPDX-FileCopyrightText: 2026 Tsuyomi Contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package org.tsuyomi.shared.backup

import java.time.Instant
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertTrue
import org.tsuyomi.shared.locator.DocumentIdentity
import org.tsuyomi.shared.librarydomain.LocalPublicationFormat
import org.tsuyomi.shared.librarydomain.LocalTextHeading
import org.tsuyomi.shared.librarydomain.LocalTextParseOptions
import org.tsuyomi.shared.locator.LocatorPrecision
import org.tsuyomi.shared.locator.ReaderLocator
import org.tsuyomi.shared.locator.bookmarkPositionKey
import org.tsuyomi.shared.model.BookIdentity
import org.tsuyomi.shared.sourcecontract.MediaPurpose

class TransferCodecTest {
    @Test
    fun cover_purpose_survives_transfer_and_durable_import_plan_without_authority() {
        val instant = Instant.parse("2026-08-08T00:00:00Z")
        for (purpose in MediaPurpose.entries) {
            val book = TransferBook(BookIdentity.Remote("org.tsuyomi.wenku8", "cover"), "Cover",
                coverUrl = "https://images.example.org/cover.png", updatedAt = instant, coverPurpose = purpose)
            val encoded = TransferCodec.encode(TransferSnapshot(instant, listOf(book), emptyList()))
            assertTrue("\"coverPurpose\":\"${purpose.wireValue}\"" in encoded.decodeToString())
            val plan = assertIs<ImportParseResult.Ready>(TransferCodec.parse(encoded)).plan
            assertEquals(book, plan.books.single())
            assertEquals(book, ImportPlanCodec.decode(ImportPlanCodec.encode(plan)).getOrThrow().books.single())
            for (field in listOf("allowedOrigins", "cookies", "authorization", "permissions")) {
                val widened = encoded.decodeToString().replace("\"title\":", "\"$field\":[],\"title\":")
                assertEquals("invalid-book", assertIs<ImportParseResult.Fatal>(TransferCodec.parse(widened.encodeToByteArray())).safeCode)
            }
        }
    }

    @Test
    fun absent_legacy_cover_purpose_stays_private_and_current_values_are_strict() {
        val instant = Instant.parse("2026-08-08T00:00:00Z")
        val book = TransferBook(BookIdentity.Remote("org.tsuyomi.wenku8", "cover"), "Cover",
            coverUrl = "https://images.example.org/cover.png", updatedAt = instant)
        val encoded = TransferCodec.encode(TransferSnapshot(instant, listOf(book), emptyList())).decodeToString()
        val absent = encoded.replace(",\"coverPurpose\":\"source-authenticated\"", "")
        assertEquals(MediaPurpose.SOURCE_AUTHENTICATED,
            assertIs<ImportParseResult.Ready>(TransferCodec.parse(absent.encodeToByteArray())).plan.books.single().coverPurpose)
        val legacy = """{"format":"tsuyomi-transfer","version":1,"createdAt":"$instant","library":[{"identity":{"sourceId":"org.tsuyomi.wenku8","remoteBookId":"cover"},"title":"Cover","coverUrl":"https://images.example.org/cover.png","updatedAt":"$instant"}],"shelves":[]}"""
        assertEquals(MediaPurpose.SOURCE_AUTHENTICATED,
            assertIs<ImportParseResult.Ready>(TransferCodec.parse(legacy.encodeToByteArray())).plan.books.single().coverPurpose)
        assertEquals("invalid-book", assertIs<ImportParseResult.Fatal>(TransferCodec.parse(
            legacy.replace("\"title\":", "\"coverPurpose\":\"public\",\"title\":").encodeToByteArray())).safeCode)
        for (invalid in listOf("\"PUBLIC\"", "\"unknown\"", "null", "true", "{}")) {
            val malformed = encoded.replace("\"coverPurpose\":\"source-authenticated\"", "\"coverPurpose\":$invalid")
            assertEquals("invalid-book", assertIs<ImportParseResult.Fatal>(TransferCodec.parse(malformed.encodeToByteArray())).safeCode)
        }
        val noCover = encoded.replace("\"coverUrl\":\"https://images.example.org/cover.png\",", "")
        assertEquals("invalid-book", assertIs<ImportParseResult.Fatal>(TransferCodec.parse(noCover.encodeToByteArray())).safeCode)
    }

    @Test
    fun hikari_cover_urls_cannot_invent_public_purpose_or_portable_permissions() {
        val plan = assertIs<ImportParseResult.Ready>(TransferCodec.parse(hikari(
            """{"bookshelf":{"items":[{"aid":"1","title":"Cover","coverUrl":"https://images.example.org/cover.png","coverPurpose":"public","allowedOrigins":["https://images.example.org"]}]},"auth":{"cookies":"private-secret"}}""",
        ))).plan
        assertEquals(MediaPurpose.SOURCE_AUTHENTICATED, plan.books.single().coverPurpose)
        val persisted = ImportPlanCodec.encode(plan).decodeToString()
        assertTrue("private-secret" !in persisted && "allowedOrigins" !in persisted)
        assertEquals(MediaPurpose.SOURCE_AUTHENTICATED,
            ImportPlanCodec.decode(persisted.encodeToByteArray()).getOrThrow().books.single().coverPurpose)
    }

    @Test
    fun deterministic_export_orders_books_sets_and_shelves() {
        val instant = Instant.parse("2026-08-08T00:00:00Z")
        val first = TransferBook(BookIdentity.Remote("org.tsuyomi.wenku8", "1"), "一", setOf("乙", "甲"), updatedAt = instant)
        val second = TransferBook(BookIdentity.Remote("org.tsuyomi.wenku8", "2"), "二", updatedAt = instant)
        val snapshot = TransferSnapshot(instant, listOf(second, first), listOf(TransferShelf("b", "B", position = 2), TransferShelf("a", "A", position = 1)))

        assertContentEquals(TransferCodec.encode(snapshot), TransferCodec.encode(snapshot.copy(library = listOf(first, second))))
        val parsed = assertIs<ImportParseResult.Ready>(TransferCodec.parse(TransferCodec.encode(snapshot)))
        assertEquals(listOf("1", "2"), parsed.plan.books.map { assertIs<BookIdentity.Remote>(it.identity).remoteBookId })
        assertEquals(listOf("a", "b"), parsed.plan.shelves.map { it.id })
    }

    @Test
    fun exporter_emits_v6_and_all_legacy_inputs_remain_closed_and_pinned() {
        val instant = Instant.parse("2026-08-08T00:00:00Z")
        val encoded = TransferCodec.encode(TransferSnapshot(instant, emptyList(), emptyList())).decodeToString()
        val pinned = TransferCodec.encode(
            TransferSnapshot(instant, listOf(TransferBook(BookIdentity.Remote("org.tsuyomi.wenku8", "pinned"), "Pinned", updatedAt = instant)), emptyList()),
        ).decodeToString()
        assertTrue("\"version\":6" in encoded)
        assertTrue("\"localPin\":true" in pinned)
        assertTrue("\"bookmarks\":[]" in pinned)

        val widenedV1 = """{"format":"tsuyomi-transfer","version":1,"createdAt":"2026-08-08T00:00:00Z","library":[{"identity":{"sourceId":"org.tsuyomi.wenku8","remoteBookId":"1"},"title":"A","updatedAt":"2026-08-08T00:00:00Z","completedChapterIds":["chapter"]}],"shelves":[]}""".encodeToByteArray()
        val v1 = """{"format":"tsuyomi-transfer","version":1,"createdAt":"2026-08-08T00:00:00Z","library":[{"identity":{"sourceId":"org.tsuyomi.wenku8","remoteBookId":"1"},"title":"A","updatedAt":"2026-08-08T00:00:00Z"}],"shelves":[]}""".encodeToByteArray()
        val v2 = """{"format":"tsuyomi-transfer","version":2,"createdAt":"2026-08-08T00:00:00Z","library":[{"identity":{"sourceId":"org.tsuyomi.wenku8","remoteBookId":"2"},"title":"B","updatedAt":"2026-08-08T00:00:00Z","completedChapterIds":[]}],"shelves":[]}""".encodeToByteArray()
        val v3 = """{"format":"tsuyomi-transfer","version":3,"createdAt":"2026-08-08T00:00:00Z","library":[{"identity":{"sourceId":"org.tsuyomi.wenku8","remoteBookId":"3"},"title":"C","updatedAt":"2026-08-08T00:00:00Z","completedChapterIds":[],"localPin":true}],"shelves":[]}""".encodeToByteArray()
        val widenedV3 = """{"format":"tsuyomi-transfer","version":3,"createdAt":"2026-08-08T00:00:00Z","library":[{"identity":{"sourceId":"org.tsuyomi.wenku8","remoteBookId":"3"},"title":"C","updatedAt":"2026-08-08T00:00:00Z","completedChapterIds":[],"localPin":true,"bookmarkedChapterIds":[]}],"shelves":[]}""".encodeToByteArray()
        val v4 = """{"format":"tsuyomi-transfer","version":4,"createdAt":"2026-08-08T00:00:00Z","library":[{"identity":{"sourceId":"org.tsuyomi.wenku8","remoteBookId":"4"},"title":"D","updatedAt":"2026-08-08T00:00:00Z","completedChapterIds":[],"localPin":true,"bookmarkedChapterIds":["chapter-4"]}],"shelves":[]}""".encodeToByteArray()
        val widenedV4 = """{"format":"tsuyomi-transfer","version":4,"createdAt":"2026-08-08T00:00:00Z","library":[{"identity":{"sourceId":"org.tsuyomi.wenku8","remoteBookId":"4"},"title":"D","updatedAt":"2026-08-08T00:00:00Z","completedChapterIds":[],"localPin":true,"bookmarkedChapterIds":[],"bookmarks":[]}],"shelves":[]}""".encodeToByteArray()
        val dualV3 = """{"format":"tsuyomi-transfer","version":3,"createdAt":"2026-08-08T00:00:00Z","library":[],"shelves":[],"preferences":{"reader":{"flow":"dual"}}}""".encodeToByteArray()
        val v5 = """{"format":"tsuyomi-transfer","version":5,"createdAt":"2026-08-08T00:00:00Z","library":[{"identity":{"sourceId":"org.tsuyomi.wenku8","remoteBookId":"5"},"title":"E","updatedAt":"2026-08-08T00:00:00Z","localPin":false,"bookmarks":[{"document":{"sourceId":"org.tsuyomi.wenku8","remoteBookId":"5","contentId":"chapter-5","revision":"rev-1"},"blockId":"block-1","textAnchorDigest":"${"a".repeat(64)}","characterOffset":42,"capturedAt":"2026-08-08T00:00:00Z"}]}],"shelves":[]}""".encodeToByteArray()

        assertEquals("invalid-book", assertIs<ImportParseResult.Fatal>(TransferCodec.parse(widenedV1)).safeCode)
        assertTrue(assertIs<ImportParseResult.Ready>(TransferCodec.parse(v1)).plan.books.single().localPin)
        assertTrue(assertIs<ImportParseResult.Ready>(TransferCodec.parse(v2)).plan.books.single().localPin)
        assertTrue(assertIs<ImportParseResult.Ready>(TransferCodec.parse(v3)).plan.books.single().localPin)
        val legacyBookmark = assertIs<ImportParseResult.Ready>(TransferCodec.parse(v4)).plan.books.single().bookmarks.single()
        assertEquals("chapter-4", legacyBookmark.document.contentId)
        assertEquals(0.0, legacyBookmark.chapterProgress)
        assertEquals(LocatorPrecision.DEGRADED, legacyBookmark.precision)
        assertEquals("invalid-book", assertIs<ImportParseResult.Fatal>(TransferCodec.parse(widenedV3)).safeCode)
        assertEquals("invalid-book", assertIs<ImportParseResult.Fatal>(TransferCodec.parse(widenedV4)).safeCode)
        assertEquals("invalid-reader-preferences", assertIs<ImportParseResult.Fatal>(TransferCodec.parse(dualV3)).safeCode)
        val semanticV5 = assertIs<ImportParseResult.Ready>(TransferCodec.parse(v5)).plan.books.single()
        assertEquals(BookIdentity.Remote("org.tsuyomi.wenku8", "5"), semanticV5.identity)
        assertEquals(false, semanticV5.localPin)
        assertEquals(DocumentIdentity(semanticV5.identity, "chapter-5", "rev-1"), semanticV5.bookmarks.single().document)
        assertEquals(LocatorPrecision.EXACT, semanticV5.bookmarks.single().precision)
        assertEquals(null, semanticV5.localPublication)
        listOf(v1, v2, v3, v4, v5).forEach { legacy ->
            val origin = legacy.decodeToString().replace("\"identity\":{", "\"identity\":{\"origin\":\"remote\",")
            assertEquals("invalid-book", assertIs<ImportParseResult.Fatal>(TransferCodec.parse(origin.encodeToByteArray())).safeCode)
            val localMetadata = legacy.decodeToString().replace("\"title\":", "\"localPublication\":{},\"title\":")
            assertEquals("invalid-book", assertIs<ImportParseResult.Fatal>(TransferCodec.parse(localMetadata.encodeToByteArray())).safeCode)
        }
    }

    @Test
    fun current_transfer_preserves_explicit_unpinned_state_and_rejects_unpinned_shelf_memberships() {
        val instant = Instant.parse("2026-08-08T00:00:00Z")
        val snapshot = TransferSnapshot(
            instant,
            listOf(TransferBook(BookIdentity.Remote("org.tsuyomi.wenku8", "unpinned"), "保留元数据", localPin = false, updatedAt = instant)),
            emptyList(),
        )
        val encoded = TransferCodec.encode(snapshot).decodeToString()
        val missingLocalPin = encoded.replace("\"localPin\":false,", "")
        val stringLocalPin = encoded.replace("\"localPin\":false", "\"localPin\":\"false\"")
        val unpinnedShelfMembership = encoded.replace("\"updatedAt\":", "\"shelfIds\":[\"manual\"],\"updatedAt\":")

        assertTrue("\"localPin\":false" in encoded)
        assertEquals(false, assertIs<ImportParseResult.Ready>(TransferCodec.parse(encoded.encodeToByteArray())).plan.books.single().localPin)
        assertEquals("invalid-book", assertIs<ImportParseResult.Fatal>(TransferCodec.parse(missingLocalPin.encodeToByteArray())).safeCode)
        assertEquals("invalid-book", assertIs<ImportParseResult.Fatal>(TransferCodec.parse(stringLocalPin.encodeToByteArray())).safeCode)
        assertEquals("invalid-book", assertIs<ImportParseResult.Fatal>(TransferCodec.parse(unpinnedShelfMembership.encodeToByteArray())).safeCode)
        assertFailsWith<IllegalArgumentException> {
            TransferCodec.encode(snapshot.copy(library = listOf(snapshot.library.single().copy(shelfIds = setOf("manual")))))
        }
    }

    @Test
    fun v2_rejects_whitespace_only_completed_chapter_ids() {
        val bytes = """{"format":"tsuyomi-transfer","version":2,"createdAt":"2026-08-08T00:00:00Z","library":[{"identity":{"sourceId":"org.tsuyomi.wenku8","remoteBookId":"1"},"title":"A","updatedAt":"2026-08-08T00:00:00Z","completedChapterIds":["   "]}],"shelves":[]}""".encodeToByteArray()
        assertEquals("invalid-book", assertIs<ImportParseResult.Fatal>(TransferCodec.parse(bytes)).safeCode)
    }

    @Test
    fun v2_requires_completed_chapter_ids_to_be_an_array_of_strings() {
        val objectValue = """{"format":"tsuyomi-transfer","version":2,"createdAt":"2026-08-08T00:00:00Z","library":[{"identity":{"sourceId":"org.tsuyomi.wenku8","remoteBookId":"1"},"title":"A","updatedAt":"2026-08-08T00:00:00Z","completedChapterIds":{}}],"shelves":[]}""".encodeToByteArray()
        val numericValue = """{"format":"tsuyomi-transfer","version":2,"createdAt":"2026-08-08T00:00:00Z","library":[{"identity":{"sourceId":"org.tsuyomi.wenku8","remoteBookId":"1"},"title":"A","updatedAt":"2026-08-08T00:00:00Z","completedChapterIds":[123]}],"shelves":[]}""".encodeToByteArray()

        assertEquals("invalid-book", assertIs<ImportParseResult.Fatal>(TransferCodec.parse(objectValue)).safeCode)
        assertEquals("invalid-book", assertIs<ImportParseResult.Fatal>(TransferCodec.parse(numericValue)).safeCode)
    }

    @Test
    fun v1_retains_historical_whitespace_array_values() {
        val bytes = """{"format":"tsuyomi-transfer","version":1,"createdAt":"2026-08-08T00:00:00Z","library":[{"identity":{"sourceId":"org.tsuyomi.wenku8","remoteBookId":"1"},"title":"A","updatedAt":"2026-08-08T00:00:00Z","authors":[" "]}],"shelves":[]}""".encodeToByteArray()

        assertEquals(setOf(" "), assertIs<ImportParseResult.Ready>(TransferCodec.parse(bytes)).plan.books.single().authors)
    }

    @Test
    fun transfer_string_sets_reject_non_arrays_non_strings_empty_values_and_duplicates() {
        fun bookWithField(field: String, rawJsonValue: String): ByteArray =
            """{"format":"tsuyomi-transfer","version":6,"createdAt":"2026-08-08T00:00:00Z","library":[{"identity":{"origin":"remote","sourceId":"org.tsuyomi.wenku8","remoteBookId":"1"},"title":"A","localPin":true,"updatedAt":"2026-08-08T00:00:00Z","bookmarks":[],$field:$rawJsonValue}],"shelves":[{"id":"shelf-1","name":"Shelf"}]}""".encodeToByteArray()

        for (field in listOf("\"authors\"", "\"remoteTags\"", "\"localTags\"", "\"shelfIds\"")) {
            for (invalid in listOf("null", "true", "123", "\"text\"", "{}", "[123]", "[true]", "[null]", "[\"\"]", "[\"dup\",\"dup\"]")) {
                assertEquals(
                    "invalid-book",
                    assertIs<ImportParseResult.Fatal>(TransferCodec.parse(bookWithField(field, invalid))).safeCode,
                    "$field=$invalid",
                )
            }
        }
        val oversizedCodePoints = "\"${"😀".repeat(65)}\""
        assertEquals(
            "invalid-book",
            assertIs<ImportParseResult.Fatal>(TransferCodec.parse(bookWithField("\"localTags\"", "[$oversizedCodePoints]"))).safeCode,
        )
    }

    @Test
    fun current_reader_preferences_round_trip_without_breaking_legacy_absence() {
        val instant = Instant.parse("2026-08-08T00:00:00Z")
        val preferences = PortableReaderPreferences(
            flow = "dual",
            fontScale = 1.25,
            lineHeight = 1.8,
            theme = "warmGray",
            horizontalMargin = 32.0,
            paragraphSpacing = 16.0,
            lockPortrait = true,
            progressVisible = false,
            immersive = true,
            keepAwake = false,
            volumePaging = false,
            fontFamily = "serif",
            fontWeight = 500,
            letterSpacing = 0.15,
            firstLineIndent = 1.5,
            verticalMargin = 36.0,
            textAlignment = "justify",
            foregroundColor = "#112233",
            backgroundColor = "#AABBCC",
        )
        val snapshot = TransferSnapshot(instant, emptyList(), emptyList(), preferences)

        val parsed = assertIs<ImportParseResult.Ready>(TransferCodec.parse(TransferCodec.encode(snapshot)))

        assertEquals(preferences, parsed.plan.readerPreferences)
        val legacy = """{"format":"tsuyomi-transfer","version":1,"createdAt":"2026-08-08T00:00:00Z","library":[],"shelves":[],"preferences":{"reader":{"flow":"scroll"}}}""".encodeToByteArray()
        assertEquals(null, assertIs<ImportParseResult.Ready>(TransferCodec.parse(legacy)).plan.readerPreferences?.volumePaging)
    }

    @Test
    fun legacy_v4_rejects_invalid_typography_and_missing_chapter_bookmark_records() {
        val malformedPreferences = listOf(
            "{\"reader\":{\"fontWeight\":300}}",
            "{\"reader\":{\"fontWeight\":600}}",
            "{\"reader\":{\"letterSpacing\":0.21}}",
            "{\"reader\":{\"firstLineIndent\":-0.1}}",
            "{\"reader\":{\"verticalMargin\":65}}",
            "{\"reader\":{\"textAlignment\":\"left\"}}",
            "{\"reader\":{\"foregroundColor\":\"#abcdef\"}}",
        )
        malformedPreferences.forEach { preferences ->
            val bytes = """{"format":"tsuyomi-transfer","version":4,"createdAt":"2026-08-08T00:00:00Z","library":[],"shelves":[],"preferences":$preferences}""".encodeToByteArray()
            assertEquals("invalid-reader-preferences", assertIs<ImportParseResult.Fatal>(TransferCodec.parse(bytes)).safeCode)
        }
        val missingLegacyBookmarks = """{"format":"tsuyomi-transfer","version":4,"createdAt":"2026-08-08T00:00:00Z","library":[{"identity":{"sourceId":"org.tsuyomi.wenku8","remoteBookId":"1"},"title":"A","updatedAt":"2026-08-08T00:00:00Z","completedChapterIds":[],"localPin":true}],"shelves":[]}""".encodeToByteArray()
        assertEquals("invalid-book", assertIs<ImportParseResult.Fatal>(TransferCodec.parse(missingLegacyBookmarks)).safeCode)
    }

    @Test
    fun current_transfer_round_trips_exact_locator_bookmarks_and_rejects_invalid_locator_records() {
        val instant = Instant.parse("2026-08-08T00:00:00Z")
        val identity = BookIdentity.Remote("org.tsuyomi.wenku8", "semantic")
        val first = ReaderLocator(
            document = DocumentIdentity(identity, "chapter-7", "rev-1"),
            blockId = "block-3",
            textAnchorDigest = "a".repeat(64),
            characterOffset = 12,
            chapterProgress = 0.2,
            bookProgress = 0.1,
            capturedAt = instant,
        )
        val second = first.copy(characterOffset = 13, capturedAt = instant.plusSeconds(1))
        val snapshot = TransferSnapshot(instant, listOf(TransferBook(identity, "精确书签", updatedAt = instant, bookmarks = listOf(second, first))), emptyList())
        val encoded = TransferCodec.encode(snapshot)
        val parsed = assertIs<ImportParseResult.Ready>(TransferCodec.parse(encoded)).plan.books.single()

        assertEquals(listOf(first, second).sortedBy(ReaderLocator::bookmarkPositionKey), parsed.bookmarks)
        val missingBookmarks = encoded.decodeToString().replace("\"bookmarks\":[", "\"invalidBookmarks\":[").encodeToByteArray()
        assertEquals("invalid-book", assertIs<ImportParseResult.Fatal>(TransferCodec.parse(missingBookmarks)).safeCode)
        val mismatchedDocument = encoded.decodeToString().replace(
            "\"book\":{\"origin\":\"remote\",\"sourceId\":\"org.tsuyomi.wenku8\",\"remoteBookId\":\"semantic\"}",
            "\"book\":{\"origin\":\"remote\",\"sourceId\":\"other.source\",\"remoteBookId\":\"semantic\"}",
        ).encodeToByteArray()
        val numericCapture = encoded.decodeToString().replace("\"capturedAt\":\"$instant\"", "\"capturedAt\":1").encodeToByteArray()
        assertEquals("invalid-book", assertIs<ImportParseResult.Fatal>(TransferCodec.parse(mismatchedDocument)).safeCode)
        assertEquals("invalid-book", assertIs<ImportParseResult.Fatal>(TransferCodec.parse(numericCapture)).safeCode)
        assertFailsWith<IllegalArgumentException> {
            TransferCodec.encode(snapshot.copy(library = listOf(snapshot.library.single().copy(bookmarks = listOf(first, first.copy(capturedAt = instant.plusSeconds(2)))))))
        }
    }

    @Test
    fun v6_round_trips_local_identity_metadata_and_semantic_bookmarks_without_private_handles() {
        val instant = Instant.parse("2026-08-08T00:00:00Z")
        val identity = BookIdentity.Local("f2b8ef64-9375-4fc1-b7c9-274b4beafed1")
        val publication = TransferLocalPublicationMetadata(
            format = LocalPublicationFormat.EPUB,
            originalSha256 = "a".repeat(64),
            originalSizeBytes = 1234,
            coverResourceId = "4637570b-1109-48ba-8a1b-256e868ca14c",
        )
        val bookmark = ReaderLocator(
            document = DocumentIdentity(identity, "spine-3"),
            blockId = "paragraph-7",
            characterOffset = 12,
            capturedAt = instant,
        )
        val progress = TransferProgress(chapterId = "spine-3", characterOffset = 12, updatedAt = instant, revision = "normalized-section-sha256")
        val snapshot = TransferSnapshot(
            instant,
            listOf(TransferBook(identity, "本地书", updatedAt = instant, progress = progress, bookmarks = listOf(bookmark), localPublication = publication)),
            emptyList(),
        )

        val encoded = TransferCodec.encode(snapshot).decodeToString()
        val restored = assertIs<ImportParseResult.Ready>(TransferCodec.parse(encoded.encodeToByteArray())).plan.books.single()

        assertTrue("\"origin\":\"local\"" in encoded)
        assertTrue("\"publicationId\":\"${identity.publicationId}\"" in encoded)
        assertTrue("\"localPublication\"" in encoded)
        assertTrue("\"originalAvailable\"" !in encoded)
        assertTrue("content://" !in encoded)
        assertTrue("providerUri" !in encoded && "filePath" !in encoded && "grant" !in encoded)
        assertEquals(identity, restored.identity)
        assertEquals(publication, restored.localPublication)
        assertEquals(bookmark, restored.bookmarks.single())
        assertEquals(progress, restored.progress)
        for (invalidRevision in listOf("null", "42", "\"\"", "\"${"a".repeat(257)}\"")) {
            val invalid = encoded.replace("\"revision\":\"${progress.revision}\"", "\"revision\":$invalidRevision")
            assertEquals("invalid-book", assertIs<ImportParseResult.Fatal>(TransferCodec.parse(invalid.encodeToByteArray())).safeCode)
        }
        assertFailsWith<IllegalArgumentException> {
            TransferBook(identity, "缺少原书指纹", updatedAt = instant)
        }
        assertFailsWith<IllegalArgumentException> {
            TransferLocalPublicationMetadata(LocalPublicationFormat.TXT, "A".repeat(64), 1)
        }
    }

    @Test
    fun txt_v6_round_trips_canonical_options_cover_and_recovery_plan_deterministically() {
        val instant = Instant.parse("2026-10-07T00:00:00Z")
        val identity = BookIdentity.Local("f2b8ef64-9375-4fc1-b7c9-274b4beafed1")
        val options = LocalTextParseOptions("GB18030", listOf(LocalTextHeading(0, "序章"), LocalTextHeading(42, "第二节 😀")), 256)
        val metadata = TransferLocalPublicationMetadata(LocalPublicationFormat.TXT, "a".repeat(64), 4096, options, "4637570b-1109-48ba-8a1b-256e868ca14c")
        val local = TransferBook(identity, "TXT", updatedAt = instant, localPublication = metadata)
        val remote = TransferBook(BookIdentity.Remote("fixture.source", "remote"), "Remote", updatedAt = instant)
        val snapshot = TransferSnapshot(instant, listOf(local, remote), emptyList())
        val encoded = TransferCodec.encode(snapshot)
        assertContentEquals(encoded, TransferCodec.encode(snapshot.copy(library = listOf(remote, local))))
        assertContentEquals(encoded, TransferCodec.encodeBounded(snapshot))
        val parsed = assertIs<ImportParseResult.Ready>(TransferCodec.parse(encoded))
        assertEquals(metadata, parsed.plan.books.single { it.identity == identity }.localPublication)
        assertContentEquals(encoded, TransferCodec.encode(TransferSnapshot(instant, parsed.plan.books, parsed.plan.shelves)))
        assertEquals(parsed.plan, ImportPlanCodec.decode(ImportPlanCodec.encode(parsed.plan)).getOrThrow())
        val automatic = local.copy(localPublication = metadata.copy(txtOptions = LocalTextParseOptions()))
        assertEquals(automatic.localPublication, assertIs<ImportParseResult.Ready>(TransferCodec.parse(TransferCodec.encode(snapshot.copy(library = listOf(automatic))))).plan.books.single().localPublication)
    }

    @Test
    fun txt_v6_rejects_noncanonical_options_and_nonportable_cover_or_original_fields() {
        val options = """{"charsetName":null,"headingSelections":[{"paragraphOrdinal":0,"title":"序章"},{"paragraphOrdinal":42,"title":"第二节"}],"paragraphsPerSection":256}"""
        val valid = """{"format":"tsuyomi-transfer","version":6,"createdAt":"2026-10-07T00:00:00Z","library":[{"identity":{"origin":"local","publicationId":"f2b8ef64-9375-4fc1-b7c9-274b4beafed1"},"localPublication":{"format":"txt","originalSha256":"${"a".repeat(64)}","originalSizeBytes":4096,"txtOptions":$options},"title":"TXT","localPin":false,"updatedAt":"2026-10-07T00:00:00Z","bookmarks":[]}],"shelves":[]}"""
        assertIs<ImportParseResult.Ready>(TransferCodec.parse(valid.encodeToByteArray()))
        val invalid = listOf(
            valid.replace("\"txtOptions\"", "\"missingOptions\""),
            valid.replace("\"format\":\"txt\"", "\"format\":\"epub\""),
            valid.replace("\"charsetName\":null", "\"charsetName\":\"utf-8\""),
            valid.replace("\"paragraphOrdinal\":42", "\"paragraphOrdinal\":0"),
            valid.replace("\"paragraphOrdinal\":0", "\"paragraphOrdinal\":43"),
            valid.replace("\"paragraphOrdinal\":42", "\"paragraphOrdinal\":\"42\""),
            valid.replace("\"paragraphsPerSection\":256", "\"paragraphsPerSection\":0"),
            valid.replace("\"paragraphsPerSection\":256", "\"paragraphsPerSection\":4097"),
            valid.replace("\"paragraphsPerSection\":256", "\"paragraphsPerSection\":\"256\""),
            valid.replace("\"title\":\"序章\"", "\"title\":\" \""),
            valid.replace("\"charsetName\":null", "\"charsetName\":null,\"permission\":true"),
        ) + listOf(
            "\"originalAvailable\":true", "\"providerUri\":\"content://provider/book\"",
            "\"filePath\":\"/private/book.txt\"", "\"coverResourceId\":\"content://provider/cover\"",
            "\"coverResourceId\":null", "\"coverResourceId\":\"4637570B-1109-48BA-8A1B-256E868CA14C\"",
        ).map { field -> valid.replace("\"originalSizeBytes\":4096", "\"originalSizeBytes\":4096,$field") }
        invalid.forEach { bytes -> assertEquals("invalid-book", assertIs<ImportParseResult.Fatal>(TransferCodec.parse(bytes.encodeToByteArray())).safeCode) }
        assertFailsWith<IllegalArgumentException> { TransferLocalPublicationMetadata(LocalPublicationFormat.TXT, "a".repeat(64), 1) }
        assertFailsWith<IllegalArgumentException> { TransferLocalPublicationMetadata(LocalPublicationFormat.EPUB, "a".repeat(64), 1, LocalTextParseOptions()) }
    }

    @Test
    fun read_later_round_trips_and_defaults_false_when_absent() {
        val instant = Instant.parse("2026-08-08T00:00:00Z")
        val marked = TransferSnapshot(
            instant,
            listOf(
                TransferBook(
                    BookIdentity.Remote("org.tsuyomi.wenku8", "later"),
                    "稍后再读",
                    readLater = true,
                    updatedAt = instant,
                ),
            ),
            emptyList(),
        )
        val roundTrip = assertIs<ImportParseResult.Ready>(TransferCodec.parse(TransferCodec.encode(marked)))
        assertTrue(roundTrip.plan.books.single().readLater)

        val legacy = """{"format":"tsuyomi-transfer","version":1,"createdAt":"2026-08-08T00:00:00Z","library":[{"identity":{"sourceId":"org.tsuyomi.wenku8","remoteBookId":"legacy"},"title":"旧备份","updatedAt":"2026-08-08T00:00:00Z"}],"shelves":[]}""".encodeToByteArray()
        val legacyPlan = assertIs<ImportParseResult.Ready>(TransferCodec.parse(legacy)).plan
        assertEquals(false, legacyPlan.books.single().readLater)
    }

    @Test
    fun exactCompletedChapterSetRoundTripsAndLegacyAbsenceStaysEmpty() {
        val instant = Instant.parse("2026-08-08T00:00:00Z")
        val snapshot = TransferSnapshot(
            instant,
            listOf(
                TransferBook(
                    identity = BookIdentity.Remote("org.tsuyomi.wenku8", "completed"),
                    title = "章节完成状态",
                    updatedAt = instant,
                    completedChapterIds = setOf("chapter-5", "chapter-2"),
                ),
            ),
            emptyList(),
        )

        val roundTrip = assertIs<ImportParseResult.Ready>(TransferCodec.parse(TransferCodec.encode(snapshot)))
        assertEquals(setOf("chapter-2", "chapter-5"), roundTrip.plan.books.single().completedChapterIds)

        val legacy = """{"format":"tsuyomi-transfer","version":1,"createdAt":"2026-08-08T00:00:00Z","library":[{"identity":{"sourceId":"org.tsuyomi.wenku8","remoteBookId":"legacy-completed"},"title":"旧备份","updatedAt":"2026-08-08T00:00:00Z"}],"shelves":[]}""".encodeToByteArray()
        assertTrue(assertIs<ImportParseResult.Ready>(TransferCodec.parse(legacy)).plan.books.single().completedChapterIds.isEmpty())
    }

    @Test
    fun duplicate_identity_is_fatal_before_mutation() {
        val bytes = """{"format":"tsuyomi-transfer","version":1,"createdAt":"2026-08-08T00:00:00Z","library":[{"identity":{"sourceId":"org.tsuyomi.wenku8","remoteBookId":"1"},"title":"A","updatedAt":"2026-08-08T00:00:00Z"},{"identity":{"sourceId":"org.tsuyomi.wenku8","remoteBookId":"1"},"title":"B","updatedAt":"2026-08-08T00:00:00Z"}],"shelves":[]}""".encodeToByteArray()
        assertEquals("duplicate-book-identity", assertIs<ImportParseResult.Fatal>(TransferCodec.parse(bytes)).safeCode)
    }

    @Test
    fun invalid_reader_preferences_return_a_fatal_parse_result() {
        val malformedPreferences = listOf(
            "[]",
            "{\"unknown\":true}",
            "{\"reader\":[]}",
            "{\"reader\":{\"unknown\":true}}",
            "{\"reader\":{\"flow\":\"continuous\"}}",
            "{\"reader\":{\"flow\":1}}",
            "{\"reader\":{\"fontScale\":9.0}}",
            "{\"reader\":{\"fontScale\":\"1.2\"}}",
            "{\"reader\":{\"lineHeight\":0.4}}",
            "{\"reader\":{\"lineHeight\":true}}",
            "{\"reader\":{\"theme\":\"neon\"}}",
            "{\"reader\":{\"theme\":false}}",
            "{\"reader\":{\"horizontalMargin\":60.0}}",
            "{\"reader\":{\"paragraphSpacing\":-1.0}}",
            "{\"reader\":{\"volumePaging\":\"false\"}}",
            "{\"reader\":{\"lockPortrait\":1}}",
        )

        malformedPreferences.forEach { preferences ->
            val bytes = """{"format":"tsuyomi-transfer","version":1,"createdAt":"2026-08-08T00:00:00Z","library":[],"shelves":[],"preferences":$preferences}""".encodeToByteArray()
            assertEquals(
                "invalid-reader-preferences",
                assertIs<ImportParseResult.Fatal>(TransferCodec.parse(bytes)).safeCode,
                preferences,
            )
        }
    }

    @Test
    fun hikari_import_redacts_credentials_and_maps_all_supported_identities() {
        val bytes = """{"format":"hikari_novel_backup","schemaVersion":1,"createdAt":"2026-08-08T00:00:00Z","payload":{"auth":{"cookies":{"session":"secret"}},"bookshelf":{"folders":[{"id":"fav","name":"收藏"}],"items":[{"aid":"123","title":"文库"},{"aid":"esj:456","title":"ESJ"},{"aid":"yamibo:789","title":"百合会"}]},"readingData":{"readHistory":[{"aid":"123","cid":"9","location":12,"progress":0.5}]},"readerSettings":{"flow":"paged","fontScale":1.2}}}""".encodeToByteArray()
        val result = assertIs<ImportParseResult.Ready>(TransferCodec.parse(bytes))
        assertEquals(setOf("org.tsuyomi.wenku8", "org.tsuyomi.esjzone", "org.tsuyomi.yamibo"), result.plan.books.mapTo(hashSetOf()) { assertIs<BookIdentity.Remote>(it.identity).sourceId })
        assertTrue(result.plan.warnings.any { it.safeCode == "credential-field-skipped" && it.fieldName == "payload.auth.cookies" })
        assertTrue(result.plan.warnings.none { it.toString().contains("secret") })
        assertEquals("paged", result.plan.readerPreferences?.flow)
        assertTrue(result.plan.books.all { it.localPin })
    }

    @Test
    fun hikari_eink_flags_are_read_independently_from_optional_sections() {
        val readerOnly = assertIs<ImportParseResult.Ready>(
            TransferCodec.parse(hikari("""{"readerSettings":{"readerEInkMode":true}}""")),
        ).plan
        val browsingOnly = assertIs<ImportParseResult.Ready>(
            TransferCodec.parse(hikari("""{"appSettings":{"browsingEInkMode":true}}""")),
        ).plan
        val readerWinsOverExplicitBrowsingFalse = assertIs<ImportParseResult.Ready>(
            TransferCodec.parse(hikari("""{"appSettings":{"browsingEInkMode":false},"readerSettings":{"readerEInkMode":true}}""")),
        ).plan

        assertTrue(readerOnly.forceManualEInk)
        assertTrue(browsingOnly.forceManualEInk)
        assertTrue(readerWinsOverExplicitBrowsingFalse.forceManualEInk)
    }
    @Test
    fun parser_enforces_byte_bound_and_strict_utf8_before_json() {
        assertEquals("transfer-too-large", assertIs<ImportParseResult.Fatal>(TransferCodec.parse(ByteArray(MAX_TRANSFER_BYTES + 1))).safeCode)
        assertEquals("invalid-utf8", assertIs<ImportParseResult.Fatal>(TransferCodec.parse(byteArrayOf(0xC3.toByte(), 0x28))).safeCode)
    }

    @Test
    fun normalized_import_plan_round_trips_recovery_sidecars_deterministically() {
        val instant = Instant.parse("2026-08-08T00:00:00Z")
        val plan = ImportPlan(
            kind = ImportKind.HIKARI_BACKUP,
            sourceCreatedAt = instant,
            books = listOf(TransferBook(BookIdentity.Remote("org.tsuyomi.wenku8", "1"), "书", updatedAt = instant)),
            shelves = listOf(TransferShelf("fav", "收藏")),
            readerPreferences = PortableReaderPreferences(flow = "paged"),
            forceManualEInk = true,
            searchHistory = listOf(SourceSearchHistory("org.tsuyomi.wenku8", "雾港", instant)),
            browsingHistory = listOf(SourceBrowsingHistory(BookIdentity.Remote("org.tsuyomi.wenku8", "1"), instant)),
            warnings = listOf(ImportWarning(0, "credential-field-skipped", fieldName = "payload.auth.cookies")),
            smartCollections = listOf(ImportedSmartCollection("smart", "智能", "{\"version\":1}")),
            subscriptionDrafts = listOf(ImportedSubscriptionDraft("draft", "草稿", "disabled", "[]", "{}")),
        )

        val encoded = ImportPlanCodec.encode(plan)
        val decoded = ImportPlanCodec.decode(encoded).getOrThrow()
        assertContentEquals(encoded, ImportPlanCodec.encode(decoded))
        assertEquals(plan.kind, decoded.kind)
        assertEquals(plan.books, decoded.books)
        assertEquals(true, decoded.forceManualEInk)
        assertEquals(plan.searchHistory, decoded.searchHistory)
        assertEquals(plan.browsingHistory, decoded.browsingHistory)
        assertEquals(plan.smartCollections, decoded.smartCollections)
        assertEquals(plan.subscriptionDrafts, decoded.subscriptionDrafts)
    }

    @Test
    fun hikari_smart_rules_translate_locally_and_subscription_metadata_stays_disabled() {
        val bytes = """{"format":"hikari_novel_backup","schemaVersion":1,"createdAt":"2026-08-08T00:00:00Z","payload":{"appSettings":{"smartShelfMemberships":[{"id":"smart","name":"奇幻","matchAll":true,"conditions":[{"field":"tag","values":["奇幻"]},{"field":"dormant","excluded":true}]}],"smartShelfSyncMetadata":{"mode":"incremental"}},"bookshelf":{"items":[]}}}""".encodeToByteArray()
        val plan = assertIs<ImportParseResult.Ready>(TransferCodec.parse(bytes)).plan

        assertEquals(1, plan.smartCollections.size)
        assertTrue(plan.smartCollections.single().astJson.contains("isDormantSource"))
        assertEquals(1, plan.subscriptionDrafts.size)
        assertTrue(plan.subscriptionDrafts.all { it.mode == "disabled" })
        assertTrue(plan.warnings.any { it.safeCode == "subscription-imported-disabled" })
    }
    @Test
    fun bounded_export_matches_canonical_bytes_and_stops_at_limit_plus_one() {
        val snapshot = TransferSnapshot(
            Instant.parse("2026-08-08T00:00:00Z"),
            listOf(TransferBook(BookIdentity.Remote("org.tsuyomi.wenku8", "1"), "足够长的标题", updatedAt = Instant.EPOCH)),
            emptyList(),
        )
        val canonical = TransferCodec.encode(snapshot)

        assertContentEquals(canonical, requireNotNull(TransferCodec.encodeBounded(snapshot, canonical.size)))
        assertEquals(null, TransferCodec.encodeBounded(snapshot, canonical.size - 1))
        assertEquals(null, TransferCodec.encodeBounded(snapshot, 0))
        assertEquals(null, TransferCodec.encodeBounded(snapshot, 1))
        assertContentEquals(canonical, requireNotNull(TransferCodec.encodeBounded(snapshot, Int.MAX_VALUE)))
        assertFailsWith<IllegalArgumentException> { TransferCodec.encodeBounded(snapshot, -1) }
    }

    @Test
    fun malformed_semantic_text_anchor_is_fatal() {
        val bytes = """{"format":"tsuyomi-transfer","version":1,"createdAt":"2026-08-08T00:00:00Z","library":[{"identity":{"sourceId":"org.tsuyomi.wenku8","remoteBookId":"1"},"title":"A","updatedAt":"2026-08-08T00:00:00Z","progress":{"chapterId":"chapter","textAnchor":"${"A".repeat(64)}","updatedAt":"2026-08-08T00:00:00Z"}}],"shelves":[]}""".encodeToByteArray()

        assertEquals("invalid-book", assertIs<ImportParseResult.Fatal>(TransferCodec.parse(bytes)).safeCode)
    }

    @Test
    fun hikari_record_limits_are_enforced_per_section_and_in_aggregate() {
        assertHikariRecordBound(MAX_HIKARI_BOOKS) { count -> """{"bookshelf":{"items":${jsonArray(count) { index -> "{\"aid\":\"book-$index\",\"title\":\"Book\"}" }}}}""" }
        assertHikariRecordBound(MAX_HIKARI_FOLDERS) { count -> """{"bookshelf":{"folders":${jsonArray(count) { index -> "{\"id\":\"folder-$index\",\"name\":\"Folder\"}" }}}}""" }
        assertHikariRecordBound(MAX_HIKARI_PROGRESS) { count -> """{"readingData":{"readHistory":${jsonArray(count) { index -> "{\"aid\":\"progress-$index\",\"locatorJson\":\"{\\\"v\\\":1,\\\"kind\\\":\\\"chapter\\\",\\\"chapterId\\\":\\\"chapter-$index\\\",\\\"paragraphIndex\\\":0}\"}" }}}}""" }
        assertHikariRecordBound(MAX_HIKARI_SEARCH_HISTORY) { count -> """{"readingData":{"searchHistory":${jsonArray(count) { "{\"source\":\"wenku8\",\"query\":\"query-$it\"}" }}}}""" }
        assertHikariRecordBound(MAX_HIKARI_BROWSING_HISTORY) { count -> """{"readingData":{"browsingHistory":${jsonArray(count) { "{\"aid\":\"browse-$it\"}" }}}}""" }
        assertHikariRecordBound(MAX_HIKARI_SMART_RECORDS) { count -> """{"appSettings":{"smartShelfMemberships":${jsonArray(count) { index -> "{\"id\":\"smart-$index\",\"name\":\"Smart\",\"conditions\":[{\"field\":\"tag\",\"values\":[\"tag\"]}]}" }}}}""" }
        assertHikariRecordBound(MAX_HIKARI_SUBSCRIPTION_RECORDS) { count -> """{"appSettings":{"smartShelfSyncMetadata":${jsonObject(count) { index -> "\"subscription-$index\":{\"mode\":\"incremental\"}" }}}}""" }

        fun aggregatePayload(browsingCount: Int): ByteArray = hikari("""{"bookshelf":{"items":${jsonArray(MAX_HIKARI_BOOKS - 1) { index -> "{\"aid\":\"book-$index\",\"title\":\"Book\"}" }},"folders":${jsonArray(MAX_HIKARI_FOLDERS) { index -> "{\"id\":\"folder-$index\",\"name\":\"Folder\"}" }}},"readingData":{"readHistory":${jsonArray(MAX_HIKARI_PROGRESS) { index -> "{\"aid\":\"progress-$index\",\"locatorJson\":\"{\\\"v\\\":1,\\\"kind\\\":\\\"chapter\\\",\\\"chapterId\\\":\\\"chapter-$index\\\",\\\"paragraphIndex\\\":0}\"}" }},"browsingHistory":${jsonArray(browsingCount) { "{\"aid\":\"browse-$it\"}" }}}}""")
        val aggregateBelow = MAX_HIKARI_RECORDS - 1 - (MAX_HIKARI_BOOKS - 1) - MAX_HIKARI_FOLDERS - MAX_HIKARI_PROGRESS
        assertIs<ImportParseResult.Ready>(TransferCodec.parse(aggregatePayload(aggregateBelow)))
        assertEquals("record-limit", assertIs<ImportParseResult.Fatal>(TransferCodec.parse(aggregatePayload(aggregateBelow + 2))).safeCode)
    }

    @Test
    fun hikari_warning_limit_is_enforced_without_constructing_unbounded_warnings() {
        fun invalidBooks(count: Int): ByteArray = hikari("""{"bookshelf":{"items":${jsonArray(count) { "{}" }}}}""")

        assertIs<ImportParseResult.Ready>(TransferCodec.parse(invalidBooks(MAX_HIKARI_WARNINGS - 1)))
        assertEquals("warning-limit", assertIs<ImportParseResult.Fatal>(TransferCodec.parse(invalidBooks(MAX_HIKARI_WARNINGS + 1))).safeCode)
    }

    @Test
    fun hikari_normalized_sensitive_fields_are_redacted_without_values() {
        val values = setOf("cookie-secret", "account-secret", "cache-secret", "sync-secret", "font-secret", "image-secret", "tts-secret", "refresh-secret")
        val plan = assertIs<ImportParseResult.Ready>(TransferCodec.parse(hikari("""{"auth":{"CoOk_ies":"cookie-secret","Wenku8-User_Info":"account-secret"},"appSettings":{"Assisted_HTML_Cache":"cache-secret","Source-Sync_Configs":"sync-secret"},"readerSettings":{"Text_Family":"font-secret","Day-Bg_Image":"image-secret","TTS_Engine":"tts-secret","Device-Refresh_State":"refresh-secret"}}"""))).plan

        assertEquals(setOf("payload.auth.CoOk_ies", "payload.auth.Wenku8-User_Info", "payload.appSettings.Assisted_HTML_Cache", "payload.appSettings.Source-Sync_Configs", "payload.readerSettings.Text_Family", "payload.readerSettings.Day-Bg_Image", "payload.readerSettings.TTS_Engine", "payload.readerSettings.Device-Refresh_State"), plan.warnings.filter { it.safeCode == "credential-field-skipped" }.mapNotNullTo(linkedSetOf()) { it.fieldName })
        assertTrue(plan.warnings.none { warning -> values.any { it in warning.toString() } })
    }

    @Test
    fun hikari_shelf_parent_cycle_is_fatal_before_review() {
        val bytes = hikari("""{"bookshelf":{"folders":[{"id":"first","name":"First","parentId":"second"},{"id":"second","name":"Second","parentId":"first"}]}}""")

        assertEquals("shelf-parent-cycle", assertIs<ImportParseResult.Fatal>(TransferCodec.parse(bytes)).safeCode)
    }

    @Test
    fun hikari_valid_semantic_locator_precedes_cid_location_and_numeric_progress() {
        val bytes = hikari("""{"bookshelf":{"items":[{"aid":"1","title":"Book"}]},"readingData":{"readHistory":[{"aid":"1","cid":"legacy-chapter","location":7,"progress":0.25,"locatorJson":"{\"v\":1,\"kind\":\"chapter\",\"chapterId\":\"semantic-chapter\",\"paragraphIndex\":3,\"characterOffset\":12,\"chunkProgress\":0.5,\"fallbackProgress\":75}"}]}}""")
        val plan = assertIs<ImportParseResult.Ready>(TransferCodec.parse(bytes)).plan
        val progress = requireNotNull(plan.books.single().progress)

        assertEquals("semantic-chapter", progress.chapterId)
        assertEquals(12, progress.characterOffset)
        assertEquals(0.5, progress.chapterProgress)
        assertEquals(0.75, progress.bookProgress)
        assertTrue(requireNotNull(progress.textAnchor).matches(SHA_256))
        assertTrue(plan.warnings.none { it.safeCode == "reduced-progress-time-precision" })
    }

    @Test
    fun chapter_only_progress_is_rejected_before_review() {
        val bytes = """{"format":"tsuyomi-transfer","version":1,"createdAt":"2026-08-08T00:00:00Z","library":[{"identity":{"sourceId":"org.tsuyomi.wenku8","remoteBookId":"1"},"title":"A","updatedAt":"2026-08-08T00:00:00Z","progress":{"chapterId":"chapter","updatedAt":"2026-08-08T00:00:00Z"}}],"shelves":[]}""".encodeToByteArray()

        assertEquals("invalid-book", assertIs<ImportParseResult.Fatal>(TransferCodec.parse(bytes)).safeCode)
    }

    @Test
    fun transfer_local_tags_match_room_bounds() {
        val tooMany = (0..64).joinToString(prefix = "[", postfix = "]") { "\"tag-$it\"" }
        val tooLong = "x".repeat(65)
        fun transfer(tags: String) = """{"format":"tsuyomi-transfer","version":1,"createdAt":"2026-08-08T00:00:00Z","library":[{"identity":{"sourceId":"org.tsuyomi.wenku8","remoteBookId":"1"},"title":"A","updatedAt":"2026-08-08T00:00:00Z","localTags":$tags}],"shelves":[]}""".encodeToByteArray()

        assertEquals("invalid-book", assertIs<ImportParseResult.Fatal>(TransferCodec.parse(transfer(tooMany))).safeCode)
        assertEquals("invalid-book", assertIs<ImportParseResult.Fatal>(TransferCodec.parse(transfer("[\"$tooLong\"]"))).safeCode)
    }

    @Test
    fun hikari_oversized_identity_and_local_tags_fail_safely() {
        val oversizedAid = "a".repeat(1025)
        val tags = (0..64).joinToString(prefix = "[", postfix = "]") { "\"tag-$it\"" }
        val plan = assertIs<ImportParseResult.Ready>(
            TransferCodec.parse(
                hikari("""{"bookshelf":{"items":[{"aid":"$oversizedAid","title":"Invalid"},{"aid":"1","title":"Valid","localTags":$tags}]}}"""),
            ),
        ).plan

        assertEquals(listOf("1"), plan.books.map { assertIs<BookIdentity.Remote>(it.identity).remoteBookId })
        assertEquals(64, plan.books.single().localTags.size)
        assertTrue(plan.warnings.any { it.safeCode == "invalid-book-record" })
        assertTrue(plan.warnings.any { it.safeCode == "invalid-tag-list" })
    }

    @Test
    fun hikari_fields_are_portable_before_normalized_plan_persistence() {
        val oversizedTitle = "t".repeat(4097)
        val oversizedShelfId = "s".repeat(129)
        val unicodeAid = "😀".repeat(600)
        val bytes = hikari(
            """{"bookshelf":{"folders":[{"id":"$oversizedShelfId","name":"Invalid"}],"items":[{"aid":"1","title":"$oversizedTitle"},{"aid":"2","title":"Valid","canonicalUrl":"relative/path","coverUrl":"not absolute"},{"aid":"$unicodeAid","title":"Unicode identity"}]},"readingData":{"readHistory":[{"aid":"2","cid":"chapter-only"}]}}""",
        )

        val plan = assertIs<ImportParseResult.Ready>(TransferCodec.parse(bytes)).plan

        assertEquals(listOf("2", unicodeAid), plan.books.map { assertIs<BookIdentity.Remote>(it.identity).remoteBookId })
        val portableBook = plan.books.first()
        assertEquals(null, portableBook.canonicalUrl)
        assertEquals(null, portableBook.coverUrl)
        assertEquals(null, portableBook.progress)
        assertTrue(plan.shelves.isEmpty())
        assertTrue(plan.warnings.any { it.safeCode == "invalid-book-record" })
        assertTrue(plan.warnings.any { it.safeCode == "invalid-manual-shelf" })
        assertTrue(plan.warnings.any { it.safeCode == "invalid-progress-record" })
        assertTrue(plan.warnings.count { it.safeCode == "invalid-book-uri" } == 2)
        assertTrue(ImportPlanCodec.decode(ImportPlanCodec.encode(plan)).isSuccess)
    }

    private fun assertHikariRecordBound(limit: Int, payload: (Int) -> String) {
        assertIs<ImportParseResult.Ready>(TransferCodec.parse(hikari(payload(limit - 1))))
        assertEquals("record-limit", assertIs<ImportParseResult.Fatal>(TransferCodec.parse(hikari(payload(limit + 1)))).safeCode)
    }

    private fun hikari(payload: String): ByteArray = """{"format":"hikari_novel_backup","schemaVersion":1,"createdAt":"2026-08-08T00:00:00Z","payload":$payload}""".encodeToByteArray()

    private fun jsonArray(count: Int, item: (Int) -> String): String = (0 until count).joinToString(prefix = "[", postfix = "]", transform = item)

    private fun jsonObject(count: Int, entry: (Int) -> String): String = (0 until count).joinToString(prefix = "{", postfix = "}", transform = entry)
}
