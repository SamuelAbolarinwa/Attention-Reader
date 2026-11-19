package com.kokoro.reader.util

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.atomic.AtomicInteger

class SingleFlightExecutorTest {

    @Test
    fun testConcurrentCallsShareSingleExecution() = runBlocking {
        val executor = SingleFlightExecutor()
        val executionCounter = AtomicInteger(0)
        val enteredGate1 = CompletableDeferred<Unit>()
        val releaseGate1 = CompletableDeferred<Unit>()
        val job2Started = CompletableDeferred<Unit>()

        val job1 = async(Dispatchers.Default) {
            executor.execute("expensive_task") {
                enteredGate1.complete(Unit)
                releaseGate1.await()
                executionCounter.incrementAndGet()
                "result_success"
            }
        }

        // Wait until job1 has acquired lock and entered the block
        enteredGate1.await()
        assertTrue("Task should be reported as running", executor.isRunning("expensive_task"))

        val job2 = async(Dispatchers.Default) {
            job2Started.complete(Unit)
            executor.execute("expensive_task") {
                executionCounter.incrementAndGet()
                "duplicate_run"
            }
        }

        job2Started.await()
        delay(50) // Ensure job2 has called execute() and suspended waiting for job1

        // Now release job1
        releaseGate1.complete(Unit)

        val res1 = job1.await()
        val res2 = job2.await()

        assertEquals("result_success", res1)
        assertEquals("result_success", res2)
        assertEquals("Block should only execute once across concurrent callers", 1, executionCounter.get())
        assertFalse(executor.isRunning("expensive_task"))
    }

    @Test
    fun testExecuteGuardedDropsDuplicateConcurrentCalls() = runBlocking {
        val executor = SingleFlightExecutor()
        val executionCounter = AtomicInteger(0)
        val enteredGate = CompletableDeferred<Unit>()
        val releaseGate = CompletableDeferred<Unit>()

        val job1 = async(Dispatchers.Default) {
            executor.executeGuarded("button_click") {
                enteredGate.complete(Unit)
                releaseGate.await()
                executionCounter.incrementAndGet()
                "done"
            }
        }

        enteredGate.await()
        assertTrue(executor.isRunning("button_click"))

        // Duplicate call while job1 is in-flight must be dropped (returns null)
        val dropResult = executor.executeGuarded("button_click") {
            executionCounter.incrementAndGet()
            "duplicate"
        }

        assertNull("Concurrent guarded execution must return null", dropResult)

        // Let job1 finish
        releaseGate.complete(Unit)
        val res1 = job1.await()

        assertEquals("done", res1)
        assertEquals(1, executionCounter.get())
        assertFalse(executor.isRunning("button_click"))
    }

    @Test
    fun testSubsequentCallsExecuteAfterCompletion() = runBlocking {
        val executor = SingleFlightExecutor()
        var counter = 0

        val res1 = executor.execute("sequential") {
            counter++
            "run1"
        }
        assertEquals("run1", res1)
        assertEquals(1, counter)

        val res2 = executor.execute("sequential") {
            counter++
            "run2"
        }
        assertEquals("run2", res2)
        assertEquals(2, counter)
    }
}
