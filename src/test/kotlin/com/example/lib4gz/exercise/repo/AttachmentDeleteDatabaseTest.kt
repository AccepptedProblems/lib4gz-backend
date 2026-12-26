package com.example.lib4gz.exercise.repo

import com.example.lib4gz.MigrationCheckGuard
import com.example.lib4gz.auth.job.RefreshTokenCleanupJob
import com.example.lib4gz.auth.job.RegistrationCleanupJob
import com.example.lib4gz.auth.repo.UserRepo
import com.example.lib4gz.board.job.BoardAttachmentSweepJob
import com.example.lib4gz.common.notification.inbox.InboxCleanupJob
import com.example.lib4gz.common.storage.ObjectStorage
import com.example.lib4gz.courses.service.CourseService
import com.example.lib4gz.courses.service.EnrollmentService
import com.example.lib4gz.courses.service.LessonService
import com.example.lib4gz.courses.service.ModuleService
import com.example.lib4gz.exercise.job.AttachmentSweepJob
import com.example.lib4gz.exercise.model.mapper.AttachmentMapper
import com.example.lib4gz.exercise.service.AttachmentServiceImpl
import com.example.lib4gz.exercise.service.ExerciseService
import jakarta.persistence.EntityManager
import org.hibernate.resource.jdbc.spi.StatementInspector
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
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
import org.springframework.mock.web.MockMultipartFile
import org.springframework.test.context.bean.override.mockito.MockitoBean
import org.springframework.transaction.support.TransactionTemplate
import org.springframework.web.server.ResponseStatusException
import reactor.core.scheduler.Schedulers
import java.time.Duration
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import javax.sql.DataSource
import kotlin.concurrent.thread

/**
 * Runs [hook] once, right before the first statement [thread] sends after it has read from `submissions`.
 * Named in [AttachmentDeleteDatabaseTest]'s properties.
 */
class AfterSubmissionReadInspector : StatementInspector {
    override fun inspect(sql: String): String {
        if (thread != null && Thread.currentThread() === thread) {
            if (sawSubmissionRead) {
                thread = null
                hook()
            } else if (sql.lowercase().contains("from submissions ")) {
                sawSubmissionRead = true
            }
        }
        return sql
    }

    companion object {
        @Volatile var thread: Thread? = null
        @Volatile var sawSubmissionRead = false
        @Volatile var hook: () -> Unit = {}
    }
}

/**
 * Deleting photos against a real Postgres: what each of the four deletes marks, an upload racing each
 * of them, and the sweep's SQL. Runs only inside the migration check, and only when the resolved
 * datasource is on localhost: it writes rows. The deletes are the real services in their real
 * transactions; the context's sweep is a mock, as every context test's is, so a test that needs a pass
 * runs its own [sweep] on a fake storage. Each test makes its own rows.
 */
@EnabledIfEnvironmentVariable(named = "MIGRATION_CHECK", matches = "true")
@Import(MigrationCheckGuard::class)
@SpringBootTest(
    properties = [
        "spring.flyway.enabled=\${MIGRATION_CHECK:false}",
        "spring.jpa.hibernate.ddl-auto=\${MIGRATION_SCHEMA_CHECK:none}",
        "spring.jpa.properties.hibernate.boot.allow_jdbc_metadata_access=false",
        "spring.jpa.properties.hibernate.session_factory.statement_inspector=com.example.lib4gz.exercise.repo.AfterSubmissionReadInspector",
    ]
)
class AttachmentDeleteDatabaseTest {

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

    @Autowired private lateinit var exerciseRepo: ExerciseRepo
    @Autowired private lateinit var submissionRepo: SubmissionRepo
    @Autowired private lateinit var attachmentRepo: SubmissionAttachmentRepo
    @Autowired private lateinit var studentAnswerRepo: StudentAnswerRepo
    @Autowired private lateinit var questionRepo: QuestionRepo
    @Autowired private lateinit var userRepo: UserRepo
    @Autowired private lateinit var exerciseService: ExerciseService
    @Autowired private lateinit var lessonService: LessonService
    @Autowired private lateinit var moduleService: ModuleService
    @Autowired private lateinit var courseService: CourseService
    @Autowired private lateinit var enrollmentService: EnrollmentService
    @Autowired private lateinit var transactionTemplate: TransactionTemplate
    @Autowired private lateinit var entityManager: EntityManager
    @Autowired private lateinit var jdbc: JdbcTemplate
    @Autowired private lateinit var dataSource: DataSource

