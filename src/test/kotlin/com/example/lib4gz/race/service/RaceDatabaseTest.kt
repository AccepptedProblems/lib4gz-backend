package com.example.lib4gz.race.service

import com.example.lib4gz.MigrationCheckGuard
import com.example.lib4gz.auth.job.RefreshTokenCleanupJob
import com.example.lib4gz.auth.job.RegistrationCleanupJob
import com.example.lib4gz.auth.repo.UserRepo
import com.example.lib4gz.board.job.BoardAttachmentSweepJob
import com.example.lib4gz.common.exception.BadRequestException
import com.example.lib4gz.common.exception.ResourceNotFoundException
import com.example.lib4gz.common.notification.inbox.InboxCleanupJob
import com.example.lib4gz.courses.repo.CourseRepo
import com.example.lib4gz.courses.repo.ModuleRepo
import com.example.lib4gz.courses.service.EnrollmentService
import com.example.lib4gz.exercise.job.AttachmentSweepJob
import com.example.lib4gz.race.model.entity.Race
import com.example.lib4gz.race.model.mapper.RaceMapper
import com.example.lib4gz.race.model.payload.AddGameQuestionsRequest
import com.example.lib4gz.race.model.payload.AnswerRequest
import com.example.lib4gz.race.model.payload.ChangeGameQuestionRequest
import com.example.lib4gz.race.model.payload.GameQuestionDraft
import com.example.lib4gz.race.model.payload.RaceQuestionResponse
import com.example.lib4gz.race.model.payload.FinishRaceRequest
import com.example.lib4gz.race.model.payload.StartRaceRequest
import com.example.lib4gz.race.repo.RaceQuestionRepo
import com.example.lib4gz.race.repo.RaceRepo
import com.example.lib4gz.race.repo.RaceResultRepo
import com.example.lib4gz.race.repo.RaceGarageRepo
import com.example.lib4gz.race.repo.RaceDrawRepo
import com.example.lib4gz.race.model.payload.DrawRequest
import com.example.lib4gz.race.model.payload.DrawResponse
import com.example.lib4gz.race.repo.RaceWalletRepo
import com.example.lib4gz.race.model.payload.RaceLook
import com.example.lib4gz.race.model.payload.SaveLookRequest
import com.example.lib4gz.common.exception.UnauthorizedException
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Assertions.assertThrows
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
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import javax.sql.DataSource

/**
 * The answer and finish SQL against a real Postgres. Runs only inside the migration check, and only
 * when the resolved datasource is on localhost: it writes rows. See `Lib4gzApplicationTests`.
 */
@EnabledIfEnvironmentVariable(named = "MIGRATION_CHECK", matches = "true")
@Import(MigrationCheckGuard::class)
@SpringBootTest(
    properties = [
        "spring.flyway.enabled=\${MIGRATION_CHECK:false}",
        "spring.jpa.hibernate.ddl-auto=\${MIGRATION_SCHEMA_CHECK:none}",
        "spring.jpa.properties.hibernate.boot.allow_jdbc_metadata_access=false",
    ]
)
class RaceDatabaseTest {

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

    @Autowired private lateinit var raceService: RaceService
    @Autowired private lateinit var raceRepo: RaceRepo
    @Autowired private lateinit var jdbc: JdbcTemplate
    @Autowired private lateinit var dataSource: DataSource

    // For the service built by hand in the last test.
    @Autowired private lateinit var raceQuestionRepo: RaceQuestionRepo
    @Autowired private lateinit var raceResultRepo: RaceResultRepo
    @Autowired private lateinit var raceWalletRepo: RaceWalletRepo
    @Autowired private lateinit var raceGarageRepo: RaceGarageRepo
    @Autowired private lateinit var raceDrawRepo: RaceDrawRepo
    @Autowired private lateinit var courseRepo: CourseRepo
    @Autowired private lateinit var moduleRepo: ModuleRepo
    @Autowired private lateinit var userRepo: UserRepo
    @Autowired private lateinit var enrollmentService: EnrollmentService
    @Autowired private lateinit var transactionTemplate: TransactionTemplate
    @Autowired private lateinit var properties: RaceProperties

    @BeforeEach
    fun onlyOnThisMachine() {
        assumeTrue(MigrationCheckGuard.isLocal(MigrationCheckGuard.urlOf(dataSource)))
    }

    /** An owner (creator, so enrolled) and a stranger, a course with one module and three questions, and a dealt race of five. */
    private inner class Fixture {
        val tag = UUID.randomUUID().toString().take(8)
        val owner = "usr_o$tag"
        val stranger = "usr_s$tag"
        val course = "crs_$tag"
        val module = "mod_$tag"
        val raceId: String
        val key: List<Int>

        init {
            val now = System.currentTimeMillis()
            for (user in listOf(owner, stranger)) {
                jdbc.update(
                    "INSERT INTO users (id, username, name, email_verified, status, created_at, updated_at) VALUES (?, ?, ?, true, 'ACTIVE', ?, ?)",
                    user, user, user, now, now
                )
            }
            addCourse(course, tag)
            jdbc.update("INSERT INTO modules (id, course_id, title, order_index, created_at, updated_at) VALUES (?, ?, 'M', 0, ?, ?)", module, course, now, now)
            listOf(listOf("a", "b", "c", "d", "e", "f") to 5, listOf("x", "y") to 0, listOf("p", "q", "r") to 1).forEachIndexed { i, (options, key) ->
                jdbc.update(
                    "INSERT INTO race_questions (id, course_id, module_id, content, options, correct_index, order_index, created_at, updated_at) " +
                        "VALUES (?, ?, ?, 'Q', CAST(? AS jsonb), ?, ?, ?, ?)",
                    "rqn_$i$tag", course, module, options.joinToString(",", "[", "]") { """{"text":"$it"}""" }, key, i, now, now
                )
            }
            raceId = startRace()
            key = race().answerKey
        }

        fun startRace(): String =
            raceService.startRace(course, owner, StartRaceRequest(moduleId = module, questionCount = 5)).block()!!.raceId

        fun addCourse(id: String, code: String) {
            val now = System.currentTimeMillis()
            jdbc.update(
                "INSERT INTO courses (id, code, title, visibility, created_by, created_at, updated_at) VALUES (?, ?, 'C', 'PRIVATE', ?, ?, ?)",
                id, code, owner, now, now
            )
        }

        fun race(id: String = raceId): Race = raceRepo.findById(id).get()

        fun answer(seq: Int, choice: Int?, user: String = owner, courseId: String = course, elapsedMs: Int? = null, race: String = raceId) =
            raceService.answer(courseId, race, user, AnswerRequest(seq, choice, elapsedMs)).block()!!

        fun finish(ms: Int, user: String = owner, courseId: String = course, race: String = raceId) =
            raceService.finishRace(courseId, race, user, FinishRaceRequest(ms)).block()!!

        /** Moves the start back, so a finish of a few minutes is inside the wall time. */
        fun startedMinutesAgo(minutes: Int, race: String = raceId) {
            jdbc.update("UPDATE races SET started_at = ? WHERE id = ?", System.currentTimeMillis() - minutes * 60_000L, race)
        }

        fun wrong(seq: Int) = (key[seq] + 1) % 2

        /** [count] saved results of the owner in this course, course-wide or in [moduleId], each dated [createdAt]. */
        fun seedResults(count: Int, createdAt: Long, moduleId: String? = null) {
            repeat(count) {
                jdbc.update(
                    "INSERT INTO race_results (id, user_id, course_id, module_id, finish_ms, correct_count, wrong_count, seed, created_at) " +
                        "VALUES (?, ?, ?, ?, 200000, 3, 2, 1, ?)",
                    "rrs_$it${UUID.randomUUID().toString().take(8)}", owner, course, moduleId, createdAt
                )
            }
        }

        /** Every stored question of [courseId], hidden ones included, each row as text: what a write must leave alone. */
        fun rows(courseId: String = course): Map<String, String> = jdbc.queryForList(
            "SELECT id, course_id, module_id, content, options::text AS options, correct_index, order_index, " +
                "created_at, updated_at, deleted_at FROM race_questions WHERE course_id = ?",
            courseId
        ).associate { it["id"] as String to it.toString() }

        fun deletedAt(questionId: String): Long? = jdbc.queryForObject(
            "SELECT deleted_at FROM race_questions WHERE id = ?", Long::class.javaObjectType, questionId
        )

        /** The bank of [courseId] as its teacher sees it: every page at 100, joined. */
        fun bank(courseId: String = course): List<RaceQuestionResponse> {
            val all = mutableListOf<RaceQuestionResponse>()
            var cursor: String? = null
            do {
                val page = raceService.pageQuestions(courseId, owner, "100", cursor, null).block()!!
                all += page.items
                cursor = page.nextCursor
            } while (cursor != null)
            return all
        }

        fun add(vararg contents: String, user: String = owner, courseId: String = course, moduleId: String = module) =
            raceService.addQuestions(
                courseId, user, AddGameQuestionsRequest(moduleId, contents.map { GameQuestionDraft(it, listOf("yes", "no"), 1) })
            ).collectList().block()!!

        fun change(questionId: String, content: String, user: String = owner, courseId: String = course, moduleId: String = module) =
            raceService.changeQuestion(
                courseId, questionId, user, ChangeGameQuestionRequest(moduleId, content, listOf("one", "two", "three", "four"), 3)
            ).block()!!

        fun delete(questionId: String, user: String = owner, courseId: String = course) {
            raceService.deleteQuestion(courseId, questionId, user).block()
        }

        /** The owner's Lightning Kart balance in this course, or null without a row. */
        fun wallet(): Int? = jdbc.queryForList(
            "SELECT gold FROM game_wallets WHERE user_id = ? AND course_id = ? AND game = 'lightning-kart'",
            Int::class.java, owner, course
        ).singleOrNull()

        /** The `updated_at` of the owner's Lightning Kart wallet row in this course. */
        fun walletUpdatedAt(): Long = jdbc.queryForObject(
            "SELECT updated_at FROM game_wallets WHERE user_id = ? AND course_id = ? AND game = 'lightning-kart'",
            Long::class.java, owner, course
        )!!
    }

