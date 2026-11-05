/*
 * SPDX-FileCopyrightText: 2026 Tsuyomi Contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package org.tsuyomi.source.extensionmanager

import java.io.File
import kotlinx.serialization.json.*
import org.tsuyomi.shared.sourcecontract.*

internal const val projectionSource = "org.tsuyomi.fixture"
internal val projectionOrigins = setOf(HttpsOrigin("https://source.example"))
internal fun projectionRoot(raw: String): JsonObject = SourceProjectionJsonCodec.decode(raw, physicalPage = true)
internal fun projectionPolicy(name: String? = null): JsonObject {
    val file = generateSequence(File(System.getProperty("user.dir"))) { it.parentFile }
        .map { File(it, "tsuyomi-protocol/fixtures/source/policy-cases.json") }.first { it.isFile }
    val cases = Json.parseToJsonElement(file.readText()).jsonObject.getValue("cases").jsonArray
    return (if (name == null) cases.first() else cases.single { it.jsonObject["name"] == JsonPrimitive(name) }).jsonObject.getValue("value").jsonObject
}
internal fun projectionPackage(policy: JsonObject = projectionPolicy()): VerifiedHxpPackage {
    val fixture = signedFixture(sourceId = projectionSource, networkOrigin = "https://source.example", hostApiMinInclusive = "1.4.0",
        home = JsonObject(mapOf("enabled" to JsonPrimitive(true))), indexedAssets = mapOf(SourcePolicyV1.ASSET_PATH to policy.toString().encodeToByteArray()))
    return HxpArchiveVerifier(InMemoryPublisherKeyStore(listOf(fixture.publisher)), SemanticVersion.parse("1.4.0")).verify(fixture.bytes)
}
/** A derived .example contract policy, never a real-site declaration or payload. */
internal fun projectionJsonFavoritePolicy(): JsonObject {
    val base = projectionPolicy()
    val favorites = base.getValue("favorites").jsonObject
    fun literal(value: String) = JsonObject(mapOf("kind" to JsonPrimitive("literal"), "value" to JsonPrimitive(value)))
    fun query(name: String, value: JsonObject) = JsonObject(mapOf("name" to JsonPrimitive(name), "value" to value, "presence" to JsonPrimitive("required")))
    val root = JsonObject(mapOf("origin" to JsonPrimitive("https://source.example"), "path" to JsonArray(emptyList()),
        "query" to JsonArray(emptyList()), "queryEncoding" to JsonPrimitive("utf-8")))
    val read = JsonObject(favorites.getValue("read").jsonObject + mapOf(
        "path" to JsonArray(listOf("api", "mobile", "index.php").map(::literal)),
        "query" to JsonArray(listOf(query("module", literal("myfavthread")), query("version", literal("1")),
            query("page", JsonObject(mapOf("kind" to JsonPrimitive("binding"), "name" to JsonPrimitive("page"), "type" to JsonPrimitive("positiveInteger")))))),
        "referrer" to root, "accept" to JsonPrimitive("application/json"),
        "publicResponseView" to JsonObject(mapOf("version" to JsonPrimitive(1), "profile" to JsonPrimitive("discuz-mobile"))),
    ))
    val firstPage = JsonObject(read + ("query" to JsonArray(read.getValue("query").jsonArray.map { field ->
        if (field.jsonObject["name"] == JsonPrimitive("page")) JsonObject(field.jsonObject + ("value" to literal("1"))) else field
    })))
    fun jsonPath(name: String) = JsonObject(mapOf("kind" to JsonPrimitive("jsonStringField"), "path" to JsonArray(listOf("Variables", name).map(::JsonPrimitive))))
    val response = favorites.getValue("add").jsonObject.getValue("preflight").jsonObject.getValue("response").jsonObject
    val slot = JsonObject(response.getValue("slots").jsonArray.single().jsonObject + ("extract" to jsonPath("formhash")))
    val account = response.getValue("identityAssertions").jsonArray.single { it.jsonObject["binding"] == JsonPrimitive("accountId") }.jsonObject
    val preflight = JsonObject(mapOf("nonMutating" to JsonPrimitive(true), "request" to JsonObject(firstPage - setOf("accept", "publicResponseView")),
        "response" to JsonObject(response + mapOf("maxFields" to JsonPrimitive(2), "slots" to JsonArray(listOf(slot)),
            "identityAssertions" to JsonArray(listOf(JsonObject(account + ("extract" to jsonPath("member_uid")))))))))
    val sequences = listOf("add", "remove").associateWith { action ->
        val sequence = favorites.getValue(action).jsonObject
        val mutation = sequence.getValue("mutate").jsonObject
        val body = mutation.getValue("body").jsonObject
        val secret = body.getValue("fields").jsonArray.single { it.jsonObject.getValue("value").jsonObject["kind"] == JsonPrimitive("secret") }
        val fields = if (action == "add") listOf(secret) else listOf(secret,
            JsonObject(mapOf("name" to JsonPrimitive("delfavorite"), "value" to literal("true"))),
            JsonObject(mapOf("name" to JsonPrimitive("favorite[]"), "value" to JsonObject(mapOf("kind" to JsonPrimitive("binding"), "name" to JsonPrimitive("recordId"), "type" to JsonPrimitive("id"))))))
        JsonObject(sequence + mapOf("stateRead" to read, "verifyRead" to read, "preflight" to preflight,
            "mutate" to JsonObject(mutation + ("body" to JsonObject(body + ("fields" to JsonArray(fields)))))))
    }
    return JsonObject(base + mapOf("account" to JsonObject(mapOf("version" to JsonPrimitive(1), "read" to firstPage)),
        "favorites" to JsonObject(favorites + sequences + mapOf("read" to read, "nativeRouting" to JsonObject(mapOf("version" to JsonPrimitive(1)))))))
}
internal fun projectionSummary(book: String = "thread") = """{"sourceId":"$projectionSource","remoteBookId":"$book","title":"Novel","author":null,"coverUrl":null,"canonicalUrl":"https://source.example/book/$book"}"""
internal fun projectionForum(requestId: String = "attempt", physicalPage: Int = 2, pid: String = "pid-2"): JsonObject = projectionRoot("""{
 "schemaVersion":1,"sourceId":"$projectionSource","requestId":"$requestId","remoteBookId":"thread","threadId":"thread","physicalPage":$physicalPage,"ownerId":"owner",
 "pageComplete":true,"nextPhysicalPage":null,"threadEnd":true,
 "document":{"version":2,"kind":"threadPage","identity":{"sourceId":"$projectionSource","remoteBookId":"thread","contentId":"page-$physicalPage"},"title":"Thread","revision":"revision","contentDigest":"${"a".repeat(64)}","anchors":[],
 "blocks":[{"id":"post-block","kind":"post","postId":"$pid","authorId":"owner","blocks":[{"id":"paragraph","kind":"paragraph","text":"Content"}]}]},
 "navigation":{"kind":"forumThreadNavigation","identity":{"sourceId":"$projectionSource","remoteBookId":"thread","threadId":"thread"},"revision":"revision","catalogueEntries":[{"entryId":"page","label":"Page","contentId":"page-$physicalPage","physicalPage":$physicalPage,"order":0,"selectionRole":"canonical"}]},
 "postPresentation":[],"candidates":[],"candidatesComplete":true,"coverEvidence":{"state":"unresolved"}}
""")
internal fun projectionResponse(url: String) = SourceNetworkResponse(200, url, emptyMap(), "synthetic fixture", null, DecodeMode.UTF8, NetworkCacheState.BYPASSED, "fixture-id")

