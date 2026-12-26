package com.example.lib4gz.exercise.repo

import com.example.lib4gz.MigrationCheckGuard
import com.example.lib4gz.auth.job.RefreshTokenCleanupJob
import com.example.lib4gz.auth.job.RegistrationCleanupJob
import com.example.lib4gz.board.job.BoardAttachmentSweepJob
import com.example.lib4gz.common.config.common.PZRequestHeader
import com.example.lib4gz.common.exception.BadRequestException
import com.example.lib4gz.common.exception.ResourceNotFoundException
import com.example.lib4gz.common.exception.UnauthorizedException
import com.example.lib4gz.common.notification.inbox.InboxCleanupJob
import com.example.lib4gz.exercise.job.AttachmentSweepJob
import com.example.lib4gz.exercise.service.LessonReviewService
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.context.annotation.Import
import org.springframework.dao.DataIntegrityViolationException
import org.springframework.http.MediaType
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.jdbc.datasource.SingleConnectionDataSource
import org.springframework.test.context.bean.override.mockito.MockitoBean
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.status
import java.sql.SQLException
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ExecutionException
import java.util.concurrent.TimeUnit
import javax.sql.DataSource

/**
 * The lesson review against a real Postgres: its queries, two writes at once, and that both routes need a
 * signed-in person. Runs only inside the migration check, and only when the resolved datasource is on
 * localhost: it writes rows. See `Lib4gzApplicationTests`. Each test makes its own rows under a random tag.
 */
@EnabledIfEnvironmentVariable(named = "MIGRATION_CHECK", matches = "true")
@Import(MigrationCheckGuard::class)
@AutoConfigureMockMvc
@SpringBootTest(
    properties = [
        "spring.flyway.enabled=\${MIGRATION_CHECK:false}",
        "spring.jpa.hibernate.ddl-auto=\${MIGRATION_SCHEMA_CHECK:none}",
        "spring.jpa.properties.hibernate.boot.allow_jdbc_metadata_access=false",
    ]
)
class LessonReviewDatabaseTest {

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

    @Autowired private lateinit var service: LessonReviewService
    @Autowired private lateinit var jdbc: JdbcTemplate
    @Autowired private lateinit var dataSource: DataSource
    @Autowired private lateinit var mvc: MockMvc

    @BeforeEach
    fun onlyOnThisMachine() {
        assumeTrue(MigrationCheckGuard.isLocal(MigrationCheckGuard.urlOf(dataSource)))
    }

    /** One lesson with one exercise; a creator with no enrolment, a teacher and a student who handed it in. */
    private inner class Fixture {
        val tag = UUID.randomUUID().toString().take(8)
        val base = System.currentTimeMillis()
        val creator = "usr_c$tag"
        val teacher = "usr_t$tag"
        val student = "usr_s$tag"
        val lesson = "les_$tag"

        init {
            listOf(creator, teacher, student).forEach { addUser(it) }
            jdbc.update(
                "INSERT INTO courses (id, code, title, visibility, created_by, settings, created_at, updated_at) " +
                    "VALUES (?, ?, 'C', 'PRIVATE', ?, '{}', ?, ?)",
                "crs_$tag", "c$tag", creator, base, base
            )
            enroll(teacher, "TEACHER")
            enroll(student, "LEARNER")
            jdbc.update(
                "INSERT INTO modules (id, course_id, title, order_index, created_at, updated_at) VALUES (?, ?, 'M', 0, ?, ?)",
                "mod_$tag", "crs_$tag", base, base
            )
            addLesson(lesson, "exc_$tag")
            handIn("sub_$tag", "exc_$tag", student)
        }

        fun addUser(id: String) = jdbc.update(
            "INSERT INTO users (id, username, name, email, email_verified, status, created_at, updated_at) VALUES (?, ?, ?, ?, true, 'ACTIVE', ?, ?)",
            id, id, "Name $id", "$id@school.test", base, base
        )

        fun enroll(id: String, role: String) = jdbc.update(
            "INSERT INTO enrollments (id, course_id, user_id, role, status, created_at, updated_at) VALUES (?, ?, ?, ?, 'ACTIVE', ?, ?)",
            "enr_${id.drop(4)}", "crs_$tag", id, role, base, base
        )

        /** A lesson of the course with one exercise. */
        fun addLesson(id: String, exercise: String) {
            jdbc.update(
                "INSERT INTO lessons (id, module_id, title, order_index, created_at, updated_at) VALUES (?, ?, 'L', 0, ?, ?)",
                id, "mod_$tag", base, base
            )
            jdbc.update(
                "INSERT INTO exercises (id, lesson_id, title, type, order_index, created_at, updated_at) " +
                    "VALUES (?, ?, 'E', 'TEXT_ANSWER', 0, ?, ?)",
                exercise, id, base, base
            )
        }

        fun handIn(id: String, exercise: String, by: String) = jdbc.update(
            "INSERT INTO submissions (id, exercise_id, user_id, status, created_at, updated_at) VALUES (?, ?, ?, 'SUBMITTED', ?, ?)",
            id, exercise, by, base, base
        )

        fun save(content: String?, by: String = teacher, student: String = this.student, lesson: String = this.lesson) =
            service.saveReview(lesson, student, by, content).block()
        fun mine(student: String = this.student, lesson: String = this.lesson) = service.getMyReview(lesson, student).block()
        fun rows() = jdbc.queryForList("SELECT id, written_by, content FROM lesson_reviews WHERE lesson_id = ?", lesson)
        fun hide(table: String, id: String) = jdbc.update("UPDATE $table SET deleted_at = 1 WHERE id = ?", id)
        fun status(status: String) = jdbc.update("UPDATE submissions SET status = ? WHERE id = ?", status, "sub_$tag")
        fun insertReview(run: (String, Array<Any>) -> Unit) = run(
            "INSERT INTO lesson_reviews (id, lesson_id, user_id, written_by, content, created_at, updated_at) VALUES (?, ?, ?, ?, 'first', ?, ?)",
            arrayOf("lrv_$tag", lesson, student, creator, base, base)
        )
    }

