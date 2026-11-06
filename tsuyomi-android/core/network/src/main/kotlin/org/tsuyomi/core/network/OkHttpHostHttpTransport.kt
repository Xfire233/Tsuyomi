/*
 * SPDX-FileCopyrightText: 2026 Tsuyomi Contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package org.tsuyomi.core.network

/** The gateway owns redirects and cookies; the shared pinned engine owns physical HTTPS calls. */
class OkHttpHostHttpTransport internal constructor(
    private val pinned: PinnedHttpsHostTransport,
) : HostHttpTransport, HostNativeSingleHandoffTransport, HostPublicResourceTransport {
    constructor() : this(PinnedHttpsHostTransport())

    override suspend fun execute(request: HostHttpRequest): HostHttpResponse = pinned.execute(request)

    override suspend fun executeSingleHandoff(request: HostHttpRequest): HostHttpResponse = pinned.executeSingleHandoff(request)

    override suspend fun executePublicResource(request: HostHttpRequest): HostHttpResponse = pinned.executePublicResource(request)
}
