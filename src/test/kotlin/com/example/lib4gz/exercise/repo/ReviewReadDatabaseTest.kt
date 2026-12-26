package com.example.lib4gz.exercise.repo

import com.example.lib4gz.MigrationCheckGuard
import com.example.lib4gz.auth.job.RefreshTokenCleanupJob
import com.example.lib4gz.auth.job.RegistrationCleanupJob
import com.example.lib4gz.auth.model.entity.User
import com.example.lib4gz.board.job.BoardAttachmentSweepJob
import com.example.lib4gz.common.config.common.PZRequestHeader
import com.example.lib4gz.common.config.security.JwtProvider
import com.example.lib4gz.common.exception.BadRequestException
import com.example.lib4gz.common.exception.ResourceNotFoundException
import com.example.lib4gz.common.exception.UnauthorizedException
import com.example.lib4gz.common.notification.inbox.InboxCleanupJob
import com.example.lib4gz.common.paging.CursorPage
import com.example.lib4gz.common.storage.ObjectStorage
import com.example.lib4gz.common.utils.ExpandTokens
import com.example.lib4gz.exercise.job.AttachmentSweepJob
import com.example.lib4gz.exercise.model.entity.AnswerMark
import com.example.lib4gz.exercise.model.entity.MarkSource
import com.example.lib4gz.exercise.model.payload.AnswerRequest
import com.example.lib4gz.exercise.model.payload.CreateSubmissionRequest
import com.example.lib4gz.exercise.model.payload.MarkRequest
import com.example.lib4gz.exercise.model.payload.ReviewLessonItem
import com.example.lib4gz.exercise.model.payload.ReviewQuestionItem
import com.example.lib4gz.exercise.model.payload.ReviewStudentRow
import com.example.lib4gz.exercise.model.payload.StudentReviewResponse
import com.example.lib4gz.exercise.service.ExerciseService
import com.example.lib4gz.exercise.service.ReviewAllService
import com.example.lib4gz.exercise.service.ReviewReadService
import com.example.lib4gz.exercise.service.SubmissionService
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable
import org.mockito.ArgumentMatchers.any
import org.mockito.ArgumentMatchers.anyString
import org.mockito.Mockito.`when`
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.context.annotation.Import
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.test.context.bean.override.mockito.MockitoBean
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.asyncDispatch
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.status
import java.time.Duration
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import javax.sql.DataSource

/**
 * A teacher's reviewing reads, and marking all as reviewed, against a real Postgres: what each count counts, the paging, the neighbours,
 * the number of statements, and who is refused with a real token. Runs only inside the migration check, and
 * only when the resolved datasource is on localhost: it writes rows. See `Lib4gzApplicationTests`. Each test
 * makes its own course under a random tag. Storage is a mock that is on and signs links.
 */
@EnabledIfEnvironmentVariable(named = "MIGRATION_CHECK", matches = "true")
@Import(MigrationCheckGuard::class)
@AutoConfigureMockMvc
@SpringBootTest(
    properties = [
        "spring.flyway.enabled=\${MIGRATION_CHECK:false}",
        "spring.jpa.hibernate.ddl-auto=\${MIGRATION_SCHEMA_CHECK:none}",
        "spring.jpa.properties.hibernate.boot.allow_jdbc_metadata_access=false",
        "spring.jpa.properties.hibernate.session_factory.statement_inspector=com.example.lib4gz.exercise.repo.RecordingStatementInspector",
    ]
)
class ReviewReadDatabaseTest {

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

    @Autowired private lateinit var service: ReviewReadService
    @Autowired private lateinit var reviewAllService: ReviewAllService
    @Autowired private lateinit var submissionService: SubmissionService
    @Autowired private lateinit var exerciseService: ExerciseService
    @Autowired private lateinit var reviewReadRepo: ReviewReadRepo
    @Autowired private lateinit var questionRepo: QuestionRepo
    @Autowired private lateinit var jwtProvider: JwtProvider
    @Autowired private lateinit var jdbc: JdbcTemplate
    @Autowired private lateinit var dataSource: DataSource
    @Autowired private lateinit var mvc: MockMvc

    @BeforeEach
    fun setUp() {
        assumeTrue(MigrationCheckGuard.isLocal(MigrationCheckGuard.urlOf(dataSource)))
        `when`(storage.enabled).thenReturn(true)
        `when`(storage.presignView(anyString(), any(Duration::class.java) ?: Duration.ZERO))
            .thenAnswer { "https://view.test/${it.arguments[0]}" }
    }

    /** One course, whose creator has no enrolment. Every id is made here, so nothing meets another test's rows. */
    private inner class Fixture {
        private val tag = UUID.randomUUID().toString().take(8)
        private val base = System.currentTimeMillis()
        private var made = 0
        val course = id("crs")
        val creator = user("Creator")

        init {
            jdbc.update(
                "INSERT INTO courses (id, code, title, visibility, created_by, settings, created_at, updated_at) " +
                    "VALUES (?, ?, 'C', 'PRIVATE', ?, '{}', ?, ?)",
                course, "c$tag", creator, base, base
            )
        }

        val teacher = member("Teacher", role = "TEACHER")

        /** Zero-padded, so ids sort in the order they were made. */
        fun id(prefix: String) = "${prefix}_$tag${"%04d".format(made++)}"

        fun user(name: String): String = id("usr").also {
            jdbc.update(
                "INSERT INTO users (id, username, name, email, email_verified, status, created_at, updated_at) VALUES (?, ?, ?, ?, true, 'ACTIVE', ?, ?)",
                it, it, name, "$it@school.test", base, base
            )
        }

        fun member(name: String, role: String = "LEARNER", status: String = "ACTIVE"): String =
            user(name).also { enrol(it, role, status) }

        fun enrol(user: String, role: String = "LEARNER", status: String = "ACTIVE") {
            jdbc.update(
                "INSERT INTO enrollments (id, course_id, user_id, role, status, created_at, updated_at) VALUES (?, ?, ?, ?, ?, ?, ?)",
                id("enr"), course, user, role, status, base, base
            )
        }

        fun module(title: String = "M", order: Int = 0): String = id("mod").also {
            jdbc.update(
                "INSERT INTO modules (id, course_id, title, order_index, created_at, updated_at) VALUES (?, ?, ?, ?, ?, ?)",
                it, course, title, order, base, base
            )
        }

        fun lesson(module: String = module(), title: String = "L", order: Int = 0): String = id("les").also {
            jdbc.update(
                "INSERT INTO lessons (id, module_id, title, order_index, created_at, updated_at) VALUES (?, ?, ?, ?, ?, ?)",
                it, module, title, order, base, base
            )
        }

        fun exercise(lesson: String, type: String = "TEXT_ANSWER", order: Int = 0): String = id("exc").also {
            jdbc.update(
                "INSERT INTO exercises (id, lesson_id, title, type, settings, order_index, created_at, updated_at) VALUES (?, ?, 'E', ?, '{}', ?, ?, ?)",
                it, lesson, type, order, base, base
            )
        }

        fun question(exercise: String, order: Int = 0, meta: String = "{}", content: String = "Q"): String = id("qst").also {
            jdbc.update(
                "INSERT INTO questions (id, exercise_id, content, order_index, meta, visibility, created_at, updated_at) " +
                    "VALUES (?, ?, ?, ?, ?::jsonb, 'VISIBLE', ?, ?)",
                it, exercise, content, order, meta, base, base
            )
        }

        fun handIn(exercise: String, user: String, status: String = "SUBMITTED"): String = id("sub").also {
            jdbc.update(
                "INSERT INTO submissions (id, exercise_id, user_id, status, created_at, updated_at) VALUES (?, ?, ?, ?, ?, ?)",
                it, exercise, user, status, base, base
            )
        }

        fun answer(
            submission: String, question: String, text: String?, mark: String? = null, comment: String? = null,
            answeredAt: Long = base
        ): String = id("ans").also {
            jdbc.update(
                "INSERT INTO student_answers (id, question_id, submission_id, answer, teacher_comment, mark, mark_source, answered_at, created_at, updated_at) " +
                    "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?)",
                it, question, submission, text, comment, mark, mark?.let { "TEACHER" }, answeredAt, base, base
            )
        }

        fun photo(submission: String, status: String = "READY"): String = id("att").also {
            jdbc.update(
                "INSERT INTO submission_attachments (id, submission_id, kind, status, object_key, content_type, size_bytes, created_at, updated_at) " +
                    "VALUES (?, ?, 'IMAGE', ?, ?, 'image/jpeg', 100, ?, ?)",
                it, submission, status, "k/$it.jpg", base, base
            )
        }

        fun review(lesson: String, user: String) {
            jdbc.update(
                "INSERT INTO lesson_reviews (id, lesson_id, user_id, written_by, content, created_at, updated_at) VALUES (?, ?, ?, ?, 'Good', ?, ?)",
                id("lrv"), lesson, user, teacher, base, base
            )
        }

        fun hide(table: String, id: String) = jdbc.update("UPDATE $table SET deleted_at = 1 WHERE id = ?", id)

        fun lessons() = service.getLessons(course, teacher).block()!!

        fun page(lesson: String, list: String, limit: Int = 100, cursor: String? = null) =
            service.pageStudents(lesson, teacher, list, limit.toString(), cursor).block()!!

        fun students(lesson: String, list: String): List<ReviewStudentRow> = page(lesson, list).items

        fun student(lesson: String, user: String): StudentReviewResponse = service.getStudent(lesson, user, teacher).block()!!

        /** The lesson's questions by id, in order. */
        fun questions(lesson: String): Map<String, ReviewQuestionItem> =
            service.getQuestions(lesson, teacher).block()!!.exercises.flatMap { it.questions }.associateBy { it.question.id }

        fun answers(question: String, limit: Int = 100, cursor: String? = null, by: String = teacher) =
            service.pageAnswers(question, by, limit.toString(), cursor).block()!!

        /** Right, marked and comments of the person's own work, by exercise, as the lesson's list sends them. */
        fun marks(lesson: String, user: String, expand: String = "myMarks"): Map<String, List<Int?>> =
            exerciseService.listLessonExercises(lesson, user, ExpandTokens.parse(expand)).collectList().block()!!
                .associate { it.id to listOf(it.myRightCount, it.myMarkedCount, it.myCommentCount) }
    }

