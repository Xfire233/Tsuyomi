/*
 * SPDX-FileCopyrightText: 2026 Tsuyomi Contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package org.tsuyomi.source.extensionmanager

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import java.security.MessageDigest
import java.util.Base64
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.tsuyomi.shared.sourcecontract.ReaderBlock
import org.tsuyomi.source.quickjsruntime.QuickJsArgumentLimitException
import org.tsuyomi.source.quickjsruntime.QuickJsRuntimeLane
import org.tsuyomi.source.quickjsruntime.QuickJsRuntimeLimits

/** Component gates only: the app journey separately owns native leases, transport and mounting. */
@RunWith(AndroidJUnit4::class)
class CandidateForumIngressInstrumentedTest {
    @Test fun verifiedV3ProjectionEnforcesSerializedAndDecodedBudgets() = runBlocking<Unit> {
        val args = InstrumentationRegistry.getArguments()
        assumeTrue("Requires frozen reading candidate", args.keySet().any { it.startsWith("candidate") })
        val root = File(requireNotNull(args.getString("candidateRoot")))
        fun checkBytes(bytes: ByteArray, expected: String): ByteArray {
            val digest = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
            assertEquals(expected, digest)
            return bytes
        }
        val index = JSONObject(checkBytes(File(root, "index.json").readBytes(),
            requireNotNull(args.getString("candidateIndexSha256"))).decodeToString())
        fun input(name: String) = checkBytes(File(root, name).readBytes(), index.getJSONObject("files").getString(name))
        val key = PublisherKey("tsuyomi-p7-test-only", Base64.getDecoder().decode(index.getString("publicKey")),
            PublisherTrust.BUILT_IN_TEST)
        val pkg = HxpArchiveVerifier(InMemoryPublisherKeyStore(listOf(key))).verify(input("yamibo.hxp"))
        val forum = requireNotNull(pkg.sourcePolicy?.forum)
        assertEquals(3, forum.pageVersion)
        val request = SourceForumRequestV1("org.tsuyomi.yamibo", "forum-1", "86420", "86420", SourceForumTargetV1.PhysicalPage(1))
        fun arguments(name: String) = JsonArray(listOf(JsonPrimitive(input(name).decodeToString()),
            JsonPrimitive("https://bbs.yamibo.com/api/mobile/index.php?module=viewthread&version=1&tid=86420&page=1"),
            SourceProjectionJsonCodec.forumRequest(request))).toString()
        fun project(text: String) = SourceProjectionJsonCodec.forum(SourceProjectionJsonCodec.decode(text, physicalPage = true),
            request, pkg.manifest.capabilities.network.origins, forum.limits, forum.pageVersion)
        // JSON trailing whitespace changes byte count only, not the wire specimen or projection.
        fun pad(text: String, bytes: Int): String {
            val count = bytes - text.encodeToByteArray().size
            require(count > 0)
            return text.padEnd(text.length + count)
        }
        val limits = pkg.manifest.resourceLimits
        QuickJsRuntimeLane("candidate-forum", QuickJsRuntimeLimits(limits.maxMemoryBytes.toLong(), limits.maxExecutionWallTimeMs)).use { lane ->
            lane.evaluateModule(checkBytes(pkg.readVerifiedEntryModule(), index.getJSONObject("modules").getString("yamibo")), pkg.manifest.entry)
            val atLimit = pad(arguments("B047"), 8 * 1024 * 1024)
            try {
                lane.callJson("parseForumPageV3", "$atLimit ")
                fail("Accepted an oversized encoded invocation")
            } catch (_: QuickJsArgumentLimitException) {
                // The same verified module must remain callable at the exact limit.
            }
            val pageBytes = pad(lane.callJson("parseForumPageV3", atLimit), 4 * 1024 * 1024)
            val page = project(pageBytes)
            assertEquals(List(20) { (9001 + it).toString() }, page.postOrder)
            assertEquals(200, page.document.blocks.sumOf { (it as ReaderBlock.Post).blocks.size })
            assertThrows(IllegalArgumentException::class.java) {
                SourceProjectionJsonCodec.decode("$pageBytes ", physicalPage = true)
            }
            val accepted = project(lane.callJson("parseForumPageV3", arguments("blocks5000")))
            assertEquals(5_000, (accepted.document.blocks.single() as ReaderBlock.Post).blocks.size)
            val rejected = lane.callJson("parseForumPageV3", arguments("blocks5001"))
            assertEquals(SourceFailureCodeV1.CAPPED, assertThrows(SourceProjectionException::class.java) { project(rejected) }.code)
        }
    }
}