    /** The service built by hand, reading [clock], counting through [results] and drawing with [random]. */
    private fun serviceWith(
        clock: java.time.Clock,
        results: RaceResultRepo = raceResultRepo,
        random: java.util.Random = java.security.SecureRandom()
    ) = RaceServiceImpl(
        raceQuestionRepo, results, raceRepo, raceWalletRepo, raceGarageRepo, raceDrawRepo, courseRepo, moduleRepo, userRepo,
        enrollmentService, RaceMapper(), transactionTemplate, properties, clock, random
    )

    @Test
    fun `a right answer counts once and a resend gets the first verdict`() {
        val f = Fixture()
        assertEquals(true, f.answer(0, f.key[0]).correct)

        val resend = f.answer(0, f.wrong(0))

        assertEquals(true, resend.correct)
        assertEquals(1 to 0, resend.correctCount to resend.wrongCount)
        assertEquals(1, f.race().nextSeq)
    }

    @Test
    fun `a retry of an earlier question is refused`() {
        val f = Fixture()
        f.answer(0, f.wrong(0))
        f.answer(1, f.key[1])

        val retry = assertThrows(ResponseStatusException::class.java) { f.answer(0, f.key[0]) }

        assertEquals(HttpStatus.CONFLICT, retry.statusCode)
        assertEquals(1 to 1, f.race().correctCount to f.race().wrongCount)
    }

    @Test
    fun `a skipped question counts neither way and cannot be answered after`() {
        val f = Fixture()
        val reply = f.answer(2, f.key[2])

        assertEquals(1 to 0, reply.correctCount to reply.wrongCount)
        val late = assertThrows(ResponseStatusException::class.java) { f.answer(1, f.key[1]) }
        assertEquals("That question has already been answered or skipped.", late.reason)
    }

    @Test
    fun `a timeout counts as wrong`() {
        val f = Fixture()
        val reply = f.answer(0, null)

        assertEquals(false, reply.correct)
        assertEquals(0 to 1, reply.correctCount to reply.wrongCount)
    }

    @Test
    fun `a wrong answer is recorded and a right one is not`() {
        val f = Fixture()
        f.answer(0, f.key[0])
        assertEquals(emptyList<Int>(), f.race().wrongSeqs)

        f.answer(1, f.wrong(1))

        assertEquals(listOf(1), f.race().wrongSeqs)
    }

    @Test
    fun `a timeout is recorded as wrong`() {
        val f = Fixture()
        f.answer(0, null)

        assertEquals(listOf(0), f.race().wrongSeqs)
    }

    @Test
    fun `skipped numbers are not recorded`() {
        val wrongFirst = Fixture()
        wrongFirst.answer(3, wrongFirst.wrong(3))
        wrongFirst.answer(4, wrongFirst.key[4])
        assertEquals(listOf(3), wrongFirst.race().wrongSeqs)

        val rightFirst = Fixture()
        rightFirst.answer(3, rightFirst.key[3])
        assertEquals(emptyList<Int>(), rightFirst.race().wrongSeqs)
    }

    @Test
    fun `a refused resend or retry adds nothing`() {
        val f = Fixture()
        f.answer(0, f.wrong(0))
        f.answer(0, f.wrong(0))
        f.answer(1, f.key[1])

        assertThrows(ResponseStatusException::class.java) { f.answer(0, f.wrong(0)) }

        assertEquals(listOf(0), f.race().wrongSeqs)
    }

    @Test
    fun `wrong numbers stay in race order`() {
        val f = Fixture()
        f.answer(0, f.wrong(0))
        f.answer(1, f.key[1])
        f.answer(2, f.wrong(2))
        f.answer(3, null)
        f.answer(4, f.wrong(4))

        assertEquals(listOf(0, 2, 3, 4), f.race().wrongSeqs)
    }

    @Test
    fun `another user's race is refused and left as it was`() {
        val f = Fixture()

        assertThrows(ResourceNotFoundException::class.java) { f.answer(0, f.key[0], user = f.stranger) }
        assertEquals(0, f.race().nextSeq)
        f.startedMinutesAgo(10)
        assertThrows(ResourceNotFoundException::class.java) { f.finish(200_000, user = f.stranger) }
        assertEquals(null, f.race().finishedAt)
    }