    /** answers, toMark, comments. */
    private fun counts(item: ReviewQuestionItem) = listOf(item.answers, item.toMark, item.comments)

    private fun tally(item: ReviewQuestionItem) = item.tally?.map { it.text to it.count }

    /** toMark, right, wrong, comments, exercises handed in. */
    private fun counts(row: ReviewStudentRow) =
        listOf(row.toMark, row.right, row.wrong, row.comments, row.exercisesHandedIn)

    /** Every page from the first on. A cursor that never ends fails, and does not hang. */
    private fun <T> allPages(read: (String?) -> CursorPage<T>): List<CursorPage<T>> {
        val pages = mutableListOf(read(null))
        while (true) {
            val next = pages.last().nextCursor ?: return pages
            assertTrue(pages.size < 30, "30 pages read, and still a next one")
            pages += read(next)
        }
    }

    private fun statements(block: () -> Unit): List<String> {
        RecordingStatementInspector.statements.clear()
        RecordingStatementInspector.recording = true
        try {
            block()
            return RecordingStatementInspector.statements.toList()
        } finally {
            RecordingStatementInspector.recording = false
        }
    }

    /**
     * One lesson with a text exercise of two questions and a deleted one, an open answer, and a hidden
     * exercise; one student for each case, named after it.
     */
    private inner class Cases {
        val f = Fixture()
        val lesson = f.lesson()
        val text = f.exercise(lesson, order = 0)
        val q1 = f.question(text, 0)
        val q2 = f.question(text, 1)
        val deleted = f.question(text, 2)
        val open = f.exercise(lesson, "OPEN_ANSWER", 1)
        val openQuestion = f.question(open)
        val hidden = f.exercise(lesson, order = 2)
        val hiddenQuestion = f.question(hidden)
        val ids = mutableMapOf<String, String>()

        private fun case(name: String, exercise: String, status: String = "SUBMITTED", fill: (String) -> Unit) {
            val user = f.member(name)
            ids[name] = user
            fill(f.handIn(exercise, user, status))
        }

        init {
            case("marked", text) { f.answer(it, q1, "a", "RIGHT"); f.answer(it, q2, "b", "WRONG", comment = "See page 3") }
            case("unmarked", text) { f.answer(it, q1, "a"); f.answer(it, q2, "b", "RIGHT", comment = " \u00A0\n") }
            case("one empty", text) { f.answer(it, q1, "a", "RIGHT"); f.answer(it, q2, "\u00A0\t", comment = "Why empty?") }
            case("all empty", text) { f.answer(it, q1, ""); f.answer(it, q2, null) }
            case("no rows", text) { }
            case("draft", text, "DRAFT") { f.answer(it, q1, "a") }
            case("sent back", text, "NEEDS_REVISION") { f.answer(it, q1, "a") }
            case("approved", text, "APPROVED") { f.answer(it, q1, "a") }
            case("before marks", text) { f.answer(it, q1, "a", answeredAt = 0) }
            case("deleted question", text) { f.answer(it, deleted, "a", comment = "Lost") }
            case("photo on text", text) { f.answer(it, q1, ""); f.photo(it) }
            case("photos only", open) { f.answer(it, openQuestion, null); f.photo(it); f.photo(it) }
            case("photo not stored", open) { f.answer(it, openQuestion, null); f.photo(it, "PENDING"); f.photo(it, "DELETING") }
            case("open, nothing", open) { f.answer(it, openQuestion, " ") }
            case("hidden exercise", hidden) { f.answer(it, hiddenQuestion, "a") }
            // Not students: their work is neither listed nor counted.
            listOf("INACTIVE", "PENDING", "REJECTED").forEach { status ->
                ids[status] = f.member(status, status = status).also { f.answer(f.handIn(text, it), q1, "a") }
            }
            f.answer(f.handIn(text, f.teacher), q1, "a")
            f.answer(f.handIn(text, f.creator), q1, "a")
            ids["stranger"] = f.user("stranger").also { f.answer(f.handIn(text, it), q1, "a") }
            ids["nothing"] = f.member("nothing")
            f.hide("questions", deleted)
            f.hide("exercises", hidden)
        }

        val toReview = mapOf(
            "approved" to listOf(1, 0, 0, 0, 1),
            "photos only" to listOf(1, 0, 0, 0, 1),
            "unmarked" to listOf(1, 1, 0, 0, 1),
        )
        val reviewed = mapOf(
            "all empty" to listOf(0, 0, 0, 0, 1),
            "before marks" to listOf(0, 0, 0, 0, 1),
            "deleted question" to listOf(0, 0, 0, 0, 1),
            "marked" to listOf(0, 1, 1, 1, 1),
            "no rows" to listOf(0, 0, 0, 0, 1),
            "one empty" to listOf(0, 1, 0, 1, 1),
            "open, nothing" to listOf(0, 0, 0, 0, 1),
            "photo not stored" to listOf(0, 0, 0, 0, 1),
            "photo on text" to listOf(0, 0, 0, 0, 1),
        )
        val neither = listOf("draft", "sent back", "hidden exercise", "nothing")
    }

