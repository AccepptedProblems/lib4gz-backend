package com.example.lib4gz.race.service

import com.example.lib4gz.auth.model.entity.User
import com.example.lib4gz.auth.repo.UserRepo
import com.example.lib4gz.auth.service.anyValue
import com.example.lib4gz.auth.service.passThroughTransactionTemplate
import com.example.lib4gz.common.exception.BadRequestException
import com.example.lib4gz.common.exception.ResourceNotFoundException
import com.example.lib4gz.common.exception.UnauthorizedException
import com.example.lib4gz.common.paging.Cursor
import com.example.lib4gz.race.model.payload.GameQuestionModuleCount
import com.example.lib4gz.race.repo.RaceQuestionKey
import com.example.lib4gz.courses.model.entity.Course
import com.example.lib4gz.courses.model.entity.Module
import com.example.lib4gz.courses.repo.CourseRepo
import com.example.lib4gz.courses.repo.ModuleRepo
import com.example.lib4gz.courses.service.EnrollmentService
import com.example.lib4gz.race.model.entity.RaceQuestion
import com.example.lib4gz.race.model.entity.RaceResult
import com.example.lib4gz.race.model.mapper.RaceMapper
import com.example.lib4gz.race.model.entity.Race
import com.example.lib4gz.race.model.payload.AddGameQuestionsRequest
import com.example.lib4gz.race.model.payload.AnswerRequest
import com.example.lib4gz.race.model.payload.ChangeGameQuestionRequest
import com.example.lib4gz.race.model.payload.GameQuestionDraft
import com.example.lib4gz.race.model.payload.AnswerResponse
import com.example.lib4gz.race.model.payload.FinishRaceRequest
import com.example.lib4gz.race.model.payload.StartRaceRequest
import com.example.lib4gz.race.repo.RaceQuestionRepo
import com.example.lib4gz.race.repo.RaceRepo
import com.example.lib4gz.race.repo.RaceResultRepo
import com.example.lib4gz.race.repo.RaceGarageRepo
import com.example.lib4gz.race.repo.RaceDrawRepo
import com.example.lib4gz.race.repo.RaceWalletRepo
import com.example.lib4gz.race.model.payload.RaceLook
import com.example.lib4gz.race.model.payload.SaveLookRequest
import com.example.lib4gz.race.model.payload.DrawGuarantees
import com.example.lib4gz.race.model.payload.DrawRequest
import com.example.lib4gz.race.model.payload.WalletDraws
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.mockito.AdditionalAnswers.returnsFirstArg
import org.mockito.ArgumentCaptor
import org.mockito.ArgumentMatchers
import org.mockito.Mockito.mock
import org.mockito.Mockito.never
import org.mockito.Mockito.times
import org.mockito.Mockito.verify
import org.mockito.Mockito.verifyNoInteractions
import com.example.lib4gz.common.config.common.PZRequestHeader
import com.example.lib4gz.common.config.error.GlobalExceptionHandler
import com.example.lib4gz.race.controller.RaceController
import org.springframework.http.HttpStatus
import org.springframework.http.MediaType
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.asyncDispatch
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.status
import org.springframework.test.web.servlet.setup.MockMvcBuilders
import org.springframework.web.server.ResponseStatusException
import org.mockito.Mockito.`when`

class RaceServiceImplTest {

    private val raceQuestionRepo = mock(RaceQuestionRepo::class.java)
    private val raceResultRepo = mock(RaceResultRepo::class.java)
    private val courseRepo = mock(CourseRepo::class.java)
    private val moduleRepo = mock(ModuleRepo::class.java)
    private val userRepo = mock(UserRepo::class.java)
    private val enrollmentService = mock(EnrollmentService::class.java)
    private val raceRepo = mock(RaceRepo::class.java)
    private val raceWalletRepo = mock(RaceWalletRepo::class.java)
    private val raceGarageRepo = mock(RaceGarageRepo::class.java)
    private val raceDrawRepo = mock(RaceDrawRepo::class.java)
    private val gold = RaceProperties.Gold(
        max = 10, min = 5, fullPayMs = 4000, countdownMs = 10000, maxPerRace = 240, paidRacesPerDay = 5,
        zone = java.time.ZoneId.of("Asia/Ho_Chi_Minh")
    )
    private val service = service()

    private fun service(clock: java.time.Clock = java.time.Clock.systemUTC()) = RaceServiceImpl(
        raceQuestionRepo = raceQuestionRepo,
        raceResultRepo = raceResultRepo,
        raceRepo = raceRepo,
        raceWalletRepo = raceWalletRepo,
        raceGarageRepo = raceGarageRepo,
        raceDrawRepo = raceDrawRepo,
        courseRepo = courseRepo,
        moduleRepo = moduleRepo,
        userRepo = userRepo,
        enrollmentService = enrollmentService,
        raceMapper = RaceMapper(),
        transactionTemplate = passThroughTransactionTemplate(),
        properties = RaceProperties(laps = 3, lapLength = 2640.0, topSpeed = 44.0, boostSeconds = 5.0, doubleMultiplier = 1.7, maxQuestions = 100, gold = gold, items = testItems, draw = testDraw),
        clock = clock
    )

    private val teacher = User(id = "usr_teacher", email = "t@x.com", username = "teacher", name = "Teacher")
    private val student = User(id = "usr_student", email = "s@x.com", username = "student", name = "Student")
    private val course = Course(id = "crs_1", title = "Course", createdBy = teacher)
    private val moduleA = Module(id = "mod_a", course = course, title = "A", orderIndex = 0)

    @BeforeEach
    fun setUp() {
        `when`(courseRepo.existsById("crs_1")).thenReturn(true)
        `when`(moduleRepo.findByCourse_Id("crs_1")).thenReturn(listOf(moduleA))
        `when`(enrollmentService.isTeacherInCourse("crs_1", "usr_teacher")).thenReturn(true)
        `when`(enrollmentService.isEnrolledInCourse("crs_1", "usr_teacher")).thenReturn(true)
        `when`(enrollmentService.isEnrolledInCourse("crs_1", "usr_student")).thenReturn(true)
        @Suppress("UNCHECKED_CAST")
        `when`(raceQuestionRepo.saveAll(anyValue<List<RaceQuestion>>()))
            .thenAnswer { (it.arguments[0] as Iterable<RaceQuestion>).toList() }
        `when`(raceResultRepo.save(anyValue<RaceResult>())).then(returnsFirstArg<RaceResult>())
    }

    @Test
    fun `leaderboard returns the caller's best as mine`() {
        val teacherBest = RaceResult(userId = "usr_teacher", courseId = "crs_1", finishMs = 80_000, correctCount = 6, wrongCount = 0, seed = 1)
        val studentBest = RaceResult(userId = "usr_student", courseId = "crs_1", finishMs = 95_000, correctCount = 4, wrongCount = 2, seed = 2)
        `when`(raceResultRepo.findBestPerUserInCourse("crs_1")).thenReturn(listOf(teacherBest, studentBest))
        `when`(raceResultRepo.findTopByUserIdAndCourseIdAndModuleIdIsNullOrderByFinishMsAscCreatedAtAsc("usr_student", "crs_1"))
            .thenReturn(studentBest)
        `when`(userRepo.findAllById(anyValue<Iterable<String>>())).thenReturn(listOf(teacher, student))
        `when`(raceGarageRepo.looks("crs_1", setOf("usr_teacher", "usr_student")))
            .thenReturn(mapOf("usr_student" to RaceLook("chr_bolt", "krt_classic")))

        val board = service.leaderboard("crs_1", null, "usr_student").block()!!

        assertEquals(listOf("usr_teacher", "usr_student"), board.rows.map { it.userId })
        assertEquals("teacher", board.rows[0].username)
        assertNull(board.rows[0].appearance)
        assertEquals("usr_student", board.mine!!.userId)
        assertEquals(95_000, board.mine!!.finishMs)
        assertEquals(RaceLook("chr_bolt", "krt_classic"), board.mine!!.appearance)
        assertEquals(RaceLook("chr_bolt", "krt_classic"), board.rows[1].appearance)
        verify(raceGarageRepo, times(1)).looks(anyValue(), anyValue())
    }

