package com.example.lib4gz.fisher.live

import com.example.lib4gz.auth.repo.UserRepo
import com.example.lib4gz.auth.job.RefreshTokenCleanupJob
import com.example.lib4gz.auth.job.RegistrationCleanupJob
import com.example.lib4gz.board.job.BoardAttachmentSweepJob
import com.example.lib4gz.common.config.security.loader.AppSecurityConfigLoader
import com.example.lib4gz.common.config.security.loader.SecurityConfigProperties
import com.example.lib4gz.common.notification.inbox.InboxCleanupJob
import com.example.lib4gz.courses.service.EnrollmentService
import com.example.lib4gz.exercise.job.AttachmentSweepJob
import io.jsonwebtoken.Jwts
import io.jsonwebtoken.io.Decoders
import io.jsonwebtoken.security.Keys
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Nested
import org.junit.jupiter.api.Test
import org.mockito.ArgumentMatchers.argThat
import org.mockito.Mockito.mock
import org.mockito.Mockito.timeout
import org.mockito.Mockito.verify
import org.mockito.Mockito.`when`
import org.springframework.web.socket.CloseStatus
import org.springframework.web.socket.WebSocketSession
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.test.context.TestConfiguration
import org.springframework.boot.test.web.server.LocalServerPort
import org.springframework.context.ApplicationContext
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Import
import org.springframework.context.annotation.Primary
import org.springframework.scheduling.config.ScheduledTaskHolder
import org.springframework.test.context.TestPropertySource
import org.springframework.test.context.bean.override.mockito.MockitoBean
import java.net.Socket
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.net.http.WebSocket
import java.net.http.WebSocketHandshakeException
import java.nio.ByteBuffer
import java.time.Duration
import java.util.Base64
import java.util.Date
import java.util.Random
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CompletionException
import java.util.concurrent.CompletionStage
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException

private const val TEST_KEY = "BwgJCgsMDQ4PEBESExQVFhcYGRobHB0eHyAhIiMkJSYnKCkqKywtLi8wMTIzNDU2"
private const val ALLOWED_ORIGIN = "https://app.lib4gz.test"

/**
 * The live endpoint on a real socket: a server booted on a random port with live switched on and no
 * database, and the JDK's WebSocket client, which sends an Origin header.
 *
 * Settings changed for the test: `silent-ms` is 2 s instead of 15 s. `sign-in-ms` keeps its 5 s and
 * `max-unsigned` its 50. The token key is a fixed test key, and security.json's cors list is narrowed
 * to one origin, so the origin check is proven wired. The rooms are replaced by ones that only answer
 * `ping`. Every wait is on a condition with a deadline.
 */
@SpringBootTest(
    webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
    properties = [
        "spring.flyway.enabled=false",
        "spring.jpa.hibernate.ddl-auto=none",
        "spring.jpa.properties.hibernate.boot.allow_jdbc_metadata_access=false",
        "springdoc.api-docs.enabled=true",
        "application.security.jwt.secret-key=$TEST_KEY",
        "application.fisher.live.enabled=true",
        "application.fisher.silent-ms=2000",
    ]
)
@Import(FisherLiveSignInTest.NarrowOrigins::class)
class FisherLiveSignInTest {

    @TestConfiguration
    class NarrowOrigins {
        @Bean
        @Primary
        fun narrowSecurityConfig(): AppSecurityConfigLoader = object : AppSecurityConfigLoader() {
            override fun loadConfig(): SecurityConfigProperties {
                val real = super.loadConfig()
                return real.copy(cors = real.cors.copy(allowedOriginPatterns = listOf(ALLOWED_ORIGIN)))
            }
        }

        /** The sign-in layer alone: no room behind it, so no test here reads a database. A `ping` gets a `pong`. */
        @Bean
        @Primary
        fun pongOnlyRooms(): FisherLiveRooms = object : FisherLiveRooms {
            override fun signedIn(person: LiveHandle) {
                lastChooses = person.chooses
                lastChecks = person.checks
            }

            override fun received(person: LiveHandle, message: LiveProtocol.Message) {
                if (message.t == LiveProtocol.PING) person.send(LiveProtocol.message(LiveProtocol.PONG))
            }

            override fun closed(person: LiveHandle) {}
        }
    }

