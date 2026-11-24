/*
 * SPDX-FileCopyrightText: 2026 Tsuyomi Contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package org.tsuyomi.source.extensionmanager

import java.net.URI
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test
import org.tsuyomi.shared.sourcecontract.*

class SourceBookUrlRecognitionTest {
    private val origin = HttpsOrigin("https://source.example")
    private fun literal(value: String) = SourcePolicyBookUrlValue.Literal(value)
    private fun book(prefix: String = "", suffix: String = "") = SourcePolicyBookUrlValue.BookId(prefix, suffix)
    private fun policy(routes: List<SourcePolicyBookUrlRule>): SourcePolicyV1 {
        val base = requireNotNull(projectionPackage().sourcePolicy)
        return SourcePolicyV1(base.sourceId, base.home, base.account, base.history, base.favorites, base.forum,
            base.canonicalJson, base.nativeReads, SourcePolicyRecognizedBookUrls(routes))
    }
    private val routes = listOf(
        SourcePolicyBookUrlRule(origin, listOf(literal("detail"), book(suffix = ".html")), emptyList()),
        SourcePolicyBookUrlRule(origin, listOf(book("thread-", "-1-1.html")), emptyList()),
        SourcePolicyBookUrlRule(origin, listOf(literal("forum.php")), listOf(
            SourcePolicyBookUrlQueryField("mod", literal("viewthread")), SourcePolicyBookUrlQueryField("tid", book()))),
        SourcePolicyBookUrlRule(origin, listOf(literal("forum.php")), listOf(
            SourcePolicyBookUrlQueryField("mod", literal("viewthread")), SourcePolicyBookUrlQueryField("tid", book()),
            SourcePolicyBookUrlQueryField("mobile", literal("2")))),
    )
    @Test fun exactDeclaredPublicRoutesReturnOnlyBoundBookTextAndReexpandedSafeUrl() {
        val policy = policy(routes)
        for (path in listOf("/detail/123.html", "/thread-123-1-1.html", "/forum.php?mod=viewthread&tid=123", "/forum.php?mod=viewthread&tid=123&mobile=2")) {
            val url = origin.canonical + path
            val admitted = requireNotNull(SourceBookUrlRecognition.recognize(policy, url))
            assertEquals(projectionSource, admitted.sourceId); assertEquals("123", admitted.remoteBookId); assertEquals(url, admitted.canonicalUrl)
        }
        val enormousTextId = "9".repeat(20)
        assertEquals(enormousTextId, SourceBookUrlRecognition.recognize(policy, "${origin.canonical}/detail/$enormousTextId.html")?.remoteBookId)
    }
    @Test fun rawBrowserCredentialsLoginAccountAndUnknownQueryNeverReachRecognizedDto() {
        val policy = policy(routes)
        for (url in listOf(
            "${origin.canonical}/login?token=synthetic-secret",
            "${origin.canonical}/my/view?session=synthetic-secret",
            "${origin.canonical}/forum.php?mod=viewthread&tid=123&token=synthetic-secret",
            "${origin.canonical}/forum.php?mod=viewthread&tid=123&tid=456",
            "${origin.canonical}/forum.php?tid=123&mod=viewthread",
            "${origin.canonical}/forum.php?mod=viewthread&tid=123&mobile=1",
            "${origin.canonical}/forum.php?mod=viewthread&tid=123&page=2",
            "${origin.canonical}/detail/123.html?",
            "${origin.canonical}/detail/123.html#token=synthetic-secret",
            "https://user:synthetic-secret@source.example/detail/123.html",
            "https://source.example:443/detail/123.html",
            "https://SOURCE.example/detail/123.html",
            "https://source.example.evil/detail/123.html",
            "http://source.example/detail/123.html",
        )) assertNull(url, SourceBookUrlRecognition.recognize(policy, url))
    }
    @Test fun aliasesPercentControlsNoncanonicalNumericIdsAndUndeclaredPagesFailClosed() {
        val policy = policy(routes)
        for (path in listOf("/detail/%31%32%33.html", "/detail/../detail/123.html", "/detail/0123.html", "/detail/0.html",
            "/detail/${"9".repeat(21)}.html", "/detail/123\u0000.html", "/detail/123\\.html", "/thread-123-2-1.html", "/detail/123.html/")) {
            assertNull(SourceBookUrlRecognition.recognize(policy, origin.canonical + path))
        }
        assertNull(SourceBookUrlRecognition.recognize(null, "${origin.canonical}/detail/123.html"))
        assertNull(SourceBookUrlRecognition.recognize(requireNotNull(projectionPackage().sourcePolicy), "${origin.canonical}/detail/123.html"))
    }
    @Test fun ambiguousInterpretationsCannotGuessABookAndRecognitionDoesNotGrantEgress() {
        val ambiguous = policy(listOf(
            SourcePolicyBookUrlRule(origin, listOf(book("thread-", ".html")), emptyList()),
            SourcePolicyBookUrlRule(origin, listOf(book("thread-1", ".html")), emptyList()),
        ))
        assertNull(SourceBookUrlRecognition.recognize(ambiguous, "${origin.canonical}/thread-123.html"))
        val withRecognition = policy(routes)
        val without = requireNotNull(projectionPackage().sourcePolicy)
        assertEquals(sourcePolicyProtectedRootReferrers(without), sourcePolicyProtectedRootReferrers(withRecognition))
        assertEquals(SourcePolicyReadExecution(without).grantedRules.size, SourcePolicyReadExecution(withRecognition).grantedRules.size)
    }

    private fun publicForumPolicy(): JsonObject {
        val host = origin.canonical
        val nativeReads = Json.parseToJsonElement("""{"version":1,"routes":[
            {"operation":"forum.resolve","filters":[],"read":{
                "origin":"$host","path":[{"kind":"literal","value":"forum.php"}],"query":[
                    {"name":"mod","presence":"required","value":{"kind":"literal","value":"redirect"}},
                    {"name":"goto","presence":"required","value":{"kind":"literal","value":"findpost"}},
                    {"name":"ptid","presence":"required","value":{"kind":"binding","name":"threadId","type":"id"}},
                    {"name":"pid","presence":"required","value":{"kind":"binding","name":"pid","type":"id"}}
                ],"queryEncoding":"utf-8","method":"GET","body":null,"headers":[],
                "accept":"text/html,application/xhtml+xml","decode":"auto","cache":"network-only",
                "referrer":{"origin":"$host","path":[],"query":[],"queryEncoding":"utf-8"},"redirects":[]}}
        ]}""")
        val recognized = Json.parseToJsonElement("""{"version":1,"routes":[
            {"origin":"$host","path":[{"kind":"bookId","prefix":"thread-","suffix":"-1-1.html"}],"query":[]},
            {"origin":"$host","path":[{"kind":"literal","value":"forum.php"}],"query":[
                {"name":"mod","value":{"kind":"literal","value":"viewthread"}},
                {"name":"tid","value":{"kind":"bookId"}}]},
            {"origin":"$host","path":[{"kind":"literal","value":"forum.php"}],"query":[
                {"name":"mod","value":{"kind":"literal","value":"viewthread"}},
                {"name":"tid","value":{"kind":"bookId"}},
                {"name":"mobile","value":{"kind":"literal","value":"2"}}]}
        ]}""")
        return JsonObject(projectionPolicy("synthetic-full-policy") + mapOf("nativeReads" to nativeReads, "recognizedBookUrls" to recognized))
    }

    private fun verifiedPolicy(value: JsonObject): SourcePolicyV1 = requireNotNull(projectionPackage(value).sourcePolicy)

    @Test fun signedPublicForumAliasesCoexistWithFindpostWithoutAnyRecognitionReadGrant() {
        val declaration = publicForumPolicy()
        val admitted = verifiedPolicy(declaration)
        val without = verifiedPolicy(JsonObject(declaration - "recognizedBookUrls"))
        val execution = SourcePolicyReadExecution(admitted)
        assertEquals(without.effectiveCapabilities, admitted.effectiveCapabilities)
        assertEquals(without.requiredExports, admitted.requiredExports)
        assertEquals(SourcePolicyReadExecution(without).grantedRules.size, execution.grantedRules.size)
        for (path in listOf("/thread-123-1-1.html", "/forum.php?mod=viewthread&tid=123", "/forum.php?mod=viewthread&tid=123&mobile=2")) {
            assertEquals("123", SourceBookUrlRecognition.recognize(admitted, origin.canonical + path)?.remoteBookId)
        }
        val findpost = SourceNetworkRequest(origin.canonical + "/forum.php?mod=redirect&goto=findpost&ptid=123&pid=99",
            NetworkMethod.GET, headers = mapOf("Accept" to "text/html,application/xhtml+xml"),
            decode = DecodeMode.AUTO, cache = NetworkCacheMode.NETWORK_ONLY, referrerUrl = origin.canonical + "/")
        val inputs = mapOf(SourcePolicyBindingName.BOOK_ID to "123", SourcePolicyBindingName.THREAD_ID to "123", SourcePolicyBindingName.PID to "99")
        assertNotNull(execution.builtContext(SourcePolicyNativeReadOperation.FORUM_RESOLVE, findpost, inputs))
        assertNull(SourceBookUrlRecognition.recognize(admitted, findpost.url))
        val publicUrl = origin.canonical + "/forum.php?mod=viewthread&tid=123"
        assertTrue(execution.surfaces.any { it.matches(URI(publicUrl)) }) // Recognition never unreserves the forum family.
        assertThrows(SourceProjectionException::class.java) {
            execution.builtContext(SourcePolicyNativeReadOperation.FORUM_RESOLVE, findpost.copy(url = publicUrl), inputs)
        }
        for (path in listOf("/api/mobile/index.php?module=forumdisplay&version=1&fid=49&page=1",
            "/forum.php?mod=spacecp&uid=123", "/forum.php?mod=viewthread&tid=123&token=secret",
            "/forum.php?tid=123&mod=viewthread", "/forum.php?mod=viewthread&tid=123&mobile=1",
            "/forum.php?mod=viewthread&tid=123&mobile=2&page=2", "/thread-%31%32%33-1-1.html")) {
            assertNull(path, SourceBookUrlRecognition.recognize(admitted, origin.canonical + path))
        }
        val search = SourceNetworkRequest(origin.canonical + "/search.php?mod=forum", NetworkMethod.GET)
        assertNull(execution.builtContext(SourcePolicyNativeReadOperation.SEARCH, search, emptyMap()))
        assertFalse(execution.surfaces.any { it.matches(URI(search.url)) })
    }

    @Test fun signedDecoratedDetailCoexistsWithBookBoundFavoritePreflightWithoutRecognizingIt() {
        val base = projectionPolicy("synthetic-full-policy")
        val favorites = base.getValue("favorites").jsonObject
        val detail = Json.parseToJsonElement("""{
            "origin":"${origin.canonical}","path":[{"kind":"literal","value":"detail"},
                {"kind":"template","parts":[{"kind":"binding","name":"bookId","type":"id"},
                    {"kind":"literal","value":".html"}]}],"query":[],"queryEncoding":"utf-8",
            "method":"GET","body":null,"headers":[],"decode":"auto","cache":"network-only",
            "referrer":null,"redirects":[]
        }""").jsonObject
        val preflightPath = Json.parseToJsonElement("""[{"kind":"literal","value":"detail"},
            {"kind":"binding","name":"bookId","type":"id"}]""")
        val favoriteSequences = listOf("add", "remove").associateWith { action ->
            val sequence = favorites.getValue(action).jsonObject
            val preflight = sequence.getValue("preflight").jsonObject
            val request = JsonObject(preflight.getValue("request").jsonObject + ("path" to preflightPath))
            JsonObject(sequence + ("preflight" to JsonObject(preflight + ("request" to request))))
        }
        val recognition = Json.parseToJsonElement("""{"version":1,"routes":[{
            "origin":"${origin.canonical}","path":[{"kind":"literal","value":"detail"},
                {"kind":"bookId","prefix":"","suffix":".html"}],"query":[]
        }]}""").jsonObject
        val declaration = JsonObject(base + mapOf(
            "favorites" to JsonObject(favorites + favoriteSequences),
            "nativeReads" to buildJsonObject {
                put("version", 1)
                putJsonArray("routes") {
                    add(buildJsonObject { put("operation", "detail.read"); putJsonArray("filters") {}; put("read", detail) })
                }
            },
            "recognizedBookUrls" to recognition,
        ))
        val admitted = verifiedPolicy(declaration)
        val detailUrl = "${origin.canonical}/detail/123.html"
        val preflightUrl = "${origin.canonical}/detail/123"
        assertEquals("123", SourceBookUrlRecognition.recognize(admitted, detailUrl)?.remoteBookId)
        assertNull(SourceBookUrlRecognition.recognize(admitted, preflightUrl))
        assertTrue(SourcePolicyReadExecution(admitted).surfaces.any { it.matches(URI(preflightUrl)) })
        assertTrue(SourceFavoriteNativePolicy(admitted).grantedRules.any {
            it.method == NetworkMethod.POST && it.initial.matches(URI(preflightUrl))
        })

        // A recognition declaration alone cannot relabel a protected preflight path as public.
        assertEquals(HxpVerificationError.CAPABILITY_POLICY_VIOLATION,
            assertThrows(HxpVerificationException::class.java) { verifiedPolicy(JsonObject(declaration - "nativeReads")) }.error)
    }

    @Test fun signedRecognitionCannotBorrowTheCredentialFamilyEvenWithAFixedPublicLookingQuery() {
        val declaration = publicForumPolicy()
        val credential = declaration.getValue("account").jsonObject.getValue("read").jsonObject
        val route = JsonObject(mapOf("origin" to credential.getValue("origin"), "path" to credential.getValue("path"),
            "query" to JsonArray(listOf(JsonObject(mapOf("name" to JsonPrimitive("book"),
                "value" to JsonObject(mapOf("kind" to JsonPrimitive("bookId")))))))))
        val hostile = JsonObject(declaration + ("recognizedBookUrls" to JsonObject(mapOf("version" to JsonPrimitive(1),
            "routes" to JsonArray(listOf(route))))))
        assertEquals(HxpVerificationError.CAPABILITY_POLICY_VIOLATION,
            assertThrows(HxpVerificationException::class.java) { verifiedPolicy(hostile) }.error)
    }
}
