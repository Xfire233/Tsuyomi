/*
 * SPDX-FileCopyrightText: 2026 Tsuyomi Contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package org.tsuyomi.source.quickjsruntime

import java.io.Closeable
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CancellableContinuation
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext

const val QUICKJS_NG_VERSION = "0.16.1"

data class QuickJsRuntimeLimits(
    val maxMemoryBytes: Long,
    val maxExecutionWallTimeMs: Int,
) {
    init {
        require(maxMemoryBytes in 1_048_576..67_108_864) { "QuickJS memory limit is out of range" }
        require(maxExecutionWallTimeMs in 100..30_000) { "QuickJS wall-time limit is out of range" }
    }
}

enum class QuickJsRuntimeError {
    NATIVE_UNAVAILABLE,
    MEMORY_LIMIT,
    EXECUTION_LIMIT,
    CANCELLED,
    JS_EXCEPTION,
    MISSING_FUNCTION,
    INVALID_FUNCTION_DECLARATION,
    INVALID_ARGUMENTS,
    NON_JSON_RESULT,
    CLOSED,
}

class QuickJsRuntimeException(
    val error: QuickJsRuntimeError,
    cause: Throwable? = null,
) : Exception(error.name, cause)

/** The host byte cap, distinct from JNI rejecting invalid argument JSON or arity. */
class QuickJsArgumentLimitException internal constructor() : IllegalArgumentException("Arguments exceed host limit")

class QuickJsNativeException(message: String) : RuntimeException(message)

/**
 * Owns one QuickJS-ng runtime for one installed extension version. Every evaluation and call is
 * serialized on the same dedicated thread; terminal execution failures discard the context and
 * the next operation recreates it from the saved verified module before serving the caller.
 */
