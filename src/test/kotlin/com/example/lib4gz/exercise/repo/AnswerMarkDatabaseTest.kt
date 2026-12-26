package com.example.lib4gz.exercise.repo

import com.example.lib4gz.board.job.BoardAttachmentSweepJob
import com.example.lib4gz.common.notification.NotifierService
import org.mockito.Mockito
import com.example.lib4gz.MigrationCheckGuard
import com.example.lib4gz.auth.job.RefreshTokenCleanupJob
import com.example.lib4gz.auth.job.RegistrationCleanupJob
import com.example.lib4gz.auth.repo.UserRepo
import com.example.lib4gz.common.exception.ResourceNotFoundException
import com.example.lib4gz.common.notification.inbox.InboxCleanupJob
import com.example.lib4gz.common.storage.ObjectStorage
import com.example.lib4gz.courses.repo.LessonRepo
import com.example.lib4gz.courses.service.EnrollmentService
import com.example.lib4gz.exercise.job.AttachmentSweepJob
import com.example.lib4gz.exercise.model.entity.AnswerMark
import com.example.lib4gz.exercise.model.entity.ExerciseType
import com.example.lib4gz.exercise.model.mapper.AttachmentMapper
import com.example.lib4gz.exercise.model.mapper.ExerciseMapper
import com.example.lib4gz.exercise.model.mapper.QuestionMapper
import com.example.lib4gz.exercise.model.mapper.SubmissionMapper
import com.example.lib4gz.exercise.model.payload.AnswerRequest
import com.example.lib4gz.exercise.model.payload.CreateQuestionItem
import com.example.lib4gz.exercise.model.payload.CreateQuestionsRequest
import com.example.lib4gz.exercise.model.payload.CreateSubmissionRequest
import com.example.lib4gz.exercise.model.payload.MarkRequest
import com.example.lib4gz.exercise.model.payload.QuestionAction
import com.example.lib4gz.exercise.model.payload.UpdateExerciseRequest
import com.example.lib4gz.exercise.model.payload.UpdateQuestionItem
import com.example.lib4gz.exercise.model.payload.UpdateQuestionsRequest
import com.example.lib4gz.exercise.service.AnswerText
import com.example.lib4gz.exercise.service.AttachmentReader
import com.example.lib4gz.exercise.service.AttachmentServiceImpl
import com.example.lib4gz.exercise.service.ExerciseService
import com.example.lib4gz.exercise.service.ExerciseServiceImpl
import com.example.lib4gz.exercise.service.QuestionService
import com.example.lib4gz.exercise.service.QuestionServiceImpl
import com.example.lib4gz.exercise.service.SubmissionService
import com.example.lib4gz.exercise.service.SubmissionServiceImpl
import com.fasterxml.jackson.databind.ObjectMapper
import jakarta.persistence.EntityManager
import org.hibernate.SessionFactory
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.context.annotation.Import
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.mock.web.MockMultipartFile
import org.springframework.test.context.bean.override.mockito.MockitoBean
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.support.TransactionCallback
import org.springframework.transaction.support.TransactionTemplate
import org.springframework.web.server.ResponseStatusException
import reactor.core.publisher.Mono
import reactor.core.scheduler.Schedulers
import java.time.Duration
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import javax.sql.DataSource

