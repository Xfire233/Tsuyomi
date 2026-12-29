/*
 * SPDX-FileCopyrightText: 2026 Tsuyomi Contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package org.tsuyomi.source.extensionmanager

import java.io.File
import java.nio.file.Files
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Test
import org.tsuyomi.core.files.QuotaFileStore
import org.tsuyomi.core.files.StorageQuota
import org.tsuyomi.core.files.StorageRoot
import org.tsuyomi.core.files.StorageRoots
import org.tsuyomi.shared.sourcecontract.SourceId
import kotlinx.coroutines.runBlocking

class HxpArchiveActivationTest {
    @Test
    fun activeReadsShareOnlyClosedInputsAndStillCheckBytesTrustAndInstallation() {
        val fixture = signedFixture()
        val keys = InMemoryPublisherKeyStore(listOf(fixture.publisher))
        val verifier = HxpArchiveVerifier(keys)
        val root = Files.createTempDirectory("hxp-resident").toFile()
        val store = InstalledExtensionStore(QuotaFileStore(
            StorageRoots(File(root, "no-backup"), File(root, "cache")), StorageRoot.NO_BACKUP,
            "extensions", StorageQuota(4L * 1024 * 1024, 16),
        ))
        val installer = ExtensionInstaller(verifier, store, File(root, "staging"))
        val original = verifier.verify(fixture.bytes)
        store.writeActive(original)
        val source = original.manifest.sourceId
        val first = requireNotNull(installer.readVerifiedActive(source))
        first.readVerifiedEntryModule().fill(0)
        first.archiveBytes.fill(0)
        assertThrows(UnsupportedOperationException::class.java) { (first.manifest.files as MutableMap<*, *>).clear() }
        assertThrows(UnsupportedOperationException::class.java) { (first.manifest.capabilities.network.origins as MutableSet<*>).clear() }
        val second = ExtensionInstaller(HxpArchiveVerifier(keys), store, File(root, "second"))
        org.junit.Assert.assertSame(first, second.readVerifiedActive(source))
        org.junit.Assert.assertArrayEquals(ENTRY_BYTES, first.readVerifiedEntryModule())
        val stricter = ExtensionInstaller(HxpArchiveVerifier(keys, limits = HxpArchiveLimits(maxFileCount = 1)), store, File(root, "strict"))
        assertThrows(ExtensionInstallException::class.java) { stricter.readVerifiedActive(source) }

        val file = File(root, "no-backup/extensions/active/${source.value}.hxp")
        val time = file.lastModified()
        file.writeBytes(ByteArray(fixture.bytes.size))
        check(file.setLastModified(time))
        assertThrows(ExtensionInstallException::class.java) { installer.readVerifiedActive(source) }
        file.writeBytes(signedFixture(sourceId = "org.tsuyomi.other").bytes)
        assertThrows(ExtensionInstallException::class.java) { installer.readVerifiedActive(source) }
        store.writeActive(original)
        val beforeRemoval = installer.readVerifiedActive(source)
        val disclosed = installer.prepare(signedFixture(version = "0.2.0").writeToTemporaryFile())
        check(store.remove(source))
        store.writeActive(original)
        org.junit.Assert.assertNotSame(beforeRemoval, installer.readVerifiedActive(source))
        val stale = assertThrows(ExtensionInstallException::class.java) { installer.beginActivation(disclosed, byteArrayOf()) }
        assertEquals(ExtensionInstallError.APPROVAL_MISMATCH, stale.error)
        org.junit.Assert.assertFalse(store.recoveryPending())
        keys.revokePackage(first.packageSha256)
        val failure = assertThrows(ExtensionInstallException::class.java) { installer.readVerifiedActive(source) }
        assertEquals(HxpVerificationError.REVOKED_PACKAGE, (failure.cause as HxpVerificationException).error)
    }

    @Test
    fun archiveReplacedDuringVerificationIsNotPublishedAsCurrent() {
        val fixture = signedFixture()
        val root = Files.createTempDirectory("hxp-mid-read").toFile()
        val source = SourceId("org.tsuyomi.wenku8")
        val file = File(root, "no-backup/extensions/active/${source.value}.hxp")
        val keys = object : PublisherKeyResolver by InMemoryPublisherKeyStore(listOf(fixture.publisher)) {
            override fun resolve(keyId: String): PublisherKey {
                file.writeBytes(ByteArray(fixture.bytes.size))
                return fixture.publisher
            }
        }
        val installer = newInstaller(root, HxpArchiveVerifier(keys))
        file.parentFile!!.mkdirs()
        file.writeBytes(fixture.bytes)
        assertThrows(ExtensionInstallException::class.java) { installer.readVerifiedActive(source) }
    }

    @Test
    fun equalVersionReplayIsRejectedWithoutReplacingActivePackage() {
        val fixture = signedFixture()
        val verifier = HxpArchiveVerifier(InMemoryPublisherKeyStore(listOf(fixture.publisher)))
        val root = Files.createTempDirectory("hxp-replay").toFile()
        val store = InstalledExtensionStore(
            QuotaFileStore(
                StorageRoots(File(root, "no-backup"), File(root, "cache")),
                StorageRoot.NO_BACKUP,
                "extensions",
                StorageQuota(4L * 1024 * 1024, 16),
            ),
        )
        val installer = ExtensionInstaller(verifier, store, File(root, "staging"))
        val archive = fixture.writeToTemporaryFile()
        val first = installer.prepare(archive)
        installer.activate(first, ExtensionInstallApproval.approve(first))
        val replay = assertThrows(ExtensionInstallException::class.java) { installer.prepare(archive) }
        assertEquals(ExtensionInstallError.REPLAY_REJECTED, replay.error)
        assertEquals(first.candidate.packageSha256, installer.readVerifiedActive(first.candidate.manifest.sourceId)?.packageSha256)
    }

    @Test
    fun invalidActivePackageDoesNotBlockVerifiedReplacement() {
        val installed = signedFixture(version = "0.1.0")
        val replacement = signedFixture(version = "0.2.0")
        val verifier = HxpArchiveVerifier(InMemoryPublisherKeyStore(listOf(installed.publisher)))
        val root = Files.createTempDirectory("hxp-invalid-active").toFile()
        val installer = newInstaller(root, verifier)
        val preparedInstalled = installer.prepare(installed.writeToTemporaryFile())
        installer.activate(preparedInstalled, ExtensionInstallApproval.approve(preparedInstalled))
        File(root, "no-backup/extensions/active/org.tsuyomi.wenku8.hxp").writeText("tampered")

        val invalid = assertThrows(ExtensionInstallException::class.java) {
            installer.readVerifiedActive(SourceId("org.tsuyomi.wenku8"))
        }
        assertEquals(ExtensionInstallError.INSTALLED_PACKAGE_INVALID, invalid.error)

        val preparedReplacement = installer.prepare(replacement.writeToTemporaryFile())
        assertNull(preparedReplacement.active)
        assertEquals("0.2.0", preparedReplacement.candidate.manifest.version.original)
        installer.activate(preparedReplacement, ExtensionInstallApproval.approve(preparedReplacement))
        assertEquals(
            preparedReplacement.candidate.packageSha256,
            installer.readVerifiedActive(SourceId("org.tsuyomi.wenku8"))?.packageSha256,
        )
    }

    @Test
    fun expandedResourceLimitsRequireFreshApprovalAndPreserveTheActiveArchiveOnRejection() {
        val restrictedLimits = FixtureLimits()
        val expandedLimits = FixtureLimits(
            maxExecutionWallTimeMs = 30_000,
            maxMemoryBytes = 33_554_432,
            storageQuotaBytes = 2_097_152,
            maxConcurrentRequests = 4,
            requestTimeoutMs = 30_000,
            maxResponseBytes = 2_097_152,
        )
        val restricted = signedFixture(version = "0.1.0", limits = restrictedLimits)
        val expandedBase = signedFixture(version = "0.1.0", limits = expandedLimits)
        val candidate = signedFixture(version = "0.2.0", limits = expandedLimits)
        val verifier = HxpArchiveVerifier(InMemoryPublisherKeyStore(listOf(restricted.publisher)))

        val restrictedInstaller = newInstaller(Files.createTempDirectory("hxp-restricted").toFile(), verifier)
        val expandedInstaller = newInstaller(Files.createTempDirectory("hxp-expanded").toFile(), verifier)
        val restrictedPrepared = restrictedInstaller.prepare(restricted.writeToTemporaryFile())
        restrictedInstaller.activate(restrictedPrepared, ExtensionInstallApproval.approve(restrictedPrepared))
        val expandedPrepared = expandedInstaller.prepare(expandedBase.writeToTemporaryFile())
        expandedInstaller.activate(expandedPrepared, ExtensionInstallApproval.approve(expandedPrepared))

        val widened = restrictedInstaller.prepare(candidate.writeToTemporaryFile())
        val unchanged = expandedInstaller.prepare(candidate.writeToTemporaryFile())

        assertEquals(emptyList<String>(), widened.addedCapabilities)
        assertEquals(
            listOf(
                ResourceLimitIncrease(ResourceLimit.MAX_EXECUTION_WALL_TIME_MS, 15_000, 30_000),
                ResourceLimitIncrease(ResourceLimit.MAX_MEMORY_BYTES, 16_777_216, 33_554_432),
                ResourceLimitIncrease(ResourceLimit.STORAGE_QUOTA_BYTES, 1_048_576, 2_097_152),
                ResourceLimitIncrease(ResourceLimit.NETWORK_CONCURRENT_REQUESTS, 2, 4),
                ResourceLimitIncrease(ResourceLimit.NETWORK_REQUEST_TIMEOUT_MS, 15_000, 30_000),
                ResourceLimitIncrease(ResourceLimit.NETWORK_RESPONSE_BYTES, 1_048_576, 2_097_152),
            ),
            widened.resourceLimitIncreases,
        )
        assertEquals(emptyList<ResourceLimitIncrease>(), unchanged.resourceLimitIncreases)
        assertEquals(widened.candidate.packageSha256, unchanged.candidate.packageSha256)
        assertNotEquals(widened.capabilityGrantFingerprint, unchanged.capabilityGrantFingerprint)
        assertEquals(
            restrictedPrepared.remoteCapabilitySetFingerprint,
            widened.remoteCapabilitySetFingerprint,
        )

        val staleApproval = ExtensionInstallApproval.approve(unchanged)
        val rejection = assertThrows(ExtensionInstallException::class.java) {
            restrictedInstaller.activate(widened, staleApproval)
        }
        assertEquals(ExtensionInstallError.APPROVAL_MISMATCH, rejection.error)
        assertEquals(
            restrictedPrepared.candidate.packageSha256,
            restrictedInstaller.readVerifiedActive(SourceId("org.tsuyomi.wenku8"))?.packageSha256,
        )
    }

    @Test
    fun interruptedActivationRestoresOldPackageAndProtectedStateAndKeepsJournalUntilRecoveryCompletes() = runBlocking {
        val first = signedFixture(version = "0.1.0")
        val next = signedFixture(version = "0.2.0")
        val verifier = HxpArchiveVerifier(InMemoryPublisherKeyStore(listOf(first.publisher)))
        val root = Files.createTempDirectory("hxp-activation-recovery").toFile()
        val installer = newInstaller(root, verifier)
        val old = installer.prepare(first.writeToTemporaryFile())
        installer.activate(old, ExtensionInstallApproval.approve(old))
        val prepared = installer.prepare(next.writeToTemporaryFile())
        val snapshot = "protected-app-state".encodeToByteArray()
        installer.beginActivation(prepared, snapshot)
        installer.activate(prepared, ExtensionInstallApproval.approve(prepared))
        assertEquals(prepared.candidate.packageSha256, installer.readVerifiedActive(old.candidate.manifest.sourceId)?.packageSha256)
        val interrupted = runCatching { installer.recoverActivation { _, _ -> error("Interrupted protected-state restore") } }
        org.junit.Assert.assertTrue(interrupted.isFailure)
        assertEquals(old.candidate.packageSha256, installer.readVerifiedActive(old.candidate.manifest.sourceId)?.packageSha256)
        val restarted = newInstaller(root, verifier)
        var restores = 0
        org.junit.Assert.assertTrue(restarted.recoverActivation { sourceId, state ->
            assertEquals(old.candidate.manifest.sourceId, sourceId)
            org.junit.Assert.assertArrayEquals(snapshot, state)
            restores++
        })
        assertEquals(1, restores)
        org.junit.Assert.assertFalse(restarted.recoverActivation { _, _ -> error("Finished journal replayed") })
        assertEquals(old.candidate.packageSha256, restarted.readVerifiedActive(old.candidate.manifest.sourceId)?.packageSha256)
    }

    @Test
    fun contractedResourceLimitsDoNotEnterTheApprovalSummary() {
        val installed = signedFixture(version = "0.1.0")
        val contracted = signedFixture(
            version = "0.2.0",
            limits = FixtureLimits(
                maxExecutionWallTimeMs = 10_000,
                maxMemoryBytes = 8_388_608,
                storageQuotaBytes = 524_288,
                maxConcurrentRequests = 1,
                requestTimeoutMs = 10_000,
                maxResponseBytes = 524_288,
            ),
        )
        val verifier = HxpArchiveVerifier(InMemoryPublisherKeyStore(listOf(installed.publisher)))
        val installer = newInstaller(Files.createTempDirectory("hxp-contracted").toFile(), verifier)
        val preparedInstalled = installer.prepare(installed.writeToTemporaryFile())
        installer.activate(preparedInstalled, ExtensionInstallApproval.approve(preparedInstalled))

        val preparedContracted = installer.prepare(contracted.writeToTemporaryFile())

        assertEquals(emptyList<String>(), preparedContracted.addedCapabilities)
        assertEquals(emptyList<ResourceLimitIncrease>(), preparedContracted.resourceLimitIncreases)
    }

}