    @Test
    fun `each student is in the list, and counted, by the words of the plan`() {
        val c = Cases()

        val toReview = c.f.students(c.lesson, "toReview")
        val reviewed = c.f.students(c.lesson, "reviewed")

        assertEquals(c.toReview, toReview.associate { it.user.name to counts(it) })
        assertEquals(c.reviewed, reviewed.associate { it.user.name to counts(it) })
        assertTrue((toReview + reviewed).all { it.exerciseCount == 2 })
        val first = toReview.first { it.user.name == "unmarked" }.user
        assertEquals(c.ids["unmarked"], first.id)
        assertEquals("${first.id}@school.test", first.email)
        assertNull(first.avatarUrl)
    }

    @Test
    fun `a lesson counts the same students as its two lists, and who has not handed in`() {
        val c = Cases()

        val lessons = c.f.lessons()

        val handedIn = c.toReview.size + c.reviewed.size
        assertEquals(
            listOf(ReviewLessonItem(c.lesson, "L", "M", handedIn, c.toReview.size, c.neither.size)), lessons.lessons
        )
        assertEquals(c.toReview.size, lessons.toReview)
    }

    @Test
    fun `a student's own page shows as many answers to mark as their row says`() {
        val c = Cases()
        (c.toReview + c.reviewed).forEach { (name, counts) ->
            val read = c.f.student(c.lesson, c.ids.getValue(name))
            assertEquals(c.toReview.size, read.toReview)
            val answers = read.exercises.mapNotNull { it.submission }.flatMap { s -> s.answers!!.map { it to s } }
            val open = answers.count { (a, s) ->
                a.mark == null && a.answeredAt > 0 &&
                    (!a.answer.isNullOrBlank() || s.exerciseId == c.open && s.attachments!!.isNotEmpty())
            }
            assertEquals(counts[0], open, name)
            assertEquals(counts[1], answers.count { it.first.mark == AnswerMark.RIGHT }, name)
            assertEquals(counts[2], answers.count { it.first.mark == AnswerMark.WRONG }, name)
        }
    }

    @Test
    fun `only a student with handed-in work in the lesson has a page, and everyone else is a 404`() {
        val c = Cases()
        fun refused(user: String, sentence: String) = assertEquals(
            sentence, assertThrows(ResourceNotFoundException::class.java) { c.f.student(c.lesson, user) }.message
        )
        c.neither.forEach { refused(c.ids.getValue(it), "This student has handed in nothing in this lesson.") }
        (listOf("INACTIVE", "PENDING", "REJECTED", "stranger").map { c.ids.getValue(it) } + c.f.teacher + c.f.creator + "usr_x")
            .forEach { refused(it, "This person is not a student of this course.") }
    }

    @Test
    fun `lessons come in the course's order, without hidden ones or those with no hand-in, and add up`() {
        val f = Fixture()
        val second = f.module("Second", 2)
        val first = f.module("First", 1)
        val gone = f.module("Gone", 0)
        val d = f.lesson(second, "d", 0)
        val b = f.lesson(first, "b", 5)
        val a = f.lesson(first, "a", 3)
        val hiddenLesson = f.lesson(first, "hidden", 0)
        val inHiddenModule = f.lesson(gone, "in hidden", 0)
        val draftOnly = f.lesson(first, "draft", 1)
        f.lesson(first, "no exercise", 2)
        val an = f.member("An")
        val binh = f.member("Binh")
        listOf(d, b, a, hiddenLesson, inHiddenModule, draftOnly).forEach { lesson ->
            val exercise = f.exercise(lesson)
            val question = f.question(exercise)
            f.answer(f.handIn(exercise, an, if (lesson == draftOnly) "DRAFT" else "SUBMITTED"), question, "x")
            if (lesson == b) f.answer(f.handIn(exercise, binh), question, "x", "RIGHT")
        }
        f.hide("lessons", hiddenLesson)
        f.hide("modules", gone)

        val read = f.lessons()

        assertEquals(
            listOf(
                ReviewLessonItem(a, "a", "First", 1, 1, 1),
                ReviewLessonItem(b, "b", "First", 2, 1, 0),
                ReviewLessonItem(d, "d", "Second", 1, 1, 1),
            ),
            read.lessons
        )
        assertEquals(3, read.toReview)
        listOf(hiddenLesson, inHiddenModule).forEach { lesson ->
            assertThrows(ResourceNotFoundException::class.java) { f.page(lesson, "toReview") }
            assertThrows(ResourceNotFoundException::class.java) { f.student(lesson, an) }
        }
    }

    @Test
    fun `nothing of another course is counted, listed or opened`() {
        val f = Fixture()
        val lesson = f.lesson()
        val exercise = f.exercise(lesson)
        val question = f.question(exercise)
        val other = Fixture()
        val otherLesson = other.lesson()
        val otherExercise = other.exercise(otherLesson)
        val otherQuestion = other.question(otherExercise)
        val both = f.member("Both").also { other.enrol(it) }
        val onlyOther = other.member("Only other")
        listOf(both, onlyOther).forEach { other.answer(other.handIn(otherExercise, it), otherQuestion, "secret") }

        assertEquals(0, f.lessons().lessons.size)
        assertEquals(0, f.students(lesson, "toReview").size + f.students(lesson, "reviewed").size)
        assertThrows(ResourceNotFoundException::class.java) { f.student(lesson, both) }
        assertThrows(ResourceNotFoundException::class.java) { f.student(lesson, onlyOther) }

        f.answer(f.handIn(exercise, both), question, "mine")
        val answers = f.student(lesson, both).exercises.flatMap { it.submission!!.answers!! }
        assertEquals(listOf("mine"), answers.map { it.answer })
        assertEquals(listOf(1), f.lessons().lessons.map { it.toReview })
    }

    @Test
    fun `nothing of another lesson of the same course is counted, listed or opened`() {
        val f = Fixture()
        val module = f.module()
        val here = f.lesson(module, "here", 0)
        val there = f.lesson(module, "there", 1)
        val exercise = f.exercise(here, "OPEN_ANSWER")
        val q1 = f.question(exercise, 0)
        val q2 = f.question(exercise, 1)
        val others = listOf(f.exercise(there, "OPEN_ANSWER", 0), f.exercise(there, "OPEN_ANSWER", 1))
        val otherQuestions = others.map { f.question(it) }
        val ids = listOf("An", "Binh", "Chi", "Cuc", "Dung", "Giang").associateWith { f.member(it) }
        fun id(name: String) = ids.getValue(name)
        // Binh and Cuc wait only there: by name they stand on either side of Chi, nearer than An and Dung.
        listOf("An", "Dung").forEach { f.answer(f.handIn(exercise, id(it)), q1, "here") }
        f.handIn(exercise, id("Chi")).let {
            f.answer(it, q1, "here")
            f.answer(it, q2, "here too", "RIGHT", comment = "Good")
        }
        f.answer(f.handIn(exercise, id("Giang")), q1, "here", "WRONG")
        listOf("Binh", "Cuc", "Giang").forEach { f.answer(f.handIn(others[0], id(it)), otherQuestions[0], "there") }
        f.answer(f.handIn(others[0], id("An")), otherQuestions[0], "there", "RIGHT")
        val marked = f.handIn(others[0], id("Chi")).also { f.answer(it, otherQuestions[0], "there", "WRONG", comment = "Why?") }
        f.answer(f.handIn(others[1], id("Chi")), otherQuestions[1], "there")
        f.photo(marked)
        f.review(there, id("Chi"))

        fun rows(lesson: String, list: String) = f.students(lesson, list).map { it.user.name to counts(it) + it.exerciseCount }
        assertEquals(
            listOf(
                "An" to listOf(1, 0, 0, 0, 1, 1),
                "Chi" to listOf(1, 1, 0, 1, 1, 1),
                "Dung" to listOf(1, 0, 0, 0, 1, 1),
            ),
            rows(here, "toReview")
        )
        assertEquals(listOf("Giang" to listOf(0, 0, 1, 0, 1, 1)), rows(here, "reviewed"))
        assertEquals(
            listOf(
                "Binh" to listOf(1, 0, 0, 0, 1, 2),
                "Chi" to listOf(1, 0, 1, 1, 2, 2),
                "Cuc" to listOf(1, 0, 0, 0, 1, 2),
                "Giang" to listOf(1, 0, 0, 0, 1, 2),
            ),
            rows(there, "toReview")
        )
        assertEquals(listOf("An" to listOf(0, 1, 0, 0, 1, 2)), rows(there, "reviewed"))
        assertEquals(
            listOf(ReviewLessonItem(here, "here", "M", 4, 3, 2), ReviewLessonItem(there, "there", "M", 5, 4, 1)),
            f.lessons().lessons
        )

        val chi = f.student(here, id("Chi"))
        assertEquals(listOf(3, id("An"), id("Dung")), listOf(chi.toReview, chi.previousUserId, chi.nextUserId))
        assertNull(chi.review)
        assertEquals(listOf(exercise), chi.exercises.map { it.id })
        assertEquals(listOf("here", "here too"), chi.exercises[0].submission!!.answers!!.map { it.answer })
        assertEquals(emptyList<Any>(), chi.exercises[0].submission!!.attachments)
        val chiThere = f.student(there, id("Chi"))
        assertEquals(listOf(4, id("Binh"), id("Cuc")), listOf(chiThere.toReview, chiThere.previousUserId, chiThere.nextUserId))
        assertEquals("Good", chiThere.review!!.content)
        assertEquals(listOf(1, 0), chiThere.exercises.map { it.submission!!.attachments!!.size })
        assertThrows(ResourceNotFoundException::class.java) { f.student(here, id("Binh")) }
    }

