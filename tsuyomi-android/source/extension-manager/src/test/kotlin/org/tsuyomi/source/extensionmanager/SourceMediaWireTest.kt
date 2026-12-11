/*
 * SPDX-FileCopyrightText: 2026 Tsuyomi Contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package org.tsuyomi.source.extensionmanager

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test
import org.tsuyomi.shared.sourcecontract.HttpsOrigin
import org.tsuyomi.shared.sourcecontract.MediaPurpose
import org.tsuyomi.shared.sourcecontract.NetworkMethod
import org.tsuyomi.shared.sourcecontract.ReaderBlock
import org.tsuyomi.shared.sourcecontract.ReaderResourceRef
import org.tsuyomi.shared.sourcecontract.SourceSearchKind
import org.tsuyomi.shared.sourcecontract.SourceSearchRequest

class SourceMediaWireTest {
    private val origins = setOf(HttpsOrigin("https://source.example"))
    private fun json(value: String) = Json.parseToJsonElement(value).jsonObject
    private fun summary(cover: String, version: Int = 2) = SourceSearchJsonCodec.summary(json("""
        {"sourceId":"org.tsuyomi.fixture","remoteBookId":"7","title":"Synthetic title","author":null,
         "${if (version == 2) "cover" else "coverUrl"}":$cover,"canonicalUrl":"https://source.example/book/7"}
    """), origins, version)

    @Test fun publicMediaDoesNotBorrowNavigationOriginAdmission() {
        val public = summary("""{"url":"https://new-cdn.example/cover.png","purpose":"public"}""")
        assertEquals(MediaPurpose.PUBLIC, public.coverPurpose)
        assertEquals("https://new-cdn.example/cover.png", public.coverUrl)
        assertEquals(MediaPurpose.PUBLIC, summary("""{"url":"https://new-cdn.example/cover.png"}""").coverPurpose)
        assertThrows(IllegalArgumentException::class.java) {
            summary("""{"url":"https://new-cdn.example/cover.png","purpose":"source-authenticated"}""")
        }
        assertThrows(IllegalArgumentException::class.java) {
            SourceSearchJsonCodec.admitUrl("https://new-cdn.example/book/7", origins)
        }
    }

    @Test fun legacyCoverNeverDefaultsPublicAndPurposeShapeIsClosed() {
        assertEquals(MediaPurpose.SOURCE_AUTHENTICATED, summary("\"https://source.example/cover.png\"", 1).coverPurpose)
        for (cover in listOf(
            """{"url":"https://source.example/a","purpose":null}""",
            """{"url":"https://source.example/a","purpose":"private"}""",
            """{"url":"https://secret@source.example/a"}""",
            """{"url":"https://source.example/a#token"}""",
            """{"url":"http://source.example/a"}""",
            """{"url":"https://source.example/a","cookie":"secret"}""",
        )) assertThrows(IllegalArgumentException::class.java) { summary(cover) }
    }

    @Test fun negotiatedSearchPagesCannotSilentlyUseAnotherWireVersion() {
        val request = SourceSearchRequest("org.tsuyomi.fixture", "attempt-1", SourceSearchKind.KEYWORD, "title", schemaVersion = 2)
        val page = json("""{"schemaVersion":2,"sourceId":"org.tsuyomi.fixture","requestId":"attempt-1","items":[],"nextCursor":null}""")
        assertEquals(2, SourceSearchJsonCodec.page(page, request, origins, 2).schemaVersion)
        assertThrows(IllegalArgumentException::class.java) { SourceSearchJsonCodec.page(page, request, origins, 1) }
    }

    @Test fun searchReadPostIsExplicitAndLegacyGetAdmissionIsUnchanged() {
        val request = json("""{"url":"https://source.example/search","method":"POST","form":{"query":"title"},"decode":"utf-8","cache":"network-only"}""")
        val envelope = JsonObject(mapOf("request" to request, "semantics" to JsonPrimitive("read-only"), "automaticReadRecovery" to JsonPrimitive(true)))
        assertEquals(NetworkMethod.POST, SourceSearchJsonCodec.admitRead(envelope, origins).method)
        assertThrows(IllegalArgumentException::class.java) { SourceSearchJsonCodec.admitGet(request, origins) }
        assertThrows(IllegalArgumentException::class.java) {
            SourceSearchJsonCodec.admitRead(JsonObject(envelope + ("semantics" to JsonPrimitive("mutation"))), origins)
        }
    }

    @Test fun readerV2AndHostCachePreservePurposeWhileLegacyCacheStaysPrivate() {
        val root = json("""{"version":2,"kind":"chapter","identity":{"sourceId":"org.tsuyomi.fixture","remoteBookId":"7","contentId":"c1"},
            "title":"Synthetic chapter","revision":"r1","contentDigest":"${"a".repeat(64)}","anchors":[],
            "blocks":[{"id":"image-1","kind":"image","resource":{"url":"https://new-cdn.example/a.png","purpose":"public"}}]}""")
        val document = ReaderDocumentJsonCodec.decodeRemote(root, "org.tsuyomi.fixture", "7", "c1")
        val image = document.blocks.single() as ReaderBlock.Image
        assertEquals(MediaPurpose.PUBLIC, (image.resource as ReaderResourceRef.RemoteHttps).purpose)
        val cached = ReaderDocumentJsonCodec.encodeHost(document).toString()
        assertEquals(document, ReaderDocumentJsonCodec.decodeHost(cached))
        val oldCached = cached.replace(",\"purpose\":\"public\"", "")
        val oldImage = ReaderDocumentJsonCodec.decodeHost(oldCached).blocks.single() as ReaderBlock.Image
        assertEquals(MediaPurpose.SOURCE_AUTHENTICATED, (oldImage.resource as ReaderResourceRef.RemoteHttps).purpose)
    }
}
