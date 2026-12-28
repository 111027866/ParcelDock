package com.crola.pickup.hook

import java.lang.ref.WeakReference
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

/** No text scanning, JSON parsing or synchronous fallback on the caller's thread. */
internal class PddResponseQueue {
    private val worker = ThreadPoolExecutor(
        1, 1, 20, TimeUnit.SECONDS, ArrayBlockingQueue(6),
        { task -> Thread(task, "pickup-responses").apply { isDaemon = true } },
        ThreadPoolExecutor.DiscardOldestPolicy(),
    ).apply { allowCoreThreadTimeOut(true) }
    private val previous = AtomicReference<WeakReference<String>>()

    fun offer(body: String, consume: (String) -> Unit) {
        if (body.length !in 12..1_500_000) return
        // Wrapper and parser often receive the same immutable instance. Avoid hashing entire bodies.
        if (previous.getAndSet(WeakReference(body))?.get() === body) return
        worker.execute {
            try {
                consume(body)
            } catch (_: Exception) {
                // Passive parsing cannot interfere with the host app.
            }
        }
    }
}
