package com.example.lib4gz.exercise.service

import com.example.lib4gz.common.notification.NotifierService
import com.example.lib4gz.auth.model.entity.User
import com.example.lib4gz.auth.repo.UserRepo
import com.example.lib4gz.auth.service.passThroughTransactionTemplate
import com.example.lib4gz.common.exception.BadRequestException
import com.example.lib4gz.common.exception.ResourceNotFoundException
import com.example.lib4gz.common.exception.UnauthorizedException
import com.example.lib4gz.common.paging.Cursor
import com.example.lib4gz.courses.model.entity.Course
import com.example.lib4gz.courses.model.entity.Enrollment
import com.example.lib4gz.courses.model.entity.EnrollmentRole
import com.example.lib4gz.courses.model.entity.EnrollmentStatus
import com.example.lib4gz.courses.model.entity.Lesson
import com.example.lib4gz.courses.model.entity.Module
import com.example.lib4gz.courses.model.mapper.EnrollmentMapper
import com.example.lib4gz.courses.repo.CourseRepo
import com.example.lib4gz.courses.repo.EnrollmentRepo
import com.example.lib4gz.courses.repo.LessonCourseAuthView
import com.example.lib4gz.courses.repo.LessonRepo
import com.example.lib4gz.courses.service.EnrollmentServiceImpl
import com.example.lib4gz.exercise.model.entity.Exercise
import com.example.lib4gz.exercise.model.entity.ExerciseType
import com.example.lib4gz.exercise.model.entity.Question
import com.example.lib4gz.exercise.model.entity.StudentAnswer
import com.example.lib4gz.exercise.model.entity.Submission
import com.example.lib4gz.exercise.model.entity.SubmissionStatus
import com.example.lib4gz.exercise.model.mapper.LessonReviewMapper
import com.example.lib4gz.exercise.model.mapper.QuestionMapper
import com.example.lib4gz.exercise.model.mapper.SubmissionMapper
import com.example.lib4gz.exercise.repo.ChoiceCountRow
import com.example.lib4gz.exercise.repo.ExerciseRepo
import com.example.lib4gz.exercise.repo.LessonReviewRepo
import com.example.lib4gz.exercise.repo.QuestionAnswerRow
import com.example.lib4gz.exercise.repo.QuestionCountsRow
import com.example.lib4gz.exercise.repo.QuestionRepo
import com.example.lib4gz.exercise.repo.ReviewLessonRow
import com.example.lib4gz.exercise.repo.ReviewQuestionRef
import com.example.lib4gz.exercise.repo.ReviewQueueRow
import com.example.lib4gz.exercise.repo.ReviewReadRepo
import com.example.lib4gz.exercise.repo.StudentAnswerRepo
import com.example.lib4gz.exercise.repo.StudentKey
import com.example.lib4gz.exercise.repo.StudentWorkRow
import com.example.lib4gz.exercise.repo.SubmissionRepo
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.mockito.ArgumentMatchers.any
import org.mockito.Mockito.mock
import org.mockito.Mockito.mockingDetails
import org.mockito.Mockito.never
import org.mockito.Mockito.verify
import org.mockito.Mockito.verifyNoInteractions
import org.mockito.Mockito.`when`
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.TransactionDefinition
import org.springframework.transaction.TransactionStatus
import java.util.Optional

/**
 * Who may read students' work, against mocked repositories: each read, for each kind of caller. Who is a
 * teacher is decided by the real enrolment service. What the counts count is in `ReviewReadDatabaseTest`.
 */
class ReviewReadServiceImplTest {

    private val reviewReadRepo = mock(ReviewReadRepo::class.java)
    private val courseRepo = mock(CourseRepo::class.java)
    private val lessonRepo = mock(LessonRepo::class.java)
    private val enrollmentRepo = mock(EnrollmentRepo::class.java)
    private val exerciseRepo = mock(ExerciseRepo::class.java)
    private val questionRepo = mock(QuestionRepo::class.java)
    private val submissionRepo = mock(SubmissionRepo::class.java)
    private val studentAnswerRepo = mock(StudentAnswerRepo::class.java)
    private val lessonReviewRepo = mock(LessonReviewRepo::class.java)
    private val attachmentReader = mock(AttachmentReader::class.java)
    private val transactionManager = mock(PlatformTransactionManager::class.java)

    private val service = ReviewReadServiceImpl(
        reviewReadRepo, courseRepo, lessonRepo, enrollmentRepo, exerciseRepo, questionRepo, submissionRepo,
        studentAnswerRepo, lessonReviewRepo, attachmentReader,
        EnrollmentServiceImpl(
            enrollmentRepo, courseRepo, mock(UserRepo::class.java), EnrollmentMapper(), passThroughTransactionTemplate(),
            mock(NotifierService::class.java)
        ),
        QuestionMapper(), SubmissionMapper(), LessonReviewMapper(), transactionManager
    )

