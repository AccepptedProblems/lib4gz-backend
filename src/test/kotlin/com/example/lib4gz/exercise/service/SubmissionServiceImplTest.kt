package com.example.lib4gz.exercise.service

import com.example.lib4gz.auth.model.entity.User
import com.example.lib4gz.auth.repo.UserRepo
import com.example.lib4gz.auth.service.MarkingTransactionManager
import com.example.lib4gz.auth.service.RecordingNotifier
import com.example.lib4gz.auth.service.anyValue
import com.example.lib4gz.common.exception.BadRequestException
import com.example.lib4gz.common.exception.ResourceNotFoundException
import com.example.lib4gz.common.exception.UnauthorizedException
import com.example.lib4gz.common.freshness.FreshnessEntityListener
import com.example.lib4gz.courses.model.entity.Course
import com.example.lib4gz.courses.model.entity.Lesson
import com.example.lib4gz.courses.model.entity.Module
import com.example.lib4gz.courses.service.EnrollmentService
import com.example.lib4gz.exercise.model.entity.AnswerMark
import com.example.lib4gz.exercise.model.entity.Exercise
import com.example.lib4gz.exercise.model.entity.ExerciseType
import com.example.lib4gz.exercise.model.entity.MarkSource
import com.example.lib4gz.exercise.model.entity.Question
import com.example.lib4gz.exercise.model.entity.StudentAnswer
import com.example.lib4gz.exercise.model.entity.Submission
import com.example.lib4gz.exercise.model.entity.SubmissionStatus
import com.example.lib4gz.exercise.model.mapper.SubmissionMapper
import com.example.lib4gz.exercise.model.payload.AnswerRequest
import com.example.lib4gz.exercise.model.payload.CreateSubmissionRequest
import com.example.lib4gz.exercise.model.payload.MarkRequest
import com.example.lib4gz.exercise.repo.ExerciseRepo
import com.example.lib4gz.exercise.repo.ExerciseTitlesRow
import com.example.lib4gz.exercise.repo.QuestionRepo
import com.example.lib4gz.exercise.repo.StudentAnswerRepo
import com.example.lib4gz.exercise.repo.SubmissionOwnerRow
import com.example.lib4gz.exercise.repo.SubmissionRepo
import jakarta.persistence.EntityManager
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.mockito.ArgumentMatchers.anyString
import org.mockito.InOrder
import org.mockito.Mockito.clearInvocations
import org.mockito.Mockito.inOrder
import org.mockito.Mockito.mock
import org.mockito.Mockito.mockingDetails
import org.mockito.Mockito.never
import org.mockito.Mockito.times
import org.mockito.Mockito.verify
import org.mockito.Mockito.verifyNoInteractions
import org.mockito.Mockito.`when`
import org.springframework.aop.framework.ProxyFactory
import org.springframework.transaction.TransactionManager
import org.springframework.transaction.annotation.AnnotationTransactionAttributeSource
import org.springframework.transaction.interceptor.TransactionInterceptor
import org.springframework.transaction.support.TransactionTemplate
import java.util.Optional
import org.springframework.http.HttpStatus
import org.springframework.web.server.ResponseStatusException
import com.example.lib4gz.common.storage.ObjectStorage
import com.example.lib4gz.exercise.model.entity.AttachmentKind
import com.example.lib4gz.exercise.model.entity.AttachmentStatus
import com.example.lib4gz.exercise.model.mapper.AttachmentMapper
import com.example.lib4gz.exercise.repo.AttachmentRow
import com.example.lib4gz.exercise.repo.SubmissionAttachmentRepo
import java.time.Duration

/**
 * Saving answers, the hand-in, the teacher's mark and comment, against mocked repositories and a mocked entity manager.
 * What is counted is calls on those mocks, not SQL: the commit's dirty check and Hibernate's own loads are not seen.
 */
class SubmissionServiceImplTest {

    private val submissionRepo = mock(SubmissionRepo::class.java)
    private val studentAnswerRepo = mock(StudentAnswerRepo::class.java)
    private val exerciseRepo = mock(ExerciseRepo::class.java)
    private val questionRepo = mock(QuestionRepo::class.java)
    private val userRepo = mock(UserRepo::class.java)
    private val exerciseService = mock(ExerciseService::class.java)
    private val enrollmentService = mock(EnrollmentService::class.java)
    private val entityManager = mock(EntityManager::class.java)
    private val repos = listOf(submissionRepo, studentAnswerRepo, exerciseRepo, questionRepo, userRepo)
    private val attachmentRepo = mock(SubmissionAttachmentRepo::class.java)
    private val storage = object : ObjectStorage {
        override val enabled = true
        override fun put(key: String, bytes: ByteArray, contentType: String) = error("not called")
        override fun presignView(key: String, ttl: Duration) = "https://view.test/$key"
        override fun delete(keys: List<String>) = error("not called")
    }

    private val notifier = RecordingNotifier()
    private val transactions = MarkingTransactionManager()
    private val service = SubmissionServiceImpl(
        submissionRepo, studentAnswerRepo, exerciseRepo, questionRepo, userRepo,
        exerciseService, enrollmentService, SubmissionMapper(), TransactionTemplate(transactions), entityManager,
        AttachmentReader(attachmentRepo, AttachmentMapper(storage), storage), attachmentRepo, notifier.mock
    )