    @Test
    fun `a race under another course is refused, even one the caller is enrolled in`() {
        val f = Fixture()
        val other = "crs_x${f.tag}"
        f.addCourse(other, "X${f.tag.take(6)}")

        assertThrows(ResourceNotFoundException::class.java) { f.answer(0, f.key[0], courseId = other) }
        assertEquals(0, f.race().nextSeq)
        f.startedMinutesAgo(10)
        assertThrows(ResourceNotFoundException::class.java) { f.finish(200_000, courseId = other) }
        assertEquals(null, f.race().finishedAt)
    }

    @Test
    fun `a question past the deck is refused`() {
        val f = Fixture()
        assertThrows(BadRequestException::class.java) { f.answer(5, 0) }
    }

    @Test
    fun `a finish is refused over the wall time and under the floor, saved once, then takes no answers`() {
        val f = Fixture()
        f.answer(0, f.key[0])
        f.answer(1, f.wrong(1))

        assertThrows(BadRequestException::class.java) { f.finish(200_000) }
        f.startedMinutesAgo(10)
        // One right answer with a 2641-unit lap: 180.07 s less 3.5 s.
        assertThrows(BadRequestException::class.java) { f.finish(176_000) }
        val result = f.finish(200_000)
        assertEquals(1 to 1, result.correctCount to result.wrongCount)
        assertEquals(listOf(null, f.key[1], null, null, null), result.answerKey)

        val again = assertThrows(ResponseStatusException::class.java) { f.finish(200_000) }
        assertEquals(HttpStatus.CONFLICT, again.statusCode)
        assertEquals(1, jdbc.queryForObject("SELECT count(*) FROM race_results WHERE user_id = ?", Int::class.java, f.owner))
        val late = assertThrows(ResponseStatusException::class.java) { f.answer(2, f.key[2]) }
        assertEquals("This race is already finished.", late.reason)
    }

    @Test
    fun `a finish sends the key of the first four wrong answers only`() {
        val f = Fixture()
        f.answer(0, f.wrong(0))
        f.answer(1, null)
        f.answer(2, f.wrong(2))
        f.answer(3, f.wrong(3))
        f.answer(4, f.wrong(4))
        f.startedMinutesAgo(10)

        val result = f.finish(200_000)

        assertEquals(0 to 5, result.correctCount to result.wrongCount)
        assertEquals(f.key.take(4) + listOf(null), result.answerKey)
    }

    @Test
    fun `a finish sends no key for right, skipped or unreached questions`() {
        val f = Fixture()
        f.answer(0, f.key[0])
        f.answer(2, f.wrong(2))
        f.startedMinutesAgo(10)

        val result = f.finish(200_000)

        assertEquals(listOf(null, null, f.key[2], null, null), result.answerKey)
    }

    @Test
    fun `an answer that lands between the finish's read and its finish mark is in the saved result and the key`() {
        val f = Fixture()
        f.answer(0, f.key[0])
        f.startedMinutesAgo(10)
        // The finish reads the race, then this wrong answer commits, then the finish marks the race finished.
        val answerInBetween = object : RaceRepo by raceRepo {
            override fun findByIdAndUserId(id: String, userId: String): Race? =
                raceRepo.findByIdAndUserId(id, userId).also { raceRepo.answer(id, userId, f.course, 1, f.wrong(1), 5) }
        }
        val service = RaceServiceImpl(
            raceQuestionRepo, raceResultRepo, answerInBetween, raceWalletRepo, raceGarageRepo, raceDrawRepo, courseRepo, moduleRepo, userRepo,
            enrollmentService, RaceMapper(), transactionTemplate, properties
        )

        val result = service.finishRace(f.course, f.raceId, f.owner, FinishRaceRequest(200_000)).block()!!

        assertEquals(1 to 1, f.race().correctCount to f.race().wrongCount)
        assertEquals(1 to 1, result.correctCount to result.wrongCount)
        assertEquals(listOf(null, f.key[1], null, null, null), result.answerKey)
    }
    // ---- gold ----

    @Test
    fun `a right answer adds its gold once and a resend adds nothing`() {
        val f = Fixture()
        f.answer(0, f.key[0], elapsedMs = 5000)
        assertEquals(9, f.race().gold)

        f.answer(0, f.key[0], elapsedMs = 0)

        assertEquals(9, f.race().gold)
    }

    @Test
    fun `a wrong answer and a timeout add nothing`() {
        val f = Fixture()
        f.answer(0, f.wrong(0), elapsedMs = 0)
        f.answer(1, null)

        assertEquals(0, f.race().gold)
        assertEquals(0 to 2, f.race().correctCount to f.race().wrongCount)
    }

    @Test
    fun `a finish pays the race's gold into the wallet, creating the row or adding to it`() {
        val fresh = Fixture()
        fresh.answer(0, fresh.key[0], elapsedMs = 1000)
        fresh.answer(1, fresh.key[1], elapsedMs = 7000)
        fresh.startedMinutesAgo(10)

        val first = fresh.finish(200_000)

        assertEquals(18, first.gold)
        assertFalse(first.goldLimitReached)
        assertEquals(18, fresh.wallet())
        assertEquals(18, jdbc.queryForObject("SELECT gold FROM race_results WHERE id = ?", Int::class.java, first.id))

        val holding = Fixture()
        jdbc.update("INSERT INTO game_wallets (user_id, course_id, game, gold, updated_at) VALUES (?, ?, 'lightning-kart', 100, 0)", holding.owner, holding.course)
        holding.answer(0, holding.key[0], elapsedMs = 0)
        holding.startedMinutesAgo(10)

        assertEquals(10, holding.finish(200_000).gold)
        assertEquals(110, holding.wallet())
    }

    @Test
    fun `with five results today, course-wide and module ones together, the next finish pays nothing and says so`() {
        val f = Fixture()
        // Every scope counts towards the five: neither three nor two alone would reach it.
        f.seedResults(3, System.currentTimeMillis())
        f.seedResults(2, System.currentTimeMillis(), f.module)
        f.answer(0, f.key[0], elapsedMs = 0)
        f.startedMinutesAgo(10)

        val result = f.finish(200_000)

        assertEquals(0, result.gold)
        assertTrue(result.goldLimitReached)
        assertEquals(0, f.wallet())
        assertEquals(6, jdbc.queryForObject("SELECT count(*) FROM race_results WHERE user_id = ? AND course_id = ?", Int::class.java, f.owner, f.course))
    }

    @Test
    fun `with five results dated before today's midnight the next finish pays`() {
        val f = Fixture()
        f.seedResults(5, properties.gold.dayStartMs(System.currentTimeMillis()) - 1)
        f.answer(0, f.key[0], elapsedMs = 0)
        f.startedMinutesAgo(10)

        val result = f.finish(200_000)

        assertEquals(10, result.gold)
        assertFalse(result.goldLimitReached)
        assertEquals(10, f.wallet())
    }

