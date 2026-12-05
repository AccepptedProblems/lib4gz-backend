package com.example.lib4gz.fisher.live

import jakarta.websocket.RemoteEndpoint
import jakarta.websocket.Session
import org.springframework.web.socket.CloseStatus
import org.springframework.web.socket.TextMessage
import org.springframework.web.socket.WebSocketSession
import org.springframework.web.socket.adapter.NativeWebSocketSession
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.Executor
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

/**
 * One connection's sends. [send] queues and returns at once; a thread of [senders] writes the queue in
 * order, one write at a time, so the caller never waits on a slow or dead client. A queue holding more
 * than [maxQueuedChars] drops the connection. A write that cannot get through is cut by the
 * container's blocking send timeout, set per session by the handler, and drops the connection too.
 *
 * One pass of a sender writes every message queued by then into Tomcat's batch, one frame each, and flushes
 * it before it lets go: the messages that queued while the last write was in flight leave in one socket write
 * instead of one each, and none waits for more to come. Tomcat flushes a batch only when told to or when it
 * closes the session, so the batch is on only inside a pass: a frame Tomcat sends by itself (the answer to a
 * ping) waits at most until the pass ends. A pass flushes before it closes, so a failed flush is a failed write.
 *
 * Spring's `ConcurrentWebSocketSessionDecorator` is not used: the thread that finds its queue idle
 * writes the message itself, so a room's thread would block on the first slow client it sends to.
 */
class Outbox(
    private val session: WebSocketSession,
    private val senders: Executor,
    private val maxQueuedChars: Int
) {
    private val queue = ConcurrentLinkedQueue<String>()
    private val queuedChars = AtomicInteger()
    private val draining = AtomicBoolean()
    private val closeWith = AtomicReference<CloseStatus?>(null)
    private val closeSent = AtomicBoolean()
    private val lastWords = AtomicReference<CloseStatus?>(null)

    /** The container's endpoint of [session], whose batch a pass fills and flushes; none outside Tomcat (tests). */
    private val remote: RemoteEndpoint.Basic? by lazy {
        (session as? NativeWebSocketSession)?.let { runCatching { it.getNativeSession(Session::class.java)?.basicRemote }.getOrNull() }
    }

    /** True once a close was asked for, or the connection closed: nothing more is sent or read. */
    val closing: Boolean get() = closeWith.get() != null

    fun send(text: String): Boolean {
        if (closing || lastWords.get() != null) return false
        if (queuedChars.addAndGet(text.length) > maxQueuedChars) {
            close(CloseStatus(LiveProtocol.SILENT, "Your connection fell too far behind."))
            return false
        }
        queue.offer(text)
        schedule()
        return true
    }

    /** Drops what is queued and closes with [status], on a sender thread. Only the first call counts. */
    fun close(status: CloseStatus) {
        if (closeWith.compareAndSet(null, status)) schedule()
    }

    /**
     * Closes with [status] once everything queued before it is sent; nothing queued after it is. Only the
     * first close of either kind counts.
     */
    fun closeWhenSent(status: CloseStatus) {
        if (closing || !lastWords.compareAndSet(null, status)) return
        queue.offer(CLOSE_MARK)
        schedule()
    }

    /** The connection is closed already: drop what is queued and refuse further sends. */
    fun closed() {
        closeSent.set(true)
        closeWith.compareAndSet(null, CloseStatus.NORMAL)
        queue.clear()
    }

    private fun schedule() {
        if (!draining.compareAndSet(false, true)) return
        try {
            senders.execute(::drain)
        } catch (e: RejectedExecutionException) {
            draining.set(false)   // the server is shutting down
        }
    }

    private fun drain() {
        val batch = remote
        try {
            batch?.batchingAllowed = true
            while (true) {
                val status = closeWith.get()
                if (status != null) {
                    queue.clear()
                    batch?.batchingAllowed = false   // flushes what this pass wrote before the close frame
                    closeOnce(status)
                    return
                }
                val next = queue.poll() ?: break
                if (next === CLOSE_MARK) {
                    closeWith.compareAndSet(null, lastWords.get())
                    continue
                }
                try {
                    session.sendMessage(TextMessage(next))
                } finally {
                    queuedChars.addAndGet(-next.length)
                }
            }
            batch?.batchingAllowed = false   // flushes: nothing is held back waiting for more
        } catch (e: Exception) {
            // A write or a flush that failed. Tomcat has closed the session itself; no batch is flushed again.
            closeWith.compareAndSet(null, CloseStatus(LiveProtocol.SILENT, "Your connection stopped answering."))
            queue.clear()
            closeOnce(closeWith.get()!!)
            return
        } finally {
            draining.set(false)
        }
        // A send or a close that came after the last poll found the queue still draining.
        if (queue.isNotEmpty() || closing) schedule()
    }

    private fun closeOnce(status: CloseStatus) {
        if (!closeSent.compareAndSet(false, true)) return
        try {
            session.close(status)
        } catch (e: Exception) {
            // Already gone: the container reports the close either way.
        }
    }

    private companion object {
        /** [closeWhenSent]'s place in the queue, told apart by identity; it counts no characters. */
        val CLOSE_MARK = String(CharArray(0))
    }
}
