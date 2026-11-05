/*
 * SPDX-FileCopyrightText: 2026 Tsuyomi Contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package org.tsuyomi.core.network

import java.net.InetAddress
import java.net.URI
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test
import org.tsuyomi.shared.sourcecontract.DecodeMode
import org.tsuyomi.shared.sourcecontract.NetworkMethod

class OkHttpHostHttpTransportTest {
    @Test
    fun preserves_each_repeated_response_header_from_the_client() = runBlocking {
        LoopbackHostTls(
            "HTTP/1.1 200 OK\r\n" +
                "Content-Type: text/html; charset=GB18030\r\n" +
                "Set-Cookie: session=one; Path=/foo; Expires=Wed, 21 Oct 2037 07:28:00 GMT\r\n" +
                "Set-Cookie: preference=light; Path=/foo\r\n" +
                "Content-Length: 2\r\nConnection: close\r\n\r\nok",
        ).use { tls ->
            val response = transport(tls).execute(request("/foo/document"))
            val cookies = mutableListOf<String>()
            response.headers.forEachValue("set-cookie", cookies::add)
            assertEquals("text/html; charset=GB18030", response.headers.first("content-type"))
            assertEquals(
                listOf(
                    "session=one; Path=/foo; Expires=Wed, 21 Oct 2037 07:28:00 GMT",
                    "preference=light; Path=/foo",
                ),
                cookies,
            )
            assertEquals(1, tls.httpRequests.get())
        }
    }

    @Test
    fun rejects_a_truncated_fixed_length_response_as_a_network_failure() {
        LoopbackHostTls(
            "HTTP/1.1 200 OK\r\nContent-Type: text/html; charset=UTF-8\r\n" +
                "Content-Length: 128\r\nConnection: close\r\n\r\n<html><body>partial",
        ).use { tls ->
            val error = assertThrows(HostNetworkException::class.java) {
                runBlocking { transport(tls).execute(request("/interrupted")) }
            }
            assertEquals(HostNetworkError.OFFLINE, error.error)
            assertEquals(1, tls.httpRequests.get())
        }
    }

    private fun transport(tls: LoopbackHostTls) = OkHttpHostHttpTransport(
        PinnedHttpsHostTransport(tls.client(), resolveAddresses = {
            listOf(InetAddress.getByAddress(byteArrayOf(8, 8, 8, 8)))
        }),
    )

    private fun request(path: String) = HostHttpRequest(
        url = URI("https://localhost$path"),
        method = NetworkMethod.GET,
        headers = emptyMap(),
        decode = DecodeMode.AUTO,
        body = null,
        referrer = null,
        timeoutMs = 5_000,
        maxResponseBytes = 1_024,
    )
}