    private val student = User(id = "usr_student", email = "s@x.com", username = "student", name = "Student")
    private val course = Course(id = "crs_1", title = "C", createdBy = student)
    private val module = Module(id = "mod_1", course = course, title = "M", orderIndex = 0)
    private val lesson = Lesson(id = "les_1", module = module, title = "L", orderIndex = 0)
    private val exercise = Exercise(id = "exc_1", lesson = lesson, title = "E", type = ExerciseType.TEXT_ANSWER, orderIndex = 0)
    private val questions = (1..40).map { Question(id = "qst_$it", exerciseId = "exc_1", content = "Q$it", orderIndex = it) }
    private val foreign = Question(id = "qst_foreign", exerciseId = "exc_other", content = "F", orderIndex = 0)
    private val submission = Submission(id = "sub_1", exercise = exercise, user = student)

    @BeforeEach
    fun stubs() {
        `when`(exerciseRepo.findById("exc_1")).thenReturn(Optional.of(exercise))
        `when`(exerciseRepo.findType("exc_1")).thenReturn(exercise.type)
        `when`(exerciseService.getCourseIdByExercise("exc_1")).thenReturn("crs_1")
        `when`(enrollmentService.isEnrolledInCourse("crs_1", "usr_student")).thenReturn(true)
        `when`(userRepo.findById("usr_student")).thenReturn(Optional.of(student))
        val known = (questions + foreign).associateBy { it.id }
        `when`(questionRepo.findAllById(anyValue<Iterable<String>>())).thenAnswer { inv ->
            (inv.arguments[0] as Iterable<*>).mapNotNull { known[it] }
        }
    }

    /** New rows go to `persist` and changed ones are written by the commit: no write path calls a repository `save`. */
    @AfterEach
    fun noRepositorySave() {
        val saves = repos.flatMap { mockingDetails(it).invocations }.filter { it.method.name.startsWith("save") }
        assertEquals(emptyList<Any>(), saves)
    }

    private fun save(vararg answers: Pair<String, String?>) =
        service.createOrUpdateSubmission(
            "exc_1", "usr_student",
            CreateSubmissionRequest(answers.map { AnswerRequest(it.first, it.second) })
        ).block()!!

    private fun existingAnswers(count: Int): List<StudentAnswer> {
        val answers = questions.take(count).map { StudentAnswer(question = it, submission = submission, answer = "old ${it.id}") }
        `when`(submissionRepo.findForUpdate("exc_1", "usr_student")).thenReturn(submission)
        `when`(studentAnswerRepo.findBySubmissionIdInOrderedFetchQuestion(listOf("sub_1"))).thenReturn(answers)
        return answers
    }

    private fun clearCalls() = (repos + entityManager).forEach { clearInvocations(it) }

    /** Calls on the repository mocks, each one a read in this path. */
    private fun repositoryCalls() = repos.sumOf { mockingDetails(it).invocations.size }

    /** Entities handed to `EntityManager.persist`, in call order. */
    private fun persisted(): List<Any> =
        mockingDetails(entityManager).invocations.filter { it.method.name == "persist" }.map { it.arguments[0] }

    private fun persistedAnswers() = persisted().filterIsInstance<StudentAnswer>()

    private fun repositoryCallsForRepeatSave(count: Int): Int {
        clearCalls()
        existingAnswers(count)
        save(*questions.take(count).mapIndexed { i, q -> q.id to (if (i == 0) "new" else "old ${q.id}") }.toTypedArray())
        return repositoryCalls()
    }

    @Test
    fun `a repeat save makes the same number of repository calls for 1 answer and for 40`() {
        val one = repositoryCallsForRepeatSave(1)
        val forty = repositoryCallsForRepeatSave(40)
        assertEquals(one, forty)
        assertEquals(5, forty) // exercise, user, questions, submission, answers
    }

    @Test
    fun `a first save makes the same number of repository calls for 1 answer and for 40, and persists each row once`() {
        save(questions[0].id to "a")
        val one = repositoryCalls()
        assertEquals(2, persisted().size)
        clearCalls()

        save(*questions.map { it.id to null }.toTypedArray())

        assertEquals(one, repositoryCalls())
        assertEquals(41, persisted().size)
    }

    @Test
    fun `a save answers with the submission's READY photos, read in one query after the save`() {
        existingAnswers(1)
        `when`(attachmentRepo.findReadyBySubmissionIds(listOf("sub_1"))).thenReturn(
            listOf(
                AttachmentRow(
                    "att_1", "sub_1", AttachmentKind.IMAGE, AttachmentStatus.READY,
                    "submissions/sub_1/att_1.jpg", "image/jpeg", 10, 1
                )
            )
        )

        val response = save("qst_1" to "new")

        assertEquals(listOf("https://view.test/submissions/sub_1/att_1.jpg"), response.attachments!!.map { it.url })
        assertEquals(1, mockingDetails(attachmentRepo).invocations.size)
    }

    @Test
    fun `a repeat save changes only the differing text and persists nothing`() {
        val answers = existingAnswers(3)

        val response = save("qst_1" to "old qst_1", "qst_2" to "changed", "qst_3" to "old qst_3")

        assertEquals(listOf("old qst_1", "changed", "old qst_3"), answers.map { it.answer })
        assertEquals(emptyList<Any>(), persisted())
        assertEquals(listOf("old qst_1", "changed", "old qst_3"), response.answers!!.map { it.answer })
    }

    @Test
    fun `a repeat save persists only the answer that is new`() {
        existingAnswers(2)

        save("qst_1" to "old qst_1", "qst_3" to "c", "qst_2" to "old qst_2")

        assertEquals(listOf("qst_3" to "c"), persisted().map { (it as StudentAnswer).question.id to it.answer })
    }

    @Test
    fun `a first save persists the submission, then its answers in question-id order`() {
        val response = save("qst_2" to "b", "qst_10" to "j", "qst_1" to "a")

        val created = persisted().first() as Submission
        assertEquals(SubmissionStatus.DRAFT, created.status)
        assertTrue(created.user === student)
        assertEquals(listOf("qst_1", "qst_10", "qst_2"), persistedAnswers().map { it.question.id })
        assertTrue(persistedAnswers().all { it.submission === created })
        assertEquals(created.id, response.id)
        assertEquals(listOf("qst_1", "qst_2", "qst_10"), response.answers!!.map { it.questionId })
        assertEquals(listOf("Q1", "Q2", "Q10"), response.answers!!.map { it.questionContent })
    }

