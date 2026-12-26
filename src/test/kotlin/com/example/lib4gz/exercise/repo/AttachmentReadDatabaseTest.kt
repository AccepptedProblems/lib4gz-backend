package com.example.lib4gz.exercise.repo

import com.example.lib4gz.MigrationCheckGuard
import com.example.lib4gz.auth.job.RefreshTokenCleanupJob
import com.example.lib4gz.auth.job.RegistrationCleanupJob
import com.example.lib4gz.board.job.BoardAttachmentSweepJob
import com.example.lib4gz.common.notification.inbox.InboxCleanupJob
import com.example.lib4gz.common.storage.ObjectStorage
import com.example.lib4gz.common.utils.ExpandTokens
import com.example.lib4gz.exercise.job.AttachmentSweepJob
import com.example.lib4gz.exercise.model.entity.AttachmentStatus
import com.example.lib4gz.exercise.service.ExerciseService
import com.example.lib4gz.exercise.service.LessonSubmissionsService
import org.hibernate.resource.jdbc.spi.StatementInspector
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable
import org.mockito.ArgumentMatchers.anyString
import org.mockito.Mockito.`when`
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.context.annotation.Import
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.test.context.bean.override.mockito.MockitoBean
import org.springframework.transaction.support.TransactionTemplate
import java.time.Duration
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import javax.sql.DataSource

/** Every statement Hibernate sends while [recording] is on. Named in this test's properties. */
class RecordingStatementInspector : StatementInspector {
    override fun inspect(sql: String): String {
        if (recording) statements += sql
        return sql
    }

    companion object {
        val statements = CopyOnWriteArrayList<String>()
        @Volatile var recording = false
    }
}

/**
 * The photos in what people read, against a real Postgres: what the student's answering screen and
 * the teacher's drawer receive, and that each read costs exactly one more statement, counted from
 * the SQL Hibernate really sends (hidden loads included). Runs only inside the migration check, and
 * only when the resolved datasource is on localhost: it writes rows. Storage is a mock that is on and
 * signs links; nothing reaches a bucket.
 */
@EnabledIfEnvironmentVariable(named = "MIGRATION_CHECK", matches = "true")
@Import(MigrationCheckGuard::class)
@SpringBootTest(
    properties = [
        "spring.flyway.enabled=\${MIGRATION_CHECK:false}",
        "spring.jpa.hibernate.ddl-auto=\${MIGRATION_SCHEMA_CHECK:none}",
        "spring.jpa.properties.hibernate.boot.allow_jdbc_metadata_access=false",
        "spring.jpa.properties.hibernate.session_factory.statement_inspector=com.example.lib4gz.exercise.repo.RecordingStatementInspector",
    ]
)
class AttachmentReadDatabaseTest {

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

    @MockitoBean
    private lateinit var storage: ObjectStorage

    @Autowired private lateinit var exerciseService: ExerciseService
    @Autowired private lateinit var lessonSubmissionsService: LessonSubmissionsService
    @Autowired private lateinit var submissionAttachmentRepo: SubmissionAttachmentRepo
    @Autowired private lateinit var transactionTemplate: TransactionTemplate
    @Autowired private lateinit var jdbc: JdbcTemplate
    @Autowired private lateinit var dataSource: DataSource

    @BeforeEach
    fun setUp() {
        assumeTrue(MigrationCheckGuard.isLocal(MigrationCheckGuard.urlOf(dataSource)))
        `when`(storage.enabled).thenReturn(true)
        `when`(storage.presignView(anyString(), org.mockito.ArgumentMatchers.any(Duration::class.java) ?: Duration.ZERO))
            .thenAnswer { "https://view.test/${it.arguments[0]}" }
    }

