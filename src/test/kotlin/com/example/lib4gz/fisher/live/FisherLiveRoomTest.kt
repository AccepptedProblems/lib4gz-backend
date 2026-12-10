package com.example.lib4gz.fisher.live

import ch.qos.logback.classic.Level
import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import com.example.lib4gz.courses.service.EnrollmentService
import com.example.lib4gz.fisher.engine.GameState
import com.example.lib4gz.fisher.engine.Kind
import com.example.lib4gz.fisher.engine.Question
import com.example.lib4gz.fisher.engine.Rules
import com.example.lib4gz.fisher.engine.SaveKind
import com.example.lib4gz.fisher.live.LiveClient.Companion.awaitTrue
import com.example.lib4gz.fisher.service.FisherProperties
import com.fasterxml.jackson.databind.JsonNode
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.fail
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.mockito.ArgumentMatchers.anyString
import org.mockito.Mockito.`when`
import org.slf4j.LoggerFactory
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.test.context.TestConfiguration
import org.springframework.boot.test.web.server.LocalServerPort
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Import
import org.springframework.context.annotation.Primary
import org.springframework.test.context.bean.override.mockito.MockitoBean
import java.security.SecureRandom
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.CyclicBarrier
import java.util.concurrent.Executor
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.ceil
import kotlin.math.sqrt

private const val ROOM_TEST_KEY = "BwgJCgsMDQ4PEBESExQVFhcYGRobHB0eHyAhIiMkJSYnKCkqKywtLi8wMTIzNDU2"

/**
 * A room's traffic on real sockets: a server booted on a random port with live switched on and no database.
 * The store and the lookups are [FakeBackend], in memory; every person is enrolled. Settings changed for the
 * test: the lead-in, the reveal and the break last 300 ms, and the rooms try a failed END save again after 100 ms and
 * wait 3 s for the connections of a game that is over. Questions last 2 s. Every course is new to its test.
 */
@SpringBootTest(
    webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
    properties = [
        "spring.flyway.enabled=false",
        "spring.jpa.hibernate.ddl-auto=none",
        "spring.jpa.properties.hibernate.boot.allow_jdbc_metadata_access=false",
        "application.security.jwt.secret-key=$ROOM_TEST_KEY",
        "application.fisher.live.enabled=true",
        "application.fisher.lead-in-ms=300",
        "application.fisher.reveal-ms=300",
        "application.fisher.break-ms=300",
    ]
)
@Import(FisherLiveRoomTest.Fakes::class)
class FisherLiveRoomTest {

    @TestConfiguration
    class Fakes {
        // Primary: the real rooms bean, unused here, must not reach the database either.
        @Bean
        @Primary
        fun fakeBackend() = FakeBackend()

        @Bean
        @Primary
        fun testRooms(backend: FakeBackend, clock: LiveClock, properties: FisherProperties) =
            LiveRooms(properties.rules, backend, clock, saveRetryMs = listOf(100L, 100L, 100L), graceMs = 3_000)
    }

    @MockitoBean
    lateinit var enrollmentService: EnrollmentService

    @LocalServerPort
    var port: Int = 0

    @Autowired lateinit var backend: FakeBackend
    @Autowired lateinit var rooms: LiveRooms
    @Autowired lateinit var clock: LiveClock
    @Autowired lateinit var properties: FisherProperties

    private val clients = mutableListOf<LiveClient>()
    private val hosts = mutableListOf<LiveClient>()
    private val ownRooms = mutableListOf<LiveRooms>()
    private val pools = mutableListOf<ExecutorService>()
    private val roomLog = ListAppender<ILoggingEvent>()
    private val roomLogger = LoggerFactory.getLogger(LiveRoom::class.java) as Logger

    @BeforeEach
    fun setUp() {
        `when`(enrollmentService.isEnrolledInCourse(anyString(), anyString())).thenReturn(true)
        roomLog.start()
        roomLogger.addAppender(roomLog)
    }

    @AfterEach
    fun tearDown() {
        roomLogger.detachAppender(roomLog)
        roomLogger.level = null
        ownRooms.forEach { it.destroy() }
        pools.forEach { it.shutdownNow() }
        ownRooms.clear()
        pools.clear()
        // A game left running would run on in memory: its host ends it.
        hosts.filter { !it.closed.isDone }.forEach { it.send("""{"t":"end"}""") }
        clients.forEach { it.ws.abort() }
        clients.clear()
        hosts.clear()
    }

    // ---- Questions ----

    private val hook1 = Question(Kind.CHOICE, "Two and two?", listOf("3", "4", "5", "6"), 1, emptyList(), CLOCK_MS)
    private val net2 = Question(Kind.FILL, "The sky is ___", emptyList(), null, listOf("blue", "sky blue"), CLOCK_MS)
    private val hook3 = Question(Kind.CHOICE, "The last letter?", listOf("w", "x", "y", "z"), 3, emptyList(), CLOCK_MS)
    private val twoOptions = Question(Kind.CHOICE, "True?", listOf("yes", "no"), 1, emptyList(), CLOCK_MS)

    // ---- A room ----

    private inner class Room(val course: String, val game: FakeBackend.FakeGame, val host: LiveClient, val players: Map<String, LiveClient>) {
        operator fun get(name: String) = players.getValue(name)
        val everyone get() = players.values + host

        /** The host presses Start; everyone gets the first question. */
        fun start(): Map<LiveClient, JsonNode> {
            host.send("""{"t":"start"}""")
            return everyone.associateWith { it.next("question") }
        }
    }

    private fun course() = "crs_${UUID.randomUUID().toString().take(8)}"

    private fun person(name: String) = "usr_$name${UUID.randomUUID().toString().take(6)}"

    private fun connect(course: String, user: String) = LiveClient.connect(port, course, user, ROOM_TEST_KEY).also { clients += it }

    /** Connects [user] and reads up to their `joined`. */
    private fun join(course: String, user: String): Pair<LiveClient, JsonNode> {
        val client = connect(course, user)
        return client to client.next("joined")
    }

    /** A lobby of [questions]: a host who watches (or plays) and players named [names], everyone joined. */
    private fun lobby(questions: List<Question>, names: List<String>, hostPlays: Boolean = false, course: String = course()): Room {
        val hostId = person("host")
        val game = backend.open(course, hostId, questions)
        val host = join(course, hostId).first.also { hosts += it }
        if (hostPlays) host.send("""{"t":"mode","plays":true}""")
        val players = names.associateWith { join(course, person(it)).first }
        // Every join is through the room's thread once each has had its own pong.
        (players.values + host).forEach { it.sync() }
        return Room(course, game, host, players)
    }

    private fun awaitServerTime(at: Long) = awaitTrue("the server's clock reaches $at") { clock.now() >= at }

    /** Server message fields as a set, `t` included. */
    private fun fields(m: JsonNode) = m.fieldNames().asSequence().toSet()

    // ---- Joining ----

    @Test
    fun `a join after Start is refused with 4004 and the reason`() {
        val room = lobby(listOf(hook1), listOf("a"))
        room.start()
        val late = connect(room.course, person("late"))
        assertThat(late.closeCode()).isEqualTo(LiveProtocol.REFUSED)
        assertThat(late.closeReason).isEqualTo("The game has already started.")
        assertThat(late.seen).isEmpty()
    }

    @Test
    fun `player 31 is refused with 4004, the room is full`() {
        val room = lobby(listOf(hook1), (1..30).map { "p$it" })
        val roster = room.host.seen.last { it["t"].asText() == "roster" }
        assertThat(roster["players"].size()).isEqualTo(30)
        val extra = connect(room.course, person("p31"))
        assertThat(extra.closeCode()).isEqualTo(LiveProtocol.REFUSED)
        assertThat(extra.closeReason).isEqualTo("The room is full.")
    }

    @Test
    fun `a course with no unfinished game is refused with 4004`() {
        val client = connect(course(), person("lost"))
        assertThat(client.closeCode()).isEqualTo(LiveProtocol.REFUSED)
        assertThat(client.closeReason).isEqualTo("This course has no open room.")
    }