    /** Seven students in each list, two of them "Lan" and names that sort differently byte by byte. */
    private inner class Class {
        val f = Fixture()
        val lesson = f.lesson()
        val exercise = f.exercise(lesson)
        val question = f.question(exercise)
        private val names = listOf("Lan", "an", "Ánh", "Zed", "Lan", "binh", "Đức")
        private fun join(mark: String?) = names.map { name ->
            f.member(name).also { f.answer(f.handIn(exercise, it), question, "x", mark) }
        }
        val toReview = join(null)
        val reviewed = join("RIGHT")
    }

    @Test
    fun `pages follow each other with no student twice and none missing, two of one name included`() {
        val c = Class()
        listOf("toReview" to c.toReview, "reviewed" to c.reviewed).forEach { (list, members) ->
            val whole = c.f.students(c.lesson, list).map { it.user.id }
            assertEquals(members.toSet(), whole.toSet())
            (1..4).forEach { size ->
                val pages = allPages { c.f.page(c.lesson, list, size, it) }
                assertEquals(whole, pages.flatMap { page -> page.items.map { it.user.id } }, "$list by $size")
                assertEquals((7 + size - 1) / size, pages.size)
                assertTrue(pages.dropLast(1).all { it.items.size == size })
            }
        }
        val lans = c.f.students(c.lesson, "toReview").filter { it.user.name == "Lan" }.map { it.user.id }
        assertEquals(listOf(c.toReview[0], c.toReview[4]), lans)
    }

    @Test
    fun `a bad cursor or list is a 400`() {
        val c = Class()
        assertThrows(BadRequestException::class.java) { c.f.page(c.lesson, "toReview", cursor = "nonsense") }
        assertThrows(BadRequestException::class.java) { c.f.page(c.lesson, "all") }
    }

    @Test
    fun `the arrows walk the students to review in the list's order, and stop at both ends`() {
        val c = Class()
        val queue = c.f.students(c.lesson, "toReview").map { it.user.id }
        queue.forEachIndexed { i, id ->
            val read = c.f.student(c.lesson, id)
            assertEquals(queue.getOrNull(i - 1), read.previousUserId)
            assertEquals(queue.getOrNull(i + 1), read.nextUserId)
            assertEquals(7, read.toReview)
        }
        // Someone reviewed stands at their own place between those who wait. Their twin of the same name
        // was made earlier, so the smaller id comes just before.
        c.reviewed.forEachIndexed { i, id ->
            val twin = c.toReview[if (i == 0) 4 else i]
            val read = c.f.student(c.lesson, id)
            assertEquals(twin, read.previousUserId)
            assertEquals(queue.getOrNull(queue.indexOf(twin) + 1), read.nextUserId)
        }
    }

    @Test
    fun `with nobody left to review there are no neighbours`() {
        val c = Class()
        jdbc.update("UPDATE student_answers SET mark = 'WRONG' WHERE question_id = ?", c.question)
        val read = c.f.student(c.lesson, c.toReview[2])
        assertEquals(listOf(0, null, null), listOf(read.toReview, read.previousUserId, read.nextUserId))
        assertEquals(0, c.f.students(c.lesson, "toReview").size)
        assertEquals(14, c.f.students(c.lesson, "reviewed").size)
    }

    @Test
    fun `a student's page holds the whole lesson, the right option, the photos and the review, and no draft`() {
        val f = Fixture()
        val lesson = f.lesson()
        val student = f.member("An")
        val classmate = f.member("Binh")
        val open = f.exercise(lesson, "OPEN_ANSWER", 1)
        val choice = f.exercise(lesson, "MULTIPLE_CHOICE", 0)
        val draft = f.exercise(lesson, order = 2)
        val untouched = f.exercise(lesson, order = 3)
        val hidden = f.exercise(lesson, order = 4)
        val q2 = f.question(choice, 1)
        val q1 = f.question(choice, 0, """{"options":[{"text":"Hanoi","isCorrect":true},{"text":"Hue","isCorrect":false}]}""")
        val gone = f.question(choice, 2)
        val openQuestion = f.question(open)
        val draftQuestion = f.question(draft)
        val chosen = f.handIn(choice, student)
        val a2 = f.answer(chosen, q2, "", comment = "Look again")
        val a1 = f.answer(chosen, q1, "Hanoi", "RIGHT")
        f.answer(chosen, gone, "lost")
        val drawn = f.handIn(open, student, "APPROVED")
        f.answer(drawn, openQuestion, null)
        val photo = f.photo(drawn)
        f.photo(drawn, "PENDING")
        f.answer(f.handIn(draft, student, "DRAFT"), draftQuestion, "not yet")
        f.answer(f.handIn(hidden, student), f.question(hidden), "hidden")
        val theirs = f.handIn(open, classmate)
        f.answer(theirs, openQuestion, "theirs")
        f.photo(theirs)
        f.review(lesson, student)
        f.review(lesson, classmate)
        f.hide("questions", gone)
        f.hide("exercises", hidden)

        val read = f.student(lesson, student)

        assertEquals("An", read.user.name)
        assertEquals(listOf(choice, open, draft, untouched), read.exercises.map { it.id })
        assertEquals(listOf(listOf(q1, q2), listOf(openQuestion), listOf(draftQuestion), emptyList()), read.exercises.map { e -> e.questions.map { it.id } })
        assertTrue(read.exercises[0].questions[0].meta.toString().contains("isCorrect=true"))
        val submissions = read.exercises.map { it.submission }
        assertEquals(listOf(chosen, drawn, null, null), submissions.map { it?.id })
        assertEquals(listOf(a1, a2), submissions[0]!!.answers!!.map { it.id })
        assertEquals("Look again", submissions[0]!!.answers!![1].teacherComment)
        assertEquals(emptyList<Any>(), submissions[0]!!.attachments)
        assertEquals(listOf(photo), submissions[1]!!.attachments!!.map { it.id })
        assertEquals("https://view.test/k/$photo.jpg", submissions[1]!!.attachments!![0].url)
        assertEquals(student, read.review!!.userId)
        assertEquals(f.teacher, read.review!!.writtenBy.id)
        assertNull(f.student(lesson, classmate).exercises[0].submission)
    }

