package com.example.lib4gz.courses.service

import com.example.lib4gz.auth.model.entity.User
import com.example.lib4gz.auth.model.entity.UserRole
import com.example.lib4gz.auth.repo.UserRepo
import com.example.lib4gz.board.repo.BoardNoteRepo
import com.example.lib4gz.common.exception.ResourceNotFoundException
import com.example.lib4gz.common.exception.UnauthorizedException
import com.example.lib4gz.common.utils.ExpandTokens
import com.example.lib4gz.courses.model.entity.Course
import com.example.lib4gz.courses.model.entity.Enrollment
import com.example.lib4gz.courses.model.entity.EnrollmentRole
import com.example.lib4gz.courses.model.entity.EnrollmentStatus
import com.example.lib4gz.courses.model.entity.Visibility
import com.example.lib4gz.courses.model.mapper.CourseMapper
import com.example.lib4gz.courses.model.mapper.EnrollmentMapper
import com.example.lib4gz.courses.model.payload.CreateCourseRequest
import com.example.lib4gz.courses.model.payload.UpdateCourseRequest
import com.example.lib4gz.courses.model.payload.CourseResponse
import com.example.lib4gz.courses.model.payload.EnrollmentSummary
import com.example.lib4gz.courses.repo.CourseRepo
import com.example.lib4gz.courses.repo.EnrollmentRepo
import com.example.lib4gz.courses.repo.LessonRepo
import com.example.lib4gz.courses.repo.ModuleRepo
import com.example.lib4gz.exercise.job.AttachmentSweepJob
import com.example.lib4gz.exercise.repo.ExerciseRepo
import com.example.lib4gz.exercise.repo.QuestionRepo
import com.example.lib4gz.exercise.repo.SubmissionAttachmentRepo
import com.example.lib4gz.fisher.repo.FisherQuestionRepo
import com.example.lib4gz.fisher.repo.FisherQuizRepo
import com.example.lib4gz.fisher.service.FisherGameEnding
import com.example.lib4gz.race.repo.RaceQuestionRepo
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import org.springframework.transaction.support.TransactionTemplate
import reactor.core.publisher.Flux
import reactor.core.publisher.Mono
import reactor.core.scheduler.Schedulers
import java.time.Instant

interface CourseService {

    fun createCourse(userId: String, request: CreateCourseRequest): Mono<CourseResponse>

    fun getCourseById(courseId: String, userId: String, expand: ExpandTokens = ExpandTokens.EMPTY): Mono<CourseResponse>

    fun getCourseByCode(code: String, userId: String): Mono<CourseResponse>

    fun updateCourse(courseId: String, userId: String, request: UpdateCourseRequest): Mono<CourseResponse>

    fun deleteCourse(courseId: String, userId: String): Mono<Void>

    fun listUserCreatedCourses(userId: String): Flux<CourseResponse>

    fun listEnrolledCourses(userId: String): Flux<CourseResponse>

    fun listPublicCourses(): Flux<CourseResponse>
}