/** Raw catalogue provenance is independent of physical coverage; exclusions still need exact pin proof. */
internal fun projectionCataloguePage(kind: String = "listedSecond", pid: String = "102", index: Int = 1,
    floor: Int? = 99, requestId: String = "attempt", physicalPage: Int = 1,
    posts: List<JsonObject> = listOf(projectionCataloguePost("101", floor = 1), projectionCataloguePost("103", floor = 2))): JsonObject = projectionRoot("""{
 "schemaVersion":2,"sourceId":"$projectionSource","requestId":"$requestId","remoteBookId":"86420","threadId":"86420","physicalPage":$physicalPage,"ownerId":"7",
 "pageComplete":true,"nextPhysicalPage":null,"threadEnd":true,
 "document":{"version":2,"kind":"threadPage","identity":{"sourceId":"$projectionSource","remoteBookId":"86420","contentId":"page-$physicalPage"},"title":"Thread","revision":"revision","contentDigest":"${"a".repeat(64)}","anchors":[],
 "blocks":${JsonArray(posts)}},
 "navigation":{"kind":"forumThreadNavigation","identity":{"sourceId":"$projectionSource","remoteBookId":"86420","threadId":"86420"},"revision":"revision","catalogueEntries":[{"entryId":"page","label":"Page","contentId":"page-$physicalPage","physicalPage":$physicalPage,"order":0,"selectionRole":"canonical"}]},
 "postPresentation":[],"candidates":[{"entryId":"chapter","label":"Chapter","startPid":"201","provenancePostId":"$pid","displayOrder":0}],"candidatesComplete":true,
 "catalogueSource":{"kind":"$kind","postId":"$pid","authorId":"7","listedIndex":$index,"floor":$floor},"coverEvidence":{"state":"unresolved"}}
""")
internal fun projectionCatalogueResponse(vararg rows: String, perPage: Int = 20, replies: Int = 2,
    physicalPage: Int? = 1, totalPages: Int? = null): SourceNetworkResponse = projectionResponse("https://source.example/thread").copy(
    text = """{"Variables":{"thread":{"tid":"86420","authorid":"7","replies":"$replies"},"ppp":"$perPage"${physicalPage?.let { ",\"page\":\"$it\"" }.orEmpty()}${totalPages?.let { ",\"totalpage\":\"$it\"" }.orEmpty()},"postlist":[${rows.joinToString(",")}]}}""")
internal fun projectionCatalogueRow(pid: String, author: String = "7", metadata: String = "") =
    """{"pid":"$pid","tid":"86420","authorid":"$author","message":"Synthetic catalogue body"$metadata}"""
internal fun projectionCataloguePost(pid: String, author: String = "7", floor: Int? = null): JsonObject = projectionRoot("""
    {"id":"post-$pid","kind":"post","postId":"$pid","authorId":"$author"${floor?.let { ",\"floor\":$it" }.orEmpty()},"blocks":[{"id":"paragraph-$pid","kind":"paragraph","text":"Content"}]}
""")