    /** A bucket in memory: a put lands once [onPut] has returned, as a real one lands at the end of the call. */
    private class FakeStorage : ObjectStorage {
        override val enabled = true
        @Volatile var onPut: () -> Unit = {}
        val objects: MutableSet<String> = ConcurrentHashMap.newKeySet()
        val deleted: MutableSet<String> = ConcurrentHashMap.newKeySet()
        override fun put(key: String, bytes: ByteArray, contentType: String) {
            onPut()
            objects += key
        }
        override fun presignView(key: String, ttl: Duration) = "https://view.test/$key"
        override fun delete(keys: List<String>) {
            objects -= keys.toSet()
            deleted += keys
        }
    }

    private val storage = FakeStorage()
    private val scheduler = Schedulers.newBoundedElastic(2, 4, "photo-check-delete-test")

    /** Runs inside the upload's first look, after its enrollment check and before its read of the submission. */
    @Volatile private var duringFirstLook: () -> Unit = {}

    private val uploads by lazy {
        val enrollments = object : EnrollmentService by enrollmentService {
            override fun isEnrolledInCourse(courseId: String, userId: String): Boolean =
                enrollmentService.isEnrolledInCourse(courseId, userId).also { duringFirstLook() }
        }
        AttachmentServiceImpl(
            exerciseRepo, submissionRepo, attachmentRepo, studentAnswerRepo, questionRepo, userRepo, exerciseService, enrollments, storage,
            AttachmentMapper(storage), transactionTemplate, entityManager,
            { _, _ -> byteArrayOf(1, 2, 3) },
            scheduler
        )
    }

    /** The real sweep on the fake storage: what a delete's pass in the request runs. */
    private val sweep by lazy { AttachmentSweepJob(attachmentRepo, storage, transactionTemplate) }

    @BeforeEach
    fun onlyOnThisMachine() {
        assumeTrue(MigrationCheckGuard.isLocal(MigrationCheckGuard.urlOf(dataSource)))
    }

    @AfterEach
    fun closeScheduler() = scheduler.dispose()

