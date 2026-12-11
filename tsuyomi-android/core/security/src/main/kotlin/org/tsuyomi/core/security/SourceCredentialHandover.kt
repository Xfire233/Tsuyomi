/*
 * SPDX-FileCopyrightText: 2026 Tsuyomi Contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package org.tsuyomi.core.security

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.IOException
import java.util.Collections
import org.tsuyomi.shared.sourcecontract.HttpsOrigin
import org.tsuyomi.shared.sourcecontract.SourceId

enum class SourceCredentialHandoverKind { READY, HANDOVER_PENDING, AWAITING_UID, REVERIFICATION_REQUIRED, PROMOTING }

enum class SourceCredentialTransferStep { ROOM, NORMALIZED, COVERS, CREDENTIALS }

/** Only the installer may admit this generation after resolving its own activation journal. */
data class SourceCredentialTransferIntent internal constructor(
    val installationId: String,
    val oldBinding: SourceCredentialHandoverBinding,
    val newBinding: SourceCredentialHandoverBinding,
    val oldOwner: String,
    val newOwner: String,
    val privatePartition: String,
    val step: SourceCredentialTransferStep,
    val generation: String,
    val fromLegacySession: Boolean,
)

/** Exact signed-package authorization that may stage or verify a credential generation. */
data class SourceCredentialHandoverBinding(
    val sourceId: String,
    val publisherSha256: String,
    val packageSha256: String,
    val authorization: String,
    val origins: Set<String>,
) {
    init {
        SourceId(sourceId)
        require(listOf(publisherSha256, packageSha256, authorization).all(::validHandoverText))
        require(origins.size <= 128 && origins.all { it.length <= 512 && HttpsOrigin(it).canonical == it })
    }

    internal fun frozen() = copy(origins = Collections.unmodifiableSet(origins.toSortedSet()))
}

/** Generation is an opaque, non-reusable fence, not a durable account identifier. */
data class SourceCredentialHandoverState internal constructor(
    val kind: SourceCredentialHandoverKind,
    val generation: String,
    val binding: SourceCredentialHandoverBinding?,
    val privatePartition: String?,
    val stableUid: String?,
)

/** Null revision is explicit absence, not permission to open an older origin record. */
internal data class HandoverTarget(
    val generation: String,
    val requiresStableUid: Boolean,
    val revisions: Map<String, String?>,
)

internal data class SignerTransferPlan(
    val installationId: String,
    val newBinding: SourceCredentialHandoverBinding,
    val oldOwner: String,
    val newOwner: String,
    val step: SourceCredentialTransferStep,
    val fromLegacySession: Boolean,
) {
    fun intent(oldBinding: SourceCredentialHandoverBinding, privatePartition: String, generation: String) =
        SourceCredentialTransferIntent(installationId, oldBinding, newBinding, oldOwner, newOwner, privatePartition, step, generation, fromLegacySession)
}

internal data class HandoverJournal(
    val binding: SourceCredentialHandoverBinding,
    val privatePartition: String,
    val kind: SourceCredentialHandoverKind,
    val generation: String,
    val stableUid: String? = null,
    val target: HandoverTarget? = null,
    val transfer: SignerTransferPlan? = null,
) {
    val state = SourceCredentialHandoverState(
        kind, generation, transfer?.newBinding ?: binding,
        privatePartition.takeIf { kind == SourceCredentialHandoverKind.READY || kind == SourceCredentialHandoverKind.AWAITING_UID },
        stableUid.takeIf { kind == SourceCredentialHandoverKind.READY },
    )

    fun activate(): HandoverJournal {
        val next = requireNotNull(target)
        return copy(
            kind = if (next.requiresStableUid) SourceCredentialHandoverKind.AWAITING_UID else SourceCredentialHandoverKind.READY,
            generation = next.generation,
        )
    }
}

internal fun validHandoverText(value: String): Boolean = value.isNotBlank() && value.length <= 4096 &&
    value.none(Char::isISOControl) && runCatching { value.encodeToByteArray(throwOnInvalidSequence = true) }.isSuccess

/** A separate AEAD domain; neither legacy credential nor owner envelopes are changed. */
internal class HandoverEnvelope(private val aead: AeadPort) {
    fun encode(journal: HandoverJournal): ByteArray {
        val version = if (journal.transfer == null) VERSION else OWNER_MOVE_VERSION
        val plaintext = ByteArrayOutputStream().use { bytes ->
            DataOutputStream(bytes).use { out ->
                val origins = out.writeBinding(journal.binding)
                out.writeUTF(journal.privatePartition)
                out.writeUTF(journal.kind.name)
                out.writeUTF(journal.generation)
                out.writeUTF(journal.stableUid.orEmpty())
                out.writeBoolean(journal.target != null)
                journal.target?.let { target ->
                    out.writeUTF(target.generation)
                    out.writeBoolean(target.requiresStableUid)
                    require(target.revisions.keys == journal.binding.origins)
                    origins.forEach { out.writeUTF(target.revisions[it].orEmpty()) }
                }
                journal.transfer?.let { transfer ->
                    out.writeUTF(transfer.installationId)
                    out.writeBinding(transfer.newBinding)
                    out.writeUTF(transfer.oldOwner)
                    out.writeUTF(transfer.newOwner)
                    out.writeUTF(transfer.step.name)
                    out.writeBoolean(transfer.fromLegacySession)
                }
            }
            bytes.toByteArray()
        }
        val encrypted = try { aead.encrypt(plaintext, aad(journal.binding.sourceId, version)) } finally { plaintext.fill(0) }
        if (encrypted.iv.size != GCM_IV_BYTES || encrypted.ciphertext.size !in 16..(MAX_BYTES - HEADER_BYTES)) {
            throw CredentialStorageException(CredentialStorageError.UNAVAILABLE)
        }
        return ByteArrayOutputStream(HEADER_BYTES + encrypted.ciphertext.size).use { bytes ->
            DataOutputStream(bytes).use { out ->
                out.writeInt(MAGIC)
                out.writeShort(version)
                out.write(encrypted.iv)
                out.write(encrypted.ciphertext)
            }
            bytes.toByteArray()
        }
    }

