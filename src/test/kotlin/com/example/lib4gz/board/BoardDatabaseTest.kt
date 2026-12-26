package com.example.lib4gz.board

import com.example.lib4gz.Lib4gzApplication
import com.example.lib4gz.MigrationCheckGuard
import com.example.lib4gz.auth.job.RefreshTokenCleanupJob
import com.example.lib4gz.auth.job.RegistrationCleanupJob
import com.example.lib4gz.board.job.BoardAttachmentSweepJob
import com.example.lib4gz.board.model.entity.BoardColor
import com.example.lib4gz.board.model.payload.AddCommentRequest
import com.example.lib4gz.board.model.payload.BoardNoteResponse
import com.example.lib4gz.board.model.payload.BoardPerson
import com.example.lib4gz.board.model.payload.EditCommentRequest
import com.example.lib4gz.board.model.payload.EditNoteRequest
import com.example.lib4gz.board.model.payload.MoveNoteRequest
import com.example.lib4gz.board.model.payload.PinNoteRequest
import com.example.lib4gz.board.repo.BoardAttachmentRepo
import com.example.lib4gz.board.service.BoardAttachmentService
import com.example.lib4gz.board.service.BoardCommentService
import com.example.lib4gz.board.service.BoardReactionService
import com.example.lib4gz.board.service.BoardService
import com.example.lib4gz.common.exception.BadRequestException
import com.example.lib4gz.common.exception.ResourceNotFoundException
import com.example.lib4gz.common.exception.UnauthorizedException
import com.example.lib4gz.common.notification.inbox.InboxCleanupJob
import com.example.lib4gz.common.paging.Cursor
import com.example.lib4gz.common.utils.ExpandTokens
import com.example.lib4gz.courses.service.CourseService
import com.example.lib4gz.courses.service.LessonService
import com.example.lib4gz.courses.service.ModuleService
import com.example.lib4gz.exercise.job.AttachmentSweepJob
import com.example.lib4gz.exercise.repo.DeleteLockDatabaseTest
import com.example.lib4gz.exercise.repo.HoldingTransactionTemplate
import com.fasterxml.jackson.databind.ObjectMapper
import jakarta.persistence.EntityManagerFactory
import java.awt.image.BufferedImage
import java.io.ByteArrayOutputStream
import java.text.Normalizer
import java.time.Duration
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CyclicBarrier
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import javax.imageio.ImageIO
import javax.sql.DataSource
import kotlin.random.Random
import org.hibernate.SessionFactory
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.RepeatedTest
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.context.annotation.Import
import org.springframework.http.HttpStatus
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.mock.web.MockMultipartFile
import org.springframework.test.context.bean.override.mockito.MockitoBean
import org.springframework.web.server.ResponseStatusException

/**
 * The board against a real Postgres: its SQL, and writes that cross on several connections. Runs only inside
 * the migration check, and only when the resolved datasource is on localhost: it writes rows. Each test makes
 * its own.
 *
 * It names the classes, imports and mocks of `DeleteLockDatabaseTest`, in the same order, to run in that
 * test's context: a context of its own keeps 10 more connections open, and the throwaway Postgres takes 100.
 */
@EnabledIfEnvironmentVariable(named = "MIGRATION_CHECK", matches = "true")
@Import(MigrationCheckGuard::class)
@SpringBootTest(
    classes = [Lib4gzApplication::class, DeleteLockDatabaseTest.Holding::class],
    properties = [
        "spring.flyway.enabled=\${MIGRATION_CHECK:false}",
        "spring.jpa.hibernate.ddl-auto=\${MIGRATION_SCHEMA_CHECK:none}",
        "spring.jpa.properties.hibernate.boot.allow_jdbc_metadata_access=false",
    ]
)
class BoardDatabaseTest {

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

    @Autowired private lateinit var transactions: HoldingTransactionTemplate
    @Autowired private lateinit var board: BoardService
    @Autowired private lateinit var comments: BoardCommentService
    @Autowired private lateinit var reactions: BoardReactionService
    @Autowired private lateinit var uploads: BoardAttachmentService
    @Autowired private lateinit var pictureRepo: BoardAttachmentRepo
    @Autowired private lateinit var storage: FakeObjectStorage
    @Autowired private lateinit var entityManagerFactory: EntityManagerFactory
    @Autowired private lateinit var lessonService: LessonService
    @Autowired private lateinit var moduleService: ModuleService
    @Autowired private lateinit var courseService: CourseService
    @Autowired private lateinit var jdbc: JdbcTemplate
    @Autowired private lateinit var dataSource: DataSource
    @Autowired private lateinit var json: ObjectMapper

    @BeforeEach
    fun onlyOnThisMachine() {
        assumeTrue(MigrationCheckGuard.isLocal(MigrationCheckGuard.urlOf(dataSource)))
        storage.failure = null
        storage.onDelete = {}
    }

    /** The job as the timer runs it; the one in the context is a mock. */
    private val sweep by lazy { BoardAttachmentSweepJob(pictureRepo, storage, transactions) }

    /** One course of one teacher, who has no enrolment, with 16 learners and two lessons. */
    private inner class Room {
        val tag = UUID.randomUUID().toString().take(8)
        val teacher = "usr_t$tag"
        val learners = (1..16).map { "usr_s$it$tag" }
        val lesson = "les_a$tag"
        val otherLesson = "les_b$tag"

        init {
            for (user in learners + teacher) {
                jdbc.update(
                    "INSERT INTO users (id, username, name, email, email_verified, status, created_at, updated_at) VALUES (?, ?, ?, ?, true, 'ACTIVE', 1, 1)",
                    user, user, "Name $user", "$user@school.test"
                )
            }
            jdbc.update(
                "INSERT INTO courses (id, code, title, visibility, created_by, settings, created_at, updated_at) " +
                    "VALUES (?, ?, 'C', 'PRIVATE', ?, '{}', 1, 1)",
                "crs_$tag", tag, teacher
            )
            for (user in learners) {
                jdbc.update(
                    "INSERT INTO enrollments (id, course_id, user_id, role, status, joined_at, created_at, updated_at) " +
                        "VALUES (?, ?, ?, 'LEARNER', 'ACTIVE', 1, 1, 1)",
                    "enr_$user", "crs_$tag", user
                )
            }
            jdbc.update(
                "INSERT INTO modules (id, course_id, title, order_index, created_at, updated_at) VALUES (?, ?, 'M', 0, 1, 1)",
                "mod_$tag", "crs_$tag"
            )
            for (id in listOf(lesson, otherLesson)) {
                jdbc.update(
                    "INSERT INTO lessons (id, module_id, title, order_index, created_at, updated_at) VALUES (?, ?, 'L', 0, 1, 1)",
                    id, "mod_$tag"
                )
            }
        }

        /** Pins on the nth of the 35 spots of a grid whose notes just fit side by side. */
        fun pin(n: Int, by: String = learners[0], on: String = lesson): String = pinAt(120 + 260 * (n % 7), 120 + 260 * (n / 7), by, on)

        fun pinAt(x: Int, y: Int, by: String = learners[0], on: String = lesson): String =
            board.pinNote(on, by, PinNoteRequest(x, y, BoardColor.YELLOW, "text")).block(WAIT)!!.id

        fun move(note: String, x: Int, y: Int, by: String = learners[0]) = board.moveNote(note, by, MoveNoteRequest(x, y)).block(WAIT)!!

        fun delete(note: String, by: String = learners[0]) {
            board.deleteNote(note, by).block(WAIT)
        }

        fun edit(note: String, text: String, by: String = learners[0]) =
            board.editNote(note, by, EditNoteRequest(text, BoardColor.BLUE)).block(WAIT)!!

        fun open(note: String, by: String = learners[0]) = board.getNote(note, by).block(WAIT)!!

        fun comment(note: String, text: String = "text", by: String = learners[0], replyTo: String? = null) =
            comments.addComment(note, by, AddCommentRequest(text, replyTo)).block(WAIT)!!

        fun editComment(comment: String, text: String, by: String = learners[0]) =
            comments.editComment(comment, by, EditCommentRequest(text)).block(WAIT)!!

        fun deleteComment(comment: String, by: String = learners[0]) {
            comments.deleteComment(comment, by).block(WAIT)
        }

        fun page(note: String, limit: Int? = null, cursor: String? = null, by: String = learners[0]) =
            comments.pageComments(note, by, limit?.toString(), cursor).block(WAIT)!!

        /** The notes of the whole course. */
        fun feed(limit: Int? = null, cursor: String? = null, by: String = learners[0]) =
            board.pageCourseNotes("crs_$tag", by, limit?.toString(), cursor).block(WAIT)!!

        /** A second module with one lesson. Answers the lesson. */
        fun addModule(): String {
            jdbc.update(
                "INSERT INTO modules (id, course_id, title, order_index, created_at, updated_at) VALUES (?, ?, 'M2', 1, 1, 1)",
                "mod_2$tag", "crs_$tag"
            )
            jdbc.update(
                "INSERT INTO lessons (id, module_id, title, order_index, created_at, updated_at) VALUES (?, ?, 'L3', 0, 1, 1)",
                "les_c$tag", "mod_2$tag"
            )
            return "les_c$tag"
        }

        /** On a note or on a comment, by the prefix of its id. */
        fun react(target: String, emoji: String = "LIKE", by: String = learners[0]) {
            (if (target.startsWith("bnt")) reactions.reactToNote(target, by, emoji) else reactions.reactToComment(target, by, emoji)).block(WAIT)
        }

        fun unreact(target: String, emoji: String = "LIKE", by: String = learners[0]) {
            (if (target.startsWith("bnt")) reactions.unreactToNote(target, by, emoji) else reactions.unreactToComment(target, by, emoji)).block(WAIT)
        }

        fun people(q: String? = null, limit: String? = null, by: String = learners[0]) =
            board.findPeople(lesson, by, q, limit).block(WAIT)!!

        fun read(by: String = learners[0], on: String = lesson) = board.getBoard(on, by).block(WAIT)!!

        /** Where every note of the lesson lies, as the table has it. */
        fun spots(on: String = lesson): List<Pair<Int, Int>> =
            jdbc.query("SELECT x, y FROM board_notes WHERE lesson_id = ? ORDER BY id", { rs, _ -> rs.getInt(1) to rs.getInt(2) }, on)

        fun upload(by: String = learners[0], on: String = lesson): String =
            uploads.upload(on, by, MockMultipartFile("file", "cat.jpg", "image/jpeg", PHOTO)).block(WAIT)!!.id

        fun pinWith(pictures: List<String>, by: String = learners[0], n: Int = 0): String =
            board.pinNote(lesson, by, PinNoteRequest(120 + 260 * n, 120, BoardColor.YELLOW, "text", pictures)).block(WAIT)!!.id

        fun commentWith(note: String, pictures: List<String>, by: String = learners[0]): String =
            comments.addComment(note, by, AddCommentRequest("text", null, pictures)).block(WAIT)!!.id

        fun editPictures(note: String, pictures: List<String>, by: String = learners[0]) =
            board.editNote(note, by, EditNoteRequest("text", BoardColor.YELLOW, pictures)).block(WAIT)!!

        /** Deletes the lesson, or the module or course that holds it, as the teacher does. */
        fun deleteParent(kind: String) {
            when (kind) {
                "lesson" -> lessonService.deleteLesson(lesson, teacher)
                "module" -> moduleService.deleteModule("mod_$tag", teacher)
                "course" -> courseService.deleteCourse("crs_$tag", teacher)
                else -> error(kind)
            }.block(WAIT)
        }
    }

