/*
 * SPDX-FileCopyrightText: 2026 Tsuyomi Contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package org.tsuyomi.source.extensionmanager

import java.io.File
import java.net.URI
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test
import org.tsuyomi.core.network.ProtectedSourceRequestContext
import org.tsuyomi.shared.model.BookIdentity
import org.tsuyomi.shared.sourcecontract.*

/** Actual signed-policy parser/executor with shared offline hostile provenance vectors, not live-site proof. */
class SourcePolicyExternalChapterTest {
    private val fixture: JsonObject by lazy {
        val path = "tsuyomi-protocol/fixtures/source/external-chapter-cases.json"
        val file = generateSequence(File(System.getProperty("user.dir"))) { it.parentFile }
            .map { File(it, path) }.first { it.isFile }
        Json.parseToJsonElement(file.readText()).jsonObject
    }
    private fun policy(value: JsonObject = fixture.getValue("policy").jsonObject): SourcePolicyV1 {
        val origins = fixture.getValue("origins").jsonArray.map { it.jsonPrimitive.content }
        val archive = signedFixture(sourceId = "org.tsuyomi.fixture", networkOrigin = origins.first(), networkOrigins = origins,
            hostApiMinInclusive = "1.4.0", indexedAssets = mapOf(SourcePolicyV1.ASSET_PATH to value.toString().encodeToByteArray()))
        return requireNotNull(HxpArchiveVerifier(InMemoryPublisherKeyStore(listOf(archive.publisher)), SemanticVersion.parse("1.4.0"))
            .verify(archive.bytes).sourcePolicy)
    }
    private fun JsonObject.text(name: String) = getValue(name).jsonPrimitive.content
    private fun authority(value: JsonObject, admission: suspend () -> Unit) = SourceReadLease(value.text("sourceId"),
        value.text("packageSha256"), value.text("effectiveGrantFingerprint"), value.text("credentialRevision").toLong(),
        value.text("ownerGeneration").toLong(), value.text("credentialAuthorityHmac"), admission)
    private fun chapter(value: JsonObject) = SourceChapter(value.text("chapterId"), "Offline fixture chapter", value.text("url"))
    private fun response(url: String, decode: DecodeMode, text: String = "Offline fixture response",
        cache: NetworkCacheState = NetworkCacheState.BYPASSED, status: Int = 200) = SourceNetworkResponse(status, url, emptyMap(), text, null,
        decode, cache, "fixture-diagnostic")
    private fun patch(value: JsonElement, path: List<String>, replacement: JsonElement): JsonElement {
        if (path.isEmpty()) return replacement
        val key = path.first()
        return when (value) {
            is JsonObject -> JsonObject(value + (key to patch(value.getValue(key), path.drop(1), replacement)))
            is JsonArray -> JsonArray(value.mapIndexed { index, child -> if (index == key.toInt()) patch(child, path.drop(1), replacement) else child })
            else -> error("Non-container fixture path")
        }
    }
    @Test fun publishedNativeParentIsTransportMembershipNotOriginatingBookIdentity() = runBlocking {
        val value = fixture.getValue("nativePolicy").jsonObject
        val execution = SourcePolicyReadExecution(policy(value))
        val origin = "https://www.esjzone.one"
        val book = "24680"
        val selected = SourceChapter("00091", "Offline chapter", "$origin/forum/13579/00091.html")
        val ordinary = SourceChapter("92", "Same-parent chapter", "$origin/forum/$book/92.html")
        val directory = SourceDirectory(BookIdentity.Remote("org.tsuyomi.fixture", book), listOf(selected, ordinary))
        val directoryRequest = SourceNetworkRequest("$origin/detail/$book.html", NetworkMethod.GET,
            headers = mapOf("Accept" to "text/html,application/xhtml+xml"), decode = DecodeMode.AUTO,
            cache = NetworkCacheMode.NETWORK_ONLY, referrerUrl = "$origin/")
        val context = requireNotNull(execution.builtContext(SourcePolicyNativeReadOperation.DIRECTORY, directoryRequest,
            mapOf(SourcePolicyBindingName.BOOK_ID to book)))
        var retired = false
        var admissionCount = 0
        var retireAtAdmission: Int? = null
        val captured = SourceReadLease("org.tsuyomi.fixture", "a".repeat(64), "grant", 3, 7, "authority") {
            admissionCount += 1
            if (admissionCount == retireAtAdmission) retired = true
            if (retired) throw SourceProjectionException(SourceFailureCodeV1.CANCELLED)
        }
        val html = """<html><head><link rel="canonical" href="${directoryRequest.url}"></head><body><div id="chapterList"><a href="${selected.url}#content">Offline chapter</a><a href="${ordinary.url}">Same-parent chapter</a></div></body></html>"""
        suspend fun admit(markup: String = html, parsed: SourceDirectory = directory) = execution.admitDirectory(book, parsed, context,
            response(directoryRequest.url, DecodeMode.UTF8, markup), captured) { it.admission() }
        suspend fun denied(action: suspend () -> Unit) {
            try { action(); fail("Unproven or stale native member admitted") }
            catch (_: IllegalArgumentException) { }
            catch (_: SourceProjectionException) { }
        }
        val evidence = admit()
        assertEquals(book, evidence.bookId)
        assertEquals(selected.url, evidence.chapters["00091"])
        val history = SourceHistoryChapterV1(selected.chapterId, "Offline history", selected.url.replace("13579", book))
        assertTrue(execution.matchesDirectoryHistoryChapter(book, history, selected, evidence, captured))
        assertTrue(execution.matchesDirectoryHistoryChapter(book, history.copy(canonicalUrl = selected.url), selected, evidence, captured))
        val absent = SourceHistoryChapterV1("00093", "Offline absent history", "$origin/forum/$book/00093.html")
        suspend fun projectionDenied(expected: SourceFailureCodeV1, action: suspend () -> Unit) {
            val failure = try {
                action()
                throw AssertionError("Unproven History chapter absence admitted")
            } catch (failure: SourceProjectionException) { failure }
            assertEquals(expected, failure.code)
        }
        execution.admitHistoryChapterAbsence(book, absent, directory, evidence, captured)
        execution.admitHistoryChapterAbsence(book, absent, directory.copy(chapters = directory.chapters.reversed()), evidence, captured)
        // Exact IDs only: a zero-stripped value is not an alias of the present "00091".
        execution.admitHistoryChapterAbsence(book, history.copy(chapterId = "91"), directory, evidence, captured)
        projectionDenied(SourceFailureCodeV1.MALFORMED) {
            execution.admitHistoryChapterAbsence(book, history, directory, evidence, captured)
        }
        projectionDenied(SourceFailureCodeV1.MALFORMED) {
            execution.admitHistoryChapterAbsence("13579", absent, directory, evidence, captured)
        }
        for (invalid in listOf(
            directory.copy(bookIdentity = BookIdentity.Remote("org.tsuyomi.other", book)),
            directory.copy(bookIdentity = BookIdentity.Remote("org.tsuyomi.fixture", "13579")),
            directory.copy(chapters = listOf(selected)),
            directory.copy(chapters = directory.chapters + SourceChapter(absent.chapterId, absent.title, absent.canonicalUrl)),
            directory.copy(chapters = listOf(selected.copy(url = history.canonicalUrl), ordinary)),
            directory.copy(chapters = listOf(selected.copy(chapterId = "91"), ordinary)),
        )) {
            projectionDenied(SourceFailureCodeV1.MALFORMED) {
                execution.admitHistoryChapterAbsence(book, absent, invalid, evidence, captured)
            }
        }
        val duplicateMembers = directory.chapters.toMutableList()
        val duplicatedDirectory = directory.copy(chapters = duplicateMembers)
        duplicateMembers[1] = selected
        projectionDenied(SourceFailureCodeV1.MALFORMED) {
            execution.admitHistoryChapterAbsence(book, absent, duplicatedDirectory, evidence, captured)
        }
        // A nonempty parser result cannot replace complete independently observed membership.
        denied { admit(parsed = directory.copy(chapters = listOf(selected))) }
        for (cache in NetworkCacheState.entries.filter { it != NetworkCacheState.BYPASSED }) {
            denied {
                execution.admitDirectory(book, directory, context,
                    response(directoryRequest.url, DecodeMode.UTF8, html, cache), captured) { it.admission() }
            }
        }
        val memberHref = "href=\"${selected.url}#content\""
        val memberPrefix = "$memberHref class=\"chapter\" title=\"Offline\" data-label=\"entry\" "
        val forged = selected.url.replace("13579", "97531")
        // The fifth attribute may be a quote-only boolean name, not an unterminated value.
        for (attribute in listOf("\"", "'", "<", "`", "\"href=\"$forged\"", "href\"=\"$forged\"", "\"rel=\"next\"")) {
            assertEquals(evidence.chapters, admit(html.replace(memberHref, memberPrefix + attribute)).chapters)
        }
        for (name in listOf("\"href", "href\"")) {
            denied { admit(html.replace(memberHref, "$name=\"${selected.url}#content\"")) }
        }
        denied { admit(html.replace("id=\"chapterList\"", "\"id=\"chapterList\"")) }
        val punctuated = html.replace(memberHref, memberPrefix + "\"")
        val punctuatedEvidence = admit(punctuated)
        assertEquals(book, punctuatedEvidence.bookId)
        assertTrue(execution.matchesDirectoryHistoryChapter(book, history, selected, punctuatedEvidence, captured))
        denied { admit(punctuated.replace(memberPrefix, "$memberPrefix href=\"${selected.url}\" ")) }
        for (deferred in listOf("onclick", "data-url", "data-src")) {
            denied { admit(punctuated.replace(memberPrefix, "$memberPrefix $deferred=\"deferred\" ")) }
        }
        denied { admit(punctuated.replace(selected.url, forged)) }
        for (invalid in listOf(history.copy(chapterId = "91"), history.copy(canonicalUrl = history.canonicalUrl + "?escape=1"),
            history.copy(canonicalUrl = history.canonicalUrl.replace(origin, "$origin:443")),
            history.copy(canonicalUrl = history.canonicalUrl.replace("00091", "00093")),
            history.copy(canonicalUrl = history.canonicalUrl.replace("/forum/", "/other/../forum/")),
            history.copy(canonicalUrl = history.canonicalUrl.replace(origin, "https://foreign.example")))) {
            assertFalse(execution.matchesDirectoryHistoryChapter(book, invalid, selected, evidence, captured))
        }
        assertFalse(execution.matchesDirectoryHistoryChapter("13579", history, selected, evidence, captured))
        assertFalse(execution.matchesDirectoryHistoryChapter(book, history, selected.copy(url = history.canonicalUrl), evidence, captured))
        fun request(chapter: SourceChapter) = directoryRequest.copy(url = chapter.url, referrerUrl = directoryRequest.url)
        for (chapter in directory.chapters) {
            val built = request(chapter)
            val content = execution.directoryChapterContext(book, chapter, built, evidence, captured)
            assertEquals(chapter.url, content.request.url)
            assertEquals(directoryRequest.url, content.request.referrerUrl)
            execution.admitDirectoryChapterResponse(evidence, captured, content, response(chapter.url, DecodeMode.UTF8))
            execution.admitDirectoryChapterContent(evidence, captured, content, response(chapter.url, DecodeMode.UTF8))
            denied { execution.admitDirectoryChapterResponse(evidence, captured, content, response(chapter.url + "?escape=1", DecodeMode.UTF8)) }
            denied { execution.admitDirectoryChapterResponse(evidence, captured, content, response(chapter.url, DecodeMode.UTF8, cache = NetworkCacheState.FRESH)) }
        }
        val selectedContext = execution.directoryChapterContext(book, selected, request(selected), evidence, captured)
        var challenge: SourceReadVerification? = null
        for ((status, expected) in listOf(401 to SourceFailureCodeV1.LOGIN_REQUIRED, 403 to SourceFailureCodeV1.ACCESS_DENIED,
            405 to SourceFailureCodeV1.METHOD_REJECTED, 429 to SourceFailureCodeV1.RATE_LIMITED,
            503 to SourceFailureCodeV1.SERVER_UNAVAILABLE, 302 to SourceFailureCodeV1.MALFORMED)) {
            val error = response(selected.url, DecodeMode.UTF8, status = status)
            execution.admitDirectoryChapterResponse(evidence, captured, selectedContext, error)
            // Even an untrusted classifier returning ok cannot promote an HTTP failure into a document.
            val fallback = try {
                execution.admitDirectoryChapterContent(evidence, captured, selectedContext, error)
                throw AssertionError("HTTP failure became content")
            } catch (failure: SourceProjectionException) { failure }
            assertEquals(expected, fallback.code)
            assertNull(fallback.readVerification)
            for (classified in listOf(expected, SourceFailureCodeV1.VERIFICATION_REQUIRED)) {
                val classifiedFailure = try {
                    withReadVerification(selectedContext, captured, { execution.admitDirectoryChapter(evidence, captured) }, book, selected.chapterId) {
                        throw SourceProjectionException(classified)
                    }
                } catch (failure: SourceProjectionException) { failure }
                assertEquals(classified, classifiedFailure.code)
                if (classified == SourceFailureCodeV1.VERIFICATION_REQUIRED) {
                    val capability = requireNotNull(classifiedFailure.readVerification)
                    challenge = capability
                    assertEquals(selected.url, capability.requestUrl(captured.sourceId, captured.packageSha256, captured.effectiveGrantFingerprint))
                } else assertNull(classifiedFailure.readVerification)
            }
            denied { execution.admitDirectoryChapterResponse(evidence, captured, selectedContext, error.copy(finalUrl = selected.url + "?escape=1")) }
            denied { execution.admitDirectoryChapterResponse(evidence, captured, selectedContext, error.copy(cacheState = NetworkCacheState.FRESH)) }
            denied { execution.admitDirectoryChapterResponse(evidence, captured, selectedContext,
                error.copy(finalUrl = history.canonicalUrl)) }
        }
        // Text-only controls do not make an otherwise complete balanced directory complete.
        for (control in listOf("<a href=\"?page=2\">Next</a>", "<a href=\"?page=2\">2</a>",
            "<a href=\"${directoryRequest.url}?page=2\">2</a>", "<a href=\"${directoryRequest.url.substringAfter(origin)}?page=2\">2</a>",
            "<a href=\"$book.html?page=2\">2</a>", "<a href=\"./$book.html?page=2\">2</a>",
            "<a href=\"../detail/$book.html?page=2\">2</a>", "<a href=\"/next-directory\"><span>Next</span></a>",
            "<button>Load more</button>", "<button><span>Load</span> more</button>",
            "<button>下一頁</button>", "<button>加載更多</button>", "<button>載入更多</button>",
            "<button>顯示更多</button>", "<button>显示更多</button>", "<button>&#76;oad&nbsp;more</button>")) {
            denied { admit(html.replace("</div>", "$control</div>")) }
        }
        for (harmless in listOf("<a href=\"/help\">Help</a>", "<a href=\"#chapterList\">Contents</a>",
            "<a href=\"https://foreign.example/help?page=2\">Help</a>", "<button>Sort chapters</button>",
            "<script><button>Load more</button></script>", "<!-- <a href=\"?page=2\">Next</a> -->")) {
            assertEquals(evidence.chapters, admit(html.replace("</div>", "$harmless</div>")).chapters)
        }
        assertEquals(evidence.chapters, admit(html.replace(">Offline chapter</a>", ">Next</a>")).chapters)
        val externalNext = "https://www.wenku8.net/novel/1/3256/125789.htm"
        assertEquals(setOf(selected.url, externalNext), SourcePolicyDirectoryLinks.chapterUrls(
            html.replace(ordinary.url, externalNext).replace(">Same-parent chapter</a>", ">Next</a>"),
            directoryRequest.url, book, origin))
        assertEquals(evidence.chapters, admit(html.replace("</div>", "<a href=\"${selected.url}\">Duplicate</a></div>")).chapters)
        denied { execution.builtContext(SourcePolicyNativeReadOperation.CHAPTER, request(selected),
            mapOf(SourcePolicyBindingName.BOOK_ID to book, SourcePolicyBindingName.DIRECTORY_BOOK_ID to "13579", SourcePolicyBindingName.CHAPTER_ID to "00091")) }
        denied { execution.directoryChapterContext("13579", selected, request(selected), evidence, captured) }
        for (chapter in listOf(selected.copy(chapterId = "91"), selected.copy(url = selected.url.replace("13579", book)),
            selected.copy(url = selected.url.replace("00091", "00093")))) {
            denied { execution.directoryChapterContext(book, chapter, request(chapter), evidence, captured) }
        }
        denied { admit(parsed = directory.copy(bookIdentity = BookIdentity.Remote("org.tsuyomi.other", book))) }
        denied { admit(parsed = directory.copy(bookIdentity = BookIdentity.Remote("org.tsuyomi.fixture", "13579"))) }
        for (bad in listOf(html.replace(selected.url, selected.url.replace("13579", "97531")),
            html.replace("</div>", ""), html.replace("id=\"chapterList\"", "id=\"chapterList\" data-url=\"deferred\""),
            html.replace("</body>", "<a rel=\"next\" href=\"${directoryRequest.url}?page=2\">Next</a></body>"),
            html.replace(selected.url, selected.url + "?escape=1"),
            html.replace(selected.url, selected.url.replace(origin, "https://foreign.example")),
            html.replace(selected.url, selected.url.replace(origin, "$origin:443")),
            html.replace(selected.url, selected.url.replace("/forum/", "/other/../forum/")))) denied { admit(bad) }
        val otherOwner = SourcePolicyReadExecution(policy(value))
        denied { otherOwner.directoryChapterContext(book, selected, request(selected), evidence, captured) }
        denied { otherOwner.matchesDirectoryHistoryChapter(book, history, selected, evidence, captured) }
        projectionDenied(SourceFailureCodeV1.CANCELLED) {
            otherOwner.admitHistoryChapterAbsence(book, absent, directory, evidence, captured)
        }
        for (current in listOf(
            SourceReadLease("org.tsuyomi.other", "a".repeat(64), "grant", 3, 7, "authority") {},
            SourceReadLease(captured.sourceId, "b".repeat(64), "grant", 3, 7, "authority") {},
            SourceReadLease(captured.sourceId, captured.packageSha256, "other-grant", 3, 7, "authority") {},
            SourceReadLease(captured.sourceId, captured.packageSha256, "grant", 4, 7, "authority") {},
            SourceReadLease(captured.sourceId, captured.packageSha256, "grant", 3, 8, "authority") {},
            SourceReadLease(captured.sourceId, captured.packageSha256, "grant", 3, 7, "other-authority") {},
        )) {
            denied { execution.directoryChapterContext(book, selected, request(selected), evidence, current) }
            denied { execution.matchesDirectoryHistoryChapter(book, history, selected, evidence, current) }
            projectionDenied(SourceFailureCodeV1.CANCELLED) {
                execution.admitHistoryChapterAbsence(book, absent, directory, evidence, current)
            }
            denied { execution.admitDirectoryChapterResponse(evidence, current, selectedContext, response(selected.url, DecodeMode.UTF8, status = 403)) }
        }
        // The first admission succeeds; retirement at the post-membership admission still rejects absence.
        retireAtAdmission = admissionCount + 3
        projectionDenied(SourceFailureCodeV1.CANCELLED) {
            execution.admitHistoryChapterAbsence(book, absent, directory, evidence, captured)
        }
        assertTrue(retired)
        retired = true
        denied { execution.directoryChapterContext(book, selected, request(selected), evidence, captured) }
        denied { execution.matchesDirectoryHistoryChapter(book, history, selected, evidence, captured) }
        projectionDenied(SourceFailureCodeV1.CANCELLED) {
            execution.admitHistoryChapterAbsence(book, absent, directory, evidence, captured)
        }
        denied { requireNotNull(challenge).requestUrl(captured.sourceId, captured.packageSha256, captured.effectiveGrantFingerprint) }
        denied { execution.admitDirectoryChapterContent(evidence, captured, selectedContext, response(selected.url, DecodeMode.UTF8)) }
        for (item in fixture.getValue("nativeInvalid").jsonArray) {
            val mutation = item.jsonObject
            val invalid = patch(value, mutation.getValue("path").jsonArray.map { it.jsonPrimitive.content }, mutation.getValue("value"))
            assertThrows(HxpVerificationException::class.java) { policy(invalid.jsonObject) }
        }
    }