    @Test
    fun `new answers are persisted in the same order whatever order the request names them`() {
        val ids = questions.take(12).map { it.id }
        save(*ids.map { it to "x" }.toTypedArray())
        val forward = persistedAnswers().map { it.question.id }
        clearCalls()

        save(*ids.reversed().map { it to "x" }.toTypedArray())

        assertEquals(forward, persistedAnswers().map { it.question.id })
        assertEquals(ids.sorted(), forward)
    }

    @Test
    fun `a question named twice ends as one answer with the later text`() {
        save("qst_1" to "first", "qst_1" to "second")

        assertEquals(listOf("qst_1" to "second"), persistedAnswers().map { it.question.id to it.answer })
    }

    @Test
    fun `a question of another exercise is refused with today's message and nothing is persisted`() {
        existingAnswers(1)
        val e = assertThrows(BadRequestException::class.java) {
            save("qst_1" to "changed", "qst_foreign" to "x")
        }
        assertEquals("Question qst_foreign does not belong to exercise exc_1", e.message)
        assertEquals(emptyList<Any>(), persisted())
    }

    @Test
    fun `a missing question is refused with today's message and nothing is persisted`() {
        val e = assertThrows(ResourceNotFoundException::class.java) {
            save("qst_1" to "a", "qst_gone" to "x")
        }
        assertEquals("Question not found with id: qst_gone", e.message)
        assertEquals(emptyList<Any>(), persisted())
    }

    @Test
    fun `the first bad entry in request order is the one reported`() {
        assertThrows(ResourceNotFoundException::class.java) { save("qst_gone" to "x", "qst_foreign" to "y") }
        assertThrows(BadRequestException::class.java) { save("qst_foreign" to "y", "qst_gone" to "x") }
    }

    @Test
    fun `an unenrolled caller is refused before any write`() {
        `when`(enrollmentService.isEnrolledInCourse("crs_1", "usr_student")).thenReturn(false)

        val e = assertThrows(UnauthorizedException::class.java) { save("qst_1" to "a") }

        assertEquals("You must be enrolled in the course to submit", e.message)
        assertEquals(emptyList<Any>(), persisted())
    }

    private fun handIn(userId: String = "usr_student") = service.submitForReview("sub_1", userId).block()!!

    /** What the hand-in reads: whose submission it is, then, under the lock, the submission and its answers. */
    private fun handInStubs(of: Submission = submission, answers: List<StudentAnswer> = emptyList()) {
        `when`(submissionRepo.findOwner("sub_1")).thenReturn(SubmissionOwnerRow("exc_1", "usr_student"))
        `when`(submissionRepo.findForUpdate("exc_1", "usr_student")).thenReturn(of)
        `when`(studentAnswerRepo.findBySubmissionIdInOrderedFetchQuestion(listOf("sub_1"))).thenReturn(answers)
        `when`(questionRepo.findByExerciseIdOrderByOrderIndexAsc("exc_1")).thenReturn(questions)
    }

    /** The exercise as another type, with the submission `sub_1` on it. */
    private fun submissionOfType(type: ExerciseType): Submission {
        val typed = exercise.copy(type = type)
        `when`(exerciseRepo.findById("exc_1")).thenReturn(Optional.of(typed))
        `when`(exerciseRepo.findType("exc_1")).thenReturn(type)
        `when`(attachmentRepo.lockVisibleExercise("exc_1")).thenReturn("exc_1")
        return Submission(id = "sub_1", exercise = typed, user = student)
    }

    @Test
    fun `an owner who is no longer enrolled cannot hand in, and nothing changes or is saved`() {
        handInStubs()
        `when`(enrollmentService.isEnrolledInCourse("crs_1", "usr_student")).thenReturn(false)

        val e = assertThrows(UnauthorizedException::class.java) { handIn() }

        assertEquals("You must be enrolled in the course to submit", e.message)
        assertEquals(SubmissionStatus.DRAFT, submission.status)
        assertEquals(null, submission.submittedAt)
        assertEquals(emptyList<Any>(), persisted())
    }

    @Test
    fun `an enrolled owner hands in`() {
        handInStubs()

        val response = handIn()

        assertEquals(SubmissionStatus.SUBMITTED, submission.status)
        assertEquals(SubmissionStatus.SUBMITTED, response.status)
    }

    @Test
    fun `someone else's submission is refused for ownership before enrolment is asked`() {
        handInStubs()

        val e = assertThrows(UnauthorizedException::class.java) { handIn("usr_other") }

        assertEquals("You can only submit your own submission", e.message)
        assertEquals(0, mockingDetails(enrollmentService).invocations.count { it.method.name == "isEnrolledInCourse" })
        assertEquals(SubmissionStatus.DRAFT, submission.status)
    }

    @Test
    fun `handing in an open answer with no answer row creates one with no text`() {
        val open = submissionOfType(ExerciseType.OPEN_ANSWER)
        handInStubs(open)

        val response = handIn()

        val row = persistedAnswers().single()
        assertEquals("qst_1", row.question.id)
        assertEquals(null, row.answer)
        assertTrue(row.submission === open)
        assertEquals(listOf(row.id), response.answers!!.map { it.id })
    }

    @Test
    fun `handing in an open answer that has a row persists nothing`() {
        val open = submissionOfType(ExerciseType.OPEN_ANSWER)
        handInStubs(open, listOf(StudentAnswer(question = questions[0], submission = open, answer = "a")))

        handIn()

        assertEquals(emptyList<Any>(), persisted())
    }

