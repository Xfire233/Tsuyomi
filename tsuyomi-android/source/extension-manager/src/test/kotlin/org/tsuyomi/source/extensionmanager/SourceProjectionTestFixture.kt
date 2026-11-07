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
internal fun projectionPackage(policy: JsonObject = projectionPolicy(), minimum: String = "1.4.0"): VerifiedHxpPackage {
    val fixture = signedFixture(sourceId = projectionSource, networkOrigin = "https://source.example", hostApiMinInclusive = minimum,
        home = JsonObject(mapOf("enabled" to JsonPrimitive(true))), indexedAssets = mapOf(SourcePolicyV1.ASSET_PATH to policy.toString().encodeToByteArray()))
    return HxpArchiveVerifier(InMemoryPublisherKeyStore(listOf(fixture.publisher)), SemanticVersion.parse(minimum)).verify(fixture.bytes)
}
internal fun projectionForumPolicy(maxCandidates: Int, pageVersion: Int): JsonObject {
    val base = projectionPolicy()
    val forum = base.getValue("forum").jsonObject
    return JsonObject(base + ("forum" to JsonObject(forum + mapOf("pageVersion" to JsonPrimitive(pageVersion),
        "limits" to JsonObject(forum.getValue("limits").jsonObject + ("maxCandidates" to JsonPrimitive(maxCandidates)))))))
}
/** A derived .example contract policy, never a real-site declaration or payload. */
internal fun projectionJsonFavoritePolicy(): JsonObject {
    val base = projectionPolicy()
    val favorites = base.getValue("favorites").jsonObject
    val read = favorites.getValue("read").jsonObject
    val first = JsonObject(read + ("query" to JsonArray(emptyList())))
    val sequences = listOf("add", "remove").associateWith { action ->
        JsonObject(favorites.getValue(action).jsonObject + mapOf("stateRead" to read, "verifyRead" to read,
            "preflight" to JsonObject(mapOf("nonMutating" to JsonPrimitive(true), "request" to first))))
    }
    return JsonObject(base + mapOf("account" to JsonObject(mapOf("version" to JsonPrimitive(1), "read" to first)),
        "favorites" to JsonObject(favorites + sequences + ("nativeRouting" to JsonObject(mapOf("version" to JsonPrimitive(1)))))))
}
internal fun projectionSummary(book: String = "thread") = """{"sourceId":"$projectionSource","remoteBookId":"$book","title":"Novel","author":null,"cover":null,"canonicalUrl":"https://source.example/book/$book"}"""
internal fun projectionForum(requestId: String = "attempt", physicalPage: Int = 2, pid: String = "pid-2"): JsonObject = projectionRoot("""{
 "schemaVersion":1,"sourceId":"$projectionSource","requestId":"$requestId","remoteBookId":"thread","threadId":"thread","physicalPage":$physicalPage,"ownerId":"owner",
 "pageComplete":true,"nextPhysicalPage":null,"threadEnd":true,
 "document":{"version":2,"kind":"threadPage","identity":{"sourceId":"$projectionSource","remoteBookId":"thread","contentId":"page-$physicalPage"},"title":"Thread","revision":"revision","contentDigest":"${"a".repeat(64)}","anchors":[],
 "blocks":[{"id":"post-block","kind":"post","postId":"$pid","authorId":"owner","blocks":[{"id":"paragraph","kind":"paragraph","text":"Content"}]}]},
 "navigation":{"kind":"forumThreadNavigation","identity":{"sourceId":"$projectionSource","remoteBookId":"thread","threadId":"thread"},"revision":"revision","catalogueEntries":[{"entryId":"page","label":"Page","contentId":"page-$physicalPage","physicalPage":$physicalPage,"order":0,"selectionRole":"canonical"}]},
 "postPresentation":[],"candidates":[],"candidatesComplete":true,"coverEvidence":{"state":"unresolved"}}
""")
internal fun projectionResponse(url: String) = SourceNetworkResponse(200, url, emptyMap(), "synthetic fixture", null, DecodeMode.UTF8, NetworkCacheState.BYPASSED, "fixture-id")

/** Trusted normalized catalogue metadata can refer to a source row omitted from physical content. */
internal fun projectionCataloguePage(kind: String = "listedSecond", pid: String = "102", index: Int = 1,
    floor: Int? = 99, requestId: String = "attempt", physicalPage: Int = 1,
    posts: List<JsonObject> = listOf(projectionCataloguePost("101", floor = 1), projectionCataloguePost("103", floor = 2))): JsonObject = projectionRoot("""{
 "schemaVersion":2,"sourceId":"$projectionSource","requestId":"$requestId","remoteBookId":"86420","threadId":"86420","physicalPage":$physicalPage,"ownerId":"7",
 "pageComplete":true,"nextPhysicalPage":null,"threadEnd":true,
 "document":{"version":2,"kind":"threadPage","identity":{"sourceId":"$projectionSource","remoteBookId":"86420","contentId":"page-$physicalPage"},"title":"Thread","revision":"revision","contentDigest":"${"a".repeat(64)}","anchors":[],
 "blocks":${JsonArray(posts)}},
 "navigation":{"kind":"forumThreadNavigation","identity":{"sourceId":"$projectionSource","remoteBookId":"86420","threadId":"86420"},"revision":"revision","catalogueEntries":[{"entryId":"page","label":"Page","contentId":"page-$physicalPage","physicalPage":$physicalPage,"order":0,"selectionRole":"canonical"}]},
 "postPresentation":[],"candidates":[{"entryId":"chapter","label":"Chapter","startPid":"201","provenancePostId":"$pid","displayOrder":0,"nextStartPid":null}],"candidatesComplete":true,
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