    @Test
    fun `joined carries the sea, the looks and the snapshot, and everyone gets the roster with names`() {
        val hostId = person("host")
        val course = course()
        backend.open(course, hostId, listOf(hook1))
        backend.names[hostId] = "Teacher"
        val (host, joined) = join(course, hostId)
        hosts += host
        assertThat(joined["you"].asText()).isEqualTo(hostId)
        assertThat(joined["host"].asText()).isEqualTo(hostId)
        assertThat(joined["hostPlays"].asBoolean()).isFalse()
        assertThat(joined["now"].asLong()).isBetween(clock.now() - 5_000, clock.now())
        assertThat(joined["sea"]["width"].asInt()).isEqualTo(1600)
        assertThat(joined["sea"]["speed"].asDouble()).isEqualTo(600.0)
        assertThat(joined["sea"]["hooks"].map { it["x"].asDouble() }).containsExactly(260.0, 620.0, 980.0, 1340.0)
        assertThat(joined["looks"].map { it.asText() }).isEqualTo(properties.looks)
        assertThat(joined["snapshot"]["phase"].asText()).isEqualTo("lobby")
        // A watching host's join changes no roster, and they get one all the same.
        assertThat(host.next("roster")["players"].size()).isZero()

        val student = person("an")
        backend.names[student] = "An"
        val (a, _) = join(course, student)
        val roster = a.next("roster")
        assertThat(roster["players"].map { listOf(it["id"].asText(), it["name"].asText(), it["look"].asText(), it["slot"].asInt(), it["connected"].asBoolean()) })
            .containsExactly(listOf(student, "An", "tangerine", 0, true))
        assertThat(host.next("roster")).isEqualTo(roster)
    }

    // ---- The host's commands ----

    @Test
    fun `a student's Start, Pause, Resume, End and Mode are refused with the engine's reason`() {
        val room = lobby(listOf(hook1), listOf("a"))
        val a = room["a"]
        for (command in listOf("start", "pause", "resume", "end")) {
            a.send("""{"t":"$command"}""")
            assertThat(a.next("refused")["reason"].asText()).isEqualTo("Only the host can do that.")
        }
        a.send("""{"t":"mode","plays":true}""")
        assertThat(a.next("refused")["reason"].asText()).isEqualTo("Only the host can do that.")
        // Nothing started, nothing ended: the lobby is as it was.
        assertThat(room.game.attempts).doesNotContain(SaveKind.START, SaveKind.END, SaveKind.CLOSE)
        room.start()
        for (command in listOf("pause", "end")) {
            a.send("""{"t":"$command"}""")
            assertThat(a.next("refused")["reason"].asText()).isEqualTo("Only the host can do that.")
        }
        assertThat(a.closed.isDone).isFalse()
    }

    @Test
    fun `a message of a shape the engine does not check is 4008`() {
        val room = lobby(listOf(hook1), listOf("a", "b", "c", "d"))
        val shapes = listOf("""{"t":"tap","x":"1","y":2}""", """{"t":"answer"}""", """{"t":"look","id":3}""", """{"t":"mode","plays":"yes"}""")
        shapes.zip(listOf("a", "b", "c", "d")).forEach { (shape, name) ->
            room[name].send(shape)
            assertThat(room[name].closeCode()).isEqualTo(LiveProtocol.NOT_UNDERSTOOD)
        }
    }

    // ---- The question and the Hidden phase ----

    @Test
    fun `a question message carries no key, a choice in hook order and a fill with no options`() {
        val room = lobby(listOf(hook1, net2), listOf("a"))
        val question = room.start().getValue(room["a"])
        assertThat(fields(question)).containsExactlyInAnyOrder(
            "t", "n", "of", "kind", "text", "options", "clockMs", "asker", "opensAt", "rainbow", "slimed"
        )
        assertThat(question["kind"].asText()).isEqualTo("choice")
        assertThat(question["options"].map { it.asText() }).containsExactlyInAnyOrder("3", "4", "5", "6")
        assertThat(question["of"].asInt()).isEqualTo(2)

        // Question 2 is a fill: its accepted answers appear nowhere before its reveal.
        awaitServerTime(question["opensAt"].asLong())
        room["a"].send("""{"t":"tap","hook":${question["options"].map { it.asText() }.indexOf("4")}}""")
        val fill = room["a"].next("question")
        assertThat(fields(fill)).containsExactlyInAnyOrder("t", "n", "of", "kind", "text", "clockMs", "asker", "opensAt", "rainbow", "slimed")
        assertThat(fill["kind"].asText()).isEqualTo("fill")
        assertThat(fill.toString()).doesNotContain("blue")
        assertThat(room.host.sync().filter { it["t"].asText() != "reveal" }.toString()).doesNotContain("blue")
    }

    @Test
    fun `a question of two options sends null at the outer hooks, a tap there takes nothing, and the reveal's right hook is a middle one`() {
        val room = lobby(listOf(twoOptions), listOf("a", "b"))
        val questions = room.start()
        val question = questions.getValue(room["a"])
        val options = question["options"]
        assertThat(options.size()).isEqualTo(4)
        assertThat(options[0].isNull && options[3].isNull).isTrue()
        assertThat(listOf(options[1].asText(), options[2].asText())).containsExactlyInAnyOrder("yes", "no")
        val right = if (options[1].asText() == "no") 1 else 2
        assertThat(questions.getValue(room.host)["options"]).isEqualTo(options)

        // B comes back while the question is open: its snapshot carries the same four places.
        room["b"].ws.abort()
        val (b, joined) = join(room.course, room["b"].user)
        assertThat(joined["snapshot"]["question"]["options"]).isEqualTo(options)

        awaitServerTime(question["opensAt"].asLong())
        val a = room["a"]
        a.send("""{"t":"tap","hook":0}""")
        a.send("""{"t":"tap","hook":3}""")
        a.send("""{"t":"tap","hook":$right}""")
        b.send("""{"t":"tap","hook":${3 - right}}""")
        assertThat(a.next("locked")["hook"].asInt()).isEqualTo(right)
        val reveal = a.next("reveal")
        assertThat(reveal["right"].asInt()).isEqualTo(right)
        val hooks = reveal["players"].associate { it["id"].asText() to it["hook"].asInt() }
        assertThat(hooks).isEqualTo(mapOf(a.user to right, b.user to 3 - right))
        // The taps on the outer hooks made no swim, and A's connection stayed open for its locked and reveal.
        val outer = listOf(0, 3).map { properties.rules.hooks[it].let { p -> p.x to p.y } }
        room.host.next("reveal")   // every swim the host was sent comes before it
        val swimsTo = room.host.seen.filter { it["t"].asText() == "swim" }.map { it["to"]["x"].asDouble() to it["to"]["y"].asDouble() }
        assertThat(swimsTo).contains(properties.rules.hooks[right].let { it.x to it.y })
        assertThat(swimsTo).doesNotContainAnyElementsOf(outer)
    }

    @Test
    fun `another player's tap is not delivered during a hook question, and is delivered to a watching host`() {
        val room = lobby(listOf(hook1), listOf("a", "b"))
        val (a, b, host) = Triple(room["a"], room["b"], room.host)
        // In the lobby everyone sees every swim.
        a.send("""{"t":"tap","x":700,"y":600}""")
        assertThat(b.next("swim")["player"].asText()).isEqualTo(a.user)

        val question = room.start().getValue(a)
        awaitServerTime(question["opensAt"].asLong())
        a.send("""{"t":"tap","x":800,"y":650}""")
        val seenByHost = host.next("swim") { it["player"].asText() == a.user && it["to"]["x"].asDouble() == 800.0 }
        assertThat(seenByHost["at"].asLong()).isGreaterThanOrEqualTo(question["opensAt"].asLong())

        // B taps after the host saw A's tap: anything of A's would reach B before B's own swim.
        b.send("""{"t":"tap","x":900,"y":650}""")
        b.next("swim") { it["player"].asText() == b.user && it["to"]["x"].asDouble() == 900.0 }
        val sinceQuestion = b.seen.dropWhile { it["t"].asText() != "question" }
        assertThat(sinceQuestion.filter { it["t"].asText() == "swim" }.map { it["player"].asText() }).containsOnly(b.user)
        // The host saw both fish all along, the slots of the lead-in included.
        assertThat(host.seen.dropWhile { it["t"].asText() != "question" }.filter { it["t"].asText() == "swim" }.map { it["player"].asText() })
            .contains(a.user, b.user)
    }

