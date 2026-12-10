package com.example.lib4gz.fisher.service

import com.example.lib4gz.auth.service.anyValue
import com.example.lib4gz.auth.service.passThroughTransactionTemplate
import com.example.lib4gz.common.config.common.PZRequestHeader
import com.example.lib4gz.common.config.error.GlobalExceptionHandler
import com.example.lib4gz.common.exception.BadRequestException
import com.example.lib4gz.common.exception.ResourceNotFoundException
import com.example.lib4gz.common.exception.UnauthorizedException
import com.example.lib4gz.courses.repo.CourseRepo
import com.example.lib4gz.courses.service.EnrollmentService
import com.example.lib4gz.fisher.controller.FisherQuizController
import com.example.lib4gz.fisher.model.entity.FisherQuestion
import com.example.lib4gz.fisher.model.entity.FisherQuestionKind
import com.example.lib4gz.fisher.model.entity.FisherQuiz
import com.example.lib4gz.fisher.model.mapper.FisherMapper
import com.example.lib4gz.fisher.model.payload.FisherCopyRequest
import com.example.lib4gz.fisher.model.payload.FisherQuestionDraft
import com.example.lib4gz.fisher.model.payload.FisherQuestionOrderRequest
import com.example.lib4gz.fisher.model.payload.FisherQuizTitleRequest
import com.example.lib4gz.common.paging.Cursor
import com.example.lib4gz.fisher.repo.FisherQuestionRepo
import com.example.lib4gz.fisher.repo.FisherQuizKey
import com.example.lib4gz.fisher.repo.FisherQuizRepo
import com.example.lib4gz.race.model.entity.RaceQuestion
import com.example.lib4gz.race.repo.RaceQuestionRepo
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.mockito.AdditionalAnswers.returnsFirstArg
import org.mockito.ArgumentCaptor
import org.mockito.ArgumentMatchers.anyString
import org.mockito.Mockito.clearInvocations
import org.mockito.Mockito.inOrder
import org.mockito.Mockito.mock
import org.mockito.Mockito.never
import org.mockito.Mockito.verify
import org.mockito.Mockito.verifyNoInteractions
import org.mockito.Mockito.`when`
import org.springframework.http.HttpStatus
import org.springframework.http.MediaType
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.asyncDispatch
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.status
import org.springframework.test.web.servlet.setup.MockMvcBuilders
import org.springframework.web.server.ResponseStatusException
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset

private const val NOW = 1_700_000_000_000L

class FisherQuizServiceTest {

    private val fisherQuizRepo = mock(FisherQuizRepo::class.java)
    private val fisherQuestionRepo = mock(FisherQuestionRepo::class.java)
    private val fisherGameEnding = mock(FisherGameEnding::class.java)
    private val raceQuestionRepo = mock(RaceQuestionRepo::class.java)
    private val courseRepo = mock(CourseRepo::class.java)
    private val enrollmentService = mock(EnrollmentService::class.java)

    private val service = FisherQuizServiceImpl(
        fisherQuizRepo = fisherQuizRepo,
        fisherQuestionRepo = fisherQuestionRepo,
        fisherGameEnding = fisherGameEnding,
        raceQuestionRepo = raceQuestionRepo,
        courseRepo = courseRepo,
        enrollmentService = enrollmentService,
        fisherMapper = FisherMapper(),
        transactionTemplate = passThroughTransactionTemplate(),
        clock = Clock.fixed(Instant.ofEpochMilli(NOW), ZoneOffset.UTC)
    )

    private val course = "crs_1"
    private val teacher = "usr_teacher"
    private val student = "usr_student"
    private lateinit var quiz: FisherQuiz

    @BeforeEach
    fun setUp() {
        quiz = FisherQuiz(id = "fqz_1", courseId = course, authorId = teacher, title = "Quiz", updatedAt = 1)
        `when`(courseRepo.existsById(course)).thenReturn(true)
        `when`(enrollmentService.isTeacherInCourse(course, teacher)).thenReturn(true)
        // A student is enrolled but teaches nothing.
        `when`(enrollmentService.isEnrolledInCourse(course, student)).thenReturn(true)
        `when`(fisherQuizRepo.lockByIdAndCourseId("fqz_1", course)).thenReturn(quiz)
        `when`(fisherQuizRepo.findByIdAndCourseId("fqz_1", course)).thenReturn(quiz)
        `when`(fisherQuizRepo.save(anyValue<FisherQuiz>())).then(returnsFirstArg<FisherQuiz>())
        `when`(fisherQuizRepo.saveAndFlush(anyValue<FisherQuiz>())).then(returnsFirstArg<FisherQuiz>())
        `when`(fisherQuestionRepo.save(anyValue<FisherQuestion>())).then(returnsFirstArg<FisherQuestion>())
        @Suppress("UNCHECKED_CAST")
        `when`(fisherQuestionRepo.saveAll(anyValue<List<FisherQuestion>>()))
            .thenAnswer { (it.arguments[0] as Iterable<FisherQuestion>).toList() }
    }