    @Test
    fun `leaderboard mine is null for a caller who never finished`() {
        `when`(raceResultRepo.findBestPerUserInModule("crs_1", "mod_a")).thenReturn(emptyList())
        `when`(userRepo.findAllById(anyValue<Iterable<String>>())).thenReturn(emptyList())

        val board = service.leaderboard("crs_1", "mod_a", "usr_student").block()!!

        assertTrue(board.rows.isEmpty())
        assertNull(board.mine)
    }

    // ---- the question list ----

    private fun bankQuestion(id: String, options: List<String> = listOf("Paris", "Rome"), correctIndex: Int = 0) = RaceQuestion(
        id = id, courseId = "crs_1", moduleId = "mod_a", content = "Q $id",
        options = options.map { mapOf("text" to it) }, correctIndex = correctIndex, orderIndex = 0
    )

    @Test
    fun `a student's question list carries no options and no key, and a teacher's carries both`() {
        `when`(raceQuestionRepo.findByCourseIdOrderByOrderIndexAscCreatedAtAsc("crs_1"))
            .thenReturn(listOf(bankQuestion("rqn_1", correctIndex = 1)))

        val forStudent = service.listQuestions("crs_1", "usr_student").collectList().block()!!.single()
        val forTeacher = service.listQuestions("crs_1", "usr_teacher").collectList().block()!!.single()

        assertTrue(forStudent.options.isEmpty())
        assertNull(forStudent.correctIndex)
        assertEquals("mod_a", forStudent.moduleId)
        assertEquals(listOf("Paris", "Rome"), forTeacher.options)
        assertEquals(1, forTeacher.correctIndex)
    }

    @Test
    fun `the question list is refused to someone not enrolled`() {
        assertThrows(UnauthorizedException::class.java) { service.listQuestions("crs_1", "usr_stranger").collectList().block() }
    }

    // ---- the bank a page at a time, and its counts ----

    private fun page(userId: String = "usr_teacher", limit: String? = null, cursor: String? = null, moduleId: String? = null, courseId: String = "crs_1") =
        service.pageQuestions(courseId, userId, limit, cursor, moduleId).block()!!

    private fun pagedQuestion(id: String, orderIndex: Int, createdAt: Long, correctIndex: Int = 1) =
        bankQuestion(id, correctIndex = correctIndex).copy(orderIndex = orderIndex, createdAt = createdAt)

    private fun assertBankNotRead() {
        verify(raceQuestionRepo, never()).findCoursePage(anyValue(), anyValue(), anyValue(), ArgumentMatchers.anyInt())
        verify(raceQuestionRepo, never()).countByModule(anyValue())
        verify(raceQuestionRepo, never()).findByCourseIdOrderByOrderIndexAscCreatedAtAsc(anyValue())
    }

    @Test
    fun `someone neither teaching nor enrolled is refused the page and the counts before any row is read, whatever the cursor`() {
        val refusals = listOf(
            assertThrows(UnauthorizedException::class.java) { page("usr_stranger") },
            assertThrows(UnauthorizedException::class.java) { page("usr_stranger", limit = "5", cursor = "not a cursor", moduleId = "mod_a") },
            assertThrows(UnauthorizedException::class.java) { service.countQuestions("crs_1", "usr_stranger").block() }
        )
        refusals.forEach { assertEquals("You need an active enrollment in this course to race", it.message) }
        assertBankNotRead()
    }

    @Test
    fun `an unknown course is a 404 on the page and the counts, before anyone's access is asked`() {
        val missing = listOf(
            assertThrows(ResourceNotFoundException::class.java) { page(courseId = "crs_none", cursor = "not a cursor") },
            assertThrows(ResourceNotFoundException::class.java) { service.countQuestions("crs_none", "usr_teacher").block() }
        )
        missing.forEach { assertEquals("Course not found with id: crs_none", it.message) }
        verify(enrollmentService, never()).isTeacherInCourse(anyValue(), anyValue())
        verify(enrollmentService, never()).isEnrolledInCourse(anyValue(), anyValue())
        assertBankNotRead()
    }

    @Test
    fun `the page asks for one row more than the clamped limit`() {
        for ((raw, asked) in listOf(null to 21, "" to 21, "abc" to 21, "7" to 8, "0" to 2, "-3" to 2, "500" to 101, "100" to 101)) {
            page(limit = raw)
            verify(raceQuestionRepo).findCoursePage("crs_1", null, null, asked)
            org.mockito.Mockito.clearInvocations(raceQuestionRepo)
        }
    }

    @Test
    fun `a next marker comes with limit plus one rows and points after the last row shown, and none comes otherwise`() {
        val rows = listOf(pagedQuestion("rqn_1", 0, 10), pagedQuestion("rqn_2", 0, 10), pagedQuestion("rqn_3", 1, 5))
        `when`(raceQuestionRepo.findCoursePage("crs_1", null, null, 3)).thenReturn(rows)
        `when`(raceQuestionRepo.findCoursePage("crs_1", null, null, 4)).thenReturn(rows)

        val full = page(limit = "2")
        val last = page(limit = "3")

        assertEquals(listOf("rqn_1", "rqn_2"), full.items.map { it.id })
        assertEquals(Cursor.encode(0, 10L, "rqn_2"), full.nextCursor)
        assertEquals(listOf("rqn_1", "rqn_2", "rqn_3"), last.items.map { it.id })
        assertNull(last.nextCursor)

        page(limit = "2", cursor = full.nextCursor)
        verify(raceQuestionRepo).findCoursePage("crs_1", null, RaceQuestionKey(0, 10L, "rqn_2"), 3)
    }

    @Test
    fun `a malformed cursor, one with a part that is not a number and one of the wrong length are 400s that read nothing`() {
        for (bad in listOf("%%%", "bm90LWEtY3Vyc29y", Cursor.encode("x", 10L, "rqn_1"), Cursor.encode(0, "y", "rqn_1"), Cursor.encode(0, 10L))) {
            val refusal = assertThrows(BadRequestException::class.java) { page("usr_student", cursor = bad) }
            assertEquals("This page link is no longer valid. Go back to the first page.", refusal.message)
        }
        verify(raceQuestionRepo, never()).findCoursePage(anyValue(), anyValue(), anyValue(), ArgumentMatchers.anyInt())
    }

    @Test
    fun `a blank or absent module means the whole course, and a module is passed on as given`() {
        page(moduleId = null)
        page(moduleId = "")
        page(moduleId = "   ")
        verify(raceQuestionRepo, times(3)).findCoursePage("crs_1", null, null, 21)
        page(moduleId = "mod_a")
        verify(raceQuestionRepo).findCoursePage("crs_1", "mod_a", null, 21)
    }

    @Test
    fun `a module id holding a NUL is an empty page with no marker, and the bank is not read`() {
        for (bad in listOf("\u0000", "mod_a\u0000", " \u0000 ")) {
            val result = page("usr_student", moduleId = bad)
            assertTrue(result.items.isEmpty())
            assertNull(result.nextCursor)
        }
        verify(raceQuestionRepo, never()).findCoursePage(anyValue(), anyValue(), anyValue(), ArgumentMatchers.anyInt())
    }

    @Test
    fun `a student's page carries no options and no key, and a teacher's carries both`() {
        `when`(raceQuestionRepo.findCoursePage("crs_1", "mod_a", null, 21))
            .thenReturn(listOf(pagedQuestion("rqn_1", 0, 10, correctIndex = 1), pagedQuestion("rqn_2", 1, 10, correctIndex = 0)))

        val forStudent = page("usr_student", moduleId = "mod_a")
        val forTeacher = page("usr_teacher", moduleId = "mod_a")

        assertEquals(listOf("rqn_1", "rqn_2"), forStudent.items.map { it.id })
        forStudent.items.forEach {
            assertTrue(it.options.isEmpty())
            assertNull(it.correctIndex)
            assertEquals("Q ${it.id}", it.content)
        }
        assertEquals(listOf(listOf("Paris", "Rome"), listOf("Paris", "Rome")), forTeacher.items.map { it.options })
        assertEquals(listOf(1, 0), forTeacher.items.map { it.correctIndex })
    }