    @Test
    fun `a reconnect in the middle of a hook question gets a snapshot with no other fish`() {
        val room = lobby(listOf(hook1), listOf("a", "b"))
        val question = room.start().getValue(room["a"])
        awaitServerTime(question["opensAt"].asLong())
        room["a"].send("""{"t":"tap","x":800,"y":650}""")
        room["b"].send("""{"t":"tap","x":900,"y":650}""")
        room.host.next("swim") { it["player"].asText() == room["b"].user && it["to"]["x"].asDouble() == 900.0 }

        room["a"].ws.abort()
        val (a2, joined) = join(room.course, room["a"].user)
        val snapshot = joined["snapshot"]
        assertThat(snapshot["phase"].asText()).isEqualTo("question")
        assertThat(snapshot["question"]["n"].asInt()).isEqualTo(1)
        assertThat(snapshot["question"].has("correctIndex")).isFalse()
        assertThat(snapshot["answered"].asBoolean()).isFalse()
        assertThat(snapshot["swims"].map { it["player"].asText() }).containsExactly(a2.user)
        assertThat(snapshot["swims"][0]["to"]["x"].asDouble()).isEqualTo(800.0)

        // A watching host who comes back sees both.
        room.host.ws.abort()
        val (host2, hostJoined) = join(room.course, room.host.user)
        hosts += host2
        assertThat(hostJoined["snapshot"]["swims"].map { it["player"].asText() }).containsExactlyInAnyOrder(a2.user, room["b"].user)
    }

    @Test
    fun `a swim reaches everyone in the lobby, a break and a net question, in a hook question only its player and a watching host`() {
        val rules = properties.rules.copy(leadInMs = 1_500, revealMs = 1_000, breakMs = 1_500)
        val raw = Raw(rules).open(listOf(hook1, net2), listOf("a", "b"))
        var (a, b, host) = Triple(raw["a"], raw["b"], raw.host)
        var x = 300.0
        /** A sends [text], a spot tap by default; who then got A's swim to [toX]. */
        fun receivers(text: String? = null, toX: Double? = null): Set<String> {
            x += 10
            val to = toX ?: x
            raw.say(a, text ?: """{"t":"tap","x":$x,"y":600}""")
            return listOf(a, b, host).filter { h ->
                raw.sync(h).any { it["t"].asText() == "swim" && it["player"].asText() == a.userId && it["to"]["x"].asDouble() == to }
            }.map { it.userId }.toSet()
        }
        val everyone = setOf(a.userId, b.userId, host.userId)
        val ownAndHost = setOf(a.userId, host.userId)
        val hook0 = """{"t":"tap","hook":0}"""
        val hook0x = rules.hooks[0].x

        assertThat(receivers()).describedAs("the lobby").isEqualTo(everyone)
        assertThat(receivers(hook0, hook0x)).describedAs("a hook in the lobby").isEmpty()

        raw.say(host, """{"t":"start"}""")
        val q1 = a.next("question")
        listOf(b, host).forEach { it.next("question") }
        assertThat(receivers()).describedAs("a hook question's lead-in").isEqualTo(ownAndHost)
        assertThat(receivers(hook0, hook0x)).describedAs("a hook in the lead-in").isEmpty()
        assertThat(clock.now()).isLessThan(q1["opensAt"].asLong())
        awaitServerTime(q1["opensAt"].asLong())
        assertThat(receivers()).describedAs("a hook question's clock").isEqualTo(ownAndHost)

        val r1 = b.next("reveal")
        assertThat(receivers()).describedAs("a reveal").isEmpty()
        assertThat(clock.now()).isLessThan(r1["nextAt"].asLong())

        val rest = b.next("break")
        assertThat(rest["until"].asLong()).isEqualTo(r1["nextAt"].asLong() + rules.breakMs)
        assertThat(receivers()).describedAs("a break").isEqualTo(everyone)
        assertThat(receivers(hook0, hook0x)).describedAs("a hook in a break").isEmpty()

        // B comes back during the break: its snapshot holds the break and every fish, B's own still on its slot.
        val again = raw.join(b.userId)
        raw.room.closed(b)
        b = again
        val snapshot = b.seen.first { it["t"].asText() == "joined" }["snapshot"]
        assertThat(snapshot["phase"].asText()).isEqualTo("break")
        assertThat(snapshot["break"]).isEqualTo(rest)
        assertThat(snapshot["question"].isNull && snapshot["reveal"].isNull && snapshot["until"].isNull).isTrue()
        assertThat(snapshot["swims"].map { it["player"].asText() }).containsExactlyInAnyOrder(a.userId, b.userId)
        val bSwim = snapshot["swims"].single { it["player"].asText() == b.userId }
        assertThat(bSwim["from"]).isEqualTo(bSwim["to"])
        assertThat(bSwim["to"]["x"].asDouble() to bSwim["to"]["y"].asDouble()).isEqualTo(rules.slots[1].x to rules.slots[1].y)
        assertThat(bSwim["at"].asLong()).isEqualTo(r1["nextAt"].asLong())
        assertThat(clock.now()).isLessThan(rest["until"].asLong())

        val q2 = a.next("question")
        assertThat(q2["kind"].asText()).isEqualTo("fill")
        assertThat(q2["rainbow"]).isEqualTo(rest["rainbow"])
        assertThat(q2["slimed"]).isEqualTo(rest["slimed"])
        assertThat(receivers()).describedAs("a net question's lead-in").isEqualTo(everyone)
        awaitServerTime(q2["opensAt"].asLong())
        assertThat(receivers()).describedAs("a net question's clock").isEqualTo(everyone)
        assertThat(receivers(hook0, hook0x)).describedAs("a hook in a net question").isEmpty()
    }

    // ---- One person, two connections ----

    @Test
    fun `a second connection closes the first with 4002, and the first's close is not the player leaving`() {
        val room = lobby(listOf(hook1), listOf("a"))
        val first = room["a"]
        val (second, joined) = join(room.course, first.user)
        assertThat(first.closeCode()).isEqualTo(LiveProtocol.TAKEN_OVER)
        assertThat(joined["snapshot"]["phase"].asText()).isEqualTo("lobby")
        // A second tab changes no roster, and gets one all the same.
        assertThat(second.next("roster")["players"].single()["connected"].asBoolean()).isTrue()

        awaitTrue("the first connection's close reached its room") { rooms.connectionsOf(room.course) == 2 }
        val hostSaw = room.host.sync()
        assertThat(hostSaw.filter { it["t"].asText() == "roster" }).isEmpty()
        // Start works with the second connection as the one player.
        room.host.send("""{"t":"start"}""")
        assertThat(second.next("question")["n"].asInt()).isEqualTo(1)
        assertThat(second.closed.isDone).isFalse()
    }

    @Test
    fun `five connections of one person leave the newest, the other four closed with 4002`() {
        val room = lobby(listOf(hook1), listOf("a"))
        val user = room["a"].user
        val more = (1..4).map { connect(room.course, user) }
        val newest = more.last()
        newest.next("joined")
        (listOf(room["a"]) + more.dropLast(1)).forEach { assertThat(it.closeCode()).isEqualTo(LiveProtocol.TAKEN_OVER) }
        awaitTrue("the four closes reached the room") { rooms.connectionsOf(room.course) == 2 }
        val roster = newest.sync().last { it["t"].asText() == "roster" }
        assertThat(roster["players"].single()["connected"].asBoolean()).isTrue()
        assertThat(newest.closed.isDone).isFalse()
    }

    // ---- Saves ----

    @Test
    fun `a refused save closes every connection of the room with 4003 and drops the room`() {
        val room = lobby(listOf(hook1), listOf("a", "b"))
        room.game.refuseAll = true
        room["a"].send("""{"t":"look","id":"koi"}""")
        room.everyone.forEach { assertThat(it.closeCode()).isEqualTo(LiveProtocol.ROOM_CLOSED) }
        awaitTrue("the room left memory") { !rooms.hasRoom(room.course) }
    }

    @Test
    fun `a save that throws does not kill the room`() {
        val room = lobby(listOf(hook1), listOf("a"))
        room.game.throwOnce = SaveKind.LOOK
        room["a"].send("""{"t":"look","id":"koi"}""")
        assertThat(room["a"].next("roster")["players"][0]["look"].asText()).isEqualTo("koi")
        room["a"].send("""{"t":"look","id":"clown"}""")
        assertThat(room["a"].next("roster")["players"][0]["look"].asText()).isEqualTo("clown")
        awaitTrue("the second look saved") { room.game.written.any { it.kind == SaveKind.LOOK } }
        assertThat(room.game.saved.players.single().look).isEqualTo("clown")
        room.start()
    }

    @Test
    fun `a failed END save is tried again until it is written`() {
        val room = lobby(listOf(hook1), listOf("a"))
        room.game.failEnds.set(2)
        room.start()
        room.host.send("""{"t":"end"}""")
        val ended = room["a"].next("ended")
        assertThat(ended["early"].asBoolean()).isTrue()
        assertThat(room["a"].closeCode()).isEqualTo(LiveProtocol.REFUSED)
        assertThat(room["a"].closeReason).isEqualTo("This game has ended.")
        assertThat(room.game.attempts.count { it == SaveKind.END }).isEqualTo(3)
        assertThat(room.game.saved.state).isEqualTo(GameState.FINISHED)
        assertThat(room.game.saved.endedEarly).isTrue()
    }