    /**
     * Three open answer exercises with a submission each by one student. The first carries two READY
     * photos (the newer one inserted first), a PENDING and a DELETING one; the second none; the third
     * one READY. Another student's submission of the first exercise carries a READY photo.
     */
    private inner class Fixture {
        val tag = UUID.randomUUID().toString().take(8)
        val base = System.currentTimeMillis()
        val teacher = "usr_t$tag"
        val student = "usr_s$tag"
        val other = "usr_o$tag"
        val lesson = "les_$tag"
        val exercises = (1..3).map { "exc_$it$tag" }
        val submissions = (1..3).map { "sub_$it$tag" }
        val otherSubmission = "sub_o$tag"

        init {
            listOf(teacher, student, other).forEach { addUser(it) }
            jdbc.update(
                "INSERT INTO courses (id, code, title, visibility, created_by, settings, created_at, updated_at) " +
                    "VALUES (?, ?, 'C', 'PRIVATE', ?, '{}', ?, ?)",
                "crs_$tag", "c$tag", teacher, base, base
            )
            jdbc.update(
                "INSERT INTO enrollments (id, course_id, user_id, role, status, joined_at, created_at, updated_at) " +
                    "VALUES (?, ?, ?, 'LEARNER', 'ACTIVE', ?, ?, ?)",
                "enr_$tag", "crs_$tag", student, base, base, base
            )
            jdbc.update(
                "INSERT INTO modules (id, course_id, title, order_index, created_at, updated_at) VALUES (?, ?, 'M', 0, ?, ?)",
                "mod_$tag", "crs_$tag", base, base
            )
            jdbc.update(
                "INSERT INTO lessons (id, module_id, title, order_index, created_at, updated_at) VALUES (?, ?, 'L', 0, ?, ?)",
                lesson, "mod_$tag", base, base
            )
            exercises.forEachIndexed { i, id ->
                jdbc.update(
                    "INSERT INTO exercises (id, lesson_id, title, type, settings, order_index, created_at, updated_at) " +
                        "VALUES (?, ?, 'E', 'OPEN_ANSWER', '{\"allowPhotos\":true}', ?, ?, ?)",
                    id, lesson, i, base, base
                )
                jdbc.update(
                    "INSERT INTO questions (id, exercise_id, content, order_index, created_at, updated_at) VALUES (?, ?, 'E', 0, ?, ?)",
                    "qst_${i + 1}$tag", id, base, base
                )
                submission(submissions[i], id, student)
                jdbc.update(
                    "INSERT INTO student_answers (id, question_id, submission_id, answer, created_at, updated_at) VALUES (?, ?, ?, 'x', ?, ?)",
                    "ans_${i + 1}$tag", "qst_${i + 1}$tag", submissions[i], base, base
                )
            }
            submission(otherSubmission, exercises[0], other)
            attachment("att_new$tag", submissions[0], AttachmentStatus.READY, base + 20)
            attachment("att_old$tag", submissions[0], AttachmentStatus.READY, base + 10)
            attachment("att_pen$tag", submissions[0], AttachmentStatus.PENDING, base + 1)
            attachment("att_del$tag", submissions[0], AttachmentStatus.DELETING, base + 2)
            attachment("att_3$tag", submissions[2], AttachmentStatus.READY, base + 5)
            attachment("att_oth$tag", otherSubmission, AttachmentStatus.READY, base + 5)
        }

        fun addUser(id: String) {
            jdbc.update(
                "INSERT INTO users (id, username, name, email, email_verified, status, created_at, updated_at) VALUES (?, ?, 'U', ?, true, 'ACTIVE', ?, ?)",
                id, id, "$id@school.test", base, base
            )
        }

        fun submission(id: String, exerciseId: String, userId: String) {
            jdbc.update(
                "INSERT INTO submissions (id, exercise_id, user_id, status, created_at, updated_at) VALUES (?, ?, ?, 'DRAFT', ?, ?)",
                id, exerciseId, userId, base, base
            )
        }

        fun attachment(id: String, submissionId: String, status: AttachmentStatus, createdAt: Long) {
            jdbc.update(
                "INSERT INTO submission_attachments (id, submission_id, kind, status, object_key, content_type, size_bytes, created_at, updated_at) " +
                    "VALUES (?, ?, 'IMAGE', ?, ?, 'image/jpeg', 100, ?, ?)",
                id, submissionId, status.name, "submissions/$submissionId/$id.jpg", createdAt, createdAt
            )
        }
    }

    private fun <T> recorded(block: () -> T): Pair<T, List<String>> {
        RecordingStatementInspector.statements.clear()
        RecordingStatementInspector.recording = true
        try {
            return block() to RecordingStatementInspector.statements.toList()
        } finally {
            RecordingStatementInspector.recording = false
        }
    }

    private fun List<String>.onAttachments() = filter { it.contains("submission_attachments") }

    @Test
    fun `the batch query is one statement for three submissions and loads nothing else`() {
        val f = Fixture()

        val (rows, statements) = recorded { submissionAttachmentRepo.findReadyBySubmissionIds(f.submissions) }

        assertEquals(1, statements.size, statements.joinToString("\n"))
        assertEquals(listOf("att_3${f.tag}", "att_old${f.tag}", "att_new${f.tag}"), rows.map { it.id })
        assertTrue(rows.all { it.status == AttachmentStatus.READY })
    }

