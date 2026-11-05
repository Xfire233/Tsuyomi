/*
 * SPDX-FileCopyrightText: 2026 Tsuyomi Contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package org.tsuyomi.source.extensionmanager

import java.util.concurrent.CancellationException
import kotlinx.coroutines.*
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test
import org.tsuyomi.core.network.*
import org.tsuyomi.shared.model.BookIdentity
import org.tsuyomi.shared.sourcecontract.*

/** Reserved .example origins and isolated fake transport only; NEVER live-site grants. */
class SourceFavoriteWriteExecutionTest {
    @Test fun addAndRemoveRequireIndependentFreshReadbackAndNativeSlots() = runBlocking {
        for (desired in listOf(true, false)) {
            val h = Harness(desired)
            val result = h.execute() as SourceFavoriteWriteResult.Confirmed
            assertTrue(result.changed); assertEquals(desired, result.observedPresent)
            assertEquals(1, h.accepts); assertEquals(1, h.mutations)
            assertEquals(2, h.parserRequests.size)
            assertNotEquals(h.parserRequests[0].getValue("requestId"), h.parserRequests[1].getValue("requestId"))
            assertTrue(h.parserRequests.none { it.toString().contains("native-secret") })
            assertTrue(h.bodies.last { it != null }!!.contains("csrf=native-secret"))
            assertTrue(h.headers.any { it["Content-Type"]?.startsWith("multipart/form-data; boundary=tsuyomi-") == true })
            assertSame(result, h.settled)
            assertEquals(h.lease.requestId, result.requestId)
        }
    }
    @Test fun alreadyDesiredSkipsPreflightMutationAndAcceptance() = runBlocking {
        val h = Harness(); h.present = true
        val result = h.execute() as SourceFavoriteWriteResult.Confirmed
        assertFalse(result.changed); assertEquals(1, h.urls.size); assertEquals(0, h.accepts); assertEquals(0, h.mutations)
    }
    @Test fun tokenCannotResumeOrRepeatAnAcceptedOperation() = runBlocking {
        val h = Harness(); h.execute()
        failure(SourceFailureCodeV1.CANCELLED) { h.execute() }
        assertEquals(1, h.mutations); assertEquals(1, h.settlements)
        try { h.lease.directActionToken({ true }, {}); fail("Terminal operation reminted a token") } catch (_: IllegalStateException) { }
    }
    @Test fun wrongBookDesiredPackageOrUnsignedIdentityNeverReachesTransport() = runBlocking {
        val wrongBook = Harness()
        failure(SourceFailureCodeV1.CANCELLED) { wrongBook.execute(BookIdentity.Remote(projectionSource, "other-book")) }
        assertTrue(wrongBook.urls.isEmpty()); assertEquals(0, wrongBook.accepts)
        val wrongDesired = Harness()
        failure(SourceFailureCodeV1.CANCELLED) { wrongDesired.executor.execute(wrongDesired.book, false, wrongDesired.token, wrongDesired.gateway, wrongDesired.grant) }
        assertTrue(wrongDesired.urls.isEmpty())
        val wrongPackage = Harness(leaseDigest = "f".repeat(64))
        failure(SourceFailureCodeV1.CANCELLED) { wrongPackage.execute() }
        assertTrue(wrongPackage.urls.isEmpty())
        val unsignedPolicy = JsonObject(projectionPolicy() + ("home" to JsonNull))
        val fixture = unsignedFixture(sourceId = projectionSource, networkOrigin = "https://source.example", hostApiMinInclusive = "1.4.0",
            indexedAssets = mapOf(SourcePolicyV1.ASSET_PATH to unsignedPolicy.toString().encodeToByteArray()))
        val unsignedPackage = HxpArchiveVerifier(InMemoryPublisherKeyStore(emptyList()), SemanticVersion.parse("1.4.0")).verify(fixture.bytes)
        val unsigned = Harness(packageOverride = unsignedPackage)
        failure(SourceFailureCodeV1.CANCELLED) { unsigned.execute() }
        assertTrue(unsigned.urls.isEmpty()); assertEquals(0, unsigned.accepts)
    }
    @Test fun incompleteWrongAccountWrongBookAndExtraFieldProofNeverMutate() = runBlocking {
        val changes: List<(JsonObject) -> JsonObject> = listOf(
            { JsonObject(it + mapOf("complete" to JsonPrimitive(false), "observedPresent" to JsonNull, "recordId" to JsonNull)) },
            { JsonObject(it + ("accountId" to JsonPrimitive("other-account"))) },
            { JsonObject(it + ("bookId" to JsonPrimitive("other-book"))) },
            { JsonObject(it + ("success" to JsonPrimitive(true))) },
        )
        changes.forEach { change ->
            val h = Harness(); h.proofChange = change
            try { h.execute(); fail("Unproved state accepted") } catch (_: SourceProjectionException) { }
            assertEquals(0, h.accepts); assertEquals(0, h.mutations); assertEquals(1, h.urls.size)
        }
    }
    @Test fun ambiguousPreflightDuplicateJsonWrongIdentityStatusAndMediaNeverMutate() = runBlocking {
        for (raw in listOf("""{"token":"a","token":"b","book":"book","account":"account"}""",
            """{"token":"native-secret","book":"other","account":"account"}""",
            """{"token":"native-secret","book":"book","account":"other"}""")) {
            val h = Harness(); h.preflight = raw
            failure(SourceFailureCodeV1.MALFORMED) { h.execute() }
            assertEquals(0, h.accepts); assertEquals(0, h.mutations)
        }
        val media = Harness(); media.preflightMedia = "text/html"
        failure(SourceFailureCodeV1.MALFORMED) { media.execute() }; assertEquals(0, media.mutations)
        val status = Harness(); status.preflightStatus = 403
        failure(SourceFailureCodeV1.MALFORMED) { status.execute() }; assertEquals(0, status.mutations)
    }
    @Test fun changedAuthorityBeforeAcceptanceRetiresTokenWithoutMutation() = runBlocking {
        val h = Harness(); h.afterPreflight = { h.live = false }
        failure(SourceFailureCodeV1.CANCELLED) { h.execute() }
        assertEquals(0, h.mutations); assertEquals(0, h.accepts)
        h.live = true
        failure(SourceFailureCodeV1.CANCELLED) { h.execute() }
    }
    @Test fun explicitAcceptanceRejectionSettlesRetiredWithoutPostAndCannotReplay() = runBlocking {
        val h = Harness(policy = projectionJsonFavoritePolicy()); h.accept = { false }
        failure(SourceFailureCodeV1.CANCELLED) { h.execute() }
        assertEquals(1, h.accepts)
        assertEquals(0, h.mutations)
        assertFalse(h.methods.contains(NetworkMethod.POST))
        assertEquals(1, h.settlements)
        assertNull(h.settled)
        val requests = h.urls.size
        failure(SourceFailureCodeV1.CANCELLED) { h.execute() }
        assertEquals(requests, h.urls.size)
        assertEquals(1, h.settlements)
    }

