package com.example.lib4gz.fisher.service

import com.example.lib4gz.MigrationCheckGuard
import com.example.lib4gz.auth.job.RefreshTokenCleanupJob
import com.example.lib4gz.auth.job.RegistrationCleanupJob
import com.example.lib4gz.board.job.BoardAttachmentSweepJob
import com.example.lib4gz.common.exception.BadRequestException
import com.example.lib4gz.common.exception.ResourceNotFoundException
import com.example.lib4gz.common.notification.inbox.InboxCleanupJob
import com.example.lib4gz.courses.repo.CourseRepo
import com.example.lib4gz.courses.service.CourseService
import com.example.lib4gz.courses.service.EnrollmentService
import com.example.lib4gz.auth.repo.UserRepo
import com.example.lib4gz.exercise.job.AttachmentSweepJob
import com.example.lib4gz.fisher.engine.Game
import com.example.lib4gz.fisher.engine.GameState as EngineState
import com.example.lib4gz.fisher.engine.GameStep
import com.example.lib4gz.fisher.engine.Out
import com.example.lib4gz.fisher.engine.SaveKind
import com.example.lib4gz.fisher.engine.SaveResult
import com.example.lib4gz.fisher.engine.Target
import com.example.lib4gz.fisher.engine.askStart
import com.example.lib4gz.fisher.engine.gameAnswer
import com.example.lib4gz.fisher.engine.gameTap
import com.example.lib4gz.fisher.engine.join
import com.example.lib4gz.fisher.engine.rebuild
import com.example.lib4gz.fisher.engine.saveDone
import com.example.lib4gz.fisher.engine.setMode
import com.example.lib4gz.fisher.engine.wakeGame
import com.example.lib4gz.fisher.model.entity.FisherGameQuestion
import com.example.lib4gz.fisher.model.mapper.FisherMapper
import com.example.lib4gz.fisher.model.payload.FisherOpenRoomRequest
import com.example.lib4gz.fisher.model.payload.FisherRoomResponse
import com.example.lib4gz.fisher.model.payload.FisherCopyRequest
import com.example.lib4gz.fisher.model.payload.FisherQuestionDraft
import com.example.lib4gz.fisher.model.payload.FisherQuestionOrderRequest
import com.example.lib4gz.fisher.model.payload.FisherQuestionResponse
import com.example.lib4gz.fisher.model.payload.FisherQuizTitleRequest
import com.example.lib4gz.fisher.model.entity.FisherGameState
import com.example.lib4gz.fisher.repo.FisherGamePlayerRepo
import com.example.lib4gz.fisher.repo.FisherGameRepo
import com.example.lib4gz.fisher.repo.FisherQuestionRepo
import com.example.lib4gz.fisher.repo.FisherQuizRepo
import com.example.lib4gz.race.repo.RaceQuestionRepo
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.context.annotation.Import
import org.springframework.http.HttpStatus
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.test.context.bean.override.mockito.MockitoBean
import org.springframework.transaction.support.TransactionTemplate
import org.springframework.web.server.ResponseStatusException
import java.util.Random
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutionException
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import javax.sql.DataSource

/**
 * The quiz SQL and the quiz row lock against a real Postgres. Runs only inside the migration check,
 * and only when the resolved datasource is on localhost: it writes rows. See `Lib4gzApplicationTests`.
 */
@EnabledIfEnvironmentVariable(named = "MIGRATION_CHECK", matches = "true")
@Import(MigrationCheckGuard::class)
@SpringBootTest(
    properties = [
        "spring.flyway.enabled=\${MIGRATION_CHECK:false}",
        "spring.jpa.hibernate.ddl-auto=\${MIGRATION_SCHEMA_CHECK:none}",
        "spring.jpa.properties.hibernate.boot.allow_jdbc_metadata_access=false",
        "application.fisher.live.url=ws://localhost:8081",
    ]
)
class FisherDatabaseTest {

    @MockitoBean
    private lateinit var registrationCleanupJob: RegistrationCleanupJob

    @MockitoBean
    private lateinit var attachmentSweepJob: AttachmentSweepJob

    @MockitoBean
    private lateinit var boardAttachmentSweepJob: BoardAttachmentSweepJob

    @MockitoBean
    private lateinit var refreshTokenCleanupJob: RefreshTokenCleanupJob

    @MockitoBean
    private lateinit var inboxCleanupJob: InboxCleanupJob

    @Autowired private lateinit var fisherQuizService: FisherQuizService
    @Autowired private lateinit var courseService: CourseService
    @Autowired private lateinit var jdbc: JdbcTemplate
    @Autowired private lateinit var dataSource: DataSource

    // For the service built by hand in the race test.
    @Autowired private lateinit var fisherQuizRepo: FisherQuizRepo
    @Autowired private lateinit var fisherQuestionRepo: FisherQuestionRepo
    @Autowired private lateinit var fisherGameRepo: FisherGameRepo
    @Autowired private lateinit var fisherGameEnding: FisherGameEnding
    @Autowired private lateinit var raceQuestionRepo: RaceQuestionRepo
    @Autowired private lateinit var courseRepo: CourseRepo
    @Autowired private lateinit var enrollmentService: EnrollmentService
    @Autowired private lateinit var transactionTemplate: TransactionTemplate

    @Autowired private lateinit var fisherGameService: FisherGameService
    @Autowired private lateinit var fisherGameStore: FisherGameStore
    @Autowired private lateinit var fisherGamePlayerRepo: FisherGamePlayerRepo
    @Autowired private lateinit var fisherProperties: FisherProperties
    @Autowired private lateinit var userRepo: UserRepo

    @BeforeEach
    fun onlyOnThisMachine() {
        assumeTrue(MigrationCheckGuard.isLocal(MigrationCheckGuard.urlOf(dataSource)))
        // The room cap counts over all courses: every test starts with no unfinished game in this
        // throwaway database, whatever an earlier test or run left.
        jdbc.update(
            "UPDATE fisher_games SET state = 'CLOSED', finished_at = ?, server_counter = server_counter + 1 WHERE state IN ('LOBBY', 'RUNNING')",
            System.currentTimeMillis()
        )
    }

