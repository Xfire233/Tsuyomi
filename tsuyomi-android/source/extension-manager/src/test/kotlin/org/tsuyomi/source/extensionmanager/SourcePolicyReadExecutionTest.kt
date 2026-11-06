/*
 * SPDX-FileCopyrightText: 2026 Tsuyomi Contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package org.tsuyomi.source.extensionmanager

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test
import org.tsuyomi.shared.model.BookIdentity
import org.tsuyomi.shared.sourcecontract.*

class SourcePolicyReadExecutionTest {
    @Test fun onlyDeclaredSameOriginReadRootCanIntroduceSharedHeaderAuthority() {
        val base = requireNotNull(projectionPackage().sourcePolicy)
        val root = SourcePolicyUri(origin, emptyList(), emptyList(), SourcePolicyQueryEncoding.UTF8)
        fun referrer(request: SourcePolicyRequest, uri: SourcePolicyUri?) = SourcePolicyRequest(request.destination, request.method,
            request.body, request.headers, request.decode, uri, request.redirects, request.accept)
        val account = referrer(requireNotNull(base.account).read, root)
        val readPolicy = SourcePolicyV1(base.sourceId, null, SourcePolicyRead(account), null, null, null, "{}")
        assertEquals(setOf(origin.canonical + "/"), sourcePolicyProtectedRootReferrers(readPolicy))
        assertTrue(sourcePolicyProtectedSurfaces(readPolicy).any { it.matches(java.net.URI(origin.canonical + "/")) })
        val favorite = requireNotNull(base.favorites); val add = requireNotNull(favorite.add); val preflight = requireNotNull(add.preflight)
        val onlyPreflightRoot = SourcePolicyFavoriteSequence(referrer(add.stateRead, null), referrer(add.verifyRead, null),
            SourcePolicyPreflight(referrer(preflight.request, root)), add.mutate)
        val writeRoleOnly = SourcePolicyV1(base.sourceId, null, null, null,
            SourcePolicyFavorites(referrer(favorite.read, null), onlyPreflightRoot, null), null, "{}")
        assertTrue(sourcePolicyProtectedRootReferrers(writeRoleOnly).isEmpty())
        assertTrue(sourcePolicyProtectedSurfaces(writeRoleOnly).any { it.matches(java.net.URI(origin.canonical + "/")) })
        val otherRoot = SourcePolicyUri(HttpsOrigin("https://other.example"), emptyList(), emptyList(), SourcePolicyQueryEncoding.UTF8)
        val crossOrigin = SourcePolicyV1(base.sourceId, null, SourcePolicyRead(referrer(account, otherRoot)), null, null, null, "{}")
        assertTrue(sourcePolicyProtectedRootReferrers(crossOrigin).isEmpty())
    }

    @Test fun signedAcceptCannotBeOmittedChangedOrExpandedIntoAnArbitraryHeaderMap() {
        val base = read(field("tid", binding(SourcePolicyBindingName.BOOK_ID)))
        val signedAccept = SourcePolicyRequest(base.destination, base.method, base.body, base.headers, base.decode, base.referrer, base.redirects, "application/json")
        val execution = execution(listOf(SourcePolicyNativeReadRoute(SourcePolicyNativeReadOperation.DETAIL, signedAccept, emptyList())))
        val inputs = mapOf(SourcePolicyBindingName.BOOK_ID to "book")
        val built = request("https://source.example/api?tid=book").copy(headers = mapOf("accept" to "application/json"))
        val admitted = requireNotNull(execution.builtContext(SourcePolicyNativeReadOperation.DETAIL, built, inputs))
        assertEquals(mapOf("Accept" to "application/json"), admitted.request.headers)
        malformed { execution.builtContext(SourcePolicyNativeReadOperation.DETAIL, built.copy(headers = emptyMap()), inputs) }
        malformed { execution.builtContext(SourcePolicyNativeReadOperation.DETAIL, built.copy(headers = mapOf("Accept" to "text/html")), inputs) }
        malformed { execution.builtContext(SourcePolicyNativeReadOperation.DETAIL, built.copy(headers = mapOf("Accept" to "application/json", "accept" to "application/json")), inputs) }
        malformed { execution.builtContext(SourcePolicyNativeReadOperation.DETAIL, built.copy(headers = mapOf("Accept" to "application/json", "Authorization" to "forbidden")), inputs) }
    }

    @Test fun ownerBoundaryCannotBorrowAnotherOwnerThreadPageOrPhysicalReadContext() {
        val rule = read(field("module", literal("viewthread")), field("tid", binding(SourcePolicyBindingName.THREAD_ID)),
            field("page", binding(SourcePolicyBindingName.PAGE, SourcePolicyBindingType.POSITIVE_INTEGER)),
            field("authorid", binding(SourcePolicyBindingName.OWNER_ID)))
        val execution = execution(listOf(SourcePolicyNativeReadRoute(SourcePolicyNativeReadOperation.FORUM_BOUNDARY, rule, emptyList())))
        val inputs = mapOf(SourcePolicyBindingName.THREAD_ID to "42", SourcePolicyBindingName.PAGE to "2", SourcePolicyBindingName.OWNER_ID to "2468")
        val built = request("https://source.example/api?module=viewthread&tid=42&page=2&authorid=2468")
        val context = requireNotNull(execution.builtContext(SourcePolicyNativeReadOperation.FORUM_BOUNDARY, built, inputs))
        assertEquals(built.url, context.request.url)
        for ((name, value) in listOf(SourcePolicyBindingName.THREAD_ID to "43", SourcePolicyBindingName.PAGE to "3", SourcePolicyBindingName.OWNER_ID to "2469")) {
            malformed { execution.builtContext(SourcePolicyNativeReadOperation.FORUM_BOUNDARY, built, inputs + (name to value)) }
        }
        malformed { execution.builtContext(SourcePolicyNativeReadOperation.FORUM_BOUNDARY, built, inputs - SourcePolicyBindingName.OWNER_ID) }
        malformed { execution.builtContext(SourcePolicyNativeReadOperation.FORUM_BOUNDARY, built.copy(url = built.url + "&extra=1"), inputs) }
        assertNull(execution.builtContext(SourcePolicyNativeReadOperation.FORUM_PAGE, built, inputs))
    }

    private val origin = HttpsOrigin("https://source.example")
    private fun literal(value: String) = SourcePolicyValue.Literal(value)
    private fun binding(name: SourcePolicyBindingName, type: SourcePolicyBindingType = SourcePolicyBindingType.ID) = SourcePolicyValue.Binding(name, type)
    private fun field(name: String, value: SourcePolicyValue) = SourcePolicyQueryField(name, value, SourcePolicyPresence.REQUIRED)
    private fun read(vararg query: SourcePolicyQueryField) = SourcePolicyRequest(SourcePolicyUri(origin, listOf(literal("api")), query.toList(), SourcePolicyQueryEncoding.UTF8), NetworkMethod.GET, null, emptyList(), DecodeMode.UTF8, null, emptyList())
    private fun execution(routes: List<SourcePolicyNativeReadRoute>): SourcePolicyReadExecution {
        val base = requireNotNull(projectionPackage().sourcePolicy)
        return SourcePolicyReadExecution(SourcePolicyV1(base.sourceId, base.home, base.account, base.history, base.favorites, base.forum, base.canonicalJson, SourcePolicyNativeReads(routes)))
    }
    private fun request(url: String) = SourceNetworkRequest(url, NetworkMethod.GET, decode = DecodeMode.UTF8, cache = NetworkCacheMode.NETWORK_ONLY)
    private fun malformed(action: () -> Unit) { try { action(); fail("Expected exact native rule rejection") } catch (error: SourceProjectionException) { assertEquals(SourceFailureCodeV1.MALFORMED, error.code) } }
    @Test fun colocatedReadsUseIndependentOperationIdentitiesAndExactNativeBookQuery() {
        val detail = SourcePolicyNativeReadRoute(SourcePolicyNativeReadOperation.DETAIL, read(field("module", literal("viewthread")), field("tid", binding(SourcePolicyBindingName.BOOK_ID)), field("page", literal("1"))), emptyList())
        val directory = SourcePolicyNativeReadRoute(SourcePolicyNativeReadOperation.DIRECTORY, detail.read, emptyList())
        val execution = execution(listOf(detail, directory)); val inputs = mapOf(SourcePolicyBindingName.BOOK_ID to "book")
        val built = request("https://source.example/api?module=viewthread&tid=book&page=1")
        val detailContext = requireNotNull(execution.builtContext(SourcePolicyNativeReadOperation.DETAIL, built, inputs))
        val directoryContext = requireNotNull(execution.builtContext(SourcePolicyNativeReadOperation.DIRECTORY, built, inputs))
        assertNotSame(detailContext.rule, directoryContext.rule)
        malformed { execution.builtContext(SourcePolicyNativeReadOperation.DETAIL, built.copy(url = built.url.replace("tid=book", "tid=other")), inputs) }
        malformed { execution.builtContext(SourcePolicyNativeReadOperation.DETAIL, built.copy(url = "https://source.example/api?tid=book&module=viewthread&page=1"), inputs) }
        malformed { execution.builtContext(SourcePolicyNativeReadOperation.DETAIL, built.copy(headers = mapOf("Accept" to "text/html")), inputs) }
    }
    @Test fun HomeSentinelAndFilteredBranchesConsumeOnlyCapturedSignedFilterSlots() {
        val unfiltered = SourcePolicyNativeReadRoute(SourcePolicyNativeReadOperation.HOME, read(field("module", literal("forumdisplay")), field("fid", SourcePolicyValue.FilterValue("board", "49")), field("page", binding(SourcePolicyBindingName.PAGE, SourcePolicyBindingType.POSITIVE_INTEGER))), listOf(SourcePolicyFilterConstraint("type", "all", "all")))
        val filtered = SourcePolicyNativeReadRoute(SourcePolicyNativeReadOperation.HOME, read(field("module", literal("forumdisplay")), field("fid", SourcePolicyValue.FilterValue("board", "49")), field("page", binding(SourcePolicyBindingName.PAGE, SourcePolicyBindingType.POSITIVE_INTEGER)), field("typeid", SourcePolicyValue.FilterValue("type", "all"))), emptyList())
        val execution = execution(listOf(unfiltered, filtered)); val inputs = mapOf(SourcePolicyBindingName.PAGE to "1")
        assertNotNull(execution.builtContext(SourcePolicyNativeReadOperation.HOME, request("https://source.example/api?module=forumdisplay&fid=49&page=1"), inputs))
        val built = request("https://source.example/api?module=forumdisplay&fid=50&page=1&typeid=7")
        assertNotNull(execution.builtContext(SourcePolicyNativeReadOperation.HOME, built, inputs, mapOf("board" to "50", "type" to "7")))
        malformed { execution.builtContext(SourcePolicyNativeReadOperation.HOME, built, inputs, mapOf("board" to "50", "type" to "8")) }
        malformed { execution.builtContext(SourcePolicyNativeReadOperation.HOME, built, inputs, mapOf("board" to "50", "type" to "7", "producerSlot" to "x")) }
    }

    @Test fun nativeAuthorSearchAcceptsNeutralDefaultsAndRetainsExactCapturedAuthorFilterLineage() = runBlocking {
        val route = SourcePolicyNativeReadRoute(SourcePolicyNativeReadOperation.SEARCH_AUTHOR,
            read(field("mod", literal("space")), field("uid", binding(SourcePolicyBindingName.AUTHOR_ID)),
                field("page", binding(SourcePolicyBindingName.PAGE, SourcePolicyBindingType.POSITIVE_INTEGER))), emptyList())
        val execution = execution(listOf(route))
        var admissions = 0
        val lease = SourceReadLease(projectionSource, "a".repeat(64), "grant", 3, 7, "private-owner") { admissions++ }
        fun filter(id: String, default: String, active: String) = SourceSearchFilter(id, id, SourceSearchFilterScope.SOURCE,
            listOf(SourceSearchFilterOption(default, default), SourceSearchFilterOption(active, active)), default)
        val descriptor = SourceSearchDescriptor(sourceId = projectionSource, queryKinds = listOf(SourceSearchKind.AUTHOR),
            filters = listOf(filter("type", "all", "7"), filter("sort", "dateline", "lastpost")),
            authorRequiresId = false, directoryAvailable = true)
        val authorRequest = SourceSearchRequest(projectionSource, "author:1", SourceSearchKind.AUTHOR, " Captured Author ", authorId = "2468")
        val first = request("https://source.example/api?mod=space&uid=2468&page=1")
        val summary = SourceBookSummary(BookIdentity.Remote(projectionSource, "42"), "Fixture", author = null,
            coverUrl = null, canonicalUrl = origin.canonical + "/detail/42.html")
        val response = SourceNetworkResponse(200, first.url, emptyMap(), "Offline author page", null, DecodeMode.UTF8,
            NetworkCacheState.BYPASSED, "fixture-diagnostic")
        for (filters in listOf(emptyMap(), mapOf("type" to "all"), mapOf("sort" to "dateline"),
            mapOf("type" to "all", "sort" to "dateline"))) {
            val captured = authorRequest.copy(filters = filters)
            assertEquals(SourcePolicyNativeReadOperation.SEARCH_AUTHOR, execution.nativeSearchOperation(captured))
            val traversal = requireNotNull(execution.beginSearch(captured, descriptor, lease) { it.admission() })
            assertTrue(traversal.selections.isEmpty())
            assertEquals(captured, traversal.request)
            assertEquals(first, execution.searchContext(traversal, first, lease).request)
            try { execution.searchContext(traversal, first.copy(url = first.url.replace("uid=2468", "uid=2469")), lease); fail("Producer author substituted") }
                catch (failure: SourceProjectionException) { assertEquals(SourceFailureCodeV1.MALFORMED, failure.code) }
            val cursor = "opaque-author-cursor-not-a-page"
            execution.observeSearchPage(traversal, SourceSearchPage(projectionSource, captured.requestId, listOf(summary), cursor), response, lease)
            val next = captured.copy(requestId = "author:2", cursor = cursor)
            try { execution.continueSearch(traversal, next.copy(authorId = "2469"), lease); fail("Captured author changed") }
                catch (_: IllegalArgumentException) { }
            val changedFilters = if (filters.isEmpty()) mapOf("type" to "all") else emptyMap()
            try { execution.continueSearch(traversal, next.copy(filters = changedFilters), lease); fail("Raw neutral filter identity changed") }
                catch (_: IllegalArgumentException) { }
            assertEquals(1, traversal.page)
            execution.continueSearch(traversal, next, lease)
            assertEquals(2, traversal.page)
            val second = first.copy(url = first.url.replace("page=1", "page=2"))
            assertEquals(second, execution.searchContext(traversal, second, lease).request)
        }
        for (filters in listOf(mapOf("type" to "7"), mapOf("sort" to "lastpost"), mapOf("unknown" to "all"))) {
            val before = admissions
            try { execution.beginSearch(authorRequest.copy(filters = filters), descriptor, lease) { it.admission() }; fail("Active or unknown AUTHOR filter admitted") }
                catch (_: IllegalArgumentException) { }
            assertEquals(before, admissions)
        }
    }

    @Test fun semanticReadPostRetainsExactMethodBodyAndGeneratedContentType() {
        val template = read()
        for (encoding in SourcePolicyBodyEncoding.entries) {
            val signed = SourcePolicyRequest(template.destination, NetworkMethod.POST,
                SourcePolicyBody(encoding, listOf(SourcePolicyBodyField("book", binding(SourcePolicyBindingName.BOOK_ID)))),
                emptyList(), DecodeMode.UTF8, null, emptyList())
            val execution = execution(listOf(SourcePolicyNativeReadRoute(SourcePolicyNativeReadOperation.DETAIL, signed, emptyList())))
            val inputs = mapOf(SourcePolicyBindingName.BOOK_ID to "book")
            val built = signed.expandNative(inputs)
            assertNotNull(execution.builtContext(SourcePolicyNativeReadOperation.DETAIL, built, inputs))
            malformed { execution.builtContext(SourcePolicyNativeReadOperation.DETAIL, built.copy(method = NetworkMethod.GET, form = null, utf8Body = null), inputs) }
            malformed { execution.builtContext(SourcePolicyNativeReadOperation.DETAIL, built.copy(url = built.url + "?other=1"), inputs) }
        }
    }
}