    @Test
    fun `handing in a text answer with no rows persists nothing`() {
        handInStubs()

        handIn()

        assertEquals(emptyList<Any>(), persisted())
    }

    @Test
    fun `a second hand-in keeps the marks and answeredAt`() {
        val answer = StudentAnswer(
            question = questions[0], submission = submission, answer = "a",
            mark = AnswerMark.RIGHT, markSource = MarkSource.TEACHER, answeredAt = 7
        )
        handInStubs(answers = listOf(answer))
        handIn()

        handIn()

        assertEquals(AnswerMark.RIGHT, answer.mark)
        assertEquals(MarkSource.TEACHER, answer.markSource)
        assertEquals(7L, answer.answeredAt)
    }

    @Test
    fun `handing in a submission that does not exist is a 404`() {
        assertThrows(ResourceNotFoundException::class.java) { handIn() }
    }

    @Test
    fun `handing in under a hidden exercise is a 404 and takes no submission lock`() {
        handInStubs()
        `when`(exerciseRepo.findById("exc_1")).thenReturn(Optional.empty())

        assertThrows(ResourceNotFoundException::class.java) { handIn() }

        verify(submissionRepo, never()).findForUpdate(anyString(), anyString())
    }

    @Test
    fun `a multiple-choice hand-in takes the exercise lock before the submission's`() {
        handInStubs(submissionOfType(ExerciseType.MULTIPLE_CHOICE))

        handIn()

        val order = inOrder(attachmentRepo, submissionRepo)
        order.verify(attachmentRepo).lockVisibleExercise("exc_1")
        order.verify(submissionRepo).findForUpdate("exc_1", "usr_student")
    }

    @Test
    fun `a caller whose user row is gone gets 404 on a repeat save too`() {
        existingAnswers(1)
        `when`(userRepo.findById("usr_student")).thenReturn(Optional.empty())

        val e = assertThrows(ResourceNotFoundException::class.java) { save("qst_1" to "changed") }

        assertEquals("User not found with id: usr_student", e.message)
        assertEquals(emptyList<Any>(), persisted())
    }

    // Saving: what a changed text does to the mark

    private fun marked(answer: StudentAnswer, text: String?, at: Long = 100) = answer.apply {
        this.answer = text
        teacherComment = "Nice"
        mark = AnswerMark.RIGHT
        markSource = MarkSource.TEACHER
        answeredAt = at
    }

    private fun state(a: StudentAnswer) = listOf(a.answer, a.teacherComment, a.mark, a.markSource, a.answeredAt)

    @Test
    fun `a changed text clears the mark and moves answeredAt forward, and the comment stays`() {
        val answer = marked(existingAnswers(1).single(), "old")

        save("qst_1" to "new")

        assertEquals("new", answer.answer)
        assertEquals("Nice", answer.teacherComment)
        assertEquals(null, answer.mark)
        assertEquals(null, answer.markSource)
        assertTrue(answer.answeredAt > 100)
    }

    @Test
    fun `an unchanged text keeps the mark, its source and answeredAt`() {
        val answer = marked(existingAnswers(1).single(), "old")
        val before = state(answer)

        save("qst_1" to "old")

        assertEquals(before, state(answer))
    }

    @Test
    fun `one blank for another is no change`() {
        val answers = existingAnswers(3)
        listOf(null, "", " ").forEachIndexed { i, text -> marked(answers[i], text) }
        val before = answers.map { state(it) }

        save("qst_1" to "", "qst_2" to null, "qst_3" to "\n")

        assertEquals(before, answers.map { state(it) })
        assertEquals(emptyList<Any>(), persisted())
    }

    @Test
    fun `a text emptied is a change`() {
        val answer = marked(existingAnswers(1).single(), "old")

        save("qst_1" to " ")

        assertEquals(" ", answer.answer)
        assertEquals(null, answer.mark)
        assertTrue(answer.answeredAt > 100)
    }

    @Test
    fun `answeredAt moves even when the old value is in the future`() {
        val future = System.currentTimeMillis() + 3_600_000
        val answer = marked(existingAnswers(1).single(), "old", at = future)

        save("qst_1" to "new")

        assertEquals(future + 1, answer.answeredAt)
    }

    // Saving: the lock of a multiple-choice exercise

    @Test
    fun `a multiple-choice save locks the exercise once, before the questions and the submission`() {
        val answers = existingAnswers(1)
        val mc = submissionOfType(ExerciseType.MULTIPLE_CHOICE)
        `when`(submissionRepo.findForUpdate("exc_1", "usr_student")).thenReturn(mc)
        clearCalls()

        save("qst_1" to answers.single().answer)

        val order = inOrder(attachmentRepo, questionRepo, submissionRepo)
        order.verify(attachmentRepo).lockVisibleExercise("exc_1")
        order.verify(questionRepo).findAllById(anyValue<Iterable<String>>())
        order.verify(submissionRepo).findForUpdate("exc_1", "usr_student")
        val locks = mockingDetails(attachmentRepo).invocations.count { it.method.name == "lockVisibleExercise" }
        assertEquals(1, locks)
        assertEquals(6, repositoryCalls() + locks)
    }

    @Test
    fun `a text save takes no exercise lock`() {
        save("qst_1" to "a")

        verify(attachmentRepo, never()).lockVisibleExercise(anyString())
    }

    @Test
    fun `a multiple-choice save of a hidden exercise is a 404 with nothing persisted`() {
        submissionOfType(ExerciseType.MULTIPLE_CHOICE)
        `when`(attachmentRepo.lockVisibleExercise("exc_1")).thenReturn(null)

        assertThrows(ResourceNotFoundException::class.java) { save("qst_1" to "a") }

        assertEquals(emptyList<Any>(), persisted())
    }

