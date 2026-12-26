package com.example.lib4gz.exercise.service

import com.example.lib4gz.common.exception.ResourceNotFoundException
import com.example.lib4gz.common.exception.UnauthorizedException
import com.example.lib4gz.courses.repo.LessonRepo
import com.example.lib4gz.courses.service.EnrollmentService
import com.example.lib4gz.exercise.model.payload.ReviewAllResponse
import com.example.lib4gz.exercise.repo.ReviewAllRepo
import org.springframework.stereotype.Service
import org.springframework.transaction.support.TransactionTemplate
import reactor.core.publisher.Mono
import reactor.core.scheduler.Schedulers

interface ReviewAllService {

    /**
     * Moves every student of the lesson who waits for review to the reviewed ones. Their unmarked answers
     * stay unmarked, and the students are told nothing: there is nothing new for them to see. An answer
     * changed later waits again.
     */
    fun markAllReviewed(lessonId: String, teacherId: String): Mono<ReviewAllResponse>
}

@Service
class ReviewAllServiceImpl(
    private val reviewAllRepo: ReviewAllRepo,
    private val lessonRepo: LessonRepo,
    private val enrollmentService: EnrollmentService,
    private val transactionTemplate: TransactionTemplate
) : ReviewAllService {

    override fun markAllReviewed(lessonId: String, teacherId: String): Mono<ReviewAllResponse> = Mono.fromCallable {
        transactionTemplate.execute {
            val courseId = lessonRepo.findCourseAuthByLessonId(lessonId)?.courseId
                ?: throw ResourceNotFoundException("Lesson not found with id: $lessonId")
            if (!enrollmentService.isTeacherInCourse(courseId, teacherId)) {
                throw UnauthorizedException("Only teachers can review students' work")
            }
            reviewAllRepo.lock(lessonId)
            ReviewAllResponse(students = reviewAllRepo.settle(lessonId, System.currentTimeMillis()))
        }!!
    }.subscribeOn(Schedulers.boundedElastic())
}