    // ---- helpers ----

    private fun choice(
        text: String? = "Which is blue?",
        options: List<String?>? = listOf("sky", "grass", "sun", "blood"),
        correctIndex: Int? = 0,
        accepted: List<String?>? = null,
        seconds: Int? = null
    ) = FisherQuestionDraft("choice", text, options, correctIndex, accepted, seconds)

    private fun fill(
        text: String? = "The sky is ___",
        accepted: List<String?>? = listOf("blue"),
        options: List<String?>? = null,
        correctIndex: Int? = null,
        seconds: Int? = null
    ) = FisherQuestionDraft("fill", text, options, correctIndex, accepted, seconds)

    private fun stored(id: String, orderIndex: Int, kind: FisherQuestionKind = FisherQuestionKind.CHOICE) = FisherQuestion(
        id = id, quizId = "fqz_1", courseId = course, kind = kind, content = "Q $id",
        options = if (kind == FisherQuestionKind.CHOICE) listOf("a", "b", "c", "d") else emptyList(),
        correctIndex = if (kind == FisherQuestionKind.CHOICE) 1 else null,
        accepted = if (kind == FisherQuestionKind.FILL) listOf("x") else emptyList(),
        seconds = 20, orderIndex = orderIndex
    )

    private fun questions(vararg list: FisherQuestion) {
        `when`(fisherQuestionRepo.findByQuizIdOrderByOrderIndexAsc("fqz_1")).thenReturn(list.toList())
        `when`(fisherQuestionRepo.countByQuizId("fqz_1")).thenReturn(list.size.toLong())
        list.forEach { `when`(fisherQuestionRepo.findByIdAndQuizId(it.id, "fqz_1")).thenReturn(it) }
    }

    private fun bank(id: String, vararg options: String, correctIndex: Int = 0): RaceQuestion {
        val question = RaceQuestion(
            id = id, courseId = course, moduleId = "mod_a", content = "Bank $id",
            options = options.map { mapOf("text" to it) }, correctIndex = correctIndex, orderIndex = 0
        )
        `when`(raceQuestionRepo.findByIdAndCourseId(id, course)).thenReturn(question)
        return question
    }

    private fun add(draft: FisherQuestionDraft?) = service.addQuestion(course, "fqz_1", teacher, draft).block()!!

    private fun refusedAdd(draft: FisherQuestionDraft?): String =
        assertThrows(BadRequestException::class.java) { add(draft) }.message!!

    private fun copy(vararg ids: String?) =
        service.copyFromBank(course, "fqz_1", teacher, FisherCopyRequest(ids.toList())).collectList().block()!!

    private fun assertNothingWritten() {
        verify(fisherQuestionRepo, never()).save(anyValue<FisherQuestion>())
        verify(fisherQuestionRepo, never()).saveAll(anyValue<List<FisherQuestion>>())
        verify(fisherQuizRepo, never()).save(anyValue<FisherQuiz>())
    }

    /** Every call of the service, as [user]. */
    private fun everyCall(user: String): List<Pair<String, () -> Any?>> = listOf(
        "list" to { service.pageQuizzes(course, user, null, null).block() },
        "read" to { service.getQuiz(course, "fqz_1", user).block() },
        "create" to { service.createQuiz(course, user, FisherQuizTitleRequest("T")).block() },
        "rename" to { service.renameQuiz(course, "fqz_1", user, FisherQuizTitleRequest("T")).block() },
        "delete quiz" to { service.deleteQuiz(course, "fqz_1", user).block() },
        "add" to { service.addQuestion(course, "fqz_1", user, choice()).block() },
        "change" to { service.changeQuestion(course, "fqz_1", "fqn_1", user, choice()).block() },
        "delete question" to { service.deleteQuestion(course, "fqz_1", "fqn_1", user).block() },
        "reorder" to { service.reorderQuestions(course, "fqz_1", user, FisherQuestionOrderRequest(listOf("fqn_1"))).block() },
        "copy" to { service.copyFromBank(course, "fqz_1", user, FisherCopyRequest(listOf("rqn_1"))).collectList().block() }
    )

    // ---- who may ----

    @Test
    fun `a student's write is refused before anything is read or written`() {
        for ((name, call) in everyCall(student).filter { it.first != "list" && it.first != "read" }) {
            assertThrows(UnauthorizedException::class.java, { call() }, name)
        }
        verifyNoInteractions(fisherQuizRepo, fisherQuestionRepo, fisherGameEnding, raceQuestionRepo)
    }