    // ---- A room's lifetime ----

    @Test
    fun `a room leaves memory once its game ends and its connections close, a lobby's End too`() {
        val room = lobby(listOf(hook1, net2), listOf("a"))
        room.start()
        room.host.send("""{"t":"end"}""")
        room.everyone.forEach { assertThat(it.closeCode()).isEqualTo(LiveProtocol.REFUSED) }
        awaitTrue("the room left memory") { !rooms.hasRoom(room.course) }

        val lobby = lobby(listOf(hook1), listOf("a"))
        lobby.host.send("""{"t":"end"}""")
        lobby.everyone.forEach { assertThat(it.closeCode()).isEqualTo(LiveProtocol.ROOM_CLOSED) }
        assertThat(lobby.game.saved.state).isEqualTo(GameState.CLOSED)
        awaitTrue("the lobby's room left memory") { !rooms.hasRoom(lobby.course) }
    }

    @Test
    fun `a member who comes back after the end, while the room is still in memory, gets the ranking`() {
        val room = lobby(listOf(net2), listOf("a", "b"))
        val release = CountDownLatch(1)
        room.game.holdEnd = release
        try {
            val question = room.start().getValue(room["a"])
            awaitServerTime(question["opensAt"].asLong())
            room["a"].send("""{"t":"answer","text":"blue"}""")
            room["b"].send("""{"t":"answer","text":"red"}""")
            room["a"].next("reveal")
            // A drops in the final reveal; the game ends while A is away, its END save held.
            room["a"].ws.abort()
            val ended = room["b"].next("ended")
            assertThat(room.game.endEntered.await(LiveClient.WAIT_MS, java.util.concurrent.TimeUnit.MILLISECONDS)).isTrue()

            val (back, joined) = join(room.course, room["a"].user)
            assertThat(joined["snapshot"]["phase"].asText()).isEqualTo("ended")
            val again = back.next("ended")
            assertThat(again).isEqualTo(ended)
            assertThat(again["ranking"][0]["id"].asText()).isEqualTo(room["a"].user)
            assertThat(back.closeCode()).isEqualTo(LiveProtocol.REFUSED)
            assertThat(back.closeReason).isEqualTo("This game has ended.")
        } finally {
            release.countDown()
        }
        awaitTrue("the room left memory") { !rooms.hasRoom(room.course) }
    }

    @Test
    fun `two rooms in two courses run side by side and never see each other's messages`() {
        val x = lobby(listOf(hook1), listOf("a", "b"))
        val y = lobby(listOf(net2), listOf("c", "d"))
        x["a"].send("""{"t":"tap","x":700,"y":600}""")
        y["c"].send("""{"t":"tap","x":700,"y":600}""")
        x["b"].next("swim")
        y["d"].next("swim")
        assertThat(x.start().values.map { it["kind"].asText() }).containsOnly("choice")
        assertThat(y.start().values.map { it["kind"].asText() }).containsOnly("fill")
        val xIds = x.everyone.map { it.user }
        val yIds = y.everyone.map { it.user }
        (x.everyone + y.everyone).forEach { it.sync() }
        x.everyone.forEach { c -> assertThat(yIds.none { c.seen.toString().contains(it) }).isTrue() }
        y.everyone.forEach { c -> assertThat(xIds.none { c.seen.toString().contains(it) }).isTrue() }
        assertThat(rooms.hasRoom(x.course) && rooms.hasRoom(y.course)).isTrue()
    }

    // ---- A whole game ----

    /** `500 + round(500 * max(0, 1 - e / c))`, half up, in whole numbers: the test's own count. */
    private fun expectedPoints(elapsedMs: Long, clockMs: Long): Int {
        val e = elapsedMs.coerceIn(0, clockMs)
        return (500 + (1000 * (clockMs - e) + clockMs) / (2 * clockMs)).toInt()
    }

    /** A player's line of [reveal]. */
    private fun line(reveal: JsonNode, id: String) = reveal["players"].single { it["id"].asText() == id }

    /** Taps the hook carrying [option] and answers the time of the taken tap, the player's own swim. */
    private fun tapOption(c: LiveClient, question: JsonNode, option: String): Long {
        val hook = question["options"].map { it.asText() }.indexOf(option)
        c.send("""{"t":"tap","hook":$hook}""")
        return c.next("swim") { it["player"].asText() == c.user && it["at"].asLong() >= question["opensAt"].asLong() }["at"].asLong()
    }

    @Test
    fun `a game of 3 played to the ranking, every score counted, each question's planned and real end logged`() {
        val room = lobby(listOf(hook1, net2, hook3), listOf("a", "b", "c"))
        val (a, b, c) = Triple(room["a"], room["b"], room["c"])
        val ids = listOf(a, b, c).map { it.user }
        val points = ids.associateWith { 0 }.toMutableMap()
        val streak = ids.associateWith { 0 }.toMutableMap()

        // Question 1, a hook: A right, B wrong, C nothing; the clock runs out.
        val q1 = room.start().getValue(a)
        listOf(a, b, c).forEach { it.sync() }
        awaitServerTime(q1["opensAt"].asLong())
        val aAt = tapOption(a, q1, "4")
        tapOption(b, q1, "5")
        val r1 = a.next("reveal")
        assertThat(r1["right"].asInt()).isEqualTo(q1["options"].map { it.asText() }.indexOf("4"))
        assertThat(r1["net"].isNull).isTrue()
        assertThat(r1["fastest"].asText()).isEqualTo(a.user)
        assertThat(r1["nextAt"].asLong()).isGreaterThan(0)
        val aGain1 = expectedPoints(aAt - q1["opensAt"].asLong(), CLOCK_MS)
        assertThat(line(r1, a.user)["gained"].asInt()).isEqualTo(aGain1)
        points[a.user] = aGain1
        streak[a.user] = 1
        for ((id, outcome) in listOf(a.user to "right", b.user to "wrong", c.user to "none")) {
            assertThat(line(r1, id)["outcome"].asText()).isEqualTo(outcome)
            assertThat(line(r1, id)["points"].asInt()).isEqualTo(points[id])
            assertThat(line(r1, id)["streak"].asInt()).isEqualTo(streak[id])
        }
        assertThat(line(r1, a.user)["place"].asInt()).isEqualTo(1)
        // Each line's hook is the one that player's fish bit; no answer, no hook.
        val hooks1 = q1["options"].map { it.asText() }
        assertThat(line(r1, a.user)["hook"].asInt()).isEqualTo(hooks1.indexOf("4"))
        assertThat(line(r1, b.user)["hook"].asInt()).isEqualTo(hooks1.indexOf("5"))
        assertThat(line(r1, c.user)["hook"].isNull).isTrue()

        // Question 2, a net: A and B right, C wrong; the last answer ends it. More than half: torn.
        val q2 = a.next("question")
        listOf(b, c).forEach { it.next("question") }
        assertThat(q2["rainbow"].asText()).isEqualTo(a.user)
        assertThat(q2["slimed"].map { it.asText() }).containsExactly(c.user)
        awaitServerTime(q2["opensAt"].asLong())
        val bounds = mutableMapOf<String, IntRange>()
        for ((client, text) in listOf(a to "blue", b to " Sky  BLUE ", c to "red")) {
            val before = clock.now()
            client.send("""{"t":"answer","text":"$text"}""")
            val locked = client.next("locked")
            assertThat(locked.has("hook")).isFalse()
            val after = clock.now()
            val opens = q2["opensAt"].asLong()
            bounds[client.user] = expectedPoints(after - opens, CLOCK_MS)..expectedPoints(before - opens, CLOCK_MS)
        }
        val r2 = a.next("reveal")
        assertThat(r2["right"].asText()).isEqualTo("blue")
        assertThat(r2["net"].asText()).isEqualTo("torn")
        for (id in listOf(a.user, b.user)) {
            val gained = line(r2, id)["gained"].asInt()
            assertThat(gained).isBetween(bounds.getValue(id).first, bounds.getValue(id).last)
            points[id] = points.getValue(id) + gained
            streak[id] = streak.getValue(id) + 1
        }
        assertThat(line(r2, c.user)["outcome"].asText()).isEqualTo("wrong")
        assertThat(line(r2, c.user)["gained"].asInt()).isZero()
        ids.forEach {
            assertThat(line(r2, it)["points"].asInt()).isEqualTo(points[it])
            assertThat(line(r2, it)["streak"].asInt()).isEqualTo(streak[it])
            assertThat(line(r2, it)["hook"].isNull).isTrue()   // a net round has no hook
        }

        // Question 3, a hook: everyone right; the last bite ends it.
        val q3 = a.next("question")
        listOf(b, c).forEach { it.next("question") }
        awaitServerTime(q3["opensAt"].asLong())
        val taps = listOf(a, b, c).associate { it.user to tapOption(it, q3, "z") }
        val r3 = a.next("reveal")
        assertThat(r3["nextAt"].isNull).isTrue()
        for (id in ids) {
            val gained = expectedPoints(taps.getValue(id) - q3["opensAt"].asLong(), CLOCK_MS)
            assertThat(line(r3, id)["gained"].asInt()).isEqualTo(gained)
            points[id] = points.getValue(id) + gained
            streak[id] = streak.getValue(id) + 1
            assertThat(line(r3, id)["points"].asInt()).isEqualTo(points[id])
            assertThat(line(r3, id)["streak"].asInt()).isEqualTo(streak[id])
            assertThat(line(r3, id)["hook"].asInt()).isEqualTo(q3["options"].map { it.asText() }.indexOf("z"))
        }

        // The ranking, by points: A, B, C, as the test counts them.
        val ended = room.host.next("ended")
        assertThat(ended["early"].asBoolean()).isFalse()
        assertThat(ended["ranking"].map { it["id"].asText() }).containsExactly(a.user, b.user, c.user)
        assertThat(ended["ranking"].map { it["points"].asInt() }).containsExactly(points[a.user], points[b.user], points[c.user])
        assertThat(ended["ranking"].map { it["place"].asInt() }).containsExactly(1, 2, 3)
        assertThat(ended["ranking"].map { it["name"].asText() }).containsExactly("Name ${a.user}", "Name ${b.user}", "Name ${c.user}")
        listOf(a, b, c).forEach { assertThat(it.next("ended")).isEqualTo(ended) }
        awaitTrue("the END save written") { room.game.saved.state == GameState.FINISHED }
        assertThat(room.game.saved.players.associate { it.id to it.points }).isEqualTo(points)
        assertThat(room.game.saved.players.associate { it.id to it.place }).isEqualTo(mapOf(a.user to 1, b.user to 2, c.user to 3))

        // One line a question: its planned end and its real end, never before it.
        val ends = roomLog.list.map { it.formattedMessage }
            .mapNotNull { Regex("game ${room.game.id} question (\\d+): planned end (\\d+), real end (\\d+), late (-?\\d+) ms").find(it) }
            .map { m -> m.groupValues.drop(1).map { it.toLong() } }
        assertThat(ends.map { it[0] }).containsExactly(1L, 2L, 3L)
        assertThat(ends[0][1]).isEqualTo(q1["opensAt"].asLong() + CLOCK_MS)
        ends.forEach { (_, planned, real, late) ->
            assertThat(real).isGreaterThanOrEqualTo(planned)
            assertThat(late).isEqualTo(real - planned).isLessThan(1_000)
        }
    }