    @Test fun unexpectedAcceptanceCallbackFailureRemainsUnresolvedWithoutPostOrReplay() = runBlocking {
        val h = Harness(policy = projectionJsonFavoritePolicy()); h.accept = { throw IllegalStateException("Acceptance commit acknowledgement unavailable") }
        val result = h.execute() as SourceFavoriteWriteResult.Unresolved
        assertEquals(SourceFavoriteUnresolvedReason.TRANSPORT_UNCERTAIN, result.reason)
        assertEquals(0, h.mutations)
        assertFalse(h.methods.contains(NetworkMethod.POST))
        assertSame(result, h.settled)
        assertEquals(1, h.settlements)
        val requests = h.urls.size
        failure(SourceFailureCodeV1.CANCELLED) { h.execute() }
        assertEquals(requests, h.urls.size)
        assertEquals(1, h.settlements)
    }

    @Test fun changedAuthorityDuringAcceptanceIsUnresolvedAndNeverUsesReplacementCredentials() = runBlocking {
        val h = Harness(); h.accept = { h.live = false; true }
        val result = h.execute() as SourceFavoriteWriteResult.Unresolved
        assertEquals(SourceFavoriteUnresolvedReason.IDENTITY_CHANGED, result.reason)
        assertEquals(1, h.accepts); assertEquals(0, h.mutations); assertSame(h.lease, result.lease)
    }
    @Test fun mutationTimeoutAndRedirectAreUnresolvedWithoutReplayOrReadback() = runBlocking {
        val timeout = Harness(); timeout.mutate = { throw HostNetworkException(HostNetworkError.TIMEOUT) }
        val result = timeout.execute() as SourceFavoriteWriteResult.Unresolved
        assertEquals(SourceFavoriteUnresolvedReason.TRANSPORT_UNCERTAIN, result.reason)
        assertEquals(1, timeout.mutations); assertEquals(1, timeout.parserRequests.size)
        val redirect = Harness(); redirect.mutationRedirect = true
        assertTrue(redirect.execute() is SourceFavoriteWriteResult.Unresolved)
        assertEquals(1, redirect.mutations); assertEquals(3, redirect.urls.size)
    }
    @Test fun contradictoryOrIncompleteReadbackNeverConfirmsAcceptedMutation() = runBlocking {
        val contradictory = Harness(); contradictory.mutate = { }
        assertEquals(SourceFavoriteUnresolvedReason.CONTRADICTORY_READBACK,
            (contradictory.execute() as SourceFavoriteWriteResult.Unresolved).reason)
        val incomplete = Harness(); incomplete.proofChange = { root ->
            if (incomplete.mutations == 0) root else JsonObject(root + mapOf("observedPresent" to JsonNull, "recordId" to JsonNull, "complete" to JsonPrimitive(false)))
        }
        assertEquals(SourceFavoriteUnresolvedReason.STATE_UNPROVED,
            (incomplete.execute() as SourceFavoriteWriteResult.Unresolved).reason)
        assertEquals(1, incomplete.mutations)
    }
    @Test fun cancellationBeforeAcceptanceSettlesCancelledAndCannotResume() = runBlocking {
        val h = Harness(); val entered = CompletableDeferred<Unit>()
        h.beforeParse = { entered.complete(Unit); awaitCancellation() }
        val job = async { h.execute() }; entered.await(); job.cancelAndJoin()
        assertEquals(0, h.mutations); assertNull(h.settled); assertEquals(1, h.settlements)
        failure(SourceFailureCodeV1.CANCELLED) { h.execute() }
    }
    @Test fun cancellationAfterAcceptanceSettlesCapturedUnresolvedWithoutRetry() = runBlocking {
        val h = Harness(); val entered = CompletableDeferred<Unit>()
        h.mutate = { entered.complete(Unit); awaitCancellation() }
        val job = async { h.execute() }; entered.await(); job.cancelAndJoin()
        val result = h.settled as SourceFavoriteWriteResult.Unresolved
        assertEquals(SourceFavoriteUnresolvedReason.CANCELLED_AFTER_ACCEPT, result.reason)
        assertSame(h.lease, result.lease); assertEquals(1, h.mutations)
        failure(SourceFailureCodeV1.CANCELLED) { h.execute() }
    }
    @Test fun wholeDecisionThroughReadbackHoldsSharedOrdinaryRequestLane() = runBlocking {
        val h = Harness(); val entered = CompletableDeferred<Unit>(); val release = CompletableDeferred<Unit>()
        h.beforeParse = { if (h.mutations == 1) { entered.complete(Unit); release.await() } }
        val write = async { h.execute() }; entered.await()
        val ordinary = async { h.gateway.request(h.grant, SourceNetworkRequest("https://source.example/unrelated", NetworkMethod.GET, cache = NetworkCacheMode.NETWORK_ONLY)) }
        kotlinx.coroutines.yield()
        assertFalse(ordinary.isCompleted); assertFalse(h.urls.any { it.endsWith("/unrelated") })
        release.complete(Unit); write.await(); ordinary.await()
        assertTrue(h.urls.last().endsWith("/unrelated"))
    }
    @Test fun freshRecordBindingIsNativeAndMissingRecordFailsBeforeAcceptance() = runBlocking {
        val policy = withRecordBinding(projectionPolicy())
        val missing = Harness(policy = policy)
        failure(SourceFailureCodeV1.MALFORMED) { missing.execute() }; assertEquals(0, missing.mutations)
        val remove = Harness(false, policy)
        assertTrue(remove.execute() is SourceFavoriteWriteResult.Confirmed)
        assertTrue(remove.bodies.any { it?.contains("record=record") == true }); assertEquals(1, remove.mutations)
    }
    @Test fun authorizationSlotDoesNotExtendOrdinaryHeaderOrNetworkPermissions() = runBlocking {
        val h = Harness(policy = authorizationPolicy(projectionPolicy()))
        assertTrue(h.execute() is SourceFavoriteWriteResult.Confirmed)
        assertTrue(h.headers.any { it["authorization"] == "Bearer native-secret" })
        val before = h.urls.size
        try {
            h.gateway.request(h.grant, SourceNetworkRequest("https://source.example/unrelated", NetworkMethod.GET,
                headers = mapOf("Authorization" to "Bearer native-secret"), cache = NetworkCacheMode.NETWORK_ONLY))
            fail("Native Authorization escaped into ordinary API")
        } catch (error: HostNetworkException) { assertEquals(HostNetworkError.HEADER_DISALLOWED, error.error) }
        try {
            h.gateway.request(h.grant, SourceNetworkRequest("https://source.example/favorite-add", NetworkMethod.GET, cache = NetworkCacheMode.NETWORK_ONLY))
            fail("Alternate-method reserved surface bypass")
        } catch (_: HostNetworkException) { }
        assertEquals(before, h.urls.size)
    }
    @Test fun pagedStateAndReadbackRequireFullExhaustionSameObservationAccountsAndFreshLineages() = runBlocking {
        val h = indexHarness()
        val result = h.execute() as SourceFavoriteWriteResult.Confirmed
        assertTrue(result.changed); assertEquals(1, h.mutations)
        val stateUrls = h.urls.filter { java.net.URI(it).path.startsWith("/favorites/") }
        assertEquals(listOf("https://source.example/favorites/1", "https://source.example/favorites/2?cursor=next",
            "https://source.example/favorites/1", "https://source.example/favorites/2?cursor=next"), stateUrls)
    }
    @Test fun partialDuplicateAndWrongAccountIndexesNeverInferAbsenceOrMutate() = runBlocking {
        for (failureMode in listOf("partial", "duplicate", "account")) {
            val h = indexHarness(failureMode)
            failure(SourceFailureCodeV1.MALFORMED) { h.execute() }
            assertEquals(0, h.accepts); assertEquals(0, h.mutations)
        }
    }
    @Test fun wholeDeadlineIncludesStateParserAcceptanceAndReadbackWithoutLaneRetention() = runBlocking {
        val before = Harness(deadlineMillis = 100)
        before.beforeParse = { awaitCancellation() }
        failure(SourceFailureCodeV1.CAPPED) { before.execute() }
        assertEquals(0, before.accepts); assertEquals(0, before.mutations)
        val acceptance = Harness(deadlineMillis = 100)
        acceptance.accept = { awaitCancellation() }
        assertEquals(SourceFavoriteUnresolvedReason.TRANSPORT_UNCERTAIN,
            (acceptance.execute() as SourceFavoriteWriteResult.Unresolved).reason)
        assertEquals(0, acceptance.mutations)
        val after = Harness(deadlineMillis = 100)
        after.beforeParse = { if (after.mutations == 1) awaitCancellation() }
        assertEquals(SourceFavoriteUnresolvedReason.TRANSPORT_UNCERTAIN,
            (after.execute() as SourceFavoriteWriteResult.Unresolved).reason)
        assertEquals(1, after.mutations)
        // The timed-out whole sequence releases the shared lane; logout/replacement is not queued
        // behind a retained 1000-page writer or suspended parser/acceptance callback.
        after.gateway.request(after.grant, SourceNetworkRequest("https://source.example/unrelated", NetworkMethod.GET, cache = NetworkCacheMode.NETWORK_ONLY))
        assertTrue(after.urls.last().endsWith("/unrelated"))
    }

