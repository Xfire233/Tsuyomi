/*
 * SPDX-FileCopyrightText: 2026 Tsuyomi Contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package org.tsuyomi.source.extensionmanager

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import java.nio.charset.Charset
import java.util.Base64
import java.util.UUID
import java.net.URI
import java.util.concurrent.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonPrimitive
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.tsuyomi.core.files.QuotaFileStore
import org.tsuyomi.core.files.StorageQuota
import org.tsuyomi.core.files.StorageRoot
import org.tsuyomi.core.files.StorageRoots
import org.tsuyomi.core.network.AdjacentSourceRequests
import org.tsuyomi.core.network.HostHttpRequest
import org.tsuyomi.core.network.HostHttpResponse
import org.tsuyomi.core.network.HostHttpTransport
import org.tsuyomi.core.network.HostNetworkCache
import org.tsuyomi.core.network.HostNetworkCacheKey
import org.tsuyomi.core.network.HostNetworkGateway
import org.tsuyomi.core.network.HostNetworkError
import org.tsuyomi.core.network.HostNetworkException
import org.tsuyomi.core.network.HostResponseHeaders
import org.tsuyomi.core.network.HostNativeSingleHandoffTransport
import org.tsuyomi.core.network.InMemoryHostNetworkCache
import org.tsuyomi.shared.model.BookIdentity
import org.tsuyomi.shared.sourcecontract.DecodeMode
import org.tsuyomi.shared.sourcecontract.NetworkCacheState
import org.tsuyomi.shared.sourcecontract.HttpsOrigin
import org.tsuyomi.shared.sourcecontract.NetworkMethod
import org.tsuyomi.shared.sourcecontract.SourceNetworkRequest
import org.tsuyomi.shared.sourcecontract.SourceChapter
import org.tsuyomi.shared.sourcecontract.SourceErrorCode
import org.tsuyomi.shared.sourcecontract.SourceException
import org.tsuyomi.shared.sourcecontract.SourceDiagnostic
import org.tsuyomi.shared.sourcecontract.SourceId
import org.tsuyomi.shared.sourcecontract.SourceNetworkResponse
import org.tsuyomi.shared.sourcecontract.SourceSearchKind
import org.tsuyomi.shared.sourcecontract.SourceSearchRequest
import org.tsuyomi.shared.sourcecontract.SourceUpdateOutcome
import org.tsuyomi.shared.sourcecontract.ForumCatalogueSource
import org.tsuyomi.shared.sourcecontract.ForumCatalogueSourceKind
import org.tsuyomi.shared.sourcecontract.ReaderBlock

/** Runs actual QuickJS exports and the SDK/gateway consumers, never contacts a website. */
@RunWith(AndroidJUnit4::class)
class SourceSearchClientInstrumentedTest {
    @Test fun consumesAllSourceShapesWithQualifiedAuthorsAndHonestDirectoryMetadata() = runBlocking {
        for ((source, origin) in listOf(
            "org.tsuyomi.wenku8" to "https://www.wenku8.net",
            "org.tsuyomi.esjzone" to "https://www.esjzone.one",
            "org.tsuyomi.yamibo" to "https://bbs.yamibo.com",
        )) {
            fixture(source, origin).use { fixture ->
                val descriptor = requireNotNull(fixture.client.searchDescriptor())
                assertEquals(source, descriptor.sourceId)
                val page = fixture.client.searchPage(query(source))
                assertEquals(source, page.sourceId)
                assertEquals("cursor-secret", page.nextCursor)
                assertEquals("123", page.items.single().identity.remoteBookId)
                when (source) {
                    "org.tsuyomi.wenku8" -> assertNull(requireNotNull(page.items.single().authorReference).id)
                    "org.tsuyomi.yamibo" -> assertEquals("42", page.items.single().authorReference?.id)
                    else -> assertNull(page.items.single().authorReference)
                }
                assertEquals(source == "org.tsuyomi.wenku8", fixture.client.detail("123").directoryAvailable)
            }
        }
    }

    @Test fun documentedModuleRegistersAndCompletesAHostDrivenSearch() = runBlocking {
        val module = InstrumentationRegistry.getInstrumentation().context.assets.open("catalog.mjs").use { it.readBytes() }
        val source = "org.example.catalog"
        fixture(source, "https://catalog.example", moduleBytes = module, native = { response(it, "[]") }).use { fixture ->
            val page = fixture.client.searchPage(query(source))
            assertEquals("attempt-1", page.requestId)
            assertEquals(source, page.sourceId)
            assertTrue(page.items.isEmpty())
            assertNull(page.nextCursor)
            assertEquals(listOf("https://catalog.example/search?q=%E6%B5%8B%E8%AF%95"), fixture.nativeUrls)
        }
    }

    @Test fun onlyMissingDescriptorMeansUpgradeAndUnexpectedExceptionsRemainRuntimeFailures() = runBlocking {
        fixture(mutation = "delete api.getSearchDescriptorV1;").use { fixture ->
            assertNull(fixture.client.searchDescriptor())
            expect(SourceErrorCode.SEARCH_UPGRADE_REQUIRED) { fixture.client.searchPage(query()) }
            assertEquals(0, fixture.nativeUrls.size)
            // Immutable historical compatibility API still receives query and numeric page unchanged.
            assertEquals("legacy-7", fixture.client.search("query", page = 7).single().title)
        }
        for (mutation in listOf("api.getSearchDescriptorV1=()=>null;", "api.getSearchDescriptorV1=()=>({...descriptor,sourceId:'org.tsuyomi.foreign'});")) {
            fixture(mutation = mutation).use { fixture ->
                expect(SourceErrorCode.MALFORMED_SOURCE_RESPONSE) { fixture.client.searchDescriptor() }
                assertEquals(0, fixture.nativeUrls.size)
            }
        }
        fixture(mutation = "api.getSearchDescriptorV1=()=>{throw new Error('unexpected');};").use { fixture ->
            expect(SourceErrorCode.EXTENSION_RUNTIME_FAILURE) { fixture.client.searchDescriptor() }
        }
    }

    @Test fun onlyAbsentV2DescriptorFallsBackToV1() = runBlocking {
        fixture().use { fixture -> assertEquals(1, requireNotNull(fixture.client.searchDescriptor()).schemaVersion) }
        for ((declaration, expected) in listOf(
            "api.getSearchDescriptorV2=undefined;" to SourceErrorCode.EXTENSION_RUNTIME_FAILURE,
            "api.getSearchDescriptorV2=1;" to SourceErrorCode.EXTENSION_RUNTIME_FAILURE,
            "Object.setPrototypeOf(api,{getSearchDescriptorV2:()=>descriptor});" to SourceErrorCode.EXTENSION_RUNTIME_FAILURE,
            "Object.defineProperty(api,'getSearchDescriptorV2',{get(){api.parseSearch=()=>({items:[]}); throw new Error('accessor');}});" to
                SourceErrorCode.EXTENSION_RUNTIME_FAILURE,
            "api.getSearchDescriptorV2=()=>{throw new Error('function body');};" to SourceErrorCode.EXTENSION_RUNTIME_FAILURE,
            "api.getSearchDescriptorV2=()=>null;" to SourceErrorCode.MALFORMED_SOURCE_RESPONSE,
            "api.getSearchDescriptorV2=()=>({...descriptor,schemaVersion:2,automaticReadRecovery:false});" to
                SourceErrorCode.MALFORMED_SOURCE_RESPONSE,
        )) {
            fixture(mutation = declaration).use { fixture ->
                expect(expected) { fixture.client.searchDescriptor() }
                assertTrue(fixture.nativeUrls.isEmpty())
                assertEquals("legacy-7", fixture.client.search("query", page = 7).single().title)
            }
        }
    }

    @Test fun v2ChapterChecksParserBeforeTransportAndNeverUsesLegacyParser() = runBlocking {
        val exports = """
            api.getSearchDescriptorV2=()=>({...descriptor,schemaVersion:2,automaticReadRecovery:false});
            api.buildSearchRequestV2=()=>null;
            api.parseSearchStepV2=()=>null;
            api.parseDetailV2=()=>null;
            api.buildChapterRequest=url=>net(url);
            api.parseChapter=()=>{throw new Error('never fall back');};
        """.trimIndent()
        val origin = "https://www.wenku8.net"
        val chapter = SourceChapter("chapter-1", "Chapter", "$origin/read/123/1")
        for (declaration in listOf("", "api.parseChapterV2=42;",
            "Object.defineProperty(api,'parseChapterV2',{get(){throw new Error('getter');}});")) {
            fixture("org.tsuyomi.wenku8", origin, mutation = exports + "\n" + declaration).use { fixture ->
                val descriptor = requireNotNull(fixture.client.searchDescriptor())
                assertEquals(2, descriptor.schemaVersion)
                assertTrue(descriptor.directoryAvailable)
                expect(SourceErrorCode.MALFORMED_SOURCE_RESPONSE) { fixture.client.chapterRequestUrl(chapter, "123") }
                expect(SourceErrorCode.MALFORMED_SOURCE_RESPONSE) { fixture.client.chapter(chapter, "123") }
                assertTrue(fixture.nativeUrls.isEmpty())
            }
        }
        fixture("org.tsuyomi.wenku8", origin, mutation = exports + """
            api.parseChapterV2=(html,remoteBookId,contentId)=>({version:2,kind:'chapter',
              identity:{sourceId:source,remoteBookId,contentId},title:'V2 Chapter',revision:'fixture',
              contentDigest:'1'.repeat(64),anchors:[],blocks:[{id:'body',kind:'paragraph',text:html,spans:[]}]});
        """).use { fixture ->
            assertEquals("V2 Chapter", fixture.client.chapter(chapter, "123").title)
            assertEquals(listOf(chapter.url), fixture.nativeUrls)
        }
    }

    private fun chapter(number: Int) = SourceChapter("chapter-$number", "Chapter $number", "https://www.wenku8.net/read/123/$number")

    private suspend fun chapterFixture(
        verified: HostNetworkGateway? = null,
        cache: HostNetworkCache = InMemoryHostNetworkCache(),
        mutation: String = "",
        native: suspend (HostHttpRequest) -> HostHttpResponse = { response(it, "verification") },
    ) = fixture("org.tsuyomi.wenku8", "https://www.wenku8.net", cache = cache, verifiedGet = verified, native = native,
        mutation = """
            api.buildChapterRequest=url=>({...net(url),cache:'default'});
            api.parseChapter=(html,remoteBookId,contentId)=>({version:2,kind:'chapter',
              identity:{sourceId:source,remoteBookId,contentId},title:html,revision:'fixture',
              contentDigest:'1'.repeat(64),anchors:[],blocks:[{id:'body',kind:'paragraph',text:html,spans:[]}]});
            $mutation
        """.trimIndent())

    private fun retainedChapter(body: String): InMemoryHostNetworkCache = InMemoryHostNetworkCache().apply {
        put(HostNetworkCacheKey("org.tsuyomi.wenku8", "0.9.0", "GET:${chapter(1).url}", DecodeMode.UTF8),
            SourceNetworkResponse(200, chapter(1).url, emptyMap(), body, null, DecodeMode.UTF8,
                NetworkCacheState.MISS, "previous-install"))
    }

    private suspend fun expectStage(code: SourceErrorCode, stage: String, action: suspend () -> Any?): String {
        try { action(); throw AssertionError("Expected $code at $stage") }
        catch (failure: SourceException) {
            assertEquals(code, failure.code)
            assertEquals(stage, failure.diagnostic.stage)
            return failure.diagnostic.safeCode
        }
    }

    private val rejectPages = """
        const parse=api.parseChapter;
        api.parseChapter=(html,...args)=>html==='dto'?{version:2}:parse(html,...args);
        api.classifyPage=html=>html==='empty'?'empty-content':html==='wrong'?'malformed':
            html==='down'?'maintenance':html==='verification'?'verification-required':'ok';
    """.trimIndent()

    @Test fun typedPageAndDtoRejectionsRecoverOnNextReadIncludingPreviousInstallation() = runBlocking {
        for (preloaded in listOf(false, true)) for (bad in listOf("empty", "wrong", "dto", "down")) {
            val backing = if (preloaded) retainedChapter(bad) else InMemoryHostNetworkCache()
            var calls = 0
            chapterFixture(cache = backing, mutation = rejectPages) {
                calls++
                response(it, if (!preloaded && calls == 1) bad else "correct")
            }.use { fixture ->
                suspend fun read() = fixture.client.chapter(chapter(1), "123")
                when (bad) {
                    "empty" -> expectStage(SourceErrorCode.EMPTY_SOURCE_RESPONSE, "chapter-classify") { read() }
                    "wrong" -> expectStage(SourceErrorCode.MALFORMED_SOURCE_RESPONSE, "chapter-classify") { read() }
                    "dto" -> expectStage(SourceErrorCode.MALFORMED_SOURCE_RESPONSE, "chapter-parse") { read() }
                    else -> try { read(); throw AssertionError("Expected maintenance") }
                        catch (error: SourceProjectionException) { assertEquals(SourceFailureCodeV1.MAINTENANCE, error.code) }
                }
                assertEquals(if (preloaded) 0 else 1, calls)
                expect(SourceErrorCode.NETWORK_OFFLINE) { fixture.client.chapter(chapter(1), "123", offlineOnly = true) }
                assertEquals("correct", read().title)
                assertEquals("correct", read().title)
                assertEquals(if (preloaded) 1 else 2, calls)
            }
        }
    }

    @Test fun detailAndDirectoryDtoFailuresEvictActualBuiltKeys() = runBlocking {
        for (detail in listOf(true, false)) {
            var body = "bad"
            fixture("org.tsuyomi.wenku8", "https://www.wenku8.net", mutation = """
                api.buildDetailRequest=api.buildDirectoryRequest=id=>({...net(origin+'/source/'+id),cache:'default',semanticCacheKey:'book:'+id});
                api.parseDetail=html=>html==='bad'?[]:{summary:{...summary(),title:html,remoteBookId:html==='foreign'?'456':'123'},tags:[]};
                api.parseDirectory=(html,id)=>({sourceId:source,remoteBookId:html==='foreign'?'456':id,
                    chapters:html==='bad'?[{}]:[{chapterId:'1',title:html,url:origin+'/chapter/1'}]});
            """, native = { response(it, body) }).use { fixture ->
                suspend fun read() = if (detail) fixture.client.detail("123").summary.title
                    else fixture.client.directory("123").chapters.single().title
                for (invalid in listOf("bad", "foreign")) {
                    body = invalid
                    expectStage(SourceErrorCode.MALFORMED_SOURCE_RESPONSE, if (detail) "detail-parse" else "directory-parse") { read() }
                }
                body = "recovered"
                assertEquals(body, read())
                assertEquals(body, read())
                assertEquals(3, fixture.nativeUrls.size)
            }
        }
    }

    @Test fun nativeRuntimeFailuresPreserveRawHitsAndExplicitRefreshRecovers() = runBlocking {
        for ((script, expected) in listOf(
            "throw new Error('EMPTY_SOURCE_RESPONSE')" to "js_exception",
            "return new ArrayBuffer(32*1024*1024)" to "memory_limit",
            "while(true){}" to "execution_limit",
        )) {
            val backing = retainedChapter("retained")
            val classifier = expected != "js_exception"
            val export = if (classifier) "classifyPage" else "parseChapter"
            chapterFixture(cache = backing, mutation = """
                const original=api.$export;
                api.$export=(html,...args)=>{if(html==='retained'){$script;} return original(html,...args);};
            """) { response(it, "fresh") }.use { fixture ->
                val code = if (expected == "execution_limit") SourceErrorCode.EXTENSION_TIMEOUT else SourceErrorCode.EXTENSION_RUNTIME_FAILURE
                assertEquals(expected, expectStage(code, if (classifier) "chapter-classify" else "chapter-parse") {
                    fixture.client.chapter(chapter(1), "123")
                })
                assertTrue(fixture.nativeUrls.isEmpty())
                chapterFixture(cache = backing).use { other ->
                    assertEquals("retained", other.client.chapter(chapter(1), "123", offlineOnly = true).title)
                    assertTrue(other.nativeUrls.isEmpty())
                }
                assertEquals("fresh", withSourceReadRefresh { fixture.client.chapter(chapter(1), "123") }.title)
                assertEquals("fresh", fixture.client.chapter(chapter(1), "123", offlineOnly = true).title)
                assertEquals(listOf(chapter(1).url), fixture.nativeUrls)
            }
        }
    }