    @Test fun closedNativeEmptyQueryHrefsRetainExactIndependentMembership() = runBlocking {
        val vectors = fixture.getValue("nativeHrefs").jsonObject
        val book = vectors.text("bookId")
        val selected = SourceChapter(vectors.text("chapterId"), "Offline chapter", vectors.text("url"))
        val execution = SourcePolicyReadExecution(policy(fixture.getValue("nativePolicy").jsonObject))
        val directory = SourceDirectory(BookIdentity.Remote("org.tsuyomi.fixture", book), listOf(selected))
        val captured = authority(fixture.getValue("base").jsonObject.getValue("capturedAuthority").jsonObject) {}
        val request = SourceNetworkRequest("https://www.esjzone.one/detail/$book.html", NetworkMethod.GET,
            headers = mapOf("Accept" to "text/html,application/xhtml+xml"), decode = DecodeMode.AUTO,
            cache = NetworkCacheMode.NETWORK_ONLY, referrerUrl = "https://www.esjzone.one/")
        val context = requireNotNull(execution.builtContext(SourcePolicyNativeReadOperation.DIRECTORY, request,
            mapOf(SourcePolicyBindingName.BOOK_ID to book)))
        for (item in vectors.getValue("cases").jsonArray) {
            val vector = item.jsonObject
            val anchors = vector.getValue("hrefs").jsonArray.joinToString("") {
                """<a href="${it.jsonPrimitive.content}">Offline chapter</a>"""
            }
            val html = """<html><head><link rel="canonical" href="${request.url}"></head><body><div id="chapterList">$anchors</div></body></html>"""
            var evidence: SourcePolicyDirectoryEvidence? = null
            try {
                evidence = execution.admitDirectory(book, directory, context,
                    response(request.url, DecodeMode.UTF8, html), captured) { it.admission() }
            } catch (_: IllegalArgumentException) {
                // Every href must independently prove the complete canonical member set.
            } catch (_: SourceProjectionException) { }
            assertEquals(vector.text("name"), vector.text("expect") == "admitted", evidence != null)
            val admitted = evidence ?: continue
            assertEquals(book, admitted.bookId)
            assertEquals(mapOf(selected.chapterId to selected.url), admitted.chapters)
            val chapterRequest = request.copy(url = selected.url, referrerUrl = request.url)
            val chapterContext = execution.directoryChapterContext(book, selected, chapterRequest, admitted, captured)
            assertEquals(selected.url, chapterContext.request.url)
            assertEquals(request.url, chapterContext.request.referrerUrl)
            assertTrue(chapterContext.redirects.isEmpty())
            execution.admitDirectoryChapterContent(admitted, captured, chapterContext, response(selected.url, DecodeMode.UTF8))
            for (alias in listOf(selected.url + "?", selected.url + "?#content")) {
                try {
                    execution.directoryChapterContext(book, selected.copy(url = alias), chapterRequest.copy(url = alias), admitted, captured)
                    fail("Directory href decoration became a chapter transport alias")
                } catch (_: IllegalArgumentException) { }
                catch (_: SourceProjectionException) { }
            }
        }
    }

