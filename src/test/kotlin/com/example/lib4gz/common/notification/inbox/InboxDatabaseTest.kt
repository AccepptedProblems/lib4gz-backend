package com.example.lib4gz.common.notification.inbox

import com.example.lib4gz.MigrationCheckGuard
import com.example.lib4gz.auth.job.RefreshTokenCleanupJob
import com.example.lib4gz.auth.job.RegistrationCleanupJob
import com.example.lib4gz.board.job.BoardAttachmentSweepJob
import com.example.lib4gz.common.exception.ResourceNotFoundException
import com.example.lib4gz.exercise.job.AttachmentSweepJob
import jakarta.persistence.EntityManager
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertDoesNotThrow
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable
import org.junit.jupiter.api.extension.ExtendWith
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.test.system.CapturedOutput
import org.springframework.boot.test.system.OutputCaptureExtension
import org.springframework.context.annotation.Import
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.test.context.bean.override.mockito.MockitoBean
import org.springframework.transaction.support.TransactionTemplate
import java.util.UUID
import java.util.concurrent.CyclicBarrier
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import javax.sql.DataSource

/**
 * The lines of the bell against a real Postgres. No entity covers their table, so this is what proves the SQL
 * matches it. Runs only inside the migration check, and only when the resolved datasource is on localhost: it
 * writes rows. See `Lib4gzApplicationTests`. Each test makes its own rows under a random tag.
 */
@EnabledIfEnvironmentVariable(named = "MIGRATION_CHECK", matches = "true")
@ExtendWith(OutputCaptureExtension::class)
@Import(MigrationCheckGuard::class)
@SpringBootTest(
    properties = [
        "spring.flyway.enabled=\${MIGRATION_CHECK:false}",
        "spring.jpa.hibernate.ddl-auto=\${MIGRATION_SCHEMA_CHECK:none}",
        "spring.jpa.properties.hibernate.boot.allow_jdbc_metadata_access=false",
    ]
)
class InboxDatabaseTest {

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

    @Autowired private lateinit var writer: InboxWriter
    @Autowired private lateinit var inbox: InboxService
    @Autowired private lateinit var em: EntityManager
    @Autowired private lateinit var transactionTemplate: TransactionTemplate
    @Autowired private lateinit var jdbc: JdbcTemplate
    @Autowired private lateinit var dataSource: DataSource

    @BeforeEach
    fun onlyOnThisMachine() {
        assumeTrue(MigrationCheckGuard.isLocal(MigrationCheckGuard.urlOf(dataSource)))
    }

    /** An announcement reaches everyone, so one left behind would show in another test's list. */
    @AfterEach
    fun removeAnnouncements() {
        jdbc.update("DELETE FROM announcements WHERE id LIKE ?", "anc_%$tag")
    }

    private val tag = UUID.randomUUID().toString().take(8)
    private val lesson = "les_$tag"

    private data class Line(
        val id: String, val type: String, val groupKey: String, val courseId: String?, val lessonId: String?,
        val actors: List<String>, val lessonTitle: String?, val createdAt: Long, val updatedAt: Long, val readAt: Long?
    )

    private fun addUser(name: String): String {
        val id = "usr_$name$tag"
        jdbc.update(
            "INSERT INTO users (id, username, name, email, email_verified, status, created_at, updated_at) VALUES (?, ?, ?, ?, true, 'ACTIVE', 1, 1)",
            id, id, "Name $id", "$id@school.test"
        )
        return id
    }

    /** A hand-in in the lesson. Nothing checks that an actor exists. */
    private fun handIn(actor: String?, vararg recipients: String, title: String = "Lesson") = InboxEvent(
        NotificationType.SUBMISSION_HANDED_IN, recipients.toList(), actor, "crs_$tag", lesson, lesson,
        mapOf("courseTitle" to "Course", "lessonTitle" to title)
    )