    @Test
    fun `a student's read of a quiz and its keys is refused, and so is the list`() {
        questions(stored("fqn_1", 0))
        assertThrows(UnauthorizedException::class.java) { service.getQuiz(course, "fqz_1", student).block() }
        assertThrows(UnauthorizedException::class.java) { service.pageQuizzes(course, student, null, null).block() }
        verifyNoInteractions(fisherQuizRepo, fisherQuestionRepo)
    }

    @Test
    fun `someone outside the course is refused on every call`() {
        for ((name, call) in everyCall("usr_stranger")) {
            assertThrows(UnauthorizedException::class.java, { call() }, name)
        }
        verifyNoInteractions(fisherQuizRepo, fisherQuestionRepo, fisherGameEnding, raceQuestionRepo)
    }

    @Test
    fun `an unknown course is a 404 on every call`() {
        `when`(courseRepo.existsById("crs_gone")).thenReturn(false)
        val calls = listOf<() -> Any?>(
            { service.pageQuizzes("crs_gone", teacher, null, null).block() },
            { service.getQuiz("crs_gone", "fqz_1", teacher).block() },
            { service.addQuestion("crs_gone", "fqz_1", teacher, choice()).block() }
        )
        for (call in calls) assertThrows(ResourceNotFoundException::class.java) { call() }
    }

    @Test
    fun `another course's quiz is a 404 on a read and on every write, found by id and course together`() {
        // The quiz exists, but under crs_2: a lookup by id and crs_1 finds nothing.
        `when`(fisherQuizRepo.lockByIdAndCourseId("fqz_2", course)).thenReturn(null)
        `when`(fisherQuizRepo.findByIdAndCourseId("fqz_2", course)).thenReturn(null)
        val calls = listOf<() -> Any?>(
            { service.getQuiz(course, "fqz_2", teacher).block() },
            { service.renameQuiz(course, "fqz_2", teacher, FisherQuizTitleRequest("T")).block() },
            { service.deleteQuiz(course, "fqz_2", teacher).block() },
            { service.addQuestion(course, "fqz_2", teacher, choice()).block() },
            { service.changeQuestion(course, "fqz_2", "fqn_1", teacher, choice()).block() },
            { service.deleteQuestion(course, "fqz_2", "fqn_1", teacher).block() },
            { service.reorderQuestions(course, "fqz_2", teacher, FisherQuestionOrderRequest(emptyList())).block() },
            { service.copyFromBank(course, "fqz_2", teacher, FisherCopyRequest(listOf("rqn_1"))).collectList().block() }
        )
        for (call in calls) assertThrows(ResourceNotFoundException::class.java) { call() }
        verify(fisherQuizRepo, never()).findById(anyString())
        assertNothingWritten()
    }

    @Test
    fun `a question of another quiz, or a missing one, is a 404`() {
        questions(stored("fqn_1", 0))
        `when`(fisherQuestionRepo.findByIdAndQuizId("fqn_other", "fqz_1")).thenReturn(null)
        assertThrows(ResourceNotFoundException::class.java) {
            service.changeQuestion(course, "fqz_1", "fqn_other", teacher, choice()).block()
        }
        assertThrows(ResourceNotFoundException::class.java) {
            service.deleteQuestion(course, "fqz_1", "fqn_other", teacher).block()
        }
        verify(fisherQuestionRepo, never()).findById(anyString())
        assertNothingWritten()
    }

    @Test
    fun `a teacher reads the quiz with every key, in order`() {
        questions(stored("fqn_1", 0), stored("fqn_2", 1, FisherQuestionKind.FILL))
        val read = service.getQuiz(course, "fqz_1", teacher).block()!!
        assertEquals(listOf("fqn_1", "fqn_2"), read.questions.map { it.id })
        assertEquals("choice", read.questions[0].kind)
        assertEquals(listOf("a", "b", "c", "d"), read.questions[0].options)
        assertEquals(1, read.questions[0].correctIndex)
        assertEquals("fill", read.questions[1].kind)
        assertEquals(listOf("x"), read.questions[1].accepted)
        assertNull(read.questions[1].correctIndex)
    }

    // ---- the list, a page at a time ----

    private fun quizAt(id: String, at: Long) = FisherQuiz(id = id, courseId = course, authorId = teacher, title = "Q $id", updatedAt = at)

    @Test
    fun `a page of quizzes refuses a student and a stranger before any input is read or any row`() {
        for (cursor in listOf(null, "!!not-a-cursor")) {
            assertThrows(UnauthorizedException::class.java) { service.pageQuizzes(course, student, "6", cursor).block() }
            assertThrows(UnauthorizedException::class.java) { service.pageQuizzes(course, "usr_stranger", "6", cursor).block() }
        }
        verifyNoInteractions(fisherQuizRepo, fisherQuestionRepo)
    }