    @MockitoBean
    lateinit var enrollmentService: EnrollmentService

    @MockitoBean
    lateinit var userRepo: UserRepo

    @LocalServerPort
    var port: Int = 0

    @Autowired
    lateinit var context: ApplicationContext

    private val http: HttpClient = HttpClient.newHttpClient()
    private val clients = mutableListOf<Client>()

    private val handler get() = context.getBean(FisherLiveHandler::class.java)

    @BeforeEach
    fun setUp() {
        `when`(enrollmentService.isEnrolledInCourse(COURSE, IN)).thenReturn(true)
        // Every test starts with no connection left from another.
        awaitTrue("no connection left") { handler.openCount() == 0 && handler.unsignedCount() == 0 }
    }

    @AfterEach
    fun tearDown() {
        clients.forEach { it.ws.abort() }
        clients.clear()
    }

    // ---- Origins ----

    // The 403 comes from Spring Security's CorsFilter, which reads the same list, before the handshake's own
    // origin check runs; the next test but one proves that check holds the same list.
    @Test
    fun `an origin off the list is refused with 403 by Spring Security's CORS filter`() {
        assertThat(handshakeStatus(origin = "https://elsewhere.test")).isEqualTo(403)
    }

    @Test
    fun `an origin on the list connects, though it is not the server's own`() {
        val client = connect()
        signIn(client)
        client.send("""{"t":"ping"}""")
        assertThat(client.next()).isEqualTo("""{"t":"pong"}""")
    }

    @Test
    fun `the handshake checks exactly the origins of security json`() {
        val mapping = context.getBean("webSocketHandlerMapping", org.springframework.web.servlet.handler.SimpleUrlHandlerMapping::class.java)
        val handler = mapping.urlMap.values.single() as org.springframework.web.socket.server.support.WebSocketHttpRequestHandler
        val originCheck = handler.handshakeInterceptors
            .filterIsInstance<org.springframework.web.socket.server.support.OriginHandshakeInterceptor>().single()
        assertThat(originCheck.allowedOriginPatterns).containsExactly(ALLOWED_ORIGIN)
    }

    // ---- Signing in ----

    @Test
    fun `a good sign-in, then ping gets pong`() {
        val client = connect()
        signIn(client)
        assertThat(handler.unsignedCount()).isZero()
        client.send("""{"t":"ping"}""")
        assertThat(client.next()).isEqualTo("""{"t":"pong"}""")
        assertThat(client.closed.isDone).isFalse()
    }