    @Test
    fun `a save reads the submission only through the locking query`() {
        existingAnswers(1)

        save("qst_1" to "new")

        verify(submissionRepo, never()).findByExercise_IdAndUser_Id(anyString(), anyString())
    }

    // The key of a multiple-choice question

    /** Handed-in work of three questions whose right option is Paris, with [answers] to the first ones. */
    private fun keyed(
        type: ExerciseType = ExerciseType.MULTIPLE_CHOICE,
        status: SubmissionStatus = SubmissionStatus.SUBMITTED,
        vararg answers: String?
    ): List<StudentAnswer> {
        val options = listOf("Paris", "Berlin").map { mapOf("text" to it, "isCorrect" to (it == "Paris")) }
        questions.take(3).forEach { it.meta = mapOf("options" to options) }
        val on = submissionOfType(type).also { it.status = status }
        val rows = answers.mapIndexed { i, text -> StudentAnswer(question = questions[i], submission = on, answer = text, answeredAt = 100) }
        handInStubs(on, rows)
        return rows
    }

    private fun marks(answers: List<StudentAnswer>) = answers.map { it.mark to it.markSource }

    private val right = AnswerMark.RIGHT to MarkSource.KEY
    private val wrong = AnswerMark.WRONG to MarkSource.KEY
    private val none = null to null

    @Test
    fun `a hand-in marks each answer with text by its key`() {
        val answers = keyed(status = SubmissionStatus.DRAFT, answers = arrayOf(" Paris ", "Berlin", " "))

        val response = handIn()

        assertEquals(listOf(right, wrong, none), marks(answers))
        assertEquals(listOf(100L, 100L, 100L), answers.map { it.answeredAt })
        assertEquals(listOf(AnswerMark.RIGHT, AnswerMark.WRONG, null), response.answers!!.map { it.mark })
    }

    @Test
    fun `work sent back and handed in again is marked by the key as it is now`() {
        val answers = keyed(status = SubmissionStatus.NEEDS_REVISION, answers = arrayOf("Paris"))
        answers.single().apply { mark = AnswerMark.WRONG; markSource = MarkSource.KEY }

        handIn()

        assertEquals(listOf(right), marks(answers))
    }

    @Test
    fun `a hand-in leaves a teacher's mark, a question with no key and another type's options`() {
        val answers = keyed(status = SubmissionStatus.DRAFT, answers = arrayOf("Paris", "Paris"))
        answers[0].apply { mark = AnswerMark.WRONG; markSource = MarkSource.TEACHER }
        questions[1].meta = emptyMap()
        handIn()
        assertEquals(listOf(AnswerMark.WRONG to MarkSource.TEACHER, none), marks(answers))

        val text = keyed(ExerciseType.TEXT_ANSWER, SubmissionStatus.DRAFT, "Paris")
        handIn()
        assertEquals(listOf(none), marks(text))
    }

    @Test
    fun `a save of handed-in work marks what it changed or created, and nothing else`() {
        val answers = keyed(answers = arrayOf("Berlin", "Berlin"))
        answers[0].apply { mark = AnswerMark.RIGHT; markSource = MarkSource.TEACHER }

        save("qst_1" to "Paris", "qst_2" to "Berlin", "qst_3" to "Berlin")

        assertEquals(listOf(right, none), marks(answers))
        assertEquals(listOf(wrong), marks(persistedAnswers()))
    }

    @Test
    fun `a save that empties handed-in work leaves it unmarked`() {
        val answers = keyed(answers = arrayOf("Paris"))
        answers.single().apply { mark = AnswerMark.RIGHT; markSource = MarkSource.KEY }

        save("qst_1" to " ", "qst_2" to null)

        assertEquals(listOf(none), marks(answers + persistedAnswers()).distinct())
    }

    @Test
    fun `a save of work not handed in marks nothing and does not ask for the type again`() {
        for (status in listOf(SubmissionStatus.DRAFT, SubmissionStatus.NEEDS_REVISION)) {
            val answers = keyed(status = status, answers = arrayOf("Berlin"))
            clearCalls()

            save("qst_1" to "Paris", "qst_2" to "Paris")

            assertEquals(listOf(none), marks(answers + persistedAnswers()).distinct(), "$status")
            verify(exerciseRepo, never()).findType(anyString())
        }
    }

    /** The first read answers a text exercise; every read after it a multiple-choice one. */
    private fun becomesMultipleChoice() {
        val old = Optional.of(exercise)
        val new = exerciseRepo.findById("exc_1")
        `when`(exerciseRepo.findById("exc_1")).thenReturn(old, new)
    }

    @Test
    fun `a write that finds the type changed under it starts again with the new type's lock`() {
        val writes = listOf<() -> Any>(
            { handIn() }, { save("qst_1" to "Paris") }, { mark(AnswerMark.RIGHT) }, { comment("ok") }
        )
        writes.forEachIndexed { i, write ->
            val answer = teacherFinds(type = ExerciseType.MULTIPLE_CHOICE, text = "Berlin")
            questions[0].meta = mapOf("options" to listOf(mapOf("text" to "Paris", "isCorrect" to true)))
            `when`(submissionRepo.findOwner("sub_1")).thenReturn(SubmissionOwnerRow("exc_1", "usr_student"))
            becomesMultipleChoice()
            clearInvocations(attachmentRepo, submissionRepo, studentAnswerRepo)

            write()

            val order = inOrder(attachmentRepo, submissionRepo, studentAnswerRepo)
            order.verify(submissionRepo).findForUpdate("exc_1", "usr_student")
            order.verify(attachmentRepo).lockVisibleExercise("exc_1")
            order.verify(submissionRepo).findForUpdate("exc_1", "usr_student")
            order.verify(studentAnswerRepo).findBySubmissionIdInOrderedFetchQuestion(listOf("sub_1"))
            val loads = mockingDetails(studentAnswerRepo).invocations.count { it.method.name == "findBySubmissionIdInOrderedFetchQuestion" }
            assertEquals(1, loads, "answers loaded before the type was known")
            assertEquals(listOf(wrong, right, AnswerMark.RIGHT to MarkSource.TEACHER, none)[i], answer.mark to answer.markSource)
        }
    }

