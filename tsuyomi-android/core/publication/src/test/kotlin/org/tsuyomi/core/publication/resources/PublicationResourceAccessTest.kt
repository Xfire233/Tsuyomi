/*
 * SPDX-FileCopyrightText: 2026 Tsuyomi Contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package org.tsuyomi.core.publication.resources

import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.io.File
import java.net.UnknownHostException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.Files
import java.util.concurrent.atomic.AtomicInteger
import java.util.zip.CRC32
import java.util.zip.DeflaterOutputStream
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.tsuyomi.core.files.QuotaFileStore
import org.tsuyomi.core.files.StorageQuota
import org.tsuyomi.core.files.StorageRoot
import org.tsuyomi.core.files.StorageRoots
import org.tsuyomi.core.files.StoredFile
import org.tsuyomi.core.network.HostHttpRequest
import org.tsuyomi.core.network.HostHttpResponse
import org.tsuyomi.core.network.HostNetworkError
import org.tsuyomi.core.network.HostNetworkException
import org.tsuyomi.core.network.HostResponseHeaders
import org.tsuyomi.shared.sourcecontract.NetworkMethod

class PublicationResourceAccessTest {
    @Test
    fun passive_images_need_no_origin_or_publication_permission() = runBlocking {
        val transport = RecordingTransport { request -> success(request) }
        val access = access(InMemoryGrantPersistence(), transport)
        assertTrue(access.fetch(PUBLICATION_ID, ORIGINAL_DIGEST, RESOURCE_URL) is PublicationResourceFetchResult.Success)
        assertTrue(access.fetch(PUBLICATION_ID, ORIGINAL_DIGEST, "https://new-cdn.example/cover.png") is PublicationResourceFetchResult.Success)
        assertTrue(access.fetch("123e4567-e89b-12d3-a456-426614174001", ORIGINAL_DIGEST, RESOURCE_URL) is PublicationResourceFetchResult.Success)
        assertRejected(access.fetch("not-a-publication", ORIGINAL_DIGEST, RESOURCE_URL), PublicationResourceRejection.INVALID_INPUT)
        assertRejected(access.fetch(PUBLICATION_ID, ORIGINAL_DIGEST, "http://assets.example/cover.png"), PublicationResourceRejection.INVALID_URL)
        assertEquals(3, transport.requests.size)
    }

    @Test
    fun original_bindings_persist_privately_and_reuse_only_exact_digest_cache() = runBlocking {
        val root = Files.createTempDirectory("publication-resource-bindings").toFile()
        try {
            val roots = StorageRoots(File(root, "no-backup"), File(root, "cache"))
            val firstStore = QuotaFileStore(roots, StorageRoot.NO_BACKUP, "publication-resource-grants", StorageQuota(8L * 1024 * 1024, 1))
            val bindings = PrivatePublicationBindingPersistence(firstStore)
            val cache = InMemoryResourceCache()
            val first = access(bindings, RecordingTransport { request -> success(request) }, cache)
            assertTrue(first.fetch(PUBLICATION_ID, ORIGINAL_DIGEST, RESOURCE_URL) is PublicationResourceFetchResult.Success)
            val binding = requireNotNull(bindings.load()[PUBLICATION_ID])
            assertEquals(ORIGINAL_DIGEST, binding.originalSha256)
            assertTrue(firstStore.directory().canonicalPath.startsWith(roots.noBackupDirectory.canonicalPath))
            val transport = RecordingTransport { request -> success(request) }
            val restarted = access(persistence(roots), transport, cache)
            assertTrue(restarted.fetch(PUBLICATION_ID, ORIGINAL_DIGEST, RESOURCE_URL) is PublicationResourceFetchResult.Success)
            assertEquals(0, transport.requests.size)
            restarted.bindOriginal(PUBLICATION_ID, OTHER_DIGEST)
            assertTrue(restarted.fetch(PUBLICATION_ID, OTHER_DIGEST, RESOURCE_URL) is PublicationResourceFetchResult.Success)
            assertEquals(1, transport.requests.size)
            assertTrue(restarted.revoke(PUBLICATION_ID))
            assertTrue(persistence(roots).load().isEmpty())
        } finally { root.deleteRecursively() }
    }

    @Test
    fun unsafe_logical_urls_never_reach_transport() = runBlocking {
        val transport = RecordingTransport { request -> success(request) }
        val access = access(InMemoryGrantPersistence(), transport)
        listOf("http://assets.example/image.png", "https://assets.example:8443/image.png",
            "https://user@assets.example/image.png", "https://inside.local/image.png").forEach { url ->
            assertRejected(access.fetch(PUBLICATION_ID, ORIGINAL_DIGEST, url), PublicationResourceRejection.INVALID_URL)
        }
        assertTrue(transport.requests.isEmpty())
    }

    @Test
    fun rasters_use_credential_free_requests_and_successful_results_are_cached() = runBlocking {
        val transport = RecordingTransport { request -> success(request) }
        val cache = InMemoryResourceCache()
        val access = access(InMemoryGrantPersistence(), transport, cache)

        val first = access.fetch(PUBLICATION_ID, ORIGINAL_DIGEST, RESOURCE_URL) as PublicationResourceFetchResult.Success
        assertEquals("image/png", first.mimeType)
        assertArrayEquals(PNG, first.bytes)
        assertEquals(1, transport.requests.size)
        val request = transport.requests.single()
        assertEquals(RESOURCE_URL, request.url.toASCIIString())
        assertEquals(NetworkMethod.GET, request.method)
        assertEquals(mapOf("Accept" to "image/jpeg, image/png"), request.headers)
        assertEquals(null, request.body)
        assertEquals(null, request.referrer)
        assertTrue(cache.entries().isNotEmpty())

        val cached = access.fetch(PUBLICATION_ID, ORIGINAL_DIGEST, RESOURCE_URL) as PublicationResourceFetchResult.Success
        assertArrayEquals(PNG, cached.bytes)
        assertEquals(1, transport.requests.size)
    }

    @Test
    fun every_same_origin_redirect_is_manually_requested_before_raster_admission() = runBlocking {
        val hopIndex = AtomicInteger()
        val transport = RecordingTransport { request ->
            if (hopIndex.getAndIncrement() == 0) response(request, 302, "location" to "/images/cover.png") else success(request)
        }
        val access = access(InMemoryGrantPersistence(), transport)

        val result = access.fetch(PUBLICATION_ID, ORIGINAL_DIGEST, RESOURCE_URL) as PublicationResourceFetchResult.Success
        assertArrayEquals(PNG, result.bytes)
        assertEquals(
            listOf(RESOURCE_URL, "$ORIGIN/images/cover.png"),
            transport.requests.map { it.url.toASCIIString() },
        )
    }

    @Test
    fun a_safe_public_cdn_redirect_is_anonymous_on_both_hops() = runBlocking {
        val transport = RecordingTransport { request ->
            if (request.url.host == "assets.example") response(request, 302, "location" to "https://new-cdn.example/image.png") else success(request)
        }
        val result = access(InMemoryGrantPersistence(), transport).fetch(PUBLICATION_ID, ORIGINAL_DIGEST, RESOURCE_URL)
        assertTrue(result is PublicationResourceFetchResult.Success)
        assertEquals(listOf("assets.example", "new-cdn.example"), transport.requests.map { it.url.host })
        assertTrue(transport.requests.all { it.referrer == null && it.headers.keys == setOf("Accept") })
    }

    @Test
    fun downgrade_credentials_and_nonstandard_port_redirects_are_rejected() = runBlocking {
        val locations = listOf(
            "http://assets.example/image.png",
            "https://assets.example:8443/image.png",
            "https://user@assets.example/image.png",
        )
        locations.forEach { location ->
            val transport = RecordingTransport { request -> response(request, 302, "location" to location) }
            val access = access(InMemoryGrantPersistence(), transport)

            assertRejected(access.fetch(PUBLICATION_ID, ORIGINAL_DIGEST, RESOURCE_URL), PublicationResourceRejection.REDIRECT_REJECTED)
            assertEquals(1, transport.requests.size)
        }
    }

    @Test
    fun redirects_are_bounded_before_an_excess_hop_is_requested() = runBlocking {
        val transport = RecordingTransport { request -> response(request, 302, "location" to "/again") }
        val access = access(InMemoryGrantPersistence(), transport)

        assertRejected(access.fetch(PUBLICATION_ID, ORIGINAL_DIGEST, RESOURCE_URL), PublicationResourceRejection.REDIRECT_LIMIT)
        assertEquals(6, transport.requests.size)
    }

    @Test
    fun oversized_and_invalid_image_results_do_not_enter_cache_or_consume_the_retry_budget() = runBlocking {
        val responses = AtomicInteger()
        val transport = RecordingTransport { request ->
            if (responses.getAndIncrement() == 0) {
                response(request, 200, "content-type" to "image/png", bytes = PNG + byteArrayOf(0))
            } else {
                success(request)
            }
        }
        val cache = InMemoryResourceCache()
        val access = access(
            InMemoryGrantPersistence(),
            transport,
            cache,
            PublicationResourceBudgets(PNG.size, PNG.size.toLong()),
        )

        assertRejected(access.fetch(PUBLICATION_ID, ORIGINAL_DIGEST, RESOURCE_URL), PublicationResourceRejection.RESOURCE_LIMIT)
        assertTrue(cache.entries().isEmpty())
        val retry = access.fetch(PUBLICATION_ID, ORIGINAL_DIGEST, RESOURCE_URL)
        assertTrue(retry is PublicationResourceFetchResult.Success)
        assertEquals(2, transport.requests.size)
    }

    @Test
    fun image_signature_and_pixel_geometry_are_checked_before_return_or_cache() = runBlocking {
        val transport = RecordingTransport { request ->
            val bytes = if (request.url.path.endsWith("dimensions.png")) createPng(width = 20_000) else byteArrayOf(1, 2, 3)
            response(request, 200, "content-type" to "image/png", bytes = bytes)
        }
        val cache = InMemoryResourceCache()
        val access = access(InMemoryGrantPersistence(), transport, cache)

        assertRejected(
            access.fetch(PUBLICATION_ID, ORIGINAL_DIGEST, "https://assets.example/bad.png"),
            PublicationResourceRejection.INVALID_IMAGE,
        )
        assertRejected(
            access.fetch(PUBLICATION_ID, ORIGINAL_DIGEST, "https://assets.example/dimensions.png"),
            PublicationResourceRejection.INVALID_IMAGE,
        )
        assertTrue(cache.entries().isEmpty())
    }

    @Test
    fun aggregate_publication_quota_reserves_inflight_bytes_and_releases_on_failure() = runBlocking {
        val transport = RecordingTransport { request -> success(request) }
        val access = access(
            InMemoryGrantPersistence(),
            transport,
            InMemoryResourceCache(),
            PublicationResourceBudgets(PNG.size, PNG.size.toLong() + PNG.size / 2),
        )

        assertTrue(access.fetch(PUBLICATION_ID, ORIGINAL_DIGEST, RESOURCE_URL) is PublicationResourceFetchResult.Success)
        val second = access.fetch(PUBLICATION_ID, ORIGINAL_DIGEST, "https://assets.example/second.png")
        assertRejected(second, PublicationResourceRejection.PUBLICATION_QUOTA)
        assertEquals(2, transport.requests.size)
    }

    @Test
    fun concurrent_fetches_cannot_overspend_a_publication_resource_budget() = runBlocking {
        val started = CompletableDeferred<HostHttpRequest>()
        val release = CompletableDeferred<HostHttpResponse>()
        val transport = RecordingTransport { request ->
            started.complete(request)
            withContext(NonCancellable) { release.await() }
        }
        val access = access(
            InMemoryGrantPersistence(),
            transport,
            InMemoryResourceCache(),
            PublicationResourceBudgets(PNG.size, PNG.size.toLong()),
        )

        val first = async { access.fetch(PUBLICATION_ID, ORIGINAL_DIGEST, RESOURCE_URL) }
        val firstRequest = started.await()
        val second = access.fetch(PUBLICATION_ID, ORIGINAL_DIGEST, "https://assets.example/second.png")
        assertRejected(second, PublicationResourceRejection.PUBLICATION_QUOTA)

        release.complete(success(firstRequest))
        assertTrue(first.await() is PublicationResourceFetchResult.Success)
        assertEquals(1, transport.requests.size)
    }

    @Test
    fun revocation_discards_a_late_network_result_and_prevents_cache_admission() = runBlocking {
        val started = CompletableDeferred<HostHttpRequest>()
        val release = CompletableDeferred<HostHttpResponse>()
        val transport = RecordingTransport { request ->
            started.complete(request)
            withContext(NonCancellable) { release.await() }
        }
        val cache = InMemoryResourceCache()
        val access = access(InMemoryGrantPersistence(), transport, cache)
        val pending = async { access.fetch(PUBLICATION_ID, ORIGINAL_DIGEST, RESOURCE_URL) }
        val request = started.await()

        assertTrue(access.revoke(PUBLICATION_ID))
        release.complete(success(request))

        assertRejected(pending.await(), PublicationResourceRejection.REVOKED)
        assertTrue(cache.entries().isEmpty())
        assertEquals(1, transport.requests.size)
    }

    @Test
    fun an_original_digest_change_invalidates_late_results_and_cache_admissions() = runBlocking {
        val started = CompletableDeferred<HostHttpRequest>()
        val release = CompletableDeferred<HostHttpResponse>()
        val requestCount = AtomicInteger()
        val transport = RecordingTransport { request ->
            if (requestCount.getAndIncrement() == 0) {
                started.complete(request)
                withContext(NonCancellable) { release.await() }
            } else {
                success(request)
            }
        }
        val cache = InMemoryResourceCache()
        val access = access(InMemoryGrantPersistence(), transport, cache)
        val pending = async { access.fetch(PUBLICATION_ID, ORIGINAL_DIGEST, RESOURCE_URL) }
        val oldRequest = started.await()

        access.bindOriginal(PUBLICATION_ID, OTHER_DIGEST)
        assertTrue(access.fetch(PUBLICATION_ID, OTHER_DIGEST, RESOURCE_URL) is PublicationResourceFetchResult.Success)
        release.complete(success(oldRequest))
        assertRejected(pending.await(), PublicationResourceRejection.REVOKED)
        assertEquals(1, cache.entries().size)

        assertTrue(access.fetch(PUBLICATION_ID, OTHER_DIGEST, RESOURCE_URL) is PublicationResourceFetchResult.Success)
        assertRejected(access.fetch(PUBLICATION_ID, ORIGINAL_DIGEST, RESOURCE_URL), PublicationResourceRejection.REVOKED)
        assertEquals(2, transport.requests.size)
    }

    @Test
    fun caller_cancellation_closes_work_releases_reservation_and_rejects_late_bytes() = runBlocking {
        val started = CompletableDeferred<HostHttpRequest>()
        val release = CompletableDeferred<HostHttpResponse>()
        val first = AtomicInteger()
        val transport = RecordingTransport { request ->
            if (first.getAndIncrement() == 0) {
                started.complete(request)
                withContext(NonCancellable) { release.await() }
            } else {
                success(request)
            }
        }
        val cache = InMemoryResourceCache()
        val access = access(
            InMemoryGrantPersistence(),
            transport,
            cache,
            PublicationResourceBudgets(PNG.size, PNG.size.toLong()),
        )
        val pending = async { access.fetch(PUBLICATION_ID, ORIGINAL_DIGEST, RESOURCE_URL) }
        val firstRequest = started.await()

        pending.cancel()
        release.complete(success(firstRequest))
        pending.cancelAndJoin()
        assertTrue(cache.entries().isEmpty())

        val retry = access.fetch(PUBLICATION_ID, ORIGINAL_DIGEST, RESOURCE_URL)
        assertTrue(retry is PublicationResourceFetchResult.Success)
        assertEquals(2, transport.requests.size)
    }

    @Test
    fun transport_failures_remain_truthful_and_release_the_publication_reservation() = runBlocking {
        val failures = listOf(
            UnknownHostException("unresolved origin") to PublicationResourceRejection.NETWORK_FAILURE,
            HostNetworkException(HostNetworkError.TRANSPORT) to PublicationResourceRejection.NETWORK_FAILURE,
            HostNetworkException(HostNetworkError.DISALLOWED_ORIGIN) to PublicationResourceRejection.NON_PUBLIC_ADDRESS,
            HostNetworkException(HostNetworkError.TIMEOUT) to PublicationResourceRejection.TIMEOUT,
            HostNetworkException(HostNetworkError.RESPONSE_LIMIT) to PublicationResourceRejection.RESOURCE_LIMIT,
        )
        failures.forEach { (failure, rejection) ->
            val attempts = AtomicInteger()
            val transport = RecordingTransport { request ->
                if (attempts.getAndIncrement() == 0) throw failure
                success(request)
            }
            val cache = InMemoryResourceCache()
            val access = access(
                InMemoryGrantPersistence(),
                transport,
                cache,
                PublicationResourceBudgets(PNG.size, PNG.size.toLong()),
            )

            assertRejected(access.fetch(PUBLICATION_ID, ORIGINAL_DIGEST, RESOURCE_URL), rejection)
            assertTrue(cache.entries().isEmpty())
            val retry = access.fetch(PUBLICATION_ID, ORIGINAL_DIGEST, RESOURCE_URL) as PublicationResourceFetchResult.Success
            assertArrayEquals(PNG, retry.bytes)
            assertEquals(2, transport.requests.size)
        }
    }

    @Test
    fun unsupported_active_response_types_never_enter_cache() = runBlocking {
        listOf("image/svg+xml", "text/html", "image/gif").forEach { mimeType ->
            val transport = RecordingTransport { request ->
                response(request, 200, "content-type" to mimeType)
            }
            val cache = InMemoryResourceCache()
            val access = access(InMemoryGrantPersistence(), transport, cache)

            assertRejected(access.fetch(PUBLICATION_ID, ORIGINAL_DIGEST, RESOURCE_URL), PublicationResourceRejection.CONTENT_TYPE)
            assertTrue(cache.entries().isEmpty())
        }
    }

    private fun access(
        bindings: PublicationBindingPersistence = InMemoryGrantPersistence(),
        transport: RecordingTransport = RecordingTransport { request -> success(request) },
        cache: InMemoryResourceCache = InMemoryResourceCache(),
        budgets: PublicationResourceBudgets = PublicationResourceBudgets(),
    ) = PublicationResourceAccess(bindings, transport, cache, budgets)

    private fun persistence(roots: StorageRoots): PrivatePublicationBindingPersistence =
        PrivatePublicationBindingPersistence(
            QuotaFileStore(
                roots = roots,
                root = StorageRoot.NO_BACKUP,
                namespace = "publication-resource-grants",
                quota = StorageQuota(8L * 1024 * 1024, 1),
            ),
        )


    private fun assertRejected(result: PublicationResourceFetchResult, status: PublicationResourceRejection) {
        assertEquals(PublicationResourceFetchResult.Rejected(status), result)
    }

    private class InMemoryGrantPersistence : PublicationBindingPersistence {
        private val values = linkedMapOf<String, StoredPublicationResourceBinding>()
        override fun load(): Map<String, StoredPublicationResourceBinding> = values.toMap()
        override fun replace(grants: Map<String, StoredPublicationResourceBinding>) {
            values.clear()
            values.putAll(grants)
        }
    }

    private class InMemoryResourceCache : PublicationResourceCache {
        private val values = linkedMapOf<String, CachedPublicationResource>()
        override fun read(relativePath: String): CachedPublicationResource? =
            values[relativePath]?.let { it.copy(bytes = it.bytes.copyOf()) }
        override fun write(relativePath: String, resource: CachedPublicationResource) {
            values[relativePath] = resource.copy(bytes = resource.bytes.copyOf())
        }
        override fun entries(): List<StoredFile> = values.map { (path, resource) -> StoredFile(path, resource.bytes.size.toLong()) }
        override fun delete(relativePath: String): Boolean = values.remove(relativePath) != null
    }

    private class RecordingTransport(
        private val answer: suspend (HostHttpRequest) -> HostHttpResponse,
    ) : PublicationPinnedTransport {
        val requests = mutableListOf<HostHttpRequest>()
        override suspend fun execute(request: HostHttpRequest): HostHttpResponse {
            requests += request
            return answer(request)
        }
    }

    private companion object {
        const val PUBLICATION_ID = "123e4567-e89b-12d3-a456-426614174000"
        const val ORIGINAL_DIGEST = "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef"
        const val OTHER_DIGEST = "abcdef0123456789abcdef0123456789abcdef0123456789abcdef0123456789"
        const val ORIGIN = "https://assets.example"
        const val RESOURCE_URL = "$ORIGIN/cover.png"
        val PNG: ByteArray = createPng()

        fun success(request: HostHttpRequest) = response(request, 200, "content-type" to "image/png")

        fun response(
            request: HostHttpRequest,
            status: Int = 200,
            vararg headers: Pair<String, String>,
            bytes: ByteArray = PNG,
        ) = HostHttpResponse(
            status = status,
            finalUrl = request.url,
            headers = HostResponseHeaders.of(*headers),
            bytes = bytes,
        )

        fun createPng(width: Int = 1, height: Int = 1): ByteArray {
            val image = ByteArrayOutputStream()
            image.write(byteArrayOf(0x89.toByte(), 0x50, 0x4e, 0x47, 0x0d, 0x0a, 0x1a, 0x0a))
            val header = ByteBuffer.allocate(13).order(ByteOrder.BIG_ENDIAN)
                .putInt(width)
                .putInt(height)
                .put(byteArrayOf(8, 6, 0, 0, 0))
                .array()
            writeChunk(image, "IHDR", header)
            val compressed = ByteArrayOutputStream().also { bytes ->
                DeflaterOutputStream(bytes).use { it.write(byteArrayOf(0, 1, 2, 3, 4)) }
            }.toByteArray()
            writeChunk(image, "IDAT", compressed)
            writeChunk(image, "IEND", byteArrayOf())
            return image.toByteArray()
        }

        fun writeChunk(output: ByteArrayOutputStream, name: String, data: ByteArray) {
            val type = name.toByteArray(Charsets.US_ASCII)
            DataOutputStream(output).writeInt(data.size)
            output.write(type)
            output.write(data)
            val crc = CRC32().apply { update(type); update(data) }.value
            DataOutputStream(output).writeInt(crc.toInt())
        }
    }
}
