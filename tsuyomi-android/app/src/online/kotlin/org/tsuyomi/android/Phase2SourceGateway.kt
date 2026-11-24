/*
 * SPDX-FileCopyrightText: 2026 Tsuyomi Contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package org.tsuyomi.android

import android.content.Context
import org.tsuyomi.core.network.DirectActionTokenRegistry
import org.tsuyomi.core.network.HostNetworkGateway
import org.tsuyomi.core.network.OkHttpHostHttpTransport
import org.tsuyomi.core.webview.CapturedVerifiedPage
import org.tsuyomi.core.webview.VerifiedBrowserGetTransport
import org.tsuyomi.source.extensionmanager.VerifiedHxpPackage

/** Debuggable production-like build: every source request uses the real network transport. */
internal object Phase2SourceGateway {
    fun create(
        context: Context,
        packageInfo: VerifiedHxpPackage,
        directActionTokens: DirectActionTokenRegistry,
    ): HostNetworkGateway = SourceGatewayFactory.create(
        context = context,
        packageInfo = packageInfo,
        transport = OkHttpHostHttpTransport(),
        directActionTokens = directActionTokens,
    )

    fun createSession(
        context: Context,
        packageInfo: VerifiedHxpPackage,
        directActionTokens: DirectActionTokenRegistry,
    ): Pair<HostNetworkGateway, HostNetworkGateway?> {
        val origins = packageInfo.manifest.capabilities.webLogin.origins
            .ifEmpty { packageInfo.manifest.capabilities.cookies.origins }
        return SourceGatewayFactory.createSessionGateways(
            context = context,
            packageInfo = packageInfo,
            nativeTransport = OkHttpHostHttpTransport(),
            verifiedGetTransport = if (SourceGatewayFactory.automaticVerifiedGetAllowed(packageInfo)) VerifiedBrowserGetTransport(
                context = context,
                sourceId = packageInfo.manifest.sourceId.value,
                allowedOrigins = origins,
                idleBrowser = (context.applicationContext as TsuyomiApplication).verifiedBrowserIdleSlot,
            ) else null,
            directActionTokens = directActionTokens,
        )
    }

    fun createVerifiedPage(
        context: Context,
        packageInfo: VerifiedHxpPackage,
        snapshot: CapturedVerifiedPage,
        directActionTokens: DirectActionTokenRegistry,
    ): HostNetworkGateway = SourceGatewayFactory.createVerifiedPage(
        context = context,
        packageInfo = packageInfo,
        snapshot = snapshot,
        directActionTokens = directActionTokens,
    )
}