    /** The person's lines, oldest first. */
    private fun lines(recipient: String): List<Line> = jdbc.query(
        "SELECT id, type, group_key, course_id, lesson_id, actor_ids, params ->> 'lessonTitle', created_at, updated_at, read_at " +
            "FROM notifications WHERE recipient_id = ? ORDER BY created_at, id",
        { rs, _ ->
            Line(
                rs.getString(1), rs.getString(2), rs.getString(3), rs.getString(4), rs.getString(5),
                (rs.getArray(6).array as Array<*>).map { it as String }, rs.getString(7),
                rs.getLong(8), rs.getLong(9), rs.getLong(10).takeUnless { rs.wasNull() }
            )
        },
        recipient
    )

    /** Writes every event from a thread of its own, all let go at once. */
    private fun writeAtOnce(events: List<InboxEvent>) {
        val start = CyclicBarrier(events.size)
        val pool = Executors.newFixedThreadPool(events.size)
        try {
            events.map { pool.submit { start.await(); writer.write(it) } }.forEach { it.get(60, TimeUnit.SECONDS) }
        } finally {
            pool.shutdownNow()
        }
    }

    @Test
    fun `two events for one unread group leave one line with both people, newest first`() {
        val teacher = addUser("t")
        writer.write(handIn("a", teacher, title = "Old title"))
        val first = lines(teacher).single()
        assertTrue(first.id.startsWith("ntf_"))
        assertEquals("SUBMISSION_HANDED_IN", first.type)
        assertEquals("SUBMISSION_HANDED_IN:$lesson", first.groupKey)
        assertEquals("crs_$tag", first.courseId)
        assertEquals(lesson, first.lessonId)
        assertEquals(listOf("a"), first.actors)
        assertEquals("Old title", first.lessonTitle)
        assertEquals(first.createdAt, first.updatedAt)
        assertNull(first.readAt)

        Thread.sleep(5)
        writer.write(handIn("b", teacher, title = "New title"))
        val second = lines(teacher).single()
        assertTrue(second.updatedAt > first.updatedAt)
        assertEquals(first.copy(actors = listOf("b", "a"), lessonTitle = "New title", updatedAt = second.updatedAt), second)
    }

    @Test
    fun `the same person twice is one person`() {
        val teacher = addUser("t")
        repeat(2) { writer.write(handIn("a", teacher)) }
        assertEquals(listOf("a"), lines(teacher).single().actors)
    }

    @Test
    fun `a person who acts again moves to the front`() {
        val teacher = addUser("t")
        listOf("a", "b", "a").forEach { writer.write(handIn(it, teacher)) }
        assertEquals(listOf("a", "b"), lines(teacher).single().actors)
    }

    @Test
    fun `20 events at once leave one line with 20 people`() {
        val teacher = addUser("t")
        val people = (1..20).map { "p$it" }
        writeAtOnce(people.map { handIn(it, teacher) })
        val actors = lines(teacher).single().actors
        assertEquals(20, actors.size)
        assertEquals(people.toSet(), actors.toSet())
    }

    @Test
    fun `events at once that name the same people in another order lose nothing`() {
        val teachers = (1..8).map { addUser("t$it") }
        val people = (1..20).map { "p$it" }
        writeAtOnce(people.mapIndexed { i, person ->
            handIn(person, *(if (i % 2 == 0) teachers else teachers.reversed()).toTypedArray())
        })
        teachers.forEach { assertEquals(people.toSet(), lines(it).single().actors.toSet()) }
    }

    @Test
    fun `an event after the line was read starts a second line`() {
        val teacher = addUser("t")
        writer.write(handIn("a", teacher))
        val read = lines(teacher).single()
        jdbc.update("UPDATE notifications SET read_at = ? WHERE id = ?", read.createdAt, read.id)

        Thread.sleep(5)
        writer.write(handIn("b", teacher))
        val (first, second) = lines(teacher).also { assertEquals(2, it.size) }
        assertEquals(read.copy(readAt = read.createdAt), first)
        assertNotEquals(read.id, second.id)
        assertEquals(listOf("b"), second.actors)
        assertNull(second.readAt)
    }

