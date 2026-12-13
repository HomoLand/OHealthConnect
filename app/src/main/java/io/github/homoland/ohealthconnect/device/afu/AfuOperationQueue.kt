package io.github.homoland.ohealthconnect.device.afu

import java.util.ArrayDeque

/** Called on the session thread; a missing Android callback must terminate the queue. */
internal class AfuOperationQueue(
    private val schedule: (Long, () -> Unit) -> (() -> Unit),
    private val onError: (Exception) -> Unit,
) {
    enum class StartStatus { STARTED, BUSY, FAILED }

    private class Operation(
        val key: Any,
        val description: String,
        val start: () -> StartStatus,
        val done: () -> Unit,
    )
    private val pending = ArrayDeque<Operation>()
    private var active: Operation? = null
    private var cancelTimeout: (() -> Unit)? = null
    private var cancelBusyRetry: (() -> Unit)? = null
    private var busyRetries = 0
    private var closed = false

    fun enqueue(key: Any, description: String, start: () -> Boolean, done: () -> Unit = {}) {
        enqueueResult(
            key = key,
            description = description,
            start = { if (start()) StartStatus.STARTED else StartStatus.FAILED },
            done = done,
        )
    }

    fun enqueueResult(key: Any, description: String, start: () -> StartStatus, done: () -> Unit = {}) {
        if (closed) return
        if (pending.size + (if (active == null) 0 else 1) >= MAX_OPERATIONS) {
            fail(IllegalStateException("GATT queue capacity exceeded"))
            return
        }
        pending.add(Operation(key, description, start, done))
        drain()
    }

    fun complete(key: Any, success: Boolean) {
        val operation = active ?: return
        if (closed || operation.key != key) return
        cancelTimeout?.invoke()
        cancelTimeout = null
        cancelBusyRetry?.invoke()
        cancelBusyRetry = null
        busyRetries = 0
        active = null
        if (!success) {
            fail(IllegalStateException("GATT operation failed: ${operation.description}"))
            return
        }
        try {
            operation.done()
            drain()
        } catch (error: Exception) {
            fail(error)
        }
    }

    fun reset() {
        closed = false
        cancelTimeout?.invoke()
        cancelTimeout = null
        cancelBusyRetry?.invoke()
        cancelBusyRetry = null
        busyRetries = 0
        active = null
        pending.clear()
    }

    fun close() {
        closed = true
        cancelTimeout?.invoke()
        cancelTimeout = null
        cancelBusyRetry?.invoke()
        cancelBusyRetry = null
        busyRetries = 0
        active = null
        pending.clear()
    }

    private fun drain() {
        if (closed || active != null || pending.isEmpty()) return
        val operation = pending.removeFirst()
        active = operation
        busyRetries = 0
        cancelTimeout = schedule(OPERATION_TIMEOUT_MS) {
            if (active === operation) fail(IllegalStateException("GATT operation timeout: ${operation.description}"))
        }
        attemptStart(operation)
    }

    private fun attemptStart(operation: Operation) {
        if (closed || active !== operation) return
        try {
            when (operation.start()) {
                StartStatus.STARTED -> Unit
                StartStatus.BUSY -> {
                    if (busyRetries >= MAX_BUSY_RETRIES) {
                        fail(IllegalStateException("GATT operation busy: ${operation.description}"))
                        return
                    }
                    busyRetries++
                    cancelBusyRetry = schedule(RETRY_BUSY_MS) {
                        cancelBusyRetry = null
                        if (!closed && active === operation) {
                            attemptStart(operation)
                        }
                    }
                }
                StartStatus.FAILED -> fail(IllegalStateException("GATT operation could not start: ${operation.description}"))
            }
        } catch (error: Exception) {
            fail(error)
        }
    }

    private fun fail(error: Exception) {
        if (closed) return
        close()
        onError(error)
    }

    companion object {
        const val OPERATION_TIMEOUT_MS = 5_000L
        const val RETRY_BUSY_MS = 50L
        const val MAX_BUSY_RETRIES = 20
        const val MAX_OPERATIONS = 64
    }
}