    fun decode(sourceId: String, encoded: ByteArray): HandoverJournal = try {
        require(encoded.size in (HEADER_BYTES + 16)..MAX_BYTES)
        val (version, encrypted) = DataInputStream(ByteArrayInputStream(encoded)).use { input ->
            require(input.readInt() == MAGIC)
            val version = input.readUnsignedShort().also { require(it in VERSION..OWNER_MOVE_VERSION) }
            val iv = ByteArray(GCM_IV_BYTES).also(input::readFully)
            version to AeadCiphertext(iv, ByteArray(encoded.size - HEADER_BYTES).also(input::readFully))
        }
        val plaintext = aead.decrypt(encrypted, aad(sourceId, version))
        try {
            DataInputStream(ByteArrayInputStream(plaintext)).use { input ->
                val binding = input.readBinding(sourceId)
                val partition = input.readUTF().also { require(validHandoverText(it)) }
                val kind = SourceCredentialHandoverKind.valueOf(input.readUTF())
                val generation = input.readUTF().also { require(GENERATION.matches(it)) }
                val uid = input.readUTF().takeIf(String::isNotEmpty)?.also { require(validHandoverText(it)) }
                val target = if (input.readBoolean()) {
                    val next = input.readUTF().also { require(GENERATION.matches(it)) }
                    val requiresUid = input.readBoolean()
                    val revisions = binding.origins.associateWith {
                        input.readUTF().takeIf(String::isNotEmpty)?.also { require(DIGEST.matches(it)) }
                    }
                    HandoverTarget(next, requiresUid, revisions)
                } else null
                val transfer = if (version >= TRANSFER_VERSION) {
                    require(kind == SourceCredentialHandoverKind.PROMOTING)
                    val installationId = input.readUTF().also { require(validHandoverText(it)) }
                    val newBinding = input.readBinding(sourceId).also {
                        if (version == OWNER_MOVE_VERSION && it == binding) require(uid != null && installationId == binding.packageSha256)
                        else require(it.publisherSha256 != binding.publisherSha256 && it.packageSha256 != binding.packageSha256)
                    }
                    val oldOwner = input.readUTF().also { require(DIGEST.matches(it)) }
                    val newOwner = input.readUTF().also { require(DIGEST.matches(it) && it != oldOwner) }
                    val step = SourceCredentialTransferStep.valueOf(input.readUTF())
                    SignerTransferPlan(installationId, newBinding, oldOwner, newOwner, step, version == OWNER_MOVE_VERSION && input.readBoolean())
                } else null
                require(input.read() == -1)
                when (kind) {
                    SourceCredentialHandoverKind.HANDOVER_PENDING -> require(target?.generation != generation)
                    SourceCredentialHandoverKind.AWAITING_UID -> require(target?.requiresStableUid == true && target.generation == generation)
                    SourceCredentialHandoverKind.READY -> require(target != null && target.generation == generation && !target.requiresStableUid)
                    SourceCredentialHandoverKind.REVERIFICATION_REQUIRED -> require(target == null)
                    SourceCredentialHandoverKind.PROMOTING -> require(transfer != null && target != null &&
                        target.generation == generation && !target.requiresStableUid)
                }
                require(uid == null || kind == SourceCredentialHandoverKind.READY ||
                    kind == SourceCredentialHandoverKind.HANDOVER_PENDING || kind == SourceCredentialHandoverKind.PROMOTING)
                HandoverJournal(binding, partition, kind, generation, uid, target, transfer)
            }
        } finally { plaintext.fill(0) }
    } catch (_: IOException) {
        throw CredentialStorageException(CredentialStorageError.CORRUPT_OR_UNAUTHENTICATED)
    } catch (_: IllegalArgumentException) {
        throw CredentialStorageException(CredentialStorageError.CORRUPT_OR_UNAUTHENTICATED)
    }

    private fun DataOutputStream.writeBinding(binding: SourceCredentialHandoverBinding): List<String> {
        writeUTF(binding.sourceId)
        writeUTF(binding.publisherSha256)
        writeUTF(binding.packageSha256)
        writeUTF(binding.authorization)
        val origins = binding.origins.sorted()
        writeInt(origins.size)
        origins.forEach(::writeUTF)
        return origins
    }

    private fun DataInputStream.readBinding(sourceId: String): SourceCredentialHandoverBinding {
        require(readUTF() == sourceId)
        val publisher = readUTF()
        val pkg = readUTF()
        val authorization = readUTF()
        val count = readInt()
        require(count in 0..128)
        val origins = List(count) { readUTF() }
        require(origins == origins.distinct().sorted())
        return SourceCredentialHandoverBinding(sourceId, publisher, pkg, authorization, origins.toSet()).frozen()
    }

    private fun aad(sourceId: String, version: Int): ByteArray = "tsuyomi-source-handover-v$version\u0000$sourceId".encodeToByteArray()

    companion object {
        const val MAX_BYTES = 1024 * 1024
        private const val MAGIC = 0x5453484f // TSHO
        private const val VERSION = 1
        private const val TRANSFER_VERSION = 2
        private const val OWNER_MOVE_VERSION = 3
        private const val HEADER_BYTES = 4 + 2 + GCM_IV_BYTES
        private val DIGEST = Regex("[0-9a-f]{64}")
        private val GENERATION = Regex("[0-9a-f-]{36}")
    }
}
