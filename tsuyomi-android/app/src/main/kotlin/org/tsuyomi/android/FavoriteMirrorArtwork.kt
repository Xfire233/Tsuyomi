// SPDX-FileCopyrightText: 2026 Tsuyomi Contributors
// SPDX-License-Identifier: Apache-2.0

package org.tsuyomi.android

import android.util.LruCache
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.navigation.NavBackStackEntry
import androidx.navigation.NavHostController
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.tsuyomi.core.media.api.CoverUiState
import org.tsuyomi.core.media.api.CoverFailureReason
import org.tsuyomi.core.ui.components.LocalTsuyomiPagerItemVisible
import org.tsuyomi.shared.model.BookIdentity
import org.tsuyomi.shared.sourcecontract.SourceBookSummary
import org.tsuyomi.source.extensionmanager.VerifiedHxpPackage

/** Visible row work only. The normal source presenter still owns media admission and byte loading. */
internal class FavoriteMirrorArtwork {
    private val lookup = Mutex()
    private val observations = LruCache<BookIdentity.Remote, Observation>(64)
    private data class Observation(val session: SourceFlowSession, val supplied: SourceBookSummary, val summary: SourceBookSummary?)

    @Composable
    fun coverState(
        flow: SourceFlowController,
        book: SourceBookSummary,
        packageInfo: VerifiedHxpPackage?,
        nav: NavHostController,
        origin: NavBackStackEntry,
        foreground: Boolean,
        resolveMissing: Boolean,
        mounted: () -> Boolean,
    ): CoverUiState {
        val session = packageInfo?.let(flow::sourceMediaSession)
        val visible = foreground && LocalTsuyomiPagerItemVisible.current
        var learned by remember(this, book, session) { mutableStateOf<SourceBookSummary?>(null) }
        val suppliedState = flow.coverState(book)
        val needsArtwork = book.coverUrl.isNullOrBlank() || suppliedState is CoverUiState.Failed && when (suppliedState.reason) {
            CoverFailureReason.INVALID_REFERENCE, CoverFailureReason.ORIGIN_NOT_GRANTED,
            CoverFailureReason.RESPONSE_REJECTED, CoverFailureReason.DECODE_FAILED -> true
            CoverFailureReason.NETWORK -> false
        }
        LaunchedEffect(this, book, session, visible, resolveMissing, needsArtwork) {
            if (!visible || !resolveMissing || session == null || packageInfo == null || !needsArtwork) return@LaunchedEffect
            val owner = flow.controlledBrowserOwner(packageInfo)
            fun current() = nav.currentBackStackEntry === origin && mounted() && owner()
            lookup.withLock {
                if (!current()) return@withLock
                val observation = observations.get(book.identity)?.takeIf { it.session === session && it.supplied == book }
                    ?: Observation(session, book, flow.favoriteCover(book, packageInfo, ::current))
                        .also { if (current()) observations.put(book.identity, it) }
                if (current()) learned = observation.summary
            }
        }
        val artwork = learned ?: book
        DisposableEffect(flow, artwork, visible) {
            if (visible) flow.setCoverVisible(artwork, true)
            onDispose { if (visible) flow.setCoverVisible(artwork, false) }
        }
        return flow.coverState(artwork)
    }
}
