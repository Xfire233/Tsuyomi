/*
 * SPDX-FileCopyrightText: 2026 Tsuyomi Contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package org.tsuyomi.source.extensionmanager

import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.bouncycastle.crypto.params.Ed25519PrivateKeyParameters
import org.bouncycastle.crypto.signers.Ed25519Signer
import org.junit.Assert.assertNotEquals
import org.erdtman.jcs.JsonCanonicalizer
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Test
import org.tsuyomi.core.files.QuotaFileStore
import org.tsuyomi.core.files.StorageQuota
import org.tsuyomi.core.files.StorageRoot
import org.tsuyomi.core.files.StorageRoots
import org.tsuyomi.shared.sourcecontract.SourceId
import org.tsuyomi.shared.sourcecontract.HttpsOrigin
import org.tsuyomi.shared.sourcecontract.NetworkMethod

class HxpArchiveVerificationTest {
    @Test
    fun validSignedArchiveVerifiesAndActivatesAtomically() {
        val fixture = signedFixture()
        val keyStore = InMemoryPublisherKeyStore(listOf(fixture.publisher))
        val verifier = HxpArchiveVerifier(keyStore)
        val candidate = fixture.writeToTemporaryFile()
        val verified = verifier.verify(candidate)
        assertEquals("org.tsuyomi.wenku8", verified.manifest.sourceId.value)
        assertEquals(fixture.publisher.fingerprint, verified.publisherFingerprint)

        val root = Files.createTempDirectory("hxp-store").toFile()
        val quotaStore = QuotaFileStore(
            roots = StorageRoots(File(root, "no-backup"), File(root, "cache")),
            root = StorageRoot.NO_BACKUP,
            namespace = "extensions",
            quota = StorageQuota(maxBytes = 4L * 1024 * 1024, maxEntries = 16),
        )
        val store = InstalledExtensionStore(quotaStore)
        val installer = ExtensionInstaller(verifier, store, File(root, "staging"))
        val prepared = installer.prepare(candidate)
        assertEquals(
            listOf(
                "cookies-origin:https://www.wenku8.net",
                "cookies:sourceScoped",
                "network:https://www.wenku8.net",
                "web-login",
                "web-login-origin:https://www.wenku8.net",
            ),
            prepared.addedCapabilities,
        )
        assertEquals(
            listOf(
                ResourceLimitIncrease(ResourceLimit.MAX_EXECUTION_WALL_TIME_MS, 0, 15_000),
                ResourceLimitIncrease(ResourceLimit.MAX_MEMORY_BYTES, 0, 16_777_216),
                ResourceLimitIncrease(ResourceLimit.STORAGE_QUOTA_BYTES, 0, 1_048_576),
                ResourceLimitIncrease(ResourceLimit.NETWORK_CONCURRENT_REQUESTS, 0, 2),
                ResourceLimitIncrease(ResourceLimit.NETWORK_REQUEST_TIMEOUT_MS, 0, 15_000),
                ResourceLimitIncrease(ResourceLimit.NETWORK_RESPONSE_BYTES, 0, 1_048_576),
            ),
            prepared.resourceLimitIncreases,
        )
        installer.activate(prepared, ExtensionInstallApproval.approve(prepared))
        val active = installer.readVerifiedActive(SourceId("org.tsuyomi.wenku8"))
        assertNotNull(active)
        assertEquals(verified.packageSha256, active?.packageSha256)
    }

    @Test
    fun optionalHomeCapabilityIsSignedStrictAndApprovalVisible() {
        val enabled = signedFixture(
            home = JsonObject(mapOf("enabled" to JsonPrimitive(true))),
        )
        val verifier = HxpArchiveVerifier(InMemoryPublisherKeyStore(listOf(enabled.publisher)))
        val verified = verifier.verify(enabled.writeToTemporaryFile())
        assertEquals(true, verified.manifest.capabilities.home.enabled)

        val root = Files.createTempDirectory("hxp-home-capability").toFile()
        val prepared = newInstaller(root, verifier).prepare(enabled.writeToTemporaryFile())
        assertEquals(true, "source-home:read" in prepared.addedCapabilities)

        val malformed = signedFixture(
            home = JsonObject(
                mapOf(
                    "enabled" to JsonPrimitive(true),
                    "layout" to JsonPrimitive("source-controlled"),
                ),
            ),
        )
        val failure = assertThrows(HxpVerificationException::class.java) {
            HxpArchiveVerifier(InMemoryPublisherKeyStore(listOf(malformed.publisher)))
                .verify(malformed.writeToTemporaryFile())
        }
        assertEquals(HxpVerificationError.INVALID_MANIFEST, failure.error)
    }

    @Test
    fun updateCheckCapabilityIsSignedReadOnlyAndApprovalVisible() {
        val updateCheck = JsonObject(
            mapOf(
                "version" to JsonPrimitive(2),
                "origin" to JsonPrimitive("https://www.wenku8.net"),
                "method" to JsonPrimitive("GET"),
                "path" to JsonPrimitive("/modules/article/reader.php"),
                "parameters" to JsonObject(
                    mapOf("aid" to JsonObject(mapOf("kind" to JsonPrimitive("remoteBookId")))),
                ),
            ),
        )
        val fixture = signedFixture(updateCheck = updateCheck)
        val verifier = HxpArchiveVerifier(InMemoryPublisherKeyStore(listOf(fixture.publisher)))
        val verified = verifier.verify(fixture.writeToTemporaryFile())
        assertEquals(2, verified.manifest.capabilities.updateCheck?.version)
        assertEquals("aid", verified.manifest.capabilities.updateCheck?.policy?.parameters?.singleOrNull()?.name)
        val prepared = newInstaller(Files.createTempDirectory("hxp-update-check").toFile(), verifier)
            .prepare(fixture.writeToTemporaryFile())
        assertEquals(true, "source-update:read" in prepared.addedCapabilities)

        val invalid = signedFixture(
            updateCheck = JsonObject(
                mapOf(
                    "version" to JsonPrimitive(2),
                    "origin" to JsonPrimitive("https://www.wenku8.net"),
                    "method" to JsonPrimitive("POST"),
                    "path" to JsonPrimitive("/modules/article/reader.php"),
                    "parameters" to JsonObject(
                        mapOf("aid" to JsonObject(mapOf("kind" to JsonPrimitive("remoteBookId")))),
                    ),
                ),
            ),
        )
        val failure = assertThrows(HxpVerificationException::class.java) {
            HxpArchiveVerifier(InMemoryPublisherKeyStore(listOf(invalid.publisher))).verify(invalid.writeToTemporaryFile())
        }
        assertEquals(HxpVerificationError.CAPABILITY_POLICY_VIOLATION, failure.error)
    }

    @Test
    fun payloadMutationIsRejectedBeforeRuntimeEvaluation() {
        val fixture = signedFixture(payloadInArchive = "export const changed = true;".toByteArray())
        val error = assertThrows(HxpVerificationException::class.java) {
            HxpArchiveVerifier(InMemoryPublisherKeyStore(listOf(fixture.publisher)))
                .verify(fixture.writeToTemporaryFile())
        }
        assertEquals(HxpVerificationError.INTEGRITY_MISMATCH, error.error)
    }

    @Test
    fun entryModuleComesFromSignedCentralDirectoryEntry() {
        val fixture = signedFixture()
        val archive = withUnindexedLeadingLocalEntry(
            archive = fixture.bytes,
            name = ENTRY_PATH,
            content = "export const source = 'attacker';".toByteArray(StandardCharsets.UTF_8),
        )

        val verified = HxpArchiveVerifier(InMemoryPublisherKeyStore(listOf(fixture.publisher)))
            .verify(fixture.writeToTemporaryFile(archive))

        assertArrayEquals(ENTRY_BYTES, verified.readVerifiedEntryModule())
        verified.readVerifiedEntryModule()[0] = 'X'.code.toByte()
        assertArrayEquals(ENTRY_BYTES, verified.readVerifiedEntryModule())
    }

    @Test
    fun unknownAndRevokedPublishersAreRejected() {
        val fixture = signedFixture()
        val unknown = assertThrows(HxpVerificationException::class.java) {
            HxpArchiveVerifier(InMemoryPublisherKeyStore(emptyList())).verify(fixture.writeToTemporaryFile())
        }
        assertEquals(HxpVerificationError.UNKNOWN_PUBLISHER, unknown.error)

        val revokedStore = InMemoryPublisherKeyStore(listOf(fixture.publisher)).also {
            it.revokeFingerprint(fixture.publisher.fingerprint)
        }
        val revoked = assertThrows(HxpVerificationException::class.java) {
            HxpArchiveVerifier(revokedStore).verify(fixture.writeToTemporaryFile())
        }
        assertEquals(HxpVerificationError.REVOKED_PUBLISHER, revoked.error)

        val packageStore = InMemoryPublisherKeyStore(listOf(fixture.publisher)).also {
            it.revokePackage(sha256(fixture.bytes))
        }
        val packageRevoked = assertThrows(HxpVerificationException::class.java) {
            HxpArchiveVerifier(packageStore).verify(fixture.writeToTemporaryFile())
        }
        assertEquals(HxpVerificationError.REVOKED_PACKAGE, packageRevoked.error)
    }
    @Test
    fun unsignedV2VerifiesWithoutInventingPublisherAndRejectsSignatureAndKeyClaims() {
        val verifier = HxpArchiveVerifier(InMemoryPublisherKeyStore(emptyList()))
        val unsigned = unsignedFixture()
        val verified = verifier.verify(unsigned.writeToTemporaryFile())
        assertEquals(PublisherTrust.LOCAL_UNSIGNED, verified.publisherTrust)
        assertEquals(HxpPublisherIdentity.LocalUnsigned, verified.publisherIdentity)
        assertNull(verified.manifest.publisherKeyId)
        assertNull(verified.publisherFingerprint)
        assertArrayEquals(ENTRY_BYTES, verified.readVerifiedEntryModule())

        val claimedKey = unsignedFixture(signing = JsonObject(mapOf(
            "algorithm" to JsonPrimitive("none"), "keyId" to JsonPrimitive("fake-publisher-key"),
        )))
        assertEquals(HxpVerificationError.INVALID_MANIFEST, assertThrows(HxpVerificationException::class.java) {
            verifier.verify(claimedKey.writeToTemporaryFile())
        }.error)
        val signature = unsignedFixture(extraEntries = mapOf("signature.ed25519" to ByteArray(64)))
        assertEquals(HxpVerificationError.INTEGRITY_MISMATCH, assertThrows(HxpVerificationException::class.java) {
            verifier.verify(signature.writeToTemporaryFile())
        }.error)
    }

    @Test
    fun unsignedRevocationIsScopedToGlobalAuthoritiesThroughNestedResolvers() {
        val unsigned = unsignedFixture()
        val digest = sha256(unsigned.bytes)
        val officialKeys = InMemoryPublisherKeyStore(emptyList())
        // Interface defaults must run on the authorized resolver, not the unprivileged key store.
        val official = object : PublisherKeyResolver {
            override val hasGlobalRevocationAuthority = true
            override fun resolve(keyId: String): PublisherKey? = officialKeys.resolve(keyId)
            override fun isRevokedFingerprint(fingerprint: String): Boolean = officialKeys.isRevokedFingerprint(fingerprint)
            override fun isRevokedPackage(packageSha256: String): Boolean = officialKeys.isRevokedPackage(packageSha256)
        }
        val subscription = InMemoryPublisherKeyStore(emptyList()).also { it.revokePackage(digest) }
        val resolver = CompositePublisherKeyResolver(listOf(
            CompositePublisherKeyResolver(listOf(official, subscription)),
            CompositePublisherKeyResolver(listOf(subscription)),
        ))
        val verifier = HxpArchiveVerifier(resolver)
        assertEquals(digest, verifier.verify(unsigned.bytes).packageSha256)

        officialKeys.revokePackage(digest)
        assertEquals(HxpVerificationError.REVOKED_PACKAGE, assertThrows(HxpVerificationException::class.java) {
            verifier.verify(unsigned.bytes)
        }.error)
    }

    @Test
    fun unsignedPayloadIntegrityFailsClosedWithoutPublisherKey() {
        val tampered = unsignedFixture(payload = "export const modified = true;".toByteArray(), indexedPayload = ENTRY_BYTES)
        assertEquals(HxpVerificationError.INTEGRITY_MISMATCH, assertThrows(HxpVerificationException::class.java) {
            HxpArchiveVerifier(InMemoryPublisherKeyStore(emptyList())).verify(tampered.writeToTemporaryFile())
        }.error)
    }

    @Test
    fun optionalMonochromeDisplayIconIsVerifiedWithoutAddingCapabilities() {
        val svg = """
            <?xml version="1.0" encoding="UTF-8"?>
            <svg xmlns="http://www.w3.org/2000/svg" viewBox="-2 -1 24 24" width="24" height="24" fill="none">
              <path d="M4 19V5H20V19Z" stroke="currentColor" stroke-width="2" stroke-linecap="round" stroke-linejoin="round"/>
              <path d="M9 9H15V15H9Z" fill="currentColor" fill-rule="evenodd"/>
            </svg>
        """.trimIndent().toByteArray(StandardCharsets.UTF_8)
        val baseline = signedFixture(version = "0.1.0")
        val updated = signedFixture(
            version = "0.2.0",
            displayIcon = "assets/icon.svg",
            indexedAssets = mapOf("assets/icon.svg" to svg),
        )
        val verifier = HxpArchiveVerifier(InMemoryPublisherKeyStore(listOf(baseline.publisher)))
        val verified = verifier.verify(updated.bytes)
        assertEquals("assets/icon.svg", verified.manifest.icon)
        val icon = verified.icon
        assertNotNull(icon)
        assertEquals(-2f, icon!!.minX)
        assertEquals(-1f, icon.minY)
        assertEquals(24f, icon.viewportWidth)
        assertEquals(24f, icon.viewportHeight)
        assertEquals(2, icon.paths.size)
        assertEquals(true, icon.paths[0].stroke)
        assertEquals(false, icon.paths[0].fill)
        assertEquals(2f, icon.paths[0].strokeWidth)
        assertEquals(HxpSvgLineCap.ROUND, icon.paths[0].strokeLineCap)
        assertEquals(HxpSvgLineJoin.ROUND, icon.paths[0].strokeLineJoin)
        assertEquals(true, icon.paths[1].fill)
        assertEquals(true, icon.paths[1].evenOdd)

        val root = Files.createTempDirectory("hxp-icon-upgrade").toFile()
        val installer = newInstaller(root, verifier)
        val first = installer.prepare(baseline.writeToTemporaryFile())
        installer.activate(first, ExtensionInstallApproval.approve(first))
        val second = installer.prepare(updated.writeToTemporaryFile())
        assertEquals(emptyList<String>(), second.addedCapabilities)
        assertEquals(emptyList<ResourceLimitIncrease>(), second.resourceLimitIncreases)
    }

    @Test
    fun displayIconRejectsMissingIndexUnsafePathsOversizedAndUnsafeSvgSubset() {
        val validSvg = """<svg viewBox="0 0 24 24"><path d="M2 2H22V22H2Z"/></svg>""".toByteArray(StandardCharsets.UTF_8)
        for ((iconPath, assets) in listOf(
            "assets/icon.svg" to emptyMap(),
            "../icon.svg" to emptyMap(),
            "assets/icon.png" to mapOf("assets/icon.png" to validSvg),
        )) {
            val fixture = signedFixture(displayIcon = iconPath, indexedAssets = assets)
            val verifier = HxpArchiveVerifier(InMemoryPublisherKeyStore(listOf(fixture.publisher)))
            assertEquals(
                "path=$iconPath",
                HxpVerificationError.INVALID_MANIFEST,
                assertThrows(HxpVerificationException::class.java) { verifier.verify(fixture.bytes) }.error,
            )
        }
        val rng = java.util.Random(42)
        val oversized = "<svg viewBox=\"0 0 24 24\"><path d=\"M0 0" +
            (0 until 1200).joinToString("") { "L${rng.nextInt(9000) + 1000}.${rng.nextInt(99)} ${rng.nextInt(9000) + 1000}.${rng.nextInt(99)}" } +
            "\"/></svg>"
        val overPathData = "<svg viewBox=\"0 0 24 24\"><path d=\"M0 0" +
            (0 until 820).joinToString("") { "L${rng.nextInt(9000) + 1000}.${rng.nextInt(99)} ${rng.nextInt(9000) + 1000}.${rng.nextInt(99)}" } +
            "\"/></svg>"
        val tooManyPaths = "<svg viewBox=\"0 0 24 24\">" +
            (0 until 33).joinToString("") { "<path d=\"M${rng.nextInt(99)} ${rng.nextInt(99)}L${rng.nextInt(999)} ${rng.nextInt(999)}\"/>" } +
            "</svg>"
        val unsafePayloads = listOf(
            "",
            oversized,
            overPathData,
            tooManyPaths,
            """<!DOCTYPE svg><svg viewBox="0 0 24 24"><path d="M0 0L1 1"/></svg>""",
            """<!-- desktop path --><svg viewBox="0 0 24 24"><path d="M0 0L1 1"/></svg>""",
            """<svg viewBox="0 0 24 24"><path d="M0 0&amp;L1 1"/></svg>""",
            """<svg viewBox="0 0 24 24"><script>alert(1)</script><path d="M0 0L1 1"/></svg>""",
            """<svg viewBox="0 0 24 24"><g><path d="M0 0L1 1"/></g></svg>""",
            """<svg viewBox="0 0 24 24"><path d="M0 0L1 1" transform="scale(2)"/></svg>""",
            """<svg viewBox="0 0 24 24"><path d="M0 0L1 1" href="https://example.com"/></svg>""",
            """<svg viewBox="0 0 24 24"><path d="M0 0L1 1" style="fill:red"/></svg>""",
            """<svg viewBox="0 0 24 24"><path d="M0 0L1 1" fill="#000000"/></svg>""",
            """<svg viewBox="0 0 24 24"><path d="M0 0L1 1" fill="currentColor" fill="none"/></svg>""",
            """<svg viewBox="0 0 24 24"/>""",
            """<svg viewBox="0 0 0 24"><path d="M0 0L1 1"/></svg>""",
            """<svg viewBox="0 0 24 24" fill="none"><path d="M0 0L1 1" stroke="currentColor"/></svg>""",
            """<svg viewBox="0 0 24 24" fill="none"><path d="M0 0L1 1"/></svg>""",
            """<svg viewBox="0 0 24 24"><path d="L1 1"/></svg>""",
            """<svg viewBox="0 0 24 24"><path d="M0 0;alert(1)"/></svg>""",
        )
        for (payload in unsafePayloads) {
            val fixture = signedFixture(
                displayIcon = "assets/icon.svg",
                indexedAssets = mapOf("assets/icon.svg" to payload.toByteArray(StandardCharsets.UTF_8)),
            )
            val verifier = HxpArchiveVerifier(InMemoryPublisherKeyStore(listOf(fixture.publisher)))
            assertEquals(
                "payload=${payload.take(64)}",
                HxpVerificationError.INVALID_MANIFEST,
                assertThrows(HxpVerificationException::class.java) { verifier.verify(fixture.bytes) }.error,
            )
        }
    }



}