    @Test fun repeatedExactAnchorsRetainOneMemberWithoutExpandingSelectedCapability() = runBlocking {
        val base = fixture.getValue("base").jsonObject
        for (external in listOf(false, true)) {
            val origin = if (external) "https://source.example" else "https://www.esjzone.one"
            val book = if (external) base.text("bookId") else "24680"
            val selected = if (external) chapter(base.getValue("chapter").jsonObject)
                else SourceChapter("00091", "Offline chapter", "$origin/forum/13579/00091.html")
            val execution = SourcePolicyReadExecution(policy(fixture.getValue(if (external) "policy" else "nativePolicy").jsonObject))
            val directory = SourceDirectory(BookIdentity.Remote("org.tsuyomi.fixture", book), listOf(selected))
            val captured = authority(base.getValue("capturedAuthority").jsonObject) {}
            val request = SourceNetworkRequest("$origin/detail/$book.html", NetworkMethod.GET,
                headers = mapOf("Accept" to "text/html,application/xhtml+xml"), decode = DecodeMode.AUTO,
                cache = NetworkCacheMode.NETWORK_ONLY, referrerUrl = "$origin/")
            val context = requireNotNull(execution.builtContext(SourcePolicyNativeReadOperation.DIRECTORY, request,
                mapOf(SourcePolicyBindingName.BOOK_ID to book)))
            val emptyAnchor = """<a href="${selected.url}"></a>"""
            val labeledAnchor = """<a href="${selected.url}">Offline chapter</a>"""
            val html = """<html><head><link rel="canonical" href="${request.url}"></head><body><div id="chapterList">$emptyAnchor$labeledAnchor</div></body></html>"""
            suspend fun admit(markup: String = html, parsed: SourceDirectory = directory) = execution.admitDirectory(book,
                parsed, context, response(request.url, DecodeMode.UTF8, markup), captured) { it.admission() }
            suspend fun denied(action: suspend () -> Unit) {
                try { action(); fail("Repeated anchors expanded directory authority") }
                catch (_: IllegalArgumentException) { }
                catch (_: SourceProjectionException) { }
            }
            val evidence = admit()
            assertEquals(book, evidence.bookId)
            assertEquals(mapOf(selected.chapterId to selected.url), evidence.chapters)
            val chapterRequest = request.copy(url = selected.url,
                decode = if (external) DecodeMode.GB18030 else DecodeMode.AUTO,
                referrerUrl = if (external) base.getValue("request").jsonObject.text("referrer") else request.url)
            val selectedContext = execution.directoryChapterContext(book, selected, chapterRequest, evidence, captured)
            assertEquals(chapterRequest, selectedContext.request)
            assertTrue(selectedContext.redirects.isEmpty())
            assertTrue(execution.matchesDirectoryHistoryChapter(book,
                SourceHistoryChapterV1(selected.chapterId, selected.title, selected.url), selected, evidence, captured))
            val decode = if (external) DecodeMode.GB18030 else DecodeMode.UTF8
            execution.admitDirectoryChapterResponse(evidence, captured, selectedContext, response(selected.url, decode))
            execution.admitDirectoryChapterContent(evidence, captured, selectedContext, response(selected.url, decode))
            val distinctUrl = selected.url.replace(if (external) "125789.htm" else "00091.html",
                if (external) "125788.htm" else "00093.html")
            val transportOrigin = "https://${URI(selected.url).rawAuthority}"
            val invalidSuffixes = listOf("?escape=1", "?escape=1#content", "??#content", "?escape=1?#content", "?%3F#content", "%3F#content") +
                if (external) listOf("?", "?#content") else emptyList()
            for (href in listOf(distinctUrl,
                selected.url.replace(transportOrigin, "https://foreign.example"),
                selected.url.replace(transportOrigin, "$transportOrigin:443")) + invalidSuffixes.map { selected.url + it }) {
                denied { admit(html.replace("</div>", "<a href=\"$href\">Extra</a></div>")) }
                denied { execution.directoryChapterContext(book, selected.copy(url = href),
                    chapterRequest.copy(url = href), evidence, captured) }
            }
            denied { admit(parsed = directory.copy(chapters = listOf(selected, selected))) }
            denied { execution.admitDirectoryChapterResponse(evidence, captured, selectedContext,
                response(distinctUrl, decode)) }
            // A repeated member still pays every anchor and attribute charge and must close unambiguously.
            denied { admit(html.replace(labeledAnchor, emptyAnchor.repeat(20_000))) }
            denied { admit(html.replace(labeledAnchor,
                "<a href=\"${selected.url}\" " + "class=\"chapter\" ".repeat(64) + ">Offline chapter</a>")) }
            denied { admit(html.replace(labeledAnchor,
                "<a href=\"${selected.url}\" href=\"${selected.url}\">Offline chapter</a>")) }
            denied { admit(html.replace(labeledAnchor, "<a href=\"${selected.url}\">$emptyAnchor</a>")) }
        }
    }