    /**
     * An owner (the creator, so a teacher), a course with one module and a bank of four questions: one
     * of four options, one of three, one of five (written straight to the table: the bank's own rule
     * takes four at most), one hidden. A second course of the same owner has a bank question.
     */
    private inner class Fixture {
        val tag = UUID.randomUUID().toString().take(8)
        val owner = "usr_o$tag"
        val course = "crs_$tag"
        val otherCourse = "crs_x$tag"
        val module = "mod_$tag"
        val otherModule = "mod_x$tag"
        val four = "rqn_4$tag"
        val three = "rqn_3$tag"
        val five = "rqn_5$tag"
        val hidden = "rqn_h$tag"
        val elsewhere = "rqn_e$tag"
        val now = System.currentTimeMillis()

        init {
            jdbc.update(
                "INSERT INTO users (id, username, name, email_verified, status, created_at, updated_at) VALUES (?, ?, ?, true, 'ACTIVE', ?, ?)",
                owner, owner, owner, now, now
            )
            for ((id, mod) in listOf(course to module, otherCourse to otherModule)) {
                jdbc.update(
                    "INSERT INTO courses (id, code, title, visibility, created_by, created_at, updated_at) VALUES (?, ?, 'C', 'PRIVATE', ?, ?, ?)",
                    id, id.takeLast(10), owner, now, now
                )
                jdbc.update("INSERT INTO modules (id, course_id, title, order_index, created_at, updated_at) VALUES (?, ?, 'M', 0, ?, ?)", mod, id, now, now)
            }
            bank(four, course, module, listOf("a", "b", "c", "d"), 2)
            bank(three, course, module, listOf("a", "b", "c"), 0)
            bank(five, course, module, listOf("a", "b", "c", "d", "e"), 0)
            bank(hidden, course, module, listOf("a", "b", "c", "d"), 0, deletedAt = now)
            bank(elsewhere, otherCourse, otherModule, listOf("a", "b", "c", "d"), 0)
        }

        fun bank(id: String, courseId: String, moduleId: String, options: List<String>, key: Int, deletedAt: Long? = null) {
            jdbc.update(
                "INSERT INTO race_questions (id, course_id, module_id, content, options, correct_index, order_index, created_at, updated_at, deleted_at) " +
                    "VALUES (?, ?, ?, ?, CAST(? AS jsonb), ?, 0, ?, ?, ?)",
                id, courseId, moduleId, "Bank $id", options.joinToString(",", "[", "]") { """{"text":"$it"}""" }, key, now, now, deletedAt
            )
        }

        fun quiz(title: String = "Quiz"): String =
            fisherQuizService.createQuiz(course, owner, FisherQuizTitleRequest(title)).block()!!.id

        fun add(quizId: String, text: String = "Q", service: FisherQuizService = fisherQuizService): FisherQuestionResponse =
            service.addQuestion(
                course, quizId, owner, FisherQuestionDraft("choice", text, listOf("a", "b", "c", "d"), 1, null, null)
            ).block()!!

        /** [count] stored questions of [quizId], placed 0 to count - 1. */
        fun seed(quizId: String, count: Int) {
            repeat(count) {
                jdbc.update(
                    "INSERT INTO fisher_questions (id, quiz_id, course_id, kind, content, options, correct_index, accepted, seconds, order_index, created_at, updated_at) " +
                        "VALUES (?, ?, ?, 'FILL', 'S', '[]'::jsonb, NULL, '[\"x\"]'::jsonb, 20, ?, ?, ?)",
                    "fqn_s$it$tag", quizId, course, it, now, now
                )
            }
        }

        fun game(quizId: String, state: String): String {
            val id = "fgm_${UUID.randomUUID().toString().take(8)}"
            jdbc.update(
                "INSERT INTO fisher_games (id, course_id, quiz_id, quiz_title, host_id, host_plays, state, questions_done, opened_at, " +
                    "last_activity_at, ended_early, server_counter) VALUES (?, ?, ?, 'Quiz', ?, false, ?, 0, ?, ?, false, 0)",
                id, course, quizId, owner, state, now, now
            )
            return id
        }

        /** The shown questions of [quizId] as `id -> order_index`, read straight from the table. */
        fun places(quizId: String): Map<String, Int> = jdbc.queryForList(
            "SELECT id, order_index FROM fisher_questions WHERE quiz_id = ? AND deleted_at IS NULL", quizId
        ).associate { it["id"] as String to (it["order_index"] as Number).toInt() }

        fun deletedAt(table: String, id: String): Long? = jdbc.queryForObject(
            "SELECT deleted_at FROM $table WHERE id = ?", Long::class.javaObjectType, id
        )
    }

    @Test
    fun `the page query counts each quiz's shown questions`() {
        val f = Fixture()
        val busy = f.quiz("Busy")
        val empty = f.quiz("Empty")
        f.add(busy); f.add(busy)
        val gone = f.add(busy)
        fisherQuizService.deleteQuestion(f.course, busy, gone.id, f.owner).block()

        val list = fisherQuizService.pageQuizzes(f.course, f.owner, null, null).block()!!.items
        assertEquals(mapOf(busy to 2, empty to 0), list.associate { it.id to it.questionCount })
        // The question writes touched the busy quiz after the empty one was made.
        assertEquals(listOf(busy, empty), list.map { it.id })
    }

    private fun fisherGameRow(f: Fixture, id: String, courseId: String, quizId: String, state: String, finishedAt: Long?) {
        jdbc.update(
            "INSERT INTO fisher_games (id, course_id, quiz_id, quiz_title, host_id, host_plays, state, questions_done, opened_at, " +
                "last_activity_at, finished_at, ended_early, server_counter) VALUES (?, ?, ?, 'Quiz', ?, false, ?, 0, ?, ?, ?, false, 0)",
            id, courseId, quizId, f.owner, state, f.now, f.now, finishedAt
        )
    }

    private fun quizRow(f: Fixture, id: String, courseId: String, updatedAt: Long, deletedAt: Long? = null) {
        jdbc.update(
            "INSERT INTO fisher_quizzes (id, course_id, author_id, title, created_at, updated_at, deleted_at) VALUES (?, ?, ?, 'Q', ?, ?, ?)",
            id, courseId, f.owner, f.now, updatedAt, deletedAt
        )
    }

    @Test
    fun `the finished games page by page at size 6 and 4 give exactly the course's finished games, in order, no repeat, no skip`() {
        val f = Fixture()
        val quiz = f.quiz()
        val otherQuiz = fisherQuizService.createQuiz(f.otherCourse, f.owner, FisherQuizTitleRequest("Other")).block()!!.id
        // 15 finished games over 5 finish times, three of them sharing each; the ids never sort like the times.
        val expected = (0 until 15).map { i -> "fgm_${f.tag}_${"%02d".format((i * 7) % 15)}" to 1_000L + (i % 5) * 10 }
        expected.forEach { (id, at) -> fisherGameRow(f, id, f.course, quiz, "FINISHED", at) }
        // Never to appear: other states of the course, finished games of another course.
        fisherGameRow(f, "fgm_${f.tag}_x1", f.course, quiz, "CLOSED", 1_020)
        fisherGameRow(f, "fgm_${f.tag}_x2", f.course, quiz, "CLOSED", 1_020)
        fisherGameRow(f, "fgm_${f.tag}_x3", f.course, quiz, "LOBBY", null)
        for (i in 0 until 3) fisherGameRow(f, "fgm_${f.tag}_y$i", f.otherCourse, otherQuiz, "FINISHED", 1_020)
        val order = expected.sortedWith(compareByDescending<Pair<String, Long>> { it.second }.thenByDescending { it.first }).map { it.first }

        for (size in listOf(6, 4)) {
            var cursor: String? = null
            val seen = mutableListOf<String>()
            do {
                val page = fisherGameService.pageFinished(f.course, f.owner, size.toString(), cursor).block()!!
                assertTrue(page.items.size <= size)
                seen += page.items.map { g -> g.id }
                cursor = page.nextCursor
                if (cursor != null) assertEquals(size, page.items.size)
            } while (cursor != null && seen.size < 100)
            assertEquals(order, seen, "size $size")
        }
        // The pages held every finished game the table holds for the course, no other.
        val stored = jdbc.queryForList(
            "SELECT id FROM fisher_games WHERE course_id = ? AND state = 'FINISHED' AND finished_at IS NOT NULL", String::class.java, f.course
        )
        assertEquals(order.toSet(), stored.toSet())
    }