    /**
     * Two courses. The first: modules m1 and m2; m1 holds lessons l1 and l2; l1 holds exercises e1 and e2,
     * l2 holds e3; m2's lesson l3 holds e4. The second course's lesson l5 holds e5. Every exercise has a
     * student's submission with one READY, one PENDING and one DELETING photo. The teacher created the
     * first course and teaches the second; the student is enrolled in both.
     */
    private inner class Tree {
        val tag = UUID.randomUUID().toString().take(8)
        val base = System.currentTimeMillis()
        val teacher = "usr_t$tag"
        val student = "usr_s$tag"
        val course = "crs_a$tag"
        val otherCourse = "crs_b$tag"
        val exercises = listOf("e1", "e2", "e3", "e4", "e5")

        fun ex(name: String) = "exc_$name$tag"
        fun sub(name: String) = "sub_$name$tag"
        fun att(name: String, status: String) = "att_${name}_${status.lowercase()}$tag"
        fun key(name: String, status: String) = "submissions/${sub(name)}/${att(name, status)}.jpg"

        init {
            for (user in listOf(teacher, student)) {
                jdbc.update(
                    "INSERT INTO users (id, username, name, email, email_verified, status, created_at, updated_at) VALUES (?, ?, 'U', ?, true, 'ACTIVE', ?, ?)",
                    user, user, "$user@school.test", base, base
                )
            }
            for (c in listOf(course, otherCourse)) {
                jdbc.update(
                    "INSERT INTO courses (id, code, title, visibility, created_by, settings, created_at, updated_at) " +
                        "VALUES (?, ?, 'C', 'PRIVATE', ?, '{}', ?, ?)",
                    c, "c${c.takeLast(9)}", teacher, base, base
                )
            }
            for (c in listOf(course, otherCourse)) {
                jdbc.update(
                    "INSERT INTO enrollments (id, course_id, user_id, role, status, joined_at, created_at, updated_at) " +
                        "VALUES (?, ?, ?, 'LEARNER', 'ACTIVE', ?, ?, ?)",
                    "enr_${c.takeLast(9)}", c, student, base, base, base
                )
            }
            module("m1", course); module("m2", course); module("m5", otherCourse)
            lesson("l1", "m1"); lesson("l2", "m1"); lesson("l3", "m2"); lesson("l5", "m5")
            mapOf("e1" to "l1", "e2" to "l1", "e3" to "l2", "e4" to "l3", "e5" to "l5").forEach { (e, l) -> exercise(e, l) }
        }

        private fun module(name: String, courseId: String) = jdbc.update(
            "INSERT INTO modules (id, course_id, title, order_index, created_at, updated_at) VALUES (?, ?, 'M', 0, ?, ?)",
            "mod_$name$tag", courseId, base, base
        )

        private fun lesson(name: String, module: String) = jdbc.update(
            "INSERT INTO lessons (id, module_id, title, order_index, created_at, updated_at) VALUES (?, ?, 'L', 0, ?, ?)",
            "les_$name$tag", "mod_$module$tag", base, base
        )

        private fun exercise(name: String, lesson: String) {
            jdbc.update(
                "INSERT INTO exercises (id, lesson_id, title, type, settings, order_index, created_at, updated_at) " +
                    "VALUES (?, ?, 'Draw', 'OPEN_ANSWER', '{\"allowPhotos\": true}', 0, ?, ?)",
                ex(name), "les_$lesson$tag", base, base
            )
            jdbc.update(
                "INSERT INTO submissions (id, exercise_id, user_id, status, created_at, updated_at) VALUES (?, ?, ?, 'DRAFT', ?, ?)",
                sub(name), ex(name), student, base, base
            )
            for (status in listOf("READY", "PENDING", "DELETING")) {
                jdbc.update(
                    "INSERT INTO submission_attachments (id, submission_id, kind, status, object_key, content_type, size_bytes, created_at, updated_at) " +
                        "VALUES (?, ?, 'IMAGE', ?, ?, 'image/jpeg', 3, ?, ?)",
                    att(name, status), sub(name), status, key(name, status), base, base
                )
            }
        }

        /** Every photo of this tree by id, with its status. */
        fun statuses(): Map<String, String> = jdbc.queryForList(
            "SELECT a.id, a.status FROM submission_attachments a JOIN submissions s ON s.id = a.submission_id " +
                "WHERE s.user_id = ?", student
        ).associate { it["id"] as String to it["status"] as String }

        /** What the tree holds before any delete. */
        fun initial(): Map<String, String> =
            exercises.flatMap { e -> listOf("READY", "PENDING", "DELETING").map { att(e, it) to it } }.toMap()

        /** [initial] with the READY photo of each exercise named turned DELETING. */
        fun afterDeleting(vararg names: String): Map<String, String> =
            initial() + names.associate { att(it, "READY") to "DELETING" }

        fun hidden(name: String): Boolean =
            jdbc.queryForObject("SELECT deleted_at IS NOT NULL FROM exercises WHERE id = ?", Boolean::class.java, ex(name))!!

        /** The four deletes, each as the teacher calls it. */
        val deletes: Map<String, () -> Unit> = linkedMapOf(
            "exercise" to { exerciseService.deleteExercise(ex("e1"), teacher).block(Duration.ofSeconds(30)) },
            "lesson" to { lessonService.deleteLesson("les_l1$tag", teacher).block(Duration.ofSeconds(30)) },
            "module" to { moduleService.deleteModule("mod_m1$tag", teacher).block(Duration.ofSeconds(30)) },
            "course" to { courseService.deleteCourse(course, teacher).block(Duration.ofSeconds(30)) },
        )

        /** A new photo of the student's on e1, through the real upload. */
        fun upload() = uploads.upload(ex("e1"), student, MockMultipartFile("file", "cat.jpg", "image/jpeg", byteArrayOf(9)))
            .block(Duration.ofSeconds(30))!!

        /** The upload's own row on e1: the one photo there that the tree did not make. */
        fun uploadedRow(): Map<String, Any>? = jdbc.queryForList(
            "SELECT id, status, object_key FROM submission_attachments WHERE submission_id = ? AND id NOT LIKE ?",
            sub("e1"), "att_e1_%"
        ).singleOrNull()

        /** No photo of this tree is READY under a hidden exercise. */
        fun noReadyUnderHidden() {
            val ready = jdbc.queryForObject(
                "SELECT count(*) FROM submission_attachments a JOIN submissions s ON s.id = a.submission_id " +
                    "JOIN exercises e ON e.id = s.exercise_id WHERE s.user_id = ? AND a.status = 'READY' AND e.deleted_at IS NOT NULL",
                Int::class.java, student
            )
            assertEquals(0, ready, "READY photos under a hidden exercise")
        }
    }

    private companion object {
        val KINDS = listOf("exercise", "lesson", "module", "course")
    }

