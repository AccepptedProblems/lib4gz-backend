package com.example.lib4gz.exercise.repo

import com.example.lib4gz.MigrationCheckGuard
import com.example.lib4gz.auth.job.RefreshTokenCleanupJob
import com.example.lib4gz.auth.job.RegistrationCleanupJob
import com.example.lib4gz.auth.repo.UserRepo
import com.example.lib4gz.board.job.BoardAttachmentSweepJob
import com.example.lib4gz.common.exception.BadRequestException
import com.example.lib4gz.common.exception.ResourceNotFoundException
import com.example.lib4gz.common.notification.inbox.InboxCleanupJob
import com.example.lib4gz.common.storage.ObjectStorage
import com.example.lib4gz.courses.service.EnrollmentService
import com.example.lib4gz.exercise.job.AttachmentSweepJob
import com.example.lib4gz.exercise.model.mapper.AttachmentMapper
import com.example.lib4gz.exercise.service.AttachmentServiceImpl
import com.example.lib4gz.exercise.service.ExerciseService
import jakarta.persistence.EntityManager
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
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
import java.sql.Connection
import java.time.Duration
import java.util.UUID
import java.util.concurrent.CyclicBarrier
import java.util.concurrent.TimeUnit
import javax.sql.DataSource
import kotlin.concurrent.thread