    /** Runs every call on a thread of its own, all let go at once. Answers how each ended. */
    private fun <T> atOnce(calls: List<() -> T>): List<Result<T>> {
        val start = CyclicBarrier(calls.size)
        val pool = Executors.newFixedThreadPool(calls.size)
        try {
            return calls.map { call -> pool.submit<Result<T>> { start.await(); runCatching(call) } }.map { it.get(60, TimeUnit.SECONDS) }
        } finally {
            pool.shutdownNow()
        }
    }

    private fun <T> assertOthersRefused(ends: List<Result<T>>, won: Int, sentence: String) {
        assertEquals(won, ends.count { it.isSuccess }, "$ends")
        ends.mapNotNull { it.exceptionOrNull() }.forEach {
            assertTrue(it is ResponseStatusException && it.statusCode == HttpStatus.CONFLICT && it.reason == sentence, "$it")
        }
    }

    // Writes at once

    @RepeatedTest(10)
    fun `two pins of one spot at once leave one note`() {
        val room = Room()
        val ends = atOnce(room.learners.take(2).map { { room.pinAt(1000, 750, it) } })
        assertOthersRefused(ends, 1, SPOT_TAKEN)
        assertEquals(listOf(1000 to 750), room.spots())
    }

    @RepeatedTest(5)
    fun `16 pins of 16 free spots at once leave 15 notes`() {
        val room = Room()
        val ends = atOnce(room.learners.mapIndexed { n, learner -> { room.pin(n, learner) } })
        assertOthersRefused(ends, 15, "This board is full.")
        assertEquals(15, room.spots().toSet().size)
        assertEquals(15, room.spots().size)
    }

    @RepeatedTest(5)
    fun `five pins of one learner at once leave two notes`() {
        val room = Room()
        val ends = atOnce((0..4).map { { room.pin(it) } })
        assertOthersRefused(ends, 2, "You already have 2 notes on this board.")
        assertEquals(2, room.spots().size)
    }

    @RepeatedTest(5)
    fun `two moves and a pin to one spot at once leave one note there`() {
        val room = Room()
        val (a, b, c) = room.learners
        val first = room.pin(0, a)
        val second = room.pin(1, b)
        val ends = atOnce(listOf({ room.move(first, 1000, 750, a) }, { room.move(second, 1100, 800, b) }, { room.pinAt(900, 700, c) }))
        assertOthersRefused(ends, 1, SPOT_TAKEN)
        val spots = room.spots()
        assertEquals(1, spots.count { it in setOf(1000 to 750, 1100 to 800, 900 to 700) }, "$spots")
    }

    @RepeatedTest(5)
    fun `two people who swap notes at once never leave two notes on one spot`() {
        val room = Room()
        val (a, b) = room.learners
        val first = room.pin(0, a)
        val second = room.pin(1, b)
        val ends = atOnce(listOf({ room.move(first, 380, 120, a) }, { room.move(second, 120, 120, b) }))
        assertOthersRefused(ends, 0, SPOT_TAKEN)
        assertEquals(setOf(120 to 120, 380 to 120), room.spots().toSet())
    }

    @Test
    fun `boards do not wait for each other`() {
        val room = Room()
        holding({ room.pin(0) }) {
            assertTrue(CompletableFuture.supplyAsync { room.pin(0, on = room.otherLesson) }.get(10, TimeUnit.SECONDS).isNotEmpty())
        }
        assertEquals(1, room.spots().size)
        assertEquals(1, room.spots(room.otherLesson).size)
    }

    @RepeatedTest(5)
    fun `one reaction pressed many times at once is one row and no error`() {
        val room = Room()
        val note = room.pin(0)
        val comment = room.comment(note).id
        val ends = atOnce((1..8).flatMap { listOf({ room.react(note) }, { room.react(comment) }) })
        assertTrue(ends.all { it.isSuccess }, "$ends")
        assertEquals(1, room.read().notes.single().reactionCount)
        assertEquals(1, room.page(note).items.single().reactions.single().count)
    }

    @RepeatedTest(5)
    fun `a class that comments, reacts and takes back at once is let through`() {
        val room = Room()
        val note = room.pin(0)
        val ends = atOnce(room.learners.flatMap { by -> listOf({ room.comment(note, by = by) }, { room.react(note, by = by) }) })
        assertTrue(ends.all { it.isSuccess }, "$ends")
        assertEquals(listOf(16, 16), room.read().notes.single().let { listOf(it.commentCount, it.reactionCount) })
        assertTrue(atOnce(room.learners.map { by -> { room.unreact(note, by = by) } }).all { it.isSuccess })
        assertEquals(0, room.read().notes.single().reactionCount)
    }

    /** A thread of replies deleted from both ends at once, and the note with it: none may deadlock. */
    @RepeatedTest(10)
    fun `deletes of a thread and of its note at once end well or answer removed`() {
        val room = Room()
        val note = room.pin(0)
        val thread = mutableListOf(room.comment(note).id)
        repeat(7) { thread += room.comment(note, replyTo = thread.last()).id }
        val ends = atOnce(
            thread.map { { room.deleteComment(it, room.teacher) } } + { room.delete(note) } +
                { room.comment(note, replyTo = thread[3]); Unit } + { room.react(thread[4]) } + { room.editComment(thread[5], "new"); Unit }
        )
        ends.filter { it.isFailure }.forEach(::assertRemoved)
        assertEquals(0, jdbc.queryForObject("SELECT count(*) FROM board_comments WHERE note_id = ?", Int::class.java, note))
    }

    @Test
    fun `reactions, comments and a pin wait for neither a comment nor a reaction`() {
        val room = Room()
        val note = room.pin(0)
        val by = room.learners[1]
        for (held in listOf({ room.react(note) }, { room.comment(note); Unit })) {
            holding(held) {
                CompletableFuture.runAsync {
                    room.react(note, by = by)
                    room.comment(note, by = by)
                    room.move(note, 1000, 750)
                    room.move(note, 120, 120)
                }.get(10, TimeUnit.SECONDS)
            }
        }
    }

    // One write held open just before its commit until Postgres shows the other waiting for it

    @Test
    fun `a move that waited for the note's delete answers removed`() {
        val room = Room()
        val note = room.pin(0)
        val second = cross({ room.delete(note, room.teacher) }) { room.move(note, 1000, 750) }
        assertRemoved(second)
        assertEquals(0, room.spots().size)
    }

    @Test
    fun `a delete that waited for a move or another delete ends well or answers removed`() {
        val room = Room()
        val note = room.pin(0)
        assertTrue(cross({ room.move(note, 1000, 750) }) { room.delete(note, room.teacher) }.isSuccess)
        assertEquals(0, room.spots().size)

        val other = room.pin(0)
        assertRemoved(cross({ room.delete(other) }) { room.delete(other, room.teacher) })
    }