    @Test
    fun `a fish that bit in one hook question and gives no answer in a later one has no hook in the later reveal`() {
        val room = lobby(listOf(hook1, hook3), listOf("a", "b"))
        val (a, b) = room["a"] to room["b"]

        // Question 1: A bites the hook carrying "4", B gives no answer; the clock runs out.
        val q1 = room.start().getValue(a)
        listOf(a, b).forEach { it.sync() }
        awaitServerTime(q1["opensAt"].asLong())
        tapOption(a, q1, "4")
        val r1 = a.next("reveal")
        assertThat(line(r1, a.user)["hook"].asInt()).isEqualTo(q1["options"].map { it.asText() }.indexOf("4"))

        // Question 2: B bites, A gives no answer: A's line has no hook, not question 1's.
        val q2 = a.next("question")
        b.next("question")
        listOf(a, b).forEach { it.sync() }
        awaitServerTime(q2["opensAt"].asLong())
        tapOption(b, q2, "z")
        val r2 = a.next("reveal")
        assertThat(r2["n"].asInt()).isEqualTo(2)
        assertThat(line(r2, a.user)["outcome"].asText()).isEqualTo("none")
        assertThat(line(r2, a.user)["hook"].isNull).isTrue()
        assertThat(line(r2, b.user)["hook"].asInt()).isEqualTo(q2["options"].map { it.asText() }.indexOf("z"))
    }

    @Test
    fun `every server message of the Live messages table has exactly the fields of its row`() {
        val room = lobby(listOf(hook1, net2), listOf("a", "b"))
        val (a, b, host) = Triple(room["a"], room["b"], room.host)
        a.send("""{"t":"tap","x":700,"y":600}""")
        b.next("swim")

        val q1 = room.start().getValue(a)
        host.send("""{"t":"pause"}""")
        awaitServerTime(q1["opensAt"].asLong())
        tapOption(a, q1, "4")
        tapOption(b, q1, "3")
        host.next("paused")
        host.send("""{"t":"resume"}""")
        host.next("resumed")
        val q2 = a.next("question")
        a.send("""{"t":"look","id":"koi"}""")
        a.next("refused")
        awaitServerTime(q2["opensAt"].asLong())
        a.send("""{"t":"answer","text":"blue"}""")
        a.next("clock")
        b.send("""{"t":"answer","text":"red"}""")
        host.next("ended")
        room.everyone.forEach { it.closeCode() }
        val all = room.everyone.flatMap { it.seen }

        // Every message, field for field and type for type, each connection's in the order it came.
        room.everyone.forEach { c -> Wire().apply { c.seen.forEach { message(it) } } }
        assertThat(all.map { it["t"].asText() }.toSet()).containsAll(Wire.SERVER_MESSAGES - "pong")
        // Both forms of question and locked were seen.
        assertThat(all.filter { it["t"].asText() == "question" }.map { it["kind"].asText() }.toSet()).containsExactlyInAnyOrder("choice", "fill")
        assertThat(all.filter { it["t"].asText() == "locked" }.map { it.has("hook") }.toSet()).containsExactlyInAnyOrder(true, false)
    }

    // ---- In memory: a room driven directly, on handles that hold no socket ----

    /**
     * One course's [LiveRoom] on executors of the test's own: a timer that notes when each task it ran finished,
     * and blocking threads that count the reads handed to them and the reads come back, their result posted.
     */
    private inner class Raw(rules: Rules = properties.rules) {
        val course = course()
        val timer = CountingTimer(clock)
        private val readsAsked = AtomicInteger()
        private val readsDone = AtomicInteger()
        val room: LiveRoom
        lateinit var game: FakeBackend.FakeGame
        lateinit var host: MemoryHandle
        val players = LinkedHashMap<String, MemoryHandle>()

        init {
            val blockingPool = Executors.newFixedThreadPool(4)
            val roomThreads = Executors.newFixedThreadPool(2)
            val saves = Executors.newFixedThreadPool(2)
            pools += listOf(timer, blockingPool, roomThreads, saves)
            val blocking = Executor { task ->
                readsAsked.incrementAndGet()
                blockingPool.execute {
                    try {
                        task.run()
                    } finally {
                        readsDone.incrementAndGet()
                    }
                }
            }
            val env = RoomEnv(rules, backend, clock, SecureRandom(), roomThreads, blocking, saves, timer, listOf(100L, 100L, 100L), 3_000) {}
            room = LiveRoom(course, env)
        }

        operator fun get(name: String) = players.getValue(name)

        /** Opens the course's game of [questions] and joins its watching host, then players named [names]. */
        fun open(questions: List<Question>, names: List<String>): Raw {
            val hostId = person("host")
            game = backend.open(course, hostId, questions)
            host = join(hostId)
            names.forEach { players[it] = join(person(it)) }
            (players.values + host).forEach { sync(it) }
            return this
        }

        fun connect(user: String) = MemoryHandle(user, course).also { room.connected(it) }

        fun join(user: String) = connect(user).also { it.next("joined") }

        /** [text] from [h], received at [at]. */
        fun say(h: MemoryHandle, text: String, at: Long = clock.now()) =
            room.received(h, LiveRooms.command(LiveProtocol.parse(text)!!)!!, at)

        /** Sends `ping` and reads up to its `pong`: every message the room sent [h] before it. */
        fun sync(h: MemoryHandle): List<JsonNode> {
            say(h, """{"t":"ping"}""")
            val before = mutableListOf<JsonNode>()
            while (true) {
                val m = h.next()
                if (m["t"].asText() == "pong") return before
                before.add(m)
            }
        }

        /** Every read handed off the room's thread has come back and posted its result. */
        fun awaitReads() = awaitTrue("the reads came back") { readsDone.get() == readsAsked.get() }
    }

