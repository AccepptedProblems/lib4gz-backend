package com.example.lib4gz.fisher.live

import com.example.lib4gz.common.config.security.JwtProvider
import com.example.lib4gz.courses.service.EnrollmentService
import com.example.lib4gz.fisher.service.FisherProperties
import org.slf4j.LoggerFactory
import org.springframework.beans.factory.DisposableBean
import org.springframework.http.HttpStatus
import org.springframework.http.server.ServerHttpRequest
import org.springframework.http.server.ServerHttpResponse
import org.springframework.http.server.ServletServerHttpRequest
import org.springframework.web.socket.BinaryMessage
import org.springframework.web.socket.CloseStatus
import org.springframework.web.socket.PongMessage
import org.springframework.web.socket.TextMessage
import org.springframework.web.socket.WebSocketHandler
import org.springframework.web.socket.WebSocketMessage
import org.springframework.web.socket.WebSocketSession
import org.springframework.web.socket.adapter.NativeWebSocketSession
import org.springframework.web.socket.server.HandshakeInterceptor
import reactor.core.publisher.Mono
import reactor.core.scheduler.Schedulers
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.ThreadFactory
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * The live endpoint up to a signed-in, enrolled, alive connection. Everything after that goes to
 * [rooms]. The order of a connection's life:
 *
 * 1. Handshake: refused with 503 while `max-unsigned` connections are not signed in yet.
 * 2. Open: takes one of the `max-unsigned` places, exactly, or closes with [LiveProtocol.TRY_LATER].
 * 3. The first message must be `auth` with a good token within `sign-in-ms`, else 4001; an `auth` whose
 *    `choose` or `check` is there and not a boolean is 4008.
 * 4. The enrolment check runs on Reactor's bounded elastic threads; messages that arrive meanwhile
 *    wait, in order, and reach [rooms] after [FisherLiveRooms.signedIn]. Not enrolled: 4004.
 * 5. Signed in: the place is given back, and a connection silent for `silent-ms` is dropped. A person an
 *    admin blocks meanwhile is closed with 4004 within `BLOCK_CHECK_MS`.
 *
 * Every message, before and after sign-in, must fit `max-message-bytes` and be a JSON object with a
 * known `t`, else 4008.
 */