    @Test
    fun `the person who acted gets no line, and one named twice gets one`() {
        val actor = addUser("a")
        val teacher = addUser("t")
        writer.write(handIn(actor, actor, teacher, teacher))
        assertEquals(0, lines(actor).size)
        assertEquals(listOf(actor), lines(teacher).single().actors)
    }

    @Test
    fun `a line from the app has nobody behind it, and needs no course or lesson`() {
        val person = addUser("p")
        repeat(2) {
            writer.write(InboxEvent(NotificationType.BILL_DUE, listOf(person), null, null, null, "bil_$tag", emptyMap()))
        }
        val line = lines(person).single()
        assertEquals(emptyList<String>(), line.actors)
        assertNull(line.courseId)
        assertNull(line.lessonId)
    }

    @Test
    fun `the table takes every type`() {
        val person = addUser("p")
        NotificationType.entries.forEach { writer.write(handIn("a", person).copy(type = it)) }
        assertEquals(NotificationType.entries.map { it.name }.toSet(), lines(person).map { it.type }.toSet())
    }

    @Test
    fun `a failing write throws nothing and is logged with its type`(output: CapturedOutput) {
        val event = handIn("a", "usr_nobody$tag")
        assertDoesNotThrow { writer.write(event) }
        assertEquals(0, lines("usr_nobody$tag").size)
        assertTrue(output.out.contains("Writing the SUBMISSION_HANDED_IN notification failed"))

        // The next write is not harmed by it.
        val teacher = addUser("t")
        writer.write(handIn("a", teacher))
        assertEquals(1, lines(teacher).size)
    }

    // ---- The reads and the three marks ----

    /** A line stored as it stands, for a test that needs its times. */
    private fun addLine(name: String, recipient: String, at: Long, readAt: Long? = null): String {
        val id = "ntf_$name$tag"
        jdbc.update(
            "INSERT INTO notifications (id, recipient_id, type, group_key, created_at, updated_at, read_at) VALUES (?, ?, 'BILL_DUE', ?, ?, ?, ?)",
            id, recipient, "BILL_DUE:$id", at, at, readAt
        )
        return id
    }

    private fun announce(name: String, at: Long, audience: String = "ALL", expiresAt: Long? = null): String {
        val id = "anc_$name$tag"
        jdbc.update(
            "INSERT INTO announcements (id, audience, title, body, link, publish_at, expires_at) VALUES (?, ?, ?, 'Body', 'https://lib4gz.test', ?, ?)",
            id, audience, "Title $name", at, expiresAt
        )
        return id
    }

    private fun addRole(user: String, role: String) =
        jdbc.update("INSERT INTO user_global_roles (user_id, role) VALUES (?, ?)", user, role)

    private fun setSeen(user: String, at: Long) =
        jdbc.update("INSERT INTO notification_cursors (user_id, seen_at) VALUES (?, ?)", user, at)

    private fun seenAt(user: String): Long? =
        jdbc.queryForList("SELECT seen_at FROM notification_cursors WHERE user_id = ?", Long::class.java, user).singleOrNull()

    private fun list(caller: String): List<InboxItemResponse> = inbox.page(caller, "100", null).block()!!.items

    private fun ids(caller: String) = list(caller).map { it.id }

    private fun count(caller: String) = inbox.unseenCount(caller).block()!!.count

    private val now = System.currentTimeMillis()
    private val day = 24L * 60 * 60 * 1000

    @Test
    fun `the list holds only the caller's lines, with the names of the two newest people`() {
        val (an, binh, chi) = listOf("an", "binh", "chi").map { addUser(it) }
        val teacher = addUser("t")
        val other = addUser("o")
        listOf(an, binh, chi).forEach { writer.write(handIn(it, teacher)) }
        writer.write(handIn(an, other))

        val stored = lines(teacher).single()
        val expected = InboxItemResponse(
            stored.id, InboxItemKind.NOTIFICATION, NotificationType.SUBMISSION_HANDED_IN, "crs_$tag", lesson,
            listOf(InboxActorResponse(chi, "Name $chi"), InboxActorResponse(binh, "Name $binh")), 3,
            mapOf("courseTitle" to "Course", "lessonTitle" to "Lesson"), null, null, null, stored.updatedAt, false
        )
        assertEquals(listOf(expected), list(teacher))
        assertEquals(listOf(lines(other).single().id), ids(other))
    }