    @Test
    fun `a type that keeps changing is a 409 that says so`() {
        val answer = teacherFinds()
        `when`(submissionRepo.findOwner("sub_1")).thenReturn(SubmissionOwnerRow("exc_1", "usr_student"))
        `when`(exerciseRepo.findType("exc_1")).thenReturn(ExerciseType.CODE)

        val e = refusedUnchanged(ResponseStatusException::class.java, answer) { handIn() }

        assertEquals(HttpStatus.CONFLICT, e.statusCode)
        assertEquals("The teacher is changing this exercise. Try again.", e.reason)
    }

    // Mark and comment

    /**
     * A submission of one answer `ans_1` and, after it, [more], as a teacher `usr_teacher` of the course
     * finds it. Answers the first.
     */
    private fun teacherFinds(
        status: SubmissionStatus = SubmissionStatus.SUBMITTED,
        type: ExerciseType = ExerciseType.TEXT_ANSWER,
        text: String? = "a",
        more: Int = 0
    ): StudentAnswer {
        val on = submissionOfType(type).also { it.status = status }
        val answer = StudentAnswer(id = "ans_1", question = questions[0], submission = on, answer = text, answeredAt = 100)
        val others = questions.drop(1).take(more).map { StudentAnswer(question = it, submission = on, answer = "b") }
        `when`(enrollmentService.isTeacherInCourse("crs_1", "usr_teacher")).thenReturn(true)
        `when`(studentAnswerRepo.findOwner("ans_1")).thenReturn(SubmissionOwnerRow("exc_1", "usr_student"))
        `when`(submissionRepo.findForUpdate("exc_1", "usr_student")).thenReturn(on)
        `when`(studentAnswerRepo.findBySubmissionIdInOrderedFetchQuestion(listOf("sub_1"))).thenReturn(listOf(answer) + others)
        return answer
    }

    private fun mark(mark: AnswerMark?, answeredAt: Long = 100, teacher: String = "usr_teacher") =
        service.markAnswer("ans_1", teacher, MarkRequest(mark?.name, answeredAt)).block()!!

    private fun comment(text: String, teacher: String = "usr_teacher") =
        service.addTeacherComment("ans_1", teacher, text).block()!!

    private fun readyPhotos(count: Long) {
        `when`(attachmentRepo.countBySubmission_IdAndStatusIn("sub_1", listOf(AttachmentStatus.READY))).thenReturn(count)
    }

    private fun <T : Throwable> refusedUnchanged(type: Class<T>, answer: StudentAnswer, call: () -> Unit): T {
        val before = state(answer)
        val e = assertThrows(type) { call() }
        assertEquals(before, state(answer))
        return e
    }

    private fun refusedMark(answer: StudentAnswer, answeredAt: Long = 100) =
        refusedUnchanged(BadRequestException::class.java, answer) { mark(AnswerMark.RIGHT, answeredAt) }.message

    @Test
    fun `hand-in, mark and comment read the owner, then lock the submission, then load its answers`() {
        teacherFinds()
        `when`(submissionRepo.findOwner("sub_1")).thenReturn(SubmissionOwnerRow("exc_1", "usr_student"))

        val bySubmission: (InOrder) -> Unit = { it.verify(submissionRepo).findOwner("sub_1") }
        val byAnswer: (InOrder) -> Unit = { it.verify(studentAnswerRepo).findOwner("ans_1") }
        val writes = listOf<Pair<(InOrder) -> Unit, () -> Any>>(
            bySubmission to { handIn() },
            byAnswer to { mark(AnswerMark.RIGHT) },
            byAnswer to { comment("ok") }
        )

        for ((readsOwner, write) in writes) {
            clearCalls()

            write()

            val order = inOrder(submissionRepo, studentAnswerRepo)
            readsOwner(order)
            order.verify(submissionRepo).findForUpdate("exc_1", "usr_student")
            order.verify(studentAnswerRepo).findBySubmissionIdInOrderedFetchQuestion(listOf("sub_1"))
            verify(studentAnswerRepo, never()).findById(anyString())
            verify(submissionRepo, never()).findById(anyString())
        }
    }

    @Test
    fun `a mark is stored as the teacher's and answers the answer with its question`() {
        val answer = teacherFinds().apply { teacherComment = "Nice" }

        val response = mark(AnswerMark.WRONG)

        assertEquals(listOf("a", "Nice", AnswerMark.WRONG, MarkSource.TEACHER, 100L), state(answer))
        assertEquals("ans_1", response.id)
        assertEquals("Q1", response.questionContent)
        assertEquals(AnswerMark.WRONG, response.mark)
        assertEquals(MarkSource.TEACHER, response.markSource)
        assertEquals(100L, response.answeredAt)
    }

    @Test
    fun `a teacher's mark replaces the key's`() {
        val answer = teacherFinds().apply { mark = AnswerMark.RIGHT; markSource = MarkSource.KEY }

        mark(AnswerMark.WRONG)

        assertEquals(AnswerMark.WRONG, answer.mark)
        assertEquals(MarkSource.TEACHER, answer.markSource)
    }

