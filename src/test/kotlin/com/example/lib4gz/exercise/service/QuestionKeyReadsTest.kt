package com.example.lib4gz.exercise.service

import com.example.lib4gz.auth.model.entity.User
import com.example.lib4gz.auth.service.passThroughTransactionTemplate
import com.example.lib4gz.common.exception.UnauthorizedException
import com.example.lib4gz.common.storage.ObjectStorage
import com.example.lib4gz.common.utils.ExpandTokens
import com.example.lib4gz.board.repo.BoardNoteRepo
import com.example.lib4gz.courses.model.entity.Course
import com.example.lib4gz.courses.model.entity.Lesson
import com.example.lib4gz.courses.model.entity.Module
import com.example.lib4gz.courses.model.mapper.LessonMapper
import com.example.lib4gz.courses.model.mapper.ModuleMapper
import com.example.lib4gz.courses.model.mapper.SummaryMapper
import com.example.lib4gz.courses.repo.EnrollmentRepo
import com.example.lib4gz.courses.repo.LessonCourseAuthView
import com.example.lib4gz.courses.repo.LessonRepo
import com.example.lib4gz.courses.repo.ModuleRepo
import com.example.lib4gz.courses.repo.SummaryRepo
import com.example.lib4gz.courses.service.EnrollmentService
import com.example.lib4gz.courses.service.LessonServiceImpl
import com.example.lib4gz.exercise.job.AttachmentSweepJob
import com.example.lib4gz.exercise.model.entity.Exercise
import com.example.lib4gz.exercise.model.entity.ExerciseType
import com.example.lib4gz.exercise.model.entity.Question
import com.example.lib4gz.exercise.model.entity.QuestionVisibility
import com.example.lib4gz.exercise.model.mapper.AttachmentMapper
import com.example.lib4gz.exercise.model.mapper.ExerciseMapper
import com.example.lib4gz.exercise.model.mapper.QuestionMapper
import com.example.lib4gz.exercise.model.mapper.SubmissionMapper
import com.example.lib4gz.exercise.model.payload.CreateQuestionItem
import com.example.lib4gz.exercise.model.payload.CreateQuestionsRequest
import com.example.lib4gz.exercise.model.payload.QuestionAction
import com.example.lib4gz.exercise.model.payload.UpdateQuestionItem
import com.example.lib4gz.exercise.model.payload.UpdateQuestionsRequest
import com.example.lib4gz.exercise.repo.ExerciseRepo
import com.example.lib4gz.exercise.repo.QuestionRepo
import com.example.lib4gz.exercise.repo.StudentAnswerRepo
import com.example.lib4gz.exercise.repo.SubmissionAttachmentRepo
import com.example.lib4gz.exercise.repo.SubmissionRepo
import com.fasterxml.jackson.databind.ObjectMapper
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.mockito.ArgumentMatchers.any
import org.mockito.Mockito.mock
import org.mockito.Mockito.mockingDetails
import org.mockito.Mockito.`when`
import java.util.Optional

/** Every read path that sends a question, turned to JSON as a reader receives it. */
class QuestionKeyReadsTest {

    private val exerciseRepo = mock(ExerciseRepo::class.java)
    private val lessonRepo = mock(LessonRepo::class.java)
    private val questionRepo = mock(QuestionRepo::class.java)
    private val enrollmentService = mock(EnrollmentService::class.java)
    private val enrollmentRepo = mock(EnrollmentRepo::class.java)
    private val submissionRepo = mock(SubmissionRepo::class.java)
    private val studentAnswerRepo = mock(StudentAnswerRepo::class.java)
    private val attachmentRepo = mock(SubmissionAttachmentRepo::class.java)
    private val sweepJob = mock(AttachmentSweepJob::class.java)
    private val storage = mock(ObjectStorage::class.java)
    private val attachmentReader = AttachmentReader(attachmentRepo, AttachmentMapper(storage), storage)