    @Test fun mainCallerNeverRunsRawReplayRejectionOrPublicationOnMain() = runBlocking {
        val backing = retainedChapter("wrong")
        val cache = object : HostNetworkCache by backing {
            private fun offMain() = assertNotSame(android.os.Looper.getMainLooper(), android.os.Looper.myLooper())
            override fun get(key: HostNetworkCacheKey): SourceNetworkResponse? {
                offMain()
                return backing.get(key)
            }
            override fun beginRefresh(key: HostNetworkCacheKey) = backing.beginRefresh(key).also { offMain() }
            override fun put(key: HostNetworkCacheKey, response: SourceNetworkResponse) {
                offMain()
                backing.put(key, response)
            }
            override fun removeIfSame(key: HostNetworkCacheKey, response: SourceNetworkResponse) {
                offMain()
                backing.removeIfSame(key, response)
            }
        }
        chapterFixture(cache = cache, mutation = rejectPages) { response(it, "valid") }.use { fixture ->
            kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Main) {
                suspend fun read() = fixture.client.chapter(chapter(1), "123")
                expectStage(SourceErrorCode.MALFORMED_SOURCE_RESPONSE, "chapter-classify") { read() }
                assertEquals("valid", read().title)
                assertEquals("valid", withSourceReadRefresh { read() }.title)
                assertEquals(2, fixture.nativeUrls.size)
            }
        }
    }

    @Test fun detailV2EvictsMalformedUrlButKeepsUngrantedOrigin() = runBlocking {
        for (malformed in listOf(true, false)) {
            val bad = if (malformed) "https://www.wenku8.net/bad path" else "https://foreign.example/book"
            var body = bad
            fixture("org.tsuyomi.wenku8", "https://www.wenku8.net", mutation = """
                api.getSearchDescriptorV2=()=>({...descriptor,schemaVersion:2,automaticReadRecovery:false});
                api.buildSearchRequestV2=api.parseSearchStepV2=api.parseChapterV2=()=>null;
                api.buildDetailRequest=id=>({...net(origin+'/book/'+id),cache:'default'});
                api.parseDetailV2=html=>({summary:{sourceId:source,remoteBookId:'123',title:'Book',author:null,
                    cover:null,canonicalUrl:html},tags:[]});
            """, native = { response(it, body) }).use { fixture ->
                suspend fun invalid() = expectStage(SourceErrorCode.MALFORMED_SOURCE_RESPONSE, "detail-parse") {
                    fixture.client.detail("123")
                }
                invalid()
                body = "https://www.wenku8.net/book/123"
                if (malformed) assertEquals(body, fixture.client.detail("123").summary.canonicalUrl)
                else invalid()
                assertEquals(if (malformed) 2 else 1, fixture.nativeUrls.size)
            }
        }
    }

    @Test fun olderNetworkRefreshCannotReplaceNewerAcceptedChapterAcrossClients() = runBlocking {
        withTimeout(15_000) {
            val cache = retainedChapter("retained")
            val paused = CompletableDeferred<Unit>()
            val resume = CompletableDeferred<Unit>()
            var afterTransport = -1
            chapterFixture(cache = cache) { afterTransport = 0; response(it, "older") }.use { first ->
                chapterFixture(cache = cache) { response(it, "newer") }.use { second ->
                    val old = async {
                        withSourceReadRefresh {
                            first.client.chapter(chapter(1), "123", admission = {
                                // HTTP and decoded-response admissions still own the source lane.
                                // Pause at the first SDK admission after the gateway releases it.
                                if (afterTransport >= 0 && ++afterTransport == 3) {
                                    paused.complete(Unit)
                                    resume.await()
                                }
                            })
                        }
                    }
                    paused.await()
                    try {
                        assertEquals("newer", withSourceReadRefresh { second.client.chapter(chapter(1), "123") }.title)
                    } finally { resume.complete(Unit) }
                    assertEquals("older", old.await().title)
                    assertEquals("newer", first.client.chapter(chapter(1), "123", offlineOnly = true).title)
                    assertEquals("newer", second.client.chapter(chapter(1), "123").title)
                    assertEquals(1, second.nativeUrls.size)
                }
            }
        }
    }

    private class ObservedChapter(private val backing: HostNetworkCache) : HostNetworkCache by backing {
        var hit = false
        override fun get(key: HostNetworkCacheKey) = backing.get(key).also { if (it != null) hit = true }
    }

    @Test fun lateRawHitCannotRepublishOrEvictANewerRefresh() = runBlocking {
        withTimeout(15_000) {
            for (body in listOf("wrong", "dto", "older")) {
                val paused = CompletableDeferred<Unit>()
                val resume = CompletableDeferred<Unit>()
                val cache = ObservedChapter(retainedChapter(body))
                chapterFixture(cache = cache, mutation = rejectPages) { response(it, "newer") }.use { fixture ->
                    val old = async {
                        suspend fun read() = fixture.client.chapter(chapter(1), "123", admission = {
                            if (cache.hit && paused.complete(Unit)) resume.await()
                        })
                        if (body == "older") assertEquals(body, read().title)
                        else expectStage(SourceErrorCode.MALFORMED_SOURCE_RESPONSE,
                            if (body == "dto") "chapter-parse" else "chapter-classify") { read() }
                    }
                    paused.await()
                    try {
                        assertEquals("newer", withSourceReadRefresh { fixture.client.chapter(chapter(1), "123") }.title)
                    } finally { resume.complete(Unit) }
                    old.await()
                    assertEquals("newer", fixture.client.chapter(chapter(1), "123", offlineOnly = true).title)
                    assertEquals("newer", fixture.client.chapter(chapter(1), "123").title)
                    assertEquals(listOf(chapter(1).url), fixture.nativeUrls)
                }
            }
        }
    }

    @Test fun cancelledOrRetiredHitNeverSendsOrEvicts() = runBlocking {
        for (retire in listOf(true, false)) {
            val cache = ObservedChapter(retainedChapter("retained"))
            chapterFixture(cache = cache).use { fixture ->
                try {
                    fixture.client.chapter(chapter(1), "123", admission = {
                        if (cache.hit) {
                            if (retire) fixture.client.retireForegroundReads() else throw CancellationException("cancel")
                        }
                    })
                    throw AssertionError("Retired read escaped")
                } catch (_: CancellationException) { }
                assertEquals("retained", fixture.client.chapter(chapter(1), "123", offlineOnly = true).title)
                assertTrue(fixture.nativeUrls.isEmpty())
            }
        }
    }

    @Test fun verifiedRecoveryAndStickyTransportDoNotRememberRejectedDtos() = runBlocking {
        var verified = 0
        chapterFixture(gateway { response(it, if (++verified % 2 == 1) "dto" else "valid") }, mutation = rejectPages).use { fixture ->
            for (number in 1..2) {
                val target = chapter(number)
                expectStage(SourceErrorCode.MALFORMED_SOURCE_RESPONSE, "chapter-parse") { fixture.client.chapter(target, "123") }
                assertEquals(number * 2 - 1, verified)
                expect(SourceErrorCode.NETWORK_OFFLINE) { fixture.client.chapter(target, "123", offlineOnly = true) }
                assertEquals("valid", fixture.client.chapter(target, "123").title)
                assertEquals("valid", fixture.client.chapter(target, "123", offlineOnly = true).title)
                assertEquals(number * 2, verified)
            }
            assertEquals(listOf(chapter(1).url), fixture.nativeUrls)
        }
    }

    @Test fun failedFreshReadLeavesPriorGoodAndFallbackRejectsOnlyItsOwnRecord() = runBlocking {
        val backing = retainedChapter("valid")
        var body = "dto"
        chapterFixture(cache = backing, mutation = rejectPages + "\napi.buildChapterRequest=url=>net(url);") {
            response(it, body)
        }.use { fixture ->
            expectStage(SourceErrorCode.MALFORMED_SOURCE_RESPONSE, "chapter-parse") {
                withSourceReadRefresh { fixture.client.chapter(chapter(1), "123") }
            }
            body = "verification"
            assertEquals("valid", fixture.client.chapter(chapter(1), "123").title)
            expect(SourceErrorCode.VERIFICATION_REQUIRED) { withSourceReadRefresh { fixture.client.chapter(chapter(1), "123") } }
            assertEquals("valid", fixture.client.chapter(chapter(1), "123", offlineOnly = true).title)
            assertEquals(3, fixture.nativeUrls.size)
        }
        for (bad in listOf("wrong", "dto")) {
            chapterFixture(cache = retainedChapter(bad), mutation = rejectPages + "\napi.buildChapterRequest=url=>net(url);").use { fixture ->
                expectStage(SourceErrorCode.MALFORMED_SOURCE_RESPONSE, if (bad == "wrong") "chapter-classify" else "chapter-parse") {
                    fixture.client.chapter(chapter(1), "123")
                }
                expect(SourceErrorCode.NETWORK_OFFLINE) { fixture.client.chapter(chapter(1), "123", offlineOnly = true) }
                assertEquals(listOf(chapter(1).url), fixture.nativeUrls)
            }
        }
    }

    @Test fun adjacentChallengeStaysNativeAndDoesNotConsumeOrClearForegroundStickyRetry() = runBlocking {
        val verified = mutableListOf<String>()
        chapterFixture(gateway { verified += it.url.toString(); response(it, "verified") }).use { fixture ->
            // The foreground retry for chapter 1 establishes the sticky window for chapter 2.
            for (number in 1..2) {
                val target = chapter(number)
                var submissions = 0
                expect(SourceErrorCode.VERIFICATION_REQUIRED) {
                    AdjacentSourceRequests().run { fixture.client.chapter(target, "123", onSubmitted = { submissions++ }) }
                }
                assertEquals(1, submissions)
                assertEquals(number - 1, verified.size)
                assertEquals(target.url, fixture.nativeUrls.last())
                submissions = 0
                assertEquals("verified", fixture.client.chapter(target, "123", onSubmitted = { submissions++ }).title)
                assertEquals(1, submissions)
                assertEquals(number, verified.size)
            }
            assertEquals(listOf(chapter(1).url, chapter(1).url, chapter(2).url), fixture.nativeUrls)
            assertEquals(listOf(chapter(1).url, chapter(2).url), verified)
        }
    }

    @Test fun promotionDuringPostTransportAdmissionAllowsOneVerifiedRetryWithoutResubmission() = runBlocking {
        withTimeout(10_000) {
            val priority = AdjacentSourceRequests()
            val returned = CompletableDeferred<Unit>()
            val resume = CompletableDeferred<Unit>()
            var submissions = 0
            var verified = 0
            chapterFixture(gateway { verified++; response(it, "verified") }).use { fixture ->
                val read = async {
                    priority.run {
                        fixture.client.chapter(chapter(1), "123", onSubmitted = { submissions++ }, admission = {
                            if (fixture.nativeUrls.isNotEmpty() && returned.complete(Unit)) resume.await()
                        })
                    }
                }
                returned.await()
                assertEquals(1, submissions)
                assertEquals(0, verified)
                priority.promote()
                resume.complete(Unit)
                assertEquals("verified", read.await().title)
                assertEquals(listOf(chapter(1).url), fixture.nativeUrls)
                assertEquals(1, verified)
                assertEquals(1, submissions)
            }
        }
    }

    @Test fun ordinaryAndStickyRawHitsSubmitOnceBeforeChapterProcessing() = runBlocking {
        withTimeout(10_000) {
            for (sticky in listOf(false, true)) {
                val backing = InMemoryHostNetworkCache()
                val events = mutableListOf<String>()
                val cache = object : HostNetworkCache by backing {
                    override fun get(key: HostNetworkCacheKey) = backing.get(key).also { events += if (it == null) "miss" else "hit" }
                    override fun put(key: HostNetworkCacheKey, response: SourceNetworkResponse) {
                        events += "classified"
                        backing.put(key, response)
                    }
                }
                var verified = 0
                val browser = gateway { verified++; response(it, "verified") }
                chapterFixture(browser, cache) { response(it, if (sticky) "verification" else "native") }.use { fixture ->
                    val expected = if (sticky) "verified" else "native"
                    assertEquals(expected, fixture.client.chapter(chapter(1), "123").title)
                    events.clear()
                    val processing = CompletableDeferred<Unit>()
                    val resume = CompletableDeferred<Unit>()
                    val read = async {
                        fixture.client.chapter(chapter(1), "123", onSubmitted = { events += "submitted" }, admission = {
                            if (events.lastOrNull() == "hit") events += "admitted"
                            if (events.lastOrNull() == "submitted" && processing.complete(Unit)) resume.await()
                        })
                    }
                    processing.await()
                    assertEquals(listOf("hit", "admitted", "submitted"), events)
                    resume.complete(Unit)
                    assertEquals(expected, read.await().title)
                    assertEquals(listOf("hit", "admitted", "submitted"), events)
                    assertEquals(listOf(chapter(1).url), fixture.nativeUrls)
                    assertEquals(if (sticky) 1 else 0, verified)
                }
            }
        }
    }

    @Test fun stickyOfflineProbeMissWaitsForVerifiedGatewaySubmission() = runBlocking {
        withTimeout(10_000) {
            val preparing = CompletableDeferred<Unit>()
            val resume = CompletableDeferred<Unit>()
            var submissions = 0
            val atTransport = mutableListOf<Int>()
            val backing = InMemoryHostNetworkCache()
            var misses = 0
            val cache = object : HostNetworkCache by backing {
                override fun get(key: HostNetworkCacheKey) = backing.get(key).also { if (it == null) misses++ }
            }
            chapterFixture(gateway { atTransport += submissions; response(it, "verified") }, cache).use { fixture ->
                assertEquals("verified", fixture.client.chapter(chapter(1), "123").title)
                misses = 0
                val read = async {
                    fixture.client.chapter(chapter(2), "123", onSubmitted = { submissions++ }, admission = {
                        if (misses > 0 && preparing.complete(Unit)) resume.await()
                    })
                }
                preparing.await()
                assertEquals(1, misses)
                assertEquals(0, submissions)
                assertEquals(listOf(0), atTransport)
                resume.complete(Unit)
                assertEquals("verified", read.await().title)
                assertEquals(listOf(0, 1), atTransport)
                assertEquals(1, submissions)
                assertEquals(listOf(chapter(1).url), fixture.nativeUrls)
            }
        }
    }

    @Test fun closedBuilderAndParserFailuresPreserveTypedSemantics() = runBlocking {
        for ((wire, typed) in listOf("invalid-input" to SourceErrorCode.INVALID_SEARCH_INPUT,
            "cursor-expired" to SourceErrorCode.SEARCH_CURSOR_EXPIRED, "rate-limited" to SourceErrorCode.RATE_LIMITED)) {
            for (function in listOf("buildSearchRequestV1", "parseSearchStepV1")) {
                fixture(mutation = "api.$function=()=>({kind:'error',code:'$wire'});").use { fixture ->
                    expect(typed) { fixture.client.searchPage(query()) }
                    assertNull(fixture.client.pausedSearch("attempt-1"))
                    assertEquals(if (function == "buildSearchRequestV1") 0 else 1, fixture.nativeUrls.size)
                }
            }
        }
        for (body in listOf("{kind:'error',code:'empty'}", "{kind:'error',code:'invalid-input',message:'secret'}",
            "{kind:'error',code:4}")) {
            fixture(mutation = "api.parseSearchStepV1=()=>($body);").use { fixture ->
                expect(SourceErrorCode.MALFORMED_SOURCE_RESPONSE) { fixture.client.searchPage(query()) }
            }
        }
    }

    @Test fun classifierAndHttpFailuresCannotMasqueradeAsEmptyPagesOrImplicitRetry() = runBlocking {
        for ((wire, typed) in listOf("login-required" to SourceErrorCode.SESSION_REQUIRED,
            "session-required" to SourceErrorCode.SESSION_REQUIRED, "verification-required" to SourceErrorCode.VERIFICATION_REQUIRED,
            "session-expired" to SourceErrorCode.SEARCH_CURSOR_EXPIRED, "cursor-expired" to SourceErrorCode.SEARCH_CURSOR_EXPIRED,
            "rate-limited" to SourceErrorCode.RATE_LIMITED, "invalid-input" to SourceErrorCode.INVALID_SEARCH_INPUT,
            "parse-error" to SourceErrorCode.MALFORMED_SOURCE_RESPONSE, "unknown" to SourceErrorCode.MALFORMED_SOURCE_RESPONSE)) {
            fixture(mutation = "api.classifyPage=()=>'$wire';").use { fixture ->
                expect(typed) { fixture.client.searchPage(query().copy(cursor = "live-cursor")) }
                assertEquals(1, fixture.nativeUrls.size)
            }
        }
        fixture(mutation = "api.classifyPage=()=> 'session-expired';").use { fixture ->
            expect(SourceErrorCode.SESSION_REQUIRED) { fixture.client.searchPage(query()) }
        }
        fixture(native = { request -> response(request, "page").copy(status = 429) }).use { fixture ->
            expect(SourceErrorCode.RATE_LIMITED) { fixture.client.searchPage(query()) }
            assertNull(fixture.client.pausedSearch("attempt-1"))
        }
        val url = "https://www.wenku8.net"
        for ((status, body, expected) in listOf(
            Triple(403, "page", SourceErrorCode.ACCESS_DENIED),
            Triple(403, "login", SourceErrorCode.SESSION_REQUIRED),
            Triple(403, "verification", SourceErrorCode.VERIFICATION_REQUIRED),
            Triple(401, "page", SourceErrorCode.SESSION_REQUIRED),
            Triple(404, "page", SourceErrorCode.EMPTY_SOURCE_RESPONSE),
            Triple(200, "", SourceErrorCode.EMPTY_SOURCE_RESPONSE),
        )) {
            fixture(WENKU8_SOURCE_ID, url,
                mutation = "api.classifyPage=html=>html==='login'?'session-required':html==='verification'?'verification-required':'ok';",
                native = { request -> response(request, body).copy(status = status) },
            ).use { fixture ->
                val request = query(WENKU8_SOURCE_ID)
                expect(expected) { fixture.client.searchPage(request) }
                assertEquals(1, fixture.nativeUrls.size)
                val paused = fixture.client.pausedSearch(request.requestId)
                assertEquals(expected in setOf(SourceErrorCode.SESSION_REQUIRED, SourceErrorCode.VERIFICATION_REQUIRED), paused != null)
            }
        }
        fixture(WENKU8_SOURCE_ID, url, native = { request ->
            response(request, "").copy(status = 403, headers = HostResponseHeaders.of("CF-Mitigated" to "challenge"))
        }).use { fixture ->
            val request = query(WENKU8_SOURCE_ID)
            expect(SourceErrorCode.VERIFICATION_REQUIRED) { fixture.client.searchPage(request) }
            assertTrue(requireNotNull(fixture.client.pausedSearch(request.requestId)).foregroundPageEligible)
            assertEquals(1, fixture.nativeUrls.size)
        }
    }

    @Test fun hostRequestSelectionsAreRejectedBeforeAnyTransport() = runBlocking {
        fixture().use { fixture ->
            for (invalid in listOf(query().copy(filters = mapOf("unknown" to "all")),
                query().copy(kind = SourceSearchKind.AUTHOR), query().copy(kind = SourceSearchKind.TAG),
                query().copy(sourceId = "org.tsuyomi.esjzone"))) {
                expect(SourceErrorCode.INVALID_SEARCH_INPUT) { fixture.client.searchPage(invalid) }
            }
            assertEquals(0, fixture.nativeUrls.size)
        }
    }

    @Test fun extraStepsUnsafeGetsAndMismatchedPagesAreRejectedWithoutFallback() = runBlocking {
        fixture(mutation = "api.parseSearchStepV1=()=>({kind:'request',request:net(origin+'/extra')});").use { fixture ->
            expect(SourceErrorCode.MALFORMED_SOURCE_RESPONSE) { fixture.client.searchPage(query()) }
            assertEquals(2, fixture.nativeUrls.size)
        }
        for (build in listOf("({...net(origin+'/search'),method:'POST'})", "net('https://foreign.example/search')",
            "({...net(origin+'/search'),headers:{Cookie:'secret'}})")) {
            fixture(mutation = "api.buildSearchRequestV1=()=>($build);").use { fixture ->
                try { fixture.client.searchPage(query()); throw AssertionError("Unsafe request admitted") }
                catch (_: SourceException) { assertEquals(0, fixture.nativeUrls.size) }
            }
        }
        for (pageMutation in listOf("p.requestId='foreign';", "p.sourceId='org.tsuyomi.foreign';",
            "p.items.push(p.items[0]);", "p.extra='not-closed';", "p.items[0].authorReference.id=null;")) {
            fixture(mutation = "api.parseSearchStepV1=(html,url,r)=>{const p=page(r);$pageMutation return {kind:'page',page:p};};").use { fixture ->
                expect(SourceErrorCode.MALFORMED_SOURCE_RESPONSE) { fixture.client.searchPage(query()) }
            }
        }
    }

    @Test fun sourceCacheHintsNeverReadWriteOrRememberRawTokenPagesAndVerifiedGetFollowsGate() = runBlocking {
        val cache = object : HostNetworkCache {
            override fun beginRefresh(key: HostNetworkCacheKey) = error("Raw search cache refresh")
            override fun get(key: HostNetworkCacheKey): SourceNetworkResponse? = throw AssertionError("Raw search cache read")
            override fun put(key: HostNetworkCacheKey, response: SourceNetworkResponse) = throw AssertionError("Raw search cache write")
            override fun remove(key: HostNetworkCacheKey) = throw AssertionError("Raw search cache eviction")
            override fun removeIfSame(key: HostNetworkCacheKey, response: SourceNetworkResponse) = throw AssertionError("Raw search cache eviction")
            override fun putIfAbsent(key: HostNetworkCacheKey, response: SourceNetworkResponse) = throw AssertionError("Raw search cache write")
        }
        for (mode in listOf("default", "validate", "offline-only", "network-only")) {
            fixture(cache = cache, mutation = "api.buildSearchRequestV1=()=>({...net(origin+'/search?searchid=secret'),cache:'$mode',semanticCacheKey:'secret'});").use { fixture ->
                fixture.client.searchPage(query())
                assertEquals(1, fixture.nativeUrls.size)
            }
        }
        var automaticVerifiedCalls = 0
        val verified = gateway { request -> automaticVerifiedCalls++; response(request, "page") }
        fixture(cache = cache, verifiedGet = verified, verifiedGetAllowed = { false }, native = { request -> response(request, "verification") }).use { fixture ->
            expect(SourceErrorCode.VERIFICATION_REQUIRED) { fixture.client.searchPage(query()) }
            assertEquals(0, automaticVerifiedCalls)
            assertEquals(1, fixture.nativeUrls.size)
        }
        fixture(cache = cache, verifiedGet = verified, verifiedGetAllowed = { true }, native = { request -> response(request, "verification") }).use { fixture ->
            val page = fixture.client.searchPage(query())
            assertEquals(1, page.items.size)
            assertEquals(1, automaticVerifiedCalls)
            assertEquals(1, fixture.nativeUrls.size)
            assertNull(fixture.client.pausedSearch(page.requestId))
        }
    }

    @Test fun verifiedGetFallbackSurfacesVerifiedClassificationFailureInsteadOfStaleChallenge() = runBlocking {
        val mutation = """
            api.classifyPage=html=>html==='verification'?'verification-required':html==='malformed'?'malformed':html==='login'?'session-required':'ok';
        """.trimIndent()
        for ((verifiedBody, expectedError) in listOf(
            "malformed" to SourceErrorCode.MALFORMED_SOURCE_RESPONSE,
            "login" to SourceErrorCode.SESSION_REQUIRED,
        )) {
            var verifiedCalls = 0
            val verified = gateway { request -> verifiedCalls++; response(request, verifiedBody) }
            fixture(
                source = "org.tsuyomi.wenku8",
                origin = "https://www.wenku8.net",
                mutation = mutation,
                ordinaryReads = true,
                verifiedGet = verified,
                native = { request -> response(request, "verification") },
            ).use { fixture ->
                expect(expectedError) { fixture.client.listRemoteLibrary(null) }
                assertEquals(1, verifiedCalls)
            }
        }
    }

    @Test fun directoryCompletenessAcceptsOnlyABooleanOrLegacyOmission() = runBlocking {
        var body = "omitted"
        fixture(source = "org.tsuyomi.wenku8", origin = "https://www.wenku8.net", native = { response(it, body) },
            mutation = """
                api.buildDirectoryRequest=id=>net(origin+'/directory/'+id);
                api.parseDirectory=(html,id)=>({sourceId:source,remoteBookId:id,
                  chapters:[{chapterId:'one',title:'Known chapter',url:origin+'/chapter/one'}],
                  ...(html==='omitted'?{}:{complete:JSON.parse(html)})});
            """.trimIndent()).use { fixture ->
            for ((wire, expected) in listOf("omitted" to true, "true" to true, "false" to false)) {
                body = wire
                val directory = fixture.client.directory("123")
                assertEquals(wire, expected, directory.complete)
                assertEquals("one", directory.chapters.single().chapterId)
            }
            for (wire in listOf("null", "\"true\"", "\"false\"", "0", "{}", "[]")) {
                body = wire
                expect(SourceErrorCode.MALFORMED_SOURCE_RESPONSE) { fixture.client.directory("123") }
            }
        }
    }

    @Test fun directoryKeepsValidUnavailableRangesAndActualChapters() = runBlocking {
        var body = "{}"
        fixture(source = "org.tsuyomi.wenku8", origin = "https://www.wenku8.net", native = { response(it, body) },
            mutation = """
                api.buildDirectoryRequest=id=>net(origin+'/directory/'+id);
                api.parseDirectory=(html,id)=>({sourceId:source,remoteBookId:id,
                  chapters:[{chapterId:'one',title:'Known chapter',url:origin+'/chapter/one'}],
                  ...JSON.parse(html)});
            """.trimIndent()).use { fixture ->
            val legacy = fixture.client.directory("123")
            assertTrue(legacy.unavailableChapterRanges.isEmpty())
            for (field in listOf("null", "{}", "[]", "\"not an array\"")) {
                body = """{"unavailableChapterRanges":$field}"""
                assertEquals(field, legacy, fixture.client.directory("123"))
            }
            body = """{"complete":false,"unavailableChapterRanges":[
                {"start":2147483647,"end":2147483647}, null, [], {},
                {"start":"1","end":2}, {"start":1,"end":true}, {"start":0,"end":2},
                {"start":2,"end":1}, {"start":1.5,"end":2}, {"start":1,"end":2147483648},
                {"start":1,"end":238}
            ]}""".trimIndent()
            assertEquals(legacy.copy(complete = false, unavailableChapterRanges = listOf(Int.MAX_VALUE..Int.MAX_VALUE, 1..238)),
                fixture.client.directory("123"))

            body = """{"chapters":[],"unavailableChapterRanges":[{"start":1,"end":238}]}"""
            assertEquals(legacy.copy(chapters = emptyList(), unavailableChapterRanges = listOf(1..238)), fixture.client.directory("123"))
            body = """{"chapters":[],"unavailableChapterRanges":[{"start":9,"end":2}]}"""
            expect(SourceErrorCode.MALFORMED_SOURCE_RESPONSE) { fixture.client.directory("123") }
        }
    }

    @Test fun explicitReadRefreshBypassesRetainedRawCacheWithoutChangingOrdinaryOrOfflineReads() = runBlocking {
        for (operation in listOf("home", "detail", "directory")) {
            val records = InMemoryHostNetworkCache()
            var cacheReads = 0
            val cache = object : HostNetworkCache by records {
                override fun get(key: HostNetworkCacheKey): SourceNetworkResponse? { cacheReads++; return records.get(key) }
            }
            var body = "retained"
            fixture(source = "org.tsuyomi.wenku8", origin = "https://www.wenku8.net", ordinaryReads = true,
                cache = cache, native = { response(it, body) }, mutation = """
                    const cachedNet=url=>({...net(url),cache:'default'});
                    api.buildHomeRequest=()=>cachedNet(origin+'/ordinary-home');
                    api.parseHome=html=>({schemaVersion:1,title:html,filters:[],selectedFilters:{},
                      sections:[{id:'books',title:'Books',items:[summary()]}],nextCursor:null,complete:true});
                    api.buildDetailRequest=id=>cachedNet(origin+'/book/'+id);
                    api.parseDetail=html=>({summary:{...summary(),title:html},description:null,tags:[],status:null});
                    api.buildDirectoryRequest=id=>cachedNet(origin+'/directory/'+id);
                    api.parseDirectory=(html,id)=>({sourceId:source,remoteBookId:id,
                      chapters:[{chapterId:'one',title:html,url:origin+'/chapter/one'}]});
                """.trimIndent()).use { fixture ->
                suspend fun read(offlineOnly: Boolean = false): String = when (operation) {
                    "home" -> fixture.client.home(offlineOnly = offlineOnly).title
                    "detail" -> fixture.client.detail("123", offlineOnly = offlineOnly).summary.title
                    else -> fixture.client.directory("123", offlineOnly = offlineOnly).chapters.single().title
                }
                assertEquals("retained", read())
                body = "refreshed"
                assertEquals("retained", read())
                assertEquals(1, fixture.nativeUrls.size)

                val readsBeforeRefresh = cacheReads
                assertEquals("refreshed", withSourceReadRefresh { read() })
                assertEquals("Fresh reads must bypass the real gateway's raw-cache lookup", readsBeforeRefresh, cacheReads)
                assertEquals(2, fixture.nativeUrls.size)
                assertEquals("refreshed", read())
                assertEquals("refreshed", withSourceReadRefresh { read(offlineOnly = true) })
                assertEquals("Ordinary and offline reads must retain the newly classified cache", 2, fixture.nativeUrls.size)
            }
        }
    }

    @Test fun foregroundBookResultIsExactReadOnlyEvidenceUntilClaimed() = runBlocking {
        var signedOut = false
        fixture(source = "org.tsuyomi.wenku8", origin = "https://www.wenku8.net",
            native = { request -> response(request, if (signedOut) "login" else "verification") }, mutation = """
                api.getSearchDescriptorV2=()=>({...descriptor,schemaVersion:2,automaticReadRecovery:false});
                api.buildSearchRequestV2=r=>({request:{...net(origin+'/book/'+r.value+'.htm'),headers:{}},
                  semantics:'read-only',automaticReadRecovery:false});
                api.classifyPage=(html,url,operation)=>html==='verification'?'verification-required':html==='login'?'login-required':
                  operation==='search-v1'?'ok':'malformed';
                api.parseDetailV2=()=>null;
                api.parseSearchStepV2=(html,url,r,step)=>{
                  if(step!==0||r.schemaVersion!==2||r.kind!=='bookId'||r.value!=='1414'||url!==origin+'/book/1414.htm') throw Error('wrong invocation');
                  const {coverUrl,...book}=summary();
                  return {kind:'page',page:{...page(r),schemaVersion:2,requestId:html==='wrong-attempt'?'other':r.requestId,
                    items:[{...book,remoteBookId:r.value,canonicalUrl:url,cover:null}],nextCursor:null}};
                };
            """.trimIndent()).use { fixture ->
            val client = fixture.client
            val request = query("org.tsuyomi.wenku8").copy(kind = SourceSearchKind.BOOK_ID, value = "1414")
            expect(SourceErrorCode.VERIFICATION_REQUIRED) { client.searchPage(request) }
            val paused = requireNotNull(client.pausedSearch(request.requestId))
            val url = paused.networkRequest.url
            assertFalse(client.canUsePausedSearchPage(paused, "$url?different=1", url, "normal"))
            assertFalse(client.canUsePausedSearchPage(paused, url, "$url?different=1", "normal"))
            for (html in listOf("verification", "login", "wrong-attempt")) {
                assertFalse(client.canUsePausedSearchPage(paused, url, url, html))
            }
            assertTrue(client.canUsePausedSearchPage(paused, url, url, "normal"))
            val staged = requireNotNull(client.preparePausedSearchPage(paused, url, url, "normal"))
            assertTrue(client.pausedSearch(request.requestId) === paused)
            assertEquals("1414", staged.page.items.single().identity.remoteBookId)
            assertEquals(listOf(url), fixture.nativeUrls)
            assertTrue(staged.claim())
            assertFalse(staged.claim())
            assertNull(client.pausedSearch(request.requestId))
            assertFalse(client.canUsePausedSearchPage(paused, url, url, "normal"))

            signedOut = true
            expect(SourceErrorCode.SESSION_REQUIRED) { client.searchPage(request) }
            val login = requireNotNull(client.pausedSearch(request.requestId))
            assertTrue(login.automaticResumeAllowed) // explicit GET continuation remains possible
            assertFalse(client.canUsePausedSearchPage(login, url, url, "normal"))
            assertEquals(listOf(url, url), fixture.nativeUrls)
        }
    }

    @Test fun resumeStepZeroConsumesSnapshotOnceThenUsesOriginalNativeStepOne() = runBlocking {
        fixture(native = { request -> response(request, if (request.url.path == "/bootstrap") "verification" else "page") },
            mutation = """
                api.buildSearchRequestV1=()=>net(origin+'/bootstrap');
                const parse=api.parseSearchStepV1;
                let bootstraps=0;
                api.parseSearchStepV1=(html,url,r,step)=>{
                  if(html==='bootstrap' && ++bootstraps!==1) throw Error('probe changed live runtime');
                  return parse(html,url,r,step);
                };
            """.trimIndent()).use { fixture ->
            expect(SourceErrorCode.VERIFICATION_REQUIRED) { fixture.client.searchPage(query()) }
            val paused = requireNotNull(fixture.client.pausedSearch("attempt-1"))
            assertEquals(0, paused.step)
            assertEquals("https://bbs.yamibo.com/bootstrap", paused.networkRequest.url)
            assertFalse(paused.toString().contains("bootstrap"))
            assertFalse(fixture.client.canUsePausedSearchPage(paused, paused.networkRequest.url, paused.networkRequest.url, "bootstrap"))
            assertEquals(1, fixture.nativeUrls.size)
            var snapshots = 0
            val snapshot = gateway { request ->
                snapshots++
                assertEquals(paused.networkRequest.url, request.url.toString())
                response(request, "bootstrap")
            }
            val page = fixture.client.resumeSearchPage(paused, snapshot)
            assertEquals(1, page.items.size)
            assertEquals(1, snapshots)
            assertEquals(listOf("https://bbs.yamibo.com/bootstrap", "https://bbs.yamibo.com/step-one?token=secret"), fixture.nativeUrls)
            assertNull(fixture.client.pausedSearch("attempt-1"))
            expect(SourceErrorCode.SEARCH_RECOVERY_EXPIRED) { fixture.client.resumeSearchPage(paused, snapshot) }
            assertEquals(1, snapshots)
        }
    }

    @Test fun resumedBootstrapFailureRetainsFreshSecondStepNotConsumedSnapshot() = runBlocking {
        fixture(native = { request -> response(request, "verification") },
            mutation = "api.buildSearchRequestV1=()=>net(origin+'/bootstrap');").use { fixture ->
            expect(SourceErrorCode.VERIFICATION_REQUIRED) { fixture.client.searchPage(query()) }
            val bootstrap = requireNotNull(fixture.client.pausedSearch("attempt-1"))
            var snapshots = 0
            val snapshot = gateway { request ->
                snapshots++
                if (snapshots != 1) throw AssertionError("Snapshot bridge reused")
                response(request, "bootstrap")
            }
            expect(SourceErrorCode.VERIFICATION_REQUIRED) { fixture.client.resumeSearchPage(bootstrap, snapshot) }
            val remaining = requireNotNull(fixture.client.pausedSearch("attempt-1"))
            assertEquals(1, remaining.step)
            assertNotEquals(bootstrap.handleId, remaining.handleId)
            assertEquals("https://bbs.yamibo.com/step-one?token=secret", remaining.networkRequest.url)
            assertEquals(1, snapshots)
            assertEquals(2, fixture.nativeUrls.size)
        }
    }

    @Test fun secondStepRecoveryNeverRebuildsBootstrapAndFailureCreatesFreshExactHandle() = runBlocking {
        fixture(native = { request -> response(request, if (request.url.path == "/bootstrap") "bootstrap" else "verification") },
            mutation = "api.buildSearchRequestV1=()=>net(origin+'/bootstrap');").use { fixture ->
            expect(SourceErrorCode.VERIFICATION_REQUIRED) { fixture.client.searchPage(query()) }
            val first = requireNotNull(fixture.client.pausedSearch("attempt-1"))
            assertEquals(1, first.step)
            assertEquals("https://bbs.yamibo.com/step-one?token=secret", first.networkRequest.url)
            val stillBlocked = gateway { request -> response(request, "verification") }
            expect(SourceErrorCode.VERIFICATION_REQUIRED) { fixture.client.resumeSearchPage(first, stillBlocked) }
            val fresh = requireNotNull(fixture.client.pausedSearch("attempt-1"))
            assertNotEquals(first.handleId, fresh.handleId)
            assertEquals(1, fresh.step)
            var snapshotCalls = 0
            val snapshot = gateway { request -> snapshotCalls++; response(request, "page") }
            fixture.client.resumeSearchPage(fresh, snapshot)
            assertEquals(1, snapshotCalls)
            assertEquals(2, fixture.nativeUrls.size)
            expect(SourceErrorCode.SEARCH_RECOVERY_EXPIRED) { fixture.client.resumeSearchPage(first, snapshot) }
        }
    }

    @Test fun foreignSupersededAndClosedHandlesCannotTransportAndLeaseIsRecheckedAfterResponse() = runBlocking {
        fixture(native = { request -> response(request, "verification") }).use { first ->
            expect(SourceErrorCode.VERIFICATION_REQUIRED) { first.client.searchPage(query()) }
            val old = requireNotNull(first.client.pausedSearch("attempt-1"))
            val snapshot = gateway { throw AssertionError("Retired handle transported") }
            fixture().use { foreign -> expect(SourceErrorCode.SEARCH_RECOVERY_EXPIRED) { foreign.client.resumeSearchPage(old, snapshot) } }
            expect(SourceErrorCode.VERIFICATION_REQUIRED) { first.client.searchPage(query().copy(requestId = "attempt-2")) }
            expect(SourceErrorCode.SEARCH_RECOVERY_EXPIRED) { first.client.resumeSearchPage(old, snapshot) }
            val current = requireNotNull(first.client.pausedSearch("attempt-2"))
            first.client.close()
            expect(SourceErrorCode.SEARCH_RECOVERY_EXPIRED) { first.client.resumeSearchPage(current, snapshot) }
        }
        var current = true
        fixture(admission = { if (!current) throw CancellationException("Lease retired") },
            native = { request -> current = false; response(request, "page") }).use { fixture ->
            try { fixture.client.searchPage(query()); throw AssertionError("Retired result admitted") }
            catch (_: CancellationException) { assertEquals(1, fixture.nativeUrls.size) }
        }
    }

    @Test fun foregroundHandoffRevokesPausedSearchAndRejectsLateChallenge() = runBlocking<Unit> {
        withTimeout(10_000) {
            val entered = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            var returned = false
            fixture(admission = { request ->
                if (request.requestId == "late" && returned) {
                    entered.complete(Unit)
                    release.await()
                    throw SourceException(SourceErrorCode.VERIFICATION_REQUIRED,
                        SourceDiagnostic("late-read", "search-admission", "verification-required"))
                }
            }, native = { request -> returned = true; response(request, "verification") }).use { fixture ->
                val client = fixture.client
                expect(SourceErrorCode.VERIFICATION_REQUIRED) { client.searchPage(query()) }
                val handle = requireNotNull(client.pausedSearch(query().requestId))
                client.retireForegroundReads()
                assertNull(client.pausedSearch(query().requestId))
                expect(SourceErrorCode.SEARCH_RECOVERY_EXPIRED) {
                    client.resumeSearchPage(handle, gateway { throw AssertionError("Retired snapshot transported") })
                }
                returned = false
                val old = async { runCatching { client.searchPage(query().copy(requestId = "late")) } }
                try {
                    entered.await()
                    client.retireForegroundReads()
                    release.complete(Unit)
                    assertTrue(old.await().isFailure)
                    assertNull(client.pausedSearch("late"))
                    expect(SourceErrorCode.VERIFICATION_REQUIRED) { client.searchPage(query()) }
                    assertNotSame(handle, requireNotNull(client.pausedSearch(query().requestId)))
                } finally { release.complete(Unit) }
            }
        }
    }

    @Test fun retiredLeaseWaitingForSharedSourceLaneCannotReachTransport() = runBlocking {
        withTimeout(10_000) {
            val entered = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            val queued = CompletableDeferred<Unit>()
            var current = true
            fixture(native = { request -> entered.complete(Unit); release.await(); response(request, "page") }).use { occupying ->
                fixture(admission = {
                    if (!current) throw CancellationException("Lease retired")
                    queued.complete(Unit)
                }).use { waiting ->
                    val holder = async { occupying.client.searchPage(query().copy(requestId = "holder")) }
                    entered.await()
                    val pending = async { waiting.client.searchPage(query()) }
                    queued.await()
                    current = false
                    release.complete(Unit)
                    holder.await()
                    try { pending.await(); throw AssertionError("Retired lane waiter admitted") }
                    catch (_: CancellationException) { assertEquals(0, waiting.nativeUrls.size) }
                }
            }
        }
    }

    @Test fun retiredOrdinaryHomeAndLegacyFavoritesWaitingForSharedLaneCannotDispatch() = runBlocking {
        withTimeout(10_000) {
            for (operation in listOf("home", "favorites-source", "favorites-pull")) {
                val entered = CompletableDeferred<Unit>()
                val release = CompletableDeferred<Unit>()
                val queued = CompletableDeferred<Unit>()
                var sourceEnabled = true
                var pullEnabled = true
                var sourceRevision = 0L
                var pullRevision = 0L
                val capturedSourceRevision = sourceRevision
                val capturedPullRevision = pullRevision
                val admission: suspend () -> Unit = {
                    if (!sourceEnabled || sourceRevision != capturedSourceRevision ||
                        operation != "home" && (!pullEnabled || pullRevision != capturedPullRevision)
                    ) throw CancellationException("User option admission retired")
                    queued.complete(Unit)
                }
                fixture(native = { request -> entered.complete(Unit); release.await(); response(request, "page") }).use { occupying ->
                    fixture(ordinaryReads = true).use { waiting ->
                        val holder = async { occupying.client.searchPage(query().copy(requestId = "ordinary-holder-$operation")) }
                        entered.await()
                        val pending = async {
                            if (operation == "home") waiting.client.home(admission = admission)
                            else waiting.client.listRemoteLibrary(null, admission = admission)
                        }
                        try {
                            queued.await()
                            assertFalse(pending.isCompleted)
                            if (operation == "favorites-pull") {
                                pullEnabled = false; pullRevision++
                                pullEnabled = true; pullRevision++
                            } else {
                                sourceEnabled = false; sourceRevision++
                                sourceEnabled = true; sourceRevision++
                            }
                            release.complete(Unit)
                            holder.await()
                            try { pending.await(); throw AssertionError("Retired ordinary lane waiter dispatched") }
                            catch (_: CancellationException) { }
                            assertTrue("No child physical request may escape the original option epoch", waiting.nativeUrls.isEmpty())
                            assertEquals(1, occupying.nativeUrls.size)
                        } finally { release.complete(Unit) }
                    }
                }
            }
        }
    }

    private suspend fun expect(code: SourceErrorCode, action: suspend () -> Any?) {
        try { action(); throw AssertionError("Expected $code") }
        catch (failure: SourceException) { assertEquals(code, failure.code) }
    }

    private fun query(source: String = "org.tsuyomi.yamibo") =
        SourceSearchRequest(source, "attempt-1", SourceSearchKind.KEYWORD, "测试")

    private class Fixture(val client: SourceExtensionClient, val nativeUrls: MutableList<String>) : AutoCloseable {
        override fun close() = client.close()
    }

    private suspend fun fixture(
        source: String = "org.tsuyomi.yamibo",
        origin: String = "https://bbs.yamibo.com",
        mutation: String = "",
        cache: HostNetworkCache? = null,
        verifiedGet: HostNetworkGateway? = null,
        verifiedGetAllowed: () -> Boolean = { true },
        admission: suspend (SourceSearchRequest) -> Unit = {},
        ordinaryReads: Boolean = false,
        moduleBytes: ByteArray? = null,
        native: suspend (HostHttpRequest) -> HostHttpResponse = { response(it, "page") },
    ): Fixture {
        val script = moduleBytes ?: """
            const source='$source', origin='$origin';
            const kinds=source==='org.tsuyomi.esjzone'?['keyword','tag','bookId','bookUrl']:
              source==='org.tsuyomi.wenku8'?['keyword','title','author','bookId','bookUrl']:['keyword','title','fullText','author','bookId','bookUrl'];
            const descriptor={schemaVersion:1,sourceId:source,queryKinds:kinds,filters:[],
              authorRequiresId:source==='org.tsuyomi.yamibo',directoryAvailable:source==='org.tsuyomi.wenku8'};
            const net=url=>({url,method:'GET',decode:'utf-8',cache:'network-only'});
            const summary=()=>({sourceId:source,remoteBookId:'123',title:'小说',author:'作者',coverUrl:null,
              canonicalUrl:origin+'/book/123',...(source==='org.tsuyomi.esjzone'?{}:{authorReference:{sourceId:source,id:source==='org.tsuyomi.yamibo'?'42':null,name:'作者'}})});
            const page=r=>({schemaVersion:1,sourceId:source,requestId:r.requestId,items:[summary()],nextCursor:'cursor-secret'});
            const api={getSearchDescriptorV1:()=>descriptor,buildSearchRequestV1:r=>net(origin+'/search'),
              parseSearchStepV1:(html,url,r,step)=>html==='bootstrap'?{kind:'request',request:net(origin+'/step-one?token=secret')}:{kind:'page',page:page(r)},
              classifyPage:html=>html==='verification'?'verification-required':'ok',
              buildDetailRequest:id=>net(origin+'/book/'+id),parseDetail:()=>({summary:summary(),description:'真实元数据测试',tags:[],status:null}),
              buildSearchRequest:(q,p)=>net(origin+'/legacy?page='+p),parseSearch:(html,url)=>({items:[{...summary(),title:'legacy-'+url.split('page=')[1]}]})};
            api.buildHomeRequest=()=>net(origin+'/ordinary-home');
            api.parseHome=()=>({schemaVersion:1,title:'Ordinary Home',filters:[],selectedFilters:{},sections:[],nextCursor:null,complete:true});
            api.buildRemoteLibraryRequest=()=>net(origin+'/favorites');
            api.parseRemoteLibrary=()=>({items:[summary()],nextCursor:null,complete:true});
            $mutation
            globalThis.tsuyomiExtension=api;
            export default api;
        """.trimIndent().encodeToByteArray()
        val manifest = HxpManifest(
            SourceId(source), SemanticVersion.parse("1.0.0"), "Search fixture", "Synthetic source wire", origin, null,
            SemanticVersion.parse("1.0.0"), SemanticVersion.parse("2.0.0"), "index.mjs", "a".repeat(64),
            mapOf("index.mjs" to "a".repeat(64)), null,
            HxpCapabilities(HxpNetworkCapability(setOf(HttpsOrigin(origin)), 1, 5_000, 1_048_576),
                HxpCookieCapability(false, emptySet()), HxpWebLoginCapability(false, emptySet()),
                HxpHomeCapability(ordinaryReads), HxpRemoteLibraryCapability(ordinaryReads, emptySet(),
                    if (ordinaryReads) mapOf(RemoteOperation.READ to HxpRemoteOperationPolicy(
                        RemoteOperation.READ, HttpsOrigin(origin), NetworkMethod.GET, "/favorites", null, emptyList(), emptyList(),
                    )) else emptyMap()), 1_048_576),
            HxpResourceLimits(2_000, 16_777_216), "stable",
        )
        val verified = VerifiedHxpPackage(manifest, "a".repeat(64), null, PublisherTrust.LOCAL_UNSIGNED, script, script)
        val urls = mutableListOf<String>()
        val transport = HostHttpTransport { request -> urls += request.url.toString(); native(request) }
        val nativeGateway = if (cache == null) HostNetworkGateway(transport) else HostNetworkGateway(transport, cache)
        return Fixture(SourceExtensionClient.open(verified, nativeGateway, verifiedGet, verifiedGetAllowed = verifiedGetAllowed, searchAdmission = admission), urls)
    }

    private fun gateway(action: suspend (HostHttpRequest) -> HostHttpResponse) = HostNetworkGateway(HostHttpTransport { action(it) })
    private fun response(request: HostHttpRequest, text: String) = HostHttpResponse(200, URI(request.url.toString()),
        HostResponseHeaders.of("Content-Type" to "text/html; charset=utf-8"), text.encodeToByteArray())
}