    /** A registry of the test's own on [FakeBackend], destroyed after the test. */
    private fun memoryRooms() =
        LiveRooms(properties.rules, backend, clock, saveRetryMs = listOf(100L, 100L, 100L), graceMs = 3_000).also { ownRooms += it }

    /** When a swim reaches its target, by the plan's Swim row. */
    private fun arrivalOf(swim: JsonNode): Long {
        val dx = swim["to"]["x"].asDouble() - swim["from"]["x"].asDouble()
        val dy = swim["to"]["y"].asDouble() - swim["from"]["y"].asDouble()
        return swim["at"].asLong() + ceil(sqrt(dx * dx + dy * dy) * 1000 / properties.rules.speed).toLong()
    }

    private val longHook = Question(Kind.CHOICE, "Two and two?", listOf("3", "4", "5", "6"), 1, emptyList(), LONG_CLOCK_MS)

    /**
     * The room's thread stalls; a wake falls due and is posted behind the stall; then B taps the right hook, received
     * before the deadline, queued behind that wake. The stall lifts once the server's clock reaches [liftAt] of B's
     * tap time and the deadline. Gives B's line of the reveal, B's tap time and the question's `opensAt`.
     */
    private fun tapBehindLateWake(liftAt: (tapAt: Long, deadline: Long) -> Long): Triple<JsonNode, Long, Long> {
        val raw = Raw().open(listOf(longHook), listOf("a", "b"))
        val (a, b, host) = Triple(raw["a"], raw["b"], raw.host)
        raw.say(host, """{"t":"start"}""")
        val question = b.next("question")
        val opensAt = question["opensAt"].asLong()
        val deadline = opensAt + LONG_CLOCK_MS
        awaitServerTime(opensAt)
        // A's fish swims from its slot to hook 2, about 1.5 s: the room arms a wake for its arrival.
        raw.say(a, """{"t":"tap","hook":2}""")
        val arrival = arrivalOf(host.next("swim") { it["player"].asText() == a.userId && it["at"].asLong() >= opensAt })
        // The room's thread stalls in its send of B's next swim to the watching host.
        val lift = host.stallNextSend()
        raw.say(b, """{"t":"tap","x":700,"y":600}""")
        assertThat(host.stalled.await(LiveClient.WAIT_MS, TimeUnit.MILLISECONDS)).isTrue()
        assertThat(clock.now()).describedAs("the stall began before the arrival").isLessThan(arrival)
        awaitTrue("the arrival's wake was posted behind the stall") { raw.timer.ranAt.any { it >= arrival } }
        val tapAt = clock.now()
        assertThat(tapAt).isLessThan(deadline - 1_000)
        raw.say(b, """{"t":"tap","hook":${question["options"].map { it.asText() }.indexOf("4")}}""", tapAt)
        awaitServerTime(liftAt(tapAt, deadline))
        lift.countDown()
        return Triple(line(b.next("reveal"), b.userId), tapAt, opensAt)
    }

    @Test
    fun `a tap received before the deadline counts although a wake queued before it was handled after the deadline`() {
        val (bLine, tapAt, opensAt) = tapBehindLateWake { _, deadline -> deadline + 100 }
        assertThat(bLine["outcome"].asText()).isEqualTo("right")
        assertThat(bLine["gained"].asInt()).isEqualTo(expectedPoints(tapAt - opensAt, LONG_CLOCK_MS))
    }

    @Test
    fun `a hook answer's points count from the tap's receive time although the room's thread was stalled`() {
        val (bLine, tapAt, opensAt) = tapBehindLateWake { tapAt, _ -> tapAt + 300 }
        assertThat(bLine["outcome"].asText()).isEqualTo("right")
        assertThat(bLine["gained"].asInt()).isEqualTo(expectedPoints(tapAt - opensAt, LONG_CLOCK_MS))
    }

    @Test
    fun `joined and pong carry the server's clock as they are sent, not the time of the event`() {
        val raw = Raw().open(listOf(hook1), listOf("a"))
        // The room's thread stalls in its send of a pong to the host.
        val lift = raw.host.stallNextSend()
        raw.say(raw.host, """{"t":"ping"}""")
        assertThat(raw.host.stalled.await(LiveClient.WAIT_MS, TimeUnit.MILLISECONDS)).isTrue()
        // A comes back on a new connection during the stall: the join's time is read now, and its name and look are
        // known, so the join is handled as soon as the stall lifts, 300 ms later.
        val connectAt = clock.now()
        val c = raw.connect(raw["a"].userId)
        awaitServerTime(connectAt + 300)
        val liftAt = clock.now()
        lift.countDown()
        val joined = c.next("joined")
        assertThat(joined["now"].asLong()).isBetween(liftAt, clock.now())

        val before = clock.now()
        raw.say(c, """{"t":"ping"}""")
        val pong = c.next("pong")
        assertThat(fields(pong)).containsExactly("t", "now")
        assertThat(pong["now"].asLong()).isBetween(before, clock.now())
    }

    // ---- Saves, one at a time ----

    @Test
    fun `while a save is held three more wait, then one write carries the latest, each is answered, none overlap`() {
        val raw = Raw().open(listOf(hook1), listOf("a"))
        val game = raw.game
        awaitTrue("a's join written") { game.written.size == 1 }
        roomLogger.level = Level.DEBUG
        val release = CountDownLatch(1).also { game.holdSaves = it }
        val joined = mutableListOf<MemoryHandle>()
        try {
            joined += raw.join(person("b"))
            awaitTrue("b's join save held") { game.attempts.size == 2 }
            joined += listOf("c", "d", "e").map { raw.join(person(it)) }
            awaitTrue("every join reached the host") { raw.host.seen.any { it["t"].asText() == "roster" && it["players"].size() == 5 } }
            assertThat(game.attempts).hasSize(2)
        } finally {
            game.holdSaves = null
            release.countDown()
        }
        awaitTrue("the held save and one more written") { game.written.size == 3 }
        // A save asked afterwards is written after both answers: nothing else was written in between.
        raw.say(raw["a"], """{"t":"look","id":"koi"}""")
        awaitTrue("the look written") { game.written.size == 4 }
        assertThat(game.attempts).containsExactly(SaveKind.JOIN, SaveKind.JOIN, SaveKind.JOIN, SaveKind.LOOK)
        assertThat(game.maxInFlight.get()).isEqualTo(1)

        val held = game.written[1]
        val folded = game.written[2]
        assertThat(folded.id).isEqualTo(held.id + 3)
        assertThat(held.saved.players.map { it.id }).containsExactly(raw["a"].userId, joined[0].userId)
        assertThat(folded.saved.players.map { it.id }).containsExactlyElementsOf(listOf(raw["a"].userId) + joined.map { it.userId })
        assertThat(game.written.map { it.id }.zipWithNext().all { (x, y) -> x < y }).describedAs("in the engine's order").isTrue()
        // The look is written on the save thread before the room's thread logs its answer: wait for the log line itself.
        // The appender is appended to on the room's thread under its own lock, so it is read as a copy under that lock.
        fun answered() = synchronized(roomLog) { roomLog.list.toList() }.map { it.formattedMessage }
            .mapNotNull { Regex("save (\\d+) \\((\\w+)\\) of game ${game.id} answered OK").find(it)?.groupValues?.get(1)?.toLong() }
            .filter { it >= held.id }
        awaitTrue("every answer logged") { answered().size >= 5 }
        assertThat(answered()).containsExactly(held.id, held.id + 1, held.id + 2, held.id + 3, game.written[3].id)
    }

    @Test
    fun `a START save is never folded with another and carries the copy of its own read`() {
        val raw = Raw().open(listOf(hook1), listOf("a"))
        val game = raw.game
        awaitTrue("a's join written") { game.written.size == 1 }
        val release = CountDownLatch(1).also { game.holdSaves = it }
        try {
            raw.join(person("b"))
            awaitTrue("b's join save held") { game.attempts.size == 2 }
            raw.join(person("c"))
            raw.say(raw.host, """{"t":"start"}""")
            awaitTrue("the questions read") { game.startReads.size == 1 }
            raw.awaitReads()
            raw.sync(raw.host)   // the START save is asked, behind c's join
        } finally {
            game.holdSaves = null
            release.countDown()
        }
        raw["a"].next("question")
        assertThat(game.written.map { it.kind }).containsExactly(SaveKind.JOIN, SaveKind.JOIN, SaveKind.JOIN, SaveKind.START)
        assertThat(game.startCopies.single()).isSameAs(game.startReads.single().copy)
        assertThat(game.maxInFlight.get()).isEqualTo(1)
    }