    /**
     * Runs [first] in a transaction left open, starts [second], commits the first once the second waits on
     * its lock, and returns what the second gave.
     */
    private fun <T> crossing(first: (JdbcTemplate) -> Unit, second: () -> T): CompletableFuture<T> {
        dataSource.connection.use { connection ->
            connection.autoCommit = false
            val open = JdbcTemplate(SingleConnectionDataSource(connection, true))
            first(open)
            val pid = open.queryForObject("SELECT pg_backend_pid()", Int::class.java)
            val result = CompletableFuture.supplyAsync(second)
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(20)
            while (jdbc.queryForObject(
                    "SELECT count(*) FROM pg_stat_activity WHERE ? = ANY(pg_blocking_pids(pid))", Int::class.java, pid
                ) == 0
            ) {
                assertTrue(System.nanoTime() < deadline && !result.isDone, "the second write never waited on the first")
                Thread.sleep(20)
            }
            connection.commit()
            connection.autoCommit = true
            return result
        }
    }

    @Test
    fun `a review is created, read, overwritten in its one row, and removed`() {
        val f = Fixture()
        assertNull(f.mine())

        val first = f.save(" one ")!!
        assertEquals("one", first.content)
        assertEquals("Name ${f.teacher}", first.writtenBy.name)
        assertEquals(first, f.mine())
        val id = f.rows().single()["id"]

        Thread.sleep(5)
        val second = f.save("two", by = f.creator)!!
        assertEquals(f.creator, second.writtenBy.id)
        assertTrue(second.updatedAt > first.updatedAt)
        assertEquals(second, f.mine())
        assertEquals(id, f.rows().single()["id"])

        assertNull(f.save("\u00A0 \n"))
        assertEquals(0, f.rows().size)
        assertNull(f.mine())
    }

    @Test
    fun `only submitted and approved work on a visible exercise counts as handed in`() {
        val f = Fixture()
        fun refused() = assertEquals(
            "This student has handed in nothing in this lesson.",
            assertThrows(BadRequestException::class.java) { f.save("x") }.message
        )
        listOf("DRAFT", "NEEDS_REVISION").forEach { f.status(it); refused() }
        f.status("APPROVED")
        assertEquals("x", f.save("x")!!.content)
        f.hide("exercises", "exc_${f.tag}")
        refused()
        assertNull(f.save(""))
        assertEquals(0, f.rows().size, "a blank save removes the review of hidden work")
    }