    @Test
    fun `the counts sum to the total, and an empty bank is 0 with no modules`() {
        `when`(raceQuestionRepo.countByModule("crs_1"))
            .thenReturn(listOf(GameQuestionModuleCount("mod_a", 3), GameQuestionModuleCount("mod_b", 40)))

        val forStudent = service.countQuestions("crs_1", "usr_student").block()!!
        assertEquals(43L, forStudent.total)
        assertEquals(listOf("mod_a" to 3L, "mod_b" to 40L), forStudent.modules.map { it.moduleId to it.count })

        `when`(raceQuestionRepo.countByModule("crs_1")).thenReturn(emptyList())
        val empty = service.countQuestions("crs_1", "usr_teacher").block()!!
        assertEquals(0L, empty.total)
        assertTrue(empty.modules.isEmpty())
    }

    // ---- the bank's own calls: add, change, delete ----

    private fun draft(content: String = "Capital of France?", options: List<String> = listOf("Paris", "Rome"), correctIndex: Int? = 0) =
        GameQuestionDraft(content = content, options = options, correctIndex = correctIndex)

    private fun add(vararg drafts: GameQuestionDraft, moduleId: String = "mod_a", userId: String = "usr_teacher", courseId: String = "crs_1") =
        service.addQuestions(courseId, userId, AddGameQuestionsRequest(moduleId, drafts.toList())).collectList().block()!!

    private fun change(
        questionId: String,
        options: List<String> = listOf("x", "y", "z"),
        correctIndex: Int? = 2,
        moduleId: String = "mod_a",
        userId: String = "usr_teacher",
        courseId: String = "crs_1",
        content: String = "Changed?"
    ) = service.changeQuestion(courseId, questionId, userId, ChangeGameQuestionRequest(moduleId, content, options, correctIndex)).block()!!

    private fun delete(questionId: String, userId: String = "usr_teacher", courseId: String = "crs_1") =
        service.deleteQuestion(courseId, questionId, userId).block()

    private fun assertNothingWritten() {
        verify(raceQuestionRepo, never()).saveAll(anyValue<List<RaceQuestion>>())
        verify(raceQuestionRepo, never()).save(anyValue<RaceQuestion>())
        verify(raceQuestionRepo, never()).saveAndFlush(anyValue<RaceQuestion>())
        verify(raceQuestionRepo, never()).delete(anyValue<RaceQuestion>())
    }

    /** A question of crs_1 the repo finds both by its id alone and by its id and course, as the real one does. */
    private fun stored(id: String, orderIndex: Int = 0): RaceQuestion {
        val question = bankQuestion(id, listOf("Paris", "Rome", "Oslo", "Bern", "Riga"), 4).copy(orderIndex = orderIndex)
        `when`(raceQuestionRepo.findByIdAndCourseId(id, "crs_1")).thenReturn(question)
        `when`(raceQuestionRepo.findById(id)).thenReturn(java.util.Optional.of(question))
        `when`(raceQuestionRepo.saveAndFlush(anyValue<RaceQuestion>())).then(returnsFirstArg<RaceQuestion>())
        return question
    }

    @Test
    fun `a student and someone outside the course cannot add, change or delete, and the bank is not even read`() {
        stored("rqn_1")
        for (user in listOf("usr_student", "usr_stranger")) {
            val refusals = listOf(
                assertThrows(UnauthorizedException::class.java) { add(draft(), userId = user) },
                assertThrows(UnauthorizedException::class.java) { change("rqn_1", userId = user) },
                assertThrows(UnauthorizedException::class.java) { delete("rqn_1", userId = user) }
            )
            refusals.forEach { assertEquals("Only a teacher of this course can edit its game questions", it.message) }
        }
        verify(raceQuestionRepo, never()).findByIdAndCourseId(anyValue(), anyValue())
        verify(raceQuestionRepo, never()).findTopByCourseIdOrderByOrderIndexDesc(anyValue())
        assertNothingWritten()
    }

    @Test
    fun `an Add of no questions or of 101 adds nothing`() {
        val none = assertThrows(BadRequestException::class.java) { add() }
        val tooMany = assertThrows(BadRequestException::class.java) { add(*Array(101) { draft() }) }

        assertEquals("Add between 1 and 100 questions at a time; this has 0.", none.message)
        assertEquals("Add between 1 and 100 questions at a time; this has 101.", tooMany.message)
        assertNothingWritten()
    }

    @Test
    fun `an Add of exactly 100 questions is taken`() {
        assertEquals(100, add(*Array(100) { draft() }).size)
    }

    @Test
    fun `an Add holding one bad question adds none of them`() {
        val bad = mapOf(
            draft(content = " ") to "Question 2 has no text.",
            draft(options = listOf("Paris")) to "Question 2 needs between 2 and 4 options; it has 1.",
            draft(options = listOf("Paris", " ")) to "Question 2 has an empty option.",
            draft(correctIndex = 2) to "Question 2 marks an option that does not exist as correct.",
            draft(correctIndex = -1) to "Question 2 marks an option that does not exist as correct."
        )
        for ((question, message) in bad) {
            val ex = assertThrows(BadRequestException::class.java) { add(draft(), question, draft()) }
            assertEquals(message, ex.message)
        }
        assertNothingWritten()
    }

    @Test
    fun `an option sent as null is refused as empty, not a server error`() {
        @Suppress("UNCHECKED_CAST")
        val withNull = listOf("Paris", null) as List<String>
        val ex = assertThrows(BadRequestException::class.java) { add(draft(options = withNull)) }
        assertEquals("Question 1 has an empty option.", ex.message)
    }

    @Test
    fun `an Add or a change naming another course's module changes nothing`() {
        `when`(moduleRepo.findByCourse_Id("crs_2")).thenReturn(listOf(Module(id = "mod_b", course = course, title = "B", orderIndex = 0)))
        stored("rqn_1")

        val onAdd = assertThrows(BadRequestException::class.java) { add(draft(), moduleId = "mod_b") }
        val onChange = assertThrows(BadRequestException::class.java) { change("rqn_1", moduleId = "mod_b") }

        assertEquals("That module is not in this course.", onAdd.message)
        assertEquals("That module is not in this course.", onChange.message)
        assertNothingWritten()
    }

    @Test
    fun `five options are refused by an Add and by a change`() {
        val five = listOf("a", "b", "c", "d", "e")
        val question = stored("rqn_1")

        val onAdd = assertThrows(BadRequestException::class.java) { add(draft(options = five)) }
        val onChange = assertThrows(BadRequestException::class.java) { change("rqn_1", options = five) }
        assertEquals("Question 1 needs between 2 and 4 options; it has 5.", onAdd.message)
        assertEquals("This question needs between 2 and 4 options; it has 5.", onChange.message)
        assertNothingWritten()
        assertEquals("Q rqn_1", question.content)
    }

    @Test
    fun `an Add places the new questions after the bank's last, in the request's order`() {
        `when`(raceQuestionRepo.findTopByCourseIdOrderByOrderIndexDesc("crs_1"))
            .thenReturn(bankQuestion("rqn_last").copy(orderIndex = 7))

        val added = add(draft("One?"), draft("Two?", listOf("a", "b", "c", "d"), 3), draft("Three?"))

        assertEquals(listOf("One?", "Two?", "Three?"), added.map { it.content })
        assertEquals(listOf(8, 9, 10), added.map { it.orderIndex })
        assertTrue(added.all { it.id.startsWith("rqn_") && it.courseId == "crs_1" && it.moduleId == "mod_a" })
        assertEquals(3, added.map { it.id }.toSet().size)
        assertEquals(listOf("a", "b", "c", "d"), added[1].options)
        assertEquals(3, added[1].correctIndex)
        verify(raceQuestionRepo, never()).delete(anyValue<RaceQuestion>())
    }

