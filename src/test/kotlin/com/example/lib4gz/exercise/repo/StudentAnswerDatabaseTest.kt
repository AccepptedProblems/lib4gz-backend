package com.example.lib4gz.exercise.repo

import com.example.lib4gz.MigrationCheckGuard
import com.example.lib4gz.auth.job.RefreshTokenCleanupJob
import com.example.lib4gz.auth.job.RegistrationCleanupJob
import com.example.lib4gz.board.job.BoardAttachmentSweepJob
import com.example.lib4gz.common.notification.inbox.InboxCleanupJob
import com.example.lib4gz.exercise.job.AttachmentSweepJob
import com.example.lib4gz.exercise.model.entity.StudentAnswer
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.context.annotation.Import
import org.springframework.dao.DataIntegrityViolationException
import org.springframework.dao.DuplicateKeyException
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.test.context.bean.override.mockito.MockitoBean
import java.sql.SQLException
import java.util.UUID
import javax.sql.DataSource

/**
 * The unique key on student_answers (submission_id, question_id) against a real Postgres. Runs only
 * inside the migration check, and only when the resolved datasource is on localhost: it writes rows.
 * See `Lib4gzApplicationTests`. Each test makes its own rows under a random tag.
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
class StudentAnswerDatabaseTest {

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

    @Autowired private lateinit var studentAnswerRepo: StudentAnswerRepo
    @Autowired private lateinit var submissionRepo: SubmissionRepo
    @Autowired private lateinit var questionRepo: QuestionRepo
    @Autowired private lateinit var jdbc: JdbcTemplate
    @Autowired private lateinit var dataSource: DataSource

    @BeforeEach
    fun onlyOnThisMachine() {
        assumeTrue(MigrationCheckGuard.isLocal(MigrationCheckGuard.urlOf(dataSource)))
    }

    /** One exercise with two questions, and a submission of it by each of two students. */
    private inner class Fixture {
        val tag = UUID.randomUUID().toString().take(8)
        val base = System.currentTimeMillis()
        val teacher = "usr_t$tag"
        val questionA = "qst_a$tag"
        val questionB = "qst_b$tag"
        val submission = "sub_a$tag"
        val otherSubmission = "sub_b$tag"

        init {
            addUser(teacher)
            jdbc.update(
                "INSERT INTO courses (id, code, title, visibility, created_by, settings, created_at, updated_at) " +
                    "VALUES (?, ?, 'C', 'PRIVATE', ?, '{}', ?, ?)",
                "crs_$tag", "c$tag", teacher, base, base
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
                "INSERT INTO exercises (id, lesson_id, title, type, order_index, created_at, updated_at) " +
                    "VALUES (?, ?, 'E', 'TEXT_ANSWER', 0, ?, ?)",
                "exc_$tag", "les_$tag", base, base
            )
            listOf(questionA, questionB).forEachIndexed { i, id ->
                jdbc.update(
                    "INSERT INTO questions (id, exercise_id, content, order_index, created_at, updated_at) VALUES (?, ?, 'Q', ?, ?, ?)",
                    id, "exc_$tag", i, base, base
                )
            }
            listOf(submission, otherSubmission).forEach { id ->
                val student = "usr_" + id.removePrefix("sub_")
                addUser(student)
                jdbc.update(
                    "INSERT INTO submissions (id, exercise_id, user_id, status, created_at, updated_at) VALUES (?, ?, ?, 'DRAFT', ?, ?)",
                    id, "exc_$tag", student, base, base
                )
            }
        }

        fun addUser(id: String) {
            jdbc.update(
                "INSERT INTO users (id, username, name, email, email_verified, status, created_at, updated_at) VALUES (?, ?, 'U', ?, true, 'ACTIVE', ?, ?)",
                id, id, "$id@school.test", base, base
            )
        }

        fun answer(id: String, submissionId: String, questionId: String) {
            jdbc.update(
                "INSERT INTO student_answers (id, question_id, submission_id, answer, created_at, updated_at) VALUES (?, ?, ?, 'x', ?, ?)",
                id, questionId, submissionId, base, base
            )
        }

        fun answersOf(submissionId: String, questionId: String): Int =
            jdbc.queryForObject(
                "SELECT count(*) FROM student_answers WHERE submission_id = ? AND question_id = ?",
                Int::class.java, submissionId, questionId
            )!!
    }

    private fun sqlStateOf(e: Throwable): String? =
        generateSequence(e) { it.cause }.filterIsInstance<SQLException>().firstOrNull()?.sqlState

    @Test
    fun `a second answer to one question of one submission is refused, by SQL and through the repository`() {
        val f = Fixture()
        f.answer("ans_1${f.tag}", f.submission, f.questionA)

        val bySql = assertThrows(DuplicateKeyException::class.java) {
            f.answer("ans_2${f.tag}", f.submission, f.questionA)
        }
        assertEquals("23505", sqlStateOf(bySql))

        val question = questionRepo.findById(f.questionA).orElseThrow()
        val submission = submissionRepo.findById(f.submission).orElseThrow()
        val byRepo = assertThrows(DataIntegrityViolationException::class.java) {
            studentAnswerRepo.saveAndFlush(StudentAnswer(id = "ans_3${f.tag}", question = question, submission = submission, answer = "y"))
        }
        assertEquals("23505", sqlStateOf(byRepo))

        assertEquals(1, f.answersOf(f.submission, f.questionA))
    }

    @Test
    fun `the key covers the pair only - another question or another submission takes its answer`() {
        val f = Fixture()
        f.answer("ans_1${f.tag}", f.submission, f.questionA)
        f.answer("ans_2${f.tag}", f.submission, f.questionB)
        f.answer("ans_3${f.tag}", f.otherSubmission, f.questionA)

        assertEquals(1, f.answersOf(f.submission, f.questionA))
        assertEquals(1, f.answersOf(f.submission, f.questionB))
        assertEquals(1, f.answersOf(f.otherSubmission, f.questionA))
    }
}
