/*
 * SPDX-FileCopyrightText: 2026 Tsuyomi Contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package org.tsuyomi.android

import org.tsuyomi.source.extensionmanager.VerifiedHxpPackage

internal val VerifiedHxpPackage.hasSourceHome: Boolean
    get() = "source-home:read" in effectiveCapabilities
internal val VerifiedHxpPackage.hasWebsiteFavorites: Boolean
    get() = if (sourcePolicy != null) "remote-library:read:flat" in effectiveCapabilities
        else "remote-library:read" in effectiveCapabilities
internal val VerifiedHxpPackage.hasSourceHomeLayouts: Boolean
    get() = hasSourceHome && sourcePolicy?.home != null && sourcePolicy?.forum != null &&
        "source-forum:read" in effectiveCapabilities