    private val creator = user("usr_creator")
    private val course = Course(id = "crs_1", title = "C", createdBy = creator)
    private val lesson = Lesson(
        id = "les_1", module = Module(id = "mod_1", course = course, title = "M", orderIndex = 0), title = "L", orderIndex = 0
    )
    private val exercise = Exercise(
        id = "exc_1", lesson = lesson, title = "E", type = ExerciseType.MULTIPLE_CHOICE, orderIndex = 0
    )
    private val question = Question(
        id = "qst_1", exerciseId = "exc_1", content = "Q", orderIndex = 0,
        meta = mapOf("options" to listOf(mapOf("text" to "a", "isCorrect" to true)))
    )
    private val learner = user("usr_learner")

    private fun user(id: String) = User(id = id, email = "$id@x.com", username = id, name = "Name $id")

    private fun enrolled(user: User, role: EnrollmentRole) {
        val enrollment = Enrollment(course = course, user = user, role = role, status = EnrollmentStatus.ACTIVE)
        `when`(enrollmentRepo.findActiveEnrollment("crs_1", user.id)).thenReturn(enrollment)
    }

    private fun work(status: SubmissionStatus) {
        val submission = Submission(id = "sub_1", exercise = exercise, user = learner, status = status)
        `when`(submissionRepo.findByExercise_IdInAndUser_Id(listOf("exc_1"), "usr_learner")).thenReturn(listOf(submission))
        `when`(studentAnswerRepo.findBySubmissionIdInOrderedFetchQuestion(listOf("sub_1")))
            .thenReturn(listOf(StudentAnswer(id = "ans_1", question = question, submission = submission, answer = "a")))
    }

    @BeforeEach
    fun stubs() {
        `when`(transactionManager.getTransaction(any())).thenReturn(mock(TransactionStatus::class.java))
        `when`(courseRepo.findById("crs_1")).thenReturn(Optional.of(course))
        `when`(lessonRepo.findCourseAuthByLessonId("les_1")).thenReturn(LessonCourseAuthView("crs_1", "usr_creator"))
        enrolled(user("usr_teacher"), EnrollmentRole.TEACHER)
        enrolled(learner, EnrollmentRole.LEARNER)
        enrolled(user("usr_other"), EnrollmentRole.LEARNER)
        `when`(exerciseRepo.findByLesson_IdOrderByOrderIndexAscCreatedAtAsc("les_1")).thenReturn(listOf(exercise))
        `when`(questionRepo.findByExerciseIdInOrderByOrderIndexAsc(listOf("exc_1"))).thenReturn(listOf(question))
        `when`(reviewReadRepo.findQueue("les_1", StudentKey("Name usr_learner", "usr_learner")))
            .thenReturn(ReviewQueueRow(3, "usr_a", "usr_b"))
        `when`(reviewReadRepo.findQuestion("qst_1")).thenReturn(ReviewQuestionRef("les_1", "Q"))
        work(SubmissionStatus.SUBMITTED)
    }

    private fun lessons(by: String, courseId: String = "crs_1") = service.getLessons(courseId, by).block()!!

    private fun page(
        by: String = "usr_teacher", list: String? = "toReview", limit: String? = null, cursor: String? = null,
        lessonId: String = "les_1"
    ) = service.pageStudents(lessonId, by, list, limit, cursor).block()!!

    private fun student(by: String = "usr_teacher", id: String = "usr_learner", lessonId: String = "les_1") =
        service.getStudent(lessonId, id, by).block()!!

    private fun questions(by: String = "usr_teacher", lessonId: String = "les_1") = service.getQuestions(lessonId, by).block()!!

    private fun answers(
        by: String = "usr_teacher", limit: String? = null, cursor: String? = null, questionId: String = "qst_1"
    ) = service.pageAnswers(questionId, by, limit, cursor).block()!!

    /** Finding a question's lesson is not reading a student's work. */
    private fun nothingOfStudentsWasRead() {
        verifyNoInteractions(exerciseRepo, questionRepo, submissionRepo, studentAnswerRepo, lessonReviewRepo, attachmentReader)
        assertEquals(emptyList<String>(), mockingDetails(reviewReadRepo).invocations.map { it.method.name }.filter { it != "findQuestion" })
    }

    /** A removed or pending member, a stranger and another course's teacher have no active enrolment here. */
    private val notTeachers = listOf("usr_learner", "usr_other", "usr_removed", "usr_pending", "usr_stranger", "usr_elsewhere")

