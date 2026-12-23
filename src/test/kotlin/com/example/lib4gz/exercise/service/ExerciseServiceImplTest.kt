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
import com.example.lib4gz.exercise.repo.MarkCountsRow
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
import org.mockito.ArgumentMatchers.anyLong
import org.mockito.ArgumentMatchers.anyString
import org.mockito.Mockito.clearInvocations
import org.mockito.Mockito.inOrder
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
        questionRepo, exerciseRepo, exerciseService, enrollmentService, QuestionMapper(), passThroughTransactionTemplate(),
        studentAnswerRepo, attachmentRepo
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
        `when`(attachmentRepo.lockVisibleExerciseForUpdate("exc_1")).thenReturn(type.name)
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

    // Which question's marks are set again, and with how many statements

    private fun options(vararg right: String): Map<String, Any> =
        mapOf("options" to listOf("Paris", "Berlin").map { mapOf("text" to it, "isCorrect" to (it in right)) })

    private fun question(id: String, vararg right: String) =
        Question(id = id, exerciseId = "exc_1", content = "Q", orderIndex = 0, meta = options(*right))
            .also { `when`(questionRepo.findById(id)).thenReturn(Optional.of(it)) }

    private fun update(vararg items: UpdateQuestionItem) =
        questionService.updateQuestions("exc_1", "usr_t", UpdateQuestionsRequest(items.toList())).block()!!

    private fun newMeta(id: String, meta: Map<String, Any>) =
        UpdateQuestionItem(action = QuestionAction.UPDATE, questionId = id, meta = meta)

    /** Every call on the answers: the statements of a key change, and any read there should not be. */
    private fun answerCalls() = mockingDetails(studentAnswerRepo).invocations.map { "${it.method.name} ${it.arguments.drop(1).dropLast(1)}" }

    @Test
    fun `each question whose key changed gets one statement, and the others none`() {
        stored(ExerciseType.MULTIPLE_CHOICE)
        listOf("qst_new", "qst_same", "qst_twice").forEach { question(it, "Paris") }
        question("qst_gone", "Paris")

        update(
            newMeta("qst_new", options("Berlin")),
            newMeta("qst_same", options("Paris") + ("hint" to "x")),
            UpdateQuestionItem(action = QuestionAction.UPDATE, questionId = "qst_same", content = "Reworded"),
            newMeta("qst_gone", options()),
            newMeta("qst_twice", options("Berlin")),
            newMeta("qst_twice", options("Paris"))
        )

        assertEquals(listOf("markByKey [qst_new, [Berlin]]", "clearKeyMarks [qst_gone]"), answerCalls())
    }

    @Test
    fun `a key on an exercise of another type marks nothing`() {
        stored(ExerciseType.TEXT_ANSWER)
        question("qst_1")

        update(newMeta("qst_1", options("Paris")))

        assertEquals(emptyList<String>(), answerCalls())
    }

    @Test
    fun `a change of questions or type locks the exercise before it reads a question`() {
        stored(ExerciseType.MULTIPLE_CHOICE)
        question("qst_1", "Paris")
        val writes = listOf<() -> Any?>(
            { update(newMeta("qst_1", options("Berlin"))) },
            { questionService.createQuestions("exc_1", "usr_t", CreateQuestionsRequest(emptyList())).collectList().block() },
            { exerciseService.updateExercise("exc_1", "usr_t", UpdateExerciseRequest(type = ExerciseType.CODE)).block() }
        )
        for (write in writes) {
            clearInvocations(attachmentRepo, questionRepo)
            write()
            val first = listOf(attachmentRepo, questionRepo).flatMap { mockingDetails(it).invocations }.minBy { it.sequenceNumber }
            assertEquals("lockVisibleExerciseForUpdate", first.method.name)
        }
    }

    @Test
    fun `only a change to or from multiple choice touches marks, after locking the hand-ins`() {
        val questions = listOf(question("qst_1", "Paris"), question("qst_2"))
        `when`(questionRepo.findByExerciseId("exc_1")).thenReturn(questions)
        fun change(from: ExerciseType, to: ExerciseType): List<String> {
            stored(from)
            clearInvocations(studentAnswerRepo, submissionRepo)
            exerciseService.updateExercise("exc_1", "usr_t", UpdateExerciseRequest(type = to)).block()
            return answerCalls()
        }

        assertEquals(listOf("markByKey [qst_1, [Paris]]"), change(ExerciseType.TEXT_ANSWER, ExerciseType.MULTIPLE_CHOICE))
        inOrder(submissionRepo, studentAnswerRepo).let {
            it.verify(submissionRepo).lockByExerciseId("exc_1")
            it.verify(studentAnswerRepo).markByKey(anyString(), anyString(), anyCollection(), anyLong())
        }
        assertEquals(listOf("clearKeyMarks [qst_1]"), change(ExerciseType.MULTIPLE_CHOICE, ExerciseType.TEXT_ANSWER))
        assertEquals(emptyList<String>(), change(ExerciseType.TEXT_ANSWER, ExerciseType.CODE))
        assertEquals(emptyList<String>(), change(ExerciseType.MULTIPLE_CHOICE, ExerciseType.MULTIPLE_CHOICE))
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

    @Test
    fun `a lesson's list counts the caller's own marks only when asked, and never another person's`() {
        val exercises = listOf(exercise(ExerciseType.TEXT_ANSWER), exercise(ExerciseType.TEXT_ANSWER).copy(id = "exc_2"))
        `when`(exerciseRepo.findByLesson_IdOrderByOrderIndexAscCreatedAtAsc("les_1")).thenReturn(exercises)
        `when`(enrollmentService.isEnrolledInCourse("crs_1", "usr_s")).thenReturn(true)
        `when`(questionRepo.countMarks("les_1", "usr_s")).thenReturn(
            listOf(object : MarkCountsRow {
                override val exerciseId = "exc_2"
                override val rightCount = 1
                override val markedCount = 3
                override val commentCount = 2
            })
        )
        fun list(by: String, expand: String?) =
            exerciseService.listLessonExercises("les_1", by, ExpandTokens.parse(expand)).collectList().block()!!
                .map { listOf(it.myRightCount, it.myMarkedCount, it.myCommentCount) }
        val none = listOf<Int?>(null, null, null)

        assertEquals(listOf(none, none), list("usr_s", "questions,mySubmission"))
        assertThrows(UnauthorizedException::class.java) { list("usr_x", "myMarks") }
        verify(questionRepo, never()).countMarks(anyString(), anyString())

        assertEquals(listOf(none, listOf(1, 3, 2)), list("usr_s", "myMarks"))
        verify(questionRepo).countMarks("les_1", "usr_s")
    }
}
