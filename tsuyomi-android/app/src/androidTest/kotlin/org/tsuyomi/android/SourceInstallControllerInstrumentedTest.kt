/*
 * SPDX-FileCopyrightText: 2026 Tsuyomi Contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package org.tsuyomi.android

import java.io.File
import kotlinx.coroutines.runBlocking
import org.bouncycastle.crypto.params.Ed25519PrivateKeyParameters
import org.bouncycastle.crypto.signers.Ed25519Signer
import org.erdtman.jcs.JsonCanonicalizer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.tsuyomi.feature.browse.BrowseUiState
import org.tsuyomi.feature.browse.BrowseCatalogAction
import org.tsuyomi.feature.browse.BrowseInstallFailure
import android.net.Uri
import androidx.test.platform.app.InstrumentationRegistry
import java.time.Instant
import java.util.Base64
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import org.tsuyomi.shared.librarydomain.LibraryBook
import org.tsuyomi.shared.librarydomain.RemoteMirrorBookSnapshot
import org.tsuyomi.core.database.RemoteMirrorReplaceRequest
import org.tsuyomi.core.security.SourceCredentialPartition
import org.tsuyomi.core.security.SourceCredentialStore
import org.tsuyomi.core.security.SourceCredentialTransferStep
import org.tsuyomi.core.security.VerifiedBrowserSession
import org.tsuyomi.core.security.VerifiedBrowserSessionStore
import org.tsuyomi.shared.sourcecontract.HttpsOrigin
import org.tsuyomi.source.extensionmanager.OfficialRepositoryClient
import org.tsuyomi.source.extensionmanager.PublisherKey
import org.tsuyomi.source.extensionmanager.PublisherTrust
import org.tsuyomi.source.extensionmanager.RepositoryFetcher
import org.tsuyomi.source.extensionmanager.PackageTrustRegistry
import org.tsuyomi.source.extensionmanager.RepositoryFetchError
import org.tsuyomi.source.extensionmanager.RepositoryFetchException
import org.tsuyomi.source.extensionmanager.RepositorySubscriptionRegistry
import org.tsuyomi.source.extensionmanager.RepositoryRoot
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream
import org.json.JSONObject
import org.json.JSONArray

@RunWith(AndroidJUnit4::class)
internal class SourceInstallControllerInstrumentedTest : SourceFlowInstrumentedTestFixture() {
    @Test
    fun approvalForAnotherArchiveCannotActivateTheCurrentCandidate() = runBlocking {
        val active = installFixture()
        val install = SourceInstallController(context, library)
        install.restoreInstalled()
        val archive = assemblePendingSourceApproval()
        try {
            install.prepare(Uri.fromFile(archive), context.contentResolver)
            assertTrue(install.state is BrowseUiState.Approval)
            install.approve(false, expectedPackageSha256 = active.packageSha256)
            assertEquals(active.packageSha256, install.activePackage?.packageSha256)
            assertTrue(install.state is BrowseUiState.Failure)
            install.prepare(Uri.fromFile(archive), context.contentResolver)
            val shown = install.state as BrowseUiState.Approval
            install.approve(false, expectedPackageSha256 = shown.packageSha256)
            assertEquals(shown.packageSha256, install.activePackage?.packageSha256)
        } finally {
            archive.delete()
        }
    }

    @Test
    fun compatiblePublisherUpdateAndOwnedCookieEvolutionKeepOfflineOwnerWhileAnotherUidCannotAdoptIt() = runBlocking {
        val original = installFixture()
        val source = original.manifest.sourceId.value
        putCredential(source)
        val partition = SourceCredentialPartition(source, HttpsOrigin("https://www.wenku8.net"))
        val sessions = VerifiedBrowserSessionStore(context)
        val before = requireNotNull(sessions.getSnapshot(partition))
        val owner = SourceGatewayFactory.durableOwner(context, original)
        val book = summary(source, "durable-update", "Retained offline")
        val document = org.tsuyomi.shared.sourcecontract.ReaderDocument(
            org.tsuyomi.shared.locator.DocumentIdentity(book.identity, "chapter"), "Retained",
            listOf(org.tsuyomi.shared.sourcecontract.ReaderBlock.Paragraph("p1", "Private retained text")))
        val store = NormalizedSourceStore(context)
        store.writeDocument(book.identity, document, owner)
        sessions.put(partition, before.session.copy(requestCookies = "different_cookie_name=owned-refresh", userAgent = "evolved-agent"))
        assertEquals(owner, SourceGatewayFactory.durableOwner(context, original))
        assertFalse(before.storageRevision == sessions.getSnapshot(partition)?.storageRevision)
        val archive = assemblePendingSourceApproval()
        try {
            val installer = SourceInstallController(context, library)
            installer.restoreInstalled()
            installer.prepare(Uri.fromFile(archive), context.contentResolver)
            val approval = installer.state as BrowseUiState.Approval
            assertFalse(approval.requiresSessionChoice)
            installer.approve(false, expectedPackageSha256 = approval.packageSha256)
            val updated = requireNotNull(installer.activePackage)
            assertEquals(original.publisherFingerprint, updated.publisherFingerprint)
            assertFalse(original.packageSha256 == updated.packageSha256)
            assertEquals(owner, SourceGatewayFactory.durableOwner(context, updated))
            assertEquals(document, store.readDocument(book.identity, "chapter", owner))
            // Sources without stable-UID capability must never promote a legacy session into a stableUid.
            assertFalse(SourceGatewayFactory.requiresStableHandoverUid(updated))
            assertFalse(SourceGatewayFactory.observeDurableAccount(context, updated, "42"))
            assertEquals(owner, SourceGatewayFactory.durableOwner(context, updated))
            assertEquals(document, store.readDocument(book.identity, "chapter", owner))
        } finally { archive.delete() }

        // Signed source with stable-UID capability preserves owner across cookie evolution and compatible update,
        // promotes on first observed UID, and rejects a conflicting UID with reverification required.
        val accountSource = "org.tsuyomi.test.durable-account"
        val keyId = "durable-account-test-key"
        val privateKey = Ed25519PrivateKeyParameters(ByteArray(32) { (it + 37).toByte() }, 0)
        val publicKey = Base64.getEncoder().encodeToString(privateKey.generatePublicKey().encoded)
        val accountV1 = assembleSignedAccountCandidate(accountSource, "1.0.0", keyId, privateKey)
        val accountV2 = assembleSignedAccountCandidate(accountSource, "1.1.0", keyId, privateKey)
        try {
            val installer = SourceInstallController(context, library)
            installer.restoreInstalled()
            installer.prepare(Uri.fromFile(accountV1), context.contentResolver)
            installer.providePublisherKey(publicKey)
            installer.approve(allowDowngrade = false, allowNonOfficial = true)
            val installedV1 = requireNotNull(installer.activePackage)
            assertEquals(accountSource, installedV1.manifest.sourceId.value)
            assertTrue(SourceGatewayFactory.requiresStableHandoverUid(installedV1))
            putCredential(accountSource)
            val accountPartition = SourceCredentialPartition(accountSource, HttpsOrigin("https://www.wenku8.net"))
            val initialAccountSession = requireNotNull(sessions.getSnapshot(accountPartition))
            val initialAccountOwner = SourceGatewayFactory.durableOwner(context, installedV1)
            val accountBook = summary(accountSource, "durable-account-book", "Retained account offline")
            val accountDocument = org.tsuyomi.shared.sourcecontract.ReaderDocument(
                org.tsuyomi.shared.locator.DocumentIdentity(accountBook.identity, "chapter"), "Retained account",
                listOf(org.tsuyomi.shared.sourcecontract.ReaderBlock.Paragraph("p1", "Private account text")))
            store.writeDocument(accountBook.identity, accountDocument, initialAccountOwner)
            sessions.put(accountPartition, initialAccountSession.session.copy(requestCookies = "rotated=account-refresh", userAgent = "account-agent"))
            assertEquals(initialAccountOwner, SourceGatewayFactory.durableOwner(context, installedV1))
            installer.prepare(Uri.fromFile(accountV2), context.contentResolver)
            val upgradeApproval = installer.state as BrowseUiState.Approval
            assertFalse(upgradeApproval.requiresSessionChoice)
            installer.approve(allowDowngrade = false, allowNonOfficial = true, expectedPackageSha256 = upgradeApproval.packageSha256)
            val installedV2 = requireNotNull(installer.activePackage)
            assertEquals(installedV1.publisherFingerprint, installedV2.publisherFingerprint)
            assertFalse(installedV1.packageSha256 == installedV2.packageSha256)
            assertEquals(initialAccountOwner, SourceGatewayFactory.durableOwner(context, installedV2))
            assertEquals(accountDocument, store.readDocument(accountBook.identity, "chapter", initialAccountOwner))
            assertTrue(SourceGatewayFactory.observeDurableAccount(context, installedV2, "42"))
            val promotedOwner = SourceGatewayFactory.durableOwner(context, installedV2)
            assertFalse(initialAccountOwner == promotedOwner)
            assertEquals(accountDocument, store.readDocument(accountBook.identity, "chapter", promotedOwner))
            assertTrue(runCatching { SourceGatewayFactory.observeDurableAccount(context, installedV2, "99") }.isFailure)
            assertFalse(SourceGatewayFactory.canUseOwner(context, installedV2))
            val otherOwner = SourceGatewayFactory.deriveDurableOwner(accountSource, requireNotNull(installedV2.publisherFingerprint), "99", null)
            assertNull(store.readDocument(accountBook.identity, "chapter", otherOwner))
        } finally {
            accountV1.delete()
            accountV2.delete()
        }
    }

    @Test
    fun unknownLocalPublisherRequiresVerifiedKeyAndExplicitConsentBeforeDurableExecution() = runBlocking {
        val application = context.applicationContext as TsuyomiApplication
        val trustDirectory = File(context.noBackupFilesDir, "package-trust")
        trustDirectory.listFiles()?.filter { it.isFile }?.forEach { it.delete() }
        application.packageTrust.reload()
        val descriptor = JSONObject(InstrumentationRegistry.getInstrumentation().context.assets
            .open("repository/source-user-consent.json").bufferedReader().use { it.readText() })
        val publicKey = descriptor.getJSONObject("provenance").getJSONObject("publisher").getString("publicKeyBase64")
        val archive = assembleSignedSwitchOverlay("source-user-consent")
        try {
            val install = SourceInstallController(context, library)
            install.prepare(Uri.fromFile(archive), context.contentResolver)
            assertTrue(install.state is BrowseUiState.PublisherKeyRequired)
            assertEquals(null, install.activePackage)
            install.dismissApproval()
            assertTrue(install.installedPackages.isEmpty())
            install.prepare(Uri.fromFile(archive), context.contentResolver)
            install.providePublisherKey("AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA=")
            assertTrue(install.state is BrowseUiState.Failure)
            assertEquals(null, install.activePackage)
            assertEquals(null, application.packageTrust.publisherKeys.resolve("tsuyomi-user-consent-test"))
            install.dismissFailure()
            install.prepare(Uri.fromFile(archive), context.contentResolver)
            install.providePublisherKey(publicKey)
            assertTrue((install.state as BrowseUiState.Approval).requiresNonOfficialConsent)
            install.approve(allowDowngrade = false)
            assertTrue(install.state is BrowseUiState.Approval)
            assertEquals(null, install.activePackage)
            install.dismissApproval()
            assertEquals(null, application.packageTrust.publisherKeys.resolve("tsuyomi-user-consent-test"))
            install.prepare(Uri.fromFile(archive), context.contentResolver)
            install.providePublisherKey(publicKey)
            val occupied = List(16) { File(context.noBackupFilesDir, "extensions/occupied-$it") }
            try {
                val directory = requireNotNull(occupied.first().parentFile)
                check(directory.isDirectory || directory.mkdirs())
                occupied.forEach { it.writeText("occupied") }
                install.approve(allowDowngrade = false, allowNonOfficial = true)
                assertEquals(BrowseInstallFailure.STORAGE, (install.state as BrowseUiState.Failure).reason)
                assertFalse((install.state as BrowseUiState.Failure).inventory)
                assertEquals(null, install.activePackage)
                assertEquals(null, application.packageTrust.publisherKeys.resolve("tsuyomi-user-consent-test"))
                val afterFailure = PackageTrustRegistry(trustDirectory)
                assertEquals(null, afterFailure.publisherKeys.resolve("tsuyomi-user-consent-test"))
                val candidate = org.tsuyomi.source.extensionmanager.HxpArchiveVerifier(
                    org.tsuyomi.source.extensionmanager.InMemoryPublisherKeyStore(listOf(PublisherKey(
                        "tsuyomi-user-consent-test", Base64.getDecoder().decode(publicKey), PublisherTrust.USER_ADDED,
                    ))),
                ).verify(archive)
                assertFalse(afterFailure.isApproved(candidate))
                val retry = SourceInstallController(context, library, packageTrust = afterFailure)
                retry.restoreInstalled()
                assertEquals(null, retry.activePackage)
                retry.prepare(Uri.fromFile(archive), context.contentResolver)
                assertTrue(retry.state is BrowseUiState.PublisherKeyRequired)
                retry.dismissApproval()
            } finally {
                occupied.forEach { it.delete() }
            }
            install.dismissFailure()
            install.prepare(Uri.fromFile(archive), context.contentResolver)
            assertTrue(install.state is BrowseUiState.PublisherKeyRequired)
            install.providePublisherKey(publicKey)
            install.approve(allowDowngrade = false, allowNonOfficial = true)
            val active = requireNotNull(install.activePackage)
            assertTrue(application.packageTrust.isApproved(active))
            val restoredTrust = org.tsuyomi.source.extensionmanager.PackageTrustRegistry(trustDirectory)
            assertTrue(restoredTrust.isApproved(active))
            val restored = SourceInstallController(context, library)
            restored.restoreInstalled()
            assertEquals(active.packageSha256, restored.activePackage?.packageSha256)
            assertTrue(restored.uninstall(active.manifest.sourceId.value, restored.managementRevision))
            restored.prepare(Uri.fromFile(archive), context.contentResolver)
            assertTrue(restored.state is BrowseUiState.Approval)
            restored.approve(allowDowngrade = false, allowNonOfficial = true)
            assertEquals(active.packageSha256, restored.activePackage?.packageSha256)
        } finally {
            archive.delete()
        }
    }

    @Test
    fun managementWriteFailureAfterCommitLeavesNoPartialPolicyAndRestoresForward() = runBlocking {
        val source = "org.tsuyomi.management"
        val archive = assembleUnsignedCandidate("9.9.8", source)
        val install = fixtureInstaller
        val journal = File(context.noBackupFilesDir, "extensions/activation/rollback")
        val premature = AtomicBoolean()
        val interrupted = AtomicBoolean()
        try {
            install.restoreInstalled()
            install.prepare(Uri.fromFile(archive), context.contentResolver)
            val digest = (install.state as BrowseUiState.Approval).packageSha256
            queryObserver = { sql ->
                if (sql.startsWith("INSERT", ignoreCase = true) &&
                    (sql.contains("source_remote_policy") || sql.contains("source_availability"))) {
                    if (journal.exists()) premature.set(true)
                    if (sql.contains("source_availability")) interrupted.set(true)
                }
            }
            // Query callbacks observe SQL on a separate coroutine. Fail the actual write in SQLite.
            val db = database.openHelper.writableDatabase
            db.execSQL("CREATE TRIGGER reject_availability BEFORE INSERT ON source_availability " +
                "BEGIN SELECT RAISE(ABORT, 'Interrupted availability write'); END")
            try {
                install.approve(false, allowUnsignedRisk = true, expectedPackageSha256 = digest)
            } finally {
                queryObserver = null
                db.execSQL("DROP TRIGGER reject_availability")
            }
            assertTrue(interrupted.get())
            assertFalse(premature.get())
            assertFalse(journal.exists())
            assertTrue(install.state is BrowseUiState.Failure)
            assertNull(install.activePackage)
            assertNull(install.sourcePolicies[source])
            assertNull(library.sourceRemotePolicy(source))
            assertNull(library.sourceAvailability(source))
            install.restoreInstalled()
            assertEquals(digest, install.activePackage?.packageSha256)
            assertEquals("local-unsigned:$digest", library.sourceRemotePolicy(source)?.trustedPublisherFingerprint)
            assertTrue(requireNotNull(library.sourceAvailability(source)).available)
        } finally {
            queryObserver = null
            archive.delete()
        }
    }

    @Test
    fun unsignedSameVersionReplacementRequiresFreshExactConsentAndIsUnavailableToBackgroundUpdates() = runBlocking {
        val first = assembleUnsignedCandidate("9.9.8")
        val changed = assembleUnsignedCandidate("9.9.8", archiveComment = "unapproved-same-version-replacement")
        try {
            val install = SourceInstallController(context, library)
            install.prepare(Uri.fromFile(first), context.contentResolver)
            val approval = install.state as BrowseUiState.Approval
            assertEquals(org.tsuyomi.feature.browse.BrowsePublisherIdentity.LOCAL_UNSIGNED, approval.publisherIdentity)
            assertFalse(approval.requiresUnsignedIdentityTransition)
            assertEquals(null, install.activePackage)
            install.approve(false, expectedPackageSha256 = approval.packageSha256)
            assertTrue(install.state is BrowseUiState.Approval)
            assertEquals(null, install.activePackage)
            install.dismissApproval()
            assertFalse((context.applicationContext as TsuyomiApplication).packageTrust
                .isApproved(org.tsuyomi.source.extensionmanager.HxpArchiveVerifier(
                    OfficialRepositoryConfiguration.publisherKeys(null),
                ).verify(first)))

            install.prepare(Uri.fromFile(first), context.contentResolver)
            install.approve(
                allowDowngrade = false,
                allowUnsignedRisk = true,
                expectedPackageSha256 = (install.state as BrowseUiState.Approval).packageSha256,
            )
            val active = requireNotNull(install.activePackage)
            assertEquals(null, active.publisherFingerprint)
            assertTrue((context.applicationContext as TsuyomiApplication).packageTrust.isApproved(active))
            val restored = SourceInstallController(context, library)
            restored.restoreInstalled()
            assertEquals(active.packageSha256, restored.activePackage?.packageSha256)
            val runtime = UpdateSourceRuntime(context, library)
            assertTrue(runtime.publish {
                assertTrue((context.applicationContext as TsuyomiApplication).extensionMutationMutex.isLocked)
                assertEquals(active.packageSha256, runtime.currentSource(active.manifest.sourceId.value)?.lease?.packageSha256)
                true
            })

            restored.prepare(Uri.fromFile(changed), context.contentResolver)
            val changedApproval = restored.state as BrowseUiState.Approval
            assertFalse(changedApproval.packageSha256 == active.packageSha256)
            restored.approve(false, expectedPackageSha256 = changedApproval.packageSha256)
            assertTrue(restored.state is BrowseUiState.Approval)
            assertEquals(active.packageSha256, restored.activePackage?.packageSha256)
            restored.dismissApproval()
            assertEquals(active.packageSha256, restored.activePackage?.packageSha256)
            val activeArchive = File(context.noBackupFilesDir, "extensions/active/${active.manifest.sourceId.value}.hxp")
            activeArchive.writeBytes(changed.readBytes())
            assertEquals(null, runtime.currentSource(active.manifest.sourceId.value))
            val uncheckedRestore = SourceInstallController(context, library)
            uncheckedRestore.restoreInstalled()
            assertEquals(null, uncheckedRestore.activePackage)
            assertTrue(uncheckedRestore.state is BrowseUiState.Failure)
            assertFalse(requireNotNull(library.sourceAvailability(active.manifest.sourceId.value)).available)
        } finally {
            first.delete()
            changed.delete()
        }
    }

    @Test
    fun signerTransitionOffersCancelableTransferAndClearWithoutUninstallOrProgressLoss() = runBlocking {
        val signed = installFixture()
        val sourceId = signed.manifest.sourceId.value
        val book = summary(sourceId, "transition", "保留书籍")
        library.addToLibrary(org.tsuyomi.shared.librarydomain.LibraryBook(
            identity = book.identity, title = book.title, author = book.author,
            coverUrl = book.coverUrl, canonicalUrl = book.canonicalUrl,
            addedAt = SOURCE_FLOW_TEST_TIME, metadataUpdatedAt = SOURCE_FLOW_TEST_TIME,
        ))
        val progress = org.tsuyomi.shared.librarydomain.ReadingProgress(
            book.identity,
            org.tsuyomi.shared.locator.ReaderLocator(
                document = org.tsuyomi.shared.locator.DocumentIdentity(book.identity, "chapter-1"),
                blockId = "p1", characterOffset = 7, chapterProgress = 0.4,
                capturedAt = SOURCE_FLOW_TEST_TIME,
            ),
        )
        library.saveProgress(progress)
        putCredential(sourceId)
        val partition = SourceCredentialPartition(sourceId, HttpsOrigin("https://www.wenku8.net"))
        val retainedCredentials = VerifiedBrowserSessionStore(context).getSnapshot(partition)?.session
        val candidate = assembleUnsignedCandidate("9.9.8")
        try {
            val install = SourceInstallController(context, library)
            install.restoreInstalled()
            install.prepare(Uri.fromFile(candidate), context.contentResolver)
            val approval = install.state as BrowseUiState.Approval
            assertTrue(approval.requiresUnsignedIdentityTransition)
            assertTrue(approval.requiresSessionChoice)
            install.approve(false, allowUnsignedRisk = true, allowUnsignedIdentityTransition = true,
                expectedPackageSha256 = approval.packageSha256)
            assertTrue(install.state is BrowseUiState.Approval)
            assertEquals(signed.packageSha256, install.activePackage?.packageSha256)
            install.selectSessionChoice(org.tsuyomi.feature.browse.BrowseSessionChoice.CLEAR)
            install.dismissApproval()
            assertEquals(signed.packageSha256, install.activePackage?.packageSha256)
            assertEquals(retainedCredentials, VerifiedBrowserSessionStore(context).getSnapshot(partition)?.session)
            assertEquals(progress, library.progress(book.identity))

            install.prepare(Uri.fromFile(candidate), context.contentResolver)
            install.selectSessionChoice(org.tsuyomi.feature.browse.BrowseSessionChoice.TRANSFER)
            install.approve(
                allowDowngrade = false,
                allowUnsignedRisk = true,
                allowUnsignedIdentityTransition = true,
                expectedPackageSha256 = (install.state as BrowseUiState.Approval).packageSha256,
            )
            val unsigned = requireNotNull(install.activePackage)
            assertEquals(candidate.readBytes().let(::digest), unsigned.packageSha256)
            assertEquals(null, unsigned.publisherFingerprint)
            assertTrue(requireNotNull(library.sourceAvailability(sourceId)).available)
            assertEquals(progress, library.progress(book.identity))
            assertEquals(retainedCredentials, VerifiedBrowserSessionStore(context).getSnapshot(partition)?.session)
            val restored = SourceInstallController(context, library)
            restored.restoreInstalled()
            assertEquals(unsigned.packageSha256, restored.activePackage?.packageSha256)
            assertEquals(retainedCredentials, VerifiedBrowserSessionStore(context).getSnapshot(partition)?.session)
            val signedArchive = File.createTempFile("signed-return-", ".hxp", context.cacheDir)
            try {
                context.assets.open("wenku8-fixture.hxp").use { input ->
                    signedArchive.outputStream().use(input::copyTo)
                }
                restored.prepare(Uri.fromFile(signedArchive), context.contentResolver)
                val signedApproval = restored.state as BrowseUiState.Approval
                assertTrue(signedApproval.requiresSignedIdentityTransition)
                restored.approve(false, expectedPackageSha256 = signedApproval.packageSha256)
                assertTrue(restored.state is BrowseUiState.Approval)
                assertEquals(unsigned.packageSha256, restored.activePackage?.packageSha256)
                restored.selectSessionChoice(org.tsuyomi.feature.browse.BrowseSessionChoice.CLEAR)
                restored.approve(
                    allowDowngrade = true,
                    allowLegacyMigration = true,
                    expectedPackageSha256 = signedApproval.packageSha256,
                )
                assertEquals(signed.packageSha256, restored.activePackage?.packageSha256)
                assertEquals(progress, library.progress(book.identity))
                assertEquals(null, VerifiedBrowserSessionStore(context).getSnapshot(partition))
            } finally {
                signedArchive.delete()
            }
        } finally {
            candidate.delete()
        }
    }

    @Test
    fun differentSignedPublisherTransferIsExactCancelableAndRollbackPreservesHostData() = runBlocking {
        val signed = installFixture()
        val sourceId = signed.manifest.sourceId.value
        val book = summary(sourceId, "signed-transition", "保留的签名来源书籍")
        library.addToLibrary(org.tsuyomi.shared.librarydomain.LibraryBook(
            identity = book.identity, title = book.title, author = book.author,
            coverUrl = book.coverUrl, canonicalUrl = book.canonicalUrl,
            addedAt = SOURCE_FLOW_TEST_TIME, metadataUpdatedAt = SOURCE_FLOW_TEST_TIME,
        ))
        val retainedBook = requireNotNull(library.book(book.identity))
        val progress = org.tsuyomi.shared.librarydomain.ReadingProgress(book.identity,
            org.tsuyomi.shared.locator.ReaderLocator(
                document = org.tsuyomi.shared.locator.DocumentIdentity(book.identity, "chapter-1"),
                blockId = "p1", characterOffset = 7, chapterProgress = 0.4,
                capturedAt = SOURCE_FLOW_TEST_TIME,
            ))
        library.saveProgress(progress)
        putCredential(sourceId)
        val partition = SourceCredentialPartition(sourceId, HttpsOrigin("https://www.wenku8.net"))
        val retainedCredentials = requireNotNull(VerifiedBrowserSessionStore(context).getSnapshot(partition)).session
        val application = context.applicationContext as TsuyomiApplication
        val keyId = "signed-local-transition-test"
        val privateKey = Ed25519PrivateKeyParameters(ByteArray(32) { (it + 71).toByte() }, 0)
        val publicKey = Base64.getEncoder().encodeToString(privateKey.generatePublicKey().encoded)
        val archive = assembleSignedPublisherCandidate(keyId, privateKey)
        val expectedDigest = digest(archive.readBytes())
        try {
            val install = SourceInstallController(context, library)
            install.restoreInstalled()
            install.prepare(Uri.fromFile(archive), context.contentResolver)
            assertTrue(install.state is BrowseUiState.PublisherKeyRequired)
            install.providePublisherKey(publicKey)
            assertTrue((install.state as BrowseUiState.Approval).requiresSessionChoice)
            assertEquals(signed.packageSha256, install.activePackage?.packageSha256)
            assertEquals(null, application.packageTrust.publisherKeys.resolve(keyId))
            install.dismissApproval()
            assertEquals(retainedBook, library.book(book.identity))
            assertEquals(progress, library.progress(book.identity))
            assertEquals(retainedCredentials, VerifiedBrowserSessionStore(context).getSnapshot(partition)?.session)
            install.prepare(Uri.fromFile(archive), context.contentResolver)
            install.providePublisherKey(publicKey)
            val declined = install.state as BrowseUiState.Approval
            assertTrue(declined.requiresSignedIdentityTransition)
            assertTrue(declined.requiresNonOfficialConsent)
            assertFalse(declined.isLegacyMigration)
            assertEquals(expectedDigest, declined.packageSha256)
            assertFalse(signed.publisherFingerprint == declined.publisherFingerprint)
            install.approve(false, expectedPackageSha256 = expectedDigest)
            assertTrue(install.state is BrowseUiState.Approval)
            install.approve(false, allowNonOfficial = true, expectedPackageSha256 = expectedDigest)
            assertTrue(install.state is BrowseUiState.Approval)
            install.approve(false, allowLegacyMigration = true, expectedPackageSha256 = expectedDigest)
            assertTrue(install.state is BrowseUiState.Approval)
            assertEquals(signed.packageSha256, install.activePackage?.packageSha256)
            assertEquals(null, application.packageTrust.publisherKeys.resolve(keyId))
            install.dismissApproval()
            val cancelled = SourceInstallController(context, library)
            cancelled.restoreInstalled()
            assertEquals(signed.packageSha256, cancelled.activePackage?.packageSha256)
            assertEquals(null, application.packageTrust.publisherKeys.resolve(keyId))

            cancelled.prepare(Uri.fromFile(archive), context.contentResolver)
            assertTrue(cancelled.state is BrowseUiState.PublisherKeyRequired)
            cancelled.providePublisherKey(publicKey)
            val approval = cancelled.state as BrowseUiState.Approval
            assertTrue(approval.requiresSignedIdentityTransition)
            assertEquals(expectedDigest, approval.packageSha256)
            cancelled.selectSessionChoice(org.tsuyomi.feature.browse.BrowseSessionChoice.CLEAR)
            val occupied = List(16) { File(context.noBackupFilesDir, "extensions/occupied-transition-$it").apply { writeText("occupied") } }
            try {
                cancelled.approve(false, allowLegacyMigration = true, allowNonOfficial = true, expectedPackageSha256 = expectedDigest)
                assertTrue(cancelled.state is BrowseUiState.Failure)
                assertEquals(signed.packageSha256, cancelled.activePackage?.packageSha256)
                assertEquals(retainedCredentials, VerifiedBrowserSessionStore(context).getSnapshot(partition)?.session)
                assertEquals(null, application.packageTrust.publisherKeys.resolve(keyId))
                assertEquals(progress, library.progress(book.identity))
            } finally { occupied.forEach { it.delete() } }
            cancelled.prepare(Uri.fromFile(archive), context.contentResolver)
            cancelled.providePublisherKey(publicKey)
            cancelled.selectSessionChoice(org.tsuyomi.feature.browse.BrowseSessionChoice.TRANSFER)
            SourceCredentialStore(context).retirePrivatePartition(sourceId)
            cancelled.approve(false, allowLegacyMigration = true, allowNonOfficial = true, expectedPackageSha256 = expectedDigest)
            assertEquals(BrowseInstallFailure.EXPIRED_APPROVAL, (cancelled.state as BrowseUiState.Failure).reason)
            assertEquals(signed.packageSha256, cancelled.activePackage?.packageSha256)
            assertEquals(retainedCredentials, VerifiedBrowserSessionStore(context).getSnapshot(partition)?.session)
            assertEquals(null, SourceCredentialStore(context).pendingSignerTransfer(sourceId))
            cancelled.prepare(Uri.fromFile(archive), context.contentResolver)
            cancelled.providePublisherKey(publicKey)
            cancelled.selectSessionChoice(org.tsuyomi.feature.browse.BrowseSessionChoice.TRANSFER)
            cancelled.approve(
                allowDowngrade = false,
                allowLegacyMigration = true,
                allowNonOfficial = true,
                expectedPackageSha256 = expectedDigest,
            )
            assertTrue(cancelled.state is BrowseUiState.Installed)
            val replacement = requireNotNull(cancelled.activePackage)
            assertEquals(expectedDigest, replacement.packageSha256)
            assertEquals(sourceId, replacement.manifest.sourceId.value)
            assertEquals(PublisherTrust.USER_ADDED, replacement.publisherTrust)
            assertEquals(digest(privateKey.generatePublicKey().encoded), replacement.publisherFingerprint)
            val restartedTrust = PackageTrustRegistry(File(context.noBackupFilesDir, "package-trust"))
            assertTrue(restartedTrust.isApproved(replacement))
            assertFalse(restartedTrust.isApproved(signed))
            assertEquals(replacement.publisherFingerprint, restartedTrust.publisherKeys.resolve(keyId)?.fingerprint)
            val restored = SourceInstallController(context, library, packageTrust = restartedTrust)
            restored.restoreInstalled()
            assertEquals(expectedDigest, restored.activePackage?.packageSha256)
            assertTrue(requireNotNull(library.sourceAvailability(sourceId)).available)
            assertEquals(retainedBook, library.book(book.identity))
            assertEquals(progress, library.progress(book.identity))
            assertEquals(retainedCredentials, VerifiedBrowserSessionStore(context).getSnapshot(partition)?.session)
        } finally {
            archive.delete()
        }
    }

    @Test
    fun unsignedToUnknownSignedPublisherRetainsKeyOnlyAfterSuccessfulActivation() = runBlocking {
        val application = context.applicationContext as TsuyomiApplication
        val descriptor = JSONObject(InstrumentationRegistry.getInstrumentation().context.assets
            .open("repository/source-user-consent.json").bufferedReader().use { it.readText() })
        val publisher = descriptor.getJSONObject("provenance").getJSONObject("publisher")
        val keyId = publisher.getString("keyId")
        val publicKey = publisher.getString("publicKeyBase64")
        val sourceId = descriptor.getJSONObject("manifest").getString("id")
        val unsigned = assembleUnsignedCandidate("9.9.8", sourceId)
        val signed = assembleSignedSwitchOverlay("source-user-consent")
        val previousMediaDirectories = context.cacheDir.listFiles().orEmpty().map { it.name }.toSet()
        val previousOfflineMediaDirectories = context.noBackupFilesDir.listFiles().orEmpty().map { it.name }.toSet()
        try {
            val install = SourceInstallController(context, library)
            install.prepare(Uri.fromFile(unsigned), context.contentResolver)
            install.approve(false, allowUnsignedRisk = true,
                expectedPackageSha256 = (install.state as BrowseUiState.Approval).packageSha256)
            assertEquals(PublisherTrust.LOCAL_UNSIGNED, requireNotNull(install.activePackage).publisherTrust)
            val oldPackage = requireNotNull(install.activePackage)
            val origin = oldPackage.manifest.capabilities.cookies.origins.first()
            val partition = SourceCredentialPartition(sourceId, origin)
            val sessions = VerifiedBrowserSessionStore(context)
            val credentials = SourceCredentialStore(context)
            val oldBinding = SourceGatewayFactory.handoverBinding(oldPackage)
            val generation = requireNotNull(credentials.beginHandover(oldBinding, credentials.handoverState(sourceId).generation))
            assertTrue(sessions.completeHandover(oldBinding, generation,
                oldBinding.origins.associateWith { savedOrigin ->
                    VerifiedBrowserSession("session=retained-unsigned", "transfer-agent").takeIf { savedOrigin == origin.canonical }
                }, requiresStableUid = true))
            assertTrue(credentials.commitVerifiedUid(oldBinding, credentials.handoverState(sourceId).generation, "42"))
            val oldSession = requireNotNull(sessions.getSnapshot(partition))
            val oldOwner = SourceGatewayFactory.durableOwner(context, oldPackage)
            val dormant = SourceGatewayFactory.deriveDurableOwner(sourceId, "local-unsigned", "dormant", null)
            val book = summary(sourceId, "removed-signer-offline", "Retained offline")
            val mirrorBook = LibraryBook(book.identity, book.title, SOURCE_FLOW_TEST_TIME, SOURCE_FLOW_TEST_TIME)
            library.saveRemoteMirrorSnapshot(RemoteMirrorReplaceRequest(sourceId, oldPackage.manifest.displayName,
                listOf(RemoteMirrorBookSnapshot(mirrorBook, null)), emptyList(), SOURCE_FLOW_TEST_TIME, durableOwner = oldOwner),
                mirrorAlignment = SourceGatewayFactory.mirrorAlignment(context, oldPackage))
            val document = org.tsuyomi.shared.sourcecontract.ReaderDocument(
                org.tsuyomi.shared.locator.DocumentIdentity(book.identity, "chapter"), "Retained body",
                listOf(org.tsuyomi.shared.sourcecontract.ReaderBlock.Paragraph("p1", "Private body retained across removed-package transfer")))
            val records = NormalizedSourceStore(context)
            records.writeDocument(book.identity, document, oldOwner)
            val hidden = summary(sourceId, "dormant-signer-offline", "Dormant")
            val hiddenDocument = document.copy(identity = org.tsuyomi.shared.locator.DocumentIdentity(hidden.identity, "chapter"))
            records.writeDocument(hidden.identity, hiddenDocument, dormant)
            records.bindAuthority(oldOwner, dormant) // Not part of the approved active owner's direct namespace.
            val mediaOrigin = HttpsOrigin("https://media.example")
            val mediaRequest = org.tsuyomi.core.media.api.CoverRequest(sourceId, oldPackage.packageSha256,
                SourceGatewayFactory.mediaCredentialRevision(context, oldPackage), "https://media.example/retained.png",
                targetWidthPx = 4, targetHeightPx = 6, fallback = org.tsuyomi.core.media.api.FallbackSpec("Retained", null))
            val pixel = 0xff13579b.toInt()
            val bitmap = android.graphics.Bitmap.createBitmap(4, 6, android.graphics.Bitmap.Config.ARGB_8888)
            val encoded = try {
                bitmap.eraseColor(pixel)
                java.io.ByteArrayOutputStream().use { bytes ->
                    assertTrue(bitmap.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, bytes))
                    bytes.toByteArray()
                }
            } finally { bitmap.recycle() }
            var mediaReads = 0
            val mediaFactory = org.tsuyomi.core.media.api.CoverRepositoryFactory
            val oldMedia = mediaFactory.create(context, setOf(mediaOrigin), 1_048_576, sourceId, oldPackage.packageSha256,
                mediaRequest.credentialRevision, org.tsuyomi.core.media.api.CoverMediaFetcher { _, _ ->
                    mediaReads++
                    org.tsuyomi.core.media.api.CoverMediaPayload(encoded, "image/png")
                }, oldOwner)
            try {
                oldMedia.cacheForOffline(mediaRequest) { it() }
                assertEquals(pixel, (oldMedia.readOffline(mediaRequest) {} as org.tsuyomi.core.media.api.CoverUiState.Ready).bitmap.getPixel(0, 0))
            } finally { oldMedia.close() }
            assertEquals(1, mediaReads)
            assertTrue(install.uninstall(sourceId, install.managementRevision))
            assertEquals(null, application.packageTrust.publisherKeys.resolve(keyId))
            assertEquals("42", credentials.handoverState(sourceId).stableUid)
            assertEquals(document, records.readDocument(book.identity, "chapter", oldOwner))

            install.prepare(Uri.fromFile(signed), context.contentResolver)
            assertTrue(install.state is BrowseUiState.PublisherKeyRequired)
            install.providePublisherKey(publicKey)
            val declined = install.state as BrowseUiState.Approval
            assertTrue(declined.requiresSignedIdentityTransition)
            assertTrue(declined.canTransferSession)
            install.approve(false, allowNonOfficial = true, expectedPackageSha256 = declined.packageSha256)
            assertTrue(install.state is BrowseUiState.Approval)
            install.dismissApproval()
            assertEquals(null, application.packageTrust.publisherKeys.resolve(keyId))
            assertEquals(null, install.activePackage)
            assertEquals(oldSession.session, sessions.getSnapshot(partition)?.session)
            assertEquals("42", credentials.handoverState(sourceId).stableUid)
            assertEquals(document, records.readDocument(book.identity, "chapter", oldOwner))

            install.prepare(Uri.fromFile(signed), context.contentResolver)
            install.providePublisherKey(publicKey)
            val approval = install.state as BrowseUiState.Approval
            assertEquals(null, application.packageTrust.publisherKeys.resolve(keyId))
            install.selectSessionChoice(org.tsuyomi.feature.browse.BrowseSessionChoice.TRANSFER)
            val expectedOwner = SourceGatewayFactory.deriveDurableOwner(sourceId,
                digest(Base64.getDecoder().decode(publicKey)), "42", null)
            val blockedPath = File(context.noBackupFilesDir, "normalized-source-content/signer-owners/$expectedOwner.json")
            check(blockedPath.mkdirs())
            try {
                install.approve(false, allowLegacyMigration = true, allowNonOfficial = true,
                    expectedPackageSha256 = approval.packageSha256)
                assertTrue(install.state is BrowseUiState.Failure)
                assertEquals(null, install.activePackage)
                assertEquals(null, sessions.getSnapshot(partition))
                assertEquals(SourceCredentialTransferStep.NORMALIZED, credentials.pendingSignerTransfer(sourceId)?.step)
                assertFalse(requireNotNull(library.sourceAvailability(sourceId)).available)
                assertNull(install.trustedInstalledPackage(sourceId))
                assertEquals(null, records.readDocument(book.identity, "chapter", expectedOwner))
                assertFalse(File(context.noBackupFilesDir, "extensions/activation/rollback").exists())
            } finally {
                check(blockedPath.delete())
            }
            val recovered = SourceInstallController(context, library)
            recovered.restoreInstalled()
            val active = requireNotNull(recovered.activePackage)
            assertEquals(digest(signed.readBytes()), active.packageSha256)
            assertEquals(PublisherTrust.USER_ADDED, active.publisherTrust)
            assertEquals(digest(Base64.getDecoder().decode(publicKey)),
                application.packageTrust.publisherKeys.resolve(keyId)?.fingerprint)
            val newOwner = SourceGatewayFactory.durableOwner(context, active)
            assertFalse(oldOwner == newOwner)
            assertEquals(expectedOwner, newOwner)
            assertEquals("42", credentials.handoverState(sourceId).stableUid)
            assertEquals(null, credentials.pendingSignerTransfer(sourceId))
            assertEquals(null, records.readDocument(hidden.identity, "chapter", newOwner))
            assertEquals(hiddenDocument, records.readDocument(hidden.identity, "chapter", dormant))
            assertEquals(oldSession.session, sessions.getSnapshot(partition)?.session)
            assertEquals(oldSession.cachePartitionId, sessions.getSnapshot(partition)?.cachePartitionId)
            assertEquals(document, records.readDocument(book.identity, "chapter", newOwner))
            val mirror = requireNotNull(library.remoteMirrorSnapshot(sourceId, expectedDurableOwner = newOwner,
                mirrorAlignment = SourceGatewayFactory.mirrorAlignment(context, active)))
            assertEquals(listOf(book.identity), mirror.books.map { it.book.identity })
            assertEquals(null, library.remoteMirrorSnapshot(sourceId, expectedDurableOwner = oldOwner))
            val offlineRequest = mediaRequest.copy(packageRevision = active.packageSha256,
                credentialRevision = SourceGatewayFactory.mediaCredentialRevision(context, active))
            val newMedia = mediaFactory.create(context, setOf(mediaOrigin), 1_048_576, sourceId, active.packageSha256,
                offlineRequest.credentialRevision, org.tsuyomi.core.media.api.CoverMediaFetcher { _, _ ->
                    throw AssertionError("Transferred offline media must not fetch")
                }, newOwner)
            try {
                assertEquals(pixel, (newMedia.readOffline(offlineRequest) {} as org.tsuyomi.core.media.api.CoverUiState.Ready).bitmap.getPixel(0, 0))
            } finally { newMedia.close() }
            assertEquals(1, mediaReads)
            val restored = SourceInstallController(context, library)
            restored.restoreInstalled()
            assertEquals(active.packageSha256, restored.activePackage?.packageSha256)
            assertTrue(requireNotNull(library.sourceAvailability(sourceId)).available)
        } finally {
            unsigned.delete()
            signed.delete()
            context.cacheDir.listFiles().orEmpty().filter { it.name.startsWith("cover-") && it.name !in previousMediaDirectories }
                .forEach(File::deleteRecursively)
            context.noBackupFilesDir.listFiles().orEmpty().filter { it.name.startsWith("offline-cover-") && it.name !in previousOfflineMediaDirectories }
                .forEach(File::deleteRecursively)
        }
    }

    @Test
    fun unsignedInstalledSourceSurvivesUnrelatedSubscriptionRevocationAndRemoval() = runBlocking {
        val unsigned = assembleUnsignedCandidate("9.9.8")
        val signed = assembleSignedSwitchOverlay("source-user-consent")
        val directory = File(context.noBackupFilesDir, "unsigned-revocation-scope")
        val descriptor = JSONObject(InstrumentationRegistry.getInstrumentation().context.assets
            .open("repository/source-user-consent.json").bufferedReader().use { it.readText() })
        val root = Ed25519PrivateKeyParameters(ByteArray(32) { (it + 93).toByte() }, 0)
        val now = Instant.now()
        val revokedDigest = digest(unsigned.readBytes())
        val catalog = signedRepositoryCatalog(signed.readBytes(), descriptor, root, now, listOf(revokedDigest))
        val fetcher = object : RepositoryFetcher {
            override fun fetch(url: String, maxBytes: Int): ByteArray {
                check(url == RETRY_INDEX && catalog.size <= maxBytes)
                return catalog
            }
        }
        val official = OfficialRepositoryClient(RepositoryRoot(
            "org.tsuyomi.official-revocation-scope", "https://official.example/index-v1.json",
            PublisherKey("unsigned-official-root", ByteArray(32) { 42 }, PublisherTrust.BUILT_IN_OFFICIAL),
        ), File(directory, "official"))
        val subscriptionsDirectory = File(directory, "subscriptions")
        val grantsDirectory = File(directory, "grants")
        val subscriptions = RepositorySubscriptionRegistry(subscriptionsDirectory, fetcher) { now }
        val trust = PackageTrustRegistry(grantsDirectory)
        val install = SourceInstallController(context, library, official, subscriptions, trust)
        try {
            install.prepare(Uri.fromFile(unsigned), context.contentResolver)
            install.approve(false, allowUnsignedRisk = true,
                expectedPackageSha256 = (install.state as BrowseUiState.Approval).packageSha256)
            val active = requireNotNull(install.activePackage)
            val link = "$RETRY_INDEX#repositoryId=$RETRY_REPOSITORY&keyId=$RETRY_ROOT_KEY_ID&publicKey=${Base64.getEncoder().encodeToString(root.generatePublicKey().encoded)}"
            requireNotNull(subscriptions.client(subscriptions.add(link).repositoryId)).refresh()
            assertTrue(subscriptions.publisherKeys.isRevokedPackage(revokedDigest))
            install.refreshInstalled()
            assertEquals(active.packageSha256, install.activePackage?.packageSha256)
            assertTrue(requireNotNull(library.sourceAvailability(active.manifest.sourceId.value)).available)
            assertTrue(subscriptions.remove(RETRY_REPOSITORY))

            val retainedSubscriptions = RepositorySubscriptionRegistry(subscriptionsDirectory, fetcher) { now }
            assertTrue(retainedSubscriptions.publisherKeys.isRevokedPackage(revokedDigest))
            val restored = SourceInstallController(context, library, official, retainedSubscriptions, PackageTrustRegistry(grantsDirectory))
            restored.restoreInstalled()
            assertEquals(active.packageSha256, restored.activePackage?.packageSha256)
            assertTrue(requireNotNull(library.sourceAvailability(active.manifest.sourceId.value)).available)
        } finally {
            unsigned.delete()
            signed.delete()
            directory.deleteRecursively()
        }
    }

    @Test
    fun uninstallRetainsLibraryProgressCredentialsAndReinstallRestoresAvailability() = runBlocking(Dispatchers.Main) {
        val installed = installFixture()
        val sourceId = installed.manifest.sourceId.value
        val book = summary(sourceId, "1001", "保留的书籍")
        library.addToLibrary(org.tsuyomi.shared.librarydomain.LibraryBook(identity = book.identity, title = book.title, author = book.author,
        coverUrl = book.coverUrl, canonicalUrl = book.canonicalUrl,
        addedAt = SOURCE_FLOW_TEST_TIME, metadataUpdatedAt = SOURCE_FLOW_TEST_TIME,))
        val progress = org.tsuyomi.shared.librarydomain.ReadingProgress(book.identity,
        org.tsuyomi.shared.locator.ReaderLocator(
            document = org.tsuyomi.shared.locator.DocumentIdentity(book.identity, "chapter-1"),
            blockId = "p1", characterOffset = 7, chapterProgress = 0.4, capturedAt = SOURCE_FLOW_TEST_TIME,
        ),)
        library.saveProgress(progress)
        putCredential(sourceId)
        val partition = SourceCredentialPartition(sourceId, HttpsOrigin("https://www.wenku8.net"))
        val credentials = VerifiedBrowserSessionStore(context).getSnapshot(partition)
        val before = requireNotNull(library.book(book.identity))
        val install = SourceInstallController(context, library)
        install.restoreInstalled()
        val captured = requireNotNull(install.trustedInstalledPackage(sourceId))
        assertTrue(install.isCurrentInstallation(captured))
        controller { FakeSession(detail = { org.tsuyomi.shared.sourcecontract.SourceBookDetail(book, null, emptyList(), null) }) }.use { flow ->
            flow.open(installed)
            assertTrue(flow.requestDetail(book) is org.tsuyomi.feature.book.SourceBookState.Content)
            assertTrue(install.uninstall(sourceId, install.managementRevision) { flow.removeSource(sourceId) })
            assertEquals(null, install.activePackage)
            assertEquals(null, install.activateInstalledSource(sourceId))
            assertFalse(requireNotNull(library.sourceAvailability(sourceId)).available)
            assertEquals(before, library.book(book.identity))
            assertEquals(progress, library.progress(book.identity))
            assertEquals(credentials?.session, VerifiedBrowserSessionStore(context).getSnapshot(partition)?.session)
            assertTrue(flow.requestDetail(book) is org.tsuyomi.feature.book.SourceBookState.Failure)
        }
        val restored = installFixture()
        assertEquals(installed.packageSha256, restored.packageSha256)
        install.refreshInstalled()
        assertFalse(install.isCurrentInstallation(captured))
        assertTrue(install.isCurrentInstallation(requireNotNull(install.trustedInstalledPackage(sourceId))))
        assertTrue(requireNotNull(library.sourceAvailability(sourceId)).available)
        assertEquals(before, library.book(book.identity))
        assertEquals(progress, library.progress(book.identity))
        assertEquals(credentials?.session, VerifiedBrowserSessionStore(context).getSnapshot(partition)?.session)
    }

    @Test
    fun pendingApprovalBlocksUninstallAndCancellationKeepsInstalledSource() = runBlocking {
        val active = installFixture()
        val install = SourceInstallController(context, library)
        install.restoreInstalled()
        val archive = assemblePendingSourceApproval()
        try {
            install.prepare(Uri.fromFile(archive), context.contentResolver)
        } finally {
            archive.delete()
        }
        assertTrue(install.state is BrowseUiState.Approval)
        assertFalse(install.uninstall(active.manifest.sourceId.value, install.managementRevision))
        val approval = install.state
        assertFalse(install.uninstall(active.manifest.sourceId.value, install.managementRevision - 1L))
        assertSame(approval, install.state)
        install.dismissApproval()
        assertEquals(active.packageSha256, install.activateInstalledSource(active.manifest.sourceId.value)?.packageSha256)
        assertTrue(requireNotNull(library.sourceAvailability(active.manifest.sourceId.value)).available)
    }

    @Test
    fun remoteCredentialReadinessTracksCredentialDisappearanceWithoutChangingPreferences() = runBlocking {
        val packageInfo = installFixture()
        val sourceId = packageInfo.manifest.sourceId.value
        val install = SourceInstallController(context, library)
        install.restoreInstalled()

        assertFalse(install.remoteAddCredentialReady())
        putCredential(sourceId)
        assertTrue(install.remoteAddCredentialReady())
        

        (context.applicationContext as TsuyomiApplication).sourceCredentials.withExclusiveAccess {
            File(context.noBackupFilesDir, "source-credentials").deleteRecursively()
            (context.applicationContext as TsuyomiApplication).sourceCredentials.invalidateMemoryCache()
        }
        assertFalse(install.remoteAddCredentialReady())
        assertEquals(library.sourceRemotePolicy(sourceId), install.remotePolicy())
        assertEquals(packageInfo.packageSha256, install.activePackage?.packageSha256)
    }

    @Test
    fun invalidInstalledPackageIsMarkedUnavailableDuringRestore() = runBlocking {
        val packageInfo = installFixture()
        val sourceId = packageInfo.manifest.sourceId.value
        val before = requireNotNull(library.sourceAvailability(sourceId))
        File(context.noBackupFilesDir, "extensions/active/$sourceId.hxp").writeText("tampered")

        val restore = SourceInstallController(context, library)
        restore.restoreInstalled()

        assertTrue(restore.state is BrowseUiState.Failure)
        assertEquals(null, restore.activePackage)
        val after = requireNotNull(library.sourceAvailability(sourceId))
        assertFalse(after.available)
        assertEquals(before.generation + 1, after.generation)
    }

    @Test
    fun approvedUnavailableArchiveRemovalRetainsDataTrustAndUnrelatedSession() = runBlocking(Dispatchers.Main) {
        val application = context.applicationContext as TsuyomiApplication
        val descriptor = JSONObject(InstrumentationRegistry.getInstrumentation().context.assets
            .open("repository/source-user-consent.json").bufferedReader().use { it.readText() })
        val publicKey = descriptor.getJSONObject("provenance").getJSONObject("publisher").getString("publicKeyBase64")
        val candidate = assembleSignedSwitchOverlay("source-user-consent")
        val install = SourceInstallController(context, library)
        try {
            install.prepare(Uri.fromFile(candidate), context.contentResolver)
            install.providePublisherKey(publicKey)
            install.approve(false, allowNonOfficial = true,
                expectedPackageSha256 = (install.state as BrowseUiState.Approval).packageSha256)
            val approved = requireNotNull(install.activePackage)
            val sourceId = approved.manifest.sourceId.value
            val book = summary(sourceId, "retained", "保留的书籍")
            library.addToLibrary(org.tsuyomi.shared.librarydomain.LibraryBook(identity = book.identity, title = book.title,
                author = book.author, coverUrl = book.coverUrl, canonicalUrl = book.canonicalUrl,
                addedAt = SOURCE_FLOW_TEST_TIME, metadataUpdatedAt = SOURCE_FLOW_TEST_TIME))
            val progress = org.tsuyomi.shared.librarydomain.ReadingProgress(book.identity,
                org.tsuyomi.shared.locator.ReaderLocator(
                    document = org.tsuyomi.shared.locator.DocumentIdentity(book.identity, "chapter-1"),
                    blockId = "p1", characterOffset = 7, chapterProgress = 0.4, capturedAt = SOURCE_FLOW_TEST_TIME))
            library.saveProgress(progress)
            putCredential(sourceId)
            val partition = SourceCredentialPartition(sourceId, HttpsOrigin("https://www.wenku8.net"))
            val credentials = VerifiedBrowserSessionStore(context).getSnapshot(partition)?.session
            val retainedBook = library.book(book.identity)
            val other = installSignedSwitchOverlay(install, "source-switch-home")
            val trustFile = File(context.noBackupFilesDir, "package-trust/package-trust-v1.state")
            val retainedTrust = trustFile.readBytes()
            val stored = File(context.noBackupFilesDir, "extensions/active/$sourceId.hxp")
            stored.writeText("invalid retained approved archive")
            install.refreshInstalled()
            assertTrue(sourceId in install.unavailableSourceIds)
            assertTrue(install.installedPackages.none { it.manifest.sourceId.value == sourceId })
            assertTrue(install.executableInstalledPackages.none { it.manifest.sourceId.value == sourceId })
            val otherBook = summary(other.manifest.sourceId.value, "other", "另一个来源")
            controller { FakeSession(detail = { org.tsuyomi.shared.sourcecontract.SourceBookDetail(otherBook, null, emptyList(), null) }) }.use { flow ->
                flow.open(other)
                assertTrue(flow.requestDetail(otherBook) is org.tsuyomi.feature.book.SourceBookState.Content)
                val session = flow.sourceMediaSession(other)
                val generation = flow.mediaOwnerGeneration
                val retirement = flow.mediaRetirement
                assertTrue(install.uninstall(sourceId, install.managementRevision) { flow.removeSource(sourceId) })
                assertFalse(stored.exists())
                assertFalse(sourceId in install.unavailableSourceIds)
                assertFalse(requireNotNull(library.sourceAvailability(sourceId)).available)
                assertEquals(retainedBook, library.book(book.identity))
                assertEquals(progress, library.progress(book.identity))
                assertEquals(credentials, VerifiedBrowserSessionStore(context).getSnapshot(partition)?.session)
                org.junit.Assert.assertArrayEquals(retainedTrust, trustFile.readBytes())
                assertTrue(application.packageTrust.isApproved(approved))
                assertEquals(approved.publisherFingerprint, application.packageTrust.publisherKeys.resolve(requireNotNull(approved.manifest.publisherKeyId))?.fingerprint)
                assertSame(session, flow.sourceMediaSession(other))
                assertEquals(generation, flow.mediaOwnerGeneration)
                assertEquals(retirement, flow.mediaRetirement)
                assertTrue(flow.requestDetail(otherBook) is org.tsuyomi.feature.book.SourceBookState.Content)
                assertEquals(other.packageSha256, install.activePackage?.packageSha256)
            }
        } finally {
            candidate.delete()
        }
    }

    @Test
    fun unavailableArchiveWithoutRetainedIdentityCannotBeRemoved() = runBlocking {
        val installed = installFixture()
        val sourceId = installed.manifest.sourceId.value
        val stored = File(context.noBackupFilesDir, "extensions/active/$sourceId.hxp")
        stored.writeText("invalid archive without a retained identity")
        val directory = File(context.cacheDir, "unavailable-removal-no-pin")
        directory.deleteRecursively()
        try {
            val install = SourceInstallController(context, library, packageTrust = PackageTrustRegistry(directory))
            install.restoreInstalled()
            val before = library.sourceAvailability(sourceId)
            var removed = false
            assertFalse(install.uninstall(sourceId, install.managementRevision) { removed = true })
            assertFalse(removed)
            assertEquals(before, library.sourceAvailability(sourceId))
            assertTrue(stored.exists())
            assertTrue(sourceId in install.unavailableSourceIds)
        } finally {
            directory.deleteRecursively()
        }
    }

    @Test
    fun unavailableConfirmationCannotRemoveReverifiedReplacement() = runBlocking {
        val installed = installFixture()
        val sourceId = installed.manifest.sourceId.value
        val install = fixtureInstaller
        val stored = File(context.noBackupFilesDir, "extensions/active/$sourceId.hxp")
        stored.writeText("invalid archive")
        install.refreshInstalled()
        val confirmedRevision = install.managementRevision
        val before = library.sourceAvailability(sourceId)
        // A vanished archive is stale confirmation, not an installation/import failure.
        assertTrue(stored.delete())
        var cleanupCalled = false
        assertFalse(install.uninstall(sourceId, confirmedRevision) { cleanupCalled = true })
        assertFalse(cleanupCalled)
        assertEquals(sourceId, (install.state as BrowseUiState.Failure).staleUninstallSourceId)
        assertEquals(before, library.sourceAvailability(sourceId))
        assertTrue(sourceId in install.unavailableSourceIds)
        stored.writeBytes(installed.archiveBytes)
        // Even before a projection refresh, the locked reclassification rejects the old unavailable target.
        assertFalse(install.uninstall(sourceId, confirmedRevision))
        assertEquals(sourceId, (install.state as BrowseUiState.Failure).staleUninstallSourceId)
        assertEquals(before, library.sourceAvailability(sourceId))
        install.refreshInstalled()
        val restored = library.sourceAvailability(sourceId)
        assertFalse(install.uninstall(sourceId, confirmedRevision))
        assertEquals(sourceId, (install.state as BrowseUiState.Failure).staleUninstallSourceId)
        assertEquals(restored, library.sourceAvailability(sourceId))
        assertEquals(installed.packageSha256, digest(stored.readBytes()))
        assertEquals(installed.packageSha256, install.activePackage?.packageSha256)
    }

    @Test
    fun staleManagementConfirmationCannotRemoveNewerInstalledArchive() = runBlocking {
        val installed = installFixture()
        val install = fixtureInstaller
        val revision = install.managementRevision
        val update = assemblePendingSourceApproval()
        try {
            val replacement = SourceInstallController(context, library)
            replacement.restoreInstalled()
            replacement.prepare(Uri.fromFile(update), context.contentResolver)
            replacement.approve(false, expectedPackageSha256 = (replacement.state as BrowseUiState.Approval).packageSha256)
            val current = requireNotNull(replacement.activePackage)
            val before = library.sourceAvailability(installed.manifest.sourceId.value)
            var removed = false
            assertFalse(install.uninstall(installed.manifest.sourceId.value, revision) { removed = true })
            assertFalse(removed)
            assertEquals(installed.manifest.sourceId.value, (install.state as BrowseUiState.Failure).staleUninstallSourceId)
            assertEquals(before, library.sourceAvailability(installed.manifest.sourceId.value))
            assertEquals(current.packageSha256, digest(File(context.noBackupFilesDir,
                "extensions/active/${installed.manifest.sourceId.value}.hxp").readBytes()))
        } finally {
            update.delete()
        }
    }

    @Test
    fun uninstallCompletionFailureKeepsCommittedRemovalTruthful() = runBlocking(Dispatchers.Main) {
        val installed = installFixture()
        val sourceId = installed.manifest.sourceId.value
        val install = fixtureInstaller
        val revision = install.managementRevision
        controller { FakeSession() }.use { flow ->
            flow.open(installed)
            assertTrue(install.uninstall(sourceId, revision) {
                flow.removeSource(sourceId)
                error("completion failed after archive removal")
            })
            assertEquals(sourceId, (install.state as BrowseUiState.Failure).removedSourceId)
            assertEquals(null, flow.operationPackage)
            assertTrue(install.installedPackages.none { it.manifest.sourceId.value == sourceId })
            assertFalse(File(context.noBackupFilesDir, "extensions/active/$sourceId.hxp").exists())
            assertFalse(install.uninstall(sourceId, revision))
        }
    }

    @Test
    fun cancellationAfterDeletionCannotSkipCommittedSourceCleanup() = runBlocking(Dispatchers.Main) {
        val installed = installFixture()
        val install = fixtureInstaller
        val sourceId = installed.manifest.sourceId.value
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        var completed = false
        controller { FakeSession() }.use { flow ->
            flow.open(installed)
            val removal = launch {
                install.uninstall(sourceId, install.managementRevision) {
                    entered.complete(Unit)
                    release.await()
                    flow.removeSource(sourceId)
                    completed = true
                }
            }
            try {
                withTimeout(5_000) { entered.await() }
                removal.cancel()
                release.complete(Unit)
                removal.join()
                assertTrue(completed)
                assertEquals(null, flow.operationPackage)
                assertFalse(File(context.noBackupFilesDir, "extensions/active/$sourceId.hxp").exists())
                assertTrue(install.installedPackages.none { it.manifest.sourceId.value == sourceId })
            } finally {
                release.complete(Unit)
                removal.cancelAndJoin()
            }
        }
    }

    @Test
    fun missingArchiveIsRestoredDormantWithoutLosingHostDataOrRepeatedInvalidation() = runBlocking {
        val installed = installFixture()
        val sourceId = installed.manifest.sourceId.value
        val book = summary(sourceId, "1001", "保留的书籍")
        library.addToLibrary(org.tsuyomi.shared.librarydomain.LibraryBook(identity = book.identity, title = book.title, author = book.author,
        coverUrl = book.coverUrl, canonicalUrl = book.canonicalUrl,
        addedAt = SOURCE_FLOW_TEST_TIME, metadataUpdatedAt = SOURCE_FLOW_TEST_TIME,))
        val savedBook = library.book(book.identity)
        val before = requireNotNull(library.sourceAvailability(sourceId))
        assertTrue(File(context.noBackupFilesDir, "extensions/active/$sourceId.hxp").delete())

        val restore = SourceInstallController(context, library)
        restore.restoreInstalled()
        val dormant = requireNotNull(library.sourceAvailability(sourceId))
        assertFalse(dormant.available)
        assertEquals(before.generation + 1, dormant.generation)
        assertEquals(null, restore.activePackage)
        assertEquals(savedBook, library.book(book.identity))
        SourceInstallController(context, library).restoreInstalled()
        assertEquals(dormant, library.sourceAvailability(sourceId))
    }
    @Test
    fun restorePreservesSourceOptionsWithoutOperationReceipts() = runBlocking {
        val databaseName = "source-options-installation-test.db"
        database.close()
        context.deleteDatabase(databaseName)
        fun reopen() {
            database = androidx.room.Room.databaseBuilder(context,
                org.tsuyomi.core.database.TsuyomiDatabase::class.java, databaseName).allowMainThreadQueries().build()
            library = org.tsuyomi.core.database.RoomLibraryRepository(database)
            fixtureInstaller = SourceInstallController(context, library)
        }
        reopen()
        try {
            val packageInfo = installFixture()
            val sourceId = packageInfo.manifest.sourceId.value
            val policy = requireNotNull(library.sourceRemotePolicy(sourceId))
            assertTrue(policy.sourceEnabled)
            assertTrue(policy.favoritesPullEnabled)
            
            
            
            val summary = summary(sourceId, "options-retained", "保留的书籍与镜像")
            val book = org.tsuyomi.shared.librarydomain.LibraryBook(identity = summary.identity, title = summary.title,
                author = summary.author, coverUrl = summary.coverUrl, canonicalUrl = summary.canonicalUrl,
                addedAt = SOURCE_FLOW_TEST_TIME, metadataUpdatedAt = SOURCE_FLOW_TEST_TIME)
            library.addToLibrary(book)
            val progress = org.tsuyomi.shared.librarydomain.ReadingProgress(summary.identity,
                org.tsuyomi.shared.locator.ReaderLocator(
                    document = org.tsuyomi.shared.locator.DocumentIdentity(summary.identity, "chapter-1"),
                    blockId = "p1", characterOffset = 7, chapterProgress = 0.4, capturedAt = SOURCE_FLOW_TEST_TIME))
            library.saveProgress(progress)
            val mirrorOwner = SourceGatewayFactory.durableOwner(context, packageInfo)
            library.saveRemoteMirrorSnapshot(RemoteMirrorReplaceRequest(sourceId, packageInfo.manifest.displayName,
                listOf(RemoteMirrorBookSnapshot(book, null)), emptyList(), SOURCE_FLOW_TEST_TIME, durableOwner = mirrorOwner))
            val retainedMirror = requireNotNull(library.remoteMirrorSnapshot(sourceId, mirrorOwner))
            val install = SourceInstallController(context, library)
            install.restoreInstalled()
            assertFalse(requireNotNull(install.setSourceOption(sourceId, false, favoritesPull = false)).sourceEnabled)
            val optedOut = requireNotNull(install.setSourceOption(sourceId, false, favoritesPull = true))
            assertFalse(optedOut.favoritesPullEnabled)
            assertEquals(null, install.activateInstalledSource(sourceId))
            assertTrue(install.installedPackages.any { it.manifest.sourceId.value == sourceId })
            assertTrue(install.executableInstalledPackages.isEmpty())

            // Reopen actual Room storage and bootstrap a new installation owner, not a UI callback echo.
            database.close()
            reopen()
            val restoredInstall = SourceInstallController(context, library)
            restoredInstall.restoreInstalled()
            assertEquals(optedOut, library.sourceRemotePolicy(sourceId))
            assertEquals(optedOut, restoredInstall.sourcePolicies[sourceId])
            assertEquals(packageInfo.packageSha256, restoredInstall.activePackage?.packageSha256)
            assertEquals(null, restoredInstall.activateInstalledSource(sourceId))
            assertTrue(restoredInstall.executableInstalledPackages.isEmpty())
            assertEquals(book, library.book(summary.identity))
            assertEquals(progress, library.progress(summary.identity))
            assertEquals(retainedMirror, library.remoteMirrorSnapshot(sourceId, mirrorOwner))

            // Reimport after uninstall and a real signed update must not overwrite either opt-out.
            assertTrue(restoredInstall.uninstall(sourceId, restoredInstall.managementRevision))
            installFixture()
            assertEquals(optedOut, library.sourceRemotePolicy(sourceId))
            val update = assemblePendingSourceApproval()
            try {
                restoredInstall.prepare(Uri.fromFile(update), context.contentResolver)
                assertTrue(restoredInstall.state is BrowseUiState.Approval)
                restoredInstall.approve(allowDowngrade = false)
                assertTrue(restoredInstall.state is BrowseUiState.Installed)
            } finally { update.delete() }
            val afterUpdate = requireNotNull(library.sourceRemotePolicy(sourceId))
            assertFalse(afterUpdate.sourceEnabled)
            assertFalse(afterUpdate.favoritesPullEnabled)
            assertEquals(optedOut.sourceEnabledRevision, afterUpdate.sourceEnabledRevision)
            assertEquals(optedOut.favoritesPullRevision, afterUpdate.favoritesPullRevision)
            assertEquals(book, library.book(summary.identity))
            assertEquals(progress, library.progress(summary.identity))
            assertEquals(retainedMirror, library.remoteMirrorSnapshot(sourceId, mirrorOwner))
            assertTrue(requireNotNull(restoredInstall.setSourceOption(sourceId, true, favoritesPull = false)).sourceEnabled)
            assertTrue(restoredInstall.executableInstalledPackages.any { it.manifest.sourceId.value == sourceId })
            assertFalse(requireNotNull(library.sourceRemotePolicy(sourceId)).favoritesPullEnabled)
        } finally {
            database.close()
            context.deleteDatabase(databaseName)
        }
    }

    @Test
    fun restoreReplacesMismatchedAuthorityWithoutChangingSourceOptions() = runBlocking {
        val packageInfo = installFixture()
        val sourceId = packageInfo.manifest.sourceId.value
        putCredential(sourceId)
        val install = SourceInstallController(context, library).also { it.restoreInstalled() }
        
        val policy = requireNotNull(library.sourceRemotePolicy(sourceId))
        
        
        library.setSourceEnabled(sourceId, false)
        library.setFavoritesPullEnabled(sourceId, false)
        val authorized = requireNotNull(library.sourceRemotePolicy(sourceId))
        for ((publisher, grant) in listOf(
            "retired-publisher" to authorized.capabilitySetFingerprint,
            authorized.trustedPublisherFingerprint to "retired-grant",
        )) {
            // Synchronization replaces authority metadata, never source-use preferences.
            library.saveSourceRemotePolicy(authorized.copy(trustedPublisherFingerprint = publisher,
                capabilitySetFingerprint = grant))
            val restored = SourceInstallController(context, library).also { it.restoreInstalled() }
            val current = requireNotNull(library.sourceRemotePolicy(sourceId))
            assertEquals(authorized.trustedPublisherFingerprint, current.trustedPublisherFingerprint)
            assertEquals(authorized.capabilitySetFingerprint, current.capabilitySetFingerprint)
            assertFalse(current.sourceEnabled)
            assertFalse(current.favoritesPullEnabled)
            assertEquals(authorized.sourceEnabledRevision, current.sourceEnabledRevision)
            assertEquals(authorized.favoritesPullRevision, current.favoritesPullRevision)
            assertEquals(current, restored.sourcePolicies[sourceId])
        }
    }

    private suspend fun withPausedInventory(
        install: SourceInstallController,
        insidePeer: Boolean = false,
        whilePaused: suspend () -> Unit,
    ) = kotlinx.coroutines.coroutineScope {
        val paused = CompletableDeferred<Unit>()
        val resume = CompletableDeferred<Unit>()
        // Hold only the cold scan continuation. In peer mode skip the publication yield
        // and stop on return from peer IO, before its Room synchronization finishes.
        val mutation = (context.applicationContext as TsuyomiApplication).extensionMutationMutex
        val dispatcher = object : CoroutineDispatcher() {
            override fun dispatch(context: kotlin.coroutines.CoroutineContext, block: Runnable) {
                if (install.activePackage != null && mutation.isLocked == insidePeer && paused.complete(Unit)) {
                    resume.invokeOnCompletion { Dispatchers.Default.dispatch(context, block) }
                } else Dispatchers.Default.dispatch(context, block)
            }
        }
        val startup = async(dispatcher) { install.restoreInstalled() }
        try {
            withTimeout(10_000) {
                paused.await()
                assertFalse(install.installedLoaded)
                whilePaused()
            }
        } finally {
            resume.complete(Unit)
        }
        startup.await()
    }

    @Test
    fun publishedTargetResolvesWhileUnrelatedInventoryProcessingIsBlocked() = runBlocking(Dispatchers.Main) {
        val peer = installFixture()
        val target = installSignedSwitchOverlay(fixtureInstaller, "source-switch-home")
        val install = SourceInstallController(context, library)
        val id = target.manifest.sourceId.value
        val peerId = peer.manifest.sourceId.value
        val before = requireNotNull(library.sourceAvailability(peerId)).generation
        withPausedInventory(install, insidePeer = true) {
            assertSame(target, install.activePackage)
            assertSame(target, install.resolveInstalledSource(id))
            assertEquals(before, requireNotNull(library.sourceAvailability(peerId)).generation)
            assertFalse(install.installedLoaded)
        }
        assertTrue(install.installedLoaded)
        assertEquals(before + 1, requireNotNull(library.sourceAvailability(peerId)).generation)
        assertSame(target, install.activePackage)
    }

    @Test
    fun restoredHomeSelectsBookBeforeInventoryAndExplicitSwitchWins() = runBlocking(Dispatchers.Main) {
        val first = installFixture()
        val other = installSignedSwitchOverlay(fixtureInstaller, "source-switch-home")
        val id = first.manifest.sourceId.value
        assertSame(first, fixtureInstaller.activateInstalledSource(id))
        val install = SourceInstallController(context, library)
        val book = summary(id, "1001", "Home selection")
        withPausedInventory(install) {
            val target = requireNotNull(install.activePackage)
            assertSame(first, target)
            assertSame(first, install.trustedInstalledPackage(id))
            assertTrue(install.isSourceEnabled(id))
            assertTrue(requireNotNull(library.sourceAvailability(id)).available)
            assertTrue(install.installedPackages.isEmpty())
            controller { FakeSession(homeResult = { _, _, _ ->
                org.tsuyomi.shared.sourcecontract.SourceHomePage(
                    title = "Home", schemaVersion = 1, filters = emptyList(), selectedFilters = emptyMap(),
                    sections = listOf(org.tsuyomi.shared.sourcecontract.SourceHomeSection("books", "Books", listOf(book))),
                    nextCursor = null, complete = true,
                )
            }) }.use { flow ->
                flow.openHome(target)
                val home = flow.loadHome(emptyMap(), useNormalizedCache = false).getOrThrow()
                flow.beginSummarySelection(home.sections.single().items.single(), target, null)
                assertEquals(book.identity, flow.selectedBook?.identity)
            }
            assertSame(other, install.activateInstalledSource(other.manifest.sourceId.value))
            assertSame(other, install.activePackage)
            assertTrue(install.isSourceEnabled(other.manifest.sourceId.value))
        }
        assertTrue(install.installedLoaded)
        assertSame(other, install.activePackage)
        assertSame(first, install.trustedInstalledPackage(id))
        assertEquals(2, install.installedPackages.size)
    }

    @Test
    fun coldScanCannotRepublishRetiredResidentEvenWithIdenticalBytes() = runBlocking(Dispatchers.Main) {
        val first = installFixture()
        installSignedSwitchOverlay(fixtureInstaller, "source-switch-home")
        val id = first.manifest.sourceId.value
        assertSame(first, fixtureInstaller.activateInstalledSource(id))
        val install = SourceInstallController(context, library)
        withPausedInventory(install) {
            (context.applicationContext as TsuyomiApplication).installedExtensions.writeActive(first)
            assertNull(install.activePackage)
            assertNull(install.trustedInstalledPackage(id))
        }
        val current = requireNotNull(install.activePackage)
        assertFalse(first === current)
        assertEquals(first.packageSha256, current.packageSha256)
        assertSame(current, install.installedPackages.single { it.manifest.sourceId.value == id })
    }

    @Test
    fun failedSwitchAndUninstallCannotBeUndoneByColdInventory() = runBlocking(Dispatchers.Main) {
        val first = installFixture()
        val other = installSignedSwitchOverlay(fixtureInstaller, "source-switch-home")
        val id = other.manifest.sourceId.value
        val install = SourceInstallController(context, library)
        withPausedInventory(install) {
            assertNull(install.activateInstalledSource(first.manifest.sourceId.value) { false })
            assertSame(other, install.activePackage)
            val removing = SourceInstallController(context, library)
            removing.restoreInstalled()
            assertSame(other, removing.activePackage)
            assertTrue(removing.uninstall(id, removing.managementRevision))
            assertNull(install.activePackage)
        }
        assertSame(first, install.activePackage)
        assertNull(install.trustedInstalledPackage(id))
        assertEquals(listOf(first), install.installedPackages)
    }

    @Test
    fun failedInventorySyncNeverPublishesUnsynchronizedTargetOrClearsReadyHome() = runBlocking(Dispatchers.Main) {
        installFixture()
        val target = installSignedSwitchOverlay(fixtureInstaller, "source-switch-home")
        val install = SourceInstallController(context, library)
        val db = database.openHelper.writableDatabase
        fun failWrites() = db.execSQL("CREATE TRIGGER reject_restore BEFORE INSERT ON source_availability " +
            "BEGIN SELECT RAISE(ABORT, 'Interrupted inventory'); END")
        failWrites()
        try {
            install.restoreInstalled()
            assertNull(install.activePackage)
            assertFalse(install.installedLoaded)
            assertEquals(BrowseInstallFailure.STORAGE, (install.state as BrowseUiState.Failure).reason)
            assertTrue((install.state as BrowseUiState.Failure).inventory)
        } finally {
            db.execSQL("DROP TRIGGER reject_restore")
        }
        try {
            withPausedInventory(install) {
                assertSame(target, install.activePackage)
                failWrites()
            }
            assertFalse(install.installedLoaded)
            assertSame(target, install.activePackage)
            assertEquals(BrowseInstallFailure.STORAGE, (install.state as BrowseUiState.Failure).reason)
            assertTrue((install.state as BrowseUiState.Failure).inventory)
            install.restoreInstalled()
            assertFalse(install.installedLoaded)
            assertTrue((install.state as BrowseUiState.Failure).inventory)
        } finally {
            db.execSQL("DROP TRIGGER IF EXISTS reject_restore")
        }
        install.restoreInstalled()
        assertTrue(install.installedLoaded)
        assertSame(target, install.activePackage)
        assertTrue(install.state is BrowseUiState.Installed)
    }

    @Test
    fun startupAndMirrorDiscoveryJoinOneRestorationWithoutRetiringTheNewSelection() = runBlocking(Dispatchers.Main) {
        val first = installFixture()
        val other = installSignedSwitchOverlay(fixtureInstaller, "source-switch-home")
        val install = SourceInstallController(context, library)
        val sourceId = first.manifest.sourceId.value
        val before = requireNotNull(library.sourceAvailability(sourceId)).generation
        val startup = async(start = CoroutineStart.UNDISPATCHED) { install.restoreInstalled() }
        val discovery = async(start = CoroutineStart.UNDISPATCHED) { install.installedRemoteLibraryRoots() }
        val selection = async(start = CoroutineStart.UNDISPATCHED) { install.activateInstalledSource(sourceId) }
        startup.cancelAndJoin()
        discovery.await()
        assertSame(first, selection.await())
        install.restoreInstalled()
        assertSame(first, install.activePackage)
        assertSame(other, install.trustedInstalledPackage(other.manifest.sourceId.value))
        assertEquals(before + 1, requireNotNull(library.sourceAvailability(sourceId)).generation)
    }

    @Test
    fun queuedInstallerRestoreCannotResurrectRetiredSourceOptions() = runBlocking {
        val packageInfo = installFixture()
        val sourceId = packageInfo.manifest.sourceId.value
        putCredential(sourceId)
        val install = SourceInstallController(context, library).also { it.restoreInstalled() }
        
        val policy = requireNotNull(library.sourceRemotePolicy(sourceId))
        
        
        library.setSourceEnabled(sourceId, false)
        library.setFavoritesPullEnabled(sourceId, false)
        val restoringInstaller = SourceInstallController(context, library)
        val policyLookupArmed = AtomicBoolean(true)
        val gateNextResume = AtomicBoolean()
        val queued = CompletableDeferred<Unit>()
        val release = CountDownLatch(1)
        val executor = Executors.newSingleThreadExecutor()
        val dispatcher = object : CoroutineDispatcher() {
            override fun dispatch(context: kotlin.coroutines.CoroutineContext, block: Runnable) {
                executor.execute {
                    if (gateNextResume.compareAndSet(true, false)) {
                        // Only the installer continuation is held: outside Room's connection
                        // and transaction, whether the lookup was standalone or atomic.
                        queued.complete(Unit)
                        release.await(10, TimeUnit.SECONDS)
                    }
                    block.run()
                }
            }
        }
        queryObserver = { sql ->
            if (sql.startsWith("SELECT", ignoreCase = true) &&
                sql.contains("FROM source_remote_policy", ignoreCase = true) &&
                policyLookupArmed.compareAndSet(true, false)
            ) gateNextResume.set(true)
        }
        val restore = async(dispatcher) { restoringInstaller.restoreInstalled() }
        try {
            withTimeout(5_000) { queued.await() }
            assertFalse("Installer must be queued after its real policy lookup", restore.isCompleted)
            library.setSourceEnabled(sourceId, true)
            library.setSourceEnabled(sourceId, false)
            library.setFavoritesPullEnabled(sourceId, true)
            val revoked = requireNotNull(library.sourceRemotePolicy(sourceId))
            release.countDown()
            withTimeout(5_000) { restore.await() }
            val current = requireNotNull(library.sourceRemotePolicy(sourceId))
            assertFalse(current.sourceEnabled)
            assertTrue(current.favoritesPullEnabled)
            assertEquals(revoked, current)
            // The returned projection may precede this later choice; durable options remain authoritative.
        } finally {
            release.countDown()
            restore.cancelAndJoin()
            queryObserver = null
            executor.shutdownNow()
        }
    }

    @Test
    fun concurrentInstalledSourceResolversAwaitExactPackageWithoutChangingForegroundSelection() = runBlocking(Dispatchers.Main) {
        val requested = installFixture()
        val install = fixtureInstaller
        val foreground = installSignedSwitchOverlay(install, "source-switch-home")
        assertFalse(requested.manifest.sourceId == foreground.manifest.sourceId)
        val foregroundState = install.state

        // Both starts run in this Main turn. The first resolver keeps the mutation mutex
        // across IO; its Main continuation cannot finish before the second starts.
        val first = async(start = CoroutineStart.UNDISPATCHED) {
            install.resolveInstalledSource(requested.manifest.sourceId.value)
        }
        val second = async(start = CoroutineStart.UNDISPATCHED) {
            install.resolveInstalledSource(requested.manifest.sourceId.value)
        }
        try {
            assertFalse("The first resolver must still own its in-flight archive read", first.isCompleted)
            assertFalse("A concurrent resolver must wait instead of reporting a missing source", second.isCompleted)
            assertSame(foreground, install.activePackage)

            val resolved = withTimeout(5_000) { listOf(first.await(), second.await()) }
            assertSame(requested, resolved.first())
            assertSame(resolved.first(), resolved.last())
            assertTrue(install.isCurrentInstallation(requested))
            for (packageInfo in resolved) {
                assertEquals(requested.manifest.sourceId, packageInfo?.manifest?.sourceId)
                assertEquals(requested.packageSha256, packageInfo?.packageSha256)
                assertEquals(requested.effectiveGrantFingerprint, packageInfo?.effectiveGrantFingerprint)
            }
            assertSame(foreground, install.activePackage)
            assertEquals(foregroundState, install.state)
        } finally {
            first.cancelAndJoin()
            second.cancelAndJoin()
        }
    }

    @Test
    fun sourceSelectionCannotHideAPendingInstallationApproval() = runBlocking {
        val active = installFixture()
        val install = SourceInstallController(context, library)
        install.restoreInstalled()
        val replacement = JSONObject(
            InstrumentationRegistry.getInstrumentation().context.assets
                .open("repository/replacement-candidate.json").bufferedReader().use { it.readText() },
        )
        val candidate = File(context.cacheDir, "source-selection-update.hxp")
        ZipInputStream(context.assets.open("wenku8-fixture.hxp")).use { input ->
            ZipOutputStream(candidate.outputStream()).use { output ->
                while (true) {
                    val entry = input.nextEntry ?: break
                    val bytes = when (entry.name) {
                        "manifest.json" -> replacement.getJSONObject("manifest").toString().toByteArray(Charsets.UTF_8)
                        "signature.ed25519" -> Base64.getDecoder().decode(replacement.getString("signature"))
                        else -> input.readBytes()
                    }
                    output.putNextEntry(ZipEntry(entry.name))
                    output.write(bytes)
                    output.closeEntry()
                }
            }
        }
        install.prepare(Uri.fromFile(candidate), context.contentResolver)
        candidate.delete()

        assertTrue(install.state is BrowseUiState.Approval)
        assertEquals(null, install.activateInstalledSource(active.manifest.sourceId.value))
        assertTrue(install.state is BrowseUiState.Approval)
        install.approve(allowDowngrade = false)
        assertEquals("0.2.31", install.activePackage?.manifest?.version?.original)
        assertTrue(install.state is BrowseUiState.Installed)
    }

    @Test
    fun repositoryDownloadFailuresStayActionableAndRejectStaleSubscriptionActions() = runBlocking {
        val archive = assembleSignedSwitchOverlay("source-user-consent")
        val archiveBytes = archive.readBytes()
        val descriptor = JSONObject(InstrumentationRegistry.getInstrumentation().context.assets
            .open("repository/source-user-consent.json").bufferedReader().use { it.readText() })
        val now = Instant.now()
        val root = Ed25519PrivateKeyParameters(ByteArray(32) { (it + 43).toByte() }, 0)
        val catalog = signedRepositoryCatalog(archiveBytes, descriptor, root, now)
        var packageRequests = 0
        val fetcher = object : RepositoryFetcher {
            override fun fetch(url: String, maxBytes: Int): ByteArray = when (url) {
                RETRY_INDEX -> catalog
                RETRY_PACKAGE -> {
                    packageRequests += 1
                    when (packageRequests) {
                        1, 7 -> throw RepositoryFetchException(RepositoryFetchError.NETWORK)
                        2 -> throw RepositoryFetchException(RepositoryFetchError.TIMEOUT)
                        3 -> throw RepositoryFetchException(RepositoryFetchError.HTTP_STATUS)
                        4 -> throw RepositoryFetchException(RepositoryFetchError.CANCELLED)
                        5 -> archiveBytes
                        6 -> archiveBytes.copyOf().also { bytes ->
                            bytes[0] = (bytes[0].toInt() xor 1).toByte()
                        }
                        else -> error("Unexpected package request")
                    }
                }
                else -> error("Unexpected repository request")
            }.also { bytes -> check(bytes.size <= maxBytes) }
        }
        val directory = File(context.noBackupFilesDir, "repository-retry-regression")
        directory.deleteRecursively()
        val subscriptions = RepositorySubscriptionRegistry(directory, fetcher) { now }
        val trust = PackageTrustRegistry(File(directory, "package-trust"))
        val install = SourceInstallController(context, library, null, subscriptions, trust)
        val action = BrowseCatalogAction.Install(RETRY_SOURCE, RETRY_REPOSITORY)
        val link = "$RETRY_INDEX#repositoryId=$RETRY_REPOSITORY&keyId=$RETRY_ROOT_KEY_ID&publicKey=" +
            Base64.getEncoder().encodeToString(root.generatePublicKey().encoded)
        try {
            install.catalog.inspectSubscription(link)
            install.catalog.confirmSubscription()
            assertEquals(action.repositoryId, install.catalog.state.items.single().repositoryId)

            install.catalog.install(action.sourceId, action.repositoryId)
            val networkFailure = install.state as BrowseUiState.Failure
            assertEquals(BrowseInstallFailure.DOWNLOAD_NETWORK, networkFailure.reason)
            assertEquals(action, networkFailure.repositoryInstall)
            assertEquals(null, install.activePackage)

            install.catalog.install(action.sourceId, action.repositoryId)
            assertEquals(BrowseInstallFailure.DOWNLOAD_TIMEOUT, (install.state as BrowseUiState.Failure).reason)

            install.catalog.install(action.sourceId, action.repositoryId)
            assertEquals(BrowseInstallFailure.DOWNLOAD_SERVER, (install.state as BrowseUiState.Failure).reason)

            install.catalog.install(action.sourceId, action.repositoryId)
            assertEquals(BrowseInstallFailure.DOWNLOAD_CANCELLED, (install.state as BrowseUiState.Failure).reason)

            install.catalog.install(action.sourceId, action.repositoryId)
            assertTrue(install.state is BrowseUiState.Approval)
            assertEquals(null, install.activePackage)

            install.dismissApproval()
            install.catalog.install(action.sourceId, action.repositoryId)
            val digestFailure = install.state as BrowseUiState.Failure
            assertEquals(BrowseInstallFailure.VERIFICATION, digestFailure.reason)
            assertEquals(action, digestFailure.repositoryInstall)
            assertEquals(null, install.activePackage)

            install.catalog.install(action.sourceId, action.repositoryId)
            assertEquals(BrowseInstallFailure.DOWNLOAD_NETWORK, (install.state as BrowseUiState.Failure).reason)
            install.catalog.setSubscriptionEnabled(action.repositoryId, false)
            install.catalog.install(action.sourceId, action.repositoryId)
            assertEquals(7, packageRequests)
            assertEquals(BrowseInstallFailure.REPOSITORY, (install.state as BrowseUiState.Failure).reason)

            install.catalog.removeSubscription(action.repositoryId)
            install.catalog.install(action.sourceId, action.repositoryId)
            assertEquals(7, packageRequests)
            assertEquals(null, install.activePackage)
        } finally {
            archive.delete()
            directory.deleteRecursively()
        }
    }

    @Test
    fun acceptedRevocationSurvivesCallerCancellationWithoutDeletingSourceOrCredentials() = runBlocking {
        val active = installFixture()
        val sourceId = active.manifest.sourceId.value
        putCredential(sourceId)
        val archive = File(context.noBackupFilesDir, "extensions/active/$sourceId.hxp")
        val originalBytes = archive.readBytes()
        val entered = CompletableDeferred<Unit>()
        val release = CountDownLatch(1)
        val cache = File(context.cacheDir, "repository-cancellation-regression")
        cache.deleteRecursively()
        val envelope = InstrumentationRegistry.getInstrumentation().context.assets
            .open("repository/revoked-fixture.json").use { it.readBytes() }
        val client = OfficialRepositoryClient(
            root = RepositoryRoot(
                "org.tsuyomi.extensions",
                "https://repository.example/index.json",
                PublisherKey(
                    "repository-cancellation-test",
                    Base64.getDecoder().decode("4W0lStImZafGes+iir7GZroORHjdlbC5HiTDbJgTtwU="),
                    PublisherTrust.BUILT_IN_OFFICIAL,
                ),
            ),
            storageDirectory = cache,
            fetcher = object : RepositoryFetcher {
                override fun fetch(url: String, maxBytes: Int): ByteArray {
                    entered.complete(Unit)
                    check(release.await(10, TimeUnit.SECONDS))
                    return envelope
                }
            },
            clock = { Instant.parse("2026-09-11T12:00:00Z") },
        )
        val install = SourceInstallController(context, library, client)
        install.restoreInstalled()
        assertTrue(requireNotNull(library.sourceAvailability(sourceId)).available)
        var executedDetails = 0
        val requestedBook = summary(sourceId, "revocation-regression", "Retained source")
        val keys = OfficialRepositoryConfiguration.publisherKeys(client)
        val flow = SourceFlowController(
            context,
            library,
            SourceFlowSnapshotStore((context.applicationContext as TsuyomiApplication).preferencesDataStore),
            remoteCapabilitySetFingerprint = install::remoteCapabilitySetFingerprint,
            openSession = { FakeSession(detail = {
                executedDetails += 1
                org.tsuyomi.shared.sourcecontract.SourceBookDetail(requestedBook, null, emptyList(), null)
            }) },
            isPackageTrusted = { OfficialRepositoryConfiguration.isTrusted(it, keys, (context.applicationContext as TsuyomiApplication).packageTrust) },
        )
        flow.open(active)
        assertTrue(flow.requestDetail(requestedBook) is org.tsuyomi.feature.book.SourceBookState.Content)
        val refresh = launch(Dispatchers.Default) { install.catalog.refresh() }
        try {
            withTimeout(10_000) { entered.await() }
            refresh.cancel()
            release.countDown()
            withTimeout(10_000) { refresh.join() }

            assertEquals(null, install.activePackage)
            assertFalse(requireNotNull(library.sourceAvailability(sourceId)).available)
            assertTrue(flow.requestDetail(requestedBook) is org.tsuyomi.feature.book.SourceBookState.Failure)
            assertEquals(1, executedDetails)
            assertTrue(originalBytes.contentEquals(archive.readBytes()))
            assertTrue(
                VerifiedBrowserSessionStore(context).getSnapshot(
                    SourceCredentialPartition(sourceId, HttpsOrigin("https://www.wenku8.net")),
                ) != null,
            )
        } finally {
            release.countDown()
            refresh.cancel()
            refresh.join()
            flow.close()
            cache.deleteRecursively()
        }
    }

    private fun assembleSignedPublisherCandidate(keyId: String, privateKey: Ed25519PrivateKeyParameters): File {
        val base = assemblePendingSourceApproval()
        val entries = linkedMapOf<String, ByteArray>()
        try {
            ZipInputStream(base.inputStream()).use { input ->
                while (true) {
                    val entry = input.nextEntry ?: break
                    entries[entry.name] = input.readBytes()
                }
            }
        } finally {
            base.delete()
        }
        val manifest = JSONObject(requireNotNull(entries["manifest.json"]).toString(Charsets.UTF_8))
        manifest.put("version", "9.9.8")
        val signing = manifest.getJSONObject("signing")
        signing.put("keyId", keyId)
        val message = java.io.ByteArrayOutputStream().use { output ->
            output.write("tsuyomi-hxp-v1\u0000".toByteArray(Charsets.US_ASCII))
            output.write(JsonCanonicalizer(manifest.toString()).encodedUTF8)
            output.write(0)
            output.write(manifest.getJSONObject("integrity").getString("contentDigest").toByteArray(Charsets.US_ASCII))
            output.toByteArray()
        }
        entries["manifest.json"] = manifest.toString().toByteArray(Charsets.UTF_8)
        entries[signing.getString("signatureFile")] = Ed25519Signer().apply {
            init(true, privateKey)
            update(message, 0, message.size)
        }.generateSignature()
        return File.createTempFile("signed-publisher-candidate-", ".hxp", context.cacheDir).apply {
            ZipOutputStream(outputStream()).use { output ->
                entries.forEach { (name, bytes) ->
                    output.putNextEntry(ZipEntry(name))
                    output.write(bytes)
                    output.closeEntry()
                }
            }
        }
    }

    private fun assembleSignedAccountCandidate(
        sourceId: String,
        version: String,
        keyId: String,
        privateKey: Ed25519PrivateKeyParameters,
    ): File {
        val entries = linkedMapOf<String, ByteArray>()
        ZipInputStream(context.assets.open("wenku8-fixture.hxp")).use { input ->
            while (true) {
                val entry = input.nextEntry ?: break
                entries[entry.name] = input.readBytes()
            }
        }
        val manifest = JSONObject(requireNotNull(entries.remove("manifest.json")).toString(Charsets.UTF_8))
        entries.remove("signature.ed25519")
        val policy = JSONObject("""{
            "schemaVersion":1,"revision":2,"sourceId":"$sourceId","home":null,"history":null,"favorites":null,"forum":null,
            "account":{"version":1,"read":{"origin":"https://www.wenku8.net",
                "path":[{"kind":"literal","value":"fixture-native-account"}],"query":[],"queryEncoding":"utf-8",
                "method":"GET","body":null,"headers":[],"cache":"network-only","decode":"utf-8","referrer":null,"redirects":[]}}
        }""")
        entries["assets/source-policy-v1.json"] = policy.toString().toByteArray(Charsets.UTF_8)
        manifest.put("manifestVersion", 1).put("id", sourceId).put("version", version)
        manifest.getJSONObject("hostApi").put("minInclusive", "1.4.0")
        manifest.getJSONObject("capabilities").put("remoteLibrary", JSONObject().put("read", false).put("writeOperations", org.json.JSONArray()))
        val signing = manifest.getJSONObject("signing").put("keyId", keyId)
        val files = JSONObject().apply { entries.forEach { (path, bytes) -> put(path, digest(bytes)) } }
        val contentDigest = digest(JsonCanonicalizer(files.toString()).encodedUTF8)
        manifest.put("integrity", JSONObject().put("algorithm", "sha256").put("files", files).put("contentDigest", contentDigest))
        val message = java.io.ByteArrayOutputStream().use { output ->
            output.write("tsuyomi-hxp-v1\u0000".toByteArray(Charsets.US_ASCII))
            output.write(JsonCanonicalizer(manifest.toString()).encodedUTF8)
            output.write(0)
            output.write(contentDigest.toByteArray(Charsets.US_ASCII))
            output.toByteArray()
        }
        entries["manifest.json"] = manifest.toString().toByteArray(Charsets.UTF_8)
        entries[signing.getString("signatureFile")] = Ed25519Signer().apply {
            init(true, privateKey)
            update(message, 0, message.size)
        }.generateSignature()
        return File.createTempFile("signed-account-candidate-", ".hxp", context.cacheDir).apply {
            ZipOutputStream(outputStream()).use { output ->
                entries.forEach { (name, bytes) ->
                    output.putNextEntry(ZipEntry(name).apply { time = 0 })
                    output.write(bytes)
                    output.closeEntry()
                }
            }
        }
    }
    private fun assembleUnsignedCandidate(version: String, sourceId: String? = null, archiveComment: String? = null): File {
        val archive = File.createTempFile("unsigned-local-candidate-", ".hxp", context.cacheDir)
        ZipInputStream(context.assets.open("wenku8-fixture.hxp")).use { input ->
            ZipOutputStream(archive.outputStream()).use { output ->
                if (archiveComment != null) output.setComment(archiveComment)
                while (true) {
                    val entry = input.nextEntry ?: break
                    if (entry.name == "signature.ed25519") continue
                    val bytes = if (entry.name == "manifest.json") {
                        val manifest = JSONObject(input.readBytes().toString(Charsets.UTF_8))
                        manifest.put("manifestVersion", 2)
                        manifest.put("version", version)
                        if (sourceId != null) manifest.put("id", sourceId)
                        manifest.put("signing", JSONObject().put("algorithm", "none"))
                        manifest.toString().toByteArray(Charsets.UTF_8)
                    } else {
                        input.readBytes()
                    }
                    output.putNextEntry(ZipEntry(entry.name))
                    output.write(bytes)
                    output.closeEntry()
                }
            }
        }
        return archive
    }

    private fun signedRepositoryCatalog(
        archive: ByteArray,
        descriptor: JSONObject,
        root: Ed25519PrivateKeyParameters,
        now: Instant,
        revokedDigests: List<String> = emptyList(),
    ): ByteArray {
        val manifest = descriptor.getJSONObject("manifest")
        val publisher = descriptor.getJSONObject("provenance").getJSONObject("publisher")
        val publicKey = publisher.getString("publicKeyBase64")
        val signed = JSONObject()
            .put("repositoryId", RETRY_REPOSITORY)
            .put("sequence", 1)
            .put("issuedAt", now.minusSeconds(1).toString())
            .put("expiresAt", now.plusSeconds(86_400).toString())
            .put("publishers", JSONArray().put(JSONObject()
                .put("keyId", publisher.getString("keyId"))
                .put("publicKey", publicKey)
                .put("fingerprint", digest(Base64.getDecoder().decode(publicKey)))))
            .put("packages", JSONArray().put(JSONObject()
                .put("id", RETRY_SOURCE)
                .put("name", "下载重试测试来源")
                .put("version", manifest.getString("version"))
                .put("summary", "Repository install failure classification regression")
                .put("language", "JavaScript")
                .put("license", "Apache-2.0")
                .put("sourceUrl", "https://repository.example/source")
                .put("sourceRevision", "0123456789abcdef0123456789abcdef01234567")
                .put("downloadUrl", RETRY_PACKAGE)
                .put("size", archive.size)
                .put("sha256", digest(archive))
                .put("hostApi", manifest.getJSONObject("hostApi"))
                .put("publisherKeyId", publisher.getString("keyId"))))
            .put("revocations", JSONObject()
                .put("publisherFingerprints", JSONArray())
                .put("packageDigests", JSONArray(revokedDigests)))
        val message = "tsuyomi-repository-v1\u0000".toByteArray(Charsets.US_ASCII) + JsonCanonicalizer(signed.toString()).encodedUTF8
        val signature = Ed25519Signer().apply {
            init(true, root)
            update(message, 0, message.size)
        }.generateSignature()
        return JSONObject()
            .put("format", "tsuyomi-repository")
            .put("version", 1)
            .put("keyId", RETRY_ROOT_KEY_ID)
            .put("signed", signed)
            .put("signature", Base64.getEncoder().encodeToString(signature))
            .toString()
            .toByteArray(Charsets.UTF_8)
    }

    private fun digest(bytes: ByteArray): String = java.security.MessageDigest.getInstance("SHA-256")
        .digest(bytes)
        .joinToString("") { "%02x".format(it.toInt() and 0xff) }


    private companion object {
        const val RETRY_SOURCE = "org.tsuyomi.nonofficial-test"
        const val RETRY_REPOSITORY = "org.tsuyomi.repository-retry"
        const val RETRY_INDEX = "https://repository.example/retry-index.json"
        const val RETRY_PACKAGE = "https://repository.example/retry-source.hxp"
        const val RETRY_ROOT_KEY_ID = "repository-retry-root"
    }
}