/** Original producer archives + raw synthetic producer snapshots; all egress is the real fake-transport gateway. */
@RunWith(AndroidJUnit4::class)
class SourcePolicyClientCustodyInstrumentedTest {
    @Test fun requiredExactReleasePairInstallsOpensAndReadsAllSources() = runBlocking {
        val expectedReceipt = InstrumentationRegistry.getArguments().getString("releasePairSha256")
        org.junit.Assume.assumeNotNull(expectedReceipt) // Ordinary Android runs do not supply this fixture.
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val assets = instrumentation.context.assets
        val receipt = assets.open("pair.json").use { it.readBytes() }
        assertEquals(expectedReceipt, sha256(receipt))
        val pair = JSONObject(receipt.toString(Charsets.UTF_8))
        val snapshots = pair.getJSONObject("fixtureSha256")
        val packages = pair.getJSONArray("packages")
        val fixtureRoot = File(instrumentation.targetContext.cacheDir, "extension-pair-${UUID.randomUUID()}")
        fun copyAsset(path: String, expected: String) {
            require('\\' !in path && path.split('/').none { it.isEmpty() || it == "." || it == ".." })
            val bytes = assets.open(path).use { it.readBytes() }
            assertEquals("Fixture digest: $path", expected, sha256(bytes))
            File(fixtureRoot, path).apply { parentFile!!.mkdirs(); writeBytes(bytes) }
        }
        try {
            snapshots.keys().forEach { copyAsset(it, snapshots.getString(it)) }
            val sources = listOf("wenku8", "esjzone", "yamibo")
            val records = (0 until packages.length()).map { packages.getJSONObject(it) }
            assertEquals(sources.map { "org.tsuyomi.$it" }.sorted(), records.map { it.getString("id") }.sorted())
            for (source in sources) {
                val record = records.single { it.getString("id") == "org.tsuyomi.$source" }
                val archivePath = "archives/$source.signed.hxp"
                assertEquals(archivePath, record.getString("path"))
                copyAsset(archivePath, record.getString("archiveSha256"))
                val key = PublisherKey(record.getString("publisherKeyId"), Base64.getDecoder().decode(pair.getString("publicKey")), PublisherTrust.BUILT_IN_TEST)
                installCandidate(source, true, fixtureRoot, key, true) { restored ->
                    assertEquals(record.getString("archiveSha256"), restored.packageSha256)
                    assertEquals(record.getString("version"), restored.manifest.version.original)
                    assertEquals(record.getString("entry"), restored.manifest.entry)
                    val files = record.getJSONObject("files")
                    assertEquals(files.keys().asSequence().associateWith { files.getString(it) }, restored.manifest.files)
                    assertEquals(files.getString(restored.manifest.entry), sha256(restored.readVerifiedEntryModule()))
                    assertEquals(source != "wenku8", restored.sourcePolicy != null)
                }.use { fixture ->
                    assertEquals(2, requireNotNull(fixture.client.searchDescriptor()).schemaVersion)
                    when (source) {
                        "wenku8" -> {
                            val directoryUrl = "https://www.wenku8.net/modules/article/reader.php?aid=1234"
                            val chapterUrl = "$directoryUrl&cid=10001"
                            fixture.responseOverride = { request ->
                                val snapshot = when (request.url.toString()) {
                                    directoryUrl -> "directory"
                                    chapterUrl -> "chapter"
                                    else -> error("Unexpected Wenku8 fixture request: ${request.url}")
                                }
                                fixture.response(request, File(fixtureRoot, "fixtures/wenku8/$snapshot.html").readText())
                            }
                            val chapter = fixture.client.directory("1234").chapters.single { it.chapterId == "10001" }
                            val document = fixture.client.chapter(chapter, "1234")
                            assertTrue(document.blocks.filterIsInstance<ReaderBlock.Paragraph>().any { it.text.contains("清晨的海雾") })
                            assertEquals(listOf(directoryUrl, chapterUrl), fixture.urls)
                        }
                        "esjzone" -> {
                            val chapterUrl = "https://www.wenku8.net/novel/2/2569/97438.htm"
                            val chapter = fixture.client.directory("24680").chapters.single { it.url == chapterUrl }
                            val document = fixture.client.chapter(chapter, "24680")
                            assertTrue(document.blocks.filterIsInstance<ReaderBlock.Paragraph>().any { it.text.contains("受控外部前段") })
                            assertEquals(listOf("https://www.esjzone.one/detail/24680.html", chapterUrl), fixture.urls)
                        }
                        "yamibo" -> {
                            assertEquals(3, fixture.packageInfo.sourcePolicy?.forum?.pageVersion)
                            val installed = fixture.packageInfo
                            val lease = SourceReadLease("org.tsuyomi.yamibo", installed.packageSha256,
                                requireNotNull(installed.effectiveGrantFingerprint), fixture.revision, fixture.generation, "synthetic-forum-authority") {}
                            val operation = fixture.client.beginForumV1(lease, "86420", "86420")
                            val page = fixture.client.forumPage(operation, SourceForumTargetV1.PhysicalPage(1))
                            assertEquals(listOf("9001", "9002", "9003"), page.postOrder)
                            assertEquals("9753", page.document.blocks.filterIsInstance<ReaderBlock.Post>().single { it.postId == "9002" }.authorId)
                            assertNativeThreadEndpoint(fixture.urls.single(), "86420")
                            fixture.client.admitForumPublication(operation)
                        }
                    }
                }
            }
        } finally {
            fixtureRoot.deleteRecursively()
        }
        Unit
    }

