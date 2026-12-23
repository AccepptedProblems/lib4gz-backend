package com.example.lib4gz.exercise.service

import com.example.lib4gz.common.exception.BadRequestException
import com.example.lib4gz.common.exception.ResourceNotFoundException
import com.example.lib4gz.common.exception.UnauthorizedException
import com.example.lib4gz.common.paging.Cursor
import com.example.lib4gz.common.paging.CursorPage
import com.example.lib4gz.common.paging.PageLimit
import com.example.lib4gz.common.paging.cursorPageOf
import com.example.lib4gz.courses.model.payload.UserSummary
import com.example.lib4gz.courses.repo.CourseRepo
import com.example.lib4gz.courses.repo.EnrollmentRepo
import com.example.lib4gz.courses.repo.LessonRepo
import com.example.lib4gz.courses.service.EnrollmentService
import com.example.lib4gz.exercise.model.entity.ExerciseType
import com.example.lib4gz.exercise.model.entity.Question
import com.example.lib4gz.exercise.model.mapper.LessonReviewMapper
import com.example.lib4gz.exercise.model.mapper.QuestionMapper
import com.example.lib4gz.exercise.model.mapper.SubmissionMapper
import com.example.lib4gz.exercise.model.payload.AttachmentResponse
import com.example.lib4gz.exercise.model.payload.ReviewAnswerRow
import com.example.lib4gz.exercise.model.payload.ReviewLessonItem
import com.example.lib4gz.exercise.model.payload.ReviewLessonsResponse
import com.example.lib4gz.exercise.model.payload.ReviewQuestionItem
import com.example.lib4gz.exercise.model.payload.ReviewQuestionsExercise
import com.example.lib4gz.exercise.model.payload.ReviewQuestionsResponse
import com.example.lib4gz.exercise.model.payload.ReviewStudentRow
import com.example.lib4gz.exercise.model.payload.StudentAnswerResponse
import com.example.lib4gz.exercise.model.payload.StudentReviewExercise
import com.example.lib4gz.exercise.model.payload.StudentReviewResponse
import com.example.lib4gz.exercise.model.payload.TallyLine
import com.example.lib4gz.exercise.repo.ExerciseRepo
import com.example.lib4gz.exercise.repo.LessonReviewRepo
import com.example.lib4gz.exercise.repo.QuestionAnswerRow
import com.example.lib4gz.exercise.repo.QuestionRepo
import com.example.lib4gz.exercise.repo.ReviewReadRepo
import com.example.lib4gz.exercise.repo.StudentAnswerRepo
import com.example.lib4gz.exercise.repo.StudentKey
import com.example.lib4gz.exercise.repo.StudentWorkRow
import com.example.lib4gz.exercise.repo.SubmissionRepo
import org.springframework.stereotype.Service
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.TransactionDefinition
import org.springframework.transaction.support.TransactionTemplate
import reactor.core.publisher.Mono
import reactor.core.scheduler.Schedulers

/** What a teacher reads to review handed-in work. Every read is for a teacher of the course only. */
interface ReviewReadService {

    /** The course's lessons with handed-in work, and how many students wait in each. */
    fun getLessons(courseId: String, callerId: String): Mono<ReviewLessonsResponse>

    /** A page of the lesson's students. [list] is `toReview` or `reviewed`. */
    fun pageStudents(
        lessonId: String,
        callerId: String,
        list: String?,
        limit: String?,
        cursor: String?
    ): Mono<CursorPage<ReviewStudentRow>>

    /** One student's handed-in work in the whole lesson. */
    fun getStudent(lessonId: String, studentId: String, callerId: String): Mono<StudentReviewResponse>

    /** The lesson's questions, and how all its students answered each. */
    fun getQuestions(lessonId: String, callerId: String): Mono<ReviewQuestionsResponse>

    /** A page of one question's answers, one for each student who gave one. */
    fun pageAnswers(questionId: String, callerId: String, limit: String?, cursor: String?): Mono<CursorPage<ReviewAnswerRow>>
}