    // ---- What the room limits ----

    @Test
    fun `30 looks in a second give at most two rosters and two saves, the last look taken shown, and the host's mode too`() {
        val raw = Raw().open(listOf(hook1), listOf("a"))
        val (a, host) = raw["a"] to raw.host
        awaitTrue("a's join written") { raw.game.written.size == 1 }
        val looks = properties.rules.looks.drop(1)   // a wears the first now
        val t0 = clock.now()
        repeat(30) { raw.say(a, """{"t":"look","id":"${looks[it % looks.size]}"}""", t0 + it) }
        val rosters = raw.sync(host).filter { it["t"].asText() == "roster" }
        assertThat(rosters).hasSize(2)
        assertThat(rosters.last()["players"].single()["look"].asText()).isEqualTo(looks[1])
        awaitTrue("the last look taken saved") { raw.game.saved.players.single().look == looks[1] }
        assertThat(raw.game.attempts.count { it == SaveKind.LOOK }).isBetween(1, 2)
        assertThat(raw.sync(a).filter { it["t"].asText() == "refused" }).isEmpty()
        assertThat(a.closed.isDone).isFalse()

        // A second later a look is taken again.
        awaitServerTime(t0 + 29 + 1_000)
        raw.say(a, """{"t":"look","id":"${looks[2]}"}""")
        assertThat(raw.sync(host).last { it["t"].asText() == "roster" }["players"].single()["look"].asText()).isEqualTo(looks[2])

        val t1 = clock.now()
        repeat(30) { raw.say(host, """{"t":"mode","plays":${it % 2 == 0}}""", t1 + it) }
        assertThat(raw.sync(host).filter { it["t"].asText() == "roster" }).hasSize(2)
    }

    @Test
    fun `a Start the engine refuses anyway reads no questions`() {
        val raw = Raw().open(listOf(hook1), listOf("a"))
        val (a, host, game) = Triple(raw["a"], raw.host, raw.game)
        awaitTrue("a's join written") { game.written.size == 1 }
        raw.say(a, """{"t":"start"}""")
        assertThat(a.next("refused")["reason"].asText()).isEqualTo("Only the host can do that.")
        assertThat(game.startReads).isEmpty()

        val release = CountDownLatch(1).also { game.holdSaves = it }
        try {
            raw.say(host, """{"t":"start"}""")
            awaitTrue("the START save held") { game.attempts.contains(SaveKind.START) }
            raw.say(host, """{"t":"start"}""")
            assertThat(host.next("refused")["reason"].asText()).isEqualTo("The game is starting.")
        } finally {
            game.holdSaves = null
            release.countDown()
        }
        a.next("question")
        raw.say(host, """{"t":"start"}""")
        assertThat(host.next("refused")["reason"].asText()).isEqualTo("The game has already started.")
        assertThat(game.startReads).hasSize(1)
    }

    // ---- Loading ----

    @Test
    fun `32 messages wait while the room loads and are taken after the join, one more closes with 4008`() {
        val raw = Raw()
        val game = backend.open(raw.course, person("host"), listOf(hook1))
        val release = CountDownLatch(1).also { game.holdTakeOver = it }
        val a = raw.connect(person("a"))
        val b = raw.connect(person("b"))
        try {
            awaitTrue("the load started") { game.takeOvers.get() == 1 }
            repeat(32) { raw.say(a, """{"t":"tap","x":${300 + it},"y":600}""") }
            repeat(33) { raw.say(b, """{"t":"tap","x":${300 + it},"y":600}""") }
            assertThat(b.closeCode()).isEqualTo(LiveProtocol.NOT_UNDERSTOOD)
            assertThat(b.closeReason).isEqualTo("Too many messages arrived before you joined.")
            assertThat(raw.sync(a)).isEmpty()
            assertThat(a.closed.isDone).isFalse()
        } finally {
            game.holdTakeOver = null
            release.countDown()
        }
        a.next("joined")
        // The first of A's taps, taken after the join, is A's swim.
        assertThat(a.next("swim") { it["player"].asText() == a.userId }["to"]["x"].asDouble()).isEqualTo(300.0)
        assertThat(a.closed.isDone).isFalse()
    }

    @Test
    fun `a load that fails closes with 1011 and the next arrival tries again`() {
        val rooms = memoryRooms()
        val course = course()
        val game = backend.open(course, person("host"), listOf(hook1))
        game.failTakeOverOnce = true
        val a = MemoryHandle(person("a"), course)
        rooms.signedIn(a)
        assertThat(a.closeCode()).isEqualTo(LiveProtocol.SERVER_ERROR)
        awaitTrue("the room left memory") { !rooms.hasRoom(course) }
        val b = MemoryHandle(person("b"), course)
        rooms.signedIn(b)
        b.next("joined")
        assertThat(game.takeOvers.get()).isEqualTo(2)
    }

    @Test
    fun `two arrivals at once for a room not in memory make one room and one takeover`() {
        val rooms = memoryRooms()
        repeat(20) {
            val course = course()
            val game = backend.open(course, person("host"), listOf(hook1))
            val pair = listOf(MemoryHandle(person("x"), course), MemoryHandle(person("y"), course))
            val barrier = CyclicBarrier(2)
            pair.map { h -> Thread { barrier.await(); rooms.signedIn(h) }.apply { start() } }.forEach { it.join(LiveClient.WAIT_MS) }
            pair.forEach { it.next("joined") }
            assertThat(game.takeOvers.get()).isEqualTo(1)
        }
    }

    // ---- The wire ----

    @Test
    fun `every message and every part of a snapshot has exactly its fields, of the plan's types`() {
        val raw = Raw(properties.rules.copy(revealMs = 1_500, breakMs = 1_500)).open(listOf(hook1, net2), listOf("a", "b"))
        val handles = mutableListOf(raw.host, raw["a"], raw["b"])
        fun rejoin(old: MemoryHandle) = raw.join(old.userId).also {
            handles += it
            raw.room.closed(old)
        }
        var (a, b, host) = Triple(raw["a"], raw["b"], raw.host)
        raw.say(a, """{"t":"tap","x":700,"y":600}""")
        b.next("swim")

        raw.say(host, """{"t":"start"}""")
        val q1 = a.next("question")
        raw.say(host, """{"t":"pause"}""")   // takes effect when the break ends
        awaitServerTime(q1["opensAt"].asLong())
        raw.say(a, """{"t":"tap","hook":1}""")
        a.next("swim") { it["player"].asText() == a.userId && it["at"].asLong() >= q1["opensAt"].asLong() }
        a = rejoin(a)                         // a hook question's snapshot, with A's own fish
        raw.say(b, """{"t":"tap","hook":0}""")
        b.next("reveal")
        b = rejoin(b)                         // the reveal's snapshot
        b.next("break")
        a = rejoin(a)                         // the break's snapshot
        b.next("paused")
        host = rejoin(host)                   // the pause's snapshot, its end in `until`
        raw.say(host, """{"t":"resume"}""")
        host.next("resumed")
        val q2 = a.next("question") { it["n"].asInt() == 2 }
        raw.say(a, """{"t":"look","id":"koi"}""")
        a.next("refused")
        awaitServerTime(q2["opensAt"].asLong())
        raw.say(a, """{"t":"answer","text":"blue"}""")
        a.next("locked")
        b.next("clock")
        b = rejoin(b)                         // a net question's snapshot, with its count and its clock
        listOf(a, b, host).forEach { raw.sync(it) }
        raw.say(b, """{"t":"answer","text":"red"}""")
        host.next("ended")
        listOf(a, b, host).forEach { assertThat(it.closeCode()).isEqualTo(LiveProtocol.REFUSED) }

        val wires = handles.map { h -> Wire().apply { h.seen.forEach { message(it) } } }
        val all = handles.flatMap { it.seen }
        assertThat(all.map { it["t"].asText() }.toSet()).isEqualTo(Wire.SERVER_MESSAGES)
        assertThat(all.filter { it["t"].asText() == "question" }.map { it["kind"].asText() }.toSet()).containsExactlyInAnyOrder("choice", "fill")
        assertThat(all.filter { it["t"].asText() == "locked" }.map { it.has("hook") }.toSet()).containsExactlyInAnyOrder(true, false)
        val rights = wires.flatMap { it.rights }
        assertThat(rights.any { it.isInt } && rights.any { it.isTextual }).describedAs("a reveal of each kind: $rights").isTrue()
        val snapshots = wires.flatMap { it.snapshots }
        assertThat(snapshots.map { it["phase"].asText() }.toSet()).contains("lobby", "question", "reveal", "break", "paused")
        for (part in listOf("question", "count", "clock", "reveal", "break", "until")) {
            assertThat(snapshots.any { !it[part].isNull }).describedAs("a snapshot with its $part").isTrue()
        }
        assertThat(snapshots.any { it["swims"].size() > 0 }).describedAs("a snapshot with a swim").isTrue()
    }

