package com.example.lib4gz.exercise.service

import com.example.lib4gz.auth.repo.UserRepo
import com.example.lib4gz.common.exception.BadRequestException
import com.example.lib4gz.common.exception.ResourceNotFoundException
import com.example.lib4gz.common.exception.UnauthorizedException
import com.example.lib4gz.courses.service.EnrollmentService
import com.example.lib4gz.exercise.model.entity.StudentAnswer
import com.example.lib4gz.exercise.model.entity.Submission
import com.example.lib4gz.exercise.model.entity.SubmissionStatus
import com.example.lib4gz.exercise.model.mapper.SubmissionMapper
import com.example.lib4gz.exercise.model.payload.*
import com.example.lib4gz.exercise.repo.ExerciseRepo
import com.example.lib4gz.exercise.repo.QuestionRepo
import com.example.lib4gz.exercise.repo.StudentAnswerRepo
import com.example.lib4gz.exercise.repo.SubmissionRepo
import jakarta.persistence.EntityManager
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import org.springframework.transaction.support.TransactionTemplate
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

    fun addTeacherComment(answerId: String, teacherId: String, comment: String): Mono<SubmissionResponse>
}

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
    private val attachmentReader: AttachmentReader
) : SubmissionService {

    override fun createOrUpdateSubmission(exerciseId: String, userId: String, request: CreateSubmissionRequest): Mono<SubmissionResponse> {
        return Mono.fromCallable {
            // One transaction with a fixed number of reads. A save that collides with another on a
            // unique key fails at commit and the handler answers 409; nothing here catches it.
            val (submission, answers) = transactionTemplate.execute {
                val exercise = exerciseRepo.findById(exerciseId).orElseThrow {
                    ResourceNotFoundException("Exercise not found with id: $exerciseId")
                }

                val courseId = exerciseService.getCourseIdByExercise(exerciseId)

                // Only enrolled learners can create submissions
                if (!enrollmentService.isEnrolledInCourse(courseId, userId)) {
                    throw UnauthorizedException("You must be enrolled in the course to submit")
                }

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
                val found = submissionRepo.findByExercise_IdAndUser_Id(exerciseId, userId)
                val submission = found
                    ?: Submission(exercise = exercise, user = user, status = SubmissionStatus.DRAFT)
                        .also { entityManager.persist(it) }

                // Its questions come in the same read. Answers to deleted questions stay out, as in every read.
                val existing = if (found == null) emptyList()
                else studentAnswerRepo.findBySubmissionIdInOrderedFetchQuestion(listOf(submission.id))
                // These rows are managed: a changed text is written by the commit, with no call here.
                existing.filter { texts.containsKey(it.question.id) && it.answer != texts[it.question.id] }
                    .forEach { it.answer = texts[it.question.id] }
                // Created in question-id order, so two saves creating the same answers end in 409, not a deadlock.
                val answered = existing.map { it.question.id }.toSet()
                val created = texts.filterKeys { it !in answered }.toSortedMap().map { (questionId, text) ->
                    StudentAnswer(question = questions.getValue(questionId), submission = submission, answer = text)
                }
                created.forEach { entityManager.persist(it) }
                submission to (existing + created)
            }!!

            // After the commit, so a changed answer carries its new updatedAt.
            val ordered = answers.sortedBy { it.question.orderIndex }
            submissionMapper.toResponse(
                submission, ordered, ordered.associate { it.question.id to it.question },
                attachmentReader.forSubmission(submission.id)
            )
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
            val submission = submissionRepo.findById(submissionId).orElseThrow {
                ResourceNotFoundException("Submission not found with id: $submissionId")
            }

            // Only the owner can submit
            if (submission.user.id != userId) {
                throw UnauthorizedException("You can only submit your own submission")
            }

            // Refused as saving answers is: a removed member keeps an INACTIVE row and their submission.
            // The course comes from the loaded submission: entities have no lazy proxies, so no query.
            if (!enrollmentService.isEnrolledInCourse(submission.exercise.lesson.module.course.id, userId)) {
                throw UnauthorizedException("You must be enrolled in the course to submit")
            }

            try {
                submission.submit()
            } catch (e: IllegalArgumentException) {
                throw BadRequestException(e.message ?: "Invalid submission state")
            }

            val savedSubmission = submissionRepo.save(submission)
            buildSubmissionResponse(savedSubmission)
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

            try {
                submission.approve()
            } catch (e: IllegalArgumentException) {
                throw BadRequestException(e.message ?: "Invalid submission state")
            }

            val savedSubmission = submissionRepo.save(submission)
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

            try {
                submission.requestRevision()
            } catch (e: IllegalArgumentException) {
                throw BadRequestException(e.message ?: "Invalid submission state")
            }

            val savedSubmission = submissionRepo.save(submission)
            buildSubmissionResponse(savedSubmission)
        }.subscribeOn(Schedulers.boundedElastic())
    }

    override fun addTeacherComment(answerId: String, teacherId: String, comment: String): Mono<SubmissionResponse> {
        return Mono.fromCallable {
            val answer = studentAnswerRepo.findById(answerId).orElseThrow {
                ResourceNotFoundException("Answer not found with id: $answerId")
            }

            val courseId = exerciseService.getCourseIdByExercise(answer.submission.exercise.id)

            // Only teachers can add comments
            if (!enrollmentService.isTeacherInCourse(courseId, teacherId)) {
                throw UnauthorizedException("Only teachers can add comments")
            }

            answer.teacherComment = comment
            studentAnswerRepo.save(answer)

            buildSubmissionResponse(answer.submission)
        }.subscribeOn(Schedulers.boundedElastic())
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
}