    @Test
    fun `a finished game with no finish time never appears in the pages and never cuts the walk short`() {
        val f = Fixture()
        val quiz = f.quiz()
        // Sorted DESC, a null time would come first: at size 1 it would be the whole first page.
        fisherGameRow(f, "fgm_${f.tag}_null", f.course, quiz, "FINISHED", null)
        val order = (0 until 5).map { i -> "fgm_${f.tag}_$i" to 2_000L - i * 10 }
        order.forEach { (id, at) -> fisherGameRow(f, id, f.course, quiz, "FINISHED", at) }

        for (size in listOf(1, 2, 20)) {
            var cursor: String? = null
            val seen = mutableListOf<String>()
            do {
                val page = fisherGameService.pageFinished(f.course, f.owner, size.toString(), cursor).block()!!
                seen += page.items.map { g -> g.id }
                cursor = page.nextCursor
            } while (cursor != null && seen.size < 100)
            assertEquals(order.map { it.first }, seen, "size $size")
        }
    }

    @Test
    fun `the quizzes page by page at size 6 and 4 give exactly the course's shown quizzes, in order, with each one's own count`() {
        val f = Fixture()
        val expected = (0 until 15).map { i -> "fqz_${f.tag}_${"%02d".format((i * 7) % 15)}" to 5_000L + (i % 5) * 10 }
        expected.forEach { (id, at) -> quizRow(f, id, f.course, at) }
        quizRow(f, "fqz_${f.tag}_gone", f.course, 5_020, deletedAt = f.now)
        for (i in 0 until 3) quizRow(f, "fqz_${f.tag}_y$i", f.otherCourse, 5_020)
        val busy = expected.first().first
        f.seed(busy, 3)
        val order = expected.sortedWith(compareByDescending<Pair<String, Long>> { it.second }.thenByDescending { it.first }).map { it.first }

        for (size in listOf(6, 4)) {
            var cursor: String? = null
            val seen = mutableListOf<Pair<String, Int>>()
            do {
                val page = fisherQuizService.pageQuizzes(f.course, f.owner, size.toString(), cursor).block()!!
                assertTrue(page.items.size <= size)
                seen += page.items.map { it.id to it.questionCount }
                cursor = page.nextCursor
                if (cursor != null) assertEquals(size, page.items.size)
            } while (cursor != null && seen.size < 100)
            assertEquals(order, seen.map { it.first }, "size $size")
            assertEquals(listOf(busy to 3), seen.filter { it.second != 0 }, "size $size")
        }
        // The pages held every shown quiz the table holds for the course, no other.
        val stored = jdbc.queryForList(
            "SELECT id FROM fisher_quizzes WHERE course_id = ? AND deleted_at IS NULL", String::class.java, f.course
        )
        assertEquals(order.toSet(), stored.toSet())
    }

    @Test
    fun `an add, a delete and an order keep the places 0 to n - 1 in the table`() {
        val f = Fixture()
        val quiz = f.quiz()
        val q = (0 until 4).map { f.add(quiz, "Q$it").id }
        assertEquals(q.withIndex().associate { it.value to it.index }, f.places(quiz))

        fisherQuizService.deleteQuestion(f.course, quiz, q[1], f.owner).block()
        assertEquals(mapOf(q[0] to 0, q[2] to 1, q[3] to 2), f.places(quiz))

        fisherQuizService.reorderQuestions(f.course, quiz, f.owner, FisherQuestionOrderRequest(listOf(q[3], q[0], q[2]))).block()
        assertEquals(mapOf(q[3] to 0, q[0] to 1, q[2] to 2), f.places(quiz))
    }

    @Test
    fun `a copy stores plain strings with no link to the bank, takes 3 options, and refuses 5 options, a hidden and another course's question`() {
        val f = Fixture()
        val quiz = f.quiz()
        val copies = fisherQuizService.copyFromBank(f.course, quiz, f.owner, FisherCopyRequest(listOf(f.four, f.three))).collectList().block()!!
        fun row(id: String) = jdbc.queryForMap("SELECT kind, options::text AS options, correct_index, accepted::text AS accepted, seconds FROM fisher_questions WHERE id = ?", id)
        val row = row(copies[0].id)
        assertEquals("CHOICE", row["kind"])
        assertEquals("""["a", "b", "c", "d"]""", row["options"])
        assertEquals(2, row["correct_index"])
        assertEquals("[]", row["accepted"])
        assertEquals(20, row["seconds"])
        assertEquals("""["a", "b", "c"]""", row(copies[1].id)["options"])
        assertEquals(0, row(copies[1].id)["correct_index"])

        assertThrows(BadRequestException::class.java) {
            fisherQuizService.copyFromBank(f.course, quiz, f.owner, FisherCopyRequest(listOf(f.four, f.five))).collectList().block()
        }
        assertThrows(ResourceNotFoundException::class.java) {
            fisherQuizService.copyFromBank(f.course, quiz, f.owner, FisherCopyRequest(listOf(f.four, f.hidden))).collectList().block()
        }
        assertThrows(ResourceNotFoundException::class.java) {
            fisherQuizService.copyFromBank(f.course, quiz, f.owner, FisherCopyRequest(listOf(f.elsewhere))).collectList().block()
        }
        // All or none: the refused copies left the two questions that were copied first.
        assertEquals(2, f.places(quiz).size)
    }

    @Test
    fun `a quiz delete hides its questions with the quiz's own timestamp`() {
        val f = Fixture()
        val quiz = f.quiz()
        val questions = listOf(f.add(quiz).id, f.add(quiz).id)
        fisherQuizService.deleteQuiz(f.course, quiz, f.owner).block()

        val stamp = f.deletedAt("fisher_quizzes", quiz)
        assertNotNull(stamp)
        assertEquals(listOf(stamp, stamp), questions.map { f.deletedAt("fisher_questions", it) })
        assertThrows(ResourceNotFoundException::class.java) { fisherQuizService.getQuiz(f.course, quiz, f.owner).block() }
    }

    @Test
    fun `a quiz with an unfinished game is refused, and a kept game row survives its quiz's delete`() {
        val f = Fixture()
        val quiz = f.quiz()
        f.add(quiz)
        for (state in listOf("LOBBY", "RUNNING")) {
            val game = f.game(quiz, state)
            val refusal = assertThrows(ResponseStatusException::class.java) { fisherQuizService.deleteQuiz(f.course, quiz, f.owner).block() }
            assertEquals(HttpStatus.CONFLICT, refusal.statusCode)
            assertNull(f.deletedAt("fisher_quizzes", quiz))
            jdbc.update("UPDATE fisher_games SET state = 'FINISHED', finished_at = ? WHERE id = ?", f.now, game)
        }
        val kept = f.game(quiz, "CLOSED")

        fisherQuizService.deleteQuiz(f.course, quiz, f.owner).block()

        assertNotNull(f.deletedAt("fisher_quizzes", quiz))
        val games = jdbc.queryForList("SELECT id, quiz_id, state FROM fisher_games WHERE quiz_id = ?", quiz)
        assertEquals(3, games.size)
        assertTrue(games.any { it["id"] == kept && it["state"] == "CLOSED" })
    }

