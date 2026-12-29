/*
 * SPDX-FileCopyrightText: 2026 Tsuyomi Contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package org.tsuyomi.source.extensionmanager

import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.charset.StandardCharsets
import java.util.zip.ZipEntry
import java.text.Normalizer
import java.util.Locale
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.apache.commons.compress.archivers.zip.ZipFile
import org.apache.commons.compress.utils.SeekableInMemoryByteChannel
import org.bouncycastle.crypto.params.Ed25519PublicKeyParameters
import org.bouncycastle.crypto.signers.Ed25519Signer
import org.erdtman.jcs.JsonCanonicalizer

class HxpArchiveVerifier(
    private val publisherKeys: PublisherKeyResolver,
    internal val hostApiVersion: SemanticVersion = SUPPORTED_HOST_API_VERSION,
    internal val limits: HxpArchiveLimits = HxpArchiveLimits(),
) {
    fun verify(file: File): VerifiedHxpPackage {
        if (!file.isFile || file.length() !in 1..limits.maxArchiveBytes) {
            fail(HxpVerificationError.ARCHIVE_TOO_LARGE)
        }
        val archiveBytes = runCatching { file.readBytes() }
            .getOrElse { fail(HxpVerificationError.INVALID_ARCHIVE_ENTRY) }
        return verify(archiveBytes)
    }

    /**
     * Reads only an untrusted manifest key ID for key-entry UI. This performs bounded ZIP and
     * manifest validation, but it neither verifies the archive signature nor establishes trust.
     */
    fun inspectPublisherKeyId(file: File): String {
        if (!file.isFile || file.length() !in 1..limits.maxArchiveBytes) {
            fail(HxpVerificationError.ARCHIVE_TOO_LARGE)
        }
        val archiveBytes = runCatching { file.readBytes() }
            .getOrElse { fail(HxpVerificationError.INVALID_ARCHIVE_ENTRY) }
        return inspectPublisherKeyId(archiveBytes)
    }

    private fun inspectPublisherKeyId(archiveBytes: ByteArray): String {
        if (archiveBytes.size.toLong() !in 1..limits.maxArchiveBytes) fail(HxpVerificationError.ARCHIVE_TOO_LARGE)
        return runCatching {
            ZipFile.builder().setSeekableByteChannel(SeekableInMemoryByteChannel(archiveBytes)).get().use { zip ->
                val names = mutableSetOf<String>()
                var totalUncompressed = 0L
                var manifestBytes: ByteArray? = null
                val enumeration = zip.entries
                while (enumeration.hasMoreElements()) {
                    val entry = enumeration.nextElement()
                    if (names.size >= limits.maxFileCount) fail(HxpVerificationError.TOO_MANY_FILES)
                    rejectPolicyAlias(entry.name)
                    if (entry.name == SourcePolicyV1.ASSET_PATH && entry.size > SourcePolicyV1.MAX_BYTES) {
                        fail(HxpVerificationError.CAPABILITY_POLICY_VIOLATION)
                    }
                    if (!isSafeArchivePath(entry.name) || entry.isDirectory || !names.add(entry.name)) {
                        fail(HxpVerificationError.INVALID_ARCHIVE_ENTRY)
                    }
                    if (entry.generalPurposeBit.usesEncryption()) fail(HxpVerificationError.ENCRYPTED_ENTRY)
                    if (entry.isUnixSymlink) fail(HxpVerificationError.SYMLINK_ENTRY)
                    if (entry.method != ZipEntry.STORED && entry.method != ZipEntry.DEFLATED) {
                        fail(HxpVerificationError.UNSUPPORTED_COMPRESSION)
                    }
                    if (entry.size < 0 || entry.size > limits.maxFileBytes || entry.compressedSize < 0) {
                        fail(HxpVerificationError.FILE_TOO_LARGE)
                    }
                    if (entry.size > 0 && entry.compressedSize == 0L ||
                        entry.compressedSize > 0 && entry.size > entry.compressedSize * limits.maxCompressionRatio
                    ) {
                        fail(HxpVerificationError.COMPRESSION_RATIO_EXCEEDED)
                    }
                    totalUncompressed += entry.size
                    if (totalUncompressed > limits.maxUncompressedBytes) fail(HxpVerificationError.ARCHIVE_TOO_LARGE)
                    if (entry.name == MANIFEST) {
                        manifestBytes = zip.getInputStream(entry).use { input ->
                            val output = ByteArrayOutputStream(entry.size.toInt())
                            val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
                            var total = 0L
                            while (true) {
                                val count = input.read(buffer)
                                if (count < 0) break
                                total += count
                                if (total > entry.size || total > limits.maxFileBytes) fail(HxpVerificationError.FILE_TOO_LARGE)
                                output.write(buffer, 0, count)
                            }
                            if (total != entry.size) fail(HxpVerificationError.INVALID_ARCHIVE_ENTRY)
                            output.toByteArray()
                        }
                    }
                }
                HxpManifestParser.parse(manifestBytes ?: fail(HxpVerificationError.MISSING_REQUIRED_FILE), hostApiVersion)
                    .manifest.publisherKeyId ?: fail(HxpVerificationError.UNSIGNED_PUBLISHER_KEY_UNAVAILABLE)
            }
        }.getOrElse { error ->
            if (error is HxpVerificationException) throw error
            fail(HxpVerificationError.INVALID_ARCHIVE_ENTRY)
        }
    }

    /** Re-evaluate mutable publisher provenance and revocation, never an execution grant. */
    internal fun matchesCurrentPublisher(verified: VerifiedHxpPackage): Boolean {
        val keyId = verified.manifest.publisherKeyId
            ?: return !publisherKeys.isGloballyRevokedPackage(verified.packageSha256)
        val key = publisherKeys.resolve(keyId) ?: return false
        return key.trust == verified.publisherTrust && key.fingerprint == verified.publisherFingerprint &&
            !publisherKeys.isRevokedPublisher(keyId, key.fingerprint) &&
            !publisherKeys.isRevokedPackage(verified.packageSha256, keyId, key.fingerprint)
    }

    /** Re-verifies an already prepared archive against the resolver's current revocation snapshot. */
    fun verify(archiveBytes: ByteArray): VerifiedHxpPackage {
        if (archiveBytes.size.toLong() !in 1..limits.maxArchiveBytes) fail(HxpVerificationError.ARCHIVE_TOO_LARGE)
        return runCatching { verifyArchive(archiveBytes) }
            .getOrElse { error ->
                if (error is HxpVerificationException) throw error
                fail(HxpVerificationError.INVALID_ARCHIVE_ENTRY)
            }
    }

    private fun verifyArchive(archiveBytes: ByteArray): VerifiedHxpPackage {
        val packageSha256 = sha256(archiveBytes)
        ZipFile.builder().setSeekableByteChannel(SeekableInMemoryByteChannel(archiveBytes)).get().use { zip ->
            val entries = mutableMapOf<String, ByteArray>()
            var totalUncompressed = 0L
            val enumeration = zip.entries
            while (enumeration.hasMoreElements()) {
                val entry = enumeration.nextElement()
                val name = entry.name
                if (entries.size >= limits.maxFileCount) fail(HxpVerificationError.TOO_MANY_FILES)
                rejectPolicyAlias(name)
                if (name == SourcePolicyV1.ASSET_PATH && entry.size > SourcePolicyV1.MAX_BYTES) {
                    fail(HxpVerificationError.CAPABILITY_POLICY_VIOLATION)
                }
                if (!isSafeArchivePath(name) || entry.isDirectory || entries.containsKey(name)) {
                    fail(HxpVerificationError.INVALID_ARCHIVE_ENTRY)
                }
                if (entry.generalPurposeBit.usesEncryption()) fail(HxpVerificationError.ENCRYPTED_ENTRY)
                if (entry.isUnixSymlink) fail(HxpVerificationError.SYMLINK_ENTRY)
                if (entry.method != ZipEntry.STORED && entry.method != ZipEntry.DEFLATED) {
                    fail(HxpVerificationError.UNSUPPORTED_COMPRESSION)
                }
                if (entry.size < 0 || entry.size > limits.maxFileBytes) fail(HxpVerificationError.FILE_TOO_LARGE)
                if (entry.compressedSize < 0) fail(HxpVerificationError.INVALID_ARCHIVE_ENTRY)
                if (entry.size > 0 && entry.compressedSize == 0L) {
                    fail(HxpVerificationError.COMPRESSION_RATIO_EXCEEDED)
                }
                if (entry.compressedSize > 0 && entry.size > entry.compressedSize * limits.maxCompressionRatio) {
                    fail(HxpVerificationError.COMPRESSION_RATIO_EXCEEDED)
                }
                totalUncompressed += entry.size
                if (totalUncompressed > limits.maxUncompressedBytes) fail(HxpVerificationError.ARCHIVE_TOO_LARGE)
                val bytes = zip.getInputStream(entry).use { input ->
                    val output = ByteArrayOutputStream(entry.size.toInt())
                    val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
                    var total = 0L
                    while (true) {
                        val count = input.read(buffer)
                        if (count < 0) break
                        total += count
                        if (total > entry.size || total > limits.maxFileBytes) fail(HxpVerificationError.FILE_TOO_LARGE)
                        output.write(buffer, 0, count)
                    }
                    if (total != entry.size) fail(HxpVerificationError.INVALID_ARCHIVE_ENTRY)
                    output.toByteArray()
                }
                entries[name] = bytes
            }

            val manifestBytes = entries[MANIFEST] ?: fail(HxpVerificationError.MISSING_REQUIRED_FILE)
            val parsed = HxpManifestParser.parse(manifestBytes, hostApiVersion)
            val manifest = parsed.manifest
            if (manifest.entry !in entries) fail(HxpVerificationError.MISSING_REQUIRED_FILE)

            val expectedArchiveFiles = manifest.files.keys + MANIFEST + (if (manifest.publisherKeyId != null) setOf(SIGNATURE) else emptySet())
            if (entries.keys != expectedArchiveFiles) fail(HxpVerificationError.INTEGRITY_MISMATCH)
            for ((path, expectedDigest) in manifest.files) {
                val actual = entries[path]?.let(::sha256) ?: fail(HxpVerificationError.INTEGRITY_MISMATCH)
                if (actual != expectedDigest) fail(HxpVerificationError.INTEGRITY_MISMATCH)
            }
            val canonicalFiles = JsonCanonicalizer(
                JsonObject(manifest.files.mapValues { JsonPrimitive(it.value) }).toString(),
            ).encodedUTF8
            if (sha256(canonicalFiles) != manifest.contentDigest) fail(HxpVerificationError.INTEGRITY_MISMATCH)
            fun verifiedPackage(publisher: PublisherKey?): VerifiedHxpPackage {
                val authenticatedPublisher = publisher?.let { HxpPublisherIdentity.Signed(it.keyId, it.fingerprint) }
                val sourcePolicy = entries[SourcePolicyV1.ASSET_PATH]?.let {
                    SourcePolicyV1Parser.parse(it, manifest, authenticatedPublisher)
                }
                val icon = manifest.icon?.let { iconPath ->
                    val iconBytes = entries[iconPath] ?: fail(HxpVerificationError.MISSING_REQUIRED_FILE)
                    HxpMonochromeSvgIconParser.parse(iconBytes)
                }
                if (manifest.capabilities.updateCheck?.nativeRouting != null && sourcePolicy == null) {
                    fail(HxpVerificationError.CAPABILITY_POLICY_VIOLATION)
                }
                val manifestJson = if (sourcePolicy != null) Json.parseToJsonElement(
                    parsed.canonicalBytes.toString(StandardCharsets.UTF_8),
                ) as JsonObject else null
                return VerifiedHxpPackage(
                    manifest = manifest,
                    packageSha256 = packageSha256,
                    publisherFingerprint = publisher?.fingerprint,
                    publisherTrust = publisher?.trust ?: PublisherTrust.LOCAL_UNSIGNED,
                    archiveBytes = archiveBytes,
                    entryModuleBytes = entries.getValue(manifest.entry),
                    sourcePolicy = sourcePolicy,
                    icon = icon,
                    canonicalCapabilitiesJson = manifestJson?.get("capabilities")?.toString(),
                    canonicalResourceLimitsJson = manifestJson?.get("resourceLimits")?.toString(),
                )
            }

            if (manifest.publisherKeyId == null) {
                if (publisherKeys.isGloballyRevokedPackage(packageSha256)) {
                    fail(HxpVerificationError.REVOKED_PACKAGE)
                }
                return verifiedPackage(publisher = null)
            }
            val signature = entries[SIGNATURE] ?: fail(HxpVerificationError.MISSING_REQUIRED_FILE)
            if (signature.size != 64) fail(HxpVerificationError.INVALID_SIGNATURE)
            val publisher = publisherKeys.resolve(manifest.publisherKeyId)
                ?: throw HxpVerificationException(HxpVerificationError.UNKNOWN_PUBLISHER, manifest.publisherKeyId)
            if (publisherKeys.isRevokedPublisher(manifest.publisherKeyId, publisher.fingerprint)) {
                fail(HxpVerificationError.REVOKED_PUBLISHER)
            }
            if (publisherKeys.isRevokedPackage(packageSha256, manifest.publisherKeyId, publisher.fingerprint)) {
                fail(HxpVerificationError.REVOKED_PACKAGE)
            }
            val signedMessage = signatureMessage(parsed.canonicalBytes, manifest.contentDigest)
            if (!verifyEd25519(publisher.publicKey, signedMessage, signature)) {
                fail(HxpVerificationError.INVALID_SIGNATURE)
            }
            return verifiedPackage(publisher)
        }
    }

    private fun signatureMessage(canonicalManifest: ByteArray, contentDigest: String): ByteArray =
        ByteArrayOutputStream().use { output ->
            output.write(SIGNATURE_PREFIX)
            output.write(canonicalManifest)
            output.write(0)
            output.write(contentDigest.toByteArray(StandardCharsets.US_ASCII))
            output.toByteArray()
        }

    private fun verifyEd25519(publicKey: ByteArray, message: ByteArray, signature: ByteArray): Boolean =
        runCatching {
            Ed25519Signer().apply {
                init(false, Ed25519PublicKeyParameters(publicKey, 0))
                update(message, 0, message.size)
            }.verifySignature(signature)
        }.getOrDefault(false)

    private fun rejectPolicyAlias(name: String) {
        if (name == SourcePolicyV1.ASSET_PATH) return
        var normalized = Normalizer.normalize(name, Normalizer.Form.NFKC).replace('\\', '/')
        // ZIP names are not URIs. Percent spelling may never alias the reserved asset either.
        repeat(2) {
            normalized = POLICY_PERCENT_ESCAPE.replace(normalized) {
                it.groupValues[1].toInt(16).toChar().toString()
            }
        }
        val segments = mutableListOf<String>()
        normalized.split('/').forEach {
            when (it) {
                "", "." -> Unit
                ".." -> if (segments.isNotEmpty()) segments.removeAt(segments.lastIndex)
                else -> segments.add(it)
            }
        }
        if (segments.joinToString("/").lowercase(Locale.ROOT) == SourcePolicyV1.ASSET_PATH) {
            fail(HxpVerificationError.INVALID_ARCHIVE_ENTRY)
        }
    }

    companion object {
        /** Current host support shared by package admission, consent rechecks and catalog UI. */
        val SUPPORTED_HOST_API_VERSION: SemanticVersion = SemanticVersion.parse("1.6.0")

        private const val MANIFEST = "manifest.json"
        private const val SIGNATURE = "signature.ed25519"
        private val SIGNATURE_PREFIX = "tsuyomi-hxp-v1\u0000".toByteArray(StandardCharsets.US_ASCII)
        private val POLICY_PERCENT_ESCAPE = Regex("%([0-9a-fA-F]{2})")
    }
}

data class HxpArchiveLimits(
    val maxArchiveBytes: Long = 16L * 1024 * 1024,
    val maxUncompressedBytes: Long = 32L * 1024 * 1024,
    val maxFileBytes: Long = 8L * 1024 * 1024,
    val maxFileCount: Int = 256,
    val maxCompressionRatio: Long = 100,
)

private fun fail(error: HxpVerificationError): Nothing = throw HxpVerificationException(error)
