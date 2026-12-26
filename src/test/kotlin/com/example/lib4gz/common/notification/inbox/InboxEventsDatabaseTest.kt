package com.example.lib4gz.common.notification.inbox

import com.example.lib4gz.MigrationCheckGuard
import com.example.lib4gz.auth.job.RefreshTokenCleanupJob
import com.example.lib4gz.auth.job.RegistrationCleanupJob
import com.example.lib4gz.board.job.BoardAttachmentSweepJob
import com.example.lib4gz.courses.model.entity.EnrollmentStatus
import com.example.lib4gz.courses.model.payload.EnrollmentRequest
import com.example.lib4gz.courses.model.payload.UpdateEnrollmentRequest
import com.example.lib4gz.courses.service.EnrollmentService
import com.example.lib4gz.exercise.job.AttachmentSweepJob
import com.example.lib4gz.exercise.repo.ExerciseRepo
import com.example.lib4gz.exercise.repo.ExerciseTitlesRow
import com.example.lib4gz.exercise.service.SubmissionService
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.context.annotation.Import
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.test.context.bean.override.mockito.MockitoBean
import java.util.UUID
import javax.sql.DataSource

/**
 * From an action in `courses/` or `exercise/` to the lines it leaves, against a real Postgres: who is told, the
 * titles a line holds, and what the end of an enrollment deletes. Runs only inside the migration check, and only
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
class InboxEventsDatabaseTest {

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

    @Autowired private lateinit var enrollments: EnrollmentService
    @Autowired private lateinit var submissions: SubmissionService
    @Autowired private lateinit var exerciseRepo: ExerciseRepo
    @Autowired private lateinit var jdbc: JdbcTemplate
    @Autowired private lateinit var dataSource: DataSource

    private val now = System.currentTimeMillis()
    private val tag = UUID.randomUUID().toString().take(8)
    private val course = "crs_$tag"
    private val otherCourse = "crs_o$tag"
    private val lesson = "les_$tag"
    private val exercise = "exc_$tag"
    private val creator = "usr_creator$tag"
    private val coTeacher = "usr_co$tag"
    private val student = "usr_student$tag"

    /** A course whose creator has no enrollment, with one active co-teacher, and a second course of the same creator. */
    @BeforeEach
    fun makeCourses() {
        assumeTrue(MigrationCheckGuard.isLocal(MigrationCheckGuard.urlOf(dataSource)))
        listOf(creator, coTeacher, student).forEach { addUser(it) }
        for ((id, code, title) in listOf(Triple(course, "c$tag", "Algebra"), Triple(otherCourse, "o$tag", "Biology"))) {
            jdbc.update(
                "INSERT INTO courses (id, code, title, visibility, created_by, settings, created_at, updated_at) " +
                    "VALUES (?, ?, ?, 'PRIVATE', ?, '{}', 1, 1)",
                id, code, title, creator
            )
        }
        enroll(coTeacher, "TEACHER")
        jdbc.update("INSERT INTO modules (id, course_id, title, order_index, created_at, updated_at) VALUES (?, ?, 'Numbers', 0, 1, 1)", "mod_$tag", course)
        jdbc.update("INSERT INTO lessons (id, module_id, title, order_index, created_at, updated_at) VALUES (?, ?, 'Fractions', 0, 1, 1)", lesson, "mod_$tag")
        jdbc.update(
            "INSERT INTO exercises (id, lesson_id, title, type, order_index, created_at, updated_at) VALUES (?, ?, 'Halves', 'TEXT_ANSWER', 0, 1, 1)",
            exercise, lesson
        )
    }

    private fun addUser(id: String) = jdbc.update(
        "INSERT INTO users (id, username, name, email, email_verified, status, created_at, updated_at) VALUES (?, ?, ?, ?, true, 'ACTIVE', 1, 1)",
        id, id, "Name $id", "$id@school.test"
    )

    /** Adds the row and returns its id. */
    private fun enroll(user: String, role: String, status: String = "ACTIVE", course: String = this.course): String {
        val id = "enr_" + UUID.randomUUID().toString().take(12)
        jdbc.update(
            "INSERT INTO enrollments (id, course_id, user_id, role, status, created_at, updated_at) VALUES (?, ?, ?, ?, ?, 1, 1)",
            id, course, user, role, status
        )
        return id
    }

    private fun teachers() = enrollments.teacherIdsOfCourse(course).sorted()

    /** Every line about [course], without its id and times. */
    private fun lines(course: String = this.course): List<Map<String, Any?>> = jdbc.queryForList(
        "SELECT recipient_id, type, group_key, lesson_id, array_to_string(actor_ids, ',') AS actors, " +
            "params ->> 'courseTitle' AS course_title, params ->> 'lessonTitle' AS lesson_title, " +
            "(SELECT count(*) FROM jsonb_object_keys(params)) AS titles, read_at " +
            "FROM notifications WHERE course_id = ? ORDER BY recipient_id",
        course
    )

    // ---- Who is told ----

    @Test
    fun `the teachers are the creator, who has no row, and the active co-teacher`() {
        assertEquals(listOf(coTeacher, creator).sorted(), teachers())
    }

    @Test
    fun `a creator who also holds a teacher's row is named once`() {
        enroll(creator, "TEACHER")
        assertEquals(listOf(coTeacher, creator).sorted(), teachers())
    }

    @Test
    fun `a teacher who is not active is not among them`() {
        for (status in listOf("INACTIVE", "PENDING", "REJECTED")) {
            val user = "usr_$status$tag".also { addUser(it) }
            enroll(user, "TEACHER", status)
        }
        assertEquals(listOf(coTeacher, creator).sorted(), teachers())
    }

    @Test
    fun `an active learner is not among them`() {
        enroll(student, "LEARNER")
        assertEquals(listOf(coTeacher, creator).sorted(), teachers())
    }

    @Test
    fun `a teacher of another course is not among them`() {
        val other = "usr_other$tag".also { addUser(it) }
        enroll(other, "TEACHER", course = otherCourse)
        assertEquals(listOf(coTeacher, creator).sorted(), teachers())
    }

    // ---- The titles ----

    @Test
    fun `the titles of an exercise are its course's, its lesson's and its own`() {
        assertEquals(ExerciseTitlesRow("Algebra", lesson, "Fractions", "Halves"), exerciseRepo.findTitles(exercise))
    }

    @Test
    fun `a hidden exercise has no titles`() {
        jdbc.update("UPDATE exercises SET deleted_at = 1 WHERE id = ?", exercise)
        assertNull(exerciseRepo.findTitles(exercise))
    }

    // ---- Real actions ----

    @Test
    fun `a join request leaves one line for each teacher and no other`() {
        enrollments.requestEnrollment(course, student, EnrollmentRequest()).block()

        assertEquals(
            listOf(coTeacher, creator).sorted().map {
                mapOf(
                    "recipient_id" to it, "type" to "ENROLLMENT_REQUESTED", "group_key" to "ENROLLMENT_REQUESTED:$course",
                    "lesson_id" to null, "actors" to student, "course_title" to "Algebra", "lesson_title" to null,
                    "titles" to 1L, "read_at" to null
                )
            },
            lines()
        )
    }

    @Test
    fun `a hand-in leaves one line for each teacher and no other`() {
        enroll(student, "LEARNER")
        jdbc.update(
            "INSERT INTO submissions (id, exercise_id, user_id, status, created_at, updated_at) VALUES (?, ?, ?, 'DRAFT', 1, 1)",
            "sub_$tag", exercise, student
        )

        submissions.submitForReview("sub_$tag", student).block()

        assertEquals(
            listOf(coTeacher, creator).sorted().map {
                mapOf(
                    "recipient_id" to it, "type" to "SUBMISSION_HANDED_IN", "group_key" to "SUBMISSION_HANDED_IN:$lesson",
                    "lesson_id" to lesson, "actors" to student, "course_title" to "Algebra", "lesson_title" to "Fractions",
                    "titles" to 2L, "read_at" to null
                )
            },
            lines()
        )
    }

    @Test
    fun `each way an enrollment ends deletes that person's lines about the course and nothing else`() {
        val ends = mapOf<String, (String) -> Unit>(
            "removed by a teacher" to { enrollments.removeEnrollment(it, creator).block() },
            "left" to { enrollments.removeEnrollment(it, student).block() },
            "rejected" to { enrollments.rejectEnrollment(it, creator).block() },
            "set inactive" to {
                enrollments.updateEnrollment(it, creator, UpdateEnrollmentRequest(status = EnrollmentStatus.INACTIVE)).block()
            },
        )
        enroll(student, "LEARNER", course = otherCourse)
        for ((name, end) in ends) {
            jdbc.update("DELETE FROM notifications WHERE recipient_id IN (?, ?)", student, coTeacher)
            jdbc.update("DELETE FROM enrollments WHERE course_id = ? AND user_id = ?", course, student)
            val row = enroll(student, "LEARNER")
            addLine(student, course)
            addLine(coTeacher, course)
            addLine(student, otherCourse)

            end(row)

            assertEquals(listOf(coTeacher), lines().map { it["recipient_id"] }, name)
            assertEquals(listOf(student), lines(otherCourse).map { it["recipient_id"] }, name)
        }
    }

    @Test
    fun `a withdrawn request takes its row and that person's lines about the course`() {
        val row = enroll(student, "LEARNER", "PENDING")
        addLine(student, course)
        addLine(coTeacher, course)

        enrollments.removeEnrollment(row, student).block()

        assertEquals(0, jdbc.queryForObject("SELECT count(*) FROM enrollments WHERE id = ?", Int::class.java, row))
        assertEquals(listOf(coTeacher), lines().map { it["recipient_id"] })
    }

    private fun addLine(recipient: String, course: String) = jdbc.update(
        "INSERT INTO notifications (id, recipient_id, type, group_key, course_id, created_at, updated_at) " +
            "VALUES (?, ?, 'ENROLLMENT_APPROVED', ?, ?, ?, ?)",
        "ntf_" + UUID.randomUUID().toString().take(12), recipient, "ENROLLMENT_APPROVED:$course", course, now, now
    )
}