    @Test
    fun `a pin that waited for a delete finds the spot and the allowance free`() {
        val room = Room()
        val note = room.pin(0)
        room.pin(1)
        assertTrue(cross({ room.delete(note) }) { room.pin(0) }.isSuccess)
        assertEquals(2, room.spots().size)
    }

    @Test
    fun `an edit that waited for the note's delete answers removed`() {
        val room = Room()
        val note = room.pin(0)
        assertRemoved(cross({ room.delete(note, room.teacher) }) { room.edit(note, "new") })
    }

    @Test
    fun `an edit that waited for a move keeps the move`() {
        val room = Room()
        val note = room.pin(0)
        assertTrue(cross({ room.move(note, 1000, 750) }) { room.edit(note, "new") }.isSuccess)
        val read = room.open(note)
        assertEquals(listOf<Any>(1000, 750, "new", BoardColor.BLUE), listOf(read.x, read.y, read.content, read.color))
    }

    @Test
    fun `a comment and a reaction that waited for the note's delete answer removed`() {
        val writes = listOf<Pair<String, (Room, String) -> Any>>(
            "for key share" to { room, note -> room.comment(note) },
            "insert into board_reactions" to { room, note -> room.react(note) }
        )
        for ((waitsIn, write) in writes) {
            val room = Room()
            val note = room.pin(0)
            assertRemoved(cross({ room.delete(note) }, waitsIn) { write(room, note) })
        }
    }

    @Test
    fun `a reply, a reaction, an edit and a delete that waited for the comment's delete answer removed`() {
        val writes = listOf<Pair<String, (Room, String, String) -> Any>>(
            "insert into board_comments" to { room, note, comment -> room.comment(note, replyTo = comment) },
            "insert into board_reactions" to { room, _, comment -> room.react(comment) },
            "for no key update" to { room, _, comment -> room.editComment(comment, "new") },
            "for no key update" to { room, _, comment -> room.deleteComment(comment) }
        )
        for ((waitsIn, write) in writes) {
            val room = Room()
            val note = room.pin(0)
            val comment = room.comment(note).id
            assertRemoved(cross({ room.deleteComment(comment, room.teacher) }, waitsIn) { write(room, note, comment) })
            assertEquals(0, room.page(note).items.size)
        }
    }

    /** The delete of the note stops at the note, before it locks a comment that this delete would then wait for. */
    @Test
    fun `an add and a delete of a comment hold the note against its delete and against nothing else`() {
        val room = Room()
        val note = room.pin(0)
        val comment = room.comment(note).id
        fun free(lock: String) =
            jdbc.queryForList("SELECT id FROM board_notes WHERE id = ? FOR $lock SKIP LOCKED", String::class.java, note).size == 1
        for (write in listOf({ room.comment(note); Unit }, { room.deleteComment(comment) })) {
            holding(write) { assertEquals(listOf(false, true), listOf(free("UPDATE"), free("NO KEY UPDATE"))) }
        }
    }

    @Test
    fun `a delete that waited for what hangs off its row takes that too`() {
        val room = Room()
        val note = room.pin(0)
        val original = room.comment(note).id
        val reply = cross({ room.react(original) }, "delete from board_comments") { room.deleteComment(original) }
        assertTrue(reply.isSuccess, "$reply")
        assertTrue(cross({ room.comment(note) }, "delete from board_notes") { room.delete(note) }.isSuccess)
        assertEquals(0, jdbc.queryForObject("SELECT count(*) FROM board_comments WHERE note_id = ?", Int::class.java, note))
        assertEquals(0, jdbc.queryForObject("SELECT count(*) FROM board_reactions WHERE comment_id = ?", Int::class.java, original))
    }

    @Test
    fun `a reaction that waited for its own twin ends well`() {
        val room = Room()
        val note = room.pin(0)
        val end = cross({ room.react(note) }, "insert into board_reactions") { room.react(note) }
        assertTrue(end.isSuccess, "$end")
        assertEquals(1, room.read().notes.single().reactionCount)
    }

    @ParameterizedTest
    @ValueSource(strings = ["lesson", "module", "course"])
    fun `a pin and a move that waited for the lesson's delete answer removed`(kind: String) {
        val pinned = Room()
        assertRemoved(cross({ pinned.deleteParent(kind) }) { pinned.pin(0, pinned.teacher) })
        assertEquals(0, pinned.spots().size)

        val moved = Room()
        val note = moved.pin(0)
        assertRemoved(cross({ moved.deleteParent(kind) }) { moved.move(note, 1000, 750) })
        assertEquals(emptyList<Any>(), moved.spots())
    }

    @ParameterizedTest
    @ValueSource(strings = ["lesson", "module", "course"])
    fun `the lesson's delete waits for a pin and takes its note`(kind: String) {
        val room = Room()
        val end = cross({ room.pin(0) }, waitsIn = "update lessons") { room.deleteParent(kind) }
        assertTrue(end.isSuccess, "$end")
        assertEquals(emptyList<Any>(), room.spots())
    }

    /** Before a call of a race that would otherwise always come first, so that over the rounds each side does. */
    private fun <T> late(call: () -> T): () -> T = { Thread.sleep(Random.nextLong(16)); call() }

    /** Many rounds with no hold: whichever comes first, the lesson is gone, no note is left and nobody fails. */
    @ParameterizedTest
    @ValueSource(strings = ["lesson", "module", "course"])
    fun `a lesson's delete racing pins, comments and moves leaves no note and no error`(kind: String) {
        var pinned = 0
        repeat(40) {
            val room = Room()
            val old = room.pin(0)
            val picture = room.upload(room.learners[1])
            val ends = atOnce(
                listOf<() -> Any?>(
                    { room.deleteParent(kind) },
                    late { room.pinWith(listOf(picture), room.learners[1], 1) },
                    late { room.pin(2, room.learners[2]) },
                    late { room.comment(old, by = room.learners[3]) },
                    late { room.move(old, 1000, 750) },
                    late { room.react(old, by = room.learners[4]) }
                )
            )
            assertTrue(ends[0].isSuccess, "${ends[0]}")
            ends.drop(1).filter { it.isFailure }.forEach(::assertRemoved)
            pinned += ends.subList(1, 3).count { it.isSuccess }
            assertEquals(emptyList<Any>(), room.spots())
            assertRemoved(runCatching { room.read() })
            // The picture went on a note that is gone, or never did: either way nothing holds it.
            assertTrue(pictureOf(picture) in setOf("READY null null", "PENDING null null"), pictureOf(picture))
        }
        println("board race on $kind: $pinned of 80 pins came before the delete")
    }

    // The three real deletes

    @ParameterizedTest
    @ValueSource(strings = ["lesson", "module", "course"])
    fun `a delete of the lesson, its module or its course leaves no note, comment or picture`(kind: String) {
        val room = Room()
        val other = Room()
        val kept = other.pin(0)
        val beside = room.pin(0, on = room.otherLesson)
        val onNote = room.upload()
        val note = room.pinWith(listOf(onNote))
        val onComment = room.upload(room.learners[1])
        val comment = room.commentWith(note, listOf(onComment), room.learners[1])
        room.react(comment)

        room.deleteParent(kind)

        assertEquals(emptyList<Any>(), room.spots())
        assertEquals(if (kind == "lesson") 1 else 0, room.spots(room.otherLesson).size, beside)
        assertEquals(listOf(kept), other.read().notes.map { it.id })
        assertEquals(0, jdbc.queryForObject("SELECT count(*) FROM board_comments WHERE note_id = ?", Int::class.java, note))
        assertEquals(0, jdbc.queryForObject("SELECT count(*) FROM board_reactions WHERE comment_id = ?", Int::class.java, comment))
        for (picture in listOf(onNote, onComment)) assertEquals("READY null null", pictureOf(picture))
        sweep.sweepOnce()
        for (picture in listOf(onNote, onComment)) assertGone(picture, room)
    }

    // Pictures

    /** Its status, its note and its comment; null when the row is gone. */
    private fun pictureOf(id: String): String? =
        jdbc.queryForList("SELECT concat(status, ' ', coalesce(note_id, 'null'), ' ', coalesce(comment_id, 'null')) FROM board_attachments WHERE id = ?", String::class.java, id)
            .singleOrNull()

    private fun key(id: String, room: Room) = "board/${room.lesson}/$id.jpg"

    private fun assertGone(id: String, room: Room) = assertEquals(listOf(null, false), listOf(pictureOf(id), key(id, room) in storage.keys))

    private fun assertKept(id: String, parent: String, room: Room) {
        val at = if (parent.startsWith("bnt")) "$parent null" else "null $parent"
        assertEquals(listOf("READY $at", true), listOf(pictureOf(id), key(id, room) in storage.keys))
    }

    private fun age(id: String, minutes: Long) =
        jdbc.update("UPDATE board_attachments SET updated_at = ? WHERE id = ?", System.currentTimeMillis() - minutes * 60_000, id)

    private fun assertNotThere(end: Result<Any?>) =
        assertEquals("One of the pictures is no longer there. Remove it and add it again.", (end.exceptionOrNull() as? BadRequestException)?.message, "$end")