    @Test fun sharedHostileVectorsCannotForgeSameBookDirectoryOrCapturedExternalAuthority() = runBlocking {
        for (item in fixture.getValue("cases").jsonArray) {
            val vector = item.jsonObject
            val state = vector.getValue("changes").jsonArray.fold(fixture.getValue("base")) { state, change ->
                val entry = change.jsonObject
                patch(state, entry.getValue("path").jsonArray.map { it.jsonPrimitive.content }, entry.getValue("value"))
            }.jsonObject
            var admitted = false
            try {
                val execution = SourcePolicyReadExecution(policy())
                val originalAuthority = state.getValue("capturedAuthority").jsonObject
                val captured = authority(originalAuthority) {
                    if (state.getValue("retired").jsonPrimitive.boolean) throw SourceProjectionException(SourceFailureCodeV1.CANCELLED)
                }
                val current = authority(state.getValue("currentAuthority").jsonObject) {}
                val directory = state.getValue("directory").jsonObject
                // Deliberately capture the original ESJ book even when the later chapter call claims another book.
                val capturedBook = fixture.getValue("base").jsonObject.text("bookId")
                val directoryBuilt = SourceNetworkRequest(state.text("directoryRequestUrl"), NetworkMethod.GET,
                    headers = mapOf("Accept" to "text/html,application/xhtml+xml"), decode = DecodeMode.AUTO,
                    cache = NetworkCacheMode.NETWORK_ONLY, referrerUrl = "https://source.example/")
                val context = requireNotNull(execution.builtContext(SourcePolicyNativeReadOperation.DIRECTORY, directoryBuilt,
                    mapOf(SourcePolicyBindingName.BOOK_ID to capturedBook)))
                val evidence = execution.admitDirectory(capturedBook,
                    SourceDirectory(BookIdentity.Remote(directory.text("sourceId"), directory.text("bookId")),
                        directory.getValue("chapters").jsonArray.map { chapter(it.jsonObject) }), context,
                    response(state.text("directoryFinalUrl"), DecodeMode.UTF8, state.text("directoryHtml"),
                        NetworkCacheState.valueOf(state.text("directoryCacheState"))), captured) { it.admission() }
                val owner = if (state.getValue("foreignOwner").jsonPrimitive.boolean) SourcePolicyReadExecution(policy()) else execution
                owner.admitDirectoryChapter(evidence, current)
                val selected = chapter(state.getValue("chapter").jsonObject)
                val request = state.getValue("request").jsonObject
                val built = SourceNetworkRequest(request.text("url"), NetworkMethod.GET, headers = mapOf("Accept" to request.text("accept")),
                    decode = DecodeMode.entries.single { it.wireValue == request.text("decode") }, cache = NetworkCacheMode.NETWORK_ONLY,
                    referrerUrl = request.text("referrer"))
                val external = owner.directoryChapterContext(state.text("bookId"), selected, built, evidence, current)
                val observed = state.getValue("response").jsonObject
                owner.admitDirectoryChapterResponse(evidence, current, external,
                    response(observed.text("finalUrl"), DecodeMode.entries.single { it.wireValue == observed.text("decode") },
                        cache = NetworkCacheState.valueOf(observed.text("cacheState"))))
                owner.admitDirectoryChapterContent(evidence, current, external,
                    response(observed.text("finalUrl"), DecodeMode.entries.single { it.wireValue == observed.text("decode") },
                        cache = NetworkCacheState.valueOf(observed.text("cacheState"))))
                val sameTargetError = response(selected.url, DecodeMode.GB18030, status = 403)
                owner.admitDirectoryChapterResponse(evidence, current, external, sameTargetError)
                assertTrue(owner.matchesDirectoryHistoryChapter(capturedBook,
                    SourceHistoryChapterV1(selected.chapterId, selected.title, selected.url), selected, evidence, current))
                assertFalse(owner.matchesDirectoryHistoryChapter(capturedBook,
                    SourceHistoryChapterV1(selected.chapterId, selected.title, selected.url + "?escape=1"), selected, evidence, current))
                try {
                    owner.admitDirectoryChapterResponse(evidence, current, external, sameTargetError.copy(decodeUsed = DecodeMode.UTF8))
                    fail("Error classification must not admit the wrong external decoder")
                } catch (_: IllegalArgumentException) { }
                val externalFailure = try {
                    owner.admitDirectoryChapterContent(evidence, current, external, sameTargetError)
                    throw AssertionError("External HTTP failure became content")
                } catch (failure: SourceProjectionException) { failure }
                assertEquals(SourceFailureCodeV1.ACCESS_DENIED, externalFailure.code)
                assertEquals(selected.url, external.request.url)
                assertTrue(external.redirects.isEmpty())
                admitted = true
            } catch (_: IllegalArgumentException) {
                // Semantic identity/input/request mismatch is an admission failure, never a partial chapter.
            } catch (_: SourceProjectionException) {
                // Exact request mismatch or cancellation fails closed.
            }
            assertEquals(vector.text("name"), vector.text("expect") == "admitted", admitted)
        }
    }

