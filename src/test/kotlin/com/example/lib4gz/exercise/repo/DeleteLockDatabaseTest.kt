package com.example.lib4gz.exercise.repo

import com.example.lib4gz.MigrationCheckGuard
import com.example.lib4gz.auth.job.RefreshTokenCleanupJob
import com.example.lib4gz.auth.job.RegistrationCleanupJob
import com.example.lib4gz.board.FakeObjectStorage
import com.example.lib4gz.board.job.BoardAttachmentSweepJob
import com.example.lib4gz.common.exception.ResourceNotFoundException
import com.example.lib4gz.common.notification.inbox.InboxCleanupJob
import com.example.lib4gz.courses.service.CourseService
import com.example.lib4gz.courses.service.LessonService
import com.example.lib4gz.courses.service.ModuleService
import com.example.lib4gz.exercise.job.AttachmentSweepJob
import com.example.lib4gz.exercise.model.payload.AnswerRequest
import com.example.lib4gz.exercise.model.payload.CreateQuestionItem
import com.example.lib4gz.exercise.model.payload.CreateQuestionsRequest
import com.example.lib4gz.exercise.model.payload.CreateSubmissionRequest
import com.example.lib4gz.exercise.model.payload.QuestionAction
import com.example.lib4gz.exercise.model.payload.UpdateExerciseRequest
import com.example.lib4gz.exercise.model.payload.UpdateQuestionItem
import com.example.lib4gz.exercise.model.payload.UpdateQuestionsRequest
import com.example.lib4gz.exercise.service.ExerciseService
import com.example.lib4gz.exercise.service.QuestionService
import com.example.lib4gz.exercise.service.SubmissionService
import jakarta.persistence.EntityManager
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import org.junit.jupiter.params.provider.ValueSource
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.test.context.TestConfiguration
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Import
import org.springframework.context.annotation.Primary
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.test.context.bean.override.mockito.MockitoBean
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.support.TransactionCallback
import org.springframework.transaction.support.TransactionTemplate
import java.sql.Connection
import java.sql.SQLException
import java.time.Duration
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicReference
import javax.sql.DataSource

/** One transaction stopped just before its commit, everything written and every lock held, until [release]. */
class HeldTransaction {
    val reached = CountDownLatch(1)
    val release = CountDownLatch(1)
    @Volatile var pid = 0
}

/** The application's own template, for every service of the context. It holds the first transaction begun after [holdNext]. */
class HoldingTransactionTemplate(manager: PlatformTransactionManager, private val entityManager: EntityManager) :
    TransactionTemplate(manager) {
    private val next = AtomicReference<HeldTransaction?>()

    fun holdNext() = HeldTransaction().also(next::set)

    override fun <T : Any?> execute(action: TransactionCallback<T>): T? {
        val held = next.getAndSet(null) ?: return super.execute(action)
        return super.execute { status ->
            val result = action.doInTransaction(status)
            entityManager.flush()
            held.pid = (entityManager.createNativeQuery("SELECT pg_backend_pid()").singleResult as Number).toInt()
            held.reached.countDown()
            check(held.release.await(60, TimeUnit.SECONDS)) { "never released" }
            result
        }
    }
}