    @Test
    fun `a note's delete leaves its pictures and its comments' with no parent, and one pass removes them`() {
        val room = Room()
        val (onNote, onComment, elsewhere) = List(3) { room.upload() }
        val note = room.pinWith(listOf(onNote))
        val comment = room.commentWith(note, listOf(onComment))
        val other = room.pinWith(listOf(elsewhere), n = 1)
        assertKept(onNote, note, room)
        assertKept(onComment, comment, room)

        room.delete(note)
        for (picture in listOf(onNote, onComment)) assertEquals("READY null null", pictureOf(picture))
        sweep.sweepOnce()
        for (picture in listOf(onNote, onComment)) assertGone(picture, room)
        assertKept(elsewhere, other, room)
    }

    @Test
    fun `a fresh upload survives a pass, one older than an hour does not, however old one on a note is`() {
        val room = Room()
        val (fresh, almost, old, used) = List(4) { room.upload() }
        val note = room.pinWith(listOf(used))
        age(almost, 59)
        age(old, 61)
        age(used, 100_000)
        sweep.sweepOnce()
        for (picture in listOf(fresh, almost)) {
            assertEquals(listOf("PENDING null null", true), listOf(pictureOf(picture), key(picture, room) in storage.keys))
        }
        assertGone(old, room)
        assertKept(used, note, room)
        assertNotThere(runCatching { room.commentWith(note, listOf(old)) })
    }

    @Test
    fun `an edit and a comment's delete let go of pictures, a read shows only what sits there`() {
        val room = Room()
        val (a, b, c, d) = List(4) { room.upload() }
        val note = room.pinWith(listOf(a, b))
        assertEquals(listOf(a, b), room.open(note).attachments.map { it.id })
        assertEquals(listOf(a, b), room.edit(note, "text").attachments.map { it.id })
        assertEquals(listOf(b, c), room.editPictures(note, listOf(c, b)).attachments.map { it.id })
        assertEquals("READY null null", pictureOf(a))
        val first = room.commentWith(note, listOf(d))
        val second = room.comment(note).id
        assertEquals(mapOf(first to listOf(d), second to emptyList()), room.page(note).items.associate { it.id to it.attachments.map { p -> p.id } })
        // Shown at last by nothing: neither another note's, nor a stranger's upload, nor one with no parent.
        val pending = room.upload()
        room.deleteComment(first)
        assertEquals(listOf(b, c), room.open(note).attachments.map { it.id })
        assertEquals(emptyList<Any>(), room.page(note).items.single().attachments)
        sweep.sweepOnce()
        listOf(a, d).forEach { assertGone(it, room) }
        listOf(b, c).forEach { assertKept(it, note, room) }
        assertEquals("PENDING null null", pictureOf(pending))
        // Let go of once, it is nobody's to take again.
        assertEquals(emptyList<Any>(), room.editPictures(note, emptyList()).attachments)
        assertNotThere(runCatching { room.editPictures(note, listOf(b)) })
    }

    @Test
    fun `a picture given up is gone after a pass, and one on a note is not given up`() {
        val room = Room()
        val (loose, used) = List(2) { room.upload() }
        val note = room.pinWith(listOf(used))
        uploads.remove(loose, room.learners[0]).block(WAIT)
        assertNotThere(runCatching { room.commentWith(note, listOf(loose)) })
        assertTrue(runCatching { uploads.remove(used, room.learners[0]).block(WAIT) }.exceptionOrNull() is BadRequestException)
        assertTrue(runCatching { uploads.remove(used, room.teacher).block(WAIT) }.exceptionOrNull() is ResourceNotFoundException)
        sweep.sweepOnce()
        assertGone(loose, room)
        assertKept(used, note, room)
    }

    @Test
    fun `a refused write takes no picture`() {
        val room = Room()
        room.pin(0, room.learners[1])
        val picture = room.upload()
        assertTrue(runCatching { room.pinWith(listOf(picture)) }.exceptionOrNull() is ResponseStatusException)
        assertEquals("PENDING null null", pictureOf(picture))
        assertKept(picture, room.pinWith(listOf(picture), n = 1), room)
    }

    @Test
    fun `a pass goes by an old upload that a write is taking, and never takes it after`() {
        val room = Room()
        val picture = room.upload()
        age(picture, 61)
        lateinit var note: String
        holding({ room.pinWith(listOf(picture)).also { note = it } }) {
            CompletableFuture.supplyAsync { sweep.sweepOnce() }.get(10, TimeUnit.SECONDS)
            assertTrue(key(picture, room) in storage.keys)
        }
        sweep.sweepOnce()
        assertKept(picture, note, room)
    }

    @Test
    fun `a write that waited for the pass that took its picture is a bad request`() {
        val room = Room()
        val note = room.pin(0)
        val comment = room.comment(note).id
        val writes = listOf<(String) -> Any>(
            { room.pinWith(listOf(it), n = 2) }, { room.editPictures(note, listOf(it)) }, { room.commentWith(note, listOf(it)) },
            { comments.editComment(comment, room.learners[0], EditCommentRequest("text", listOf(it))).block(WAIT)!! }
        )
        for (write in writes) {
            val picture = room.upload()
            age(picture, 61)
            assertNotThere(cross({ sweep.sweepOnce() }, "from board_attachments") { write(picture) })
            assertGone(picture, room)
        }
        assertEquals(listOf(1, 1), listOf(room.spots().size, room.page(note).items.size))
    }

    /** Old uploads taken by writes while two passes run: each ends on its note with its object, or refused and gone. */
    @Test
    fun `passes racing writes for the same old uploads never leave a picture without its object`() {
        var taken = 0
        repeat(40) {
            val room = Room()
            val byPeople = room.learners.take(6).associateWith { by -> List(3) { room.upload(by).also { id -> age(id, 61) } } }
            val ends = atOnce(
                byPeople.entries.mapIndexed<Map.Entry<String, List<String>>, () -> Any?> { n, (by, ids) -> { room.pinWith(ids.shuffled(), by, n) } } +
                    List(2) { late { sweep.sweepOnce() } }
            )
            ends.takeLast(2).forEach { assertTrue(it.isSuccess, "$it") }
            byPeople.values.forEachIndexed { n, ids ->
                val end = ends[n]
                if (end.isSuccess) {
                    taken++
                    ids.forEach { assertKept(it, end.getOrThrow() as String, room) }
                } else {
                    assertNotThere(end)
                }
            }
            sweep.sweepOnce()
            byPeople.values.forEachIndexed { n, ids -> if (ends[n].isFailure) ids.forEach { assertGone(it, room) } }
        }
        println("board sweep race: $taken of 240 writes took their pictures")
    }

    @RepeatedTest(10)
    fun `one picture named by several writes at once ends in one place`() {
        val room = Room()
        val note = room.pin(0)
        val ids = List(2) { room.upload() }
        val ends = atOnce(
            listOf({ room.commentWith(note, ids) }, { room.commentWith(note, ids.reversed()) }, { room.pinWith(ids, n = 2) }, { room.editPictures(note, ids).id })
        )
        assertEquals(1, ends.count { it.isSuccess }, "$ends")
        ends.filter { it.isFailure }.forEach(::assertNotThere)
        ids.forEach { assertKept(it, ends.single { end -> end.isSuccess }.getOrThrow(), room) }
    }

    @Test
    fun `a pass whose storage fails keeps the rows, shows nothing of them, and the next one takes them`() {
        val room = Room()
        val picture = room.upload()
        val note = room.pinWith(listOf(picture))
        room.editPictures(note, emptyList())
        storage.failure = IllegalStateException("R2 down")
        assertEquals(0, sweep.sweepOnce())
        assertEquals("DELETING null null", pictureOf(picture))
        assertNotThere(runCatching { room.editPictures(note, listOf(picture)) })
        assertEquals(emptyList<Any>(), room.open(note).attachments)
        storage.failure = null
        assertTrue(sweep.sweepOnce() >= 1)
        assertGone(picture, room)
    }

    @Test
    fun `the lesson and the module count their notes for a teacher`() {
        val room = Room()
        repeat(2) { room.pin(it) }
        room.pin(0, on = room.otherLesson)
        val both = ExpandTokens.parse("submissionCount,boardNoteCount")
        fun counts(by: String) = listOf(
            lessonService.getLessonById(room.lesson, by, both).block(WAIT)!!.boardNoteCount,
            moduleService.getModuleById("mod_${room.tag}", by, both).block(WAIT)!!.boardNoteCount
        )
        assertEquals(listOf(2, 3), counts(room.teacher))
        assertEquals(listOf(null, null), counts(room.learners[0]))
        lessonService.deleteLesson(room.otherLesson, room.teacher).block(WAIT)
        assertEquals(listOf(2, 2), counts(room.teacher))
    }

    // The bell

    private data class Line(
        val to: String, val type: String, val group: String, val lesson: String?, val actors: String, val params: Map<String, String>
    )