    @Test
    fun `a null mark clears the mark and its source`() {
        val answer = teacherFinds().apply { mark = AnswerMark.RIGHT; markSource = MarkSource.TEACHER }

        mark(null)

        assertEquals(null, answer.mark)
        assertEquals(null, answer.markSource)
    }

    @Test
    fun `only a teacher marks, and others are refused before the lock`() {
        val answer = teacherFinds()

        val e = refusedUnchanged(UnauthorizedException::class.java, answer) { mark(AnswerMark.RIGHT, teacher = "usr_student") }

        assertEquals("Only teachers can mark answers", e.message)
        verify(submissionRepo, never()).findForUpdate(anyString(), anyString())
    }

    @Test
    fun `work not handed in cannot be marked`() {
        for (status in listOf(SubmissionStatus.DRAFT, SubmissionStatus.NEEDS_REVISION)) {
            assertEquals(SubmissionServiceImpl.NOT_HANDED_IN, refusedMark(teacherFinds(status)))
        }
    }

    @Test
    fun `approved work can be marked`() {
        val answer = teacherFinds(SubmissionStatus.APPROVED)

        mark(AnswerMark.RIGHT)

        assertEquals(AnswerMark.RIGHT, answer.mark)
    }

    @Test
    fun `a blank answer cannot be marked`() {
        for (text in listOf(null, "", " ", "\u00A0")) {
            assertEquals(SubmissionServiceImpl.NOTHING_TO_MARK, refusedMark(teacherFinds(text = text)))
        }
    }

    @Test
    fun `an open answer of one photo and no text can be marked`() {
        val answer = teacherFinds(type = ExerciseType.OPEN_ANSWER, text = null)
        readyPhotos(1)

        mark(AnswerMark.RIGHT)

        assertEquals(AnswerMark.RIGHT, answer.mark)
    }

    @Test
    fun `an open answer with no text and no photo cannot be marked`() {
        val answer = teacherFinds(type = ExerciseType.OPEN_ANSWER, text = null)
        readyPhotos(0)

        assertEquals(SubmissionServiceImpl.NOTHING_TO_MARK, refusedMark(answer))
    }

    @Test
    fun `a text answer with no text never counts photos`() {
        refusedMark(teacherFinds(text = null))

        assertTrue(mockingDetails(attachmentRepo).invocations.none { it.method.name.startsWith("count") })
    }

    @Test
    fun `a mark for an answer that has changed since is a 409`() {
        val answer = teacherFinds()

        val e = refusedUnchanged(ResponseStatusException::class.java, answer) { mark(AnswerMark.RIGHT, answeredAt = 99) }

        assertEquals(HttpStatus.CONFLICT.value(), e.statusCode.value())
        assertEquals(SubmissionServiceImpl.ANSWER_CHANGED, e.reason)
    }

    @Test
    fun `a mark is refused for a draft first, then for a change, then for no answer`() {
        assertEquals(SubmissionServiceImpl.NOT_HANDED_IN, refusedMark(teacherFinds(SubmissionStatus.DRAFT, text = null), 99))
        val changed = teacherFinds(text = null)
        val e = refusedUnchanged(ResponseStatusException::class.java, changed) { mark(AnswerMark.RIGHT, answeredAt = 99) }
        assertEquals(SubmissionServiceImpl.ANSWER_CHANGED, e.reason)
        assertEquals(SubmissionServiceImpl.NOTHING_TO_MARK, refusedMark(teacherFinds(text = null)))
    }

    @Test
    fun `an answer the student emptied after the teacher's screen loaded is a 409, not a 400`() {
        val answer = teacherFinds(text = "a")
        val seen = answer.answeredAt
        save("qst_1" to "")

        val e = refusedUnchanged(ResponseStatusException::class.java, answer) { mark(AnswerMark.RIGHT, answeredAt = seen) }

        assertEquals("", answer.answer)
        assertEquals(HttpStatus.CONFLICT.value(), e.statusCode.value())
        assertEquals(SubmissionServiceImpl.ANSWER_CHANGED, e.reason)
    }

    @Test
    fun `marking an unknown answer is a 404`() {
        val answer = teacherFinds()
        `when`(studentAnswerRepo.findOwner("ans_1")).thenReturn(null)

        refusedUnchanged(ResourceNotFoundException::class.java, answer) { mark(AnswerMark.RIGHT) }
    }

    @Test
    fun `marking an answer to a deleted question is a 404`() {
        val answer = teacherFinds()
        `when`(studentAnswerRepo.findBySubmissionIdInOrderedFetchQuestion(listOf("sub_1"))).thenReturn(emptyList())

        refusedUnchanged(ResourceNotFoundException::class.java, answer) { mark(AnswerMark.RIGHT) }
    }

    @Test
    fun `a comment is stored trimmed and leaves the mark, the text and answeredAt`() {
        val answer = teacherFinds().apply { mark = AnswerMark.RIGHT; markSource = MarkSource.KEY }

        comment("  Good work \n")

        assertEquals(listOf("a", "Good work", AnswerMark.RIGHT, MarkSource.KEY, 100L), state(answer))
    }

    @Test
    fun `a blank comment removes the comment`() {
        for (blank in listOf("", "  \n")) {
            val answer = teacherFinds().apply { teacherComment = "Nice" }

            comment(blank)

            assertEquals(null, answer.teacherComment)
        }
    }

    @Test
    fun `a comment can have 5,000 characters after trimming and no more`() {
        val answer = teacherFinds()
        val longest = "x".repeat(5_000)
        comment("  $longest  ")
        assertEquals(longest, answer.teacherComment)

        val e = refusedUnchanged(BadRequestException::class.java, answer) { comment("y".repeat(5_001)) }

        assertEquals(SubmissionServiceImpl.COMMENT_TOO_LONG, e.message)
    }

