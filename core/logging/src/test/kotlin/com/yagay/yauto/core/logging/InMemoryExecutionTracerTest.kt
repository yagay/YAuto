package com.yagay.yauto.core.logging

import com.yagay.yauto.core.model.ExecutionId
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Test

class InMemoryExecutionTracerTest {
    @Test
    fun `ring buffer keeps newest events without copy on write semantics`() = runBlocking {
        val tracer = InMemoryExecutionTracer(maxEvents = 3)
        repeat(5) { index ->
            tracer.record(
                TraceEvent(
                    executionId = ExecutionId("e$index"),
                    kind = TraceKind.MESSAGE,
                    timestampEpochMs = index.toLong(),
                    message = "m$index",
                )
            )
        }

        assertEquals(listOf("m2", "m3", "m4"), tracer.snapshot().map { it.message })
        assertEquals(listOf("m3"), tracer.snapshot(ExecutionId("e3")).map { it.message })
        val snapshot = tracer.snapshot()
        tracer.clear()
        assertEquals(3, snapshot.size)
        assertEquals(emptyList<TraceEvent>(), tracer.snapshot())
    }
    @Test
    fun `zero capacity discards events`() = runBlocking {
        val tracer = InMemoryExecutionTracer(maxEvents = 0)
        tracer.record(TraceEvent(ExecutionId("zero"), kind = TraceKind.MESSAGE,
            timestampEpochMs = 0L, message = "ignored"))
        assertEquals(emptyList<TraceEvent>(), tracer.snapshot())
    }
}
