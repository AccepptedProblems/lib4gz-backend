package com.example.lib4gz.courses.service

import com.example.lib4gz.MigrationCheckGuard
import com.example.lib4gz.auth.job.RefreshTokenCleanupJob
import com.example.lib4gz.auth.job.RegistrationCleanupJob
import com.example.lib4gz.board.job.BoardAttachmentSweepJob
import com.example.lib4gz.common.exception.ResourceNotFoundException
import com.example.lib4gz.common.exception.UnauthorizedException
import com.example.lib4gz.common.notification.inbox.InboxCleanupJob
import com.example.lib4gz.common.utils.IdGenerator
import com.example.lib4gz.courses.model.entity.CourseInvite
import com.example.lib4gz.courses.model.payload.EnrollmentRequest
import com.example.lib4gz.courses.model.payload.InviteStanding
import com.example.lib4gz.courses.repo.CourseInviteRepo
import com.example.lib4gz.exercise.job.AttachmentSweepJob
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertInstanceOf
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
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.test.context.bean.override.mockito.MockitoBean
import java.util.UUID
import java.util.concurrent.ExecutionException
import java.util.concurrent.TimeUnit
import javax.sql.DataSource

/**
 * `InviteService` against a real Postgres: the lazy read of the creator's name, the entity write that
 * bumps freshness, the two-tab retry after a real unique-rule clash, a Join waiting on a teacher's
 * Reject, a hidden course's dead link through the real course filter, and Remove (Q19): the INACTIVE row
 * it leaves refuses the link and the join code, and a lesson visit waits for it and never undoes it.
 * Runs only inside the migration
 * check, and only when the resolved datasource is on localhost: it writes rows. See
 * `Lib4gzApplicationTests`. Each test makes its own users and course under a random tag.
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
class InviteServiceDatabaseTest {

    @MockitoBean
    private lateinit var registrationCleanupJob: RegistrationCleanupJob

    @MockitoBean
    private lateinit var refreshTokenCleanupJob: RefreshTokenCleanupJob

    @MockitoBean
    private lateinit var inboxCleanupJob: InboxCleanupJob

    @MockitoBean
    private lateinit var attachmentSweepJob: AttachmentSweepJob

    @MockitoBean
    private lateinit var boardAttachmentSweepJob: BoardAttachmentSweepJob

    @Autowired private lateinit var inviteService: InviteService
    @Autowired private lateinit var enrollmentService: EnrollmentService
    @Autowired private lateinit var progressService: ProgressService
    @Autowired private lateinit var inviteRepo: CourseInviteRepo
    @Autowired private lateinit var jdbc: JdbcTemplate
    @Autowired private lateinit var dataSource: DataSource

    @BeforeEach
    fun onlyOnThisMachine() {
        assumeTrue(MigrationCheckGuard.isLocal(MigrationCheckGuard.urlOf(dataSource)))
    }

    private inner class Fixture {
        val tag = UUID.randomUUID().toString().take(8)
        val teacher = "usr_t$tag"
        val student = "usr_s$tag"
        val course = "crs_v$tag"
        val base = System.currentTimeMillis()
        val token: String

        init {
            addUser(teacher, "Ms Lan $tag")
            addUser(student, "Student $tag")
            jdbc.update(
                "INSERT INTO courses (id, code, title, visibility, created_by, settings, created_at, updated_at) " +
                    "VALUES (?, ?, ?, 'PRIVATE', ?, '{}', ?, ?)",
                course, course.takeLast(9).take(10), "Algebra $tag", teacher, base, base
            )
            token = inviteRepo.copyToken(IdGenerator.generate("inv"), course, CourseInvite.newToken(), null, teacher, base)
        }

        private fun addUser(id: String, name: String) = jdbc.update(
            "INSERT INTO users (id, username, name, email, email_verified, status, created_at, updated_at) VALUES (?, ?, ?, ?, true, 'ACTIVE', ?, ?)",
            id, id, name, "$id@school.test", base, base
        )

        fun enrollments(): List<Map<String, Any?>> = jdbc.queryForList(
            "SELECT id, role, status, joined_at FROM enrollments WHERE course_id = ? AND user_id = ?", course, student
        )

        fun syllabusBumps(): Int = jdbc.queryForObject(
            "SELECT count(*) FROM course_resource_freshness WHERE course_id = ? AND resource_type = 'SYLLABUS'",
            Int::class.java, course
        )!!
    }

    @Test
    fun `the preview reads the course title and the creator's name`() {
        val f = Fixture()
        val preview = inviteService.preview(f.token).block()!!
        assertEquals("Algebra ${f.tag}", preview.courseTitle)
        assertEquals("Ms Lan ${f.tag}", preview.teacherName)
    }

    @Test
    fun `accept writes an ACTIVE LEARNER row and bumps the syllabus token`() {
        val f = Fixture()
        assertEquals(InviteStanding.NEW, inviteService.standing(f.token, f.student).block()!!.standing)
        assertEquals(0, f.syllabusBumps())

        assertEquals(f.course, inviteService.accept(f.token, f.student).block()!!.courseId)

        val row = f.enrollments().single()
        assertEquals("LEARNER", row["role"])
        assertEquals("ACTIVE", row["status"])
        assertTrue((row["joined_at"] as Number).toLong() >= f.base)
        assertEquals(1, f.syllabusBumps())
        assertEquals(f.course, inviteService.standing(f.token, f.student).block()!!.courseId)
    }

    @Test
    fun `a second tab's insert that meets the first tab's row is retried and finds it`() {
        val f = Fixture()
        val firstTab = "enr_first${f.tag}"
        dataSource.connection.use { held ->
            held.autoCommit = false
            held.prepareStatement(
                "INSERT INTO enrollments (id, course_id, user_id, role, status, joined_at, created_at, updated_at) " +
                    "VALUES (?, ?, ?, 'LEARNER', 'ACTIVE', ?, ?, ?)"
            ).use {
                it.setString(1, firstTab); it.setString(2, f.course); it.setString(3, f.student)
                it.setLong(4, f.base); it.setLong(5, f.base); it.setLong(6, f.base)
                it.executeUpdate()
            }

            // The second tab sees no row yet, inserts, and waits on the unique index for the first.
            val secondTab = inviteService.accept(f.token, f.student).toFuture()
            awaitOneLockWait()
            assertFalse(secondTab.isDone)

            held.commit()
            assertEquals(f.course, secondTab.get(10, TimeUnit.SECONDS).courseId)
        }
        val row = f.enrollments().single()
        assertEquals(firstTab, row["id"])
        assertEquals("ACTIVE", row["status"])
    }

    @Test
    fun `a teacher's Reject holding the row is waited for, and the Join then refuses and leaves it REJECTED`() {
        val f = Fixture()
        val request = "enr_wait${f.tag}"
        jdbc.update(
            "INSERT INTO enrollments (id, course_id, user_id, role, status, created_at, updated_at) " +
                "VALUES (?, ?, ?, 'LEARNER', 'PENDING', ?, ?)",
            request, f.course, f.student, f.base, f.base
        )
        dataSource.connection.use { held ->
            held.autoCommit = false
            held.prepareStatement("UPDATE enrollments SET status = 'REJECTED' WHERE id = ?").use {
                it.setString(1, request)
                assertEquals(1, it.executeUpdate())
            }

            // The Join waits on the row lock the Reject holds.
            val join = inviteService.accept(f.token, f.student).toFuture()
            awaitOneLockWait()
            assertFalse(join.isDone)

            held.commit()
            val error = assertThrows(ExecutionException::class.java) { join.get(10, TimeUnit.SECONDS) }
            assertInstanceOf(UnauthorizedException::class.java, error.cause)
            assertEquals(InviteServiceImpl.CANNOT_JOIN, error.cause!!.message)
        }
        val row = f.enrollments().single()
        assertEquals(request, row["id"])
        assertEquals("REJECTED", row["status"])
        assertNull(row["joined_at"])
    }

    @Test
    fun `a link to a hidden course is dead on preview, standing and accept, with the same sentence`() {
        val f = Fixture()
        jdbc.update("UPDATE courses SET deleted_at = ? WHERE id = ?", f.base, f.course)

        val calls = listOf<() -> Any?>(
            { inviteService.preview(f.token).block() },
            { inviteService.standing(f.token, f.student).block() },
            { inviteService.accept(f.token, f.student).block() },
        )
        for (call in calls) {
            val error = assertThrows(ResourceNotFoundException::class.java) { call() }
            assertEquals(InviteServiceImpl.DEAD_LINK, error.message)
        }
        assertTrue(f.enrollments().isEmpty())
        // The hidden course keeps its link's row.
        assertEquals(f.course, inviteRepo.findByToken(f.token)!!.courseId)
    }

    @Test
    fun `after a teacher's Remove the person stays INACTIVE, and the link and the join code refuse them`() {
        val f = Fixture()
        inviteService.accept(f.token, f.student).block()
        val id = f.enrollments().single()["id"] as String
        // Cleared, so the Remove's own bump shows as a new row.
        jdbc.update("DELETE FROM course_resource_freshness WHERE course_id = ?", f.course)

        enrollmentService.removeEnrollment(id, f.teacher).block()

        val row = f.enrollments().single()
        assertEquals(id, row["id"])
        assertEquals("INACTIVE", row["status"])
        // Written through the entity, so the syllabus token moved.
        assertEquals(1, f.syllabusBumps())
        assertEquals(InviteStanding.INACTIVE, inviteService.standing(f.token, f.student).block()!!.standing)
        assertNull(inviteService.standing(f.token, f.student).block()!!.courseId)

        val error = assertThrows(UnauthorizedException::class.java) { inviteService.accept(f.token, f.student).block() }
        assertEquals(InviteServiceImpl.CANNOT_JOIN, error.message)

        // Asking again with the join code changes nothing.
        assertEquals("INACTIVE", enrollmentService.requestEnrollment(f.course, f.student, EnrollmentRequest()).block()!!.status.name)

        // Nor can the person erase their own record to come back as new.
        val own = assertThrows(UnauthorizedException::class.java) { enrollmentService.removeEnrollment(id, f.student).block() }
        assertEquals(EnrollmentServiceImpl.ASK_TO_COME_BACK, own.message)
        assertEquals("INACTIVE", f.enrollments().single()["status"])
    }

    @Test
    fun `a person withdrawing their own PENDING request deletes the row, and the link then lets them in`() {
        val f = Fixture()
        enrollmentService.requestEnrollment(f.course, f.student, EnrollmentRequest()).block()
        val id = f.enrollments().single()["id"] as String
        assertEquals("PENDING", f.enrollments().single()["status"])

        enrollmentService.removeEnrollment(id, f.student).block()

        assertTrue(f.enrollments().isEmpty())
        assertEquals(InviteStanding.NEW, inviteService.standing(f.token, f.student).block()!!.standing)
    }

    @Test
    fun `a lesson visit waits for a Remove holding the row and leaves it INACTIVE`() {
        val f = Fixture()
        inviteService.accept(f.token, f.student).block()
        val id = f.enrollments().single()["id"] as String
        val module = "mod_v${f.tag}"
        val lesson = "les_v${f.tag}"
        jdbc.update(
            "INSERT INTO modules (id, course_id, title, order_index, created_at, updated_at) VALUES (?, ?, 'M', 0, ?, ?)",
            module, f.course, f.base, f.base
        )
        jdbc.update(
            "INSERT INTO lessons (id, module_id, title, order_index, created_at, updated_at) VALUES (?, ?, 'L', 0, ?, ?)",
            lesson, module, f.base, f.base
        )
        dataSource.connection.use { held ->
            held.autoCommit = false
            held.prepareStatement("UPDATE enrollments SET status = 'INACTIVE' WHERE id = ?").use {
                it.setString(1, id)
                assertEquals(1, it.executeUpdate())
            }

            val visit = progressService.recordVisit(lesson, f.student).toFuture()
            awaitOneLockWait()
            assertFalse(visit.isDone)

            held.commit()
            visit.get(10, TimeUnit.SECONDS)
        }
        val row = jdbc.queryForMap("SELECT status, last_visited_lesson_id FROM enrollments WHERE id = ?", id)
        assertEquals("INACTIVE", row["status"])
        assertNull(row["last_visited_lesson_id"])
    }

    /** Until a session of this database waits on a lock; fails after ten seconds. */
    private fun awaitOneLockWait() {
        val deadline = System.currentTimeMillis() + 10_000
        while (System.currentTimeMillis() < deadline) {
            val waiting = jdbc.queryForObject(
                "SELECT count(*) FROM pg_stat_activity WHERE datname = current_database() AND wait_event_type = 'Lock'",
                Int::class.java
            )!!
            if (waiting > 0) return
            Thread.sleep(20)
        }
        throw AssertionError("No session waited on a lock")
    }
}