    @Test
    fun `an Add to an empty bank starts at the first place`() {
        assertEquals(listOf(0, 1), add(draft(), draft()).map { it.orderIndex })
    }

    @Test
    fun `a change keeps the id and the place, can move the module, and saves that question alone`() {
        val moduleB = Module(id = "mod_a2", course = course, title = "A2", orderIndex = 1)
        `when`(moduleRepo.findByCourse_Id("crs_1")).thenReturn(listOf(moduleA, moduleB))
        val question = stored("rqn_1", orderIndex = 4)

        val reply = change("rqn_1", options = listOf("x", "y", "z"), correctIndex = 2, moduleId = "mod_a2")

        assertEquals("rqn_1", reply.id)
        assertEquals(4, reply.orderIndex)
        assertEquals("mod_a2", reply.moduleId)
        assertEquals("Changed?", reply.content)
        assertEquals(listOf("x", "y", "z"), reply.options)
        assertEquals(2, reply.correctIndex)
        verify(raceQuestionRepo).saveAndFlush(question)
        verify(raceQuestionRepo, never()).saveAll(anyValue<List<RaceQuestion>>())
        verify(raceQuestionRepo, never()).delete(anyValue<RaceQuestion>())
    }

    @Test
    fun `a change can bring a question of five options down to four`() {
        stored("rqn_1")
        assertEquals(listOf("a", "b", "c", "d"), change("rqn_1", options = listOf("a", "b", "c", "d"), correctIndex = 0).options)
    }

    @Test
    fun `a delete hides that one question through the entity's soft delete`() {
        val question = stored("rqn_1")

        delete("rqn_1")

        verify(raceQuestionRepo).delete(question)
        verify(raceQuestionRepo, times(1)).delete(anyValue<RaceQuestion>())
    }

    @Test
    fun `a question the course does not hold is a 404 on a change and a delete`() {
        assertThrows(ResourceNotFoundException::class.java) { change("rqn_gone") }
        val ex = assertThrows(ResourceNotFoundException::class.java) { delete("rqn_gone") }
        assertEquals("That question is not in this course's game questions.", ex.message)
        assertNothingWritten()
    }

    // The JSON reaches this service through the real controller and error handler: what Jackson lets
    // through, a null or missing `correctIndex` or a null question, must be refused here.
    private val mvc = MockMvcBuilders.standaloneSetup(RaceController(service))
        .setControllerAdvice(GlobalExceptionHandler())
        .build()

    private fun sent(method: String, path: String, body: String, reason: String) {
        val builder = if (method == "POST") post(path) else put(path)
        val started = mvc.perform(
            builder.header(PZRequestHeader.USER_ID, "usr_teacher").contentType(MediaType.APPLICATION_JSON).content(body)
        ).andReturn()
        mvc.perform(asyncDispatch(started))
            .andExpect(status().isBadRequest)
            .andExpect(jsonPath("$.errors[0].reason").value(reason))
    }

    @Test
    fun `a null or missing correctIndex is refused on an Add and on a change, and nothing is written`() {
        val question = stored("rqn_1")
        for (key in listOf(""","correctIndex":null""", "")) {
            sent(
                "POST", "/v1/courses/crs_1/game-questions",
                """{"moduleId":"mod_a","questions":[{"content":"Q?","options":["a","b"]$key}]}""",
                "Question 1 marks an option that does not exist as correct."
            )
            sent(
                "PUT", "/v1/courses/crs_1/game-questions/rqn_1",
                """{"moduleId":"mod_a","content":"Q?","options":["a","b"]$key}""",
                "This question marks an option that does not exist as correct."
            )
        }
        assertNothingWritten()
        assertEquals(4, question.correctIndex)
    }

    @Test
    fun `a null question in an Add is refused with its number, and nothing is written`() {
        sent(
            "POST", "/v1/courses/crs_1/game-questions",
            """{"moduleId":"mod_a","questions":[null]}""",
            "Question 1 is empty."
        )
        val ex = assertThrows(BadRequestException::class.java) {
            service.addQuestions("crs_1", "usr_teacher", AddGameQuestionsRequest("mod_a", listOf(draft(), null))).collectList().block()
        }
        assertEquals("Question 2 is empty.", ex.message)
        assertNothingWritten()
    }

    @Test
    fun `an Add takes a text of 1,000 characters and an option of 200 after trimming, and refuses one more`() {
        val text = "t".repeat(1000)
        val option = "o".repeat(200)
        assertEquals(1, add(draft(content = "  $text  ", options = listOf(" $option ", "b"))).size)

        val longText = assertThrows(BadRequestException::class.java) { add(draft(), draft(), draft(content = text + "t")) }
        val longOption = assertThrows(BadRequestException::class.java) { add(draft(), draft(), draft(options = listOf("a", option + "o"))) }

        assertEquals("Question 3 is longer than 1,000 characters.", longText.message)
        assertEquals("Question 3 has an option longer than 200 characters.", longOption.message)
        verify(raceQuestionRepo, times(1)).saveAll(anyValue<List<RaceQuestion>>())
    }

    @Test
    fun `a change takes a text of 1,000 characters and an option of 200, and refuses one more`() {
        stored("rqn_1")
        val text = "t".repeat(1000)
        val option = "o".repeat(200)
        assertEquals(text, change("rqn_1", options = listOf(option, "b"), correctIndex = 0, content = text).content)

        val longText = assertThrows(BadRequestException::class.java) { change("rqn_1", content = text + "t") }
        val longOption = assertThrows(BadRequestException::class.java) { change("rqn_1", options = listOf("a", option + "o"), correctIndex = 0) }

        assertEquals("This question is longer than 1,000 characters.", longText.message)
        assertEquals("This question has an option longer than 200 characters.", longOption.message)
        verify(raceQuestionRepo, times(1)).saveAndFlush(anyValue<RaceQuestion>())
    }

    @Test
    fun `an Add or a change holding the same option twice is refused, case kept`() {
        stored("rqn_1")

        val onAdd = assertThrows(BadRequestException::class.java) { add(draft(), draft(options = listOf("Paris", " Paris "))) }
        val onChange = assertThrows(BadRequestException::class.java) { change("rqn_1", options = listOf("Rome", "Paris", "Rome"), correctIndex = 1) }

        assertEquals("Question 2 has the same option twice.", onAdd.message)
        assertEquals("This question has the same option twice.", onChange.message)
        assertNothingWritten()
        assertEquals(1, add(draft(options = listOf("Paris", "paris"))).size)
    }

    @Test
    fun `an Add and a change store the text and every option trimmed, as the caps measured them`() {
        val text = "t".repeat(1000)
        val added = add(draft(content = "  $text" + " ".repeat(100_000), options = listOf("  Paris ", "\tRome\n"), correctIndex = 1)).single()

        @Suppress("UNCHECKED_CAST")
        val captor = ArgumentCaptor.forClass(List::class.java) as ArgumentCaptor<List<RaceQuestion>>
        verify(raceQuestionRepo).saveAll(captor.capture())
        val written = captor.value.single()
        assertEquals(text, written.content)
        assertEquals(listOf("Paris", "Rome"), written.optionTexts())
        assertEquals(text, added.content)
        assertEquals(listOf("Paris", "Rome"), added.options)

        val question = stored("rqn_1")
        val changed = change("rqn_1", options = listOf(" x ", "y  "), correctIndex = 0, content = "  New?  ")
        assertEquals("New?", question.content)
        assertEquals(listOf("x", "y"), question.optionTexts())
        assertEquals("New?", changed.content)
        assertEquals(listOf("x", "y"), changed.options)
    }