    @Test
    fun `a page of quizzes of an unknown course is a 404`() {
        `when`(courseRepo.existsById("crs_gone")).thenReturn(false)
        assertThrows(ResourceNotFoundException::class.java) { service.pageQuizzes("crs_gone", teacher, "6", null).block() }
        verifyNoInteractions(fisherQuizRepo, fisherQuestionRepo)
    }

    @Test
    fun `a page of quizzes reads limit plus one, the limit clamped to 1 to 100 and 20 when it is no number`() {
        for ((raw, size) in listOf("6" to 6, "500" to 100, "0" to 1, "-4" to 1, "" to 20, "abc" to 20, null to 20)) {
            `when`(fisherQuizRepo.findPage(course, null, size + 1)).thenReturn(emptyList())
            service.pageQuizzes(course, teacher, raw, null).block()
            verify(fisherQuizRepo, org.mockito.Mockito.atLeastOnce()).findPage(course, null, size + 1)
        }
    }

    @Test
    fun `a page has nextCursor only when the extra row came back, and it names the last kept quiz`() {
        val rows = listOf(quizAt("fqz_c", 300), quizAt("fqz_b", 200), quizAt("fqz_a", 100))
        `when`(fisherQuizRepo.findPage(course, null, 3)).thenReturn(rows)
        `when`(fisherQuestionRepo.countForQuizzes(listOf("fqz_c", "fqz_b"))).thenReturn(listOf(arrayOf<Any>("fqz_b", 4L)))

        val page = service.pageQuizzes(course, teacher, "2", null).block()!!

        assertEquals(listOf("fqz_c" to 0, "fqz_b" to 4), page.items.map { it.id to it.questionCount })
        assertEquals(listOf("200", "fqz_b"), Cursor.decode(page.nextCursor, 2))

        `when`(fisherQuizRepo.findPage(course, null, 4)).thenReturn(rows)
        `when`(fisherQuestionRepo.countForQuizzes(listOf("fqz_c", "fqz_b", "fqz_a"))).thenReturn(emptyList())
        val last = service.pageQuizzes(course, teacher, "3", null).block()!!
        assertEquals(3, last.items.size)
        assertNull(last.nextCursor)
    }

    @Test
    fun `the cursor reaches the query as the last quiz's update time and id`() {
        `when`(fisherQuizRepo.findPage(course, FisherQuizKey(200, "fqz_b"), 3)).thenReturn(emptyList())
        val page = service.pageQuizzes(course, teacher, "2", Cursor.encode(200L, "fqz_b")).block()!!
        assertTrue(page.items.isEmpty())
        verify(fisherQuizRepo).findPage(course, FisherQuizKey(200, "fqz_b"), 3)
    }

    @Test
    fun `question counts are asked for the page's quizzes only, never for the whole course, none for an empty page`() {
        val rows = listOf(quizAt("fqz_c", 300), quizAt("fqz_b", 200), quizAt("fqz_a", 100))
        `when`(fisherQuizRepo.findPage(course, null, 3)).thenReturn(rows)
        `when`(fisherQuestionRepo.countForQuizzes(listOf("fqz_c", "fqz_b"))).thenReturn(emptyList())
        service.pageQuizzes(course, teacher, "2", null).block()
        verify(fisherQuestionRepo).countForQuizzes(listOf("fqz_c", "fqz_b"))

        `when`(fisherQuizRepo.findPage(course, null, 21)).thenReturn(emptyList())
        service.pageQuizzes(course, teacher, null, null).block()
        verify(fisherQuestionRepo, org.mockito.Mockito.times(1)).countForQuizzes(anyValue<Collection<String>>())
    }

    @Test
    fun `a malformed cursor is a 400 and nothing is read`() {
        for (bad in listOf("!!", "abc", Cursor.encode("only-one"), Cursor.encode("not-a-number", "fqz_b"))) {
            assertThrows(BadRequestException::class.java, { service.pageQuizzes(course, teacher, "6", bad).block() }, bad)
        }
        verifyNoInteractions(fisherQuizRepo, fisherQuestionRepo)
    }

    // ---- titles ----

    @Test
    fun `a title is trimmed and stored, and the author is the caller`() {
        val created = service.createQuiz(course, teacher, FisherQuizTitleRequest("  Ocean  ")).block()!!
        assertEquals("Ocean", created.title)
        val captor = ArgumentCaptor.forClass(FisherQuiz::class.java)
        verify(fisherQuizRepo).save(captor.capture())
        assertEquals(teacher, captor.value.authorId)
        assertEquals(course, captor.value.courseId)
    }

