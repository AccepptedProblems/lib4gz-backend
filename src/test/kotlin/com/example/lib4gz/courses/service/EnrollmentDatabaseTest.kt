package com.example.lib4gz.courses.service

import com.example.lib4gz.MigrationCheckGuard
import com.example.lib4gz.auth.job.RefreshTokenCleanupJob
import com.example.lib4gz.auth.job.RegistrationCleanupJob
import com.example.lib4gz.board.job.BoardAttachmentSweepJob
import com.example.lib4gz.common.notification.inbox.InboxCleanupJob
import com.example.lib4gz.common.utils.ExpandTokens
import com.example.lib4gz.exercise.job.AttachmentSweepJob
import jakarta.persistence.EntityManagerFactory
import org.hibernate.SessionFactory
import org.junit.jupiter.api.Assertions.assertEquals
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
import javax.sql.DataSource

/**
 * The enrollment page query against a real Postgres. Runs only inside the migration check, and only
 * when the resolved datasource is on localhost: it writes rows. See `Lib4gzApplicationTests`.
 * Each test makes its own users and courses under a random tag, so runs never see each other's rows.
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
class EnrollmentDatabaseTest {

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

    @Autowired private lateinit var enrollmentService: EnrollmentService
    @Autowired private lateinit var courseService: CourseService
    @Autowired private lateinit var entityManagerFactory: EntityManagerFactory
    @Autowired private lateinit var jdbc: JdbcTemplate
    @Autowired private lateinit var dataSource: DataSource

    @BeforeEach
    fun onlyOnThisMachine() {
        assumeTrue(MigrationCheckGuard.isLocal(MigrationCheckGuard.urlOf(dataSource)))
    }

    private data class Row(val id: String, val createdAt: Long, val status: String, val name: String, val email: String)

    private val states = listOf("PENDING", "ACTIVE", "REJECTED", "INACTIVE")

    /**
     * A course owned by its creator with 45 enrollments, three at a time sharing one `created_at`,
     * and a second course of the same owner whose rows look alike and must never show.
     */
    private inner class Fixture {
        val tag = UUID.randomUUID().toString().take(8)
        val owner = "usr_o$tag"
        val course = "crs_a$tag"
        val otherCourse = "crs_b$tag"
        val base = System.currentTimeMillis()
        val rows: List<Row>

        init {
            addUser(owner, "Owner", "owner.$tag@school.test")
            for (id in listOf(course, otherCourse)) {
                jdbc.update(
                    "INSERT INTO courses (id, code, title, visibility, created_by, settings, created_at, updated_at) " +
                        "VALUES (?, ?, 'C', 'PRIVATE', ?, '{}', ?, ?)",
                    id, id.takeLast(9).take(10), owner, base, base
                )
            }
            rows = (0 until 45).map { i ->
                val name = when {
                    i == 1 -> "Promo 50%_off"
                    i == 2 -> "Promo 50Xyoff"
                    i == 3 -> "Wow! Teo"
                    i % 5 == 0 -> "Ann Nguyen $i"
                    else -> "Learner $i"
                }
                val email = if (i % 7 == 0) "ann.$i.$tag@mail.test" else "l$i.$tag@school.test"
                Row("enr_$tag${"%02d".format(i)}", base + i / 3, states[i % 4], name, email)
            }
            rows.forEach { enroll(course, it) }
            // Same names, same states and the same times in the other course.
            (0 until 6).forEach { i ->
                enroll(otherCourse, Row("enr_x$tag$i", base + i, states[i % 4], "Ann Promo 50%_off $i", "ann.x$i.$tag@mail.test"))
            }
        }

        fun addUser(id: String, name: String, email: String) {
            jdbc.update(
                "INSERT INTO users (id, username, name, email, email_verified, status, created_at, updated_at) VALUES (?, ?, ?, ?, true, 'ACTIVE', ?, ?)",
                id, id, name, email, base, base
            )
        }

        fun enroll(courseId: String, row: Row) {
            val user = "usr_" + row.id.removePrefix("enr_")
            addUser(user, row.name, row.email)
            jdbc.update(
                "INSERT INTO enrollments (id, course_id, user_id, role, status, created_at, updated_at) VALUES (?, ?, ?, 'LEARNER', ?, ?, ?)",
                row.id, courseId, user, row.status, row.createdAt, row.createdAt
            )
        }

        /** The ids of [kept], newest first, ties broken by the higher id. */
        fun expected(kept: (Row) -> Boolean = { true }): List<String> =
            rows.filter(kept).sortedWith(compareByDescending<Row> { it.createdAt }.thenByDescending { it.id }).map { it.id }

        /** Every page in turn until there is no next cursor; returns each page's ids. */
        fun walk(size: Int, status: String? = null, q: String? = null): List<List<String>> {
            val pages = mutableListOf<List<String>>()
            var cursor: String? = null
            do {
                val page = enrollmentService.pageCourseEnrollments(course, owner, size.toString(), cursor, status, q).block()!!
                assertTrue(page.items.size <= size)
                if (page.nextCursor != null) assertEquals(size, page.items.size)
                assertTrue(page.items.all { it.courseId == course })
                pages += page.items.map { it.id }
                cursor = page.nextCursor
                check(pages.size <= 100) { "the walk does not end" }
            } while (cursor != null)
            return pages
        }

        fun all(size: Int, status: String? = null, q: String? = null): List<String> {
            val ids = walk(size, status, q).flatten()
            assertEquals(ids.size, ids.toSet().size, "a row came twice")
            return ids
        }
    }

    @Test
    fun `every page at sizes 20, 15 and 7 lists the 45 rows once each, in order, and nothing else`() {
        val f = Fixture()
        val all = f.expected()
        assertEquals(45, all.size)

        val by20 = f.walk(20)
        assertEquals(listOf(20, 20, 5), by20.map { it.size })
        assertEquals(all, by20.flatten())

        // 45 is three full pages of 15: the third carries no cursor and no empty fourth page is asked for.
        assertEquals(listOf(15, 15, 15), f.walk(15).map { it.size })

        assertEquals(all, f.all(7))
        assertEquals(all, f.all(1))
    }

    @Test
    fun `the state filter keeps one state or several, and pages them`() {
        val f = Fixture()
        assertEquals(f.expected { it.status == "PENDING" }, f.all(7, status = "pending"))
        assertEquals(f.expected { it.status == "ACTIVE" || it.status == "REJECTED" }, f.all(7, status = "ACTIVE, rejected"))
        assertEquals(f.expected(), f.all(7, status = " , "))
    }

    @Test
    fun `the search matches name or email, without case, as a part of the text`() {
        val f = Fixture()
        fun has(text: String, part: String) = text.lowercase().contains(part.lowercase())

        assertEquals(f.expected { has(it.name, "nguyen") }, f.all(20, q = "nguyen"))
        assertEquals(f.expected { has(it.email, "@mail.test") }, f.all(20, q = "@MAIL.test"))
        val ann = f.expected { has(it.name, "ann") || has(it.email, "ann") }
        assertTrue(ann.size > 9)
        assertEquals(ann, f.all(4, q = "  ANN "))
        assertEquals(emptyList<String>(), f.all(20, q = "nobody-is-called-this"))
    }

    @Test
    fun `percent, underscore and the escape character in the search match only themselves`() {
        val f = Fixture()
        val promo = listOf("enr_${f.tag}01")
        assertEquals(promo, f.all(20, q = "50%_off"))
        assertEquals(promo, f.all(20, q = "%"))
        assertEquals(promo, f.all(20, q = "_"))
        assertEquals(listOf("enr_${f.tag}03"), f.all(20, q = "w!"))
    }

    @Test
    fun `search and state filter together still page without a repeat or a skip`() {
        val f = Fixture()
        val wanted = f.expected {
            (it.status == "PENDING" || it.status == "ACTIVE") &&
                (it.name.lowercase().contains("ann") || it.email.contains("ann"))
        }
        assertTrue(wanted.size >= 4)
        assertEquals(wanted, f.all(2, status = "pending,active", q = "Ann"))
        assertEquals(wanted, f.all(3, status = "pending,active", q = "Ann"))
    }

    @Test
    fun `a page costs the same few statements whatever its size, users and their roles included`() {
        val f = Fixture()
        val stats = entityManagerFactory.unwrap(SessionFactory::class.java).statistics
        fun statementsFor(size: Int): Long {
            stats.clear()
            val page = enrollmentService.pageCourseEnrollments(f.course, f.owner, size.toString(), null, null, null).block()!!
            assertEquals(f.expected().take(size), page.items.map { it.id })
            return stats.prepareStatementCount
        }
        stats.isStatisticsEnabled = true
        try {
            val of20 = statementsFor(20)
            val of7 = statementsFor(7)
            println("enrollment page statements: size 20 -> $of20, size 7 -> $of7")
            assertEquals(of20, of7)
            assertTrue(of20 <= 8, "a page took $of20 statements")
        } finally {
            stats.isStatisticsEnabled = false
        }
    }

    @Test
    fun `the course read counts waiting requests for its teacher only`() {
        val f = Fixture()
        val token = ExpandTokens.parse("pendingCount")
        val pending = f.rows.count { it.status == "PENDING" }.toLong()
        assertEquals(pending, courseService.getCourseById(f.course, f.owner, token).block()!!.pendingEnrollmentCount)
        assertNull(courseService.getCourseById(f.course, f.owner).block()!!.pendingEnrollmentCount)

        // An active learner of the course reads it without the number.
        val learner = "usr_" + f.rows.first { it.status == "ACTIVE" }.id.removePrefix("enr_")
        assertNull(courseService.getCourseById(f.course, learner, token).block()!!.pendingEnrollmentCount)
    }
}
