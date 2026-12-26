package com.example.lib4gz.courses.service

import com.example.lib4gz.MigrationCheckGuard
import com.example.lib4gz.auth.job.RefreshTokenCleanupJob
import com.example.lib4gz.auth.job.RegistrationCleanupJob
import com.example.lib4gz.board.job.BoardAttachmentSweepJob
import com.example.lib4gz.common.notification.inbox.InboxCleanupJob
import com.example.lib4gz.common.utils.IdGenerator
import com.example.lib4gz.courses.model.entity.CourseInvite
import com.example.lib4gz.courses.repo.CourseInviteRepo
import com.example.lib4gz.exercise.job.AttachmentSweepJob
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotEquals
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
import org.springframework.test.context.bean.override.mockito.MockitoBean
import java.util.UUID
import java.util.concurrent.CyclicBarrier
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import javax.sql.DataSource

/**
 * `CourseInviteRepo.copyToken` against a real Postgres. Runs only inside the migration check, and only
 * when the resolved datasource is on localhost: it writes rows. See `Lib4gzApplicationTests`.
 * Each test makes its own user and course under a random tag, so runs never see each other's rows.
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
class InviteDatabaseTest {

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
        val course = "crs_i$tag"
        val base = System.currentTimeMillis()

        init {
            jdbc.update(
                "INSERT INTO users (id, username, name, email, email_verified, status, created_at, updated_at) VALUES (?, ?, 'T', ?, true, 'ACTIVE', ?, ?)",
                teacher, teacher, "t.$tag@school.test", base, base
            )
            jdbc.update(
                "INSERT INTO courses (id, code, title, visibility, created_by, settings, created_at, updated_at) " +
                    "VALUES (?, ?, 'C', 'PRIVATE', ?, '{}', ?, ?)",
                course, course.takeLast(9).take(10), teacher, base, base
            )
        }

        fun copy(fresh: String, expiresAt: Long?, now: Long): String =
            inviteRepo.copyToken(IdGenerator.generate("inv"), course, fresh, expiresAt, teacher, now)

        fun rows(): List<Map<String, Any?>> =
            jdbc.queryForList("SELECT token, expires_at, updated_at FROM course_invites WHERE course_id = ?", course)
    }

    @Test
    fun `a new token is 43 url-safe characters and never repeats`() {
        val tokens = (1..200).map { CourseInvite.newToken() }
        assertTrue(tokens.all { Regex("^[A-Za-z0-9_-]{43}$").matches(it) }, tokens.first())
        assertEquals(tokens.size, tokens.toSet().size)
    }

    @Test
    fun `no row gives a row holding the fresh token`() {
        val f = Fixture()
        val fresh = CourseInvite.newToken()
        assertEquals(fresh, f.copy(fresh, f.base + 1000, f.base))

        val rows = f.rows()
        assertEquals(1, rows.size)
        assertEquals(f.base + 1000, (rows[0]["expires_at"] as Number).toLong())

        val found = inviteRepo.findByToken(fresh)!!
        assertEquals(f.course, found.courseId)
        assertEquals(f.teacher, found.createdBy)
        assertEquals(f.base + 1000, found.expiresAt)
        assertNull(inviteRepo.findByToken(CourseInvite.newToken()))
    }

    @Test
    fun `a live row keeps its token and takes the new end date`() {
        val f = Fixture()
        val first = f.copy(CourseInvite.newToken(), f.base + 1000, f.base)
        val now = f.base + 500
        assertEquals(first, f.copy(CourseInvite.newToken(), now + 1000, now))

        val row = f.rows().single()
        assertEquals(first, row["token"])
        assertEquals(now + 1000, (row["expires_at"] as Number).toLong())
        assertEquals(now, (row["updated_at"] as Number).toLong())
    }

    @Test
    fun `an expired row takes the fresh token and the old one is gone`() {
        val f = Fixture()
        val first = f.copy(CourseInvite.newToken(), f.base + 1000, f.base)
        // Exactly at the end date counts as expired.
        val now = f.base + 1000
        val fresh = CourseInvite.newToken()
        assertEquals(fresh, f.copy(fresh, now + 1000, now))

        val row = f.rows().single()
        assertEquals(fresh, row["token"])
        assertEquals(now + 1000, (row["expires_at"] as Number).toLong())
        assertNull(inviteRepo.findByToken(first))
        assertNotEquals(first, fresh)
    }

    @Test
    fun `a row that lives forever keeps its token`() {
        val f = Fixture()
        val first = f.copy(CourseInvite.newToken(), null, f.base)
        assertNull(f.rows().single()["expires_at"])

        val later = f.base + 400L * 86_400_000L
        assertEquals(first, f.copy(CourseInvite.newToken(), null, later))
        assertNull(f.rows().single()["expires_at"])
        // The setting changed to a number of days: the same link, now with an end date.
        assertEquals(first, f.copy(CourseInvite.newToken(), later + 1000, later))
        assertEquals(later + 1000, (f.rows().single()["expires_at"] as Number).toLong())
    }

    @Test
    fun `two teachers copying at once leave one row and get the same token`() {
        val pool = Executors.newFixedThreadPool(2)
        try {
            repeat(10) {
                val f = Fixture()
                val barrier = CyclicBarrier(2)
                val results = (1..2).map {
                    pool.submit<String> {
                        barrier.await(5, TimeUnit.SECONDS)
                        f.copy(CourseInvite.newToken(), f.base + 1000, f.base)
                    }
                }.map { it.get(10, TimeUnit.SECONDS) }

                assertEquals(results[0], results[1])
                assertEquals(results[0], f.rows().single()["token"])
            }
        } finally {
            pool.shutdownNow()
        }
    }
}