class FisherLiveHandler(
    private val properties: FisherProperties,
    private val jwtProvider: JwtProvider,
    private val enrollmentService: EnrollmentService,
    private val rooms: FisherLiveRooms,
    private val blockedAmong: (Set<String>) -> Collection<String> = { emptyList() }
) : WebSocketHandler, HandshakeInterceptor, DisposableBean {

    private val logger = LoggerFactory.getLogger(FisherLiveHandler::class.java)

    private val unsigned = AtomicInteger()
    private val connections = ConcurrentHashMap<String, Connection>()
    // Bounded: a client that takes nothing holds a sender for up to SEND_TIMEOUT_MS. Each Outbox writes in
    // order on one sender at a time, so the bound changes no order, only how many stalled clients at once
    // can delay the others.
    private val senders = Executors.newFixedThreadPool(SENDERS, daemon("fisher-live-send"))
    private val sweeper = Executors.newSingleThreadScheduledExecutor(daemon("fisher-live-sweep"))
    private val signInNanos = TimeUnit.MILLISECONDS.toNanos(properties.signInMs)
    private val silentNanos = TimeUnit.MILLISECONDS.toNanos(properties.silentMs)

    init {
        sweeper.scheduleWithFixedDelay(::sweep, SWEEP_MS, SWEEP_MS, TimeUnit.MILLISECONDS)
        sweeper.scheduleWithFixedDelay(::dropBlocked, BLOCK_CHECK_MS, BLOCK_CHECK_MS, TimeUnit.MILLISECONDS)
    }

    /** Connections holding one of the `max-unsigned` places. */
    fun unsignedCount(): Int = unsigned.get()

    /** Open connections, signed in or not. */
    fun openCount(): Int = connections.size

    // ---- Handshake ----

    override fun beforeHandshake(
        request: ServerHttpRequest,
        response: ServerHttpResponse,
        wsHandler: WebSocketHandler,
        attributes: MutableMap<String, Any>
    ): Boolean {
        val path = (request as? ServletServerHttpRequest)?.servletRequest?.servletPath
        val courseId = path?.let { LIVE_PATH.matchEntire(it)?.groupValues?.get(1) }
        if (courseId == null) {
            response.setStatusCode(HttpStatus.NOT_FOUND)
            return false
        }
        // A cheap early refusal. The exact count is taken at open, so a burst can pass here and be
        // closed there.
        if (unsigned.get() >= properties.maxUnsigned) {
            response.setStatusCode(HttpStatus.SERVICE_UNAVAILABLE)
            return false
        }
        attributes[COURSE_ID] = courseId
        return true
    }

    override fun afterHandshake(
        request: ServerHttpRequest,
        response: ServerHttpResponse,
        wsHandler: WebSocketHandler,
        exception: Exception?
    ) {
    }

    // ---- The connection ----

    override fun afterConnectionEstablished(session: WebSocketSession) {
        (session as? NativeWebSocketSession)
            ?.getNativeSession(jakarta.websocket.Session::class.java)
            ?.userProperties?.apply {
                put(BLOCKING_SEND_TIMEOUT, SEND_TIMEOUT_MS)
                // A client that never answers our close frame would keep its socket for Tomcat's default
                // 30 s, after afterConnectionClosed already gave its place back.
                put(SESSION_CLOSE_TIMEOUT, CLOSE_TIMEOUT_MS)
            }

        val connection = Connection(session.attributes[COURSE_ID] as String, Outbox(session, senders, MAX_QUEUED_CHARS))
        session.attributes[CONNECTION] = connection
        if (!takePlace()) {
            connection.close(LiveProtocol.TRY_LATER, "Too many people are connecting. Try again in a moment.")
            return
        }
        connection.holdsPlace.set(true)
        connections[session.id] = connection
    }

    override fun handleMessage(session: WebSocketSession, message: WebSocketMessage<*>) {
        val connection = session.attributes[CONNECTION] as? Connection ?: return
        if (connection.outbox.closing) return
        val now = System.nanoTime()
        connection.lastHeard = now
        if (!connection.withinRate(now)) {
            connection.close(LiveProtocol.NOT_UNDERSTOOD, "Too many messages arrived at once.")
            return
        }

        val text = when (message) {
            is TextMessage -> connection.assemble(message.payload, message.isLast) ?: return
            is PongMessage -> return
            is BinaryMessage -> return notUnderstood(connection)
            else -> return notUnderstood(connection)
        }
        if (text === TOO_LARGE) return notUnderstood(connection)
        val parsed = LiveProtocol.parse(text) ?: return notUnderstood(connection)

        synchronized(connection) {
            if (connection.outbox.closing) return
            when (connection.state) {
                State.UNSIGNED -> signIn(connection, parsed)
                State.CHECKING -> if (parsed.t != LiveProtocol.AUTH) {
                    if (connection.waiting.size >= MAX_WAITING) return notUnderstood(connection)
                    connection.waiting.add(parsed)
                }
                State.SIGNED -> if (parsed.t != LiveProtocol.AUTH) toRooms(connection) { rooms.received(connection, parsed) }
                State.CLOSED -> {}
            }
        }
    }

    override fun handleTransportError(session: WebSocketSession, exception: Throwable) {
        logger.debug("Live connection error: {}", exception.toString())
    }

    override fun afterConnectionClosed(session: WebSocketSession, closeStatus: CloseStatus) {
        val connection = session.attributes[CONNECTION] as? Connection ?: return
        connection.outbox.closed()
        connections.remove(session.id, connection)
        givePlaceBack(connection)
        synchronized(connection) {
            val wasSignedIn = connection.state == State.SIGNED
            connection.state = State.CLOSED
            connection.waiting.clear()
            if (wasSignedIn) toRooms(connection) { rooms.closed(connection) }
        }
    }

    // Partial messages let the size limit answer with 4008 before the container's own limit, and
    // keep at most `max-message-bytes` of a message in memory.
    override fun supportsPartialMessages(): Boolean = true

    // ---- Signing in ----

    /** Under the connection's lock. */
    private fun signIn(connection: Connection, message: LiveProtocol.Message) {
        // A shape check, before the token's: a `choose` or a `check` that is not a boolean is not understood.
        val choose = message.body.get("choose")
        if (message.t == LiveProtocol.AUTH && choose != null && !choose.isBoolean) return notUnderstood(connection)
        val check = message.body.get("check")
        if (message.t == LiveProtocol.AUTH && check != null && !check.isBoolean) return notUnderstood(connection)
        val token = message.body.get("token")?.takeIf { it.isTextual }?.asText()
        val userId = if (message.t == LiveProtocol.AUTH && token != null) userIdOf(token) else null
        if (userId == null) {
            connection.close(LiveProtocol.SIGN_IN_FAILED, "Sign-in failed. Sign in again.")
            return
        }
        connection.chooses = choose?.booleanValue() == true
        connection.checks = check?.booleanValue() == true
        connection.signedInAs = userId
        connection.state = State.CHECKING
        connection.lastHeard = System.nanoTime()
        Mono.fromCallable { blockedAmong(setOf(userId)).isEmpty() && enrollmentService.isEnrolledInCourse(connection.courseId, userId) }
            .subscribeOn(Schedulers.boundedElastic())
            .subscribe(
                { enrolled -> admit(connection, enrolled) },
                { error ->
                    logger.error("Live enrolment check failed", error)
                    connection.close(LiveProtocol.SERVER_ERROR, "Something went wrong. Try again.")
                }
            )
    }

    /** The REST filter's check: `validateToken`, then the id in the token. Anything thrown is a refusal. */
    private fun userIdOf(token: String): String? = try {
        if (token.isNotBlank() && jwtProvider.validateToken(token)) {
            jwtProvider.getUserIdFromToken(token).takeIf { it.isNotBlank() }
        } else {
            null
        }
    } catch (e: Exception) {
        null
    }

    private fun admit(connection: Connection, enrolled: Boolean) {
        synchronized(connection) {
            if (connection.state != State.CHECKING || connection.outbox.closing) return
            if (!enrolled) {
                connection.close(LiveProtocol.REFUSED, "You are not enrolled in this course.")
                return
            }
            connection.state = State.SIGNED
            givePlaceBack(connection)
            toRooms(connection) { rooms.signedIn(connection) }
            for (waiting in connection.waiting) {
                if (connection.outbox.closing) break
                toRooms(connection) { rooms.received(connection, waiting) }
            }
            connection.waiting.clear()
        }
    }

    // ---- The places of `max-unsigned` ----

    private fun takePlace(): Boolean {
        while (true) {
            val now = unsigned.get()
            if (now >= properties.maxUnsigned) return false
            if (unsigned.compareAndSet(now, now + 1)) return true
        }
    }

    /** At most once per connection, whoever calls first: the sign-in or the close. */
    private fun givePlaceBack(connection: Connection) {
        if (connection.holdsPlace.compareAndSet(true, false)) unsigned.decrementAndGet()
    }

    // ---- Alive check: one thread for the whole server ----

    private fun sweep() {
        try {
            val now = System.nanoTime()
            for (connection in connections.values) {
                if (connection.outbox.closing) continue
                when (connection.state) {
                    State.UNSIGNED -> if (now - connection.opened >= signInNanos) {
                        connection.close(LiveProtocol.SIGN_IN_FAILED, "Sign-in came too late. Try again.")
                    }
                    State.CHECKING, State.SIGNED -> if (now - connection.lastHeard >= silentNanos) {
                        connection.close(LiveProtocol.SILENT, "Nothing was heard from you for too long.")
                    }
                    State.CLOSED -> {}
                }
            }
        } catch (e: Throwable) {
            logger.error("Live sweep failed", e)
        }
    }

    private val checkingBlocks = AtomicBoolean(false)

    /** Off the sweeper's thread, so a slow database never delays the alive check. */
    private fun dropBlocked() {
        val signedIn = connections.values.filter { it.state == State.SIGNED && !it.outbox.closing }
        if (signedIn.isEmpty() || !checkingBlocks.compareAndSet(false, true)) return
        Mono.fromCallable { blockedAmong(signedIn.mapTo(HashSet()) { it.userId }).toSet() }
            .subscribeOn(Schedulers.boundedElastic())
            .doFinally { checkingBlocks.set(false) }
            .subscribe(
                { blocked ->
                    signedIn.filter { it.userId in blocked }
                        .forEach { it.close(LiveProtocol.REFUSED, "This account is blocked.") }
                },
                { error -> logger.error("Live block check failed", error) }
            )
    }

    private fun notUnderstood(connection: Connection) =
        connection.close(LiveProtocol.NOT_UNDERSTOOD, "A message was too large or not understood.")

    private inline fun toRooms(connection: Connection, call: () -> Unit) {
        try {
            call()
        } catch (e: Exception) {
            logger.error("Live rooms failed", e)
            connection.close(LiveProtocol.SERVER_ERROR, "Something went wrong. Try again.")
        }
    }

    override fun destroy() {
        sweeper.shutdownNow()
        senders.shutdown()
    }

    private enum class State { UNSIGNED, CHECKING, SIGNED, CLOSED }

    /** [state] and [waiting] change under the connection's own lock; [send] and [close] take none. */
    private inner class Connection(override val courseId: String, val outbox: Outbox) : LiveHandle {
        val opened: Long = System.nanoTime()
        @Volatile var lastHeard: Long = opened
        @Volatile var state: State = State.UNSIGNED
        @Volatile var signedInAs: String? = null
        @Volatile override var chooses: Boolean = false
        @Volatile override var checks: Boolean = false
        val holdsPlace = AtomicBoolean(false)
        val waiting = ArrayList<LiveProtocol.Message>()

        // Frames in the current one-second window. Only the container's thread that delivers this
        // session's messages touches them.
        private var windowStart = opened
        private var frames = 0

        /** False once more than [LiveProtocol.MAX_FRAMES_PER_SECOND] frames came within one second. */
        fun withinRate(now: Long): Boolean {
            if (now - windowStart >= ONE_SECOND) {
                windowStart = now
                frames = 0
            }
            return ++frames <= LiveProtocol.MAX_FRAMES_PER_SECOND
        }

        // The parts of a message so far. Only the container's thread that delivers this session's
        // messages touches them, one message at a time.
        private val parts = StringBuilder()
        private var partBytes = 0

        override val userId: String get() = signedInAs ?: error("Not signed in")

        override fun send(text: String): Boolean = outbox.send(text)

        override fun close(code: Int, reason: String) = outbox.close(CloseStatus(code, reason))

        override fun closeWhenSent(code: Int, reason: String) = outbox.closeWhenSent(CloseStatus(code, reason))

        /** The whole message once its last part came, null before that, [TOO_LARGE] past the limit. */
        fun assemble(part: String, last: Boolean): String? {
            partBytes += utf8Length(part)
            if (partBytes > properties.maxMessageBytes) return TOO_LARGE
            if (last && parts.isEmpty()) {
                partBytes = 0
                return part
            }
            parts.append(part)
            if (!last) return null
            val whole = parts.toString()
            parts.setLength(0)
            partBytes = 0
            return whole
        }
    }

    companion object {
        /** The live path within the servlet, the course id its group. */
        val LIVE_PATH = Regex("/v1/courses/([^/]+)/games/tangerine-fisher/live")

        /** How often the alive check looks at every connection. */
        const val SWEEP_MS = 250L

        /** How often the people in live games are checked against the blocked ones. */
        const val BLOCK_CHECK_MS = 5_000L

        /** A connection whose sends queue past this many characters is dropped. */
        const val MAX_QUEUED_CHARS = 65_536

        /** A single write that the client does not take within this long drops the connection. */
        const val SEND_TIMEOUT_MS = 5_000L

        /** Threads that write every connection's queue. */
        const val SENDERS = 32

        /** How long Tomcat waits for the client's answer to a close frame before it drops the socket. */
        const val CLOSE_TIMEOUT_MS = 1_000L

        private val ONE_SECOND = TimeUnit.SECONDS.toNanos(1)

        /** Messages that may wait for the enrolment check. One more is not understood (4008). */
        const val MAX_WAITING = 16

        /** [Connection.assemble]'s answer past the limit, compared by identity. */
        private val TOO_LARGE = String(charArrayOf('\u0000'))

        private const val COURSE_ID = "fisher.courseId"
        private const val CONNECTION = "fisher.connection"
        private const val BLOCKING_SEND_TIMEOUT = "org.apache.tomcat.websocket.BLOCKING_SEND_TIMEOUT"
        private const val SESSION_CLOSE_TIMEOUT = "org.apache.tomcat.websocket.SESSION_CLOSE_TIMEOUT"

        private fun daemon(name: String): ThreadFactory {
            val count = AtomicInteger()
            return ThreadFactory { task -> Thread(task, "$name-${count.incrementAndGet()}").apply { isDaemon = true } }
        }

        private fun utf8Length(text: String): Int {
            var bytes = 0
            var i = 0
            while (i < text.length) {
                val c = text[i]
                bytes += when {
                    c.code < 0x80 -> 1
                    c.code < 0x800 -> 2
                    Character.isHighSurrogate(c) && i + 1 < text.length && Character.isLowSurrogate(text[i + 1]) -> { i++; 4 }
                    else -> 3
                }
                i++
            }
            return bytes
        }
    }
}
