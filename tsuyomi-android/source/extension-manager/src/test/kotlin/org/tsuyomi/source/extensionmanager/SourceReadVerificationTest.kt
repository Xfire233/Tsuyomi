/*
 * SPDX-FileCopyrightText: 2026 Tsuyomi Contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package org.tsuyomi.source.extensionmanager

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test
import org.tsuyomi.core.network.ProtectedSourceRequestContext
import org.tsuyomi.shared.sourcecontract.*

class SourceReadVerificationTest {
    private val source = "org.tsuyomi.fixture"
    private val packageSha256 = "a".repeat(64)
    private val fingerprint = "captured-grant"
    private val origin = HttpsOrigin("https://source.example")
    private val lease = SourceReadLease(source, packageSha256, fingerprint, 1, 1, "captured-authority") {}

    private fun literal(value: String) = SourcePolicyValue.Literal(value)
    private fun binding(name: SourcePolicyBindingName) = SourcePolicyValue.Binding(name, SourcePolicyBindingType.ID)
    private fun htmlId(name: SourcePolicyBindingName) = SourcePolicyValue.Template(listOf(binding(name), literal(".html")))
    private fun request(path: List<SourcePolicyValue>, query: List<SourcePolicyQueryField> = emptyList(), publicView: Boolean = false) =
        SourcePolicyRequest(SourcePolicyUri(origin, path, query, SourcePolicyQueryEncoding.UTF8), NetworkMethod.GET,
            null, emptyList(), DecodeMode.UTF8, null, emptyList(),
            if (publicView) "application/json" else null, if (publicView) SourcePolicyPublicResponseView() else null)

    private fun execution(read: SourcePolicyRequest, operation: SourcePolicyNativeReadOperation? = null): SourcePolicyReadExecution =
        SourcePolicyReadExecution(SourcePolicyV1(SourceId(source), null,
            if (operation == null) SourcePolicyRead(read) else null, null, null, null, "{}",
            operation?.let { SourcePolicyNativeReads(listOf(SourcePolicyNativeReadRoute(it, read, emptyList()))) }))

    private fun mobileExecution(): SourcePolicyReadExecution {
        fun field(name: String, value: String) = SourcePolicyQueryField(name, literal(value), SourcePolicyPresence.REQUIRED)
        return execution(request(listOf(literal("api"), literal("mobile"), literal("index.php")),
            listOf(field("module", "profile"), field("version", "1")), publicView = true))
    }

    private suspend fun mint(context: ProtectedSourceRequestContext, bookId: String? = null, chapterId: String? = null,
        admit: suspend () -> Unit = {}): SourceReadVerification {
        try {
            withReadVerification(context, lease, admit, bookId, chapterId) {
                throw SourceProjectionException(SourceFailureCodeV1.VERIFICATION_REQUIRED)
            }
        } catch (error: SourceProjectionException) {
            assertEquals(SourceFailureCodeV1.VERIFICATION_REQUIRED, error.code)
            return requireNotNull(error.readVerification)
        }
    }

    private suspend fun classify(capability: SourceReadVerification, execution: SourcePolicyReadExecution, pageUrl: String,
        text: String, classify: suspend (String, String, String?, String?) -> Unit): Boolean =
        capability.classifyPage(source, packageSha256, fingerprint, pageUrl, text, 4 * 1024 * 1024, execution, classify)

    @Test fun renewedDetailDirectoryAndChapterKeepCapturedIdentityWithoutReadingItFromBrowserContent() = runBlocking {
        val bookId = "book-42"
        val chapterId = "chapter-7"
        for (operation in listOf(SourcePolicyNativeReadOperation.DETAIL, SourcePolicyNativeReadOperation.DIRECTORY,
            SourcePolicyNativeReadOperation.CHAPTER)) {
            val chapter = operation == SourcePolicyNativeReadOperation.CHAPTER
            val path = if (chapter) listOf(literal("chapter"), binding(SourcePolicyBindingName.BOOK_ID), htmlId(SourcePolicyBindingName.CHAPTER_ID))
                else listOf(literal("detail"), htmlId(SourcePolicyBindingName.BOOK_ID))
            val execution = execution(request(path), operation)
            val url = if (chapter) "${origin.canonical}/chapter/$bookId/$chapterId.html" else "${origin.canonical}/detail/$bookId.html"
            val nativeRequest = SourceNetworkRequest(url, NetworkMethod.GET, decode = DecodeMode.UTF8, cache = NetworkCacheMode.NETWORK_ONLY)
            val inputs = mapOf(SourcePolicyBindingName.BOOK_ID to bookId, SourcePolicyBindingName.CHAPTER_ID to chapterId)
            val context = requireNotNull(execution.builtContext(operation, nativeRequest, inputs))
            val capability = mint(context, bookId, chapterId.takeIf { chapter })
            var calls = 0
            assertTrue(classify(capability, execution, url, "<p>Content without identity bindings</p>") { body, actualOperation, capturedBook, capturedChapter ->
                calls++
                assertEquals(operation.wireValue.removeSuffix(".read"), actualOperation)
                assertEquals(bookId, capturedBook)
                assertEquals(chapterId.takeIf { chapter }, capturedChapter)
                assertEquals("<p>Content without identity bindings</p>", body)
                // The plugin's exact page check must have enough captured identity to succeed.
                assertEquals(url, if (chapter) "${origin.canonical}/chapter/$capturedBook/$capturedChapter.html"
                    else "${origin.canonical}/detail/$capturedBook.html")
            })
            assertEquals(1, calls)
            assertFalse(classify(capability, execution, url.replace(bookId, "other-book"), "<p>Other book</p>") { _, _, _, _ ->
                fail("An unrelated browser URL reached the classifier")
            })
        }
    }

    @Test fun browserMobileEvidenceIsProjectedBeforeClassifierAndPrivateSiblingsNeverCrossBoundary() = runBlocking {
        val execution = mobileExecution()
        val context = execution.context("account.read", null, 1)
        val capability = mint(context)
        val raw = """{"auth":"PRIVATE_AUTH","Variables":{"member_uid":"42","member_username":"Synthetic name","username":null,"formhash":"PRIVATE_FORMHASH","auth":"PRIVATE_AUTH","saltkey":"PRIVATE_SALTKEY","member":{"uid":"43","username":"Conflicting name","auth":"PRIVATE_NESTED_AUTH"},"space":{"email":"PRIVATE_EMAIL","uid":"999"},"extcredits":[{"title":"PRIVATE_CREDIT"}],"forum":{"fid":"49","formhash":"PRIVATE_FORUM_HASH"},"forum_threadlist":[]}}"""
        var calls = 0
        assertTrue(classify(capability, execution, context.request.url, raw) { body, operation, book, chapter ->
            calls++
            assertEquals("account", operation); assertNull(book); assertNull(chapter)
            assertFalse(body.contains("PRIVATE_")); assertFalse(body.contains("formhash")); assertFalse(body.contains("saltkey")); assertFalse(body.contains("auth"))
            assertEquals(Json.parseToJsonElement("""{"Variables":{"member_uid":"42","member_username":"Synthetic name","username":null,"member":{"uid":"43","username":"Conflicting name"}}}"""), Json.parseToJsonElement(body))
        })
        assertEquals(1, calls)
        for (url in listOf(context.request.url + "&uid=42", context.request.url + "&page=1",
            context.request.url.replace("module=profile&version=1", "version=1&module=profile"))) {
            assertFalse(classify(capability, execution, url, raw) { _, _, _, _ -> fail("A nonexact profile page reached the classifier") })
        }
    }

    @Test fun projectedFailureAndHtmlChallengeRetainTypedVerdictsWithoutPrivateMessages() = runBlocking {
        val execution = mobileExecution()
        val context = execution.context("account.read", null, 1)
        val capability = mint(context)
        val cases = listOf(
            """{"Message":{"messageval":"session_expired","messagestr":"PRIVATE_MESSAGE"},"Variables":{"auth":"PRIVATE_AUTH","saltkey":"PRIVATE_SALTKEY","formhash":"PRIVATE_FORMHASH"}}""" to SourceFailureCodeV1.SESSION_EXPIRED,
            "<html><body><div class='cf-chl-container'>PRIVATE_CHALLENGE</div></body></html>" to SourceFailureCodeV1.VERIFICATION_REQUIRED,
        )
        for ((raw, verdict) in cases) {
            try {
                classify(capability, execution, context.request.url, raw) { body, _, _, _ ->
                    assertFalse(body.contains("PRIVATE_"))
                    val message = Json.parseToJsonElement(body).jsonObject.getValue("Message").jsonObject
                    assertEquals(verdict.wireValue, message.getValue("messageval").jsonPrimitive.content)
                    assertEquals("", message.getValue("messagestr").jsonPrimitive.content)
                    throw SourceProjectionException(verdict)
                }
                fail("Failure evidence was accepted as a successful renewal")
            } catch (error: SourceProjectionException) { assertEquals(verdict, error.code) }
        }
    }

    @Test fun wholeCapturedInputLimitsApplyToDiscardedPrivateSiblingsBeforeClassifier() = runBlocking {
        val execution = mobileExecution()
        val context = execution.context("account.read", null, 1)
        val capability = mint(context)
        val cases = listOf(
            """{"Variables":{"member_uid":"42"},"auth":"${"x".repeat(256 * 1024)}"}""" to SourceFailureCodeV1.CAPPED,
            """{"Variables":{},"auth":${"[".repeat(17)}0${"]".repeat(17)}}""" to SourceFailureCodeV1.CAPPED,
            """{"Variables":{},"auth":"\uD800"}""" to SourceFailureCodeV1.MALFORMED,
            """{"Variables":{},"auth":"first","auth":"second"}""" to SourceFailureCodeV1.MALFORMED,
            """{"Variables":{"space":{"email":"first","email":"second"}}}""" to SourceFailureCodeV1.MALFORMED,
            """{"Variables":{"extcredits":["\uD800"]}}""" to SourceFailureCodeV1.MALFORMED,
            """{"Variables":{"member":{"uid":true}}}""" to SourceFailureCodeV1.MALFORMED,
        )
        for ((raw, verdict) in cases) {
            try {
                classify(capability, execution, context.request.url, raw) { _, _, _, _ -> fail("Invalid whole document reached the classifier") }
                fail("Expected whole-input rejection")
            } catch (error: SourceProjectionException) { assertEquals(verdict, error.code) }
        }
    }

    @Test fun renewedEvidenceStillRequiresOriginalAuthorityAndPostClassificationAdmission() = runBlocking {
        val execution = mobileExecution()
        val context = execution.context("account.read", null, 1)
        var live = true
        val capability = mint(context, admit = { if (!live) throw SourceProjectionException(SourceFailureCodeV1.CANCELLED) })
        val raw = """{"Variables":{"member_uid":"42"}}"""
        try {
            capability.classifyPage(source, "b".repeat(64), fingerprint, context.request.url, raw, 1024, execution) { _, _, _, _ ->
                fail("Replacement package reached the classifier")
            }
            fail("Expected captured-package rejection")
        } catch (error: SourceProjectionException) { assertEquals(SourceFailureCodeV1.CANCELLED, error.code) }
        try {
            classify(capability, execution, context.request.url, raw) { _, _, _, _ -> live = false }
            fail("Retired authority published classification")
        } catch (error: SourceProjectionException) { assertEquals(SourceFailureCodeV1.CANCELLED, error.code) }
    }
}