    @Test
    fun `a course delete hides its quizzes, their questions and its bank, and no other course's`() {
        val f = Fixture()
        val quiz = f.quiz()
        val question = f.add(quiz).id
        val otherQuiz = fisherQuizService.createQuiz(f.otherCourse, f.owner, FisherQuizTitleRequest("Other")).block()!!.id

        courseService.deleteCourse(f.course, f.owner).block()

        val stamp = f.deletedAt("fisher_quizzes", quiz)
        assertNotNull(stamp)
        assertEquals(stamp, f.deletedAt("fisher_questions", question))
        assertEquals(stamp, f.deletedAt("race_questions", f.four))
        assertNull(f.deletedAt("fisher_quizzes", otherQuiz))
        assertNull(f.deletedAt("race_questions", f.elsewhere))
    }

    @Test
    fun `two adds at once for the last free place give exactly one new question`() {
        val f = Fixture()
        val quiz = f.quiz()
        f.seed(quiz, 49)
        // Each add waits after its count, so without the quiz's lock both would count 49 and both add.
        val slowCount = object : FisherQuestionRepo by fisherQuestionRepo {
            override fun countByQuizId(quizId: String): Long =
                fisherQuestionRepo.countByQuizId(quizId).also { Thread.sleep(500) }
        }
        val service = FisherQuizServiceImpl(
            fisherQuizRepo, slowCount, fisherGameEnding, raceQuestionRepo, courseRepo, enrollmentService, FisherMapper(), transactionTemplate
        )
        val start = CountDownLatch(1)
        val pool = Executors.newFixedThreadPool(2)

        val adds = (1..2).map { n ->
            pool.submit<FisherQuestionResponse> {
                start.await()
                f.add(quiz, "Race $n", service)
            }
        }
        start.countDown()
        val outcomes = adds.map {
            try {
                it.get(30, TimeUnit.SECONDS)
            } catch (e: ExecutionException) {
                e.cause
            }
        }
        pool.shutdown()

        assertEquals(1, outcomes.count { it is FisherQuestionResponse }, outcomes.toString())
        assertEquals(1, outcomes.count { it is BadRequestException }, outcomes.toString())
        val places = f.places(quiz)
        assertEquals(50, places.size)
        assertEquals((0 until 50).toList(), places.values.sorted())
    }

    // ---- games over REST, and the saves (step 6) ----

    private fun Fixture.person(name: String): String {
        val id = "usr_${UUID.randomUUID().toString().take(12)}"
        jdbc.update(
            "INSERT INTO users (id, username, name, email_verified, status, created_at, updated_at) VALUES (?, ?, ?, true, 'ACTIVE', ?, ?)",
            id, "u_$id", name, now, now
        )
        return id
    }

    /** A new course of the owner, with no content. */
    private fun Fixture.newCourse(): String {
        val id = "crs_${UUID.randomUUID().toString().take(12)}"
        jdbc.update(
            "INSERT INTO courses (id, code, title, visibility, created_by, created_at, updated_at) VALUES (?, ?, 'C', 'PRIVATE', ?, ?, ?)",
            id, id.takeLast(10), owner, now, now
        )
        return id
    }

    /** A lobby of [courseId] written straight to the table, opened at [openedAt]. */
    private fun Fixture.lobby(courseId: String, quizId: String, openedAt: Long = now): String {
        val id = "fgm_${UUID.randomUUID().toString().take(12)}"
        jdbc.update(
            "INSERT INTO fisher_games (id, course_id, quiz_id, quiz_title, host_id, host_plays, state, questions_done, opened_at, " +
                "last_activity_at, ended_early, server_counter) VALUES (?, ?, ?, 'Quiz', ?, false, 'LOBBY', 0, ?, ?, false, 0)",
            id, courseId, quizId, owner, openedAt, openedAt
        )
        return id
    }

    /** A quiz of [courseId] with one choice question, written through the quiz service. */
    private fun Fixture.readyQuiz(courseId: String = course): String {
        val quiz = fisherQuizService.createQuiz(courseId, owner, FisherQuizTitleRequest("Ready")).block()!!.id
        fisherQuizService.addQuestion(courseId, quiz, owner, FisherQuestionDraft("choice", "Q", listOf("a", "b", "c", "d"), 1, null, null)).block()
        return quiz
    }

    private fun Fixture.open(quizId: String, courseId: String = course, service: FisherGameService = fisherGameService): FisherRoomResponse =
        service.openRoom(courseId, owner, FisherOpenRoomRequest(quizId)).block()!!

    private fun state(gameId: String): Map<String, Any?> =
        jdbc.queryForMap("SELECT state, server_counter, finished_at, ended_early, questions_done, last_activity_at FROM fisher_games WHERE id = ?", gameId)

    private fun unfinished(): Int =
        jdbc.queryForObject("SELECT COUNT(*) FROM fisher_games WHERE state IN ('LOBBY', 'RUNNING')", Int::class.java)!!

    /** A game service whose count of open rooms waits half a second, holding whatever it holds. */
    private fun slowOpens(withOpensLock: Boolean = true): FisherGameService {
        val slow = object : FisherGameRepo by fisherGameRepo {
            override fun lockByStateIn(states: Collection<FisherGameState>): List<com.example.lib4gz.fisher.model.entity.FisherGame> =
                fisherGameRepo.lockByStateIn(states).also { Thread.sleep(500) }

            override fun lockOpens(key: Long): Long = if (withOpensLock) fisherGameRepo.lockOpens(key) else 1
        }
        return FisherGameServiceImpl(
            slow, fisherGamePlayerRepo, fisherQuizRepo, fisherQuestionRepo, fisherGameEnding, fisherProperties,
            courseRepo, userRepo, enrollmentService, transactionTemplate
        )
    }

    /** Runs [calls] at the same moment and gives each one's result or the exception it threw. */
    private fun <T> together(vararg calls: () -> T): List<Any?> {
        val start = CountDownLatch(1)
        val pool = Executors.newFixedThreadPool(calls.size)
        val futures = calls.map { call -> pool.submit<T> { start.await(); call() } }
        start.countDown()
        val outcomes = futures.map {
            try {
                it.get(30, TimeUnit.SECONDS)
            } catch (e: ExecutionException) {
                e.cause
            }
        }
        pool.shutdown()
        return outcomes
    }

    private fun isConflict(outcome: Any?) = outcome is ResponseStatusException && outcome.statusCode == HttpStatus.CONFLICT

    @Test
    fun `two opens for one course at the same time give exactly one room and one 409`() {
        val f = Fixture()
        val first = f.readyQuiz()
        val second = f.readyQuiz()
        val service = slowOpens()

        val outcomes = together({ f.open(first, service = service) }, { f.open(second, service = service) })

        assertEquals(1, outcomes.count { it is FisherRoomResponse }, outcomes.toString())
        assertEquals(1, outcomes.count(::isConflict), outcomes.toString())
        assertEquals(1, jdbc.queryForObject("SELECT COUNT(*) FROM fisher_games WHERE course_id = ? AND state IN ('LOBBY', 'RUNNING')", Int::class.java, f.course))
    }