    @Test
    fun `a finish read before midnight that holds the wallet lock after it is a paid race of the new day`() {
        val f = Fixture()
        val midnight = java.time.Instant.parse("2026-11-18T17:00:00Z").toEpochMilli() // 00:00 of 2026-11-19 in Vietnam
        assertEquals(midnight, properties.gold.dayStartMs(midnight))
        // The old day's five: counted from the first reading, this finish would pay nothing.
        f.seedResults(5, midnight - 1000)
        val races = listOf(f.raceId, f.startRace())
        for (race in races) {
            f.answer(0, f.race(race).answerKey[0], elapsedMs = 0, race = race)
            jdbc.update("UPDATE races SET started_at = ? WHERE id = ?", midnight - 600_000, race)
        }

        // Read at 23:59:59.999, holding the lock at 00:00:00.001.
        val paid = serviceWith(Readings(midnight - 1, midnight + 1)).finishRace(f.course, races[0], f.owner, FinishRaceRequest(200_000)).block()!!

        assertEquals(10, paid.gold)
        assertFalse(paid.goldLimitReached)
        assertEquals(midnight + 1, jdbc.queryForObject("SELECT created_at FROM race_results WHERE id = ?", Long::class.java, paid.id))
        assertEquals(midnight + 1, f.race(races[0]).finishedAt)
        assertEquals(10, f.wallet())
        assertEquals(midnight + 1, f.walletUpdatedAt())

        // That one and four more make five in the new day: the next one that waited across midnight pays nothing.
        f.seedResults(4, midnight + 2)
        val unpaid = serviceWith(Readings(midnight - 1, midnight + 5)).finishRace(f.course, races[1], f.owner, FinishRaceRequest(200_000)).block()!!

        assertEquals(0, unpaid.gold)
        assertTrue(unpaid.goldLimitReached)
        assertEquals(midnight + 5, jdbc.queryForObject("SELECT created_at FROM race_results WHERE id = ?", Long::class.java, unpaid.id))
        assertEquals(midnight + 5, f.race(races[1]).finishedAt)
        assertEquals(10, f.wallet())
    }

    @Test
    fun `a finish that waited for the wallet lock is dated after the one it waited for, by the time it waited`() {
        val f = Fixture()
        jdbc.update("INSERT INTO game_wallets (user_id, course_id, game, gold, updated_at) VALUES (?, ?, 'lightning-kart', 0, 0)", f.owner, f.course)
        val races = listOf(f.raceId, f.startRace())
        for (race in races) {
            f.answer(0, f.race(race).answerKey[0], elapsedMs = 0, race = race)
            f.startedMinutesAgo(10, race)
        }
        // The holder keeps the lock at least this long after its second reading; the waiter reads after it lets go.
        val holdMs = 500L
        val slowCount = object : RaceResultRepo by raceResultRepo {
            override fun countByUserIdAndCourseIdAndCreatedAtGreaterThanEqual(userId: String, courseId: String, since: Long): Long =
                raceResultRepo.countByUserIdAndCourseIdAndCreatedAtGreaterThanEqual(userId, courseId, since).also { Thread.sleep(holdMs) }
        }
        val service = serviceWith(java.time.Clock.systemUTC(), results = slowCount)
        val start = CountDownLatch(1)
        val pool = Executors.newFixedThreadPool(2)

        val finishes = races.map { race ->
            pool.submit<com.example.lib4gz.race.model.payload.RaceResultResponse> {
                start.await()
                service.finishRace(f.course, race, f.owner, FinishRaceRequest(200_000)).block()!!
            }
        }
        start.countDown()
        val (holder, waiter) = finishes.map { it.get(30, TimeUnit.SECONDS) }.sortedBy { it.createdAt }
        pool.shutdown()

        // Read before the lock, both would be dated within a few ms of each other.
        val gap = waiter.createdAt - holder.createdAt
        assertTrue(gap >= holdMs - 100, "the waiter is dated $gap ms after the holder, which kept the lock $holdMs ms")
        for (result in listOf(holder, waiter)) {
            assertEquals(result.createdAt, jdbc.queryForObject("SELECT created_at FROM race_results WHERE id = ?", Long::class.java, result.id))
            assertEquals(1, jdbc.queryForObject("SELECT count(*) FROM races WHERE id IN (?, ?) AND finished_at = ?", Int::class.java, races[0], races[1], result.createdAt))
        }
        assertEquals(waiter.createdAt, f.walletUpdatedAt())
    }

    @Test
    fun `a race holding more than the most per race pays the most per race`() {
        val f = Fixture()
        jdbc.update("UPDATE races SET gold = 300 WHERE id = ?", f.raceId)
        f.startedMinutesAgo(10)

        assertEquals(240, f.finish(200_000).gold)
        assertEquals(240, f.wallet())
    }

    @Test
    fun `two finishes sent at once on four results today pay one of them`() {
        val f = Fixture()
        f.seedResults(4, System.currentTimeMillis())
        // The row exists, as after the back pay: its insert then waits for nothing, and only the lock orders the two.
        jdbc.update("INSERT INTO game_wallets (user_id, course_id, game, gold, updated_at) VALUES (?, ?, 'lightning-kart', 50, 0)", f.owner, f.course)
        val races = listOf(f.raceId, f.startRace())
        for (race in races) {
            f.answer(0, f.race(race).answerKey[0], elapsedMs = 0, race = race)
            f.startedMinutesAgo(10, race)
        }
        // Each finish waits after its count, so without the wallet lock both would count four and pay.
        val slowCount = object : RaceResultRepo by raceResultRepo {
            override fun countByUserIdAndCourseIdAndCreatedAtGreaterThanEqual(userId: String, courseId: String, since: Long): Long =
                raceResultRepo.countByUserIdAndCourseIdAndCreatedAtGreaterThanEqual(userId, courseId, since).also { Thread.sleep(500) }
        }
        val service = RaceServiceImpl(
            raceQuestionRepo, slowCount, raceRepo, raceWalletRepo, raceGarageRepo, raceDrawRepo, courseRepo, moduleRepo, userRepo,
            enrollmentService, RaceMapper(), transactionTemplate, properties
        )
        val start = CountDownLatch(1)
        val pool = Executors.newFixedThreadPool(2)

        val finishes = races.map { race ->
            pool.submit<com.example.lib4gz.race.model.payload.RaceResultResponse> {
                start.await()
                service.finishRace(f.course, race, f.owner, FinishRaceRequest(200_000)).block()!!
            }
        }
        start.countDown()
        val results = finishes.map { it.get(30, TimeUnit.SECONDS) }
        pool.shutdown()

        assertEquals(listOf(0, 10), results.map { it.gold }.sorted())
        assertEquals(listOf(false, true), results.sortedByDescending { it.gold }.map { it.goldLimitReached })
        assertEquals(60, f.wallet())
    }

    // ---- the wallet and the look ----

    @Test
    fun `the wallet with no rows is 0 gold and no look`() {
        val f = Fixture()

        val wallet = raceService.wallet(f.course, f.owner).block()!!

        assertEquals(0, wallet.gold)
        assertNull(wallet.look)
        assertEquals(0, jdbc.queryForObject("SELECT count(*) FROM race_garages WHERE user_id = ?", Int::class.java, f.owner))
    }

