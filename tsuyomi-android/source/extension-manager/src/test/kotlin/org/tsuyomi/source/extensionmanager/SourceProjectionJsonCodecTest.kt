/*
 * SPDX-FileCopyrightText: 2026 Tsuyomi Contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package org.tsuyomi.source.extensionmanager

import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test
import org.tsuyomi.shared.sourcecontract.*

class SourceProjectionJsonCodecTest {
    @Test fun homeAllowsRealEmptySectionsAnd128OptionsButRejectsSelectionEchoAndAggregateOverflow() {
        val options = JsonArray((1..128).map { JsonObject(mapOf("value" to JsonPrimitive("v$it"), "label" to JsonPrimitive("Option $it"))) })
        val filter = JsonObject(mapOf("id" to JsonPrimitive("board"), "label" to JsonPrimitive("Board"), "options" to options, "defaultValue" to JsonPrimitive("v1")))
        val root = JsonObject(SourceProjectionJsonCodec.request(projectionSource, "attempt", 2) + mapOf(
            "title" to JsonPrimitive("Home"), "filters" to JsonArray(listOf(filter)),
            "selectedFilters" to JsonObject(mapOf("board" to JsonPrimitive("v2"))),
            "sections" to JsonArray(emptyList()), "features" to JsonArray(emptyList()), "tagReferences" to JsonArray(emptyList()),
            "nextCursor" to JsonNull, "complete" to JsonPrimitive(true)))
        val page = SourceProjectionJsonCodec.home(root, projectionSource, "attempt", mapOf("board" to "v2"), null, projectionOrigins)
        assertEquals(128, page.filters.single().options.size); assertTrue(page.sections.isEmpty())
        assertTrue(page.filters.single().resetFilters.isEmpty())
        fun withResets(resets: JsonElement) = JsonObject(root + ("filters" to JsonArray(listOf(JsonObject(filter + ("resetFilters" to resets))))))
        assertTrue(SourceProjectionJsonCodec.home(withResets(JsonArray(emptyList())), projectionSource, "attempt",
            mapOf("board" to "v2"), null, projectionOrigins).filters.single().resetFilters.isEmpty())
        for (resets in listOf(JsonNull, JsonPrimitive("board"), JsonArray(listOf(JsonPrimitive(1))),
            JsonArray((1..16).map { JsonPrimitive("other$it") }))) {
            malformed { SourceProjectionJsonCodec.home(withResets(resets), projectionSource, "attempt", mapOf("board" to "v2"), null, projectionOrigins) }
        }
        malformed { SourceProjectionJsonCodec.home(root, projectionSource, "attempt", mapOf("board" to "v1"), null, projectionOrigins) }
        malformed { SourceProjectionJsonCodec.home(root, projectionSource, "attempt", mapOf("board" to "unknown"), null, projectionOrigins) }
        val item = JsonObject(mapOf("summary" to projectionRoot(projectionSummary()), "thread" to JsonNull))
        val sections = JsonArray((1..2).map { JsonObject(mapOf("id" to JsonPrimitive("s$it"), "title" to JsonPrimitive("Section"), "items" to JsonArray(List(51) { item }))) })
        malformed { SourceProjectionJsonCodec.home(JsonObject(root + ("sections" to sections)), projectionSource, "attempt", mapOf("board" to "v2"), null, projectionOrigins) }
    }

    @Test fun homeThreadMetadataRejectsInvalidTimestampBookIdentityAndNegativeCounts() {
        val thread = projectionRoot("""{"threadId":"thread","authorReference":null,"boardId":"board","boardLabel":"Board","typeId":null,"typeLabel":null,"replyCount":null,"viewCount":null,"lastActivity":null,"pinned":false,"digest":false}""")
        fun home(metadata: JsonObject): JsonObject = projectionRoot("""{"schemaVersion":2,"sourceId":"$projectionSource","requestId":"attempt","title":"Home","filters":[],"selectedFilters":{},"sections":[{"id":"section","title":"Section","items":[{"summary":${projectionSummary()},"thread":$metadata}]}],"features":[],"tagReferences":[],"nextCursor":null,"complete":true}""")
        assertNull(SourceProjectionJsonCodec.home(home(thread), projectionSource, "attempt", emptyMap(), null, projectionOrigins).sections.single().items.single().thread?.lastActivity)
        for ((key, value) in listOf("lastActivity" to JsonPrimitive("not-a-date"), "threadId" to JsonPrimitive("other-book"),
            "replyCount" to JsonPrimitive(-1), "viewCount" to JsonPrimitive(-1), "typeLabel" to JsonPrimitive("Without an ID"))) {
            malformed { SourceProjectionJsonCodec.home(home(JsonObject(thread + (key to value))), projectionSource, "attempt", emptyMap(), null, projectionOrigins) }
        }
    }

    private val request = SourceForumRequestV1(projectionSource, "attempt", "thread", "thread", SourceForumTargetV1.Post("pid-2"), 2)
    private val limits = SourcePolicyForumLimits(256, 256, 128, 2000, 16 * 1024 * 1024, 120000)
    private fun forum(root: JsonObject = projectionForum()) = SourceProjectionJsonCodec.forum(root, request, projectionOrigins, limits)
    private fun malformed(action: () -> Unit) { try { action(); fail("Expected malformed DTO rejection") } catch (_: IllegalArgumentException) { } catch (_: IllegalStateException) { } }

    @Test fun metadataGuardsRejectDuplicatesExcessBytesDepthAndLiteralSubstitution() {
        malformed { SourceProjectionJsonCodec.decode("""{"x":1,"x":2}""") }
        malformed { SourceProjectionJsonCodec.decode(" ".repeat(256 * 1024 + 1)) }
        malformed { SourceProjectionJsonCodec.decode("[".repeat(17) + "0" + "]".repeat(17)) }
        malformed { SourceProjectionJsonCodec.decode("[".repeat(399) + "0" + "]".repeat(399), true) }
        malformed { SourceProjectionJsonCodec.text("\uD800") }
        malformed { SourceProjectionJsonCodec.text("a\u0000b") }
        malformed { SourceProjectionJsonCodec.account(projectionRoot("""{"schemaVersion":"1","sourceId":"$projectionSource","requestId":"attempt","state":"anonymous","account":null}"""), projectionSource, "attempt") }
        val quoted = JsonObject(mapOf("text" to JsonPrimitive("[]{}\\\"".repeat(1000)))).toString()
        assertEquals(1, SourceProjectionJsonCodec.decode(quoted).size)
    }
    @Test fun eachFailureCodeRemainsDistinctAndRetryAfterOnlyBelongsToRateLimit() {
        for (code in SourceFailureCodeV1.entries) {
            val root = projectionRoot("""{"kind":"error","sourceId":"$projectionSource","requestId":"attempt","code":"${code.wireValue}"}""")
            val failure = assertThrows(SourceProjectionException::class.java) { SourceProjectionJsonCodec.failure(root, projectionSource, "attempt") }
            assertEquals(code, failure.code)
            if (code != SourceFailureCodeV1.RATE_LIMITED) malformed { SourceProjectionJsonCodec.failure(JsonObject(root + ("retryAfterMs" to JsonPrimitive(1))), projectionSource, "attempt") }
        }
        malformed { SourceProjectionJsonCodec.failure(projectionRoot("""{"kind":"error","sourceId":"$projectionSource","requestId":"wrong","code":"malformed"}"""), projectionSource, "attempt") }
    }
    @Test fun authenticatedDisplayOnlyAccountIsLegalButAnonymousAccountObjectIsNot() {
        val root = projectionRoot("""{"schemaVersion":1,"sourceId":"$projectionSource","requestId":"attempt","state":"authenticated","account":{"id":null,"displayName":"Reader"}}""")
        assertEquals(Triple("authenticated", null, "Reader"), SourceProjectionJsonCodec.account(root, projectionSource, "attempt"))
        malformed { SourceProjectionJsonCodec.account(JsonObject(root + ("state" to JsonPrimitive("anonymous"))), projectionSource, "attempt") }
        malformed { SourceProjectionJsonCodec.account(JsonObject(root + ("account" to JsonNull)), projectionSource, "attempt") }
    }
    @Test fun historyKeepsUndatedChapterPrecisionAndRejectsForeignIdentityCursorAndOrigin() {
        val item = projectionRoot("""{"summary":${projectionSummary()},"chapter":{"chapterId":"chapter","title":"Chapter","canonicalUrl":"https://source.example/book/thread/chapter"},"precision":"chapter","remoteReadAt":null}""")
        val root = projectionRoot("""{"schemaVersion":1,"sourceId":"$projectionSource","requestId":"attempt","accountId":null,"items":[$item],"nextCursor":null,"complete":true}""")
        fun admit(value: JsonObject, cursor: String? = null) = SourceProjectionJsonCodec.history(value, projectionSource, "attempt", "stable-status-id", cursor, projectionOrigins)
        assertEquals("chapter", admit(root).items.single().chapter.chapterId)
        for ((key, value) in listOf("sourceId" to JsonPrimitive("org.other.source"), "requestId" to JsonPrimitive("other-attempt"),
            "accountId" to JsonPrimitive("other-account"), "complete" to JsonPrimitive(false), "nextCursor" to JsonPrimitive("unexpected"))) {
            malformed { admit(JsonObject(root + (key to value))) }
        }
        val continuation = JsonObject(root + mapOf("nextCursor" to JsonPrimitive("same-cursor"), "complete" to JsonPrimitive(false)))
        malformed { admit(continuation, "same-cursor") }
        for ((key, value) in listOf("precision" to JsonPrimitive("position"), "remoteReadAt" to JsonPrimitive("2026-10-12T00:00:00Z"))) {
            malformed { admit(JsonObject(root + ("items" to JsonArray(listOf(JsonObject(item + (key to value))))))) }
        }
        val foreignChapter = JsonObject(item.getValue("chapter").jsonObject + ("canonicalUrl" to JsonPrimitive("https://foreign.example/chapter")))
        malformed { admit(JsonObject(root + ("items" to JsonArray(listOf(JsonObject(item + ("chapter" to foreignChapter))))))) }
        malformed { admit(JsonObject(root + ("items" to JsonArray(listOf(item, item))))) }
        malformed { admit(JsonObject(root + ("items" to JsonArray(List(101) { item })))) }
    }

    @Test fun flatFavoritesNullIdsStayNullAndTerminalEvidenceIsMandatory() {
        val root = projectionRoot("""{"schemaVersion":1,"sourceId":"$projectionSource","requestId":"attempt","accountId":null,"topology":"flat","items":[{"summary":${projectionSummary()},"recordId":null,"metadataRevision":null}],"nextCursor":null,"complete":true}""")
        val accepted = SourceProjectionJsonCodec.favorites(root, projectionSource, "attempt", "stable-status-id", null, projectionOrigins)
        assertNull(accepted.accountId); assertNull(accepted.items.single().recordId)
        malformed { SourceProjectionJsonCodec.favorites(JsonObject(root + ("accountId" to JsonPrimitive("unproved"))), projectionSource, "attempt", null, null, projectionOrigins) }
        malformed { SourceProjectionJsonCodec.favorites(JsonObject(root + ("complete" to JsonPrimitive(false))), projectionSource, "attempt", null, null, projectionOrigins) }
        malformed { SourceProjectionJsonCodec.favorites(JsonObject(root + ("nextCursor" to JsonPrimitive("continuation"))), projectionSource, "attempt", null, null, projectionOrigins) }
        malformed { SourceProjectionJsonCodec.favorites(JsonObject(root + ("items" to JsonArray(listOf(root.getValue("items").jsonArray.first(), root.getValue("items").jsonArray.first())))), projectionSource, "attempt", null, null, projectionOrigins) }
    }
    @Test fun favoriteRevisionIsOpaqueBoundedTextAndTheLegacyNoticeObjectIsRejected() {
        fun favorites(revision: String) = SourceProjectionJsonCodec.favorites(projectionRoot("""{"schemaVersion":1,"sourceId":"$projectionSource","requestId":"attempt","accountId":null,"topology":"flat","items":[{"summary":${projectionSummary()},"recordId":null,$revision}],"nextCursor":null,"complete":true}"""),
            projectionSource, "attempt", null, null, projectionOrigins)
        assertEquals("\uD83D\uDE80".repeat(256), favorites("\"metadataRevision\":\"${"\uD83D\uDE80".repeat(256)}\"").items.single().metadataRevision)
        malformed { favorites("\"metadataRevision\":\"${"x".repeat(257)}\"") }
        malformed { favorites("\"metadataRevision\":\"\"") }
        malformed { favorites("\"metadataNotice\":{\"code\":\"source-metadata-changed\",\"revision\":\"r\"}") }
    }
    @Test fun operationDispatcherNeverAcceptsAnotherSuccessArm() {
        malformed { SourceProjectionJsonCodec.account(projectionForum(), projectionSource, "attempt") }
        malformed { SourceProjectionJsonCodec.favorites(projectionForum(), projectionSource, "attempt", null, null, projectionOrigins) }
        malformed { SourceProjectionJsonCodec.resolution(projectionForum(), request.copy(resolvedPhysicalPage = null)) }
        malformed { forum(projectionRoot("""{"schemaVersion":1,"sourceId":"$projectionSource","requestId":"attempt","threadId":"thread","pid":"pid-2","physicalPage":2}""")) }
    }
    @Test fun postResolutionBindsExactAttemptThreadPidAndRequiresUnresolvedPostInput() {
        val unresolved = request.copy(resolvedPhysicalPage = null)
        val root = projectionRoot("""{"schemaVersion":1,"sourceId":"$projectionSource","requestId":"attempt","threadId":"thread","pid":"pid-2","physicalPage":2}""")
        assertEquals(2, SourceProjectionJsonCodec.resolution(root, unresolved).physicalPage)
        for ((key, value) in listOf("threadId" to JsonPrimitive("wrong"), "pid" to JsonPrimitive("wrong"), "requestId" to JsonPrimitive("wrong"), "physicalPage" to JsonPrimitive(0), "physicalPage" to JsonPrimitive("2"))) {
            malformed { SourceProjectionJsonCodec.resolution(JsonObject(root + (key to value)), unresolved) }
        }
        malformed { SourceProjectionJsonCodec.resolution(root, request) }
        malformed { SourceProjectionJsonCodec.resolution(root, request.copy(target = SourceForumTargetV1.PhysicalPage(2), resolvedPhysicalPage = null)) }
    }
    @Test fun forumRejectsWrongPageMissingPidUnknownHostCatalogueAndFalseTerminal() {
        assertEquals(2, forum().physicalPage)
        malformed { forum(projectionForum(physicalPage = 1)) }
        malformed { forum(projectionForum(pid = "wrong")) }
        malformed { forum(JsonObject(projectionForum() + ("pageComplete" to JsonPrimitive(false)))) }
        val root = projectionForum(); val navigation = root.getValue("navigation").jsonObject
        malformed { forum(JsonObject(root + ("navigation" to JsonObject(navigation + ("ownerCatalogue" to JsonObject(emptyMap())))))) }
        malformed { forum(JsonObject(root + ("ownerId" to JsonNull))) }
    }
    @Test fun presentationCannotForgePostProvenanceOrCollideWithReaderBlocks() {
        val root = projectionForum()
        val presentation = projectionRoot("""{"postId":"pid-2","avatarUrl":null,"signature":[{"id":"paragraph","kind":"paragraph","text":"signature"}]}""")
        malformed { forum(JsonObject(root + ("postPresentation" to JsonArray(listOf(presentation))))) }
        val unseenPresentation = JsonObject(presentation + ("postId" to JsonPrimitive("unseen")))
        malformed { forum(JsonObject(root + ("postPresentation" to JsonArray(listOf(unseenPresentation))))) }
        val post = root.getValue("document").jsonObject.getValue("blocks").jsonArray.first().jsonObject
        val withoutAuthor = JsonObject(post - "authorId")
        val documentWithoutAuthor = JsonObject(root.getValue("document").jsonObject + ("blocks" to JsonArray(listOf(withoutAuthor))))
        malformed { forum(JsonObject(root + ("document" to documentWithoutAuthor))) }
    }

    private fun catalogue(root: JsonObject = projectionCataloguePage(), response: SourceNetworkResponse? = projectionCatalogueResponse(
        projectionCatalogueRow("101", metadata = ",\"number\":1"), projectionCatalogueRow("102", metadata = ",\"number\":99"),
        projectionCatalogueRow("103", metadata = ",\"number\":2"))) =
        SourceProjectionJsonCodec.forum(root, SourceForumRequestV1(projectionSource, "attempt", "86420", "86420",
            SourceForumTargetV1.PhysicalPage(root.getValue("physicalPage").jsonPrimitive.int)), projectionOrigins, limits, 2, response)

    private fun coveredPage(posts: List<JsonObject>, physical: Int = 1, end: Boolean = true): JsonObject = JsonObject(
        projectionCataloguePage(physicalPage = physical, posts = posts) + mapOf("candidates" to JsonArray(emptyList()),
            "catalogueSource" to JsonNull, "threadEnd" to JsonPrimitive(end),
            "nextPhysicalPage" to if (end) JsonNull else JsonPrimitive(physical + 1)))

    @Test fun v2SourceVisibleSevenOfEightNominalSlotsAdmitsButDroppingAnActualEighthRowRejects() {
        val posts = (1..7).map { projectionCataloguePost((100 + it).toString(), floor = it) }
        val rows = (1..7).map { projectionCatalogueRow((100 + it).toString(), metadata = ",\"number\":$it") }
        val page = coveredPage(posts)
        val response = projectionCatalogueResponse(*rows.toTypedArray(), replies = 7, physicalPage = null)
        assertEquals((101..107).map(Int::toString), catalogue(page, response).document.blocks.filterIsInstance<ReaderBlock.Post>().map { it.postId })
        assertTrue(catalogue(page, response).pageComplete)
        malformed { catalogue(page, projectionCatalogueResponse(*(rows + projectionCatalogueRow("108", metadata = ",\"number\":8")).toTypedArray(),
            replies = 7, physicalPage = null)) }
    }

    @Test fun v2SparseSourceFloorGapsAndSparseLastPhysicalWindowRemainComplete() {
        val firstFloors = listOf(1, 3, 4, 6, 8)
        val first = coveredPage(firstFloors.map { projectionCataloguePost((100 + it).toString(), floor = it) })
        val firstResponse = projectionCatalogueResponse(*firstFloors.map {
            projectionCatalogueRow((100 + it).toString(), metadata = ",\"number\":$it")
        }.toTypedArray(), replies = 7, physicalPage = null)
        assertEquals(5, catalogue(first, firstResponse).document.blocks.size)
        val last = coveredPage(listOf(projectionCataloguePost("121", floor = 21), projectionCataloguePost("123", floor = 23)), physical = 2)
        val rows = arrayOf(projectionCatalogueRow("121", metadata = ",\"number\":21"), projectionCatalogueRow("123", metadata = ",\"number\":23"))
        assertTrue(catalogue(last, projectionCatalogueResponse(*rows, replies = 22, physicalPage = null)).threadEnd)
        assertTrue(catalogue(last, projectionCatalogueResponse(*rows, replies = 22, physicalPage = 2)).pageComplete)
    }

    @Test fun v2NativeMembershipAuthorFloorAndSourceOrderAreIndependentOfCatalogueClaims() {
        val posts = (1..3).map { projectionCataloguePost((100 + it).toString(), floor = it) }
        val response = projectionCatalogueResponse(*(1..3).map {
            projectionCatalogueRow((100 + it).toString(), metadata = ",\"number\":$it")
        }.toTypedArray())
        assertEquals(3, catalogue(coveredPage(posts), response).document.blocks.size)
        for (changed in listOf(posts.dropLast(1), posts + projectionCataloguePost("999", floor = 4),
            listOf(posts[0], posts[2], posts[1]), listOf(posts[0], projectionCataloguePost("102", "8", 2), posts[2]),
            listOf(posts[0], projectionCataloguePost("102", floor = 9), posts[2]),
            listOf(posts[0], projectionCataloguePost("999", floor = 2), posts[2]))) {
            malformed { catalogue(coveredPage(changed), response) }
        }
        // A valid selected raw source never licenses dropping another canonical row.
        val claimed = projectionCataloguePage("first", "101", 0, 1, posts = posts.dropLast(1))
        malformed { catalogue(claimed, response) }
    }

    @Test fun v2ExactPinnedExclusionsRetainRawCatalogueProvenanceButNotPhysicalMembership() {
        val listed = catalogue()
        assertEquals(ForumCatalogueSource(ForumCatalogueSourceKind.LISTED_SECOND, "102", "7", 1, 99), listed.catalogueSource)
        assertEquals(listOf("101", "103"), listed.document.blocks.filterIsInstance<ReaderBlock.Post>().map { it.postId })
        val ordinary = (1..20).map { projectionCataloguePost((200 + it).toString(), floor = it) }
        val rows = (1..20).map { projectionCatalogueRow((200 + it).toString(), metadata = ",\"number\":$it") }.toMutableList()
        rows.add(1, projectionCatalogueRow("990")); rows.add(2, projectionCatalogueRow("991"))
        val page = projectionCataloguePage("listedSecond", "990", 1, null, posts = ordinary)
        val nonterminal = JsonObject(page + mapOf("threadEnd" to JsonPrimitive(false), "nextPhysicalPage" to JsonPrimitive(2)))
        val admitted = catalogue(nonterminal, projectionCatalogueResponse(*rows.toTypedArray(), replies = 46))
        assertEquals(20, admitted.document.blocks.size)
        assertEquals("990", admitted.catalogueSource!!.postId)
        malformed { catalogue(JsonObject(nonterminal + ("document" to JsonObject(nonterminal.getValue("document").jsonObject +
            ("blocks" to JsonArray(ordinary + projectionCataloguePost("990")))))), projectionCatalogueResponse(*rows.toTypedArray(), replies = 46)) }
        // Prefix copies cannot be inferred merely because deleting ordinary rows makes the list short.
        val ambiguousRows = rows.take(5).toTypedArray()
        malformed { catalogue(coveredPage(listOf(ordinary[0], projectionCataloguePost("990"), projectionCataloguePost("991"), ordinary[1], ordinary[2]), end = false),
            projectionCatalogueResponse(*ambiguousRows, replies = 46)) }
    }

    @Test fun v2PreservesFirstListedSecondAndUniqueDeclaredFloorTwoRolesWithoutCoverageExemptions() {
        val first = projectionCatalogueRow("101", metadata = ",\"number\":1")
        assertEquals(ForumCatalogueSourceKind.FIRST, catalogue(projectionCataloguePage("first", "101", 0, 1,
            posts = listOf(projectionCataloguePost("101", floor = 1))), projectionCatalogueResponse(first)).catalogueSource!!.kind)
        val floorPosts = listOf(projectionCataloguePost("101", floor = 1), projectionCataloguePost("102", "8"), projectionCataloguePost("104", floor = 2))
        val floorTwo = catalogue(projectionCataloguePage("declaredFloorTwo", "104", 2, 2, posts = floorPosts), projectionCatalogueResponse(
            first, projectionCatalogueRow("102", "8"), projectionCatalogueRow("104", metadata = ",\"floor\":2")))
        assertEquals(ForumCatalogueSourceKind.DECLARED_FLOOR_TWO, floorTwo.catalogueSource!!.kind)
        assertEquals("104", floorTwo.candidates.single().provenancePostId)
        assertTrue(floorTwo.document.blocks.filterIsInstance<ReaderBlock.Post>().any { it.postId == "104" })
        // Position binds physical floor, not declared catalogue floor.
        assertNull(catalogue(projectionCataloguePage(floor = null), projectionCatalogueResponse(first,
            projectionCatalogueRow("102", metadata = ",\"position\":99"), projectionCatalogueRow("103", metadata = ",\"number\":2"))).catalogueSource!!.floor)
        assertEquals(ForumCatalogueSourceKind.FIRST, catalogue(projectionCataloguePage("first", "101", 0, null,
            posts = listOf(projectionCataloguePost("101"))), projectionCatalogueResponse(projectionCatalogueRow("101"))).catalogueSource!!.kind)
    }

    @Test fun v2RejectsForgedSourceScalarsRolesOwnersIndexesAndAllCandidateProvenance() {
        val root = projectionCataloguePage(); val proof = root.getValue("catalogueSource").jsonObject
        for ((key, value) in listOf("kind" to JsonPrimitive("unknown"), "kind" to JsonPrimitive("first"),
            "kind" to JsonPrimitive("declaredFloorTwo"), "authorId" to JsonPrimitive("8"), "postId" to JsonPrimitive("999"),
            "listedIndex" to JsonPrimitive(0), "listedIndex" to JsonPrimitive(2000), "floor" to JsonPrimitive(98), "floor" to JsonNull)) {
            malformed { catalogue(JsonObject(root + ("catalogueSource" to JsonObject(proof + (key to value))))) }
        }
        val candidate = root.getValue("candidates").jsonArray.single().jsonObject
        malformed { catalogue(JsonObject(root + ("candidates" to JsonArray(listOf(JsonObject(candidate + ("provenancePostId" to JsonPrimitive("101")))))))) }
        malformed { catalogue(response = null) }
        for (response in listOf(projectionCatalogueResponse(projectionCatalogueRow("101"), projectionCatalogueRow("102", "8", ",\"number\":99")),
            projectionCatalogueResponse(projectionCatalogueRow("101", metadata = ",\"number\":3"), projectionCatalogueRow("102", metadata = ",\"number\":99")),
            projectionCatalogueResponse(projectionCatalogueRow("101", "8"), projectionCatalogueRow("102", metadata = ",\"number\":99")),
            projectionCatalogueResponse(projectionCatalogueRow("101"), projectionCatalogueRow("102", metadata = ",\"number\":2")))) {
            malformed { catalogue(response = response) }
        }
    }

    @Test fun v2RejectsDuplicateFloorTwoAndContradictoryOrInvalidRawAliasesAndBindings() {
        val first = projectionCatalogueRow("101", metadata = ",\"number\":1")
        val second = projectionCatalogueRow("102", metadata = ",\"number\":2")
        val floorRoot = projectionCataloguePage("declaredFloorTwo", "102", 1, 2,
            posts = listOf(projectionCataloguePost("101", floor = 1), projectionCataloguePost("102", floor = 2)))
        malformed { catalogue(floorRoot, projectionCatalogueResponse(first, second, projectionCatalogueRow("103", metadata = ",\"floor\":2"))) }
        // Other authors do not change catalogue-source uniqueness, even on an incomplete physical projection.
        val incomplete = JsonObject(floorRoot + mapOf("pageComplete" to JsonPrimitive(false), "threadEnd" to JsonPrimitive(false)))
        assertNotNull(catalogue(incomplete, projectionCatalogueResponse(first, second, projectionCatalogueRow("103", "8", ",\"floor\":2"))).catalogueSource)
        for (metadata in listOf(",\"number\":99,\"position\":98", ",\"number\":99,\"floor\":98", ",\"number\":0",
            ",\"number\":\"bad\"", ",\"number\":\" \"", ",\"number\":99,\"id\":\"999\"")) {
            malformed { catalogue(response = projectionCatalogueResponse(first, projectionCatalogueRow("102", metadata = metadata))) }
        }
        malformed { catalogue(response = projectionCatalogueResponse(first, first)) }
        val raw = requireNotNull(projectionCatalogueResponse(first, projectionCatalogueRow("102", metadata = ",\"number\":99")).text)
        for (changed in listOf(raw.replace("\"authorid\":\"7\"", "\"authorid\":\"8\""), raw.replace("86420", "999"),
            raw.replace("\"pid\":\"102\",\"tid\":\"86420\"", "\"pid\":\"102\",\"tid\":\"999\""),
            raw.replace("\"page\":\"1\"", "\"page\":\"2\""), raw.replace("\"Variables\":", "\"Variables\":{},\"Variables\":"))) {
            malformed { catalogue(response = projectionResponse("https://source.example/thread").copy(text = changed)) }
        }
        val tooMany = projectionCatalogueResponse(*Array(2001) { projectionCatalogueRow((it + 101).toString()) })
        mobileRejected(SourceFailureCodeV1.CAPPED) { catalogue(response = tooMany) }
        mobileRejected(SourceFailureCodeV1.CAPPED) { catalogue(response = projectionResponse("https://source.example/thread").copy(text = " ".repeat(4 * 1024 * 1024 + 1))) }
        mobileRejected(SourceFailureCodeV1.CAPPED) { catalogue(response = projectionResponse("https://source.example/thread").copy(text = "{\"unknown\":".repeat(17) + "0" + "}".repeat(17))) }
    }

    @Test fun v2RejectsUnknownTopologyOvercapacityPartialTransportAndFalseTerminalWithoutCatalogue() {
        val posts = listOf(projectionCataloguePost("101", floor = 1), projectionCataloguePost("102", floor = 2))
        val page = coveredPage(posts)
        val response = projectionCatalogueResponse(projectionCatalogueRow("101", metadata = ",\"number\":1"), projectionCatalogueRow("102", metadata = ",\"number\":2"))
        val raw = requireNotNull(response.text)
        for (changed in listOf(raw.replace(",\"ppp\":\"20\"", ""), raw.replace(",\"replies\":\"2\"", ""),
            raw.replace("\"replies\":\"2\"", "\"replies\":\"0\""), raw.replace("\"ppp\":\"20\"", "\"ppp\":\"1\""),
            raw.replace("\"page\":\"1\"", "\"page\":\"2\""), raw.replace("\"ppp\":\"20\"", "\"ppp\":\"20\",\"totalpage\":\"2\""),
            raw.dropLast(1))) malformed { catalogue(page, response.copy(text = changed)) }
        malformed { catalogue(page, response.copy(status = 206)) }
        malformed { catalogue(page, response.copy(bytes = byteArrayOf(1))) }
        malformed { catalogue(page, response.copy(cacheState = NetworkCacheState.FRESH)) }
        malformed { catalogue(page, null) }
        malformed { catalogue(JsonObject(page + mapOf("threadEnd" to JsonPrimitive(false), "nextPhysicalPage" to JsonPrimitive(2))), response) }
        val nonterminalResponse = response.copy(text = raw.replace("\"replies\":\"2\"", "\"replies\":\"20\""))
        malformed { catalogue(page, nonterminalResponse) }
    }

    @Test fun v2SparseAndOmittedPageWindowsCannotBorrowContradictoryOrUnknownFloors() {
        val posts = listOf(projectionCataloguePost("104", floor = 4), projectionCataloguePost("105"), projectionCataloguePost("109", floor = 9))
        val full = coveredPage(posts, physical = 2)
        val rows = arrayOf(projectionCatalogueRow("104", metadata = ",\"number\":4"), projectionCatalogueRow("105"), projectionCatalogueRow("109", metadata = ",\"number\":9"))
        // Preserve the existing exact-page/full-occupancy response, including genuine unknown floors.
        assertEquals(3, catalogue(full, projectionCatalogueResponse(*rows, perPage = 3, replies = 5, physicalPage = 2)).document.blocks.size)
        val fullWindow = coveredPage(posts.take(2) + projectionCataloguePost("109", floor = 6), physical = 2)
        val windowRows = rows.take(2) + projectionCatalogueRow("109", metadata = ",\"number\":6")
        assertTrue(catalogue(fullWindow, projectionCatalogueResponse(*windowRows.toTypedArray(), perPage = 3, replies = 5, physicalPage = null)).pageComplete)
        malformed { catalogue(full, projectionCatalogueResponse(*rows, perPage = 3, replies = 5, physicalPage = null)) }
        malformed { catalogue(coveredPage(posts.take(2), physical = 2), projectionCatalogueResponse(*rows.take(2).toTypedArray(),
            perPage = 3, replies = 5, physicalPage = null)) }
        malformed { catalogue(coveredPage(listOf(posts[0], posts[2]), physical = 2), projectionCatalogueResponse(rows[0], rows[2],
            perPage = 3, replies = 5, physicalPage = 2)) }
        val validSparse = coveredPage(posts.take(2), physical = 2)
        assertTrue(catalogue(validSparse, projectionCatalogueResponse(*rows.take(2).toTypedArray(), perPage = 3, replies = 5, physicalPage = 2)).pageComplete)
    }

    @Test fun v2NullEmptyAndVersionNegotiationNeverFallBackToLegacyProvenance() {
        val selected = projectionCataloguePage()
        val empty = JsonObject(selected + mapOf("candidates" to JsonArray(emptyList()), "catalogueSource" to JsonNull))
        assertNull(catalogue(empty).catalogueSource)
        val later = coveredPage(listOf(projectionCataloguePost("121", floor = 21)), physical = 2)
        assertNull(catalogue(later, projectionCatalogueResponse(projectionCatalogueRow("121", metadata = ",\"number\":21"), replies = 20, physicalPage = 2)).catalogueSource)
        malformed { catalogue(JsonObject(selected + ("catalogueSource" to JsonNull))) }
        malformed { catalogue(JsonObject(empty + ("catalogueSource" to selected.getValue("catalogueSource")))) }
        malformed { catalogue(JsonObject(selected - "catalogueSource")) }
        malformed { catalogue(JsonObject(selected + ("schemaVersion" to JsonPrimitive(1)))) }
        val legacy = JsonObject(selected - "catalogueSource" + ("schemaVersion" to JsonPrimitive(1)))
        val legacyRequest = SourceForumRequestV1(projectionSource, "attempt", "86420", "86420", SourceForumTargetV1.PhysicalPage(1))
        malformed { SourceProjectionJsonCodec.forum(legacy, legacyRequest, projectionOrigins, limits) }
        val own = projectionCataloguePage("first", "101", 0, 1)
        val legacyOwn = JsonObject(own - "catalogueSource" + ("schemaVersion" to JsonPrimitive(1)))
        assertNull(SourceProjectionJsonCodec.forum(legacyOwn, legacyRequest, projectionOrigins, limits).catalogueSource)
        malformed { SourceProjectionJsonCodec.forum(own, legacyRequest, projectionOrigins, limits) }
    }

    private fun mobileRule(module: String): SourcePolicyRequest {
        fun field(name: String, value: String) = SourcePolicyQueryField(name, SourcePolicyValue.Literal(value), SourcePolicyPresence.REQUIRED)
        val query = listOf(field("module", module), field("version", "1")) +
            (if (module == "profile") emptyList() else listOf(field("page", "1"))) + when (module) {
            "forumdisplay" -> listOf(field("fid", "49"))
            "viewthread" -> listOf(field("tid", "86420"))
            else -> emptyList()
        }
        return SourcePolicyRequest(SourcePolicyUri(projectionOrigins.single(),
            listOf("api", "mobile", "index.php").map { SourcePolicyValue.Literal(it) }, query, SourcePolicyQueryEncoding.UTF8),
            NetworkMethod.GET, null, emptyList(), DecodeMode.UTF8, null, emptyList(), "application/json", SourcePolicyPublicResponseView())
    }

    private fun mobileResponse(module: String, raw: String, status: Int = 200, media: String = "application/json") =
        projectionResponse("https://source.example/api/mobile/index.php?module=$module&version=1" +
            (if (module == "profile") "" else "&page=1") + when (module) {
            "forumdisplay" -> "&fid=49"
            "viewthread" -> "&tid=86420"
            else -> ""
        }).copy(text = raw, status = status, headers = mapOf("content-type" to "$media; charset=utf-8", "etag" to "public-etag"))

    private fun mobileView(module: String, raw: String, status: Int = 200, media: String = "application/json"): JsonObject =
        projectionRoot(requireNotNull(SourceProjectionJsonCodec.safeView(mobileRule(module), mobileResponse(module, raw, status, media)).text))

    private fun mobileRejected(code: SourceFailureCodeV1 = SourceFailureCodeV1.MALFORMED, action: () -> Unit) {
        val failure = assertThrows(SourceProjectionException::class.java) { action() }
        assertEquals(code, failure.code)
    }

    private fun privateMobileFields(value: JsonElement): JsonElement = when (value) {
        is JsonObject -> JsonObject(value.mapValues { privateMobileFields(it.value) } + mapOf(
            "auth" to JsonPrimitive("PRIVATE_SENTINEL"), "saltkey" to JsonPrimitive("PRIVATE_SENTINEL"),
            "formhash" to JsonPrimitive("PRIVATE_SENTINEL"), "attachlist" to JsonArray(listOf(JsonObject(mapOf("token" to JsonPrimitive("PRIVATE_SENTINEL"))))),
            "unknown" to JsonObject(mapOf("nested" to JsonPrimitive("PRIVATE_SENTINEL")))))
        is JsonArray -> JsonArray(value.map(::privateMobileFields))
        else -> value
    }

    @Test fun nativeMobileTreesPreserveIndependentAliasesAndExactPostHtmlWithoutPrivateFields() {
        val html = "<p>Public &amp; prose.</p><blockquote><a href='#pid9002'>Quote</a></blockquote><img file='/data/attachment/forum/page.png'><div class='signature'>Public signature</div>"
        val account = """"member_uid":"2468","member_username":null,"member_username_encode":"Encoded name","username":"Other name","member":{"uid":"9753","username":"Member name","member_username":null}"""
        val trees = mapOf(
            "forumdisplay" to projectionRoot("""{"Variables":{$account,"page":"1","tpp":20,"forum":{"fid":"49","name":"Board","threads":2},"threadtypes":{"types":{"7":"Original"}},"forum_threadlist":[{"tid":"86420","fid":"55","subject":null,"title":"First","author":"Author","authorid":"2468","typeid":"7","replies":1,"views":"42","lastpost":null,"displayorder":"1","digest":2},{"tid":"86421","subject":"Second","author":null,"authorid":null,"typeid":null,"replies":"0","views":0,"lastpost":"invalid-date","displayorder":0,"digest":"0"}]}}"""),
            "myfavthread" to projectionRoot("""{"Variables":{$account,"page":1,"count":"2","perpage":20,"list":[{"id":"86420","tid":"86421","uid":"2468","favid":"7001","favId":"7002","title":"First","subject":null,"author":"Author","authorid":"2468"},{"id":null,"tid":"86422","uid":2468,"favid":null,"favId":"7003","title":null,"subject":"Second","author":null,"authorid":null}]}}"""),
            "viewthread" to projectionRoot("""{"Variables":{"page":"1","ppp":2,"totalpage":"2","totalPage":3,"total_page":"4","maxpage":5,"thread":{"tid":"86420","authorid":2468,"subject":"Thread","author":"Owner","replies":"3","lastpost":null},"postlist":[{"pid":"9001","id":"9002","tid":"86420","authorid":"2468","message":${JsonPrimitive(html)},"number":null,"position":9,"floor":"7","author":null,"username":"Owner alias","dateline":"1791633600","avatar":null,"avatar_middle":"/avatar/middle.png","avatar_small":"/avatar/small.png","authoravatar":"/avatar/author.png"},{"pid":null,"id":"9003","authorid":9753,"message":"<p>Second physical post.</p>","number":"11","position":null,"floor":null,"author":"Reader","username":null,"dateline":null,"avatar":"/avatar/reader.png"}]}}"""),
        )
        for ((module, expected) in trees) {
            val response = mobileResponse(module, privateMobileFields(expected).toString())
            val projected = SourceProjectionJsonCodec.safeView(mobileRule(module), response)
            assertEquals(module, expected, projectionRoot(requireNotNull(projected.text)))
            assertFalse(requireNotNull(projected.text).contains("PRIVATE_SENTINEL"))
            assertEquals(response.status, projected.status); assertEquals(response.finalUrl, projected.finalUrl)
            assertEquals(response.headers, projected.headers); assertEquals(response.decodeUsed, projected.decodeUsed)
            assertEquals(response.cacheState, projected.cacheState); assertEquals(response.diagnosticId, projected.diagnosticId)
            assertNull(projected.bytes)
        }
        for (token in listOf("0", "-0.0", "1.0", "1e3", "100e-2", "9007199254740991", "-9007199254740991",
            "9007199254740991.0", "-9007199254740991.0", "90071992547409910e-1", "-90071992547409910e-1",
            "9.007199254740991e15", "-9.007199254740991e15")) {
            val raw = """{"Variables":{"page":$token}}"""
            for (module in trees.keys) {
                val projected = mobileView(module, raw)
                assertEquals(projectionRoot(raw), projected)
                assertFalse(projected.getValue("Variables").jsonObject.getValue("page").jsonPrimitive.isString)
            }
        }
        for (token in listOf("1.00000000000000001", "9007199254740991", "9007199254740992", "9.007199254740991e15")) {
            val raw = """{"Variables":{"page":"$token"}}"""
            for (module in trees.keys) {
                val projected = mobileView(module, raw)
                assertEquals(projectionRoot(raw), projected)
                assertTrue(projected.getValue("Variables").jsonObject.getValue("page").jsonPrimitive.isString)
            }
        }
    }

    @Test fun nativeProfileProjectsOnlyIndependentAccountAliasesOnBothConsumerBoundaries() {
        val expected = projectionRoot("""{"Variables":{"member_uid":"2468","member_username":null,"member_username_encode":"Encoded name","username":9753,"member":{"uid":"9753","username":"Member name","member_username":null}}}""")
        val selected = expected.getValue("Variables").jsonObject
        val raw = JsonObject(mapOf("Variables" to JsonObject(selected + mapOf(
            "space" to projectionRoot("""{"uid":"2468","email":"PRIVATE_PROFILE","nested":{"auth":"PRIVATE_AUTH"}}"""),
            "extcredits" to JsonArray(listOf(JsonPrimitive("PRIVATE_CREDITS"))),
            "forum" to JsonPrimitive(false), "list" to JsonPrimitive("PRIVATE_LIST"),
            "page" to JsonPrimitive(true), "postlist" to JsonNull,
        )))).let(::privateMobileFields).toString()
        val response = mobileResponse("profile", raw)
        val projected = SourceProjectionJsonCodec.safeView(mobileRule("profile"), response)
        for (body in listOf(requireNotNull(projected.text), SourceProjectionJsonCodec.safeCapturedBody(mobileRule("profile"), raw))) {
            assertEquals(expected, projectionRoot(body))
            assertFalse(body.contains("PRIVATE_"))
        }
        assertEquals(response.copy(text = expected.toString()), projected)
        for (rawBody in listOf("""{"Variables":{}}""", """{"Variables":{"member_uid":0,"member_username":""}}""")) {
            assertEquals(projectionRoot(rawBody), mobileView("profile", rawBody))
        }
    }

    @Test fun nativeProfileRejectsWrongSelectedTypesAndNonexactQueryBeforePublication() {
        for (raw in listOf(
            """{"Variables":{"member_uid":true}}""", """{"Variables":{"member_uid":9007199254740992}}""",
            """{"Variables":{"member_username":{}}}""", """{"Variables":{"member_username_encode":[]}}""",
            """{"Variables":{"username":1.5}}""", """{"Variables":{"member":null}}""",
            """{"Variables":{"member":{"uid":false}}}""", """{"Variables":{"member":{"username":{}}}}""",
            """{"Variables":{"member":{"member_username":[]}}}""",
        )) {
            mobileRejected { mobileView("profile", raw) }
            mobileRejected { SourceProjectionJsonCodec.safeCapturedBody(mobileRule("profile"), raw) }
        }
        val rule = mobileRule("profile")
        val query = rule.destination.query
        val binding = SourcePolicyValue.Binding(SourcePolicyBindingName.ACCOUNT_ID, SourcePolicyBindingType.ID)
        fun field(name: String, value: SourcePolicyValue, presence: SourcePolicyPresence = SourcePolicyPresence.REQUIRED) =
            SourcePolicyQueryField(name, value, presence)
        fun request(fields: List<SourcePolicyQueryField>, encoding: SourcePolicyQueryEncoding = SourcePolicyQueryEncoding.UTF8) =
            SourcePolicyRequest(SourcePolicyUri(rule.destination.origin, rule.destination.path, fields, encoding),
                rule.method, rule.body, rule.headers, rule.decode, rule.referrer, rule.redirects, rule.accept, rule.publicResponseView)
        val queries = listOf(query.reversed(), query + field("page", SourcePolicyValue.Literal("1")), query.dropLast(1),
            listOf(field("module", binding), query[1]), listOf(query[0], field("version", SourcePolicyValue.Literal("4"))),
            listOf(field("module", query[0].value, SourcePolicyPresence.WHEN_PRESENT), query[1]),
            listOf(query[0], field("version", binding)))
        for (fields in queries) {
            val invalid = request(fields)
            mobileRejected { SourceProjectionJsonCodec.safeView(invalid, mobileResponse("profile", """{"Variables":{}}""")) }
            mobileRejected { SourceProjectionJsonCodec.safeCapturedBody(invalid, """{"Variables":{}}""") }
        }
        mobileRejected { SourceProjectionJsonCodec.safeView(request(query, SourcePolicyQueryEncoding.GB18030),
            mobileResponse("profile", """{"Variables":{}}""")) }
        mobileRejected { SourceProjectionJsonCodec.safeView(rule, mobileResponse("profile", """{"Variables":{}}""").copy(text = null, bytes = byteArrayOf(1))) }
        mobileRejected { SourceProjectionJsonCodec.safeView(rule, mobileResponse("profile", """{"Variables":{}}""").copy(cacheState = NetworkCacheState.FRESH)) }
    }

    @Test fun profileValidatesDiscardedSubtreesBeforeCanonicalFailureAndHttpFallback() {
        val message = """"Message":{"messageval":"not_loggedin","messagestr":"PRIVATE_MESSAGE"}"""
        val expected = projectionRoot("""{"Message":{"messageval":"login-required","messagestr":""}}""")
        val valid = "{$message,\"Variables\":{\"member_uid\":true,\"space\":{\"email\":\"PRIVATE_EMAIL\"}}}"
        assertEquals(expected, mobileView("profile", valid, 503))
        assertEquals(expected, projectionRoot(SourceProjectionJsonCodec.safeCapturedBody(mobileRule("profile"), valid)))
        for (raw in listOf(
            "{$message,\"Variables\":{\"space\":{\"secret\":1,\"secret\":2}}}",
            "{$message,\"Variables\":{\"extcredits\":[\"\\ud800\"]}}",
            "{$message,\"unknown\":\"\uD800\"}", "{$message} trailing",
        )) {
            mobileRejected { mobileView("profile", raw, 503) }
            mobileRejected { SourceProjectionJsonCodec.safeCapturedBody(mobileRule("profile"), raw) }
        }
        val depth16 = "{$message,\"space\":" + "[".repeat(15) + "0" + "]".repeat(15) + "}"
        assertEquals(expected, mobileView("profile", depth16))
        val tooDeep = "{$message,\"space\":" + "[".repeat(16) + "0" + "]".repeat(16) + "}"
        mobileRejected(SourceFailureCodeV1.CAPPED) { mobileView("profile", tooDeep, 503) }
        for ((status, code) in listOf(401 to "login-required", 403 to "access-denied", 405 to "method-rejected", 429 to "rate-limited", 503 to "server-unavailable")) {
            assertEquals(projectionRoot("""{"Message":{"messageval":"$code","messagestr":""}}"""),
                mobileView("profile", """{"Variables":{"auth":"PRIVATE_AUTH"}}""", status))
        }
        assertEquals(expected, mobileView("profile", "<html><body><form id='loginform'>PRIVATE_LOGIN</form></body></html>", 503, "text/html"))
        mobileRejected { mobileView("profile", """{"Message":{"messageval":"unknown","messagestr":"PRIVATE_MESSAGE"}}""", 503) }
    }

    @Test fun nativeThreadAttachmentMapPreservesOnlyConsumedPublicMetadata() {
        val attachment = projectionRoot("""{"aid":"8101","tid":86420,"pid":"9001","isimage":"1","readperm":0,"price":"0","width":800,"height":null,"url":"data/attachment/forum/","attachment":"synthetic/image.png"}""")
        val publicAttachment = JsonObject(mapOf("key" to JsonPrimitive("8101")) + attachment)
        val expected = projectionRoot("""{"Variables":{"postlist":[{"pid":"9001","attachments":[$publicAttachment]}]}}""")
        val privateAttachment = JsonObject(attachment + listOf("key", "uid", "filename", "description", "imgalt", "remote", "payed", "aidencode", "downloads", "auth", "formhash")
            .associateWith { JsonPrimitive("PRIVATE_SENTINEL") })
        val raw = """{"Variables":{"attachments":{"8101":{"aidencode":"PRIVATE_SENTINEL"}},"postlist":[{"pid":"9001","attachments":{"8101":$privateAttachment,"token":{"aidencode":"PRIVATE_SENTINEL"},"0":{"url":"PRIVATE_SENTINEL"}}}]}}"""
        assertEquals(expected, mobileView("viewthread", raw))
        assertEquals(expected, projectionRoot(SourceProjectionJsonCodec.safeCapturedBody(mobileRule("viewthread"), raw)))
        assertEquals(expected, mobileView("viewthread", privateMobileFields(projectionRoot(raw)).toString()))
        for (empty in listOf("null", "[]", "{}")) {
            val body = """{"Variables":{"postlist":[{"attachments":$empty}]}}"""
            assertEquals(projectionRoot("""{"Variables":{"postlist":[{"attachments":[]}]}}"""), mobileView("viewthread", body))
        }
        for (module in listOf("forumdisplay", "myfavthread")) {
            assertEquals(projectionRoot("""{"Variables":{}}"""), mobileView(module, raw))
        }
    }

    @Test fun nativeThreadAttachmentMapPreservesRawMemberOrderAcrossIntegerKeyRanges() {
        val raw = """{"Variables":{"postlist":[{"attachments":{"8102":{"aid":"8102"},"8101":{"aid":"8101"},"token":{"aidencode":"PRIVATE_SENTINEL"},"4294967295":{"aid":"4294967295"},"3":{"aid":"3"},"9007199254740991":{"aid":"9007199254740991"},"1":{"aid":"1"}}}]}}"""
        val expectedKeys = listOf("8102", "8101", "4294967295", "3", "9007199254740991", "1")
        for (projected in listOf(mobileView("viewthread", raw), projectionRoot(SourceProjectionJsonCodec.safeCapturedBody(mobileRule("viewthread"), raw)))) {
            val entries = projected.getValue("Variables").jsonObject.getValue("postlist").jsonArray.single().jsonObject.getValue("attachments").jsonArray
            assertEquals(expectedKeys, entries.map { it.jsonObject.getValue("key").jsonPrimitive.content })
            assertEquals(expectedKeys, entries.map { it.jsonObject.getValue("aid").jsonPrimitive.content })
            assertTrue(entries.all { it.jsonObject.keys == setOf("key", "aid") })
            assertFalse(projected.toString().contains("PRIVATE_SENTINEL"))
        }
    }

    @Test fun nativeThreadAttachmentMapRejectsSelectedTypeConfusionWithoutForwardingPrivateTrees() {
        for (shape in listOf("true", "1", "\"unexpected\"", "[{}]", "{\"8101\":null}", "{\"8101\":[]}")) {
            mobileRejected { mobileView("viewthread", """{"Variables":{"postlist":[{"attachments":$shape}]}}""") }
        }
        for (field in listOf("aid", "tid", "pid", "isimage", "readperm", "price", "width", "height")) {
            for (token in listOf("{}", "[]", "true", "false", "1.5", "9007199254740992")) {
                mobileRejected { mobileView("viewthread", """{"Variables":{"postlist":[{"attachments":{"8101":{"$field":$token}}}]}}""") }
            }
        }
        for (field in listOf("url", "attachment")) {
            for (token in listOf("{}", "[]", "true", "1")) {
                mobileRejected { mobileView("viewthread", """{"Variables":{"postlist":[{"attachments":{"8101":{"$field":$token}}}]}}""") }
            }
        }
    }

    @Test fun nativeFavoriteListedTimestampsPreserveScalarNullAndAbsenceWithoutPrivateFields() {
        for (field in listOf("lastpost", "dateline")) {
            for (token in listOf("null", "\"\"", "\"1761600000\"", "\"99999999999999999999\"", "1761600000",
                "9007199254740991", "90071992547409910e-1")) {
                val expected = projectionRoot("""{"Variables":{"list":[{"id":"86420","$field":$token}]}}""")
                val raw = privateMobileFields(expected).toString()
                assertEquals("$field=$token", expected, mobileView("myfavthread", raw))
                assertEquals(expected, projectionRoot(SourceProjectionJsonCodec.safeCapturedBody(mobileRule("myfavthread"), raw)))
            }
        }
        val expected = projectionRoot("""{"Variables":{"list":[{"id":"86420","lastpost":"1761600060","dateline":1761500000},{"id":"86421","lastpost":null,"dateline":null},{"id":"86422"}]}}""")
        assertEquals(expected, mobileView("myfavthread", privateMobileFields(expected).toString()))
    }

    @Test fun nativeFavoriteListedTimestampsRejectContainersBooleansAndUnsafeNumbers() {
        for (field in listOf("lastpost", "dateline")) {
            for (token in listOf("{}", "[]", "true", "false", "1.5", "1.00000000000000001",
                "9007199254740992", "9007199254740991.0000000001")) {
                val raw = """{"Variables":{"list":[{"id":"86420","$field":$token}]}}"""
                mobileRejected { mobileView("myfavthread", raw) }
                mobileRejected { SourceProjectionJsonCodec.safeCapturedBody(mobileRule("myfavthread"), raw) }
            }
        }
    }

    @Test fun selectedMobileFieldsWithWrongTypesAreRejectedRatherThanSilentlyDropped() {
        val cases = listOf(
            "forumdisplay" to """{"Variables":{"member_uid":{"auth":"secret"}}}""",
            "forumdisplay" to """{"Variables":{"member":null}}""",
            "forumdisplay" to """{"Variables":{"forum":{"fid":true}}}""",
            "forumdisplay" to """{"Variables":{"threadtypes":{"types":{"7":9}}}}""",
            "forumdisplay" to """{"Variables":{"forum_threadlist":{}}}""",
            "myfavthread" to """{"Variables":{"list":[{"title":7}]}}""",
            "myfavthread" to """{"Variables":{"list":[null]}}""",
            "viewthread" to """{"Variables":{"thread":{"tid":null}}}""",
            "viewthread" to """{"Variables":{"postlist":[{"message":null}]}}""",
            "viewthread" to """{"Variables":{"postlist":[{"avatar_middle":7}]}}""",
        )
        for ((module, raw) in cases) mobileRejected { mobileView(module, raw) }
        for (token in listOf("1.00000000000000001", "-1.00000000000000001", "9007199254740990.5", "-9007199254740990.5",
            "9007199254740991.0000000001", "-9007199254740991.0000000001", "9007199254740992", "-9007199254740992", "1e-400")) {
            for (module in listOf("forumdisplay", "myfavthread", "viewthread"))
                mobileRejected { mobileView(module, """{"Variables":{"page":$token}}""") }
        }
    }

    @Test fun wholeRawJsonIsValidatedBeforeRecognizableMessageOrHttpStatus() {
        val message = """"Message":{"messageval":"seccode_error","messagestr":"PRIVATE_SENTINEL"}"""
        for (raw in listOf(
            """{$message,"auth":"one","auth":"two"}""",
            """{$message,"Variables":{"member":{"saltkey":1,"saltkey":2}}}""",
            """{$message} trailing""",
            """{$message,"unknown":"\ud800"}""",
            "{$message,\"unknown\":\"\uD800\"}",
        )) mobileRejected { mobileView("forumdisplay", raw, status = 503) }
        mobileRejected { mobileView("forumdisplay", """{"Message":{"messageval":true}}""") }
        mobileRejected { mobileView("forumdisplay", """{"Message":{"messageval":"unrecognized","messagestr":"PRIVATE_SENTINEL"}}""") }
        for (raw in listOf(
            """{"Message":{"messageval":"verification-required","token":"PRIVATE_SENTINEL"}}""",
            """{"Message":{"messageval":"seccode_error"}}""",
            """{"Message":{"messagestr":"请先登录","token":"PRIVATE_SENTINEL"}}""",
            """{"Message":{}}""",
            """{"Message":{"messageval":"login-required","messagestr":true}}""",
            """{"Message":{"messageval":"login-required","messagestr":{}}}""",
            """{"Message":{"messageval":1.00000000000000001,"messagestr":"请先登录"}}""",
            """{"Message":{"messageval":"login-required","messagestr":9007199254740990.5}}""",
            """{"Message":{"messageval":null,"messagestr":null}}""",
        )) for (status in listOf(200, 503)) mobileRejected { mobileView("forumdisplay", raw, status) }
    }

    @Test fun originalPrivateJsonPaddingAndDepthCannotEvadeMobileInputCaps() {
        val message = """"Message":{"messageval":"verification-required","messagestr":""}"""
        val expected = projectionRoot("""{$message}""")
        val atDepth16 = "{$message,\"unknown\":" + "[".repeat(15) + "0" + "]".repeat(15) + "}"
        assertEquals(expected, mobileView("forumdisplay", atDepth16))
        val atDepth17 = "{$message,\"unknown\":" + "[".repeat(16) + "0" + "]".repeat(16) + "}"
        mobileRejected(SourceFailureCodeV1.CAPPED) { mobileView("forumdisplay", atDepth17) }
        for ((module, maximum) in listOf("forumdisplay" to 256 * 1024, "myfavthread" to 256 * 1024, "profile" to 256 * 1024, "viewthread" to 4 * 1024 * 1024)) {
            val prefix = "{$message,\"unknown\":\""
            val suffix = "\"}"
            val raw = prefix + "x".repeat(maximum - prefix.length - suffix.length) + suffix
            assertEquals(expected, mobileView(module, raw))
            mobileRejected(SourceFailureCodeV1.CAPPED) { mobileView(module, raw + " ") }
        }
    }

    @Test fun nativeMobileMessagesEmitOnlyCanonicalTypedFailureOutcomes() {
        val cases = listOf(
            "not_loggedin" to SourceFailureCodeV1.LOGIN_REQUIRED,
            "session_expired" to SourceFailureCodeV1.SESSION_EXPIRED,
            "seccode_error" to SourceFailureCodeV1.VERIFICATION_REQUIRED,
            "rate_limited" to SourceFailureCodeV1.RATE_LIMITED,
            "method_rejected" to SourceFailureCodeV1.METHOD_REJECTED,
            "maintenance" to SourceFailureCodeV1.MAINTENANCE,
            "nopermission" to SourceFailureCodeV1.ACCESS_DENIED,
            "server_error" to SourceFailureCodeV1.SERVER_UNAVAILABLE,
            "cursor-expired" to SourceFailureCodeV1.CURSOR_EXPIRED,
            "unsupported" to SourceFailureCodeV1.UNSUPPORTED,
        )
        for ((sourceCode, code) in cases) {
            val expected = projectionRoot("""{"Message":{"messageval":"${code.wireValue}","messagestr":""}}""")
            for (inputCode in listOf(sourceCode, code.wireValue)) {
                val raw = """{"Message":{"messageval":"$inputCode","messagestr":"PRIVATE_SENTINEL","token":"PRIVATE_SENTINEL"},"Variables":{"auth":"PRIVATE_SENTINEL"}}"""
                assertEquals(expected, mobileView("myfavthread", raw))
            }
        }
        assertEquals(projectionRoot("""{"Message":{"messageval":"login-required","messagestr":""}}"""),
            mobileView("forumdisplay", """{"Message":{"messageval":"unknown","messagestr":"请先登录"}}"""))
        for (raw in listOf(
            """{"Message":{"messageval":"login-required","messagestr":"seccode PRIVATE_SENTINEL","token":"PRIVATE_SENTINEL"},"Variables":{"auth":"PRIVATE_SENTINEL"}}""",
            """{"Message":{"messageval":"login-required","messagestr":null}}""",
            """{"Message":{"messageval":null,"messagestr":"请先登录 PRIVATE_SENTINEL"}}""",
            """{"Message":{"messageval":90071992547409910e-1,"messagestr":"请先登录"}}""",
            """{"Message":{"messageval":"login-required","messagestr":-9007199254740991.0}}""",
        )) assertEquals(projectionRoot("""{"Message":{"messageval":"login-required","messagestr":""}}"""),
            mobileView("forumdisplay", raw, status = 403))
    }

    @Test fun customMissingBoardRequiresExactCodeAndWholeMessageAndStripsRawEvidence() {
        val expected = projectionRoot("""{"Message":{"messageval":"unsupported","messagestr":""}}""")
        fun response(description: String, code: String = "custom") =
            """{"Message":{"messageval":"$code","messagestr":${JsonPrimitive(description)},"token":"PRIVATE_SENTINEL"},"Variables":null}"""
        assertEquals(expected, mobileView("forumdisplay", response("Example:查无此区")))
        for (description in listOf("arbitrary", ":查无此区", "Example1:查无此区", " Example:查无此区",
            "Example:查无此区 extra", "Example:查无此区\n")) {
            mobileRejected { mobileView("forumdisplay", response(description)) }
        }
        mobileRejected { mobileView("forumdisplay", response("Example:查无此区", "unknown")) }
        for ((description, code) in listOf("login" to SourceFailureCodeV1.LOGIN_REQUIRED,
            "captcha" to SourceFailureCodeV1.VERIFICATION_REQUIRED, "Example:查无此区 login" to SourceFailureCodeV1.LOGIN_REQUIRED)) {
            assertEquals(projectionRoot("""{"Message":{"messageval":"${code.wireValue}","messagestr":""}}"""),
                mobileView("forumdisplay", response(description)))
        }
    }

    private fun noxShell(flag: String = "window.__noxImd=1;", body: String = "", nox: Boolean = true, gangplank: Boolean = true): String =
        "<html><head><script>$flag</script>" +
            (if (nox) "<script src='/static/wb/2.1/nox_20260413.js'></script>" else "") +
            (if (gangplank) "<script src='/static/wb/2.0/gangplank_20251103.js'></script>" else "") +
            "</head><body>$body</body></html>"

    @Test fun noxRecognitionRequiresLiteralIntegerOneAndTheCompleteEmptyShellConjunction() {
        val expected = projectionRoot("""{"Message":{"messageval":"verification-required","messagestr":""}}""")
        for (flag in listOf("window.__noxImd=1;", "window.__noxImd = 1 \n"))
            assertEquals(expected, mobileView("viewthread", noxShell(flag, "&nbsp;&#32;"), media = "text/html"))
        for (raw in listOf(
            noxShell("window.__noxImd=1.9;"), noxShell("window.__noxImd=1e9;"), noxShell("window.__noxImd=1+expression;"),
            noxShell("window.__noxImd=0;"), noxShell(body = "<p>Ordinary content</p>"),
            noxShell(nox = false), noxShell(gangplank = false),
            noxShell().removeSuffix("</html>"), noxShell().replace("</body>", ""),
        )) mobileRejected { mobileView("viewthread", raw, media = "text/html") }
        mobileRejected { mobileView("viewthread", noxShell(), media = "application/octet-stream") }
    }

    @Test fun nativeFailureEvidencePrecedesHttpFallbackWithoutExposingItsBody() {
        for ((status, code) in listOf(401 to "login-required", 403 to "access-denied", 405 to "method-rejected", 429 to "rate-limited", 503 to "server-unavailable")) {
            assertEquals(projectionRoot("""{"Message":{"messageval":"$code","messagestr":""}}"""),
                mobileView("forumdisplay", """{"Variables":{"auth":"PRIVATE_SENTINEL"}}""", status))
        }
        assertEquals(projectionRoot("""{"Message":{"messageval":"verification-required","messagestr":""}}"""),
            mobileView("forumdisplay", """{"Message":{"messageval":"seccode_error","messagestr":"PRIVATE_SENTINEL"}}""", status = 403))
        val login = "<html><body><form id='loginform'>请先登录</form></body></html>"
        assertEquals(projectionRoot("""{"Message":{"messageval":"login-required","messagestr":""}}"""),
            mobileView("myfavthread", login, status = 503, media = "text/html"))
        assertEquals(projectionRoot("""{"Message":{"messageval":"access-denied","messagestr":""}}"""),
            mobileView("myfavthread", "<html><body>Denied HTTP observation</body></html>", status = 403, media = "text/html"))
        mobileRejected { mobileView("myfavthread", login.removeSuffix("</html>"), status = 401, media = "text/html") }
        mobileRejected { mobileView("myfavthread", "<html><body>Unrecognized body</body></html>", media = "text/html") }
        mobileRejected { mobileView("myfavthread", """{"Variables":{}}""", status = 404) }
    }
}