    @Test
    fun `work handed in counts for its own student and its own lesson only`() {
        val f = Fixture()
        val other = "usr_o${f.tag}"
        f.addUser(other)
        f.enroll(other, "LEARNER")
        f.addLesson("les_2${f.tag}", "exc_2${f.tag}")

        assertThrows(BadRequestException::class.java) { f.save("x", student = other) }
        assertThrows(BadRequestException::class.java) { f.save("x", lesson = "les_2${f.tag}") }
        assertEquals("x", f.save("x")!!.content)
    }

    @Test
    fun `a review is read, written and removed for one student in one lesson only`() {
        val f = Fixture()
        val other = "usr_o${f.tag}"
        val second = "les_2${f.tag}"
        f.addUser(other)
        f.enroll(other, "LEARNER")
        f.addLesson(second, "exc_2${f.tag}")
        f.handIn("sub_o${f.tag}", "exc_${f.tag}", other)
        f.handIn("sub_2${f.tag}", "exc_2${f.tag}", f.student)

        f.save("mine")
        assertNull(f.mine(student = other))
        assertNull(f.mine(lesson = second))

        f.save("theirs", student = other)
        f.save("second lesson", lesson = second)
        assertEquals("mine", f.mine()!!.content)
        assertEquals("theirs", f.mine(student = other)!!.content)
        assertEquals("second lesson", f.mine(lesson = second)!!.content)

        f.save("")
        assertNull(f.mine())
        assertEquals("theirs", f.mine(student = other)!!.content)
        assertEquals("second lesson", f.mine(lesson = second)!!.content)
    }

    @Test
    fun `a removed member can neither be reviewed nor read an old review, and a hidden lesson is not found`() {
        val f = Fixture()
        f.save("x")
        jdbc.update("UPDATE enrollments SET status = 'INACTIVE' WHERE user_id = ?", f.student)
        assertThrows(BadRequestException::class.java) { f.save("y") }
        assertThrows(UnauthorizedException::class.java) { f.mine() }
        assertEquals("x", f.rows().single()["content"])

        f.hide("lessons", f.lesson)
        assertThrows(ResourceNotFoundException::class.java) { f.save("y") }
        assertThrows(ResourceNotFoundException::class.java) { f.mine() }
    }

    @Test
    fun `of two first saves at once the second fails on the unique key`() {
        val f = Fixture()
        val second = crossing({ tx -> f.insertReview { sql, args -> tx.update(sql, *args) } }) { f.save("second") }

        val failure = assertThrows(ExecutionException::class.java) { second.get(20, TimeUnit.SECONDS) }
        val collision = generateSequence<Throwable>(failure) { it.cause }.toList()
        assertTrue(collision.any { it is DataIntegrityViolationException })
        assertEquals("23505", collision.filterIsInstance<SQLException>().first().sqlState)
        assertEquals("first", f.rows().single()["content"])
    }

    @Test
    fun `a save that waited for another save wins`() {
        val f = Fixture()
        f.save("old")
        val second = crossing({ it.update("UPDATE lesson_reviews SET content = 'first' WHERE lesson_id = ?", f.lesson) }) {
            f.save("second")
        }
        assertEquals("second", second.get(20, TimeUnit.SECONDS)!!.content)
        assertEquals("second", f.rows().single()["content"])
    }

    @Test
    fun `a save or a removal that waited for a removal does not fail`() {
        listOf("again" to 1, "" to 0).forEach { (content, left) ->
            val f = Fixture()
            f.save("old")
            val second = crossing({ it.update("DELETE FROM lesson_reviews WHERE lesson_id = ?", f.lesson) }) { f.save(content) }
            second.get(20, TimeUnit.SECONDS)
            assertEquals(left, f.rows().size)
        }
    }

    @Test
    fun `both routes answer 401 with no token, a forged caller header included`() {
        val f = Fixture()
        val write = put("/v1/lessons/${f.lesson}/reviews/${f.student}")
            .contentType(MediaType.APPLICATION_JSON).content("""{"content":"x"}""")
        mvc.perform(write.header(PZRequestHeader.USER_ID, f.teacher)).andExpect(status().isUnauthorized)
        mvc.perform(get("/v1/lessons/${f.lesson}/reviews/me").header(PZRequestHeader.USER_ID, f.student))
            .andExpect(status().isUnauthorized)
        assertEquals(0, f.rows().size)
    }
}
