/*
 * SPDX-FileCopyrightText: 2026 Tsuyomi Contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package org.tsuyomi.source.extensionmanager

import java.io.File
import java.nio.file.Files
import java.util.Base64
import java.net.URLEncoder
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import org.tsuyomi.core.network.HostHttpTransport
import org.tsuyomi.core.network.HostNetworkException
import org.tsuyomi.core.network.HostNetworkError
import org.tsuyomi.core.network.HostNetworkGateway
import org.tsuyomi.core.network.SourceNetworkGrant
import org.tsuyomi.shared.model.BookIdentity
import org.tsuyomi.shared.sourcecontract.*

class HxpSourcePolicyAdmissionTest {
    private val host = SemanticVersion.parse("1.4.0")
    private val source = SourceId("org.tsuyomi.fixture")
    private val origin = "https://source.example"
    private val vectors: JsonArray by lazy {
        val relative = "tsuyomi-protocol/fixtures/source/policy-cases.json"
        val file = generateSequence(File(System.getProperty("user.dir"))) { it.parentFile }
            .map { File(it, relative) }.first { it.isFile }
        (Json.parseToJsonElement(file.readText()) as JsonObject).getValue("cases") as JsonArray
    }
    private fun full(): JsonObject = (vectors.first() as JsonObject).getValue("value") as JsonObject
    private fun materialize(vector: JsonObject): JsonObject {
        (vector["value"] as? JsonObject)?.let { return it }
        val baseName = vector.getValue("base")
        val base = materialize(vectors.first { (it as JsonObject).getValue("name") == baseName } as JsonObject)
        return (vector.getValue("changes") as JsonArray).fold(base as JsonElement) { value, change ->
            val obj = change as JsonObject
            val path = (obj.getValue("path") as JsonArray).map { (it as JsonPrimitive).content }
            if (obj["remove"] == JsonPrimitive(true)) remove(value, path) else replace(value, path, obj.getValue("value"))
        } as JsonObject
    }
    private fun materializeContext(vector: JsonObject): JsonObject? {
        val inherited = if (vector["value"] is JsonObject) null else materializeContext(vectors.first {
            (it as JsonObject).getValue("name") == vector.getValue("base")
        } as JsonObject)
        val context = vector["context"] as? JsonObject
        return if (inherited == null) context else JsonObject(inherited + context.orEmpty())
    }
    private fun signed(
        policy: JsonObject = full(), version: String = "1.0.0", minimum: String = "1.4.0",
        home: Boolean = true, legacyRead: Boolean = false,
        assets: Map<String, ByteArray> = mapOf(SourcePolicyV1.ASSET_PATH to policy.toString().toByteArray()),
        limits: FixtureLimits = FixtureLimits(),
        updateCheck: JsonObject? = null,
    ): SignedFixture = signedFixture(
        version = version, indexedAssets = assets, hostApiMinInclusive = minimum,
        sourceId = source.value, networkOrigin = origin, limits = limits,
        home = JsonObject(mapOf("enabled" to JsonPrimitive(home))),
        remoteLibrary = JsonObject(mapOf("read" to JsonPrimitive(legacyRead), "writeOperations" to JsonArray(emptyList()))),
        updateCheck = updateCheck,
    )
    private fun verifier(fixture: SignedFixture): HxpArchiveVerifier = HxpArchiveVerifier(
        InMemoryPublisherKeyStore(listOf(fixture.publisher)), host,
    )
    private fun unsigned(policy: JsonObject, version: String = "1.0.0"): UnsignedFixture {
        // Read-only fixture does not declare Home, so no manifest-v1 field needs to be inferred.
        return unsignedFixture(version = version,
            indexedAssets = mapOf(SourcePolicyV1.ASSET_PATH to policy.toString().toByteArray()),
            hostApiMinInclusive = "1.4.0", sourceId = source.value, networkOrigin = origin)
    }
    private fun readOnly(): JsonObject = JsonObject(materialize(vectors.first {
        (it as JsonObject).getValue("name") == JsonPrimitive("synthetic-read-only-policy")
    } as JsonObject) + ("home" to JsonNull))

    @Test fun stableJsonReadPreflightAdmitsOnlyCompleteReadCustodyAndOneRecordField() {
        val exact = projectionJsonFavoritePolicy()
        val fixture = signed(exact)
        val parsed = requireNotNull(verifier(fixture).verify(fixture.bytes).sourcePolicy?.favorites)
        assertNull(parsed.writeIdentity)
        assertNotNull(parsed.nativeRouting)
        val removeBody = requireNotNull(parsed.remove?.mutate?.body)
        val addPreflight = requireNotNull(parsed.add?.preflight)
        assertEquals("favorite[]", removeBody.fields.last().name)
        assertEquals(SourcePolicyBindingName.RECORD_ID, (removeBody.fields.last().value as SourcePolicyValue.Binding).name)
        assertNull(addPreflight.request.accept)
        assertNull(addPreflight.request.publicResponseView)
        assertNotNull(parsed.read.publicResponseView)
        fun changed(path: List<String>, value: JsonElement) = replace(exact, path, value) as JsonObject
        val request = listOf("favorites", "add", "preflight", "request")
        val response = listOf("favorites", "add", "preflight", "response")
        val literalTwo = JsonObject(mapOf("kind" to JsonPrimitive("literal"), "value" to JsonPrimitive("2")))
        val variants = listOf(
            changed(request + listOf("path", "2", "value"), JsonPrimitive("other.php")),
            changed(request + listOf("origin"), JsonPrimitive("https://foreign.example")),
            changed(request + listOf("query", "2", "value"), literalTwo),
            changed(request + listOf("query", "0", "value", "value"), JsonPrimitive("viewthread")),
            changed(request + listOf("query", "1", "value", "value"), JsonPrimitive("4")),
            changed(request + listOf("query", "0", "name"), JsonPrimitive("module[]")),
            changed(request + listOf("query", "2", "value"), JsonObject(mapOf("kind" to JsonPrimitive("binding"), "name" to JsonPrimitive("cursor"), "type" to JsonPrimitive("cursor")))),
            changed(request + listOf("referrer"), JsonNull),
            changed(request + listOf("decode"), JsonPrimitive("auto")),
            changed(request + listOf("accept"), JsonPrimitive("application/json")),
            changed(request + listOf("publicResponseView"), JsonObject(mapOf("version" to JsonPrimitive(1), "profile" to JsonPrimitive("discuz-mobile")))),
            changed(response + listOf("identityAssertions", "0", "binding"), JsonPrimitive("bookId")),
            changed(response + listOf("identityAssertions", "0", "extract", "path"), JsonArray(listOf("Variables", "username").map(::JsonPrimitive))),
            changed(response + listOf("slots", "0", "extract", "path"), JsonArray(listOf("Variables", "member_username").map(::JsonPrimitive))),
            changed(response + listOf("statuses"), JsonArray(listOf(JsonPrimitive(201)))),
            changed(response + listOf("maxFields"), JsonPrimitive(3)),
            changed(listOf("favorites", "remove", "preflight", "response", "slots", "0", "lifetimeMs"), JsonPrimitive(29999)),
            changed(listOf("favorites", "remove", "mutate", "referrer"), exact.getValue("favorites").let { it as JsonObject }.getValue("read").let { it as JsonObject }.getValue("referrer")),
            changed(listOf("favorites", "remove", "maxMutations"), JsonPrimitive(2)),
        )
        for (unsafe in variants) assertEquals(HxpVerificationError.CAPABILITY_POLICY_VIOLATION,
            assertThrows(HxpVerificationException::class.java) { verifier(fixture).verify(signed(unsafe).bytes) }.error)
        val fields = exact.getValue("favorites").let { it as JsonObject }.getValue("remove").let { it as JsonObject }
            .getValue("mutate").let { it as JsonObject }.getValue("body").let { it as JsonObject }.getValue("fields") as JsonArray
        val fieldPath = listOf("favorites", "remove", "mutate", "body", "fields")
        for (name in listOf("[]", "favorite[0]", "favorite[][]", "favorite[x]", "[favorite]", "favorite%5B%5D", "favorite[]\n", "favorite[]\u2028")) {
            val unsafe = changed(fieldPath + listOf("2", "name"), JsonPrimitive(name))
            assertThrows(HxpVerificationException::class.java) { verifier(fixture).verify(signed(unsafe).bytes) }
        }
        for (extra in listOf(fields.last(), JsonObject((fields.last() as JsonObject) + ("name" to JsonPrimitive("favorite"))))) {
            val unsafe = changed(fieldPath, JsonArray(fields + extra))
            assertThrows(HxpVerificationException::class.java) { verifier(fixture).verify(signed(unsafe).bytes) }
        }
    }

    @Test fun accountProfileAdmitsOnlyExactProtectedCurrentMemberGrammar() {
        val base = projectionJsonFavoritePolicy()
        val original = (base.getValue("account") as JsonObject).getValue("read") as JsonObject
        fun field(name: String, value: JsonObject, presence: String = "required") = JsonObject(mapOf(
            "name" to JsonPrimitive(name), "value" to value, "presence" to JsonPrimitive(presence)))
        val query = JsonArray(listOf(field("module", literalSegment("profile")), field("version", literalSegment("1"))))
        val profile = JsonObject(original + ("query" to query))
        val exact = replace(base, listOf("account", "read"), profile) as JsonObject
        val fixture = signed(exact)
        val admitted = requireNotNull(verifier(fixture).verify(fixture.bytes).sourcePolicy)
        assertNotNull(admitted.account?.read?.publicResponseView)
        assertEquals("https://source.example/api/mobile/index.php?module=profile&version=1",
            SourcePolicyReadExecution(admitted).context("account.read", null, 1).request.url)
        assertEquals("myfavthread", ((admitted.favorites!!.read.destination.query.first().value) as SourcePolicyValue.Literal).value)
        val auto = replace(exact, listOf("account", "read", "decode"), JsonPrimitive("auto")) as JsonObject
        assertNotNull(verifier(fixture).verify(signed(auto).bytes).sourcePolicy?.account)
        val binding = JsonObject(mapOf("kind" to JsonPrimitive("binding"), "name" to JsonPrimitive("accountId"), "type" to JsonPrimitive("id")))
        val cursor = JsonObject(mapOf("kind" to JsonPrimitive("binding"), "name" to JsonPrimitive("cursor"), "type" to JsonPrimitive("cursor")))
        val variants = listOf(
            JsonObject(profile - "publicResponseView"),
            JsonObject(profile + ("query" to JsonArray(query.reversed()))),
            JsonObject(profile + ("query" to JsonArray(query + field("page", literalSegment("1"))))),
            JsonObject(profile + ("query" to JsonArray(query + field("uid", binding)))),
            JsonObject(profile + ("query" to JsonArray(query + field("username", literalSegment("Synthetic"))))),
            JsonObject(profile + ("query" to JsonArray(query + field("cursor", cursor, "when-present")))),
            JsonObject(profile + ("query" to JsonArray(listOf(query[0], field("version", literalSegment("4")))))),
            JsonObject(profile + ("query" to JsonArray(listOf(query[0], field("version", binding))))),
            JsonObject(profile + ("query" to JsonArray(listOf(field("module", binding), query[1])))),
            JsonObject(profile - "publicResponseView" + ("query" to JsonArray(listOf(field("module", binding), query[1])))),
            JsonObject(profile + ("queryEncoding" to JsonPrimitive("gb18030"))),
            JsonObject(profile + ("accept" to JsonPrimitive("text/html"))),
            JsonObject(profile + ("decode" to JsonPrimitive("gb18030"))),
            JsonObject(profile + ("cache" to JsonPrimitive("default"))),
            JsonObject(profile + ("publicResponseView" to JsonNull)),
            JsonObject(profile + ("publicResponseView" to JsonObject(mapOf("version" to JsonPrimitive(2), "profile" to JsonPrimitive("discuz-mobile"))))),
        )
        for ((index, read) in variants.withIndex()) {
            val policy = replace(exact, listOf("account", "read"), read) as JsonObject
            assertEquals("profile grammar $index", HxpVerificationError.CAPABILITY_POLICY_VIOLATION,
                assertThrows(HxpVerificationException::class.java) { verifier(fixture).verify(signed(policy).bytes) }.error)
        }
    }

    @Test fun profileCannotBeBorrowedByOtherReadWriteOrUriSurfacesWithoutPublicView() {
        val base = projectionJsonFavoritePolicy()
        val account = (base.getValue("account") as JsonObject).getValue("read") as JsonObject
        fun field(name: String, value: JsonObject) = JsonObject(mapOf("name" to JsonPrimitive(name),
            "value" to value, "presence" to JsonPrimitive("required")))
        val query = JsonArray(listOf(field("module", literalSegment("profile")), field("version", literalSegment("1"))))
        val profile = JsonObject(account + ("query" to query))
        val destination = JsonObject(profile.filterKeys { it in setOf("origin", "path", "query", "queryEncoding") })
        val surfaces = listOf(listOf("history", "read"), listOf("favorites", "read"),
            listOf("favorites", "add", "stateRead"), listOf("favorites", "add", "verifyRead"),
            listOf("favorites", "add", "preflight", "request"), listOf("favorites", "add", "mutate"))
        val fixture = signed(base)
        val variants = mutableListOf<JsonObject>()
        for (view in listOf(true, false)) {
            for (path in surfaces) {
                val original = path.fold(base as JsonElement) { value, key -> (value as JsonObject).getValue(key) } as JsonObject
                val routed = JsonObject(original + destination)
                val read = if (view) JsonObject(routed + mapOf("accept" to profile.getValue("accept"),
                    "publicResponseView" to profile.getValue("publicResponseView")))
                else JsonObject(routed - setOf("accept", "publicResponseView"))
                variants += replace(base, path, read) as JsonObject
            }
        }
        val raw = JsonObject(account - "publicResponseView")
        fun accountOnly(read: JsonObject) = JsonObject(mapOf(
            "schemaVersion" to base.getValue("schemaVersion"), "sourceId" to base.getValue("sourceId"),
            "home" to JsonNull, "account" to JsonObject(mapOf("version" to JsonPrimitive(1), "read" to read)),
            "history" to JsonNull, "favorites" to JsonNull, "forum" to JsonNull,
        ))
        val unrelated = JsonObject(raw + mapOf("path" to JsonArray(listOf(literalSegment("independent"))), "query" to query))
        val nonfetchingReferrer = JsonObject(raw + ("referrer" to destination))
        for (read in listOf(unrelated, nonfetchingReferrer)) {
            assertNotNull(verifier(fixture).verify(signed(accountOnly(read)).bytes).sourcePolicy?.account)
        }
        variants += replace(base, listOf("account", "read"), JsonObject(raw + ("redirects" to JsonArray(listOf(JsonObject(mapOf(
            "method" to JsonPrimitive("GET"), "destination" to destination))))))) as JsonObject
        val moduleFilter = JsonObject(mapOf("kind" to JsonPrimitive("filterValue"), "id" to JsonPrimitive("module"), "defaultValue" to JsonPrimitive("profile")))
        val page = JsonObject(mapOf("kind" to JsonPrimitive("binding"), "name" to JsonPrimitive("page"), "type" to JsonPrimitive("positiveInteger")))
        for (module in listOf(literalSegment("profile"), moduleFilter)) {
            val read = JsonObject(raw + ("query" to JsonArray(listOf(field("module", module), query[1], field("page", page)))))
            val route = JsonObject(mapOf("operation" to JsonPrimitive("home.read"), "read" to read, "filters" to JsonArray(emptyList())))
            variants += JsonObject(base + ("nativeReads" to JsonObject(mapOf("version" to JsonPrimitive(1), "routes" to JsonArray(listOf(route))))))
        }
        for ((index, policy) in variants.withIndex()) {
            assertEquals("profile ownership $index", HxpVerificationError.CAPABILITY_POLICY_VIOLATION,
                assertThrows(HxpVerificationException::class.java) { verifier(fixture).verify(signed(policy).bytes) }.error)
        }
    }


    @Test fun protocolVectorsEnterTheActualSignedArchiveVerifier() = runBlocking {
        fun JsonObject.text(key: String): String = (getValue(key) as JsonPrimitive).content
        fun JsonObject.optionalText(key: String): String? = get(key)?.takeUnless { it == JsonNull }?.let { (it as JsonPrimitive).content }
        fun JsonObject.flag(key: String): Boolean = get(key) == JsonPrimitive(true)
        fun JsonObject.number(key: String): Int = text(key).toInt()
        fun built(read: SourcePolicyRequest, authorId: String, page: Int): SourceNetworkRequest {
            fun value(value: SourcePolicyValue): String = when (value) {
                is SourcePolicyValue.Literal -> value.value
                is SourcePolicyValue.Binding -> when (value.name) {
                    SourcePolicyBindingName.AUTHOR_ID -> authorId
                    SourcePolicyBindingName.PAGE -> page.toString()
                    else -> error("Unsupported author fixture binding")
                }
                else -> error("Unsupported author fixture value")
            }
            fun uri(uri: SourcePolicyUri): String {
                fun encode(text: String) = URLEncoder.encode(text, "UTF-8")
                val path = uri.path.joinToString("/") { value(it) }
                val query = uri.query.joinToString("&") { encode(it.name) + "=" + encode(value(it.value)) }
                return uri.origin.canonical + "/" + path + if (query.isEmpty()) "" else "?$query"
            }
            return SourceNetworkRequest(uri(read.destination), NetworkMethod.GET,
                headers = read.accept?.let { mapOf("Accept" to it) }.orEmpty(), decode = read.decode,
                cache = NetworkCacheMode.NETWORK_ONLY, referrerUrl = read.referrer?.let(::uri))
        }
        suspend fun authorObservation(policy: SourcePolicyV1, observation: JsonObject) {
            val execution = SourcePolicyReadExecution(policy)
            val captured = observation.getValue("captured") as JsonObject
            val encodedDescriptor = captured.getValue("descriptor") as JsonObject
            val descriptor = SourceSearchJsonCodec.descriptor(encodedDescriptor, policy.sourceId.value)
            val read = requireNotNull(policy.nativeReads).routes.single { it.operation == SourcePolicyNativeReadOperation.SEARCH_AUTHOR }.read
            val kind = SourceSearchKind.entries.single { it.wireValue == captured.text("searchKind") }
            val current = SourceSearchRequest(captured.text("authorSourceId"), captured.text("requestId"), kind,
                "Fixture author", authorId = captured.optionalText("authorId"), cursor = captured.optionalText("cursor"))
            fun lease(owner: String) = SourceReadLease(policy.sourceId.value, "a".repeat(64), "grant", 1,
                if (owner == (captured.optionalText("ownerLease") ?: "author-lease")) 1L else 2L, "fixture-authority") {
                if (captured.flag("retired")) throw SourceProjectionException(SourceFailureCodeV1.CANCELLED)
            }
            val currentLease = lease(captured.optionalText("ownerLease") ?: "author-lease")
            suspend fun observe(traversal: SourcePolicySearchTraversal, request: SourceSearchRequest, next: String?,
                lease: SourceReadLease, requestId: String = request.requestId, sourceId: String = request.sourceId) {
                val network = built(read, requireNotNull(request.authorId), traversal.page)
                val context = execution.searchContext(traversal, network, lease)
                val summary = SourceBookSummary(BookIdentity.Remote(sourceId, "book7"), "Fixture", author = null,
                    coverUrl = null, canonicalUrl = origin + "/detail/book7")
                val response = SourceNetworkResponse(200, context.request.url, emptyMap(), "Offline author page", null,
                    read.decode, NetworkCacheState.BYPASSED, "author-fixture")
                execution.observeSearchPage(traversal, SourceSearchPage(sourceId, requestId, listOf(summary), next), response, lease)
            }
            val lineage = observation["lineage"] as? JsonObject
            val traversal = if (current.cursor == null || lineage == null) {
                requireNotNull(execution.beginSearch(current, descriptor, currentLease) { it.admission() })
            } else {
                val original = current.copy(requestId = if (lineage.number("page") == 2) captured.text("lineageRequestId") else "fixture-seed:1", cursor = null,
                    kind = SourceSearchKind.entries.single { it.wireValue == lineage.text("kind") },
                    authorId = lineage.optionalText("authorId"))
                val retainedLease = lease(lineage.text("ownerLease"))
                val retained = requireNotNull(execution.beginSearch(original, descriptor, retainedLease) { it.admission() })
                var previous = original
                for (page in 1 until lineage.number("page")) {
                    val terminal = page == lineage.number("page") - 1
                    val cursor = if (terminal) lineage.text("cursor") else "fixture-intermediate:$page"
                    observe(retained, previous, cursor, retainedLease,
                        requestId = if (terminal) lineage.text("requestId") else previous.requestId,
                        sourceId = lineage.text("sourceId"))
                    if (!terminal) {
                        previous = original.copy(requestId = if (page + 1 == lineage.number("page") - 1)
                            captured.text("lineageRequestId") else "fixture-page:${page + 1}", cursor = cursor)
                        execution.continueSearch(retained, previous, retainedLease)
                    }
                }
                if (lineage.flag("consumed")) execution.continueSearch(retained, current, currentLease)
                execution.continueSearch(retained, current, currentLease)
                retained
            }
            val inputs = observation.getValue("requestInputs") as JsonObject
            val request = built(read, inputs.text("authorId"), inputs.number("page"))
                .let { encoded -> observation.optionalText("requestUrl")?.let { encoded.copy(url = it) } ?: encoded }
            execution.searchContext(traversal, request, currentLease)
            observe(traversal, current, null, currentLease, captured.text("currentRequestId"))
        }
        fun boundObservation(policy: SourcePolicyV1, observation: JsonObject) {
            val desired = observation.text("action") == "add"
            val sequence = requireNotNull(if (desired) policy.favorites?.add else policy.favorites?.remove)
            val rule = requireNotNull(sequence.preflight).response
            val captured = observation.getValue("captured") as JsonObject
            val inputs = buildMap<SourcePolicyBindingName, String?> {
                put(SourcePolicyBindingName.BOOK_ID, "book7")
                put(SourcePolicyBindingName.ACCOUNT_ID, "account7")
                put(SourcePolicyBindingName.RECORD_ID, "record9")
                put(SourcePolicyBindingName.ACTION, if (desired) "add" else "remove")
                captured.forEach { (key, value) -> put(SourcePolicyBindingName.entries.single { it.wireValue == key }, (value as JsonPrimitive).content) }
            }
            val raw = buildString {
                append(observation.text("html"))
                rule.identityAssertions.forEach { assertion ->
                    val markers = assertion.extract as SourcePolicyExtraction.LiteralMarkers
                    append(markers.before); append(requireNotNull(inputs[assertion.binding])); append(markers.after)
                }
            }
            val response = SourceNetworkResponse(rule.statuses.first(), origin + "/fixture-preflight",
                mapOf("content-type" to rule.mediaType), raw, null, DecodeMode.UTF8, NetworkCacheState.BYPASSED, "bound-form-fixture")
            val lease = SourceFavoriteWriteLease(policy.sourceId.value, requireNotNull(inputs[SourcePolicyBindingName.BOOK_ID]),
                requireNotNull(inputs[SourcePolicyBindingName.ACCOUNT_ID]), desired, "a".repeat(64), "1.0.0", "grant", 1, 1,
                "fixture-authority")
            val secrets = NativeFavoriteSecrets.extract(rule, response, lease, inputs) { 0L }
            try { assertEquals(observation.text("expected"), secrets.value(rule.slots.single().id, lease)) }
            finally { secrets.destroy() }
        }
        vectors.forEach { element ->
            val vector = element as JsonObject
            val name = (vector.getValue("name") as JsonPrimitive).content
            val context = materializeContext(vector)
            // Delivery and exact consent are installer/trust checks exercised below, not schema checks.
            if (context?.get("signed") == JsonPrimitive(false)) return@forEach
            val fixture = signed(policy = materialize(vector),
                minimum = (context?.get("hostMinimum") as? JsonPrimitive)?.content ?: "1.4.0",
                home = context?.get("homeEnabled") != JsonPrimitive(false),
                legacyRead = context?.get("legacyRead") == JsonPrimitive(true),
                updateCheck = context?.get("updateCheck") as? JsonObject)
            val runtimeIssues = setOf("native-author-observation", "bound-form-observation", "ordinary-author-observation")
            val issues = (vector["issues"] as? JsonArray).orEmpty().map { (it as JsonPrimitive).content }
            val runtimeInvalid = vector.getValue("expect") == JsonPrimitive("semantic-invalid") &&
                issues.isNotEmpty() && issues.all { it in runtimeIssues }
            if (vector.getValue("expect") == JsonPrimitive("valid") || runtimeInvalid) {
                val verified = verifier(fixture).verify(fixture.bytes)
                assertNotNull(name, verified.sourcePolicy)
                assertEquals(source, verified.sourcePolicy?.sourceId)
                assertNotNull(verified.effectiveGrantFingerprint)
                val policy = requireNotNull(verified.sourcePolicy)
                val failure = try {
                    (context?.get("nativeAuthorObservation") as? JsonObject)?.let { authorObservation(policy, it) }
                    (context?.get("boundFormObservation") as? JsonObject)?.let { boundObservation(policy, it) }
                    (context?.get("ordinaryAuthorRequest") as? JsonObject)?.let { ordinary ->
                        val execution = SourcePolicyReadExecution(policy)
                        val grant = SourceNetworkGrant(source.value, "1.0.0", setOf(HttpsOrigin(origin)), SourceCookieMode.NONE, emptySet(),
                            maxConcurrentRequests = 1, requestTimeoutMs = 1000, maxResponseBytes = 65536,
                            protectedSurfaces = execution.surfaces, protectedReadRules = execution.grantedRules)
                        val gateway = HostNetworkGateway(HostHttpTransport { throw AssertionError("Reserved ordinary request reached transport") })
                        gateway.request(grant, SourceNetworkRequest(ordinary.text("url"),
                            NetworkMethod.entries.single { it.name == ordinary.text("method") },
                            cache = NetworkCacheMode.NETWORK_ONLY, referrerUrl = ordinary.optionalText("referrer")))
                    }
                    null
                } catch (error: IllegalArgumentException) { error }
                    catch (error: SourceProjectionException) { error }
                    catch (error: HostNetworkException) {
                        assertEquals(name, HostNetworkError.INVALID_REQUEST, error.error); error
                    }
                if (runtimeInvalid) assertNotNull(name, failure) else assertNull(name, failure)
            } else {
                assertThrows(name, HxpVerificationException::class.java) { verifier(fixture).verify(fixture.bytes) }
            }
        }
    }
    @Test fun signedNativeReadsKeepAccountProofSeparateAndEveryGrantCollectionImmutable() {
        fun vector(name: String): JsonObject = materialize(vectors.first {
            (it as JsonObject).getValue("name") == JsonPrimitive(name)
        } as JsonObject)
        val mobileFixture = signed(vector("shared-mobile-builder-read-routing"))
        val mobile = requireNotNull(verifier(mobileFixture).verify(mobileFixture.bytes).sourcePolicy)
        val native = requireNotNull(mobile.nativeReads)
        assertEquals(1, native.version)
        assertEquals(7, native.routes.size)
        assertEquals("application/json", mobile.account!!.read.accept)
        assertTrue(native.routes.filter { it.operation != SourcePolicyNativeReadOperation.FORUM_RESOLVE }
            .all { it.read.accept == "application/json" })
        assertEquals("text/html,application/xhtml+xml", native.routes.single { it.operation == SourcePolicyNativeReadOperation.FORUM_RESOLVE }.read.accept)
        assertEquals(mobile.account!!.read.destination.path.size, native.routes.first().read.destination.path.size)
        assertNotNull(mobile.account)
        assertNull(mobile.favorites!!.add)
        assertNull(mobile.favorites.remove)
        assertTrue(mobile.requiredExports.containsAll(listOf("buildDetailRequest", "parseDetail", "classifyPage",
            "buildDirectoryRequest", "parseDirectory", "buildChapterRequest", "parseChapter", "parseAccountV1")))
        assertThrows(UnsupportedOperationException::class.java) { (native.routes as MutableList<*>).clear() }
        assertThrows(UnsupportedOperationException::class.java) { (native.routes.first().filters as MutableList<*>).clear() }
        val sharedFixture = signed(vector("same-account-history-get-shared-root-referrer"))
        val shared = requireNotNull(verifier(sharedFixture).verify(sharedFixture.bytes).sourcePolicy)
        assertNotNull(shared.account)
        assertNotNull(shared.history)
        assertTrue(shared.requiredExports.containsAll(listOf("parseAccountV1", "parseReadHistoryPageV1")))
        assertNotEquals(shared.account!!.read, shared.history!!.read)
        assertEquals(0, shared.account.read.referrer!!.path.size)
        assertEquals(0, shared.history.read.referrer!!.path.size)
    }


    @Test fun signedPageVersionChangeRequiresFreshInstallApprovalAndRejectsUnknownNegotiation() {
        val original = signed()
        val archiveVerifier = verifier(original)
        val installer = newInstaller(Files.createTempDirectory("forum-page-version-review").toFile(), archiveVerifier)
        val installed = installer.prepare(original.writeToTemporaryFile())
        installer.activate(installed, ExtensionInstallApproval.approve(installed))
        val v2 = replace(full(), listOf("forum", "pageVersion"), JsonPrimitive(2)) as JsonObject
        val changed = installer.prepare(signed(v2, "1.1.0").writeToTemporaryFile())
        val stale = ExtensionInstallApproval.approve(changed).copy(capabilityGrantFingerprint = installed.capabilityGrantFingerprint)
        assertEquals(ExtensionInstallError.APPROVAL_MISMATCH,
            assertThrows(ExtensionInstallException::class.java) { installer.activate(changed, stale) }.error)
        assertEquals(installed.candidate.packageSha256, installer.readVerifiedActive(source)?.packageSha256)
        installer.activate(changed, ExtensionInstallApproval.approve(changed))
        assertEquals(changed.candidate.packageSha256, installer.readVerifiedActive(source)?.packageSha256)
        for ((field, version) in listOf("pageVersion" to 0, "pageVersion" to 3, "version" to 2, "navigationVersion" to 2)) {
            val unknown = replace(full(), listOf("forum", field), JsonPrimitive(version)) as JsonObject
            assertEquals(HxpVerificationError.CAPABILITY_POLICY_VIOLATION,
                assertThrows(HxpVerificationException::class.java) { archiveVerifier.verify(signed(unknown).bytes) }.error)
        }
    }

    @Test fun parsedPolicyAndAllNestedCollectionsAreImmutableAndCarriedThroughInstall() {
        val fixture = signed()
        val installer = newInstaller(Files.createTempDirectory("policy-install").toFile(), verifier(fixture))
        val prepared = installer.prepare(fixture.writeToTemporaryFile())
        val policy = requireNotNull(prepared.candidate.sourcePolicy)
        assertEquals(setOf("source-home:read", "source-account:read", "source-history:read", "remote-library:read:flat",
            "remote-library:write:add", "remote-library:write:remove", "source-forum:read", "source-forum:mode:owner",
            "source-forum:mode:replies", "source-forum:catalogue-discovery"), prepared.effectiveCapabilities.toSet())
        assertEquals("csrf", policy.favorites?.add?.preflight?.response?.slots?.single()?.id)
        assertEquals(1, policy.favorites?.remove?.maxMutations)
        assertEquals(2, policy.home?.version)
        assertEquals(setOf("buildHomeRequestV2", "parseHomeV2", "parseAccountV1", "parseReadHistoryPageV1",
            "parseFavoritesPageV1", "parseFavoriteStateV1", "buildForumPageRequestV1", "parseForumPostResolutionV1", "parseForumPageV1"),
            policy.requiredExports)
        assertTrue(prepared.policyChanged)
        assertEquals(prepared.candidate.effectiveGrantFingerprint, prepared.remoteCapabilitySetFingerprint)
        assertThrows(UnsupportedOperationException::class.java) { (policy.forum!!.modes as MutableList<*>).clear() }
        assertThrows(UnsupportedOperationException::class.java) { (policy.favorites!!.read.destination.path as MutableList<*>).clear() }
        assertThrows(UnsupportedOperationException::class.java) { (policy.effectiveCapabilities as MutableSet<*>).clear() }
        installer.activate(prepared, ExtensionInstallApproval.approve(prepared))
        val restored = requireNotNull(installer.readVerifiedActive(source))
        assertEquals(prepared.candidate.effectiveGrantFingerprint, restored.effectiveGrantFingerprint)
        assertEquals(policy.canonicalJson, restored.sourcePolicy?.canonicalJson)
    }

    @Test fun admissionRejectsDuplicateUnknownMalformedOversizedAndAliasedAssets() {
        val valid = full().toString()
        val bytes = listOf(
            valid.replaceFirst("\"schemaVersion\":1", "\"schemaVersion\":1,\"schemaVersion\":1").toByteArray(),
            valid.replaceFirst("\"schemaVersion\":1", "\"schemaVersion\":1,\"schema\\u0056ersion\":1").toByteArray(),
            valid.replaceFirst("\"schemaVersion\":1", "\"schemaVersion\":2").toByteArray(),
            valid.replaceFirst("\"schemaVersion\":1", "\"schemaVersion\":1,\"unknown\":true").toByteArray(),
            byteArrayOf(0xc3.toByte(), 0x28),
            ("[".repeat(17) + "0" + "]".repeat(17)).toByteArray(),
            ByteArray(SourcePolicyV1.MAX_BYTES + 1) { ' '.code.toByte() },
            valid.replace("org.tsuyomi.fixture", "org.tsuyomi.foreign").toByteArray(),
        )
        bytes.forEach {
            val fixture = signed(assets = mapOf(SourcePolicyV1.ASSET_PATH to it))
            assertEquals(HxpVerificationError.CAPABILITY_POLICY_VIOLATION,
                assertThrows(HxpVerificationException::class.java) { verifier(fixture).verify(fixture.bytes) }.error)
        }
        listOf("Assets/source-policy-v1.json", "assets/SOURCE-policy-v1.json", "assets/%73ource-policy-v1.json",
            "assets/source-policy-v1%2ejson", "assets/./source-policy-v1.json", "assets/x/../source-policy-v1.json",
            "assets/ｓource-policy-v1.json").forEach { alias ->
            val fixture = signed(assets = mapOf(alias to valid.toByteArray()))
            assertEquals(HxpVerificationError.INVALID_ARCHIVE_ENTRY,
                assertThrows(HxpVerificationException::class.java) { verifier(fixture).verify(fixture.bytes) }.error)
        }
        val unindexed = unsignedFixture(sourceId = source.value, networkOrigin = origin, hostApiMinInclusive = "1.4.0",
            extraEntries = mapOf(SourcePolicyV1.ASSET_PATH to readOnly().toString().toByteArray()))
        val unsignedVerifier = HxpArchiveVerifier(InMemoryPublisherKeyStore(emptyList()), host)
        assertEquals(HxpVerificationError.INTEGRITY_MISMATCH,
            assertThrows(HxpVerificationException::class.java) { unsignedVerifier.verify(unindexed.bytes) }.error)
        val tampered = unsignedFixture(sourceId = source.value, networkOrigin = origin, hostApiMinInclusive = "1.4.0",
            indexedAssets = mapOf(SourcePolicyV1.ASSET_PATH to readOnly().toString().toByteArray()),
            extraEntries = mapOf(SourcePolicyV1.ASSET_PATH to "{}".toByteArray()))
        assertEquals(HxpVerificationError.INTEGRITY_MISMATCH,
            assertThrows(HxpVerificationException::class.java) { unsignedVerifier.verify(tampered.bytes) }.error)
    }

    @Test fun floorUsesSemverPrecedenceAndExplicitOlderHostRemainsIncompatible() {
        listOf("1.3.99", "1.4.0-rc.1", "1.4.0-99999999999999999999").forEach { minimum ->
            val fixture = signed(minimum = minimum)
            assertEquals(HxpVerificationError.HOST_API_INCOMPATIBLE,
                assertThrows(HxpVerificationException::class.java) { verifier(fixture).verify(fixture.bytes) }.error)
        }
        val allowed = signed(minimum = "1.4.0+reviewed")
        assertNotNull(verifier(allowed).verify(allowed.bytes).sourcePolicy)
        assertEquals(SemanticVersion.parse("1.4.0"), HxpArchiveVerifier.SUPPORTED_HOST_API_VERSION)
        assertNotNull(HxpArchiveVerifier(InMemoryPublisherKeyStore(listOf(allowed.publisher))).verify(allowed.bytes).sourcePolicy)
        assertEquals(HxpVerificationError.HOST_API_INCOMPATIBLE,
            assertThrows(HxpVerificationException::class.java) {
                HxpArchiveVerifier(InMemoryPublisherKeyStore(listOf(allowed.publisher)), SemanticVersion.parse("1.3.0"))
                    .verify(allowed.bytes)
            }.error)
        assertEquals(HxpVerificationError.HOST_API_INCOMPATIBLE,
            assertThrows(HxpVerificationException::class.java) {
                HxpArchiveVerifier(InMemoryPublisherKeyStore(emptyList()), SemanticVersion.parse("1.3.0"))
                    .verify(unsigned(readOnly()).bytes)
            }.error)
    }

    @Test fun everyDestinationIsWithinManifestAndBindingsCannotBorrowUnavailableInputs() {
        val foreign = JsonPrimitive("https://foreign.example")
        val rule = requireNotNull(full()["account"] as? JsonObject).getValue("read") as JsonObject
        val uri = JsonObject(rule.filterKeys { it in setOf("origin", "path", "query", "queryEncoding") })
        val redirect = JsonObject(mapOf("method" to JsonPrimitive("GET"), "destination" to uri))
        val changes = listOf(
            replace(full(), listOf("account", "read", "origin"), foreign),
            replace(full(), listOf("account", "read", "referrer"), JsonObject(uri + ("origin" to foreign))),
            replace(full(), listOf("account", "read", "redirects"), JsonArray(listOf(
                JsonObject(redirect + ("destination" to JsonObject(uri + ("origin" to foreign))))))),
            replace(full(), listOf("account", "read", "origin"), JsonPrimitive("https://source.example:443")),
            replace(full(), listOf("history", "read", "path"), JsonArray(listOf(JsonObject(mapOf(
                "kind" to JsonPrimitive("binding"), "name" to JsonPrimitive("bookId"), "type" to JsonPrimitive("id")))))),
            replace(full(), listOf("history", "read", "path"), (full()["account"] as JsonObject).let { (it["read"] as JsonObject)["path"]!! }).let { changed ->
                replace(changed, listOf("history", "read", "decode"), JsonPrimitive("auto"))
            },
        )
        changes.forEach { value ->
            val fixture = signed(value as JsonObject)
            assertEquals(HxpVerificationError.CAPABILITY_POLICY_VIOLATION,
                assertThrows(HxpVerificationException::class.java) { verifier(fixture).verify(fixture.bytes) }.error)
        }
    }

    @Test fun changedRulesChangeTheCompleteGrantAndInstalledReviewEvenWithoutNewOperationNames() {
        val original = signed()
        val variants = listOf(
            replace(full(), listOf("favorites", "add", "preflight", "response", "slots", "0", "lifetimeMs"), JsonPrimitive(30001)),
            replace(full(), listOf("favorites", "add", "preflight", "response", "slots", "0", "extract", "path"), JsonArray(listOf(JsonPrimitive("different")))),
            replace(full(), listOf("favorites", "add", "mutate", "body", "encoding"), JsonPrimitive("multipart-utf8")),
            replace(full(), listOf("favorites", "remove"), JsonNull),
            replace(full(), listOf("forum", "limits", "deadlineMs"), JsonPrimitive(119999)),
            replace(full(), listOf("favorites", "add", "verifyRead", "decode"), JsonPrimitive("auto")).let { changed ->
                replace(changed, listOf("favorites", "add", "verifyRead", "path"), JsonArray(listOf(literalSegment("verify-add"))))
            },
        )
        variants.forEach { policy ->
            val installer = newInstaller(Files.createTempDirectory("policy-delta").toFile(), verifier(original))
            val installed = installer.prepare(original.writeToTemporaryFile())
            installer.activate(installed, ExtensionInstallApproval.approve(installed))
            val changed = installer.prepare(signed(policy as JsonObject, "1.1.0").writeToTemporaryFile())
            assertTrue(changed.policyChanged)
            assertTrue(changed.changedOperationScopes.isNotEmpty())
            assertEquals(emptyList<String>(), changed.addedCapabilities)
            assertNotEquals(installed.remoteCapabilitySetFingerprint, changed.remoteCapabilitySetFingerprint)
            val stale = ExtensionInstallApproval.approve(changed).copy(capabilityGrantFingerprint = installed.capabilityGrantFingerprint)
            assertEquals(ExtensionInstallError.APPROVAL_MISMATCH,
                assertThrows(ExtensionInstallException::class.java) { installer.activate(changed, stale) }.error)
            assertEquals(installed.candidate.packageSha256, installer.readVerifiedActive(source)?.packageSha256)
            installer.activate(changed, ExtensionInstallApproval.approve(changed))
            assertEquals(changed.remoteCapabilitySetFingerprint, installer.readVerifiedActive(source)?.effectiveGrantFingerprint)
        }
        val base = verifier(original).verify(original.bytes)
        val identicalPolicyUpdate = signed(version = "1.1.0")
        assertEquals(base.effectiveGrantFingerprint, verifier(original).verify(identicalPolicyUpdate.bytes).effectiveGrantFingerprint)
        val widerHost = signed(version = "1.2.0", limits = FixtureLimits(maxMemoryBytes = 33554432))
        assertNotEquals(base.effectiveGrantFingerprint, verifier(original).verify(widerHost.bytes).effectiveGrantFingerprint)
        val reordered = JsonObject(full().entries.reversed().associate { it.toPair() })
        assertEquals(base.effectiveGrantFingerprint, verifier(original).verify(signed(reordered).bytes).effectiveGrantFingerprint)
    }

    @Test fun completePolicyExportUnionIncludesNativeUpdatesAndFitsStructuralInspection() {
        fun route(operation: String, prefix: String, vararg bindings: String): JsonObject {
            val path = listOf("""{"kind":"literal","value":"$prefix"}""") + bindings.map {
                """{"kind":"binding","name":"$it","type":"${if (it == "page") "positiveInteger" else "id"}"}"""
            }
            return Json.parseToJsonElement("""{
                "operation":"$operation","filters":[],"read":{
                    "origin":"$origin","path":[${path.joinToString(",")}],"query":[],"queryEncoding":"utf-8",
                    "method":"GET","body":null,"headers":[],"cache":"network-only","decode":"utf-8",
                    "referrer":null,"redirects":[]
                }}""") as JsonObject
        }
        val routes = JsonArray(listOf(
            route("search.author", "native-author", "authorId", "page"),
            route("detail.read", "native-detail", "bookId"),
            route("directory.read", "native-directory", "bookId"),
            route("update.check", "native-directory", "bookId"),
            route("chapter.read", "native-chapter", "bookId", "chapterId"),
            route("forum.boundary", "native-boundary", "threadId", "page", "ownerId"),
        ))
        val policy = JsonObject(full() + ("nativeReads" to JsonObject(mapOf("version" to JsonPrimitive(1), "routes" to routes))))
        val capability = Json.parseToJsonElement("""{"version":2,"nativeRouting":{"version":1}}""") as JsonObject
        val fixture = signed(policy, updateCheck = capability)
        val checked = verifier(fixture).verify(fixture.bytes)
        assertEquals(setOf("buildHomeRequestV2", "parseHomeV2", "parseAccountV1", "parseReadHistoryPageV1",
            "parseFavoritesPageV1", "parseFavoriteStateV1", "buildForumPageRequestV1", "parseForumPostResolutionV1", "parseForumPageV1",
            "getSearchDescriptorV1", "buildSearchRequestV1", "parseSearchStepV1", "classifyPage",
            "buildDetailRequest", "parseDetail", "buildDirectoryRequest", "parseDirectory", "buildChapterRequest", "parseChapter",
            "buildUpdateCheckV2Request", "parseUpdateCheckV2", "buildForumBoundaryRequestV1", "parseForumBoundaryV1"),
            requireNotNull(checked.sourcePolicy).requiredExports)
    }

    @Test fun nativeUpdateRoutingRequiresCompanionDirectoryEqualityAndUpdateReview() {
        val vector = vectors.first { (it as JsonObject)["name"] == JsonPrimitive("native-update-directory-routing") } as JsonObject
        val policy = materialize(vector)
        val capability = (vector.getValue("context") as JsonObject).getValue("updateCheck") as JsonObject
        val original = signed(policy, updateCheck = capability)
        val verifier = verifier(original)
        val checked = verifier.verify(original.bytes)
        assertNull(checked.manifest.capabilities.updateCheck?.policy)
        assertEquals(1, checked.manifest.capabilities.updateCheck?.nativeRouting?.version)
        assertTrue(requireNotNull(checked.sourcePolicy).requiredExports.containsAll(
            setOf("buildUpdateCheckV2Request", "parseUpdateCheckV2", "classifyPage")))
        val missingPolicy = signed(policy, updateCheck = capability, assets = emptyMap())
        assertEquals(HxpVerificationError.CAPABILITY_POLICY_VIOLATION,
            assertThrows(HxpVerificationException::class.java) { verifier.verify(missingPolicy.bytes) }.error)
        val mixed = signed(policy, updateCheck = JsonObject(capability + ("path" to JsonPrimitive("/detail"))))
        assertThrows(HxpVerificationException::class.java) { verifier.verify(mixed.bytes) }
        for (changed in listOf(
            replace(policy, listOf("nativeReads", "routes", "1", "read", "accept"), JsonPrimitive("text/html")),
            replace(policy, listOf("nativeReads", "routes", "1", "read", "path", "0", "value"), JsonPrimitive("other")))) {
            assertThrows(HxpVerificationException::class.java) { verifier.verify(signed(changed as JsonObject, updateCheck = capability).bytes) }
        }
        val installer = newInstaller(Files.createTempDirectory("native-update-review").toFile(), verifier)
        val installed = installer.prepare(original.writeToTemporaryFile())
        assertTrue("source-update:read" in installed.addedCapabilities)
        installer.activate(installed, ExtensionInstallApproval.approve(installed))
        val changed = (0..1).fold(policy as JsonElement) { value, index ->
            replace(value, listOf("nativeReads", "routes", index.toString(), "read", "accept"), JsonPrimitive("text/html"))
        } as JsonObject
        val updated = installer.prepare(signed(changed, "1.1.0", updateCheck = capability).writeToTemporaryFile())
        assertEquals(listOf("source-content:read", "source-update:read"), updated.changedOperationScopes)
        assertNotEquals(installed.capabilityGrantFingerprint, updated.capabilityGrantFingerprint)
    }

    @Test fun nativeRouteOnlySignedUpdatesDiscloseCanonicalOrderedReviewScopesWithoutNewCapabilities() {
        val policy = materialize(vectors.first {
            (it as JsonObject).getValue("name") == JsonPrimitive("shared-mobile-builder-read-routing")
        } as JsonObject)
        val original = signed(policy)
        val native = (policy.getValue("nativeReads") as JsonObject).getValue("routes") as JsonArray
        val rootReferrer = ((native[0] as JsonObject).getValue("read") as JsonObject).getValue("referrer") as JsonObject
        val referrer = JsonObject(rootReferrer + ("path" to JsonArray(listOf(literalSegment("content-referrer")))))
        val redirect = JsonObject(mapOf("method" to JsonPrimitive("GET"), "destination" to JsonObject(
            rootReferrer + ("path" to JsonArray(listOf(literalSegment("home-hop")))))))
        val contentReferrer = listOf(2, 3, 4).fold(policy as JsonElement) { value, index ->
            replace(value, listOf("nativeReads", "routes", index.toString(), "read", "referrer"), referrer)
        }
        val variants = listOf(
            listOf(0, 1).fold(policy as JsonElement) { value, index ->
                replace(value, listOf("nativeReads", "routes", index.toString(), "read", "query", "1", "value", "defaultValue"), JsonPrimitive("55"))
            } to listOf("source-home:read"),
            replace(policy, listOf("nativeReads", "routes", "0", "filters", "0", "value"), JsonPrimitive("another-type")) to listOf("source-home:read"),
            replace(policy, listOf("nativeReads", "routes", "2", "read", "path"), JsonArray(listOf(literalSegment("api"), literalSegment("mobile"), literalSegment("detail.php")))) to listOf("source-content:read"),
            contentReferrer to listOf("source-content:read"),
            replace(policy, listOf("nativeReads", "routes", "5", "read", "query", "3", "value", "value"), JsonPrimitive("2")) to listOf("source-forum:read"),
            replace(policy, listOf("nativeReads", "routes", "1", "read", "redirects"), JsonArray(listOf(redirect))) to listOf("source-home:read"),
            replace(policy, listOf("nativeReads", "routes"), JsonArray(native.reversed())) to listOf("source-content:read", "source-forum:read", "source-home:read"),
        )
        variants.forEach { (changedPolicy, expectedScopes) ->
            val installer = newInstaller(Files.createTempDirectory("native-route-review").toFile(), verifier(original))
            val installed = installer.prepare(original.writeToTemporaryFile())
            installer.activate(installed, ExtensionInstallApproval.approve(installed))
            val changed = installer.prepare(signed(changedPolicy as JsonObject, "1.1.0").writeToTemporaryFile())
            assertTrue(changed.policyChanged)
            assertEquals(expectedScopes, changed.changedOperationScopes)
            assertEquals(emptyList<String>(), changed.addedCapabilities)
            assertFalse("source-content:read" in changed.effectiveCapabilities)
            assertNotEquals(installed.candidate.effectiveGrantFingerprint, changed.candidate.effectiveGrantFingerprint)
            val stale = ExtensionInstallApproval.approve(changed).copy(capabilityGrantFingerprint = installed.capabilityGrantFingerprint)
            assertEquals(ExtensionInstallError.APPROVAL_MISMATCH,
                assertThrows(ExtensionInstallException::class.java) { installer.activate(changed, stale) }.error)
            assertEquals(installed.candidate.packageSha256, installer.readVerifiedActive(source)?.packageSha256)
            installer.activate(changed, ExtensionInstallApproval.approve(changed))
            assertEquals(changed.candidate.effectiveGrantFingerprint, installer.readVerifiedActive(source)?.effectiveGrantFingerprint)
        }
        val installer = newInstaller(Files.createTempDirectory("native-route-identical").toFile(), verifier(original))
        val installed = installer.prepare(original.writeToTemporaryFile())
        installer.activate(installed, ExtensionInstallApproval.approve(installed))
        val unchanged = installer.prepare(signed(policy, "1.1.0").writeToTemporaryFile())
        assertFalse(unchanged.policyChanged)
        assertEquals(emptyList<String>(), unchanged.changedOperationScopes)
        assertEquals(installed.candidate.effectiveGrantFingerprint, unchanged.candidate.effectiveGrantFingerprint)
    }

    @Test fun hostOnlyBookUrlRecognitionIsImmutableAndItsRuleOnlyDeltaRequiresContentReview() {
        fun vector(name: String): JsonObject = materialize(vectors.first {
            (it as JsonObject).getValue("name") == JsonPrimitive(name)
        } as JsonObject)
        val policy = vector("public-book-url-recognition")
        val original = signed(policy)
        val verified = requireNotNull(verifier(original).verify(original.bytes).sourcePolicy)
        val recognition = requireNotNull(verified.recognizedBookUrls)
        assertEquals(1, recognition.version)
        assertEquals(4, recognition.routes.size)
        assertEquals(".html", (recognition.routes.first().path[1] as SourcePolicyBookUrlValue.BookId).suffix)
        assertThrows(UnsupportedOperationException::class.java) { (recognition.routes as MutableList<*>).clear() }
        assertThrows(UnsupportedOperationException::class.java) { (recognition.routes.first().path as MutableList<*>).clear() }
        assertThrows(UnsupportedOperationException::class.java) { (recognition.routes.last().query as MutableList<*>).clear() }
        val recognitionOnly = signed(vector("host-only-book-url-recognition"))
        val only = requireNotNull(verifier(recognitionOnly).verify(recognitionOnly.bytes).sourcePolicy)
        assertTrue(only.requiredExports.isEmpty())
        assertTrue(only.effectiveCapabilities.isEmpty())
        val routeArray = (policy.getValue("recognizedBookUrls") as JsonObject).getValue("routes") as JsonArray
        val changedPolicies = listOf(
            replace(policy, listOf("recognizedBookUrls", "routes", "0", "path", "1", "suffix"), JsonPrimitive(".htm")),
            replace(policy, listOf("recognizedBookUrls", "routes", "3", "query", "2", "value", "value"), JsonPrimitive("1")),
            replace(policy, listOf("recognizedBookUrls", "routes"), JsonArray(routeArray.reversed())),
            JsonObject(policy.filterKeys { it != "recognizedBookUrls" }),
        )
        changedPolicies.forEach { changedPolicy ->
            val installer = newInstaller(Files.createTempDirectory("book-url-review").toFile(), verifier(original))
            val installed = installer.prepare(original.writeToTemporaryFile())
            installer.activate(installed, ExtensionInstallApproval.approve(installed))
            val changed = installer.prepare(signed(changedPolicy as JsonObject, "1.1.0").writeToTemporaryFile())
            assertTrue(changed.policyChanged)
            assertEquals(listOf("source-content:read"), changed.changedOperationScopes)
            assertEquals(emptyList<String>(), changed.addedCapabilities)
            assertFalse("source-content:read" in changed.effectiveCapabilities)
            assertNotEquals(installed.candidate.effectiveGrantFingerprint, changed.candidate.effectiveGrantFingerprint)
            val stale = ExtensionInstallApproval.approve(changed).copy(capabilityGrantFingerprint = installed.capabilityGrantFingerprint)
            assertEquals(ExtensionInstallError.APPROVAL_MISMATCH,
                assertThrows(ExtensionInstallException::class.java) { installer.activate(changed, stale) }.error)
            assertEquals(installed.candidate.packageSha256, installer.readVerifiedActive(source)?.packageSha256)
            installer.activate(changed, ExtensionInstallApproval.approve(changed))
            assertEquals(changed.candidate.effectiveGrantFingerprint, installer.readVerifiedActive(source)?.effectiveGrantFingerprint)
        }
    }

    @Test fun favoritesRejectsPreviouslyValidLegacyReadTargetsAndWritePolicies() {
        fun legacyPolicy(path: String, write: Boolean = false): JsonObject = JsonObject(mapOf(
            "origin" to JsonPrimitive(origin), "method" to JsonPrimitive(if (write) "POST" else "GET"),
            "path" to JsonPrimitive(path), "parameters" to if (write) JsonObject(mapOf(
                "book" to JsonObject(mapOf("kind" to JsonPrimitive("remoteBookId"))),
            )) else JsonObject(emptyMap()),
        ))
        val legacyCapabilities = listOf(
            JsonObject(mapOf("read" to JsonPrimitive(true), "writeOperations" to JsonArray(emptyList()),
                "policies" to JsonObject(mapOf("read" to legacyPolicy("/legacy/list"), "targets" to legacyPolicy("/legacy/targets"))))),
            JsonObject(mapOf("read" to JsonPrimitive(false), "writeOperations" to JsonArray(listOf(JsonPrimitive("add"))),
                "policies" to JsonObject(mapOf("add" to legacyPolicy("/legacy/add", write = true))))),
        )
        legacyCapabilities.forEach { capability ->
            fun archive(assets: Map<String, ByteArray>): SignedFixture = signedFixture(
                indexedAssets = assets, hostApiMinInclusive = "1.4.0", sourceId = source.value, networkOrigin = origin,
                home = JsonObject(mapOf("enabled" to JsonPrimitive(true))), remoteLibrary = capability,
            )
            val old = archive(emptyMap())
            val checked = verifier(old).verify(old.bytes)
            assertNull(checked.sourcePolicy)
            if (capability["read"] == JsonPrimitive(true)) {
                assertEquals(setOf(RemoteOperation.READ, RemoteOperation.TARGETS), checked.manifest.capabilities.remoteLibrary.policies.keys)
            }
            val overlapping = archive(mapOf(SourcePolicyV1.ASSET_PATH to full().toString().toByteArray()))
            assertEquals(HxpVerificationError.CAPABILITY_POLICY_VIOLATION,
                assertThrows(HxpVerificationException::class.java) { verifier(old).verify(overlapping.bytes) }.error)
        }
    }

    @Test fun credentialTokenShapeRequiresBoundIdMultipartAndExactReadRootHeader() {
        val exact = projectionPolicy("native-credential-favorite-toggle")
        val fixture = signed(exact)
        val favorite = requireNotNull(verifier(fixture).verify(fixture.bytes).sourcePolicy?.favorites)
        val root = requireNotNull(favorite.read.referrer)
        assertEquals(favorite.read.destination.origin, root.origin)
        assertTrue(root.path.isEmpty()); assertTrue(root.query.isEmpty())
        assertEquals(SourcePolicyQueryEncoding.UTF8, root.queryEncoding)
        for (sequence in listOfNotNull(favorite.add, favorite.remove)) {
            val preflight = requireNotNull(sequence.preflight).request
            val book = preflight.destination.path[1] as SourcePolicyValue.Binding
            assertEquals(SourcePolicyBindingName.BOOK_ID, book.name)
            assertEquals(SourcePolicyBindingType.ID, book.type)
            assertEquals(SourcePolicyBodyEncoding.MULTIPART_UTF8, preflight.body?.encoding)
            assertEquals("plxf", preflight.body?.fields?.single()?.name)
            assertEquals("getAuthToken", (preflight.body?.fields?.single()?.value as SourcePolicyValue.Literal).value)
            for (request in listOf(preflight, sequence.mutate)) {
                assertEquals(root.origin, request.destination.origin)
                val referrer = requireNotNull(request.referrer)
                assertEquals(root.origin, referrer.origin)
                assertTrue(referrer.path.isEmpty()); assertTrue(referrer.query.isEmpty())
                assertEquals(SourcePolicyQueryEncoding.UTF8, referrer.queryEncoding)
            }
        }
        fun changed(path: List<String>, value: JsonElement): JsonObject = listOf("add", "remove").fold(exact as JsonElement) { policy, action ->
            replace(policy, listOf("favorites", action) + path, value)
        } as JsonObject
        val request = listOf("preflight", "request")
        val binding = JsonObject(mapOf("kind" to JsonPrimitive("binding"), "name" to JsonPrimitive("bookId"), "type" to JsonPrimitive("id")))
        val template = JsonObject(mapOf("kind" to JsonPrimitive("template"), "parts" to JsonArray(listOf(binding, literalSegment(".html")))))
        val rootJson = (exact.getValue("favorites") as JsonObject).getValue("read").let { (it as JsonObject).getValue("referrer") as JsonObject }
        val field = JsonObject(mapOf("name" to JsonPrimitive("plxf"), "value" to literalSegment("getAuthToken")))
        val query = JsonArray(listOf(JsonObject(mapOf("name" to JsonPrimitive("alias"), "value" to literalSegment("1"), "presence" to JsonPrimitive("required")))))
        var oldWrite: JsonElement = exact
        for (action in listOf("add", "remove")) {
            oldWrite = replace(oldWrite, listOf("favorites", action) + request + listOf("path", "1"), template)
            oldWrite = replace(oldWrite, listOf("favorites", action) + request + listOf("body", "encoding"), JsonPrimitive("urlencoded-utf8"))
            oldWrite = replace(oldWrite, listOf("favorites", action) + request + "referrer", JsonNull)
            oldWrite = replace(oldWrite, listOf("favorites", action, "mutate", "referrer"), JsonNull)
        }
        val variants = listOf(
            oldWrite as JsonObject,
            changed(request + listOf("path", "1"), template),
            changed(request + listOf("path", "1"), literalSegment("book")),
            changed(request + listOf("path", "1", "name"), JsonPrimitive("recordId")),
            changed(request + listOf("path", "1", "type"), JsonPrimitive("positiveInteger")),
            changed(request + "body", JsonNull),
            changed(request + listOf("body", "encoding"), JsonPrimitive("urlencoded-utf8")),
            changed(request + listOf("body", "fields", "0", "name"), JsonPrimitive("plxf[]")),
            changed(request + listOf("body", "fields", "0", "value"), binding),
            changed(request + listOf("body", "fields", "0", "value", "value"), JsonPrimitive("other")),
            changed(request + listOf("body", "fields"), JsonArray(listOf(field, JsonObject(field + ("name" to JsonPrimitive("extra")))))),
            changed(request + listOf("body", "fields", "0", "filename"), JsonPrimitive("file.txt")),
            changed(request + "query", query),
            changed(request + "queryEncoding", JsonPrimitive("gb18030")),
            changed(request + "referrer", JsonNull),
            changed(listOf("mutate", "referrer"), JsonNull),
            changed(request + "referrer", JsonObject(rootJson + ("query" to query))),
            changed(request + "referrer", JsonObject(rootJson + ("path" to JsonArray(listOf(binding))))),
            changed(request + listOf("referrer", "queryEncoding"), JsonPrimitive("gb18030")),
            changed(request + "redirects", JsonArray(listOf(JsonObject(mapOf("method" to JsonPrimitive("GET"), "destination" to rootJson))))),
        )
        variants.forEachIndexed { index, policy ->
            assertEquals("credential variant $index", HxpVerificationError.CAPABILITY_POLICY_VIOLATION,
                assertThrows(HxpVerificationException::class.java) { verifier(fixture).verify(signed(policy).bytes) }.error)
        }
    }

    @Test fun credentialCounterpartCoLocationRejectsOtherPublicBookGrammars() {
        val exact = projectionPolicy("native-credential-favorite-toggle")
        val native = exact.getValue("nativeReads") as JsonObject
        val routes = native.getValue("routes") as JsonArray
        fun changed(path: List<String>, value: JsonElement): JsonObject = routes.indices.fold(exact as JsonElement) { policy, index ->
            replace(policy, listOf("nativeReads", "routes", index.toString(), "read") + path, value)
        } as JsonObject
        val query = JsonArray(listOf(JsonObject(mapOf("name" to JsonPrimitive("alias"), "value" to literalSegment("1"), "presence" to JsonPrimitive("required")))))
        val variants = listOf(
            changed(listOf("path", "1", "parts", "1", "value"), JsonPrimitive(".htm")),
            changed(listOf("path", "1", "parts", "1", "value"), JsonPrimitive(".html.html")),
            changed(listOf("path", "1"), literalSegment("book.html")),
            changed(listOf("query"), query),
            changed(listOf("queryEncoding"), JsonPrimitive("gb18030")),
        )
        val fixture = signed(exact)
        for (policy in variants) {
            assertEquals(HxpVerificationError.CAPABILITY_POLICY_VIOLATION,
                assertThrows(HxpVerificationException::class.java) { verifier(fixture).verify(signed(policy).bytes) }.error)
        }
    }

    @Test fun credentialRootHeaderSharingDoesNotGrantPrimaryRedirectOrForeignOriginPrivileges() {
        val exact = projectionPolicy("native-credential-favorite-toggle")
        val favorite = exact.getValue("favorites") as JsonObject
        val read = favorite.getValue("read") as JsonObject
        val root = read.getValue("referrer") as JsonObject
        val redirect = JsonObject(mapOf("method" to JsonPrimitive("GET"), "destination" to root))
        val foreign = "https://foreign.example"
        fun writeOrigins(origin: String): JsonObject = listOf("add", "remove").fold(exact as JsonElement) { policy, action ->
            replace(replace(policy, listOf("favorites", action, "preflight", "request", "origin"), JsonPrimitive(origin)),
                listOf("favorites", action, "mutate", "origin"), JsonPrimitive(origin))
        } as JsonObject
        fun allReferrers(referrer: JsonElement): JsonObject {
            var changed = replace(exact, listOf("favorites", "read", "referrer"), referrer)
            for (action in listOf("add", "remove")) {
                for (stage in listOf(listOf("stateRead"), listOf("verifyRead"), listOf("preflight", "request"), listOf("mutate"))) {
                    changed = replace(changed, listOf("favorites", action) + stage + "referrer", referrer)
                }
            }
            return changed as JsonObject
        }
        val variants = listOf(
            replace(exact, listOf("account", "read", "path"), JsonArray(emptyList())) as JsonObject,
            replace(exact, listOf("account", "read", "redirects"), JsonArray(listOf(redirect))) as JsonObject,
            replace(exact, listOf("favorites", "read", "referrer"), JsonNull) as JsonObject,
            writeOrigins(foreign),
            allReferrers(JsonNull),
            allReferrers(JsonObject(root + ("origin" to JsonPrimitive(foreign)))),
            allReferrers(JsonObject(root + ("path" to JsonArray(listOf(literalSegment("arbitrary")))))),
            allReferrers(JsonObject(root + ("queryEncoding" to JsonPrimitive("gb18030")))),
        )
        for (policy in variants) {
            val fixture = signedFixture(sourceId = source.value, networkOrigins = listOf(origin, foreign), networkOrigin = origin,
                hostApiMinInclusive = "1.4.0", indexedAssets = mapOf(SourcePolicyV1.ASSET_PATH to policy.toString().encodeToByteArray()))
            assertEquals(HxpVerificationError.CAPABILITY_POLICY_VIOLATION,
                assertThrows(HxpVerificationException::class.java) { verifier(fixture).verify(fixture.bytes) }.error)
        }
    }

    @Test fun unsignedCredentialDeclarationExceptionRejectsMalformedAndDefaultAuthorization() {
        val verifier = HxpArchiveVerifier(InMemoryPublisherKeyStore(emptyList()), host)
        val exact = projectionPolicy("native-credential-favorite-toggle")
        verifier.verify(unsigned(exact).bytes)
        val malformed = replace(exact, listOf("favorites", "add", "mutate", "headers", "0", "prefix"), JsonPrimitive("Bearer ")) as JsonObject
        val stableHeader = materialize(vectors.single { (it as JsonObject)["name"] == JsonPrimitive("synthetic-header-slot") } as JsonObject)
        for (policy in listOf(malformed, JsonObject(stableHeader + ("home" to JsonNull)))) {
            assertEquals(HxpVerificationError.CAPABILITY_POLICY_VIOLATION,
                assertThrows(HxpVerificationException::class.java) { verifier.verify(unsigned(policy).bytes) }.error)
        }
    }

    @Test fun credentialModeAndTokenBoundsParticipateInExactInstalledGrantReview() {
        val credential = projectionPolicy("native-credential-favorite-toggle")
        val fixture = signed(credential)
        val original = verifier(fixture).verify(fixture.bytes)
        var bounded: JsonElement = credential
        for (action in listOf("add", "remove")) {
            bounded = replace(bounded, listOf("favorites", action, "preflight", "response", "slots", "0", "lifetimeMs"), JsonPrimitive(29999))
        }
        assertNotEquals(original.effectiveGrantFingerprint,
            verifier(fixture).verify(signed(bounded as JsonObject).bytes).effectiveGrantFingerprint)
        val readOnly = JsonObject(credential + ("favorites" to JsonObject(credential.getValue("favorites").let { it as JsonObject } +
            mapOf("add" to JsonNull, "remove" to JsonNull))))
        val stable = remove(readOnly, listOf("favorites", "writeIdentity")) as JsonObject
        assertNotEquals(verifier(fixture).verify(signed(readOnly).bytes).effectiveGrantFingerprint,
            verifier(fixture).verify(signed(stable).bytes).effectiveGrantFingerprint)
    }

    @Test fun modernFingerprintPreservesArrayOrderAndNormalizesHeaderNames() {
        val headerVector = vectors.first { (it as JsonObject)["name"] == JsonPrimitive("synthetic-header-slot") } as JsonObject
        val headerPolicy = materialize(headerVector)
        val fixture = signed(headerPolicy)
        val original = verifier(fixture).verify(fixture.bytes)
        val lower = replace(headerPolicy, listOf("favorites", "add", "mutate", "headers", "0", "name"), JsonPrimitive("authorization")) as JsonObject
        assertEquals(original.effectiveGrantFingerprint, verifier(fixture).verify(signed(lower).bytes).effectiveGrantFingerprint)
        val prefix = replace(headerPolicy, listOf("favorites", "add", "mutate", "headers", "0", "prefix"), JsonPrimitive("Token ")) as JsonObject
        assertNotEquals(original.effectiveGrantFingerprint, verifier(fixture).verify(signed(prefix).bytes).effectiveGrantFingerprint)
        val reversedModes = replace(full(), listOf("forum", "modes"), JsonArray(listOf(JsonPrimitive("replies"), JsonPrimitive("owner")))) as JsonObject
        assertNotEquals(verifier(fixture).verify(signed().bytes).effectiveGrantFingerprint,
            verifier(fixture).verify(signed(reversedModes).bytes).effectiveGrantFingerprint)
        val accountRead = (full()["account"] as JsonObject)["read"] as JsonObject
        fun redirect(path: String): JsonObject {
            val segment = JsonObject(mapOf("kind" to JsonPrimitive("literal"), "value" to JsonPrimitive(path)))
            val uri = JsonObject(accountRead.filterKeys { it in setOf("origin", "path", "query", "queryEncoding") } +
                ("path" to JsonArray(listOf(segment))))
            return JsonObject(mapOf("method" to JsonPrimitive("GET"), "destination" to uri))
        }
        val hops = listOf(redirect("bounce-one"), redirect("bounce-two"))
        val ordered = replace(full(), listOf("account", "read", "redirects"), JsonArray(hops)) as JsonObject
        val reversed = replace(full(), listOf("account", "read", "redirects"), JsonArray(hops.reversed())) as JsonObject
        assertNotEquals(verifier(fixture).verify(signed(ordered).bytes).effectiveGrantFingerprint,
            verifier(fixture).verify(signed(reversed).bytes).effectiveGrantFingerprint)
    }

    @Test fun forumReviewReportsBoundedResourceIncreases() {
        val reduced = replace(full(), listOf("forum", "limits", "maxCandidates"), JsonPrimitive(2)) as JsonObject
        val fixture = signed(reduced)
        val installer = newInstaller(Files.createTempDirectory("policy-forum-review").toFile(), verifier(fixture))
        val first = installer.prepare(fixture.writeToTemporaryFile())
        installer.activate(first, ExtensionInstallApproval.approve(first))
        val increase = installer.prepare(signed(version = "1.1.0").writeToTemporaryFile())
        assertEquals(listOf(ResourceLimitIncrease(ResourceLimit.FORUM_MAX_CANDIDATES, 2, 256)), increase.resourceLimitIncreases)
        assertEquals(listOf("source-forum:read"), increase.changedOperationScopes)
    }

    @Test fun defaultHostInstallsRestoresAndReapprovesExactUserAddedPolicyGrants() {
        val original = signed()
        val userKey = PublisherKey(original.publisher.keyId, original.publisher.publicKey, PublisherTrust.USER_ADDED)
        val root = Files.createTempDirectory("policy-user-grant").toFile()
        val trust = PackageTrustRegistry(File(root, "trust"))
        val verifiedLocal = trust.verifyUserAddedArchive(original.writeToTemporaryFile(), userKey.keyId,
            Base64.getEncoder().encodeToString(userKey.publicKey), InMemoryPublisherKeyStore(emptyList()))
        assertNotNull(verifiedLocal.packageInfo.sourcePolicy)
        val verifier = HxpArchiveVerifier(InMemoryPublisherKeyStore(listOf(userKey)))
        val installer = newInstaller(root, verifier, trust)
        val first = installer.prepare(original.writeToTemporaryFile())
        assertEquals(first.candidate.effectiveGrantFingerprint, verifiedLocal.packageInfo.effectiveGrantFingerprint)
        val grant = trust.approve(first, userKey, retainPublisherKey = true)
        assertEquals(first.candidate.effectiveGrantFingerprint, grant.effectiveGrantFingerprint)
        assertFalse(trust.isApproved(first.candidate))
        installer.activate(first, ExtensionInstallApproval.approve(first))
        val restarted = PackageTrustRegistry(File(root, "trust"))
        val restored = requireNotNull(newInstaller(root, HxpArchiveVerifier(restarted.publisherKeys), restarted)
            .readVerifiedActive(source))
        assertTrue(restarted.isApproved(restored))
        assertEquals(first.candidate.packageSha256, restored.packageSha256)
        assertEquals(first.candidate.sourcePolicy?.canonicalJson, restored.sourcePolicy?.canonicalJson)
        assertEquals(first.candidate.effectiveGrantFingerprint, restored.effectiveGrantFingerprint)
        val changedPolicy = replace(full(), listOf("favorites", "add", "preflight", "response", "slots", "0", "lifetimeMs"), JsonPrimitive(30001)) as JsonObject
        val update = installer.prepare(signed(changedPolicy, "1.1.0").writeToTemporaryFile())
        assertFalse(restarted.isApproved(update.candidate))
        assertEquals(ExtensionInstallError.PACKAGE_GRANT_REQUIRED,
            assertThrows(ExtensionInstallException::class.java) { installer.activate(update, ExtensionInstallApproval.approve(update)) }.error)
        assertEquals(first.candidate.packageSha256, installer.readVerifiedActive(source)?.packageSha256)
        trust.approve(update, userKey)
        installer.activate(update, ExtensionInstallApproval.approve(update))
        assertTrue(PackageTrustRegistry(File(root, "trust")).isApproved(update.candidate))
        // An identical policy on a new signed archive still needs a fresh exact execution grant.
        val identical = installer.prepare(signed(changedPolicy, "1.2.0").writeToTemporaryFile())
        assertEquals(update.remoteCapabilitySetFingerprint, identical.remoteCapabilitySetFingerprint)
        assertEquals(ExtensionInstallError.PACKAGE_GRANT_REQUIRED,
            assertThrows(ExtensionInstallException::class.java) { installer.activate(identical, ExtensionInstallApproval.approve(identical)) }.error)
    }

    @Test fun defaultHostRestoresUnsignedPolicyWithoutBypassingExactLocalConsentOrRepositoryDelivery() {
        val root = Files.createTempDirectory("policy-unsigned-grant").toFile()
        val trust = PackageTrustRegistry(File(root, "trust"))
        val verifier = HxpArchiveVerifier(InMemoryPublisherKeyStore(emptyList()))
        val installer = newInstaller(root, verifier, trust)
        val first = installer.prepare(unsigned(readOnly()).writeToTemporaryFile())
        assertEquals(ExtensionInstallError.PACKAGE_GRANT_REQUIRED,
            assertThrows(ExtensionInstallException::class.java) { installer.activate(first, ExtensionInstallApproval.approve(first)) }.error)
        val grant = trust.approveLocalUnsigned(first, allowPublisherTransition = false)
        assertEquals(first.candidate.effectiveGrantFingerprint, grant.effectiveGrantFingerprint)
        installer.activate(first, ExtensionInstallApproval.approve(first))
        val restarted = PackageTrustRegistry(File(root, "trust"))
        val restored = requireNotNull(newInstaller(root, HxpArchiveVerifier(restarted.publisherKeys), restarted)
            .readVerifiedActive(source))
        assertTrue(restarted.isApproved(restored))
        assertEquals(PublisherTrust.LOCAL_UNSIGNED, restored.publisherTrust)
        assertEquals(first.candidate.packageSha256, restored.packageSha256)
        assertEquals(first.candidate.sourcePolicy?.canonicalJson, restored.sourcePolicy?.canonicalJson)
        assertEquals(first.candidate.effectiveGrantFingerprint, restored.effectiveGrantFingerprint)
        val future = installer.prepare(unsigned(readOnly(), "1.1.0").writeToTemporaryFile())
        assertNotEquals(first.remoteCapabilitySetFingerprint, future.remoteCapabilitySetFingerprint)
        assertEquals(ExtensionInstallError.PACKAGE_GRANT_REQUIRED,
            assertThrows(ExtensionInstallException::class.java) { installer.activate(future, ExtensionInstallApproval.approve(future)) }.error)
        val binding = RepositoryInstallBinding(source, future.candidate.manifest.version, future.candidate.packageSha256,
            "official-fixture-key", "a".repeat(64),
            RepositoryHostApi(future.candidate.manifest.hostApiMinInclusive, future.candidate.manifest.hostApiMaxExclusive), null)
        assertEquals(ExtensionInstallError.UNSIGNED_REPOSITORY_REJECTED,
            assertThrows(ExtensionInstallException::class.java) { installer.prepareRepository(unsigned(readOnly(), "1.1.0").writeToTemporaryFile(), binding) }.error)
        assertEquals(first.candidate.packageSha256, installer.readVerifiedActive(source)?.packageSha256)
    }

    @Test fun historicalSignedAndUnsignedArchivesKeepTheirAbsentPolicyBehavior() {
        val signed = signedFixture()
        val signedInstaller = newInstaller(Files.createTempDirectory("policy-absent-signed").toFile(),
            HxpArchiveVerifier(InMemoryPublisherKeyStore(listOf(signed.publisher))))
        val prepared = signedInstaller.prepare(signed.writeToTemporaryFile())
        assertNull(prepared.candidate.sourcePolicy)
        assertNull(prepared.candidate.effectiveGrantFingerprint)
        assertFalse(prepared.policyChanged)
        assertTrue(prepared.changedOperationScopes.isEmpty())
        signedInstaller.activate(prepared, ExtensionInstallApproval.approve(prepared))
        assertEquals(prepared.remoteCapabilitySetFingerprint,
            signedInstaller.remoteCapabilitySetFingerprint(requireNotNull(signedInstaller.readVerifiedActive(prepared.candidate.manifest.sourceId))))
        val root = Files.createTempDirectory("policy-absent-unsigned").toFile()
        val trust = PackageTrustRegistry(File(root, "trust"))
        val unsignedInstaller = newInstaller(root, HxpArchiveVerifier(InMemoryPublisherKeyStore(emptyList())), trust)
        val local = unsignedInstaller.prepare(unsignedFixture().writeToTemporaryFile())
        assertNull(local.candidate.sourcePolicy)
        assertNull(trust.approveLocalUnsigned(local, false).effectiveGrantFingerprint)
        unsignedInstaller.activate(local, ExtensionInstallApproval.approve(local))
        assertTrue(PackageTrustRegistry(File(root, "trust")).isApproved(local.candidate))
    }

    @Test fun historyAndFlatFavoritesCannotDeclareReadWithoutAccountPolicy() {
        val withoutAccount = JsonObject(full() + ("account" to JsonNull))
        val historyOnly = JsonObject(withoutAccount + ("favorites" to JsonNull))
        val favoritesOnly = JsonObject(withoutAccount + ("history" to JsonNull))
        listOf(withoutAccount, historyOnly, favoritesOnly).forEach { policy ->
            val fixture = signed(policy)
            assertEquals(HxpVerificationError.CAPABILITY_POLICY_VIOLATION,
                assertThrows(HxpVerificationException::class.java) { verifier(fixture).verify(fixture.bytes) }.error)
        }
        val neither = JsonObject(withoutAccount + mapOf("history" to JsonNull, "favorites" to JsonNull))
        val independentForumHome = signed(neither)
        assertNotNull(verifier(independentForumHome).verify(independentForumHome.bytes).sourcePolicy)
    }

    @Test fun favoritesStagesRejectCollidingSurfacesDespiteDifferentMethodQueryOrBinding() {
        val favorite = full().getValue("favorites") as JsonObject
        val add = favorite.getValue("add") as JsonObject
        val remove = favorite.getValue("remove") as JsonObject
        val addPreflight = (add.getValue("preflight") as JsonObject).getValue("request") as JsonObject
        val removeMutation = remove.getValue("mutate") as JsonObject
        val removeMutationUri = JsonObject(removeMutation.filterKeys { it in setOf("origin", "path", "query", "queryEncoding") })
        val literalCollision = JsonArray(listOf(literalSegment("favorites"), literalSegment("2")))
        val typedCollision = JsonArray(listOf(literalSegment("favorites"), JsonObject(mapOf(
            "kind" to JsonPrimitive("binding"), "name" to JsonPrimitive("bookId"), "type" to JsonPrimitive("id")))))
        val preflightGet = JsonObject(addPreflight + mapOf("method" to JsonPrimitive("GET"), "body" to JsonNull,
            "path" to removeMutation.getValue("path")))
        val cases = listOf(
            replace(full(), listOf("favorites", "add", "mutate", "path"), literalCollision),
            replace(full(), listOf("favorites", "add", "mutate", "path"), typedCollision),
            replace(full(), listOf("favorites", "remove", "mutate", "path"), addPreflight.getValue("path")),
            replace(full(), listOf("favorites", "add", "preflight", "request"), preflightGet),
            replace(full(), listOf("favorites", "add", "preflight", "request", "referrer"), removeMutationUri),
            replace(full(), listOf("favorites", "add", "preflight", "request", "redirects"), JsonArray(listOf(
                JsonObject(mapOf("method" to JsonPrimitive("GET"), "destination" to removeMutationUri))))),
            replace(full(), listOf("favorites", "remove", "mutate"), add.getValue("mutate")),
            replace(full(), listOf("favorites", "remove", "preflight"), add.getValue("preflight")),
        )
        cases.forEach { policy ->
            val fixture = signed(policy as JsonObject)
            assertEquals(HxpVerificationError.CAPABILITY_POLICY_VIOLATION,
                assertThrows(HxpVerificationException::class.java) { verifier(fixture).verify(fixture.bytes) }.error)
        }
    }

    @Test fun onlyEquivalentCompleteFavoritesReadStateAndVerifyGrammarsMayShareSurface() {
        val read = (full().getValue("favorites") as JsonObject).getValue("read") as JsonObject
        var equivalent: JsonElement = full()
        listOf("add", "remove").forEach { action ->
            listOf("stateRead", "verifyRead").forEach { stage ->
                equivalent = replace(equivalent, listOf("favorites", action, stage), read)
            }
        }
        val positive = signed(equivalent as JsonObject)
        assertNotNull(verifier(positive).verify(positive.bytes).sourcePolicy)
        val mismatches = listOf(
            replace(equivalent, listOf("favorites", "add", "verifyRead", "decode"), JsonPrimitive("auto")),
            replace(equivalent, listOf("favorites", "add", "verifyRead", "queryEncoding"), JsonPrimitive("gb18030")),
            replace(equivalent, listOf("favorites", "add", "verifyRead", "query"), JsonArray(emptyList())),
            replace(equivalent, listOf("favorites", "add", "verifyRead", "path", "1", "name"), JsonPrimitive("bookId")).let {
                replace(it, listOf("favorites", "add", "verifyRead", "path", "1", "type"), JsonPrimitive("id"))
            },
        )
        mismatches.forEach { policy ->
            val fixture = signed(policy as JsonObject)
            assertEquals(HxpVerificationError.CAPABILITY_POLICY_VIOLATION,
                assertThrows(HxpVerificationException::class.java) { verifier(fixture).verify(fixture.bytes) }.error)
        }
    }

    @Test fun disjointActionAndPositiveIntegerSegmentFamiliesRemainAdmissible() {
        val action = JsonObject(mapOf("kind" to JsonPrimitive("binding"), "name" to JsonPrimitive("action"), "type" to JsonPrimitive("action")))
        val policy = replace(full(), listOf("favorites", "add", "mutate", "path"),
            JsonArray(listOf(literalSegment("favorites"), action))) as JsonObject
        val fixture = signed(policy)
        assertNotNull(verifier(fixture).verify(fixture.bytes).sourcePolicy)
    }

    @Test fun authorizationInsertionRequiresAuthenticatedSignatureNotExactUnsignedIntegrity() {
        val vector = vectors.first { (it as JsonObject)["name"] == JsonPrimitive("synthetic-header-slot") } as JsonObject
        val headerPolicy = JsonObject(materialize(vector) + ("home" to JsonNull))
        val signedArchive = signed(headerPolicy)
        val authenticated = verifier(signedArchive).verify(signedArchive.bytes)
        assertEquals("authorization", authenticated.sourcePolicy?.favorites?.add?.mutate?.headers?.single()?.name)
        val unsignedArchive = unsigned(headerPolicy)
        val unsignedVerifier = HxpArchiveVerifier(InMemoryPublisherKeyStore(emptyList()), host)
        assertEquals(HxpVerificationError.CAPABILITY_POLICY_VIOLATION,
            assertThrows(HxpVerificationException::class.java) { unsignedVerifier.verify(unsignedArchive.bytes) }.error)
        // Exact local consent does not promote an unsigned package into the signed-header allowance.
        val trust = PackageTrustRegistry(Files.createTempDirectory("unsigned-authorization-trust").toFile(), host)
        val installer = newInstaller(Files.createTempDirectory("unsigned-authorization-install").toFile(), unsignedVerifier, trust)
        assertEquals(HxpVerificationError.CAPABILITY_POLICY_VIOLATION,
            assertThrows(HxpVerificationException::class.java) { installer.prepare(unsignedArchive.writeToTemporaryFile()) }.error)
        val ordinarySlot = replace(headerPolicy, listOf("favorites", "add", "mutate", "headers", "0", "name"), JsonPrimitive("X-CSRF")) as JsonObject
        assertNotNull(unsignedVerifier.verify(unsigned(ordinarySlot).bytes).sourcePolicy)
    }

    private fun literalSegment(value: String): JsonObject = JsonObject(mapOf("kind" to JsonPrimitive("literal"), "value" to JsonPrimitive(value)))

    private fun remove(value: JsonElement, path: List<String>): JsonElement {
        val key = path.first()
        return when (value) {
            is JsonObject -> if (path.size == 1) JsonObject(value - key)
                else JsonObject(value + (key to remove(value.getValue(key), path.drop(1))))
            is JsonArray -> if (path.size == 1) JsonArray(value.filterIndexed { index, _ -> index != key.toInt() })
                else JsonArray(value.mapIndexed { index, item -> if (index == key.toInt()) remove(item, path.drop(1)) else item })
            else -> error("Non-container fixture path")
        }
    }

    private fun replace(value: JsonElement, path: List<String>, replacement: JsonElement): JsonElement {
        if (path.isEmpty()) return replacement
        val key = path.first()
        return when (value) {
            is JsonObject -> JsonObject(value + (key to if (path.size == 1) replacement else replace(value.getValue(key), path.drop(1), replacement)))
            is JsonArray -> JsonArray(value.mapIndexed { index, item ->
                if (index == key.toInt()) replace(item, path.drop(1), replacement) else item
            })
            else -> error("Non-container fixture path")
        }
    }
}
