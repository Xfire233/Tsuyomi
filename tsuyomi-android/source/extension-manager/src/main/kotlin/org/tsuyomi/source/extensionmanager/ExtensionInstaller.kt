/*
 * SPDX-FileCopyrightText: 2026 Tsuyomi Contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package org.tsuyomi.source.extensionmanager

import java.io.File
import java.nio.charset.StandardCharsets
import java.util.UUID
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.JsonObject
import org.tsuyomi.shared.sourcecontract.SourceId

class ExtensionInstaller(
    private val verifier: HxpArchiveVerifier,
    private val store: InstalledExtensionStore,
    private val stagingDirectory: File,
    private val packageExecutionTrust: PackageExecutionTrust = BuiltInPackageExecutionTrust,
) {
    init {
        require(stagingDirectory.isDirectory || stagingDirectory.mkdirs()) { "Cannot create HXP staging directory" }
    }

    /** Prepares a normal local import; local key-rotation and downgrade rules remain unchanged. */
    fun prepare(candidateFile: File): PreparedExtensionInstall = prepareInternal(candidateFile, repositoryBinding = null)

    /**
     * Prepares an archive obtained through a root-verified catalog. [RepositoryInstallBinding] has
     * no public constructor. A publisher transition requires an exact legacy migration from the
     * active archive; local identity-transition approval does not authorize a repository install.
     */
    fun prepareRepository(candidateFile: File, repositoryBinding: RepositoryInstallBinding): PreparedExtensionInstall =
        prepareInternal(candidateFile, repositoryBinding)

    private fun prepareInternal(
        candidateFile: File,
        repositoryBinding: RepositoryInstallBinding?,
    ): PreparedExtensionInstall {
        val candidate = verifier.verify(candidateFile)
        if (repositoryBinding != null && candidate.publisherTrust == PublisherTrust.LOCAL_UNSIGNED) {
            throw ExtensionInstallException(ExtensionInstallError.UNSIGNED_REPOSITORY_REJECTED)
        }
        if (repositoryBinding != null && !repositoryBinding.matches(candidate)) {
            throw ExtensionInstallException(ExtensionInstallError.REPOSITORY_BINDING_MISMATCH)
        }
        val active = if (repositoryBinding == null) readReplaceableActive(candidate.manifest.sourceId) else readRepositoryActive(candidate.manifest.sourceId)
        val publisherChanged = active != null && candidate.publisherIdentity != active.publisherIdentity
        val isLegacyMigration = if (repositoryBinding == null) {
            if (active != null) {
                if (candidate.publisherIdentity == active.publisherIdentity && candidate.manifest.version == active.manifest.version && (
                    candidate.publisherIdentity != HxpPublisherIdentity.LocalUnsigned ||
                        active.publisherIdentity != HxpPublisherIdentity.LocalUnsigned ||
                        candidate.packageSha256 == active.packageSha256
                    )
                ) {
                    throw ExtensionInstallException(ExtensionInstallError.REPLAY_REJECTED)
                }
            }
            false
        } else {
            if (active != null) {
                if (candidate.manifest.version <= active.manifest.version) {
                    throw ExtensionInstallException(ExtensionInstallError.REPOSITORY_VERSION_REJECTED)
                }
                publisherChanged && repositoryBinding.legacyMigration?.matchesActive(active) == true
            } else {
                false
            }
        }
        val requiresPublisherTransition = !isLegacyMigration &&
            (publisherChanged || packageExecutionTrust.requiresPublisherTransition(candidate))
        if (repositoryBinding != null && requiresPublisherTransition) {
            throw ExtensionInstallException(ExtensionInstallError.KEY_ROTATION_NOT_AUTHORIZED)
        }
        val addedCapabilities = addedCapabilities(candidate.manifest, active?.manifest) +
            (candidate.effectiveCapabilities - active?.effectiveCapabilities.orEmpty())
        val resourceLimitIncreases = resourceLimitIncreases(candidate.manifest, active?.manifest) +
            policyResourceLimitIncreases(candidate.sourcePolicy, active?.sourcePolicy)
        return PreparedExtensionInstall(
            candidate = candidate,
            active = active,
            addedCapabilities = addedCapabilities.sorted(),
            resourceLimitIncreases = resourceLimitIncreases,
            capabilityGrantFingerprint = capabilityGrantFingerprint(candidate, addedCapabilities, resourceLimitIncreases),
            remoteCapabilitySetFingerprint = remoteCapabilitySetFingerprint(candidate),
            isDowngrade = repositoryBinding == null && active != null && candidate.manifest.version < active.manifest.version,
            isLegacyMigration = isLegacyMigration,
            requiresPublisherTransition = requiresPublisherTransition,
            localFileImport = repositoryBinding == null,
            repositoryBinding = repositoryBinding,
            effectiveCapabilities = candidate.effectiveCapabilities.sorted(),
            changedOperationScopes = changedOperationScopes(candidate, active),
            policyChanged = candidate.sourcePolicy?.canonicalJson != active?.sourcePolicy?.canonicalJson,
        )
    }

    /** One short-lived durable rollback journal, owned by this installer, not a session archive. */
    fun beginActivation(prepared: PreparedExtensionInstall, protectedAppState: ByteArray) {
        check(store.readActivationJournal() == null) { "Source activation recovery is pending" }
        val previous = store.readActive(prepared.candidate.manifest.sourceId)
        val bytes = java.io.ByteArrayOutputStream().use { output ->
            java.io.DataOutputStream(output).use { data ->
                data.writeInt(1); data.writeUTF(prepared.candidate.manifest.sourceId.value)
                data.writeInt(previous?.size ?: -1); if (previous != null) data.write(previous)
                data.writeInt(protectedAppState.size); data.write(protectedAppState)
            }
            output.toByteArray()
        }
        store.writeActivationJournal(bytes)
    }

    suspend fun recoverActivation(restoreAppState: suspend (SourceId, ByteArray) -> Unit): Boolean {
        val bytes = store.readActivationJournal() ?: return false
        val recovered = java.io.DataInputStream(java.io.ByteArrayInputStream(bytes)).use { data ->
            require(data.readInt() == 1)
            val source = SourceId(data.readUTF())
            val length = data.readInt()
            require(length == -1 || length in 1..bytes.size)
            val previous = if (length == -1) null else ByteArray(length).also(data::readFully)
            val stateLength = data.readInt(); require(stateLength in 0..bytes.size)
            val state = ByteArray(stateLength).also(data::readFully)
            require(data.read() == -1)
            Triple(source, previous, state)
        }
        store.restoreActive(recovered.first, recovered.second)
        restoreAppState(recovered.first, recovered.third)
        store.clearActivationJournal()
        return true
    }

    fun finishActivation() { store.clearActivationJournal() }

    /** Revalidates the candidate and active snapshot immediately before the atomic replacement. */
    fun activate(prepared: PreparedExtensionInstall, approval: ExtensionInstallApproval) {
        try {
            if (approval.packageSha256 != prepared.candidate.packageSha256 ||
                approval.publisherFingerprint != prepared.candidate.publisherFingerprint ||
                approval.capabilityGrantFingerprint != prepared.capabilityGrantFingerprint
            ) throw ExtensionInstallException(ExtensionInstallError.APPROVAL_MISMATCH)
            if (prepared.isDowngrade && !approval.allowLocalDowngrade) {
                throw ExtensionInstallException(ExtensionInstallError.DOWNGRADE_REQUIRES_CONFIRMATION)
            }
            if (prepared.isLegacyMigration && !approval.allowLegacyMigration) {
                throw ExtensionInstallException(ExtensionInstallError.LEGACY_MIGRATION_REQUIRES_CONFIRMATION)
            }
            val reverified = try {
                verifier.verify(prepared.candidate.archiveBytes)
            } catch (error: HxpVerificationException) {
                throw ExtensionInstallException(ExtensionInstallError.CANDIDATE_RECHECK_FAILED, error)
            }
            if (reverified.packageSha256 != prepared.candidate.packageSha256 ||
                reverified.publisherIdentity != prepared.candidate.publisherIdentity ||
                reverified.manifest != prepared.candidate.manifest
                || reverified.effectiveGrantFingerprint != prepared.candidate.effectiveGrantFingerprint
            ) throw ExtensionInstallException(ExtensionInstallError.APPROVAL_MISMATCH)
            packageExecutionTrust.requireExecutable(reverified)
            packageExecutionTrust.requireActivation(prepared)
            val sourceId = prepared.candidate.manifest.sourceId
            val current = readReplaceableActive(sourceId)
            if (current?.packageSha256 != prepared.active?.packageSha256)
                throw ExtensionInstallException(ExtensionInstallError.APPROVAL_MISMATCH)
            val previousBytes = store.readActive(sourceId)
            store.writeActive(reverified)
            try {
                (packageExecutionTrust as? PackageActivationTrust)?.activationSucceeded(prepared)
            } catch (error: Exception) {
                try {
                    store.restoreActive(sourceId, previousBytes)
                } catch (rollback: Exception) {
                    rollback.addSuppressed(error)
                    throw rollback
                }
                throw error
            }
        } finally {
            packageExecutionTrust.cancelApproval(prepared)
        }
    }

    fun readVerifiedActive(sourceId: SourceId): VerifiedHxpPackage? {
        val bytes = store.readActive(sourceId) ?: return null
        val temporary = File(stagingDirectory, "${sourceId.value}-${UUID.randomUUID()}.hxp")
        return try {
            temporary.writeBytes(bytes)
            verifier.verify(temporary)
        } catch (error: HxpVerificationException) {
            throw ExtensionInstallException(ExtensionInstallError.INSTALLED_PACKAGE_INVALID, error)
        } finally {
            temporary.delete()
        }
    }

    private fun readReplaceableActive(sourceId: SourceId): VerifiedHxpPackage? = try {
        readVerifiedActive(sourceId)
    } catch (error: ExtensionInstallException) {
        if (error.error == ExtensionInstallError.INSTALLED_PACKAGE_INVALID) null else throw error
    }

    /** Repository updates never treat a disabled or untrusted same-source archive as absent. */
    private fun readRepositoryActive(sourceId: SourceId): VerifiedHxpPackage? = try {
        readVerifiedActive(sourceId)
    } catch (error: ExtensionInstallException) {
        if (error.error == ExtensionInstallError.INSTALLED_PACKAGE_INVALID) {
            throw ExtensionInstallException(ExtensionInstallError.REPOSITORY_ACTIVE_UNVERIFIABLE, error)
        }
        throw error
    }

    fun remoteCapabilitySetFingerprint(packageInfo: VerifiedHxpPackage): String = installedRemoteCapabilityFingerprint(packageInfo)

    private fun changedOperationScopes(candidate: VerifiedHxpPackage, active: VerifiedHxpPackage?): List<String> {
        if (candidate.sourcePolicy == null && active?.sourcePolicy == null) return emptyList()
        fun sections(policy: SourcePolicyV1?): JsonObject? = policy?.let { Json.parseToJsonElement(it.canonicalJson) as JsonObject }
        val next = sections(candidate.sourcePolicy)
        val previous = sections(active?.sourcePolicy)
        val scopes = mapOf(
            "home" to listOf("source-home:read"), "account" to listOf("source-account:read"),
            "history" to listOf("source-history:read"),
            "favorites" to listOf("remote-library:read:flat", "remote-library:write:add", "remote-library:write:remove"),
            "forum" to listOf("source-forum:read"),
        )
        val changed = scopes.filter { (section, _) -> next?.get(section) != previous?.get(section) }
            .values.flatten().filter { it in candidate.effectiveCapabilities || it in active?.effectiveCapabilities.orEmpty() }
        val nativeScopes = mapOf(
            "source-home:read" to setOf("home.read"),
            "source-forum:read" to setOf("forum.page", "forum.resolve"),
            "source-content:read" to setOf("detail.read", "directory.read", "chapter.read"),
            "source-update:read" to setOf("update.check"),
        )
        fun nativeRoutes(sections: JsonObject?, operations: Set<String>) =
            ((sections?.get("nativeReads") as? JsonObject)?.get("routes") as? JsonArray).orEmpty()
                .withIndex().filter { (_, route) ->
                    ((route as JsonObject)["operation"] as JsonPrimitive).content in operations
                }
        val nativeChanged = nativeScopes.filter { (_, operations) ->
            nativeRoutes(next, operations) != nativeRoutes(previous, operations)
        }.keys
        // Content is a review scope, not an additional runtime capability or an ordinary transport grant.
        val recognitionChanged = if (next?.get("recognizedBookUrls") != previous?.get("recognizedBookUrls")) listOf("source-content:read") else emptyList()
        return (changed + nativeChanged + recognitionChanged).distinct().sorted()
    }

    private fun policyResourceLimitIncreases(candidate: SourcePolicyV1?, active: SourcePolicyV1?): List<ResourceLimitIncrease> {
        val next = candidate?.forum?.limits ?: return emptyList()
        val previous = active?.forum?.limits
        return listOf(
            ResourceLimitIncrease(ResourceLimit.FORUM_MAX_CANDIDATES, previous?.maxCandidates?.toLong() ?: 0L, next.maxCandidates.toLong()),
            ResourceLimitIncrease(ResourceLimit.FORUM_MAX_DISTINCT_PAGES_PER_BUILD, previous?.maxDistinctPagesPerBuild?.toLong() ?: 0L, next.maxDistinctPagesPerBuild.toLong()),
            ResourceLimitIncrease(ResourceLimit.FORUM_MAX_PHYSICAL_PAGES_PER_SPAN, previous?.maxPhysicalPagesPerSpan?.toLong() ?: 0L, next.maxPhysicalPagesPerSpan.toLong()),
            ResourceLimitIncrease(ResourceLimit.FORUM_MAX_POSTS_PER_OPERATION, previous?.maxPostsPerOperation?.toLong() ?: 0L, next.maxPostsPerOperation.toLong()),
            ResourceLimitIncrease(ResourceLimit.FORUM_MAX_NORMALIZED_BYTES_PER_OPERATION, previous?.maxNormalizedBytesPerOperation?.toLong() ?: 0L, next.maxNormalizedBytesPerOperation.toLong()),
            ResourceLimitIncrease(ResourceLimit.FORUM_DEADLINE_MS, previous?.deadlineMs?.toLong() ?: 0L, next.deadlineMs.toLong()),
        ).filter { it.candidateValue > it.activeValue }
    }

    private fun addedCapabilities(candidate: HxpManifest, active: HxpManifest?): Set<String> = buildSet {
        val activeCapabilities = active?.capabilities
        candidate.capabilities.network.origins
            .filterNot { it in activeCapabilities?.network?.origins.orEmpty() }
            .forEach { add("network:${it.canonical}") }
        if (candidate.capabilities.cookies.sourceScoped && activeCapabilities?.cookies?.sourceScoped != true) {
            add("cookies:sourceScoped")
        }
        candidate.capabilities.cookies.origins
            .filterNot { it in activeCapabilities?.cookies?.origins.orEmpty() }
            .forEach { add("cookies-origin:${it.canonical}") }
        if (candidate.capabilities.webLogin.enabled && activeCapabilities?.webLogin?.enabled != true) add("web-login")
        candidate.capabilities.webLogin.origins
            .filterNot { it in activeCapabilities?.webLogin?.origins.orEmpty() }
            .forEach { add("web-login-origin:${it.canonical}") }
        if (candidate.capabilities.home.enabled && activeCapabilities?.home?.enabled != true) add("source-home:read")
        if (candidate.capabilities.updateCheck != null && candidate.capabilities.updateCheck != activeCapabilities?.updateCheck) {
            add("source-update:read")
        }
        if (candidate.capabilities.remoteLibrary.read && activeCapabilities?.remoteLibrary?.read != true) {
            add("remote-library:read")
        }
        candidate.capabilities.remoteLibrary.writeOperations
            .filterNot { it in activeCapabilities?.remoteLibrary?.writeOperations.orEmpty() }
            .forEach { add("remote-library:write:$it") }
    }

    private fun resourceLimitIncreases(
        candidate: HxpManifest,
        active: HxpManifest?,
    ): List<ResourceLimitIncrease> {
        val activeCapabilities = active?.capabilities
        val activeResourceLimits = active?.resourceLimits
        return listOf(
            ResourceLimitIncrease(
                ResourceLimit.MAX_EXECUTION_WALL_TIME_MS,
                activeResourceLimits?.maxExecutionWallTimeMs?.toLong() ?: 0L,
                candidate.resourceLimits.maxExecutionWallTimeMs.toLong(),
            ),
            ResourceLimitIncrease(
                ResourceLimit.MAX_MEMORY_BYTES,
                activeResourceLimits?.maxMemoryBytes?.toLong() ?: 0L,
                candidate.resourceLimits.maxMemoryBytes.toLong(),
            ),
            ResourceLimitIncrease(
                ResourceLimit.STORAGE_QUOTA_BYTES,
                activeCapabilities?.storageQuotaBytes?.toLong() ?: 0L,
                candidate.capabilities.storageQuotaBytes.toLong(),
            ),
            ResourceLimitIncrease(
                ResourceLimit.NETWORK_CONCURRENT_REQUESTS,
                activeCapabilities?.network?.maxConcurrentRequests?.toLong() ?: 0L,
                candidate.capabilities.network.maxConcurrentRequests.toLong(),
            ),
            ResourceLimitIncrease(
                ResourceLimit.NETWORK_REQUEST_TIMEOUT_MS,
                activeCapabilities?.network?.requestTimeoutMs?.toLong() ?: 0L,
                candidate.capabilities.network.requestTimeoutMs.toLong(),
            ),
            ResourceLimitIncrease(
                ResourceLimit.NETWORK_RESPONSE_BYTES,
                activeCapabilities?.network?.maxResponseBytes?.toLong() ?: 0L,
                candidate.capabilities.network.maxResponseBytes.toLong(),
            ),
        ).filter { it.candidateValue > it.activeValue }
    }

    private fun capabilityGrantFingerprint(
        candidate: VerifiedHxpPackage,
        addedCapabilities: Set<String>,
        resourceLimitIncreases: List<ResourceLimitIncrease>,
    ): String = sha256(
        buildString {
            append(candidate.packageSha256)
            append('\u0000')
            candidate.effectiveGrantFingerprint?.let { append("effective-grant:").append(it).append('\n') }
            addedCapabilities.sorted().forEach { append("capability:").append(it).append('\n') }
            resourceLimitIncreases.forEach { increase ->
                append("resource:").append(increase.limit.name).append(':').append(increase.activeValue).append(':').append(increase.candidateValue).append('\n')
            }
        }.toByteArray(StandardCharsets.UTF_8),
    )
}

