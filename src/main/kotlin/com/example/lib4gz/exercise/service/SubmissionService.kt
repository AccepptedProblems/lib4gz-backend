package com.example.lib4gz.exercise.service

import com.example.lib4gz.auth.repo.UserRepo
import com.example.lib4gz.common.exception.BadRequestException
import com.example.lib4gz.common.exception.ResourceNotFoundException
import com.example.lib4gz.common.exception.UnauthorizedException
import com.example.lib4gz.common.notification.NotifierService
import com.example.lib4gz.courses.service.EnrollmentService
import com.example.lib4gz.exercise.model.entity.AnswerMark
import com.example.lib4gz.exercise.model.entity.AttachmentStatus
import com.example.lib4gz.exercise.model.entity.Exercise
import com.example.lib4gz.exercise.model.entity.ExerciseType
import com.example.lib4gz.exercise.model.entity.MarkSource
import com.example.lib4gz.exercise.model.entity.StudentAnswer
import com.example.lib4gz.exercise.model.entity.Submission
import com.example.lib4gz.exercise.model.entity.SubmissionStatus
import com.example.lib4gz.exercise.model.mapper.SubmissionMapper
import com.example.lib4gz.exercise.model.payload.*
import com.example.lib4gz.exercise.repo.ExerciseRepo
import com.example.lib4gz.exercise.repo.QuestionRepo
import com.example.lib4gz.exercise.repo.StudentAnswerRepo
import com.example.lib4gz.exercise.repo.SubmissionAttachmentRepo
import com.example.lib4gz.exercise.repo.SubmissionRepo
import jakarta.persistence.EntityManager
import org.slf4j.LoggerFactory
import org.springframework.http.HttpStatus
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import org.springframework.transaction.support.TransactionTemplate
import org.springframework.web.server.ResponseStatusException
import reactor.core.publisher.Flux
import reactor.core.publisher.Mono
import reactor.core.scheduler.Schedulers

interface SubmissionService {

    fun createOrUpdateSubmission(exerciseId: String, userId: String, request: CreateSubmissionRequest): Mono<SubmissionResponse>

    fun getSubmission(submissionId: String, userId: String): Mono<SubmissionResponse>

    fun getUserSubmissionForExercise(exerciseId: String, userId: String): Mono<SubmissionResponse>

    fun listExerciseSubmissions(exerciseId: String, userId: String): Flux<SubmissionResponse>

    fun submitForReview(submissionId: String, userId: String): Mono<SubmissionResponse>

    fun approveSubmission(submissionId: String, teacherId: String): Mono<SubmissionResponse>

    fun requestRevision(submissionId: String, teacherId: String, feedback: String?): Mono<SubmissionResponse>

    /** A blank [comment] removes the answer's comment. */
    fun addTeacherComment(answerId: String, teacherId: String, comment: String): Mono<SubmissionResponse>

    /**
     * Sets the teacher's mark, or clears it when the request's is null. 409 when the answer has changed
     * since the teacher's screen loaded it.
     */
    fun markAnswer(answerId: String, teacherId: String, request: MarkRequest): Mono<StudentAnswerResponse>
}

/**
 * Every write to a submission's answers (save, hand-in, mark, comment) is one transaction in one order:
 * read ids and the exercise, take the locks ([lockKey], then `SubmissionRepo.findForUpdate`), and only
 * then load the answers. Hibernate writes an answer's whole row, so an answer loaded before the lock
 * would write another person's change back to what it was.
 */
