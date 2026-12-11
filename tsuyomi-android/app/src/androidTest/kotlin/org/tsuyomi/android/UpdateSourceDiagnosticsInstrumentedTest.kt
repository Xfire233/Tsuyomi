/*
 * SPDX-FileCopyrightText: 2026 Tsuyomi Contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package org.tsuyomi.android

import androidx.test.ext.junit.runners.AndroidJUnit4
import java.nio.charset.Charset
import android.net.Uri
import java.io.File
import java.time.Instant
import java.security.MessageDigest
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeout
import org.json.JSONObject
import org.erdtman.jcs.JsonCanonicalizer
import org.tsuyomi.core.database.RoomUpdateStore
import org.tsuyomi.core.library.UpdateCoordinator
import org.tsuyomi.feature.browse.BrowseUiState
import org.tsuyomi.shared.librarydomain.LibraryBook
import org.tsuyomi.shared.librarydomain.UpdateCandidate
import org.tsuyomi.shared.librarydomain.UpdateCandidateCapture
import org.tsuyomi.shared.librarydomain.UpdateSessionStates
import org.tsuyomi.shared.model.BookIdentity
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.tsuyomi.core.network.HostHttpResponse
import org.tsuyomi.core.network.HostResponseHeaders
import org.tsuyomi.core.network.HostHttpTransport
import org.tsuyomi.core.network.HostNetworkError
import org.tsuyomi.core.network.HostNetworkException
import org.tsuyomi.core.network.HostNetworkGateway
import org.tsuyomi.shared.sourcecontract.SourceUpdateOutcome
import org.tsuyomi.source.extensionmanager.SourceExtensionClient

@RunWith(AndroidJUnit4::class)
internal class UpdateSourceDiagnosticsInstrumentedTest : SourceFlowInstrumentedTestFixture() {
    @Test
    fun signed_update_failure_retains_network_cause_and_stage_without_payload() = runBlocking {
        check(context.packageName == "org.tsuyomi.android.fixture")
        val packageInfo = installFixture()
        val gateway = HostNetworkGateway(HostHttpTransport {
            throw HostNetworkException(HostNetworkError.TIMEOUT)
        })
        SourceExtensionClient.open(packageInfo, gateway).use { client ->
            val result = client.checkUpdates("1234", previousAnchor = null)
            assertEquals(SourceUpdateOutcome.FAILED, result.outcome)
            assertEquals("source-network-timeout.update-check-network.timeout", result.reason)
            assertTrue(result.chapters.isEmpty())
            assertTrue(result.newChapterIds.isEmpty())
        }
    }

    @Test
    fun signed_standalone_directory_establishes_baseline_then_reports_only_appended_chapters() = runBlocking {
        check(context.packageName == "org.tsuyomi.android.fixture")
        val packageInfo = installFixture()
        var html = context.assets.open("update-directory-dynamic.html").bufferedReader().use { it.readText() }
        val gateway = HostNetworkGateway(HostHttpTransport { request ->
            HostHttpResponse(
                status = 200,
                finalUrl = request.url,
                headers = HostResponseHeaders.of("Content-Type" to "text/html; charset=gb18030"),
                bytes = html.toByteArray(Charset.forName("GB18030")),
            )
        })
        SourceExtensionClient.open(packageInfo, gateway).use { client ->
            val baseline = client.checkUpdates("1234", previousAnchor = null)
            assertEquals(baseline.reason, SourceUpdateOutcome.UNCHANGED, baseline.outcome)
            assertEquals(listOf("10001", "10002"), baseline.chapters.map { it.chapterId })
            assertTrue(baseline.newChapterIds.isEmpty())
            html = html.replace(
                "</table>\n<div id=\"adbottom\">",
                "<tr><td class=\"ccss\"><a href=\"/modules/article/reader.php?aid=1234&amp;cid=10003\">第三章 测试新增</a></td></tr></table>\n<div id=\"adbottom\">",
            )
            val appended = client.checkUpdates("1234", previousAnchor = baseline.anchor)
            assertEquals(appended.reason, SourceUpdateOutcome.UPDATED, appended.outcome)
            assertEquals(listOf("10003"), appended.newChapterIds)
        }
    }
    @Test
    fun missing_modern_export_at_actual_open_is_unavailable_without_probe_egress_or_baseline() = runBlocking {
        check(context.packageName == "org.tsuyomi.android.fixture")
        val archive = missingModernExportArchive()
        try {
            val install = SourceInstallController(context, library)
            install.prepare(Uri.fromFile(archive), context.contentResolver)
            check(install.state is BrowseUiState.Approval) { "Expected missing-export fixture approval: ${install.state}" }
            val approval = install.state as BrowseUiState.Approval
            install.approve(false, allowUnsignedRisk = true, expectedPackageSha256 = approval.packageSha256)
            val active = requireNotNull(install.activePackage)
            assertTrue(active.sourcePolicy?.requiredExports?.contains("parseAccountV1") == true)
            val candidate = UpdateCandidate(BookIdentity.Remote(active.manifest.sourceId.value, "1234"), "结构出口缺失")
            library.addToLibrary(LibraryBook(candidate.identity, candidate.title, addedAt = Instant.EPOCH, metadataUpdatedAt = Instant.EPOCH))
            val runtime = UpdateSourceRuntime(context, library)
            val store = RoomUpdateStore(database, runtime)
            val probe = UpdateSourceProbe(context, runtime)
            Phase2SourceGateway.resetOperationCounts()
            withTimeout(10_000) { UpdateCoordinator(store, probe, { UpdateCandidateCapture(listOf(candidate)) }).run() }
            val snapshot = store.snapshots.first()
            assertEquals(UpdateSessionStates.PARTIAL, snapshot.session?.state)
            assertEquals("UNAVAILABLE", snapshot.sessionItems.single().state)
            assertEquals("source-unsupported.update-check", snapshot.sessionItems.single().reason)
            val checked = candidate.copy(readAuthority = runtime.current(candidate.identity.sourceId).read)
            assertEquals(null, store.previousAnchor(checked))
            assertTrue(snapshot.updates.isEmpty())
            assertEquals(0, Phase2SourceGateway.sourceRequestCount())
        } finally {
            archive.delete()
        }
    }

    /** Distinct negative test package; never mutates the signed replay or a maintained producer. */
    private fun missingModernExportArchive(): File {
        val contents = linkedMapOf<String, ByteArray>()
        ZipInputStream(context.assets.open("wenku8-fixture.hxp")).use { input ->
            while (true) { val entry = input.nextEntry ?: break; contents[entry.name] = input.readBytes() }
        }
        val manifest = JSONObject(requireNotNull(contents.remove("manifest.json")).toString(Charsets.UTF_8))
        contents.remove("signature.ed25519")
        val sourceId = "org.tsuyomi.test.update-open"
        val entry = manifest.getString("entry")
        contents[entry] = requireNotNull(contents[entry]) + "\nglobalThis.tsuyomiExtension = {};\n".encodeToByteArray()
        val policy = JSONObject("""{
            "schemaVersion":1,"revision":2,"sourceId":"$sourceId","home":null,"history":null,"favorites":null,"forum":null,
            "account":{"version":1,"read":{"origin":"https://www.wenku8.net",
                "path":[{"kind":"literal","value":"fixture-native-account"}],"query":[],"queryEncoding":"utf-8",
                "method":"GET","body":null,"headers":[],"cache":"network-only","decode":"utf-8","referrer":null,"redirects":[]}}
        }""")
        contents["assets/source-policy-v1.json"] = policy.toString().toByteArray(Charsets.UTF_8)
        manifest.put("manifestVersion", 2).put("id", sourceId).put("version", "0.3.0-update-open-test")
            .put("signing", JSONObject().put("algorithm", "none"))
        manifest.getJSONObject("hostApi").put("minInclusive", "1.4.0")
        manifest.getJSONObject("capabilities").put("remoteLibrary", JSONObject().put("read", false).put("writeOperations", org.json.JSONArray()))
        fun digest(bytes: ByteArray): String = MessageDigest.getInstance("SHA-256").digest(bytes)
            .joinToString("") { "%02x".format(it.toInt() and 0xff) }
        val files = JSONObject().apply { contents.forEach { (path, bytes) -> put(path, digest(bytes)) } }
        manifest.put("integrity", JSONObject().put("algorithm", "sha256").put("files", files)
            .put("contentDigest", digest(JsonCanonicalizer(files.toString()).encodedUTF8)))
        contents["manifest.json"] = manifest.toString().toByteArray(Charsets.UTF_8)
        return File.createTempFile("missing-update-export-", ".hxp", context.cacheDir).also { archive ->
            ZipOutputStream(archive.outputStream()).use { zip ->
                contents.forEach { (path, bytes) -> zip.putNextEntry(ZipEntry(path).apply { time = 0 }); zip.write(bytes); zip.closeEntry() }
            }
        }
    }
}
