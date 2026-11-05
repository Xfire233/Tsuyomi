/*
 * SPDX-FileCopyrightText: 2026 Tsuyomi Contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package org.tsuyomi.source.extensionmanager

import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Host-captured write identity, never a fabricated remote account ID.
 * The host admission owner validates independent ADD/REMOVE approval, the active signed package,
 * exact effective grant, native credential authority/revision and owner throughout execution.
 * Current-site evidence is a policy advertisement/review prerequisite, not runtime permission.
 */
class SourceFavoriteWriteLease(
    val sourceId: String,
    val bookId: String,
    val accountId: String?,
    val desiredPresent: Boolean,
    val packageSha256: String,
    val packageVersion: String,
    val effectiveGrantFingerprint: String,
    val credentialRevision: Long,
    val ownerGeneration: Long,
    private val credentialAuthorityId: String,
    val nativeCookieCustody: org.tsuyomi.core.network.ProtectedSourceCookieCustody? = null,
    val requestId: String = UUID.randomUUID().toString(),
) {
    internal val nonce = UUID.randomUUID().toString()
    private val tokenMinted = AtomicBoolean(false)
    init {
        listOfNotNull(sourceId, bookId, accountId, packageVersion, effectiveGrantFingerprint, credentialAuthorityId).forEach {
            SourceProjectionJsonCodec.text(it, 1024, bytes = true)
        }
        require(packageSha256.matches(Regex("[a-f0-9]{64}")))
        require(credentialRevision >= 0 && ownerGeneration >= 0 && requestId.matches(Regex("[A-Za-z0-9._:-]{1,128}")))
    }
    /** Native admission can compare authority without exposing its identifier to diagnostics/JS. */
    fun matchesCredentialAuthority(authorityId: String): Boolean = credentialAuthorityId == authorityId
    /**
     * Invoke ONLY for a direct user action backed by the host's durable operation recorder.
     * onAccept atomically fences this lease: true means durable acceptance committed; false proves
     * no acceptance. Exceptions leave acceptance uncertain. onSettle persists the captured-identity
     * result; null means pre-accept retirement. Settlement is non-cancellable AFTER releasing the lane.
     * Without that recorder the integration must neither mint a token nor enable write admission.
     */
    fun directActionToken(
        onAccept: suspend () -> Boolean,
        onSettle: suspend (SourceFavoriteWriteResult?) -> Unit,
    ): SourceFavoriteActionToken {
        check(tokenMinted.compareAndSet(false, true)) { "Captured favorite operation already has its one-use token" }
        return SourceFavoriteActionToken(this, onAccept, onSettle)
    }
    override fun toString(): String = "SourceFavoriteWriteLease(redacted)"
}

/** Native-only, bound to the entire immutable lease by identity. Never serialize/pass this to JS. */
class SourceFavoriteActionToken internal constructor(
    internal val lease: SourceFavoriteWriteLease,
    private val onAccept: suspend () -> Boolean,
    private val onSettle: suspend (SourceFavoriteWriteResult?) -> Unit,
) {
    private val state = AtomicInteger(0)
    internal fun claim() { if (!state.compareAndSet(0, 1)) throw SourceProjectionException(SourceFailureCodeV1.CANCELLED) }
    internal suspend fun accept(markAccepted: () -> Unit) {
        if (!state.compareAndSet(1, 2)) throw SourceProjectionException(SourceFailureCodeV1.CANCELLED)
        val recorded = try { onAccept() }
        catch (failure: Throwable) {
            // The callback may have committed before failing or being cancelled.
            markAccepted()
            throw failure
        }
        if (!recorded) throw SourceProjectionException(SourceFailureCodeV1.CANCELLED)
        markAccepted()
    }
    internal suspend fun settle(result: SourceFavoriteWriteResult?) {
        if (state.getAndSet(3) != 3) onSettle(result)
    }
    override fun toString(): String = "SourceFavoriteActionToken(redacted)"
}

enum class SourceFavoriteUnresolvedReason(val wireValue: String) {
    TRANSPORT_UNCERTAIN("transport-uncertain"), CANCELLED_AFTER_ACCEPT("cancelled-after-accept"),
    STATE_UNPROVED("state-unproved"), IDENTITY_CHANGED("identity-changed"),
    CONTRADICTORY_READBACK("contradictory-readback"), POLICY_RETIRED("policy-retired"),
}
/** Results retain the captured identity even when authority retires. Never publish a stale mirror. */
sealed class SourceFavoriteWriteResult(val lease: SourceFavoriteWriteLease) {
    val sourceId: String get() = lease.sourceId
    val requestId: String get() = lease.requestId
    val bookId: String get() = lease.bookId
    val accountId: String? get() = lease.accountId
    val desiredPresent: Boolean get() = lease.desiredPresent
    class Confirmed internal constructor(lease: SourceFavoriteWriteLease, val changed: Boolean,
        private val admission: suspend () -> Unit) : SourceFavoriteWriteResult(lease) {
        val observedPresent: Boolean get() = desiredPresent
        /** Native-only proof, rechecked inside the host's atomic confirmation/settlement gate. */
        suspend fun admit() = admission()
    }
    class Unresolved internal constructor(lease: SourceFavoriteWriteLease, val reason: SourceFavoriteUnresolvedReason) : SourceFavoriteWriteResult(lease)
    override fun toString(): String = "SourceFavoriteWriteResult(redacted)"
}
