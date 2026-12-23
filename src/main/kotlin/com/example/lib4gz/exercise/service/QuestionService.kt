package com.example.lib4gz.exercise.service

import com.example.lib4gz.common.exception.BadRequestException
import com.example.lib4gz.common.exception.ResourceNotFoundException
import com.example.lib4gz.common.exception.UnauthorizedException
import com.example.lib4gz.courses.service.EnrollmentService
import com.example.lib4gz.exercise.model.entity.ExerciseType
import com.example.lib4gz.exercise.model.entity.Question
import com.example.lib4gz.exercise.model.entity.QuestionVisibility
import com.example.lib4gz.exercise.model.mapper.QuestionMapper
import com.example.lib4gz.exercise.model.payload.*
import com.example.lib4gz.exercise.repo.ExerciseRepo
import com.example.lib4gz.exercise.repo.QuestionRepo
import com.example.lib4gz.exercise.repo.StudentAnswerRepo
import com.example.lib4gz.exercise.repo.SubmissionAttachmentRepo
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import org.springframework.transaction.support.TransactionTemplate
import reactor.core.publisher.Flux
import reactor.core.publisher.Mono
import reactor.core.scheduler.Schedulers

interface QuestionService {

    fun createQuestions(exerciseId: String, userId: String, request: CreateQuestionsRequest): Flux<QuestionResponse>

    fun updateQuestions(exerciseId: String, userId: String, request: UpdateQuestionsRequest): Mono<QuestionsResponse>

    fun getQuestionsByExercise(exerciseId: String, userId: String): Flux<QuestionResponse>

    fun getVisibleQuestionsByExercise(exerciseId: String, userId: String): Flux<QuestionResponse>
}