    @Test
    fun `a blank or missing title is refused on create and on rename`() {
        for (title in listOf(null, "", "   ")) {
            assertThrows(BadRequestException::class.java) { service.createQuiz(course, teacher, FisherQuizTitleRequest(title)).block() }
            assertThrows(BadRequestException::class.java) { service.renameQuiz(course, "fqz_1", teacher, FisherQuizTitleRequest(title)).block() }
        }
        assertNothingWritten()
    }

    @Test
    fun `a title of 100 characters after trimming passes and 101 is refused`() {
        questions()
        assertEquals("a".repeat(100), service.renameQuiz(course, "fqz_1", teacher, FisherQuizTitleRequest(" ${"a".repeat(100)} ")).block()!!.title)
        val message = assertThrows(BadRequestException::class.java) {
            service.createQuiz(course, teacher, FisherQuizTitleRequest("a".repeat(101))).block()
        }.message!!
        assertTrue(message.contains("100"), message)
    }

    // ---- a choice question ----

    @Test
    fun `a choice question of one option or of five is refused with a sentence for a person, and nothing is written`() {
        questions()
        assertEquals("This question needs between 2 and 4 options; it has 1.", refusedAdd(choice(options = listOf("a"))))
        assertEquals(
            "This question needs between 2 and 4 options; it has 5.",
            refusedAdd(choice(options = listOf("a", "b", "c", "d", "e")))
        )
        assertEquals("This question needs between 2 and 4 options; it has 0.", refusedAdd(choice(options = null)))
        assertNothingWritten()
    }

    @Test
    fun `a choice question of two, three or four options is stored with them all`() {
        questions()
        assertEquals(listOf("true", "false"), add(choice(options = listOf("true", "false"), correctIndex = 1)).options)
        assertEquals(listOf("a", "b", "c"), add(choice(options = listOf("a", "b", "c"), correctIndex = 2)).options)
        assertEquals(listOf("a", "b", "c", "d"), add(choice(options = listOf("a", "b", "c", "d"), correctIndex = 3)).options)
    }

    @Test
    fun `a choice question with a blank or null option is refused`() {
        questions()
        refusedAdd(choice(options = listOf("a", " ", "c", "d")))
        refusedAdd(choice(options = listOf("a", null, "c", "d")))
        assertNothingWritten()
    }

    @Test
    fun `options must differ after trimming, with case kept`() {
        questions()
        assertTrue(refusedAdd(choice(options = listOf("a", " a ", "c", "d"))).contains("same option twice"))
        val added = add(choice(options = listOf("a", "A", "c", "d")))
        assertEquals(listOf("a", "A", "c", "d"), added.options)
    }

    @Test
    fun `an option of 200 characters passes and 201 is refused`() {
        questions()
        add(choice(options = listOf("x".repeat(200), "b", "c", "d")))
        refusedAdd(choice(options = listOf("x".repeat(201), "b", "c", "d")))
    }

    @Test
    fun `a choice question needs a correct index inside its options`() {
        questions()
        for (index in listOf(null, -1, 4)) refusedAdd(choice(correctIndex = index))
        assertEquals(3, add(choice(correctIndex = 3)).correctIndex)
        val two = listOf("yes", "no")
        assertEquals("This question needs one of its options marked as right.", refusedAdd(choice(options = two, correctIndex = 2)))
        assertEquals(1, add(choice(options = two, correctIndex = 1)).correctIndex)
    }

    @Test
    fun `a choice question stores its options trimmed and its accepted answers empty`() {
        questions()
        val added = add(choice(text = "  Which?  ", options = listOf(" sky ", "grass", "sun", "blood"), accepted = listOf("ignored")))
        assertEquals("Which?", added.text)
        assertEquals(listOf("sky", "grass", "sun", "blood"), added.options)
        assertEquals(emptyList<String>(), added.accepted)
    }

    // ---- a fill question ----

    @Test
    fun `a fill question needs 1 to 10 accepted answers`() {
        questions()
        assertTrue(refusedAdd(fill(accepted = emptyList())).contains("it has 0"))
        assertTrue(refusedAdd(fill(accepted = null)).contains("it has 0"))
        assertTrue(refusedAdd(fill(accepted = (1..11).map { "a$it" })).contains("it has 11"))
        assertEquals(10, add(fill(accepted = (1..10).map { "a$it" })).accepted.size)
    }

    @Test
    fun `a fill question with a blank or null accepted answer is refused`() {
        questions()
        refusedAdd(fill(accepted = listOf("blue", "  ")))
        refusedAdd(fill(accepted = listOf("blue", null)))
        assertNothingWritten()
    }

