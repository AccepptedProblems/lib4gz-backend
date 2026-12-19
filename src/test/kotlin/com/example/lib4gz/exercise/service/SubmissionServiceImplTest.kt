package com.example.lib4gz.exercise.service

import com.example.lib4gz.auth.model.entity.User
import com.example.lib4gz.auth.repo.UserRepo
import com.example.lib4gz.auth.service.anyValue
import com.example.lib4gz.auth.service.passThroughTransactionTemplate
import com.example.lib4gz.common.exception.BadRequestException
import com.example.lib4gz.common.exception.ResourceNotFoundException
import com.example.lib4gz.common.exception.UnauthorizedException
import com.example.lib4gz.common.freshness.FreshnessEntityListener
import com.example.lib4gz.courses.model.entity.Course
import com.example.lib4gz.courses.model.entity.Lesson
import com.example.lib4gz.courses.model.entity.Module
import com.example.lib4gz.courses.service.EnrollmentService
import com.example.lib4gz.exercise.model.entity.Exercise
import com.example.lib4gz.exercise.model.entity.ExerciseType
import com.example.lib4gz.exercise.model.entity.Question
import com.example.lib4gz.exercise.model.entity.StudentAnswer
import com.example.lib4gz.exercise.model.entity.Submission
import com.example.lib4gz.exercise.model.entity.SubmissionStatus
import com.example.lib4gz.exercise.model.mapper.SubmissionMapper
import com.example.lib4gz.exercise.model.payload.AnswerRequest
import com.example.lib4gz.exercise.model.payload.CreateSubmissionRequest
import com.example.lib4gz.exercise.repo.ExerciseRepo
import com.example.lib4gz.exercise.repo.QuestionRepo
import com.example.lib4gz.exercise.repo.StudentAnswerRepo
import com.example.lib4gz.exercise.repo.SubmissionRepo
import jakarta.persistence.EntityManager
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.mockito.Mockito.clearInvocations
import org.mockito.Mockito.mock
import org.mockito.Mockito.mockingDetails
import org.mockito.Mockito.`when`
import java.util.Optional
import com.example.lib4gz.common.storage.ObjectStorage
import com.example.lib4gz.exercise.model.entity.AttachmentKind
import com.example.lib4gz.exercise.model.entity.AttachmentStatus
import com.example.lib4gz.exercise.model.mapper.AttachmentMapper
import com.example.lib4gz.exercise.repo.AttachmentRow
import com.example.lib4gz.exercise.repo.SubmissionAttachmentRepo
import java.time.Duration

/**
 * Saving answers and the hand-in's refusals, against mocked repositories and a mocked entity manager. What is counted is
 * calls on those mocks, not SQL: the commit's dirty check and Hibernate's own loads are not seen.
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

    private val service = SubmissionServiceImpl(
        submissionRepo, studentAnswerRepo, exerciseRepo, questionRepo, userRepo,
        exerciseService, enrollmentService, SubmissionMapper(), passThroughTransactionTemplate(), entityManager,
        AttachmentReader(attachmentRepo, AttachmentMapper(storage), storage)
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
        `when`(exerciseService.getCourseIdByExercise("exc_1")).thenReturn("crs_1")
        `when`(enrollmentService.isEnrolledInCourse("crs_1", "usr_student")).thenReturn(true)
        `when`(userRepo.findById("usr_student")).thenReturn(Optional.of(student))
        val known = (questions + foreign).associateBy { it.id }
        `when`(questionRepo.findAllById(anyValue<Iterable<String>>())).thenAnswer { inv ->
            (inv.arguments[0] as Iterable<*>).mapNotNull { known[it] }
        }
    }

    /** New rows go to `persist`; nothing in the answer-saving path may call a repository `save`. */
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
        `when`(submissionRepo.findByExercise_IdAndUser_Id("exc_1", "usr_student")).thenReturn(submission)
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

    private fun repositorySaves() =
        mockingDetails(submissionRepo).invocations.filter { it.method.name.startsWith("save") }

    @Test
    fun `an owner who is no longer enrolled cannot hand in, and nothing changes or is saved`() {
        `when`(submissionRepo.findById("sub_1")).thenReturn(Optional.of(submission))
        `when`(enrollmentService.isEnrolledInCourse("crs_1", "usr_student")).thenReturn(false)

        val e = assertThrows(UnauthorizedException::class.java) { handIn() }

        assertEquals("You must be enrolled in the course to submit", e.message)
        assertEquals(SubmissionStatus.DRAFT, submission.status)
        assertEquals(null, submission.submittedAt)
        assertEquals(emptyList<Any>(), repositorySaves())
        assertEquals(emptyList<Any>(), persisted())
    }

    @Test
    fun `an enrolled owner hands in`() {
        `when`(submissionRepo.findById("sub_1")).thenReturn(Optional.of(submission))
        `when`(submissionRepo.save(submission)).thenReturn(submission)

        val response = handIn()

        assertEquals(SubmissionStatus.SUBMITTED, submission.status)
        assertEquals(SubmissionStatus.SUBMITTED, response.status)
        assertEquals(1, repositorySaves().size)
        // Hand-in saves through the repository; the after-each check guards the answer-saving path only.
        clearInvocations(submissionRepo)
    }

    @Test
    fun `someone else's submission is refused for ownership before enrolment is asked`() {
        `when`(submissionRepo.findById("sub_1")).thenReturn(Optional.of(submission))

        val e = assertThrows(UnauthorizedException::class.java) { handIn("usr_other") }

        assertEquals("You can only submit your own submission", e.message)
        assertEquals(0, mockingDetails(enrollmentService).invocations.count { it.method.name == "isEnrolledInCourse" })
        assertEquals(SubmissionStatus.DRAFT, submission.status)
        assertEquals(emptyList<Any>(), repositorySaves())
    }

    @Test
    fun `a caller whose user row is gone gets 404 on a repeat save too`() {
        existingAnswers(1)
        `when`(userRepo.findById("usr_student")).thenReturn(Optional.empty())

        val e = assertThrows(ResourceNotFoundException::class.java) { save("qst_1" to "changed") }

        assertEquals("User not found with id: usr_student", e.message)
        assertEquals(emptyList<Any>(), persisted())
    }

    @Test
    fun `the answers of one save queue one freshness bump, settled once`() {
        val listener = FreshnessEntityListener()
        val bumps = questions.map { listener.toPendingBump(StudentAnswer(question = it, submission = submission)) }.toSet()
        assertEquals(1, bumps.size)
    }
}