/** The same exact capability identity used by the installed package's remote policy. */
fun installedRemoteCapabilityFingerprint(packageInfo: VerifiedHxpPackage): String =
    packageInfo.effectiveGrantFingerprint ?: legacyRemoteCapabilityFingerprint(
        packageInfo.manifest, packageInfo.publisherFingerprint ?: "local-unsigned:${packageInfo.packageSha256}",
    )

private fun legacyRemoteCapabilityFingerprint(manifest: HxpManifest, publisherFingerprint: String): String = sha256(
        buildString {
            fun field(name: String, value: String) {
                append(name).append(':').append(value.length).append(':').append(value).append('\n')
            }
            field("publisher", publisherFingerprint)
            field("publisher-key-id", manifest.publisherKeyId.orEmpty())
            field("remote-read", manifest.capabilities.remoteLibrary.read.toString())
            manifest.capabilities.remoteLibrary.writeOperations.sorted().forEach { field("remote-write", it) }
            manifest.capabilities.remoteLibrary.policies.toSortedMap(compareBy { it.name }).values.forEach { policy ->
                append("remote-policy\n")
                field("operation", policy.operation.name)
                field("origin", policy.origin.canonical)
                field("method", policy.method.name)
                field("path", policy.path)
                field("referrer", policy.referrerPath.orEmpty())
                policy.parameters.sortedWith(
                    compareBy<HxpRemoteParameter>({ it.name }, { it.canonicalKind() }, { it.canonicalValue() }),
                ).forEach { parameter ->
                    append("remote-parameter\n")
                    field("kind", parameter.canonicalKind())
                    field("name", parameter.name)
                    field("value", parameter.canonicalValue())
                }
                policy.redirects.sortedWith(
                    compareBy<HxpRemoteRedirectTarget>(
                        { it.origin.canonical },
                        { it.path },
                        { it.referrerPath.orEmpty() },
                        { redirect -> redirect.parameters.sortedBy(HxpRemoteParameter.Fixed::name).joinToString("\u0000") { "${it.name.length}:${it.name}${it.value.length}:${it.value}" } },
                    ),
                ).forEach { redirect ->
                    append("remote-redirect\n")
                    field("origin", redirect.origin.canonical)
                    field("method", redirect.method.name)
                    field("path", redirect.path)
                    field("referrer", redirect.referrerPath.orEmpty())
                    redirect.parameters.sortedBy { it.name }.forEach { parameter ->
                        append("remote-redirect-parameter\n")
                        field("name", parameter.name)
                        field("value", parameter.value)
                    }
                }
            }
        }.toByteArray(StandardCharsets.UTF_8),
    )