    /** Waits until Postgres shows [count] lock requests waiting in this database. */
    private fun awaitWaiting(count: Int) {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(20)
        while (System.nanoTime() < deadline) {
            val waiting = jdbc.queryForObject(
                "SELECT count(*) FROM pg_locks l JOIN pg_stat_activity a ON a.pid = l.pid " +
                    "WHERE NOT l.granted AND a.datname = current_database()",
                Int::class.java
            )!!
            if (waiting >= count) return
            Thread.sleep(20)
        }
        throw AssertionError("$count lock requests never waited")
    }

    @Test
    fun `each delete marks exactly the READY photos under its parent, after hiding the exercises`() {
        val expected = mapOf(
            "exercise" to arrayOf("e1"),
            "lesson" to arrayOf("e1", "e2"),
            "module" to arrayOf("e1", "e2", "e3"),
            "course" to arrayOf("e1", "e2", "e3", "e4"),
        )
        for ((kind, marked) in expected) {
            val t = Tree()
            assertEquals(t.initial(), t.statuses())

            t.deletes.getValue(kind)()

            assertEquals(t.afterDeleting(*marked), t.statuses(), "after the $kind delete")
            for (e in t.exercises) assertEquals(e in marked, t.hidden(e), "$e hidden after the $kind delete")
        }
    }

    @Test
    fun `the mark reaches photos through the foreign keys once the exercises are hidden in the same transaction`() {
        val t = Tree()
        val marks = linkedMapOf<String, () -> Int>(
            "exercise" to { attachmentRepo.markDeletingByExerciseId(t.ex("e1")) },
            "lesson" to { attachmentRepo.markDeletingByLessonId("les_l1${t.tag}") },
            "module" to { attachmentRepo.markDeletingByModuleId("mod_m1${t.tag}") },
            "course" to { attachmentRepo.markDeletingByCourseId(t.course) },
        )
        val counts = marks.mapValues { (_, mark) ->
            // Hidden first, in the same transaction, as the deletes do; rolled back so each starts alike.
            transactionTemplate.execute { status ->
                jdbc.update("UPDATE exercises SET deleted_at = 1 WHERE id LIKE ?", "exc_%${t.tag}")
                mark().also { status.setRollbackOnly() }
            }
        }

        assertEquals(mapOf("exercise" to 1, "lesson" to 2, "module" to 3, "course" to 4), counts)
        assertEquals(t.initial(), t.statuses())
    }

    @Test
    fun `a delete committed while an upload is between its two transactions leaves the photo DELETING, never READY`() {
        for (kind in KINDS) {
            val t = Tree()
            // The delete runs, and commits, while the photo is on its way to storage.
            storage.onPut = { t.deletes.getValue(kind)() }

            val e = runCatching { t.upload() }.exceptionOrNull()

            assertTrue(e is ResponseStatusException && e.statusCode.value() == HttpStatus.CONFLICT.value(), "$kind: answered $e")
            assertEquals("DELETING", t.uploadedRow()?.get("status"), "$kind: the upload's row")
            t.noReadyUnderHidden()
        }
    }

    @Test
    fun `a delete that starts while an upload's second transaction holds the exercise marks the photo it turned READY`() {
        for (kind in KINDS) {
            val t = Tree()
            var uploaded: Result<*>? = null
            dataSource.connection.use { holder ->
                holder.autoCommit = false
                var deleter: Thread? = null
                var deleteFailure: Throwable? = null
                // Once the photo is stored, hold its row, so the second transaction stops there holding the
                // exercise's shared lock and the submission; then start the delete, which must wait for it.
                storage.onPut = {
                    val id = t.uploadedRow()!!["id"] as String
                    holder.prepareStatement("SELECT id FROM submission_attachments WHERE id = ? FOR UPDATE").use {
                        it.setString(1, id)
                        it.executeQuery().close()
                    }
                    deleter = thread {
                        awaitWaiting(1)
                        deleteFailure = runCatching { t.deletes.getValue(kind)() }.exceptionOrNull()
                    }
                }
                val upload = thread { uploaded = runCatching { t.upload() } }
                // The upload waits for the holder, the delete waits for the upload's exercise lock.
                awaitWaiting(2)
                holder.rollback()
                upload.join(30_000)
                deleter!!.join(30_000)
                assertEquals(null, deleteFailure, "$kind: the delete")
            }

            // The upload got there first and answered READY; the delete then marked it.
            assertTrue(uploaded!!.isSuccess, "$kind: the upload answered $uploaded")
            assertEquals("DELETING", t.uploadedRow()?.get("status"), "$kind: the upload's row")
            assertTrue(t.hidden("e1"), "$kind: e1 hidden")
            t.noReadyUnderHidden()
        }
    }