    @Test fun originalForumV3ArchivesPreserveListedPhysicalOrderAndIndependentAllAuthorChronology() = runBlocking {
        for (signed in listOf(true, false)) candidate("yamibo", signed).use { fixture ->
            fun row(pid: String, author: String, number: String?, body: String): String =
                """{"pid":"$pid","tid":"86420","authorid":"$author","author":"Fixture author",${if (number == null) "" else "\"number\":\"$number\","}"message":${JsonPrimitive(body)}}"""
            fun response(vararg rows: String) = """{"Variables":{"page":"1","ppp":"3","thread":{"tid":"86420","authorid":"2468","author":"Fixture owner","subject":"Synthetic native catalogue","replies":"5"},"postlist":[${rows.joinToString(",")}]}}"""
            val links = "<a href='#pid9004'>Chapter A</a><a href='#pid9005'>Chapter B</a>"
            val intro = row("9001", "2468", "1", "<p>Introduction.</p>")
            val ordinaryReply = row("9002", "9753", "2", "<p>Reply.</p>")
            val continuation = row("9003", "2468", "3", "<p>Owner continuation.</p>")
            val cases = listOf(
                Triple(response(row("9001", "2468", "1", links), continuation, ordinaryReply),
                    ForumCatalogueSource(ForumCatalogueSourceKind.FIRST, "9001", "2468", 0, 1),
                    listOf("9001", "9003", "9002")),
                Triple(response(intro, row("9006", "2468", "9", links), ordinaryReply, continuation),
                    ForumCatalogueSource(ForumCatalogueSourceKind.LISTED_SECOND, "9006", "2468", 1, 9),
                    listOf("9001", "9002", "9003")),
                Triple(response(intro, row("9002", "9753", null, "<p>Floorless reply.</p>"), row("9003", "2468", "2", links)),
                    ForumCatalogueSource(ForumCatalogueSourceKind.DECLARED_FLOOR_TWO, "9003", "2468", 2, 2),
                    listOf("9001", "9002", "9003")),
            )
            for ((body, expected, physicalOrder) in cases) {
                fixture.responseOverride = { request -> fixture.response(request, body) }
                val revision = fixture.revision; val generation = fixture.generation
                val lease = SourceReadLease("org.tsuyomi.yamibo", fixture.packageInfo.packageSha256,
                    requireNotNull(fixture.packageInfo.effectiveGrantFingerprint), revision, generation, "synthetic-forum-authority") {
                    if (!fixture.current || fixture.revision != revision || fixture.generation != generation)
                        throw SourceProjectionException(SourceFailureCodeV1.CANCELLED)
                }
                val before = fixture.urls.size
                val operation = fixture.client.beginForumV1(lease, "86420", "86420")
                val page: SourceForumPage = fixture.client.forumPage(operation, SourceForumTargetV1.PhysicalPage(1))
                assertEquals(expected, page.catalogueSource)
                assertEquals(listOf("9004", "9005"), page.candidates.map { it.startPid })
                assertTrue(page.candidates.all { it.provenancePostId == expected.postId })
                val posts = page.document.blocks.filterIsInstance<ReaderBlock.Post>()
                val chapterOrder = requireNotNull(page.postOrder)
                assertEquals(physicalOrder, posts.map { it.postId })
                assertEquals(listOf("9001", "9002", "9003"), chapterOrder)
                assertEquals(posts.map { it.postId }.toSet(), chapterOrder.toSet())
                assertEquals("9753", posts.single { it.postId == "9002" }.authorId)
                if (expected.kind == ForumCatalogueSourceKind.LISTED_SECOND)
                    assertFalse(page.document.blocks.filterIsInstance<ReaderBlock.Post>().any { it.postId == expected.postId })
                assertEquals(before + 1, fixture.urls.size)
                assertNativeThreadEndpoint(fixture.urls.last(), "86420")
                fixture.client.admitForumPublication(operation)
            }
        }
    }