    private val exerciseService = ExerciseServiceImpl(
        exerciseRepo, lessonRepo, questionRepo, submissionRepo, studentAnswerRepo,
        enrollmentService, ExerciseMapper(), QuestionMapper(), SubmissionMapper(), passThroughTransactionTemplate(),
        attachmentReader, attachmentRepo, sweepJob
    )
    private val questionService = QuestionServiceImpl(
        questionRepo, exerciseRepo, exerciseService, enrollmentService, QuestionMapper(), passThroughTransactionTemplate(),
        studentAnswerRepo, attachmentRepo
    )
    private val lessonService = LessonServiceImpl(
        lessonRepo, mock(ModuleRepo::class.java), mock(SummaryRepo::class.java), exerciseRepo, questionRepo,
        submissionRepo, exerciseService, enrollmentService, LessonMapper(), ModuleMapper(), SummaryMapper(),
        passThroughTransactionTemplate(), attachmentRepo, sweepJob, mock(BoardNoteRepo::class.java)
    )
    private val lessonSubmissionsService = LessonSubmissionsServiceImpl(
        lessonRepo, exerciseRepo, submissionRepo, questionRepo, studentAnswerRepo, enrollmentRepo,
        QuestionMapper(), SubmissionMapper(), attachmentReader
    )

    private val teacher = User(id = "usr_t", email = "t@x.com", username = "teacher", name = "Teacher")
    private val course = Course(id = "crs_1", title = "C", createdBy = teacher)
    private val module = Module(id = "mod_1", course = course, title = "M", orderIndex = 0)
    private val lesson = Lesson(id = "les_1", module = module, title = "L", orderIndex = 0)

    private val exercise = exercise("exc_1")
    private val meta: Map<String, Any> = mapOf(
        "options" to listOf(
            mapOf("text" to "Berlin", "isCorrect" to false),
            mapOf("text" to "Paris", "isCorrect" to true)
        ),
        "hint" to "a capital"
    )
    private val question = question("qst_1", "exc_1")

    private fun exercise(id: String) =
        Exercise(id = id, lesson = lesson, title = "E", type = ExerciseType.MULTIPLE_CHOICE, orderIndex = 0)

    private fun question(id: String, exerciseId: String) =
        Question(id = id, exerciseId = exerciseId, content = "Capital of France?", orderIndex = 0, meta = meta)

    @BeforeEach
    fun stubs() {
        `when`(enrollmentService.isEnrolledInCourse("crs_1", "usr_t")).thenReturn(true)
        `when`(enrollmentService.isEnrolledInCourse("crs_1", "usr_s")).thenReturn(true)
        `when`(enrollmentService.isTeacherInCourse("crs_1", "usr_t")).thenReturn(true)
        `when`(lessonRepo.findById("les_1")).thenReturn(Optional.of(lesson))
        `when`(lessonRepo.findCourseAuthByLessonId("les_1")).thenReturn(LessonCourseAuthView("crs_1", "usr_t"))
        `when`(exerciseRepo.existsById("exc_1")).thenReturn(true)
        `when`(exerciseRepo.findById("exc_1")).thenReturn(Optional.of(exercise))
        `when`(exerciseRepo.findByLesson_IdOrderByOrderIndexAscCreatedAtAsc("les_1")).thenReturn(listOf(exercise))
        `when`(attachmentRepo.lockVisibleExerciseForUpdate("exc_1")).thenReturn("MULTIPLE_CHOICE")
        `when`(questionRepo.findById("qst_1")).thenReturn(Optional.of(question))
        `when`(questionRepo.findByExerciseIdOrderByOrderIndexAsc("exc_1")).thenReturn(listOf(question))
        `when`(questionRepo.findByExerciseIdAndVisibility("exc_1", QuestionVisibility.VISIBLE))
            .thenReturn(listOf(question))
        `when`(questionRepo.findByExerciseIdInOrderByOrderIndexAsc(listOf("exc_1"))).thenReturn(listOf(question))
        `when`(questionRepo.save(any(Question::class.java))).thenAnswer { it.arguments[0] }
        `when`(questionRepo.saveAll(any<Iterable<Question>>())).thenAnswer { it.arguments[0] }
    }

