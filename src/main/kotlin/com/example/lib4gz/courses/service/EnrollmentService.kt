package com.example.lib4gz.courses.service

import com.example.lib4gz.auth.repo.UserRepo
import com.example.lib4gz.common.exception.BadRequestException
import com.example.lib4gz.common.exception.ResourceNotFoundException
import com.example.lib4gz.common.exception.UnauthorizedException
import com.example.lib4gz.common.notification.NotifierService
import com.example.lib4gz.common.paging.Cursor
import com.example.lib4gz.common.paging.CursorPage
import com.example.lib4gz.common.paging.PageLimit
import com.example.lib4gz.common.paging.cursorPageOf
import com.example.lib4gz.courses.model.entity.Enrollment
import com.example.lib4gz.courses.model.entity.EnrollmentRole
import com.example.lib4gz.courses.model.entity.EnrollmentStatus
import com.example.lib4gz.courses.model.mapper.EnrollmentMapper
import com.example.lib4gz.courses.model.payload.EnrollmentRequest
import com.example.lib4gz.courses.model.payload.EnrollmentResponse
import com.example.lib4gz.courses.model.payload.UpdateEnrollmentRequest
import com.example.lib4gz.courses.repo.CourseRepo
import com.example.lib4gz.courses.repo.EnrollmentKey
import com.example.lib4gz.courses.repo.EnrollmentRepo
import org.slf4j.LoggerFactory
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import org.springframework.transaction.support.TransactionTemplate
import reactor.core.publisher.Mono
import reactor.core.scheduler.Schedulers
import java.time.Instant

interface EnrollmentService {

    fun requestEnrollment(courseId: String, userId: String, request: EnrollmentRequest): Mono<EnrollmentResponse>

    fun approveEnrollment(enrollmentId: String, teacherId: String): Mono<EnrollmentResponse>

    fun rejectEnrollment(enrollmentId: String, teacherId: String): Mono<EnrollmentResponse>

    fun updateEnrollment(enrollmentId: String, userId: String, request: UpdateEnrollmentRequest): Mono<EnrollmentResponse>

    fun removeEnrollment(enrollmentId: String, userId: String): Mono<Void>

    /**
     * One page of a course's enrollments, newest first. Every argument is the raw query text:
     * [status] a comma list of states, [q] a search on the user's name or email.
     */
    fun pageCourseEnrollments(
        courseId: String,
        userId: String,
        limit: String?,
        cursor: String?,
        status: String?,
        q: String?,
    ): Mono<CursorPage<EnrollmentResponse>>

    fun getUserEnrollment(courseId: String, userId: String): Mono<EnrollmentResponse>

    // These remain synchronous as they're used internally by other services
    fun isTeacherInCourse(courseId: String, userId: String): Boolean

    fun isEnrolledInCourse(courseId: String, userId: String): Boolean

    /** The creator and every ACTIVE teacher of the course, each once: who is told what happens in it. */
    fun teacherIdsOfCourse(courseId: String): List<String>
}