    @Test
    fun `a mark that lands while a student's page is read shows in neither the answers nor the count`() {
        val f = Fixture()
        val lesson = f.lesson()
        val open = f.exercise(lesson, "OPEN_ANSWER")
        val student = f.member("An")
        val submission = f.handIn(open, student)
        val answer = f.answer(submission, f.question(open), "x")
        f.photo(submission)
        var marked = 0
        // Links are signed after the answers are read and before the students are counted. On another
        // thread, so it commits on a connection of its own.
        `when`(storage.presignView(anyString(), any(Duration::class.java) ?: Duration.ZERO)).thenAnswer {
            marked += CompletableFuture.supplyAsync {
                jdbc.update("UPDATE student_answers SET mark = 'RIGHT', mark_source = 'TEACHER' WHERE id = ?", answer)
            }.get(20, TimeUnit.SECONDS)
            "https://view.test/x"
        }
        fun read() = f.student(lesson, student).let { it.toReview to it.exercises[0].submission!!.answers!![0].mark }

        assertEquals(1 to null, read())
        assertEquals(1, marked)
        assertEquals(0 to AnswerMark.RIGHT, read())
    }

    @Test
    fun `no read costs more statements as the course grows`() {
        fun course(size: Int): Triple<Fixture, String, String> {
            val f = Fixture()
            val lessons = (0 until size).map { f.lesson() }
            val work = lessons.flatMap { lesson ->
                (0 until size).map { val e = f.exercise(lesson, "OPEN_ANSWER", it); e to (0 until size).map { q -> f.question(e, q) } }
            }
            val students = (0 until size).map { f.member("S$it") }
            students.forEach { student ->
                work.forEach { (exercise, questions) ->
                    val submission = f.handIn(exercise, student)
                    questions.forEach { f.answer(submission, it, "x") }
                    f.photo(submission)
                }
                lessons.forEach { f.review(it, student) }
            }
            return Triple(f, lessons[0], students[0])
        }

        fun cost(size: Int): List<List<String>> {
            val (f, lesson, student) = course(size)
            return listOf(
                statements { assertEquals(size, f.lessons().lessons.size) },
                statements { assertEquals(size, f.page(lesson, "toReview", size).items.size) },
                statements { assertEquals(0, f.page(lesson, "reviewed", size).items.size) },
                statements { assertEquals(size, f.student(lesson, student).exercises.size) },
            )
        }

        val small = cost(1)
        val large = cost(5)
        println("reviewing read statements (lessons, to review, reviewed, student): ${small.map { it.size }}, five times the size ${large.map { it.size }}")
        assertEquals(small.map { it.size }, large.map { it.size })
        // All that is not the check of who asks: one statement for the lessons, one for a page.
        assertEquals(listOf(1, 1, 1), large.take(3).map { read -> read.count { it.contains("submissions") } })
        assertEquals(1, large.last().count { it.contains("object_key") })
    }

    @Test
    fun `each question counts its answers by the words of the plan, and lists as many as it counts`() {
        val c = Cases()
        // Hidden from students' question lists, which no teacher's read follows.
        jdbc.update("UPDATE questions SET visibility = 'HIDDEN' WHERE id = ?", c.q2)

        val read = c.f.questions(c.lesson)

        assertEquals(
            mapOf(c.q1 to listOf(5, 2, 0), c.q2 to listOf(2, 0, 2), c.openQuestion to listOf(1, 1, 0)),
            read.mapValues { counts(it.value) }
        )
        assertEquals(listOf(c.q1, c.q2, c.openQuestion), read.keys.toList())
        assertTrue(read.values.all { it.tally == null })
        val students = c.f.students(c.lesson, "toReview") + c.f.students(c.lesson, "reviewed")
        assertEquals(students.sumOf { it.toMark }, read.values.sumOf { it.toMark })
        assertEquals(students.sumOf { it.comments }, read.values.sumOf { it.comments })

        fun names(question: String) = c.f.answers(question).items.map { it.user.name }
        assertEquals(listOf("approved", "before marks", "marked", "one empty", "unmarked"), names(c.q1))
        assertEquals(listOf("marked", "unmarked"), names(c.q2))
        assertEquals(listOf("photos only"), names(c.openQuestion))
        listOf(c.deleted, c.hiddenQuestion).forEach { question ->
            assertThrows(ResourceNotFoundException::class.java) { c.f.answers(question) }
        }
        assertEquals(emptyMap<String, Any>(), c.f.questions(c.f.lesson(title = "empty")))

        // The services never look at a hidden row, so only the statements themselves can show they leave it out.
        assertEquals(setOf(c.q1, c.q2, c.openQuestion), reviewReadRepo.countByQuestion(c.lesson).map { it.questionId }.toSet())
        assertEquals(listOf(c.q1 to 5), reviewReadRepo.countChoices(c.lesson, setOf("a")).map { it.questionId to it.count })
        listOf(c.deleted, c.hiddenQuestion).forEach { assertEquals(emptyList<Any>(), reviewReadRepo.findAnswerPage(it, null, 10)) }
    }

    @Test
    fun `an answer's row holds the student, the answer as it is stored and the hand-in's photos`() {
        val f = Fixture()
        val open = f.exercise(f.lesson(), "OPEN_ANSWER")
        val question = f.question(open)
        val an = f.member("An")
        val binh = f.member("Binh")
        val hers = f.handIn(open, an)
        val answer = f.answer(hers, question, " x\n", "WRONG", comment = "Why?", answeredAt = 7)
        jdbc.update("UPDATE student_answers SET created_at = 5, updated_at = 9 WHERE id = ?", answer)
        val photos = listOf(f.photo(hers), f.photo(hers))
        f.photo(hers, "PENDING")
        val his = f.handIn(open, binh, "APPROVED")
        f.answer(his, question, null)
        val photo = f.photo(his)

        val (first, second) = f.answers(question).items

        assertEquals(listOf(an, "An", "$an@school.test", null), first.user.let { listOf(it.id, it.name, it.email, it.avatarUrl) })
        assertEquals(hers, first.submissionId)
        val sent = first.answer
        assertEquals(listOf(answer, question, "Q", " x\n", "Why?"), listOf(sent.id, sent.questionId, sent.questionContent, sent.answer, sent.teacherComment))
        assertEquals(listOf(AnswerMark.WRONG, MarkSource.TEACHER), listOf(sent.mark, sent.markSource))
        assertEquals(listOf(5L, 9L, 7L), listOf(sent.createdAt, sent.updatedAt, sent.answeredAt))
        assertEquals(photos, first.attachments.map { it.id })
        assertEquals(binh, second.user.id)
        assertEquals(listOf(null, null, null, null), second.answer.let { listOf(it.answer, it.teacherComment, it.mark, it.markSource) })
        assertEquals(listOf("https://view.test/k/$photo.jpg"), second.attachments.map { it.url })
    }

