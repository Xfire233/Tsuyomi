/*
 * SPDX-FileCopyrightText: 2026 Tsuyomi Contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package org.tsuyomi.source.extensionmanager

import java.security.MessageDigest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.erdtman.jcs.JsonCanonicalizer
import org.tsuyomi.shared.sourcecontract.HttpsOrigin
import org.tsuyomi.shared.sourcecontract.NetworkMethod
import org.tsuyomi.shared.sourcecontract.SourceId

data class SemanticVersion(
    val major: Int,
    val minor: Int,
    val patch: Int,
    val prerelease: List<String>,
    val original: String,
) : Comparable<SemanticVersion> {
    override fun compareTo(other: SemanticVersion): Int {
        compareValues(major, other.major).takeIf { it != 0 }?.let { return it }
        compareValues(minor, other.minor).takeIf { it != 0 }?.let { return it }
        compareValues(patch, other.patch).takeIf { it != 0 }?.let { return it }
        if (prerelease.isEmpty() && other.prerelease.isNotEmpty()) return 1
        if (prerelease.isNotEmpty() && other.prerelease.isEmpty()) return -1
        for (index in 0 until maxOf(prerelease.size, other.prerelease.size)) {
            val left = prerelease.getOrNull(index) ?: return -1
            val right = other.prerelease.getOrNull(index) ?: return 1
            if (left == right) continue
            val leftNumeric = left.all { it in '0'..'9' }
            val rightNumeric = right.all { it in '0'..'9' }
            return when {
                leftNumeric && rightNumeric -> compareNumericPrereleaseIdentifier(left, right)
                leftNumeric -> -1
                rightNumeric -> 1
                else -> left.compareTo(right)
            }
        }
        return 0
    }

    companion object {
        private val PATTERN = Regex(
            "^(0|[1-9]\\d*)\\.(0|[1-9]\\d*)\\.(0|[1-9]\\d*)" +
                "(?:-([0-9A-Za-z-]+(?:\\.[0-9A-Za-z-]+)*))?" +
                "(?:\\+[0-9A-Za-z-]+(?:\\.[0-9A-Za-z-]+)*)?$",
        )

        fun parse(value: String): SemanticVersion {
            val match = requireNotNull(PATTERN.matchEntire(value)) { "Invalid semantic version" }
            return SemanticVersion(
                major = match.groupValues[1].toInt(),
                minor = match.groupValues[2].toInt(),
                patch = match.groupValues[3].toInt(),
                prerelease = java.util.Collections.unmodifiableList(match.groupValues[4].takeIf(String::isNotEmpty)?.split('.') ?: emptyList()),
                original = value,
            )
        }
    }
}

private fun compareNumericPrereleaseIdentifier(left: String, right: String): Int {
    val normalizedLeft = left.trimStart('0').ifEmpty { "0" }
    val normalizedRight = right.trimStart('0').ifEmpty { "0" }
    return compareValues(normalizedLeft.length, normalizedRight.length)
        .takeIf { it != 0 }
        ?: normalizedLeft.compareTo(normalizedRight)
}

data class HxpNetworkCapability(
    val origins: Set<HttpsOrigin>,
    val maxConcurrentRequests: Int,
    val requestTimeoutMs: Int,
    val maxResponseBytes: Int,
)

data class HxpCookieCapability(val sourceScoped: Boolean, val origins: Set<HttpsOrigin>)
data class HxpWebLoginCapability(val enabled: Boolean, val origins: Set<HttpsOrigin>)
data class HxpHomeCapability(val enabled: Boolean)

data class HxpUpdateCheckPolicy(
    val origin: HttpsOrigin,
    val path: String,
    val referrerPath: String?,
    val parameters: List<HxpRemoteParameter>,
)

data class HxpUpdateCheckCapability(
    val version: Int,
    val policy: HxpUpdateCheckPolicy? = null,
    val nativeRouting: HxpUpdateCheckNativeRouting? = null,
) {
    init { require((policy != null) != (nativeRouting != null)) }
}
data class HxpUpdateCheckNativeRouting(val version: Int = 1) {
    init { require(version == 1) }
}

enum class RemoteOperation { READ, TARGETS, ADD, REMOVE, MOVE }

sealed interface HxpRemoteParameter {
    val name: String

    data class Fixed(override val name: String, val value: String) : HxpRemoteParameter
    data class RemoteBookId(override val name: String) : HxpRemoteParameter
    data class Cursor(override val name: String) : HxpRemoteParameter
    data class TargetId(override val name: String) : HxpRemoteParameter
}


data class HxpRemoteRedirectTarget(
    val origin: HttpsOrigin,
    val method: NetworkMethod,
    val path: String,
    val referrerPath: String?,
    val parameters: List<HxpRemoteParameter.Fixed>,
)
data class HxpRemoteOperationPolicy(
    val operation: RemoteOperation,
    val origin: HttpsOrigin,
    val method: NetworkMethod,
    val path: String,
    val referrerPath: String?,
    val parameters: List<HxpRemoteParameter>,
    val redirects: List<HxpRemoteRedirectTarget> = emptyList(),
)

data class HxpRemoteLibraryCapability(
    val read: Boolean,
    val writeOperations: Set<String>,
    val policies: Map<RemoteOperation, HxpRemoteOperationPolicy>,
)
data class HxpCapabilities(
    val network: HxpNetworkCapability,
    val cookies: HxpCookieCapability,
    val webLogin: HxpWebLoginCapability,
    val home: HxpHomeCapability,
    val remoteLibrary: HxpRemoteLibraryCapability,
    val storageQuotaBytes: Int,
    val updateCheck: HxpUpdateCheckCapability? = null,
)

data class HxpResourceLimits(val maxExecutionWallTimeMs: Int, val maxMemoryBytes: Int)

data class HxpManifest(
    val sourceId: SourceId,
    val version: SemanticVersion,
    val displayName: String,
    val summary: String,
    val homepage: String?,
    val icon: String? = null,
    val hostApiMinInclusive: SemanticVersion,
    val hostApiMaxExclusive: SemanticVersion,
    val entry: String,
    val contentDigest: String,
    val files: Map<String, String>,
    val publisherKeyId: String?,
    val capabilities: HxpCapabilities,
    val resourceLimits: HxpResourceLimits,
    val updateChannel: String,
)

enum class PublisherTrust { BUILT_IN_OFFICIAL, BUILT_IN_TEST, USER_ADDED, LOCAL_UNSIGNED }

sealed interface HxpPublisherIdentity {
    data class Signed(val keyId: String, val fingerprint: String) : HxpPublisherIdentity
    data object LocalUnsigned : HxpPublisherIdentity
}

/** Immutable resolver value. Only signature verification and key export need a raw copy. */
class PublisherKey(
    val keyId: String,
    publicKey: ByteArray,
    val trust: PublisherTrust,
) {
    private val encoded = publicKey.copyOf()
    val publicKey: ByteArray get() = encoded.copyOf()
    val fingerprint: String = sha256(encoded)

    internal fun sameMaterial(other: PublisherKey) = this === other || encoded.contentEquals(other.encoded)

    init {
        require(KEY_ID.matches(keyId)) { "Invalid publisher key ID" }
        require(publicKey.size == 32) { "Ed25519 public key must contain 32 bytes" }
        require(trust != PublisherTrust.LOCAL_UNSIGNED) { "Unsigned local packages have no publisher key" }
    }

    companion object {
        private val KEY_ID = Regex("^[A-Za-z0-9._-]{8,128}$")
    }
}