@Service
@Transactional
class EnrollmentServiceImpl(
    private val enrollmentRepo: EnrollmentRepo,
    private val courseRepo: CourseRepo,
    private val userRepo: UserRepo,
    private val enrollmentMapper: EnrollmentMapper,
    private val transactionTemplate: TransactionTemplate,
    private val notifierService: NotifierService
) : EnrollmentService {

    private val log = LoggerFactory.getLogger(EnrollmentServiceImpl::class.java)

    companion object {
        const val ASK_TO_COME_BACK = "Ask your teacher to let you back into this course."
    }

    override fun requestEnrollment(courseId: String, userId: String, request: EnrollmentRequest): Mono<EnrollmentResponse> {
        return Mono.fromCallable {
            val course = courseRepo.findById(courseId).orElseThrow {
                ResourceNotFoundException("Course not found with id: $courseId")
            }

            val user = userRepo.findById(userId).orElseThrow {
                ResourceNotFoundException("User not found with id: $userId")
            }

            // Idempotent: if already enrolled, return existing enrollment
            val existingEnrollment = enrollmentRepo.findByCourse_IdAndUser_Id(courseId, userId)
            if (existingEnrollment != null) {
                return@fromCallable enrollmentMapper.toResponse(existingEnrollment, course.title)
            }

            // Course creator automatically becomes TEACHER with ACTIVE status
            val isCreator = course.createdBy.id == userId
            val enrollment = Enrollment(
                course = course,
                user = user,
                role = if (isCreator) EnrollmentRole.TEACHER else request.role,
                status = if (isCreator) EnrollmentStatus.ACTIVE else EnrollmentStatus.PENDING,
                joinedAt = if (isCreator) Instant.now().toEpochMilli() else null
            )

            val savedEnrollment = enrollmentRepo.save(enrollment)
            if (savedEnrollment.status == EnrollmentStatus.PENDING) {
                // The request is saved: a failed lookup of the teachers must not answer an error.
                try {
                    notifierService.enrollmentRequested(
                        studentId = userId, teacherIds = teacherIdsOfCourse(courseId),
                        courseId = courseId, courseTitle = course.title
                    )
                } catch (e: Exception) {
                    log.error("Telling the teachers of course {} about a join request failed", courseId, e)
                }
            }
            enrollmentMapper.toResponse(savedEnrollment, course.title)
        }.subscribeOn(Schedulers.boundedElastic())
    }

    override fun approveEnrollment(enrollmentId: String, teacherId: String): Mono<EnrollmentResponse> {
        return Mono.fromCallable {
            val enrollment = enrollmentRepo.findById(enrollmentId).orElseThrow {
                ResourceNotFoundException("Enrollment not found with id: $enrollmentId")
            }

            // Check if the approver is a teacher in this course
            if (!isTeacherInCourse(enrollment.course.id, teacherId)) {
                throw UnauthorizedException("Only teachers can approve enrollments")
            }

            val wasActive = enrollment.status == EnrollmentStatus.ACTIVE
            enrollment.status = EnrollmentStatus.ACTIVE
            enrollment.joinedAt = Instant.now().toEpochMilli()

            val savedEnrollment = enrollmentRepo.save(enrollment)
            if (!wasActive) {
                notifierService.enrollmentApproved(
                    teacherId = teacherId, studentId = enrollment.user.id,
                    courseId = enrollment.course.id, courseTitle = enrollment.course.title
                )
            }
            enrollmentMapper.toResponse(savedEnrollment, enrollment.course.title)
        }.subscribeOn(Schedulers.boundedElastic())
    }

    override fun rejectEnrollment(enrollmentId: String, teacherId: String): Mono<EnrollmentResponse> {
        return Mono.fromCallable {
            val enrollment = enrollmentRepo.findById(enrollmentId).orElseThrow {
                ResourceNotFoundException("Enrollment not found with id: $enrollmentId")
            }

            // Check if the rejecter is a teacher in this course
            if (!isTeacherInCourse(enrollment.course.id, teacherId)) {
                throw UnauthorizedException("Only teachers can reject enrollments")
            }

            val wasActive = enrollment.status == EnrollmentStatus.ACTIVE
            enrollment.status = EnrollmentStatus.REJECTED

            val savedEnrollment = enrollmentRepo.save(enrollment)
            if (wasActive) {
                notifierService.enrollmentEnded(personId = enrollment.user.id, courseId = enrollment.course.id)
            }
            enrollmentMapper.toResponse(savedEnrollment, enrollment.course.title)
        }.subscribeOn(Schedulers.boundedElastic())
    }

    override fun updateEnrollment(enrollmentId: String, userId: String, request: UpdateEnrollmentRequest): Mono<EnrollmentResponse> {
        return Mono.fromCallable {
            val enrollment = enrollmentRepo.findById(enrollmentId).orElseThrow {
                ResourceNotFoundException("Enrollment not found with id: $enrollmentId")
            }

            // Only teachers can update enrollments
            if (!isTeacherInCourse(enrollment.course.id, userId)) {
                throw UnauthorizedException("Only teachers can update enrollments")
            }

            val wasActive = enrollment.status == EnrollmentStatus.ACTIVE
            request.role?.let { enrollment.role = it }
            request.status?.let {
                enrollment.status = it
                if (it == EnrollmentStatus.ACTIVE && enrollment.joinedAt == null) {
                    enrollment.joinedAt = Instant.now().toEpochMilli()
                }
            }

            val savedEnrollment = enrollmentRepo.save(enrollment)
            if (wasActive && enrollment.status != EnrollmentStatus.ACTIVE) {
                notifierService.enrollmentEnded(personId = enrollment.user.id, courseId = enrollment.course.id)
            }
            enrollmentMapper.toResponse(savedEnrollment, enrollment.course.title)
        }.subscribeOn(Schedulers.boundedElastic())
    }

    /**
     * Remove keeps the row as INACTIVE, so a removed person stays out of the link and the join code.
     * Only a person withdrawing their own PENDING request deletes the row. A teacher of the course,
     * removing any row (their own included), is treated as a teacher.
     */
    override fun removeEnrollment(enrollmentId: String, userId: String): Mono<Void> {
        return Mono.fromCallable {
            val (personId, courseId) = transactionTemplate.execute {
                // Locked: a Join by link on the same row waits for this, and this waits for it.
                val enrollment = enrollmentRepo.lockById(enrollmentId)
                    ?: throw ResourceNotFoundException("Enrollment not found with id: $enrollmentId")
                val isTeacher = isTeacherInCourse(enrollment.course.id, userId)
                val isSelf = enrollment.user.id == userId
                // Every branch authorizes before it writes. Entity writes only: freshness bumps from them.
                when {
                    isTeacher || (isSelf && enrollment.status == EnrollmentStatus.ACTIVE) -> {
                        if (enrollment.status != EnrollmentStatus.INACTIVE) {
                            enrollment.status = EnrollmentStatus.INACTIVE
                            enrollmentRepo.saveAndFlush(enrollment)
                        }
                    }
                    // A request withdrawn: nothing was ever granted.
                    isSelf && enrollment.status == EnrollmentStatus.PENDING -> enrollmentRepo.delete(enrollment)
                    // REJECTED or INACTIVE: erasing the row would let the person come back as new.
                    isSelf -> throw UnauthorizedException(ASK_TO_COME_BACK)
                    else -> throw UnauthorizedException("You can only remove your own enrollment or be a teacher")
                }
                enrollment.user.id to enrollment.course.id
            }!!
            notifierService.enrollmentEnded(personId = personId, courseId = courseId)
        }.subscribeOn(Schedulers.boundedElastic()).then()
    }

    override fun pageCourseEnrollments(
        courseId: String,
        userId: String,
        limit: String?,
        cursor: String?,
        status: String?,
        q: String?,
    ): Mono<CursorPage<EnrollmentResponse>> {
        return Mono.fromCallable {
            val course = courseRepo.findById(courseId).orElseThrow {
                ResourceNotFoundException("Course not found with id: $courseId")
            }

            // Before any input is read: a non-teacher learns nothing from a bad cursor or state.
            if (!isTeacherInCourse(courseId, userId)) {
                throw UnauthorizedException("Only teachers can view all enrollments")
            }

            val size = PageLimit.of(limit)
            val after = Cursor.decode(cursor, 2)?.let { EnrollmentKey(Cursor.long(it[0]), it[1]) }
            val rows = enrollmentRepo.findCoursePage(courseId, parseStatuses(status), searchPattern(q), after, size + 1)
            cursorPageOf(rows, size, { Cursor.encode(it.createdAt, it.id) }) { enrollmentMapper.toResponse(it, course.title) }
        }.subscribeOn(Schedulers.boundedElastic())
    }

    override fun getUserEnrollment(courseId: String, userId: String): Mono<EnrollmentResponse> {
        return Mono.fromCallable {
            val enrollment = enrollmentRepo.findByCourse_IdAndUser_Id(courseId, userId)
            enrollment?.let { enrollmentMapper.toResponse(it, it.course.title) }
        }.subscribeOn(Schedulers.boundedElastic())
    }

    override fun isTeacherInCourse(courseId: String, userId: String): Boolean {
        // Course creator is always a teacher
        val course = courseRepo.findById(courseId).orElse(null) ?: return false
        if (course.createdBy.id == userId) {
            return true
        }

        val enrollment = enrollmentRepo.findActiveEnrollment(courseId, userId) ?: return false
        return enrollment.role == EnrollmentRole.TEACHER
    }

    override fun isEnrolledInCourse(courseId: String, userId: String): Boolean {
        // Course creator is always enrolled
        val course = courseRepo.findById(courseId).orElse(null) ?: return false
        if (course.createdBy.id == userId) {
            return true
        }

        return enrollmentRepo.findActiveEnrollment(courseId, userId) != null
    }

    override fun teacherIdsOfCourse(courseId: String): List<String> {
        val course = courseRepo.findById(courseId).orElse(null) ?: return emptyList()
        return (enrollmentRepo.findActiveTeacherIds(courseId) + course.createdBy.id).distinct()
    }
}

/** A comma list of states, any case, blanks ignored. Empty means every state. */
private fun parseStatuses(raw: String?): Set<EnrollmentStatus> =
    raw.orEmpty().split(',').map { it.trim() }.filter { it.isNotEmpty() }.map { name ->
        EnrollmentStatus.entries.firstOrNull { it.name.equals(name, ignoreCase = true) }
            ?: throw BadRequestException(
                "The state filter can only hold pending, active, rejected or inactive."
            )
    }.toSet()

private const val SEARCH_MAX_LENGTH = 100

/**
 * The search text as a LIKE pattern escaped with `!`, or null for no search. NUL characters are
 * removed first (Postgres refuses them in a parameter), then it is trimmed and cut to its first
 * [SEARCH_MAX_LENGTH] characters rather than refused.
 */
private fun searchPattern(raw: String?): String? {
    var text = raw?.replace("\u0000", "")?.trim().orEmpty().take(SEARCH_MAX_LENGTH)
    if (text.isNotEmpty() && text.last().isHighSurrogate()) text = text.dropLast(1)
    if (text.isEmpty()) return null
    val escaped = text.replace("!", "!!").replace("%", "!%").replace("_", "!_")
    return "%$escaped%"
}