    @Test fun credentialModeUsesExactOpaqueBookTokenAndBodylessDesiredStateMutation() = runBlocking {
        for (desired in listOf(true, false)) {
            val h = Harness(desired, credentialPolicy(), accountId = null, bookId = "123.html")
            val result = h.execute() as SourceFavoriteWriteResult.Confirmed
            assertNull(result.accountId); assertTrue(result.changed); assertEquals(desired, result.observedPresent)
            assertEquals(1, h.accepts); assertEquals(1, h.mutations); assertSame(result, h.settled)
            assertEquals(listOf(NetworkMethod.GET, NetworkMethod.POST, NetworkMethod.POST, NetworkMethod.GET), h.methods)
            assertEquals("https://source.example/detail/123.html", h.urls[1])
            val contentType = h.headers[1].entries.single { it.key.equals("Content-Type", true) }.value
            assertTrue(contentType.startsWith("multipart/form-data; boundary=tsuyomi-"))
            val boundary = contentType.substringAfter("boundary=")
            assertEquals("--$boundary\r\nContent-Disposition: form-data; name=\"plxf\"\r\n\r\ngetAuthToken\r\n--$boundary--\r\n", h.bodies[1])
            assertEquals(List(4) { "https://source.example/" }, h.referrers)
            assertEquals("https://source.example/inc/mem_favorite.php", h.urls[2])
            assertNull(h.bodies[2]); assertFalse(h.headers[2].keys.any { it.equals("Content-Type", true) })
            assertEquals("native-secret", h.headers[2]["authorization"])
            assertTrue(h.parserRequests.all { it["accountId"] == JsonNull && !it.toString().contains("native-secret") })
            assertNotEquals(h.parserRequests[0]["requestId"], h.parserRequests[1]["requestId"])
        }
    }