    private fun assertOnlyTeachers(read: (String) -> Any) {
        notTeachers.forEach { caller ->
            val refusal = assertThrows(UnauthorizedException::class.java, { read(caller) }, caller)
            assertEquals("Only teachers can review students' work", refusal.message)
        }
        nothingOfStudentsWasRead()
        listOf("usr_teacher", "usr_creator").forEach { read(it) }
    }

    @Test
    fun `only a teacher reads the lessons`() = assertOnlyTeachers { lessons(it) }

    @Test
    fun `only a teacher reads the students, and a bad list or cursor tells nobody else anything`() {
        listOf<(String) -> Any>(
            { page(it, list = "all") }, { page(it, list = null) }, { page(it, cursor = "bad") }
        ).forEach { read -> notTeachers.forEach { assertThrows(UnauthorizedException::class.java) { read(it) } } }
        assertOnlyTeachers { page(it) }
    }

    @Test
    fun `only a teacher reads one student, and nobody else learns who is a student`() {
        notTeachers.forEach { assertThrows(UnauthorizedException::class.java) { student(it, id = "usr_nobody") } }
        verify(enrollmentRepo, never()).findActiveEnrollment("crs_1", "usr_nobody")
        assertOnlyTeachers { student(it) }
    }

    @Test
    fun `only a teacher reads the questions`() = assertOnlyTeachers { questions(it) }

    @Test
    fun `only a teacher reads a question's answers, and a bad cursor tells nobody else anything`() {
        notTeachers.forEach { assertThrows(UnauthorizedException::class.java) { answers(it, cursor = "bad") } }
        assertOnlyTeachers { answers(it) }
    }

    @Test
    fun `an unknown course, lesson or question is not found, whoever asks`() {
        (notTeachers + "usr_teacher").forEach { caller ->
            assertThrows(ResourceNotFoundException::class.java) { questions(caller, "les_x") }
            assertThrows(ResourceNotFoundException::class.java) { answers(caller, questionId = "qst_x") }
        }
        `when`(reviewReadRepo.findQuestion("qst_2")).thenReturn(ReviewQuestionRef("les_hidden", "Q"))
        assertThrows(ResourceNotFoundException::class.java) { answers(questionId = "qst_2") }
        assertThrows(ResourceNotFoundException::class.java) { lessons("usr_teacher", "crs_x") }
        assertThrows(ResourceNotFoundException::class.java) { page(lessonId = "les_x") }
        assertThrows(ResourceNotFoundException::class.java) { student(lessonId = "les_x") }
        nothingOfStudentsWasRead()
    }

    @Test
    fun `the lessons add up, and those who did not hand in are the rest of the course`() {
        `when`(reviewReadRepo.findLessons("crs_1")).thenReturn(
            listOf(ReviewLessonRow("les_1", "L", "M", 5, 2, 9), ReviewLessonRow("les_2", "L2", "M", 9, 4, 9))
        )
        val read = lessons("usr_teacher")
        assertEquals(6, read.toReview)
        assertEquals(listOf(4, 0), read.lessons.map { it.notHandedIn })
    }

    @Test
    fun `a page asks for one row more, starts after the cursor and ends with the last row's`() {
        val rows = listOf("a", "b", "c").map { StudentWorkRow("usr_$it", "N $it", "$it@x.com", null, 1, 2, 3, 4, 5, 6) }
        `when`(reviewReadRepo.findStudentPage("les_1", false, StudentKey("N. é", "usr_0"), 3)).thenReturn(rows)

        val read = page(list = "reviewed", limit = "2", cursor = Cursor.encode("N. é", "usr_0"))

        assertEquals(listOf("usr_a", "usr_b"), read.items.map { it.user.id })
        assertEquals(listOf("N b", "usr_b"), Cursor.decode(read.nextCursor, 2))
    }