/**
 * The four deletes against the writes of an exercise and its questions, on two connections of a real
 * Postgres: each delete takes the rows of the exercises it hides, in id order, before it writes a question.
 * Runs only inside the migration check, and only when the resolved datasource is on localhost: it writes
 * rows. Each test makes its own.
 *
 * A crossing is held open by the database, not by timing: the first write stops just before its commit
 * until Postgres names it as what the second one waits for. The statement the second waited in tells
 * whether it had written anything by then.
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
class DeleteLockDatabaseTest {

    @TestConfiguration(proxyBeanMethods = false)
    class Holding {
        @Bean
        fun transactionTemplate(manager: PlatformTransactionManager, entityManager: EntityManager) =
            HoldingTransactionTemplate(manager, entityManager)

        /** `BoardDatabaseTest` runs in this context too, and its board keeps pictures. Never the real bucket. */
        @Bean
        @Primary
        fun fakeStorage() = FakeObjectStorage()
    }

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

    @Autowired private lateinit var transactions: HoldingTransactionTemplate
    @Autowired private lateinit var exerciseService: ExerciseService
    @Autowired private lateinit var questionService: QuestionService
    @Autowired private lateinit var submissionService: SubmissionService
    @Autowired private lateinit var lessonService: LessonService
    @Autowired private lateinit var moduleService: ModuleService
    @Autowired private lateinit var courseService: CourseService
    @Autowired private lateinit var jdbc: JdbcTemplate
    @Autowired private lateinit var dataSource: DataSource

    @BeforeEach
    fun onlyOnThisMachine() {
        assumeTrue(MigrationCheckGuard.isLocal(MigrationCheckGuard.urlOf(dataSource)))
    }

    /**
     * Two courses of one teacher. The first: modules m1 and m2; m1 holds lessons l1 and l2; l1 holds
     * exercises e1 and e2, l2 holds e3; m2's lesson l3 holds e4. The second course's lesson l5 holds e5.
     * Every exercise has two questions and one deleted long ago, and l1 holds e0, deleted long ago with its
     * questions. The exercises are stored in the opposite order of their ids. The student is in both courses.
     */
    private inner class Tree(private val type: String = "TEXT_ANSWER") {
        val tag = UUID.randomUUID().toString().take(8)
        val teacher = "usr_t$tag"
        val student = "usr_s$tag"

        fun ex(name: String) = "exc_$name$tag"
        fun question(name: String, n: Int = 1) = "qst_${name}_$n$tag"

        init {
            for (user in listOf(teacher, student)) {
                jdbc.update(
                    "INSERT INTO users (id, username, name, email, email_verified, status, created_at, updated_at) VALUES (?, ?, 'U', ?, true, 'ACTIVE', 1, 1)",
                    user, user, "$user@school.test"
                )
            }
            for (c in listOf("a", "b")) {
                jdbc.update(
                    "INSERT INTO courses (id, code, title, visibility, created_by, settings, created_at, updated_at) " +
                        "VALUES (?, ?, 'C', 'PRIVATE', ?, '{}', 1, 1)",
                    "crs_$c$tag", "$c$tag", teacher
                )
                jdbc.update(
                    "INSERT INTO enrollments (id, course_id, user_id, role, status, joined_at, created_at, updated_at) " +
                        "VALUES (?, ?, ?, 'LEARNER', 'ACTIVE', 1, 1, 1)",
                    "enr_$c$tag", "crs_$c$tag", student
                )
            }
            for ((m, c) in listOf("m1" to "a", "m2" to "a", "m5" to "b")) module(m, c)
            for ((l, m) in listOf("l1" to "m1", "l2" to "m1", "l3" to "m2", "l5" to "m5")) lesson(l, m)
            for ((e, l) in listOf("e5" to "l5", "e4" to "l3", "e3" to "l2", "e2" to "l1", "e1" to "l1", "e0" to "l1")) exercise(e, l)
            jdbc.update("UPDATE exercises SET deleted_at = $LONG_AGO WHERE id = ?", ex("e0"))
            jdbc.update("UPDATE questions SET deleted_at = $LONG_AGO WHERE exercise_id = ?", ex("e0"))
        }

        fun module(name: String, course: String) = jdbc.update(
            "INSERT INTO modules (id, course_id, title, order_index, created_at, updated_at) VALUES (?, ?, 'M', 0, 1, 1)",
            "mod_$name$tag", "crs_$course$tag"
        )

        fun lesson(name: String, module: String) = jdbc.update(
            "INSERT INTO lessons (id, module_id, title, order_index, created_at, updated_at) VALUES (?, ?, 'L', 0, 1, 1)",
            "les_$name$tag", "mod_$module$tag"
        )

        fun exercise(name: String, lesson: String) {
            jdbc.update(
                "INSERT INTO exercises (id, lesson_id, title, type, settings, order_index, created_at, updated_at) VALUES (?, ?, 'Q', ?, '{}', 0, 1, 1)",
                ex(name), "les_$lesson$tag", type
            )
            for (n in 1..3) {
                jdbc.update(
                    "INSERT INTO questions (id, exercise_id, content, meta, visibility, order_index, created_at, updated_at, deleted_at) VALUES (?, ?, 'Q', '{}', 'VISIBLE', ?, 1, 1, ?)",
                    question(name, n), ex(name), n, if (n == 3) LONG_AGO else null
                )
            }
        }

        /** Deletes e1, or the lesson, module or course that holds it, as the teacher does. */
        fun delete(kind: String) {
            when (kind) {
                "exercise" -> exerciseService.deleteExercise(ex("e1"), teacher)
                "lesson" -> lessonService.deleteLesson("les_l1$tag", teacher)
                "module" -> moduleService.deleteModule("mod_m1$tag", teacher)
                "course" -> courseService.deleteCourse("crs_a$tag", teacher)
                else -> error(kind)
            }.block(WAIT)
        }

        fun updateQuestion() {
            questionService.updateQuestions(
                ex("e1"), teacher,
                UpdateQuestionsRequest(listOf(UpdateQuestionItem(action = QuestionAction.UPDATE, questionId = question("e1"), content = "new")))
            ).block(WAIT)
        }

        fun createQuestion() {
            questionService.createQuestions(ex("e1"), teacher, CreateQuestionsRequest(listOf(CreateQuestionItem(content = "new"))))
                .collectList().block(WAIT)
        }

        fun rename() {
            exerciseService.updateExercise(ex("e1"), teacher, UpdateExerciseRequest(title = "new")).block(WAIT)
        }

        fun firstSave() {
            submissionService.createOrUpdateSubmission(
                ex("e1"), student, CreateSubmissionRequest(listOf(AnswerRequest(question("e1"), "text")))
            ).block(WAIT)
        }

        fun withDraft() = apply {
            jdbc.update(
                "INSERT INTO submissions (id, exercise_id, user_id, status, created_at, updated_at) VALUES (?, ?, ?, 'DRAFT', 1, 1)",
                "sub_$tag", ex("e1"), student
            )
        }

        fun handIn() {
            submissionService.submitForReview("sub_$tag", student).block(WAIT)
        }

        fun submissionStatus(): String =
            jdbc.queryForObject("SELECT status FROM submissions WHERE exercise_id = ? AND user_id = ?", String::class.java, ex("e1"), student)!!

        fun title(): String = jdbc.queryForObject("SELECT title FROM exercises WHERE id = ?", String::class.java, ex("e1"))!!
        fun content(): String = jdbc.queryForObject("SELECT content FROM questions WHERE id = ?", String::class.java, question("e1"))!!

        /** When each exercise and question of this tree was deleted, by id; null when it is not. */
        fun deletedAt(): Map<String, Long?> = jdbc.queryForList(
            "SELECT id, deleted_at FROM exercises WHERE id LIKE ? UNION ALL " +
                "SELECT q.id, q.deleted_at FROM questions q WHERE q.exercise_id LIKE ?", "%$tag", "%$tag"
        ).associate { it["id"] as String to it["deleted_at"] as Long? }

        /**
         * The delete of [kind] hid each of its exercises with every question still shown, at one time, and
         * nothing else: neither what lies outside it, nor again what was deleted before.
         */
        fun assertHidden(kind: String) {
            val rows = deletedAt()
            val times = mutableSetOf<Long?>()
            for (e in listOf("e1", "e2", "e3", "e4", "e5")) {
                val own = rows.filterKeys { it == ex(e) } +
                    jdbc.queryForList("SELECT id FROM questions WHERE exercise_id = ?", String::class.java, ex(e)).associateWith { rows[it] }
                assertEquals(LONG_AGO, own[question(e, 3)], "a question of $e deleted before")
                val now = (own - question(e, 3)).values
                if (e in SCOPE.getValue(kind)) times += now
                else assertTrue(now.all { it == null }, "$e lies outside: $own")
            }
            assertTrue(times.size == 1 && times.single()!! > LONG_AGO, "one time for the whole delete: $times")
            assertTrue(rows.filterKeys { it == ex("e0") || it.startsWith("qst_e0") }.values.all { it == LONG_AGO }, "deleted before: $rows")
        }
    }

    private class Crossing(val first: Result<Unit>, val second: Result<Unit>, val waitedIn: String) {
        fun assertBothEnded() = assertTrue(first.isSuccess && second.isSuccess, "$first $second")

        /** The delete, second, waited to take the exercises' rows: it had written no question. */
        fun assertDeleteWaitedForTheExercise() = assertWaited("for no key update")

        fun assertWaited(lock: String) =
            assertTrue(waitedIn.startsWith("select") && waitedIn.contains("from exercises") && waitedIn.contains(lock), "waited in: $waitedIn")

        /** The write, second, found the exercise deleted once it had its lock. */
        fun assertSecondNotFound() {
            assertTrue(first.isSuccess, "$first")
            assertTrue(second.exceptionOrNull() is ResourceNotFoundException, "$second")
        }
    }

    /** Runs [write] up to its commit, then [meanwhile], then lets it commit. Answers how it ended. */
    private fun holding(write: () -> Unit, meanwhile: (HeldTransaction) -> Unit): Result<Unit> {
        val held = transactions.holdNext()
        val end = CompletableFuture.supplyAsync { runCatching(write) }
        try {
            while (!held.reached.await(20, TimeUnit.MILLISECONDS)) {
                if (end.isDone) throw AssertionError("the first write never held", end.get().exceptionOrNull())
            }
            meanwhile(held)
        } finally {
            held.release.countDown()
        }
        return end.get(60, TimeUnit.SECONDS)
    }

    /** Holds [first] at its commit until Postgres shows [second] waiting for it, runs [whileWaiting], then lets both end. */
    private fun cross(first: () -> Unit, second: () -> Unit, whileWaiting: () -> Unit = {}): Crossing {
        lateinit var secondEnd: CompletableFuture<Result<Unit>>
        lateinit var waitedIn: String
        val firstEnd = holding(first) { held ->
            secondEnd = CompletableFuture.supplyAsync { runCatching(second) }
            waitedIn = awaitBlockedBy(held.pid, secondEnd)
            whileWaiting()
        }
        return Crossing(firstEnd, secondEnd.get(60, TimeUnit.SECONDS), waitedIn)
    }

    /** The statement some session waits in for a lock [pid] holds. Fails when [write] ends without having waited. */
    private fun awaitBlockedBy(pid: Int, write: CompletableFuture<*>): String {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(30)
        while (System.nanoTime() < deadline) {
            jdbc.queryForList("SELECT query FROM pg_stat_activity WHERE ? = ANY(pg_blocking_pids(pid))", String::class.java, pid)
                .firstOrNull()?.let { return it.lowercase() }
            if (write.isDone) throw AssertionError("the second write did not wait for the first: ${write.get()}")
            Thread.sleep(10)
        }
        throw AssertionError("nothing ever waited")
    }

    /** A transaction of the test's own, rolled back unless [block] commits it. */
    private fun <T> onConnection(block: (Connection) -> T): T = dataSource.connection.use { connection ->
        connection.autoCommit = false
        try {
            block(connection)
        } finally {
            connection.rollback()
            connection.autoCommit = true
        }
    }

    private fun Connection.pid(): Int =
        createStatement().use { s -> s.executeQuery("SELECT pg_backend_pid()").use { it.next(); it.getInt(1) } }

    /** Locks the rows [sql] names, and answers the first column of each. */
    private fun Connection.rows(sql: String, vararg ids: String): List<String> = prepareStatement(sql).use { statement ->
        statement.setArray(1, createArrayOf("text", ids))
        statement.executeQuery().use { rs -> buildList { while (rs.next()) add(rs.getString(1)) } }
    }

    /** [write] ends while another transaction is held open: it waited for none of its locks. */
    private fun endsWithoutWaiting(what: String, write: CompletableFuture<Result<Unit>>) {
        val end = try {
            write.get(10, TimeUnit.SECONDS)
        } catch (e: TimeoutException) {
            throw AssertionError("$what waited for a row it has no business with", e)
        }
        assertTrue(end.isSuccess, "$what: $end")
    }

    // A write of the exercise's questions and a delete, in both orders

    @ParameterizedTest
    @ValueSource(strings = ["exercise", "lesson", "module", "course"])
    fun `a delete waits for a question update before it writes a question`(kind: String) {
        val t = Tree()

        val crossing = cross({ t.updateQuestion() }, { t.delete(kind) })

        crossing.assertBothEnded()
        crossing.assertDeleteWaitedForTheExercise()
        assertEquals("new", t.content())
        t.assertHidden(kind)
    }

    @ParameterizedTest
    @ValueSource(strings = ["exercise", "lesson", "module", "course"])
    fun `a question update waits for a delete and is not found`(kind: String) {
        val t = Tree()

        val crossing = cross({ t.delete(kind) }, { t.updateQuestion() })

        crossing.assertSecondNotFound()
        crossing.assertWaited("for update")
        assertEquals("Q", t.content())
        t.assertHidden(kind)
    }

    @ParameterizedTest
    @ValueSource(strings = ["exercise", "lesson", "module", "course"])
    fun `a delete waits for a rename of an open answer before it writes its question`(kind: String) {
        val t = Tree("OPEN_ANSWER")

        val crossing = cross({ t.rename() }, { t.delete(kind) })

        crossing.assertBothEnded()
        crossing.assertDeleteWaitedForTheExercise()
        assertEquals(listOf("new", "new"), listOf(t.title(), t.content()))
        t.assertHidden(kind)
    }

    @ParameterizedTest
    @ValueSource(strings = ["exercise", "lesson", "module", "course"])
    fun `a rename of an open answer waits for a delete and is not found`(kind: String) {
        val t = Tree("OPEN_ANSWER")

        val crossing = cross({ t.delete(kind) }, { t.rename() })

        crossing.assertSecondNotFound()
        crossing.assertWaited("for update")
        assertEquals(listOf("Q", "Q"), listOf(t.title(), t.content()))
        t.assertHidden(kind)
    }

    @ParameterizedTest
    @ValueSource(strings = ["exercise", "lesson", "module", "course"])
    fun `a delete waits for new questions and hides them too`(kind: String) {
        val t = Tree()

        val crossing = cross({ t.createQuestion() }, { t.delete(kind) })

        crossing.assertBothEnded()
        crossing.assertDeleteWaitedForTheExercise()
        assertEquals(4, t.questionsOfE1())
        t.assertHidden(kind)
    }

    @ParameterizedTest
    @ValueSource(strings = ["exercise", "lesson", "module", "course"])
    fun `new questions wait for a delete and are not created`(kind: String) {
        val t = Tree()

        val crossing = cross({ t.delete(kind) }, { t.createQuestion() })

        crossing.assertSecondNotFound()
        crossing.assertWaited("for update")
        assertEquals(3, t.questionsOfE1())
        t.assertHidden(kind)
    }

    private fun Tree.questionsOfE1(): Int =
        jdbc.queryForObject("SELECT count(*) FROM questions WHERE exercise_id = ?", Int::class.java, ex("e1"))!!

    // A student's writes and a delete: the lock is no weaker and no stronger than this

    @ParameterizedTest
    @ValueSource(strings = ["exercise", "lesson", "module", "course"])
    fun `a hand-in of multiple choice and a delete wait for each other on the exercise`(kind: String) {
        val handInFirst = Tree("MULTIPLE_CHOICE").withDraft()
        val waiting = cross({ handInFirst.handIn() }, { handInFirst.delete(kind) })
        waiting.assertBothEnded()
        waiting.assertDeleteWaitedForTheExercise()
        assertEquals("SUBMITTED", handInFirst.submissionStatus())
        handInFirst.assertHidden(kind)

        val deleteFirst = Tree("MULTIPLE_CHOICE").withDraft()
        val refused = cross({ deleteFirst.delete(kind) }, { deleteFirst.handIn() })
        refused.assertSecondNotFound()
        refused.assertWaited("for share")
        assertEquals("DRAFT", deleteFirst.submissionStatus())
        deleteFirst.assertHidden(kind)
    }

    @ParameterizedTest
    @ValueSource(strings = ["exercise", "lesson", "module", "course"])
    fun `a student's first save of a text answer and a delete do not wait for each other`(kind: String) {
        val deleteFirst = Tree()
        val deleted = holding({ deleteFirst.delete(kind) }) {
            endsWithoutWaiting("the save", CompletableFuture.supplyAsync { runCatching { deleteFirst.firstSave() } })
        }
        assertTrue(deleted.isSuccess, "$deleted")
        assertEquals("DRAFT", deleteFirst.submissionStatus())
        deleteFirst.assertHidden(kind)

        val saveFirst = Tree()
        val saved = holding({ saveFirst.firstSave() }) {
            endsWithoutWaiting("the delete", CompletableFuture.supplyAsync { runCatching { saveFirst.delete(kind) } })
        }
        assertTrue(saved.isSuccess, "$saved")
        assertEquals("DRAFT", saveFirst.submissionStatus())
        saveFirst.assertHidden(kind)
    }

    // Which exercises, and in which order

    @ParameterizedTest
    @ValueSource(strings = ["exercise", "lesson", "module", "course"])
    fun `a delete neither locks nor hides an exercise outside it`(kind: String) {
        val t = Tree()
        val outside = (listOf("e0", "e1", "e2", "e3", "e4", "e5") - SCOPE.getValue(kind)).map(t::ex).toTypedArray()

        lateinit var end: CompletableFuture<Result<Unit>>
        onConnection { other ->
            assertEquals(outside.size, other.rows("SELECT id FROM exercises WHERE id = ANY(?) FOR UPDATE", *outside).size)
            other.rows("SELECT id FROM questions WHERE exercise_id = ANY(?) FOR UPDATE", *outside)
            end = CompletableFuture.supplyAsync { runCatching { t.delete(kind) } }
            endsWithoutWaiting("the delete", end)
        }

        t.assertHidden(kind)
    }

    @ParameterizedTest
    @ValueSource(strings = ["lesson", "module", "course"])
    fun `a delete takes its exercises in the order of their ids`(kind: String) {
        val t = Tree()
        val later = (SCOPE.getValue(kind) - "e1").map(t::ex).toTypedArray()
        lateinit var end: CompletableFuture<Result<Unit>>

        val free = onConnection { other ->
            other.rows("SELECT id FROM exercises WHERE id = ANY(?) FOR UPDATE", t.ex("e1"))
            end = CompletableFuture.supplyAsync { runCatching { t.delete(kind) } }
            awaitBlockedBy(other.pid(), end)
            // The delete waits for e1, the lowest id and the last stored: it holds none of the others yet.
            onConnection { it.rows("SELECT id FROM exercises WHERE id = ANY(?) FOR UPDATE SKIP LOCKED", *later) }
        }

        assertTrue(end.get(60, TimeUnit.SECONDS).isSuccess)
        assertEquals(later.toSet(), free.toSet(), "free while the delete waits for the lowest id")
        t.assertHidden(kind)
    }

    @ParameterizedTest
    @CsvSource(
        "exercise, exercise", "exercise, lesson", "exercise, module", "exercise, course",
        "lesson, exercise", "lesson, module", "lesson, course",
        "module, exercise", "module, lesson", "module, course",
        "course, exercise", "course, lesson", "course, module",
    )
    fun `two deletes over one exercise wait for each other, both succeed, and the first one's time stays`(first: String, second: String) {
        val t = Tree()

        val crossing = cross({ t.delete(first) }, { t.delete(second) })

        crossing.assertBothEnded()
        crossing.assertDeleteWaitedForTheExercise()
        val rows = t.deletedAt()
        val firstTime = rows.getValue(t.ex("e1"))
        assertTrue(firstTime!! > LONG_AGO)
        for (e in SCOPE.getValue(first)) {
            assertEquals(listOf(firstTime, firstTime), listOf(rows[t.ex(e)], rows[t.question(e)]), "$e, hidden by the first")
        }
        for (e in SCOPE.getValue(second) - SCOPE.getValue(first)) {
            assertTrue(rows[t.ex(e)]!! > firstTime && rows[t.ex(e)] == rows[t.question(e)], "$e, hidden by the second: $rows")
        }
    }

    @ParameterizedTest
    @ValueSource(strings = ["lesson", "module", "course"])
    fun `a delete writes nothing of an exercise created after it took its rows`(kind: String) {
        val t = Tree()
        val other = dataSource.connection
        try {
            other.autoCommit = false
            lateinit var end: CompletableFuture<Result<Unit>>
            val updated = holding({ t.updateQuestion() }) { held ->
                end = CompletableFuture.supplyAsync { runCatching { t.delete(kind) } }
                awaitBlockedBy(held.pid, end)
                // The delete has chosen its rows. A new exercise commits, and a save of its questions takes its row.
                t.exercise("e9", "l1")
                other.rows("SELECT id FROM exercises WHERE id = ANY(?) FOR UPDATE", t.ex("e9"))
            }
            assertTrue(updated.isSuccess, "$updated")
            endsWithoutWaiting("the delete", end)
            other.rows("UPDATE questions SET content = 'new' WHERE id = ANY(?) RETURNING id", t.question("e9"))
            other.commit()
        } finally {
            other.rollback()
            other.autoCommit = true
            other.close()
        }

        val rows = t.deletedAt()
        assertEquals(listOf(null, null), listOf(rows[t.ex("e9")], rows[t.question("e9")]))
        t.assertHidden(kind)
    }

    @Test
    fun `a lesson, a module and a course with no exercise are deleted`() {
        val t = Tree()
        t.lesson("empty", "m2")
        t.module("empty", "a")
        jdbc.update(
            "INSERT INTO courses (id, code, title, visibility, created_by, settings, created_at, updated_at) VALUES (?, ?, 'C', 'PRIVATE', ?, '{}', 1, 1)",
            "crs_e${t.tag}", "e${t.tag}", t.teacher
        )

        lessonService.deleteLesson("les_empty${t.tag}", t.teacher).block(WAIT)
        moduleService.deleteModule("mod_empty${t.tag}", t.teacher).block(WAIT)
        courseService.deleteCourse("crs_e${t.tag}", t.teacher).block(WAIT)

        val hidden = jdbc.queryForList(
            "SELECT id FROM lessons WHERE id LIKE ? AND deleted_at IS NOT NULL UNION ALL " +
                "SELECT id FROM modules WHERE id LIKE ? AND deleted_at IS NOT NULL UNION ALL " +
                "SELECT id FROM courses WHERE id LIKE ? AND deleted_at IS NOT NULL",
            String::class.java, "%${t.tag}", "%${t.tag}", "%${t.tag}"
        )
        assertEquals(setOf("les_empty${t.tag}", "mod_empty${t.tag}", "crs_e${t.tag}"), hidden.toSet())
        assertTrue(t.deletedAt().filterKeys { it.startsWith("exc_") && it != t.ex("e0") }.values.all { it == null })
    }

    // Not held: as many crossings as it takes to meet the deadlock when the order is wrong

    @Test
    fun `60 saves of 40 questions, each crossing an exercise delete, end in no deadlock`() {
        val deadlocks = mutableListOf<String>()
        repeat(60) { round ->
            val t = Tree()
            val questions = (10 until 50).map { t.question("e1", it) }
            jdbc.batchUpdate(
                "INSERT INTO questions (id, exercise_id, content, meta, visibility, order_index, created_at, updated_at) VALUES (?, ?, 'Q', '{}', 'VISIBLE', 9, 1, 1)",
                questions.map { arrayOf<Any>(it, t.ex("e1")) }
            )
            val save = UpdateQuestionsRequest(questions.map { UpdateQuestionItem(action = QuestionAction.UPDATE, questionId = it, content = "new") })

            val saved = CompletableFuture.supplyAsync {
                runCatching { questionService.updateQuestions(t.ex("e1"), t.teacher, save).block(WAIT); Unit }
            }
            Thread.sleep((round % 15).toLong())
            val deleted = CompletableFuture.supplyAsync { runCatching { t.delete("exercise") } }

            for ((who, end) in listOf("save" to saved.get(60, TimeUnit.SECONDS), "delete" to deleted.get(60, TimeUnit.SECONDS))) {
                val failure = end.exceptionOrNull() ?: continue
                if (generateSequence(failure) { it.cause }.any { it is SQLException && it.sqlState == "40P01" }) deadlocks += "$round $who"
                else assertTrue(who == "save" && failure is ResourceNotFoundException, "$round $who: $failure")
            }
            if (deadlocks.isEmpty()) t.assertHidden("exercise")
        }
        assertEquals(emptyList<String>(), deadlocks)
    }

    private companion object {
        const val LONG_AGO = 1_000L
        val WAIT: Duration = Duration.ofSeconds(60)

        /** The exercises each delete hides. */
        val SCOPE = mapOf(
            "exercise" to listOf("e1"),
            "lesson" to listOf("e1", "e2"),
            "module" to listOf("e1", "e2", "e3"),
            "course" to listOf("e1", "e2", "e3", "e4"),
        )
    }
}