    @Test fun nullAccountCannotEnterDefaultStablePolicy() = runBlocking {
        val h = Harness(accountId = null)
        failure(SourceFailureCodeV1.MALFORMED) { h.execute() }
        assertTrue(h.urls.isEmpty()); assertEquals(0, h.accepts); assertEquals(1, h.settlements)
    }

    @Test fun nonpagedStatesRequireSameResponseAuthenticationCompleteListAndExactRealOrNullAccount() = runBlocking {
        for (credential in listOf(false, true)) {
            for (mode in listOf("anonymous", "partial", "account", "target")) {
                val h = if (credential) Harness(false, credentialPolicy(), accountId = null) else Harness(false)
                when (mode) {
                    "anonymous" -> h.accountAuthenticated = false
                    "partial" -> h.listComplete = false
                    "account" -> h.observedAccount = "invented-or-replacement"
                    "target" -> h.listTarget = "other-book"
                }
                if (mode == "account") h.proofChange = { JsonObject(it + ("accountId" to JsonPrimitive(h.lease.accountId))) }
                failure(SourceFailureCodeV1.MALFORMED) { h.execute() }
                assertEquals(0, h.accepts); assertEquals(0, h.mutations); assertEquals(1, h.urls.size)
            }
        }
    }

    @Test fun credentialAuthorityRetirementBeforeAndAfterAcceptanceNeverBorrowsReplacement() = runBlocking {
        val before = Harness(policy = credentialPolicy(), accountId = null)
        before.afterPreflight = { before.currentAuthority = "replacement" }
        failure(SourceFailureCodeV1.CANCELLED) { before.execute() }
        assertEquals(0, before.accepts); assertEquals(0, before.mutations)
        val after = Harness(policy = credentialPolicy(), accountId = null)
        after.accept = { after.currentAuthority = "replacement"; true }
        val result = after.execute() as SourceFavoriteWriteResult.Unresolved
        assertEquals(SourceFavoriteUnresolvedReason.IDENTITY_CHANGED, result.reason)
        assertSame(after.lease, result.lease); assertNull(result.accountId); assertEquals(0, after.mutations)
        assertSame(result, after.settled)
        val requestsAfterRetirement = after.urls.size
        // Retired custody may cancel admission before the terminal token's typed rejection.
        // Either denial must leave the original unresolved settlement intact without more work.
        try { after.execute(); fail("Retired action resumed") }
        catch (_: CancellationException) { }
        catch (error: SourceProjectionException) { assertEquals(SourceFailureCodeV1.CANCELLED, error.code) }
        assertEquals(requestsAfterRetirement, after.urls.size)
        assertEquals(1, after.accepts); assertEquals(0, after.mutations)
        assertEquals(1, after.settlements); assertSame(result, after.settled)
    }

