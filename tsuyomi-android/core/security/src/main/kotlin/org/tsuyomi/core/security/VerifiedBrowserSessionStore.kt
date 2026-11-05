/*
 * SPDX-FileCopyrightText: 2026 Tsuyomi Contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package org.tsuyomi.core.security

import android.content.Context
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.IOException
import java.nio.charset.StandardCharsets

/** Browser-derived request state retained only inside one encrypted source/origin partition. */
data class VerifiedBrowserSession(
    val requestCookies: String,
    val userAgent: String,
    val cookieInfo: List<String>? = null,
) {
    init {
        require(requestCookies.isNotBlank()) { "Verified browser cookies are empty" }
        require(requestCookies.toByteArray(StandardCharsets.UTF_8).size <= MAX_COOKIE_BYTES) {
            "Verified browser cookies exceed storage limit"
        }
        require(userAgent.isNotBlank() && '\r' !in userAgent && '\n' !in userAgent) {
            "Verified browser user agent is invalid"
        }
        require(userAgent.toByteArray(StandardCharsets.UTF_8).size <= MAX_USER_AGENT_BYTES) {
            "Verified browser user agent exceeds storage limit"
        }
        cookieInfo?.let { records ->
            require(records.isNotEmpty() && records.size <= MAX_COOKIE_INFO_RECORDS) {
                "Verified browser cookie metadata count is invalid"
            }
            var size = 0
            records.forEach { record ->
                val bytes = record.toByteArray(StandardCharsets.UTF_8).size
                require(bytes in 1..MAX_COOKIE_INFO_RECORD_BYTES && '\r' !in record && '\n' !in record) {
                    "Verified browser cookie metadata is invalid"
                }
                size += Int.SIZE_BYTES + bytes
                require(size <= MAX_COOKIE_INFO_BYTES) { "Verified browser cookie metadata exceeds storage limit" }
            }
        }
    }

    companion object {
        internal const val MAX_COOKIE_BYTES = 512 * 1024
        internal const val MAX_USER_AGENT_BYTES = 4 * 1024
        internal const val MAX_COOKIE_INFO_RECORDS = 1024
        internal const val MAX_COOKIE_INFO_RECORD_BYTES = 16 * 1024
        internal const val MAX_COOKIE_INFO_BYTES = 480 * 1024
    }
}

/**
 * Identity-bearing shape of a cookie jar: the admitted names, never their values. A rotated value
 * (a refreshed challenge cookie, for example) must not reset credential-bound caches, while a login
 * or logout changes the name set and therefore legitimately starts a new cache partition.
 */
private fun VerifiedBrowserSession.cookieNames(): List<String> = requestCookies
    .split(';')
    .mapNotNull { fragment -> fragment.substringBefore('=', "").trim().takeIf(String::isNotEmpty) }
    .sorted()

/** [storageRevision] is opaque authenticated-record change detection, never session authority. */
data class VerifiedBrowserSessionSnapshot(
    val session: VerifiedBrowserSession,
    val cachePartitionId: String,
    val storageRevision: String,
)
class VerifiedBrowserSessionStore(
    private val credentials: SourceCredentialStore,
) {
    constructor(context: Context) : this(SourceCredentialStore(context))

    fun put(partition: SourceCredentialPartition, session: VerifiedBrowserSession): Unit = credentials.withExclusiveAccess {
        val stored = credentials.getSnapshot(partition)?.plaintext?.let(::decode)
        val renew = stored == null || stored.cookieNames() != session.cookieNames()
        credentials.put(partition, encode(session), renewCachePartition = renew)
    }

    fun getSnapshot(partition: SourceCredentialPartition): VerifiedBrowserSessionSnapshot? = credentials.withSnapshotAccess {
        val encrypted = credentials.getSnapshot(partition) ?: return@withSnapshotAccess null
        val session = decode(encrypted.plaintext) ?: run {
            credentials.discardCorruptSnapshot(partition)
            return@withSnapshotAccess null
        }
        VerifiedBrowserSessionSnapshot(session, encrypted.cachePartitionId, encrypted.storageRevision)
    }

    /** Live encrypted-record change detection only, not authentication of a browser session. */
    fun recordRevision(partition: SourceCredentialPartition): String? = credentials.recordRevision(partition)

    fun delete(partition: SourceCredentialPartition): Boolean = credentials.delete(partition)

    private fun encode(session: VerifiedBrowserSession): ByteArray {
        val cookies = session.requestCookies.toByteArray(StandardCharsets.UTF_8)
        val userAgent = session.userAgent.toByteArray(StandardCharsets.UTF_8)
        val cookieInfo = session.cookieInfo?.map { it.toByteArray(StandardCharsets.UTF_8) }
        val size = HEADER_BYTES + cookies.size + userAgent.size +
            (cookieInfo?.sumOf { Int.SIZE_BYTES + it.size } ?: 0)
        return ByteArrayOutputStream(size).use { output ->
            DataOutputStream(output).use { data ->
                data.writeInt(MAGIC)
                data.writeInt(VERSION)
                data.writeInt(cookies.size)
                data.write(cookies)
                data.writeInt(userAgent.size)
                data.write(userAgent)
                data.writeInt(cookieInfo?.size ?: -1)
                cookieInfo?.forEach { bytes ->
                    data.writeInt(bytes.size)
                    data.write(bytes)
                }
            }
            output.toByteArray()
        }
    }

    private fun decode(bytes: ByteArray): VerifiedBrowserSession? = try {
        DataInputStream(ByteArrayInputStream(bytes)).use { input ->
            if (input.readInt() != MAGIC) return null
            val version = input.readInt()
            if (version != 1 && version != VERSION) return null
            val cookieSize = input.readInt()
            if (cookieSize !in 1..VerifiedBrowserSession.MAX_COOKIE_BYTES) return null
            val cookies = ByteArray(cookieSize).also(input::readFully)
            val userAgentSize = input.readInt()
            if (userAgentSize !in 1..VerifiedBrowserSession.MAX_USER_AGENT_BYTES) return null
            val userAgent = ByteArray(userAgentSize).also(input::readFully)
            val cookieInfo = if (version == 1) null else {
                val count = input.readInt()
                if (count == -1) null else {
                    if (count !in 1..VerifiedBrowserSession.MAX_COOKIE_INFO_RECORDS) return null
                    var size = 0
                    List(count) {
                        val length = input.readInt()
                        if (length !in 1..VerifiedBrowserSession.MAX_COOKIE_INFO_RECORD_BYTES) return null
                        size += Int.SIZE_BYTES + length
                        if (size > VerifiedBrowserSession.MAX_COOKIE_INFO_BYTES) return null
                        ByteArray(length).also(input::readFully).toString(StandardCharsets.UTF_8)
                    }
                }
            }
            if (input.available() != 0) return null
            VerifiedBrowserSession(
                requestCookies = cookies.toString(StandardCharsets.UTF_8),
                userAgent = userAgent.toString(StandardCharsets.UTF_8),
                cookieInfo = cookieInfo,
            )
        }
    } catch (_: IOException) {
        null
    } catch (_: IllegalArgumentException) {
        null
    }

    private companion object {
        const val MAGIC = 0x54534253
        const val VERSION = 2
        const val HEADER_BYTES = 20
    }
}