    @Test fun nativeDirectoryFragmentsDoNotBecomeExternalEvidenceOrWeakenExternalAdmission() = runBlocking {
        val original = fixture.getValue("policy").jsonObject
        val routes = original.getValue("nativeReads").jsonObject.getValue("routes").jsonArray
        val nativeRoute = patch(patch(routes[0], listOf("operation"), JsonPrimitive("chapter.read")),
            listOf("read", "path"), Json.parseToJsonElement("""[
                {"kind":"literal","value":"forum"},
                {"kind":"binding","name":"bookId","type":"id"},
                {"kind":"template","parts":[{"kind":"binding","name":"chapterId","type":"id"},{"kind":"literal","value":".html"}]}
            ]"""))
        val execution = SourcePolicyReadExecution(policy(patch(original, listOf("nativeReads", "routes"),
            JsonArray(routes + nativeRoute)).jsonObject))
        val base = fixture.getValue("base").jsonObject
        val bookId = base.text("bookId")
        val finalUrl = base.text("directoryFinalUrl")
        val native = SourceChapter("125790", "Offline native chapter", "https://source.example/forum/$bookId/125790.html")
        val external = chapter(base.getValue("chapter").jsonObject)
        val directory = SourceDirectory(BookIdentity.Remote("org.tsuyomi.fixture", bookId), listOf(native, external))
        val captured = authority(base.getValue("capturedAuthority").jsonObject) {}
        val built = SourceNetworkRequest(base.text("directoryRequestUrl"), NetworkMethod.GET,
            headers = mapOf("Accept" to "text/html,application/xhtml+xml"), decode = DecodeMode.AUTO,
            cache = NetworkCacheMode.NETWORK_ONLY, referrerUrl = "https://source.example/")
        val context = requireNotNull(execution.builtContext(SourcePolicyNativeReadOperation.DIRECTORY, built,
            mapOf(SourcePolicyBindingName.BOOK_ID to bookId)))
        suspend fun admit(nativeHref: String, externalHref: String, canonicalHref: String): SourcePolicyDirectoryEvidence {
            val html = """<!doctype html><html><head><link rel="canonical" href="$canonicalHref"></head><body>
                <div id="chapterList"><a href="$nativeHref">Offline native chapter</a>
                <a href="$externalHref">Offline external chapter</a></div></body></html>"""
            return execution.admitDirectory(bookId, directory, context, response(finalUrl, DecodeMode.UTF8, html), captured) { it.admission() }
        }
        val request = base.getValue("request").jsonObject
        val externalBuilt = SourceNetworkRequest(external.url, NetworkMethod.GET,
            headers = mapOf("Accept" to request.text("accept")), decode = DecodeMode.GB18030,
            cache = NetworkCacheMode.NETWORK_ONLY, referrerUrl = request.text("referrer"))
        for (transport in listOf(native.url, native.url.removePrefix("https://source.example"), native.url.removePrefix("https:"))) {
            for (fragment in listOf("wenku8", "/novel/", "wenku8/novel/")) {
                val evidence = admit("$transport#$fragment", external.url, finalUrl)
                assertEquals(mapOf(native.chapterId to native.url, external.chapterId to external.url), evidence.chapters)
                val externalContext = execution.directoryChapterContext(bookId, external, externalBuilt, evidence, captured)
                assertEquals(external.url, externalContext.request.url)
            }
        }
        for (invalidNative in listOf(
            native.url.replace("/$bookId/", "/42/"),
            native.url.replace("source.example", "foreign.example"),
            native.url.replace("https://", "https://user@"),
            native.url.replace("source.example", "source.example:443"),
            native.url.replace("/forum/", "/unknown/"),
            native.url.replace("/forum/", "/other/../forum/"),
            native.url.replace("/forum/", "/forum%2F"),
            native.url.replace("125790.html", "%31%32%35%37%39%30.html"),
            native.url.replace(".html", ".html/extra"),
            native.url.replace("https://source.example", "https:"),
            native.url.replace("https://source.example", "//"),
            native.url + "?escape=1",
            native.url + "?",
        )) {
            try {
                admit("$invalidNative#wenku8/novel/", external.url, finalUrl)
                fail("Unknown, foreign, cross-book or malformed native transport must not bypass external evidence")
            } catch (_: IllegalArgumentException) { }
        }
        for (fragment in listOf("top", "wenku8", "/novel/", "wenku8/novel/")) {
            try {
                admit(native.url + "#wenku8/novel/", external.url + "#$fragment", finalUrl)
                fail("Actual external chapter fragments must remain rejected")
            } catch (_: IllegalArgumentException) { }
        }
        try {
            admit(native.url + "#wenku8/novel/", external.url.replace("125789.htm", "125788.htm"), finalUrl)
            fail("Native fragment admission must preserve exact external membership")
        } catch (_: IllegalArgumentException) { }
        try {
            admit(native.url + "#wenku8/novel/", external.url, finalUrl + "#wenku8/novel/")
            fail("Page self-identity must not acquire native chapter fragment normalization")
        } catch (_: IllegalArgumentException) { }
    }

