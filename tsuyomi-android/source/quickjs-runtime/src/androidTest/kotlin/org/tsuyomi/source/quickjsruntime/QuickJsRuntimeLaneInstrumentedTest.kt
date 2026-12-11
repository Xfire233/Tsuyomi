/*
 * SPDX-FileCopyrightText: 2026 Tsuyomi Contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package org.tsuyomi.source.quickjsruntime

import androidx.test.ext.junit.runners.AndroidJUnit4
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class QuickJsRuntimeLaneInstrumentedTest {
    @Test
    fun evaluatesModuleAndCallsExportedGlobalThroughOneNativeRuntimeLane() = runBlocking {
        QuickJsRuntimeLane("instrumentation", QuickJsRuntimeLimits(4L * 1024 * 1024, 1_000)).use { lane ->
            lane.evaluateModule(
                source = """
                    const api = { sum: (left, right) => left + right };
                    globalThis.tsuyomiExtension = api;
                    export default api;
                """.trimIndent().encodeToByteArray(),
                filename = "fixture.mjs",
            )

            assertEquals("5", lane.callJson("sum", "[2,3]"))
        }
    }

    @Test
    fun argumentByteCapAdmitsExactUtf8LimitAndRejectsOneExtraByte() = runBlocking {
        QuickJsRuntimeLane("argument-byte-limit", QuickJsRuntimeLimits(4L * 1024 * 1024, 5_000)).use { lane ->
            lane.evaluateModule("globalThis.tsuyomiExtension = {echo: value => value};".encodeToByteArray(), "echo.mjs")
            val value = "界😀"
            val prefix = "[\"$value\"]"
            val padding = 8 * 1024 * 1024 - prefix.encodeToByteArray().size
            val atLimit = prefix.padEnd(prefix.length + padding)
            assertEquals("\"$value\"", lane.callJson("echo", atLimit))

            try {
                lane.callJson("echo", "$atLimit ")
                throw AssertionError("Expected host argument byte cap")
            } catch (_: QuickJsArgumentLimitException) {
                // The serialized UTF-8 bytes, not the UTF-16 code units, determine admission.
            }
        }
    }

    @Test
    fun inspectsOwnCallableExportsWithoutInvokingFunctionsGettersOrProxyTraps() = runBlocking {
        val invalid = QuickJsRuntimeError.INVALID_FUNCTION_DECLARATION
        for ((definition, expected) in listOf(
            "{ parser: () => { calls++; return null; } }" to null,
            "Object.create(null)" to QuickJsRuntimeError.MISSING_FUNCTION,
            "{ get parser() { calls++; throw new Error('not a parser call'); } }" to invalid,
            "Object.create({parser: () => null})" to invalid,
            "{ parser: 42 }" to invalid,
            "{ parser: undefined }" to invalid,
            "{ parser: new Proxy(() => null, {apply() { calls++; return null; }}) }" to invalid,
            "new Proxy({parser: () => null}, {getOwnPropertyDescriptor() { calls++; return undefined; }})" to invalid,
        )) {
            QuickJsRuntimeLane("export-inspection", QuickJsRuntimeLimits(4L * 1024 * 1024, 1_000)).use { lane ->
                lane.evaluateModule("""
                    let calls = 0;
                    globalThis.tsuyomiExtension = $definition;
                    Object.defineProperty(globalThis.tsuyomiExtension, 'count', {value: () => calls});
                """.trimIndent().encodeToByteArray(), "exports.mjs")
                if (expected == null) {
                    lane.requireFunctions(setOf("parser"))
                } else {
                    expect(expected) { lane.requireFunctions(setOf("parser")) }
                    expect(expected) { lane.callJson("parser", "[]", requireOwnFunction = true) }
                }
                assertEquals("0", lane.callJson("count", "[]"))
                if (expected == null) assertEquals("null", lane.callJson("parser", "[]", requireOwnFunction = true))
            }
        }
    }

    @Test
    fun rejectsGlobalExportAccessorWithoutExecutingItAndPreservesLegacyCalls() = runBlocking {
        QuickJsRuntimeLane("global-export-accessor", QuickJsRuntimeLimits(4L * 1024 * 1024, 1_000)).use { lane ->
            lane.evaluateModule("""
                Object.defineProperty(globalThis, 'tsuyomiExtension', {get() { throw new Error('must not execute'); }});
            """.trimIndent().encodeToByteArray(), "accessor.mjs")
            expect(QuickJsRuntimeError.INVALID_FUNCTION_DECLARATION) { lane.requireFunctions(setOf("parser")) }
            expect(QuickJsRuntimeError.INVALID_FUNCTION_DECLARATION) { lane.callJson("parser", "[]", requireOwnFunction = true) }
            expect(QuickJsRuntimeError.JS_EXCEPTION) { lane.callJson("parser", "[]") }
        }
        QuickJsRuntimeLane("legacy-inspection", QuickJsRuntimeLimits(4L * 1024 * 1024, 1_000)).use { lane ->
            lane.evaluateModule("globalThis.tsuyomiExtension = Object.create({get sum() { return (a,b) => a+b; }});"
                .encodeToByteArray(), "legacy.mjs")
            assertEquals("5", lane.callJson("sum", "[2,3]"))
        }
    }

    @Test
    fun completeNativePolicyExportUnionPassesJniAndReplacementAccessorNeverExecutes() = runBlocking {
        val names = setOf("buildHomeRequestV2", "parseHomeV2", "parseAccountV1", "parseReadHistoryPageV1",
            "parseFavoritesPageV1", "parseFavoriteStateV1", "buildForumPageRequestV1", "parseForumPostResolutionV1", "parseForumPageV1",
            "getSearchDescriptorV1", "buildSearchRequestV1", "parseSearchStepV1", "classifyPage",
            "buildDetailRequest", "parseDetail", "buildDirectoryRequest", "parseDirectory", "buildChapterRequest", "parseChapter",
            "buildUpdateCheckV2Request", "parseUpdateCheckV2", "buildForumBoundaryRequestV1", "parseForumBoundaryV1")
        QuickJsRuntimeLane("complete-policy-exports", QuickJsRuntimeLimits(4L * 1024 * 1024, 1_000)).use { lane ->
            lane.evaluateModule(("globalThis.tsuyomiExtension = {" + names.joinToString(",") { "$it: () => null" } + "};")
                .encodeToByteArray(), "complete-policy.mjs")
            lane.requireFunctions(names)
            lane.evaluateModule("""
                Object.defineProperty(globalThis.tsuyomiExtension, 'parseUpdateCheckV2', {
                    get() { throw new Error('private response getter must never execute'); }
                });
            """.trimIndent().encodeToByteArray(), "replace-export.mjs")
            expect(QuickJsRuntimeError.INVALID_FUNCTION_DECLARATION) { lane.requireFunctions(names) }
        }
    }

    @Test
    fun evaluatesUnicodeScriptAndExtensionsThroughJni() = runBlocking {
        QuickJsRuntimeLane("unicode", QuickJsRuntimeLimits(4L * 1024 * 1024, 1_000)).use { lane ->
            lane.evaluateModule(
                source = """
                    globalThis.tsuyomiExtension = {
                        script: () => /\p{Script=Latin}/u.test("A") && !/\p{Script=Latin}/u.test("Ж"),
                        scriptExtensions: () => /\p{Script_Extensions=Latin}/u.test("A"),
                    };
                """.trimIndent().encodeToByteArray(),
                filename = "unicode.mjs",
            )

            assertEquals("true", lane.callJson("script", "[]"))
            assertEquals("true", lane.callJson("scriptExtensions", "[]"))
        }
    }

    @Test
    fun sourceIntrinsicsCannotEnableBlockingAtomicsWait() = runBlocking {
        QuickJsRuntimeLane("atomics-admission", QuickJsRuntimeLimits(4L * 1024 * 1024, 1_000)).use { lane ->
            lane.evaluateModule(
                source = """
                    globalThis.tsuyomiExtension = {
                        rejectsBlocking: () => {
                            if (typeof Atomics === "undefined" || typeof SharedArrayBuffer === "undefined") return true;
                            const values = new Int32Array(new SharedArrayBuffer(4));
                            try {
                                Atomics.wait(values, 0, 0, 0);
                                return false;
                            } catch (error) {
                                return error instanceof TypeError;
                            }
                        },
                    };
                """.trimIndent().encodeToByteArray(),
                filename = "atomics-admission.mjs",
            )
            assertEquals("true", lane.callJson("rejectsBlocking", "[]"))
        }
    }

    @Test
    fun resetsContextAfterTimedOutExecution() = runBlocking {
        QuickJsRuntimeLane("timeout", QuickJsRuntimeLimits(4L * 1024 * 1024, 100)).use { lane ->
            lane.evaluateModule(resetFixtureModule(), "timeout.mjs")
            val failure = try {
                lane.callJson("poisonAndSpin", "[]")
                throw AssertionError("Expected QuickJS execution timeout")
            } catch (error: QuickJsRuntimeException) {
                error
            }
            assertEquals(QuickJsRuntimeError.EXECUTION_LIMIT, failure.error)
            assertEquals("\"clean\"", lane.callJson("state", "[]"))
        }
    }

    @Test
    fun resetsContextAfterCancelledExecution() = runBlocking {
        QuickJsRuntimeLane("cancellation", QuickJsRuntimeLimits(4L * 1024 * 1024, 1_000)).use { lane ->
            lane.evaluateModule(resetFixtureModule(), "cancellation.mjs")
            val operationArmed = CompletableDeferred<Unit>()
            lane.onNextOperationArmedForTest { operationArmed.complete(Unit) }
            val invocation = async { lane.callJson("poisonAndSpin", "[]") }
            operationArmed.await()
            invocation.cancelAndJoin()

            assertEquals("\"clean\"", lane.callJson("state", "[]"))
        }
    }

    @Test
    fun cancellationDoesNotInterruptTheNextSerialOperation() = runBlocking {
        QuickJsRuntimeLane("late-cancellation", QuickJsRuntimeLimits(4L * 1024 * 1024, 1_000)).use { lane ->
            lane.evaluateModule(resetFixtureModule(), "late-cancellation.mjs")
            val operationArmed = CompletableDeferred<Unit>()
            lane.onNextOperationArmedForTest { operationArmed.complete(Unit) }
            val firstInvocation = async { lane.callJson("poisonAndSpin", "[]") }
            operationArmed.await()

            firstInvocation.cancel()
            assertEquals("\"clean\"", lane.callJson("state", "[]"))
            firstInvocation.join()
        }
    }

    @Test
    fun closesDuringCancelledExecutionWithoutLeavingANativeHandleUsable() = runBlocking {
        val lane = QuickJsRuntimeLane("close", QuickJsRuntimeLimits(4L * 1024 * 1024, 1_000))
        try {
            lane.evaluateModule(resetFixtureModule(), "close.mjs")
            val operationArmed = CompletableDeferred<Unit>()
            lane.onNextOperationArmedForTest { operationArmed.complete(Unit) }
            val invocation = async {
                try {
                    lane.callJson("poisonAndSpin", "[]")
                    throw AssertionError("Expected QuickJS cancellation during close")
                } catch (error: QuickJsRuntimeException) {
                    error
                }
            }
            operationArmed.await()
            val queuedInvocation = async {
                try {
                    lane.callJson("state", "[]")
                    throw AssertionError("Expected a closed lane for the queued operation")
                } catch (error: QuickJsRuntimeException) {
                    error
                }
            }
            lane.close()
            assertEquals(QuickJsRuntimeError.CANCELLED, withTimeout(5_000) { invocation.await() }.error)
            assertEquals(QuickJsRuntimeError.CLOSED, withTimeout(5_000) { queuedInvocation.await() }.error)

            val failure = try {
                lane.callJson("state", "[]")
                throw AssertionError("Expected a closed lane")
            } catch (error: QuickJsRuntimeException) {
                error
            }
            assertEquals(QuickJsRuntimeError.CLOSED, failure.error)
        } finally {
            lane.close()
        }
    }

    @Test
    fun returnsClosedWhenCloseWinsTheSubmissionRace() = runBlocking {
        val lane = QuickJsRuntimeLane("submission-race", QuickJsRuntimeLimits(4L * 1024 * 1024, 1_000))
        val submissionChecked = CountDownLatch(1)
        val continueSubmission = CountDownLatch(1)
        try {
            lane.onNextSubmissionCheckedForTest {
                submissionChecked.countDown()
                check(continueSubmission.await(5, TimeUnit.SECONDS)) { "Timed out waiting to continue submission" }
            }
            val invocation = async(Dispatchers.Default) {
                try {
                    lane.callJson("state", "[]")
                    throw AssertionError("Expected a closed lane")
                } catch (error: QuickJsRuntimeException) {
                    error
                }
            }
            assertTrue("Submission did not reach the close race seam", submissionChecked.await(5, TimeUnit.SECONDS))

            lane.close()
            continueSubmission.countDown()

            assertEquals(
                QuickJsRuntimeError.CLOSED,
                withTimeout(5_000) { invocation.await() }.error,
            )
        } finally {
            continueSubmission.countDown()
            lane.close()
        }
    }

    @Test
    fun cancellationSurvivesReplacementCreationReplayAndFinalPreparation() = runBlocking {
        for (boundary in listOf("created", "replay-armed", "call-armed")) {
            val lane = QuickJsRuntimeLane(boundary, QuickJsRuntimeLimits(4L * 1024 * 1024, 5_000))
            val reached = CompletableDeferred<Unit>()
            val release = CountDownLatch(1)
            val pause = {
                reached.complete(Unit)
                check(release.await(5, TimeUnit.SECONDS)) { "Timed out holding $boundary" }
            }
            try {
                lane.evaluateModule(resetFixtureModule(), "handoff.mjs")
                expect(QuickJsRuntimeError.JS_EXCEPTION) { lane.callJson("fail", "[]") }
                when (boundary) {
                    "created" -> lane.onNextHandleCreatedForTest(pause)
                    "replay-armed" -> lane.onNextOperationArmedForTest(pause)
                    else -> lane.onNextOperationArmedForTest { lane.onNextOperationArmedForTest(pause) }
                }
                val cancelled = async { lane.callJson("state", "[]") }
                withTimeout(5_000) { reached.await() }
                cancelled.cancelAndJoin()
                val fresh = CompletableDeferred<Unit>()
                lane.onNextHandleCreatedForTest { fresh.complete(Unit) }
                release.countDown()
                assertEquals("\"clean\"", withTimeout(5_000) { lane.callJson("state", "[]") })
                assertTrue("Cancelled $boundary runtime was reused", fresh.isCompleted)
            } finally {
                release.countDown()
                lane.closeAndAwait()
            }
        }
    }

    @Test
    fun closeReturnsWhileArmedReplayIsHeldAndExplicitWaitersJoinNativeDestruction() = runBlocking {
        val lane = QuickJsRuntimeLane("retire-replay", QuickJsRuntimeLimits(4L * 1024 * 1024, 5_000))
        val reached = CompletableDeferred<Unit>()
        val release = CountDownLatch(1)
        try {
            lane.evaluateModule(resetFixtureModule(), "retire.mjs")
            expect(QuickJsRuntimeError.JS_EXCEPTION) { lane.callJson("fail", "[]") }
            lane.onNextOperationArmedForTest {
                reached.complete(Unit)
                check(release.await(5, TimeUnit.SECONDS)) { "Timed out holding replay" }
            }
            val active = async {
                try {
                    lane.callJson("state", "[]")
                    throw AssertionError("Expected cancelled replay")
                } catch (failure: QuickJsRuntimeException) {
                    failure
                }
            }
            withTimeout(5_000) { reached.await() }
            lane.close()
            expect(QuickJsRuntimeError.CLOSED) { lane.requireFunctions(setOf("state")) }
            val firstWaiter = async(start = CoroutineStart.UNDISPATCHED) { lane.closeAndAwait() }
            val secondWaiter = async(start = CoroutineStart.UNDISPATCHED) { lane.closeAndAwait() }
            assertFalse("Close must not complete the held operation", active.isCompleted)
            assertFalse("First waiter returned before lane could destroy its handle", firstWaiter.isCompleted)
            assertFalse("Repeated wait did not join the same retirement", secondWaiter.isCompleted)
            secondWaiter.cancel()
            assertFalse("Cancelled waiter must still await destruction", secondWaiter.isCompleted)
            release.countDown()
            withTimeout(5_000) {
                val failure = active.await()
                assertEquals(QuickJsRuntimeError.CANCELLED, failure.error)
                assertEquals("Cancellation must reach JNI replay before the next preparation",
                    "CANCELLED", (failure.cause as? QuickJsNativeException)?.message)
                firstWaiter.await()
                secondWaiter.join()
            }
        } finally {
            release.countDown()
            lane.closeAndAwait()
        }
    }

    private suspend fun expect(expected: QuickJsRuntimeError, action: suspend () -> Any?) {
        try {
            action()
            throw AssertionError("Expected $expected")
        } catch (error: QuickJsRuntimeException) {
            assertEquals(expected, error.error)
        }
    }

    private fun resetFixtureModule(): ByteArray = """
        globalThis.extensionState = "clean";
        globalThis.tsuyomiExtension = {
            poisonAndSpin: () => {
                globalThis.extensionState = "poisoned";
                while (true) {}
            },
            fail: () => { throw new Error('force context rebuild'); },
            state: () => globalThis.extensionState,
        };
    """.trimIndent().encodeToByteArray()
 }