    private companion object {
        const val CLOCK_MS = 2_000L
        const val LONG_CLOCK_MS = 4_000L
    }
}

/** One field's check: the node and where it sits, for the message. */
private typealias Check = (JsonNode, String) -> Unit

/**
 * The plan's Live messages from the server, checked field for field and type for type, every nested part and
 * every part of a `snapshot` included. One per connection, fed its messages in the order they came: a `reveal`'s
 * `right` and `net`, and a `locked`, follow the kind of their question, which that connection saw first.
 */
private class Wire {
    private val kinds = HashMap<Int, String>()
    private var lastKind: String? = null

    /** Every `snapshot` checked, and every `reveal.right`. */
    val snapshots = mutableListOf<JsonNode>()
    val rights = mutableListOf<JsonNode>()

    fun message(m: JsonNode, w: String = m["t"]?.asText() ?: "a message") {
        when (val t = m["t"]?.asText()) {
            "joined" -> obj(
                m, w, tIs(t), "you" to str, "host" to str, "hostPlays" to bool, "now" to long, "sea" to sea,
                "looks" to arr(str), "snapshot" to ::snapshot
            )
            "roster" -> obj(m, w, tIs(t), "players" to arr(rosterRow))
            "question" -> question(m, w)
            "swim" -> obj(m, w, tIs(t), "player" to str, "from" to point, "to" to point, "at" to long)
            "locked" -> if (lastKind == "choice") obj(m, w, tIs(t), "hook" to hookIndex) else obj(m, w, tIs(t))
            "refused" -> obj(m, w, tIs(t), "reason" to str)
            "count" -> obj(m, w, tIs(t), "answered" to int, "of" to int)
            "clock" -> obj(m, w, tIs(t), "deadline" to long, "safe" to bool)
            "reveal" -> reveal(m, w)
            "break" -> obj(m, w, tIs(t), "until" to long, "rainbow" to nullOr(str), "slimed" to arr(str))
            "paused" -> obj(m, w, tIs(t), "until" to nullOr(long))
            "resumed" -> obj(m, w, tIs(t))
            "pong" -> obj(m, w, tIs(t), "now" to long)
            "ended" -> obj(m, w, tIs(t), "early" to bool, "ranking" to arr(rankRow))
            else -> fail("$w: no such message: $m")
        }
    }

    private fun question(m: JsonNode, w: String) {
        val kind = m["kind"]?.asText()
        val fields = mutableListOf<Pair<String, Check>>(
            tIs("question"), "n" to int, "of" to int, "kind" to oneOf("choice", "fill"), "text" to str
        )
        if (kind == "choice") fields += "options" to arr(str)   // a fill has none
        fields += listOf("clockMs" to long, "asker" to hookIndex, "opensAt" to long, "rainbow" to nullOr(str), "slimed" to arr(str))
        obj(m, w, *fields.toTypedArray())
        kinds[m["n"].asInt()] = kind!!
        lastKind = kind
    }

    private fun reveal(m: JsonNode, w: String) {
        val kind = kinds[m["n"]?.asInt()]
        assertThat(kind).describedAs("$w: its question came first: $m").isNotNull()
        val hook = kind == "choice"
        obj(
            m, w, tIs("reveal"), "n" to int,
            "right" to (if (hook) hookIndex else str),   // a JSON whole number, or a JSON string
            "net" to (if (hook) isNull else oneOf("torn", "pulled")),
            "fastest" to nullOr(str), "players" to arr(revealRow(hook)), "nextAt" to nullOr(long)
        )
        // In a hook round a line's hook is the bitten one: none exactly when there was no answer, the right one when right.
        if (hook) m["players"].forEachIndexed { i, p ->
            val outcome = p["outcome"].asText()
            assertThat(p["hook"].isNull).describedAs("$w.players[$i]: no hook exactly when no answer: $p").isEqualTo(outcome == "none")
            if (outcome != "none") {
                assertThat(p["hook"].asInt() == m["right"].asInt()).describedAs("$w.players[$i]: right exactly at the right hook: $p")
                    .isEqualTo(outcome == "right")
            }
        }
        rights.add(m["right"])
    }

    private fun snapshot(s: JsonNode, w: String) {
        obj(
            s, w, "phase" to oneOf("lobby", "lead-in", "question", "reveal", "break", "paused", "ended"),
            "question" to nullOr(named("question")), "swims" to arr(named("swim")), "answered" to bool,
            "count" to nullOr(named("count")), "clock" to nullOr(named("clock")), "reveal" to nullOr(named("reveal")),
            "break" to nullOr(named("break")), "until" to nullOr(long), "players" to arr(standingRow)
        )
        snapshots.add(s)
    }

    /** A part that is the message [t] as it was sent, its `t` included. */
    private fun named(t: String): Check = { n, w ->
        assertThat(n["t"]?.asText()).describedAs("$w is a '$t': $n").isEqualTo(t)
        message(n, w)
    }

    private fun obj(n: JsonNode, w: String, vararg fields: Pair<String, Check>) {
        assertThat(n.isObject).describedAs("$w is an object: $n").isTrue()
        assertThat(n.fieldNames().asSequence().toSet()).describedAs("$w's fields: $n").isEqualTo(fields.map { it.first }.toSet())
        for ((f, check) in fields) check(n[f], "$w.$f")
    }

    private fun tIs(t: String?): Pair<String, Check> = "t" to { n, w -> assertThat(n.asText()).describedAs(w).isEqualTo(t) }

    private val str: Check = { n, w -> assertThat(n.isTextual).describedAs("$w is a string: $n").isTrue() }
    private val bool: Check = { n, w -> assertThat(n.isBoolean).describedAs("$w is a boolean: $n").isTrue() }
    private val int: Check = { n, w -> assertThat(n.isIntegralNumber && n.canConvertToInt()).describedAs("$w is a whole number: $n").isTrue() }
    private val long: Check = { n, w -> assertThat(n.isIntegralNumber).describedAs("$w is a whole number: $n").isTrue() }
    private val num: Check = { n, w -> assertThat(n.isNumber).describedAs("$w is a number: $n").isTrue() }
    private val isNull: Check = { n, w -> assertThat(n.isNull).describedAs("$w is null: $n").isTrue() }
    private val hookIndex: Check = { n, w ->
        int(n, w)
        assertThat(n.asInt()).describedAs(w).isBetween(0, 3)
    }

    private fun nullOr(c: Check): Check = { n, w -> if (!n.isNull) c(n, w) }

    private fun arr(c: Check): Check = { n, w ->
        assertThat(n.isArray).describedAs("$w is an array: $n").isTrue()
        n.forEachIndexed { i, e -> c(e, "$w[$i]") }
    }

    private fun oneOf(vararg values: String): Check = { n, w ->
        assertThat(n.isTextual && n.asText() in values).describedAs("$w is one of ${values.toList()}: $n").isTrue()
    }

    private val point: Check = { n, w -> obj(n, w, "x" to num, "y" to num) }
    private val sea: Check = { n, w -> obj(n, w, "width" to int, "height" to int, "speed" to num, "hooks" to arr(point)) }
    private val rosterRow: Check = { n, w -> obj(n, w, "id" to str, "name" to str, "look" to str, "slot" to int, "connected" to bool) }
    /** A line of a reveal: `hook` a hook index or null in a hook round, always null in a net round. */
    private fun revealRow(hookRound: Boolean): Check = { n, w ->
        obj(
            n, w, "id" to str, "outcome" to oneOf("right", "wrong", "none"), "hook" to (if (hookRound) nullOr(hookIndex) else isNull),
            "gained" to int, "points" to int, "streak" to int, "place" to int
        )
    }
    private val rankRow: Check = { n, w -> obj(n, w, "id" to str, "name" to str, "look" to str, "points" to int, "place" to int) }
    private val standingRow: Check = { n, w -> obj(n, w, "id" to str, "points" to int, "streak" to int, "place" to int) }

    companion object {
        val SERVER_MESSAGES = setOf(
            "joined", "roster", "question", "swim", "locked", "refused", "count", "clock", "reveal", "break", "paused", "resumed",
            "ended", "pong"
        )
    }
}

