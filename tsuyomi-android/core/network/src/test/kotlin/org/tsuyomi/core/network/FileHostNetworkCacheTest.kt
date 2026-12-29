/*
 * SPDX-FileCopyrightText: 2026 Tsuyomi Contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package org.tsuyomi.core.network

import java.nio.file.Files
import java.security.MessageDigest
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.tsuyomi.core.files.QuotaFileStore
import org.tsuyomi.core.files.StorageQuota
import org.tsuyomi.core.files.StorageRoot
import org.tsuyomi.core.files.StorageRoots
import org.tsuyomi.shared.sourcecontract.DecodeMode
import org.tsuyomi.shared.sourcecontract.HttpsOrigin
import org.tsuyomi.shared.sourcecontract.NetworkCacheMode
import org.tsuyomi.shared.sourcecontract.NetworkCacheState
import org.tsuyomi.shared.sourcecontract.NetworkMethod
import org.tsuyomi.shared.sourcecontract.SourceCookieMode
import org.tsuyomi.shared.sourcecontract.SourceNetworkRequest
import org.tsuyomi.shared.sourcecontract.SourceNetworkResponse

class FileHostNetworkCacheTest {
    @Test
    fun url_survives_recreation_and_version_change_but_not_partition_change() {
        val directory = Files.createTempDirectory("source-cache").toFile()
        try {
            val keyV1 = HostNetworkCacheKey("org.tsuyomi.wenku8", "1.0.0", "GET:https://www.wenku8.net/book/1.htm", DecodeMode.GB18030)
            val keyV2 = keyV1.copy(extensionVersion = "2.0.0")
            FileHostNetworkCache(files(directory)).forPartition("credential-a").put(keyV1, response())

            val reopened = FileHostNetworkCache(files(directory))
            val restored = reopened.forPartition("credential-a").get(keyV2)
            assertEquals("fixture response", restored?.text)
            assertEquals(NetworkCacheState.FRESH, restored?.cacheState)
            assertNull(reopened.forPartition("credential-b").get(keyV1))
        } finally {
            directory.deleteRecursively()
        }
    }

    @Test
    fun corrupt_entry_is_deleted_and_treated_as_a_miss() {
        val directory = Files.createTempDirectory("source-cache-corrupt").toFile()
        try {
            val files = files(directory)
            val key = HostNetworkCacheKey("org.tsuyomi.wenku8", "1.0.0", "detail:1", DecodeMode.GB18030)
            val cache = FileHostNetworkCache(files).forPartition()
            cache.put(key, response())
            files.write(files.entries().single().relativePath, byteArrayOf(0x01, 0x02))

            assertNull(cache.get(key))
            assertEquals(emptyList<Any>(), files.entries())
        } finally {
            directory.deleteRecursively()
        }
    }

    @Test
    fun file_store_quota_bounds_cache_entries() {
        val directory = Files.createTempDirectory("source-cache-quota").toFile()
        try {
            val files = files(directory, maxEntries = 2)
            val cache = FileHostNetworkCache(files).forPartition()
            repeat(3) { index ->
                cache.put(
                    HostNetworkCacheKey("org.tsuyomi.wenku8", "1.0.0", "chapter:$index", DecodeMode.GB18030),
                    response(),
                )
            }

            assertEquals(2, files.entries().size)
        } finally {
            directory.deleteRecursively()
        }
    }

    @Test
    fun recreated_gateway_reads_offline_cache_without_transport() = runBlocking {
        val directory = Files.createTempDirectory("source-cache-gateway").toFile()
        try {
            val files = files(directory)
            val grant = SourceNetworkGrant(
                sourceId = "org.tsuyomi.wenku8",
                extensionVersion = "1.0.0",
                origins = setOf(HttpsOrigin("https://www.wenku8.net")),
                cookieMode = SourceCookieMode.NONE,
                cookieOrigins = emptySet(),
                maxConcurrentRequests = 1,
                requestTimeoutMs = 1_000,
                maxResponseBytes = 1_024,
            )
            val request = SourceNetworkRequest(
                url = "https://www.wenku8.net/book/1.htm",
                decode = DecodeMode.GB18030,
                method = NetworkMethod.GET,
                semanticCacheKey = "detail:1",
            )
            HostNetworkGateway(
                HostHttpTransport {
                    HostHttpResponse(200, it.url, responseHeaders(), "fixture response".encodeToByteArray())
                },
                FileHostNetworkCache(files).forPartition(),
            ).request(grant, request)

            val offline = HostNetworkGateway(
                HostHttpTransport { error("Transport must not run for offline cache reads") },
                FileHostNetworkCache(files(directory)).forPartition(),
            ).request(grant, request.copy(cache = NetworkCacheMode.OFFLINE_ONLY))

            assertEquals("fixture response", offline.text)
            assertEquals(NetworkCacheState.STALE_OFFLINE, offline.cacheState)
        } finally {
            directory.deleteRecursively()
        }
    }

    @Test
    fun one_legacy_index_migrates_url_entries_only_for_the_matching_partition() {
        val directory = Files.createTempDirectory("source-cache-legacy").toFile()
        try {
            val files = files(directory)
            val keyV1 = HostNetworkCacheKey("org.tsuyomi.wenku8", "1.0.0", "GET:https://www.wenku8.net/", DecodeMode.GB18030)
            val keyV2 = keyV1.copy(extensionVersion = "2.0.0")
            val cache = FileHostNetworkCache(files)
            val canonicalA = historicalPath(keyV1, "credential-a", versioned = false)
            val legacyA = historicalPath(keyV1, "credential-a", versioned = true)
            val legacyB = historicalPath(keyV1, "credential-b", versioned = true)
            cache.forPartition("credential-a").put(keyV1, response().copy(text = "account A"))
            cache.forPartition("credential-b").put(keyV1, response().copy(text = "account B"))
            assertTrue(files.relocate(canonicalA, legacyA))
            assertTrue(files.relocate(historicalPath(keyV1, "credential-b", versioned = false), legacyB))

            val reopened = FileHostNetworkCache(files(directory))
            assertNull(reopened.forPartition().get(keyV2)) // Warm the shared index in a third partition.
            assertEquals("account A", reopened.forPartition("credential-a").get(keyV2)?.text)
            assertNull(files.inspect(legacyA) { it.readInt() })
            assertTrue(files.entries().any { it.relativePath == legacyB })
            assertEquals("account B", reopened.forPartition("credential-b").get(keyV2)?.text)
            assertEquals("account A", FileHostNetworkCache(files(directory)).forPartition("credential-a").get(keyV2)?.text)
        } finally {
            directory.deleteRecursively()
        }
    }

    @Test
    fun alias_migration_requires_a_versioned_path_and_matching_header() {
        val directory = Files.createTempDirectory("source-cache-alias-migration").toFile()
        try {
            val files = files(directory)
            val keyV1 = HostNetworkCacheKey("org.tsuyomi.wenku8", "1.0.0", "home:root", DecodeMode.GB18030)
            val keyV2 = keyV1.copy(extensionVersion = "2.0.0")
            val partition = "credential-a"
            val cache = FileHostNetworkCache(files).forPartition(partition)
            cache.put(keyV1, response())
            val currentV1 = files.entries().single().relativePath
            val legacyV1 = historicalPath(keyV1, partition, versioned = true)
            assertTrue(files.relocate(currentV1, legacyV1))
            cache.put(keyV2, response().copy(text = "unproven body claiming version 2"))
            val currentV2 = files.entries().single { it.relativePath != legacyV1 }.relativePath
            val mixed = historicalPath(keyV2, partition, versioned = false)
            assertTrue(files.relocate(currentV2, mixed))
            val legacyV2 = historicalPath(keyV2, partition, versioned = true)
            files.write(legacyV2, requireNotNull(files.read(legacyV1)))

            val reopened = FileHostNetworkCache(files(directory))
            assertNull(reopened.forPartition(partition).get(keyV2))
            assertNull(reopened.forPartition("credential-b").get(keyV1))
            assertEquals("fixture response", reopened.forPartition(partition).get(keyV1)?.text)
            assertEquals(setOf(currentV1, mixed, legacyV2), files.entries().map { it.relativePath }.toSet())
            assertEquals("fixture response", FileHostNetworkCache(files(directory)).forPartition(partition).get(keyV1)?.text)

            // An old duplicate cannot resurrect the rejected body after explicit invalidation.
            files.write(legacyV1, requireNotNull(files.read(currentV1)))
            reopened.forPartition(partition).remove(keyV1)
            assertNull(FileHostNetworkCache(files(directory)).forPartition(partition).get(keyV1))
        } finally {
            directory.deleteRecursively()
        }
    }

    @Test
    fun blocked_alias_relocation_keeps_the_verified_old_record_for_retry() {
        val directory = Files.createTempDirectory("source-cache-alias-blocked").toFile()
        try {
            val files = files(directory)
            val key = HostNetworkCacheKey("org.tsuyomi.wenku8", "1.0.0", "home:root", DecodeMode.GB18030)
            val old = historicalPath(key, "anonymous", versioned = true)
            val cache = FileHostNetworkCache(files).forPartition()
            cache.put(key, response())
            val current = files.entries().single().relativePath
            assertTrue(files.relocate(current, old))
            val blocker = files.directory().resolve(current)
            assertTrue(blocker.mkdir())

            val reopened = FileHostNetworkCache(files(directory)).forPartition()
            assertEquals("fixture response", reopened.get(key)?.text)
            assertTrue(files.entries().any { it.relativePath == old })
            assertTrue(blocker.delete())
            assertEquals("fixture response", reopened.get(key)?.text)
            assertEquals(current, files.entries().single().relativePath)
        } finally {
            directory.deleteRecursively()
        }
    }

    @Test
    fun network_only_last_good_alias_is_offline_readable_only_in_the_producing_version() = runBlocking {
        val directory = Files.createTempDirectory("source-cache-last-good").toFile()
        try {
            val files = files(directory)
            val grant = SourceNetworkGrant(
                sourceId = "org.tsuyomi.wenku8",
                extensionVersion = "0.2.27",
                origins = setOf(HttpsOrigin("https://www.wenku8.net")),
                cookieMode = SourceCookieMode.NONE,
                cookieOrigins = emptySet(),
                maxConcurrentRequests = 1,
                requestTimeoutMs = 1_000,
                maxResponseBytes = 1_024,
            )
            val live = SourceNetworkRequest(
                url = "https://www.wenku8.net/index.php",
                decode = DecodeMode.GB18030,
                method = NetworkMethod.GET,
                cache = NetworkCacheMode.NETWORK_ONLY,
                semanticCacheKey = "home:root",
            )
            val gateway = HostNetworkGateway(
                HostHttpTransport {
                    HostHttpResponse(200, it.url, responseHeaders(), "fixture response".encodeToByteArray())
                },
                FileHostNetworkCache(files).forPartition(),
            )
            gateway.beginRefresh(grant, live).use { refresh ->
                gateway.rememberLastGood(grant, live, gateway.request(grant, live), refresh)
            }

            val reopened = HostNetworkGateway(
                HostHttpTransport { error("Transport must not run for last-good offline reads") },
                FileHostNetworkCache(files(directory)).forPartition(),
            )
            val offline = live.copy(cache = NetworkCacheMode.OFFLINE_ONLY)
            val restored = reopened.request(grant, offline)
            assertEquals("fixture response", restored.text)
            assertEquals(NetworkCacheState.STALE_OFFLINE, restored.cacheState)
            val miss = runCatching { reopened.request(grant.copy(extensionVersion = "0.2.29"), offline) }.exceptionOrNull()
            assertTrue(miss is HostNetworkException && miss.error == HostNetworkError.OFFLINE_MISS)
        } finally {
            directory.deleteRecursively()
        }
    }

    @Test
    fun network_only_challenge_is_not_last_good_until_admitted() = runBlocking {
        val directory = Files.createTempDirectory("source-cache-unadmitted").toFile()
        try {
            val files = files(directory)
            val grant = SourceNetworkGrant(
                sourceId = "org.tsuyomi.wenku8",
                extensionVersion = "0.2.29",
                origins = setOf(HttpsOrigin("https://www.wenku8.net")),
                cookieMode = SourceCookieMode.NONE,
                cookieOrigins = emptySet(),
                maxConcurrentRequests = 1,
                requestTimeoutMs = 1_000,
                maxResponseBytes = 8_192,
            )
            val live = SourceNetworkRequest(
                url = "https://www.wenku8.net/modules/article/toplist.php?sort=allvisit&page=1",
                decode = DecodeMode.GB18030,
                method = NetworkMethod.GET,
                cache = NetworkCacheMode.NETWORK_ONLY,
                semanticCacheKey = "home:ranking",
            )
            val cache = FileHostNetworkCache(files).forPartition()
            val gateway = HostNetworkGateway(
                HostHttpTransport {
                    HostHttpResponse(200, it.url, responseHeaders(), "<title>Just a moment...</title>".encodeToByteArray())
                },
                cache,
            )
            gateway.beginRefresh(grant, live).use { refresh ->
                val challenge = gateway.request(grant, live)
                val unadmitted = runCatching {
                    HostNetworkGateway(
                        HostHttpTransport { error("unadmitted challenge must not be last-good") },
                        FileHostNetworkCache(files).forPartition(),
                    ).request(grant, live.copy(cache = NetworkCacheMode.OFFLINE_ONLY))
                }.exceptionOrNull()
                assertTrue(unadmitted is HostNetworkException && unadmitted.error == HostNetworkError.OFFLINE_MISS)

                gateway.rememberLastGood(grant, live, challenge, refresh)
                gateway.forgetLastGood(grant, live, challenge)
            }
            val forgotten = runCatching {
                HostNetworkGateway(
                    HostHttpTransport { error("forgotten ranking challenge must not be last-good") },
                    FileHostNetworkCache(files).forPartition(),
                ).request(grant, live.copy(cache = NetworkCacheMode.OFFLINE_ONLY))
            }.exceptionOrNull()
            assertTrue(forgotten is HostNetworkException && forgotten.error == HostNetworkError.OFFLINE_MISS)
        } finally {
            directory.deleteRecursively()
        }
    }

    @Test
    fun queued_default_request_rechecks_the_same_key_and_partition_after_lane_wait() = runBlocking {
        val directory = Files.createTempDirectory("source-cache-lane").toFile()
        try {
            withTimeout(5_000) {
                val backing = FileHostNetworkCache(files(directory))
                val source = grant.copy(sourceId = "fixture.cache.lane")
                val request = request(cache = NetworkCacheMode.DEFAULT, semanticCacheKey = "detail:1")
                val release = CompletableDeferred<Unit>()
                val started = CompletableDeferred<Unit>()
                val first = HostNetworkGateway(HostHttpTransport { wire ->
                    started.complete(Unit)
                    release.await()
                    HostHttpResponse(200, wire.url, responseHeaders(), "account A".encodeToByteArray())
                }, backing.forPartition("credential-a"))
                val samePartition = HostNetworkGateway(HostHttpTransport {
                    error("A queued same-key request must reuse the first response")
                }, backing.forPartition("credential-a"))
                val otherPartition = HostNetworkGateway(HostHttpTransport { wire ->
                    HostHttpResponse(200, wire.url, responseHeaders(), "account B".encodeToByteArray())
                }, backing.forPartition("credential-b"))

                val sent = async(start = CoroutineStart.UNDISPATCHED) { first.request(source, request) }
                started.await()
                val queued = async(start = CoroutineStart.UNDISPATCHED) { samePartition.request(source, request) }
                val isolated = async(start = CoroutineStart.UNDISPATCHED) { otherPartition.request(source, request) }
                assertFalse(queued.isCompleted)
                assertFalse(isolated.isCompleted)
                release.complete(Unit)

                assertEquals(NetworkCacheState.MISS, sent.await().cacheState)
                val reused = queued.await()
                assertEquals(NetworkCacheState.FRESH, reused.cacheState)
                assertEquals("account A", reused.text)
                val isolatedResult = isolated.await()
                assertEquals(NetworkCacheState.MISS, isolatedResult.cacheState)
                assertEquals("account B", isolatedResult.text)
            }
        } finally {
            directory.deleteRecursively()
        }
    }

    @Test fun freshPublicationOrdersOverlappingVersionsButNotOtherPartitions() = runBlocking {
        val directory = Files.createTempDirectory("source-cache-refresh").toFile()
        try {
            val backing = FileHostNetworkCache(files(directory))
            fun gateway(partition: String, body: String) = HostNetworkGateway(HostHttpTransport {
                HostHttpResponse(200, it.url, responseHeaders(), body.encodeToByteArray())
            }, backing.forPartition(partition))
            val older = gateway("account-a", "older")
            val newer = gateway("account-a", "newer")
            val other = gateway("account-b", "other")
            val live = request(cache = NetworkCacheMode.NETWORK_ONLY, semanticCacheKey = null)
            val offline = live.copy(cache = NetworkCacheMode.OFFLINE_ONLY)
            val updated = grant.copy(extensionVersion = "2.0.1")
            other.beginRefresh(grant, live).use { isolated ->
                val separate = other.request(grant, live)
                older.beginRefresh(grant, live).use { first ->
                    val delayed = older.request(grant, live)
                    newer.beginRefresh(updated, live).use { second ->
                        newer.rememberLastGood(updated, live, newer.request(updated, live), second)
                    }
                    older.rememberLastGood(grant, live, delayed, first)
                }
                other.rememberLastGood(grant, live, separate, isolated)
            }
            assertEquals("newer", older.request(grant, offline).text)
            assertEquals("other", other.request(grant, offline).text)
        } finally {
            directory.deleteRecursively()
        }
    }

    @Test fun rejectionMatchesStoredBodyAcrossPartitionsVersionsAndLegacyCopies() {
        val directory = Files.createTempDirectory("source-cache-rejection").toFile()
        try {
            val files = files(directory)
            val key = HostNetworkCacheKey(grant.sourceId, "1.0.0", "GET:https://www.wenku8.net/", DecodeMode.GB18030)
            val upgraded = key.copy(extensionVersion = "2.0.0")
            val backing = FileHostNetworkCache(files)
            val owner = backing.forPartition("owner")
            val other = backing.forPartition("other")
            val rejected = response()
            val newer = rejected.copy(text = "different body, same diagnostic id")
            owner.put(key, rejected)
            other.put(key, rejected)
            val canonical = historicalPath(key, "owner", versioned = false)
            assertTrue(files.relocate(canonical, historicalPath(key, "owner", versioned = true)))
            owner.put(upgraded, rejected)
            val replay = requireNotNull(owner.get(upgraded)).copy(cacheState = NetworkCacheState.STALE_OFFLINE)
            backing.forPartition("owner").put(upgraded, newer)
            owner.removeIfSame(key, replay)
            owner.putIfAbsent(key, rejected)
            assertEquals(newer.text, owner.get(key)?.text)
            owner.removeIfSame(upgraded, newer)
            assertNull(FileHostNetworkCache(files).forPartition("owner").get(key))
            assertEquals(rejected.text, other.get(key)?.text)
            for (cache in listOf(owner, InMemoryHostNetworkCache())) {
                cache.put(key, newer)
                cache.removeIfSame(upgraded, rejected)
                assertEquals(newer.text, cache.get(key)?.text)
                cache.removeIfSame(key, newer.copy(diagnosticId = "different-id"))
                assertEquals(newer.text, cache.get(key)?.text)
                cache.removeIfSame(upgraded, newer.copy(cacheState = NetworkCacheState.FRESH))
                assertNull(cache.get(key))
            }
        } finally {
            directory.deleteRecursively()
        }
    }

    private fun files(directory: java.io.File, maxEntries: Int = 16) = QuotaFileStore(
        roots = StorageRoots(directory.resolve("no-backup"), directory.resolve("cache")),
        root = StorageRoot.CACHE,
        namespace = "network",
        quota = StorageQuota(1024 * 1024, maxEntries),
    )

    private fun response() = SourceNetworkResponse(
        status = 200,
        finalUrl = "https://www.wenku8.net/modules/article/search.php",
        headers = mapOf("content-type" to "text/html; charset=gb18030"),
        text = "fixture response",
        bytes = null,
        decodeUsed = DecodeMode.GB18030,
        cacheState = NetworkCacheState.VALIDATED,
        diagnosticId = "fixture-cache-id",
    )

    private fun historicalPath(key: HostNetworkCacheKey, partition: String, versioned: Boolean): String {
        val version = if (versioned) "${key.extensionVersion}\u0000" else ""
        val digest = MessageDigest.getInstance("SHA-256").digest(
            "${key.sourceId}\u0000$version$partition\u0000${key.identity}\u0000${key.decode.name}".encodeToByteArray(),
        )
        return "responses/${digest.toHexString()}.bin"
    }
}