@Service
@Transactional
class QuestionServiceImpl(
    private val questionRepo: QuestionRepo,
    private val exerciseRepo: ExerciseRepo,
    private val exerciseService: ExerciseService,
    private val enrollmentService: EnrollmentService,
    private val questionMapper: QuestionMapper,
    private val transactionTemplate: TransactionTemplate,
    private val studentAnswerRepo: StudentAnswerRepo,
    private val attachmentRepo: SubmissionAttachmentRepo
) : QuestionService {

    override fun createQuestions(exerciseId: String, userId: String, request: CreateQuestionsRequest): Flux<QuestionResponse> {
        return Mono.fromCallable {
            // Verify exercise exists
            if (!exerciseRepo.existsById(exerciseId)) {
                throw ResourceNotFoundException("Exercise not found with id: $exerciseId")
            }

            val courseId = exerciseService.getCourseIdByExercise(exerciseId)

            // Only teachers can create questions
            if (!enrollmentService.isTeacherInCourse(courseId, userId)) {
                throw UnauthorizedException("Only teachers can create questions")
            }

            rejectOpenAnswer(exerciseId)

            // One transaction: a bad question undoes them all.
            val savedQuestions = transactionTemplate.execute {
                lockExercise(exerciseId)

                // Get current max order index
                var currentMaxIndex = questionRepo.findMaxOrderIndexByExerciseId(exerciseId) ?: -1

                questionRepo.saveAll(request.questions.map { item ->
                    Question(
                        exerciseId = exerciseId,
                        content = item.content,
                        orderIndex = item.orderIndex ?: ++currentMaxIndex,
                        meta = item.meta,
                        visibility = item.visibility
                    )
                })
            }!!
            savedQuestions.map { questionMapper.toResponse(it, forTeacher = true) }
        }.flatMapMany { Flux.fromIterable(it) }
         .subscribeOn(Schedulers.boundedElastic())
    }

    override fun updateQuestions(exerciseId: String, userId: String, request: UpdateQuestionsRequest): Mono<QuestionsResponse> {
        return Mono.fromCallable {
            // Verify exercise exists
            if (!exerciseRepo.existsById(exerciseId)) {
                throw ResourceNotFoundException("Exercise not found with id: $exerciseId")
            }

            val courseId = exerciseService.getCourseIdByExercise(exerciseId)

            // Only teachers can update questions
            if (!enrollmentService.isTeacherInCourse(courseId, userId)) {
                throw UnauthorizedException("Only teachers can update questions")
            }

            rejectOpenAnswer(exerciseId)

            val created = mutableListOf<Question>()
            val updated = mutableListOf<Question>()
            val deleted = mutableListOf<String>()

            // One transaction: a bad item undoes them all.
            transactionTemplate.execute {
                val type = lockExercise(exerciseId)
                // The key of each changed question as it stood before the batch.
                val keysBefore = mutableMapOf<String, Set<String>>()

                var currentMaxIndex = questionRepo.findMaxOrderIndexByExerciseId(exerciseId) ?: -1

                for (item in request.questions) {
                    when (item.action) {
                        QuestionAction.CREATE -> {
                            if (item.content.isNullOrBlank()) {
                                throw BadRequestException("Content is required for CREATE action")
                            }
                            val orderIndex = item.orderIndex ?: ++currentMaxIndex
                            val question = Question(
                                exerciseId = exerciseId,
                                content = item.content,
                                orderIndex = orderIndex,
                                meta = item.meta ?: emptyMap(),
                                visibility = item.visibility ?: QuestionVisibility.VISIBLE
                            )
                            created.add(questionRepo.save(question))
                        }

                        QuestionAction.UPDATE -> {
                            if (item.questionId == null) {
                                throw BadRequestException("questionId is required for UPDATE action")
                            }
                            val question = questionRepo.findById(item.questionId).orElseThrow {
                                ResourceNotFoundException("Question not found with id: ${item.questionId}")
                            }
                            // Verify question belongs to this exercise
                            if (question.exerciseId != exerciseId) {
                                throw BadRequestException("Question ${item.questionId} does not belong to exercise $exerciseId")
                            }
                            keysBefore.putIfAbsent(question.id, QuestionKey.rightTexts(question))
                            item.content?.let { question.content = it }
                            item.orderIndex?.let { question.orderIndex = it }
                            item.meta?.let { question.meta = it }
                            item.visibility?.let { question.visibility = it }
                            updated.add(questionRepo.save(question))
                        }

                        QuestionAction.DELETE -> {
                            if (item.questionId == null) {
                                throw BadRequestException("questionId is required for DELETE action")
                            }
                            val question = questionRepo.findById(item.questionId).orElseThrow {
                                ResourceNotFoundException("Question not found with id: ${item.questionId}")
                            }
                            // Verify question belongs to this exercise
                            if (question.exerciseId != exerciseId) {
                                throw BadRequestException("Question ${item.questionId} does not belong to exercise $exerciseId")
                            }
                            // Soft delete handled by @SQLDelete
                            questionRepo.delete(question)
                            deleted.add(item.questionId)
                        }
                    }
                }

                if (type == ExerciseType.MULTIPLE_CHOICE) {
                    for (question in updated.distinctBy { it.id }) {
                        val key = QuestionKey.rightTexts(question)
                        if (key != keysBefore[question.id]) studentAnswerRepo.followKey(question, key)
                    }
                }
            }

            // After the commit, so each question carries its new updatedAt.
            QuestionsResponse(
                created = created.map { questionMapper.toResponse(it, forTeacher = true) },
                updated = updated.map { questionMapper.toResponse(it, forTeacher = true) },
                deleted = deleted
            )
        }.subscribeOn(Schedulers.boundedElastic())
    }

    override fun getQuestionsByExercise(exerciseId: String, userId: String): Flux<QuestionResponse> {
        return Mono.fromCallable {
            // Verify exercise exists
            if (!exerciseRepo.existsById(exerciseId)) {
                throw ResourceNotFoundException("Exercise not found with id: $exerciseId")
            }

            val courseId = exerciseService.getCourseIdByExercise(exerciseId)

            // Check if user has access to this course
            if (!enrollmentService.isEnrolledInCourse(courseId, userId)) {
                throw UnauthorizedException("You do not have access to this exercise")
            }

            // Teachers see all questions, learners only see visible ones
            val isTeacher = enrollmentService.isTeacherInCourse(courseId, userId)
            val questions = if (isTeacher) {
                questionRepo.findByExerciseIdOrderByOrderIndexAsc(exerciseId)
            } else {
                questionRepo.findByExerciseIdAndVisibility(exerciseId, QuestionVisibility.VISIBLE)
                    .sortedBy { it.orderIndex }
            }

            questions.map { questionMapper.toResponse(it, forTeacher = isTeacher) }
        }.flatMapMany { Flux.fromIterable(it) }
         .subscribeOn(Schedulers.boundedElastic())
    }

    override fun getVisibleQuestionsByExercise(exerciseId: String, userId: String): Flux<QuestionResponse> {
        return Mono.fromCallable {
            // Verify exercise exists
            if (!exerciseRepo.existsById(exerciseId)) {
                throw ResourceNotFoundException("Exercise not found with id: $exerciseId")
            }

            val courseId = exerciseService.getCourseIdByExercise(exerciseId)

            // Check if user has access to this course
            if (!enrollmentService.isEnrolledInCourse(courseId, userId)) {
                throw UnauthorizedException("You do not have access to this exercise")
            }

            val questions = questionRepo.findByExerciseIdAndVisibility(exerciseId, QuestionVisibility.VISIBLE)
                .sortedBy { it.orderIndex }

            questions.map { questionMapper.toResponse(it, forTeacher = false) }
        }.flatMapMany { Flux.fromIterable(it) }
         .subscribeOn(Schedulers.boundedElastic())
    }

    /**
     * Holds the exercise's row for writing, before any question is read: a hand-in, save, mark or comment on
     * a multiple-choice exercise holds it shared, so none of them crosses a change of the key. Taken for
     * every type, because only this lock keeps the type it answers from changing.
     */
    private fun lockExercise(exerciseId: String): ExerciseType =
        attachmentRepo.lockVisibleExerciseForUpdate(exerciseId)?.let { ExerciseType.valueOf(it) }
            ?: throw ResourceNotFoundException("Exercise not found with id: $exerciseId")

    private fun rejectOpenAnswer(exerciseId: String) {
        val exercise = exerciseRepo.findById(exerciseId).orElseThrow {
            ResourceNotFoundException("Exercise not found with id: $exerciseId")
        }
        if (exercise.type == ExerciseType.OPEN_ANSWER) {
            throw BadRequestException("An open answer exercise has no question list.")
        }
    }
}