    @Test
    fun `only a teacher comments, and others are refused before the lock`() {
        val answer = teacherFinds()

        val e = refusedUnchanged(UnauthorizedException::class.java, answer) { comment("hi", teacher = "usr_student") }

        assertEquals("Only teachers can add comments", e.message)
        verify(submissionRepo, never()).findForUpdate(anyString(), anyString())
    }

    @Test
    fun `a comment answers the submission with every one of its answers`() {
        teacherFinds(more = 2)

        val response = comment("ok")

        assertEquals("sub_1", response.id)
        assertEquals(listOf("qst_1", "qst_2", "qst_3"), response.answers!!.map { it.questionId })
        assertEquals(listOf("ok", null, null), response.answers!!.map { it.teacherComment })
    }

    @Test
    fun `the answers of one save queue one freshness bump, settled once`() {
        val listener = FreshnessEntityListener()
        val bumps = questions.map { listener.toPendingBump(StudentAnswer(question = it, submission = submission)) }.toSet()
        assertEquals(1, bumps.size)
    }

    // Who is told

    private fun teachersAre(vararg ids: String) =
        `when`(enrollmentService.teacherIdsOfCourse("crs_1")).thenReturn(ids.toList())

    /** `sub_1` as approve and request-revision load it, for a teacher `usr_teacher`. */
    private fun teacherOpens(status: SubmissionStatus = SubmissionStatus.SUBMITTED) {
        submission.status = status
        `when`(submissionRepo.findById("sub_1")).thenReturn(Optional.of(submission))
        `when`(submissionRepo.save(submission)).thenReturn(submission)
        `when`(enrollmentService.isTeacherInCourse("crs_1", "usr_teacher")).thenReturn(true)
        `when`(exerciseRepo.findTitles("exc_1")).thenReturn(ExerciseTitlesRow("C", "les_1", "L", "E"))
    }

    /** These two write their submission through the repository, which [noRepositorySave] is not about. */
    private fun forgetTheRowWrite() = clearInvocations(submissionRepo)

    private fun approve() = service.approveSubmission("sub_1", "usr_teacher").block()!!

    private fun requestRevision() = service.requestRevision("sub_1", "usr_teacher", null).block()!!

    @Test
    fun `a hand-in tells every teacher of the course, after the commit, and a resubmission does again`() {
        handInStubs()
        teachersAre("usr_co", "usr_teacher")

        handIn()
        handIn()

        verify(notifier.mock, times(2))
            .submissionHandedIn("usr_student", listOf("usr_co", "usr_teacher"), "crs_1", "C", "les_1", "L")
        assertEquals(listOf(false, false), notifier.calledInTransaction)
    }

    @Test
    fun `a hand-in still answers when the teachers cannot be looked up`() {
        handInStubs()
        `when`(enrollmentService.teacherIdsOfCourse("crs_1")).thenThrow(IllegalStateException("down"))

        assertEquals("sub_1", handIn().id)

        verifyNoInteractions(notifier.mock)
    }

    @Test
    fun `saving a draft tells nobody`() {
        existingAnswers(1)

        save("qst_1" to "new", "qst_2" to "more")

        verifyNoInteractions(notifier.mock)
    }

    @Test
    fun `an approve tells the student`() {
        teacherOpens()

        approve()

        verify(notifier.mock)
            .submissionApproved("usr_teacher", "usr_student", "sub_1", "crs_1", "C", "les_1", "L", "E")
        assertEquals(listOf(false), notifier.calledInTransaction)
        forgetTheRowWrite()
    }

    @Test
    fun `a request for revision tells the student`() {
        teacherOpens()

        requestRevision()

        verify(notifier.mock)
            .revisionRequested("usr_teacher", "usr_student", "sub_1", "crs_1", "C", "les_1", "L", "E")
        assertEquals(listOf(false), notifier.calledInTransaction)
        forgetTheRowWrite()
    }

    @Test
    fun `a refused approve or revision tells nobody`() {
        teacherOpens(SubmissionStatus.DRAFT)

        assertThrows(BadRequestException::class.java) { approve() }
        assertThrows(BadRequestException::class.java) { requestRevision() }

        verifyNoInteractions(notifier.mock)
    }

    @Test
    fun `a comment tells the student, after the commit`() {
        teacherFinds()

        comment("Look again")

        verify(notifier.mock).answersReviewed("usr_teacher", "usr_student", "crs_1", "C", "les_1", "L")
        assertEquals(listOf(false), notifier.calledInTransaction)
    }

    @Test
    fun `an empty comment tells nobody`() {
        teacherFinds()

        comment(" \n ")

        verifyNoInteractions(notifier.mock)
    }

    @Test
    fun `a mark tells the student, after the commit`() {
        teacherFinds()

        mark(AnswerMark.WRONG)

        verify(notifier.mock).answersReviewed("usr_teacher", "usr_student", "crs_1", "C", "les_1", "L")
        assertEquals(listOf(false), notifier.calledInTransaction)
    }

    @Test
    fun `a cleared mark tells nobody`() {
        teacherFinds()

        mark(null)

        verifyNoInteractions(notifier.mock)
    }

    /** The class is `@Transactional`. That transaction ends when the method hands back its `Mono`. */
    @Test
    fun `through the transaction proxy the notifier is still called outside a transaction`() {
        teacherOpens()
        val proxy = ProxyFactory(service).apply {
            addAdvice(TransactionInterceptor(transactions as TransactionManager, AnnotationTransactionAttributeSource()))
        }.proxy as SubmissionService

        proxy.approveSubmission("sub_1", "usr_teacher").block()

        assertEquals(1, transactions.begun)
        assertEquals(listOf(false), notifier.calledInTransaction)
        forgetTheRowWrite()
    }
}
