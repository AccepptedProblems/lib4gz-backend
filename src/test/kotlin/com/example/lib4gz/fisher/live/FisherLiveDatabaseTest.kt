package com.example.lib4gz.fisher.live

import com.example.lib4gz.MigrationCheckGuard
import com.example.lib4gz.fisher.live.LiveClient.Companion.awaitTrue
import com.example.lib4gz.fisher.model.payload.FisherOpenRoomRequest
import com.example.lib4gz.fisher.model.payload.FisherQuestionDraft
import com.example.lib4gz.fisher.model.payload.FisherQuizTitleRequest
import com.example.lib4gz.fisher.service.FisherGameService
import com.example.lib4gz.fisher.service.FisherProperties
import com.example.lib4gz.fisher.service.FisherQuizService
import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.test.web.server.LocalServerPort
import org.springframework.context.annotation.Import
import org.springframework.jdbc.core.JdbcTemplate
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import javax.sql.DataSource

private const val DB_TEST_KEY = "BwgJCgsMDQ4PEBESExQVFhcYGRobHB0eHyAhIiMkJSYnKCkqKywtLi8wMTIzNDU2"

/**
 * The live server over real sockets with the real store against Postgres. Runs only inside the migration check,
 * and only when the resolved datasource is on localhost: it writes rows. The live server answers no REST call, so
 * the REST ranking is read through [FisherGameService.ranking], the call its controller makes. Lead-in, reveal,
 * break and start countdown last 300 ms, the wait after a restart 500 ms.
 */
@EnabledIfEnvironmentVariable(named = "MIGRATION_CHECK", matches = "true")
@Import(MigrationCheckGuard::class)
@SpringBootTest(
    webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
    properties = [
        "spring.flyway.enabled=\${MIGRATION_CHECK:false}",
        "spring.jpa.hibernate.ddl-auto=\${MIGRATION_SCHEMA_CHECK:none}",
        "spring.jpa.properties.hibernate.boot.allow_jdbc_metadata_access=false",
        "application.security.jwt.secret-key=$DB_TEST_KEY",
        "application.fisher.live.enabled=true",
        "application.fisher.live.url=ws://localhost:8081",
        "application.fisher.lead-in-ms=300",
        "application.fisher.reveal-ms=300",
        "application.fisher.break-ms=300",
        "application.fisher.start-ms=300",
        "application.fisher.restart-wait-ms=500",
    ]
)
class FisherLiveDatabaseTest {

    @LocalServerPort var port: Int = 0
    @Autowired lateinit var jdbc: JdbcTemplate
    @Autowired lateinit var dataSource: DataSource
    @Autowired lateinit var quizzes: FisherQuizService
    @Autowired lateinit var games: FisherGameService
    @Autowired lateinit var backend: LiveBackend
    @Autowired lateinit var clock: LiveClock
    @Autowired lateinit var properties: FisherProperties

    private val clients = mutableListOf<LiveClient>()
    private var second: LiveRooms? = null
    private val now = System.currentTimeMillis()
    private val tag = UUID.randomUUID().toString().take(8)
    private val owner = "usr_o$tag"
    private val course = "crs_l$tag"
    private val students = listOf("An", "Binh", "Chi").map { "usr_${it.lowercase()}$tag" to it }

    @BeforeEach
    fun setUp() {
        assumeTrue(MigrationCheckGuard.isLocal(MigrationCheckGuard.urlOf(dataSource)))
        // The room cap counts over all courses: start with no unfinished game.
        jdbc.update(
            "UPDATE fisher_games SET state = 'CLOSED', finished_at = ?, server_counter = server_counter + 1 WHERE state IN ('LOBBY', 'RUNNING')",
            System.currentTimeMillis()
        )
        user(owner, "Teacher")
        jdbc.update(
            "INSERT INTO courses (id, code, title, visibility, created_by, created_at, updated_at) VALUES (?, ?, 'C', 'PRIVATE', ?, ?, ?)",
            course, course.takeLast(10), owner, now, now
        )
        for ((id, name) in students) {
            user(id, name)
            jdbc.update(
                "INSERT INTO enrollments (id, course_id, user_id, role, status, joined_at, created_at, updated_at) VALUES (?, ?, ?, 'LEARNER', 'ACTIVE', ?, ?, ?)",
                "enr_$id", course, id, now, now, now
            )
        }
    }

    @AfterEach
    fun tearDown() {
        clients.forEach { it.ws.abort() }
        second?.destroy()
    }

