/*
 * SPDX-FileCopyrightText: 2026 Tsuyomi Contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package org.tsuyomi.android

import android.content.Context
import java.io.File
import java.security.MessageDigest
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream
import org.json.JSONObject

/** A distinct unsigned, test-only package; never edits or impersonates the signed replay archive. */
internal object AggregateSearchFixtureArchive {
    const val SourceId = "org.tsuyomi.test.wenku8.search"

    fun assemble(context: Context, sourceId: String = SourceId, successfulSibling: Boolean = false, snapshotContinuation: Boolean = false, syntheticV2: Boolean = false): File {
        val contents = linkedMapOf<String, ByteArray>()
        ZipInputStream(context.assets.open("wenku8-fixture.hxp")).use { input ->
            while (true) {
                val entry = input.nextEntry ?: break
                contents[entry.name] = input.readBytes()
            }
        }
        val manifest = JSONObject(requireNotNull(contents["manifest.json"]).toString(Charsets.UTF_8))
        val entry = manifest.getString("entry")
        check(entry == "index.mjs" && manifest.getJSONObject("integrity").getJSONObject("files").length() == 1)
        val source = requireNotNull(contents[entry]).toString(Charsets.UTF_8)
        val identity = "const SOURCE_ID = 'org.tsuyomi.wenku8';"
        val detail = "export const parseDetail = "
        val classify = "export const classifyPage = "
        val api = "const api = {"
        check(source.indexOf(identity) == source.lastIndexOf(identity) && source.contains(identity))
        check(source.indexOf(detail) == source.lastIndexOf(detail) && source.contains(detail))
        check(source.indexOf(classify) == source.lastIndexOf(classify) && source.contains(classify))
        check(source.indexOf(api) == source.lastIndexOf(api) && source.contains(api))
        val overlay = source.replace(identity, "const SOURCE_ID = '$sourceId';")
            .replace(detail, "const parseFixtureDetail = ")
            .replace(classify, "const classifyFixturePage = ")
            .replace(api, v1Exports(successfulSibling, snapshotContinuation) +
                (if (syntheticV2) "\n" + v2Exports() else "") + "\n" + api) +
            "\nObject.assign(api, {getSearchDescriptorV1, buildSearchRequestV1, parseSearchStepV1" +
            (if (syntheticV2) ", getSearchDescriptorV2, buildSearchRequestV2, parseSearchStepV2, parseDetailV2" else "") + "});\n"
        val bytes = overlay.toByteArray(Charsets.UTF_8)
        manifest.put("manifestVersion", 2)
        manifest.put("id", sourceId)
        manifest.put("version", "0.3.0-test")
        manifest.getJSONObject("display").put("name", "Wenku8 搜索测试")
            .put("summary", if (syntheticV2) "仅供宿主回归的合成 V2 只读 POST 搜索测试包；不是网站插件发布。"
                else "仅供宿主回归的合成 V1 搜索与历史非搜索 HTML 测试包；不是网站插件发布。")
        manifest.getJSONObject("hostApi").put("minInclusive", if (syntheticV2) "1.4.0" else "1.3.0")
        manifest.put("signing", JSONObject().put("algorithm", "none"))
        val files = JSONObject().put(entry, sha256(bytes))
        manifest.getJSONObject("integrity").put("files", files)
            .put("contentDigest", sha256(files.toString().toByteArray(Charsets.UTF_8)))
        contents[entry] = bytes
        contents["manifest.json"] = manifest.toString().toByteArray(Charsets.UTF_8)
        contents.remove("signature.ed25519")
        return File(context.cacheDir, "$sourceId-${if (syntheticV2) "v2" else "v1"}-test.hxp").also { archive ->
            ZipOutputStream(archive.outputStream()).use { output ->
                contents.forEach { (name, content) ->
                    output.putNextEntry(ZipEntry(name).apply { time = 0 })
                    output.write(content)
                    output.closeEntry()
                }
            }
        }
    }

    private fun sha256(bytes: ByteArray): String = MessageDigest.getInstance("SHA-256").digest(bytes)
        .joinToString("") { "%02x".format(it.toInt() and 0xff) }