    /** Every line about the room's course, read or not. */
    private fun lines(room: Room): Set<Line> {
        val rows = jdbc.query(
            "SELECT recipient_id, type, group_key, lesson_id, array_to_string(actor_ids, ','), CAST(params AS text) FROM notifications WHERE course_id = ?",
            { rs, _ ->
                val params = json.readValue(rs.getString(6), Map::class.java).entries.associate { "${it.key}" to "${it.value}" }
                Line(rs.getString(1), rs.getString(2), rs.getString(3), rs.getString(4), rs.getString(5), params)
            },
            "crs_${room.tag}"
        )
        assertEquals(rows.size, rows.toSet().size, "$rows")
        return rows.toSet()
    }

    private fun line(room: Room, to: String, type: String, group: String, by: String, note: String, comment: String?) = Line(
        to, type, "$type:$group", room.lesson, by,
        mapOf("courseTitle" to "C", "lessonTitle" to "L", "noteId" to note) + (if (comment == null) emptyMap() else mapOf("commentId" to comment))
    )

    private fun setStatus(user: String, status: String) = jdbc.update("UPDATE enrollments SET status = ? WHERE id = ?", status, "enr_$user")

    private fun pinText(room: Room, text: String, by: String = room.learners[0]) =
        board.pinNote(room.lesson, by, PinNoteRequest(120, 120, BoardColor.YELLOW, text)).block(WAIT)!!.id

    @Test
    fun `one comment, one reply and one tag leave exactly their lines`() {
        val room = Room()
        val (author, second, third, tagged) = room.learners
        val note = room.pin(0, author)
        assertEquals(emptySet<Line>(), lines(room))

        val comment = room.comment(note, by = second).id
        val commented = line(room, author, "BOARD_NOTE_COMMENTED", note, second, note, comment)
        assertEquals(setOf(commented), lines(room))

        // The note's author replies, so the reply is the only event.
        val reply = room.comment(note, by = author, replyTo = comment).id
        val replied = line(room, second, "BOARD_COMMENT_REPLIED", comment, author, note, reply)
        assertEquals(setOf(commented, replied), lines(room))

        // The note's author tags in a comment of their own, so the tag is the only event.
        val tag = room.comment(note, "<@$tagged> <@${room.teacher}>", author).id
        val tags = listOf(tagged, room.teacher).map { line(room, it, "BOARD_MENTIONED", note, author, note, tag) }
        assertEquals(setOf(commented, replied) + tags, lines(room))

        val other = Room()
        val pinned = pinText(other, "<@${other.teacher}>")
        assertEquals(setOf(line(other, other.teacher, "BOARD_MENTIONED", pinned, other.learners[0], pinned, null)), lines(other))
        assertFalse(lines(room).any { it.to == third })
    }

    @Test
    fun `one write leaves one line per person, a reply before a comment before a tag`() {
        val room = Room()
        val (author, second, by, tagged) = room.learners
        val note = room.pin(0, author)
        val original = room.comment(note, "<@${room.learners[4]}>", author).id
        jdbc.update("DELETE FROM notifications WHERE course_id = ?", "crs_${room.tag}")

        val all = "<@$author> <@$second> <@$tagged> <@$by>"
        val reply = room.comment(note, all, by, original).id
        assertEquals(
            listOf(second, tagged).map { line(room, it, "BOARD_MENTIONED", note, by, note, reply) }.toSet() +
                line(room, author, "BOARD_COMMENT_REPLIED", original, by, note, reply),
            lines(room)
        )
    }

    @Test
    fun `unread lines collapse, name the newest comment, and a read one starts anew`() {
        val room = Room()
        val (author, second, third) = room.learners
        val note = room.pin(0, author)
        room.comment(note, by = second)
        val newest = room.comment(note, by = third).id
        val both = line(room, author, "BOARD_NOTE_COMMENTED", note, "$third,$second", note, newest)
        assertEquals(setOf(both), lines(room))
        jdbc.update("UPDATE notifications SET read_at = 1 WHERE course_id = ?", "crs_${room.tag}")
        val after = room.comment(note, by = second).id
        assertEquals(setOf(both, line(room, author, "BOARD_NOTE_COMMENTED", note, second, note, after)), lines(room))
    }

    @RepeatedTest(5)
    fun `a class that comments at once leaves the note's author one line that names them all`() {
        val room = Room()
        val author = room.learners[0]
        val note = room.pin(0, author)
        assertTrue(atOnce(room.learners.map { by -> { room.comment(note, by = by) } }).all { it.isSuccess })
        val line = lines(room).single()
        assertEquals(listOf(author, "BOARD_NOTE_COMMENTED"), listOf(line.to, line.type))
        assertEquals((room.learners - author).toSet(), line.actors.split(",").toSet())
        assertEquals(15, line.actors.split(",").size)
    }

    /**
     * The second edit reads the first one's tag under the lock. A second telling would join the unread line and
     * show only in its `updated_at`, a moment after `created_at`: hence the rounds.
     */
    @RepeatedTest(5)
    fun `an edit that waited for another tells nobody the first one told`() {
        val room = Room()
        val (author, first, second) = room.learners
        val note = pinText(room, "text")
        val comment = room.comment(note, by = author).id
        val edits = listOf<Pair<String, (String) -> Any>>(
            "for no key update of l" to { text -> room.edit(note, text) },
            "for no key update" to { text -> room.editComment(comment, text) }
        )
        for ((waitsIn, edit) in edits) {
            jdbc.update("DELETE FROM notifications WHERE course_id = ?", "crs_${room.tag}")
            val end = cross({ edit("<@$first>") }, waitsIn) { edit("<@$first> <@$second>") }
            assertTrue(end.isSuccess, "$end")
            assertEquals(setOf(first, second), lines(room).map { it.to }.toSet())
            val toldAgain = "SELECT count(*) FROM notifications WHERE course_id = ? AND updated_at <> created_at"
            assertEquals(0, jdbc.queryForObject(toldAgain, Int::class.java, "crs_${room.tag}"), waitsIn)
        }
    }

    @Test
    fun `whoever is not active when the line is written gets none`() {
        val room = Room()
        val (author, second, by, tagged) = room.learners
        val note = room.pin(0, author)
        val original = room.comment(note, by = second).id
        jdbc.update("DELETE FROM notifications WHERE course_id = ?", "crs_${room.tag}")
        for ((user, status) in listOf(author to "INACTIVE", second to "REJECTED")) setStatus(user, status)

        // The third passed the check of the text, and is taken out before the comment commits.
        holding({ room.comment(note, "<@$tagged> <@${room.teacher}>", by, original) }) { setStatus(tagged, "INACTIVE") }

        val reply = room.page(note, by = by).items.first().id
        assertEquals(setOf(line(room, room.teacher, "BOARD_MENTIONED", note, by, note, reply)), lines(room))
    }

    @Test
    fun `a comment that lost to the note's delete leaves no line`() {
        val room = Room()
        val (author, by) = room.learners
        val note = room.pin(0, author)
        assertRemoved(cross({ room.delete(note) }, "for key share") { room.comment(note, "<@${room.teacher}>", by) })
        assertEquals(emptySet<Line>(), lines(room))
    }

    /** Runs [write] up to its commit, then [meanwhile], then lets it commit. */
    private fun holding(write: () -> Any?, meanwhile: (Int) -> Unit) {
        val held = transactions.holdNext()
        val end = CompletableFuture.supplyAsync { runCatching(write) }
        try {
            while (!held.reached.await(20, TimeUnit.MILLISECONDS)) {
                if (end.isDone) throw AssertionError("the first write never held", end.get().exceptionOrNull())
            }
            meanwhile(held.pid)
        } finally {
            held.release.countDown()
        }
        end.get(60, TimeUnit.SECONDS).getOrThrow()
    }

    /** Holds [first] until [second] waits for it in a statement holding [waitsIn]. Answers how [second] ended. */
    private fun cross(first: () -> Any?, waitsIn: String = "for no key update of l", second: () -> Any?): Result<Any?> {
        lateinit var end: CompletableFuture<Result<Any?>>
        holding(first) { pid ->
            end = CompletableFuture.supplyAsync { runCatching(second) }
            awaitBlockedBy(pid, waitsIn, end)
        }
        return end.get(60, TimeUnit.SECONDS)
    }

    /** A session's text can still be its last statement when the wait shows, so it is read until it is the one meant. */
    private fun awaitBlockedBy(pid: Int, waitsIn: String, write: CompletableFuture<*>) {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(30)
        var seen: String? = null
        while (System.nanoTime() < deadline) {
            jdbc.queryForList("SELECT query FROM pg_stat_activity WHERE ? = ANY(pg_blocking_pids(pid))", String::class.java, pid)
                .firstOrNull()?.let { seen = it.lowercase() }
            if (seen?.contains(waitsIn) == true) return
            if (write.isDone) throw AssertionError("the second write did not wait for the first: ${write.get()}, last seen in: $seen")
            Thread.sleep(10)
        }
        throw AssertionError("nothing waited in $waitsIn, last seen in: $seen")
    }

    private fun assertRemoved(end: Result<Any?>) {
        val error = end.exceptionOrNull()
        assertTrue(error is ResourceNotFoundException && error.message == "This was removed.", "$end")
    }

    // Reads