    @Test
    fun `a question of course A is not found, changed or deleted through course B's address, even by a teacher of both`() {
        `when`(courseRepo.existsById("crs_2")).thenReturn(true)
        `when`(enrollmentService.isTeacherInCourse("crs_2", "usr_teacher")).thenReturn(true)
        `when`(enrollmentService.isEnrolledInCourse("crs_2", "usr_teacher")).thenReturn(true)
        `when`(moduleRepo.findByCourse_Id("crs_2")).thenReturn(listOf(Module(id = "mod_b", course = course, title = "B", orderIndex = 0)))
        `when`(raceQuestionRepo.findByCourseIdOrderByOrderIndexAscCreatedAtAsc("crs_1")).thenReturn(listOf(bankQuestion("rqn_a")))
        val question = stored("rqn_a")

        val listedInB = service.listQuestions("crs_2", "usr_teacher").collectList().block()!!
        val onChange = assertThrows(ResourceNotFoundException::class.java) { change("rqn_a", moduleId = "mod_b", courseId = "crs_2") }
        val onDelete = assertThrows(ResourceNotFoundException::class.java) { delete("rqn_a", courseId = "crs_2") }

        assertTrue(listedInB.isEmpty())
        assertEquals("That question is not in this course's game questions.", onChange.message)
        assertEquals("That question is not in this course's game questions.", onDelete.message)
        assertNothingWritten()
        assertEquals("Q rqn_a", question.content)
        assertEquals("mod_a", question.moduleId)
    }

    // ---- start ----

    private fun start(count: Int, moduleId: String? = null, userId: String = "usr_student") =
        service.startRace("crs_1", userId, StartRaceRequest(moduleId = moduleId, questionCount = count)).block()!!

    private fun savedRaces(times: Int = 1): List<Race> {
        val captor = ArgumentCaptor.forClass(Race::class.java)
        verify(raceRepo, times(times)).save(captor.capture())
        return captor.allValues
    }

    private fun bank(vararg questions: RaceQuestion) {
        `when`(raceQuestionRepo.findByCourseId("crs_1")).thenReturn(questions.toList())
        `when`(raceRepo.save(anyValue<Race>())).then(returnsFirstArg<Race>())
    }

    @Test
    fun `start refuses a user who is not enrolled`() {
        assertThrows(UnauthorizedException::class.java) { start(24, userId = "usr_stranger") }
        verify(raceRepo, never()).save(anyValue<Race>())
    }

    @Test
    fun `start deals the asked count with at most four options, keeps the key on the server, and never repeats a question back to back`() {
        bank(
            bankQuestion("rqn_1", listOf("a", "b", "c", "d", "e", "RIGHT"), 5),
            bankQuestion("rqn_2", listOf("RIGHT", "x"), 0),
            bankQuestion("rqn_3", listOf("y", "RIGHT", "z"), 1)
        )

        val reply = start(24)
        val race = savedRaces().single()

        assertTrue(reply.raceId.startsWith("rce_"))
        assertEquals(24, reply.questions.size)
        assertEquals((0 until 24).toList(), reply.questions.map { it.seq })
        assertTrue(reply.questions.all { it.options.size <= 4 && "RIGHT" in it.options })
        assertEquals(4, reply.questions.first { it.questionId == "rqn_1" }.options.size)
        reply.questions.zipWithNext().forEach { (a, b) -> assertTrue(a.questionId != b.questionId) }
        // The stored key points at the right option as shown, and the stored deck is the one sent.
        assertEquals(reply.questions.map { it.questionId }, race.questionIds)
        reply.questions.forEachIndexed { seq, q -> assertEquals("RIGHT", q.options[race.answerKey[seq]]) }
        assertEquals(reply.seed, race.seed)
        assertEquals(0, race.nextSeq)
    }

    @Test
    fun `a six-option question shows the same four texts in every deal`() {
        bank(bankQuestion("rqn_1", listOf("a", "b", "RIGHT", "d", "e", "f"), 2))

        val shown = (1..30).map { start(1).questions.single().options.toSet() }.toSet()

        assertEquals(1, shown.size)
        assertEquals(4, shown.single().size)
        assertTrue("RIGHT" in shown.single())
    }

    @Test
    fun `an option text equal to the right one is never shown as a wrong one`() {
        bank(bankQuestion("rqn_1", listOf("RIGHT", "b", "RIGHT", "c", "b", "d"), 0))

        repeat(20) {
            val options = start(1).questions.single().options
            assertEquals(1, options.count { it == "RIGHT" })
            assertEquals(options.size, options.distinct().size)
        }
    }

    @Test
    fun `the options are shuffled in every deal`() {
        bank(bankQuestion("rqn_1", listOf("RIGHT", "w1", "w2", "w3"), 0))

        val shown = (1..30).map { start(1).questions.single().options }

        assertTrue(shown.toSet().size > 1, "the options are always shown in one order")
        assertTrue(shown.map { it.indexOf("RIGHT") }.toSet().size > 1, "the right option is always in one place")
    }

    @Test
    fun `the deck order changes from race to race`() {
        bank(*Array(5) { bankQuestion("rqn_$it", listOf("RIGHT", "w1"), 0) })

        val decks = (1..20).map { r -> start(5).questions.map { it.questionId } }

        assertTrue(decks.toSet().size > 1, "the deck is dealt in one fixed order")
    }

    @Test
    fun `start caps the count at the server's maximum`() {
        `when`(raceQuestionRepo.findByCourseIdAndModuleId("crs_1", "mod_a")).thenReturn(listOf(bankQuestion("rqn_1"), bankQuestion("rqn_2")))
        `when`(raceRepo.save(anyValue<Race>())).then(returnsFirstArg<Race>())

        assertEquals(100, start(5000, moduleId = "mod_a").questions.size)
    }

    @Test
    fun `start refuses a scope with no questions`() {
        `when`(raceQuestionRepo.findByCourseIdAndModuleId("crs_1", "mod_other")).thenReturn(emptyList())

        val ex = assertThrows(BadRequestException::class.java) { start(24, moduleId = "mod_other") }

        assertEquals("There are no game questions here yet.", ex.message)
        verify(raceRepo, never()).save(anyValue<Race>())
    }

    // ---- answer ----
    // The repo is stubbed as the database behaves: the race rce_1 exists, belongs to usr_student and
    // sits under crs_1, and both the lookup and the answer statement find it only for that user and
    // (for the statement) that course.

    private fun verdict(correct: Boolean, right: Int, wrong: Int) = object : RaceRepo.Verdict {
        override val correctCount = right
        override val wrongCount = wrong
        override val lastCorrect = correct
    }

    private fun finished(right: Int, wrong: Int, wrongSeqs: List<Int> = emptyList(), gold: Int = 0) = object : RaceRepo.Finished {
        override val correctCount = right
        override val wrongCount = wrong
        override val gold = gold
        // As Postgres prints a jsonb array.
        override val wrongSeqs = wrongSeqs.joinToString(", ", "[", "]")
    }

    private fun race(
        nextSeq: Int = 0,
        right: Int = 0,
        wrong: Int = 0,
        lastCorrect: Boolean? = null,
        startedAt: Long = System.currentTimeMillis() - 200_000,
        finishedAt: Long? = null
    ) = Race(
        id = "rce_1", userId = "usr_student", courseId = "crs_1", seed = 9,
        questionIds = List(10) { "rqn_$it" }, answerKey = List(10) { it % 4 },
        nextSeq = nextSeq, correctCount = right, wrongCount = wrong, lastCorrect = lastCorrect,
        startedAt = startedAt, finishedAt = finishedAt
    )

    /** Stubs the lookups to find [race] only by its own id and user, as the database would. */
    private fun exists(race: Race) {
        `when`(raceRepo.findByIdAndUserId(anyValue(), anyValue())).thenAnswer {
            race.takeIf { _ -> it.arguments[0] == race.id && it.arguments[1] == race.userId }
        }
        `when`(raceRepo.findById(anyValue())).thenAnswer { java.util.Optional.ofNullable(race.takeIf { _ -> it.arguments[0] == race.id }) }
        `when`(raceRepo.findAll()).thenReturn(listOf(race))
    }

    private fun answer(seq: Int, choice: Int?, userId: String = "usr_student", courseId: String = "crs_1") =
        service.answer(courseId, "rce_1", userId, AnswerRequest(seq, choice)).block()!!