private fun HxpRemoteParameter.canonicalKind(): String = when (this) {
    is HxpRemoteParameter.Fixed -> "fixed"
    is HxpRemoteParameter.RemoteBookId -> "remote-book-id"
    is HxpRemoteParameter.Cursor -> "cursor"
    is HxpRemoteParameter.TargetId -> "target-id"
}

private fun HxpRemoteParameter.canonicalValue(): String = when (this) {
    is HxpRemoteParameter.Fixed -> value
    is HxpRemoteParameter.RemoteBookId, is HxpRemoteParameter.Cursor, is HxpRemoteParameter.TargetId -> ""
}

data class PreparedExtensionInstall(
    val candidate: VerifiedHxpPackage,
    val active: VerifiedHxpPackage?,
    val addedCapabilities: List<String>,
    val resourceLimitIncreases: List<ResourceLimitIncrease>,
    val capabilityGrantFingerprint: String,
    val remoteCapabilitySetFingerprint: String,
    val isDowngrade: Boolean,
    /** Root-authorized publisher transition requiring a separate explicit approval. */
    val isLegacyMigration: Boolean = false,
    val requiresPublisherTransition: Boolean = false,
    internal val localFileImport: Boolean = false,
    internal val repositoryBinding: RepositoryInstallBinding? = null,
    val effectiveCapabilities: List<String> = candidate.effectiveCapabilities.sorted(),
    val changedOperationScopes: List<String> = emptyList(),
    val policyChanged: Boolean = false,
)

