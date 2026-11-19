package com.kokoro.reader.util

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.util.concurrent.ConcurrentHashMap

/**
 * SingleFlightExecutor prevents duplicate concurrent executions of expensive operations
 * (such as neural TTS synthesis, voice preview generation, model initialization, or model downloads).
 *
 * Concurrent calls for the same key either share the in-flight result ([execute]) or
 * are dropped/guarded ([executeGuarded]).
 */
class SingleFlightExecutor {

    private val inFlight = ConcurrentHashMap<String, Deferred<Any?>>()
    private val mutex = Mutex()

    /**
     * Executes the given [block] for [key]. If an operation with the same [key] is
     * already running, this method suspends and returns the result of the in-flight
     * execution instead of launching a duplicate task.
     */
    @Suppress("UNCHECKED_CAST")
    suspend fun <T> execute(key: String, block: suspend () -> T): T {
        // Fast path check without lock
        inFlight[key]?.let {
            return (it as Deferred<T>).await()
        }

        var existingDeferred: Deferred<T>? = null
        val deferred = CompletableDeferred<T>()

        val isCaller = mutex.withLock {
            val existing = inFlight[key]
            if (existing != null) {
                existingDeferred = existing as Deferred<T>
                false
            } else {
                inFlight[key] = deferred as Deferred<Any?>
                true
            }
        }

        if (!isCaller) {
            return existingDeferred!!.await()
        }

        try {
            val result = block()
            deferred.complete(result)
            return result
        } catch (t: Throwable) {
            deferred.completeExceptionally(t)
            throw t
        } finally {
            mutex.withLock {
                inFlight.remove(key)
            }
        }
    }

    /**
     * Executes the given [block] only if no operation with [key] is currently in-flight.
     * If an operation is already in progress, this invocation is dropped immediately,
     * returning `null`.
     */
    suspend fun <T> executeGuarded(key: String, block: suspend () -> T): T? {
        val acquired = mutex.withLock {
            if (inFlight.containsKey(key)) {
                false
            } else {
                inFlight[key] = CompletableDeferred<Any?>()
                true
            }
        }

        if (!acquired) return null

        try {
            return block()
        } finally {
            mutex.withLock {
                inFlight.remove(key)
            }
        }
    }

    /**
     * Returns true if an operation with [key] is currently running.
     */
    fun isRunning(key: String): Boolean = inFlight.containsKey(key)

    /**
     * Clears all in-flight trackers.
     */
    fun clear() {
        inFlight.clear()
    }
}