@Service
@Transactional
class SubmissionServiceImpl(
    private val submissionRepo: SubmissionRepo,
    private val studentAnswerRepo: StudentAnswerRepo,
    private val exerciseRepo: ExerciseRepo,
    private val questionRepo: QuestionRepo,
    private val userRepo: UserRepo,
    private val exerciseService: ExerciseService,
    private val enrollmentService: EnrollmentService,
    private val submissionMapper: SubmissionMapper,
    private val transactionTemplate: TransactionTemplate,
    private val entityManager: EntityManager,
    private val attachmentReader: AttachmentReader,
    private val attachmentRepo: SubmissionAttachmentRepo,
    private val notifierService: NotifierService
) : SubmissionService {

    private val log = LoggerFactory.getLogger(SubmissionServiceImpl::class.java)

    override fun createOrUpdateSubmission(exerciseId: String, userId: String, request: CreateSubmissionRequest): Mono<SubmissionResponse> {
        return Mono.fromCallable {
            // One transaction with a fixed number of reads. A save that collides with another on a
            // unique key fails at commit and the handler answers 409; nothing here catches it.
            val (submission, answers) = inTransaction {
                val exercise = exerciseRepo.findById(exerciseId).orElseThrow {
                    ResourceNotFoundException("Exercise not found with id: $exerciseId")
                }

                val courseId = exerciseService.getCourseIdByExercise(exerciseId)

                // Only enrolled learners can create submissions
                if (!enrollmentService.isEnrolledInCourse(courseId, userId)) {
                    throw UnauthorizedException("You must be enrolled in the course to submit")
                }

                lockKey(exercise)

                val user = userRepo.findById(userId).orElseThrow {
                    ResourceNotFoundException("User not found with id: $userId")
                }

                // A question named twice keeps the later text.
                val texts = request.answers.associate { it.questionId to it.answer }
                val questions = questionRepo.findAllById(texts.keys).associateBy { it.id }
                for (answerRequest in request.answers) {
                    val question = questions[answerRequest.questionId]
                        ?: throw ResourceNotFoundException("Question not found with id: ${answerRequest.questionId}")
                    if (question.exerciseId != exerciseId) {
                        throw BadRequestException("Question ${answerRequest.questionId} does not belong to exercise $exerciseId")
                    }
                }

                // New rows are persisted, not passed to a repository save: save reads each row by id first.
                val found = submissionRepo.findForUpdate(exerciseId, userId)
                val submission = found
                    ?: Submission(exercise = exercise, user = user, status = SubmissionStatus.DRAFT)
                        .also { entityManager.persist(it) }
                // The key marks handed-in work only, so a draft's autosave does not ask.
                if (submission.isHandedIn()) checkType(exercise)

                // Its questions come in the same read. Answers to deleted questions stay out, as in every read.
                val existing = if (found == null) emptyList()
                else studentAnswerRepo.findBySubmissionIdInOrderedFetchQuestion(listOf(submission.id))
                // These rows are managed: a changed text is written by the commit, with no call here.
                val changed = existing.filter {
                    texts.containsKey(it.question.id) && isTextChange(it.answer, texts[it.question.id])
                }
                changed.forEach {
                    it.answer = texts[it.question.id]
                    it.answerChanged()
                }
                // Created in question-id order, so two saves creating the same answers end in 409, not a deadlock.
                val answered = existing.map { it.question.id }.toSet()
                val created = texts.filterKeys { it !in answered }.toSortedMap().map { (questionId, text) ->
                    StudentAnswer(question = questions.getValue(questionId), submission = submission, answer = text)
                }
                if (submission.isHandedIn()) (changed + created).forEach { markByKey(exercise, it) }
                created.forEach { entityManager.persist(it) }
                submission to (existing + created)
            }

            responseAfterCommit(submission, answers)
        }.subscribeOn(Schedulers.boundedElastic())
    }

    override fun getSubmission(submissionId: String, userId: String): Mono<SubmissionResponse> {
        return Mono.fromCallable {
            val submission = submissionRepo.findById(submissionId).orElseThrow {
                ResourceNotFoundException("Submission not found with id: $submissionId")
            }

            val courseId = exerciseService.getCourseIdByExercise(submission.exercise.id)

            // Users can view their own submissions, teachers can view all
            val isSelf = submission.user.id == userId
            val isTeacher = enrollmentService.isTeacherInCourse(courseId, userId)

            if (!isSelf && !isTeacher) {
                throw UnauthorizedException("You do not have access to this submission")
            }

            buildSubmissionResponse(submission)
        }.subscribeOn(Schedulers.boundedElastic())
    }

    override fun getUserSubmissionForExercise(exerciseId: String, userId: String): Mono<SubmissionResponse> {
        return Mono.fromCallable {
            val submission = submissionRepo.findByExercise_IdAndUser_Id(exerciseId, userId)
            submission?.let { buildSubmissionResponse(it) }
        }.subscribeOn(Schedulers.boundedElastic())
    }

    override fun listExerciseSubmissions(exerciseId: String, userId: String): Flux<SubmissionResponse> {
        return Mono.fromCallable {
            // Verify exercise exists
            if (!exerciseRepo.existsById(exerciseId)) {
                throw ResourceNotFoundException("Exercise not found with id: $exerciseId")
            }

            val courseId = exerciseService.getCourseIdByExercise(exerciseId)

            // Check if user has access
            if (!enrollmentService.isEnrolledInCourse(courseId, userId)) {
                throw UnauthorizedException("You do not have access to this exercise")
            }

            val isTeacher = enrollmentService.isTeacherInCourse(courseId, userId)

            // Teachers see all submissions, learners only see their own
            val submissions = if (isTeacher) {
                submissionRepo.findByExercise_Id(exerciseId)
            } else {
                val userSubmission = submissionRepo.findByExercise_IdAndUser_Id(exerciseId, userId)
                if (userSubmission != null) listOf(userSubmission) else emptyList()
            }

            submissions.map { buildSubmissionResponse(it) }
        }.flatMapMany { Flux.fromIterable(it) }
         .subscribeOn(Schedulers.boundedElastic())
    }

    override fun submitForReview(submissionId: String, userId: String): Mono<SubmissionResponse> {
        return Mono.fromCallable {
            val (submission, answers, work) = inTransaction {
                val owner = submissionRepo.findOwner(submissionId)
                    ?: throw ResourceNotFoundException("Submission not found with id: $submissionId")

                // Only the owner can submit
                if (owner.userId != userId) {
                    throw UnauthorizedException("You can only submit your own submission")
                }

                // Refused as saving answers is: a removed member keeps an INACTIVE row and their submission.
                val exercise = visibleExercise(owner.exerciseId)
                if (!enrollmentService.isEnrolledInCourse(exercise.lesson.module.course.id, userId)) {
                    throw UnauthorizedException("You must be enrolled in the course to submit")
                }

                lockKey(exercise)
                val submission = submissionRepo.findForUpdate(exercise.id, userId)
                    ?: throw ResourceNotFoundException("Submission not found with id: $submissionId")
                checkType(exercise)
                val existing = studentAnswerRepo.findBySubmissionIdInOrderedFetchQuestion(listOf(submission.id))
                // A hand-in of photos only has no answer row, and a mark needs one.
                val created = if (exercise.type == ExerciseType.OPEN_ANSWER && existing.isEmpty()) {
                    questionRepo.findByExerciseIdOrderByOrderIndexAsc(exercise.id).take(1)
                        .map { StudentAnswer(question = it, submission = submission) }
                } else emptyList()
                created.forEach { entityManager.persist(it) }

                val answers = existing + created
                answers.forEach { markByKey(exercise, it) }
                submission.submit()
                Triple(submission, answers, workOf(exercise, userId))
            }

            // The hand-in has committed: a failed lookup of the teachers must not answer an error.
            try {
                notifierService.submissionHandedIn(
                    studentId = work.studentId, teacherIds = enrollmentService.teacherIdsOfCourse(work.courseId),
                    courseId = work.courseId, courseTitle = work.courseTitle,
                    lessonId = work.lessonId, lessonTitle = work.lessonTitle
                )
            } catch (e: Exception) {
                log.error("Telling the teachers of course {} about a hand-in failed", work.courseId, e)
            }

            responseAfterCommit(submission, answers)
        }.subscribeOn(Schedulers.boundedElastic())
    }

    override fun approveSubmission(submissionId: String, teacherId: String): Mono<SubmissionResponse> {
        return Mono.fromCallable {
            val submission = submissionRepo.findById(submissionId).orElseThrow {
                ResourceNotFoundException("Submission not found with id: $submissionId")
            }

            val courseId = exerciseService.getCourseIdByExercise(submission.exercise.id)

            // Only teachers can approve
            if (!enrollmentService.isTeacherInCourse(courseId, teacherId)) {
                throw UnauthorizedException("Only teachers can approve submissions")
            }
            val titles = exerciseRepo.findTitles(submission.exercise.id)

            try {
                submission.approve()
            } catch (e: IllegalArgumentException) {
                throw BadRequestException(e.message ?: "Invalid submission state")
            }

            val savedSubmission = submissionRepo.save(submission)
            if (titles != null) {
                notifierService.submissionApproved(
                    teacherId = teacherId, studentId = submission.user.id, submissionId = submissionId,
                    courseId = courseId, courseTitle = titles.courseTitle,
                    lessonId = titles.lessonId, lessonTitle = titles.lessonTitle, exerciseTitle = titles.exerciseTitle
                )
            }
            buildSubmissionResponse(savedSubmission)
        }.subscribeOn(Schedulers.boundedElastic())
    }

    override fun requestRevision(submissionId: String, teacherId: String, feedback: String?): Mono<SubmissionResponse> {
        return Mono.fromCallable {
            val submission = submissionRepo.findById(submissionId).orElseThrow {
                ResourceNotFoundException("Submission not found with id: $submissionId")
            }

            val courseId = exerciseService.getCourseIdByExercise(submission.exercise.id)

            // Only teachers can request revision
            if (!enrollmentService.isTeacherInCourse(courseId, teacherId)) {
                throw UnauthorizedException("Only teachers can request revisions")
            }
            val titles = exerciseRepo.findTitles(submission.exercise.id)

            try {
                submission.requestRevision()
            } catch (e: IllegalArgumentException) {
                throw BadRequestException(e.message ?: "Invalid submission state")
            }

            val savedSubmission = submissionRepo.save(submission)
            if (titles != null) {
                notifierService.revisionRequested(
                    teacherId = teacherId, studentId = submission.user.id, submissionId = submissionId,
                    courseId = courseId, courseTitle = titles.courseTitle,
                    lessonId = titles.lessonId, lessonTitle = titles.lessonTitle, exerciseTitle = titles.exerciseTitle
                )
            }
            buildSubmissionResponse(savedSubmission)
        }.subscribeOn(Schedulers.boundedElastic())
    }

    override fun addTeacherComment(answerId: String, teacherId: String, comment: String): Mono<SubmissionResponse> {
        return Mono.fromCallable {
            val (locked, text) = inTransaction {
                val locked = lockForTeacher(answerId, teacherId, "Only teachers can add comments")
                val text = comment.trim()
                if (text.length > MAX_COMMENT_LENGTH) throw BadRequestException(COMMENT_TOO_LONG)
                locked.answer.teacherComment = text.ifEmpty { null }
                locked to text
            }

            if (text.isNotEmpty()) tellReviewed(teacherId, locked.work)

            responseAfterCommit(locked.submission, locked.answers)
        }.subscribeOn(Schedulers.boundedElastic())
    }

    override fun markAnswer(answerId: String, teacherId: String, request: MarkRequest): Mono<StudentAnswerResponse> {
        return Mono.fromCallable {
            val answeredAt = request.answeredAt ?: throw BadRequestException(NO_ANSWERED_AT)
            val mark = request.mark?.let { name ->
                AnswerMark.entries.find { it.name == name } ?: throw BadRequestException(NO_SUCH_MARK)
            }
            val (marked, work) = inTransaction {
                val (submission, _, answer, work) = lockForTeacher(answerId, teacherId, "Only teachers can mark answers")
                if (!submission.isHandedIn()) throw BadRequestException(NOT_HANDED_IN)
                // Before the check for an answer: only a 409 makes the web app show the answer as it is now.
                if (answer.answeredAt != answeredAt) throw ResponseStatusException(HttpStatus.CONFLICT, ANSWER_CHANGED)
                if (!hasAnswer(answer)) throw BadRequestException(NOTHING_TO_MARK)
                answer.mark = mark
                answer.markSource = if (mark == null) null else MarkSource.TEACHER
                answer to work
            }

            if (mark != null) tellReviewed(teacherId, work)

            // After the commit, so the answer carries its new updatedAt.
            submissionMapper.toAnswerResponse(marked, marked.question)
        }.subscribeOn(Schedulers.boundedElastic())
    }

    /** Whose work in which lesson, as plain values: what a notice names, read inside the transaction. */
    private data class StudentWork(
        val studentId: String, val courseId: String, val courseTitle: String, val lessonId: String, val lessonTitle: String
    )

    private fun workOf(exercise: Exercise, studentId: String): StudentWork {
        val lesson = exercise.lesson
        val course = lesson.module.course
        return StudentWork(studentId, course.id, course.title, lesson.id, lesson.title)
    }

    /** Call it after the commit. */
    private fun tellReviewed(teacherId: String, work: StudentWork) = notifierService.answersReviewed(
        teacherId = teacherId, studentId = work.studentId,
        courseId = work.courseId, courseTitle = work.courseTitle,
        lessonId = work.lessonId, lessonTitle = work.lessonTitle
    )

    private data class LockedAnswer(
        val submission: Submission, val answers: List<StudentAnswer>, val answer: StudentAnswer, val work: StudentWork
    )

    /** The answer, its submission and that submission's answers, loaded under the locks, for a teacher of the course. */
    private fun lockForTeacher(answerId: String, teacherId: String, refusal: String): LockedAnswer {
        val notFound = { ResourceNotFoundException("Answer not found with id: $answerId") }
        val owner = studentAnswerRepo.findOwner(answerId) ?: throw notFound()
        val exercise = visibleExercise(owner.exerciseId)
        if (!enrollmentService.isTeacherInCourse(exercise.lesson.module.course.id, teacherId)) {
            throw UnauthorizedException(refusal)
        }
        lockKey(exercise)
        val submission = submissionRepo.findForUpdate(exercise.id, owner.userId) ?: throw notFound()
        checkType(exercise)
        // An answer to a deleted question is not among them.
        val answers = studentAnswerRepo.findBySubmissionIdInOrderedFetchQuestion(listOf(submission.id))
        val answer = answers.find { it.id == answerId } ?: throw notFound()
        return LockedAnswer(submission, answers, answer, workOf(exercise, owner.userId))
    }

    /** Loaded before the submission, which cannot be loaded while its exercise is hidden. */
    private fun visibleExercise(exerciseId: String): Exercise = exerciseRepo.findById(exerciseId).orElseThrow {
        ResourceNotFoundException("Exercise not found with id: $exerciseId")
    }

    /**
     * Holds a multiple-choice exercise's row, shared, until the transaction ends, so its key cannot
     * change meanwhile. The first lock taken, and before the questions are read: they hold the key.
     * Other types have no key and take no lock here.
     */
    private fun lockKey(exercise: Exercise) {
        if (exercise.type == ExerciseType.MULTIPLE_CHOICE && attachmentRepo.lockVisibleExercise(exercise.id) == null) {
            throw ResourceNotFoundException("Exercise not found with id: ${exercise.id}")
        }
    }

    /** The exercise's type changed between the first read and the locks. [inTransaction] catches it. */
    private class TypeChangedException : RuntimeException()

    /**
     * Runs [write] in one transaction, and once more from the start when [checkType] stopped it: the
     * second run reads the new type and takes its locks. A type that changed again is a 409.
     */
    private fun <T : Any> inTransaction(write: () -> T): T {
        repeat(2) {
            try {
                return transactionTemplate.execute { write() }!!
            } catch (_: TypeChangedException) {
                // Rolled back with nothing written.
            }
        }
        throw ResponseStatusException(HttpStatus.CONFLICT, EXERCISE_CHANGED)
    }

    /**
     * [lockKey] went by the type read before any lock. Called under the submission's lock, before its
     * answers are loaded: from here on the type cannot become multiple choice until this transaction
     * ends, because that change waits for the exercise's submissions. An open answer's type never changes.
     */
    private fun checkType(exercise: Exercise) {
        if (exercise.type == ExerciseType.OPEN_ANSWER) return
        val type = exerciseRepo.findType(exercise.id)
            ?: throw ResourceNotFoundException("Exercise not found with id: ${exercise.id}")
        if (type != exercise.type) throw TypeChangedException()
    }

    /**
     * Marks an answer of work handed in, or being handed in, by its question's key, under [lockKey]. No key,
     * a blank text or a teacher's mark leaves it as it is. The bulk half of the rule is `followKey`.
     */
    private fun markByKey(exercise: Exercise, answer: StudentAnswer) {
        val text = answer.answer
        if (exercise.type != ExerciseType.MULTIPLE_CHOICE || answer.markSource == MarkSource.TEACHER ||
            text == null || AnswerText.isBlank(text)
        ) return
        val rightTexts = QuestionKey.rightTexts(answer.question)
        if (rightTexts.isEmpty()) return
        answer.mark = QuestionKey.markOf(text, rightTexts)
        answer.markSource = MarkSource.KEY
    }

    /** From one blank to another is no change: the autosave sends a question left empty as null or "". */
    private fun isTextChange(before: String?, after: String?): Boolean =
        before != after && !(AnswerText.isBlank(before) && AnswerText.isBlank(after))

    /** Text, or a stored photo of an open answer. Under the submission's lock, which photo changes take too. */
    private fun hasAnswer(answer: StudentAnswer): Boolean =
        !AnswerText.isBlank(answer.answer) ||
            answer.submission.exercise.type == ExerciseType.OPEN_ANSWER &&
            attachmentRepo.countBySubmission_IdAndStatusIn(answer.submission.id, listOf(AttachmentStatus.READY)) > 0

    /** Call it after the commit: the commit sets the `updatedAt` of the rows it writes. */
    private fun responseAfterCommit(submission: Submission, answers: List<StudentAnswer>): SubmissionResponse {
        val ordered = answers.sortedBy { it.question.orderIndex }
        return submissionMapper.toResponse(
            submission, ordered, ordered.associate { it.question.id to it.question },
            attachmentReader.forSubmission(submission.id)
        )
    }

    private fun buildSubmissionResponse(submission: Submission): SubmissionResponse {
        val answers = studentAnswerRepo.findBySubmissionIdOrderedByQuestion(submission.id)
        val questionIds = answers.map { it.question.id }
        val questions = if (questionIds.isNotEmpty()) {
            questionRepo.findAllById(questionIds).associateBy { it.id }
        } else {
            emptyMap()
        }
        return submissionMapper.toResponse(submission, answers, questions, attachmentReader.forSubmission(submission.id))
    }

    companion object {
        const val MAX_COMMENT_LENGTH = 5_000
        const val COMMENT_TOO_LONG = "A comment can have up to 5,000 characters."
        const val NO_ANSWERED_AT = "The mark did not say which answer it is for. Reload the page and try again."
        const val NO_SUCH_MARK = "Mark an answer right or wrong."
        const val NOT_HANDED_IN = "This work has not been handed in."
        const val NOTHING_TO_MARK = "There is no answer to mark."
        const val EXERCISE_CHANGED = "The teacher is changing this exercise. Try again."
        const val ANSWER_CHANGED = "This answer changed. Here is the latest."
    }
}
