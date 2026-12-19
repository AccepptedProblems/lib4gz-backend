package com.example.lib4gz.exercise.service

import com.example.lib4gz.auth.model.entity.User
import com.example.lib4gz.auth.service.passThroughTransactionTemplate
import com.example.lib4gz.common.exception.BadRequestException
import com.example.lib4gz.common.exception.UnauthorizedException
import com.example.lib4gz.courses.model.entity.Course
import com.example.lib4gz.courses.model.entity.Lesson
import com.example.lib4gz.courses.model.entity.Module
import com.example.lib4gz.courses.repo.LessonRepo
import com.example.lib4gz.courses.service.EnrollmentService
import com.example.lib4gz.exercise.job.AttachmentSweepJob
import com.example.lib4gz.exercise.model.entity.Exercise
import com.example.lib4gz.exercise.model.entity.ExerciseType
import com.example.lib4gz.exercise.model.entity.Question
import com.example.lib4gz.exercise.model.entity.QuestionVisibility
import com.example.lib4gz.exercise.model.mapper.ExerciseMapper
import com.example.lib4gz.exercise.model.mapper.QuestionMapper
import com.example.lib4gz.exercise.model.mapper.SubmissionMapper
import com.example.lib4gz.exercise.model.payload.CreateExerciseRequest
import com.example.lib4gz.exercise.model.payload.CreateQuestionItem
import com.example.lib4gz.exercise.model.payload.CreateQuestionsRequest
import com.example.lib4gz.exercise.model.payload.QuestionAction
import com.example.lib4gz.exercise.model.payload.UpdateExerciseRequest
import com.example.lib4gz.exercise.model.payload.UpdateQuestionItem
import com.example.lib4gz.exercise.model.payload.UpdateQuestionsRequest
import com.example.lib4gz.exercise.repo.ExerciseRepo
import com.example.lib4gz.exercise.repo.QuestionRepo
import com.example.lib4gz.exercise.repo.StudentAnswerRepo
import com.example.lib4gz.exercise.repo.SubmissionRepo
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.mockito.ArgumentMatchers.any
import org.mockito.Mockito.mock
import org.mockito.Mockito.mockingDetails
import org.mockito.Mockito.never
import org.mockito.Mockito.verify
import org.mockito.Mockito.`when`
import java.util.Optional
import com.example.lib4gz.common.storage.ObjectStorage
import com.example.lib4gz.common.utils.ExpandTokens
import com.example.lib4gz.exercise.model.entity.AttachmentKind
import com.example.lib4gz.exercise.model.entity.AttachmentStatus
import com.example.lib4gz.exercise.model.entity.Submission
import com.example.lib4gz.exercise.model.mapper.AttachmentMapper
import com.example.lib4gz.exercise.repo.AttachmentRow
import com.example.lib4gz.exercise.repo.SubmissionAttachmentRepo
import org.mockito.ArgumentMatchers.anyCollection
import java.time.Duration

/** The open answer rules of the exercise and question services, against mocked repositories. */
class ExerciseServiceImplTest {

    private val exerciseRepo = mock(ExerciseRepo::class.java)
    private val lessonRepo = mock(LessonRepo::class.java)
    private val questionRepo = mock(QuestionRepo::class.java)
    private val enrollmentService = mock(EnrollmentService::class.java)
    private val submissionRepo = mock(SubmissionRepo::class.java)
    private val studentAnswerRepo = mock(StudentAnswerRepo::class.java)
    private val attachmentRepo = mock(SubmissionAttachmentRepo::class.java)
    private val storage = ViewOnlyStorage()

    private val exerciseService = ExerciseServiceImpl(
        exerciseRepo, lessonRepo, questionRepo, submissionRepo, studentAnswerRepo,
        enrollmentService, ExerciseMapper(), QuestionMapper(), SubmissionMapper(), passThroughTransactionTemplate(),
        AttachmentReader(attachmentRepo, AttachmentMapper(storage), storage),
        attachmentRepo, mock(AttachmentSweepJob::class.java)
    )

    /** Signs view links only; [enabled] can be turned off. */
    private class ViewOnlyStorage : ObjectStorage {
        override var enabled = true
        override fun put(key: String, bytes: ByteArray, contentType: String) = error("not called")
        override fun presignView(key: String, ttl: Duration): String {
            check(enabled) { "presignView called with storage off" }
            return "https://view.test/$key?ttl=${ttl.seconds}"
        }
        override fun delete(keys: List<String>) = error("not called")
    }
    private val questionService = QuestionServiceImpl(
        questionRepo, exerciseRepo, exerciseService, enrollmentService, QuestionMapper()
    )

    private val teacher = User(id = "usr_t", email = "t@x.com", username = "teacher", name = "Teacher")
    private val course = Course(id = "crs_1", title = "C", createdBy = teacher)
    private val module = Module(id = "mod_1", course = course, title = "M", orderIndex = 0)
    private val lesson = Lesson(id = "les_1", module = module, title = "L", orderIndex = 0)

    private fun exercise(type: ExerciseType) =
        Exercise(id = "exc_1", lesson = lesson, title = "Old title", type = type, orderIndex = 0)