    @Test
    fun `no sign-in within sign-in-ms closes with 4001`() {
        val started = System.nanoTime()
        val client = connect()
        assertThat(client.closeCode(timeoutMs = 10_000)).isEqualTo(4001)
        assertThat(TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started)).isGreaterThanOrEqualTo(4_900)
    }

    @Test
    fun `a token signed with another key closes with 4001`() {
        val other = "AQIDBAUGBwgJCgsMDQ4PEBESExQVFhcYGRobHB0eHyAhIiMkJSYnKCkqKywtLi8w"
        val client = connect()
        client.send(auth(token(IN, key = other)))
        assertThat(client.closeCode()).isEqualTo(4001)
    }

    @Test
    fun `an expired token closes with 4001`() {
        val client = connect()
        client.send(auth(token(IN, expiresInMs = -60_000)))
        assertThat(client.closeCode()).isEqualTo(4001)
    }

    @Test
    fun `a token that is not a token closes with 4001`() {
        val client = connect()
        client.send(auth("not-a-token"))
        assertThat(client.closeCode()).isEqualTo(4001)
    }

    @Test
    fun `anything but auth first closes with 4001`() {
        val client = connect()
        client.send("""{"t":"ping"}""")
        assertThat(client.closeCode()).isEqualTo(4001)

        val noToken = connect()
        noToken.send("""{"t":"auth"}""")
        assertThat(noToken.closeCode()).isEqualTo(4001)

        // A good token in a first message that is not auth does not sign in.
        val pingWithToken = connect()
        pingWithToken.send("""{"t":"ping","token":"${token(IN)}"}""")
        assertThat(pingWithToken.closeCode()).isEqualTo(4001)
        assertThat(pingWithToken.messages).isEmpty()
    }

    @Test
    fun `an auth whose choose is not a boolean closes with 4008, before the token is read, and a boolean reaches the rooms`() {
        for (bad in listOf("\"yes\"", "1", "null", "{}")) {
            val client = connect()
            client.send("""{"t":"auth","token":"${token(IN)}","choose":$bad}""")
            assertThat(client.closeCode()).describedAs("choose $bad").isEqualTo(4008)
        }
        val badToken = connect()
        badToken.send("""{"t":"auth","token":"not-a-token","choose":"yes"}""")
        assertThat(badToken.closeCode()).isEqualTo(4008)

        for ((field, chooses) in listOf(""","choose":true""" to true, ""","choose":false""" to false, "" to false)) {
            lastChooses = null
            val client = connect()
            client.send("""{"t":"auth","token":"${token(IN)}"$field}""")
            client.send("""{"t":"ping"}""")
            assertThat(client.next()).isEqualTo("""{"t":"pong"}""")
            assertThat(lastChooses).describedAs("auth with '$field'").isEqualTo(chooses)
        }
    }

    @Test
    fun `an auth whose check is not a boolean closes with 4008, before the token is read, and a boolean reaches the rooms`() {
        for (bad in listOf("\"yes\"", "1", "null", "{}")) {
            val client = connect()
            client.send("""{"t":"auth","token":"${token(IN)}","check":$bad}""")
            assertThat(client.closeCode()).describedAs("check $bad").isEqualTo(4008)
        }
        val badToken = connect()
        badToken.send("""{"t":"auth","token":"not-a-token","check":"yes"}""")
        assertThat(badToken.closeCode()).isEqualTo(4008)

        for ((field, checks) in listOf(""","check":true""" to true, ""","check":false""" to false, ""","choose":true""" to false)) {
            lastChecks = null
            val client = connect()
            client.send("""{"t":"auth","token":"${token(IN)}"$field}""")
            client.send("""{"t":"ping"}""")
            assertThat(client.next()).isEqualTo("""{"t":"pong"}""")
            assertThat(lastChecks).describedAs("auth with '$field'").isEqualTo(checks)
        }
    }

    @Test
    fun `a person not enrolled is refused with 4004 and a reason for people`() {
        val client = connect()
        client.send(auth(token(OUT)))
        assertThat(client.closeCode()).isEqualTo(4004)
        assertThat(client.closeReason).isEqualTo("You are not enrolled in this course.")
    }

    @Test
    fun `a blocked person is refused with 4004, enrolled or not`() {
        `when`(userRepo.findBlockedAmong(setOf(IN))).thenReturn(listOf(IN))
        val client = connect()
        client.send(auth(token(IN)))
        assertThat(client.closeCode()).isEqualTo(4004)
    }

    @Test
    fun `a person blocked during a game is dropped with 4004`() {
        val client = connect()
        client.send(auth(token(IN)))
        client.send("""{"t":"ping"}""")
        assertThat(client.next()).isEqualTo("""{"t":"pong"}""")
        `when`(userRepo.findBlockedAmong(setOf(IN))).thenReturn(listOf(IN))
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(15)
        while (!client.closed.isDone && System.nanoTime() < deadline) {
            client.send("""{"t":"ping"}""")
            Thread.sleep(200)
        }
        assertThat(client.closeCode()).isEqualTo(4004)
        assertThat(client.closeReason).isEqualTo("This account is blocked.")
    }

    @Test
    fun `messages sent during the enrolment check wait and arrive in order`() {
        val release = CountDownLatch(1)
        `when`(enrollmentService.isEnrolledInCourse(COURSE, IN)).thenAnswer {
            release.await(10, TimeUnit.SECONDS)
            true
        }
        val client = connect()
        client.send(auth(token(IN)))
        client.send("""{"t":"ping"}""")
        client.send("""{"t":"ping"}""")
        assertThat(client.messages.poll(300, TimeUnit.MILLISECONDS)).isNull()
        release.countDown()
        assertThat(client.next()).isEqualTo("""{"t":"pong"}""")
        assertThat(client.next()).isEqualTo("""{"t":"pong"}""")
    }

    @Test
    fun `the 17th message sent during the enrolment check closes with 4008`() {
        val release = CountDownLatch(1)
        `when`(enrollmentService.isEnrolledInCourse(COURSE, IN)).thenAnswer {
            release.await(10, TimeUnit.SECONDS)
            true
        }
        try {
            val client = connect()
            client.send(auth(token(IN)))
            repeat(FisherLiveHandler.MAX_WAITING + 1) { client.send("""{"t":"ping"}""") }
            assertThat(client.closeCode()).isEqualTo(4008)
            assertThat(client.messages).isEmpty()
        } finally {
            release.countDown()
        }
    }

    @Test
    fun `a token that expires after sign-in keeps the connection`() {
        val expiresAt = System.currentTimeMillis() + 1_500
        val client = connect()
        client.send(auth(token(IN, expiresInMs = 1_500)))
        client.send("""{"t":"ping"}""")
        assertThat(client.next()).isEqualTo("""{"t":"pong"}""")

        // Keep the connection alive with pings until the token is well past its expiry, paced well under
        // the cap on frames a second.
        while (System.currentTimeMillis() < expiresAt + 1_000) {
            client.send("""{"t":"ping"}""")
            assertThat(client.next()).isEqualTo("""{"t":"pong"}""")
            Thread.sleep(100)
        }
        client.send("""{"t":"ping"}""")
        assertThat(client.next()).isEqualTo("""{"t":"pong"}""")
        assertThat(client.closed.isDone).isFalse()
    }

    // ---- The cap on connections not signed in ----

    @Test
    fun `connection 51 without sign-in is refused`() {
        val opened = (1..50).map { connectAsync() }.map { it.join() }
        clients += opened
        awaitTrue("50 places taken") { handler.unsignedCount() == 50 }

        assertThat(handshakeStatus()).isEqualTo(503)

        // A sign-in gives its place back, and the next connection is taken. The other 49 must all be open at
        // each count: a count reached because the sign-in deadline closed one would prove nothing.
        val others = opened.drop(1)
        signIn(opened.first())
        awaitTrue("a place given back") { handler.unsignedCount() == 49 }
        assertThat(others.none { it.closed.isDone }).describedAs("the other 49 still open at 49").isTrue()
        assertThat(handler.openCount()).isEqualTo(50)
        val next = connect()
        awaitTrue("the place taken again") { handler.unsignedCount() == 50 }
        assertThat(others.none { it.closed.isDone }).describedAs("the other 49 still open at 50").isTrue()
        assertThat(handler.openCount()).isEqualTo(51)
        assertThat(next.closed.isDone).isFalse()
    }

    @Test
    fun `a connection that finds the cap taken at open, past the handshake, closes with 1013`() {
        // The handshake refuses early with 503, so only a burst reaches this path on a socket; here the
        // handler is called as the container calls it, with the handshake's check already passed.
        val sessions = (0..50).map { i ->
            mock(WebSocketSession::class.java).also {
                `when`(it.id).thenReturn("cap-$i")
                `when`(it.attributes).thenReturn(mutableMapOf<String, Any>("fisher.courseId" to COURSE))
            }
        }
        try {
            sessions.take(50).forEach { handler.afterConnectionEstablished(it) }
            assertThat(handler.unsignedCount()).isEqualTo(50)
            handler.afterConnectionEstablished(sessions.last())
            verify(sessions.last(), timeout(2_000)).close(argThat { it.code == LiveProtocol.TRY_LATER })
            assertThat(handler.unsignedCount()).isEqualTo(50)
        } finally {
            sessions.forEach { handler.afterConnectionClosed(it, CloseStatus.NORMAL) }
        }
        assertThat(handler.unsignedCount()).isZero()
    }

    @Test
    fun `the unsigned count returns to zero after a burst that never signs in`() {
        val attempts = (1..80).map { connectAsync() }
        val opened = attempts.mapNotNull { attempt ->
            try {
                attempt.join()
            } catch (e: CompletionException) {
                assertThat((e.cause as WebSocketHandshakeException).response.statusCode()).isEqualTo(503)
                null
            }
        }
        clients += opened
        assertThat(opened.size).isBetween(1, 80)
        assertThat(handler.unsignedCount()).isLessThanOrEqualTo(50)

        // Half are dropped by the client at once, half are left for the sign-in deadline.
        opened.forEachIndexed { i, client -> if (i % 2 == 0) client.ws.abort() }
        awaitTrue("every connection gone, every place given back", timeoutMs = 15_000) {
            handler.unsignedCount() == 0 && handler.openCount() == 0
        }
        assertThat(opened.filterIndexed { i, _ -> i % 2 == 1 }.map { it.closeCode() }).allMatch { it == 4001 || it == 1013 }
    }

    // ---- Size and shape ----

    @Test
    fun `a message over max-message-bytes closes with 4008`() {
        val client = connect()
        signIn(client)
        client.send("""{"t":"ping","pad":"${"x".repeat(4_100)}"}""")
        assertThat(client.closeCode()).isEqualTo(4008)
    }

    @Test
    fun `a message of exactly max-message-bytes is taken`() {
        val client = connect()
        signIn(client)
        val head = """{"t":"ping","pad":""""
        val tail = """"}"""
        client.send(head + "x".repeat(4_096 - head.length - tail.length) + tail)
        assertThat(client.next()).isEqualTo("""{"t":"pong"}""")
    }

    @Test
    fun `text is counted in bytes, not characters`() {
        // "é" is two bytes in UTF-8: 2100 of them are over 4096 bytes, 2000 with the rest are under.
        val over = connect()
        signIn(over)
        over.send("""{"t":"ping","pad":"${"é".repeat(2_100)}"}""")
        assertThat(over.closeCode()).isEqualTo(4008)

        val under = connect()
        signIn(under)
        under.send("""{"t":"ping","pad":"${"é".repeat(2_000)}"}""")
        assertThat(under.next()).isEqualTo("""{"t":"pong"}""")
    }

    @Test
    fun `more frames in a second than the cap closes with 4008`() {
        val client = connect()
        signIn(client)
        repeat(LiveProtocol.MAX_FRAMES_PER_SECOND + 10) { client.send("""{"t":"ping"}""") }
        assertThat(client.closeCode()).isEqualTo(4008)
    }

    @Test
    fun `a browser's offer of permessage-deflate is turned down, the handshake agrees to no extension`() {
        Socket("localhost", port).use { socket ->
            socket.soTimeout = 10_000
            val key = Base64.getEncoder().encodeToString(ByteArray(16).also { Random().nextBytes(it) })
            socket.getOutputStream().write(
                ("GET /api/v1/courses/$COURSE/games/tangerine-fisher/live HTTP/1.1\r\nHost: localhost:$port\r\n" +
                    "Upgrade: websocket\r\nConnection: Upgrade\r\nSec-WebSocket-Key: $key\r\n" +
                    "Sec-WebSocket-Version: 13\r\nOrigin: $ALLOWED_ORIGIN\r\n" +
                    "Sec-WebSocket-Extensions: permessage-deflate; client_max_window_bits\r\n\r\n").toByteArray()
            )
            val input = socket.getInputStream()
            val head = StringBuilder()
            while (!head.endsWith("\r\n\r\n")) head.append(input.read().also { check(it >= 0) }.toChar())
            assertThat(head.lineSequence().first()).contains(" 101 ")
            assertThat(head.lineSequence().map { it.lowercase() }.none { it.startsWith("sec-websocket-extensions") })
                .describedAs("no extension agreed in:\n$head").isTrue()
        }
    }

    @Test
    fun `a client that never answers the close frame loses its socket within about a second`() {
        Socket("localhost", port).use { socket ->
            socket.soTimeout = 10_000
            val out = socket.getOutputStream()
            val input = socket.getInputStream()
            val key = Base64.getEncoder().encodeToString(ByteArray(16).also { Random().nextBytes(it) })
            out.write(
                ("GET /api/v1/courses/$COURSE/games/tangerine-fisher/live HTTP/1.1\r\nHost: localhost:$port\r\n" +
                    "Upgrade: websocket\r\nConnection: Upgrade\r\nSec-WebSocket-Key: $key\r\n" +
                    "Sec-WebSocket-Version: 13\r\nOrigin: $ALLOWED_ORIGIN\r\n\r\n").toByteArray()
            )
            val head = StringBuilder()
            while (!head.endsWith("\r\n\r\n")) head.append(input.read().also { check(it >= 0) }.toChar())
            assertThat(head.lineSequence().first()).contains(" 101 ")

            // One masked text frame, "x": not understood. Then read on, never answering the close frame.
            val mask = byteArrayOf(1, 2, 3, 4)
            out.write(byteArrayOf(0x81.toByte(), 0x81.toByte()) + mask + byteArrayOf(('x'.code xor 1).toByte()))
            out.flush()
            val sent = System.nanoTime()
            while (input.read() >= 0) {
                // the close frame, then nothing until the server drops the socket
            }
            assertThat(TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - sent)).isLessThan(2_500)
        }
    }

    @Test
    fun `a megabyte frame before sign-in closes with 4008, not the container's 1009`() {
        val client = connect()
        client.send("x".repeat(1_000_000))
        assertThat(client.closeCode()).isEqualTo(4008)
    }

    @Test
    fun `binary, not JSON and an unknown t each close with 4008`() {
        val binary = connect()
        signIn(binary)
        binary.ws.sendBinary(ByteBuffer.wrap(byteArrayOf(1, 2, 3)), true)
        assertThat(binary.closeCode()).isEqualTo(4008)

        val notJson = connect()
        signIn(notJson)
        notJson.send("""{"t":"ping"""")
        assertThat(notJson.closeCode()).isEqualTo(4008)

        val unknown = connect()
        signIn(unknown)
        unknown.send("""{"t":"fly"}""")
        assertThat(unknown.closeCode()).isEqualTo(4008)
    }

    // ---- Alive check ----

    @Test
    fun `a signed-in connection silent for silent-ms is dropped`() {
        val client = connect()
        signIn(client)
        val signedIn = System.nanoTime()
        assertThat(client.closeCode(timeoutMs = 10_000)).isEqualTo(LiveProtocol.SILENT)
        assertThat(TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - signedIn)).isGreaterThanOrEqualTo(1_500)
    }

    // ---- A live-only server ----

    @Test
    fun `a REST call to the live server gets 404, the API document included`() {
        assertThat(get("/api/v1/users/me").statusCode()).isEqualTo(404)
        assertThat(get("/api/v3/api-docs").statusCode()).isEqualTo(404)
        val login = http.send(
            HttpRequest.newBuilder(URI("http://localhost:$port/api/v1/auth/login"))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString("""{"username":"a","password":"b"}""")).build(),
            HttpResponse.BodyHandlers.discarding()
        )
        assertThat(login.statusCode()).isEqualTo(404)
    }

    @Test
    fun `the live server schedules no job`() {
        assertThat(context.getBeansOfType(ScheduledTaskHolder::class.java)).isEmpty()
    }

    // ---- The main server ----

    /**
     * Its own context, port and beans: JUnit hands the enclosing instance the enclosing class's
     * context, the live one.
     */
    @Nested
    @TestPropertySource(properties = ["application.fisher.live.enabled=false"])
    inner class LiveDisabled {

        // The real jobs sweep at startup: they would open a connection and delete expired rows in that database.
        @MockitoBean
        lateinit var registrationCleanupJob: RegistrationCleanupJob

        @MockitoBean
        lateinit var attachmentSweepJob: AttachmentSweepJob

        @MockitoBean
        lateinit var boardAttachmentSweepJob: BoardAttachmentSweepJob

        @MockitoBean
        lateinit var refreshTokenCleanupJob: RefreshTokenCleanupJob

        @MockitoBean
        lateinit var inboxCleanupJob: InboxCleanupJob

        @LocalServerPort
        var mainPort: Int = 0

        @Autowired
        lateinit var mainContext: ApplicationContext

        @Test
        fun `the live endpoint does not exist and the REST API works`() {
            assertThat(mainPort).isNotEqualTo(port)
            assertThat(mainContext.getBeansOfType(FisherLiveHandler::class.java)).isEmpty()
            assertThat(handshakeStatus(onPort = mainPort)).isEqualTo(404)

            assertThat(get("/api/v3/api-docs", onPort = mainPort).statusCode()).isEqualTo(200)
            assertThat(get("/api/v1/users/me", onPort = mainPort).statusCode()).isEqualTo(401)
            assertThat(mainContext.getBeansOfType(ScheduledTaskHolder::class.java)).isNotEmpty()
        }
    }

    // ---- Helpers ----

    class Client(val messages: LinkedBlockingQueue<String>, val closed: CompletableFuture<Int>) {
        lateinit var ws: WebSocket
        @Volatile var closeReason: String? = null

        fun send(text: String) {
            ws.sendText(text, true).exceptionally { null }.join()
        }

        fun next(timeoutMs: Long = 5_000): String =
            messages.poll(timeoutMs, TimeUnit.MILLISECONDS) ?: throw TimeoutException("No message in $timeoutMs ms")

        fun closeCode(timeoutMs: Long = 5_000): Int = closed.get(timeoutMs, TimeUnit.MILLISECONDS)
    }

    private fun connectAsync(origin: String = ALLOWED_ORIGIN, onPort: Int = port): CompletableFuture<Client> {
        val client = Client(LinkedBlockingQueue(), CompletableFuture())
        val listener = object : WebSocket.Listener {
            private val text = StringBuilder()

            override fun onText(webSocket: WebSocket, data: CharSequence, last: Boolean): CompletionStage<*>? {
                text.append(data)
                if (last) {
                    client.messages.add(text.toString())
                    text.setLength(0)
                }
                webSocket.request(1)
                return null
            }

            override fun onClose(webSocket: WebSocket, statusCode: Int, reason: String): CompletionStage<*>? {
                client.closeReason = reason
                client.closed.complete(statusCode)
                return null
            }

            override fun onError(webSocket: WebSocket, error: Throwable) {
                client.closed.complete(-1)
            }
        }
        return http.newWebSocketBuilder()
            .header("Origin", origin)
            .connectTimeout(Duration.ofSeconds(10))
            .buildAsync(URI("ws://localhost:$onPort/api/v1/courses/$COURSE/games/tangerine-fisher/live"), listener)
            .thenApply { ws -> client.also { it.ws = ws } }
    }

    private fun connect(origin: String = ALLOWED_ORIGIN): Client = connectAsync(origin).join().also { clients += it }

    /** The status of a refused handshake. Fails if the handshake succeeds. */
    private fun handshakeStatus(origin: String = ALLOWED_ORIGIN, onPort: Int = port): Int = try {
        val client = connectAsync(origin, onPort).join()
        clients += client
        throw AssertionError("The handshake was accepted")
    } catch (e: CompletionException) {
        (e.cause as WebSocketHandshakeException).response.statusCode()
    }

    private fun signIn(client: Client) {
        client.send(auth(token(IN)))
        // A ping answered proves the enrolment check passed.
        client.send("""{"t":"ping"}""")
        assertThat(client.next()).isEqualTo("""{"t":"pong"}""")
    }

    private fun get(path: String, onPort: Int = port): HttpResponse<Void> =
        http.send(HttpRequest.newBuilder(URI("http://localhost:$onPort$path")).GET().build(), HttpResponse.BodyHandlers.discarding())

    private fun auth(token: String) = """{"t":"auth","token":"$token"}"""

    private fun token(userId: String, expiresInMs: Long = 3_600_000, key: String = TEST_KEY): String {
        val now = System.currentTimeMillis()
        return Jwts.builder()
            .claims(mapOf("user" to mapOf("id" to userId)))
            .subject("user-$userId")
            .issuedAt(Date(now - 120_000))
            .expiration(Date(now + expiresInMs))
            .signWith(Keys.hmacShaKeyFor(Decoders.BASE64.decode(key)))
            .compact()
    }

    private fun awaitTrue(what: String, timeoutMs: Long = 10_000, condition: () -> Boolean) {
        val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs)
        while (!condition()) {
            if (System.nanoTime() > deadline) throw AssertionError("Timed out waiting for: $what")
            Thread.onSpinWait()
            Thread.sleep(20)
        }
    }

    private companion object {
        /** What the last connection signed in carried as `chooses`, seen by the rooms. */
        @Volatile var lastChooses: Boolean? = null

        /** What the last connection signed in carried as `checks`, seen by the rooms. */
        @Volatile var lastChecks: Boolean? = null

        const val COURSE = "crs_live"
        const val IN = "usr_in"
        const val OUT = "usr_out"
    }
}