enum class ResourceLimit {
    MAX_EXECUTION_WALL_TIME_MS,
    MAX_MEMORY_BYTES,
    STORAGE_QUOTA_BYTES,
    NETWORK_CONCURRENT_REQUESTS,
    NETWORK_REQUEST_TIMEOUT_MS,
    NETWORK_RESPONSE_BYTES,
    FORUM_MAX_CANDIDATES,
    FORUM_MAX_DISTINCT_PAGES_PER_BUILD,
    FORUM_MAX_PHYSICAL_PAGES_PER_SPAN,
    FORUM_MAX_POSTS_PER_OPERATION,
    FORUM_MAX_NORMALIZED_BYTES_PER_OPERATION,
    FORUM_DEADLINE_MS,
}

data class ResourceLimitIncrease(
    val limit: ResourceLimit,
    val activeValue: Long,
    val candidateValue: Long,
)

data class ExtensionInstallApproval(
    val packageSha256: String,
    val publisherFingerprint: String?,
    val capabilityGrantFingerprint: String,
    val allowLocalDowngrade: Boolean,
    val allowLegacyMigration: Boolean = false,
) {
    companion object {
        fun approve(
            prepared: PreparedExtensionInstall,
            allowLocalDowngrade: Boolean = false,
            allowLegacyMigration: Boolean = false,
        ) = ExtensionInstallApproval(
            packageSha256 = prepared.candidate.packageSha256,
            publisherFingerprint = prepared.candidate.publisherFingerprint,
            capabilityGrantFingerprint = prepared.capabilityGrantFingerprint,
            allowLocalDowngrade = allowLocalDowngrade,
            allowLegacyMigration = allowLegacyMigration,
        )
    }
}