    @Test
    fun `the board counts what hangs off each note and nothing of another lesson`() {
        val room = Room()
        val (a, b) = room.learners
        val busy = room.pin(0, a)
        val quiet = room.pin(1, b)
        val elsewhere = room.pin(0, a, room.otherLesson)
        fun comment(id: String, note: String) = jdbc.update(
            "INSERT INTO board_comments (id, note_id, author_id, content, is_reply, created_at, updated_at) VALUES (?, ?, ?, 'c', false, 1, 1)",
            "bcm_$id${room.tag}", note, a
        )
        fun reaction(id: String, note: String?, comment: String?, emoji: String) = jdbc.update(
            "INSERT INTO board_reactions (id, note_id, comment_id, user_id, emoji, created_at) VALUES (?, ?, ?, ?, ?, 1)",
            "brc_$id${room.tag}", note, comment, a, emoji
        )
        listOf("1", "2", "3").forEach { comment(it, busy) }
        comment("4", elsewhere)
        reaction("1", busy, null, "LIKE")
        reaction("2", busy, null, "LOVE")
        reaction("3", null, "bcm_1${room.tag}", "LIKE")

        val read = room.read(a)
        assertEquals(1, read.myNoteCount)
        assertEquals(
            mapOf(busy to (2 to 3), quiet to (0 to 0)),
            read.notes.associate { it.id to (it.reactionCount to it.commentCount) }
        )
        assertEquals("Name $a", read.notes.first { it.id == busy }.author.name)
        assertEquals(0, room.read(room.teacher).myNoteCount)

        room.delete(busy)
        assertEquals(listOf(quiet), room.read().notes.map { it.id })
        assertEquals(0, jdbc.queryForObject("SELECT count(*) FROM board_comments WHERE note_id = ?", Int::class.java, busy))
    }

    @Test
    fun `the stored tilt survives a move, and no answer holds an email`() {
        val room = Room()
        val pinned = board.pinNote(room.lesson, room.learners[0], PinNoteRequest(120, 120, BoardColor.PINK, "text")).block(WAIT)!!
        val moved = room.move(pinned.id, 1000, 750)
        val read = room.read()
        assertEquals(listOf(pinned.tilt, pinned.tilt), listOf(moved.tilt, read.notes.single().tilt))
        assertEquals(listOf(1000, 750), listOf(moved.x, moved.y))
        assertEquals(moved, read.notes.single())
        val comment = room.comment(pinned.id, "<@${room.learners[1]}>")
        room.react(pinned.id)
        room.react(comment.id)
        val reply = room.comment(pinned.id, "yes", replyTo = comment.id)
        for (answer in listOf(pinned, moved, read, comment, reply, room.open(pinned.id), room.page(pinned.id), room.feed(), room.people())) {
            val text = json.writeValueAsString(answer)
            assertFalse(text.contains("email") || text.contains("@school.test"), text)
        }
    }

    /** Only the row named is hidden, as an old or partial delete could leave it. */
    @ParameterizedTest
    @ValueSource(strings = ["lessons", "modules", "courses"])
    fun `every call answers removed while the lesson, its module or its course is hidden`(table: String) {
        val room = Room()
        val note = room.pin(0)
        val comment = room.comment(note).id
        val id = mapOf("lessons" to room.lesson, "modules" to "mod_${room.tag}", "courses" to "crs_${room.tag}").getValue(table)
        jdbc.update("UPDATE $table SET deleted_at = 1 WHERE id = ?", id)
        for (by in listOf(room.learners[0], room.teacher)) {
            assertRemoved(runCatching { room.open(note, by) })
            assertRemoved(runCatching { room.edit(note, "new", by) })
            assertRemoved(runCatching { room.people(by = by) })
            assertRemoved(runCatching { room.page(note, by = by) })
            assertRemoved(runCatching { room.comment(note, by = by) })
            assertRemoved(runCatching { room.editComment(comment, "new", by) })
            assertRemoved(runCatching { room.deleteComment(comment, by) })
            for (target in listOf(note, comment)) {
                assertRemoved(runCatching { room.react(target, by = by) })
                assertRemoved(runCatching { room.unreact(target, by = by) })
            }
            assertRemoved(runCatching { room.read(by) })
            assertRemoved(runCatching { room.pin(1, by) })
            assertRemoved(runCatching { room.move(note, 1000, 750, by) })
            assertRemoved(runCatching { room.delete(note, by) })
        }
        assertEquals(listOf(120 to 120), room.spots())
    }

    @Test
    fun `an opened note answers its counts, its text and the caller's reactions`() {
        val room = Room()
        val (a, b) = room.learners
        val note = room.pin(0, a)
        val text = "**Hi** \uD83D\uDE00 <@${room.teacher}> <b>"
        val edited = room.edit(note, text, a)
        room.comment(note, by = b)
        room.react(note, "SAD", a)
        room.react(note, "LIKE", b)
        room.react(note, "LIKE", a)
        val read = room.open(note, a)
        assertEquals(text, read.content)
        assertEquals(edited.editedAt, read.editedAt)
        assertEquals(listOf(BoardPerson(room.teacher, "Name ${room.teacher}", null)), read.mentions)
        assertEquals(listOf(3, 1), listOf(read.reactionCount, read.commentCount))
        assertEquals(
            listOf("LIKE 2 true $b,$a", "SAD 1 true $a"),
            read.reactions.map { r -> "${r.emoji} ${r.count} ${r.mine} ${r.people.joinToString(",") { it.id }}" }
        )
        assertEquals(listOf(true, false), room.open(note, b).reactions.map { it.mine })
    }

    @Test
    fun `a write that names a picture it cannot take is a bad request, never removed`() {
        val room = Room()
        val (a, b) = room.learners
        val note = room.pin(0)
        val comment = room.comment(note).id
        jdbc.update(
            "INSERT INTO board_attachments (id, uploader_id, lesson_id, status, object_key, content_type, size_bytes, created_at, updated_at) " +
                "VALUES (?, ?, ?, 'PENDING', ?, 'image/jpeg', 1, 1, 1)",
            "bat_${room.tag}", b, room.lesson, "board/${room.tag}"
        )
        for (picture in listOf("bat_unknown", "bat_${room.tag}", "")) {
            val ids = listOf(picture)
            val writes = listOf(
                board.pinNote(room.lesson, a, PinNoteRequest(1000, 750, BoardColor.PINK, "text", ids)),
                board.editNote(note, a, EditNoteRequest("new", BoardColor.PINK, ids)),
                comments.addComment(note, a, AddCommentRequest("text", null, ids)),
                comments.editComment(comment, a, EditCommentRequest("new", ids))
            )
            writes.forEach { write ->
                val error = runCatching { write.block(WAIT) }.exceptionOrNull()
                assertTrue(error is BadRequestException && !error.message.isNullOrBlank(), "$error")
            }
        }
        assertEquals(listOf("text", 1), room.open(note).let { listOf(it.content, it.commentCount) })
        assertEquals("text", room.page(note).items.single().content)
        assertEquals(1, room.spots().size)
    }

    /** Reactions put in the table by hand, a millisecond apart, by people the room does not know. */
    private fun crowd(room: Room, target: String, size: Int) = (1..size).forEach { n ->
        val id = "usr_c${n}_${target.takeLast(8)}"
        jdbc.update(
            "INSERT INTO users (id, username, name, email, email_verified, status, created_at, updated_at) VALUES (?, ?, ?, ?, true, 'ACTIVE', 1, 1)",
            id, id, "Crowd $n", "$id@school.test"
        )
        jdbc.update(
            "INSERT INTO board_reactions (id, note_id, comment_id, user_id, emoji, created_at) VALUES (?, ?, ?, ?, 'WOW', ?)",
            "brc_${n}_${target.takeLast(8)}_${room.tag}", target.takeIf { it.startsWith("bnt") }, target.takeIf { it.startsWith("bcm") }, id, n
        )
    }

    @Test
    fun `a reaction names 20 people, counts all and knows the caller past the 20`() {
        val room = Room()
        val note = room.pin(0)
        val comment = room.comment(note).id
        for (target in listOf(note, comment)) {
            crowd(room, target, 24)
            room.react(target, "WOW")
        }
        for (reaction in listOf(room.open(note).reactions.single(), room.page(note).items.single().reactions.single())) {
            assertEquals(listOf(25, true), listOf(reaction.count, reaction.mine))
            assertEquals((1..20).map { "Crowd $it" }, reaction.people.map { it.name })
        }
        assertFalse(room.open(note, room.learners[1]).reactions.single().mine)
    }

    @Test
    fun `pages run newest first with no repeat and no gap while comments come and go`() {
        val room = Room()
        val note = room.pin(0)
        val other = room.pin(1)
        room.comment(other)
        val all = (1..12).map { room.comment(note, "c$it").id }
        // Four share each moment: the id decides among them.
        all.forEachIndexed { n, id -> jdbc.update("UPDATE board_comments SET created_at = ? WHERE id = ?", n / 4, id) }
        val expected = jdbc.queryForList(
            "SELECT id FROM board_comments WHERE note_id = ? ORDER BY created_at DESC, id DESC", String::class.java, note
        )
        assertEquals(expected, room.page(note).items.map { it.id })
        assertEquals(null, room.page(note, 12).nextCursor)

        val first = room.page(note, 5)
        assertEquals(expected.take(5), first.items.map { it.id })
        // The row the cursor was cut from, one before it and one after it go; a new one comes.
        listOf(expected[4], expected[0], expected[6]).forEach { room.deleteComment(it) }
        val late = room.comment(note, "late").id
        val second = room.page(note, 5, first.nextCursor)
        assertEquals(listOf(5, 7, 8, 9, 10).map(expected::get), second.items.map { it.id })
        val third = room.page(note, 5, second.nextCursor)
        assertEquals(listOf(expected[11]), third.items.map { it.id })
        assertEquals(null, third.nextCursor)
        assertEquals(late, room.page(note).items.first().id)

        // An edit moves nothing: neither the moment nor the place of a comment.
        val before = room.page(note).items.map { it.id to it.createdAt }
        room.editComment(expected[8], "edited")
        assertEquals(before, room.page(note).items.map { it.id to it.createdAt })
    }

