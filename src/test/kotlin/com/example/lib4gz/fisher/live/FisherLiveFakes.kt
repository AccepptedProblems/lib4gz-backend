package com.example.lib4gz.fisher.live

import com.example.lib4gz.fisher.engine.GameState
import com.example.lib4gz.fisher.engine.Out
import com.example.lib4gz.fisher.engine.Question
import com.example.lib4gz.fisher.engine.SaveKind
import com.example.lib4gz.fisher.engine.SaveResult
import com.example.lib4gz.fisher.engine.Saved
import com.example.lib4gz.fisher.model.entity.FisherGameQuestion
import com.example.lib4gz.fisher.model.entity.FisherQuestionKind
import com.example.lib4gz.fisher.service.SaveAnswer
import com.example.lib4gz.fisher.service.StartQuestions
import com.example.lib4gz.fisher.service.TakenGame
import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import io.jsonwebtoken.Jwts
import io.jsonwebtoken.io.Decoders
import io.jsonwebtoken.security.Keys
import java.net.URI
import java.net.http.HttpClient
import java.net.http.WebSocket
import java.time.Duration
import java.util.Date
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CompletionStage
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicInteger

/**
 * The database, in memory: one game per course, saved with the One owner rule's counter as the real store
 * does. Each game carries knobs a test turns: refuse every save, throw once, fail the END save a number of
 * times, hold the END save or every save until released, hold or fail the takeover. It counts what the rooms
 * did: every save tried and written, the most saves in flight at once, every takeover and every Start read.
 */
class FakeBackend : LiveBackend {

    class FakeGame(val id: String, val courseId: String, val host: String, val questions: List<Question>, openedAt: Long) {
        @Volatile var counter = 0
        @Volatile var saved = Saved(GameState.LOBBY, host, false, emptyList(), 0, openedAt, openedAt, null, null, false, null, emptyList(), null)
        val written = CopyOnWriteArrayList<Out.Save>()
        val attempts = CopyOnWriteArrayList<SaveKind>()
        @Volatile var refuseAll = false
        /** The row's `closed_by_host`, as a refused save reads it. */
        @Volatile var closedByHost = false
        @Volatile var throwOnce: SaveKind? = null
        val failEnds = AtomicInteger()
        @Volatile var holdEnd: CountDownLatch? = null
        val endEntered = CountDownLatch(1)
        /** While set, every save waits for it once it has been counted in [attempts]. */
        @Volatile var holdSaves: CountDownLatch? = null
        private val inFlight = AtomicInteger()
        val maxInFlight = AtomicInteger()
        /** The copy each START save carried, and each Start read's answer, in order. */
        val startCopies = CopyOnWriteArrayList<List<FisherGameQuestion>?>()
        val startReads = CopyOnWriteArrayList<StartQuestions>()
        val takeOvers = AtomicInteger()
        @Volatile var holdTakeOver: CountDownLatch? = null
        @Volatile var failTakeOverOnce = false
        /** Every check of the row a room made, and a latch every check waits for while it is set. */
        val checks = AtomicInteger()
        @Volatile var holdChecks: CountDownLatch? = null
        /** While above zero, each check counts one down and throws, as the store's read does on a database error. */
        val failChecks = AtomicInteger()

        fun enter() = maxInFlight.accumulateAndGet(inFlight.incrementAndGet(), ::maxOf)

        fun leave() = inFlight.decrementAndGet()
    }

    /** Each course's latest game. */
    val games = ConcurrentHashMap<String, FakeGame>()
    /** Every game ever opened, by id: a room may still hold one its course has replaced. */
    private val byIds = ConcurrentHashMap<String, FakeGame>()
    private val opened = AtomicInteger()
    val names = ConcurrentHashMap<String, String>()

    /** A new game of [courseId], its latest: a course whose game is over may open another, with a new id. */
    fun open(courseId: String, host: String, questions: List<Question>): FakeGame =
        FakeGame("fgm_${courseId}_${opened.incrementAndGet()}", courseId, host, questions, System.currentTimeMillis()).also {
            games[courseId] = it
            byIds[it.id] = it
        }

