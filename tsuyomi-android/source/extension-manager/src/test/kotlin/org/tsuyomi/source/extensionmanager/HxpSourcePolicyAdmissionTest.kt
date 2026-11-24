/*
 * SPDX-FileCopyrightText: 2026 Tsuyomi Contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package org.tsuyomi.source.extensionmanager

import java.io.File
import java.nio.file.Files
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test
import org.tsuyomi.shared.sourcecontract.SourceId

class HxpSourcePolicyAdmissionTest {
    private val host = SemanticVersion.parse("1.4.0")
    private val cases: JsonArray get() {
        val file = generateSequence(File(System.getProperty("user.dir"))) { it.parentFile }
            .map { File(it, "tsuyomi-protocol/fixtures/source/policy-cases.json") }.first { it.isFile }
        return Json.parseToJsonElement(file.readText()).jsonObject.getValue("cases").jsonArray
    }
    private fun materialize(vector: JsonObject): JsonObject {
        vector["value"]?.let { return it.jsonObject }
        val base = materialize(cases.single { it.jsonObject["name"] == vector.getValue("base") }.jsonObject)
        var result: JsonElement = base
        vector["changes"]?.jsonArray?.forEach { entry ->
            val patch = entry.jsonObject
            result = change(result, patch.getValue("path").jsonArray.map { it.jsonPrimitive.content },
                if (patch["remove"] == JsonPrimitive(true)) null else patch.getValue("value"))
        }
        return result.jsonObject
    }
    private fun change(root: JsonElement, path: List<String>, value: JsonElement?): JsonElement {
        if (path.isEmpty()) return requireNotNull(value)
        val key = path.first()
        return when (root) {
            is JsonObject -> if (path.size == 1 && value == null) JsonObject(root - key)
                else JsonObject(root + (key to if (path.size == 1) requireNotNull(value) else change(root.getValue(key), path.drop(1), value)))
            is JsonArray -> JsonArray(root.mapIndexed { index, item -> if (index == key.toInt()) change(item, path.drop(1), value) else item })
            else -> error("Invalid fixture path")
        }
    }
    private fun fixture(policy: JsonObject = projectionPolicy(), version: String = "1.0.0", minimum: String = "1.4.0") = signedFixture(
        sourceId = projectionSource, networkOrigin = "https://source.example", version = version, hostApiMinInclusive = minimum,
        home = buildJsonObject { put("enabled", true) }, indexedAssets = mapOf(SourcePolicyV1.ASSET_PATH to policy.toString().encodeToByteArray()))
    private fun verifier(fixture: SignedFixture, hostVersion: SemanticVersion = host) =
        HxpArchiveVerifier(InMemoryPublisherKeyStore(listOf(fixture.publisher)), hostVersion)

    @Test fun protocolVectorsEnterActualSignedArchiveAdmission() {
        for (entry in cases) {
            val vector = entry.jsonObject
            val context = vector["context"]?.jsonObject
            if (context?.get("signed") == JsonPrimitive(false)) continue
            val policy = materialize(vector)
            val minimum = context?.get("hostMinimum")?.jsonPrimitive?.content ?: "1.4.0"
            // These vectors test policy admission, including compatible packages that require a later host.
            val hostVersion = maxOf(HxpArchiveVerifier.SUPPORTED_HOST_API_VERSION, SemanticVersion.parse(minimum))
            val archive = signedFixture(sourceId = projectionSource, networkOrigin = "https://source.example",
                hostApiMinInclusive = minimum,
                home = buildJsonObject { put("enabled", context?.get("homeEnabled") != JsonPrimitive(false)) },
                remoteLibrary = buildJsonObject { put("read", context?.get("legacyRead") == JsonPrimitive(true)); put("writeOperations", JsonArray(emptyList())) },
                indexedAssets = mapOf(SourcePolicyV1.ASSET_PATH to policy.toString().encodeToByteArray()))
            val archiveVerifier = verifier(archive, hostVersion)
            val name = vector.getValue("name").jsonPrimitive.content
            if (vector["expect"] == JsonPrimitive("valid")) {
                assertNotNull(name, archiveVerifier.verify(archive.bytes).sourcePolicy)
            } else {
                assertThrows(name, HxpVerificationException::class.java) { archiveVerifier.verify(archive.bytes) }
            }
        }
    }
    @Test fun largeV2CatalogueRequiresNewHostMinimumAndKeepsV1Ceiling() {
        for (count in listOf(257, 4096)) {
            val archive = fixture(projectionForumPolicy(count, 2), minimum = "1.5.0")
            assertEquals(count, verifier(archive, HxpArchiveVerifier.SUPPORTED_HOST_API_VERSION).verify(archive.bytes).sourcePolicy!!.forum!!.limits.maxCandidates)
            assertEquals(HxpVerificationError.HOST_API_INCOMPATIBLE,
                assertThrows(HxpVerificationException::class.java) { verifier(archive).verify(archive.bytes) }.error)
            val understated = fixture(projectionForumPolicy(count, 2))
            assertEquals(HxpVerificationError.HOST_API_INCOMPATIBLE,
                assertThrows(HxpVerificationException::class.java) { verifier(understated, HxpArchiveVerifier.SUPPORTED_HOST_API_VERSION).verify(understated.bytes) }.error)
            val v1 = fixture(projectionForumPolicy(count, 1), minimum = "1.5.0")
            assertEquals(HxpVerificationError.CAPABILITY_POLICY_VIOLATION,
                assertThrows(HxpVerificationException::class.java) { verifier(v1, HxpArchiveVerifier.SUPPORTED_HOST_API_VERSION).verify(v1.bytes) }.error)
        }
        for (pageVersion in 1..2) {
            val small = fixture(projectionForumPolicy(256, pageVersion))
            assertEquals(256, verifier(small).verify(small.bytes).sourcePolicy!!.forum!!.limits.maxCandidates)
        }
        val overflow = fixture(projectionForumPolicy(4097, 2), minimum = "1.5.0")
        assertEquals(HxpVerificationError.CAPABILITY_POLICY_VIOLATION,
            assertThrows(HxpVerificationException::class.java) { verifier(overflow, HxpArchiveVerifier.SUPPORTED_HOST_API_VERSION).verify(overflow.bytes) }.error)
    }
    @Test fun v3RequiresHostApi16BeforeActivationAndSelectsOnlyItsOwnParser() {
        for (count in listOf(1, 256, 4096)) {
            val archive = fixture(projectionForumPolicy(count, 3), minimum = "1.6.0")
            for (hostVersion in listOf("1.6.0", "1.7.0")) {
                val policy = requireNotNull(verifier(archive, SemanticVersion.parse(hostVersion)).verify(archive.bytes).sourcePolicy)
                assertEquals(3, policy.forum!!.pageVersion)
                assertTrue(policy.requiredExports.contains("parseForumPageV3"))
                assertFalse(policy.requiredExports.contains("parseForumPageV2"))
                assertFalse(policy.requiredExports.contains("parseForumPageV1"))
            }
            for (hostVersion in listOf("1.4.0", "1.5.0", "1.6.0-alpha")) {
                val oldVerifier = verifier(archive, SemanticVersion.parse(hostVersion))
                assertEquals(HxpVerificationError.HOST_API_INCOMPATIBLE,
                    assertThrows(HxpVerificationException::class.java) { oldVerifier.verify(archive.bytes) }.error)
                val installer = newInstaller(Files.createTempDirectory("v3-old-host-install").toFile(), oldVerifier)
                assertEquals(HxpVerificationError.HOST_API_INCOMPATIBLE,
                    assertThrows(HxpVerificationException::class.java) { installer.prepare(archive.writeToTemporaryFile()) }.error)
                assertNull(installer.readVerifiedActive(SourceId(projectionSource)))
            }
            for (minimum in listOf("1.4.0", "1.5.0", "1.6.0-alpha")) {
                val understated = fixture(projectionForumPolicy(count, 3), minimum = minimum)
                assertEquals(HxpVerificationError.HOST_API_INCOMPATIBLE,
                    assertThrows(HxpVerificationException::class.java) {
                        verifier(understated, HxpArchiveVerifier.SUPPORTED_HOST_API_VERSION).verify(understated.bytes)
                    }.error)
            }
        }
        val overflow = fixture(projectionForumPolicy(4097, 3), minimum = "1.6.0")
        assertEquals(HxpVerificationError.CAPABILITY_POLICY_VIOLATION,
            assertThrows(HxpVerificationException::class.java) {
                verifier(overflow, HxpArchiveVerifier.SUPPORTED_HOST_API_VERSION).verify(overflow.bytes)
            }.error)
    }
    @Test fun v1AndV2KeepDeclaredRangesAndExactParserOnNewHosts() {
        for (pageVersion in 1..2) {
            val archive = fixture(projectionForumPolicy(256, pageVersion))
            for (hostVersion in listOf("1.4.0", "1.5.0", "1.6.0", "1.7.0")) {
                val policy = requireNotNull(verifier(archive, SemanticVersion.parse(hostVersion)).verify(archive.bytes).sourcePolicy)
                assertEquals(pageVersion, policy.forum!!.pageVersion)
                assertTrue(policy.requiredExports.contains("parseForumPageV$pageVersion"))
                assertFalse(policy.requiredExports.contains("parseForumPageV3"))
            }
        }
    }
    @Test fun oldDevelopmentPolicyIsRejectedBeforeActivation() {
        for (policy in listOf(JsonObject(projectionPolicy() - "revision"), JsonObject(projectionPolicy() + ("revision" to JsonPrimitive(1))))) {
            val archive = fixture(policy)
            assertThrows(HxpVerificationException::class.java) { verifier(archive).verify(archive.bytes) }
        }
    }
    @Test fun policyCollectionsAreImmutableAndRestoredExactly() {
        val archive = fixture()
        val installer = newInstaller(Files.createTempDirectory("generic-policy-install").toFile(), verifier(archive))
        val prepared = installer.prepare(archive.writeToTemporaryFile())
        val policy = requireNotNull(prepared.candidate.sourcePolicy)
        assertTrue(policy.requiredExports.contains("buildFavoriteMutationV1"))
        assertThrows(UnsupportedOperationException::class.java) { (policy.effectiveCapabilities as MutableSet<*>).clear() }
        assertThrows(UnsupportedOperationException::class.java) { (policy.forum!!.modes as MutableList<*>).clear() }
        assertThrows(UnsupportedOperationException::class.java) { (policy.nativeReads!!.routes as MutableList<*>).clear() }
        installer.activate(prepared, ExtensionInstallApproval.approve(prepared))
        assertEquals(policy.canonicalJson, installer.readVerifiedActive(policy.sourceId)?.sourcePolicy?.canonicalJson)
    }
    @Test fun signedMutationMethodChangesRequireExactNewApproval() {
        val original = fixture()
        val installer = newInstaller(Files.createTempDirectory("generic-mutation-review").toFile(), verifier(original))
        val before = installer.prepare(original.writeToTemporaryFile())
        installer.activate(before, ExtensionInstallApproval.approve(before))
        val changed = change(projectionPolicy(), listOf("favorites", "add", "mutate", "method"), JsonPrimitive("GET")).jsonObject
        val after = installer.prepare(fixture(changed, "1.1.0").writeToTemporaryFile())
        assertNotEquals(before.capabilityGrantFingerprint, after.capabilityGrantFingerprint)
        assertTrue(after.policyChanged)
        val stale = ExtensionInstallApproval.approve(after).copy(capabilityGrantFingerprint = before.capabilityGrantFingerprint)
        assertEquals(ExtensionInstallError.APPROVAL_MISMATCH, assertThrows(ExtensionInstallException::class.java) { installer.activate(after, stale) }.error)
        installer.activate(after, ExtensionInstallApproval.approve(after))
        assertEquals(after.candidate.packageSha256, installer.readVerifiedActive(requireNotNull(after.candidate.sourcePolicy).sourceId)?.packageSha256)
    }
    @Test fun sourceAndOriginCannotBorrowUnrelatedAuthority() {
        for ((path, value) in listOf(listOf("sourceId") to "org.tsuyomi.foreign", listOf("favorites", "add", "mutate", "origin") to "https://foreign.example")) {
            val archive = fixture(change(projectionPolicy(), path, JsonPrimitive(value)).jsonObject)
            assertThrows(HxpVerificationException::class.java) { verifier(archive).verify(archive.bytes) }
        }
    }
    @Test fun oldHostCannotExecuteNewPolicy() {
        val archive = fixture(minimum = "1.3.99")
        assertEquals(HxpVerificationError.HOST_API_INCOMPATIBLE, assertThrows(HxpVerificationException::class.java) { verifier(archive).verify(archive.bytes) }.error)
    }
    @Test fun policyAbsentHistoricalArchiveKeepsHistoricalBehavior() {
        val archive = signedFixture()
        assertNull(verifier(archive).verify(archive.bytes).sourcePolicy)
    }
}
