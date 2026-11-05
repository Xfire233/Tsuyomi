/*
 * SPDX-FileCopyrightText: 2026 Tsuyomi Contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package org.tsuyomi.source.extensionmanager

import java.io.File
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Test
import org.tsuyomi.shared.sourcecontract.HttpsOrigin
import org.tsuyomi.shared.sourcecontract.NetworkCacheMode
import org.tsuyomi.shared.sourcecontract.SourceSearchKind
import org.tsuyomi.shared.sourcecontract.SourceSearchRequest

class SourceSearchJsonCodecTest {
    private val source = "org.tsuyomi.yamibo"
    private val request = SourceSearchRequest(source, "page-1", SourceSearchKind.AUTHOR, "作者", "42",
        filters = mapOf("period" to "all"))
    private val origins = setOf(HttpsOrigin("https://bbs.yamibo.com"))

    @Test fun protocolFixturesAreConsumedByActualSdkDecoder() {
        val descriptor = SourceSearchJsonCodec.descriptor(fixture("valid-descriptor"), source)
        descriptor.validate(request)
        val page = SourceSearchJsonCodec.page(fixture("valid-page"), request, origins)
        assertEquals("opaque-page-2", page.nextCursor)
        assertEquals("42", page.items.single().authorReference?.id)
        assertEquals(source, page.items.single().identity.sourceId)
        assertEquals(false, descriptor.directoryAvailable)
        assertEquals("作者", page.items.single().authorReference?.name)
    }

    @Test fun schemaValidSemanticAttacksNeverBecomeMetadata() {
        for (name in listOf("semantic-invalid-page-attempt", "semantic-invalid-page-source",
            "semantic-invalid-duplicate", "semantic-invalid-author-source", "semantic-invalid-credential-url",
            "semantic-invalid-utf8-cursor")) {
            assertThrows(IllegalArgumentException::class.java) {
                SourceSearchJsonCodec.page(fixture(name), request, origins)
            }
        }
        for (name in listOf("semantic-invalid-filter-default", "semantic-invalid-common-semantics")) {
            assertThrows(IllegalArgumentException::class.java) {
                SourceSearchJsonCodec.descriptor(fixture(name), source)
            }
        }
    }

    @Test fun wireTypesFieldsAndQualifiedUrlsAreClosed() {
        val page = fixture("valid-page")
        for (bad in listOf(
            JsonObject(page + ("schemaVersion" to JsonPrimitive("1"))),
            JsonObject(page + ("nextCursor" to JsonPrimitive(2))),
            JsonObject(page + ("complete" to JsonPrimitive(true))),
            JsonObject(page - "requestId"),
        )) assertThrows(IllegalArgumentException::class.java) { SourceSearchJsonCodec.page(bad, request, origins) }
        for (url in listOf("http://bbs.yamibo.com/thread", "https://foreign.example/thread",
            "https://bbs.yamibo.com/thread#token", "https://secret@bbs.yamibo.com/thread")) {
            assertThrows(IllegalArgumentException::class.java) { SourceSearchJsonCodec.admitUrl(url, origins) }
        }
        val summary = page.getValue("items").let { it as JsonArray }.single().jsonObject
        val wrongAuthor = JsonObject(summary + ("authorReference" to JsonObject(mapOf(
            "sourceId" to JsonPrimitive(source), "id" to JsonPrimitive(42), "name" to JsonPrimitive("作者")))))
        assertThrows(IllegalArgumentException::class.java) { SourceSearchJsonCodec.summary(wrongAuthor, origins) }
    }

    @Test fun rawEnvelopeBoundsApplyBeforeJsonRecursionAndRejectEscapedDuplicateKeys() {
        for (raw in listOf("{\"a\":1,\"a\":2}", "{\"a\":1,\"\\u0061\":2}",
            "{\"a\":" + "[".repeat(16) + "0" + "]".repeat(16) + "}",
            "{\"a\":\"" + "界".repeat(90_000) + "\"}")) {
            assertThrows(IllegalArgumentException::class.java) { SourceSearchJsonCodec.decode(raw) }
        }
        assertEquals("[]{}", (SourceSearchJsonCodec.decode("{\"a\":\"[]{}\"}")["a"] as JsonPrimitive).content)
    }

    @Test fun sourceCannotReadOrPersistRawSearchThroughCacheHints() {
        val step = fixture("valid-step-request").getValue("request").jsonObject
        for (mode in listOf("default", "network-only", "validate", "offline-only")) {
            val supplied = JsonObject(step + mapOf("cache" to JsonPrimitive(mode), "semanticCacheKey" to JsonPrimitive("search-token")))
            val admitted = SourceSearchJsonCodec.admitGet(supplied, origins)
            assertEquals(NetworkCacheMode.NETWORK_ONLY, admitted.cache)
            assertNull(admitted.semanticCacheKey)
        }
        for (bad in listOf(JsonObject(step + ("method" to JsonPrimitive("POST"))),
            JsonObject(step + ("url" to JsonPrimitive("https://foreign.example/search"))),
            JsonObject(step + ("headers" to JsonObject(mapOf("Accept" to JsonPrimitive(42))))),
            JsonObject(step + ("unknown" to JsonPrimitive("field"))))) {
            assertThrows(IllegalArgumentException::class.java) { SourceSearchJsonCodec.admitGet(bad, origins) }
        }
    }

    private fun fixture(name: String): JsonObject {
        val relative = "tsuyomi-protocol/fixtures/search/$name.json"
        val file = generateSequence(File(System.getProperty("user.dir"))) { it.parentFile }
            .map { File(it, relative) }.first { it.isFile }
        return SourceSearchJsonCodec.decode(file.readText())
    }
}