    @Test fun originalSignedAndExactLocallyApprovedUnsignedLookupsUseNativeDetailAuthority() = runBlocking {
        for (source in listOf("esjzone", "yamibo")) for (signed in listOf(true, false)) {
            candidate(source, signed).use { fixture ->
                val id = if (source == "esjzone") "24680" else "86420"
                val canonical = if (source == "esjzone") "https://www.esjzone.one/detail/$id.html" else "https://bbs.yamibo.com/thread-$id-1-1.html"
                for ((kind, value) in listOf(SourceSearchKind.BOOK_ID to id, SourceSearchKind.BOOK_URL to canonical)) {
                    val page = fixture.client.searchPage(fixture.query(kind, value))
                    assertEquals(id, page.items.single().identity.remoteBookId)
                    assertEquals(canonical, page.items.single().canonicalUrl)
                    assertNull(page.nextCursor)
                }
                assertEquals(listOf(SourcePolicyNativeReadOperation.DETAIL, SourcePolicyNativeReadOperation.DETAIL), fixture.operations)
                assertEquals(2, fixture.urls.size)
                if (source == "yamibo") assertNativeThreadEndpoint(fixture.urls.first(), id)
                assertEquals(emptySet<String>(), fixture.packageInfo.manifest.capabilities.remoteLibrary.writeOperations)
                val detail = fixture.client.detail(id)
                assertEquals(BookIdentity.Remote("org.tsuyomi.$source", id), detail.summary.identity)
                assertEquals(canonical, detail.summary.canonicalUrl)
                assertEquals(SourcePolicyNativeReadOperation.DETAIL, fixture.operations.last())
                val before = fixture.urls.size
                val captures = fixture.operations.size
                for (invalid in listOf("0", "01", "-1", "100000000000000000000", "異世界", "24680/../1")) {
                    expect(SourceErrorCode.INVALID_SEARCH_INPUT) { fixture.client.searchPage(fixture.query(SourceSearchKind.BOOK_ID, invalid)) }
                }
                for (invalid in listOf(canonical + "#alias", canonical + "?token=secret", "https://foreign.example/detail/$id.html")) {
                    expect(SourceErrorCode.INVALID_SEARCH_INPUT) { fixture.client.searchPage(fixture.query(SourceSearchKind.BOOK_URL, invalid)) }
                }
                assertEquals(before, fixture.urls.size)
                assertEquals(captures, fixture.operations.size)
                if (source == "yamibo") {
                    // Maintained Yamibo raw Message aliases; detail classification deliberately
                    // exposes only login/challenge/rate states and treats other failures as malformed.
                    for ((status, message, expected) in listOf(
                        Triple(200, "not_loggedin", SourceErrorCode.SESSION_REQUIRED),
                        Triple(200, "session_expired", SourceErrorCode.SESSION_REQUIRED),
                        Triple(200, "seccode_error", SourceErrorCode.VERIFICATION_REQUIRED),
                        Triple(200, "nopermission", SourceErrorCode.MALFORMED_SOURCE_RESPONSE),
                        Triple(200, "method_rejected", SourceErrorCode.MALFORMED_SOURCE_RESPONSE),
                        Triple(200, "rate_limited", SourceErrorCode.RATE_LIMITED),
                        Triple(200, "maintenance", SourceErrorCode.MALFORMED_SOURCE_RESPONSE),
                        Triple(200, "server_error", SourceErrorCode.MALFORMED_SOURCE_RESPONSE),
                        Triple(200, "unknown_native_failure", SourceErrorCode.MALFORMED_SOURCE_RESPONSE),
                        Triple(429, "not_loggedin", SourceErrorCode.RATE_LIMITED),
                    )) {
                        fixture.responseOverride = { request ->
                            fixture.response(request, """{"Message":{"messageval":"$message","messagestr":""},"Variables":{}}""")
                                .copy(status = status)
                        }
                        for ((kind, value) in listOf(SourceSearchKind.BOOK_ID to id, SourceSearchKind.BOOK_URL to canonical)) {
                            val lookup = fixture.query(kind, value)
                            val requests = fixture.urls.size
                            if (expected == SourceErrorCode.VERIFICATION_REQUIRED) {
                                try { fixture.client.searchPage(lookup); throw AssertionError("Native challenge published") }
                                catch (failure: SourceProjectionException) {
                                    assertEquals(SourceFailureCodeV1.VERIFICATION_REQUIRED, failure.code)
                                    assertNotNull(failure.readVerification)
                                }
                            } else expect(expected) { fixture.client.searchPage(lookup) }
                            assertEquals(requests + 1, fixture.urls.size)
                            assertEquals(SourcePolicyNativeReadOperation.DETAIL, fixture.operations.last())
                            assertNull(fixture.client.pausedSearch(lookup.requestId))
                        }
                    }
                    fixture.responseOverride = null
                    assertEquals(id, fixture.client.searchPage(fixture.query(SourceSearchKind.BOOK_ID, id)).items.single().identity.remoteBookId)
                }
            }
        }
    }