    @Test
    fun `the tally follows the trimmed options in order, and only a multiple-choice exercise has one`() {
        val options = listOf(" b ", "a", "b", "", null).map { mapOf("text" to it, "isCorrect" to (it == "a")) } + "c" + mapOf("x" to 1)
        val choice = Question(id = "qst_1", exerciseId = "exc_1", content = "Q", orderIndex = 0, meta = mapOf("options" to options))
        val bare = Question(id = "qst_2", exerciseId = "exc_1", content = "Q", orderIndex = 1)
        val text = Exercise(id = "exc_2", lesson = lesson, title = "T", type = ExerciseType.TEXT_ANSWER, orderIndex = 1)
        val written = Question(id = "qst_3", exerciseId = "exc_2", content = "Q", orderIndex = 0, meta = mapOf("options" to options))
        `when`(exerciseRepo.findByLesson_IdOrderByOrderIndexAscCreatedAtAsc("les_1")).thenReturn(listOf(exercise, text))
        `when`(questionRepo.findByExerciseIdInOrderByOrderIndexAsc(listOf("exc_1", "exc_2"))).thenReturn(listOf(choice, written, bare))
        `when`(reviewReadRepo.countByQuestion("les_1")).thenReturn(listOf(QuestionCountsRow("qst_1", 6, 2, 1)))
        `when`(reviewReadRepo.countChoices("les_1", setOf("b", "a")))
            .thenReturn(listOf(ChoiceCountRow("qst_1", "b", 4), ChoiceCountRow("qst_3", "a", 9)))

        val read = questions().exercises

        assertEquals(listOf("exc_1", "exc_2"), read.map { it.id })
        assertEquals(listOf(listOf("qst_1", "qst_2"), listOf("qst_3")), read.map { e -> e.questions.map { it.question.id } })
        val (first, second) = read[0].questions
        assertEquals(listOf(6, 2, 1), listOf(first.answers, first.toMark, first.comments))
        assertEquals(listOf("b" to 4, "a" to 0), first.tally!!.map { it.text to it.count })
        assertEquals(choice.meta, first.question.meta)
        assertEquals(listOf(0, 0, 0), listOf(second.answers, second.toMark, second.comments))
        assertEquals(emptyList<Any>(), second.tally)
        assertNull(read[1].questions.single().tally)
    }

    @Test
    fun `a page of answers asks for one row more, starts after the cursor, and asks once for its photos`() {
        val rows = listOf("a", "b", "c").map {
            QuestionAnswerRow("usr_$it", "N $it", "$it@x.com", null, "sub_$it", "ans_$it", "x", null, null, null, 1, 2, 3)
        }
        `when`(reviewReadRepo.findAnswerPage("qst_1", StudentKey("N. é", "usr_0"), 3)).thenReturn(rows)

        val read = answers(limit = "2", cursor = Cursor.encode("N. é", "usr_0"))

        assertEquals(listOf("usr_a", "usr_b"), read.items.map { it.user.id })
        assertEquals(listOf("N b", "usr_b"), Cursor.decode(read.nextCursor, 2))
        assertEquals(listOf("sub_a", "sub_b"), mockingDetails(attachmentReader).invocations.single().arguments[0])
        listOf("bad", Cursor.encode("one part")).forEach {
            assertThrows(BadRequestException::class.java) { answers(cursor = it) }
        }
    }

    @Test
    fun `a list that is neither, or a bad cursor, is refused`() {
        listOf(null, "", "all", "TOREVIEW").forEach { assertThrows(BadRequestException::class.java) { page(list = it) } }
        listOf("bad", Cursor.encode("one part")).forEach {
            assertThrows(BadRequestException::class.java) { page(cursor = it) }
        }
        verifyNoInteractions(reviewReadRepo)
    }

    @Test
    fun `a teacher gets the student's work with the right option and the neighbours`() {
        val read = student()
        assertEquals(listOf(3, "usr_a", "usr_b"), listOf(read.toReview, read.previousUserId, read.nextUserId))
        assertNull(read.review)
        assertEquals(question.meta, read.exercises.single().questions.single().meta)
        assertEquals(listOf("ans_1"), read.exercises.single().submission!!.answers!!.map { it.id })
        assertEquals(1, mockingDetails(attachmentReader).invocations.size)
    }

    @Test
    fun `work not handed in, and a person who is not a student, are not found`() {
        listOf(SubmissionStatus.DRAFT, SubmissionStatus.NEEDS_REVISION).forEach {
            work(it)
            assertEquals(
                "This student has handed in nothing in this lesson.",
                assertThrows(ResourceNotFoundException::class.java) { student() }.message
            )
        }
        listOf("usr_removed", "usr_teacher").forEach { id ->
            assertEquals(
                "This person is not a student of this course.",
                assertThrows(ResourceNotFoundException::class.java) { student(by = "usr_creator", id = id) }.message
            )
        }
        verifyNoInteractions(studentAnswerRepo, attachmentReader, lessonReviewRepo, reviewReadRepo)
    }

    @Test
    fun `every read runs in one read-only transaction`() {
        listOf({ lessons("usr_teacher") }, { page() }, { student() }, { questions() }, { answers() }).forEach { it() }
        val opened = mockingDetails(transactionManager).invocations
            .filter { it.method.name == "getTransaction" }.map { it.arguments[0] as TransactionDefinition }
        assertEquals(5, opened.size)
        assertTrue(opened.all { it.isReadOnly })
        listOf(2, 3).forEach { assertEquals(TransactionDefinition.ISOLATION_REPEATABLE_READ, opened[it].isolationLevel) }
    }
}
