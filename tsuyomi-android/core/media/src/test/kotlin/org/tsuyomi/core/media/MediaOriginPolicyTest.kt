/*
 * SPDX-FileCopyrightText: 2026 Tsuyomi Contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package org.tsuyomi.core.media.internal

import org.junit.Assert.assertEquals
import org.junit.Test
import org.tsuyomi.shared.sourcecontract.HttpsOrigin
import org.tsuyomi.shared.sourcecontract.MediaPurpose

class MediaOriginPolicyTest {
    private val policy = MediaOriginPolicy(
        setOf(HttpsOrigin("https://www.wenku8.net"), HttpsOrigin("https://pic.wenku8.com")),
    )

    @Test
    fun acceptsOnlyExactGrantedHttpsOrigins() {
        assertEquals(
            "https://pic.wenku8.com/files/article/image/12/1234/1234s.jpg",
            policy.requireAllowed("https://pic.wenku8.com/files/article/image/12/1234/1234s.jpg"),
        )
        assertFails(MediaFailure.ORIGIN_NOT_GRANTED) {
            policy.requireAllowed("https://evil.example/files/article/image/12/1234/1234s.jpg")
        }
        assertFails(MediaFailure.INVALID_URL) {
            policy.requireAllowed("http://pic.wenku8.com/files/article/image/12/1234/1234s.jpg")
        }
        assertFails(MediaFailure.ORIGIN_NOT_GRANTED) {
            policy.requireAllowed("https://pic.wenku8.com.evil.example/cover.jpg")
        }
    }

    @Test
    fun public_images_do_not_require_manifest_cdn_origins_but_keep_url_safety() {
        val url = "https://new-cdn.example/image.png"
        assertEquals(url, policy.requireAllowed(url, MediaPurpose.PUBLIC))
        assertFails(MediaFailure.ORIGIN_NOT_GRANTED) { policy.requireAllowed(url, MediaPurpose.SOURCE_AUTHENTICATED) }
        for (invalid in listOf("http://new-cdn.example/image.png", "https://user@new-cdn.example/image.png", "$url#secret")) {
            assertFails(MediaFailure.INVALID_URL) { policy.requireAllowed(invalid, MediaPurpose.PUBLIC) }
        }
    }

    @Test
    fun coverMemoryBudgetScalesWithHeapClassWithinBounds() {
        val mib = 1024 * 1024
        assertEquals(32 * mib, computeCoverMemoryBudgetBytes(0))
        assertEquals(32 * mib, computeCoverMemoryBudgetBytes(128))
        assertEquals(32 * mib, computeCoverMemoryBudgetBytes(160))
        assertEquals((192L * mib * 18L / 100L).toInt(), computeCoverMemoryBudgetBytes(192))
        assertEquals((256L * mib * 18L / 100L).toInt(), computeCoverMemoryBudgetBytes(256))
        assertEquals((384L * mib * 18L / 100L).toInt(), computeCoverMemoryBudgetBytes(384))
        assertEquals((512L * mib * 18L / 100L).toInt(), computeCoverMemoryBudgetBytes(512))
        assertEquals(96 * mib, computeCoverMemoryBudgetBytes(1024))
    }

    private fun assertFails(expected: MediaFailure, block: () -> Unit) {
        val failure = runCatching(block).exceptionOrNull() as MediaLoadException
        assertEquals(expected, failure.failure)
    }
}