    private fun byId(gameId: String) = byIds.getValue(gameId)

    override fun unfinishedGame(courseId: String): String? =
        games[courseId]?.takeIf { it.saved.state == GameState.LOBBY || it.saved.state == GameState.RUNNING }?.id

    override fun takeOver(gameId: String, at: Long): TakenGame? {
        val g = byId(gameId)
        g.takeOvers.incrementAndGet()
        g.holdTakeOver?.await(20, TimeUnit.SECONDS)
        if (g.failTakeOverOnce) {
            g.failTakeOverOnce = false
            throw IllegalStateException("A takeover that throws")
        }
        synchronized(g) {
            if (g.saved.state != GameState.LOBBY && g.saved.state != GameState.RUNNING) return null
            g.counter += 1
            return TakenGame(g.id, g.courseId, "fqz_${g.courseId}", g.counter, g.saved)
        }
    }

    override fun save(gameId: String, counter: Int, save: Out.Save, startCopy: List<FisherGameQuestion>?): SaveAnswer {
        val g = byId(gameId)
        g.enter()
        try {
            g.attempts += save.kind
            g.holdSaves?.await(20, TimeUnit.SECONDS)
            val result = write(g, counter, save, startCopy)
            // As the real store: the mark is read only for a refused save, under the same lock.
            return if (result == SaveResult.REFUSED) SaveAnswer(result, synchronized(g) { g.closedByHost }) else SaveAnswer(result)
        } finally {
            g.leave()
        }
    }

    /** As the real store: REFUSED, with the row's mark, once the counter moved; writes nothing. Counted in [FakeGame.checks]. */
    override fun check(gameId: String, counter: Int): SaveAnswer {
        val g = byId(gameId)
        g.checks.incrementAndGet()
        g.holdChecks?.await(20, TimeUnit.SECONDS)
        if (g.failChecks.getAndUpdate { maxOf(0, it - 1) } > 0) throw IllegalStateException("A check that throws")
        return synchronized(g) { if (counter != g.counter) SaveAnswer(SaveResult.REFUSED, g.closedByHost) else SaveAnswer(SaveResult.OK) }
    }

    /**
     * The host's Close room over REST, as `FisherGameEnding.endNow` writes it: the game ends (a lobby closed, a
     * started game finished early), its counter rises and its row is marked closed by the host.
     */
    fun closeByHost(g: FakeGame, at: Long) = synchronized(g) {
        val s = g.saved
        g.saved = if (s.state == GameState.LOBBY) s.copy(state = GameState.CLOSED, finishedAt = at)
        else s.copy(state = GameState.FINISHED, finishedAt = at, endedEarly = true)
        g.counter += 1
        g.closedByHost = true
    }

    /** Another server takes the game over: its counter rises, the game goes on there, nothing is closed. */
    fun takeOverElsewhere(g: FakeGame) = synchronized(g) { g.counter += 1 }

    private fun write(g: FakeGame, counter: Int, save: Out.Save, startCopy: List<FisherGameQuestion>?): SaveResult {
        if (save.kind == SaveKind.START) {
            requireNotNull(startCopy) { "A START save needs the copy of the questions" }
            g.startCopies += startCopy
        }
        if (g.throwOnce == save.kind) {
            g.throwOnce = null
            throw IllegalStateException("A save that throws")
        }
        if (save.kind == SaveKind.END) {
            g.endEntered.countDown()
            g.holdEnd?.await(20, TimeUnit.SECONDS)
            if (g.failEnds.getAndDecrement() > 0) return SaveResult.FAILED
        }
        synchronized(g) {
            val over = g.saved.state != GameState.LOBBY && g.saved.state != GameState.RUNNING
            if (g.refuseAll || counter != g.counter || (over && g.saved.state != save.saved.state)) return SaveResult.REFUSED
            g.saved = save.saved
            g.written += save
            return SaveResult.OK
        }
    }

    /** Each person's start look, "tangerine" for anyone not named here. */
    val startLooks = ConcurrentHashMap<String, String>()