    @BeforeEach
    fun stubs() {
        `when`(lessonRepo.findById("les_1")).thenReturn(Optional.of(lesson))
        `when`(exerciseRepo.save(any(Exercise::class.java))).thenAnswer { it.arguments[0] }
        `when`(questionRepo.save(any(Question::class.java))).thenAnswer { it.arguments[0] }
        `when`(enrollmentService.isTeacherInCourse("crs_1", "usr_t")).thenReturn(true)
        `when`(exerciseRepo.existsById("exc_1")).thenReturn(true)
    }

    private fun stored(type: ExerciseType): Exercise {
        val e = exercise(type)
        `when`(exerciseRepo.findById("exc_1")).thenReturn(Optional.of(e))
        `when`(questionRepo.countByExerciseId("exc_1")).thenReturn(1L)
        return e
    }

    private fun savedQuestions(): List<Question> =
        mockingDetails(questionRepo).invocations.filter { it.method.name == "save" }.map { it.arguments[0] as Question }

    @Test
    fun `open answer create saves one built-in question equal to the title and ignores request questions`() {
        val request = CreateExerciseRequest(
            title = "Describe your day", type = ExerciseType.OPEN_ANSWER, orderIndex = 3,
            questions = listOf(CreateQuestionItem(content = "ignored 1"), CreateQuestionItem(content = "ignored 2"))
        )

        val response = exerciseService.createExercise("les_1", "usr_t", request).block()!!

        assertEquals(1, response.questionCount)
        assertEquals(ExerciseType.OPEN_ANSWER, response.type)
        val questions = savedQuestions()
        assertEquals(1, questions.size)
        assertEquals("Describe your day", questions[0].content)
        assertEquals(0, questions[0].orderIndex)
        assertEquals(QuestionVisibility.VISIBLE, questions[0].visibility)
        assertEquals(emptyMap<String, Any>(), questions[0].meta)
        assertEquals(response.id, questions[0].exerciseId)
        verify(questionRepo, never()).saveAll(any<Iterable<Question>>())
    }

    @Test
    fun `other types still save the request questions`() {
        val request = CreateExerciseRequest(
            title = "T", type = ExerciseType.TEXT_ANSWER, questions = listOf(CreateQuestionItem(content = "Q1"))
        )

        val response = exerciseService.createExercise("les_1", "usr_t", request).block()!!

        assertEquals(1, response.questionCount)
        verify(questionRepo).saveAll(any<Iterable<Question>>())
    }

    @Test
    fun `changing an exercise to open answer is refused`() {
        stored(ExerciseType.TEXT_ANSWER)
        val ex = assertThrows(BadRequestException::class.java) {
            exerciseService.updateExercise("exc_1", "usr_t", UpdateExerciseRequest(type = ExerciseType.OPEN_ANSWER)).block()
        }
        assertEquals("An open answer exercise cannot change type. Delete it and create a new one.", ex.message)
        verify(exerciseRepo, never()).save(any(Exercise::class.java))
    }

    @Test
    fun `changing an open answer exercise to another type is refused`() {
        stored(ExerciseType.OPEN_ANSWER)
        val ex = assertThrows(BadRequestException::class.java) {
            exerciseService.updateExercise("exc_1", "usr_t", UpdateExerciseRequest(type = ExerciseType.CODE)).block()
        }
        assertEquals("An open answer exercise cannot change type. Delete it and create a new one.", ex.message)
        verify(exerciseRepo, never()).save(any(Exercise::class.java))
    }

    @Test
    fun `same type or no type passes, and an other-type change still works`() {
        stored(ExerciseType.OPEN_ANSWER)
        exerciseService.updateExercise("exc_1", "usr_t", UpdateExerciseRequest(type = ExerciseType.OPEN_ANSWER, orderIndex = 2)).block()
        exerciseService.updateExercise("exc_1", "usr_t", UpdateExerciseRequest(orderIndex = 3)).block()
        val other = stored(ExerciseType.TEXT_ANSWER)
        exerciseService.updateExercise("exc_1", "usr_t", UpdateExerciseRequest(type = ExerciseType.CODE)).block()
        assertEquals(ExerciseType.CODE, other.type)
    }

    @Test
    fun `a new title on an open answer exercise sets the built-in question`() {
        stored(ExerciseType.OPEN_ANSWER)
        val builtIn = Question(id = "qst_1", exerciseId = "exc_1", content = "Old title", orderIndex = 0)
        `when`(questionRepo.findByExerciseIdOrderByOrderIndexAsc("exc_1")).thenReturn(listOf(builtIn))

        val response = exerciseService.updateExercise("exc_1", "usr_t", UpdateExerciseRequest(title = "New title")).block()!!

        assertEquals("New title", response.title)
        assertEquals("New title", builtIn.content)
        verify(questionRepo).save(builtIn)
    }

    @Test
    fun `a new title on another type leaves questions alone`() {
        stored(ExerciseType.TEXT_ANSWER)
        exerciseService.updateExercise("exc_1", "usr_t", UpdateExerciseRequest(title = "New title")).block()
        verify(questionRepo, never()).save(any(Question::class.java))
    }