    @Test fun originalWriterDeclaringArchivesReadWithoutWriteAdmissionAndSettleDeniedActions() = runBlocking {
        for (signed in listOf(true, false)) {
            candidate("yamibo", signed).use { fixture ->
                val policy = requireNotNull(fixture.client.sourcePolicy)
                assertEquals(fixture.packageInfo.sourcePolicy, policy)
                val favorites = requireNotNull(policy.favorites)
                requireNotNull(favorites.add)
                requireNotNull(favorites.remove)
                assertTrue(fixture.packageInfo.effectiveCapabilities.containsAll(setOf("remote-library:write:add", "remote-library:write:remove")))
                assertEquals(emptySet<String>(), fixture.packageInfo.manifest.capabilities.remoteLibrary.writeOperations)
                val book = BookIdentity.Remote("org.tsuyomi.yamibo", "86420")
                val lookup = fixture.client.searchPage(fixture.query(SourceSearchKind.BOOK_ID, book.remoteBookId))
                assertEquals(book, lookup.items.single().identity)
                assertEquals(book, fixture.client.detail(book.remoteBookId).summary.identity)
                val before = fixture.urls.size
                val captures = fixture.operations.size
                val handoffs = fixture.nativeHandoffs
                for (present in listOf(true, false)) {
                    val lease = SourceFavoriteWriteLease(book.sourceId, book.remoteBookId, "42", present,
                        fixture.packageInfo.packageSha256, fixture.packageInfo.manifest.version.original,
                        requireNotNull(fixture.packageInfo.effectiveGrantFingerprint), fixture.revision, fixture.generation,
                        "synthetic-authority", nativeCookieCustody = fixture.client.captureFavoriteCookieCustody())
                    var accepts = 0
                    val settlements = mutableListOf<SourceFavoriteWriteResult?>()
                    val token = lease.directActionToken({ accepts++; true }, { settlements += it })
                    val denial = if (signed) SourceFailureCodeV1.UNSUPPORTED else SourceFailureCodeV1.CANCELLED
                    try {
                        fixture.client.setFavorite(book, present, token)
                        throw AssertionError("Missing native write admission enabled a favorite action")
                    } catch (failure: SourceProjectionException) { assertEquals(denial, failure.code) }
                    assertEquals(0, accepts)
                    assertEquals(listOf<SourceFavoriteWriteResult?>(null), settlements)
                    assertEquals(before, fixture.urls.size)
                    assertEquals(captures, fixture.operations.size)
                    assertEquals(handoffs, fixture.nativeHandoffs)
                    try {
                        fixture.client.setFavorite(book, present, token)
                        throw AssertionError("Settled action token resumed")
                    } catch (_: SourceProjectionException) { }
                    try {
                        lease.directActionToken({ accepts++; true }, { settlements += it })
                        throw AssertionError("Terminal operation reminted its action token")
                    } catch (_: IllegalStateException) { }
                    assertEquals(0, accepts)
                    assertEquals(listOf<SourceFavoriteWriteResult?>(null), settlements)
                    assertEquals(before, fixture.urls.size)
                    assertEquals(captures, fixture.operations.size)
                    assertEquals(handoffs, fixture.nativeHandoffs)
                }
                assertEquals(book, fixture.client.detail(book.remoteBookId).summary.identity)
                assertEquals(before + 1, fixture.urls.size)
                assertEquals(captures + 1, fixture.operations.size)
            }
        }
    }

    @Test fun nativeUpdateV2UsesExactDirectoryGetAndRetiresChangedResponseAuthority() = runBlocking {
        for (signed in listOf(true, false)) candidate("esjzone", signed, nativeSingleHandoff = true).use { fixture ->
            assertTrue(fixture.client.supportsUpdateChecks)
            val initial = fixture.client.checkUpdates("24680", null)
            assertEquals("signed=$signed reason=${initial.reason} handoffs=${fixture.nativeHandoffs}",
                SourceUpdateOutcome.UNCHANGED, initial.outcome)
            assertNotNull(initial.anchor)
            assertTrue(initial.chapters.isNotEmpty())
            assertTrue(initial.newChapterIds.isEmpty())
            assertEquals(listOf("https://www.esjzone.one/detail/24680.html"), fixture.urls)
            assertEquals(listOf(SourcePolicyNativeReadOperation.UPDATE_CHECK), fixture.operations)
            val directory = fixture.client.directory("24680")
            assertEquals(directory.chapters.map { it.chapterId }, initial.chapters.map { it.chapterId })
            val repeated = fixture.client.checkUpdates("24680", initial.anchor)
            assertEquals(SourceUpdateOutcome.UNCHANGED, repeated.outcome)
            assertEquals(initial.anchor, repeated.anchor)
            assertEquals(initial.chapters, repeated.chapters)
            fixture.responseOverride = { request ->
                fixture.revision++
                fixture.response(request)
            }
            cancelled { fixture.client.checkUpdates("24680", initial.anchor) }
            fixture.responseOverride = { request ->
                fixture.generation++
                fixture.response(request)
            }
            cancelled { fixture.client.checkUpdates("24680", initial.anchor) }
            fixture.responseOverride = { request -> fixture.response(request).copy(finalUrl = java.net.URI("https://www.esjzone.one/detail/999.html")) }
            val substituted = fixture.client.checkUpdates("24680", initial.anchor)
            assertEquals(SourceUpdateOutcome.FAILED, substituted.outcome)
            assertNull(substituted.anchor)
            fixture.responseOverride = { request -> fixture.response(request).copy(status = 302,
                headers = HostResponseHeaders.of("Location" to "https://www.esjzone.one/detail/24680.html")) }
            val redirected = fixture.client.checkUpdates("24680", initial.anchor)
            assertEquals(SourceUpdateOutcome.FAILED, redirected.outcome)
            assertNull(redirected.anchor)
            val before = fixture.urls.size
            fixture.current = false
            cancelled { fixture.client.checkUpdates("24680", initial.anchor) }
            assertEquals(before, fixture.urls.size)
        }
    }

    @Test fun nativeUpdateHttpFailuresRemainTypedBeforeAnyParserEvidence() = runBlocking {
        for (signed in listOf(true, false)) candidate("esjzone", signed, nativeSingleHandoff = true).use { fixture ->
            for ((status, failure, outcome) in listOf(
                Triple(401, "login-required", SourceUpdateOutcome.UNAVAILABLE),
                Triple(403, "access-denied", SourceUpdateOutcome.FAILED),
                Triple(405, "method-rejected", SourceUpdateOutcome.FAILED),
                Triple(429, "rate-limited", SourceUpdateOutcome.UNAVAILABLE),
                Triple(503, "server-unavailable", SourceUpdateOutcome.UNAVAILABLE),
            )) {
                fixture.responseOverride = { request -> fixture.response(request).copy(status = status,
                    bytes = "private-envelope-cookie-token-not-a-directory".encodeToByteArray()) }
                val result = fixture.client.checkUpdates("24680", null)
                assertEquals(outcome, result.outcome)
                assertEquals("source-$failure.update-check", result.reason)
                assertNull(result.anchor)
                assertTrue(result.chapters.isEmpty())
                assertTrue(result.newChapterIds.isEmpty())
            }
            fixture.responseOverride = { request -> fixture.response(request).copy(status = 401,
                finalUrl = java.net.URI("https://www.esjzone.one/detail/999.html")) }
            val wrongDestination = fixture.client.checkUpdates("24680", null)
            assertEquals(SourceUpdateOutcome.FAILED, wrongDestination.outcome)
            assertNull(wrongDestination.anchor)
            assertTrue("signed=$signed reason=${wrongDestination.reason}",
                wrongDestination.reason?.startsWith("source-malformed-source-response.") == true)
        }
    }

    @Test fun nativeUpdateCannotFallBackToOrdinaryTransportWhenHandoffIsAbsent() = runBlocking {
        for (signed in listOf(true, false)) candidate("esjzone", signed, nativeSingleHandoff = false).use { fixture ->
            val result = fixture.client.checkUpdates("24680", null)
            assertEquals(SourceUpdateOutcome.UNAVAILABLE, result.outcome)
            assertEquals("source-unsupported.update-check", result.reason)
            assertTrue(fixture.urls.isEmpty())
            assertNull(result.anchor)
        }
    }

    @Test fun directoryCustodyRejectsForgedDtosAndIndependentlyReacquiresAbsentOrStaleProof() = runBlocking {
        for (signed in listOf(true, false)) candidate("esjzone", signed).use { fixture ->
            val directory = fixture.client.directory("24680")
            assertFalse("The original fixture includes an unsupported external directory member", directory.complete)
            val chapter = directory.chapters.first { it.url == "https://www.wenku8.net/novel/2/2569/97438.htm" }
            fixture.client.chapter(chapter, "24680")
            assertEquals(listOf("https://www.esjzone.one/detail/24680.html", chapter.url), fixture.urls)
            val forgedUrl = "https://www.wenku8.net/novel/2/9999/111.htm"
            val forged = chapter.copy(url = forgedUrl, chapterId = "wenku8:" + forgedUrl.replace(":", "%3A").replace("/", "%2F"))
            malformed { fixture.client.chapter(forged, "24680") }
            assertEquals(2, fixture.urls.size)
            expect(SourceErrorCode.NETWORK_OFFLINE) { fixture.client.chapter(chapter, "24680", offlineOnly = true) }
            assertEquals(2, fixture.urls.size)
            fixture.revision++
            fixture.client.chapter(chapter, "24680")
            assertEquals(listOf("https://www.esjzone.one/detail/24680.html", chapter.url), fixture.urls.takeLast(2))
            candidate("esjzone", signed).use { fresh ->
                fresh.client.chapter(chapter, "24680")
                assertEquals(listOf("https://www.esjzone.one/detail/24680.html", chapter.url), fresh.urls)
                assertEquals(listOf(SourcePolicyNativeReadOperation.CHAPTER, SourcePolicyNativeReadOperation.DIRECTORY), fresh.operations)
            }

            val beforeUnsupported = fixture.urls.size
            fixture.responseOverride = { request -> fixture.response(request, """
                <!doctype html><html><body><div id="chapterList">
                <a href="https://unrelated.example/novel/1/2345/6789.htm">External-only chapter</a>
                </div></body></html>
            """.trimIndent()) }
            val unsupported = runCatching { fixture.client.directory("24680") }.exceptionOrNull() as? SourceProjectionException
            assertEquals(SourceFailureCodeV1.UNSUPPORTED, unsupported?.code)
            assertNull(unsupported?.readVerification)
            assertEquals(listOf("https://www.esjzone.one/detail/24680.html"), fixture.urls.drop(beforeUnsupported))
        }
    }

    @Test fun oldAdmissionAndSearchExitCannotEraseNewDirectoryOrCursor() = runBlocking<Unit> {
        withTimeout(20_000) {
            candidate("esjzone", true).use { fixture ->
                val client = fixture.client
                val query = fixture.query(SourceSearchKind.TAG, "\uFEFF 異世界\u00A0", mapOf("category" to "2", "sort" to "8"))
                val route = "/tags-28/%E7%95%B0%E4%B8%96%E7%95%8C"
                for (exit in listOf("return", "error", "cancel")) {
                    val directoryEntered = CompletableDeferred<Unit>()
                    val searchEntered = CompletableDeferred<Unit>()
                    val release = CompletableDeferred<Unit>()
                    fixture.readAdmissionOverride = {
                        fixture.readAdmissionOverride = null
                        directoryEntered.complete(Unit)
                        release.await()
                        throw SourceProjectionException(SourceFailureCodeV1.CANCELLED)
                    }
                    val directory = async {
                        runCatching { client.directory("24680") }.onFailure { directoryEntered.completeExceptionally(it) }
                    }
                    directoryEntered.await()
                    fixture.searchAdmissionOverride = {
                        fixture.searchAdmissionOverride = null
                        searchEntered.complete(Unit)
                        release.await()
                        when (exit) {
                            "error" -> throw SourceException(SourceErrorCode.EXTENSION_RUNTIME_FAILURE,
                                SourceDiagnostic("stale-search", "search-admission", "fixture-refused"))
                            "cancel" -> throw CancellationException("Old search cancelled")
                            else -> Unit
                        }
                    }
                    val search = async {
                        runCatching { client.searchPage(query) }.onFailure { searchEntered.completeExceptionally(it) }
                    }
                    try {
                        searchEntered.await()
                        fixture.generation++
                        client.retireForegroundReads()
                        val fresh = client.directory("24680")
                        val cursor = requireNotNull(client.searchPage(query.copy(requestId = "fresh-$exit")).nextCursor)
                        release.complete(Unit)
                        cancelled { directory.await().getOrThrow() }
                        if (exit == "error") expect(SourceErrorCode.EXTENSION_RUNTIME_FAILURE) { search.await().getOrThrow() }
                        else cancelled { search.await().getOrThrow() }
                        val before = fixture.urls.size
                        val chapter = fresh.chapters.first { it.chapterId.startsWith("wenku8:") }
                        assertEquals(chapter.chapterId, client.chapter(chapter, "24680").identity.contentId)
                        assertNull(client.searchPage(query.copy(requestId = "continued-$exit", cursor = cursor)).nextCursor)
                        assertEquals(listOf(chapter.url, "https://www.esjzone.one$route/2.html"), fixture.urls.drop(before))
                    } finally { release.complete(Unit) }
                }
            }
        }
    }

    @Test fun failedSameBookReplacementFencesInFlightDirectoryAndRetainedProofCallbacks() = runBlocking {
        withTimeout(10_000) {
            for (signed in listOf(true, false)) candidate("esjzone", signed).use { fixture ->
                val book = "24680"
                val completeDirectory: suspend (HostHttpRequest) -> HostHttpResponse = { request ->
                    fixture.response(request, """<!doctype html><html><body><div id="chapterList"><a href="https://www.wenku8.net/novel/2/2569/97438.htm">Known chapter</a></div></body></html>""")
                }
                fixture.responseOverride = completeDirectory
                val original = fixture.client.directory(book)
                val absent = SourceHistoryChapterV1("history-absent", "Absent fixture chapter", "https://www.esjzone.one/forum/$book/9999999999.html")
                assertFalse(original.chapters.any { it.chapterId == absent.chapterId })
                fixture.client.admitHistoryChapterAbsence(book, absent, original)
                val responseReturned = CompletableDeferred<Unit>()
                val paused = CompletableDeferred<Unit>()
                val release = CompletableDeferred<Unit>()
                fixture.responseOverride = { request -> completeDirectory(request).also { responseReturned.complete(Unit) } }
                val older = async {
                    runCatching {
                        fixture.client.directory(book, admission = {
                            if (responseReturned.isCompleted && !paused.isCompleted) {
                                paused.complete(Unit)
                                release.await()
                            }
                        })
                    }
                }
                paused.await()
                // Same package, grant, credentials and owner: only the failed newer attempt supersedes A.
                malformed {
                    fixture.client.directory(book, admission = { throw SourceProjectionException(SourceFailureCodeV1.MALFORMED) })
                }
                release.complete(Unit)
                cancelled { older.await().getOrThrow() }
                try {
                    fixture.client.admitHistoryChapterAbsence(book, absent, original)
                    throw AssertionError("Failed replacement allowed older proof to reappear")
                } catch (failure: SourceProjectionException) { assertEquals(SourceFailureCodeV1.INCOMPLETE, failure.code) }
                assertEquals(2, fixture.urls.size)

                fixture.responseOverride = completeDirectory
                val fresh = fixture.client.directory(book)
                fixture.client.admitHistoryChapterAbsence(book, absent, fresh)
                val chapter = fresh.chapters.first { it.chapterId.startsWith("wenku8:") }
                val history = SourceHistoryChapterV1(chapter.chapterId, chapter.title, chapter.url)
                val proofPaused = CompletableDeferred<Unit>()
                val proofRelease = CompletableDeferred<Unit>()
                fixture.readAdmissionOverride = {
                    if (!proofPaused.isCompleted) {
                        proofPaused.complete(Unit)
                        proofRelease.await()
                    }
                }
                val retained = async { runCatching { fixture.client.matchesHistoryChapter(book, history, chapter) } }
                proofPaused.await()
                malformed {
                    fixture.client.directory(book, admission = { throw SourceProjectionException(SourceFailureCodeV1.MALFORMED) })
                }
                proofRelease.complete(Unit)
                cancelled { retained.await().getOrThrow() }
                fixture.readAdmissionOverride = null
                assertEquals(0L, fixture.revision)
                assertEquals(0L, fixture.generation)
                assertEquals(3, fixture.urls.size)
            }
        }
    }