    @Test fun sharedPublicBookGetRequiresNativeContextAndCannotAuthorizeOrdinaryPostOrForeignBook() = runBlocking {
        val h = Harness(policy = credentialPolicy(), accountId = null, bookId = "123")
        val built = SourceNetworkRequest("https://source.example/detail/123.html", NetworkMethod.GET,
            headers = mapOf("Accept" to "text/html,application/xhtml+xml"), decode = DecodeMode.AUTO,
            cache = NetworkCacheMode.NETWORK_ONLY, referrerUrl = "https://source.example/")
        val context = requireNotNull(h.reads.builtContext(SourcePolicyNativeReadOperation.DETAIL, built,
            mapOf(SourcePolicyBindingName.BOOK_ID to "123")))
        h.gateway.request(h.grant, built, protectedContext = context)
        val aliasBuilt = built.copy(url = "https://source.example/detail/123.html.html")
        val aliasContext = requireNotNull(h.reads.builtContext(SourcePolicyNativeReadOperation.DETAIL, aliasBuilt,
            mapOf(SourcePolicyBindingName.BOOK_ID to "123.html")))
        h.gateway.request(h.grant, aliasBuilt, protectedContext = aliasContext)
        assertEquals(listOf(built.url, aliasBuilt.url), h.urls)
        val egress = h.urls.size
        val preflight = built.copy(url = "https://source.example/detail/123", method = NetworkMethod.POST,
            headers = emptyMap(), decode = DecodeMode.UTF8, form = mapOf("plxf" to "getAuthToken"))
        for (request in listOf(built, aliasBuilt, built.copy(url = preflight.url), preflight,
            preflight.copy(url = built.url, referrerUrl = null),
            built.copy(method = NetworkMethod.POST, url = "https://source.example/inc/mem_favorite.php",
                headers = mapOf("Authorization" to "borrowed")))) {
            try { h.gateway.request(h.grant, request); fail("Ordinary request escaped native favorite custody") }
            catch (_: HostNetworkException) { }
        }
        for (request in listOf(preflight, built.copy(url = preflight.url), built.copy(referrerUrl = null),
            built.copy(referrerUrl = "https://source.example/arbitrary"),
            built.copy(url = "https://source.example/detail/other.html"))) {
            try { h.gateway.request(h.grant, request, protectedContext = context); fail("Borrowed native read context") }
            catch (_: HostNetworkException) { }
        }
        for (request in listOf(built, preflight.copy(url = built.url))) {
            try { h.gateway.request(h.grant, request, protectedContext = aliasContext); fail("Opaque suffix alias borrowed public GET custody") }
            catch (_: HostNetworkException) { }
        }
        assertEquals(egress, h.urls.size); assertEquals(0, h.mutations)
    }

    @Test fun sharedJsonPreflightRemainsPrivateAndRemoveEncodesOneFreshRecordExactlyOnce() = runBlocking {
        for (desired in listOf(true, false)) {
            val h = Harness(desired, projectionJsonFavoritePolicy())
            h.recordId = "row%[]&+"
            val result = h.execute() as SourceFavoriteWriteResult.Confirmed
            assertTrue(result.changed); assertEquals(1, h.accepts); assertEquals(1, h.mutations)
            assertEquals(listOf(NetworkMethod.GET, NetworkMethod.GET, NetworkMethod.POST, NetworkMethod.GET), h.methods)
            assertEquals(h.urls[0], h.urls[1]); assertEquals(h.urls[0], h.urls[3])
            assertEquals("application/json", h.headers[0].entries.single { it.key.equals("Accept", true) }.value)
            assertFalse(h.headers[1].keys.any { it.equals("Accept", true) })
            assertEquals(if (desired) "csrf=native-secret" else "csrf=native-secret&delfavorite=true&favorite%5B%5D=row%25%5B%5D%26%2B", h.bodies[2])
            assertEquals(2, h.parserRequests.size)
            assertNotEquals(h.parserRequests[0]["requestId"], h.parserRequests[1]["requestId"])
            assertTrue(h.parserRequests.none { it.toString().contains("native-secret") })
            failure(SourceFailureCodeV1.CANCELLED) { h.execute() }
            assertEquals(1, h.mutations)
        }
    }