    @Test
    fun `an answer is one update and nothing else`() {
        `when`(raceRepo.answer("rce_1", "usr_student", "crs_1", 0, 2, 5)).thenReturn(verdict(true, 1, 0))

        val reply = answer(0, 2)

        assertEquals(AnswerResponse(seq = 0, correct = true, correctCount = 1, wrongCount = 0), reply)
        verify(raceRepo, never()).findByIdAndUserId(anyValue(), anyValue())
        verifyNoInteractions(enrollmentService)
    }

    @Test
    fun `a timeout is sent as a choice that matches no key`() {
        `when`(raceRepo.answer("rce_1", "usr_student", "crs_1", 0, -1, 5)).thenReturn(verdict(false, 0, 1))

        assertEquals(false, answer(0, null).correct)
    }

    @Test
    fun `a resend of the previous question gets the stored verdict without counting twice`() {
        // The update refuses seq 3 because next_seq is already 4: the first send was counted.
        exists(race(nextSeq = 4, right = 3, wrong = 1, lastCorrect = true))

        val reply = answer(3, 1)

        assertEquals(AnswerResponse(seq = 3, correct = true, correctCount = 3, wrongCount = 1), reply)
        verify(raceRepo, never()).save(anyValue<Race>())
    }

    @Test
    fun `a retry of an earlier question is refused`() {
        exists(race(nextSeq = 4, right = 3, wrong = 1, lastCorrect = true))

        val ex = assertThrows(ResponseStatusException::class.java) { answer(1, 0) }

        assertEquals(HttpStatus.CONFLICT, ex.statusCode)
        assertEquals("That question has already been answered or skipped.", ex.reason)
    }

    @Test
    fun `another user's race is refused`() {
        exists(race(startedAt = System.currentTimeMillis() - 600_000))

        assertThrows(ResourceNotFoundException::class.java) { answer(0, 0, userId = "usr_teacher") }
        assertThrows(ResourceNotFoundException::class.java) {
            service.finishRace("crs_1", "rce_1", "usr_teacher", FinishRaceRequest(150_000)).block()
        }
        verify(raceRepo).answer("rce_1", "usr_teacher", "crs_1", 0, 0, 5)
        verify(raceRepo, never()).markFinished(anyValue(), ArgumentMatchers.anyLong())
        verify(raceResultRepo, never()).save(anyValue<RaceResult>())
    }

    @Test
    fun `a race under another course is refused, even to its own racer`() {
        exists(race(nextSeq = 1, lastCorrect = true, startedAt = System.currentTimeMillis() - 600_000))

        // seq 0 would be a resend under crs_1.
        assertThrows(ResourceNotFoundException::class.java) { answer(0, 0, courseId = "crs_2") }
        assertThrows(ResourceNotFoundException::class.java) {
            service.finishRace("crs_2", "rce_1", "usr_student", FinishRaceRequest(150_000)).block()
        }
        verify(raceRepo).answer("rce_1", "usr_student", "crs_2", 0, 0, 5)
        verify(raceRepo, never()).markFinished(anyValue(), ArgumentMatchers.anyLong())
    }

    @Test
    fun `a question past the deck and an option past the cards are refused`() {
        exists(race(nextSeq = 2, lastCorrect = false))

        assertEquals("That question is not part of this race.", assertThrows(BadRequestException::class.java) { answer(10, 0) }.message)
        assertThrows(BadRequestException::class.java) { answer(-1, 0) }
        assertThrows(BadRequestException::class.java) { answer(2, 4) }
    }

    // ---- finish ----
    // The floor with these numbers: 180 s with no boost, less 3.5 s per right answer, never under 105.9 s.

    private fun finish(finishMs: Int) =
        service.finishRace("crs_1", "rce_1", "usr_student", FinishRaceRequest(finishMs)).block()!!

    @Test
    fun `a finish exactly at the floor is accepted and one millisecond under is refused`() {
        exists(race(right = 10, startedAt = System.currentTimeMillis() - 600_000))
        `when`(raceRepo.markFinished(anyValue(), ArgumentMatchers.anyLong())).thenReturn(finished(10, 0))

        // 10 right: 180 - 35 = 145 s.
        val ex = assertThrows(BadRequestException::class.java) { finish(144_999) }
        assertEquals("That finish time is faster than your right answers allow.", ex.message)
        verify(raceResultRepo, never()).save(anyValue<RaceResult>())

        assertEquals(145_000, finish(145_000).finishMs)
    }

    @Test
    fun `the floor never drops under the no-boost time at Double Boost speed`() {
        exists(race(right = 40, startedAt = System.currentTimeMillis() - 600_000))

        assertThrows(BadRequestException::class.java) { finish(105_000) }
    }

    @Test
    fun `a finish longer than the race has been running is refused`() {
        exists(race(startedAt = System.currentTimeMillis() - 190_000))

        val ex = assertThrows(BadRequestException::class.java) { finish(200_000) }

        assertEquals("That finish time is longer than the race has been running.", ex.message)
        verify(raceResultRepo, never()).save(anyValue<RaceResult>())
    }

    @Test
    fun `a finish saves the counts and sends the key of the wrong numbers of its own finishing update`() {
        // Read with 10 right, 4 wrong and no wrong number recorded; answers landed before the finish
        // mark, which returns 11 right, 5 wrong and seq 6 wrong.
        exists(race(right = 10, wrong = 4))
        `when`(raceRepo.markFinished(anyValue(), ArgumentMatchers.anyLong())).thenReturn(finished(11, 5, listOf(6)))

        val result = finish(150_000)

        assertEquals(11, result.correctCount)
        assertEquals(5, result.wrongCount)
        assertEquals(150_000, result.finishMs)
        assertEquals(9, result.seed)
        assertEquals("usr_student", result.userId)
        assertEquals(listOf(null, null, null, null, null, null, 2, null, null, null), result.answerKey)
    }

    // The deck's key is `seq % 4`: [0, 1, 2, 3, 0, 1, 2, 3, 0, 1].

    /** Finishes a race of 10 whose finishing update returns [wrongSeqs]; returns the reply's key. */
    private fun keyAfterWrong(vararg wrongSeqs: Int, nextSeq: Int = 10): List<Int?> {
        exists(race(nextSeq = nextSeq))
        `when`(raceRepo.markFinished(anyValue(), ArgumentMatchers.anyLong()))
            .thenReturn(finished(nextSeq - wrongSeqs.size, wrongSeqs.size, wrongSeqs.toList()))
        return finish(190_000).answerKey
    }

    @Test
    fun `a finish with no wrong answer sends no key`() {
        assertEquals(List(10) { null }, keyAfterWrong())
    }

    @Test
    fun `a finish sends the key of exactly the wrong numbers`() {
        assertEquals(listOf(null, null, 2, null, null, null, null, 3, null, null), keyAfterWrong(2, 7))
    }

    @Test
    fun `a finish sends the key of the first four wrong numbers only`() {
        assertEquals(listOf(0, 1, null, null, 0, 1, null, null, null, null), keyAfterWrong(0, 1, 4, 5, 6, 9))
    }

    @Test
    fun `a number never answered has no key and the key keeps the deck's length`() {
        // Questions 0 to 3 answered, 1 and 3 wrong; 4 to 9 never reached.
        val key = keyAfterWrong(1, 3, nextSeq = 4)

        assertEquals(10, key.size)
        assertEquals(listOf(null, 1, null, 3) + List(6) { null }, key)
    }

    @Test
    fun `a second finish of the same race writes no second result`() {
        // Already finished when read.
        exists(race(finishedAt = System.currentTimeMillis()))
        val first = assertThrows(ResponseStatusException::class.java) { finish(190_000) }
        assertEquals(HttpStatus.CONFLICT, first.statusCode)

        // Two finishes at once: both read it open, only one update finishes it.
        exists(race())
        `when`(raceRepo.markFinished(anyValue(), ArgumentMatchers.anyLong())).thenReturn(null)
        val second = assertThrows(ResponseStatusException::class.java) { finish(190_000) }
        assertEquals("This race is already finished.", second.reason)

        verify(raceResultRepo, never()).save(anyValue<RaceResult>())
    }

