/*
 * SPDX-FileCopyrightText: 2026 Tsuyomi Contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package org.tsuyomi.core.media.internal

import android.graphics.Bitmap
import android.os.StrictMode
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.io.ByteArrayOutputStream
import java.util.concurrent.CancellationException
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.last
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.tsuyomi.core.files.QuotaFileStore
import org.tsuyomi.core.files.StorageQuota
import org.tsuyomi.core.files.StorageRoot
import org.tsuyomi.core.files.StorageRoots
import org.tsuyomi.core.media.api.CoverFailureReason
import org.tsuyomi.core.media.api.CoverMediaFetcher
import org.tsuyomi.core.media.api.CoverMediaPayload
import org.tsuyomi.core.media.api.CoverRequest
import org.tsuyomi.core.media.api.CoverUiState
import org.tsuyomi.core.media.api.FallbackSpec
import org.tsuyomi.core.media.api.MediaKind
import org.tsuyomi.core.media.api.OfflineMediaReadbacks
import org.tsuyomi.core.media.api.OfflineMediaTarget
import org.tsuyomi.shared.sourcecontract.HttpsOrigin
import org.tsuyomi.shared.sourcecontract.MediaPurpose

@RunWith(AndroidJUnit4::class)
class HostCoverLoaderInstrumentedTest {
    private val context = InstrumentationRegistry.getInstrumentation().targetContext

    @After
    fun cleanUp() {
        context.cacheDir.listFiles()
            ?.filter { it.name.startsWith("cover-media-test") }
            ?.forEach(java.io.File::deleteRecursively)
        context.noBackupFilesDir.listFiles()
            ?.filter { it.name.startsWith("offline-cover-media-test") }
            ?.forEach(java.io.File::deleteRecursively)
    }

    @Test
    fun mediaPurposeSeparatesMemoryDiskAndOfflineReadsAfterRecreation() = runBlocking {
        val encoded = encodedBitmap(4, 6, Bitmap.CompressFormat.PNG)
        val url = "https://image.example/shared.png"
        val namespace = "cover-media-test-purpose-${System.nanoTime()}"
        var requests = 0
        val fetcher = CoverMediaFetcher { _, _ -> requests++; CoverMediaPayload(encoded, "image/png") }
        val policy = MediaOriginPolicy(setOf(HttpsOrigin("https://image.example")))
        val first = HostCoverLoader(context, policy, namespace, mediaFetcher = fetcher)
        try {
            assertTrue(first.cacheForOffline(url, null, 4, 6) { it() }.verify {})
            assertNull(first.cached(url, 4, 6, purpose = MediaPurpose.PUBLIC))
            assertNull(first.readOffline(url, 4, 6, MediaKind.COVER, purpose = MediaPurpose.PUBLIC))
            assertTrue(first.cacheForOffline(url, null, 4, 6, purpose = MediaPurpose.PUBLIC) { it() }.verify {})
            assertEquals(2, requests)
            for (purpose in MediaPurpose.entries) assertTrue(first.readOffline(url, 4, 6, MediaKind.COVER, purpose = purpose) != null)
            assertTrue(first.cached(url, 4, 6, purpose = MediaPurpose.PUBLIC) !== first.cached(url, 4, 6))
        } finally { first.close() }
        val restored = HostCoverLoader(context, policy, namespace,
            mediaFetcher = CoverMediaFetcher { _, _ -> throw AssertionError("Offline purpose lookup fetched") })
        try {
            for (purpose in MediaPurpose.entries) assertTrue(restored.readOffline(url, 4, 6, MediaKind.COVER, purpose = purpose) != null)
        } finally { restored.close() }
    }

    @Test
    fun legacyUrlOnlyDiskBytesRemainPrivateAndMigrateWithoutNetwork() = runBlocking {
        val encoded = encodedBitmap(4, 6, Bitmap.CompressFormat.PNG)
        val url = "https://image.example/legacy.png"
        val namespace = "cover-media-test-legacy-purpose-${System.nanoTime()}"
        val disk = org.tsuyomi.core.files.QuotaFileStore(org.tsuyomi.core.files.StorageRoots.from(context),
            org.tsuyomi.core.files.StorageRoot.CACHE, namespace, org.tsuyomi.core.files.StorageQuota(1_048_576, 10))
        val hash = java.security.MessageDigest.getInstance("SHA-256").digest(url.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it.toInt() and 0xff) }
        disk.write("$hash.image", encoded)
        val loader = HostCoverLoader(context, MediaOriginPolicy(setOf(HttpsOrigin("https://image.example"))), namespace,
            mediaFetcher = CoverMediaFetcher { _, _ -> throw AssertionError("Legacy private migration fetched") })
        try {
            assertNull(loader.readOffline(url, 4, 6, MediaKind.COVER, purpose = MediaPurpose.PUBLIC))
            assertTrue(loader.readOffline(url, 4, 6, MediaKind.COVER) != null)
            assertTrue(loader.cacheForOffline(url, null, 4, 6) { it() }.verify {})
            val offlineDisk = QuotaFileStore(StorageRoots.from(context), StorageRoot.NO_BACKUP,
                org.tsuyomi.core.media.api.offlineMediaNamespace(namespace), StorageQuota(1_048_576, 10))
            assertEquals(1, disk.entries().size)
            assertEquals(1, offlineDisk.entries().size)
            assertNull(loader.readOffline(url, 4, 6, MediaKind.COVER, purpose = MediaPurpose.PUBLIC))
        } finally { loader.close() }
    }

    @Test
    fun provenOwnerMigrationReadsActualOldBytesAcrossUpdatesAndExplicitSignerTransferWithoutNetwork() = runBlocking {
        val sourceId = "fixture.media-owner.${System.nanoTime()}"
        val previousDirectories = context.cacheDir.listFiles().orEmpty().map { it.name }.toSet()
        val previousOfflineDirectories = context.noBackupFilesDir.listFiles().orEmpty().map { it.name }.toSet()
        val origins = setOf(HttpsOrigin("https://image.example"))
        val request = CoverRequest(sourceId, "old-package", "old-credential", "https://image.example/retained.png",
            targetWidthPx = 4, targetHeightPx = 6, fallback = FallbackSpec("Retained", null))
        val factory = org.tsuyomi.core.media.api.CoverRepositoryFactory
        val encoded = encodedBitmap(4, 6, Bitmap.CompressFormat.PNG)
        var requests = 0
        val network = CoverMediaFetcher { _, _ -> requests++; CoverMediaPayload(encoded, "image/png") }
        val offline = CoverMediaFetcher { _, _ -> throw AssertionError("Durable offline lookup fetched") }
        fun assertRetained(result: CoverUiState?) {
            val retained = (result as CoverUiState.Ready).bitmap
            assertEquals(4, retained.width)
            assertEquals(6, retained.height)
            assertEquals(android.graphics.Color.rgb(20, 40, 60), retained.getPixel(2, 3))
        }
        try {
            val old = factory.create(context, origins, 1_048_576, sourceId, "old-package", "old-credential", network)
            val originalReadback = try {
                val readback = old.cacheForOffline(request) { it() }
                assertTrue(readback.verify {})
                assertRetained(old.readOffline(request) {})
                readback
            } finally { old.close() }
            factory.migrateOwnedBytes(context, sourceId, "old-package", "old-credential", "publisher-a/account-42")
            val same = factory.create(context, origins, 1_048_576, sourceId, "new-package", "evolved-cookie", offline, "publisher-a/account-42")
            try {
                assertRetained(same.readOffline(request.copy(packageRevision = "new-package", credentialRevision = "evolved-cookie")) {})
            } finally { same.close() }
            val stranger = factory.create(context, origins, 1_048_576, sourceId, "new-package", "evolved-cookie", offline, "publisher-a/account-99")
            try {
                assertNull(stranger.readOffline(request.copy(packageRevision = "new-package", credentialRevision = "evolved-cookie")) {})
                assertTrue(runCatching { originalReadback.verify {} }.exceptionOrNull() is CancellationException)
            } finally { stranger.close() }
            factory.migrateOwnedBytes(context, sourceId, "", "", "publisher-b/account-42", previousOwner = "publisher-a/account-42")
            val transferred = factory.create(context, origins, 1_048_576, sourceId, "transferred-package", "same-partition", offline, "publisher-b/account-42")
            try {
                assertRetained(transferred.readOffline(request.copy(packageRevision = "transferred-package", credentialRevision = "same-partition")) {})
            } finally { transferred.close() }
            assertEquals(1, requests)
        } finally {
            context.cacheDir.listFiles().orEmpty().filter { it.name.startsWith("cover-") && it.name !in previousDirectories }.forEach(java.io.File::deleteRecursively)
            context.noBackupFilesDir.listFiles().orEmpty().filter { it.name.startsWith("offline-cover-") && it.name !in previousOfflineDirectories }.forEach(java.io.File::deleteRecursively)
        }
    }

    @Test
    fun differentMediaPurposesCannotCoalesceTheSameUrl() = runBlocking {
        val started = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val calls = AtomicInteger()
        val encoded = encodedBitmap(4, 6, Bitmap.CompressFormat.PNG)
        val loader = HostCoverLoader(context, MediaOriginPolicy(setOf(HttpsOrigin("https://image.example"))),
            "cover-media-test-inflight-purpose-${System.nanoTime()}", mediaFetcher = CoverMediaFetcher { _, _ ->
                if (calls.incrementAndGet() == 2) started.complete(Unit)
                release.await()
                CoverMediaPayload(encoded, "image/png")
            })
        try {
            val privateLoad = async { loader.load("https://image.example/shared.png", null, 4, 6) }
            val publicLoad = async { loader.load("https://image.example/shared.png", null, 4, 6, purpose = MediaPurpose.PUBLIC) }
            kotlinx.coroutines.withTimeout(5_000) { started.await() }
            release.complete(Unit)
            assertTrue(privateLoad.await() !== publicLoad.await())
            assertEquals(2, calls.get())
        } finally { release.complete(Unit); loader.close() }
    }

    @Test
    fun cancellation_after_memory_publication_keeps_the_cached_bitmap_valid() = runBlocking {
        val encoded = encodedBitmap(4, 6, Bitmap.CompressFormat.PNG)
        for (kind in MediaKind.entries) {
            val url = "https://image.example/published-${kind.name}.png"
            var requests = 0
            lateinit var loader: HostCoverLoader
            val fetcher = object : CoverMediaFetcher {
                override suspend fun fetch(url: String, referrerUrl: String?): CoverMediaPayload {
                    requests++
                    return CoverMediaPayload(encoded, "image/png")
                }

                override suspend fun admitPublication(action: () -> Unit) {
                    action()
                    // Disk publication has no memory entry yet. Cancel only after actual memory transfer.
                    if (loader.cached(url, 4, 6, kind) != null)
                        throw CancellationException("Publication owner cancelled on return")
                }
            }
            loader = HostCoverLoader(context, MediaOriginPolicy(setOf(HttpsOrigin("https://image.example"))),
                "cover-media-test-published-${kind.name}", mediaFetcher = fetcher)
            try {
                val failure = runCatching { loader.load(url, null, 4, 6, kind) }.exceptionOrNull()
                assertTrue(failure is CancellationException)
                val cached = requireNotNull(loader.cached(url, 4, 6, kind))
                assertTrue("Memory must not retain a recycled published bitmap", !cached.isRecycled)
                assertEquals(android.graphics.Color.rgb(20, 40, 60), cached.getPixel(0, 0))
                val reentered = loader.load(url, null, 4, 6, kind)
                assertSame(cached, reentered)
                assertTrue(!reentered.isRecycled)
                assertEquals(4, reentered.width)
                assertEquals(6, reentered.height)
                assertEquals(1, requests)
            } finally { loader.close() }
        }
    }

    @Test
    fun diskHitCannotPublishDecodedBytesAfterOwnerRetirement() = runBlocking {
        val encoded = encodedBitmap(4, 6, Bitmap.CompressFormat.PNG)
        val url = "https://image.example/disk-publication.png"
        val policy = MediaOriginPolicy(setOf(HttpsOrigin("https://image.example")))
        val namespace = "cover-media-test-retired-disk"
        val writer = HostCoverLoader(context, policy, namespace,
            mediaFetcher = CoverMediaFetcher { _, _ -> CoverMediaPayload(encoded, "image/png") })
        try { writer.load(url, 4, 6) } finally { writer.close() }
        val denied = object : CoverMediaFetcher {
            override suspend fun fetch(url: String, referrerUrl: String?): CoverMediaPayload = error("Expected disk hit")
            override suspend fun admitPublication(action: () -> Unit) { throw CancellationException("retired") }
        }
        val reader = HostCoverLoader(context, policy, namespace, mediaFetcher = denied)
        try {
            assertTrue(runCatching { reader.load(url, 4, 6) }.exceptionOrNull() is CancellationException)
            assertTrue(reader.cached(url, 4, 6) == null)
        } finally { reader.close() }
    }

    @Test
    fun strictReaderDownloadRejectsRetiredPrecommitAndNeverReportsMemoryAsOffline() = runBlocking {
        val encoded = ByteArrayOutputStream().use { output ->
            Bitmap.createBitmap(4, 6, Bitmap.Config.ARGB_8888).run {
                assertTrue(compress(Bitmap.CompressFormat.PNG, 100, output)); recycle()
            }
            output.toByteArray()
        }
        var current = true
        var requests = 0
        val transport = object : MediaTransport {
            override suspend fun fetch(url: String, policy: MediaOriginPolicy, maxBytes: Int): EncodedMedia {
                requests++; policy.requireAllowed(url); current = false
                return EncodedMedia(encoded, "image/png")
            }
        }
        val loader = HostCoverLoader(context, MediaOriginPolicy(setOf(HttpsOrigin("https://image.example"))),
            "cover-media-test-forum-retired", transport = transport)
        try {
            val error = runCatching {
                loader.cacheForOffline("https://image.example/retired.png", null, 4, 6) { move ->
                    if (!current) throw CancellationException("Forum document retired")
                    move()
                }
            }.exceptionOrNull()
            assertTrue(error is CancellationException)
            assertNull(loader.readOffline("https://image.example/retired.png", 4, 6, MediaKind.READER_ILLUSTRATION))
            assertEquals(1, requests)
        } finally { loader.close() }
    }

    @Test
    fun strictReaderDownloadSurvivesRecreationAndQuotaFailureIsNotSuccess() = runBlocking {
        val encoded = ByteArrayOutputStream().use { output ->
            Bitmap.createBitmap(4, 6, Bitmap.Config.ARGB_8888).run {
                assertTrue(compress(Bitmap.CompressFormat.PNG, 100, output)); recycle()
            }
            output.toByteArray()
        }
        var requests = 0
        val policy = MediaOriginPolicy(setOf(HttpsOrigin("https://image.example")))
        val transport = object : MediaTransport {
            override suspend fun fetch(url: String, policy: MediaOriginPolicy, maxBytes: Int): EncodedMedia {
                requests++; policy.requireAllowed(url); return EncodedMedia(encoded, "image/png")
            }
        }
        val loader = HostCoverLoader(context, policy, "cover-media-test-forum-durable", transport = transport)
        try {
            assertTrue(loader.cacheForOffline("https://image.example/durable.png", null, 4, 6) { it() }.verify {})
        } finally { loader.close() }
        val restored = HostCoverLoader(context, policy, "cover-media-test-forum-durable", transport = transport)
        try {
            val bitmap = requireNotNull(restored.readOffline("https://image.example/durable.png", 4, 6, MediaKind.READER_ILLUSTRATION))
            assertEquals(4, bitmap.width); assertEquals(6, bitmap.height)
            assertNull(restored.readOffline("https://image.example/missing.png", 4, 6, MediaKind.READER_ILLUSTRATION))
            assertEquals("Offline reads must not fetch even a missing image", 1, requests)
        } finally { restored.close() }
        val quota = HostCoverLoader(context, policy, "cover-media-test-forum-quota", transport = transport,
            offlineDiskQuota = org.tsuyomi.core.files.StorageQuota(maxBytes = 1, maxEntries = 1))
        try {
            assertTrue(runCatching {
                quota.cacheForOffline("https://image.example/quota.png", null, 4, 6) { it() }
            }.exceptionOrNull() is org.tsuyomi.core.files.StorageException)
            assertNull(quota.readOffline("https://image.example/quota.png", 4, 6, MediaKind.READER_ILLUSTRATION))
        } finally { quota.close() }
    }

    @Test
    fun rejectedMediaSetReleasesOnlyUnclaimedSlots() = runBlocking {
        val bytes = encodedBitmap(4, 6, Bitmap.CompressFormat.PNG)
        val policy = MediaOriginPolicy(setOf(HttpsOrigin("https://image.example")))
        fun open() = HostCoverLoader(context, policy, "cover-media-test-claims",
            mediaFetcher = CoverMediaFetcher { _, _ -> CoverMediaPayload(bytes, "image/png") },
            offlineDiskQuota = StorageQuota(4096, 2))
        val first = open()
        val second = open()
        suspend fun save(loader: HostCoverLoader, id: String) {
            assertTrue(loader.cacheForOffline("https://image.example/$id.png", null, 4, 6) { it() }.verify {})
        }
        try {
            val failed = runCatching {
                OfflineMediaTarget().track {
                    save(first, "shared")
                    save(first, "rejected")
                    val accepted = OfflineMediaTarget()
                    accepted.track { save(second, "shared"); accepted.accept() }
                    save(first, "too-many")
                }
            }
            assertTrue(failed.exceptionOrNull() is org.tsuyomi.core.files.StorageException)
            save(second, "unrelated")
            val kind = MediaKind.READER_ILLUSTRATION
            assertNull(second.readOffline("https://image.example/rejected.png", 4, 6, kind))
            assertEquals(4, second.readOffline("https://image.example/shared.png", 4, 6, kind)?.width)
            assertEquals(4, first.readOffline("https://image.example/unrelated.png", 4, 6, kind)?.width)
        } finally { first.close(); second.close() }
    }

    @Test
    fun downloadReadbackDoesNotDecodeAgainOrWarmTheReaderBitmapCache() = runBlocking {
        val encoded = encodedBitmap(400, 600, Bitmap.CompressFormat.PNG)
        val url = "https://image.example/counted.png"
        val kind = MediaKind.READER_ILLUSTRATION
        var fetches = 0
        var decodes = 0
        val loader = HostCoverLoader(context, MediaOriginPolicy(setOf(HttpsOrigin("https://image.example"))),
            "cover-media-test-counted", mediaFetcher = CoverMediaFetcher { _, _ ->
                fetches++
                CoverMediaPayload(encoded, "image/png")
            }, onBitmapDecoded = { decodes++ })
        try {
            val readback = loader.cacheForOffline(url, null, 4, 6) { it() }
            assertEquals(1, decodes)
            val batch = OfflineMediaReadbacks()
            assertTrue(readback.verify(batch) {})
            assertEquals(true, loader.verifyOffline(url, MediaPurpose.SOURCE_AUTHENTICATED, batch, null))
            assertEquals("Neither immediate nor final readback calls the decoder", 1, decodes)
            assertNull(loader.cached(url, 4, 6, kind))

            val rendered = requireNotNull(loader.readOffline(url, 4, 6, kind))
            assertEquals(4, rendered.width)
            assertEquals(6, rendered.height)
            assertSame(rendered, loader.cached(url, 4, 6, kind))
            assertEquals("A real offline image read still decodes", 2, decodes)
            assertEquals(1, fetches)
        } finally { loader.close() }
    }

    @Test
    fun downloadReadbackChecksTheExactEncodedBytesIncludingSizeAndEof() = runBlocking {
        val encoded = encodedBitmap(4, 6, Bitmap.CompressFormat.PNG)
        val url = "https://image.example/corrupted.png"
        val request = CoverRequest("fixture.corrupted.${System.nanoTime()}", "package", "credential", url,
            targetWidthPx = 4, targetHeightPx = 6, fallback = FallbackSpec("Reader", null), mediaKind = MediaKind.READER_ILLUSTRATION)
        val repository = DefaultCoverRepository(context, setOf(HttpsOrigin("https://image.example")), 1_048_576,
            request.sourceId, request.packageRevision, request.credentialRevision,
            CoverMediaFetcher { _, _ -> throw AssertionError("Offline read attempted transport") })
        val namespace = repository.cacheNamespace
        val quota = StorageQuota(1_048_576, 10)
        val disk = QuotaFileStore(StorageRoots.from(context), StorageRoot.NO_BACKUP,
            org.tsuyomi.core.media.api.offlineMediaNamespace(namespace), quota)
        val loader = HostCoverLoader(context, MediaOriginPolicy(setOf(HttpsOrigin("https://image.example"))),
            namespace, mediaFetcher = CoverMediaFetcher { _, _ -> CoverMediaPayload(encoded, "image/png") }, offlineDiskQuota = quota)
        try {
            val readback = loader.cacheForOffline(url, null, 4, 6) { it() }
            val batch = OfflineMediaReadbacks()
            assertTrue(readback.verify(batch) {})
            val path = disk.entries().single().relativePath
            val sameSize = encoded.copyOf().apply { this[lastIndex] = (last().toInt() xor 1).toByte() }
            for (changed in listOf(sameSize, encoded.copyOf(encoded.size - 1), encoded + 0.toByte())) {
                disk.write(path, changed)
                assertFalse(readback.verify {})
                assertEquals(false, loader.verifyOffline(url, MediaPurpose.SOURCE_AUTHENTICATED, batch, null))
            }
            disk.write(path, encoded)
            assertTrue(readback.verify {})

            disk.write(path, encoded.copyOf(8)) // PNG signature alone is not a decodable image.
            assertFalse(readback.verify {})
            val failed = repository.readOffline(request) {}
            assertEquals(CoverUiState.Failed(CoverFailureReason.DECODE_FAILED, request.fallback), failed)
            assertFalse(repository.verifyOffline(request, null) {})
            assertNull(repository.cached(request))
            val retired = CancellationException("Landing retired during decode")
            var admissions = 0
            val cancellation = runCatching {
                repository.readOffline(request) { if (++admissions == 2) throw retired }
            }.exceptionOrNull()
            assertSame(retired, cancellation)

            // Only an explicit download may fetch a replacement for the corrupt offline copy.
            val repaired = loader.cacheForOffline(url, null, 4, 6) { it() }
            assertTrue(repaired.verify {})
            assertTrue(readback.verify {})
            assertTrue(repository.readOffline(request) {} is CoverUiState.Ready)
        } finally {
            repository.close()
            loader.close()
            java.io.File(context.cacheDir, namespace).deleteRecursively()
            java.io.File(context.noBackupFilesDir, org.tsuyomi.core.media.api.offlineMediaNamespace(namespace)).deleteRecursively()
        }
    }

    @Test
    fun offlineDownloadSurvivesCoverCacheEvictionRefusesSilentEvictionAndRejectsDeletedBytesWithWarmMemory() = runBlocking {
        val encoded = encodedBitmap(4, 6, Bitmap.CompressFormat.PNG)
        val firstUrl = "https://image.example/first.png"
        val namespace = "cover-media-test-evicted-readback"
        val kind = MediaKind.READER_ILLUSTRATION
        var requests = 0
        val loader = HostCoverLoader(
            context,
            MediaOriginPolicy(setOf(HttpsOrigin("https://image.example"))),
            namespace,
            mediaFetcher = CoverMediaFetcher { _, _ ->
                requests++
                CoverMediaPayload(encoded, "image/png")
            },
            diskQuota = StorageQuota(1_048_576, 1),
            offlineDiskQuota = StorageQuota(1_048_576, 1),
        )
        try {
            val first = loader.cacheForOffline(firstUrl, null, 4, 6) { it() }
            val rendered = requireNotNull(loader.readOffline(firstUrl, 4, 6, kind))
            assertTrue(first.verify {})
            // Exhausting the disposable cover LRU must not evict an explicit offline download.
            loader.load("https://image.example/cover-a.png", 4, 6)
            loader.load("https://image.example/cover-b.png", 4, 6)
            assertTrue(first.verify {})
            // Durable offline quota refuses a second write instead of silently evicting the first.
            assertTrue(runCatching {
                loader.cacheForOffline("https://image.example/second.png", null, 4, 6) { it() }
            }.exceptionOrNull() is org.tsuyomi.core.files.StorageException)
            assertTrue(first.verify {})
            // Removing the durable offline file directly still invalidates readback despite warm memory.
            val offlineDisk = QuotaFileStore(StorageRoots.from(context), StorageRoot.NO_BACKUP,
                org.tsuyomi.core.media.api.offlineMediaNamespace(namespace), StorageQuota(1_048_576, 1))
            assertTrue(offlineDisk.delete(offlineDisk.entries().single().relativePath))
            assertSame(rendered, loader.cached(firstUrl, 4, 6, kind))
            assertFalse(first.verify {})
            assertEquals(4, requests)
            val repaired = loader.cacheForOffline(firstUrl, null, 4, 6) { it() }
            assertTrue(repaired.verify {})
            offlineDisk.write(offlineDisk.entries().single().relativePath, byteArrayOf(1, 2, 3))
            assertFalse(repaired.verify {})
            val path = offlineDisk.entries().single().relativePath
            val observed = requireNotNull(offlineDisk.read(path))
            val restored = loader.cacheForOffline(firstUrl, null, 4, 6) { it() }
            OfflineMediaTarget.removeCorrupt(offlineDisk, path, observed)
            assertTrue(restored.verify {})
            assertTrue(loader.cacheForOffline(firstUrl, null, 4, 6) { it() }.verify {})
            assertEquals("Only missing and corrupt durable images require fresh bytes", 6, requests)
        } finally { loader.close() }
    }

    @Test
    fun cachedReturnsNullWhenFetcherCheckCurrentThrowsCancellationException() {
        val previousDirs = context.cacheDir.listFiles().orEmpty().mapTo(hashSetOf()) { it.name }
        val sourceId = "fixture.media-cancel.${System.nanoTime()}"
        val request = CoverRequest(
            sourceId = sourceId,
            packageRevision = "pkg-1",
            credentialRevision = "cred-1",
            transportUrl = "https://image.example/cover.png",
            targetWidthPx = 4,
            targetHeightPx = 6,
            fallback = FallbackSpec("Cancel", null),
        )
        val repository = org.tsuyomi.core.media.api.CoverRepositoryFactory.create(
            context = context,
            origins = setOf(HttpsOrigin("https://image.example")),
            maxResponseBytes = 1_048_576,
            sourceId = sourceId,
            packageRevision = "pkg-1",
            credentialRevision = "cred-1",
            mediaFetcher = object : CoverMediaFetcher {
                override suspend fun fetch(url: String, referrerUrl: String?) =
                    CoverMediaPayload(encodedBitmap(4, 6, Bitmap.CompressFormat.PNG), "image/png")
                override fun checkCurrent() = throw CancellationException("retired")
            },
        )
        try {
            assertNull(repository.cached(request))
        } finally {
            repository.close()
            context.cacheDir.listFiles().orEmpty()
                .filter { it.name.startsWith("cover-") && it.name !in previousDirs }
                .forEach(java.io.File::deleteRecursively)
        }
    }

    @Test
    fun validates_decodes_and_reuses_admitted_cover_bytes() = runBlocking {
        val encoded = ByteArrayOutputStream().use { output ->
            Bitmap.createBitmap(4, 6, Bitmap.Config.ARGB_8888).run {
                eraseColor(android.graphics.Color.rgb(20, 40, 60))
                assertTrue(compress(Bitmap.CompressFormat.PNG, 100, output))
                recycle()
            }
            output.toByteArray()
        }
        var requests = 0
        val transport = object : MediaTransport {
            override suspend fun fetch(url: String, policy: MediaOriginPolicy, maxBytes: Int): EncodedMedia {
                requests++
                policy.requireAllowed(url)
                return EncodedMedia(encoded, "image/png")
            }
        }
        val loader = HostCoverLoader(
            context = context,
            policy = MediaOriginPolicy(setOf(HttpsOrigin("https://pic.wenku8.com"))),
            cacheNamespace = "cover-media-test",
            transport = transport,
        )

        val first = loader.load("https://pic.wenku8.com/fixture.png", 4, 6)
        val second = loader.load("https://pic.wenku8.com/fixture.png", 4, 6)

        assertEquals(4, first.width)
        assertEquals(6, first.height)
        assertEquals(first, second)
        assertEquals("The second request must use the validated memory/disk admission", 1, requests)
        assertEquals(first, loader.cached("https://pic.wenku8.com/fixture.png", 4, 6))
        assertEquals(null, loader.cached("https://pic.wenku8.com/fixture.png", 8, 12))
        loader.close()
    }

    @Test
    fun repository_propagates_fetch_cancellation_without_emitting_a_failure() = runBlocking {
        val fallback = FallbackSpec("Cancelled cover", "Fixture source")
        val repository = DefaultCoverRepository(
            context = context,
            origins = setOf(HttpsOrigin("https://pic.wenku8.com")),
            maxResponseBytes = 1_024,
            sourceId = "org.tsuyomi.fixture",
            packageRevision = "fixture-package",
            credentialRevision = "fixture-credentials",
            mediaFetcher = CoverMediaFetcher { _, _ -> throw CancellationException("test cancellation") },
        )
        val states = mutableListOf<CoverUiState>()

        val cancellation = runCatching {
            repository.observe(
                CoverRequest(
                    sourceId = "org.tsuyomi.fixture",
                    packageRevision = "fixture-package",
                    credentialRevision = "fixture-credentials",
                    transportUrl = "https://pic.wenku8.com/cancelled.png",
                    targetWidthPx = 4,
                    targetHeightPx = 6,
                    fallback = fallback,
                ),
            ).collect { state -> states += state }
        }.exceptionOrNull()

        assertTrue(cancellation is CancellationException)
        assertEquals(listOf(CoverUiState.Loading(fallback)), states)
        repository.close()
    }

    @Test
    fun ready_cover_reentry_never_emits_loading_or_crosses_credentials() = runBlocking {
        val encoded = ByteArrayOutputStream().use { output ->
            val bitmap = Bitmap.createBitmap(4, 6, Bitmap.Config.ARGB_8888)
            bitmap.compress(Bitmap.CompressFormat.PNG, 100, output)
            bitmap.recycle()
            output.toByteArray()
        }
        var checks = 0
        var retired = false
        val repository = DefaultCoverRepository(
            context, setOf(HttpsOrigin("https://pic.wenku8.com")), 1_024,
            "fixture", "package", "credentials",
            object : CoverMediaFetcher {
                override suspend fun fetch(url: String, referrerUrl: String?) = CoverMediaPayload(encoded, "image/png")
                override fun checkCurrent() {
                    checks++
                    if (retired) throw CancellationException("retired")
                }
            },
        )
        val request = CoverRequest(
            "fixture", "package", "credentials", "https://pic.wenku8.com/reentry.png",
            targetWidthPx = 4, targetHeightPx = 6, fallback = FallbackSpec("Cover", null),
        )
        repository.observe(request).collect {}
        checks = 0
        assertTrue(repository.cached(request) is CoverUiState.Ready)
        assertEquals(1, checks)
        val reentry = mutableListOf<CoverUiState>()
        repository.observe(request).collect { reentry += it }
        assertEquals(1, reentry.size)
        assertTrue(reentry.single() is CoverUiState.Ready)
        assertEquals(null, repository.cached(request.copy(credentialRevision = "other-session")))
        retired = true
        assertNull(repository.cached(request))
        assertFalse(repository.canDisplay())
        repository.close()
    }

    @Test
    fun cache_file_work_stays_off_main_and_warm_disk_reuses_target_bound_decode() = runBlocking {
        val encoded = encodedBitmap(2_000, 3_000, Bitmap.CompressFormat.JPEG)
        val requests = AtomicInteger(0)
        val transport = object : MediaTransport {
            override suspend fun fetch(url: String, policy: MediaOriginPolicy, maxBytes: Int): EncodedMedia {
                requests.incrementAndGet()
                policy.requireAllowed(url)
                return EncodedMedia(encoded, "image/jpeg")
            }
        }
        val namespace = "cover-media-test-off-main-${System.nanoTime()}"
        val policy = MediaOriginPolicy(setOf(HttpsOrigin("https://pic.wenku8.com")))
        val violations = CopyOnWriteArrayList<Throwable>()
        val listenerExecutor = Executors.newSingleThreadExecutor()

        suspend fun loadOnMain(loader: HostCoverLoader): Bitmap = withContext(Dispatchers.Main) {
            val previous = StrictMode.getThreadPolicy()
            StrictMode.setThreadPolicy(
                StrictMode.ThreadPolicy.Builder(previous)
                    .detectDiskReads()
                    .detectDiskWrites()
                    .penaltyListener(listenerExecutor) { violation -> violations += violation }
                    .build(),
            )
            try {
                loader.load("https://pic.wenku8.com/large.jpg", 1_080, 2_400)
            } finally {
                StrictMode.setThreadPolicy(previous)
            }
        }

        val coldLoader = HostCoverLoader(context, policy, namespace, transport = transport)
        val cold = loadOnMain(coldLoader)
        coldLoader.close()
        val warmLoader = HostCoverLoader(context, policy, namespace, transport = transport)
        val warm = loadOnMain(warmLoader)
        warmLoader.close()
        listenerExecutor.shutdown()
        assertTrue(listenerExecutor.awaitTermination(5, TimeUnit.SECONDS))

        assertEquals(1_080, cold.width)
        assertEquals(1_620, cold.height)
        assertEquals(1_080, warm.width)
        assertEquals(1_620, warm.height)
        assertEquals("Warm disk reuse must not fetch again", 1, requests.get())
        assertTrue(
            "QuotaFileStore work must not violate the main-thread disk policy: $violations",
            violations.none { violation ->
                violation.stackTrace.any { frame -> frame.className.startsWith("org.tsuyomi.core.files.QuotaFileStore") }
            },
        )
    }

    @Test
    fun reader_memory_pressure_cannot_evict_cover_working_set() = runBlocking {
        val coverBytes = encodedBitmap(240, 360, Bitmap.CompressFormat.PNG)
        val readerBytes = encodedBitmap(2_000, 3_000, Bitmap.CompressFormat.JPEG)
        val loader = HostCoverLoader(
            context = context,
            policy = MediaOriginPolicy(setOf(HttpsOrigin("https://pic.wenku8.com"))),
            cacheNamespace = "cover-media-test-isolation-${System.nanoTime()}",
            transport = object : MediaTransport {
                override suspend fun fetch(url: String, policy: MediaOriginPolicy, maxBytes: Int): EncodedMedia {
                    policy.requireAllowed(url)
                    return if ("/reader/" in url) {
                        EncodedMedia(readerBytes, "image/jpeg")
                    } else {
                        EncodedMedia(coverBytes, "image/png")
                    }
                }
            },
        )

        repeat(12) { index ->
            loader.load("https://pic.wenku8.com/cover/$index.png", null, 240, 360, MediaKind.COVER)
        }
        val readers = (0 until 4).map { index ->
            loader.load(
                "https://pic.wenku8.com/reader/$index.jpg",
                null,
                1_080,
                2_400,
                MediaKind.READER_ILLUSTRATION,
            )
        }

        assertTrue(readers.all { it.width == 1_080 && it.height == 1_620 })
        assertTrue(loader.cached("https://pic.wenku8.com/cover/0.png", 240, 360, MediaKind.COVER) != null)
        assertNull(
            "The bounded Reader pool should evict its oldest large image",
            loader.cached(
                "https://pic.wenku8.com/reader/0.jpg",
                1_080,
                2_400,
                MediaKind.READER_ILLUSTRATION,
            ),
        )
        assertTrue(
            loader.cached(
                "https://pic.wenku8.com/reader/3.jpg",
                1_080,
                2_400,
                MediaKind.READER_ILLUSTRATION,
            ) != null,
        )
        loader.close()
    }

    @Test
    fun identical_in_flight_loads_share_fetch_without_coupling_observer_cancellation() = runBlocking {
        val encoded = encodedBitmap(240, 360, Bitmap.CompressFormat.PNG)
        val requests = AtomicInteger(0)
        val started = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val loader = HostCoverLoader(
            context = context,
            policy = MediaOriginPolicy(setOf(HttpsOrigin("https://pic.wenku8.com"))),
            cacheNamespace = "cover-media-test-coalescing-${System.nanoTime()}",
            transport = object : MediaTransport {
                override suspend fun fetch(url: String, policy: MediaOriginPolicy, maxBytes: Int): EncodedMedia {
                    requests.incrementAndGet()
                    policy.requireAllowed(url)
                    started.complete(Unit)
                    release.await()
                    return EncodedMedia(encoded, "image/png")
                }
            },
        )

        val first = async { loader.load("https://pic.wenku8.com/shared.png", 240, 360) }
        started.await()
        val second = async { loader.load("https://pic.wenku8.com/shared.png", 240, 360) }
        delay(100)
        assertEquals(1, requests.get())
        first.cancelAndJoin()
        release.complete(Unit)
        val retained = second.await()

        assertEquals(240, retained.width)
        assertEquals(360, retained.height)
        assertEquals("Identical observers must share one source exchange", 1, requests.get())
        loader.close()
    }

    @Test
    fun sharedCoverMemoryPoolReusesAcrossRepositoryRecreationAndIsolatesSourcesAndOwners() = runBlocking {
        val factory = org.tsuyomi.core.media.api.CoverRepositoryFactory
        factory.evictAllMemory()
        val stamp = System.nanoTime()
        val sourceA = "fixture.shared.$stamp"
        val sourceAlt = "$sourceA.alt"
        val origins = setOf(HttpsOrigin("https://pic.wenku8.com"))
        val encoded = encodedBitmap(16, 22, Bitmap.CompressFormat.PNG)
        val requestsA = AtomicInteger()
        val requestsAlt = AtomicInteger()
        val reqA = CoverRequest(sourceA, "pkg-1", "cred-1", "https://pic.wenku8.com/shared-$stamp.png",
            targetWidthPx = 16, targetHeightPx = 22, fallback = FallbackSpec("A", null))
        val reqAlt = CoverRequest(sourceAlt, "pkg-1", "cred-1", "https://pic.wenku8.com/shared-$stamp.png",
            targetWidthPx = 16, targetHeightPx = 22, fallback = FallbackSpec("Alt", null))
        val previousDirs = context.cacheDir.listFiles().orEmpty().mapTo(hashSetOf()) { it.name }
        try {
            val repo1 = factory.create(context, origins, 1_048_576, sourceA, "pkg-1", "cred-1",
                CoverMediaFetcher { _, _ -> requestsA.incrementAndGet(); CoverMediaPayload(encoded, "image/png") }, "pub/acct-1")
            val loaded = repo1.observe(reqA).last() as CoverUiState.Ready
            repo1.close()
            assertNull("Closed repository must never expose cached entries", repo1.cached(reqA))

            val offline = CoverMediaFetcher { _, _ -> throw AssertionError("Unexpected network fetch") }
            val repo2 = factory.create(context, origins, 1_048_576, sourceA, "pkg-2", "cred-rotated", offline, "pub/acct-1")
            val foreignOwner = factory.create(context, origins, 1_048_576, sourceA, "pkg-2", "cred-2", offline, "pub/acct-2")
            val repoAlt = factory.create(context, origins, 1_048_576, sourceAlt, "pkg-1", "cred-1",
                CoverMediaFetcher { _, _ -> requestsAlt.incrementAndGet(); CoverMediaPayload(encoded, "image/png") }, "pub/acct-1")
            try {
                val reused = repo2.cached(reqA.copy(packageRevision = "pkg-2", credentialRevision = "cred-rotated"))
                assertTrue("Expected synchronous shared LRU hit after repository recreation", reused is CoverUiState.Ready)
                assertSame(loaded.bitmap, (reused as CoverUiState.Ready).bitmap)
                assertNull("Different owner must not read another account's shared cover bitmap",
                    foreignOwner.cached(reqA.copy(packageRevision = "pkg-2", credentialRevision = "cred-2")))

                assertTrue(repoAlt.observe(reqAlt).last() is CoverUiState.Ready)
                factory.evictSourceMemory(sourceA)
                assertNull(repo2.cached(reqA.copy(packageRevision = "pkg-2", credentialRevision = "cred-rotated")))
                assertTrue("Prefix-similar sibling source must survive sourceA eviction", repoAlt.cached(reqAlt) is CoverUiState.Ready)

                factory.trimMemory(android.content.ComponentCallbacks2.TRIM_MEMORY_BACKGROUND)
                assertNull(repoAlt.cached(reqAlt))
                assertEquals(1, requestsA.get())
                assertEquals(1, requestsAlt.get())
            } finally {
                repo2.close(); foreignOwner.close(); repoAlt.close()
            }
        } finally {
            factory.evictAllMemory()
            context.cacheDir.listFiles().orEmpty().filter { it.name.startsWith("cover-") && it.name !in previousDirs }.forEach(java.io.File::deleteRecursively)
        }
    }

    private fun encodedBitmap(
        width: Int,
        height: Int,
        format: Bitmap.CompressFormat,
    ): ByteArray = ByteArrayOutputStream().use { output ->
        Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888).run {
            eraseColor(android.graphics.Color.rgb(20, 40, 60))
            assertTrue(compress(format, 90, output))
            recycle()
        }
        output.toByteArray()
    }
}