    private fun v1Exports(successfulSibling: Boolean, snapshotContinuation: Boolean): String = """
        // TEST ONLY: deterministic synthetic fixture pages, not maintained website V1 behavior.
        const fixtureSibling = $successfulSibling;
        const fixtureSnapshotContinuation = $snapshotContinuation;
        const fixtureAuthor = (summary) => ({...summary, ...(summary.author ? {
            authorReference: {sourceId: SOURCE_ID, id: null, name: summary.author}
        } : {})});
        export const parseDetail = (html, remoteBookId) => {
            const detail = parseFixtureDetail(html, remoteBookId);
            return {...detail, summary: fixtureAuthor(detail.summary), directoryAvailable: true};
        };
        // The historical classifier predates the synthetic V1 operation name.
        export const classifyPage = (html, finalUrl, operation = 'generic', remoteBookId, chapterId) =>
            classifyFixturePage(html, finalUrl, operation === 'search-v1' ? 'search' : operation, remoteBookId, chapterId);
        export const getSearchDescriptorV1 = () => ({schemaVersion: 1, sourceId: SOURCE_ID,
            queryKinds: ['keyword', 'title', 'author'], filters: [], authorRequiresId: false, directoryAvailable: true});
        export const buildSearchRequestV1 = (request) => {
            if (request.cursor !== null && (!(fixtureSibling || fixtureSnapshotContinuation) || request.cursor !== 'fixture-next'))
                return {kind: 'error', code: 'cursor-expired'};
            const value = fixtureSibling || request.cursor === 'fixture-next' ? 'fixture' : request.value === 'two-step' ? 'bootstrap' : request.value;
            return request.kind === 'author' ? buildAuthorSearchRequest(value) : buildSearchRequest(value);
        };
        export const parseSearchStepV1 = (html, finalUrl, request, step) => {
            if (!fixtureSibling && request.value === 'two-step' && step === 0)
                return {kind: 'request', request: buildSearchRequest('fixture-login-session')};
            const items = parseSearch(html, finalUrl).items.map(fixtureAuthor);
            return {kind: 'page', page: {schemaVersion: 1, sourceId: SOURCE_ID,
                requestId: request.requestId, items,
                nextCursor: (fixtureSibling || fixtureSnapshotContinuation) && request.cursor === null ? 'fixture-next' : null}};
        };
    """.trimIndent()

    private fun v2Exports(): String = """
        // TEST ONLY: negotiated read-only POST; the historical V1 exports remain GET-only.
        const fixtureMediaV2 = ({coverUrl, ...summary}) => ({...summary,
            cover: coverUrl ? {url: coverUrl, purpose: 'source-authenticated'} : null});
        export const getSearchDescriptorV2 = () => ({...getSearchDescriptorV1(), schemaVersion: 2,
            automaticReadRecovery: false});
        export const buildSearchRequestV2 = (request) => {
            if (request.schemaVersion !== 2 || request.cursor !== null)
                return {kind: 'error', code: 'invalid-input'};
            return {semantics: 'read-only', automaticReadRecovery: false, request: {
                url: ORIGIN + '/modules/article/search.php?fixture=read-only-post', method: 'POST',
                headers: {Accept: 'text/html'},
                utf8Body: 'searchtype=articlename&searchkey=' + encodeURIComponent(request.value) +
                    '&page=1&fixture_token=synthetic-post-only',
                decode: 'gb18030', cache: 'network-only'}};
        };
        export const parseSearchStepV2 = (html, finalUrl, request, step) => ({kind: 'page', page: {
            schemaVersion: 2, sourceId: SOURCE_ID, requestId: request.requestId,
            items: parseSearch(html, finalUrl).items.map(fixtureAuthor).map(fixtureMediaV2), nextCursor: null}});
        export const parseDetailV2 = (html, remoteBookId) => {
            const detail = parseDetail(html, remoteBookId);
            return {...detail, summary: fixtureMediaV2(detail.summary)};
        };
    """.trimIndent()
}