    @Test
    fun `a saved look comes back from the wallet with the balance and shows on the best-times list of that course only`() {
        val f = Fixture()
        // The account's look is not read any more.
        jdbc.update("""UPDATE users SET race_appearance = '{"characterId":"chr_rex","kartId":"krt_tank"}' WHERE id = ?""", f.owner)
        val other = "crs_x${f.tag}"
        f.addCourse(other, "x${f.tag.take(7)}")
        jdbc.update(
            "INSERT INTO race_results (id, user_id, course_id, finish_ms, correct_count, wrong_count, seed, created_at) VALUES (?, ?, ?, 200000, 3, 2, 1, 1)",
            "rrs_x${f.tag}", f.owner, other
        )
        f.answer(0, f.key[0], elapsedMs = 0)
        f.startedMinutesAgo(10)
        f.finish(200_000)

        val saved = raceService.saveLook(f.course, f.owner, SaveLookRequest("chr_nova", "krt_rocket")).block()!!
        val wallet = raceService.wallet(f.course, f.owner).block()!!
        // The finish above was a module race; the course-wide list needs a course-wide result.
        f.seedResults(1, 1)
        val here = raceService.leaderboard(f.course, null, f.owner).block()!!
        val moduleBoard = raceService.leaderboard(f.course, f.module, f.owner).block()!!
        val there = raceService.leaderboard(other, null, f.owner).block()!!

        assertEquals(RaceLook("chr_nova", "krt_rocket"), saved)
        assertEquals(10, wallet.gold)
        assertEquals(RaceLook("chr_nova", "krt_rocket"), wallet.look)
        assertEquals(RaceLook("chr_nova", "krt_rocket"), here.mine!!.appearance)
        assertEquals(RaceLook("chr_nova", "krt_rocket"), here.rows.single().appearance)
        assertEquals(RaceLook("chr_nova", "krt_rocket"), moduleBoard.mine!!.appearance)
        assertNull(there.mine!!.appearance)
        assertNull(there.rows.single().appearance)
        assertNull(raceService.wallet(other, f.owner).block()!!.look)
    }

    @Test
    fun `a second save changes the one row's look and stamp`() {
        val f = Fixture()
        raceService.saveLook(f.course, f.owner, SaveLookRequest("chr_bolt", "krt_classic")).block()
        jdbc.update("UPDATE race_garages SET updated_at = 1 WHERE user_id = ? AND course_id = ?", f.owner, f.course)

        val saved = raceService.saveLook(f.course, f.owner, SaveLookRequest("chr_pip", "krt_tank")).block()!!

        assertEquals(RaceLook("chr_pip", "krt_tank"), saved)
        val rows = jdbc.queryForList("SELECT look::text AS look, updated_at FROM race_garages WHERE user_id = ?", f.owner)
        assertEquals(1, rows.size)
        assertEquals("""{"kartId": "krt_tank", "characterId": "chr_pip"}""", rows[0]["look"])
        assertTrue((rows[0]["updated_at"] as Long) > 1)
    }

    @Test
    fun `a look that is not a starter, or from someone not enrolled, writes nothing`() {
        val f = Fixture()

        assertThrows(BadRequestException::class.java) {
            raceService.saveLook(f.course, f.owner, SaveLookRequest("chr_bones", "krt_classic")).block()
        }
        assertThrows(UnauthorizedException::class.java) {
            raceService.saveLook(f.course, f.stranger, SaveLookRequest("chr_bolt", "krt_classic")).block()
        }
        assertThrows(UnauthorizedException::class.java) { raceService.wallet(f.course, f.stranger).block() }

        assertEquals(0, jdbc.queryForObject(
            "SELECT count(*) FROM race_garages WHERE user_id IN (?, ?)", Int::class.java, f.owner, f.stranger
        ))
    }

    // ---- Lucky Draw ----

    /** Gives the owner [gold] in the fixture's course. */
    private fun Fixture.fund(gold: Int, courseId: String = course) {
        jdbc.update("INSERT INTO game_wallets (user_id, course_id, game, gold, updated_at) VALUES (?, ?, 'lightning-kart', ?, 0)", owner, courseId, gold)
    }

    private fun Fixture.walletIn(courseId: String): Int? = jdbc.queryForList(
        "SELECT gold FROM game_wallets WHERE user_id = ? AND course_id = ? AND game = 'lightning-kart'", Int::class.java, owner, courseId
    ).singleOrNull()

    private fun Fixture.counters(): List<Int> = jdbc.queryForList(
        "SELECT character_since_rare, character_since_legendary, kart_since_rare, kart_since_legendary FROM race_garages WHERE user_id = ? AND course_id = ?",
        owner, course
    ).single().values.map { (it as Number).toInt() }

    private fun Fixture.itemsIn(courseId: String = course): List<String> = jdbc.queryForList(
        "SELECT item_id FROM race_items WHERE user_id = ? AND course_id = ? ORDER BY item_id", String::class.java, owner, courseId
    )

    private fun Fixture.drawRows(): Int =
        jdbc.queryForObject("SELECT count(*) FROM race_draws WHERE user_id = ?", Int::class.java, owner)!!

    private fun commonRolls(draws: Int, pick: Int = 0) = Rolls(*IntArray(draws * 2) { if (it % 2 == 0) 9_999 else pick })

    @Test
    fun `a look saved leaves the four counts as they were, and a draw leaves the look as it was`() {
        val f = Fixture()
        jdbc.update(
            "INSERT INTO race_garages (user_id, course_id, look, updated_at, character_since_rare, character_since_legendary, kart_since_rare, kart_since_legendary) " +
                "VALUES (?, ?, NULL, 1, 3, 30, 7, 70)",
            f.owner, f.course
        )

        raceService.saveLook(f.course, f.owner, SaveLookRequest("chr_nova", "krt_rocket")).block()
        assertEquals(listOf(3, 30, 7, 70), f.counters())

        val stampedAt = jdbc.queryForObject("SELECT updated_at FROM race_garages WHERE user_id = ?", Long::class.java, f.owner)
        f.fund(100)
        serviceWith(java.time.Clock.systemUTC(), random = commonRolls(1)).draw(f.course, f.owner, DrawRequest("kart", 1)).block()

        assertEquals(listOf(3, 30, 8, 71), f.counters())
        assertEquals(RaceLook("chr_nova", "krt_rocket"), raceService.wallet(f.course, f.owner).block()!!.look)
        assertEquals(stampedAt, jdbc.queryForObject("SELECT updated_at FROM race_garages WHERE user_id = ?", Long::class.java, f.owner))
    }

    @Test
    fun `too little gold changes nothing, with a wallet row or without one`() {
        val f = Fixture()

        val none = assertThrows(BadRequestException::class.java) { raceService.draw(f.course, f.owner, DrawRequest("character", 1)).block() }
        assertEquals("You need 100 gold for this draw and have 0.", none.message)
        assertNull(f.wallet(), "the wallet row the lock made rolled back")

        f.fund(899)
        val short = assertThrows(BadRequestException::class.java) { raceService.draw(f.course, f.owner, DrawRequest("character", 10)).block() }
        assertEquals("You need 900 gold for this draw and have 899.", short.message)

        assertEquals(899, f.wallet())
        assertEquals(0L, f.walletUpdatedAt())
        assertEquals(0, jdbc.queryForObject("SELECT count(*) FROM race_garages WHERE user_id = ?", Int::class.java, f.owner))
        assertEquals(emptyList<String>(), f.itemsIn())
        assertEquals(0, f.drawRows())
    }

