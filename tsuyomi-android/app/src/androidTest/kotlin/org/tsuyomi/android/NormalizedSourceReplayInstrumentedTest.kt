/*
 * SPDX-FileCopyrightText: 2026 Tsuyomi Contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package org.tsuyomi.android

import kotlinx.coroutines.CancellationException
import java.io.File
import java.security.MessageDigest
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.flow.first
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.assertNull
import org.junit.Test
import org.tsuyomi.feature.book.SourceBookState
import org.tsuyomi.shared.model.BookIdentity
import org.tsuyomi.shared.librarydomain.LibraryBook
import org.tsuyomi.shared.locator.DocumentIdentity
import org.tsuyomi.shared.locator.ReaderLocator
import org.tsuyomi.shared.sourcecontract.ReaderBlock
import org.tsuyomi.shared.sourcecontract.ReaderDocument
import org.tsuyomi.shared.sourcecontract.SourceBookDetail
import org.tsuyomi.shared.sourcecontract.SourceChapter
import org.tsuyomi.shared.sourcecontract.SourceDirectory
import org.tsuyomi.shared.sourcecontract.SourceDirectoryUnit
import org.tsuyomi.shared.sourcecontract.SourceHomeFeature
import org.tsuyomi.shared.sourcecontract.SourceHomeFilter
import org.tsuyomi.shared.sourcecontract.SourceHomeFilterOption
import org.tsuyomi.shared.sourcecontract.SourceHomePage
import org.tsuyomi.shared.sourcecontract.SourceHomeSection
import org.tsuyomi.shared.sourcecontract.ForumSourceLease
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject

internal class NormalizedSourceReplayInstrumentedTest : SourceFlowInstrumentedTestFixture() {
    @Test
    fun prefetch_reuses_compatible_normalized_document_without_network_chapter_requests() = runBlocking {
        val packageInfo = installFixture()
        val book = summary(SOURCE_FLOW_TEST_SOURCE_ID, "prefetch-local", "Local adjacent chapter")
        val chapter = SourceChapter("cached", "Cached chapter", "https://www.wenku8.net/book/prefetch-local/cached")
        val document = ReaderDocument(DocumentIdentity(book.identity, chapter.chapterId), chapter.title,
            listOf(ReaderBlock.Paragraph("body", "Previously admitted adjacent body")))
        val authority = SourceGatewayFactory.durableOwner(context, packageInfo)
        NormalizedSourceStore(context).writeDocument(book.identity, document, authority)
        var chapterRequests = 0
        controller { FakeSession(chapterResult = { _, _ -> chapterRequests++; document }) }.use { flow ->
            flow.open(packageInfo)
            flow.prepareBook(book)
            val loaded = requireNotNull(flow.prefetchChapter(book, chapter) { true })
            assertEquals(document, loaded.document)
            assertTrue(loaded.sourceOwner())
            assertEquals(0, chapterRequests)
            assertNull(flow.selectedChapter)
            assertNull(library.progress(book.identity))
            assertTrue(library.readerHistoryEntries().isEmpty())
        }
    }

    @Test
    fun directory_completeness_persists_and_legacy_records_default_to_complete() = runBlocking {
        val book = summary(SOURCE_FLOW_TEST_SOURCE_ID, "partial-directory", "部分目录")
        val chapter = SourceChapter("native", "站内章节", "https://www.wenku8.net/book/partial-directory/native")
        val directory = SourceDirectory(book.identity, listOf(chapter), complete = false)
        val store = NormalizedSourceStore(context)
        store.writeDirectory(directory)
        assertEquals(directory, NormalizedSourceStore(context).readDirectory(book.identity))
        val encoded = Json.parseToJsonElement(SourceValueCodec.encodeDirectory(directory).decodeToString()).jsonObject
        val record = legacyNormalizedFile(book.identity, "directory")
        assertTrue(record.isFile)
        record.writeText(kotlinx.serialization.json.JsonObject(encoded - "complete").toString())
        assertEquals(directory.copy(complete = true), store.readDirectory(book.identity))
        for (literal in listOf("true", "false", "null", "\"true\"", "\"false\"", "0", "{}", "[]")) {
            val field = Json.parseToJsonElement(literal)
            record.writeText(kotlinx.serialization.json.JsonObject(encoded + ("complete" to field)).toString())
            val expected = when (literal) {
                "true" -> directory.copy(complete = true)
                "false" -> directory
                else -> null
            }
            assertEquals(literal, expected, store.readDirectory(book.identity))
        }
    }

    @Test
    fun normalized_directory_preserves_range_only_and_tolerates_bad_optional_hints() = runBlocking {
        val book = summary(SOURCE_FLOW_TEST_SOURCE_ID, "unavailable-directory", "Unavailable chapters")
        val store = NormalizedSourceStore(context)
        val onlyUnavailable = SourceDirectory(book.identity, emptyList(), unavailableChapterRanges = listOf(1..238))
        store.writeDirectory(onlyUnavailable)
        assertEquals(onlyUnavailable, NormalizedSourceStore(context).readDirectory(book.identity))

        val chapter = SourceChapter("native", "Readable chapter", "https://www.wenku8.net/book/unavailable-directory/native")
        val readable = SourceDirectory(book.identity, listOf(chapter))
        val encoded = Json.parseToJsonElement(SourceValueCodec.encodeDirectory(readable).decodeToString()).jsonObject
        val record = legacyNormalizedFile(book.identity, "directory")
        record.writeText(encoded.toString())
        assertEquals(readable, store.readDirectory(book.identity))
        val mixed = Json.parseToJsonElement("""[null,{"start":1,"end":"238"},{"start":1,"end":238},{"start":9,"end":2}]""")
        record.writeText(kotlinx.serialization.json.JsonObject(encoded + ("unavailableChapterRanges" to mixed)).toString())
        assertEquals(readable.copy(unavailableChapterRanges = listOf(1..238)), store.readDirectory(book.identity))
    }

    @Test
    fun normalized_detail_retains_qualified_author_and_actual_directory_capability() = runBlocking {
        val author = org.tsuyomi.shared.sourcecontract.SourceAuthorReference(SOURCE_FLOW_TEST_SOURCE_ID, "42", "作者")
        val book = summary(SOURCE_FLOW_TEST_SOURCE_ID, "qualified-author", "Metadata").copy(authorReference = author)
        val detail = SourceBookDetail(book, "Metadata only", listOf("tag"), "complete", directoryAvailable = false)
        val store = NormalizedSourceStore(context)
        store.writeDetail(detail)
        assertEquals(detail, store.readDetail(book.identity))
        assertEquals(author, store.readDetail(book.identity)?.summary?.authorReference)
        assertEquals(false, store.readDetail(book.identity)?.directoryAvailable)
    }

    @Test
    fun forum_inventory_candidates_preserve_durable_partition_without_claiming_readability() = runBlocking {
        val store = NormalizedSourceStore(context)
        val book = BookIdentity.Remote("org.tsuyomi.test.forum.inventory", "thread")
        val lease = ForumSourceLease(book, "thread", "package", "grant", "actor", "a".repeat(64), "navigation", "owner", 2)
        val pages = (1..908).toSet()
        assertTrue(store.forumPageCandidates(lease, pages).isEmpty())
        // A nonempty but corrupt normalized record is only a candidate; normal decode must still reject it.
        store.writeForumRecord(ForumCacheCodec.key(lease, "page:1"), "{\"kind\":\"page\"}".encodeToByteArray()) { it() }
        store.writeForumRecord(ForumCacheCodec.key(lease, "page:2"), byteArrayOf()) { it() }
        assertEquals(setOf(1), store.forumPageCandidates(lease, pages))
        val corrupt = requireNotNull(store.readForumRecord(ForumCacheCodec.key(lease, "page:1")))
        assertTrue(runCatching { ForumCacheCodec.decodePage(Json.parseToJsonElement(corrupt.decodeToString()).jsonObject, lease) }.isFailure)
        assertEquals(setOf(1), store.forumPageCandidates(lease.copy(packageRevision = "replacement", grantRevision = "replacement-grant"), pages))
        for (foreign in listOf(lease.copy(book = book.copy(remoteBookId = "other")),
            lease.copy(sourceFingerprint = "b".repeat(64), credentialRevision = "other-actor"),
            lease.copy(navigationRevision = "other-navigation"), lease.copy(ownerId = "other-owner"), lease.copy(verifierVersion = 1))) {
            assertTrue(store.forumPageCandidates(foreign, pages).isEmpty())
        }
        assertTrue(store.forumPageCandidates(lease, setOf(2, 908)).isEmpty())
        val file = File(context.noBackupFilesDir, "normalized-source-content/forum/${ForumCacheCodec.key(lease, "page:1")}.json")
        assertTrue(file.delete())
        assertTrue(store.forumPageCandidates(lease, pages).isEmpty())
    }

    @Test
    fun validated_detail_directory_and_document_replay_offline_without_raw_transport_cache() = runBlocking {
        val packageInfo = installFixture()
        val identity = BookIdentity.Remote(SOURCE_FLOW_TEST_SOURCE_ID, "1234")
        val selected = summary(identity.sourceId, identity.remoteBookId, "搜索结果")
        val chapters = listOf(
            SourceChapter(
                "10001",
                "第一章",
                "https://www.wenku8.net/modules/article/reader.php?aid=1234&cid=10001",
                volumeTitle = "第一卷",
            ),
        )
        val unavailableRanges = listOf(2..238, 240..240)
        val document = ReaderDocument(
            identity = DocumentIdentity(identity, "10001"),
            title = "第一章",
            blocks = listOf(ReaderBlock.Paragraph("p-0001", "确定性的离线正文。")),
        )
        val online = controller {
            FakeSession(
                detail = { summary -> SourceBookDetail(summary.copy(title = "规范详情"), "规范简介", listOf("测试"), "连载", lastUpdatedDate = "2026-02-03") },
                directoryResult = { SourceDirectory(identity, chapters, unavailableChapterRanges = unavailableRanges) },
                chapterResult = { _, _ -> document },
            )
        }
        online.open(packageInfo)
        online.selectBook(selected)
        online.loadDirectory()
        online.prepareChapter(chapters.single())
        assertEquals(document, online.requestChapter(offlineOnly = false).document)
        assertNull("Viewing source detail must not implicitly add a local book", library.book(identity))
        online.close()

        val offline = controller { FakeSession() }
        offline.open(packageInfo)
        offline.selectBook(selected, offlineOnly = true)
        offline.loadDirectory(offlineOnly = true)
        offline.prepareChapter(chapters.single())
        val offlineReader = offline.requestChapter(offlineOnly = true)

        val detail = (offline.detailState as SourceBookState.Content).value
        val directory = (offline.directoryState as SourceBookState.Content).value
        assertEquals("规范详情", detail.summary.title)
        assertEquals("2026-02-03", detail.lastUpdatedDate)
        assertEquals("10001", directory.chapters.single().chapterId)
        assertEquals("第一卷", directory.chapters.single().volumeTitle)
        assertEquals(unavailableRanges, directory.unavailableChapterRanges)
        assertEquals(document, offlineReader.document)
        assertNull(offlineReader.failure)
        offline.close()
    }

    @Test
    fun online_reentry_reads_admitted_chapter_and_detail_before_source_acquisition_but_refresh_bypasses() = runBlocking {
        val packageInfo = installFixture()
        val book = summary(SOURCE_FLOW_TEST_SOURCE_ID, "local-first", "List projection")
            .copy(coverUrl = "https://images.example.org/old.jpg")
        val detail = SourceBookDetail(book.copy(title = "Normalized detail", author = "Normalized author", coverUrl = null),
            "Retained description", emptyList(), null)
        val chapter = SourceChapter("cached", "Cached chapter", "https://www.wenku8.net/book/local-first/cached")
        val document = ReaderDocument(DocumentIdentity(book.identity, chapter.chapterId), chapter.title,
            listOf(ReaderBlock.Paragraph("body", "Previously admitted body")))
        val owner = SourceGatewayFactory.durableOwner(context, packageInfo)
        val store = NormalizedSourceStore(context)
        store.writeDetail(detail, owner, packageRevision = packageInfo.packageSha256)
        store.writeDocument(book.identity, document, owner)
        var detailReads = 0
        var chapterReads = 0
        controller { FakeSession(detail = { detailReads++; detail }, chapterResult = { _, _ -> chapterReads++; document }) }.use { flow ->
            flow.open(packageInfo)
            flow.prepareBook(book)
            assertEquals(detail, (flow.requestDetail(book) as SourceBookState.Content).value)
            flow.prepareChapter(chapter)
            assertEquals(document, flow.requestChapter().document)
            assertEquals(0, detailReads)
            assertEquals(0, chapterReads)
            assertEquals(document, flow.requestChapter(refresh = true).document)
            assertEquals(1, chapterReads)
            flow.requestDetail(book, refreshMetadata = true)
            assertEquals(1, detailReads)
        }
    }

    @Test
    fun adoptedCoverReplaysAcrossAllHomeQueriesWithoutCrossingOwnersOrSources() = runBlocking {
        val store = NormalizedSourceStore(context)
        val source = "org.tsuyomi.test.cover-alias"
        val listed = summary(source, "shared-book", "Listed")
        val covered = listed.copy(coverUrl = "https://images.example.org/adopted.jpg")
        val defaults = mapOf("sort" to "postdate")
        val filters = listOf(SourceHomeFilter("sort", "排序", listOf(
            SourceHomeFilterOption("postdate", "最新"), SourceHomeFilterOption("other", "其他"))))
        val page = SourceHomePage("Home", 1, filters, defaults,
            listOf(SourceHomeSection("books", "Books", listOf(listed))), nextCursor = null, complete = true)
        for (credential in listOf("credential-a", "credential-b")) {
            for (query in listOf(emptyMap(), defaults, mapOf("sort" to "other"))) {
                store.writeHome(source, "package", credential, query, null, page)
            }
        }
        val foreign = listed.copy(identity = listed.identity.copy(sourceId = "org.tsuyomi.test.other-cover"))
        store.writeHome(foreign.identity.sourceId, "package", "credential-a", emptyMap(), null,
            page.copy(sections = listOf(SourceHomeSection("books", "Books", listOf(foreign)))))
        store.persistBookCoverUrl(covered, "package", "credential-a")
        val recreated = NormalizedSourceStore(context)
        for (query in listOf(emptyMap(), defaults, mapOf("sort" to "other"))) {
            assertEquals(covered.coverUrl, recreated.readHome(source, "package", "credential-a", query, null)
                ?.sections?.single()?.items?.single()?.coverUrl)
            assertNull(recreated.readHome(source, "package", "credential-b", query, null)
                ?.sections?.single()?.items?.single()?.coverUrl)
        }
        assertNull(recreated.readHome(foreign.identity.sourceId, "package", "credential-a", emptyMap(), null)
            ?.sections?.single()?.items?.single()?.coverUrl)
        // Modern Home and other summary consumers use exactly the same durable decoration owner.
        val actorA = "a".repeat(64)
        val actorB = "b".repeat(64)
        store.bindHomeOwner(source, "package", "credential-a", actorA)
        store.bindHomeOwner(source, "package", "credential-b", actorB)
        store.persistBookCoverUrl(covered, "package", "credential-a", authority = actorA)
        assertEquals(covered, recreated.bookWithPersistedCover(listed, actorA))
        assertEquals(listed, recreated.bookWithPersistedCover(listed, actorB))
        assertEquals(covered.coverUrl, recreated.readHome(source, "package", "credential-a", emptyMap(), null)
            ?.sections?.single()?.items?.single()?.coverUrl)
        assertNull(recreated.readHome(source, "package", "credential-b", defaults, null)
            ?.sections?.single()?.items?.single()?.coverUrl)
    }

    @Test
    fun adopted_home_cover_persists_through_owned_alias_for_process_reentry() = runBlocking {
        val packageInfo = installFixture()
        val listed = summary(SOURCE_FLOW_TEST_SOURCE_ID, "adopted-cover", "List title")
        val covered = listed.copy(coverUrl = "https://images.example.org/detail.jpg")
        val page = SourceHomePage("Home", 1, emptyList(), emptyMap(),
            listOf(SourceHomeSection("books", "Books", listOf(listed))), nextCursor = null, complete = true)
        controller { FakeSession(homeResult = { _, _, _ -> page }, detail = { SourceBookDetail(covered, null, emptyList(), null) }) }.use { flow ->
            flow.openHome(packageInfo)
            val admitted = flow.loadHome(emptyMap()).getOrThrow()
            flow.home.acceptVerifiedPage(admitted)
            flow.selectBook(listed)
            assertEquals(covered.coverUrl, flow.home.activePage!!.sections.single().items.single().coverUrl)
        }
        controller { FakeSession() }.use { recreated ->
            recreated.openHome(packageInfo)
            assertEquals(covered.coverUrl, recreated.home.activePage!!.sections.single().items.single().coverUrl)
        }
    }

    @Test
    fun suspended_home_append_keeps_adopted_cover_and_replacement_retires_its_disk_snapshot() = runBlocking {
        kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Main.immediate) {
            val home = SourceHomeController()
            val listed = summary(SOURCE_FLOW_TEST_SOURCE_ID, "append-cover", "Listed")
            val covered = listed.copy(coverUrl = "https://images.example.org/adopted.jpg")
            val page = SourceHomePage("Home", 1, emptyList(), emptyMap(),
                listOf(SourceHomeSection("books", "Books", listOf(listed))), nextCursor = "next", complete = false)
            val requested = kotlinx.coroutines.CompletableDeferred<Unit>()
            val release = kotlinx.coroutines.CompletableDeferred<Result<SourceHomePage>>()
            try {
                home.bindSource(SOURCE_FLOW_TEST_SOURCE_ID, "package")
                home.acceptVerifiedPage(page)
                home.append { _, _ -> requested.complete(Unit); release.await() }
                requested.await()
                val adopted = home.adoptCover(covered).single()
                assertTrue(adopted.isCurrent())
                val second = listed.copy(identity = listed.identity.copy(remoteBookId = "next-book"))
                release.complete(Result.success(page.copy(sections = listOf(SourceHomeSection("books", "Books", listOf(second))),
                    nextCursor = null, complete = true)))
                kotlinx.coroutines.withTimeout(5_000) {
                    while (home.activePage!!.sections.single().items.size != 2) kotlinx.coroutines.yield()
                }
                assertEquals(covered.coverUrl, home.activePage!!.sections.single().items.first().coverUrl)
                assertTrue(adopted.isCurrent())
                home.acceptVerifiedPage(page.copy(title = "Replacement"))
                assertEquals(false, adopted.isCurrent())
            } finally { release.cancel(); home.close() }
        }
    }

    @Test
    fun normalized_home_preserves_contract_and_partitions_package_credentials_and_query() = runBlocking {
        val selectedFilters = linkedMapOf("sort" to "new", "view" to "complete")
        val page = SourceHomePage(
            title = "完结精选",
            schemaVersion = 1,
            filters = listOf(
                SourceHomeFilter(
                    id = "view",
                    label = "分类",
                    options = listOf(
                        SourceHomeFilterOption("recommend", "推荐"),
                        SourceHomeFilterOption("complete", "完结"),
                    ),
                ),
                SourceHomeFilter(
                    id = "sort",
                    label = "排序",
                    options = listOf(SourceHomeFilterOption("new", "最新")),
                ),
            ),
            selectedFilters = selectedFilters,
            sections = listOf(
                SourceHomeSection(
                    id = "books",
                    title = "书籍",
                    items = listOf(
                        summary(SOURCE_FLOW_TEST_SOURCE_ID, "home-cache", "缓存首页")
                            .copy(remoteTargetId = "remote-home-cache"),
                    ),
                ),
            ),
            features = listOf(
                SourceHomeFeature(
                    id = "ranking",
                    title = "排行榜",
                    supportingText = "查看更多",
                    selectedFilters = mapOf("view" to "ranking"),
                ),
            ),
            nextCursor = "cursor-2",
            complete = false,
        )
        val store = NormalizedSourceStore(context)

        store.writeHome(
            sourceId = SOURCE_FLOW_TEST_SOURCE_ID,
            packageRevision = "package-a",
            credentialRevision = "credential-a",
            selectedFilters = selectedFilters,
            cursor = "cursor-1",
            page = page,
        )

        assertEquals(
            page,
            store.readHome(
                sourceId = SOURCE_FLOW_TEST_SOURCE_ID,
                packageRevision = "package-a",
                credentialRevision = "credential-a",
                selectedFilters = linkedMapOf("view" to "complete", "sort" to "new"),
                cursor = "cursor-1",
            ),
        )
        assertNull(
            store.readHome(
                SOURCE_FLOW_TEST_SOURCE_ID,
                "package-a",
                "credential-a",
                mapOf("sort" to "new&view=complete"),
                "cursor-1",
            ),
        )
        assertNull(
            store.readHome(
                SOURCE_FLOW_TEST_SOURCE_ID,
                "package-b",
                "credential-a",
                selectedFilters,
                "cursor-1",
            ),
        )
        assertNull(
            store.readHome(
                SOURCE_FLOW_TEST_SOURCE_ID,
                "package-a",
                "credential-b",
                selectedFilters,
                "cursor-1",
            ),
        )
        assertNull(
            store.readHome(
                SOURCE_FLOW_TEST_SOURCE_ID,
                "package-a",
                "credential-a",
                selectedFilters,
                "cursor-2",
            ),
        )
    }

    @Test
    fun process_recreated_home_restores_before_source_request_and_refresh_bypasses_snapshot() = runBlocking {
        val packageInfo = installFixture()
        val cachedPage = SourceHomePage(
            title = "缓存首页",
            schemaVersion = 1,
            filters = emptyList(),
            selectedFilters = emptyMap(),
            sections = listOf(
                SourceHomeSection(
                    id = "books",
                    title = "书籍",
                    items = listOf(summary(SOURCE_FLOW_TEST_SOURCE_ID, "cached-home", "缓存书籍")),
                ),
            ),
            nextCursor = null,
            complete = true,
        )
        val refreshedPage = cachedPage.copy(title = "网络刷新首页")
        var sourceRequests = 0
        controller { candidate ->
            putCredential(candidate.manifest.sourceId.value)
            FakeSession(homeResult = { _, _, _ ->
                putCredential(
                    sourceId = candidate.manifest.sourceId.value,
                    cookieHeader = "fixture_session=refreshed",
                    userAgent = "fixture-webview-agent/2",
                )
                sourceRequests += 1
                cachedPage
            })
        }.use { online ->
            online.openHome(packageInfo)
            assertEquals(cachedPage, online.loadHome(emptyMap()).getOrThrow())
        }
        assertEquals(1, sourceRequests)

        controller {
            FakeSession(homeResult = { _, _, _ ->
                sourceRequests += 1
                refreshedPage
            })
        }.use { recreated ->
            recreated.openHome(packageInfo)
            val restored = recreated.homeState as org.tsuyomi.feature.browse.SourceHomeViewState.Content
            assertEquals(cachedPage, restored.activePage)
            assertEquals(1, sourceRequests)
            assertEquals(cachedPage, recreated.loadHome(emptyMap()).getOrThrow())
            assertEquals(1, sourceRequests)
            assertEquals(
                refreshedPage,
                recreated.loadHome(emptyMap(), useNormalizedCache = false).getOrThrow(),
            )
            assertEquals(2, sourceRequests)
        }
    }

    @Test
    fun history_only_visit_resumes_first_cached_chapter_without_creating_progress_or_pin() = runBlocking {
        val identity = BookIdentity.Remote(SOURCE_FLOW_TEST_SOURCE_ID, "history-only")
        val book = summary(identity.sourceId, identity.remoteBookId, "历史续读")
        val first = SourceChapter("first", "第一章", "https://www.wenku8.net/book/history-only/first")
        val second = SourceChapter("second", "第二章", "https://www.wenku8.net/book/history-only/second")
        val firstDocument = ReaderDocument(
            identity = DocumentIdentity(identity, first.chapterId),
            title = first.title,
            blocks = listOf(ReaderBlock.Paragraph("first-p", "历史首章")),
        )
        NormalizedSourceStore(context).apply {
            writeDetail(SourceBookDetail(book, null, emptyList(), null))
            writeDirectory(SourceDirectory(identity, listOf(first, second)))
            writeDocument(identity, firstDocument)
        }
        controller().use { admittingFlow ->
            admittingFlow.prepareBook(book)
            assertTrue(admittingFlow.recordReaderVisit(identity, java.time.Instant.EPOCH))
        }
        assertNull(library.progress(identity))
        assertNull(library.libraryEntry(identity))

        controller().use { resumedFlow ->
            assertTrue(resumedFlow.prepareResume(identity))
            val load = requireNotNull(resumedFlow.consumePreparedResumeLoad())
            assertEquals(firstDocument, load.document)
            assertNull(load.restoredLocator)
            assertEquals(first, resumedFlow.selectedChapter)
        }
        assertNull(library.progress(identity))
        assertNull(library.libraryEntry(identity))
    }


    @Test
    fun partial_summary_never_narrows_richer_authors_but_detail_remains_authoritative() = runBlocking {
        val packageInfo = installFixture()
        val identity = BookIdentity.Remote(SOURCE_FLOW_TEST_SOURCE_ID, "author-preservation")
        library.saveBook(
            LibraryBook(
                identity = identity,
                title = "本地作者元数据",
                author = "作者甲",
                authors = setOf("作者甲", "作者乙"),
                addedAt = SOURCE_FLOW_TEST_TIME,
                metadataUpdatedAt = SOURCE_FLOW_TEST_TIME,
            ),
        )
        val summary = summary(identity.sourceId, identity.remoteBookId, "部分摘要").copy(author = "摘要作者")
        val flow = controller {
            FakeSession(
                detail = { source ->
                    SourceBookDetail(source.copy(author = "详情作者"), null, emptyList(), null)
                },
            )
        }
        try {
            flow.open(packageInfo)
            flow.prepareBook(summary)
            flow.saveProgress(
                ReaderLocator(
                    document = DocumentIdentity(identity, "chapter-1"),
                    blockId = "block-1",
                    characterOffset = 0,
                    capturedAt = SOURCE_FLOW_TEST_TIME,
                ),
                precision = org.tsuyomi.shared.locator.LocatorPrecision.DEGRADED,
            )
            assertEquals(setOf("作者甲", "作者乙"), requireNotNull(library.book(identity)).authors)

            flow.selectBook(summary)
            assertEquals(setOf("详情作者"), requireNotNull(library.book(identity)).authors)
        } finally {
            flow.close()
        }
    }

    @Test
    fun reader_bookmark_toggle_persists_without_creating_a_local_pin() = runBlocking {
        val identity = BookIdentity.Remote(SOURCE_FLOW_TEST_SOURCE_ID, "bookmark-flow")
        val bookmark = ReaderLocator(
            document = DocumentIdentity(identity, "chapter-1"),
            blockId = "paragraph-1",
            characterOffset = 7,
            textAnchorDigest = "a".repeat(64),
            capturedAt = java.time.Instant.EPOCH,
        )
        val flow = controller()
        try {
            flow.prepareBook(summary(identity.sourceId, identity.remoteBookId, "Reader 书签"))
            assertEquals(true, flow.toggleBookmark(bookmark))
            assertEquals(listOf(bookmark), flow.observeBookmarks(identity).first())
            assertNull(library.libraryEntry(identity))
            flow.removeSource(identity.sourceId)
            assertEquals(listOf(bookmark), library.bookmarks(identity))
        } finally {
            flow.close()
        }
    }

    @Test
    fun source_cancellation_is_not_converted_to_a_failed_result() = runBlocking {
        val packageInfo = installFixture()
        val flow = controller {
            FakeSession(homeResult = { _, _, _ -> throw CancellationException("fixture cancellation") })
        }
        try {
            flow.open(packageInfo)
            var cancelled = false
            try {
                flow.loadHome(emptyMap())
            } catch (_: CancellationException) {
                cancelled = true
            }
            assertTrue(cancelled)
        } finally {
            flow.close()
        }
    }
    @Test
    fun normalized_detail_preserves_update_date_and_decodes_legacy_detail() = runBlocking {
        val storedIdentity = BookIdentity.Remote(SOURCE_FLOW_TEST_SOURCE_ID, "1234")
        val legacyIdentity = BookIdentity.Remote(SOURCE_FLOW_TEST_SOURCE_ID, "5678")
        val store = NormalizedSourceStore(context)
        store.writeDetail(
            SourceBookDetail(
                summary = summary(storedIdentity.sourceId, storedIdentity.remoteBookId, "缓存详情"),
                description = null,
                tags = emptyList(),
                status = null,
                lastUpdatedDate = "2026-02-03",
            ),
        )

        legacyNormalizedFile(legacyIdentity, "detail").apply {
            parentFile?.mkdirs()
            writeText(
                """{"schema":1,"kind":"detail","summary":{"identity":{"sourceId":"org.tsuyomi.wenku8","remoteBookId":"5678"},"title":"旧缓存详情","author":null,"coverUrl":null,"canonicalUrl":"https://www.wenku8.net/book/5678.htm"},"description":null,"tags":[],"status":null}""",
            )
        }

        assertEquals("2026-02-03", store.readDetail(storedIdentity)?.lastUpdatedDate)
        val legacy = store.readDetail(legacyIdentity)
        assertEquals("旧缓存详情", legacy?.summary?.title)
        assertNull(legacy?.lastUpdatedDate)
    }

    @Test
    fun legacy_directory_provenance_reloads_without_retiring_metadata_document_or_progress() = runBlocking {
        val packageInfo = installFixture()
        val authority = SourceGatewayFactory.durableOwner(context, packageInfo)
        val identity = BookIdentity.Remote(SOURCE_FLOW_TEST_SOURCE_ID, "legacy-directory-unit")
        val book = summary(identity.sourceId, identity.remoteBookId, "Retained metadata")
        val detail = SourceBookDetail(book, "Retained description", emptyList(), null)
        val chapter = SourceChapter("member", "Retained member", "https://www.wenku8.net/book/legacy-directory-unit/member")
        val directory = SourceDirectory(identity, listOf(chapter))
        val document = ReaderDocument(DocumentIdentity(identity, chapter.chapterId), chapter.title,
            listOf(ReaderBlock.Paragraph("body", "Retained downloaded text")))
        val store = NormalizedSourceStore(context)
        store.writeDetail(detail, authority); store.writeDirectory(directory, authority); store.writeDocument(identity, document, authority)
        val legacy = legacyNormalizedFile(identity, "directory", authority)
        legacy.writeText(org.json.JSONObject(legacy.readText()).apply { remove("unit") }.toString())
        val at = java.time.Instant.parse("2026-11-07T00:00:00Z")
        library.addToLibrary(LibraryBook(identity, book.title, at, at, canonicalUrl = book.canonicalUrl))
        val progress = org.tsuyomi.shared.librarydomain.ReadingProgress(identity,
            ReaderLocator(document.identity, blockId = "body", characterOffset = 3, chapterProgress = 0.4, capturedAt = at))
        library.saveProgress(progress)
        var directoryReads = 0
        controller { FakeSession(directoryResult = {
            directoryReads++
            directory
        }) }.use { flow ->
            flow.open(packageInfo)
            assertTrue(flow.prepareDetail(identity))
            assertEquals(detail, (flow.detailState as SourceBookState.Content).value)
            assertTrue(flow.directoryState is SourceBookState.Loading)
            assertNull(store.readDirectory(identity, authority))
            assertEquals(document, store.readDocument(identity, chapter.chapterId, authority))
            assertEquals(progress, library.progress(identity))
            val refreshed = flow.requestDirectory(book) as SourceBookState.Content
            assertEquals(1, directoryReads)
            assertEquals(SourceDirectoryUnit.CHAPTER, refreshed.value.unit)
            assertEquals(directory, store.readDirectory(identity, authority))
            assertEquals(detail, store.readDetail(identity, authority))
            assertEquals(document, store.readDocument(identity, chapter.chapterId, authority))
            assertEquals(progress, library.progress(identity))
        }
    }

    @Test
    fun online_directory_refresh_replaces_cached_pages_with_chapters_under_same_authority() = runBlocking {
        val packageInfo = installFixture()
        val authority = SourceGatewayFactory.durableOwner(context, packageInfo)
        val identity = BookIdentity.Remote(SOURCE_FLOW_TEST_SOURCE_ID, "page-directory-refresh")
        val book = summary(identity.sourceId, identity.remoteBookId, "Retained metadata")
        val detail = SourceBookDetail(book, "Retained description", emptyList(), null)
        val page = SourceChapter("page-1", "Page 1", "https://www.wenku8.net/book/page-directory-refresh/page-1")
        val cached = SourceDirectory(identity, listOf(page), SourceDirectoryUnit.PAGE)
        val chapter = page.copy(chapterId = "owner-entry", title = "Author chapter")
        val fresh = SourceDirectory(identity, listOf(chapter), SourceDirectoryUnit.CHAPTER)
        val store = NormalizedSourceStore(context)
        store.writeDetail(detail, authority)
        store.writeDirectory(cached, authority)
        var directoryReads = 0
        controller { FakeSession(directoryResult = { directoryReads++; fresh }) }.use { flow ->
            flow.open(packageInfo)
            assertTrue(flow.prepareDetail(identity))
            assertEquals(cached, (flow.directoryState as SourceBookState.Content).value)
            assertEquals(0, directoryReads)
            val refreshed = flow.requestDirectory(book) as SourceBookState.Content
            assertEquals(1, directoryReads)
            assertEquals(fresh, refreshed.value)
            assertEquals(fresh, store.readDirectory(identity, authority))
            assertEquals(detail, store.readDetail(identity, authority))
        }
        controller { FakeSession(directoryResult = { throw AssertionError("Offline replay requested a directory") }) }.use { recreated ->
            recreated.open(packageInfo)
            assertTrue(recreated.prepareDetail(identity))
            assertEquals(fresh, (recreated.directoryState as SourceBookState.Content).value)
            assertEquals(fresh, (recreated.requestDirectory(book, offlineOnly = true) as SourceBookState.Content).value)
        }
    }

    @Test
    fun modern_normalized_authority_isolated_from_legacy_and_other_installed_owners() = runBlocking {
        val identity = BookIdentity.Remote("org.tsuyomi.source.esjzone", "1234")
        val book = summary(identity.sourceId, identity.remoteBookId, "Protected metadata")
        val detail = SourceBookDetail(book, null, emptyList(), null)
        val chapter = SourceChapter("chapter-1", "第一章", "https://www.esjzone.cc/forum/1234/chapter-1.html")
        val directory = SourceDirectory(identity, listOf(chapter))
        val document = ReaderDocument(DocumentIdentity(identity, chapter.chapterId), chapter.title,
            listOf(ReaderBlock.Paragraph("p-1", "经过验证的正文")))
        val store = NormalizedSourceStore(context)
        store.writeDetail(detail, "modern-owner-a")
        store.writeDirectory(directory, "modern-owner-a")
        store.writeDocument(identity, document, "modern-owner-a")
        assertEquals(detail, store.readDetail(identity, "modern-owner-a"))
        assertEquals(directory, store.readDirectory(identity, "modern-owner-a"))
        assertEquals(document, store.readDocument(identity, chapter.chapterId, "modern-owner-a"))
        listOf<String?>(null, "modern-owner-b").forEach { authority ->
            assertNull(store.readDetail(identity, authority))
            assertNull(store.readDirectory(identity, authority))
            assertNull(store.readDocument(identity, chapter.chapterId, authority))
        }
        val legacy = detail.copy(summary = book.copy(title = "Legacy namespace"))
        store.writeDetail(legacy)
        assertEquals(legacy, store.readDetail(identity))
        assertEquals(detail, store.readDetail(identity, "modern-owner-a"))
    }

    @Test
    fun provenDurableOwnerReadsMigratedDetailDirectoryDocumentsHomeAndEnumerationWithoutUnknownAdoption() = runBlocking {
        val identity = BookIdentity.Remote(SOURCE_FLOW_TEST_SOURCE_ID, "durable-cache")
        val detail = SourceBookDetail(summary(identity.sourceId, identity.remoteBookId, "Offline retained"), null, emptyList(), null)
        val chapter = SourceChapter("chapter", "Chapter", "https://www.wenku8.net/novel/1/1/chapter.htm")
        val directory = SourceDirectory(identity, listOf(chapter))
        val document = ReaderDocument(DocumentIdentity(identity, chapter.chapterId), chapter.title,
            listOf(ReaderBlock.Paragraph("p1", "Retained private text")))
        val page = SourceHomePage("Home", 1, emptyList(), emptyMap(),
            listOf(SourceHomeSection("books", "Books", listOf(detail.summary))), nextCursor = null, complete = true)
        val legacy = "a".repeat(64)
        val owner = "b".repeat(64)
        val transferred = "c".repeat(64)
        val stranger = "d".repeat(64)
        val store = NormalizedSourceStore(context)
        store.writeDetail(detail, legacy); store.writeDirectory(directory, legacy); store.writeDocument(identity, document, legacy)
        store.writeHome(identity.sourceId, "old-package", "old-credential-revision", emptyMap(), null, page)
        store.bindAuthority(owner, legacy)
        store.bindHomeOwner(identity.sourceId, "old-package", "old-credential-revision", owner)
        store.bindHomeOwner(identity.sourceId, "compatible-new-package", "evolved-cookie-revision", owner)
        assertEquals(detail, store.readDetail(identity, owner))
        assertEquals(directory, store.readDirectory(identity, owner))
        assertEquals(document, store.readDocument(identity, chapter.chapterId, owner))
        assertTrue(store.hasReadableDocument(identity, chapter.chapterId, owner))
        assertEquals(setOf(chapter.chapterId), store.cachedDocumentIds(identity, listOf(chapter.chapterId, "missing"), owner))
        assertEquals(page, store.readHome(identity.sourceId, "compatible-new-package", "evolved-cookie-revision", emptyMap(), null))
        store.bindAuthority(transferred, owner)
        store.bindHomeOwner(identity.sourceId, "explicitly-transferred-signer", "same-partition", transferred)
        assertEquals(document, store.readDocument(identity, chapter.chapterId, transferred))
        assertEquals(page, store.readHome(identity.sourceId, "explicitly-transferred-signer", "same-partition", emptyMap(), null))
        assertNull(store.readDocument(identity, chapter.chapterId, stranger))
        assertTrue(store.cachedDocumentIds(identity, listOf(chapter.chapterId), stranger).isEmpty())
        assertNull(store.readDetail(identity))
        assertNull(store.readHome(identity.sourceId, "unknown-new-signer", "unproven-partition", emptyMap(), null))
    }

    @Test
    fun rejected_final_replacement_preserves_prior_normalized_records() = runBlocking {
        val book = summary(SOURCE_FLOW_TEST_SOURCE_ID, "replacement-fence", "Admitted")
        val chapter = SourceChapter("chapter", "Chapter", "https://www.wenku8.net/novel/1/1/chapter.htm")
        val detail = SourceBookDetail(book, null, emptyList(), null)
        val directory = SourceDirectory(book.identity, listOf(chapter))
        val document = ReaderDocument(DocumentIdentity(book.identity, chapter.chapterId), chapter.title,
            listOf(ReaderBlock.Paragraph("paragraph", "Admitted text")))
        val home = SourceHomePage("Admitted Home", 1, emptyList(), emptyMap(),
            listOf(SourceHomeSection("books", "Books", listOf(book))), nextCursor = null, complete = true)
        val store = NormalizedSourceStore(context)
        val authority = "replacement-fence"
        store.writeDetail(detail, authority)
        store.writeDirectory(directory, authority)
        store.writeDocument(book.identity, document, authority)
        store.writeHome(book.identity.sourceId, "package", "credentials", emptyMap(), null, home)

        suspend fun reject(write: suspend (commit: suspend (() -> Unit) -> Unit) -> Unit) {
            var replacements = 0
            val failure = runCatching { write { _ ->
                replacements++
                throw CancellationException("Native response retired before replacement")
            } }.exceptionOrNull()
            assertTrue(failure is CancellationException)
            assertEquals(1, replacements)
        }
        reject { commit -> store.writeDetail(detail.copy(summary = book.copy(title = "Rejected")), authority, commit) }
        reject { commit -> store.writeDirectory(directory.copy(chapters = listOf(chapter.copy(title = "Rejected"))), authority, commit) }
        reject { commit -> store.writeDocument(book.identity, document.copy(title = "Rejected"), authority, commit = commit) }
        reject { commit -> store.writeHome(book.identity.sourceId, "package", "credentials", emptyMap(), null,
            home.copy(title = "Rejected"), commit = commit) }
        assertEquals(detail, store.readDetail(book.identity, authority))
        assertEquals(directory, store.readDirectory(book.identity, authority))
        assertEquals(document, store.readDocument(book.identity, chapter.chapterId, authority))
        assertEquals(home, store.readHome(book.identity.sourceId, "package", "credentials", emptyMap(), null))
    }

    @Test
    fun stale_detail_package_refetches_online_while_retaining_offline_fallback() = runBlocking {
        val packageInfo = installFixture()
        val authority = SourceGatewayFactory.durableOwner(context, packageInfo)
        val identity = BookIdentity.Remote(SOURCE_FLOW_TEST_SOURCE_ID, "stale-detail-521519")
        val staleSummary = summary(identity.sourceId, identity.remoteBookId, "[个人翻译][长篇][羽田宇佐]一周一次买下同班同学的那些事（2026.10.30更新至第433话）")
        val freshSummary = summary(identity.sourceId, identity.remoteBookId, "一周一次买下同班同学的那些事（2026.11.8更新至第434话）")
        val staleDetail = SourceBookDetail(staleSummary, "旧简介", emptyList(), null)
        val freshDetail = SourceBookDetail(freshSummary, "新简介", listOf("个人翻译", "长篇", "羽田宇佐"), null)
        val store = NormalizedSourceStore(context)
        store.writeDetail(staleDetail, authority, packageRevision = "old-package-sha")
        assertNull(store.readDetail(identity, authority, expectedPackageRevision = packageInfo.packageSha256, requirePackageRevision = true))
        assertEquals(staleDetail, store.readDetail(identity, authority))

        var detailReads = 0
        controller { FakeSession(detail = { detailReads++; freshDetail }) }.use { flow ->
            flow.open(packageInfo)
            flow.prepareBook(freshSummary)
            assertTrue(flow.prepareDetail(identity))
            assertEquals("Stale detail must not overwrite the selected summary", freshSummary.title, flow.selectedBook?.title)
            assertTrue(flow.detailState is SourceBookState.Loading)
            val resolved = (flow.requestDetail(freshSummary) as SourceBookState.Content).value
            assertEquals(1, detailReads)
            assertEquals(freshDetail, resolved)
            assertEquals(freshDetail, store.readDetail(identity, authority, expectedPackageRevision = packageInfo.packageSha256, requirePackageRevision = true))
        }
    }

    private fun legacyNormalizedFile(identity: BookIdentity.Remote, kind: String, authority: String? = null): File {
        val key = MessageDigest.getInstance("SHA-256")
            .digest(("${identity.sourceId}\u0000${identity.remoteBookId}\u0000" + (authority?.let { "\u0000$it" } ?: "")).toByteArray(Charsets.UTF_8))
            .joinToString("") { byte -> "%02x".format(byte.toInt() and 0xff) }
        return File(context.noBackupFilesDir, "normalized-source-content/$kind/$key.json")
    }
}