    @Test fun ordinaryInputMapsCannotExpandExternalRoutesAndWholeFamilyRemainsReserved() {
        val execution = SourcePolicyReadExecution(policy())
        val base = fixture.getValue("base").jsonObject
        val url = base.getValue("chapter").jsonObject.text("url")
        val target = SourcePolicyWenku8.extract(url, base.getValue("chapter").jsonObject.text("chapterId"))
        val built = SourceNetworkRequest(url, NetworkMethod.GET, headers = mapOf("Accept" to "text/html,application/xhtml+xml"),
            decode = DecodeMode.GB18030, cache = NetworkCacheMode.NETWORK_ONLY, referrerUrl = "https://www.wenku8.net/novel/1/3256/index.htm")
        assertThrows(SourceProjectionException::class.java) {
            execution.builtContext(SourcePolicyNativeReadOperation.CHAPTER, built, target.inputs)
        }
        assertThrows(IllegalArgumentException::class.java) { execution.chapterInputs(url, base.text("bookId"), base.getValue("chapter").jsonObject.text("chapterId")) }
        for (origin in SourcePolicyWenku8.origins) for (path in listOf("/novel/1/3256/125789.htm", "/novel/99/foreign/post", "/novel/1/3256/index.htm")) {
            assertTrue("$origin$path", execution.surfaces.any { it.matches(URI("$origin$path?method=escape")) })
        }
    }