    @Test
    fun `an accepted answer of 200 characters passes and 201 is refused`() {
        questions()
        add(fill(accepted = listOf("y".repeat(200))))
        refusedAdd(fill(accepted = listOf("y".repeat(201))))
    }

    @Test
    fun `a fill question stores its accepted answers trimmed, no options and no correct index`() {
        questions()
        val added = add(fill(accepted = listOf("  blue ", "xanh"), options = listOf("a", "b", "c", "d"), correctIndex = 2))
        assertEquals("fill", added.kind)
        assertEquals(listOf("blue", "xanh"), added.accepted)
        assertEquals(emptyList<String>(), added.options)
        assertNull(added.correctIndex)
    }

    // ---- what both kinds share ----

    @Test
    fun `question text is required and at most 1,000 characters`() {
        questions()
        refusedAdd(choice(text = null))
        refusedAdd(fill(text = "   "))
        add(choice(text = "t".repeat(1000)))
        assertTrue(refusedAdd(choice(text = "t".repeat(1001))).contains("1,000"))
    }

    @Test
    fun `a kind other than choice or fill is refused, and so is an empty draft`() {
        questions()
        for (kind in listOf(null, "", "CHOICE", "hook")) {
            refusedAdd(FisherQuestionDraft(kind, "Q", listOf("a", "b", "c", "d"), 0, null, null))
        }
        assertTrue(refusedAdd(null).contains("empty"))
        assertNothingWritten()
    }

    @Test
    fun `seconds are 20 when missing, 5 to 120, and refused outside`() {
        questions()
        assertEquals(20, add(choice(seconds = null)).seconds)
        assertEquals(5, add(choice(seconds = 5)).seconds)
        assertEquals(120, add(fill(seconds = 120)).seconds)
        refusedAdd(choice(seconds = 4))
        refusedAdd(fill(seconds = 121))
        refusedAdd(choice(seconds = 0))
    }

    // ---- fifty at most ----

    @Test
    fun `an add is placed last, and a quiz of 50 questions takes no more`() {
        questions(*Array(49) { stored("fqn_$it", it) })
        assertEquals(49, add(choice()).orderIndex)

        questions(*Array(50) { stored("fqn_$it", it) })
        assertTrue(refusedAdd(choice()).contains("at most 50"))
    }

    @Test
    fun `a copy that would pass 50 questions copies none`() {
        questions(*Array(48) { stored("fqn_$it", it) })
        bank("rqn_1", "a", "b", "c", "d"); bank("rqn_2", "a", "b", "c", "d"); bank("rqn_3", "a", "b", "c", "d")
        val message = assertThrows(BadRequestException::class.java) { copy("rqn_1", "rqn_2", "rqn_3") }.message!!
        assertTrue(message.contains("2 more fit"), message)
        assertNothingWritten()
    }

    // ---- change, delete and order ----

    @Test
    fun `a change may switch the kind, keeps the id and place, and empties the other kind's fields`() {
        val question = stored("fqn_1", 3)
        questions(stored("fqn_0", 0), stored("fqn_x", 1), stored("fqn_y", 2), question)
        val changed = service.changeQuestion(course, "fqz_1", "fqn_1", teacher, fill(accepted = listOf("blue"), options = listOf("a", "b", "c", "d"), correctIndex = 1)).block()!!
        assertEquals("fqn_1", changed.id)
        assertEquals(3, changed.orderIndex)
        assertEquals("fill", changed.kind)
        assertEquals(emptyList<String>(), question.options)
        assertNull(question.correctIndex)
        assertEquals(listOf("blue"), question.accepted)

        val back = service.changeQuestion(course, "fqz_1", "fqn_1", teacher, choice(accepted = listOf("x"))).block()!!
        assertEquals("choice", back.kind)
        assertEquals(emptyList<String>(), question.accepted)
    }

    @Test
    fun `a question delete hides it and closes the gap in the order`() {
        val doomed = stored("fqn_1", 1)
        val after = listOf(stored("fqn_2", 2), stored("fqn_3", 3))
        questions(stored("fqn_0", 0), doomed, *after.toTypedArray())
        service.deleteQuestion(course, "fqz_1", "fqn_1", teacher).block()
        verify(fisherQuestionRepo).delete(doomed)
        assertEquals(listOf(1, 2), after.map { it.orderIndex })
        verify(fisherQuestionRepo).saveAll(after)
    }

