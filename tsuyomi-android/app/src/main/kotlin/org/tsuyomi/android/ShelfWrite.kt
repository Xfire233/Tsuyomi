/*
 * SPDX-FileCopyrightText: 2026 Tsuyomi Contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package org.tsuyomi.android

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import org.tsuyomi.core.database.RoomLibraryRepository

/** Only the database write belongs here. Reads for presentation and route feedback stay cancellable. */
internal suspend fun <T> RoomLibraryRepository.commitShelfWrite(write: suspend () -> T, onCommitted: (T) -> Unit): T =
    commitAdmittedShelfWrite({ checkActive -> withShelfTransaction(checkActive, write) }, onCommitted)

/**
 * Reuse the transaction's own admission hook when available. Check the original caller there,
 * not the delivery context: Room can commit and then lose its result on dispatch back to the caller.
 */
internal suspend fun <T> commitAdmittedShelfWrite(
    write: suspend (checkActive: () -> Unit) -> T,
    onCommitted: (T) -> Unit,
): T {
    val caller = currentCoroutineContext()
    caller.ensureActive()
    val result = withContext(NonCancellable) {
        val committed = write(caller::ensureActive)
        withContext(Dispatchers.Main.immediate) { onCommitted(committed) }
        committed
    }
    caller.ensureActive()
    return result
}