    @Test fun externalRedirectsOrdinaryBypassAndRetiredResponseCannotReachReaderPublication() = runBlocking {
        candidate("esjzone", true).use { fixture ->
            val chapter = fixture.client.directory("24680").chapters.first { it.chapterId.startsWith("wenku8:") }
            fixture.responseOverride = { request ->
                if (request.url.host == "www.wenku8.net") HostHttpResponse(302, request.url,
                    HostResponseHeaders.of("Location" to "https://www.wenku8.net/novel/2/2569/100605.htm"), byteArrayOf()) else fixture.response(request)
            }
            expect(SourceErrorCode.NETWORK_REDIRECT_DISALLOWED) { fixture.client.chapter(chapter, "24680") }
            assertEquals(2, fixture.urls.size)
            val policy = SourcePolicyReadExecution(fixture.packageInfo.sourcePolicy)
            val grant = org.tsuyomi.core.network.SourceNetworkGrant(
                sourceId = fixture.packageInfo.manifest.sourceId.value,
                extensionVersion = fixture.packageInfo.manifest.version.original,
                origins = fixture.packageInfo.manifest.capabilities.network.origins,
                cookieMode = org.tsuyomi.shared.sourcecontract.SourceCookieMode.NONE,
                cookieOrigins = emptySet(), maxResponseBytes = 1_048_576,
                maxConcurrentRequests = 1, requestTimeoutMs = 5_000,
                protectedSurfaces = policy.surfaces,
            )
            try {
                fixture.gateway.request(grant, SourceNetworkRequest(chapter.url, org.tsuyomi.shared.sourcecontract.NetworkMethod.GET))
                throw AssertionError("Ordinary external chapter bypass")
            } catch (_: org.tsuyomi.core.network.HostNetworkException) { assertEquals(2, fixture.urls.size) }
            fixture.responseOverride = { request -> fixture.response(request).also { if (request.url.host == "www.wenku8.net") fixture.current = false } }
            cancelled { fixture.client.chapter(chapter, "24680") }
            assertEquals(3, fixture.urls.size)
        }
    }

    @Test fun finiteHomeAliasSearchRetainsOnlyExactRawOpaqueLineage() = runBlocking {
        for (signed in listOf(true, false)) candidate("esjzone", signed).use { fixture ->
            val routes = requireNotNull(fixture.packageInfo.sourcePolicy?.nativeReads).routes.filter { it.operation == SourcePolicyNativeReadOperation.SEARCH }
            for (route in routes) for (kind in route.searchKinds) {
                fixture.client.searchPage(fixture.query(kind, requireNotNull(route.searchValue)))
                assertEquals(SourcePolicyNativeReadOperation.SEARCH, fixture.operations.last())
            }
            val request = fixture.query(SourceSearchKind.TAG, "\uFEFF 異世界\u00A0", mapOf("category" to "2", "sort" to "8"))
            val first = fixture.client.searchPage(request)
            val cursor = requireNotNull(first.nextCursor)
            val before = fixture.urls.size
            expect(SourceErrorCode.MALFORMED_SOURCE_RESPONSE) {
                fixture.client.searchPage(request.copy(cursor = cursor, filters = mapOf("category" to "1", "sort" to "8")))
            }
            expect(SourceErrorCode.MALFORMED_SOURCE_RESPONSE) { fixture.client.searchPage(request.copy(cursor = "forged-opaque")) }
            expect(SourceErrorCode.MALFORMED_SOURCE_RESPONSE) { fixture.client.searchPage(request.copy(value = "異世界", cursor = cursor)) }
            assertEquals(before, fixture.urls.size)
            val page = fixture.client.searchPage(request.copy(requestId = "continued", cursor = cursor))
            assertNull(page.nextCursor)
            assertEquals("https://www.esjzone.one/tags-28/%E7%95%B0%E4%B8%96%E7%95%8C/2.html", fixture.urls.last())
            val next = fixture.client.searchPage(request)
            fixture.generation++
            expect(SourceErrorCode.MALFORMED_SOURCE_RESPONSE) { fixture.client.searchPage(request.copy(cursor = next.nextCursor)) }
            val count = fixture.urls.size
            expect(SourceErrorCode.INVALID_SEARCH_INPUT) { fixture.client.searchPage(request.copy(sourceId = "org.tsuyomi.yamibo")) }
            assertEquals(count, fixture.urls.size)
        }
        for (signed in listOf(true, false)) candidate("yamibo", signed).use { fixture ->
            val defaults = requireNotNull(fixture.client.searchDescriptor()).filters.associate { it.id to it.defaultValue }
            assertEquals(mapOf("board" to "all", "sort" to "dateline", "direction" to "desc", "period" to "all"), defaults)
            for (filters in listOf(emptyMap(), mapOf("board" to "all"), mapOf("period" to "all", "sort" to "dateline"), defaults)) {
                val request = fixture.query(SourceSearchKind.AUTHOR, "\uFEFF 晓岚\u00A0", filters).copy(authorId = "2468")
                val before = fixture.urls.size
                val first = fixture.client.searchPage(request)
                val cursor = requireNotNull(first.nextCursor)
                assertEquals("2468", first.items.single().authorReference?.id)
                assertEquals("org.tsuyomi.yamibo", first.items.single().authorReference?.sourceId)
                assertEquals("https://bbs.yamibo.com/home.php?mod=space&uid=2468&do=thread&view=me&from=space&mobile=2&page=1", fixture.urls.last())
                for (forged in listOf(request.copy(cursor = "forged-author-cursor"),
                    request.copy(cursor = cursor, authorId = "9753"), request.copy(cursor = cursor, value = "晓岚"),
                    request.copy(cursor = cursor, filters = if (filters.isEmpty()) defaults else emptyMap()),
                    request.copy(cursor = cursor, filters = filters + ("sort" to "views")))) {
                    expect(SourceErrorCode.MALFORMED_SOURCE_RESPONSE) { fixture.client.searchPage(forged) }
                }
                assertEquals(before + 1, fixture.urls.size)
                val second = fixture.client.searchPage(request.copy(requestId = "author-continuation", cursor = cursor))
                assertEquals("2468", second.items.single().authorReference?.id)
                assertEquals(first.items.single().identity, second.items.single().identity)
                assertNull(second.nextCursor)
                assertEquals("https://bbs.yamibo.com/home.php?mod=space&uid=2468&do=thread&view=me&from=space&mobile=2&page=2", fixture.urls.last())
                assertEquals(before + 2, fixture.urls.size)
                expect(SourceErrorCode.MALFORMED_SOURCE_RESPONSE) { fixture.client.searchPage(request.copy(cursor = cursor)) }
                assertEquals(before + 2, fixture.urls.size)
                val fresh = fixture.client.searchPage(request)
                fixture.generation++
                expect(SourceErrorCode.MALFORMED_SOURCE_RESPONSE) { fixture.client.searchPage(request.copy(cursor = fresh.nextCursor)) }
                assertEquals(before + 3, fixture.urls.size)
                assertTrue(fixture.operations.all { it == SourcePolicyNativeReadOperation.SEARCH_AUTHOR })
                assertEquals(emptySet<String>(), fixture.packageInfo.manifest.capabilities.remoteLibrary.writeOperations)
                assertEquals(fixture.urls.size, fixture.nativeHandoffs)
            }
        }
    }

    @Test fun nativeContinuationTransientFailureRequiresExplicitSamePageFreshHandoff() = runBlocking {
        for (rateLimited in listOf(false, true)) candidate("esjzone", true).use { fixture ->
            val query = fixture.query(SourceSearchKind.TAG, "\uFEFF 異世界\u00A0", mapOf("category" to "2", "sort" to "8"))
            val pageOne = "https://www.esjzone.one/tags-28/%E7%95%B0%E4%B8%96%E7%95%8C/1.html"
            val pageTwo = "https://www.esjzone.one/tags-28/%E7%95%B0%E4%B8%96%E7%95%8C/2.html"
            // ESJ V2 allows one automatic retry on timeout, never on a rate limit.
            val failedAttempts = if (rateLimited) 1 else 2
            val acceptances = mutableListOf<Any>()
            var pageTwoAttempts = 0
            fixture.responseOverride = { network ->
                assertEquals(if (acceptances.isEmpty()) pageOne else pageTwo, network.url.toString())
                val acceptance = requireNotNull(network.nativeAcceptance)
                acceptances.forEach { assertNotSame(it, acceptance) }
                acceptances.add(acceptance)
                if (acceptances.size == 1) fixture.response(network)
                else if (++pageTwoAttempts <= failedAttempts) {
                    if (rateLimited) fixture.response(network).copy(status = 429)
                    else throw HostNetworkException(HostNetworkError.TIMEOUT)
                } else fixture.response(network)
            }
            val first = fixture.client.searchPage(query)
            val identities = listOf(BookIdentity.Remote("org.tsuyomi.esjzone", "24680"), BookIdentity.Remote("org.tsuyomi.esjzone", "13579"))
            assertEquals(identities, first.items.map { it.identity })
            assertEquals(listOf("晨星 & 远航", "纸月航线"), first.items.map { it.title })
            val cursor = requireNotNull(first.nextCursor)
            assertEquals(listOf(pageOne), fixture.urls)
            val continued = query.copy(requestId = "failed-native-page-two", cursor = cursor)
            expect(if (rateLimited) SourceErrorCode.RATE_LIMITED else SourceErrorCode.NETWORK_TIMEOUT) {
                fixture.client.searchPage(continued)
            }
            val failedUrls = listOf(pageOne) + List(failedAttempts) { pageTwo }
            assertEquals(failedAttempts, pageTwoAttempts)
            assertEquals(failedUrls, fixture.urls)
            assertEquals(failedUrls.size, fixture.nativeHandoffs)
            assertEquals(failedUrls.size, acceptances.size)
            assertNull(fixture.client.pausedSearch(continued.requestId))

            val retry = continued.copy(requestId = "explicit-native-page-two-retry")
            val recovered = fixture.client.searchPage(retry)
            assertEquals(retry.sourceId, recovered.sourceId)
            assertEquals(retry.requestId, recovered.requestId)
            assertEquals(identities, recovered.items.map { it.identity })
            assertEquals(listOf("晨星 & 远航", "纸月航线"), recovered.items.map { it.title })
            assertNull(recovered.nextCursor)
            val recoveredUrls = failedUrls + pageTwo
            assertEquals(failedAttempts + 1, pageTwoAttempts)
            assertEquals(recoveredUrls, fixture.urls)
            assertEquals(recoveredUrls.size, fixture.nativeHandoffs)
            assertEquals(recoveredUrls.size, acceptances.size)
            assertEquals(List(3) { SourcePolicyNativeReadOperation.SEARCH }, fixture.operations)
            expect(SourceErrorCode.MALFORMED_SOURCE_RESPONSE) { fixture.client.searchPage(retry.copy(requestId = "consumed-native-cursor")) }
            assertEquals(recoveredUrls, fixture.urls)
            assertEquals(recoveredUrls.size, fixture.nativeHandoffs)
        }
    }

    @Test fun nativeContinuationSetupFailureAndRetiredLeaseCannotReviveCommittedCursor() = runBlocking {
        for (retireLease in listOf(false, true)) candidate("esjzone", true).use { fixture ->
            val query = fixture.query(SourceSearchKind.TAG, "\uFEFF 異世界\u00A0", mapOf("category" to "2", "sort" to "8"))
            val first = fixture.client.searchPage(query)
            val cursor = requireNotNull(first.nextCursor)
            val pageOne = "https://www.esjzone.one/tags-28/%E7%95%B0%E4%B8%96%E7%95%8C/1.html"
            val pageTwo = "https://www.esjzone.one/tags-28/%E7%95%B0%E4%B8%96%E7%95%8C/2.html"
            // Invalid pre-attempt input cannot consume the valid native cursor.
            expect(SourceErrorCode.MALFORMED_SOURCE_RESPONSE) {
                fixture.client.searchPage(query.copy(requestId = "forged-native-query", value = "異世界", cursor = cursor))
            }
            assertEquals(listOf(pageOne), fixture.urls)
            assertEquals(1, fixture.nativeHandoffs)
            val continued = query.copy(requestId = "rejected-native-page-two", cursor = cursor)
            if (retireLease) {
                fixture.responseOverride = { network ->
                    assertEquals(pageTwo, network.url.toString())
                    fixture.revision++
                    throw HostNetworkException(HostNetworkError.TIMEOUT)
                }
                cancelled { fixture.client.searchPage(continued) }
                assertEquals(listOf(pageOne, pageTwo), fixture.urls)
                assertEquals(2, fixture.nativeHandoffs)
            } else {
                fixture.searchAdmissionOverride = {
                    throw SourceException(SourceErrorCode.EXTENSION_RUNTIME_FAILURE,
                        SourceDiagnostic("native-fixture-admission", "search-admission", "fixture-refused"))
                }
                expect(SourceErrorCode.EXTENSION_RUNTIME_FAILURE) { fixture.client.searchPage(continued) }
                assertEquals(listOf(pageOne), fixture.urls)
                assertEquals(1, fixture.nativeHandoffs)
            }
            fixture.searchAdmissionOverride = null
            fixture.responseOverride = null
            val beforeRetry = fixture.urls.toList()
            val beforeHandoffs = fixture.nativeHandoffs
            expect(SourceErrorCode.MALFORMED_SOURCE_RESPONSE) {
                fixture.client.searchPage(continued.copy(requestId = "retired-native-cursor-retry"))
            }
            assertEquals(beforeRetry, fixture.urls)
            assertEquals(beforeHandoffs, fixture.nativeHandoffs)
            assertNull(fixture.client.pausedSearch(continued.requestId))

            val restart = query.copy(requestId = "explicit-fresh-native-query")
            val restarted = fixture.client.searchPage(restart)
            assertEquals(restart.requestId, restarted.requestId)
            assertEquals(listOf(BookIdentity.Remote("org.tsuyomi.esjzone", "24680"), BookIdentity.Remote("org.tsuyomi.esjzone", "13579")),
                restarted.items.map { it.identity })
            assertNotNull(restarted.nextCursor)
            assertEquals(beforeRetry + pageOne, fixture.urls)
            assertEquals(beforeHandoffs + 1, fixture.nativeHandoffs)
        }
    }


    @Test fun protectedVerificationCannotMintSnapshotAuthorityAndResponseCancellationRetiresLineage() = runBlocking {
        candidate("esjzone", true).use { fixture ->
            val query = fixture.query(SourceSearchKind.KEYWORD, "異世界")
            fixture.responseOverride = { request -> fixture.response(request, "<div class='cf-chl-test'>verification</div>") }
            expect(SourceErrorCode.VERIFICATION_REQUIRED) { fixture.client.searchPage(query) }
            assertNull(fixture.client.pausedSearch(query.requestId))
            fixture.responseOverride = { request -> fixture.response(request).also { fixture.current = false } }
            cancelled { fixture.client.searchPage(query) }
            assertNull(fixture.client.pausedSearch(query.requestId))
            fixture.client.close()
            expect(SourceErrorCode.SEARCH_RECOVERY_EXPIRED) { fixture.client.searchPage(query) }
        }
        for (signed in listOf(true, false)) for (retireCredentials in listOf(true, false)) {
            candidate("yamibo", signed).use { fixture ->
                val request = fixture.query(SourceSearchKind.AUTHOR, "晓岚", mapOf("board" to "all")).copy(authorId = "2468")
                val cursor = requireNotNull(fixture.client.searchPage(request).nextCursor)
                fixture.responseOverride = { network -> fixture.response(network).also {
                    if (retireCredentials) fixture.revision++ else fixture.current = false
                } }
                val continued = request.copy(requestId = "retired-author-response", cursor = cursor)
                cancelled { fixture.client.searchPage(continued) }
                assertEquals(2, fixture.urls.size)
                assertNull(fixture.client.pausedSearch(continued.requestId))
                fixture.current = true
                fixture.responseOverride = null
                expect(SourceErrorCode.MALFORMED_SOURCE_RESPONSE) { fixture.client.searchPage(continued) }
                assertEquals(2, fixture.urls.size)
                assertEquals(2, fixture.nativeHandoffs)
            }
        }
    }