    @Test
    fun `question lists of an open answer exercise are refused for the teacher`() {
        stored(ExerciseType.OPEN_ANSWER)
        `when`(exerciseRepo.findById("exc_1")).thenReturn(Optional.of(exercise(ExerciseType.OPEN_ANSWER)))

        val create = assertThrows(BadRequestException::class.java) {
            questionService.createQuestions("exc_1", "usr_t", CreateQuestionsRequest(listOf(CreateQuestionItem(content = "Q")))).collectList().block()
        }
        val update = assertThrows(BadRequestException::class.java) {
            questionService.updateQuestions(
                "exc_1", "usr_t", UpdateQuestionsRequest(listOf(UpdateQuestionItem(action = QuestionAction.CREATE, content = "Q")))
            ).block()
        }
        assertEquals("An open answer exercise has no question list.", create.message)
        assertEquals("An open answer exercise has no question list.", update.message)
        verify(questionRepo, never()).saveAll(any<Iterable<Question>>())
    }

    @Test
    fun `a non-teacher gets the usual refusal, not the open answer sentence`() {
        stored(ExerciseType.OPEN_ANSWER)
        `when`(enrollmentService.isTeacherInCourse("crs_1", "usr_s")).thenReturn(false)

        val create = assertThrows(UnauthorizedException::class.java) {
            questionService.createQuestions("exc_1", "usr_s", CreateQuestionsRequest(listOf(CreateQuestionItem(content = "Q")))).collectList().block()
        }
        val update = assertThrows(UnauthorizedException::class.java) {
            questionService.updateQuestions("exc_1", "usr_s", UpdateQuestionsRequest(emptyList())).block()
        }
        assertEquals("Only teachers can create questions", create.message)
        assertEquals("Only teachers can update questions", update.message)
    }

    private val student = User(id = "usr_s", email = "s@x.com", username = "student", name = "Student")

    /** Three exercises in the lesson, each with a submission by the student; one READY photo on the first. */
    private fun lessonWithThreeSubmissions(): List<Submission> {
        val exercises = (1..3).map {
            Exercise(id = "exc_$it", lesson = lesson, title = "E$it", type = ExerciseType.OPEN_ANSWER, orderIndex = it)
        }
        val submissions = exercises.map { Submission(id = "sub_" + it.id.removePrefix("exc_"), exercise = it, user = student) }
        `when`(enrollmentService.isEnrolledInCourse("crs_1", "usr_s")).thenReturn(true)
        `when`(exerciseRepo.findByLesson_IdOrderByOrderIndexAscCreatedAtAsc("les_1")).thenReturn(exercises)
        `when`(submissionRepo.findByExercise_IdInAndUser_Id(exercises.map { it.id }, "usr_s")).thenReturn(submissions)
        `when`(attachmentRepo.findReadyBySubmissionIds(anyCollection())).thenReturn(
            listOf(
                AttachmentRow(
                    "att_1", "sub_1", AttachmentKind.IMAGE, AttachmentStatus.READY,
                    "submissions/sub_1/att_1.jpg", "image/jpeg", 1234, 5
                )
            )
        )
        return submissions
    }

    private fun attachmentQueries() =
        mockingDetails(attachmentRepo).invocations.filter { it.method.name == "findReadyBySubmissionIds" }

    @Test
    fun `the lesson's exercises with expand=mySubmission carry a READY photo, read in one query for three exercises`() {
        lessonWithThreeSubmissions()

        val responses = exerciseService
            .listLessonExercises("les_1", "usr_s", ExpandTokens.parse("mySubmission")).collectList().block()!!

        val photos = responses.associate { it.id to it.mySubmission!!.attachments }
        assertEquals(listOf("att_1"), photos.getValue("exc_1")!!.map { it.id })
        assertEquals("https://view.test/submissions/sub_1/att_1.jpg?ttl=21600", photos.getValue("exc_1")!![0].url)
        assertEquals(emptyList<Any>(), photos.getValue("exc_2"))
        assertEquals(emptyList<Any>(), photos.getValue("exc_3"))
        val queries = attachmentQueries()
        assertEquals(1, queries.size)
        assertEquals(setOf("sub_1", "sub_2", "sub_3"), (queries[0].arguments[0] as Collection<*>).toSet())
        assertEquals(1, mockingDetails(attachmentRepo).invocations.size)
    }

    @Test
    fun `with storage off the photo list is empty and no attachment query runs`() {
        lessonWithThreeSubmissions()
        storage.enabled = false

        val responses = exerciseService
            .listLessonExercises("les_1", "usr_s", ExpandTokens.parse("mySubmission")).collectList().block()!!

        assertEquals(List(3) { emptyList<Any>() }, responses.map { it.mySubmission!!.attachments })
        assertEquals(0, mockingDetails(attachmentRepo).invocations.size)
    }

    @Test
    fun `without expand=mySubmission no attachment query runs`() {
        lessonWithThreeSubmissions()

        exerciseService.listLessonExercises("les_1", "usr_s", ExpandTokens.EMPTY).collectList().block()!!

        assertEquals(0, mockingDetails(attachmentRepo).invocations.size)
    }
}