    @Test
    fun `an announcement carries its own text, and is read once the caller has seen it`() {
        val caller = addUser("c")
        val other = addUser("o")
        val id = announce("a", now - 1000)
        setSeen(other, now)
        val expected = InboxItemResponse(
            id, InboxItemKind.ANNOUNCEMENT, null, null, null, emptyList(), 0, emptyMap(),
            "Title a", "Body", "https://lib4gz.test", now - 1000, false
        )
        assertEquals(listOf(expected), list(caller))
        setSeen(caller, now - 1001)
        assertEquals(listOf(expected), list(caller))
        jdbc.update("UPDATE notification_cursors SET seen_at = ? WHERE user_id = ?", now - 1000, caller)
        assertEquals(listOf(expected.copy(read = true)), list(caller))
    }

    @Test
    fun `an announcement for teachers shows and counts only for the global role TEACHER`() {
        val teacher = addUser("t")
        val student = addUser("s")
        addRole(teacher, "USER")
        addRole(teacher, "TEACHER")
        addRole(student, "USER")
        val id = announce("t", now - 1000, audience = "TEACHERS")
        assertEquals(listOf(id), ids(teacher))
        assertEquals(1, count(teacher))
        assertEquals(emptyList<String>(), ids(student))
        assertEquals(0, count(student))
    }

    @Test
    fun `an expired, a future and a 91-day-old announcement are absent`() {
        val caller = addUser("c")
        announce("expired", now - 2000, expiresAt = now - 1000)
        announce("future", now + day)
        announce("old", now - 91 * day)
        val live = listOf(announce("ending", now - 3000, expiresAt = now + day), announce("aged", now - 89 * day))
        assertEquals(live, ids(caller))
        assertEquals(2, count(caller))
    }

    @Test
    fun `pages of a mixed list have no repeat and no gap, on one moment too`() {
        val caller = addUser("c")
        // Newest first; the five of one moment go by id, lines before announcements.
        val expected = listOf(
            announce("9", now - 1000),
            addLine("8", caller, now - 2000),
            addLine("7", caller, now - 3000), addLine("6", caller, now - 3000), addLine("5", caller, now - 3000),
            announce("7", now - 3000), announce("6", now - 3000),
            addLine("4", caller, now - 4000),
            announce("3", now - 5000),
        )
        for (limit in listOf(1, 2, 3, 4, 5, 8, 9)) {
            val seen = mutableListOf<String>()
            var cursor: String? = null
            do {
                val page = inbox.page(caller, "$limit", cursor).block()!!
                assertTrue(page.items.size <= limit)
                seen += page.items.map { it.id }
                cursor = page.nextCursor
            } while (cursor != null && seen.size <= expected.size)
            assertEquals(expected, seen, "limit $limit")
        }
    }

    @Test
    fun `a page without a limit holds 20 lines`() {
        val caller = addUser("c")
        (1..21).forEach { addLine("$it.", caller, now - it) }
        val page = inbox.page(caller, null, null).block()!!
        assertEquals(20, page.items.size)
        assertEquals(1, inbox.page(caller, null, page.nextCursor).block()!!.items.size)
    }

    @Test
    fun `the count is what is unread and arrived since the caller's own seen call`() {
        val caller = addUser("c")
        val other = addUser("o")
        setSeen(other, now + day)
        addLine("1", caller, now - 3000)
        addLine("2", caller, now - 2000)
        addLine("read", caller, now - 2000, readAt = now)
        addLine("other", other, now - 1000)
        announce("a", now - 1000)
        assertEquals(3, count(caller))

        inbox.markSeen(caller).block()
        assertTrue(seenAt(caller)!! >= now)
        assertEquals(now + day, seenAt(other))
        assertEquals(0, count(caller))
        assertEquals(3, list(caller).count { !it.read || it.kind == InboxItemKind.ANNOUNCEMENT })

        Thread.sleep(5)
        writer.write(handIn(other, caller))
        announce("b", System.currentTimeMillis())
        assertEquals(2, count(caller))

        // The second call moves the time the first one wrote.
        Thread.sleep(5)
        inbox.markSeen(caller).block()
        assertEquals(0, count(caller))
    }