    @Test
    fun `an order must name every question of the quiz once`() {
        questions(stored("fqn_a", 0), stored("fqn_b", 1), stored("fqn_c", 2))
        val wrong = listOf(
            listOf("fqn_a", "fqn_b"),
            listOf("fqn_a", "fqn_b", "fqn_c", "fqn_d"),
            listOf("fqn_a", "fqn_a", "fqn_b"),
            listOf("fqn_a", "fqn_b", "fqn_other"),
            listOf("fqn_a", "fqn_b", null),
            emptyList()
        )
        for (ids in wrong) {
            assertThrows(BadRequestException::class.java, { service.reorderQuestions(course, "fqz_1", teacher, FisherQuestionOrderRequest(ids)).block() }, ids.toString())
        }
        assertThrows(BadRequestException::class.java) { service.reorderQuestions(course, "fqz_1", teacher, FisherQuestionOrderRequest(null)).block() }
        assertNothingWritten()
    }

    @Test
    fun `an order rewrites the places 0 to n - 1 and answers the quiz in that order`() {
        val a = stored("fqn_a", 0); val b = stored("fqn_b", 1); val c = stored("fqn_c", 2)
        questions(a, b, c)
        val read = service.reorderQuestions(course, "fqz_1", teacher, FisherQuestionOrderRequest(listOf("fqn_c", "fqn_a", "fqn_b"))).block()!!
        assertEquals(listOf("fqn_c", "fqn_a", "fqn_b"), read.questions.map { it.id })
        assertEquals(listOf(0, 1, 2), read.questions.map { it.orderIndex })
        assertEquals(listOf(1, 2, 0), listOf(a, b, c).map { it.orderIndex })
    }

    // ---- copies from the bank ----

    @Test
    fun `a copy places new rows last, in the order given, with 20 seconds and no link to the bank`() {
        questions(stored("fqn_0", 0))
        bank("rqn_b", " one ", "two", "three", "four", correctIndex = 2)
        bank("rqn_a", "w", "x", "y", "z", correctIndex = 3)
        val copies = copy("rqn_b", "rqn_a")
        assertEquals(listOf("Bank rqn_b", "Bank rqn_a"), copies.map { it.text })
        assertEquals(listOf(1, 2), copies.map { it.orderIndex })
        assertEquals(listOf(2, 3), copies.map { it.correctIndex })
        assertEquals(listOf("one", "two", "three", "four"), copies[0].options)
        assertTrue(copies.all { it.kind == "choice" && it.seconds == 20 && it.accepted.isEmpty() })
        assertTrue(copies.all { it.id.startsWith("fqn_") })
        assertTrue(copies.none { it.id == "rqn_a" || it.id == "rqn_b" })
    }

    @Test
    fun `a copy looks the bank up by id and course, in id order`() {
        questions()
        bank("rqn_b", "a", "b", "c", "d"); bank("rqn_a", "a", "b", "c", "d")
        copy("rqn_b", "rqn_a")
        val order = inOrder(fisherQuizRepo, raceQuestionRepo)
        order.verify(fisherQuizRepo).lockByIdAndCourseId("fqz_1", course)
        order.verify(raceQuestionRepo).findByIdAndCourseId("rqn_a", course)
        order.verify(raceQuestionRepo).findByIdAndCourseId("rqn_b", course)
        verify(raceQuestionRepo, never()).findById(anyString())
    }

    @Test
    fun `a copy of bank questions of two and three options keeps them all`() {
        questions()
        bank("rqn_two", "true", "false", correctIndex = 1)
        bank("rqn_three", "a", "b", "c", correctIndex = 2)
        val copies = copy("rqn_two", "rqn_three")
        assertEquals(listOf(listOf("true", "false"), listOf("a", "b", "c")), copies.map { it.options })
        assertEquals(listOf(1, 2), copies.map { it.correctIndex })
    }

    @Test
    fun `a copy of a bank question with 5 options is refused, names it, and copies none`() {
        questions()
        bank("rqn_good", "a", "b", "c", "d")
        bank("rqn_five", "a", "b", "c", "d", "e")
        val message = assertThrows(BadRequestException::class.java) { copy("rqn_good", "rqn_five") }.message!!
        assertEquals("The game question \"Bank rqn_five\" needs between 2 and 4 options; it has 5.", message)
        assertNothingWritten()
    }

    @Test
    fun `a copy of another course's bank question is a 404 and copies none`() {
        questions()
        bank("rqn_good", "a", "b", "c", "d")
        // The bank's lookup is by id and course: a question of crs_2 is not found under crs_1.
        `when`(raceQuestionRepo.findByIdAndCourseId("rqn_crs2", course)).thenReturn(null)
        assertThrows(ResourceNotFoundException::class.java) { copy("rqn_good", "rqn_crs2") }
        assertNothingWritten()
    }

    @Test
    fun `a copy of a hidden bank question is a 404 and copies none`() {
        questions()
        bank("rqn_good", "a", "b", "c", "d")
        // The bank's lookup skips hidden rows; the database test proves it on Postgres.
        `when`(raceQuestionRepo.findByIdAndCourseId("rqn_hidden", course)).thenReturn(null)
        assertThrows(ResourceNotFoundException::class.java) { copy("rqn_hidden", "rqn_good") }
        assertNothingWritten()
    }