    @Test
    fun `without the opens' lock two opens for one course still give one room, the unique index turning the second into a 409`() {
        val f = Fixture()
        val first = f.readyQuiz()
        val second = f.readyQuiz()
        val service = slowOpens(withOpensLock = false)

        val outcomes = together({ f.open(first, service = service) }, { f.open(second, service = service) })

        assertEquals(1, outcomes.count { it is FisherRoomResponse }, outcomes.toString())
        val refusal = outcomes.single(::isConflict) as ResponseStatusException
        assertEquals("This course already has an open room. Close it before opening another.", refusal.reason)
    }

    @Test
    fun `two opens in two courses when 29 rooms are open give exactly 30`() {
        val f = Fixture()
        val filler = f.readyQuiz()
        repeat(29) { f.lobby(f.newCourse(), filler) }
        assertEquals(29, unfinished())
        val one = f.newCourse()
        val two = f.newCourse()
        val quizOne = f.readyQuiz(one)
        val quizTwo = f.readyQuiz(two)
        val service = slowOpens()

        val outcomes = together({ f.open(quizOne, one, service) }, { f.open(quizTwo, two, service) })

        assertEquals(1, outcomes.count { it is FisherRoomResponse }, outcomes.toString())
        val refusal = outcomes.single(::isConflict) as ResponseStatusException
        assertTrue(refusal.reason!!.startsWith("30 rooms are open"), refusal.reason)
        assertEquals(30, unfinished())
    }

    @Test
    fun `an expired lobby no longer blocks a new room, and is closed with its counter raised`() {
        val f = Fixture()
        val quiz = f.readyQuiz()
        val opened = f.now - fisherProperties.lobbyExpiryMs - 60_000
        val stale = f.lobby(f.course, quiz, opened)

        val room = f.open(quiz)

        assertEquals("LOBBY", room.state)
        val old = state(stale)
        assertEquals("CLOSED", old["state"])
        assertEquals(1, old["server_counter"])
        assertEquals(opened + fisherProperties.lobbyExpiryMs, old["finished_at"])
    }

    @Test
    fun `an expired lobby no longer blocks its quiz's delete`() {
        val f = Fixture()
        val quiz = f.readyQuiz()
        val stale = f.lobby(f.course, quiz, f.now - fisherProperties.lobbyExpiryMs - 1)
        fisherQuizService.deleteQuiz(f.course, quiz, f.owner).block()
        assertNotNull(f.deletedAt("fisher_quizzes", quiz))
        assertEquals("CLOSED", state(stale)["state"])
    }

    @Test
    fun `a course delete ends the course's open room and raises its counter`() {
        val f = Fixture()
        val room = f.open(f.readyQuiz())
        courseService.deleteCourse(f.course, f.owner).block()
        val game = state(room.id)
        assertEquals("CLOSED", game["state"])
        assertEquals(1, game["server_counter"])
    }

    /**
     * A live server's side of one room, driven by hand: the engine's game, every save it asks for written
     * through [FisherGameStore] with this server's counter, and each answer handed back to the engine.
     */
    private inner class Live(val gameId: String, start: Long) {
        val rules = fisherProperties.rules
        var counter: Int
        var game: Game
        var wakeAt: Long? = null
        var startCopy: List<FisherGameQuestion>? = null
        val saves = mutableListOf<Pair<Out.Save, SaveResult>>()
        val answers = mutableListOf<SaveAnswer>()
        val outs = mutableListOf<Out>()

        init {
            val taken = fisherGameStore.takeOver(gameId, start)!!
            counter = taken.counter
            game = rebuild(rules, taken.saved, start, Random(7))
        }

        fun apply(step: GameStep, at: Long) {
            game = step.game
            wakeAt = step.wakeAt
            for (o in step.out) {
                outs += o
                if (o is Out.Save) {
                    val answer = fisherGameStore.save(gameId, counter, o, startCopy.takeIf { o.kind == SaveKind.START })
                    answers += answer
                    val result = answer.result
                    saves += o to result
                    apply(saveDone(game, o.id, result, at), at)
                }
            }
        }

        /** Wakes the game at every moment it asks for, until [done]. */
        fun wakeUntil(done: () -> Boolean) {
            var guard = 0
            while (!done()) {
                val at = wakeAt ?: error("The game asks for no wake")
                apply(wakeGame(game, at), at)
                check(++guard < 1000) { "The game never got there" }
            }
        }

        fun opened(): Out.Opened = outs.filterIsInstance<Out.Opened>().last()
    }

    /** A course with a two-question quiz: a choice whose key is "a" and a fill that takes "blue". */
    private fun Fixture.twoQuestionQuiz(): String {
        val quiz = fisherQuizService.createQuiz(course, owner, FisherQuizTitleRequest("Colours")).block()!!.id
        fisherQuizService.addQuestion(course, quiz, owner, FisherQuestionDraft("choice", "First?", listOf("a", "b", "c", "d"), 0, null, 20)).block()
        fisherQuizService.addQuestion(course, quiz, owner, FisherQuestionDraft("fill", "The sky is ___", null, null, listOf("blue"), 20)).block()
        return quiz
    }

    /**
     * Opens a room of [quiz], takes it over, lets three players join and the host try Play then Watch, and starts:
     * the start countdown runs to its end, so question 1 is open.
     */
    private fun Fixture.started(quiz: String, players: List<String>): Live {
        val room = open(quiz)
        var t = now + 1000
        val live = Live(room.id, t)
        for (p in players) {
            t += 10
            live.apply(join(live.game, p, fisherGameStore.startLook(p, course), t), t)
        }
        // The host's row stays after Watch: it must rank nowhere.
        live.apply(setMode(live.game, owner, true, t + 1), t + 1)
        live.apply(setMode(live.game, owner, false, t + 2), t + 2)
        val start = fisherGameStore.questionsForStart(course, quiz)
        live.startCopy = start.copy
        live.apply(askStart(live.game, owner, start.questions, t + 3, Random(3)), t + 3)
        assertTrue(live.saves.all { it.second == SaveResult.OK }, live.saves.toString())
        assertTrue(live.game.rest?.first == true, "the start countdown runs")
        live.wakeUntil { live.game.room.round != null }
        return live
    }

    /** Question 1: [right] taps the right hook, [wrong] another, the rest nothing, and the clock runs out. */
    private fun Live.playHook(right: String, wrong: String) {
        val opened = opened()
        val key = opened.options.indexOf("a")
        for ((person, hook) in listOf(right to key, wrong to (key + 1) % 4)) {
            apply(gameTap(game, person, Target.Hook(hook), opened.opensAt + 300), opened.opensAt + 300)
        }
        wakeUntil { game.done == 1 }
    }