    @Test
    fun `the student's answering screen gets READY photos oldest first, in exactly one more statement`() {
        val f = Fixture()
        val read = {
            exerciseService.listLessonExercises(f.lesson, f.student, ExpandTokens.parse("mySubmission"))
                .collectList().block()!!
        }

        val (responses, statements) = recorded(read)
        `when`(storage.enabled).thenReturn(false)
        val (withStorageOff, statementsOff) = recorded(read)

        val photos = responses.associate { it.id to it.mySubmission!!.attachments!!.map { a -> a.id } }
        assertEquals(listOf("att_old${f.tag}", "att_new${f.tag}"), photos.getValue(f.exercises[0]))
        assertEquals(emptyList<String>(), photos.getValue(f.exercises[1]))
        assertEquals(listOf("att_3${f.tag}"), photos.getValue(f.exercises[2]))
        assertEquals(
            "https://view.test/submissions/${f.submissions[0]}/att_old${f.tag}.jpg",
            responses[0].mySubmission!!.attachments!![0].url
        )
        assertEquals(1, statements.onAttachments().size, statements.joinToString("\n"))
        assertEquals(statementsOff.size + 1, statements.size, statements.joinToString("\n"))
        assertEquals(0, statementsOff.onAttachments().size)
        assertTrue(withStorageOff.all { it.mySubmission!!.attachments == emptyList<Any>() })
    }

    @Test
    fun `the teacher's drawer gets every student's READY photos in exactly one more statement`() {
        val f = Fixture()
        val read = {
            lessonSubmissionsService.getLessonSubmissions(f.lesson, f.teacher, ExpandTokens.parse("answers")).block()!!
        }

        val (response, statements) = recorded(read)
        `when`(storage.enabled).thenReturn(false)
        val (_, statementsOff) = recorded(read)

        val photos = response.exercises.flatMap { it.submissions }.associate { it.id to it.attachments!!.map { a -> a.id } }
        assertEquals(listOf("att_old${f.tag}", "att_new${f.tag}"), photos.getValue(f.submissions[0]))
        assertEquals(emptyList<String>(), photos.getValue(f.submissions[1]))
        assertEquals(listOf("att_3${f.tag}"), photos.getValue(f.submissions[2]))
        assertEquals(listOf("att_oth${f.tag}"), photos.getValue(f.otherSubmission))
        assertEquals(1, statements.onAttachments().size, statements.joinToString("\n"))
        assertEquals(statementsOff.size + 1, statements.size, statements.joinToString("\n"))
    }

    @Test
    fun `without answers the drawer carries no photos and reads none`() {
        val f = Fixture()

        val (response, statements) = recorded {
            lessonSubmissionsService.getLessonSubmissions(f.lesson, f.teacher, ExpandTokens.EMPTY).block()!!
        }

        assertTrue(response.exercises.flatMap { it.submissions }.all { it.answers == null && it.attachments == null })
        assertEquals(0, statements.onAttachments().size)
    }

    private fun submissionToken(courseId: String): Long? =
        jdbc.queryForList(
            "SELECT last_update FROM course_resource_freshness WHERE course_id = ? AND resource_type = 'SUBMISSION'",
            Long::class.java, courseId
        ).firstOrNull()

    /** The upload's last step: a PENDING row made READY through the entity, committed. */
    private fun markReady(attachmentId: String) {
        transactionTemplate.execute {
            submissionAttachmentRepo.findForUpdate(attachmentId)!!.status = AttachmentStatus.READY
        }
    }

    @Test
    fun `a photo made READY bumps the teacher's SUBMISSION token, but not on a DRAFT submission`() {
        val f = Fixture()
        val course = "crs_${f.tag}"
        f.attachment("att_a${f.tag}", f.submissions[1], AttachmentStatus.PENDING, f.base)
        f.attachment("att_b${f.tag}", f.submissions[1], AttachmentStatus.PENDING, f.base)

        markReady("att_a${f.tag}")
        assertEquals(null, submissionToken(course))

        jdbc.update("UPDATE submissions SET status = 'SUBMITTED' WHERE id = ?", f.submissions[1])
        markReady("att_b${f.tag}")
        assertTrue((submissionToken(course) ?: 0) > 0)
    }
}