    @Test
    fun `a copy with no ids, a null id or the same id twice is refused`() {
        questions()
        bank("rqn_1", "a", "b", "c", "d")
        assertThrows(BadRequestException::class.java) { copy() }
        assertThrows(BadRequestException::class.java) { copy("rqn_1", null) }
        assertThrows(BadRequestException::class.java) { copy("rqn_1", "rqn_1") }
        assertThrows(BadRequestException::class.java) {
            service.copyFromBank(course, "fqz_1", teacher, FisherCopyRequest(null)).collectList().block()
        }
        assertNothingWritten()
    }

    // ---- a quiz delete ----

    @Test
    fun `a quiz with a game in the lobby or running cannot be deleted`() {
        `when`(fisherGameEnding.hasUnfinished("fqz_1", NOW)).thenReturn(true)
        val refusal = assertThrows(ResponseStatusException::class.java) { service.deleteQuiz(course, "fqz_1", teacher).block() }
        assertEquals(HttpStatus.CONFLICT, refusal.statusCode)
        verify(fisherQuestionRepo, never()).hideByQuizId(anyString())
        verify(fisherQuizRepo, never()).delete(anyValue<FisherQuiz>())
    }

    @Test
    fun `a quiz delete hides its questions, then the quiz, under the quiz's lock`() {
        service.deleteQuiz(course, "fqz_1", teacher).block()
        val order = inOrder(fisherQuizRepo, fisherGameEnding, fisherQuestionRepo)
        order.verify(fisherQuizRepo).lockByIdAndCourseId("fqz_1", course)
        order.verify(fisherGameEnding).hasUnfinished("fqz_1", NOW)
        order.verify(fisherQuestionRepo).hideByQuizId("fqz_1")
        order.verify(fisherQuizRepo).delete(quiz)
    }

    // ---- two requests at once ----

    @Test
    fun `every write to a quiz or its questions locks the quiz row first and never reads it unlocked`() {
        questions(stored("fqn_1", 0))
        bank("rqn_1", "a", "b", "c", "d")
        val writes = everyCall(teacher).filter { it.first !in setOf("list", "read", "create") }
        assertEquals(7, writes.size)
        for ((name, call) in writes) {
            clearInvocations(fisherQuizRepo)
            call()
            try {
                verify(fisherQuizRepo).lockByIdAndCourseId("fqz_1", course)
                verify(fisherQuizRepo, never()).findByIdAndCourseId(anyString(), anyString())
            } catch (e: Throwable) {
                throw AssertionError("$name: ${e.message}", e)
            }
        }
    }

    @Test
    fun `a write to the questions moves the quiz to the top of the list`() {
        questions()
        add(choice())
        assertNotEquals(1L, quiz.updatedAt)
        verify(fisherQuizRepo).save(quiz)
    }

    // ---- the addresses ----

    private val mvc = MockMvcBuilders.standaloneSetup(FisherQuizController(service))
        .setControllerAdvice(GlobalExceptionHandler())
        .build()

    private fun sent(method: String, path: String, body: String) = mvc.perform(
        (if (method == "POST") post(path) else put(path))
            .header(PZRequestHeader.USER_ID, teacher).contentType(MediaType.APPLICATION_JSON).content(body)
    ).andReturn().let { mvc.perform(asyncDispatch(it)) }

    @Test
    fun `questions-order reaches the reorder, not the change of a question called order`() {
        questions(stored("fqn_1", 0))
        sent("PUT", "/v1/courses/crs_1/games/tangerine-fisher/quizzes/fqz_1/questions/order", """{"ids":["fqn_1"]}""")
            .andExpect(status().isOk)
            .andExpect(jsonPath("$.questions[0].id").value("fqn_1"))
    }

    @Test
    fun `questions-copy answers 201 with the copies, and a refusal reaches the person in words`() {
        questions()
        bank("rqn_1", "a", "b", "c", "d")
        sent("POST", "/v1/courses/crs_1/games/tangerine-fisher/quizzes/fqz_1/questions:copy", """{"bankQuestionIds":["rqn_1"]}""")
            .andExpect(status().isCreated)
            .andExpect(jsonPath("$[0].kind").value("choice"))
        sent("POST", "/v1/courses/crs_1/games/tangerine-fisher/quizzes/fqz_1/questions", """{"kind":"choice","text":"Q","options":["a"],"correctIndex":0}""")
            .andExpect(status().isBadRequest)
            .andExpect(jsonPath("$.errors[0].reason").value("This question needs between 2 and 4 options; it has 1."))
    }
}
