package com.example.lib4gz.courses.service

import com.example.lib4gz.MigrationCheckGuard
import com.example.lib4gz.auth.job.RefreshTokenCleanupJob
import com.example.lib4gz.auth.job.RegistrationCleanupJob
import com.example.lib4gz.board.job.BoardAttachmentSweepJob
import com.example.lib4gz.common.exception.ResourceNotFoundException
import com.example.lib4gz.common.notification.inbox.InboxCleanupJob
import com.example.lib4gz.courses.model.payload.CreateOutlineRequest
import com.example.lib4gz.courses.model.payload.OutlineModuleDraft
import com.example.lib4gz.courses.model.payload.OutlineResponse
import com.example.lib4gz.exercise.job.AttachmentSweepJob
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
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
 * `OutlineService` against a real Postgres: the rows it adds, the freshness bump, a failure halfway,
 * and two calls at one moment. Runs only inside the migration check, and only when the resolved
 * datasource is on localhost: it writes rows. See `Lib4gzApplicationTests`. Each test makes its own
 * teacher and course under a random tag.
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
class OutlineDatabaseTest {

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

    @Autowired private lateinit var outlineService: OutlineService
    @Autowired private lateinit var jdbc: JdbcTemplate
    @Autowired private lateinit var dataSource: DataSource

    @BeforeEach
    fun onlyOnThisMachine() {
        assumeTrue(MigrationCheckGuard.isLocal(MigrationCheckGuard.urlOf(dataSource)))
    }

    private inner class Fixture {
        val tag = UUID.randomUUID().toString().take(8)
        val teacher = "usr_t$tag"
        val course = "crs_o$tag"
        val base = System.currentTimeMillis()

        init {
            jdbc.update(
                "INSERT INTO users (id, username, name, email, email_verified, status, created_at, updated_at) VALUES (?, ?, ?, ?, true, 'ACTIVE', ?, ?)",
                teacher, teacher, "Ms Lan $tag", "$teacher@school.test", base, base
            )
            jdbc.update(
                "INSERT INTO courses (id, code, title, visibility, created_by, settings, created_at, updated_at) " +
                    "VALUES (?, ?, ?, 'PRIVATE', ?, '{}', ?, ?)",
                course, course.takeLast(9), "English $tag", teacher, base, base
            )
        }

        fun addModule(id: String, title: String, orderIndex: Int, deletedAt: Long? = null) = jdbc.update(
            "INSERT INTO modules (id, course_id, title, order_index, created_at, updated_at, deleted_at) VALUES (?, ?, ?, ?, ?, ?, ?)",
            id, course, title, orderIndex, base, base, deletedAt
        )

        fun addLesson(id: String, module: String, title: String, orderIndex: Int, deletedAt: Long? = null) = jdbc.update(
            "INSERT INTO lessons (id, module_id, title, order_index, created_at, updated_at, deleted_at) VALUES (?, ?, ?, ?, ?, ?, ?)",
            id, module, title, orderIndex, base, base, deletedAt
        )

        fun call(vararg modules: OutlineModuleDraft) =
            outlineService.createOutline(course, teacher, CreateOutlineRequest(modules.toList()))

        /** The visible modules as `title: lesson, lesson`, both in list order. */
        fun outline(): List<String> = jdbc.queryForList(
            "SELECT m.title || ': ' || coalesce(string_agg(l.title, ', ' ORDER BY l.order_index), '') FROM modules m " +
                "LEFT JOIN lessons l ON l.module_id = m.id AND l.deleted_at IS NULL " +
                "WHERE m.course_id = ? AND m.deleted_at IS NULL GROUP BY m.id ORDER BY m.order_index, m.created_at",
            String::class.java, course
        ).map { it!! }

        fun bumps(): Set<String> = jdbc.queryForList(
            "SELECT resource_type FROM course_resource_freshness WHERE course_id = ?", String::class.java, course
        ).mapTo(mutableSetOf()) { it!! }
    }

    private fun draft(title: String, vararg lessons: String) = OutlineModuleDraft(title, lessons.toList())