interface PublisherKeyResolver {
    /** Only explicitly configured official repository roots may revoke without a publisher listing. */
    val hasGlobalRevocationAuthority: Boolean get() = false
    fun resolve(keyId: String): PublisherKey?
    fun isRevokedFingerprint(fingerprint: String): Boolean
    fun isRevokedPackage(packageSha256: String): Boolean

    /** Digest-only revocation must come from the same globally authorized resolver. */
    fun isGloballyRevokedPackage(packageSha256: String): Boolean =
        hasGlobalRevocationAuthority && isRevokedPackage(packageSha256)

    /** Scoped overloads preserve publisher provenance and explicitly configured root authority. */
    fun isRevokedPublisher(keyId: String, fingerprint: String): Boolean = isRevokedFingerprint(fingerprint)
    fun isRevokedPackage(packageSha256: String, keyId: String, fingerprint: String): Boolean =
        isRevokedPackage(packageSha256)
}

class InMemoryPublisherKeyStore(keys: Iterable<PublisherKey>) : PublisherKeyResolver {
    private val byId = keys.associateBy(PublisherKey::keyId).toMutableMap()
    private val revokedFingerprints = mutableSetOf<String>()
    private val revokedPackages = mutableSetOf<String>()

    override fun resolve(keyId: String): PublisherKey? = byId[keyId]
    override fun isRevokedFingerprint(fingerprint: String): Boolean = fingerprint in revokedFingerprints
    override fun isRevokedPackage(packageSha256: String): Boolean = packageSha256 in revokedPackages

    fun add(key: PublisherKey) {
        val existing = byId[key.keyId]
        require(existing == null || existing.sameMaterial(key)) { "Publisher key ID collision" }
        byId[key.keyId] = key
    }

    fun revokeFingerprint(fingerprint: String) {
        revokedFingerprints += fingerprint
    }

    fun revokePackage(packageSha256: String) {
        revokedPackages += packageSha256
    }
}