    @Test fun signedExternalGrammarCannotBorrowOtherOriginReferrerRedirectOrNativeStage() {
        val original = fixture.getValue("policy").jsonObject
        val bad = listOf(
            patch(original, listOf("nativeReads", "routes", "1", "read", "referrer", "origin"), JsonPrimitive("https://wenku8.net")),
            patch(original, listOf("nativeReads", "routes", "1", "read", "decode"), JsonPrimitive("auto")),
            patch(original, listOf("nativeReads", "routes", "1", "read", "origin"), JsonPrimitive("https://source.example")),
            patch(original, listOf("nativeReads", "routes", "1", "read", "redirects"), JsonArray(listOf(JsonObject(mapOf(
                "method" to JsonPrimitive("GET"), "destination" to original.getValue("nativeReads").jsonObject.getValue("routes").jsonArray[1]
                    .jsonObject.getValue("read").jsonObject.getValue("referrer")))))),
            patch(original, listOf("nativeReads", "routes", "1", "directoryChapter", "family"), JsonPrimitive("arbitrary")),
            patch(original, listOf("nativeReads", "routes", "0", "operation"), JsonPrimitive("detail.read")),
        )
        for (value in bad) assertThrows(HxpVerificationException::class.java) { policy(value.jsonObject) }
        val routes = original.getValue("nativeReads").jsonObject.getValue("routes").jsonArray
        val borrowed = JsonObject(routes[1].jsonObject - "directoryChapter")
        val overlap = JsonObject(borrowed + ("read" to JsonObject(borrowed.getValue("read").jsonObject +
            ("path" to JsonArray(listOf(JsonObject(mapOf("kind" to JsonPrimitive("literal"), "value" to JsonPrimitive("novel"))),
                JsonObject(mapOf("kind" to JsonPrimitive("binding"), "name" to JsonPrimitive("bookId"), "type" to JsonPrimitive("id"))),
                JsonObject(mapOf("kind" to JsonPrimitive("literal"), "value" to JsonPrimitive("3256"))),
                JsonObject(mapOf("kind" to JsonPrimitive("binding"), "name" to JsonPrimitive("chapterId"), "type" to JsonPrimitive("id")))))) +
            ("referrer" to JsonNull))))
        assertThrows(HxpVerificationException::class.java) {
            policy(patch(original, listOf("nativeReads", "routes"), JsonArray(routes + overlap)).jsonObject)
        }
    }
}