    @Test fun ordinaryNoncollidingSearchNeverCapturesNativeSearchLease() = runBlocking {
        for (source in listOf("esjzone", "yamibo")) candidate(source, true).use { fixture ->
            fixture.client.searchPage(fixture.query(SourceSearchKind.KEYWORD, "航线"))
            assertEquals(emptyList<SourcePolicyNativeReadOperation>(), fixture.operations)
            assertEquals(if (source == "esjzone") 1 else 2, fixture.urls.size)
            fixture.responseOverride = { request -> fixture.response(request).copy(status = 429) }
            val before = fixture.urls.size
            expect(SourceErrorCode.RATE_LIMITED) { fixture.client.searchPage(fixture.query(SourceSearchKind.KEYWORD, "航线")) }
            assertEquals(before + 1, fixture.urls.size)
            assertEquals(emptyList<SourcePolicyNativeReadOperation>(), fixture.operations)
        }
    }

    private fun assertNativeThreadEndpoint(url: String, threadId: String) {
        val endpoint = android.net.Uri.parse(url)
        assertEquals("https", endpoint.scheme)
        assertEquals("bbs.yamibo.com", endpoint.encodedAuthority)
        assertEquals("/api/mobile/index.php", endpoint.path)
        assertNull(endpoint.fragment)
        val parameters = mapOf("module" to "viewthread", "version" to "1", "tid" to threadId, "page" to "1")
        assertEquals(parameters.keys, endpoint.queryParameterNames)
        for ((name, value) in parameters) assertEquals(listOf(value), endpoint.getQueryParameters(name))
    }

    private suspend fun expect(code: SourceErrorCode, action: suspend () -> Any?) {
        try { action(); throw AssertionError("Expected $code") }
        catch (failure: SourceException) { assertEquals(code, failure.code) }
    }

    private suspend fun malformed(action: suspend () -> Any?) {
        try { action(); throw AssertionError("Forged directory DTO admitted") }
        catch (failure: SourceException) { assertEquals(SourceErrorCode.MALFORMED_SOURCE_RESPONSE, failure.code) }
        catch (failure: SourceProjectionException) { assertEquals(SourceFailureCodeV1.MALFORMED, failure.code) }
    }

    private suspend fun cancelled(action: suspend () -> Any?) {
        try { action(); throw AssertionError("Retired authority published") }
        catch (_: CancellationException) { }
        catch (failure: SourceProjectionException) { assertEquals(SourceFailureCodeV1.CANCELLED, failure.code) }
    }

    private suspend fun candidate(source: String, signed: Boolean, nativeSingleHandoff: Boolean = true): PolicyFixture {
        val arguments = InstrumentationRegistry.getArguments()
        org.junit.Assume.assumeTrue("External source-policy custody requires frozen archive/snapshot and test-public-key inputs",
            arguments.keySet().any { it.startsWith("sourcePolicy") })
        val fixtures = File(requireNotNull(arguments.getString("sourcePolicyFixtureRoot")) { "Supply the frozen original producer archive/snapshot directory" })
        val key = PublisherKey(requireNotNull(arguments.getString("sourcePolicyPublisherKeyId")),
            Base64.getDecoder().decode(requireNotNull(arguments.getString("sourcePolicyPublisherPublicKeyBase64"))), PublisherTrust.BUILT_IN_TEST)
        return installCandidate(source, signed, fixtures, key, nativeSingleHandoff)
    }

    private suspend fun installCandidate(
        source: String,
        signed: Boolean,
        fixtures: File,
        key: PublisherKey,
        nativeSingleHandoff: Boolean,
        verifyRestored: (VerifiedHxpPackage) -> Unit = {},
    ): PolicyFixture {
        val resolver = InMemoryPublisherKeyStore(listOf(key))
        val root = File(InstrumentationRegistry.getInstrumentation().targetContext.cacheDir, "source-policy-custody-${UUID.randomUUID()}")
        val trust = PackageTrustRegistry(File(root, "trust"))
        val verifier = HxpArchiveVerifier(resolver)
        val installer = ExtensionInstaller(verifier, InstalledExtensionStore(QuotaFileStore(
            roots = StorageRoots(File(root, "no-backup"), File(root, "cache")), root = StorageRoot.NO_BACKUP,
            namespace = "extensions", quota = StorageQuota(maxBytes = 32L * 1024 * 1024, maxEntries = 16))), File(root, "staging"), trust)
        try {
            val prepared = installer.prepare(File(fixtures, "archives/$source.${if (signed) "signed" else "unsigned"}.hxp"))
            assertEquals("org.tsuyomi.$source", prepared.candidate.manifest.sourceId.value)
            assertEquals(if (signed) PublisherTrust.BUILT_IN_TEST else PublisherTrust.LOCAL_UNSIGNED, prepared.candidate.publisherTrust)
            if (signed) trust.approve(prepared, key) else trust.approveLocalUnsigned(prepared, allowPublisherTransition = false)
            installer.activate(prepared, ExtensionInstallApproval.approve(prepared))
            val restored = requireNotNull(installer.readVerifiedActive(prepared.candidate.manifest.sourceId))
            assertEquals(prepared.candidate.effectiveGrantFingerprint, restored.effectiveGrantFingerprint)
            verifyRestored(restored)
            return PolicyFixture(restored, fixtures, root, nativeSingleHandoff).also { it.open() }
        } catch (failure: Throwable) { root.deleteRecursively(); throw failure }
    }

    private class PolicyFixture(val packageInfo: VerifiedHxpPackage, private val fixtures: File, private val root: File,
        nativeSingleHandoff: Boolean) : AutoCloseable {
        val urls = mutableListOf<String>()
        val operations = mutableListOf<SourcePolicyNativeReadOperation>()
        var nativeHandoffs = 0
        var revision = 0L
        var generation = 0L
        var current = true
        var responseOverride: (suspend (HostHttpRequest) -> HostHttpResponse)? = null
        var searchAdmissionOverride: (suspend (SourceSearchRequest) -> Unit)? = null
        var readAdmissionOverride: (suspend () -> Unit)? = null
        lateinit var client: SourceExtensionClient
        val gateway = HostNetworkGateway(HostHttpTransport { request ->
            urls += request.url.toString()
            responseOverride?.invoke(request) ?: response(request)
        }, if (packageInfo.sourcePolicy == null) InMemoryHostNetworkCache() else object : HostNetworkCache {
            override fun beginRefresh(key: HostNetworkCacheKey) = error("Raw native cache refresh")
            override fun get(key: HostNetworkCacheKey): SourceNetworkResponse? = throw AssertionError("Raw native cache read")
            override fun put(key: HostNetworkCacheKey, response: SourceNetworkResponse) = throw AssertionError("Raw native cache write")
            override fun remove(key: HostNetworkCacheKey) = throw AssertionError("Raw native cache eviction")
            override fun removeIfSame(key: HostNetworkCacheKey, response: SourceNetworkResponse) = throw AssertionError("Raw native cache eviction")
            override fun putIfAbsent(key: HostNetworkCacheKey, response: SourceNetworkResponse) = throw AssertionError("Raw native cache write")
        }, nativeSingleHandoff = if (nativeSingleHandoff) HostNativeSingleHandoffTransport { request ->
            nativeHandoffs++
            if (request.method != NetworkMethod.GET || packageInfo.manifest.capabilities.network.origins.none { origin ->
                    URI(origin.canonical).host == request.url.host }) throw AssertionError("Unauthorized policy read reached native transport")
            requireNotNull(request.nativeAcceptance).invoke()
            urls += request.url.toString()
            responseOverride?.invoke(request) ?: response(request)
        } else null, nativeCookieAuthorityKey = javax.crypto.spec.SecretKeySpec(ByteArray(32) { 1 }, "HmacSHA256"))

        suspend fun open() {
            client = SourceExtensionClient.open(packageInfo, gateway, searchAdmission = { request ->
                if (!current) throw CancellationException("Search owner retired")
                searchAdmissionOverride?.invoke(request)
            }, nativeReadLease = { operation, bookId, chapter ->
                if (!current) throw SourceProjectionException(SourceFailureCodeV1.CANCELLED)
                if (operation == SourcePolicyNativeReadOperation.SEARCH || operation == SourcePolicyNativeReadOperation.SEARCH_AUTHOR) require(bookId.isEmpty() && chapter == null)
                else require(bookId.matches(Regex("[1-9][0-9]*")))
                operations += operation
                val capturedRevision = revision
                val capturedGeneration = generation
                SourceReadLease(packageInfo.manifest.sourceId.value, packageInfo.packageSha256,
                    requireNotNull(packageInfo.effectiveGrantFingerprint), capturedRevision, capturedGeneration, "synthetic-authority") {
                    if (!current || revision != capturedRevision || generation != capturedGeneration)
                        throw SourceProjectionException(SourceFailureCodeV1.CANCELLED)
                    readAdmissionOverride?.invoke()
                }
            })
        }

        fun query(kind: SourceSearchKind, value: String, filters: Map<String, String> = emptyMap()) =
            SourceSearchRequest(packageInfo.manifest.sourceId.value, UUID.randomUUID().toString(), kind, value, filters = filters)

        fun response(request: HostHttpRequest, suppliedText: String? = null): HostHttpResponse {
            val external = request.url.host.contains("wenku8")
            val text = suppliedText ?: when {
                external -> snapshot("test/fixtures/esjzone-external-chapter.html")
                request.url.path.startsWith("/detail/") -> snapshot("test/fixtures/esjzone-detail-directory.html")
                request.url.path.startsWith("/tags-") -> {
                    val original = snapshot("fixtures/esjzone/search.html")
                    if (request.url.path.endsWith("/2.html")) {
                        // The active page alone does not prove that this is the last page.
                        original.replace("<li class=\"active\"><span>1</span></li>", "<li class=\"active\"><span>2</span></li>")
                            .replace(Regex("<li><a href=\"[^\"]+\">下一頁</a></li>"), "<li class=\"disabled\"><span>下一頁</span></li>")
                    } else original.replace("/tags-21/%E8%88%AA%E7%BA%BF/2.html", request.url.rawPath.replace("/1.html", "/2.html"))
                }
                request.url.path == "/home.php" -> {
                    val original = snapshot("fixtures/yamibo/author.html")
                    if (request.url.rawQuery.endsWith("&page=2")) original.replace(
                        "<a href=\"home.php?mod=space&amp;uid=2468&amp;do=thread&amp;page=2\">下一页</a>", "")
                        .replace("<strong>1</strong>", "<strong>2</strong>")
                    else original
                }
                request.url.path == "/api/mobile/index.php" -> snapshot("test/fixtures/yamibo-page-1.json")
                request.url.rawQuery == "mod=forum" -> snapshot("fixtures/yamibo/form.html")
                else -> snapshot("fixtures/yamibo/search.html")
            }
            val charset = if (external) Charset.forName("GB18030") else Charsets.UTF_8
            return HostHttpResponse(200, request.url, HostResponseHeaders.of("Content-Type" to
                (if (external) "text/html; charset=gb18030" else if (request.url.path == "/api/mobile/index.php") "application/json; charset=utf-8" else "text/html; charset=utf-8")), text.toByteArray(charset))
        }

        private fun snapshot(path: String): String = File(fixtures, path).readText(Charsets.UTF_8)
        override fun close() { if (::client.isInitialized) client.close(); root.deleteRecursively() }
    }

    @Test fun lazyRuntimeClientUseAndAwaitAndDirectoryAttemptContentionAreSound() = runBlocking {
        candidate("esjzone", true).use { fixture ->
            // Unused lazy client closes cleanly via useAndAwait without spinning up QuickJS.
            SourceExtensionClient.open(fixture.packageInfo, fixture.gateway, lazyRuntime = true).useAndAwait { unused ->
                assertNotNull(unused.sourcePolicy)
            }
            // Used lazy client executes JS on demand and awaits clean QuickJS destruction on useAndAwait exit.
            val lazyClient = SourceExtensionClient.open(
                fixture.packageInfo,
                fixture.gateway,
                nativeReadLease = { operation, bookId, _ ->
                    SourceReadLease(
                        fixture.packageInfo.manifest.sourceId.value,
                        fixture.packageInfo.packageSha256,
                        requireNotNull(fixture.packageInfo.effectiveGrantFingerprint),
                        0L,
                        0L,
                        "synthetic-authority",
                    ) {
                        if (!fixture.current) throw SourceProjectionException(SourceFailureCodeV1.CANCELLED)
                    }
                },
                lazyRuntime = true,
            )
            lazyClient.useAndAwait { client ->
                val detail = client.detail("24680")
                assertEquals("24680", detail.summary.identity.remoteBookId)

                // A live directory read holds directoryAttempts and causes restoreDirectoryEvidence to return false.
                val enteredDirectory = CompletableDeferred<Unit>()
                val releaseDirectory = CompletableDeferred<Unit>()
                fixture.responseOverride = { request ->
                    enteredDirectory.complete(Unit)
                    releaseDirectory.await()
                    fixture.response(request)
                }
                val liveDirJob = async { client.directory("24680") }
                val liveDirectory = try {
                    withTimeout(5_000) { enteredDirectory.await() }
                    val persisted = org.tsuyomi.shared.sourcecontract.SourceDirectory(
                        BookIdentity.Remote(fixture.packageInfo.manifest.sourceId.value, "24680"),
                        listOf(SourceChapter("c1", "Chapter 1", "https://www.wenku8.net/novel/2/2930/119194.htm")),
                        complete = true,
                    )
                    val lease = SourceReadLease(
                        fixture.packageInfo.manifest.sourceId.value,
                        fixture.packageInfo.packageSha256,
                        requireNotNull(fixture.packageInfo.effectiveGrantFingerprint),
                        0L,
                        0L,
                        "synthetic-authority",
                    ) { }
                    assertFalse(client.restoreDirectoryEvidence("24680", persisted, lease) { })
                    releaseDirectory.complete(Unit)
                    liveDirJob.await()
                } finally {
                    releaseDirectory.complete(Unit)
                    if (liveDirJob.isActive) liveDirJob.cancel()
                }
                assertTrue(liveDirectory.chapters.isNotEmpty())
                val firstChapter = liveDirectory.chapters.first()

                // A failed refresh must neither leave a blocking attempt lock nor invalidate prior directory evidence.
                fixture.responseOverride = { _ -> throw java.io.IOException("transient refresh failure") }
                try {
                    client.directory("24680")
                    throw AssertionError("Expected refresh failure")
                } catch (_: SourceProjectionException) {
                } finally {
                    fixture.responseOverride = null
                }
                assertTrue(client.hasDirectoryEvidence("24680"))

                // Subsequent chapter reads reuse the still-valid prior evidence rather than failing on stale attempt/evidence state.
                val loaded = client.chapter(firstChapter, "24680")
                assertEquals(firstChapter.chapterId, loaded.identity.contentId)

                // Matching directory reuses live evidence; a mismatched persisted directory must be rejected.
                val leaseAfter = SourceReadLease(
                    fixture.packageInfo.manifest.sourceId.value,
                    fixture.packageInfo.packageSha256,
                    requireNotNull(fixture.packageInfo.effectiveGrantFingerprint),
                    0L,
                    0L,
                    "synthetic-authority",
                ) { }
                assertTrue(client.restoreDirectoryEvidence("24680", liveDirectory, leaseAfter) { })
                val mismatchedDirectory = liveDirectory.copy(
                    chapters = listOf(firstChapter.copy(url = "https://other.example/forged-chapter")),
                )
                assertFalse(client.restoreDirectoryEvidence("24680", mismatchedDirectory, leaseAfter) { })
            }
            // Subsequent call on closed lazy client still rejects cleanly.
            expect(SourceErrorCode.SEARCH_RECOVERY_EXPIRED) { lazyClient.detail("24680") }
            cancelled { lazyClient.directory("24680") }
        }
    }
}