    @Test fun sharedJsonReadFamilyNeverGivesOrdinaryOrBorrowedReadContextPrivatePreflightAuthority() = runBlocking {
        val h = Harness(policy = projectionJsonFavoritePolicy())
        val context = h.reads.context("favorites.read", null, 1)
        val response = h.gateway.request(h.grant, context.request, protectedContext = context)
        val public = SourceProjectionJsonCodec.safeView(h.reads.publicResponseRule(context), response)
        val variables = SourceProjectionJsonCodec.decode(requireNotNull(public.text)).getValue("Variables").jsonObject
        assertFalse(variables.containsKey("formhash"))
        assertEquals(JsonPrimitive("account"), variables["member_uid"])
        val count = h.urls.size
        val preflight = context.request.copy(headers = emptyMap())
        for (request in listOf(preflight, preflight.copy(method = NetworkMethod.HEAD),
            preflight.copy(url = "https://source.example/api/mobile/index.php?module=other"),
            preflight.copy(method = NetworkMethod.POST, form = mapOf("favorite[]" to "record")),
            preflight.copy(url = "https://source.example/favorite-remove"))) {
            try { h.gateway.request(h.grant, request); fail("Ordinary call entered reserved favorite custody") }
            catch (_: HostNetworkException) { }
        }
        try { h.gateway.request(h.grant, preflight, protectedContext = context); fail("Read context borrowed private no-Accept preflight") }
        catch (_: HostNetworkException) { }
        assertEquals(count, h.urls.size); assertEquals(0, h.accepts); assertEquals(0, h.mutations)
    }

    @Test fun exactUnsignedCredentialDeclarationsRemainReadableButNeverEnterAWriteSequence() = runBlocking {
        val policy = credentialPolicy()
        val fixture = unsignedFixture(sourceId = projectionSource, networkOrigin = "https://source.example", hostApiMinInclusive = "1.4.0",
            indexedAssets = mapOf(SourcePolicyV1.ASSET_PATH to policy.toString().encodeToByteArray()))
        val packageInfo = HxpArchiveVerifier(InMemoryPublisherKeyStore(emptyList()), SemanticVersion.parse("1.4.0")).verify(fixture.bytes)
        val h = Harness(packageOverride = packageInfo, accountId = null)
        val built = SourceNetworkRequest("https://source.example/detail/book.html", NetworkMethod.GET,
            headers = mapOf("Accept" to "text/html,application/xhtml+xml"), decode = DecodeMode.AUTO,
            cache = NetworkCacheMode.NETWORK_ONLY, referrerUrl = "https://source.example/")
        val context = requireNotNull(h.reads.builtContext(SourcePolicyNativeReadOperation.DETAIL, built,
            mapOf(SourcePolicyBindingName.BOOK_ID to "book")))
        h.gateway.request(h.grant, built, protectedContext = context)
        val reads = h.urls.size
        failure(SourceFailureCodeV1.CANCELLED) { h.execute() }
        assertEquals(reads, h.urls.size); assertEquals(0, h.accepts); assertEquals(0, h.mutations)
        assertTrue(h.parserRequests.isEmpty()); assertEquals(1, h.settlements); assertNull(h.settled)
    }

    private fun credentialPolicy(): JsonObject {
        val base = projectionPolicy("native-credential-favorite-toggle")
        val favorite = base.getValue("favorites").jsonObject
        val read = favorite.getValue("read").jsonObject
        val path = read.getValue("path").jsonArray
        val nonpaged = JsonObject(read + ("path" to JsonArray(path.dropLast(1) + JsonObject(mapOf(
            "kind" to JsonPrimitive("literal"), "value" to JsonPrimitive("1"))))))
        val changed = JsonObject(base + ("favorites" to JsonObject(favorite + ("read" to nonpaged))))
        return mapSequences(changed) { JsonObject(it + mapOf("stateRead" to nonpaged, "verifyRead" to nonpaged)) }
    }

    private fun indexHarness(failureMode: String? = null): Harness {
        val base = projectionPolicy()
        val read = base.getValue("favorites").jsonObject.getValue("read")
        val policy = mapSequences(base) { JsonObject(it + mapOf("stateRead" to read, "verifyRead" to read)) }
        val h = Harness(false, policy)
        h.parseOverride = { function, response, request ->
            val id = request.getValue("requestId").jsonPrimitive.content
            val page = java.net.URI(requireNotNull(response).finalUrl).path.substringAfterLast('/').toInt()
            when (function) {
                "parseFavoriteStateV1" -> projectionRoot("""{"sourceId":"$projectionSource","requestId":"$id","bookId":"book","accountId":"account","observedPresent":null,"recordId":null,"complete":false}""")
                "parseAccountV1" -> projectionRoot("""{"schemaVersion":1,"sourceId":"$projectionSource","requestId":"$id","state":"authenticated","account":{"id":${if (failureMode == "account") "null" else "\"account\""},"displayName":"Account"}}""")
                "parseFavoritesPageV1" -> {
                    val book = if (page == 1 || failureMode == "duplicate") "other" else "book"
                    val items = if (page == 1 || h.present) """[{"summary":${projectionSummary(book)},"recordId":"record-$book","metadataRevision":null}]""" else "[]"
                    val complete = page == 2 && failureMode != "partial"
                    projectionRoot("""{"schemaVersion":1,"sourceId":"$projectionSource","requestId":"$id","accountId":"account","topology":"flat","items":$items,"nextCursor":${if (complete) "null" else "\"next\""},"complete":$complete}""")
                }
                else -> error("Unexpected parser")
            }
        }
        return h
    }