/**
 * Marks, comments and saves of one hand-in against a real Postgres. Runs only inside the migration
 * check, and only when the resolved datasource is on localhost: it writes rows. See
 * `Lib4gzApplicationTests`. Each test makes its own rows under a random tag.
 *
 * Each crossing is held open by the database, not by timing: the first write stops just before its
 * commit, its rows written and its locks held, until Postgres shows the second one waiting. Take the
 * submission's lock out of a write, or load an answer before it, and these tests fail.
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
class AnswerMarkDatabaseTest {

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

    @Autowired private lateinit var submissionRepo: SubmissionRepo
    @Autowired private lateinit var studentAnswerRepo: StudentAnswerRepo
    @Autowired private lateinit var exerciseRepo: ExerciseRepo
    @Autowired private lateinit var questionRepo: QuestionRepo
    @Autowired private lateinit var attachmentRepo: SubmissionAttachmentRepo
    @Autowired private lateinit var userRepo: UserRepo
    @Autowired private lateinit var exerciseService: ExerciseService
    @Autowired private lateinit var enrollmentService: EnrollmentService
    @Autowired private lateinit var submissionMapper: SubmissionMapper
    @Autowired private lateinit var lessonRepo: LessonRepo
    @Autowired private lateinit var exerciseMapper: ExerciseMapper
    @Autowired private lateinit var questionMapper: QuestionMapper
    @Autowired private lateinit var attachmentMapper: AttachmentMapper
    @Autowired private lateinit var attachmentReader: AttachmentReader
    @Autowired private lateinit var storage: ObjectStorage
    @Autowired private lateinit var transactionManager: PlatformTransactionManager
    @Autowired private lateinit var transactionTemplate: TransactionTemplate
    @Autowired private lateinit var entityManager: EntityManager
    @Autowired private lateinit var jdbc: JdbcTemplate
    @Autowired private lateinit var dataSource: DataSource

    @BeforeEach
    fun onlyOnThisMachine() {
        assumeTrue(MigrationCheckGuard.isLocal(MigrationCheckGuard.urlOf(dataSource)))
    }

    /** One exercise with [questions] questions, and one enrolled student's submission of it. No answers yet. */
    private inner class Fixture(status: String = "DRAFT", type: String = "TEXT_ANSWER", questions: Int = 1) {
        val tag = UUID.randomUUID().toString().take(8)
        val base = System.currentTimeMillis()
        val teacher = "usr_t$tag"
        val student = "usr_s$tag"
        val question = "qst_$tag"
        val submission = "sub_$tag"
        val exercise = "exc_$tag"
        val answer = "ans_$tag"
        val photo = "att_$tag"
        val questionIds = listOf(question) + (2..questions).map { "qst_${it}_$tag" }

        init {
            listOf(teacher, student).forEach { id ->
                jdbc.update(
                    "INSERT INTO users (id, username, name, email, email_verified, status, created_at, updated_at) VALUES (?, ?, 'U', ?, true, 'ACTIVE', ?, ?)",
                    id, id, "$id@school.test", base, base
                )
            }
            jdbc.update(
                "INSERT INTO courses (id, code, title, visibility, created_by, settings, created_at, updated_at) " +
                    "VALUES (?, ?, 'C', 'PRIVATE', ?, '{}', ?, ?)",
                "crs_$tag", "c$tag", teacher, base, base
            )
            jdbc.update(
                "INSERT INTO enrollments (id, course_id, user_id, role, status, created_at, updated_at) " +
                    "VALUES (?, ?, ?, 'LEARNER', 'ACTIVE', ?, ?)",
                "enr_$tag", "crs_$tag", student, base, base
            )
            jdbc.update(
                "INSERT INTO modules (id, course_id, title, order_index, created_at, updated_at) VALUES (?, ?, 'M', 0, ?, ?)",
                "mod_$tag", "crs_$tag", base, base
            )
            jdbc.update(
                "INSERT INTO lessons (id, module_id, title, order_index, created_at, updated_at) VALUES (?, ?, 'L', 0, ?, ?)",
                "les_$tag", "mod_$tag", base, base
            )
            jdbc.update(
                "INSERT INTO exercises (id, lesson_id, title, type, settings, order_index, created_at, updated_at) " +
                    "VALUES (?, ?, 'E', ?, '{}', 0, ?, ?)",
                exercise, "les_$tag", type, base, base
            )
            questionIds.forEachIndexed { i, id ->
                jdbc.update(
                    "INSERT INTO questions (id, exercise_id, content, visibility, order_index, created_at, updated_at) VALUES (?, ?, 'Q', 'VISIBLE', ?, ?, ?)",
                    id, exercise, i, base, base
                )
            }
            jdbc.update(
                "INSERT INTO submissions (id, exercise_id, user_id, status, created_at, updated_at) VALUES (?, ?, ?, ?, ?, ?)",
                submission, exercise, student, status, base, base
            )
        }

        /** The student's answer to the first question, last changed and last written long ago. */
        fun withAnswer(text: String?, mark: String? = null, comment: String? = null) = apply {
            jdbc.update(
                "INSERT INTO student_answers (id, question_id, submission_id, answer, teacher_comment, mark, mark_source, " +
                    "answered_at, created_at, updated_at) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?)",
                answer, question, submission, text, comment, mark, mark?.let { "TEACHER" }, LONG_AGO, LONG_AGO, LONG_AGO
            )
        }

        fun withPhoto() = apply {
            jdbc.update(
                "INSERT INTO submission_attachments (id, submission_id, kind, status, object_key, content_type, size_bytes, created_at, updated_at) " +
                    "VALUES (?, ?, 'IMAGE', 'READY', ?, 'image/jpeg', 3, ?, ?)",
                photo, submission, "submissions/$submission/$photo.jpg", base, base
            )
        }

        /** The options Paris, Berlin and Lyon, with those of [right] marked right. */
        fun withKey(vararg right: String) = apply {
            jdbc.update("UPDATE questions SET meta = CAST(? AS jsonb) WHERE id = ?", ObjectMapper().writeValueAsString(meta(*right)), question)
        }

        val secondAnswer = "ans_2_$tag"

        /** The student's [text] for the second question, whose options marked right are [right]. */
        fun withSecond(text: String, vararg right: String) = apply {
            jdbc.update("UPDATE questions SET meta = CAST(? AS jsonb) WHERE id = ?", ObjectMapper().writeValueAsString(meta(*right)), questionIds[1])
            jdbc.update(
                "INSERT INTO student_answers (id, question_id, submission_id, answer, answered_at, created_at, updated_at) VALUES (?, ?, ?, ?, ?, ?, ?)",
                secondAnswer, questionIds[1], submission, text, LONG_AGO, LONG_AGO, LONG_AGO
            )
        }

        fun marks() = listOf(markOf(answer), markOf(secondAnswer))

        /** Another student's hand-in with this answer to the first question. Its id is the answer's. */
        fun other(text: String?, status: String = "SUBMITTED", mark: String? = null, source: String? = null): String {
            val id = "ans_${UUID.randomUUID().toString().take(12)}"
            val user = id.replace("ans_", "usr_")
            jdbc.update(
                "INSERT INTO users (id, username, name, email, email_verified, status, created_at, updated_at) VALUES (?, ?, 'U', ?, true, 'ACTIVE', ?, ?)",
                user, user, "$user@school.test", base, base
            )
            jdbc.update(
                "INSERT INTO submissions (id, exercise_id, user_id, status, created_at, updated_at) VALUES (?, ?, ?, ?, ?, ?)",
                id.replace("ans_", "sub_"), exercise, user, status, base, base
            )
            jdbc.update(
                "INSERT INTO student_answers (id, question_id, submission_id, answer, mark, mark_source, answered_at, created_at, updated_at) " +
                    "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)",
                id, question, id.replace("ans_", "sub_"), text, mark, source, LONG_AGO, LONG_AGO, LONG_AGO
            )
            return id
        }

        fun handIn(service: SubmissionService) = service.submitForReview(submission, student).get()

        fun changeKey(service: QuestionService, vararg right: String) = service.updateQuestions(
            exercise, teacher,
            UpdateQuestionsRequest(listOf(UpdateQuestionItem(action = QuestionAction.UPDATE, questionId = question, meta = meta(*right))))
        ).get()

        fun changeType(service: ExerciseService, type: ExerciseType) =
            service.updateExercise(exercise, teacher, UpdateExerciseRequest(type = type)).get()

        fun save(service: SubmissionService, text: String?) =
            service.createOrUpdateSubmission(exercise, student, CreateSubmissionRequest(listOf(AnswerRequest(question, text)))).get()

        fun mark(service: SubmissionService, mark: AnswerMark?, answeredAt: Long = LONG_AGO) =
            service.markAnswer(answer, teacher, MarkRequest(mark?.name, answeredAt)).get()

        fun comment(service: SubmissionService, text: String) = service.addTeacherComment(answer, teacher, text).get()

        fun row(): Row = jdbc.queryForObject(
            "SELECT answer, teacher_comment, mark, mark_source, answered_at, updated_at FROM student_answers WHERE submission_id = ? AND question_id = ?",
            { rs, _ -> Row(rs.getString(1), rs.getString(2), rs.getString(3), rs.getString(4), rs.getLong(5), rs.getLong(6)) },
            submission, question
        )!!

        fun submissionToken(): Long? = jdbc.queryForList(
            "SELECT last_update FROM course_resource_freshness WHERE course_id = ? AND resource_type = 'SUBMISSION'",
            Long::class.java, "crs_$tag"
        ).firstOrNull()
    }

    private data class Row(
        val answer: String?, val comment: String?, val mark: String?, val source: String?, val answeredAt: Long, val updatedAt: Long
    )

    private fun <T : Any> Mono<T>.get(): T = block(Duration.ofSeconds(60))!!

    private val service by lazy { submissionService(transactionTemplate) }

    private fun submissionService(tx: TransactionTemplate) = SubmissionServiceImpl(
        submissionRepo, studentAnswerRepo, exerciseRepo, questionRepo, userRepo, exerciseService, enrollmentService,
        submissionMapper, tx, entityManager, attachmentReader, attachmentRepo,
        Mockito.mock(NotifierService::class.java)
    )

    private val questionService by lazy { questionService(transactionTemplate) }

    private fun questionService(tx: TransactionTemplate) = QuestionServiceImpl(
        questionRepo, exerciseRepo, exerciseService, enrollmentService, questionMapper, tx, studentAnswerRepo, attachmentRepo
    )

    private fun exerciseService(tx: TransactionTemplate) = ExerciseServiceImpl(
        exerciseRepo, lessonRepo, questionRepo, submissionRepo, studentAnswerRepo, enrollmentService, exerciseMapper,
        questionMapper, submissionMapper, tx, attachmentReader, attachmentRepo, attachmentSweepJob
    )

    private fun meta(vararg right: String): Map<String, Any> =
        mapOf("options" to listOf("Paris", "Berlin", "Lyon").map { mapOf("text" to it, "isCorrect" to (it in right)) })

    /** An answer's mark and source, "null null" when it has none. */
    private fun markOf(answer: String): String =
        jdbc.queryForObject("SELECT concat(coalesce(mark, 'null'), ' ', coalesce(mark_source, 'null')) FROM student_answers WHERE id = ?", String::class.java, answer)!!

    private fun attachmentService(tx: TransactionTemplate) = AttachmentServiceImpl(
        exerciseRepo, submissionRepo, attachmentRepo, studentAnswerRepo, questionRepo, userRepo, exerciseService,
        enrollmentService, storage, attachmentMapper, tx, entityManager
    )

    /**
     * The student adds a photo: the real upload over storage that keeps nothing, the photo check left out.
     * Its transactions are the first look, the reserve and the publish; [onPut] runs before the third.
     */
    private fun upload(f: Fixture, tx: TransactionTemplate = transactionTemplate, onPut: () -> Unit = {}) {
        jdbc.update("UPDATE exercises SET settings = '{\"allowPhotos\": true}' WHERE id = ?", f.exercise)
        val keepsNothing = object : ObjectStorage {
            override val enabled = true
            override fun put(key: String, bytes: ByteArray, contentType: String) = onPut()
            override fun presignView(key: String, ttl: Duration) = "https://view.test/$key"
            override fun delete(keys: List<String>) = Unit
        }
        val scheduler = Schedulers.newBoundedElastic(1, 1, "photo-check-mark-test")
        try {
            AttachmentServiceImpl(
                exerciseRepo, submissionRepo, attachmentRepo, studentAnswerRepo, questionRepo, userRepo, exerciseService,
                enrollmentService, keepsNothing, AttachmentMapper(keepsNothing), tx, entityManager, { _, bytes -> bytes }, scheduler
            ).upload(f.exercise, f.student, MockMultipartFile("file", "cat.jpg", "image/jpeg", byteArrayOf(9))).get()
        } finally {
            scheduler.dispose()
        }
    }

    private fun removePhoto(f: Fixture) {
        attachmentService(transactionTemplate).remove(f.photo, f.student).block(Duration.ofSeconds(60))
    }

    /** Stops its [nth] transaction just before the commit, everything written and every lock held, until [release]. */
    private inner class HeldAtCommit(private val nth: Int) : TransactionTemplate(transactionManager) {
        private val begun = AtomicInteger()
        val reached = CountDownLatch(1)
        val release = CountDownLatch(1)

        override fun <T : Any?> execute(action: TransactionCallback<T>): T? = super.execute { status ->
            val held = begun.incrementAndGet() == nth
            val result = action.doInTransaction(status)
            if (held) {
                entityManager.flush()
                reached.countDown()
                check(release.await(60, TimeUnit.SECONDS)) { "never released" }
            }
            result
        }
    }

    /**
     * Runs [first] up to the commit of its [nth] transaction, then [second] until Postgres shows it waiting for [first], then lets
     * both finish. Answers how each ended and the statement [second] waited in.
     */
    private fun cross(first: (TransactionTemplate) -> Unit, second: () -> Unit, nth: Int = 1): Crossing {
        val held = HeldAtCommit(nth)
        val firstEnd = CompletableFuture.supplyAsync { runCatching { first(held) } }
        try {
            while (!held.reached.await(20, TimeUnit.MILLISECONDS)) {
                if (firstEnd.isDone) throw AssertionError("the first write never held", firstEnd.get().exceptionOrNull())
            }
            val secondEnd = CompletableFuture.supplyAsync { runCatching(second) }
            val waitedIn = awaitBlocked(secondEnd)
            held.release.countDown()
            return Crossing(firstEnd.get(60, TimeUnit.SECONDS), secondEnd.get(60, TimeUnit.SECONDS), waitedIn)
        } finally {
            held.release.countDown()
        }
    }

    private class Crossing(val first: Result<Unit>, val second: Result<Unit>, val waitedIn: String) {
        /** The second write waited to lock the submission, before it had read an answer. */
        fun assertWaitedForTheSubmission() = assertTrue(
            waitedIn.contains("from submissions") && waitedIn.contains("for no key update"), "waited in: $waitedIn"
        )

        /** The second write waited to lock the exercise, before anything else: [lock] is `for share` or `for update`. */
        fun assertWaitedForTheExercise(lock: String) = assertTrue(
            waitedIn.contains("from exercises") && waitedIn.contains(lock), "waited in: $waitedIn"
        )

        fun assertBothEnded() = assertTrue(first.isSuccess && second.isSuccess, "$first $second")
    }

    /** The statement some session waits in for another's lock. Fails when [write] ends without having waited. */
    private fun awaitBlocked(write: CompletableFuture<*>): String {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(30)
        while (System.nanoTime() < deadline) {
            jdbc.queryForList(
                "SELECT query FROM pg_stat_activity WHERE datname = current_database() AND cardinality(pg_blocking_pids(pid)) > 0",
                String::class.java
            ).firstOrNull()?.let { return it.lowercase() }
            if (write.isDone) throw AssertionError("the second write did not wait for the first")
            Thread.sleep(10)
        }
        throw AssertionError("nothing ever waited")
    }

    // Rule A: a changed answer carries no mark from before the change

    @Test
    fun `a mark crossing a save that is about to commit is refused with 409, and the new text has no mark`() {
        val f = Fixture("SUBMITTED").withAnswer("old", comment = "Nice")

        val crossing = cross({ f.save(submissionService(it), "new") }, { f.mark(service, AnswerMark.RIGHT) })

        val row = f.row()
        assertEquals(listOf("new", "Nice", null, null), listOf(row.answer, row.comment, row.mark, row.source))
        assertTrue(crossing.first.isSuccess, "${crossing.first}")
        val refusal = crossing.second.exceptionOrNull()
        assertTrue(refusal is ResponseStatusException && refusal.statusCode.value() == 409, "answered: $refusal")
        crossing.assertWaitedForTheSubmission()
    }

    @Test
    fun `a save crossing a mark that is about to commit clears that mark`() {
        val f = Fixture("SUBMITTED").withAnswer("old", comment = "Nice")

        val crossing = cross({ f.mark(submissionService(it), AnswerMark.RIGHT) }, { f.save(service, "new") })

        val row = f.row()
        assertEquals(listOf("new", "Nice", null, null), listOf(row.answer, row.comment, row.mark, row.source))
        assertTrue(row.answeredAt > LONG_AGO)
        assertTrue(crossing.first.isSuccess && crossing.second.isSuccess, "${crossing.first} ${crossing.second}")
        crossing.assertWaitedForTheSubmission()
    }

    @Test
    fun `a mark and the removal of a photo cross, in both orders, and no mark is left`() {
        val removedFirst = Fixture("SUBMITTED", "OPEN_ANSWER").withAnswer("old").withPhoto()
        val one = cross(
            { attachmentService(it).remove(removedFirst.photo, removedFirst.student).block(Duration.ofSeconds(60)) },
            { removedFirst.mark(service, AnswerMark.RIGHT) }
        )
        assertNull(removedFirst.row().mark)
        assertTrue(one.first.isSuccess, "${one.first}")
        assertTrue(one.second.exceptionOrNull() is ResponseStatusException, "${one.second}")
        one.assertWaitedForTheSubmission()

        val markedFirst = Fixture("SUBMITTED", "OPEN_ANSWER").withAnswer("old").withPhoto()
        val two = cross(
            { markedFirst.mark(submissionService(it), AnswerMark.RIGHT) },
            { attachmentService(transactionTemplate).remove(markedFirst.photo, markedFirst.student).block(Duration.ofSeconds(60)) }
        )
        val row = markedFirst.row()
        assertEquals(listOf("old", null, null), listOf(row.answer, row.mark, row.source))
        assertTrue(row.answeredAt > LONG_AGO)
        assertTrue(two.first.isSuccess && two.second.isSuccess, "${two.first} ${two.second}")
        two.assertWaitedForTheSubmission()
    }

    @Test
    fun `a mark crossing a new photo that is about to be published is refused with 409`() {
        val f = Fixture("SUBMITTED", "OPEN_ANSWER").withAnswer("old", mark = "WRONG", comment = "Nice")

        val crossing = cross({ upload(f, it) }, { f.mark(service, AnswerMark.RIGHT) }, nth = 3)

        val row = f.row()
        assertEquals(listOf("old", "Nice", null, null), listOf(row.answer, row.comment, row.mark, row.source))
        assertTrue(crossing.first.isSuccess, "${crossing.first}")
        assert409(crossing.second.exceptionOrNull())
        crossing.assertWaitedForTheSubmission()
    }

    @Test
    fun `a new photo published while a mark is about to commit clears that mark`() {
        val f = Fixture("SUBMITTED", "OPEN_ANSWER").withAnswer("old", comment = "Nice")
        val stored = CountDownLatch(1)
        val publish = CountDownLatch(1)
        // The photo is reserved and in storage before the mark takes the lock, so what waits is the publish.
        val uploading = CompletableFuture.supplyAsync {
            upload(f) { stored.countDown(); check(publish.await(60, TimeUnit.SECONDS)) { "never let go" } }
        }
        try {
            assertTrue(stored.await(30, TimeUnit.SECONDS), "the photo never reached storage")

            val crossing = cross(
                { f.mark(submissionService(it), AnswerMark.RIGHT) },
                { publish.countDown(); uploading.get(60, TimeUnit.SECONDS) }
            )

            val row = f.row()
            assertEquals(listOf("old", "Nice", null, null), listOf(row.answer, row.comment, row.mark, row.source))
            assertTrue(row.answeredAt > LONG_AGO)
            assertTrue(crossing.first.isSuccess && crossing.second.isSuccess, "${crossing.first} ${crossing.second}")
            crossing.assertWaitedForTheSubmission()
        } finally {
            publish.countDown()
        }
    }

    private fun assert409(e: Throwable?) =
        assertTrue(e is ResponseStatusException && e.statusCode.value() == 409, "answered: $e")

    /** What the teacher's screen holds of the first answer, a draft's included. */
    private fun seenByTeacher(f: Fixture) = service.getSubmission(f.submission, f.teacher).get().answers!!.single().answeredAt

    @Test
    fun `a photo removed from a draft, or added to it, after the teacher read it makes the mark a 409 once handed in`() {
        val changes = mapOf<String, (Fixture) -> Unit>("removed" to { removePhoto(it) }, "added" to { upload(it) })
        for ((name, change) in changes) {
            val f = Fixture(type = "OPEN_ANSWER").withAnswer("old").withPhoto()
            val seen = seenByTeacher(f)

            change(f)
            assertNull(f.submissionToken(), "a draft's photo $name moved the token")
            service.submitForReview(f.submission, f.student).get()

            assert409(runCatching { f.mark(service, AnswerMark.RIGHT, seen) }.exceptionOrNull())
            assertNull(f.row().mark, name)
        }
    }

    @Test
    fun `a draft with no answer row shows the teacher no answer to mark, and hand-in's row is new`() {
        val f = Fixture(type = "OPEN_ANSWER").withPhoto()

        removePhoto(f)
        upload(f)

        assertEquals(emptyList<Any>(), service.getSubmission(f.submission, f.teacher).get().answers)
        val before = System.currentTimeMillis()
        service.submitForReview(f.submission, f.student).get()
        assertTrue(f.row().answeredAt >= before)
    }

    // Rule B: no write loses another's

    @Test
    fun `a comment and a save cross, in both orders, and both are kept`() {
        val savedFirst = Fixture("SUBMITTED").withAnswer("old")
        val one = cross({ savedFirst.save(submissionService(it), "new") }, { savedFirst.comment(service, "Nice") })
        assertEquals(listOf("new", "Nice"), savedFirst.row().let { listOf(it.answer, it.comment) })
        one.assertWaitedForTheSubmission()

        val commentedFirst = Fixture("SUBMITTED").withAnswer("old")
        val two = cross({ commentedFirst.comment(submissionService(it), "Nice") }, { commentedFirst.save(service, "new") })
        assertEquals(listOf("new", "Nice"), commentedFirst.row().let { listOf(it.answer, it.comment) })
        two.assertWaitedForTheSubmission()
        assertTrue(listOf(one.first, one.second, two.first, two.second).all { it.isSuccess })
    }

    @Test
    fun `a comment and a mark cross, in both orders, and both are kept`() {
        val markedFirst = Fixture("SUBMITTED").withAnswer("old")
        val one = cross({ markedFirst.mark(submissionService(it), AnswerMark.WRONG) }, { markedFirst.comment(service, "Nice") })
        assertEquals(listOf("old", "Nice", "WRONG"), markedFirst.row().let { listOf(it.answer, it.comment, it.mark) })
        one.assertWaitedForTheSubmission()

        val commentedFirst = Fixture("SUBMITTED").withAnswer("old")
        val two = cross({ commentedFirst.comment(submissionService(it), "Nice") }, { commentedFirst.mark(service, AnswerMark.WRONG) })
        assertEquals(listOf("old", "Nice", "WRONG"), commentedFirst.row().let { listOf(it.answer, it.comment, it.mark) })
        two.assertWaitedForTheSubmission()
        assertTrue(listOf(one.first, one.second, two.first, two.second).all { it.isSuccess })
    }

    @Test
    fun `a hand-in crossing a save waits for it and keeps the text`() {
        val f = Fixture().withAnswer("old")

        val crossing = cross({ f.save(submissionService(it), "new") }, { service.submitForReview(f.submission, f.student).get() })

        assertEquals("new", f.row().answer)
        assertEquals("SUBMITTED", jdbc.queryForObject("SELECT status FROM submissions WHERE id = ?", String::class.java, f.submission))
        assertTrue(crossing.first.isSuccess && crossing.second.isSuccess, "${crossing.first} ${crossing.second}")
        crossing.assertWaitedForTheSubmission()
    }

    @Test
    fun `each write to a multiple-choice answer waits for whoever holds the exercise for writing`() {
        val writes = mapOf<String, (Fixture) -> Unit>(
            "save" to { it.save(service, "new") },
            "hand-in" to { service.submitForReview(it.submission, it.student).get() },
            "mark" to { it.mark(service, AnswerMark.RIGHT) },
            "comment" to { it.comment(service, "Nice") }
        )
        for ((name, write) in writes) {
            val f = Fixture("SUBMITTED", "MULTIPLE_CHOICE").withAnswer("old")
            dataSource.connection.use { holder ->
                holder.autoCommit = false
                holder.createStatement().use { it.execute("SELECT id FROM exercises WHERE id = '${f.exercise}' FOR UPDATE") }
                val end = CompletableFuture.supplyAsync { runCatching { write(f) } }
                val waitedIn = try { awaitBlocked(end) } finally { holder.rollback(); holder.autoCommit = true }
                assertTrue(waitedIn.contains("from exercises") && waitedIn.contains("for share"), "$name waited in: $waitedIn")
                assertTrue(end.get(60, TimeUnit.SECONDS).isSuccess, name)
            }
        }
    }

    // The key of a multiple-choice question

    private fun choices(status: String = "SUBMITTED") = Fixture(status, "MULTIPLE_CHOICE")

    @Test
    fun `a new key marks the handed-in answers, and leaves a teacher's mark, a draft and a blank answer`() {
        val f = choices().withKey()
        val right = f.other(" Paris ")
        val wrong = f.other("Berlin", "APPROVED")
        val wasWrong = f.other("Paris", mark = "WRONG", source = "KEY")
        val marked = listOf(right, wrong, wasWrong)
        val left = mapOf(
            f.other("Paris", mark = "WRONG", source = "TEACHER") to "WRONG TEACHER",
            f.other("Paris", "DRAFT") to "null null",
            f.other("Paris", "NEEDS_REVISION") to "null null",
            f.other(null) to "null null",
            f.other("") to "null null",
            f.other(" \u00A0\n") to "null null"
        )
        val elsewhere = choices().withKey().withAnswer("Paris")

        f.changeKey(questionService, "Paris")

        assertEquals(listOf("RIGHT KEY", "WRONG KEY", "RIGHT KEY"), marked.map { markOf(it) })
        assertEquals(left, left.mapValues { markOf(it.key) })
        assertEquals("null null", markOf(elsewhere.answer))
        fun times(id: String) = jdbc.queryForMap("SELECT answered_at, updated_at FROM student_answers WHERE id = ?", id)
        assertTrue(marked.all { times(it)["answered_at"] == LONG_AGO && times(it)["updated_at"] as Long > LONG_AGO })
        assertTrue(left.keys.all { times(it)["updated_at"] == LONG_AGO })
    }

    @Test
    fun `a key taken away takes back its own marks and no teacher's`() {
        val f = choices().withKey("Paris")
        val byKey = f.other("Paris", mark = "RIGHT", source = "KEY")
        val sentBack = f.other("Berlin", "NEEDS_REVISION", mark = "WRONG", source = "KEY")
        val byTeacher = f.other("Paris", mark = "RIGHT", source = "TEACHER")

        f.changeKey(questionService)

        assertEquals(listOf("null null", "null null", "RIGHT TEACHER"), listOf(byKey, sentBack, byTeacher).map { markOf(it) })
        val updated = jdbc.queryForObject("SELECT updated_at FROM student_answers WHERE id = ?", Long::class.java, byKey)!!
        assertTrue(updated > LONG_AGO)
    }

    @Test
    fun `each question is marked by its own key, and a change of one key or of the type reaches nothing else`() {
        // Marks no key would give, so that any statement reaching them shows.
        val otherText = Fixture("SUBMITTED").withKey("Paris").withAnswer("Paris")
        val otherChoices = choices().withKey("Paris")
        val keptByKey = otherChoices.other("Paris", mark = "WRONG", source = "KEY")
        val f = Fixture("SUBMITTED", questions = 2).withKey("Paris").withAnswer("Paris").withSecond("Lyon", "Lyon")

        f.changeType(exerciseService, ExerciseType.MULTIPLE_CHOICE)
        assertEquals(listOf("RIGHT KEY", "RIGHT KEY"), f.marks(), "becoming multiple choice")
        f.changeKey(questionService, "Berlin")
        assertEquals(listOf("WRONG KEY", "RIGHT KEY"), f.marks(), "a new key")
        f.changeKey(questionService)
        assertEquals(listOf("null null", "RIGHT KEY"), f.marks(), "no key any more")
        f.changeKey(questionService, "Paris")
        assertEquals(listOf("RIGHT KEY", "RIGHT KEY"), f.marks(), "a key again")
        f.changeType(exerciseService, ExerciseType.TEXT_ANSWER)
        assertEquals(listOf("null null", "null null"), f.marks(), "no longer multiple choice")

        assertEquals(listOf("null null", "WRONG KEY"), listOf(otherText.answer, keptByKey).map { markOf(it) }, "other exercises")
    }

    @Test
    fun `a hand-in and a save mark each answer by its own question's key`() {
        val handedIn = Fixture("DRAFT", "MULTIPLE_CHOICE", 2).withKey("Paris").withAnswer("Lyon").withSecond("Lyon", "Lyon")
        handedIn.handIn(service)
        assertEquals(listOf("WRONG KEY", "RIGHT KEY"), handedIn.marks())

        // One changed, one created, then both changed.
        val saved = Fixture("SUBMITTED", "MULTIPLE_CHOICE", 2).withKey("Paris").withAnswer("Berlin").withSecond("Berlin", "Lyon")
        jdbc.update("DELETE FROM student_answers WHERE id = ?", saved.secondAnswer)
        for (text in listOf("Lyon", "Paris")) {
            val request = CreateSubmissionRequest(saved.questionIds.map { AnswerRequest(it, text) })
            val answers = service.createOrUpdateSubmission(saved.exercise, saved.student, request).get().answers!!.associateBy { it.questionId }
            assertEquals(
                if (text == "Lyon") listOf(AnswerMark.WRONG, AnswerMark.RIGHT) else listOf(AnswerMark.RIGHT, AnswerMark.WRONG),
                saved.questionIds.map { answers.getValue(it).mark }, text
            )
        }
    }

    @Test
    fun `a change of the type or the key does not wait for another exercise's writes`() {
        val busy = choices().withKey("Paris").withAnswer("Paris")
        val f = Fixture("SUBMITTED").withKey("Paris").withAnswer("Paris")
        dataSource.connection.use { holder ->
            holder.autoCommit = false
            try {
                holder.createStatement().use {
                    it.execute("SELECT id FROM exercises WHERE id = '${busy.exercise}' FOR SHARE")
                    it.execute("SELECT id FROM submissions WHERE id = '${busy.submission}' FOR NO KEY UPDATE")
                }
                val changes = CompletableFuture.supplyAsync {
                    runCatching {
                        f.changeType(exerciseService, ExerciseType.MULTIPLE_CHOICE)
                        f.changeKey(questionService, "Berlin")
                    }
                }
                while (!changes.isDone) {
                    val blocked = jdbc.queryForObject(
                        "SELECT count(*) FROM pg_stat_activity WHERE datname = current_database() AND cardinality(pg_blocking_pids(pid)) > 0",
                        Int::class.java
                    )
                    assertEquals(0, blocked, "waits for another exercise")
                    Thread.sleep(5)
                }
                assertTrue(changes.get().isSuccess, "${changes.get()}")
            } finally {
                holder.rollback()
                holder.autoCommit = true
            }
        }
        assertEquals("WRONG KEY", markOf(f.answer))
    }

    @Test
    fun `the key's statements move updated_at forward also when the clock stands behind it`() {
        val f = choices().withKey().withAnswer("Paris")
        val ahead = System.currentTimeMillis() + 3_600_000
        jdbc.update("UPDATE student_answers SET updated_at = ? WHERE id = ?", ahead, f.answer)

        f.changeKey(questionService, "Paris")
        assertEquals(ahead + 1, f.row().updatedAt)
        f.changeKey(questionService)
        assertEquals(ahead + 2, f.row().updatedAt)
    }

    @Test
    fun `hand-in and the statement of a key change mark the same texts the same way`() {
        val texts = listOf(
            "Paris", " Paris", "Paris\n", "\u00A0Paris\u2003", "\u001CParis\u3000", "\u200BParis", "paris", "PARIS", "Par is",
            "Paris.", "Pari\u0073\u0301", "Pari\u015B", "Berlin", "Lyon ", "Rome", "Par%", "'Paris'", "", " ", "\u2028", null
        )
        val key = arrayOf("Paris", "Lyon")

        val byHandIn = texts.map { text ->
            val f = choices("DRAFT").withKey(*key).withAnswer(text)
            f.handIn(service)
            markOf(f.answer)
        }
        val f = choices().withKey()
        val answers = texts.map { f.other(it) }
        f.changeKey(questionService, *key)

        assertEquals(texts.zip(byHandIn), texts.zip(answers.map { markOf(it) }))
        assertEquals(setOf("RIGHT KEY", "WRONG KEY", "null null"), byHandIn.toSet())
        assertEquals("RIGHT KEY", byHandIn[3])
    }

    @Test
    fun `a hand-in and a key change cross, in both orders, and the mark follows the new key`() {
        val handedInFirst = choices("DRAFT").withKey("Paris").withAnswer("Paris")
        val one = cross({ handedInFirst.handIn(submissionService(it)) }, { handedInFirst.changeKey(questionService, "Berlin") })
        assertEquals("WRONG KEY", markOf(handedInFirst.answer))
        one.assertBothEnded()
        one.assertWaitedForTheExercise("for update")

        val changedFirst = choices("DRAFT").withKey("Paris").withAnswer("Paris")
        val two = cross({ changedFirst.changeKey(questionService(it), "Berlin") }, { changedFirst.handIn(service) })
        assertEquals("WRONG KEY", markOf(changedFirst.answer))
        two.assertBothEnded()
        two.assertWaitedForTheExercise("for share")
    }

    @Test
    fun `a save of handed-in work and a key change cross, in both orders, and the mark follows the new key`() {
        val savedFirst = choices().withKey("Paris").withAnswer("Lyon")
        val one = cross({ savedFirst.save(submissionService(it), "Paris") }, { savedFirst.changeKey(questionService, "Berlin") })
        assertEquals(listOf("Paris", "WRONG", "KEY"), savedFirst.row().let { listOf(it.answer, it.mark, it.source) })
        one.assertBothEnded()
        one.assertWaitedForTheExercise("for update")

        val changedFirst = choices().withKey("Paris").withAnswer("Lyon")
        val two = cross({ changedFirst.changeKey(questionService(it), "Berlin") }, { changedFirst.save(service, "Paris") })
        assertEquals(listOf("Paris", "WRONG", "KEY"), changedFirst.row().let { listOf(it.answer, it.mark, it.source) })
        two.assertBothEnded()
        two.assertWaitedForTheExercise("for share")
    }

    @Test
    fun `an answer created by a save of handed-in work crossing a key change follows the new key`() {
        val savedFirst = choices().withKey("Paris")
        cross({ savedFirst.save(submissionService(it), "Paris") }, { savedFirst.changeKey(questionService, "Berlin") }).assertBothEnded()
        assertEquals("WRONG", savedFirst.row().mark)

        val changedFirst = choices().withKey("Paris")
        cross({ changedFirst.changeKey(questionService(it), "Berlin") }, { changedFirst.save(service, "Paris") }).assertBothEnded()
        assertEquals("WRONG", changedFirst.row().mark)
    }

    @Test
    fun `an exercise that becomes multiple choice while work is handed in or saved leaves every answer marked`() {
        val writes = mapOf<String, Pair<String, (Fixture, SubmissionService) -> Unit>>(
            "hand-in" to ("DRAFT" to { f, s -> f.handIn(s) }),
            "save" to ("SUBMITTED" to { f, s -> f.save(s, "Paris") })
        )
        for ((name, case) in writes) {
            val (status, write) = case

            // The write read the old type, waits for the submission and then finds the new one.
            val changedFirst = Fixture(status).withKey("Paris").withAnswer(if (status == "DRAFT") "Paris" else "Lyon")
            val one = cross(
                { changedFirst.changeType(exerciseService(it), ExerciseType.MULTIPLE_CHOICE) }, { write(changedFirst, service) }
            )
            assertEquals("RIGHT KEY", markOf(changedFirst.answer), name)
            one.assertBothEnded()
            one.assertWaitedForTheSubmission()

            // The change waits for a write that holds no exercise lock, and marks what it wrote.
            val writtenFirst = Fixture(status).withKey("Paris").withAnswer(if (status == "DRAFT") "Paris" else "Lyon")
            val two = cross(
                { write(writtenFirst, submissionService(it)) }, { writtenFirst.changeType(exerciseService, ExerciseType.MULTIPLE_CHOICE) }
            )
            assertEquals("RIGHT KEY", markOf(writtenFirst.answer), name)
            two.assertBothEnded()
            two.assertWaitedForTheSubmission()
        }
    }

    /** A teacher's write to an answer "Paris", and the mark it leaves where the key alone would leave the given one. */
    private val teacherWrites = mapOf<String, Pair<(Fixture, SubmissionService) -> Unit, (String) -> String>>(
        "mark" to Pair({ f, s -> f.mark(s, AnswerMark.WRONG) }, { "WRONG TEACHER" }),
        "comment" to Pair({ f, s -> f.comment(s, "Nice") }, { byKey -> byKey })
    )

    @Test
    fun `a mark or a comment and a change of the type cross, both ways and in both orders, and nothing is lost`() {
        val text = ExerciseType.TEXT_ANSWER
        val choice = ExerciseType.MULTIPLE_CHOICE
        for ((name, teacherWrite) in teacherWrites) for ((from, to) in listOf(text to choice, choice to text)) {
            val (write, left) = teacherWrite
            fun fixture() = Fixture("SUBMITTED", from.name).withKey("Paris").withAnswer("Paris").also {
                if (from == choice) jdbc.update("UPDATE student_answers SET mark = 'RIGHT', mark_source = 'KEY' WHERE id = ?", it.answer)
            }
            fun check(f: Fixture, crossing: Crossing, order: String) {
                val case = "$name, $from to $to, $order first"
                assertEquals(left(if (to == choice) "RIGHT KEY" else "null null"), markOf(f.answer), case)
                assertEquals(listOf("Paris", if (name == "comment") "Nice" else null), f.row().let { listOf(it.answer, it.comment) }, case)
                crossing.assertBothEnded()
                if (from == text) crossing.assertWaitedForTheSubmission()
                else crossing.assertWaitedForTheExercise(if (order == "type") "for share" else "for update")
            }

            val typeFirst = fixture()
            check(typeFirst, cross({ typeFirst.changeType(exerciseService(it), to) }, { write(typeFirst, service) }), "type")
            val writeFirst = fixture()
            check(writeFirst, cross({ write(writeFirst, submissionService(it)) }, { writeFirst.changeType(exerciseService, to) }), name)
        }
    }

    @Test
    fun `a mark or a comment that met a new type holds off the next change of the key`() {
        for ((name, teacherWrite) in teacherWrites) {
            val (write, left) = teacherWrite
            val f = Fixture("SUBMITTED").withKey("Paris").withAnswer("Paris")
            val held = HeldAtCommit(1)
            val typeChange = CompletableFuture.supplyAsync { runCatching { f.changeType(exerciseService(held), ExerciseType.MULTIPLE_CHOICE) } }
            try {
                assertTrue(held.reached.await(30, TimeUnit.SECONDS), name)
                // Let the type change commit once the teacher's write, begun under the old type, waits for it.
                CompletableFuture.runAsync { awaitBlocked(typeChange); held.release.countDown() }

                // The write's second transaction, the one that knows the new type, is the one held.
                val crossing = cross({ write(f, submissionService(it)) }, { f.changeKey(questionService, "Berlin") }, nth = 2)

                assertEquals(left("WRONG KEY"), markOf(f.answer), name)
                assertTrue(typeChange.get(60, TimeUnit.SECONDS).isSuccess, name)
                crossing.assertBothEnded()
                crossing.assertWaitedForTheExercise("for update")
            } finally {
                held.release.countDown()
            }
        }
    }

    @Test
    fun `the key's marks follow the exercise's type, and the teacher's stay`() {
        val f = Fixture("SUBMITTED").withKey("Paris").withAnswer("Paris")
        val byTeacher = f.other("Paris", mark = "WRONG", source = "TEACHER")

        f.changeType(exerciseService, ExerciseType.MULTIPLE_CHOICE)
        assertEquals(listOf("RIGHT KEY", "WRONG TEACHER"), listOf(f.answer, byTeacher).map { markOf(it) })
        assertNotNull(f.submissionToken())

        f.changeType(exerciseService, ExerciseType.TEXT_ANSWER)
        assertEquals(listOf("null null", "WRONG TEACHER"), listOf(f.answer, byTeacher).map { markOf(it) })

        f.changeKey(questionService, "Berlin")
        assertEquals("null null", markOf(f.answer), "a text exercise has no key")
        f.changeType(exerciseService, ExerciseType.MULTIPLE_CHOICE)
        assertEquals("WRONG KEY", markOf(f.answer))
    }

    @Test
    fun `a new title crossing a change of type does not bring the old type back`() {
        val f = Fixture("SUBMITTED")

        cross(
            { f.changeType(exerciseService(it), ExerciseType.MULTIPLE_CHOICE) },
            { exerciseService.updateExercise(f.exercise, f.teacher, UpdateExerciseRequest(title = "New")).get() }
        ).assertBothEnded()

        val row = jdbc.queryForMap("SELECT title, type FROM exercises WHERE id = ?", f.exercise)
        assertEquals(listOf("New", "MULTIPLE_CHOICE"), listOf(row["title"], row["type"]))
    }

    @Test
    fun `one bad item undoes the whole batch of questions, its marks included`() {
        val f = choices().withKey("Paris").withAnswer("Paris")
        val batch = UpdateQuestionsRequest(
            listOf(
                UpdateQuestionItem(action = QuestionAction.CREATE, content = "New"),
                UpdateQuestionItem(action = QuestionAction.UPDATE, questionId = f.question, content = "Changed", meta = meta("Berlin")),
                UpdateQuestionItem(action = QuestionAction.UPDATE, questionId = "qst_missing", content = "x")
            )
        )
        fun questions() = jdbc.queryForList("SELECT content, meta::text AS meta FROM questions WHERE exercise_id = ?", f.exercise)
        val before = questions()

        val e = runCatching { questionService.updateQuestions(f.exercise, f.teacher, batch).get() }.exceptionOrNull()
        // Postgres takes no NUL in a text, so the second question fails in the database.
        val twoNew = CreateQuestionsRequest(listOf(CreateQuestionItem(content = "Good"), CreateQuestionItem(content = "Bad\u0000")))
        val created = runCatching { questionService.createQuestions(f.exercise, f.teacher, twoNew).collectList().get() }

        assertTrue(e is ResourceNotFoundException, "answered: $e")
        assertTrue(created.isFailure)
        assertEquals(before, questions())
        assertEquals("null null", markOf(f.answer))
        assertNull(f.submissionToken())
    }

    @Test
    fun `questions created twice at once wait for each other and take different positions`() {
        val f = choices()
        fun create(service: QuestionService) {
            service.createQuestions(f.exercise, f.teacher, CreateQuestionsRequest(listOf(CreateQuestionItem(content = "New")))).collectList().get()
        }

        val crossing = cross({ create(questionService(it)) }, { create(questionService) })

        crossing.assertBothEnded()
        crossing.assertWaitedForTheExercise("for update")
        val positions = jdbc.queryForList("SELECT order_index FROM questions WHERE exercise_id = ? ORDER BY 1", Int::class.java, f.exercise)
        assertEquals(listOf(0, 1, 2), positions)
    }

    @Test
    fun `a change of a question's options alone moves the submission token, and the reply carries the row's updated_at`() {
        val f = choices().withKey("Paris").withAnswer("Paris")

        val reply = f.changeKey(questionService, "Berlin")

        assertNotNull(f.submissionToken())
        val stored = jdbc.queryForObject("SELECT updated_at FROM questions WHERE id = ?", Long::class.java, f.question)
        assertEquals(stored, reply.updated.single().updatedAt)
    }

    // What a reply and a row say of the last write

    @Test
    fun `every write to an answer moves its updated_at, and the replies carry the row's own`() {
        val f = Fixture("SUBMITTED", "OPEN_ANSWER").withAnswer("old").withPhoto()
        fun moved(write: String, replied: () -> Long?) {
            jdbc.update("UPDATE student_answers SET updated_at = ? WHERE id = ?", LONG_AGO, f.answer)
            val reply = replied()
            val stored = f.row().updatedAt
            assertTrue(stored > LONG_AGO, "$write left updated_at")
            if (reply != null) assertEquals(stored, reply, "the reply of $write")
        }

        moved("a mark") { f.mark(service, AnswerMark.RIGHT).updatedAt }
        moved("a comment") { f.comment(service, "Nice").answers!!.single().updatedAt }
        moved("a cleared mark") { f.mark(service, null).updatedAt }
        moved("a save") { f.save(service, "new").answers!!.single().updatedAt }
        moved("a photo removed") { removePhoto(f); null }
        moved("a photo added") { upload(f); null }
    }

    @Test
    fun `updated_at moves forward also when the clock stands behind it`() {
        val f = Fixture("SUBMITTED").withAnswer("old")
        val ahead = System.currentTimeMillis() + 3_600_000
        jdbc.update("UPDATE student_answers SET updated_at = ? WHERE id = ?", ahead, f.answer)

        assertEquals(ahead + 1, f.mark(service, AnswerMark.RIGHT).updatedAt)
        f.comment(service, "Nice")
        assertEquals(ahead + 2, f.row().updatedAt)
    }

    @Test
    fun `the same mark or comment again writes nothing`() {
        val f = Fixture("SUBMITTED").withAnswer("old", mark = "RIGHT", comment = "Nice")

        assertEquals(LONG_AGO, f.mark(service, AnswerMark.RIGHT).updatedAt)
        f.comment(service, " Nice ")
        f.save(service, "old")

        assertEquals(Row("old", "Nice", "RIGHT", "TEACHER", LONG_AGO, LONG_AGO), f.row())
        assertNull(f.submissionToken())
    }

    @Test
    fun `a mark and a comment on handed-in work move the submission token, a draft's save and comment do not`() {
        val marked = Fixture("SUBMITTED").withAnswer("old")
        marked.mark(service, AnswerMark.RIGHT)
        assertNotNull(marked.submissionToken())

        val commented = Fixture("SUBMITTED").withAnswer("old")
        commented.comment(service, "Nice")
        assertNotNull(commented.submissionToken())

        val draft = Fixture().withAnswer("old")
        draft.save(service, "new")
        draft.comment(service, "Nice")
        assertNull(draft.submissionToken())
    }

    @Test
    fun `an open answer of one photo gets its row at hand-in and can be marked`() {
        val f = Fixture(type = "OPEN_ANSWER").withPhoto()

        val row = service.submitForReview(f.submission, f.student).get().answers!!.single()
        val marked = service.markAnswer(row.id, f.teacher, MarkRequest("RIGHT", row.answeredAt)).get()

        assertEquals(AnswerMark.RIGHT, marked.mark)
        assertEquals(listOf(null, "RIGHT", "TEACHER"), f.row().let { listOf(it.answer, it.mark, it.source) })
    }

    @Test
    fun `writes under a hidden exercise are not found`() {
        val f = Fixture("SUBMITTED").withAnswer("old")
        jdbc.update("UPDATE exercises SET deleted_at = 1 WHERE id = ?", f.exercise)

        val writes = listOf<() -> Any>(
            { f.save(service, "new") }, { service.submitForReview(f.submission, f.student).get() },
            { f.mark(service, AnswerMark.RIGHT) }, { f.comment(service, "Nice") }
        )
        for (write in writes) {
            val e = runCatching(write).exceptionOrNull()
            assertTrue(e is ResourceNotFoundException, "answered: $e")
        }
    }

    @Test
    fun `a repeat save runs the same number of statements for 1 answer and for 20`() {
        val statistics = entityManager.entityManagerFactory.unwrap(SessionFactory::class.java).statistics
        fun statements(count: Int, status: String = "DRAFT", type: String = "TEXT_ANSWER"): Long {
            val f = Fixture(status, type, count)
            val request = CreateSubmissionRequest(f.questionIds.map { AnswerRequest(it, "x") })
            service.createOrUpdateSubmission(f.exercise, f.student, request).get()
            val before = statistics.prepareStatementCount
            service.createOrUpdateSubmission(f.exercise, f.student, request).get()
            return statistics.prepareStatementCount - before
        }
        val was = statistics.isStatisticsEnabled
        statistics.isStatisticsEnabled = true
        try {
            for (count in listOf(1, 20)) {
                assertEquals(10, statements(count))
                assertEquals(11, statements(count, type = "MULTIPLE_CHOICE"), "the exercise's lock")
                assertEquals(11, statements(count, "SUBMITTED"), "the type asked again")
                assertEquals(12, statements(count, "SUBMITTED", "MULTIPLE_CHOICE"), "both")
                assertEquals(10, statements(count, "SUBMITTED", "OPEN_ANSWER"), "its type never changes")
            }
        } finally {
            statistics.isStatisticsEnabled = was
        }
    }

    /** Through Hibernate, as the queries that use the expression run it. */
    @Test
    fun `SQL and Kotlin call the same texts blank`() {
        fun blankInSql(text: String?): Any? = entityManager
            .createNativeQuery("SELECT ${AnswerText.BLANK_SQL} FROM (SELECT CAST(:text AS text) AS answer) sa")
            .setParameter("text", text).singleResult

        val expected = listOf(null to true, "" to true, " " to true, "\t" to true, "\n" to true, "\u00A0" to true, "a" to false)
        for ((text, blank) in expected) {
            assertEquals(blank, blankInSql(text), "SQL on ${text?.map { it.code }}")
            assertEquals(blank, AnswerText.isBlank(text), "Kotlin on ${text?.map { it.code }}")
        }
        assertEquals(true, blankInSql(AnswerText.WHITE_SPACE))
        assertEquals(false, blankInSql("\u200B"))
        assertEquals(false, blankInSql(" a\u00A0"))
    }

    @Test
    fun `an answer inserted with no answered_at, as the server deployed before the marks does, is accepted`() {
        val f = Fixture()
        val id = "ans_${f.tag}"

        val inserted = jdbc.update(
            "INSERT INTO student_answers (id, question_id, submission_id, answer, created_at, updated_at) VALUES (?, ?, ?, 'x', ?, ?)",
            id, f.question, f.submission, f.base, f.base
        )

        assertEquals(1, inserted)
        val row = jdbc.queryForMap("SELECT mark, mark_source, answered_at FROM student_answers WHERE id = ?", id)
        assertNull(row["mark"])
        assertNull(row["mark_source"])
        assertTrue((row["answered_at"] as Long) > 0, "answered_at takes the column's default, the time of the insert")
    }

    private companion object {
        /** Before every row a test writes, so any write moves past it. */
        const val LONG_AGO = 1_000L
    }
}