    @Test
    fun `an outline joins what the course shows, never what was deleted, and bumps the syllabus`() {
        val f = Fixture()
        f.addModule("mod_a${f.tag}", "Present", 4)
        f.addLesson("les_a${f.tag}", "mod_a${f.tag}", "Simple", 2)
        f.addLesson("les_b${f.tag}", "mod_a${f.tag}", "Perfect", 3, deletedAt = f.base)
        f.addModule("mod_b${f.tag}", "Past", 9, deletedAt = f.base)
        assertTrue(f.bumps().isEmpty())

        val response = f.call(draft("PRESENT", "simple", "Perfect"), draft("Past", "Simple"), draft("Future")).block()!!

        assertEquals(listOf("Present: Simple, Perfect", "Past: Simple", "Future: "), f.outline())
        assertEquals(2 to 2, response.addedModules to response.addedLessons)
        assertEquals(
            jdbc.queryForList(
                "SELECT id FROM modules WHERE course_id = ? AND deleted_at IS NULL ORDER BY order_index", String::class.java, f.course
            ),
            response.changedModuleIds
        )
        assertEquals(setOf("SYLLABUS", "LESSON"), f.bumps())

        // The same paste again: nothing new, so nothing for the web app to load again.
        jdbc.update("DELETE FROM course_resource_freshness WHERE course_id = ?", f.course)
        assertEquals(
            OutlineResponse(0, 0, emptyList()),
            f.call(draft("PRESENT", "simple", "Perfect"), draft("Past", "Simple"), draft("Future")).block()
        )
        assertTrue(f.bumps().isEmpty())
    }

    @Test
    fun `a failure on the last lesson leaves nothing of the outline`() {
        val f = Fixture()
        f.addModule("mod_a${f.tag}", "Present", 0)
        val name = "refuse_${f.tag}"
        // The database itself refuses one lesson, after every module and the other lessons are written.
        jdbc.execute(
            "CREATE FUNCTION $name() RETURNS trigger LANGUAGE plpgsql AS " +
                "$$ BEGIN RAISE EXCEPTION 'refused by the test'; END $$"
        )
        try {
            jdbc.execute(
                "CREATE TRIGGER $name BEFORE INSERT ON lessons FOR EACH ROW " +
                    "WHEN (NEW.title = 'Refused ${f.tag}') EXECUTE FUNCTION $name()"
            )
            val outline = arrayOf(draft("Present", "Simple"), draft("Past", "Simple", "Refused ${f.tag}"))
            assertThrows(Exception::class.java) { f.call(*outline).block() }
            assertEquals(listOf("Present: "), f.outline())
            assertTrue(f.bumps().isEmpty())
        } finally {
            jdbc.execute("DROP TRIGGER IF EXISTS $name ON lessons")
            jdbc.execute("DROP FUNCTION $name()")
        }
    }

    @Test
    fun `two identical calls at one moment make each module and lesson once`() {
        val f = Fixture()
        val outline = arrayOf(draft("Present", "Simple", "Perfect"), draft("Past"))
        val responses = dataSource.connection.use { held ->
            held.autoCommit = false
            held.prepareStatement("SELECT id FROM courses WHERE id = ? FOR UPDATE").use { it.setString(1, f.course); it.executeQuery() }

            // Both are under way before either can write.
            val calls = List(2) { f.call(*outline).toFuture() }
            awaitLockWaits(2)
            assertFalse(calls.any { it.isDone })

            held.commit()
            calls.map { it.get(10, TimeUnit.SECONDS) }
        }
        assertEquals(listOf("Present: Simple, Perfect", "Past: "), f.outline())
        assertEquals(setOf(2 to 2, 0 to 0), responses.map { it.addedModules to it.addedLessons }.toSet())
    }

    @Test
    fun `a course deleted while the outline waits for it is not found`() {
        val f = Fixture()
        dataSource.connection.use { held ->
            held.autoCommit = false
            held.prepareStatement("UPDATE courses SET deleted_at = ? WHERE id = ?").use {
                it.setLong(1, f.base); it.setString(2, f.course)
                assertEquals(1, it.executeUpdate())
            }
            val call = f.call(draft("Present")).toFuture()
            awaitLockWaits(1)
            held.commit()
            val error = assertThrows(ExecutionException::class.java) { call.get(10, TimeUnit.SECONDS) }
            assertTrue(error.cause is ResourceNotFoundException)
        }
        assertTrue(f.outline().isEmpty())
    }

    /** Until [count] sessions of this database wait on a lock; fails after ten seconds. */
    private fun awaitLockWaits(count: Int) {
        val deadline = System.currentTimeMillis() + 10_000
        while (System.currentTimeMillis() < deadline) {
            val waiting = jdbc.queryForObject(
                "SELECT count(*) FROM pg_stat_activity WHERE datname = current_database() AND wait_event_type = 'Lock'",
                Int::class.java
            )!!
            if (waiting >= count) return
            Thread.sleep(20)
        }
        throw AssertionError("Fewer than $count sessions waited on a lock")
    }
}