    @Test
    fun `reading marks the caller's one line, and once`() {
        val caller = addUser("c")
        val id = addLine("1", caller, now - 1000)
        val untouched = addLine("2", caller, now - 2000)
        inbox.markRead(caller, id).block()
        val first = lines(caller).associate { it.id to it.readAt }
        assertTrue(first[id]!! >= now)
        assertNull(first[untouched])

        Thread.sleep(5)
        inbox.markRead(caller, id).block()
        assertEquals(first, lines(caller).associate { it.id to it.readAt })
    }

    @Test
    fun `reading another person's line, an unknown one or an announcement is 404 and changes nothing`() {
        val caller = addUser("c")
        val owner = addUser("o")
        val unread = addLine("unread", owner, now - 1000)
        val read = addLine("read", owner, now - 2000, readAt = now - 500)
        val before = lines(owner)
        for (id in listOf(unread, read, "ntf_none$tag", announce("a", now - 1000))) {
            val refused = assertThrows(ResourceNotFoundException::class.java, { inbox.markRead(caller, id).block() }, id)
            assertEquals("This notification is no longer here.", refused.message)
        }
        assertEquals(before, lines(owner))
    }

    @Test
    fun `read-all marks every unread line of the caller and no one else's`() {
        val caller = addUser("c")
        val other = addUser("o")
        addLine("1", caller, now - 1000)
        addLine("2", caller, now - 2000)
        val readBefore = addLine("3", caller, now - 3000, readAt = now - 500)
        addLine("other", other, now - 1000)
        inbox.markAllRead(caller).block()
        val after = lines(caller).associate { it.id to it.readAt }.toMutableMap()
        assertEquals(now - 500, after.remove(readBefore))
        assertEquals(2, after.values.count { it != null && it >= now })
        assertNull(lines(other).single().readAt)
    }

    // ---- The two deletes ----

    @Test
    fun `the clean-up deletes lines last touched over 90 days ago, read or not, and keeps the rest`(output: CapturedOutput) {
        // An old line left by a failed run would be in the count below.
        jdbc.update("DELETE FROM notifications WHERE updated_at < ?", now - 85 * day)
        val person = addUser("p")
        addLine("old", person, now - 91 * day)
        addLine("oldRead", person, now - 91 * day, readAt = now - 1000)
        val kept = addLine("kept", person, now - 89 * day)
        // Begun long ago, and something was added to it since.
        val touched = addLine("touched", person, now - 89 * day)
        jdbc.update("UPDATE notifications SET created_at = ? WHERE id = ?", now - 200 * day, touched)

        // The bean of this context is a mock.
        InboxCleanupJob(em, transactionTemplate).sweep()

        assertEquals(setOf(kept, touched), lines(person).map { it.id }.toSet())
        assertTrue(output.out.contains("Notification cleanup removed 2 rows"))
    }

    @Test
    fun `leaving a course deletes the person's lines about it, and no other line`() {
        val person = addUser("p")
        val other = addUser("o")
        writer.write(handIn("a", person, other))
        jdbc.update("UPDATE notifications SET read_at = ? WHERE recipient_id = ?", now, person)
        writer.write(handIn("a", person))
        writer.write(handIn("a", person).copy(courseId = "crs_2$tag", groupId = "les_2$tag"))
        val fromApp = addLine("app", person, now)
        assertEquals(4, lines(person).size)

        writer.deleteLinesOfCourse(person, "crs_$tag")

        val left = lines(person)
        assertEquals(setOf("crs_2$tag", null), left.map { it.courseId }.toSet())
        assertEquals(2, left.size)
        assertTrue(left.any { it.id == fromApp })
        assertEquals("crs_$tag", lines(other).single().courseId)
    }
}