class QuickJsRuntimeLane(
    label: String,
    private val limits: QuickJsRuntimeLimits,
) : Closeable {
    private val lifecycleLock = Any()
    @Volatile private var closed = false
    private val retirement = CompletableDeferred<Unit>()
    private val executor = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "tsuyomi-quickjs-$label").apply { isDaemon = true }
    }
    // Only the lane creates/destroys handles; publication and cancellation share lifecycleLock.
    private var nativeHandle = 0L
    private var verifiedModule: VerifiedModule? = null
    private val nextOperationArmedObserver = AtomicReference<(() -> Unit)?>(null)
    private val nextSubmissionCheckedObserver = AtomicReference<(() -> Unit)?>(null)
    private val nextHandleCreatedObserver = AtomicReference<(() -> Unit)?>(null)

    internal fun onNextOperationArmedForTest(observer: () -> Unit) {
        check(nextOperationArmedObserver.compareAndSet(null, observer)) { "An operation observer is already registered" }
    }

    internal fun onNextSubmissionCheckedForTest(observer: () -> Unit) {
        check(nextSubmissionCheckedObserver.compareAndSet(null, observer)) { "A submission observer is already registered" }
    }

    internal fun onNextHandleCreatedForTest(observer: () -> Unit) {
        check(nextHandleCreatedObserver.compareAndSet(null, observer)) { "A handle observer is already registered" }
    }

    suspend fun evaluateModule(source: ByteArray, filename: String) {
        require(source.isNotEmpty() && source.size <= 8 * 1024 * 1024) { "Invalid module source" }
        require(filename.matches(Regex("^[A-Za-z0-9._/-]+\\.mjs$"))) { "Invalid module filename" }
        val module = VerifiedModule(source.copyOf(), filename.encodeToByteArray())
        submit(onSuccess = { verifiedModule = module }) { handle ->
            QuickJsNative.evaluateModule(
                handle,
                module.source,
                module.filename,
            )
        }
    }

    suspend fun callJson(functionName: String, argumentsJson: String, requireOwnFunction: Boolean = false): String = withContext(Dispatchers.Default) {
        require(FUNCTION_NAME.matches(functionName)) { "Invalid function name" }
        val encodedArguments = argumentsJson.encodeToByteArray()
        if (encodedArguments.size > 8 * 1024 * 1024) throw QuickJsArgumentLimitException()
        val encodedFunction = functionName.encodeToByteArray()
        val output = submit { handle ->
            QuickJsNative.callJson(handle, encodedFunction, encodedArguments, requireOwnFunction)
        }
        output.decodeToString(throwOnInvalidSequence = true)
    }

    /** Inspect own data-property functions without executing extension functions/accessors. */
    suspend fun requireFunctions(names: Set<String>) {
        // The complete authenticated SourcePolicyV1 union contains 23 distinct exports; keep JNI in sync.
        require(names.size in 1..23 && names.all { FUNCTION_NAME.matches(it) })
        submit { handle -> QuickJsNative.requireFunctions(handle, names.toTypedArray()) }
    }

    private suspend fun <T> submit(onSuccess: () -> Unit = {}, operation: (Long) -> T): T =
        suspendCancellableCoroutine { continuation ->
            if (closed) {
                resumeClosed(continuation)
                return@suspendCancellableCoroutine
            }
            val cancellation = OperationCancellationTarget()
            continuation.invokeOnCancellation { cancellation.cancel() }
            nextSubmissionCheckedObserver.getAndSet(null)?.invoke()
            val submitted = synchronized(lifecycleLock) {
                if (closed) false else if (!continuation.isActive) true else {
                    cancellation.future = executor.submit task@ {
                        if (!continuation.isActive) return@task
                        try {
                            val handle = getOrRebuildHandle(cancellation)
                            prepareOperation(cancellation, handle)
                            val result = operation(handle)
                            synchronized(lifecycleLock) {
                                cancellation.finish()
                                onSuccess()
                            }
                            continuation.resumeWith(Result.success(result))
                        } catch (failure: Throwable) {
                            val interrupted = synchronized(lifecycleLock) {
                                val interrupted = cancellation.isInterrupted()
                                cancellation.activeHandle = 0L
                                interrupted
                            }
                            val mapped = when {
                                interrupted -> QuickJsRuntimeException(QuickJsRuntimeError.CANCELLED, failure)
                                failure is QuickJsNativeException -> mapNative(failure)
                                else -> failure
                            }
                            if (mapped is QuickJsRuntimeException && invalidatesContext(mapped.error) &&
                                (mapped.error != QuickJsRuntimeError.CANCELLED || interrupted)) discardContext()
                            if (continuation.isActive) continuation.resumeWith(Result.failure(mapped))
                        }
                    }
                    true
                }
            }
            if (!submitted) resumeClosed(continuation)
        }

    private fun <T> resumeClosed(continuation: CancellableContinuation<T>) {
        if (continuation.isActive) {
            continuation.resumeWith(Result.failure(QuickJsRuntimeException(QuickJsRuntimeError.CLOSED)))
        }
    }

    private fun getOrRebuildHandle(cancellation: OperationCancellationTarget): Long {
        synchronized(lifecycleLock) {
            cancellation.checkBeforePrepare()
            if (nativeHandle != 0L) return nativeHandle
        }
        val replacement = try {
            QuickJsNative.create(limits.maxMemoryBytes)
        } catch (error: LinkageError) {
            throw QuickJsRuntimeException(QuickJsRuntimeError.NATIVE_UNAVAILABLE, error)
        }
        try {
            nextHandleCreatedObserver.getAndSet(null)?.invoke()
            synchronized(lifecycleLock) {
                cancellation.checkBeforePrepare()
                nativeHandle = replacement
            }
            verifiedModule?.let { module ->
                prepareOperation(cancellation, replacement)
                QuickJsNative.evaluateModule(replacement, module.source, module.filename)
            }
            return replacement
        } catch (error: Throwable) {
            synchronized(lifecycleLock) {
                cancellation.activeHandle = 0L
                nativeHandle = 0L
            }
            QuickJsNative.close(replacement)
            throw error
        }
    }

    private fun prepareOperation(cancellation: OperationCancellationTarget, handle: Long) {
        synchronized(lifecycleLock) {
            cancellation.checkBeforePrepare()
            // JNI resets its flag here. A concurrent cancellation either prevents this reset
            // or signals the armed handle after it, including on the rebuild-to-call handoff.
            QuickJsNative.prepareOperation(handle, limits.maxExecutionWallTimeMs)
            cancellation.activeHandle = handle
        }
        nextOperationArmedObserver.getAndSet(null)?.invoke()
    }

    private fun discardContext() {
        val handle = synchronized(lifecycleLock) { nativeHandle.also { nativeHandle = 0L } }
        if (handle != 0L) QuickJsNative.close(handle)
    }

    /** Retire immediately; native destruction is queued behind the interrupted operation. */
    override fun close() {
        synchronized(lifecycleLock) {
            if (closed) return
            closed = true
            if (nativeHandle != 0L) QuickJsNative.cancel(nativeHandle)
            executor.execute {
                try {
                    discardContext()
                    verifiedModule = null
                    retirement.complete(Unit)
                } catch (failure: Throwable) {
                    retirement.completeExceptionally(failure)
                }
            }
            executor.shutdown()
        }
    }

    /** Retire and wait for native destruction, including during coroutine cleanup. */
    suspend fun closeAndAwait() {
        close()
        withContext(NonCancellable) { retirement.await() }
    }

    // All fields and operations below are protected by lifecycleLock.
    private inner class OperationCancellationTarget {
        var activeHandle = 0L
        var future: Future<*>? = null
        private var cancelled = false

        fun isInterrupted(): Boolean = activeHandle != 0L && (cancelled || closed)

        fun checkBeforePrepare() {
            if (cancelled || (closed && activeHandle != 0L)) throw QuickJsRuntimeException(QuickJsRuntimeError.CANCELLED)
            if (closed) throw QuickJsRuntimeException(QuickJsRuntimeError.CLOSED)
        }

        fun finish() {
            checkBeforePrepare()
            activeHandle = 0L
        }

        fun cancel() = synchronized(lifecycleLock) {
            cancelled = true
            if (activeHandle != 0L) QuickJsNative.cancel(activeHandle)
            future?.cancel(false)
        }
    }

    private data class VerifiedModule(
        val source: ByteArray,
        val filename: ByteArray,
    )

    private companion object {
        val FUNCTION_NAME = Regex("^[A-Za-z_$][A-Za-z0-9_$]{0,127}$")

        fun invalidatesContext(error: QuickJsRuntimeError): Boolean = when (error) {
            QuickJsRuntimeError.MISSING_FUNCTION,
            QuickJsRuntimeError.INVALID_FUNCTION_DECLARATION,
            QuickJsRuntimeError.INVALID_ARGUMENTS,
            QuickJsRuntimeError.NON_JSON_RESULT,
            QuickJsRuntimeError.CLOSED -> false
            else -> true
        }

        fun mapNative(error: QuickJsNativeException): QuickJsRuntimeException {
            val code = runCatching { QuickJsRuntimeError.valueOf(error.message.orEmpty()) }
                .getOrDefault(QuickJsRuntimeError.JS_EXCEPTION)
            return QuickJsRuntimeException(code, error)
        }
    }
}


private object QuickJsNative {
    init {
        System.loadLibrary("tsuyomi_quickjs")
    }

    external fun create(memoryLimitBytes: Long): Long
    external fun prepareOperation(nativeHandle: Long, wallTimeMillis: Int)
    external fun evaluateModule(
        nativeHandle: Long,
        source: ByteArray,
        filename: ByteArray,
    )
    external fun requireFunctions(nativeHandle: Long, names: Array<String>)
    external fun callJson(
        nativeHandle: Long,
        functionName: ByteArray,
        argumentsJson: ByteArray,
        requireOwnFunction: Boolean,
    ): ByteArray
    external fun cancel(nativeHandle: Long)
    external fun close(nativeHandle: Long)
}