    private class Harness(desired: Boolean = true, policy: JsonObject = projectionPolicy(), leaseDigest: String? = null,
        packageOverride: VerifiedHxpPackage? = null, deadlineMillis: Long = 120_000, accountId: String? = "account", bookId: String = "book") {
        val packageInfo = packageOverride ?: projectionPackage(policy)
        val native = SourceFavoriteNativePolicy(packageInfo.sourcePolicy)
        val reads = SourcePolicyReadExecution(packageInfo.sourcePolicy)
        val grant = SourceNetworkGrant(projectionSource, "1.0.0", projectionOrigins, SourceCookieMode.NONE, emptySet(),
            maxConcurrentRequests = 1, requestTimeoutMs = 1000, maxResponseBytes = 65536,
            protectedSurfaces = reads.surfaces, protectedReadRules = reads.grantedRules, protectedNativeRules = native.grantedRules)
        val book = BookIdentity.Remote(projectionSource, bookId)
        var present = !desired; var live = true; var accepts = 0; var mutations = 0; var settlements = 0
        var settled: SourceFavoriteWriteResult? = null
        private val credentialBound = packageInfo.sourcePolicy?.favorites?.writeIdentity != null
        private val mobileFavorite = packageInfo.sourcePolicy?.favorites?.read?.publicResponseView != null
        var preflight = when {
            credentialBound -> "<JinJing>native-secret</JinJing>"
            mobileFavorite -> buildJsonObject { put("Variables", buildJsonObject { put("formhash", "native-secret"); put("member_uid", "account") }) }.toString()
            else -> """{"token":"native-secret","book":"$bookId","account":"account"}"""
        }
        var preflightMedia = if (credentialBound) "text/html" else "application/json"
        var preflightStatus = 200; var mutationRedirect = false
        var observedAccount: String? = accountId
        var accountAuthenticated = true
        var listComplete = true
        var listTarget = bookId
        var recordId = "record"
        var currentAuthority = "native-authority"
        var afterPreflight: suspend () -> Unit = {}
        var accept: suspend () -> Boolean = { true }
        var mutate: suspend () -> Unit = { present = desired }
        var beforeParse: suspend () -> Unit = {}
        var proofChange: (JsonObject) -> JsonObject = { it }
        var parseOverride: (suspend (String, SourceNetworkResponse?, JsonObject) -> JsonObject?)? = null
        val urls = mutableListOf<String>(); val bodies = mutableListOf<String?>(); val headers = mutableListOf<Map<String, String>>()
        val methods = mutableListOf<NetworkMethod>()
        val referrers = mutableListOf<String?>()
        val parserRequests = mutableListOf<JsonObject>()
        val transport = HostHttpTransport { request ->
            urls.add(request.url.toString()); bodies.add(request.body?.decodeToString()); headers.add(request.headers.toMap())
            methods.add(request.method)
            referrers.add(request.referrer?.toString())
            when {
                mobileFavorite && request.url.path == "/api/mobile/index.php" -> {
                    if (request.headers.keys.none { it.equals("Accept", true) }) afterPreflight()
                    HostHttpResponse(preflightStatus, request.url, HostResponseHeaders.of("content-type" to preflightMedia), preflight.encodeToByteArray())
                }
                request.url.path.endsWith("-preflight") || request.method == NetworkMethod.POST && request.url.path.startsWith("/detail/") -> {
                    afterPreflight(); HostHttpResponse(preflightStatus, request.url, HostResponseHeaders.of("content-type" to preflightMedia), preflight.encodeToByteArray())
                }
                request.url.path.startsWith("/favorite-") || request.url.path == "/inc/mem_favorite.php" -> {
                    mutations++; assertEquals(1, accepts); mutate()
                    HostHttpResponse(if (mutationRedirect) 302 else 200, request.url,
                        if (mutationRedirect) HostResponseHeaders.of("location" to "/unrelated") else HostResponseHeaders.empty(), byteArrayOf())
                }
                else -> HostHttpResponse(200, request.url, HostResponseHeaders.of("content-type" to "text/html"), "fresh-state".encodeToByteArray())
            }
        }
        val gateway = HostNetworkGateway(transport, nativeSingleHandoff = HostNativeSingleHandoffTransport { request ->
            requireNotNull(request.nativeAcceptance).invoke()
            transport.execute(request)
        }, nativeCookieAuthorityKey = javax.crypto.spec.SecretKeySpec(ByteArray(32) { 1 }, "HmacSHA256"))
        val lease = SourceFavoriteWriteLease(projectionSource, bookId, accountId, desired, leaseDigest ?: packageInfo.packageSha256,
            packageInfo.manifest.version.original, requireNotNull(packageInfo.effectiveGrantFingerprint), 1, 1, "native-authority",
            nativeCookieCustody = if (credentialBound) gateway.captureCookieCustody(grant, "favorites.read",
                reads.context("favorites.read", null, 1).request.url, allowResponseEvolution = credentialBound) else null)
        val token = lease.directActionToken({ accepts++; accept() }, { settlements++; settled = it })
        val executor = SourceFavoriteWriteExecution(packageInfo, native, {
            if (!live || !it.matchesCredentialAuthority(currentAuthority)) throw SourceProjectionException(SourceFailureCodeV1.CANCELLED)
        },
            parser@ { function, response, request ->
                parseOverride?.invoke(function, response, request)?.let { return@parser it }
                if (mobileFavorite) assertFalse(SourceProjectionJsonCodec.decode(requireNotNull(response?.text)).getValue("Variables").jsonObject.containsKey("formhash"))
                else assertEquals("fresh-state", response?.text)
                val id = request.getValue("requestId")
                val account = observedAccount?.let(::JsonPrimitive) ?: JsonNull
                when (function) {
                    "parseAccountV1" -> projectionRoot("""{"schemaVersion":1,"sourceId":"$projectionSource","requestId":$id,"state":"${if (accountAuthenticated) "authenticated" else "anonymous"}","account":${if (accountAuthenticated) """{"id":$account,"displayName":"Account"}""" else "null"}}""")
                    "parseFavoritesPageV1" -> projectionRoot("""{"schemaVersion":1,"sourceId":"$projectionSource","requestId":$id,"accountId":$account,"topology":"flat","items":${if (present) """[{"summary":${projectionSummary(listTarget)},"recordId":${JsonPrimitive(recordId)},"metadataRevision":null}]""" else "[]"},"nextCursor":${if (listComplete) "null" else "\"next\""},"complete":$listComplete}""")
                    "parseFavoriteStateV1" -> {
                        beforeParse(); parserRequests.add(request)
                        proofChange(JsonObject(mapOf("sourceId" to JsonPrimitive(projectionSource), "requestId" to id,
                            "bookId" to JsonPrimitive(bookId), "accountId" to account, "observedPresent" to JsonPrimitive(present),
                            "recordId" to if (present) JsonPrimitive(recordId) else JsonNull, "complete" to JsonPrimitive(true))))
                    }
                    else -> error("Unexpected parser")
                }
            }, deadlineMillis = deadlineMillis)
        suspend fun execute(book: BookIdentity.Remote = this.book) = executor.execute(book, lease.desiredPresent, token, gateway, grant)
    }
    private suspend fun failure(code: SourceFailureCodeV1, block: suspend () -> Unit) {
        try { block(); fail("Expected failure $code") } catch (error: SourceProjectionException) { assertEquals(code, error.code) }
    }
    private fun mapSequences(policy: JsonObject, change: (JsonObject) -> JsonObject): JsonObject {
        val favorites = policy.getValue("favorites").jsonObject
        return JsonObject(policy + ("favorites" to JsonObject(favorites + listOf("add", "remove").associateWith { change(favorites.getValue(it).jsonObject) })))
    }
    private fun withRecordBinding(policy: JsonObject) = mapSequences(policy) { sequence ->
        val mutate = sequence.getValue("mutate").jsonObject; val body = mutate.getValue("body").jsonObject
        val field = JsonObject(mapOf("name" to JsonPrimitive("record"), "value" to JsonObject(mapOf("kind" to JsonPrimitive("binding"), "name" to JsonPrimitive("recordId"), "type" to JsonPrimitive("id")))))
        JsonObject(sequence + ("mutate" to JsonObject(mutate + ("body" to JsonObject(body + ("fields" to JsonArray(body.getValue("fields").jsonArray + field)))))))
    }
    private fun authorizationPolicy(policy: JsonObject) = mapSequences(policy) { sequence ->
        val mutate = sequence.getValue("mutate").jsonObject; val body = mutate.getValue("body").jsonObject
        val fields = body.getValue("fields").jsonArray.filter { it.jsonObject.getValue("name") != JsonPrimitive("csrf") }
        val header = JsonObject(mapOf("name" to JsonPrimitive("Authorization"), "prefix" to JsonPrimitive("Bearer "), "slot" to JsonPrimitive("csrf")))
        JsonObject(sequence + ("mutate" to JsonObject(mutate + mapOf("body" to JsonObject(body + ("fields" to JsonArray(fields))), "headers" to JsonArray(listOf(header))))))
    }
}