    private fun json(response: Any): String = ObjectMapper().findAndRegisterModules().writeValueAsString(response)

    private fun assertHidden(json: String) {
        assertFalse(json.contains("isCorrect"), json)
        assertTrue(json.contains("Paris"), json)
        assertTrue(json.contains("Berlin"), json)
        assertTrue(json.contains("a capital"), json)
    }

    private fun assertShown(json: String) {
        assertTrue(json.contains("\"isCorrect\":true"), json)
    }

    private fun byExercise(userId: String) =
        questionService.getQuestionsByExercise("exc_1", userId).collectList().block()!!

    private fun visibleByExercise(userId: String) =
        questionService.getVisibleQuestionsByExercise("exc_1", userId).collectList().block()!!

    private fun exerciseById(userId: String, expand: String = "questions") =
        exerciseService.getExerciseById("exc_1", userId, ExpandTokens.parse(expand)).block()!!

    private fun lessonExercises(userId: String, expand: ExpandTokens = ExpandTokens.parse("questions")) =
        exerciseService.listLessonExercises("les_1", userId, expand).collectList().block()!!

    private fun lessonById(userId: String) =
        lessonService.getLessonById("les_1", userId, ExpandTokens.parse("exercises,questions")).block()!!

    private fun lessonSubmissions(userId: String) =
        lessonSubmissionsService.getLessonSubmissions("les_1", userId, ExpandTokens.parse("questions")).block()!!

    private fun createQuestions(userId: String) =
        questionService.createQuestions(
            "exc_1", userId, CreateQuestionsRequest(listOf(CreateQuestionItem(content = "Q", meta = meta)))
        ).collectList().block()!!

    private fun updateQuestions(userId: String) =
        questionService.updateQuestions(
            "exc_1", userId,
            UpdateQuestionsRequest(
                listOf(
                    UpdateQuestionItem(action = QuestionAction.CREATE, content = "Q", meta = meta),
                    UpdateQuestionItem(action = QuestionAction.UPDATE, questionId = "qst_1", content = "New")
                )
            )
        ).block()!!

    private fun teacherChecks() =
        mockingDetails(enrollmentService).invocations.count { it.method.name == "isTeacherInCourse" }

    @Test
    fun `a learner listing an exercise's questions does not receive the key`() {
        assertHidden(json(byExercise("usr_s")))
    }

    @Test
    fun `a teacher listing an exercise's questions receives the key`() {
        assertShown(json(byExercise("usr_t")))
    }

    @Test
    fun `a learner reading an exercise with its questions does not receive the key`() {
        assertHidden(json(exerciseById("usr_s")))
    }

    @Test
    fun `a teacher reading an exercise with its questions receives the key`() {
        assertShown(json(exerciseById("usr_t")))
    }

    @Test
    fun `an exercise read with questions and submission count asks once who is a teacher`() {
        `when`(questionRepo.findByExerciseIdOrderByOrderIndexAsc("exc_1"))
            .thenReturn(listOf(question, question("qst_2", "exc_1")))

        val response = exerciseById("usr_t", "questions,submissionCount")

        assertEquals(2, response.questions!!.size)
        assertEquals(1, teacherChecks())
    }

    @Test
    fun `a learner listing a lesson's exercises does not receive the key`() {
        assertHidden(json(lessonExercises("usr_s")))
    }

    @Test
    fun `a teacher listing a lesson's exercises receives the key`() {
        assertShown(json(lessonExercises("usr_t")))
    }

    private fun threeExercisesWithQuestions() {
        val exercises = (1..3).map { exercise("exc_$it") }
        `when`(exerciseRepo.findByLesson_IdOrderByOrderIndexAscCreatedAtAsc("les_1")).thenReturn(exercises)
        `when`(questionRepo.findByExerciseIdInOrderByOrderIndexAsc(exercises.map { it.id }))
            .thenReturn(exercises.map { question("qst_" + it.id, it.id) })
    }