    @Test
    fun `the tally counts trimmed text as the key does, in the options' order, over handed-in work only`() {
        val f = Fixture()
        val lesson = f.lesson()
        val options = """{"options":[{"text":" Hue\u00a0"},{"text":"Hanoi","isCorrect":true},{"text":" "},{"text":"Da Nang"},{"text":"Hanoi "}]}"""
        val choice = f.exercise(lesson, "MULTIPLE_CHOICE")
        val question = f.question(choice, 0, options)
        val bare = f.question(choice, 1)
        val text = f.exercise(lesson, "TEXT_ANSWER", 1)
        val written = f.question(text, 0, options)
        listOf("Hanoi", "\u00A0Hanoi\n", "Hanoi", " Hue", "hanoi", "Elsewhere", " ", null).forEachIndexed { i, chosen ->
            val student = f.member("S$i")
            // The first was handed in before marks existed, the third is marked against the key: both count.
            f.handIn(choice, student).let {
                f.answer(it, question, chosen, if (i == 2) "WRONG" else null, answeredAt = if (i == 0) 0 else 1)
                f.answer(it, bare, "Hanoi")
            }
            f.answer(f.handIn(text, student), written, "Hanoi")
        }
        listOf("DRAFT", "NEEDS_REVISION").forEach { f.answer(f.handIn(choice, f.member(it), it), question, "Hanoi") }
        listOf(f.teacher, f.member("Removed", status = "INACTIVE")).forEach { f.answer(f.handIn(choice, it), question, "Hanoi") }

        val read = f.questions(lesson)

        assertEquals(listOf("Hue" to 1, "Hanoi" to 3, "Da Nang" to 0), tally(read.getValue(question)))
        // "Hanoi " is the same choice as "Hanoi": one line, each answer counted once.
        assertEquals(listOf(6, 4, 0), counts(read.getValue(question)))
        assertEquals(emptyList<Any>(), tally(read.getValue(bare)))
        assertNull(read.getValue(written).tally)
        assertEquals(8, read.getValue(written).answers)
        assertTrue(read.getValue(question).question.meta.toString().contains("isCorrect=true"))
    }

    @Test
    fun `nothing of another question, exercise, lesson or student is counted or listed`() {
        val f = Fixture()
        val module = f.module()
        val options = """{"options":[{"text":"a"},{"text":"b"}]}"""
        val lessons = (0..1).map { f.lesson(module, "L$it", it) }
        // [lesson][exercise][question], every option text the same everywhere.
        val exercises = lessons.map { lesson -> (0..1).map { f.exercise(lesson, "MULTIPLE_CHOICE", it) } }
        val questions = exercises.mapIndexed { l, pair ->
            pair.mapIndexed { e, exercise -> (0..1).map { f.question(exercise, it, options, content = "Text $l$e$it") } }
        }
        val an = f.member("An")
        val binh = f.member("Binh")
        val work = exercises.map { pair -> pair.map { e -> listOf(an, binh).associateWith { f.handIn(e, it) } } }
        fun put(l: Int, e: Int, q: Int, who: String, text: String, mark: String? = null, comment: String? = null) =
            f.answer(work[l][e].getValue(who), questions[l][e][q], text, mark, comment)
        put(0, 0, 0, an, "a", "RIGHT", "one")
        put(0, 0, 0, binh, "a")
        put(0, 0, 1, an, "b")
        put(0, 1, 0, an, "a", "WRONG")
        put(0, 1, 0, binh, "b", "RIGHT", "two")
        put(0, 1, 1, binh, "b", "WRONG", "three")
        put(1, 0, 0, an, "b", "RIGHT", "four")
        put(1, 0, 1, an, "b", "RIGHT")
        put(1, 1, 0, binh, "a", "RIGHT")
        // No save writes this row: an answer to one exercise's question under another's hand-in.
        f.answer(work[1][1].getValue(an), questions[0][0][0], "a")

        fun seen(l: Int) = f.questions(lessons[l]).mapValues { counts(it.value) to it.value.tally!!.map { line -> line.count } }
        assertEquals(
            mapOf(
                questions[0][0][0] to (listOf(2, 1, 1) to listOf(2, 0)),
                questions[0][0][1] to (listOf(1, 1, 0) to listOf(0, 1)),
                questions[0][1][0] to (listOf(2, 0, 1) to listOf(1, 1)),
                questions[0][1][1] to (listOf(1, 0, 1) to listOf(0, 1)),
            ),
            seen(0)
        )
        assertEquals(
            mapOf(
                questions[1][0][0] to (listOf(1, 0, 1) to listOf(0, 1)),
                questions[1][0][1] to (listOf(1, 0, 0) to listOf(0, 1)),
                questions[1][1][0] to (listOf(1, 0, 0) to listOf(1, 0)),
                questions[1][1][1] to (listOf(0, 0, 0) to listOf(0, 0)),
            ),
            seen(1)
        )
        // The services look counts up by question or exercise, so rows of another lesson would go unseen there.
        val here = questions[0].flatten().toSet()
        assertEquals(here, reviewReadRepo.countByQuestion(lessons[0]).map { it.questionId }.toSet())
        assertEquals(here, reviewReadRepo.countChoices(lessons[0], setOf("a", "b")).map { it.questionId }.toSet())
        assertEquals(exercises[0].toSet(), questionRepo.countMarks(lessons[0], an).map { it.exerciseId }.toSet())

        fun listed(l: Int, e: Int, q: Int) = f.answers(questions[l][e][q]).items.map { it.user.name to it.answer.answer }
        assertEquals(listOf("An" to "a", "Binh" to "a"), listed(0, 0, 0))
        assertEquals(listOf("An" to "b"), listed(0, 0, 1))
        assertEquals(listOf("An" to "a", "Binh" to "b"), listed(0, 1, 0))
        assertEquals(listOf("An" to "b"), listed(1, 0, 0))
        assertEquals(emptyList<Any>(), listed(1, 1, 1))

        // Each read sends the question's own text.
        val texts = (0..1).flatMap { e -> (0..1).map { q -> questions[0][e][q] to "Text 0$e$q" } }.toMap()
        assertEquals(texts, f.questions(lessons[0]).mapValues { it.value.question.content })
        texts.forEach { (question, text) ->
            assertEquals(setOf(text), f.answers(question).items.map { it.answer.questionContent }.toSet())
        }
        val anHere = f.student(lessons[0], an).exercises
        assertEquals(texts, anHere.flatMap { it.questions }.associate { it.id to it.content })
        val sent = anHere.flatMap { it.submission!!.answers!! }
        assertEquals(3, sent.size)
        sent.forEach { assertEquals(texts[it.questionId], it.questionContent) }

        assertEquals(mapOf(exercises[0][0] to listOf(1, 1, 1), exercises[0][1] to listOf(0, 1, 0)), f.marks(lessons[0], an))
        assertEquals(mapOf(exercises[0][0] to listOf(0, 0, 0), exercises[0][1] to listOf(1, 2, 2)), f.marks(lessons[0], binh))
        assertEquals(mapOf(exercises[1][0] to listOf(2, 2, 1), exercises[1][1] to listOf(0, 0, 0)), f.marks(lessons[1], an))
        assertEquals(mapOf(exercises[1][0] to listOf(0, 0, 0), exercises[1][1] to listOf(1, 1, 0)), f.marks(lessons[1], binh))
    }

    @Test
    fun `a place in another course makes nobody a student here, and counts no student twice`() {
        val f = Fixture()
        val other = Fixture()
        val lesson = f.lesson()
        val exercise = f.exercise(lesson, "MULTIPLE_CHOICE")
        val question = f.question(exercise, 0, """{"options":[{"text":"a"}]}""")
        val student = f.member("In both")
        val removed = f.member("Removed here", status = "INACTIVE")
        listOf(student, removed, f.teacher).forEach { other.enrol(it) }
        listOf(student, removed).forEach { f.answer(f.handIn(exercise, it), question, "a", "RIGHT", "Good") }
        f.answer(f.handIn(exercise, f.teacher), question, "a")

        assertEquals(listOf(student), f.answers(question).items.map { it.user.id })
        val read = f.questions(lesson).getValue(question)
        assertEquals(listOf(1, 0, 1), counts(read))
        assertEquals(listOf("a" to 1), tally(read))
        assertEquals(listOf(1, 1, 1), f.marks(lesson, student).getValue(exercise))
        assertEquals(listOf<Int?>(null, null, null), f.marks(lesson, f.teacher).getValue(exercise))

        assertEquals(listOf(ReviewLessonItem(lesson, "L", "M", 1, 0, 0)), f.lessons().lessons)
        assertEquals(emptyList<Any>(), f.students(lesson, "toReview"))
        assertEquals(listOf(student to listOf(0, 1, 0, 1, 1)), f.students(lesson, "reviewed").map { it.user.id to counts(it) })
        val page = f.student(lesson, student)
        assertEquals(listOf(0, null, null), listOf(page.toReview, page.previousUserId, page.nextUserId))
        assertEquals(1, page.exercises.single().submission!!.answers!!.size)
        listOf(removed, f.teacher).forEach { assertThrows(ResourceNotFoundException::class.java) { f.student(lesson, it) } }
    }