    override fun startLook(userId: String, courseId: String): String = startLooks[userId] ?: "tangerine"

    override fun shownNames(userIds: Collection<String>): Map<String, String> = userIds.associateWith { names[it] ?: "Name $it" }

    /** Each read answers a copy of its own, one row whose id names the read, so a save shows which read it carries. */
    override fun questionsForStart(courseId: String, quizId: String): StartQuestions {
        val g = games.getValue(courseId)
        val copy = listOf(FisherGameQuestion("read-${g.startReads.size + 1}", FisherQuestionKind.CHOICE, "copy", seconds = 20))
        return StartQuestions(g.questions, copy).also { g.startReads += it }
    }
}

/**
 * One signed-in connection in memory, for tests that drive [LiveRooms] or a [LiveRoom] directly: what the room
 * sends is read back as JSON, the same text a socket would carry. [stallNextSend] makes the next send wait,
 * holding the room's thread that makes it, until the latch it returns is released.
 */
class MemoryHandle(
    override val userId: String,
    override val courseId: String,
    override val chooses: Boolean = false,
    override val checks: Boolean = false
) : LiveHandle {
    val inbox = LinkedBlockingQueue<JsonNode>()
    val seen = CopyOnWriteArrayList<JsonNode>()
    val closed = CompletableFuture<Int>()
    @Volatile var closeReason: String? = null
    @Volatile private var gate: CountDownLatch? = null
    /** Counted down when a send starts waiting on the gate. */
    val stalled = CountDownLatch(1)

    fun stallNextSend(): CountDownLatch = CountDownLatch(1).also { gate = it }

    override fun send(text: String): Boolean {
        if (closed.isDone) return false
        gate?.let {
            gate = null
            stalled.countDown()
            it.await(20, TimeUnit.SECONDS)
        }
        val node = json.readTree(text)
        seen.add(node)
        inbox.add(node)
        return true
    }

    override fun close(code: Int, reason: String) {
        closeReason = reason
        closed.complete(code)
    }

    override fun closeWhenSent(code: Int, reason: String) = close(code, reason)

    fun next(timeoutMs: Long = LiveClient.WAIT_MS): JsonNode =
        inbox.poll(timeoutMs, TimeUnit.MILLISECONDS) ?: throw TimeoutException("$userId: no message in $timeoutMs ms")

    /** The next message named [t], skipping the others; [where] narrows it. */
    fun next(t: String, timeoutMs: Long = LiveClient.WAIT_MS, where: (JsonNode) -> Boolean = { true }): JsonNode {
        val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs)
        while (true) {
            val left = TimeUnit.NANOSECONDS.toMillis(deadline - System.nanoTime())
            val m = inbox.poll(maxOf(left, 0), TimeUnit.MILLISECONDS) ?: throw TimeoutException("$userId: no '$t' in $timeoutMs ms")
            if (m["t"].asText() == t && where(m)) return m
        }
    }

    fun closeCode(timeoutMs: Long = LiveClient.WAIT_MS): Int = closed.get(timeoutMs, TimeUnit.MILLISECONDS)

    private companion object {
        val json = ObjectMapper()
    }
}

/** Sends [text] from [handle] through the registry, its time read there as at a real receipt. */
fun LiveRooms.say(handle: MemoryHandle, text: String) = received(handle, LiveProtocol.parse(text)!!)

/** Sends `ping` and reads up to its `pong`: every message the room sent [handle] before it. */
fun LiveRooms.sync(handle: MemoryHandle): List<JsonNode> {
    say(handle, """{"t":"ping"}""")
    val before = mutableListOf<JsonNode>()
    while (true) {
        val m = handle.next()
        if (m["t"].asText() == "pong") return before
        before.add(m)
    }
}

/**
 * A room's timer that notes, on [clock], when each task it ran had finished: a wake due at `t` has been posted
 * once [ranAt] holds a time at or after `t`, since no wake fires before its time.
 */
class CountingTimer(private val clock: LiveClock) : ScheduledThreadPoolExecutor(1) {
    val ranAt = CopyOnWriteArrayList<Long>()