    @Test
    fun `race settings of zero or below are refused`() {
        fun props(laps: Int = 3, lap: Double = 2641.0, speed: Double = 44.0, mul: Double = 1.7) =
            RaceProperties(laps = laps, lapLength = lap, topSpeed = speed, boostSeconds = 5.0, doubleMultiplier = mul, maxQuestions = 48, gold = gold, items = testItems, draw = testDraw)

        props()
        assertThrows(IllegalArgumentException::class.java) { props(laps = 0) }
        assertThrows(IllegalArgumentException::class.java) { props(lap = -1.0) }
        assertThrows(IllegalArgumentException::class.java) { props(speed = 0.0) }
        assertThrows(IllegalArgumentException::class.java) { props(mul = 0.0) }
    }
    // ---- gold ----

    @Test
    fun `the gold curve pays 10 up to 4 s, then falls in a line to 5 at the end of the countdown`() {
        assertEquals(listOf(10, 10, 9, 8, 5), listOf(0, 4000, 5000, 7000, 10000).map { gold.forAnswer(it) })
    }

    @Test
    fun `no time, a negative time or one past the countdown pays the least`() {
        assertEquals(listOf(5, 5, 5), listOf(null, -1, 10001).map { gold.forAnswer(it) })
    }

    @Test
    fun `an answer turns its time into gold before the one statement`() {
        `when`(raceRepo.answer("rce_1", "usr_student", "crs_1", 0, 2, 9)).thenReturn(verdict(true, 1, 0))

        val reply = service.answer("crs_1", "rce_1", "usr_student", AnswerRequest(0, 2, elapsedMs = 5000)).block()!!

        assertEquals(true, reply.correct)
        verify(raceRepo, never()).findByIdAndUserId(anyValue(), anyValue())
    }

    @Test
    fun `a finish locks the wallet, pays the race's gold from its finishing update and adds it to the wallet`() {
        exists(race(right = 10, wrong = 4))
        `when`(raceRepo.markFinished(anyValue(), ArgumentMatchers.anyLong())).thenReturn(finished(11, 5, gold = 97))
        `when`(raceResultRepo.countByUserIdAndCourseIdAndCreatedAtGreaterThanEqual(anyValue(), anyValue(), ArgumentMatchers.anyLong()))
            .thenReturn(4L)

        val result = finish(150_000)

        assertEquals(97, result.gold)
        assertFalse(result.goldLimitReached)
        val order = org.mockito.Mockito.inOrder(raceWalletRepo, raceRepo)
        order.verify(raceWalletRepo).lock(anyValue(), anyValue(), ArgumentMatchers.anyLong())
        order.verify(raceRepo).markFinished(anyValue(), ArgumentMatchers.anyLong())
        order.verify(raceWalletRepo).add(anyValue(), anyValue(), ArgumentMatchers.eq(97), ArgumentMatchers.anyLong())
    }

    @Test
    fun `a finish after five today pays nothing and says so`() {
        exists(race(right = 10))
        `when`(raceRepo.markFinished(anyValue(), ArgumentMatchers.anyLong())).thenReturn(finished(10, 0, gold = 100))
        `when`(raceResultRepo.countByUserIdAndCourseIdAndCreatedAtGreaterThanEqual(anyValue(), anyValue(), ArgumentMatchers.anyLong()))
            .thenReturn(5L)

        val result = finish(150_000)

        assertEquals(0, result.gold)
        assertTrue(result.goldLimitReached)
        verify(raceWalletRepo, never()).add(anyValue(), anyValue(), ArgumentMatchers.anyInt(), ArgumentMatchers.anyLong())
    }

    @Test
    fun `a finish pays at most the most per race`() {
        exists(race(right = 10))
        `when`(raceRepo.markFinished(anyValue(), ArgumentMatchers.anyLong())).thenReturn(finished(10, 0, gold = 480))

        assertEquals(240, finish(150_000).gold)
    }

    @Test
    fun `the day starts at midnight Vietnam time`() {
        // 2026-11-18 16:59:59.999 UTC is 23:59:59.999 in Vietnam; 17:00 UTC is the next day there.
        val lastMs = java.time.Instant.parse("2026-11-18T16:59:59.999Z").toEpochMilli()
        assertEquals(java.time.Instant.parse("2026-11-17T17:00:00Z").toEpochMilli(), gold.dayStartMs(lastMs))
        assertEquals(lastMs + 1, gold.dayStartMs(lastMs + 1))
    }

    // 23:59:59.999 in Vietnam before the wallet lock, 00:00:00.001 of 2026-11-19 there once it is held.
    private val beforeLock = java.time.Instant.parse("2026-11-18T16:59:59.999Z")
    private val afterLock = java.time.Instant.parse("2026-11-18T17:00:00.001Z")
    private val newDay = java.time.Instant.parse("2026-11-18T17:00:00Z").toEpochMilli()

    /** Finishes a race over the lock at midnight, with [today] results counted from the new day's midnight. */
    private fun finishAcrossMidnight(today: Long): com.example.lib4gz.race.model.payload.RaceResultResponse {
        exists(race(right = 10, startedAt = beforeLock.toEpochMilli() - 600_000))
        `when`(raceRepo.markFinished(anyValue(), ArgumentMatchers.anyLong())).thenReturn(finished(10, 0, gold = 100))
        `when`(raceResultRepo.countByUserIdAndCourseIdAndCreatedAtGreaterThanEqual("usr_student", "crs_1", newDay))
            .thenReturn(today)
        return service(Readings(beforeLock.toEpochMilli(), afterLock.toEpochMilli()))
            .finishRace("crs_1", "rce_1", "usr_student", FinishRaceRequest(150_000)).block()!!
    }

    @Test
    fun `a finish that takes the wallet lock after midnight counts and is dated in the new day`() {
        val result = finishAcrossMidnight(today = 4)

        verify(raceResultRepo).countByUserIdAndCourseIdAndCreatedAtGreaterThanEqual("usr_student", "crs_1", newDay)
        verify(raceRepo).markFinished("rce_1", afterLock.toEpochMilli())
        assertEquals(afterLock.toEpochMilli(), result.createdAt)
        verify(raceWalletRepo).lock("usr_student", "crs_1", beforeLock.toEpochMilli())
        verify(raceWalletRepo).add("usr_student", "crs_1", 100, afterLock.toEpochMilli())
        assertEquals(100, result.gold)
        assertFalse(result.goldLimitReached)
    }

    @Test
    fun `a finish that takes the wallet lock after midnight with five counted for the new day pays nothing`() {
        val result = finishAcrossMidnight(today = 5)

        assertEquals(0, result.gold)
        assertTrue(result.goldLimitReached)
        assertEquals(afterLock.toEpochMilli(), result.createdAt)
        verify(raceWalletRepo, never()).add(anyValue(), anyValue(), ArgumentMatchers.anyInt(), ArgumentMatchers.anyLong())
    }

    // ---- the wallet and the look ----

    private fun counters(character: DrawCounters = DrawCounters(), kart: DrawCounters = DrawCounters()) {
        `when`(raceGarageRepo.allCounters("usr_student", "crs_1")).thenReturn(
            mapOf(RaceProperties.Item.Kind.CHARACTER to character, RaceProperties.Item.Kind.KART to kart)
        )
    }

    @Test
    fun `the wallet with no rows is 0 gold, no look, the seven starters and fresh guarantees`() {
        counters()

        val wallet = service.wallet("crs_1", "usr_student").block()!!

        assertEquals(0, wallet.gold)
        assertNull(wallet.look)
        assertEquals(listOf("chr_bolt", "chr_nova", "chr_pip", "chr_rex", "krt_classic", "krt_rocket", "krt_tank"), wallet.owned)
        assertEquals(WalletDraws(DrawGuarantees(10, 90), DrawGuarantees(10, 90)), wallet.draws)
    }