    @Test
    fun `a question under anything hidden is not found, whoever asks`() {
        listOf("questions", "exercises", "lessons", "modules", "courses").forEach { table ->
            val f = Fixture()
            val module = f.module()
            val lesson = f.lesson(module)
            val exercise = f.exercise(lesson)
            val question = f.question(exercise)
            val student = f.member("An")
            f.answer(f.handIn(exercise, student), question, "x")
            assertEquals(1, f.answers(question).items.size)

            f.hide(table, mapOf("questions" to question, "exercises" to exercise, "lessons" to lesson, "modules" to module, "courses" to f.course).getValue(table))

            listOf(f.teacher, f.creator, student).forEach { caller ->
                assertThrows(ResourceNotFoundException::class.java, { f.answers(question, by = caller) }, table)
            }
        }
    }

    @Test
    fun `pages of answers follow each other with no student twice and none missing, four of one name included`() {
        val c = Class()
        val whole = c.f.answers(c.question).items.map { it.user.id }
        assertEquals((c.toReview + c.reviewed).toSet(), whole.toSet())
        (1..5).forEach { size ->
            val pages = allPages { c.f.answers(c.question, size, it) }
            assertEquals(whole, pages.flatMap { page -> page.items.map { it.user.id } }, "by $size")
            assertEquals((14 + size - 1) / size, pages.size)
        }
        assertThrows(BadRequestException::class.java) { c.f.answers(c.question, cursor = "nonsense") }
    }

    @Test
    fun `a student's own counts are of what they handed in, and null where they handed in nothing`() {
        val f = Fixture()
        val lesson = f.lesson()
        val an = f.member("An")
        val nothing = listOf<Int?>(null, null, null)
        /** An exercise with two marked and commented answers, one blank comment and one marked answer to a deleted question. */
        fun exercise(order: Int, status: String, user: String = an): String = f.exercise(lesson, order = order).also { e ->
            val work = f.handIn(e, user, status)
            f.answer(work, f.question(e, 0), "a", "RIGHT", "Good")
            f.answer(work, f.question(e, 1), "b", "WRONG", "See page 3")
            f.answer(work, f.question(e, 2), "c", comment = " \u00A0\n")
            val gone = f.question(e, 3)
            f.answer(work, gone, "d", "RIGHT", "Lost")
            f.hide("questions", gone)
        }
        val submitted = exercise(0, "SUBMITTED")
        val approved = exercise(1, "APPROVED")
        val draft = exercise(2, "DRAFT")
        val sentBack = exercise(3, "NEEDS_REVISION")
        val untouched = f.exercise(lesson, order = 4)
        val empty = f.exercise(lesson, order = 5).also { f.handIn(it, an) }
        val hidden = exercise(6, "SUBMITTED")
        f.hide("exercises", hidden)

        assertEquals(
            mapOf(
                submitted to listOf(1, 2, 2), approved to listOf(1, 2, 2), draft to nothing, sentBack to nothing,
                untouched to nothing, empty to listOf(0, 0, 0)
            ),
            f.marks(lesson, an)
        )
        assertEquals(setOf(submitted, approved, empty), questionRepo.countMarks(lesson, an).map { it.exerciseId }.toSet())
        assertTrue(f.marks(lesson, an, "questions,mySubmission").values.all { it == nothing })

        // A teacher is no student: their own hand-in counts nowhere.
        listOf(f.teacher, f.creator).forEachIndexed { i, user ->
            val own = exercise(7 + i, "SUBMITTED", user)
            assertEquals(nothing, f.marks(lesson, user).getValue(own))
        }
        assertTrue(f.marks(lesson, f.member("Classmate")).values.all { it == nothing })
        listOf(f.member("Removed", status = "INACTIVE"), f.member("Pending", status = "PENDING"), f.user("Stranger")).forEach {
            assertThrows(UnauthorizedException::class.java) { f.marks(lesson, it) }
        }
    }

    @Test
    fun `the questions, a question's answers and a student's own counts add the same number of statements at any size`() {
        fun cost(size: Int): List<List<String>> {
            val f = Fixture()
            val lesson = f.lesson()
            val students = (0 until size).map { f.member("S$it") }
            val questions = listOf("MULTIPLE_CHOICE", "OPEN_ANSWER").flatMapIndexed { t, type ->
                (0 until size).flatMap { i ->
                    val exercise = f.exercise(lesson, type, t * size + i)
                    val own = (0 until size).map { f.question(exercise, it, """{"options":[{"text":"x"}]}""") }
                    students.forEach { student ->
                        val submission = f.handIn(exercise, student)
                        own.forEach { f.answer(submission, it, "x", "RIGHT") }
                        if (type == "OPEN_ANSWER") f.photo(submission)
                    }
                    own
                }
            }
            return listOf(
                statements { assertEquals(2 * size * size, f.questions(lesson).size) },
                statements { assertEquals(size, f.answers(questions.last(), size).items.sumOf { it.attachments.size }) },
                statements { assertEquals(2 * size, f.marks(lesson, students[0], "").size) },
                statements { assertTrue(f.marks(lesson, students[0]).values.all { it == listOf(size, size, 0) }) },
            )
        }

        val small = cost(1)
        val large = cost(5)
        println("reviewing read statements (questions, answers, list, list with myMarks): ${small.map { it.size }}, five times the size ${large.map { it.size }}")
        assertEquals(small.take(2).map { it.size }, large.take(2).map { it.size })
        // The counts and the tally; one page, and its photos once.
        assertEquals(listOf(2, 1), large.take(2).map { read -> read.count { it.contains("submissions") } })
        assertEquals(1, large[1].count { it.contains("object_key") })
        // The list itself loads one exercise more for each hand-in; the student's own counts add one statement.
        listOf(small, large).forEach { (_, _, list, withMarks) -> assertEquals(list.size + 1, withMarks.size) }
    }

    private fun paths(course: String, lesson: String, student: String, question: String) = listOf(
        "/v1/courses/$course/review/lessons",
        "/v1/lessons/$lesson/review/students?list=toReview",
        "/v1/lessons/$lesson/review/students/$student",
        "/v1/lessons/$lesson/review/questions",
        "/v1/questions/$question/review/answers",
    )

    private fun statusFor(path: String, user: String): Int {
        val token = jwtProvider.generateAccessToken(User(id = user, email = "$user@school.test", username = user, name = "N")).token
        val started = mvc.perform(get(path).header("access_token", token)).andReturn()
        return mvc.perform(asyncDispatch(started)).andReturn().response.status
    }