    private fun user(id: String, name: String) = jdbc.update(
        "INSERT INTO users (id, username, name, email_verified, status, created_at, updated_at) VALUES (?, ?, ?, true, 'ACTIVE', ?, ?)",
        id, "u_$id", name, now, now
    )

    /** A quiz of three: a choice whose key is "4", a fill that takes "blue", a choice whose key is "z". */
    private fun quiz(): String {
        val id = quizzes.createQuiz(course, owner, FisherQuizTitleRequest("Live")).block()!!.id
        quizzes.addQuestion(course, id, owner, FisherQuestionDraft("choice", "Two and two?", listOf("3", "4", "5", "6"), 1, null, 5)).block()
        quizzes.addQuestion(course, id, owner, FisherQuestionDraft("fill", "The sky is ___", null, null, listOf("blue"), 5)).block()
        quizzes.addQuestion(course, id, owner, FisherQuestionDraft("choice", "Last letter?", listOf("w", "x", "y", "z"), 3, null, 5)).block()
        return id
    }

    private fun connect(user: String): LiveClient =
        LiveClient.connect(port, course, user, DB_TEST_KEY).also { clients += it; it.next("joined") }

    private fun hookOf(question: JsonNode, option: String) = question["options"].map { it.asText() }.indexOf(option)

    private fun counter(gameId: String) = jdbc.queryForObject("SELECT server_counter FROM fisher_games WHERE id = ?", Int::class.java, gameId)!!

    @Test
    fun `a game of 3 over real sockets ends with the ranking in the tables, read back by the ranking call`() {
        val room = games.openRoom(course, owner, FisherOpenRoomRequest(quiz())).block()!!
        val host = connect(owner)
        val players = students.map { connect(it.first) }
        players.forEach { it.sync() }
        host.send("""{"t":"start"}""")

        val q1 = players.map { it.next("question") }.first()
        awaitTrue("question 1's clock") { clock.now() >= q1["opensAt"].asLong() }
        players.forEach { it.send("""{"t":"tap","hook":${hookOf(q1, "4")}}""") }
        players.forEach { it.next("reveal") }

        val q2 = players.map { it.next("question") }.first()
        awaitTrue("question 2's clock") { clock.now() >= q2["opensAt"].asLong() }
        players.zip(listOf("blue", " Blue", "red")).forEach { (p, text) ->
            p.send("""{"t":"answer","text":"$text"}""")
            p.next("locked")
        }
        assertThat(players[0].next("reveal")["net"].asText()).isEqualTo("torn")

        val q3 = players.map { it.next("question") }.first()
        awaitTrue("question 3's clock") { clock.now() >= q3["opensAt"].asLong() }
        players.forEach { it.send("""{"t":"tap","hook":${hookOf(q3, "z")}}""") }
        val ended = host.next("ended")
        assertThat(ended["early"].asBoolean()).isFalse()
        (players + host).forEach { assertThat(it.closeCode()).isEqualTo(LiveProtocol.REFUSED) }

        val ranking = games.ranking(course, room.id, owner).block()!!
        assertThat(ranking.endedEarly).isFalse()
        assertThat(ranking.ranking.map { listOf(it.id, it.name, it.points, it.place) })
            .isEqualTo(ended["ranking"].map { listOf(it["id"].asText(), it["name"].asText(), it["points"].asInt(), it["place"].asInt()) })
        assertThat(ranking.ranking.map { it.name }.toSet()).isEqualTo(setOf("An", "Binh", "Chi"))
        val rows = jdbc.queryForList("SELECT user_id, points, place FROM fisher_game_players WHERE game_id = ? ORDER BY place", room.id)
        assertThat(rows.map { it["points"] as Int }).isEqualTo(ranking.ranking.map { it.points })
        assertThat(jdbc.queryForObject("SELECT state FROM fisher_games WHERE id = ?", String::class.java, room.id)).isEqualTo("FINISHED")
        assertThat(jdbc.queryForObject("SELECT questions_done FROM fisher_games WHERE id = ?", Int::class.java, room.id)).isEqualTo(3)
    }