    @Test
    fun `a ten-draw costs 900, grants an item drawn twice once and refunds it after, and the wallet shows it all`() {
        val f = Fixture()
        f.fund(1000)
        // Nine Commons of the first kart, then the guaranteed Rare, also the first of its tier.
        val reply: DrawResponse = serviceWith(java.time.Clock.systemUTC(), random = commonRolls(10))
            .draw(f.course, f.owner, DrawRequest("kart", 10)).block()!!

        assertEquals(List(9) { "krt_sunny" } + "krt_bumble", reply.results.map { it.itemId })
        assertEquals(List(9) { "common" } + "rare", reply.results.map { it.tier })
        assertEquals(listOf(true) + List(8) { false } + true, reply.results.map { it.isNew })
        assertEquals(listOf(0) + List(8) { 10 } + 0, reply.results.map { it.refund })
        // 1000 less 900, plus 8 refunds of 10.
        assertEquals(180, reply.gold)
        assertEquals(180, f.wallet())
        assertEquals(10 to 80, reply.untilRare to reply.untilLegendary)

        assertEquals(listOf("krt_bumble", "krt_sunny"), f.itemsIn())
        assertEquals(10, f.drawRows())
        assertEquals(
            listOf(false) + List(8) { true } + false,
            jdbc.queryForList("SELECT duplicate FROM race_draws WHERE user_id = ? ORDER BY id COLLATE \"C\"", Boolean::class.java, f.owner),
            "the rows' ids follow the order drawn"
        )
        assertEquals(listOf(0, 0, 0, 10), f.counters())

        val wallet = raceService.wallet(f.course, f.owner).block()!!
        assertEquals(180, wallet.gold)
        assertTrue(wallet.owned.containsAll(listOf("chr_bolt", "krt_tank", "krt_sunny", "krt_bumble")))
        assertEquals(9, wallet.owned.size)
        assertEquals(10 to 80, wallet.draws.kart.untilRare to wallet.draws.kart.untilLegendary)
        assertEquals(10 to 90, wallet.draws.character.untilRare to wallet.draws.character.untilLegendary)
    }

    @Test
    fun `an item won in one course is not owned in another`() {
        val f = Fixture()
        val other = "crs_x${f.tag}"
        f.addCourse(other, "X${f.tag.take(6)}")
        f.fund(100)

        serviceWith(java.time.Clock.systemUTC(), random = commonRolls(1)).draw(f.course, f.owner, DrawRequest("character", 1)).block()

        assertEquals(listOf("chr_ember"), f.itemsIn())
        assertEquals(emptyList<String>(), f.itemsIn(other))
        assertTrue("chr_ember" in raceService.wallet(f.course, f.owner).block()!!.owned)
        assertFalse("chr_ember" in raceService.wallet(other, f.owner).block()!!.owned)
        assertEquals("That character is not one of yours.", assertThrows(BadRequestException::class.java) {
            raceService.saveLook(other, f.owner, SaveLookRequest("chr_ember", "krt_classic")).block()
        }.message)
        assertEquals(RaceLook("chr_ember", "krt_classic"), raceService.saveLook(f.course, f.owner, SaveLookRequest("chr_ember", "krt_classic")).block())
    }

    @Test
    fun `an unowned look is refused and a starter look is accepted`() {
        val f = Fixture()

        assertEquals("That kart is not one of yours.", assertThrows(BadRequestException::class.java) {
            raceService.saveLook(f.course, f.owner, SaveLookRequest("chr_pip", "krt_boneshaker")).block()
        }.message)
        assertEquals("That character is not one of yours.", assertThrows(BadRequestException::class.java) {
            raceService.saveLook(f.course, f.owner, SaveLookRequest("chr_nobody", "krt_tank")).block()
        }.message)
        assertEquals(0, jdbc.queryForObject("SELECT count(*) FROM race_garages WHERE user_id = ?", Int::class.java, f.owner))

        assertEquals(RaceLook("chr_pip", "krt_tank"), raceService.saveLook(f.course, f.owner, SaveLookRequest("chr_pip", "krt_tank")).block())
    }

    @Test
    fun `two draws sent at once with gold for one leave one refused`() {
        val f = Fixture()
        f.fund(100)
        // Every read of the random source waits, so the first draw holds the wallet lock a while after
        // reading the balance: without the lock both would read 100 and both would draw.
        val slow = object : java.util.Random() {
            override fun nextInt(bound: Int): Int {
                Thread.sleep(300)
                return if (bound == RaceProperties.Draw.CHANCE_SCALE) 9_999 else 0
            }
        }
        val service = serviceWith(java.time.Clock.systemUTC(), random = slow)
        val start = CountDownLatch(1)
        val pool = Executors.newFixedThreadPool(2)

        val draws = List(2) {
            pool.submit<Any> {
                start.await()
                runCatching { service.draw(f.course, f.owner, DrawRequest("character", 1)).block()!! }
                    .getOrElse { it }
            }
        }
        start.countDown()
        val outcomes = draws.map { it.get(30, TimeUnit.SECONDS) }
        pool.shutdown()

        val drawn = outcomes.filterIsInstance<DrawResponse>()
        val refused = outcomes.filterIsInstance<BadRequestException>()
        assertEquals(1, drawn.size, "outcomes: $outcomes")
        assertEquals(1, refused.size, "outcomes: $outcomes")
        assertEquals("You need 100 gold for this draw and have 0.", refused.single().message)
        assertEquals(0, drawn.single().gold)
        assertEquals(0, f.wallet())
        assertEquals(1, f.drawRows())
        assertEquals(listOf("chr_ember"), f.itemsIn())
        assertEquals(listOf(1, 1, 0, 0), f.counters())
    }

    @Test
    fun `two draws sent at once in one tab with gold for both run one after the other`() {
        val f = Fixture()
        f.fund(200)
        // As above, each read of the random source waits inside the transaction, after the lock: the
        // second draw sends its reads while the first still holds the lock with its writes uncommitted.
        // Read before the lock, the second would see counts of 0 and no items, and grant the same item again.
        val slow = object : java.util.Random() {
            override fun nextInt(bound: Int): Int {
                Thread.sleep(300)
                return if (bound == RaceProperties.Draw.CHANCE_SCALE) 9_999 else 0
            }
        }
        val service = serviceWith(java.time.Clock.systemUTC(), random = slow)
        val start = CountDownLatch(1)
        val pool = Executors.newFixedThreadPool(2)

        val draws = List(2) {
            pool.submit<Any> {
                start.await()
                runCatching { service.draw(f.course, f.owner, DrawRequest("character", 1)).block()!! }
                    .getOrElse { it }
            }
        }
        start.countDown()
        val outcomes = draws.map { it.get(30, TimeUnit.SECONDS) }
        pool.shutdown()

        val drawn = outcomes.filterIsInstance<DrawResponse>()
        assertEquals(2, drawn.size, "outcomes: $outcomes")
        val (first, second) = drawn.sortedByDescending { it.gold }
        // The same first Common twice in a row: new, then 10 gold.
        assertEquals(listOf(true to 0), first.results.map { it.isNew to it.refund })
        assertEquals(listOf(false to 10), second.results.map { it.isNew to it.refund })
        assertEquals(100, first.gold)
        assertEquals(200 - 2 * 100 + 10, second.gold)
        assertEquals(10, f.wallet())
        assertEquals(listOf(2, 2, 0, 0), f.counters())
        assertEquals(8 to 88, second.untilRare to second.untilLegendary)
        assertEquals(2, f.drawRows())
        assertEquals(listOf("chr_ember"), f.itemsIn())
    }

    // ---- the bank's own calls ----

    @Test
    fun `an Add leaves every other question as it was and lands after the last`() {
        val f = Fixture()
        val before = f.rows()

        val added = f.add("New one?", "New two?")

        assertEquals(listOf("New one?", "New two?"), added.map { it.content })
        assertEquals(listOf(3, 4), added.map { it.orderIndex })
        val after = f.rows()
        assertEquals(5, after.size)
        assertEquals(before, after.filterKeys { it in before })
        assertEquals(listOf("rqn_0${f.tag}", "rqn_1${f.tag}", "rqn_2${f.tag}") + added.map { it.id }, f.bank().map { it.id })
    }

