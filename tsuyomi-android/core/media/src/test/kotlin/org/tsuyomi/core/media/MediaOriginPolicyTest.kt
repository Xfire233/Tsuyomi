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

    private fun assertFails(expected: MediaFailure, block: () -> Unit) {
        val failure = runCatching(block).exceptionOrNull() as MediaLoadException
        assertEquals(expected, failure.failure)
    }
}
