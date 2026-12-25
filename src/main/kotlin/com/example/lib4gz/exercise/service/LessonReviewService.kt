package com.example.lib4gz.exercise.service

import com.example.lib4gz.auth.repo.UserRepo
import com.example.lib4gz.common.exception.BadRequestException
import com.example.lib4gz.common.exception.ResourceNotFoundException
import com.example.lib4gz.common.exception.UnauthorizedException
import com.example.lib4gz.common.notification.NotifierService
import com.example.lib4gz.courses.repo.EnrollmentRepo
import com.example.lib4gz.courses.repo.LessonRepo
import com.example.lib4gz.courses.service.EnrollmentService
import com.example.lib4gz.exercise.model.entity.LessonReview
import com.example.lib4gz.exercise.model.entity.SubmissionStatus
import com.example.lib4gz.exercise.model.mapper.LessonReviewMapper
import com.example.lib4gz.exercise.model.payload.LessonReviewResponse
import com.example.lib4gz.exercise.repo.LessonReviewRepo
import jakarta.persistence.EntityManager
import org.springframework.stereotype.Service
import org.springframework.transaction.support.TransactionTemplate
import reactor.core.publisher.Mono
import reactor.core.scheduler.Schedulers

/** A teacher's one written review of a student's whole lesson. */
interface LessonReviewService {

    /**
     * Creates or overwrites the student's review. Blank content removes it, whatever became of the
     * student's enrolment or work, and the answer is empty.
     */
    fun saveReview(lessonId: String, studentId: String, teacherId: String, content: String?): Mono<LessonReviewResponse>

    /** The caller's own review, or empty when there is none. */
    fun getMyReview(lessonId: String, userId: String): Mono<LessonReviewResponse>
}

@Service
class LessonReviewServiceImpl(
    private val lessonReviewRepo: LessonReviewRepo,
    private val lessonRepo: LessonRepo,
    private val enrollmentRepo: EnrollmentRepo,
    private val userRepo: UserRepo,
    private val enrollmentService: EnrollmentService,
    private val lessonReviewMapper: LessonReviewMapper,
    private val transactionTemplate: TransactionTemplate,
    private val entityManager: EntityManager,
    private val notifierService: NotifierService
) : LessonReviewService {

    override fun saveReview(
        lessonId: String,
        studentId: String,
        teacherId: String,
        content: String?
    ): Mono<LessonReviewResponse> {
        return Mono.fromCallable {
            // Two first saves at once collide on the unique key at commit and the handler answers 409;
            // nothing here catches it.
            val written = transactionTemplate.execute {
                val courseId = courseIdOf(lessonId)

                // Before anything about the student or the content is looked at: a caller who is not a
                // teacher gets the same answer for every person.
                if (!enrollmentService.isTeacherInCourse(courseId, teacherId)) {
                    throw UnauthorizedException("Only teachers can write a lesson review")
                }

                val text = content.orEmpty().trim()
                if (text.length > MAX_LENGTH) {
                    throw BadRequestException("A review can hold at most 5,000 characters.")
                }

                if (text.isEmpty()) {
                    lessonReviewRepo.findForUpdate(lessonId, studentId)?.let { entityManager.remove(it) }
                    return@execute null
                }

                val enrollment = enrollmentRepo.findActiveEnrollment(courseId, studentId)
                if (enrollment == null || !enrollment.isLearner()) {
                    throw BadRequestException("This person is not a student of this course.")
                }
                if (lessonReviewRepo.countSubmissions(lessonId, studentId, HANDED_IN) == 0L) {
                    throw BadRequestException("This student has handed in nothing in this lesson.")
                }

                val teacher = userRepo.findById(teacherId).orElseThrow {
                    ResourceNotFoundException("User not found with id: $teacherId")
                }
                val notice = lessonRepo.findById(lessonId).orElse(null)?.let {
                    ReviewNotice(courseId, it.module.course.title, it.title)
                }
                // Locked, so a save that waited for a removal sees no row and creates one.
                // A row already there is managed: the commit writes it, with no call here.
                val review = lessonReviewRepo.findForUpdate(lessonId, studentId)?.apply {
                    this.content = text
                    writtenBy = teacher
                } ?: LessonReview(lessonId = lessonId, user = enrollment.user, writtenBy = teacher, content = text)
                    .also { entityManager.persist(it) }
                review to notice
            }
            written?.second?.let {
                notifierService.lessonReviewed(
                    teacherId = teacherId, studentId = studentId,
                    courseId = it.courseId, courseTitle = it.courseTitle,
                    lessonId = lessonId, lessonTitle = it.lessonTitle
                )
            }
            // After the commit, so an overwritten review carries its new updatedAt.
            written?.first?.let { lessonReviewMapper.toResponse(it) }
        }.subscribeOn(Schedulers.boundedElastic())
    }

    override fun getMyReview(lessonId: String, userId: String): Mono<LessonReviewResponse> {
        return Mono.fromCallable {
            if (!enrollmentService.isEnrolledInCourse(courseIdOf(lessonId), userId)) {
                throw UnauthorizedException("You must be enrolled in the course to see your review")
            }
            lessonReviewRepo.findForStudent(lessonId, userId)?.let { lessonReviewMapper.toResponse(it) }
        }.subscribeOn(Schedulers.boundedElastic())
    }

    private fun courseIdOf(lessonId: String): String =
        lessonRepo.findCourseAuthByLessonId(lessonId)?.courseId
            ?: throw ResourceNotFoundException("Lesson not found with id: $lessonId")

    private data class ReviewNotice(val courseId: String, val courseTitle: String, val lessonTitle: String)

    private companion object {
        const val MAX_LENGTH = 5_000

        /** What `ProgressService` counts as done. */
        val HANDED_IN = listOf(SubmissionStatus.SUBMITTED, SubmissionStatus.APPROVED)
    }
}