    @Test
    fun `a page is 50 comments and costs the same statements as a small one`() {
        val room = Room()
        val note = room.pin(0)
        var last: String? = null
        repeat(51) { n ->
            val by = room.learners[n % 16]
            last = room.comment(note, "<@${room.learners[(n + 1) % 16]}> hi", by, last).id
            room.react(last!!, "LIKE", by)
            room.react(last!!, "LOVE", room.learners[(n + 3) % 16])
        }
        // Two pictures on the note and on each comment, as uploads and writes would leave them.
        jdbc.update(
            "INSERT INTO board_attachments (id, uploader_id, lesson_id, note_id, comment_id, status, object_key, content_type, size_bytes, created_at, updated_at) " +
                "SELECT 'bat_' || n || t.id, ?, ?, t.note, t.comment, 'READY', 'board/' || n || t.id, 'image/jpeg', 1, n, n " +
                "FROM (SELECT id, NULL AS note, id AS comment FROM board_comments WHERE note_id = ? UNION ALL SELECT ?, ?, NULL) t, generate_series(1, 2) n",
            room.teacher, room.lesson, note, note, note
        )
        val stats = entityManagerFactory.unwrap(SessionFactory::class.java).statistics
        fun <T> counted(call: () -> T): Pair<T, Long> {
            stats.clear()
            return call() to stats.prepareStatementCount
        }
        stats.isStatisticsEnabled = true
        try {
            val (full, ofFull) = counted { room.page(note) }
            val (small, ofSmall) = counted { room.page(note, 2) }
            val (opened, ofNote) = counted { room.open(note) }
            assertEquals(listOf(50, 2), listOf(full.items.size, small.items.size))
            assertTrue(full.items.all { it.reactions.size == 2 && it.mentions.isNotEmpty() && it.replyTo!!.excerpt.endsWith(" hi") && it.attachments.size == 2 })
            assertEquals(2, opened.attachments.size)
            assertEquals(ofFull, ofSmall)
            println("board statements: page $ofFull, note $ofNote")
            assertTrue(ofFull <= 10 && ofNote <= 10, "page $ofFull, note $ofNote")
        } finally {
            stats.isStatisticsEnabled = false
        }
    }

    // The notes of a whole course

    private fun assertMembersOnly(end: Result<Any?>) = assertTrue(end.exceptionOrNull() is UnauthorizedException, "$end")

    @Test
    fun `the course's notes are for its teachers and active students alone`() {
        val room = Room()
        val (author, active, pending, inactive, rejected) = room.learners
        val teaching = room.learners[5]
        listOf(pending to "PENDING", inactive to "INACTIVE", rejected to "REJECTED").forEach { (id, status) -> setStatus(id, status) }
        jdbc.update("UPDATE enrollments SET role = 'TEACHER' WHERE id = ?", "enr_$teaching")
        val note = room.pin(0, author)
        fun flags(by: String) = room.feed(by = by).items.single().note.let { listOf(it.canEdit, it.canDelete, it.canMove) }
        assertEquals(listOf(true, true, true), flags(author))
        assertEquals(listOf(false, false, false), flags(active))
        for (by in listOf(room.teacher, teaching)) assertEquals(listOf(false, true, false), flags(by))
        val other = Room()
        for (by in listOf(pending, inactive, rejected, other.learners[0], other.teacher, "usr_none")) {
            assertMembersOnly(runCatching { room.feed(by = by) })
        }
        for (by in listOf(room.teacher, author)) assertRemoved(runCatching { board.pageCourseNotes("crs_none", by, null, null).block(WAIT) })
        assertEquals(listOf(note), room.feed().items.map { it.note.id })
    }

    @Test
    fun `the course's notes run newest first over its lessons, each as it opens, and none of another course`() {
        val room = Room()
        val (a, b) = room.learners
        Room().pin(0)
        assertEquals(emptyList<Any>(), room.feed().items)
        jdbc.update("UPDATE lessons SET title = 'Other' WHERE id = ?", room.otherLesson)
        val picture = room.upload()
        val pictured = room.pinWith(listOf(picture))
        val elsewhere = room.pin(0, b, room.otherLesson)
        val last = room.pin(1, b)
        listOf(pictured, elsewhere, last).forEachIndexed { n, id -> jdbc.update("UPDATE board_notes SET created_at = ? WHERE id = ?", n, id) }
        room.comment(pictured, by = b)
        room.react(pictured, "SAD", b)
        room.react(pictured, "LIKE", a)
        room.edit(elsewhere, "<@${room.teacher}> **Hi**", b)

        val page = room.feed()
        assertEquals(listOf(last to "L", elsewhere to "Other", pictured to "L"), page.items.map { it.note.id to it.lessonTitle })
        assertEquals(null, page.nextCursor)
        for (by in listOf(a, b, room.teacher)) for (item in room.feed(by = by).items) {
            // A picture's link is signed anew by each read.
            fun plain(note: BoardNoteResponse) = note.copy(attachments = note.attachments.map { it.copy(url = "", urlExpiresAt = 0) })
            assertEquals(plain(room.open(item.note.id, by)), plain(item.note))
        }
        assertEquals(listOf(picture), page.items.last().note.attachments.map { it.id })
        assertEquals(listOf(2, 1), page.items.last().note.let { listOf(it.reactionCount, it.commentCount) })
        assertEquals(listOf("Name ${room.teacher}"), page.items[1].note.mentions.map { it.name })

        // Neither an edit, a comment nor a move lifts a note.
        room.move(pictured, 1000, 750)
        assertEquals(page.items.map { it.note.id }, room.feed().items.map { it.note.id })
    }

    @Test
    fun `pages of the course's notes have no repeat and no gap while notes of one moment come and go`() {
        val room = Room()
        val all = (0..11).map { room.pin(it, room.teacher, if (it % 2 == 0) room.lesson else room.otherLesson) }
        // Four share each moment: the id decides among them, over both lessons.
        all.forEachIndexed { n, id -> jdbc.update("UPDATE board_notes SET created_at = ? WHERE id = ?", n / 4, id) }
        val expected = jdbc.queryForList(
            "SELECT id FROM board_notes WHERE course_id = ? ORDER BY created_at DESC, id DESC", String::class.java, "crs_${room.tag}"
        )
        fun ids(limit: Int?, cursor: String? = null) = room.feed(limit, cursor).items.map { it.note.id }
        assertEquals(expected.take(10), ids(null))
        assertEquals(expected.drop(10), ids(null, room.feed().nextCursor))
        assertEquals(expected, ids(12))
        assertEquals(null, room.feed(12).nextCursor)
        for (size in 1..11) {
            val seen = mutableListOf<String>()
            var cursor: String? = null
            do {
                val page = room.feed(size, cursor)
                seen += page.items.map { it.note.id }
                cursor = page.nextCursor
            } while (cursor != null)
            assertEquals(expected, seen, "$size")
        }

        val first = room.feed(5)
        // The note the cursor was cut from, one before it and one after it go; a new one comes.
        listOf(expected[4], expected[0], expected[6]).forEach { room.delete(it, room.teacher) }
        val late = room.pin(20, room.teacher)
        assertEquals(listOf(5, 7, 8, 9, 10).map(expected::get), ids(5, first.nextCursor))
        assertEquals(late, ids(null).first())
    }

    /** Only the row named is hidden, as an old or partial delete could leave it. */
    @Test
    fun `the course's notes leave out a hidden lesson and a hidden module, and a hidden course is removed`() {
        val room = Room()
        val hidden = room.pin(0)
        val beside = room.pin(0, on = room.otherLesson)
        val apart = room.pin(0, on = room.addModule())
        fun ids() = room.feed().items.map { it.note.id }.toSet()
        assertEquals(setOf(hidden, beside, apart), ids())
        fun hide(table: String, id: String, at: Int?) = jdbc.update("UPDATE $table SET deleted_at = ? WHERE id = ?", at, id)
        hide("lessons", room.lesson, 1)
        assertEquals(setOf(beside, apart), ids())
        hide("lessons", room.lesson, null)
        hide("modules", "mod_${room.tag}", 1)
        assertEquals(setOf(apart), ids())
        hide("courses", "crs_${room.tag}", 1)
        for (by in listOf(room.teacher, room.learners[0], Room().teacher)) assertRemoved(runCatching { room.feed(by = by) })
    }