    init {
        removeOnCancelPolicy = true
    }

    override fun afterExecute(r: Runnable?, t: Throwable?) {
        super.afterExecute(r, t)
        ranAt.add(clock.now())
    }
}

/** A token the test server takes, signed with [key]. */
fun liveToken(userId: String, key: String): String {
    val now = System.currentTimeMillis()
    return Jwts.builder()
        .claims(mapOf("user" to mapOf("id" to userId)))
        .subject("user-$userId")
        .issuedAt(Date(now - 120_000))
        .expiration(Date(now + 3_600_000))
        .signWith(Keys.hmacShaKeyFor(Decoders.BASE64.decode(key)))
        .compact()
}

/**
 * One browser on a real socket. Every message is kept twice: in [inbox], which the `next` helpers read in
 * order, and in [seen], which a test reads whole. Every wait has a deadline.
 */
class LiveClient(val user: String) {
    val inbox = LinkedBlockingQueue<JsonNode>()
    val seen = CopyOnWriteArrayList<JsonNode>()
    val closed = CompletableFuture<Int>()
    @Volatile var closeReason: String? = null
    lateinit var ws: WebSocket

    fun send(text: String) {
        ws.sendText(text, true).exceptionally { null }.join()
    }

    fun next(timeoutMs: Long = WAIT_MS): JsonNode =
        inbox.poll(timeoutMs, TimeUnit.MILLISECONDS) ?: throw TimeoutException("$user: no message in $timeoutMs ms")

    /** The next message named [t], skipping the others; [where] narrows it. */
    fun next(t: String, timeoutMs: Long = WAIT_MS, where: (JsonNode) -> Boolean = { true }): JsonNode {
        val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs)
        while (true) {
            val left = TimeUnit.NANOSECONDS.toMillis(deadline - System.nanoTime())
            val m = inbox.poll(maxOf(left, 0), TimeUnit.MILLISECONDS) ?: throw TimeoutException("$user: no '$t' in $timeoutMs ms")
            if (m["t"].asText() == t && where(m)) return m
        }
    }

    /** Sends `ping` and reads up to its `pong`: every message the room sent this connection before it. */
    fun sync(): List<JsonNode> {
        send("""{"t":"ping"}""")
        val before = mutableListOf<JsonNode>()
        while (true) {
            val m = next()
            if (m["t"].asText() == "pong") return before
            before.add(m)
        }
    }

    fun closeCode(timeoutMs: Long = WAIT_MS): Int = closed.get(timeoutMs, TimeUnit.MILLISECONDS)

    companion object {
        const val WAIT_MS = 8_000L
        private val json = ObjectMapper()
        private val http: HttpClient = HttpClient.newHttpClient()

        /** Opens a socket to [courseId]'s live address on [port] and signs in as [user]; [choose] goes in `auth` when given. */
        fun connect(port: Int, courseId: String, user: String, key: String, choose: Boolean? = null): LiveClient {
            val client = LiveClient(user)
            val listener = object : WebSocket.Listener {
                private val text = StringBuilder()

                override fun onText(webSocket: WebSocket, data: CharSequence, last: Boolean): CompletionStage<*>? {
                    text.append(data)
                    if (last) {
                        val node = json.readTree(text.toString())
                        client.seen.add(node)
                        client.inbox.add(node)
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
            client.ws = http.newWebSocketBuilder()
                .connectTimeout(Duration.ofSeconds(10))
                .buildAsync(URI("ws://localhost:$port/api/v1/courses/$courseId/games/tangerine-fisher/live"), listener)
                .join()
            val chooseField = choose?.let { ""","choose":$it""" }.orEmpty()
            client.send("""{"t":"auth","token":"${liveToken(user, key)}"$chooseField}""")
            return client
        }

        fun awaitTrue(what: String, timeoutMs: Long = WAIT_MS, condition: () -> Boolean) {
            val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs)
            while (!condition()) {
                if (System.nanoTime() > deadline) throw AssertionError("Timed out waiting for: $what")
                Thread.sleep(10)
            }
        }
    }
}