@Service
@Transactional
class CourseServiceImpl(
    private val courseRepo: CourseRepo,
    private val userRepo: UserRepo,
    private val enrollmentRepo: EnrollmentRepo,
    private val moduleRepo: ModuleRepo,
    private val lessonRepo: LessonRepo,
    private val exerciseRepo: ExerciseRepo,
    private val questionRepo: QuestionRepo,
    private val raceQuestionRepo: RaceQuestionRepo,
    private val fisherQuizRepo: FisherQuizRepo,
    private val fisherQuestionRepo: FisherQuestionRepo,
    private val fisherGameEnding: FisherGameEnding,
    private val enrollmentMapper: EnrollmentMapper,
    private val progressService: ProgressService,
    private val transactionTemplate: TransactionTemplate,
    private val attachmentRepo: SubmissionAttachmentRepo,
    private val attachmentSweepJob: AttachmentSweepJob,
    private val boardNoteRepo: BoardNoteRepo
) : CourseService {

    override fun createCourse(userId: String, request: CreateCourseRequest): Mono<CourseResponse> {
        return Mono.fromCallable {
            val user = userRepo.findById(userId).orElseThrow {
                ResourceNotFoundException("User not found with id: $userId")
            }

            if (!user.hasRole(UserRole.TEACHER)) {
                throw UnauthorizedException("Only users with TEACHER role can create courses")
            }

            val course = Course(
                title = request.title,
                description = request.description,
                visibility = request.visibility,
                createdBy = user,
                settings = request.settings
            )

            val savedCourse = courseRepo.save(course)

            val teacherEnrollment = createFirstEnrollment(savedCourse, user)
            CourseMapper.toResponse(
                course = savedCourse,
                moduleCount = 0,
                enrollmentCount = 1,
                myEnrollment = enrollmentMapper.toSummary(teacherEnrollment)
            )
        }.subscribeOn(Schedulers.boundedElastic())
    }

    private fun createFirstEnrollment(savedCourse: Course, user: User): Enrollment {
        val teacherEnrollment = Enrollment(
            course = savedCourse,
            user = user,
            role = EnrollmentRole.TEACHER,
            status = EnrollmentStatus.ACTIVE,
            joinedAt = Instant.now().toEpochMilli()
        )
        return enrollmentRepo.save(teacherEnrollment)
    }

    override fun getCourseById(courseId: String, userId: String, expand: ExpandTokens): Mono<CourseResponse> {
        return Mono.fromCallable {
            val course = courseRepo.findById(courseId).orElseThrow {
                ResourceNotFoundException("Course not found with id: $courseId")
            }

            if (!hasAccessToCourse(course, userId)) {
                throw UnauthorizedException("You do not have access to this course")
            }

            buildCourseResponse(course, userId, expand)
        }.subscribeOn(Schedulers.boundedElastic())
    }

    override fun getCourseByCode(code: String, userId: String): Mono<CourseResponse> {
        return Mono.fromCallable {
            val course = courseRepo.findByCode(code)
                ?: throw ResourceNotFoundException("Course not found with code: $code")

            if (!hasAccessToCourse(course, userId)) {
                throw UnauthorizedException("You do not have access to this course")
            }

            buildCourseResponse(course, userId)
        }.subscribeOn(Schedulers.boundedElastic())
    }

    override fun updateCourse(courseId: String, userId: String, request: UpdateCourseRequest): Mono<CourseResponse> {
        return Mono.fromCallable {
            val course = courseRepo.findById(courseId).orElseThrow {
                ResourceNotFoundException("Course not found with id: $courseId")
            }

            if (course.createdBy.id != userId) {
                throw UnauthorizedException("Only the course creator can update the course")
            }

            request.title?.let { course.title = it }
            request.description?.let { course.description = it }
            request.visibility?.let { course.visibility = it }
            request.settings?.let { course.settings = it }

            val updatedCourse = courseRepo.save(course)
            buildCourseResponse(updatedCourse, userId)
        }.subscribeOn(Schedulers.boundedElastic())
    }

    override fun deleteCourse(courseId: String, userId: String): Mono<Void> {
        return Mono.fromCallable {
            transactionTemplate.execute {
                val course = courseRepo.findById(courseId).orElseThrow {
                    ResourceNotFoundException("Course not found with id: $courseId")
                }

                if (course.createdBy.id != userId) {
                    throw UnauthorizedException("Only the course creator can delete the course")
                }

                // The whole content tree is hidden with the course. Modules go before the course's
                // own @SQLDelete, so its JPA cascade finds none left to remove one by one; the
                // cascade still hard-deletes the enrollments. Tangerine Fisher's quizzes go first,
                // then their questions, then the bank: the order every quiz write locks them in.
                fisherQuizRepo.hideByCourseId(courseId)
                // After the quizzes, the order a room's open locks them in: an open that held a quiz
                // has committed its room by now, and this ends it as its host's close would.
                fisherGameEnding.endCourse(courseId, Instant.now().toEpochMilli())
                fisherQuestionRepo.hideByCourseId(courseId)
                raceQuestionRepo.hideByCourseId(courseId)
                // The exercises' rows are held before any question is written: see ExerciseRepo.
                val exerciseIds = exerciseRepo.lockForDeleteByCourseId(courseId)
                questionRepo.hideByLockedExercises(exerciseIds)
                exerciseRepo.hideLocked(exerciseIds)
                // Photos after the exercises are hidden, never before: see SubmissionAttachmentRepo.
                attachmentRepo.markDeletingByCourseId(courseId)
                lessonRepo.hideByCourseId(courseId)
                boardNoteRepo.deleteUnder(courseId)
                moduleRepo.hideByCourseId(courseId)
                courseRepo.delete(course)
            }
            // After the commit only; it never throws.
            attachmentSweepJob.passAfterDelete()
        }.subscribeOn(Schedulers.boundedElastic()).then()
    }

    override fun listUserCreatedCourses(userId: String): Flux<CourseResponse> {
        return Mono.fromCallable {
            assembleCourseList(courseRepo.findByCreatedBy_Id(userId), userId)
        }.flatMapMany { Flux.fromIterable(it) }
            .subscribeOn(Schedulers.boundedElastic())
    }

    override fun listEnrolledCourses(userId: String): Flux<CourseResponse> {
        return Mono.fromCallable {
            // Enrolled listing is the dashboard read — include the caller's progress.
            assembleCourseList(courseRepo.findByEnrolledUser(userId), userId, withProgress = true)
        }.flatMapMany { Flux.fromIterable(it) }
            .subscribeOn(Schedulers.boundedElastic())
    }

    override fun listPublicCourses(): Flux<CourseResponse> {
        return Mono.fromCallable {
            // Anonymous public listing: no caller-specific enrollment join.
            courseRepo.findPublicCourses().map { course ->
                CourseMapper.toResponse(
                    course = course,
                    moduleCount = moduleRepo.countByCourse_Id(course.id).toInt(),
                    enrollmentCount = enrollmentRepo
                        .countByCourse_IdAndStatus(course.id, EnrollmentStatus.ACTIVE).toInt(),
                    myEnrollment = null
                )
            }
        }.flatMapMany { Flux.fromIterable(it) }
            .subscribeOn(Schedulers.boundedElastic())
    }

    /**
     * Builds a single-course response with the caller's enrollment denormalized.
     */
    private fun buildCourseResponse(
        course: Course,
        userId: String,
        expand: ExpandTokens = ExpandTokens.EMPTY
    ): CourseResponse {
        val moduleCount = moduleRepo.countByCourse_Id(course.id).toInt()
        val enrollmentCount = enrollmentRepo
            .countByCourse_IdAndStatus(course.id, EnrollmentStatus.ACTIVE).toInt()
        val myEnrollment = enrollmentRepo.findByCourse_IdAndUser_Id(course.id, userId)
        val pendingCount =
            if (expand.has("pendingCount") && isTeacher(course, userId, myEnrollment)) {
                enrollmentRepo.countByCourse_IdAndStatus(course.id, EnrollmentStatus.PENDING)
            } else null
        return CourseMapper.toResponse(
            course = course,
            moduleCount = moduleCount,
            enrollmentCount = enrollmentCount,
            myEnrollment = myEnrollment?.let(enrollmentMapper::toSummary),
            pendingEnrollmentCount = pendingCount
        )
    }

    /**
     * `EnrollmentService.isTeacherInCourse` decided from the caller's enrollment already read:
     * the creator, or an ACTIVE enrollment with role TEACHER. Keep the two the same.
     */
    private fun isTeacher(course: Course, userId: String, myEnrollment: Enrollment?): Boolean =
        course.createdBy.id == userId ||
            (myEnrollment?.status == EnrollmentStatus.ACTIVE && myEnrollment.role == EnrollmentRole.TEACHER)

    /**
     * Batched list assembly. Issues exactly one enrollment query for the caller's
     * relationship across every course in the list — avoids the per-row lookup.
     * With [withProgress], adds two grouped queries (exercise totals + the
     * caller's done submissions) covering all courses at once.
     */
    private fun assembleCourseList(
        courses: List<Course>,
        userId: String,
        withProgress: Boolean = false
    ): List<CourseResponse> {
        if (courses.isEmpty()) return emptyList()
        val courseIds = courses.map { it.id }
        val myEnrollmentsByCourseId: Map<String, Enrollment> =
            enrollmentRepo.findByCourse_IdInAndUser_Id(courseIds, userId)
                .associateBy { it.course.id }

        val progressByCourseId =
            if (withProgress) progressService.computeProgressForCourses(courseIds, userId, myEnrollmentsByCourseId)
            else emptyMap()

        return courses.map { course ->
            CourseMapper.toResponse(
                course = course,
                moduleCount = moduleRepo.countByCourse_Id(course.id).toInt(),
                enrollmentCount = enrollmentRepo
                    .countByCourse_IdAndStatus(course.id, EnrollmentStatus.ACTIVE).toInt(),
                myEnrollment = myEnrollmentsByCourseId[course.id]?.let(enrollmentMapper::toSummary),
                progress = progressByCourseId[course.id]
            )
        }
    }

    private fun hasAccessToCourse(course: Course, userId: String): Boolean {
        if (course.createdBy.id == userId) return true
        if (course.visibility == Visibility.PUBLIC) return true
        val enrollment = enrollmentRepo.findByCourse_IdAndUser_Id(course.id, userId)
        return enrollment?.status == EnrollmentStatus.ACTIVE
    }
}