    @Test
    fun `a delete hides exactly one question and keeps its row`() {
        val f = Fixture()
        val target = "rqn_1${f.tag}"
        val before = f.rows()

        f.delete(target)

        val after = f.rows()
        assertEquals(before.keys, after.keys)
        assertEquals(before - target, after - target)
        assertTrue(f.deletedAt(target) != null)
        assertEquals(listOf("rqn_0${f.tag}", "rqn_2${f.tag}"), f.bank().map { it.id })
    }

    @Test
    fun `a second delete of the same question is a 404 and changes nothing`() {
        val f = Fixture()
        val target = "rqn_1${f.tag}"
        f.delete(target)
        val before = f.rows()

        val again = assertThrows(ResourceNotFoundException::class.java) { f.delete(target) }

        assertEquals("That question is not in this course's game questions.", again.message)
        assertEquals(before, f.rows())
    }

    @Test
    fun `two Adds sent at once keep both batches, each in its own order, and every earlier question`() {
        val f = Fixture()
        val before = f.rows()
        val start = CountDownLatch(1)
        val pool = Executors.newFixedThreadPool(2)

        val adds = listOf("A", "B").map { batch ->
            pool.submit<List<RaceQuestionResponse>> {
                start.await()
                f.add("$batch 1", "$batch 2", "$batch 3")
            }
        }
        start.countDown()
        val replies = adds.map { it.get(30, TimeUnit.SECONDS) }
        pool.shutdown()

        val bank = f.bank()
        assertEquals(9, bank.size)
        assertEquals(before, f.rows().filterKeys { it in before })
        assertEquals(setOf("A 1", "A 2", "A 3", "B 1", "B 2", "B 3"), bank.drop(3).map { it.content }.toSet())
        assertEquals(replies.flatten().map { it.id }.toSet(), bank.drop(3).map { it.id }.toSet())
        for (reply in replies) {
            val ids = reply.map { it.id }
            assertEquals(ids, bank.map { it.id }.filter { it in ids })
        }
    }

    @Test
    fun `a change keeps the id and the place and touches no other question`() {
        val f = Fixture()
        val target = "rqn_2${f.tag}"
        val before = f.rows()

        val changed = f.change(target, "Changed?")

        assertEquals(target, changed.id)
        assertEquals(2, changed.orderIndex)
        assertEquals(before - target, f.rows() - target)
        val listed = f.bank().single { it.id == target }
        assertEquals("Changed?", listed.content)
        assertEquals(listOf("one", "two", "three", "four"), listed.options)
        assertEquals(3, listed.correctIndex)
        assertEquals(2, listed.orderIndex)
        assertEquals(listed.updatedAt, changed.updatedAt)
    }

    @Test
    fun `a deleted question cannot be changed back into the bank`() {
        val f = Fixture()
        val target = "rqn_2${f.tag}"
        f.delete(target)
        val before = f.rows()

        assertThrows(ResourceNotFoundException::class.java) { f.change(target, "Back?") }

        assertEquals(before, f.rows())
        assertTrue(f.deletedAt(target) != null)
    }

    @Test
    fun `an Add and a change store the text and every option trimmed`() {
        val f = Fixture()
        val text = "t".repeat(1000)
        fun storedRow(id: String) = jdbc.queryForMap("SELECT content, options::text AS options FROM race_questions WHERE id = ?", id)

        val added = raceService.addQuestions(
            f.course, f.owner,
            AddGameQuestionsRequest(f.module, listOf(GameQuestionDraft("  $text" + " ".repeat(100_000), listOf(" yes ", "no\n"), 0)))
        ).collectList().block()!!.single()

        val addedRow = storedRow(added.id)
        assertEquals(text, addedRow["content"])
        assertEquals(1000, (addedRow["content"] as String).length)
        assertEquals(listOf("yes", "no"), f.bank().single { it.id == added.id }.options)
        assertEquals(text, added.content)

        val target = "rqn_1${f.tag}"
        val changed = raceService.changeQuestion(
            f.course, target, f.owner, ChangeGameQuestionRequest(f.module, "  Changed?  ", listOf("  one", "two  "), 1)
        ).block()!!

        assertEquals("Changed?", storedRow(target)["content"])
        assertEquals(listOf("one", "two"), f.bank().single { it.id == target }.options)
        assertEquals("Changed?", changed.content)
        assertEquals(listOf("one", "two"), changed.options)
    }

    @Test
    fun `a change that waits on a delete of the same question finds it gone and does not bring it back`() {
        val f = Fixture()
        val target = "rqn_1${f.tag}"
        val pool = Executors.newSingleThreadExecutor()
        // A delete under way: the row is hidden and locked, not yet committed. Read without a lock, the
        // change would see the row shown, wait at its write, then write `deleted_at` back to null.
        val outcome = dataSource.connection.use { held ->
            held.autoCommit = false
            held.prepareStatement("UPDATE race_questions SET deleted_at = 1 WHERE id = ?").use {
                it.setString(1, target)
                it.executeUpdate()
            }
            val change = pool.submit<Any> { runCatching { f.change(target, "Back?") }.getOrElse { it } }
            Thread.sleep(500)
            held.commit()
            change.get(30, TimeUnit.SECONDS)
        }
        pool.shutdown()

        assertTrue(outcome is ResourceNotFoundException, "outcome: $outcome")
        assertEquals(1L, f.deletedAt(target))
        assertEquals("Q", jdbc.queryForObject("SELECT content FROM race_questions WHERE id = ?", String::class.java, target))
    }

    @Test
    fun `a question of course A is not found, changed or deleted through course B's address, even by a teacher of both`() {
        val f = Fixture()
        val other = "crs_b${f.tag}"
        val otherModule = "mod_b${f.tag}"
        f.addCourse(other, "B${f.tag.take(7)}")
        val now = System.currentTimeMillis()
        jdbc.update("INSERT INTO modules (id, course_id, title, order_index, created_at, updated_at) VALUES (?, ?, 'M', 0, ?, ?)", otherModule, other, now, now)
        val target = "rqn_0${f.tag}"
        val before = f.rows()

        assertThrows(ResourceNotFoundException::class.java) { f.change(target, "Moved?", courseId = other, moduleId = otherModule) }
        assertThrows(ResourceNotFoundException::class.java) { f.delete(target, courseId = other) }

        assertTrue(f.bank(other).isEmpty())
        assertEquals(before, f.rows())
        assertTrue(f.rows(other).isEmpty())
    }

    @Test
    fun `someone not teaching the course cannot add, change or delete, and the bank stays as it was`() {
        val f = Fixture()
        val before = f.rows()

        assertThrows(UnauthorizedException::class.java) { f.add("Mine?", user = f.stranger) }
        assertThrows(UnauthorizedException::class.java) { f.change("rqn_0${f.tag}", "Mine?", user = f.stranger) }
        assertThrows(UnauthorizedException::class.java) { f.delete("rqn_0${f.tag}", user = f.stranger) }

        assertEquals(before, f.rows())
    }

    // ---- the bank a page at a time, and its counts ----