    /**
     * Why the deletes leave PENDING rows alone. The delete and its pass run while the photo is still on its
     * way to storage; the object lands after both. The row must outlive that, or the object stays in the
     * bucket with no row naming it, and nothing would ever delete it.
     */
    @Test
    fun `a delete and its pass during an upload's put leave no object behind that no row names`() {
        for (kind in KINDS) {
            val t = Tree()
            storage.onPut = {
                t.deletes.getValue(kind)()
                sweep.sweepOnce()
            }

            runCatching { t.upload() }

            val row = t.uploadedRow()
            assertNotNull(row, "$kind: the upload's row was removed before its object landed")
            assertEquals("DELETING", row!!["status"], kind)
            assertTrue(row["object_key"] in storage.objects, "$kind: the object landed")
            // The next pass deletes both (more than one if other tests left rows in this database).
            repeat(5) { sweep.sweepOnce() }
            assertEquals(null, t.uploadedRow(), kind)
            assertTrue(storage.objects.none { it.contains(t.tag) }, "$kind: objects left ${storage.objects}")
        }
    }

    /**
     * The first look reads the student's submission, and then its exercise, which outside a transaction
     * was a select of its own: a delete committing between the two made that select throw and the upload
     * answer 500. Each delete here commits, from its own thread, right after the submission is read,
     * before the look's next statement.
     */
    @Test
    fun `a delete committing during the upload's first look answers 409, never 500, and leaves no row`() {
        for (kind in KINDS) {
            val t = Tree()
            var deleted = false
            var failure: Throwable? = null
            AfterSubmissionReadInspector.hook = {
                thread { failure = runCatching { t.deletes.getValue(kind)() }.exceptionOrNull() }.join(30_000)
                deleted = true
            }
            duringFirstLook = {
                AfterSubmissionReadInspector.sawSubmissionRead = false
                AfterSubmissionReadInspector.thread = Thread.currentThread()
            }
            val putsBefore = storage.objects.size

            val e = try {
                runCatching { t.upload() }.exceptionOrNull()
            } finally {
                duringFirstLook = {}
                AfterSubmissionReadInspector.thread = null
                AfterSubmissionReadInspector.hook = {}
            }

            assertTrue(deleted, "$kind: the delete never ran inside the first look")
            assertEquals(null, failure, "$kind: the delete")
            assertTrue(e is ResponseStatusException && e.statusCode.value() == HttpStatus.CONFLICT.value(), "$kind: answered $e")
            assertEquals(null, t.uploadedRow(), "$kind: a row was left")
            assertEquals(putsBefore, storage.objects.size, "$kind: something was stored")
        }
    }

    @Test
    fun `the sweep ages out a PENDING row at 61 minutes and not at 59, and deletes DELETING rows under a hidden exercise`() {
        val t = Tree()
        val now = System.currentTimeMillis()
        jdbc.update("UPDATE submission_attachments SET updated_at = ? WHERE id = ?", now - 61 * 60_000L, t.att("e1", "PENDING"))
        jdbc.update("UPDATE submission_attachments SET updated_at = ? WHERE id = ?", now - 59 * 60_000L, t.att("e2", "PENDING"))
        t.deletes.getValue("exercise")()  // e1 hidden; its READY photo DELETING

        // Other tests' rows may share the database: run until nothing of ours is left to sweep.
        repeat(5) { sweep.sweepOnce() }

        val left = t.statuses()
        assertEquals(null, left[t.att("e1", "PENDING")], "61 minutes old: aged out and swept")
        assertEquals("PENDING", left[t.att("e2", "PENDING")], "59 minutes old: stays")
        assertEquals(null, left[t.att("e1", "READY")], "marked by the delete and swept")
        assertTrue(left.values.none { it == "DELETING" }, "every DELETING row swept: $left")
        assertTrue(t.key("e1", "PENDING") in storage.deleted)
        assertTrue(t.key("e1", "READY") in storage.deleted)
        // Untouched: the READY and the young PENDING photos of every other exercise.
        for (e in listOf("e2", "e3", "e4", "e5")) assertEquals("READY", left[t.att(e, "READY")], e)
    }
}
