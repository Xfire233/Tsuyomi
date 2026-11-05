/*
 * SPDX-FileCopyrightText: 2026 Tsuyomi Contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package org.tsuyomi.source.extensionmanager

import java.io.File
import java.nio.file.Files
import java.util.Base64
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.assertThrows
import org.junit.Test

class PackageTrustRegistryTest {
    @Test
    fun declinedSecondUserAddedPackageGrantPreservesActiveArchive() {
        val root = Files.createTempDirectory("package-grant-decline").toFile()
        val first = signedFixture(version = "1.0.0")
        val second = signedFixture(version = "1.1.0")
        val userPublisher = PublisherKey(
            first.publisher.keyId,
            first.publisher.publicKey.copyOf(),
            PublisherTrust.USER_ADDED,
        )
        val trust = PackageTrustRegistry(File(root, "package-trust"))
        val installer = newInstaller(
            root,
            HxpArchiveVerifier(InMemoryPublisherKeyStore(listOf(userPublisher))),
            trust,
        )

        val installed = installer.prepare(first.writeToTemporaryFile())
        trust.approve(installed, userPublisher, retainPublisherKey = true)
        installer.activate(installed, ExtensionInstallApproval.approve(installed))
        val restartedTrust = PackageTrustRegistry(File(root, "package-trust"))
        val restored = newInstaller(root, HxpArchiveVerifier(restartedTrust.publisherKeys), restartedTrust)
            .readVerifiedActive(installed.candidate.manifest.sourceId)
        assertEquals(installed.candidate.packageSha256, restored?.packageSha256)

        val declined = installer.prepare(second.writeToTemporaryFile())
        val rejection = assertThrows(ExtensionInstallException::class.java) {
            installer.activate(declined, ExtensionInstallApproval.approve(declined))
        }

        assertEquals(ExtensionInstallError.PACKAGE_GRANT_REQUIRED, rejection.error)
        assertEquals(installed.candidate.packageSha256, installer.readVerifiedActive(installed.candidate.manifest.sourceId)?.packageSha256)

        val failingTrust = object : PackageActivationTrust by trust {
            override fun activationSucceeded(prepared: PreparedExtensionInstall) {
                throw PackageTrustException(PackageTrustError.STORAGE_UNAVAILABLE)
            }
        }
        trust.approve(declined, userPublisher)
        assertEquals(PackageTrustError.STORAGE_UNAVAILABLE, assertThrows(PackageTrustException::class.java) {
            newInstaller(root, HxpArchiveVerifier(InMemoryPublisherKeyStore(listOf(userPublisher))), failingTrust)
                .activate(declined, ExtensionInstallApproval.approve(declined))
        }.error)
        val afterFailure = PackageTrustRegistry(File(root, "package-trust"))
        assertTrue(afterFailure.isApproved(installed.candidate))
        assertFalse(afterFailure.isApproved(declined.candidate))
        assertEquals(userPublisher.fingerprint, afterFailure.publisherKeys.resolve(userPublisher.keyId)?.fingerprint)
        assertEquals(installed.candidate.packageSha256, installer.readVerifiedActive(installed.candidate.manifest.sourceId)?.packageSha256)

        trust.approve(declined, userPublisher)
        installer.activate(declined, ExtensionInstallApproval.approve(declined))
        val afterUpdate = PackageTrustRegistry(File(root, "package-trust"))
        assertTrue(afterUpdate.isApproved(declined.candidate))
        assertEquals(userPublisher.fingerprint, afterUpdate.publisherKeys.resolve(userPublisher.keyId)?.fingerprint)
        assertEquals(declined.candidate.packageSha256,
            newInstaller(root, HxpArchiveVerifier(afterUpdate.publisherKeys), afterUpdate)
                .readVerifiedActive(declined.candidate.manifest.sourceId)?.packageSha256)
    }

    @Test
    fun localKeyIdIsOnlyAnUntrustedLabelUntilRawKeyVerifiesWholeArchive() {
        val root = Files.createTempDirectory("package-key-entry").toFile()
        val fixture = signedFixture()
        val trust = PackageTrustRegistry(File(root, "package-trust"))
        val archive = fixture.writeToTemporaryFile()
        val inspector = HxpArchiveVerifier(InMemoryPublisherKeyStore(emptyList()))

        assertEquals(fixture.publisher.keyId, trust.inspectLocalArchive(archive, inspector).keyId)
        val wrongKey = Base64.getEncoder().encodeToString(ByteArray(32) { 99 })
        val failure = assertThrows(HxpVerificationException::class.java) {
            trust.verifyUserAddedArchive(archive, fixture.publisher.keyId, wrongKey, InMemoryPublisherKeyStore(emptyList()))
        }
        assertEquals(HxpVerificationError.INVALID_SIGNATURE, failure.error)

        val verified = trust.verifyUserAddedArchive(
            archive,
            fixture.publisher.keyId,
            Base64.getEncoder().encodeToString(fixture.publisher.publicKey),
            InMemoryPublisherKeyStore(emptyList()),
        )
        assertFalse(trust.isApproved(verified.packageInfo))
    }

    @Test
    fun unavailableRemovalRequiresCurrentIdentityWithoutCreatingTrustRecords() {
        val root = Files.createTempDirectory("unavailable-removal-identity").toFile()
        try {
            val directory = File(root, "trust")
            val trust = PackageTrustRegistry(directory)
            val fixture = signedFixture()
            val key = PublisherKey(fixture.publisher.keyId, fixture.publisher.publicKey, PublisherTrust.BUILT_IN_OFFICIAL)
            val verified = HxpArchiveVerifier(InMemoryPublisherKeyStore(listOf(key))).verify(fixture.writeToTemporaryFile())
            assertEquals(PackageTrustError.SOURCE_IDENTITY_CONFLICT, assertThrows(PackageTrustException::class.java) {
                trust.requireRetainedIdentityForRemoval(verified.manifest.sourceId)
            }.error)
            assertFalse(File(directory, "package-trust-v1.state").exists())
            trust.pinInstalled(verified, key)
            val retained = File(directory, "package-trust-v1.state").readBytes()
            PackageTrustRegistry(directory).requireRetainedIdentityForRemoval(verified.manifest.sourceId)
            assertArrayEquals(retained, File(directory, "package-trust-v1.state").readBytes())
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun approvedMigrationReceiptPreservesOldPinUntilExactSwappedArchiveRecoversIt() {
        val root = Files.createTempDirectory("package-migration-receipt").toFile()
        val original = signedFixture(version = "1.0.0")
        val replacement = signedFixture(
            version = "1.1.0",
            publisherKeyId = "official-replacement-key",
            publisherPrivateKey = ByteArray(32) { (it + 42).toByte() },
        )
        val originalKey = PublisherKey(original.publisher.keyId, original.publisher.publicKey.copyOf(), PublisherTrust.BUILT_IN_OFFICIAL)
        val replacementKey = PublisherKey(replacement.publisher.keyId, replacement.publisher.publicKey.copyOf(), PublisherTrust.BUILT_IN_OFFICIAL)
        val verifier = HxpArchiveVerifier(InMemoryPublisherKeyStore(listOf(originalKey, replacementKey)))
        val oldPackage = verifier.verify(original.writeToTemporaryFile())
        val newPackage = verifier.verify(replacement.writeToTemporaryFile())
        val trust = PackageTrustRegistry(File(root, "package-trust"))
        trust.pinInstalled(oldPackage, originalKey)
        val preparedMigration = PreparedExtensionInstall(
            candidate = newPackage,
            active = oldPackage,
            addedCapabilities = emptyList(),
            resourceLimitIncreases = emptyList(),
            capabilityGrantFingerprint = "grant",
            remoteCapabilitySetFingerprint = "remote",
            isDowngrade = false,
            isLegacyMigration = true,
        )

        trust.approve(preparedMigration, replacementKey)
        trust.pinInstalled(oldPackage, originalKey)
        val pendingState = File(root, "package-trust/package-trust-v1.state").readBytes()
        assertEquals(PackageTrustError.SOURCE_IDENTITY_CONFLICT, assertThrows(PackageTrustException::class.java) {
            PackageTrustRegistry(File(root, "package-trust")).requireRetainedIdentityForRemoval(oldPackage.manifest.sourceId)
        }.error)
        assertArrayEquals(pendingState, File(root, "package-trust/package-trust-v1.state").readBytes())
        val wrongArchive = verifier.verify(signedFixture(
            version = "1.2.0",
            publisherKeyId = replacementKey.keyId,
            publisherPrivateKey = ByteArray(32) { (it + 42).toByte() },
        ).writeToTemporaryFile())
        val wrongRecovery = assertThrows(PackageTrustException::class.java) {
            trust.pinInstalled(wrongArchive, replacementKey)
        }
        assertEquals(PackageTrustError.SOURCE_IDENTITY_CONFLICT, wrongRecovery.error)

        trust.pinInstalled(newPackage, replacementKey)
        trust.requireRetainedIdentityForRemoval(newPackage.manifest.sourceId)
        val oldAfterRecovery = assertThrows(PackageTrustException::class.java) {
            trust.pinInstalled(oldPackage, originalKey)
        }
        assertEquals(PackageTrustError.SOURCE_IDENTITY_CONFLICT, oldAfterRecovery.error)
    }

    @Test
    fun signedPublisherTransitionAfterUninstallRequiresFreshExactLocalConsentAndRetainsHistory() {
        val root = Files.createTempDirectory("package-publisher-pin").toFile()
        try {
            val trustDirectory = File(root, "trust")
            val trust = PackageTrustRegistry(trustDirectory)
            val original = signedFixture(version = "1.0.0")
            val replacement = signedFixture(
                version = "1.1.0",
                publisherKeyId = "foreign-publisher-key",
                publisherPrivateKey = ByteArray(32) { (it + 71).toByte() },
            )
            val originalKey = PublisherKey(original.publisher.keyId, original.publisher.publicKey.copyOf(), PublisherTrust.USER_ADDED)
            val foreignKey = PublisherKey(replacement.publisher.keyId, replacement.publisher.publicKey.copyOf(), PublisherTrust.USER_ADDED)
            val verifier = HxpArchiveVerifier(InMemoryPublisherKeyStore(listOf(originalKey, foreignKey)))
            val installer = newInstaller(root, verifier, trust)
            val installed = installer.prepare(original.writeToTemporaryFile())
            trust.approve(installed, originalKey, retainPublisherKey = true)
            installer.activate(installed, ExtensionInstallApproval.approve(installed))
            val stateFile = File(trustDirectory, "package-trust-v1.state")
            val oldState = stateFile.readBytes()
            assertEquals(ExtensionInstallError.KEY_ROTATION_NOT_AUTHORIZED, assertThrows(ExtensionInstallException::class.java) {
                installer.prepare(replacement.writeToTemporaryFile())
            }.error)
            assertEquals(installed.candidate.packageSha256, installer.readVerifiedActive(installed.candidate.manifest.sourceId)?.packageSha256)
            trust.pinInstalled(installed.candidate, originalKey)
            assertTrue(File(root, "no-backup/extensions/active/org.tsuyomi.wenku8.hxp").delete())

            val foreign = installer.prepare(replacement.writeToTemporaryFile())
            assertTrue(foreign.requiresPublisherTransition)
            assertTrue(foreign.localFileImport)
            assertFalse(foreign.isLegacyMigration)
            assertEquals(null, foreign.active)
            assertThrows(PackageTrustException::class.java) {
                trust.approve(foreign, foreignKey, retainPublisherKey = true)
            }
            assertEquals(ExtensionInstallError.PACKAGE_GRANT_REQUIRED, assertThrows(ExtensionInstallException::class.java) {
                installer.activate(foreign, ExtensionInstallApproval.approve(foreign))
            }.error)
            trust.approve(foreign, foreignKey, retainPublisherKey = true, allowPublisherTransition = true)
            trust.cancelApproval(foreign)
            assertEquals(ExtensionInstallError.PACKAGE_GRANT_REQUIRED, assertThrows(ExtensionInstallException::class.java) {
                installer.activate(foreign, ExtensionInstallApproval.approve(foreign))
            }.error)
            assertArrayEquals(oldState, stateFile.readBytes())
            assertTrue(trust.isApproved(installed.candidate))
            assertFalse(trust.isApproved(foreign.candidate))
            assertEquals(null, trust.publisherKeys.resolve(foreignKey.keyId))
            assertEquals(null, installer.readVerifiedActive(foreign.candidate.manifest.sourceId))

            trust.approve(foreign, foreignKey, retainPublisherKey = true, allowPublisherTransition = true)
            assertEquals(ExtensionInstallError.APPROVAL_MISMATCH, assertThrows(ExtensionInstallException::class.java) {
                installer.activate(foreign, ExtensionInstallApproval.approve(installed))
            }.error)
            assertEquals(ExtensionInstallError.PACKAGE_GRANT_REQUIRED, assertThrows(ExtensionInstallException::class.java) {
                installer.activate(foreign, ExtensionInstallApproval.approve(foreign))
            }.error)

            val binding = RepositoryInstallBinding(
                sourceId = foreign.candidate.manifest.sourceId,
                version = foreign.candidate.manifest.version,
                packageSha256 = foreign.candidate.packageSha256,
                publisherKeyId = foreignKey.keyId,
                publisherFingerprint = foreignKey.fingerprint,
                hostApi = RepositoryHostApi(foreign.candidate.manifest.hostApiMinInclusive, foreign.candidate.manifest.hostApiMaxExclusive),
                legacyMigration = null,
            )
            val repositoryCandidate = installer.prepareRepository(replacement.writeToTemporaryFile(), binding)
            assertFalse(repositoryCandidate.localFileImport)
            assertFalse(repositoryCandidate.isLegacyMigration)
            trust.approve(foreign, foreignKey, retainPublisherKey = true, allowPublisherTransition = true)
            assertThrows(PackageTrustException::class.java) {
                trust.approve(repositoryCandidate, foreignKey, allowPublisherTransition = true)
            }
            assertThrows(PackageTrustException::class.java) {
                installer.activate(repositoryCandidate, ExtensionInstallApproval.approve(repositoryCandidate, allowLegacyMigration = true))
            }
            assertEquals(PackageTrustError.SOURCE_IDENTITY_CONFLICT, assertThrows(PackageTrustException::class.java) {
                trust.pinInstalled(foreign.candidate, foreignKey)
            }.error)
            assertArrayEquals(oldState, stateFile.readBytes())
            assertFalse(PackageTrustRegistry(trustDirectory).isApproved(foreign.candidate))

            val grant = trust.approve(foreign, foreignKey, retainPublisherKey = true, allowPublisherTransition = true)
            assertEquals(foreign.candidate.packageSha256, grant.packageSha256)
            assertEquals(foreignKey.fingerprint, grant.publisherFingerprint)
            assertFalse(trust.isApproved(foreign.candidate))
            installer.activate(foreign, ExtensionInstallApproval.approve(foreign))
            val restarted = PackageTrustRegistry(trustDirectory)
            assertTrue(restarted.isApproved(foreign.candidate))
            assertFalse(restarted.isApproved(installed.candidate))
            assertEquals(originalKey.fingerprint, restarted.publisherKeys.resolve(originalKey.keyId)?.fingerprint)
            assertEquals(foreignKey.fingerprint, restarted.publisherKeys.resolve(foreignKey.keyId)?.fingerprint)
            val restored = newInstaller(root, HxpArchiveVerifier(restarted.publisherKeys), restarted)
            assertEquals(foreign.candidate.packageSha256, restored.readVerifiedActive(foreign.candidate.manifest.sourceId)?.packageSha256)
            assertEquals(PackageTrustError.SOURCE_IDENTITY_CONFLICT, assertThrows(PackageTrustException::class.java) {
                restarted.pinInstalled(installed.candidate, originalKey)
            }.error)
            assertFalse(restarted.requiresPublisherTransition(foreign.candidate))
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun failedSignedPublisherTransitionRetainsOldPinKeyAndGrantAndForgetsPendingConsent() {
        for (postWriteFailure in listOf(false, true)) {
            val root = Files.createTempDirectory("signed-transition-rollback").toFile()
            try {
                val original = signedFixture(version = "1.0.0")
                val replacement = signedFixture(version = "1.1.0", publisherKeyId = "replacement-key",
                    publisherPrivateKey = ByteArray(32) { (it + 71).toByte() })
                val originalKey = PublisherKey(original.publisher.keyId, original.publisher.publicKey, PublisherTrust.USER_ADDED)
                val replacementKey = PublisherKey(replacement.publisher.keyId, replacement.publisher.publicKey, PublisherTrust.USER_ADDED)
                val trustDirectory = File(root, "trust")
                val trust = PackageTrustRegistry(trustDirectory)
                val verifier = HxpArchiveVerifier(InMemoryPublisherKeyStore(listOf(originalKey, replacementKey)))
                val installer = newInstaller(root, verifier, trust)
                val installed = installer.prepare(original.writeToTemporaryFile())
                trust.approve(installed, originalKey, retainPublisherKey = true)
                installer.activate(installed, ExtensionInstallApproval.approve(installed))
                trust.pinInstalled(installed.candidate, originalKey)
                assertTrue(File(root, "no-backup/extensions/active/org.tsuyomi.wenku8.hxp").delete())
                val oldState = File(trustDirectory, "package-trust-v1.state").readBytes()
                val failingTrust = if (postWriteFailure) object : PackageActivationTrust by trust {
                    override fun activationSucceeded(prepared: PreparedExtensionInstall) {
                        throw PackageTrustException(PackageTrustError.STORAGE_UNAVAILABLE)
                    }
                } else trust
                val failingInstaller = newInstaller(root, verifier, failingTrust)
                val prepared = failingInstaller.prepare(replacement.writeToTemporaryFile())
                assertTrue(prepared.requiresPublisherTransition)
                trust.approve(prepared, replacementKey, retainPublisherKey = true, allowPublisherTransition = true)
                if (postWriteFailure) {
                    assertEquals(PackageTrustError.STORAGE_UNAVAILABLE, assertThrows(PackageTrustException::class.java) {
                        failingInstaller.activate(prepared, ExtensionInstallApproval.approve(prepared))
                    }.error)
                } else {
                    repeat(16) { File(root, "no-backup/extensions/occupied-$it").writeText("occupied") }
                    assertEquals(ExtensionInstallError.STORAGE_UNAVAILABLE, assertThrows(ExtensionInstallException::class.java) {
                        failingInstaller.activate(prepared, ExtensionInstallApproval.approve(prepared))
                    }.error)
                }
                val restarted = PackageTrustRegistry(trustDirectory)
                assertArrayEquals(oldState, File(trustDirectory, "package-trust-v1.state").readBytes())
                assertTrue(restarted.isApproved(installed.candidate))
                assertFalse(restarted.isApproved(prepared.candidate))
                assertEquals(originalKey.fingerprint, restarted.publisherKeys.resolve(originalKey.keyId)?.fingerprint)
                assertEquals(null, restarted.publisherKeys.resolve(replacementKey.keyId))
                assertFalse(restarted.requiresPublisherTransition(installed.candidate))
                assertTrue(restarted.requiresPublisherTransition(prepared.candidate))
                assertEquals(null, failingInstaller.readVerifiedActive(prepared.candidate.manifest.sourceId))
                assertEquals(ExtensionInstallError.PACKAGE_GRANT_REQUIRED, assertThrows(ExtensionInstallException::class.java) {
                    trust.requireExecutable(prepared.candidate)
                }.error)
                assertEquals(ExtensionInstallError.PACKAGE_GRANT_REQUIRED, assertThrows(ExtensionInstallException::class.java) {
                    installer.activate(prepared, ExtensionInstallApproval.approve(prepared))
                }.error)
            } finally {
                root.deleteRecursively()
            }
        }
    }

    @Test
    fun pendingSignedTransitionCannotBorrowAChangedPublisherPinAfterInterveningUninstall() {
        val root = Files.createTempDirectory("signed-transition-stale-origin").toFile()
        try {
            val original = signedFixture(version = "1.0.0")
            val pending = signedFixture(version = "1.1.0", publisherKeyId = "pending-publisher-key",
                publisherPrivateKey = ByteArray(32) { (it + 71).toByte() })
            val intervening = signedFixture(version = "1.2.0", publisherKeyId = "intervening-publisher-key",
                publisherPrivateKey = ByteArray(32) { (it + 101).toByte() })
            val originalKey = PublisherKey(original.publisher.keyId, original.publisher.publicKey, PublisherTrust.USER_ADDED)
            val pendingKey = PublisherKey(pending.publisher.keyId, pending.publisher.publicKey, PublisherTrust.USER_ADDED)
            val interveningKey = PublisherKey(intervening.publisher.keyId, intervening.publisher.publicKey, PublisherTrust.USER_ADDED)
            val verifier = HxpArchiveVerifier(InMemoryPublisherKeyStore(listOf(originalKey, pendingKey, interveningKey)))
            val trustDirectory = File(root, "trust")
            val trust = PackageTrustRegistry(trustDirectory)
            val installer = newInstaller(root, verifier, trust)
            val installed = installer.prepare(original.writeToTemporaryFile())
            trust.approve(installed, originalKey, retainPublisherKey = true)
            installer.activate(installed, ExtensionInstallApproval.approve(installed))
            trust.pinInstalled(installed.candidate, originalKey)
            val activeArchive = File(root, "no-backup/extensions/active/org.tsuyomi.wenku8.hxp")
            assertTrue(activeArchive.delete())

            val stale = installer.prepare(pending.writeToTemporaryFile())
            assertTrue(stale.requiresPublisherTransition)
            assertEquals(null, stale.active)
            trust.approve(stale, pendingKey, retainPublisherKey = true, allowPublisherTransition = true)
            val staleApproval = ExtensionInstallApproval.approve(stale)

            val interveningTrust = PackageTrustRegistry(trustDirectory)
            val interveningInstaller = newInstaller(root, verifier, interveningTrust)
            val replacement = interveningInstaller.prepare(intervening.writeToTemporaryFile())
            assertTrue(replacement.requiresPublisherTransition)
            interveningTrust.approve(replacement, interveningKey, retainPublisherKey = true, allowPublisherTransition = true)
            interveningInstaller.activate(replacement, ExtensionInstallApproval.approve(replacement))
            interveningTrust.pinInstalled(replacement.candidate, interveningKey)
            assertTrue(activeArchive.delete())
            val committedState = File(trustDirectory, "package-trust-v1.state").readBytes()
            assertEquals(null, installer.readVerifiedActive(stale.candidate.manifest.sourceId))

            assertEquals(PackageTrustError.SOURCE_IDENTITY_CONFLICT, assertThrows(PackageTrustException::class.java) {
                installer.activate(stale, staleApproval)
            }.error)
            val restarted = PackageTrustRegistry(trustDirectory)
            assertArrayEquals(committedState, File(trustDirectory, "package-trust-v1.state").readBytes())
            assertTrue(restarted.isApproved(replacement.candidate))
            assertFalse(restarted.isApproved(stale.candidate))
            assertFalse(restarted.isApproved(installed.candidate))
            assertFalse(restarted.requiresPublisherTransition(replacement.candidate))
            assertTrue(restarted.requiresPublisherTransition(stale.candidate))
            assertEquals(interveningKey.fingerprint, restarted.publisherKeys.resolve(interveningKey.keyId)?.fingerprint)
            assertEquals(null, restarted.publisherKeys.resolve(pendingKey.keyId))
            assertEquals(null, installer.readVerifiedActive(stale.candidate.manifest.sourceId))
            assertFalse(activeArchive.exists())
            assertEquals(ExtensionInstallError.PACKAGE_GRANT_REQUIRED, assertThrows(ExtensionInstallException::class.java) {
                trust.requireExecutable(stale.candidate)
            }.error)
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun unsignedLocalGrantIsExactAndNeverAdmittedThroughRepositoryBinding() {
        val root = Files.createTempDirectory("unsigned-exact-grant").toFile()
        val trust = PackageTrustRegistry(File(root, "trust"))
        val verifier = HxpArchiveVerifier(InMemoryPublisherKeyStore(emptyList()))
        val installer = newInstaller(root, verifier, trust)
        val original = unsignedFixture()
        val first = installer.prepare(original.writeToTemporaryFile())
        assertEquals(PublisherTrust.LOCAL_UNSIGNED, first.candidate.publisherTrust)
        assertFalse(trust.isApproved(first.candidate))
        assertEquals(ExtensionInstallError.PACKAGE_GRANT_REQUIRED, assertThrows(ExtensionInstallException::class.java) {
            installer.activate(first, ExtensionInstallApproval.approve(first))
        }.error)
        val binding = RepositoryInstallBinding(
            sourceId = first.candidate.manifest.sourceId,
            version = first.candidate.manifest.version,
            packageSha256 = first.candidate.packageSha256,
            publisherKeyId = "official-fixture-key",
            publisherFingerprint = "a".repeat(64),
            hostApi = RepositoryHostApi(first.candidate.manifest.hostApiMinInclusive, first.candidate.manifest.hostApiMaxExclusive),
            legacyMigration = null,
        )
        assertEquals(ExtensionInstallError.UNSIGNED_REPOSITORY_REJECTED, assertThrows(ExtensionInstallException::class.java) {
            installer.prepareRepository(unsignedFixture().writeToTemporaryFile(), binding)
        }.error)

        trust.approveLocalUnsigned(first, allowPublisherTransition = false)
        assertFalse(trust.isApproved(first.candidate))
        installer.activate(first, ExtensionInstallApproval.approve(first))
        val restarted = PackageTrustRegistry(File(root, "trust"))
        assertTrue(restarted.isApproved(first.candidate))
        val retainedIdentity = File(root, "trust/package-trust-v1.state").readBytes()
        restarted.requireRetainedIdentityForRemoval(first.candidate.manifest.sourceId)
        assertArrayEquals(retainedIdentity, File(root, "trust/package-trust-v1.state").readBytes())
        assertEquals(ExtensionInstallError.REPLAY_REJECTED, assertThrows(ExtensionInstallException::class.java) {
            installer.prepare(original.writeToTemporaryFile())
        }.error)
        val modified = installer.prepare(unsignedFixture(version = first.candidate.manifest.version.original,
            payload = "export const changed = true;".toByteArray()).writeToTemporaryFile())
        assertEquals(first.candidate.manifest.version, modified.candidate.manifest.version)
        assertFalse(first.candidate.packageSha256 == modified.candidate.packageSha256)
        assertFalse(restarted.isApproved(modified.candidate))
        assertEquals(ExtensionInstallError.PACKAGE_GRANT_REQUIRED, assertThrows(ExtensionInstallException::class.java) {
            installer.activate(modified, ExtensionInstallApproval.approve(modified))
        }.error)
        assertEquals(first.candidate.packageSha256, installer.readVerifiedActive(first.candidate.manifest.sourceId)?.packageSha256)
        trust.approveLocalUnsigned(modified, allowPublisherTransition = false)
        installer.activate(modified, ExtensionInstallApproval.approve(modified))
        assertTrue(PackageTrustRegistry(File(root, "trust")).isApproved(modified.candidate))
        assertEquals(modified.candidate.packageSha256, installer.readVerifiedActive(modified.candidate.manifest.sourceId)?.packageSha256)
    }

    @Test
    fun pinnedSignedIdentityTransitionsOnlyAfterUninstallAndExplicitExactConsentThenCanReturn() {
        val root = Files.createTempDirectory("unsigned-pin-transition").toFile()
        val signed = signedFixture(version = "1.0.0")
        val signedReturn = signedFixture(version = "3.0.0")
        val key = PublisherKey(signed.publisher.keyId, signed.publisher.publicKey.copyOf(), PublisherTrust.USER_ADDED)
        val trust = PackageTrustRegistry(File(root, "trust"))
        val installer = newInstaller(root, HxpArchiveVerifier(InMemoryPublisherKeyStore(listOf(key))), trust)
        val original = installer.prepare(signed.writeToTemporaryFile())
        trust.approve(original, key, retainPublisherKey = true)
        installer.activate(original, ExtensionInstallApproval.approve(original))
        assertEquals(ExtensionInstallError.KEY_ROTATION_NOT_AUTHORIZED, assertThrows(ExtensionInstallException::class.java) {
            installer.prepare(unsignedFixture().writeToTemporaryFile())
        }.error)
        File(root, "no-backup/extensions/active/org.tsuyomi.wenku8.hxp").delete()
        val local = installer.prepare(unsignedFixture().writeToTemporaryFile())
        assertTrue(local.requiresPublisherTransition)
        assertEquals(PackageTrustError.PUBLISHER_TRANSITION_REQUIRES_CONFIRMATION, assertThrows(PackageTrustException::class.java) {
            trust.approveLocalUnsigned(local, allowPublisherTransition = false)
        }.error)
        trust.approveLocalUnsigned(local, allowPublisherTransition = true)
        assertFalse(trust.isApproved(local.candidate))
        assertEquals(ExtensionInstallError.APPROVAL_MISMATCH, assertThrows(ExtensionInstallException::class.java) {
            installer.activate(local, ExtensionInstallApproval.approve(original))
        }.error)
        assertFalse(trust.isApproved(local.candidate))
        assertEquals(ExtensionInstallError.PACKAGE_GRANT_REQUIRED, assertThrows(ExtensionInstallException::class.java) {
            installer.activate(local, ExtensionInstallApproval.approve(local))
        }.error)
        trust.approveLocalUnsigned(local, allowPublisherTransition = true)
        installer.activate(local, ExtensionInstallApproval.approve(local))
        val restarted = PackageTrustRegistry(File(root, "trust"))
        assertTrue(restarted.isApproved(local.candidate))
        assertEquals(key.fingerprint, restarted.publisherKeys.resolve(key.keyId)?.fingerprint)

        File(root, "no-backup/extensions/active/org.tsuyomi.wenku8.hxp").delete()
        val returning = installer.prepare(signedReturn.writeToTemporaryFile())
        assertTrue(returning.requiresPublisherTransition)
        assertEquals(PackageTrustError.SOURCE_IDENTITY_CONFLICT, assertThrows(PackageTrustException::class.java) {
            trust.approve(returning, key)
        }.error)
        trust.approve(returning, key, allowPublisherTransition = true)
        assertFalse(trust.isApproved(returning.candidate))
        assertEquals(ExtensionInstallError.APPROVAL_MISMATCH, assertThrows(ExtensionInstallException::class.java) {
            installer.activate(returning, ExtensionInstallApproval.approve(local))
        }.error)
        assertFalse(trust.isApproved(returning.candidate))
        assertEquals(ExtensionInstallError.PACKAGE_GRANT_REQUIRED, assertThrows(ExtensionInstallException::class.java) {
            installer.activate(returning, ExtensionInstallApproval.approve(returning))
        }.error)
        trust.approve(returning, key, allowPublisherTransition = true)
        installer.activate(returning, ExtensionInstallApproval.approve(returning))
        assertTrue(PackageTrustRegistry(File(root, "trust")).isApproved(returning.candidate))
        assertFalse(PackageTrustRegistry(File(root, "trust")).isApproved(local.candidate))
    }

    @Test
    fun failedPostWriteTrustCommitRestoresPreviousArchiveAndForgetsPendingConsent() {
        val root = Files.createTempDirectory("unsigned-rollback").toFile()
        val trust = PackageTrustRegistry(File(root, "trust"))
        val failingTrust = object : PackageActivationTrust by trust {
            override fun activationSucceeded(prepared: PreparedExtensionInstall) {
                throw PackageTrustException(PackageTrustError.STORAGE_UNAVAILABLE)
            }
        }
        val installer = newInstaller(root, HxpArchiveVerifier(InMemoryPublisherKeyStore(emptyList())), failingTrust)
        val prepared = installer.prepare(unsignedFixture().writeToTemporaryFile())
        trust.approveLocalUnsigned(prepared, allowPublisherTransition = false)
        assertEquals(PackageTrustError.STORAGE_UNAVAILABLE, assertThrows(PackageTrustException::class.java) {
            installer.activate(prepared, ExtensionInstallApproval.approve(prepared))
        }.error)
        assertFalse(trust.isApproved(prepared.candidate))
        assertEquals(null, installer.readVerifiedActive(prepared.candidate.manifest.sourceId))
        assertEquals(ExtensionInstallError.PACKAGE_GRANT_REQUIRED, assertThrows(ExtensionInstallException::class.java) {
            installer.activate(prepared, ExtensionInstallApproval.approve(prepared))
        }.error)
    }

    @Test
    fun failedSignedActivationDoesNotRetainUnknownKeyOrGrant() {
        for (postWriteFailure in listOf(false, true)) {
            val root = Files.createTempDirectory("signed-activation-failure").toFile()
            try {
                val fixture = signedFixture()
                val publisher = PublisherKey(fixture.publisher.keyId, fixture.publisher.publicKey, PublisherTrust.USER_ADDED)
                val trustDirectory = File(root, "trust")
                val trust = PackageTrustRegistry(trustDirectory)
                val activationTrust = if (postWriteFailure) object : PackageActivationTrust by trust {
                    override fun activationSucceeded(prepared: PreparedExtensionInstall) {
                        throw PackageTrustException(PackageTrustError.STORAGE_UNAVAILABLE)
                    }
                } else trust
                val installer = newInstaller(root, HxpArchiveVerifier(InMemoryPublisherKeyStore(listOf(publisher))), activationTrust)
                val archive = fixture.writeToTemporaryFile()
                val prepared = try { installer.prepare(archive) } finally { archive.delete() }
                if (!postWriteFailure) {
                    repeat(16) { File(root, "no-backup/extensions/occupied-$it").writeText("occupied") }
                }
                trust.approve(prepared, publisher, retainPublisherKey = true)
                if (postWriteFailure) {
                    assertEquals(PackageTrustError.STORAGE_UNAVAILABLE, assertThrows(PackageTrustException::class.java) {
                        installer.activate(prepared, ExtensionInstallApproval.approve(prepared))
                    }.error)
                } else {
                    assertEquals(ExtensionInstallError.STORAGE_UNAVAILABLE, assertThrows(ExtensionInstallException::class.java) {
                        installer.activate(prepared, ExtensionInstallApproval.approve(prepared))
                    }.error)
                }
                val restarted = PackageTrustRegistry(trustDirectory)
                assertEquals(null, restarted.publisherKeys.resolve(publisher.keyId))
                assertFalse(restarted.isApproved(prepared.candidate))
                assertEquals(null, installer.readVerifiedActive(prepared.candidate.manifest.sourceId))
                assertEquals(ExtensionInstallError.PACKAGE_GRANT_REQUIRED, assertThrows(ExtensionInstallException::class.java) {
                    trust.requireExecutable(prepared.candidate)
                }.error)
            } finally {
                root.deleteRecursively()
            }
        }
    }

}