    @Test
    fun `after a restart a new registry takes the game over, waits, and goes on from the saved scores`() {
        val room = games.openRoom(course, owner, FisherOpenRoomRequest(quiz())).block()!!
        val host = connect(owner)
        val players = students.map { connect(it.first) }
        players.forEach { it.sync() }
        host.send("""{"t":"start"}""")
        val q1 = players.map { it.next("question") }.first()
        // Pause during question 1: it takes effect after the reveal, with question 1 saved.
        host.send("""{"t":"pause"}""")
        awaitTrue("question 1's clock") { clock.now() >= q1["opensAt"].asLong() }
        players.forEach { it.send("""{"t":"tap","hook":${hookOf(q1, "4")}}""") }
        val r1 = players[0].next("reveal")
        host.next("paused")
        awaitTrue("the pause saved") {
            jdbc.queryForObject("SELECT questions_done FROM fisher_games WHERE id = ?", Int::class.java, room.id) == 1
        }
        val before = counter(room.id)
        val saved = jdbc.queryForList("SELECT user_id, points, streak FROM fisher_game_players WHERE game_id = ? ORDER BY slot", room.id)

        // The restart: a new registry over the same database, its people back on in-process connections.
        val rooms = LiveRooms(properties.rules, backend, clock).also { second = it }
        val back = students.map { Handle(it.first, course) }
        back.forEach { rooms.signedIn(it) }
        val joined = back.map { it.next("joined") }
        assertThat(counter(room.id)).isEqualTo(before + 1)
        assertThat(joined[0]["snapshot"]["phase"].asText()).isEqualTo("paused")
        assertThat(joined[0]["snapshot"]["players"].associate { it["id"].asText() to it["points"].asInt() })
            .isEqualTo(saved.associate { it["user_id"] to it["points"] })
        assertThat(back[0].next("paused")["until"].asLong()).isGreaterThan(0)
        back.forEach { it.next("resumed") }
        val q2 = back.map { it.next("question") }.first()
        assertThat(q2["n"].asInt()).isEqualTo(2)

        // The old server's next save names the old counter: refused, and its connections close with 4003.
        host.send("""{"t":"resume"}""")
        (players + host).forEach { assertThat(it.closeCode()).isEqualTo(LiveProtocol.ROOM_CLOSED) }
        // A takeover closes nothing: the row is not marked, and the reason is not the host's sentence.
        (players + host).forEach { assertThat(it.closeReason).isEqualTo("The room closed.") }

        awaitTrue("question 2's clock") { clock.now() >= q2["opensAt"].asLong() }
        back.zip(listOf("blue", "blue", "red")).forEach { (h, text) -> h.say("""{"t":"answer","text":"$text"}""", rooms) }
        val r2 = back[0].next("reveal")
        // Question 2's points start from question 1's, as saved.
        for (line in r2["players"]) {
            val q1Points = r1["players"].single { it["id"] == line["id"] }["points"].asInt()
            assertThat(line["points"].asInt()).isEqualTo(q1Points + line["gained"].asInt())
        }
        val q3 = back.map { it.next("question") }.first()
        awaitTrue("question 3's clock") { clock.now() >= q3["opensAt"].asLong() }
        back.forEach { it.say("""{"t":"tap","hook":${hookOf(q3, "z")}}""", rooms) }
        val ended = back[0].next("ended")
        back.forEach { assertThat(it.closed.get(LiveClient.WAIT_MS, TimeUnit.MILLISECONDS)).isEqualTo(LiveProtocol.REFUSED) }

        val ranking = games.ranking(course, room.id, owner).block()!!
        assertThat(ranking.ranking.map { it.id to it.points })
            .isEqualTo(ended["ranking"].map { it["id"].asText() to it["points"].asInt() })
        assertThat(counter(room.id)).isEqualTo(before + 1)
    }

    /** A connection inside this process, for the second registry. */
    private class Handle(override val userId: String, override val courseId: String) : LiveHandle {
        val inbox = LinkedBlockingQueue<JsonNode>()
        val closed = CompletableFuture<Int>()

        override fun send(text: String): Boolean {
            if (closed.isDone) return false
            inbox.add(json.readTree(text))
            return true
        }

        override fun close(code: Int, reason: String) {
            closed.complete(code)
        }

        override fun closeWhenSent(code: Int, reason: String) = close(code, reason)

        fun say(text: String, rooms: LiveRooms) = rooms.received(this, LiveProtocol.parse(text)!!)

        fun next(t: String): JsonNode {
            val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(LiveClient.WAIT_MS)
            while (true) {
                val left = TimeUnit.NANOSECONDS.toMillis(deadline - System.nanoTime())
                val m = inbox.poll(maxOf(left, 0), TimeUnit.MILLISECONDS) ?: throw TimeoutException("$userId: no '$t'")
                if (m["t"].asText() == t) return m
            }
        }

        companion object {
            val json = ObjectMapper()
        }
    }
}