    @Test
    fun `three exercises listed with questions ask once who is a teacher`() {
        threeExercisesWithQuestions()

        val responses = lessonExercises("usr_t")

        assertEquals(listOf(1, 1, 1), responses.map { it.questions!!.size })
        assertEquals(1, teacherChecks())
    }

    @Test
    fun `exercises listed without expand never ask who is a teacher`() {
        threeExercisesWithQuestions()

        assertEquals(3, lessonExercises("usr_t", ExpandTokens.EMPTY).size)

        assertEquals(0, teacherChecks())
    }

    @Test
    fun `a learner reading a lesson with its questions does not receive the key`() {
        assertHidden(json(lessonById("usr_s")))
    }

    @Test
    fun `a teacher reading a lesson with its questions receives the key`() {
        assertShown(json(lessonById("usr_t")))
    }

    @Test
    fun `the visible question list hides the key from a learner`() {
        assertHidden(json(visibleByExercise("usr_s")))
    }

    @Test
    fun `the visible question list hides the key from a teacher too`() {
        assertHidden(json(visibleByExercise("usr_t")))
    }

    @Test
    fun `a teacher creating questions receives the key`() {
        assertShown(json(createQuestions("usr_t")))
    }

    @Test
    fun `a teacher updating questions receives the key for created and changed ones`() {
        val response = updateQuestions("usr_t")

        assertShown(json(response.created))
        assertShown(json(response.updated))
    }

    @Test
    fun `a learner cannot create or update questions`() {
        assertThrows(UnauthorizedException::class.java) { createQuestions("usr_s") }
        assertThrows(UnauthorizedException::class.java) { updateQuestions("usr_s") }
    }

    @Test
    fun `a teacher reading the lesson's submissions receives the key`() {
        assertShown(json(lessonSubmissions("usr_t")))
    }

    @Test
    fun `a learner cannot read the lesson's submissions`() {
        `when`(enrollmentRepo.findActiveEnrollment("crs_1", "usr_s")).thenReturn(null)

        assertThrows(UnauthorizedException::class.java) { lessonSubmissions("usr_s") }
    }

    @Test
    fun `a person with no active enrolment is refused and no question list is read`() {
        val reads = listOf<(String) -> Any>(
            { byExercise(it) },
            { exerciseById(it) },
            { lessonExercises(it) },
            { lessonById(it) },
            { visibleByExercise(it) }
        )

        reads.forEach { read -> assertThrows(UnauthorizedException::class.java) { read("usr_x") } }

        val listReads = mockingDetails(questionRepo).invocations.filter { it.method.name.startsWith("findBy") }
        assertEquals(0, listReads.size)
    }

    @Test
    fun `an option reaches a learner as its text and nothing else`() {
        val option = mapOf("text" to "Paris", "isCorrect" to true, "why" to "it is the capital", "id" to 7)
        question.meta = mapOf("options" to listOf(option, mapOf("isCorrect" to false)), "hint" to "a capital")

        val sent = byExercise("usr_s").single().meta

        assertEquals(mapOf("options" to listOf(mapOf("text" to "Paris"), emptyMap()), "hint" to "a capital"), sent)
        assertEquals(question.meta, byExercise("usr_t").single().meta)
    }

    @Test
    fun `hiding the key leaves the stored question as it was`() {
        val before = json(question.meta)

        QuestionMapper().toResponse(question, forTeacher = false)

        assertEquals(before, json(question.meta))
    }

    @Test
    fun `meta with no options, or options that are plain strings, passes unchanged`() {
        listOf<Map<String, Any>>(
            mapOf("options" to listOf("Berlin", "Paris")),
            mapOf("hint" to "a capital")
        ).forEach { other ->
            question.meta = other

            assertEquals(other, QuestionMapper().toResponse(question, forTeacher = false).meta)
        }
    }
}