@Service
class ReviewReadServiceImpl(
    private val reviewReadRepo: ReviewReadRepo,
    private val courseRepo: CourseRepo,
    private val lessonRepo: LessonRepo,
    private val enrollmentRepo: EnrollmentRepo,
    private val exerciseRepo: ExerciseRepo,
    private val questionRepo: QuestionRepo,
    private val submissionRepo: SubmissionRepo,
    private val studentAnswerRepo: StudentAnswerRepo,
    private val lessonReviewRepo: LessonReviewRepo,
    private val attachmentReader: AttachmentReader,
    private val enrollmentService: EnrollmentService,
    private val questionMapper: QuestionMapper,
    private val submissionMapper: SubmissionMapper,
    private val lessonReviewMapper: LessonReviewMapper,
    transactionManager: PlatformTransactionManager
) : ReviewReadService {

    private val transactionTemplate = TransactionTemplate(transactionManager).apply { isReadOnly = true }

    /**
     * Every query of the read sees one moment. The web app lowers `toReview` itself when a mark settles the
     * student's last answer, so a count newer than the answers beside it would be lowered twice. A question's
     * tally and its number of answers come from two queries, and one never holds an answer the other misses.
     */
    private val oneMoment = TransactionTemplate(transactionManager).apply {
        isReadOnly = true
        isolationLevel = TransactionDefinition.ISOLATION_REPEATABLE_READ
    }

    override fun getLessons(courseId: String, callerId: String): Mono<ReviewLessonsResponse> = read {
        courseRepo.findById(courseId).orElseThrow { ResourceNotFoundException("Course not found with id: $courseId") }
        requireTeacher(courseId, callerId)

        val lessons = reviewReadRepo.findLessons(courseId).map {
            ReviewLessonItem(
                lessonId = it.lessonId,
                lessonTitle = it.lessonTitle,
                moduleTitle = it.moduleTitle,
                handedIn = it.handedIn,
                toReview = it.toReview,
                notHandedIn = it.students - it.handedIn
            )
        }
        ReviewLessonsResponse(toReview = lessons.sumOf { it.toReview }, lessons = lessons)
    }

    override fun pageStudents(
        lessonId: String,
        callerId: String,
        list: String?,
        limit: String?,
        cursor: String?
    ): Mono<CursorPage<ReviewStudentRow>> = read {
        // Before any input is read: a non-teacher learns nothing from a bad cursor or list.
        requireTeacherOfLesson(lessonId, callerId)

        val toReview = when (list) {
            "toReview" -> true
            "reviewed" -> false
            else -> throw BadRequestException("Choose a list of students: toReview or reviewed.")
        }
        val size = PageLimit.of(limit)
        val after = Cursor.decode(cursor, 2)?.let { StudentKey(name = it[0], id = it[1]) }
        val rows = reviewReadRepo.findStudentPage(lessonId, toReview, after, size + 1)
        cursorPageOf(rows, size, { Cursor.encode(it.name, it.id) }) { toStudentRow(it) }
    }

    override fun getStudent(lessonId: String, studentId: String, callerId: String): Mono<StudentReviewResponse> = read(oneMoment) {
        val courseId = requireTeacherOfLesson(lessonId, callerId)

        val student = enrollmentRepo.findActiveEnrollment(courseId, studentId)?.takeIf { it.isLearner() }?.user
            ?: throw ResourceNotFoundException("This person is not a student of this course.")

        val exercises = exerciseRepo.findByLesson_IdOrderByOrderIndexAscCreatedAtAsc(lessonId)
        val exerciseIds = exercises.map { it.id }
        val submissions = submissionRepo.findByExercise_IdInAndUser_Id(exerciseIds, studentId).filter { it.isHandedIn() }
        if (submissions.isEmpty()) {
            throw ResourceNotFoundException("This student has handed in nothing in this lesson.")
        }

        val submissionIds = submissions.map { it.id }
        // Each answer comes with its question; an answer to a deleted question is not among them.
        val answers = studentAnswerRepo.findBySubmissionIdInOrderedFetchQuestion(submissionIds).groupBy { it.submission.id }
        val photos = attachmentReader.forSubmissions(submissionIds)
        val submissionByExercise = submissions.associate { submission ->
            val own = answers[submission.id].orEmpty()
            submission.exercise.id to submissionMapper.toResponse(
                submission = submission,
                answers = own,
                questions = own.associate { it.question.id to it.question },
                attachments = photos[submission.id].orEmpty()
            )
        }
        val questions = questionRepo.findByExerciseIdInOrderByOrderIndexAsc(exerciseIds).groupBy { it.exerciseId }
        val queue = reviewReadRepo.findQueue(lessonId, StudentKey(student.name, student.id))

        StudentReviewResponse(
            user = UserSummary(student.id, student.name, student.email, student.avatarUrl),
            toReview = queue.toReview,
            previousUserId = queue.previousUserId,
            nextUserId = queue.nextUserId,
            review = lessonReviewRepo.findForStudent(lessonId, studentId)?.let { lessonReviewMapper.toResponse(it) },
            exercises = exercises.map { exercise ->
                StudentReviewExercise(
                    id = exercise.id,
                    title = exercise.title,
                    type = exercise.type,
                    orderIndex = exercise.orderIndex,
                    questions = questions[exercise.id].orEmpty().map { questionMapper.toResponse(it, forTeacher = true) },
                    submission = submissionByExercise[exercise.id]
                )
            }
        )
    }

    override fun getQuestions(lessonId: String, callerId: String): Mono<ReviewQuestionsResponse> = read(oneMoment) {
        requireTeacherOfLesson(lessonId, callerId)

        val exercises = exerciseRepo.findByLesson_IdOrderByOrderIndexAscCreatedAtAsc(lessonId)
        val questions = questionRepo.findByExerciseIdInOrderByOrderIndexAsc(exercises.map { it.id }).groupBy { it.exerciseId }
        val counts = reviewReadRepo.countByQuestion(lessonId).associateBy { it.questionId }
        val optionsByQuestion = exercises.filter { it.type == ExerciseType.MULTIPLE_CHOICE }
            .flatMap { questions[it.id].orEmpty() }
            .associate { it.id to optionTexts(it) }
        val chosen = reviewReadRepo.countChoices(lessonId, optionsByQuestion.values.flatten().toSet())
            .associate { (it.questionId to it.text) to it.count }

        ReviewQuestionsResponse(
            exercises.map { exercise ->
                ReviewQuestionsExercise(
                    id = exercise.id,
                    title = exercise.title,
                    type = exercise.type,
                    orderIndex = exercise.orderIndex,
                    questions = questions[exercise.id].orEmpty().map { question ->
                        val count = counts[question.id]
                        ReviewQuestionItem(
                            question = questionMapper.toResponse(question, forTeacher = true),
                            answers = count?.answers ?: 0,
                            toMark = count?.toMark ?: 0,
                            comments = count?.comments ?: 0,
                            tally = optionsByQuestion[question.id]?.map { TallyLine(it, chosen[question.id to it] ?: 0) }
                        )
                    }
                )
            }
        )
    }

    override fun pageAnswers(
        questionId: String,
        callerId: String,
        limit: String?,
        cursor: String?
    ): Mono<CursorPage<ReviewAnswerRow>> = read {
        val question = reviewReadRepo.findQuestion(questionId)
            ?: throw ResourceNotFoundException("Question not found with id: $questionId")
        // Before any input is read: a non-teacher learns nothing from a bad cursor.
        requireTeacherOfLesson(question.lessonId, callerId)

        val size = PageLimit.of(limit)
        val after = Cursor.decode(cursor, 2)?.let { StudentKey(name = it[0], id = it[1]) }
        val rows = reviewReadRepo.findAnswerPage(questionId, after, size + 1)
        // After the answers: a photo changed in between comes with the older `answeredAt`, whose mark is refused.
        val photos = attachmentReader.forSubmissions(rows.take(size).map { it.submissionId })
        cursorPageOf(rows, size, { Cursor.encode(it.userName, it.userId) }) {
            toAnswerRow(it, questionId, question.content, photos[it.submissionId].orEmpty())
        }
    }

    /**
     * The option texts of a question as its key compares them: trimmed, a blank one left out. Two options of
     * one text are one: an answer holds the text, so nothing tells them apart.
     */
    private fun optionTexts(question: Question): List<String> {
        // The column allows null, and Hibernate sets it past the property's type.
        val meta: Map<String, Any>? = question.meta
        return (meta?.get("options") as? List<*>).orEmpty()
            .mapNotNull { ((it as? Map<*, *>)?.get("text") as? String)?.trim() }
            .filter { it.isNotEmpty() }
            .distinct()
    }

    private fun toAnswerRow(
        row: QuestionAnswerRow,
        questionId: String,
        questionContent: String,
        photos: List<AttachmentResponse>
    ) = ReviewAnswerRow(
        user = UserSummary(row.userId, row.userName, row.email, row.avatarUrl),
        submissionId = row.submissionId,
        answer = StudentAnswerResponse(
            id = row.answerId,
            questionId = questionId,
            questionContent = questionContent,
            answer = row.answer,
            teacherComment = row.teacherComment,
            createdAt = row.createdAt,
            updatedAt = row.updatedAt,
            mark = row.mark,
            markSource = row.markSource,
            answeredAt = row.answeredAt
        ),
        attachments = photos
    )

    private fun toStudentRow(row: StudentWorkRow) = ReviewStudentRow(
        user = UserSummary(row.id, row.name, row.email, row.avatarUrl),
        exercisesHandedIn = row.exercisesHandedIn,
        exerciseCount = row.exerciseCount,
        toMark = row.toMark,
        right = row.right,
        wrong = row.wrong,
        comments = row.comments
    )

    private fun <T : Any> read(transaction: TransactionTemplate = transactionTemplate, block: () -> T): Mono<T> =
        Mono.fromCallable { transaction.execute { block() }!! }.subscribeOn(Schedulers.boundedElastic())

    /** The lesson's course, once the caller is known to teach it. A hidden lesson is not found. */
    private fun requireTeacherOfLesson(lessonId: String, callerId: String): String {
        val courseId = lessonRepo.findCourseAuthByLessonId(lessonId)?.courseId
            ?: throw ResourceNotFoundException("Lesson not found with id: $lessonId")
        requireTeacher(courseId, callerId)
        return courseId
    }

    /** The only gate: the web app's own page guards let everyone through. */
    private fun requireTeacher(courseId: String, callerId: String) {
        if (!enrollmentService.isTeacherInCourse(courseId, callerId)) {
            throw UnauthorizedException("Only teachers can review students' work")
        }
    }
}
