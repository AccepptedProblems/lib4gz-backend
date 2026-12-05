package com.example.lib4gz.fisher.live

import jakarta.websocket.RemoteEndpoint
import jakarta.websocket.Session
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.mockito.ArgumentMatchers.any
import org.mockito.ArgumentMatchers.anyBoolean
import org.mockito.ArgumentMatchers.argThat
import org.mockito.Mockito.doAnswer
import org.mockito.Mockito.doThrow
import org.mockito.Mockito.mock
import org.mockito.Mockito.timeout
import org.mockito.Mockito.verify
import org.mockito.Mockito.`when`
import org.springframework.web.socket.CloseStatus
import org.springframework.web.socket.TextMessage
import org.springframework.web.socket.adapter.NativeWebSocketSession
import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

/**
 * A client that does not take its writes, which a real socket cannot show on demand. The session's container endpoint
 * is [Socket], which batches as Tomcat does: with batching on a frame waits in the batch until batching is turned off
 * or the session closes.
 */
class FisherLiveOutboxTest {

    private val senders = Executors.newCachedThreadPool()
    private val session: NativeWebSocketSession = mock(NativeWebSocketSession::class.java)
    private val remote: RemoteEndpoint.Basic = mock(RemoteEndpoint.Basic::class.java)
    private val socket = Socket()
    private val stuck = CountDownLatch(1)
    private val entered = CountDownLatch(1)
    private val written = LinkedBlockingQueue<String>()

    @BeforeEach
    fun connect() {
        val native = mock(Session::class.java)
        `when`(session.getNativeSession(Session::class.java)).thenReturn(native)
        `when`(native.basicRemote).thenReturn(remote)
        doAnswer { socket.batching(it.arguments[0] as Boolean); null }.`when`(remote).setBatchingAllowed(anyBoolean())
        doAnswer { socket.frame((it.arguments[0] as TextMessage).payload); null }.`when`(session).sendMessage(any())
        doAnswer { socket.frame("close ${(it.arguments[0] as CloseStatus).code}"); null }.`when`(session).close(any())
    }

    @AfterEach
    fun tearDown() {
        stuck.countDown()
        senders.shutdownNow()
    }

    /** Each socket write, as the frames it carried. A flush can be held up, as a slow client holds up a real one. */
    private class Socket {
        val writes = LinkedBlockingQueue<List<String>>()
        val flushing = LinkedBlockingQueue<Unit>()
        @Volatile var holdFlush: CountDownLatch? = null
        @Volatile var failFlush = false
        @Volatile var on = false
        private val batch = ArrayList<String>()

        @Synchronized fun frame(f: String) {
            if (f.startsWith("close") && on) {
                on = false   // Tomcat's close turns batching off, which flushes, before the close frame
                if (batch.isNotEmpty()) writes.add(batch.toList())
                batch.clear()
            }
            if (on) batch.add(f) else writes.add(listOf(f))
        }

        fun batching(allowed: Boolean) {
            val was = on
            on = allowed
            if (!was || allowed) return
            flushing.add(Unit)
            holdFlush?.await(10, TimeUnit.SECONDS)
            if (failFlush) throw IOException("timed out")
            synchronized(this) {
                if (batch.isNotEmpty()) writes.add(batch.toList())
                batch.clear()
            }
        }

        fun nextWrite(): List<String> = writes.poll(5, TimeUnit.SECONDS) ?: throw AssertionError("Nothing written")
    }

    private fun stuckClient() {
        doAnswer {
            entered.countDown()
            stuck.await(10, TimeUnit.SECONDS)
            written.add((it.arguments[0] as TextMessage).payload)
            null
        }.`when`(session).sendMessage(any())
    }

    @Test
    fun `a send returns at once while the client takes nothing, and the writes keep their order`() {
        stuckClient()
        val outbox = Outbox(session, senders, 1_000)

        val started = System.nanoTime()
        assertThat(outbox.send("a")).isTrue()
        assertThat(outbox.send("b")).isTrue()
        assertThat(outbox.send("c")).isTrue()
        assertThat(TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started)).isLessThan(1_000)
        assertThat(written).isEmpty()

