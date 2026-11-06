/*
 * SPDX-FileCopyrightText: 2026 Tsuyomi Contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package org.tsuyomi.core.network

import java.io.IOException
import org.junit.Assert.*
import org.junit.Test

class SourceReadTraceTest {
    @Test fun failureReportsHostFramesWithoutExceptionMessageOrForeignFrames() {
        val events = mutableListOf<SourceReadTrace.Event>()
        val trace = SourceReadTrace.Handle.root(1, SourceReadTrace.Operation.CHAPTER, events::add)
        val failure = IOException("https://private.example/path?token=secret Cookie: session=secret")
        failure.stackTrace = arrayOf(
            StackTraceElement("org.tsuyomi.core.network.Reader", "read", "Reader.kt", 42),
            StackTraceElement("untrusted.Script", "token=secret", "secret.js", 1),
        )
        trace.target("media.example")
        trace.connection(SourceReadTrace.Protocol.HTTP_2, reused = true)
        trace.begin(SourceReadTrace.Stage.BODY_READ)
        trace.failure(failure)
        trace.cleanup(owned = true, open = null)
        val event = events.first { it.outcome == SourceReadTrace.Outcome.FAIL }
        assertEquals("java.io.IOException", event.exceptionClass)
        assertEquals(listOf("org.tsuyomi.core.network.Reader.read:42"), event.frames)
        assertEquals("media.example", event.host)
        assertEquals(SourceReadTrace.Protocol.HTTP_2, event.protocol)
        assertEquals(true, event.reusedConnection)
        assertEquals(SourceReadTrace.Stage.BODY_READ, events.last().firstStage)
        assertEquals(SourceReadTrace.Reason.IO, events.last().firstReason)
        assertFalse(events.toString().contains("secret"))
        assertFalse(events.toString().contains("private.example"))
    }

    @Test fun invalidHostCannotPutAPathOrCredentialIntoTrace() {
        val events = mutableListOf<SourceReadTrace.Event>()
        val trace = SourceReadTrace.Handle.root(2, SourceReadTrace.Operation.DETAIL, events::add)
        trace.target("https://example.test/path?token=secret")
        trace.begin(SourceReadTrace.Stage.NATIVE_VALIDATION)
        assertNull(events.single().host)
    }
}