    /**
     * A second course of the fixture's owner, [paged], with 45 shown questions over three modules: six
     * share each `order_index` and every other one shares a `created_at`, and ids do not follow insertion
     * order. One hidden question sits among them. The fixture's own course gets more questions with the
     * same places and times: none may show. [student] is an active learner of [paged] only.
     */
    private inner class PagedBank(val f: Fixture = Fixture()) {
        val paged = "crs_p${f.tag}"
        val student = "usr_l${f.tag}"
        val modules = (0 until 3).map { "mod_p$it${f.tag}" }
        val base = 1_700_000_000_000L
        /** Every shown question of [paged], as (id, module), in the list's order. */
        val expected: List<Pair<String, String>>
        val hidden = "rqn_${f.tag}_hid"

        init {
            val now = System.currentTimeMillis()
            f.addCourse(paged, "P${f.tag.take(7)}")
            modules.forEachIndexed { i, m ->
                jdbc.update("INSERT INTO modules (id, course_id, title, order_index, created_at, updated_at) VALUES (?, ?, 'M', ?, ?, ?)", m, paged, i, now, now)
            }
            jdbc.update(
                "INSERT INTO users (id, username, name, email_verified, status, created_at, updated_at) VALUES (?, ?, ?, true, 'ACTIVE', ?, ?)",
                student, student, student, now, now
            )
            jdbc.update(
                "INSERT INTO enrollments (id, course_id, user_id, role, status, joined_at, created_at, updated_at) VALUES (?, ?, ?, 'LEARNER', 'ACTIVE', ?, ?, ?)",
                "enr_l${f.tag}", paged, student, now, now, now
            )
            data class Row(val id: String, val module: String, val order: Int, val created: Long)
            val rows = (0 until 45).map { i ->
                Row("rqn_${f.tag}_%02d".format((i * 17) % 45), modules[i % 3], i / 6, base + i % 2)
            }
            rows.forEach { insert(it.id, paged, it.module, it.order, it.created, null) }
            insert(hidden, paged, modules[0], 0, base, base + 5)
            repeat(4) { insert("rqn_${f.tag}_x$it", f.course, f.module, it, base, null) }
            expected = rows.sortedWith(compareBy<Row>({ it.order }, { it.created }, { it.id })).map { it.id to it.module }
        }

        fun insert(id: String, course: String, module: String, order: Int, created: Long, deletedAt: Long?) {
            jdbc.update(
                "INSERT INTO race_questions (id, course_id, module_id, content, options, correct_index, order_index, created_at, updated_at, deleted_at) " +
                    "VALUES (?, ?, ?, 'Q', CAST(? AS jsonb), 1, ?, ?, ?, ?)",
                id, course, module, """[{"text":"a"},{"text":"b"},{"text":"c"}]""", order, created, created, deletedAt
            )
        }

        fun page(limit: Int, cursor: String? = null, moduleId: String? = null, user: String = f.owner) =
            raceService.pageQuestions(paged, user, limit.toString(), cursor, moduleId).block()!!

        /** Every page of [moduleId] (null for the whole course) at [limit], each checked for its size. */
        fun walk(limit: Int, moduleId: String? = null): List<RaceQuestionResponse> {
            val seen = mutableListOf<RaceQuestionResponse>()
            var cursor: String? = null
            do {
                val page = page(limit, cursor, moduleId)
                assertTrue(page.items.size <= limit)
                if (page.nextCursor != null) assertEquals(limit, page.items.size)
                seen += page.items
                cursor = page.nextCursor
                assertTrue(seen.size <= 100, "the walk does not end")
            } while (cursor != null)
            return seen
        }
    }

    @Test
    fun `every page of the whole course at 20 and at 7 gives each shown question once, in the list's order`() {
        val b = PagedBank()
        val all = b.expected.map { it.first }
        for (limit in listOf(20, 7)) {
            val walked = b.walk(limit)
            assertEquals(all, walked.map { it.id }, "at $limit")
            assertTrue(walked.all { it.courseId == b.paged })
        }
        assertFalse(all.contains(b.hidden))
        // What the pages hold is what the table holds as shown: compare with a direct read.
        val stored = jdbc.queryForList(
            "SELECT id FROM race_questions WHERE course_id = ? AND deleted_at IS NULL", String::class.java, b.paged
        )
        assertEquals(all.sorted(), stored.sorted(), "the pages and the table hold the same rows")
    }

    @Test
    fun `every page of one module at 7 gives that module's questions once, in order, and a blank module means the course`() {
        val b = PagedBank()
        val module = b.modules[0]
        assertEquals(b.expected.filter { it.second == module }.map { it.first }, b.walk(7, module).map { it.id })
        assertEquals(15, b.walk(7, module).size)
        assertEquals(b.expected.take(7).map { it.first }, b.page(7, moduleId = "  ").items.map { it.id })
    }

    @Test
    fun `a module of another course, or none at all, gives an empty page and no marker`() {
        val b = PagedBank()
        for (module in listOf(b.f.module, "mod_nope${b.f.tag}")) {
            val page = b.page(20, moduleId = module)
            assertTrue(page.items.isEmpty(), module)
            assertNull(page.nextCursor)
        }
    }

    @Test
    fun `the counts equal the shown rows of each module and their total, and the hidden question is not counted`() {
        val b = PagedBank()
        val counts = raceService.countQuestions(b.paged, b.student).block()!!
        assertEquals(45L, counts.total)
        assertEquals(b.modules.sorted().map { it to 15L }, counts.modules.map { it.moduleId to it.count })
        assertEquals(counts.total, counts.modules.sumOf { it.count })

        val fixtureCounts = raceService.countQuestions(b.f.course, b.f.owner).block()!!
        assertEquals(listOf(b.f.module to 7L), fixtureCounts.modules.map { it.moduleId to it.count })
    }

    @Test
    fun `someone outside the course is refused the page and the counts`() {
        val b = PagedBank()
        assertThrows(UnauthorizedException::class.java) { b.page(20, user = b.f.stranger) }
        assertThrows(UnauthorizedException::class.java) { raceService.countQuestions(b.paged, b.f.stranger).block() }
    }

    @Test
    fun `a student's page carries no options and no key on any row, and the teacher's carries both`() {
        val b = PagedBank()
        val forStudent = b.page(100, user = b.student)
        val forTeacher = b.page(100)

        assertEquals(45, forStudent.items.size)
        forStudent.items.forEach {
            assertTrue(it.options.isEmpty(), it.id)
            assertNull(it.correctIndex, it.id)
        }
        assertEquals(b.expected.map { it.first }, forStudent.items.map { it.id })
        forTeacher.items.forEach {
            assertEquals(listOf("a", "b", "c"), it.options)
            assertEquals(1, it.correctIndex)
        }
    }

    @Test
    fun `the settings hold the seven starters of the game's catalogue`() {
        assertEquals(
            listOf("chr_bolt", "chr_nova", "chr_pip", "chr_rex", "krt_classic", "krt_rocket", "krt_tank"),
            properties.items.filter { it.tier == RaceProperties.Item.Tier.STARTER }.map { it.id }.sorted()
        )
        assertTrue(properties.isStarter(RaceProperties.Item.Kind.CHARACTER, "chr_rex"))
        assertFalse(properties.isStarter(RaceProperties.Item.Kind.CHARACTER, "krt_tank"))
    }
}