        stuck.countDown()
        assertThat(listOf(next(), next(), next())).containsExactly("a", "b", "c")
    }

    @Test
    fun `a queue past its limit drops the connection`() {
        stuckClient()
        val outbox = Outbox(session, senders, 10)

        assertThat(outbox.send("12345")).isTrue()
        assertThat(outbox.send("123456")).isFalse()
        assertThat(outbox.closing).isTrue()
        assertThat(outbox.send("1")).isFalse()

        stuck.countDown()
        verify(session, timeout(5_000)).close(argThat { it.code == LiveProtocol.SILENT })
    }

    @Test
    fun `a write that fails drops the connection`() {
        doThrow(IOException("timed out")).`when`(session).sendMessage(any())
        val outbox = Outbox(session, senders, 1_000)

        outbox.send("a")
        verify(session, timeout(5_000)).close(argThat { it.code == LiveProtocol.SILENT })
        assertThat(outbox.send("b")).isFalse()
    }

    @Test
    fun `a close drops what is still queued and closes once`() {
        stuckClient()
        val outbox = Outbox(session, senders, 1_000)

        outbox.send("a")
        outbox.send("b")
        assertThat(entered.await(5, TimeUnit.SECONDS)).isTrue()   // "a" is being written
        outbox.close(CloseStatus(LiveProtocol.REFUSED, "No"))
        outbox.close(CloseStatus(LiveProtocol.NOT_UNDERSTOOD, "No"))
        stuck.countDown()

        verify(session, timeout(5_000)).close(CloseStatus(LiveProtocol.REFUSED, "No"))
        assertThat(next()).isEqualTo("a")
        assertThat(written.poll(200, TimeUnit.MILLISECONDS)).isNull()
        verify(session, timeout(1_000).times(1)).close(any())
    }

    @Test
    fun `a close when sent writes what was queued before it, then closes, and takes nothing after it`() {
        stuckClient()
        val outbox = Outbox(session, senders, 1_000)

        outbox.send("a")
        outbox.send("b")
        outbox.closeWhenSent(CloseStatus(LiveProtocol.REFUSED, "Over"))
        assertThat(outbox.send("c")).isFalse()
        outbox.closeWhenSent(CloseStatus(LiveProtocol.ROOM_CLOSED, "No"))
        stuck.countDown()

        assertThat(listOf(next(), next())).containsExactly("a", "b")
        verify(session, timeout(5_000)).close(CloseStatus(LiveProtocol.REFUSED, "Over"))
        assertThat(written.poll(200, TimeUnit.MILLISECONDS)).isNull()
        verify(session, timeout(1_000).times(1)).close(any())
        assertThat(outbox.closing).isTrue()
    }

    @Test
    fun `a lone message leaves at once in a write of its own, and the batch is off between passes`() {
        val outbox = Outbox(session, senders, 1_000)

        outbox.send("reveal")
        assertThat(socket.nextWrite()).containsExactly("reveal")
        assertThat(socket.on).isFalse()
        outbox.send("next")
        assertThat(socket.nextWrite()).containsExactly("next")
    }

    @Test
    fun `messages queued while a write is held up leave together, in order, in one write`() {
        socket.holdFlush = CountDownLatch(1)
        val outbox = Outbox(session, senders, 1_000)

        outbox.send("a")
        assertThat(socket.flushing.poll(5, TimeUnit.SECONDS)).isNotNull()   // "a" is being written
        listOf("b", "c", "d", "e").forEach { outbox.send(it) }
        socket.holdFlush!!.countDown()

        assertThat(socket.nextWrite()).containsExactly("a")
        assertThat(socket.nextWrite()).containsExactly("b", "c", "d", "e")
        assertThat(socket.writes.poll(200, TimeUnit.MILLISECONDS)).isNull()
    }

    @Test
    fun `a close when sent after a batch flushes the batch, then sends the close frame`() {
        socket.holdFlush = CountDownLatch(1)
        val outbox = Outbox(session, senders, 1_000)

        outbox.send("a")
        assertThat(socket.flushing.poll(5, TimeUnit.SECONDS)).isNotNull()
        outbox.send("b")
        outbox.send("ended")
        outbox.closeWhenSent(CloseStatus(LiveProtocol.REFUSED, "Over"))
        socket.holdFlush!!.countDown()

        assertThat(socket.nextWrite()).containsExactly("a")
        assertThat(socket.nextWrite()).containsExactly("b", "ended")
        assertThat(socket.nextWrite()).containsExactly("close ${LiveProtocol.REFUSED}")
    }

    @Test
    fun `a flush that fails drops the connection like a failed write`() {
        socket.failFlush = true
        val outbox = Outbox(session, senders, 1_000)

        outbox.send("a")
        verify(session, timeout(5_000)).close(argThat { it.code == LiveProtocol.SILENT })
        assertThat(outbox.closing).isTrue()
        assertThat(outbox.send("b")).isFalse()
    }

    private fun next(): String = written.poll(5, TimeUnit.SECONDS) ?: throw AssertionError("Nothing written")
}