    @Test
    fun `a full game ends with the ranking in the tables, read back over the service`() {
        val f = Fixture()
        val quiz = f.twoQuestionQuiz()
        val (an, binh, chi) = listOf(f.person("An"), f.person(""), f.person("Chi"))
        val live = f.started(quiz, listOf(an, binh, chi))

        live.playHook(right = an, wrong = binh)
        live.wakeUntil { live.game.room.round?.n == 2 }
        val net = live.opened()
        live.apply(gameAnswer(live.game, binh, " Blue ", net.opensAt + 100), net.opensAt + 100)
        live.apply(gameAnswer(live.game, an, "blue", net.opensAt + 900), net.opensAt + 900)
        live.apply(gameAnswer(live.game, chi, "red", net.opensAt + 1000), net.opensAt + 1000)
        live.wakeUntil { live.game.state == com.example.lib4gz.fisher.engine.GameState.FINISHED }

        assertTrue(live.saves.all { it.second == SaveResult.OK }, live.saves.toString())
        assertEquals(SaveKind.END, live.saves.last().first.kind)
        val ended = live.outs.filterIsInstance<Out.Ended>().single()
        assertTrue(!ended.early)

        val ranking = fisherGameService.ranking(f.course, live.gameId, f.owner).block()!!
        assertEquals("Colours", ranking.quizTitle)
        assertTrue(!ranking.endedEarly)
        assertEquals(ended.ranking.map { Triple(it.id, it.points, it.place) }, ranking.ranking.map { Triple(it.id, it.points, it.place) })
        assertEquals(listOf(an, binh, chi), ranking.ranking.map { it.id })
        // A blank name shows the username; the host, who watched, is not in it.
        assertEquals(listOf("An", "u_$binh", "Chi"), ranking.ranking.map { it.name })
        assertEquals(4, fisherGamePlayerRepo.findByGameIdOrderBySlotAsc(live.gameId).size)

        val finished = fisherGameService.pageFinished(f.course, f.owner, null, null).block()!!.items
        assertEquals(listOf(live.gameId to 3), finished.map { it.id to it.players })

        // The game's copy of the questions, with the quiz's own ids, in play order.
        val ids = jdbc.queryForList("SELECT id FROM fisher_questions WHERE quiz_id = ? ORDER BY order_index", String::class.java, quiz)
        val copy = jdbc.queryForObject("SELECT questions::text FROM fisher_games WHERE id = ?", String::class.java, live.gameId)!!
        assertTrue(copy.indexOf(ids[0]) in 0 until copy.indexOf(ids[1]), copy)

        // A retried END with the same counter writes the same row again and is not refused.
        val end = live.saves.last().first
        assertEquals(SaveResult.OK, fisherGameStore.save(live.gameId, live.counter, end).result)
        assertEquals(ended.ranking.map { it.id }, fisherGameService.ranking(f.course, live.gameId, f.owner).block()!!.ranking.map { it.id })

        // The ranking outlives its quiz.
        fisherQuizService.deleteQuiz(f.course, quiz, f.owner).block()
        assertEquals(3, fisherGameService.ranking(f.course, live.gameId, f.owner).block()!!.ranking.size)
    }

    @Test
    fun `a JOIN save of a running game writes the newcomer's row, the later saves keep it, and the ranking places it`() {
        val f = Fixture()
        val quiz = f.twoQuestionQuiz()
        val (an, binh, chi) = listOf(f.person("An"), f.person("Binh"), f.person("Chi"))
        val live = f.started(quiz, listOf(an, binh))
        val q1 = live.opened()

        // Chi joins inside question 1's clock: a JOIN save of a RUNNING game.
        val at = q1.opensAt + 100
        live.apply(join(live.game, chi, "koi", at), at)
        val (save, result) = live.saves.last()
        assertEquals(SaveKind.JOIN to SaveResult.OK, save.kind to result)
        assertEquals(EngineState.RUNNING, save.saved.state)
        assertEquals("RUNNING", state(live.gameId)["state"])
        val row = jdbc.queryForMap(
            "SELECT course_id, look, slot, points, streak, right_ms, slimed, place FROM fisher_game_players WHERE game_id = ? AND user_id = ?",
            live.gameId, chi
        )
        // Slots 0 and 1 are An's and Binh's, 2 the watching host's.
        assertEquals(mapOf<String, Any?>("course_id" to f.course, "look" to "koi", "slot" to 3, "points" to 0, "streak" to 0, "right_ms" to 0L, "slimed" to false, "place" to null), row)

        // Question 1 goes on without Chi; Chi plays question 2.
        live.playHook(right = an, wrong = binh)
        assertEquals(setOf(an, binh), live.game.room.round!!.members)
        live.wakeUntil { live.game.room.round?.n == 2 }
        val net = live.opened()
        assertEquals(setOf(an, binh, chi), live.game.room.round!!.members)
        live.apply(gameAnswer(live.game, an, "blue", net.opensAt + 100), net.opensAt + 100)
        live.apply(gameAnswer(live.game, chi, "blue", net.opensAt + 200), net.opensAt + 200)
        live.apply(gameAnswer(live.game, binh, "red", net.opensAt + 300), net.opensAt + 300)
        live.wakeUntil { live.game.state == EngineState.FINISHED }
        assertTrue(live.saves.all { it.second == SaveResult.OK }, live.saves.toString())

        val ranking = fisherGameService.ranking(f.course, live.gameId, f.owner).block()!!
        assertEquals(listOf(an, chi, binh), ranking.ranking.map { it.id })
        assertEquals(listOf(1, 2, 3), ranking.ranking.map { it.place })
        val rows = jdbc.queryForList("SELECT user_id, slot, look FROM fisher_game_players WHERE game_id = ? ORDER BY slot", live.gameId)
        assertEquals(listOf(an, binh, f.owner, chi), rows.map { it["user_id"] })
        assertEquals("koi", rows.last()["look"])
        assertEquals(listOf(live.gameId to 3), fisherGameService.pageFinished(f.course, f.owner, null, null).block()!!.items.map { it.id to it.players })
    }

    @Test
    fun `a takeover followed by rebuild gives back the saved points, streaks, rainbow and slime, and the old counter is refused`() {
        val f = Fixture()
        val quiz = f.twoQuestionQuiz()
        val (an, binh, chi) = listOf(f.person("An"), f.person("Binh"), f.person("Chi"))
        val live = f.started(quiz, listOf(an, binh, chi))
        live.playHook(right = an, wrong = binh)
        val before = live.game
        assertEquals(an, before.room.rainbow)
        assertTrue(before.room.players.single { it.id == chi }.slimed)

        val at = live.saves.last().first.saved.lastActivity + 1
        val taken = fisherGameStore.takeOver(live.gameId, at)!!
        assertEquals(live.counter + 1, taken.counter)
        val rebuilt = rebuild(fisherProperties.rules, taken.saved, at, Random(9))

        fun scores(g: Game) = g.room.players.map { listOf(it.id, it.slot, it.points, it.streak, it.rightMs, it.slimed) }
        assertEquals(scores(before), scores(rebuilt))
        assertEquals(an, rebuilt.room.rainbow)
        assertEquals(1, rebuilt.done)
        assertEquals(before.questions, rebuilt.questions)
        assertEquals(f.owner, rebuilt.benched?.id)

        // The first server's next save names the old counter: nothing is written.
        val row = state(live.gameId)
        val players = jdbc.queryForList("SELECT user_id, points, streak, slimed FROM fisher_game_players WHERE game_id = ? ORDER BY slot", live.gameId)
        live.wakeUntil { live.saves.last().second != SaveResult.OK }
        assertEquals(SaveResult.REFUSED, live.saves.last().second)
        assertTrue(live.outs.any { it is Out.Stop })
        assertEquals(row, state(live.gameId))
        assertEquals(players, jdbc.queryForList("SELECT user_id, points, streak, slimed FROM fisher_game_players WHERE game_id = ? ORDER BY slot", live.gameId))
    }

