package com.example.lib4gz.fisher.live

import org.slf4j.LoggerFactory
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.Executor
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.atomic.AtomicBoolean

/**
 * A room's thread of work: tasks run one at a time, in the order [post] took them, on a thread of a pool
 * shared by every room. A room with nothing to do holds no thread. After [BATCH] tasks it gives its thread
 * back and queues again, so one busy room cannot starve the others. A task that throws is logged and the
 * next one runs.
 */
class SerialQueue(private val pool: Executor) {
    private val tasks = ConcurrentLinkedQueue<Runnable>()
    private val scheduled = AtomicBoolean()

    /** Never blocks. */
    fun post(task: Runnable) {
        tasks.offer(task)
        schedule()
    }

    private fun schedule() {
        if (!scheduled.compareAndSet(false, true)) return
        try {
            pool.execute(::drain)
        } catch (e: RejectedExecutionException) {
            scheduled.set(false)   // the server is shutting down
        }
    }

    private fun drain() {
        try {
            for (i in 0 until BATCH) {
                val task = tasks.poll() ?: break
                try {
                    task.run()
                } catch (e: Throwable) {
                    log.error("A Tangerine Fisher room's task failed", e)
                }
            }
        } finally {
            scheduled.set(false)
        }
        // A task posted after the last poll found the queue still scheduled.
        if (tasks.isNotEmpty()) schedule()
    }

    private companion object {
        const val BATCH = 64
        val log = LoggerFactory.getLogger(SerialQueue::class.java)
    }
}