/**
 * The upload's locks against a real Postgres: the limit of 5 under two uploads at once, and a photo
 * never READY under a hidden exercise. Runs only inside the migration check, and only when the resolved
 * datasource is on localhost: it writes rows. The service is the real one on the real repositories and
 * transactions; only the photo check and storage are stand-ins. Each test makes its own rows.
 *
 * Each race is held open by the database itself, not by timing: a second connection holds a lock the
 * upload needs, the test waits until Postgres shows the upload's statements waiting, then lets go.
 * Remove the submission lock or the exercise's shared lock and these tests fail.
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
class AttachmentDatabaseTest {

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

    @Autowired private lateinit var exerciseRepo: com.example.lib4gz.exercise.repo.ExerciseRepo
    @Autowired private lateinit var submissionRepo: SubmissionRepo
    @Autowired private lateinit var attachmentRepo: SubmissionAttachmentRepo
    @Autowired private lateinit var studentAnswerRepo: StudentAnswerRepo
    @Autowired private lateinit var questionRepo: QuestionRepo
    @Autowired private lateinit var userRepo: UserRepo
    @Autowired private lateinit var exerciseService: ExerciseService
    @Autowired private lateinit var enrollmentService: EnrollmentService
    @Autowired private lateinit var transactionTemplate: TransactionTemplate
    @Autowired private lateinit var entityManager: EntityManager
    @Autowired private lateinit var jdbc: JdbcTemplate
    @Autowired private lateinit var dataSource: DataSource

    /** Storage that keeps nothing; [onPut] runs inside each put. */
    private class FakeStorage : ObjectStorage {
        override val enabled = true
        @Volatile var onPut: () -> Unit = {}
        val puts = java.util.concurrent.atomic.AtomicInteger()
        val deletes = java.util.concurrent.atomic.AtomicInteger()
        override fun put(key: String, bytes: ByteArray, contentType: String) { puts.incrementAndGet(); onPut() }
        override fun presignView(key: String, ttl: Duration) = "https://view.test/$key"
        override fun delete(keys: List<String>) { deletes.addAndGet(keys.size) }
    }

    private val storage = FakeStorage()
    @Volatile private var onCheck: () -> Unit = {}
    private val scheduler = Schedulers.newBoundedElastic(2, 4, "photo-check-db-test")

    private val service by lazy {
        AttachmentServiceImpl(
            exerciseRepo, submissionRepo, attachmentRepo, studentAnswerRepo, questionRepo, userRepo, exerciseService, enrollmentService, storage,
            AttachmentMapper(storage), transactionTemplate, entityManager,
            { _, _ -> onCheck(); byteArrayOf(1, 2, 3) },
            scheduler
        )
    }

    @BeforeEach
    fun onlyOnThisMachine() {
        assumeTrue(MigrationCheckGuard.isLocal(MigrationCheckGuard.urlOf(dataSource)))
    }

    @AfterEach
    fun closeScheduler() = scheduler.dispose()

    /** An open answer exercise taking photos, made by its student, who owns a DRAFT submission with [photos] READY photos. */
    private inner class Fixture(photos: Int) {
        val tag = UUID.randomUUID().toString().take(8)
        val base = System.currentTimeMillis()
        val student = "usr_s$tag"
        val exercise = "exc_$tag"
        val submission = "sub_$tag"

        init {
            jdbc.update(
                "INSERT INTO users (id, username, name, email, email_verified, status, created_at, updated_at) VALUES (?, ?, 'U', ?, true, 'ACTIVE', ?, ?)",
                student, student, "$student@school.test", base, base
            )
            jdbc.update(
                "INSERT INTO courses (id, code, title, visibility, created_by, settings, created_at, updated_at) " +
                    "VALUES (?, ?, 'C', 'PRIVATE', ?, '{}', ?, ?)",
                "crs_$tag", "c$tag", student, base, base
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
                    "VALUES (?, ?, 'Draw', 'OPEN_ANSWER', '{\"allowPhotos\": true}', 0, ?, ?)",
                exercise, "les_$tag", base, base
            )
            jdbc.update(
                "INSERT INTO submissions (id, exercise_id, user_id, status, created_at, updated_at) VALUES (?, ?, ?, 'DRAFT', ?, ?)",
                submission, exercise, student, base, base
            )
            repeat(photos) {
                val id = "att_${it}_$tag"
                jdbc.update(
                    "INSERT INTO submission_attachments (id, submission_id, kind, status, object_key, content_type, size_bytes, created_at, updated_at) " +
                        "VALUES (?, ?, 'IMAGE', 'READY', ?, 'image/jpeg', 3, ?, ?)",
                    id, submission, "submissions/$submission/$id.jpg", base, base
                )
            }
        }

        fun upload() = service.upload(exercise, student, MockMultipartFile("file", "cat.jpg", "image/jpeg", byteArrayOf(9)))
            .block(Duration.ofSeconds(30))!!

        fun hide(connection: Connection? = null) {
            val sql = "UPDATE exercises SET deleted_at = ${System.currentTimeMillis()} WHERE id = '$exercise'"
            if (connection == null) jdbc.update(sql) else connection.createStatement().use { it.executeUpdate(sql) }
        }

        fun statuses(): Map<String, Int> =
            jdbc.queryForList("SELECT status, count(*) AS n FROM submission_attachments WHERE submission_id = ? GROUP BY status", submission)
                .associate { it["status"] as String to (it["n"] as Number).toInt() }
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

    /**
     * Hides [f]'s exercise in a transaction of its own, left open until some other statement waits on it,
     * then committed. The upload must lock the exercise row to see the delete.
     */
    private fun startDelete(f: Fixture) {
        val deleter = dataSource.connection
        deleter.autoCommit = false
        f.hide(deleter)
        thread {
            deleter.use {
                try { awaitWaiting(1) } finally { it.commit() }
            }
        }
    }

    @Test
    fun `two uploads racing on a submission with 4 photos end with 5, never 6`() {
        val f = Fixture(photos = 4)
        val barrier = CyclicBarrier(2)
        onCheck = { barrier.await(20, TimeUnit.SECONDS) }
        val outcomes = java.util.concurrent.ConcurrentLinkedQueue<Any>()

        dataSource.connection.use { holder ->
            // Rows can be read but not added: each upload stops at its insert, holding whatever it locked.
            holder.autoCommit = false
            holder.createStatement().use { it.execute("LOCK TABLE submission_attachments IN SHARE MODE") }
            val uploads = (1..2).map {
                thread { outcomes += try { f.upload() } catch (e: Exception) { e } }
            }
            // One upload waits for the table, the other for the first one's submission lock (or, with
            // no such lock, for the table too, having counted 4 already).
            awaitWaiting(2)
            holder.rollback()
            uploads.forEach { it.join(30_000) }
        }

        val refused = outcomes.filterIsInstance<BadRequestException>()
        assertEquals(2, outcomes.size, "outcomes: $outcomes")
        assertEquals(1, refused.size, "outcomes: $outcomes")
        assertEquals("You can add up to 5 photos.", refused.single().message)
        assertEquals(mapOf("READY" to 5), f.statuses())
    }

    @Test
    fun `an exercise deleted between the first and the second transaction leaves the row DELETING, never READY`() {
        val f = Fixture(photos = 0)
        // The delete starts while the photo is in storage and commits only once the second transaction
        // waits on it, so that transaction must lock the exercise row to see it.
        storage.onPut = { startDelete(f) }

        val e = runCatching { f.upload() }.exceptionOrNull()
        assertTrue(e is ResponseStatusException && e.statusCode.value() == HttpStatus.CONFLICT.value(), "answered: $e")
        assertEquals(mapOf("DELETING" to 1), f.statuses())
    }

    @Test
    fun `an approval landing between the first and the second transaction leaves the row DELETING, never READY`() {
        val f = Fixture(photos = 0)
        // The teacher's approve is under way while the photo is in storage, and commits only once the
        // second transaction waits on it, so that transaction must lock the submission row to see it.
        storage.onPut = {
            val approver = dataSource.connection
            approver.autoCommit = false
            approver.createStatement().use { it.executeUpdate("UPDATE submissions SET status = 'APPROVED' WHERE id = '${f.submission}'") }
            thread {
                approver.use {
                    try { awaitWaiting(1) } finally { it.commit() }
                }
            }
        }

        val e = runCatching { f.upload() }.exceptionOrNull()
        assertTrue(e is BadRequestException && e.message == AttachmentServiceImpl.APPROVED, "answered: $e")
        assertEquals(mapOf("DELETING" to 1), f.statuses())
    }

    /**
     * The plan expected a DELETING row here. The first transaction locks the exercise before anything
     * else, since a submission of a hidden exercise cannot be loaded, so the upload stops there: no row,
     * nothing stored, never READY.
     */
    @Test
    fun `an upload whose first transaction starts after the delete is refused, with no row and nothing stored`() {
        for (deleteInProgress in listOf(false, true)) {
            val f = Fixture(photos = 0)
            // The first look saw the exercise; the delete lands during the photo check.
            onCheck = { if (deleteInProgress) startDelete(f) else f.hide() }
            val putsBefore = storage.puts.get()

            val e = runCatching { f.upload() }.exceptionOrNull()
            assertTrue(e is ResponseStatusException && e.statusCode.value() == HttpStatus.CONFLICT.value(), "answered: $e")
            assertEquals(emptyMap<String, Int>(), f.statuses())
            assertEquals(putsBefore, storage.puts.get())
        }
    }

    @Test
    fun `a remove deletes the row once storage confirms, and another person's or a hidden exercise's photo is not found`() {
        val f = Fixture(photos = 2)
        val notFound = runCatching { service.remove("att_0_${f.tag}", "usr_nobody").block(Duration.ofSeconds(30)) }.exceptionOrNull()
        assertTrue(notFound is ResourceNotFoundException, "answered: $notFound")

        service.remove("att_0_${f.tag}", f.student).block(Duration.ofSeconds(30))
        assertEquals(mapOf("READY" to 1), f.statuses())
        assertEquals(1, storage.deletes.get())

        f.hide()
        val hidden = runCatching { service.remove("att_1_${f.tag}", f.student).block(Duration.ofSeconds(30)) }.exceptionOrNull()
        assertTrue(hidden is ResourceNotFoundException, "answered: $hidden")
        assertEquals(1, storage.deletes.get())
    }
}