    @Test
    fun `a save with an old counter writes nothing at all`() {
        val f = Fixture()
        val room = f.open(f.readyQuiz())
        val a = Live(room.id, f.now + 1)
        val student = f.person("An")
        a.apply(join(a.game, student, "clown", f.now + 2), f.now + 2)
        assertEquals(SaveResult.OK, a.saves.single().second)

        // Another server takes the game over.
        fisherGameStore.takeOver(room.id, f.now + 3)!!
        val row = state(room.id)
        val other = f.person("Binh")
        a.apply(join(a.game, other, "koi", f.now + 4), f.now + 4)

        assertEquals(SaveResult.REFUSED, a.saves.last().second)
        assertEquals(row, state(room.id))
        assertEquals(listOf(student), jdbc.queryForList("SELECT user_id FROM fisher_game_players WHERE game_id = ?", String::class.java, room.id))
    }

    @Test
    fun `a takeover of a lobby opened 31 minutes ago gives nothing and leaves it CLOSED`() {
        val f = Fixture()
        val stale = f.lobby(f.course, f.readyQuiz(), f.now - 31 * 60_000)

        assertNull(fisherGameStore.takeOver(stale, f.now))

        val row = state(stale)
        assertEquals("CLOSED", row["state"])
        assertEquals(1, row["server_counter"])
        assertNull(jdbc.queryForObject("SELECT server_name FROM fisher_games WHERE id = ?", String::class.java, stale))
    }

    @Test
    fun `a takeover of a running game quiet for 16 minutes gives nothing and leaves it FINISHED, ended early, ranked`() {
        val f = Fixture()
        val quiet = f.now - 16 * 60_000
        val game = f.lobby(f.course, f.readyQuiz(), quiet - 60_000)
        jdbc.update("UPDATE fisher_games SET state = 'RUNNING', started_at = ?, last_activity_at = ? WHERE id = ?", quiet - 30_000, quiet, game)
        val (an, binh) = listOf(f.person("An"), f.person("Binh"))
        for ((slot, pair) in listOf(an to 600, binh to 1400).withIndex()) {
            jdbc.update(
                "INSERT INTO fisher_game_players (id, game_id, user_id, course_id, look, slot, points, streak, right_ms, slimed, joined_at) " +
                    "VALUES (?, ?, ?, ?, 'tangerine', ?, ?, 0, 0, false, ?)",
                "fgp_${UUID.randomUUID().toString().take(12)}", game, pair.first, f.course, slot, pair.second, quiet
            )
        }

        assertNull(fisherGameStore.takeOver(game, f.now))

        val row = state(game)
        assertEquals("FINISHED", row["state"])
        assertEquals(true, row["ended_early"])
        assertEquals(quiet + fisherProperties.gameExpiryMs, row["finished_at"])
        assertEquals(1, row["server_counter"])
        val places = jdbc.queryForList("SELECT user_id, place FROM fisher_game_players WHERE game_id = ?", game)
            .associate { it["user_id"] to it["place"] }
        assertEquals(mapOf(binh to 1, an to 2), places)
    }

    @Test
    fun `after an END save a QUESTION_END with the same counter is refused, and after a CLOSE a lobby save is`() {
        val f = Fixture()
        val quiz = f.readyQuiz()
        val first = f.open(quiz)
        val taken = fisherGameStore.takeOver(first.id, f.now + 1)!!
        val running = taken.saved.copy(state = EngineState.RUNNING, startedAt = f.now + 2, lastActivity = f.now + 2)
        assertEquals(SaveResult.OK, fisherGameStore.save(first.id, taken.counter, Out.Save(1, SaveKind.QUESTION_END, running)).result)
        val end = running.copy(state = EngineState.FINISHED, finishedAt = f.now + 3, lastActivity = f.now + 3)
        assertEquals(SaveResult.OK, fisherGameStore.save(first.id, taken.counter, Out.Save(2, SaveKind.END, end)).result)

        val after = running.copy(done = 1, lastActivity = f.now + 4)
        assertEquals(SaveResult.REFUSED, fisherGameStore.save(first.id, taken.counter, Out.Save(3, SaveKind.QUESTION_END, after)).result)
        val finished = state(first.id)
        assertEquals("FINISHED", finished["state"])
        assertEquals(0, finished["questions_done"])
        assertEquals(f.now + 3, finished["last_activity_at"])

        // The course is free again: a second room, closed by its own server, takes no lobby save after.
        val second = f.open(quiz)
        val lobby = fisherGameStore.takeOver(second.id, f.now + 5)!!
        val closed = lobby.saved.copy(state = EngineState.CLOSED, finishedAt = f.now + 6)
        assertEquals(SaveResult.OK, fisherGameStore.save(second.id, lobby.counter, Out.Save(1, SaveKind.CLOSE, closed)).result)
        val an = f.person("An")
        val join = lobby.saved.copy(players = listOf(com.example.lib4gz.fisher.engine.SavedPlayer(an, "clown", 0, 0, 0, 0, false)))
        assertEquals(SaveResult.REFUSED, fisherGameStore.save(second.id, lobby.counter, Out.Save(2, SaveKind.JOIN, join)).result)
        assertEquals("CLOSED", state(second.id)["state"])
        assertTrue(jdbc.queryForList("SELECT user_id FROM fisher_game_players WHERE game_id = ?", String::class.java, second.id).isEmpty())
    }

    @Test
    fun `a close makes the live server's next save REFUSED`() {
        val f = Fixture()
        val room = f.open(f.readyQuiz())
        val live = Live(room.id, f.now + 1)
        val an = f.person("An")
        live.apply(join(live.game, an, fisherGameStore.startLook(an, f.course), f.now + 2), f.now + 2)

        fisherGameService.closeRoom(f.course, room.id, f.owner).block()
        val binh = f.person("Binh")
        live.apply(join(live.game, binh, "koi", f.now + 3), f.now + 3)

        assertEquals(SaveResult.REFUSED, live.saves.last().second)
        assertTrue(live.outs.any { it is Out.Stop })
        assertEquals("CLOSED", state(room.id)["state"])
        assertEquals(listOf(an), jdbc.queryForList("SELECT user_id FROM fisher_game_players WHERE game_id = ?", String::class.java, room.id))
        // A closed game is not taken over again.
        assertNull(fisherGameStore.takeOver(room.id, f.now + 4))
    }

    private fun closedByHost(gameId: String): Boolean =
        jdbc.queryForObject("SELECT closed_by_host FROM fisher_games WHERE id = ?", Boolean::class.java, gameId)!!