enum class HxpVerificationError {
    ARCHIVE_TOO_LARGE,
    TOO_MANY_FILES,
    INVALID_ARCHIVE_ENTRY,
    UNSUPPORTED_COMPRESSION,
    ENCRYPTED_ENTRY,
    SYMLINK_ENTRY,
    FILE_TOO_LARGE,
    COMPRESSION_RATIO_EXCEEDED,
    MISSING_REQUIRED_FILE,
    INVALID_MANIFEST,
    HOST_API_INCOMPATIBLE,
    CAPABILITY_POLICY_VIOLATION,
    INTEGRITY_MISMATCH,
    UNKNOWN_PUBLISHER,
    REVOKED_PUBLISHER,
    REVOKED_PACKAGE,
    INVALID_SIGNATURE,
    UNSIGNED_PUBLISHER_KEY_UNAVAILABLE,
}

class HxpVerificationException(
    val error: HxpVerificationError,
    val missingPublisherKeyId: String? = null,
) : Exception(error.name)

class VerifiedHxpPackage(
    val manifest: HxpManifest,
    val packageSha256: String,
    val publisherFingerprint: String?,
    /** Unsigned local bytes carry no publisher identity; this is never inferred from their digest. */
    val publisherTrust: PublisherTrust,
    archiveBytes: ByteArray,
    entryModuleBytes: ByteArray,
    val sourcePolicy: SourcePolicyV1? = null,
    val icon: HxpMonochromeSvgIcon? = null,
    /** Exact closed manifest capabilities, captured by the verifier rather than reconstructed. */
    internal val canonicalCapabilitiesJson: String? = null,
    internal val canonicalResourceLimitsJson: String? = null,
) {
    val publisherIdentity: HxpPublisherIdentity = if (publisherTrust == PublisherTrust.LOCAL_UNSIGNED) {
        require(manifest.publisherKeyId == null && publisherFingerprint == null)
        HxpPublisherIdentity.LocalUnsigned
    } else {
        HxpPublisherIdentity.Signed(requireNotNull(manifest.publisherKeyId), requireNotNull(publisherFingerprint))
    }
    val effectiveCapabilities: Set<String> = java.util.Collections.unmodifiableSet(buildSet {
        if (manifest.capabilities.home.enabled) add("source-home:read")
        if (manifest.capabilities.updateCheck != null) add("source-update:read")
        if (manifest.capabilities.remoteLibrary.read) add("remote-library:read")
        manifest.capabilities.remoteLibrary.writeOperations.forEach { add("remote-library:write:$it") }
        addAll(sourcePolicy?.effectiveCapabilities.orEmpty())
    })
    /** Modern complete grant identity; absent companions keep the historical installer algorithm. */
    val effectiveGrantFingerprint: String? = sourcePolicy?.let { policy ->
        val publisher = when (val identity = publisherIdentity) {
            is HxpPublisherIdentity.Signed -> JsonObject(mapOf(
                "keyId" to JsonPrimitive(identity.keyId), "fingerprint" to JsonPrimitive(identity.fingerprint),
            ))
            HxpPublisherIdentity.LocalUnsigned -> JsonObject(mapOf("localArchiveSha256" to JsonPrimitive(packageSha256)))
        }
        sha256(JsonCanonicalizer(JsonObject(mapOf(
            "publisher" to publisher,
            "capabilities" to Json.parseToJsonElement(requireNotNull(canonicalCapabilitiesJson)),
            "resourceLimits" to Json.parseToJsonElement(requireNotNull(canonicalResourceLimitsJson)),
            "policy" to Json.parseToJsonElement(policy.canonicalJson),
        )).toString()).encodedUTF8)
    }
    internal val legacyGrantFingerprint by lazy {
        legacyRemoteCapabilityFingerprint(manifest, publisherFingerprint ?: "local-unsigned:${packageSha256}")
    }
    private val storedArchiveBytes = archiveBytes.copyOf()
    private val storedEntryModuleBytes = entryModuleBytes.copyOf()

    val archiveBytes: ByteArray
        get() = storedArchiveBytes.copyOf()

    fun readVerifiedEntryModule(): ByteArray = storedEntryModuleBytes.copyOf()

    /** Compare against the private copy without handing it to the stream or allocating another archive. */
    internal fun matchesArchive(input: java.io.InputStream, scratch: ByteArray): Boolean {
        var offset = 0
        while (true) {
            val count = input.read(scratch)
            if (count == -1) return offset == storedArchiveBytes.size
            if (count <= 0 || count > storedArchiveBytes.size - offset) return false
            for (i in 0 until count) if (scratch[i] != storedArchiveBytes[offset + i]) return false
            offset += count
        }
    }
}

internal fun sha256(bytes: ByteArray): String = MessageDigest.getInstance("SHA-256")
    .digest(bytes).toHexString()