    @Test
    fun `with a real token only a teacher of this course reads, and a student is refused their own work too`() {
        val f = Fixture()
        val lesson = f.lesson()
        val exercise = f.exercise(lesson)
        val student = f.member("Student")
        val question = f.question(exercise)
        f.answer(f.handIn(exercise, student), question, "x")
        val teachesElsewhere = Fixture().teacher
        val refused = mapOf(
            "the student" to student,
            "a classmate" to f.member("Classmate"),
            "a removed member" to f.member("Removed", status = "INACTIVE"),
            "a removed teacher" to f.member("Removed teacher", "TEACHER", "INACTIVE"),
            "a pending member" to f.member("Pending", status = "PENDING"),
            "a pending teacher" to f.member("Pending teacher", "TEACHER", "PENDING"),
            "a refused member" to f.member("Refused", status = "REJECTED"),
            "a stranger" to f.user("Stranger"),
            "another course's teacher" to teachesElsewhere,
        )

        paths(f.course, lesson, student, question).forEach { path ->
            refused.forEach { (who, user) -> assertEquals(403, statusFor(path, user), "$who on $path") }
            listOf(f.teacher, f.creator).forEach { assertEquals(200, statusFor(path, it), path) }
        }
        paths("crs_x", "les_x", student, "qst_x").forEach { assertEquals(404, statusFor(it, f.teacher), it) }
        assertEquals(400, statusFor("/v1/lessons/$lesson/review/students", f.teacher))
        assertEquals(403, statusFor("/v1/lessons/$lesson/review/students", student))
    }

    @Test
    fun `a student's own counts follow their token, whatever the caller header says`() {
        val f = Fixture()
        val lesson = f.lesson()
        val exercise = f.exercise(lesson)
        val question = f.question(exercise)
        val an = f.member("An").also { f.answer(f.handIn(exercise, it), question, "x") }
        val binh = f.member("Binh").also { f.answer(f.handIn(exercise, it), question, "x", "RIGHT", "Good") }
        fun read(user: String, header: String): String {
            val token = jwtProvider.generateAccessToken(User(id = user, email = "$user@school.test", username = user, name = "N")).token
            val request = get("/v1/lessons/$lesson/exercises?expand=myMarks&userId=$header")
                .header("access_token", token).header(PZRequestHeader.USER_ID, header)
            return mvc.perform(asyncDispatch(mvc.perform(request).andReturn())).andReturn().response.contentAsString
        }
        assertTrue(read(an, binh).contains(""""myRightCount":0,"myMarkedCount":0,"myCommentCount":0"""), read(an, binh))
        assertTrue(read(binh, an).contains(""""myRightCount":1,"myMarkedCount":1,"myCommentCount":1"""), read(binh, an))
    }

    private fun answerRows(submission: String) = jdbc.queryForList(
        "SELECT id, answer, teacher_comment, mark, mark_source, answered_at, updated_at FROM student_answers WHERE submission_id = ? ORDER BY id",
        submission
    )

    private fun allRows(c: Cases) = c.ids.values.flatMap { user ->
        jdbc.queryForList("SELECT id FROM submissions WHERE user_id = ?", String::class.java, user).flatMap(::answerRows)
    }.associateBy { it["id"] as String }

    @Test
    fun `marking all as reviewed moves every waiting student, sets no mark, and leaves every other row`() {
        val c = Cases()
        val elsewhere = c.f.lesson(title = "Other")
        val otherExercise = c.f.exercise(elsewhere)
        c.f.answer(c.f.handIn(otherExercise, c.ids.getValue("unmarked")), c.f.question(otherExercise), "a")
        val before = allRows(c)
        val comments = c.reviewed.values.sumOf { it[3] }

        assertEquals(c.toReview.size, reviewAllService.markAllReviewed(c.lesson, c.f.teacher).block()!!.students)

        assertEquals(emptyList<ReviewStudentRow>(), c.f.students(c.lesson, "toReview"))
        val reviewed = c.f.students(c.lesson, "reviewed")
        assertEquals(
            c.reviewed + c.toReview.mapValues { (_, row) -> listOf(0) + row.drop(1) },
            reviewed.associate { it.user.name to counts(it) }
        )
        assertEquals(comments, reviewed.sumOf { it.comments })
        assertEquals(mapOf(c.lesson to 0, elsewhere to 1), c.f.lessons().lessons.associate { it.lessonId to it.toReview })
        assertEquals(0, c.f.questions(c.lesson).values.sumOf { it.toMark })

        val after = allRows(c)
        val changed = after.filter { (id, row) -> row != before[id] }
        assertEquals(c.toReview.size, changed.size)
        changed.forEach { (id, row) ->
            val old = before.getValue(id)
            assertEquals(-(old["answered_at"] as Long), row["answered_at"])
            assertTrue(row["updated_at"] as Long > old["updated_at"] as Long)
            assertEquals(old - "answered_at" - "updated_at", row - "answered_at" - "updated_at")
        }

        // Nothing is left to move, so a second press writes nothing.
        assertEquals(0, reviewAllService.markAllReviewed(c.lesson, c.f.teacher).block()!!.students)
        assertEquals(after, allRows(c))
    }

    @Test
    fun `after marking all, an answer can still be marked, and one its student changes waits again`() {
        val f = Fixture()
        val lesson = f.lesson()
        val exercise = f.exercise(lesson)
        val question = f.question(exercise)
        val an = f.member("An").also { f.answer(f.handIn(exercise, it), question, "x") }
        val binh = f.member("Binh").also { f.answer(f.handIn(exercise, it), question, "x") }
        fun waiting() = f.students(lesson, "toReview").map { it.user.name }
        fun save(user: String, text: String) = submissionService.createOrUpdateSubmission(
            exercise, user, CreateSubmissionRequest(listOf(AnswerRequest(question, text)))
        ).block()!!
        val seen = f.answers(question).items.associate { it.user.name to it.answer }
        assertEquals(2, reviewAllService.markAllReviewed(lesson, f.teacher).block()!!.students)

        // The same text again is no change.
        save(an, "x")
        assertEquals(emptyList<String>(), waiting())

        save(binh, "y")
        assertEquals(listOf("Binh"), waiting())
        val changed = f.answers(question).items.single { it.user.id == binh }.answer
        assertTrue(changed.answeredAt > seen.getValue("Binh").answeredAt)

        val now = f.answers(question).items.single { it.user.id == an }.answer
        val marked = submissionService.markAnswer(now.id, f.teacher, MarkRequest("WRONG", now.answeredAt)).block()!!
        assertEquals(AnswerMark.WRONG, marked.mark)
        submissionService.markAnswer(now.id, f.teacher, MarkRequest(null, now.answeredAt)).block()
        assertEquals(listOf("Binh"), waiting())
    }

    @Test
    fun `with a real token only a teacher marks all as reviewed`() {
        val f = Fixture()
        val lesson = f.lesson()
        val exercise = f.exercise(lesson)
        val student = f.member("Student")
        f.answer(f.handIn(exercise, student), f.question(exercise), "x")
        val path = "/v1/lessons/$lesson/review/mark-all-reviewed"
        fun press(user: String): Int {
            val token = jwtProvider.generateAccessToken(User(id = user, email = "$user@school.test", username = user, name = "N")).token
            val started = mvc.perform(post(path).header("access_token", token).header(PZRequestHeader.USER_ID, f.teacher)).andReturn()
            return mvc.perform(asyncDispatch(started)).andReturn().response.status
        }

        listOf(student, f.user("Stranger"), Fixture().teacher).forEach { assertEquals(403, press(it)) }
        mvc.perform(post(path).header(PZRequestHeader.USER_ID, f.teacher)).andExpect(status().isUnauthorized)
        assertEquals(1, f.students(lesson, "toReview").size)

        assertEquals(200, press(f.teacher))
        assertEquals(0, f.students(lesson, "toReview").size)
    }

    @Test
    fun `with no token every read is a 401, a forged caller header included`() {
        val f = Fixture()
        paths(f.course, f.lesson(), f.teacher, "qst_x").forEach {
            mvc.perform(get(it).header(PZRequestHeader.USER_ID, f.teacher)).andExpect(status().isUnauthorized)
        }
    }
}