    @Test
    fun `a save refused after the host's close of a lobby or a running game answers with the host's mark`() {
        val f = Fixture()
        val lobby = f.open(f.readyQuiz())
        val live = Live(lobby.id, f.now + 1)
        fisherGameService.closeRoom(f.course, lobby.id, f.owner).block()
        assertTrue(closedByHost(lobby.id))
        val an = f.person("An")
        live.apply(join(live.game, an, "clown", f.now + 2), f.now + 2)
        assertEquals(SaveAnswer(SaveResult.REFUSED, closedByHost = true), live.answers.last())
        assertTrue(live.outs.any { it is Out.Stop })

        val quiz = f.twoQuestionQuiz()
        val running = f.started(quiz, listOf(f.person("Binh"), f.person("Chi")))
        assertTrue(running.answers.all { it == SaveAnswer(SaveResult.OK) }, running.answers.toString())
        fisherGameService.closeRoom(f.course, running.gameId, f.owner).block()
        assertEquals("FINISHED", state(running.gameId)["state"])
        assertTrue(closedByHost(running.gameId))
        running.wakeUntil { running.saves.last().second != SaveResult.OK }
        assertEquals(SaveAnswer(SaveResult.REFUSED, closedByHost = true), running.answers.last())
    }

    @Test
    fun `a save refused after an expiry or a takeover answers with no mark, and a late close does not set it`() {
        val f = Fixture()
        val quiz = f.twoQuestionQuiz()
        val live = f.started(quiz, listOf(f.person("An")))
        // Quiet past the game's expiry; a REST read finds it and finishes it early.
        jdbc.update("UPDATE fisher_games SET last_activity_at = ? WHERE id = ?", f.now - fisherProperties.gameExpiryMs - 60_000, live.gameId)
        fisherGameService.openRoomOf(f.course, f.owner).block()
        assertEquals("FINISHED", state(live.gameId)["state"])
        live.wakeUntil { live.saves.last().second != SaveResult.OK }
        assertEquals(SaveAnswer(SaveResult.REFUSED, closedByHost = false), live.answers.last())
        // The host's Close room after the expiry leaves the ended game as it is.
        val before = state(live.gameId)
        fisherGameService.closeRoom(f.course, live.gameId, f.owner).block()
        assertEquals(before, state(live.gameId))
        assertEquals(false, closedByHost(live.gameId))

        // Another server takes a game over: the first server's save is refused, and nobody closed anything.
        val room = f.open(quiz)
        val first = Live(room.id, f.now + 1)
        fisherGameStore.takeOver(room.id, f.now + 2)!!
        first.apply(join(first.game, f.person("Binh"), "koi", f.now + 3), f.now + 3)
        assertEquals(SaveAnswer(SaveResult.REFUSED, closedByHost = false), first.answers.last())
    }

    @Test
    fun `a live room's check is OK while its takeover holds, REFUSED with the host's mark after the host's close, and with none after another takeover, writing nothing`() {
        val f = Fixture()
        val quiz = f.twoQuestionQuiz()
        val live = f.started(quiz, listOf(f.person("An")))
        val before = state(live.gameId)
        assertEquals(SaveAnswer(SaveResult.OK), fisherGameStore.check(live.gameId, live.counter))
        assertEquals(before, state(live.gameId))
        fisherGameService.closeRoom(f.course, live.gameId, f.owner).block()
        assertEquals(SaveAnswer(SaveResult.REFUSED, closedByHost = true), fisherGameStore.check(live.gameId, live.counter))

        val room = f.open(quiz)
        val first = Live(room.id, f.now + 1)
        fisherGameStore.takeOver(room.id, f.now + 2)!!
        assertEquals(SaveAnswer(SaveResult.REFUSED, closedByHost = false), fisherGameStore.check(room.id, first.counter))
        assertEquals(SaveAnswer(SaveResult.REFUSED), fisherGameStore.check("fgm_missing", 1))
    }

    @Test
    fun `closed_by_host is a boolean not null defaulting to false, and a row written without it reads false`() {
        val column = jdbc.queryForMap(
            "SELECT data_type, is_nullable, column_default FROM information_schema.columns " +
                "WHERE table_schema = current_schema() AND table_name = 'fisher_games' AND column_name = 'closed_by_host'"
        )
        assertEquals(mapOf("data_type" to "boolean", "is_nullable" to "NO", "column_default" to "false"), column)
        val f = Fixture()
        // Written as the server of before V18 writes a game: no closed_by_host in the insert.
        val old = f.lobby(f.course, f.readyQuiz())
        assertEquals(false, closedByHost(old))
    }

    @Test
    fun `a joining person starts with the look of their latest player row in the course, or tangerine`() {
        val f = Fixture()
        val an = f.person("An")
        assertEquals("tangerine", fisherGameStore.startLook(an, f.course))
        val room = f.open(f.readyQuiz())
        val live = Live(room.id, f.now + 1)
        live.apply(join(live.game, an, "puffer", f.now + 2), f.now + 2)
        assertEquals("puffer", fisherGameStore.startLook(an, f.course))
        assertEquals("tangerine", fisherGameStore.startLook(an, f.otherCourse))
    }

    // ---- from the step 2 review ----

    @Test
    fun `an add to a soft-deleted quiz is a 404 through the locking query`() {
        val f = Fixture()
        val quiz = f.quiz()
        jdbc.update("UPDATE fisher_quizzes SET deleted_at = ? WHERE id = ?", f.now, quiz)
        assertNull(transactionTemplate.execute { fisherQuizRepo.lockByIdAndCourseId(quiz, f.course) })
        assertThrows(ResourceNotFoundException::class.java) { f.add(quiz) }
        assertTrue(f.places(quiz).isEmpty())
    }

    @Test
    fun `a course delete waits on a held quiz lock, then hides the question that add wrote`() {
        val f = Fixture()
        val quiz = f.quiz()
        val slowCount = object : FisherQuestionRepo by fisherQuestionRepo {
            override fun countByQuizId(quizId: String): Long =
                fisherQuestionRepo.countByQuizId(quizId).also { Thread.sleep(1500) }
        }
        val slow = FisherQuizServiceImpl(
            fisherQuizRepo, slowCount, fisherGameEnding, raceQuestionRepo, courseRepo, enrollmentService, FisherMapper(), transactionTemplate
        )
        val pool = Executors.newFixedThreadPool(2)
        val add = pool.submit<Pair<FisherQuestionResponse, Long>> { f.add(quiz, "Late", slow) to System.nanoTime() }
        Thread.sleep(500)
        val delete = pool.submit<Long> { courseService.deleteCourse(f.course, f.owner).block(); System.nanoTime() }
        val (question, added) = add.get(30, TimeUnit.SECONDS)
        val deleted = delete.get(30, TimeUnit.SECONDS)
        pool.shutdown()

        assertTrue(deleted > added, "the delete finished before the add it should have waited on")
        val stamp = f.deletedAt("fisher_quizzes", quiz)
        assertNotNull(stamp)
        assertEquals(stamp, f.deletedAt("fisher_questions", question.id))
    }
}