    @ParameterizedTest
    @ValueSource(strings = ["lesson", "module", "course"])
    fun `the course's notes after a real delete of a lesson, a module or the course`(kind: String) {
        val room = Room()
        room.pin(0)
        val beside = room.pin(0, on = room.otherLesson)
        val apart = room.pin(0, on = room.addModule())
        room.deleteParent(kind)
        val left = mapOf("lesson" to setOf(beside, apart), "module" to setOf(apart))[kind]
        if (left == null) assertRemoved(runCatching { room.feed() })
        else assertEquals(left, room.feed().items.map { it.note.id }.toSet())
    }

    @Test
    fun `a broken cursor of the course's notes is a bad request`() {
        val room = Room()
        room.pin(0)
        for (cursor in listOf("abc", "%%%", Cursor.encode(1), Cursor.encode("x", "bnt_1"), Cursor.encode(1, "bnt_\u0000"))) {
            assertTrue(runCatching { room.feed(cursor = cursor) }.exceptionOrNull() is BadRequestException, cursor)
        }
    }

    @Test
    fun `10 notes of the course cost the same statements as one`() {
        val room = Room()
        val notes = room.learners.take(11).mapIndexed { n, by -> room.pin(n, by, if (n % 2 == 0) room.lesson else room.otherLesson) }
        notes.forEachIndexed { n, note ->
            room.edit(note, "<@${room.learners[n + 1]}> <@${room.teacher}>", room.learners[n])
            room.comment(note)
            room.react(note, "LIKE", room.learners[n + 2])
            room.react(note, "LOVE", room.learners[n + 3])
        }
        jdbc.update(
            "INSERT INTO board_attachments (id, uploader_id, lesson_id, note_id, status, object_key, content_type, size_bytes, created_at, updated_at) " +
                "SELECT 'bat_' || n || t.id, t.author_id, t.lesson_id, t.id, 'READY', 'board/' || n || t.id, 'image/jpeg', 1, n, n " +
                "FROM board_notes t, generate_series(1, 2) n WHERE t.course_id = ?",
            "crs_${room.tag}"
        )
        val stats = entityManagerFactory.unwrap(SessionFactory::class.java).statistics
        fun <T> counted(call: () -> T): Pair<T, Long> {
            stats.clear()
            return call() to stats.prepareStatementCount
        }
        stats.isStatisticsEnabled = true
        try {
            val (one, ofOne) = counted { room.feed(1) }
            val (ten, ofTen) = counted { room.feed() }
            val (_, ofNext) = counted { room.feed(cursor = ten.nextCursor) }
            assertEquals(listOf(1, 10), listOf(one.items.size, ten.items.size))
            assertTrue(ten.items.all { (note, _) -> note.mentions.size == 2 && note.attachments.size == 2 && note.reactions.size == 2 && note.commentCount == 1 })
            println("board statements: course's notes $ofOne for 1, $ofTen for 10, $ofNext for the page after")
            assertEquals(ofOne, ofTen)
            assertEquals(ofOne, ofNext)
            assertTrue(ofTen <= 10, "$ofTen")
        } finally {
            stats.isStatisticsEnabled = false
        }
    }

    @Test
    fun `a reply loses its quote with its original and stays a reply`() {
        val room = Room()
        val (a, b) = room.learners
        val note = room.pin(0)
        val original = room.comment(note, "<@$b> " + "x".repeat(100), a).id
        val reply = room.comment(note, "yes", b, original)
        assertEquals(listOf(original, a, 80), reply.replyTo!!.let { listOf(it.id, it.author.id, it.excerpt.length) })
        assertEquals(listOf(b), reply.mentions.map { it.id })
        room.deleteComment(original, room.teacher)
        room.editComment(reply.id, "still yes", b)
        val read = room.page(note).items.single()
        assertEquals(listOf(null, true, "still yes"), listOf(read.replyTo, read.replyToDeleted, read.content))
        assertEquals(emptyList<BoardPerson>(), read.mentions)
    }

    @Test
    fun `someone tagged who left keeps their name and survives an edit, and nobody else can tag them`() {
        val room = Room()
        val (a, b) = room.learners
        val c = room.learners[2]
        val note = room.pin(0)
        val tag = "<@$b>"
        val comment = room.comment(note, tag, a).id
        val plain = room.comment(note, "plain", a).id
        room.edit(note, tag)
        jdbc.update("UPDATE enrollments SET status = 'INACTIVE' WHERE id = ?", "enr_$b")
        assertEquals(listOf("Name $b"), room.page(note).items.last().mentions.map { it.name })
        assertEquals(listOf("Name $b"), room.open(note).mentions.map { it.name })
        assertEquals(listOf(b, c), room.editComment(comment, "$tag <@$c> new", a).mentions.map { it.id })
        assertEquals(listOf(c, b), room.edit(note, "<@$c> $tag").mentions.map { it.id })
        val other = room.pin(1)
        for (write in listOf({ room.comment(note, tag, a) }, { room.editComment(plain, tag, a) }, { room.edit(other, tag) })) {
            assertTrue(runCatching(write).exceptionOrNull() is BadRequestException)
        }
        assertTrue(runCatching { room.page(note, by = b) }.exceptionOrNull() is UnauthorizedException)
    }

    @Test
    fun `the people are the members and the creator, each once, found by name and never by email`() {
        val room = Room()
        val (pending, inactive, rejected, an, percent) = room.learners
        val unnamed = room.learners[5]
        listOf(pending to "PENDING", inactive to "INACTIVE", rejected to "REJECTED").forEach { (id, status) ->
            jdbc.update("UPDATE enrollments SET status = ? WHERE id = ?", status, "enr_$id")
        }
        fun rename(id: String, name: String) = jdbc.update("UPDATE users SET name = ? WHERE id = ?", name, id)
        rename(an, "Ân Nguyễn")
        rename(percent, "50%_!")
        rename(unnamed, " ")
        rename(room.teacher, "Teacher")

        val members = (room.learners - setOf(pending, inactive, rejected) + room.teacher).toSet()
        fun people(q: String? = null, limit: String? = null) = room.people(q, limit, room.teacher)
        fun all() = people(limit = "100").map { it.id }
        assertEquals(members, all().toSet())
        assertEquals(members.size, all().size)
        jdbc.update(
            "INSERT INTO enrollments (id, course_id, user_id, role, status, joined_at, created_at, updated_at) VALUES (?, ?, ?, 'TEACHER', 'ACTIVE', 1, 1, 1)",
            "enr_${room.teacher}", "crs_${room.tag}", room.teacher
        )
        assertEquals(members.size, all().size)

        assertEquals(8, people().size)
        assertEquals(listOf(an), people(" ân ngu").map { it.id })
        for (q in listOf("%", "_!", "!", "0%_")) assertEquals(listOf(percent), people(q).map { it.id }, q)
        assertEquals(listOf(BoardPerson(unnamed, unnamed, null)), people(unnamed))
        assertEquals(listOf(room.teacher), people("teach\u0000er").map { it.id })
        for (q in listOf("@school", "school.test", "${room.learners[6]}@")) assertEquals(emptyList<BoardPerson>(), people(q), q)
        assertEquals(emptyList<BoardPerson>(), people("Name $pending"))
    }

    @Test
    fun `the people are found without accents, whichever way a name or a search is typed`() {
        val room = Room()
        val names = listOf("Ân Nguyễn", "Đỗ Đức", "Trần Thị Hường", "Adam Lee", "50% Ứng_Hòa").map { Normalizer.normalize(it, Normalizer.Form.NFC) }
        // The last person's name is stored taken apart, as some keyboards send it.
        val stored = names + Normalizer.normalize("Đặng Ấn", Normalizer.Form.NFD)
        stored.forEachIndexed { n, name -> jdbc.update("UPDATE users SET name = ? WHERE id = ?", name, room.learners[n]) }
        jdbc.update("UPDATE users SET name = 'zzz' WHERE id = ?", room.teacher)
        fun found(q: String) = room.people(q, "100").map { stored.indexOf(it.name) }.toSet() - setOf(-1)
        val expected = mapOf(
            "an" to setOf(0, 2, 5), "ân" to setOf(0, 2, 5), "AN NGUYEN" to setOf(0), "Ấn" to setOf(0, 2, 5),
            "d" to setOf(1, 3, 5), "Đ" to setOf(1, 3, 5), "đỗ đức" to setOf(1), "do duc" to setOf(1), "dang an" to setOf(5),
            "huong" to setOf(2), "HƯỜNG" to setOf(2), "ung_hoa" to setOf(4), "0% ư" to setOf(4), "_" to setOf(4), "%" to setOf(4), "e%" to emptySet()
        )
        for ((q, who) in expected) for (form in listOf(Normalizer.Form.NFC, Normalizer.Form.NFD)) {
            assertEquals(who, found(Normalizer.normalize(q, form)), "$q $form")
        }
    }

    private companion object {
        /** A real one: the real photo check reads it. */
        val PHOTO: ByteArray = ByteArrayOutputStream().also { ImageIO.write(BufferedImage(40, 30, BufferedImage.TYPE_INT_RGB), "jpg", it) }.toByteArray()

        val WAIT: Duration = Duration.ofSeconds(60)
        const val SPOT_TAKEN = "Someone just pinned a note here. Pick another spot."
    }
}