    @Test
    fun `the wallet carries the balance, the look, the items drawn in this course and each tab's guarantees`() {
        `when`(raceWalletRepo.balance("usr_student", "crs_1")).thenReturn(135)
        `when`(raceGarageRepo.look("usr_student", "crs_1")).thenReturn(RaceLook("chr_nova", "krt_rocket"))
        // An id the settings no longer list is left out.
        `when`(raceDrawRepo.owned("usr_student", "crs_1")).thenReturn(setOf("krt_boneshaker", "chr_ace", "chr_gone"))
        counters(character = DrawCounters(sinceRare = 0, sinceLegendary = 25), kart = DrawCounters(sinceRare = 9, sinceLegendary = 9))

        val wallet = service.wallet("crs_1", "usr_student").block()!!

        assertEquals(135, wallet.gold)
        assertEquals(RaceLook("chr_nova", "krt_rocket"), wallet.look)
        assertEquals(
            listOf("chr_bolt", "chr_nova", "chr_pip", "chr_rex", "krt_classic", "krt_rocket", "krt_tank", "chr_ace", "krt_boneshaker"),
            wallet.owned
        )
        assertEquals(WalletDraws(DrawGuarantees(10, 65), DrawGuarantees(1, 81)), wallet.draws)
    }

    @Test
    fun `the wallet and the look are refused to someone not enrolled, and a missing course is not found`() {
        val wallet = assertThrows(UnauthorizedException::class.java) { service.wallet("crs_1", "usr_stranger").block() }
        val look = assertThrows(UnauthorizedException::class.java) {
            service.saveLook("crs_1", "usr_stranger", SaveLookRequest("chr_bolt", "krt_classic")).block()
        }
        assertThrows(ResourceNotFoundException::class.java) { service.wallet("crs_gone", "usr_student").block() }

        assertEquals("You need an active enrollment in this course to race", wallet.message)
        assertEquals("You need an active enrollment in this course to race", look.message)
        verifyNoInteractions(raceWalletRepo, raceGarageRepo)
    }

    @Test
    fun `a starter look is saved through the one statement and the stored look comes back`() {
        val service = service(Readings(1_795_000_000_123))
        `when`(raceGarageRepo.saveLook("usr_student", "crs_1", RaceLook("chr_pip", "krt_tank"), 1_795_000_000_123))
            .thenReturn(RaceLook("chr_pip", "krt_tank"))

        val saved = service.saveLook("crs_1", "usr_student", SaveLookRequest("chr_pip", "krt_tank")).block()!!

        assertEquals(RaceLook("chr_pip", "krt_tank"), saved)
        verify(raceGarageRepo).saveLook("usr_student", "crs_1", RaceLook("chr_pip", "krt_tank"), 1_795_000_000_123)
    }

    @Test
    fun `a badly shaped look, a look that is not a starter, and ids of the wrong kind are refused`() {
        fun refused(characterId: String?, kartId: String?): String =
            assertThrows(BadRequestException::class.java) {
                service.saveLook("crs_1", "usr_student", SaveLookRequest(characterId, kartId)).block()
            }.message!!

        assertEquals("Choose a character and a kart.", refused(null, "krt_classic"))
        assertEquals("Choose a character and a kart.", refused("chr_bolt", null))
        assertEquals("Choose a character and a kart.", refused(" ", "krt_classic"))
        assertEquals("That character is not one of yours.", refused("chr_bones", "krt_classic"))
        assertEquals("That kart is not one of yours.", refused("chr_bolt", "krt_boneshaker"))
        assertEquals("That character is not one of yours.", refused("krt_classic", "krt_classic"))
        assertEquals("That kart is not one of yours.", refused("chr_bolt", "chr_nova"))
        assertEquals("That character is not one of yours.", refused("chr_nobody", "krt_classic"))
        // Owned, but of the other kind.
        `when`(raceDrawRepo.owns("usr_student", "crs_1", "krt_tubby")).thenReturn(true)
        assertEquals("That character is not one of yours.", refused("krt_tubby", "krt_classic"))
        verifyNoInteractions(raceGarageRepo)
    }

    @Test
    fun `a drawn item owned in this course may be saved, and a starter needs no look-up`() {
        `when`(raceDrawRepo.owns("usr_student", "crs_1", "chr_bones")).thenReturn(true)
        `when`(raceGarageRepo.saveLook(anyValue(), anyValue(), anyValue(), ArgumentMatchers.anyLong())).thenAnswer { it.arguments[2] }

        val saved = service.saveLook("crs_1", "usr_student", SaveLookRequest("chr_bones", "krt_tank")).block()!!

        assertEquals(RaceLook("chr_bones", "krt_tank"), saved)
        verify(raceDrawRepo).owns("usr_student", "crs_1", "chr_bones")
        verify(raceDrawRepo, never()).owns("usr_student", "crs_1", "krt_tank")
    }

    // ---- Lucky Draw ----

    @Test
    fun `a draw with a bad tab, a bad count or from someone not enrolled touches nothing`() {
        fun refused(kind: String?, count: Int?, user: String = "usr_student"): Throwable =
            assertThrows(RuntimeException::class.java) { service.draw("crs_1", user, DrawRequest(kind, count)).block() }

        assertEquals("Choose the Character tab or the Kart tab to draw from.", refused(null, 1).message)
        assertEquals("Choose the Character tab or the Kart tab to draw from.", refused("CHARACTER", 1).message)
        assertEquals("Choose the Character tab or the Kart tab to draw from.", refused("legendary", 1).message)
        assertEquals("You can draw 1 or 10 at a time.", refused("kart", null).message)
        assertEquals("You can draw 1 or 10 at a time.", refused("kart", 2).message)
        assertEquals("You can draw 1 or 10 at a time.", refused("kart", 0).message)
        assertTrue(refused("kart", 1, user = "usr_stranger") is UnauthorizedException)

        verifyNoInteractions(raceWalletRepo, raceGarageRepo, raceDrawRepo)
    }

    @Test
    fun `a draw with too little gold says so and writes nothing`() {
        `when`(raceWalletRepo.lock(anyValue(), anyValue(), ArgumentMatchers.anyLong())).thenReturn(899)

        val e = assertThrows(BadRequestException::class.java) {
            service.draw("crs_1", "usr_student", DrawRequest("kart", 10)).block()
        }

        assertEquals("You need 900 gold for this draw and have 899.", e.message)
        verify(raceWalletRepo, never()).add(anyValue(), anyValue(), ArgumentMatchers.anyInt(), ArgumentMatchers.anyLong())
        verifyNoInteractions(raceGarageRepo, raceDrawRepo)
    }

    @Test
    fun `an item id listed twice in the settings is refused`() {
        val twice = testItems + RaceProperties.Item("chr_bolt", RaceProperties.Item.Kind.KART, RaceProperties.Item.Tier.STARTER)
        assertThrows(IllegalArgumentException::class.java) {
            RaceProperties(laps = 3, lapLength = 2641.0, topSpeed = 44.0, boostSeconds = 5.0, doubleMultiplier = 1.7, maxQuestions = 48, gold = gold, items = twice, draw = testDraw)
        }
    }

    @Test
    fun `gold settings out of order are refused`() {
        fun g(max: Int = 10, min: Int = 5, full: Int = 4000, countdown: Int = 10000) =
            RaceProperties.Gold(max, min, full, countdown, 240, 5, java.time.ZoneId.of("Asia/Ho_Chi_Minh"))

        g()
        assertThrows(IllegalArgumentException::class.java) { g(min = 11) }
        assertThrows(IllegalArgumentException::class.java) { g(full = 10000) }
    }
}

/** A clock that gives [readings], in epoch ms, in turn, one per call, and refuses a call past the last. Also used by `RaceDatabaseTest`. */
internal class Readings(vararg readings: Long) : java.time.Clock() {
    private val left = ArrayDeque(readings.toList())
    @Synchronized
    override fun instant(): java.time.Instant =
        java.time.Instant.ofEpochMilli(left.removeFirstOrNull() ?: error("The clock was read more times than expected"))
    override fun millis(): Long = instant().toEpochMilli()
    override fun getZone(): java.time.ZoneId = java.time.ZoneOffset.UTC
    override fun withZone(zone: java.time.ZoneId?): java.time.Clock = this
}
