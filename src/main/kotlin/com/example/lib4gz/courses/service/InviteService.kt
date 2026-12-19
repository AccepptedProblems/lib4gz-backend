package com.example.lib4gz.courses.service

import com.example.lib4gz.auth.repo.UserRepo
import com.example.lib4gz.common.exception.ResourceNotFoundException
import com.example.lib4gz.common.exception.UnauthorizedException
import com.example.lib4gz.common.utils.IdGenerator
import com.example.lib4gz.courses.model.entity.Course
import com.example.lib4gz.courses.model.entity.CourseInvite
import com.example.lib4gz.courses.model.entity.Enrollment
import com.example.lib4gz.courses.model.entity.EnrollmentRole
import com.example.lib4gz.courses.model.entity.EnrollmentStatus
import com.example.lib4gz.courses.model.payload.InviteAcceptResponse
import com.example.lib4gz.courses.model.payload.InviteLinkResponse
import com.example.lib4gz.courses.model.payload.InvitePreviewResponse
import com.example.lib4gz.courses.model.payload.InviteStanding
import com.example.lib4gz.courses.model.payload.InviteStandingResponse
import com.example.lib4gz.courses.repo.CourseInviteRepo
import com.example.lib4gz.courses.repo.CourseRepo
import com.example.lib4gz.courses.repo.EnrollmentRepo
import org.springframework.dao.DataIntegrityViolationException
import org.springframework.stereotype.Service
import org.springframework.transaction.support.TransactionTemplate
import reactor.core.publisher.Mono
import reactor.core.scheduler.Schedulers
import java.time.Clock

/**
 * A course's invite link. [copyLink] is for a teacher of the course; [preview] is open to anyone
 * holding the link; [standing] and [accept] need a signed-in caller.
 */
interface InviteService {

    fun copyLink(courseId: String, userId: String): Mono<InviteLinkResponse>

    fun preview(token: String): Mono<InvitePreviewResponse>

    fun standing(token: String, userId: String): Mono<InviteStandingResponse>

    fun accept(token: String, userId: String): Mono<InviteAcceptResponse>
}

@Service
class InviteServiceImpl(
    private val inviteRepo: CourseInviteRepo,
    private val courseRepo: CourseRepo,
    private val enrollmentRepo: EnrollmentRepo,
    private val userRepo: UserRepo,
    private val enrollmentService: EnrollmentService,
    private val inviteProperties: InviteProperties,
    private val transactionTemplate: TransactionTemplate,
    private val clock: Clock = Clock.systemUTC()
) : InviteService {

    override fun copyLink(courseId: String, userId: String): Mono<InviteLinkResponse> {
        return Mono.fromCallable {
            transactionTemplate.execute {
                courseRepo.findById(courseId).orElseThrow {
                    ResourceNotFoundException("Course not found with id: $courseId")
                }
                if (!enrollmentService.isTeacherInCourse(courseId, userId)) {
                    throw UnauthorizedException(NOT_A_TEACHER)
                }
                val now = clock.millis()
                // One statement: two teachers copying at once get the same token.
                val token = inviteRepo.copyToken(
                    IdGenerator.generate("inv"), courseId, CourseInvite.newToken(),
                    inviteProperties.expiresAt(now), userId, now
                )
                InviteLinkResponse(token)
            }!!
        }.subscribeOn(Schedulers.boundedElastic())
    }

    override fun preview(token: String): Mono<InvitePreviewResponse> {
        return Mono.fromCallable {
            transactionTemplate.execute {
                val course = liveInvite(token)
                // Nothing else leaves this call: it is open without sign-in.
                InvitePreviewResponse(courseTitle = course.title, teacherName = course.createdBy.name)
            }!!
        }.subscribeOn(Schedulers.boundedElastic())
    }

    override fun standing(token: String, userId: String): Mono<InviteStandingResponse> {
        return Mono.fromCallable {
            transactionTemplate.execute {
                val course = liveInvite(token)
                val standing = if (course.createdBy.id == userId) {
                    InviteStanding.ACTIVE
                } else {
                    when (enrollmentRepo.findByCourse_IdAndUser_Id(course.id, userId)?.status) {
                        null -> InviteStanding.NEW
                        EnrollmentStatus.PENDING -> InviteStanding.PENDING
                        EnrollmentStatus.ACTIVE -> InviteStanding.ACTIVE
                        EnrollmentStatus.REJECTED -> InviteStanding.REJECTED
                        EnrollmentStatus.INACTIVE -> InviteStanding.INACTIVE
                    }
                }
                InviteStandingResponse(standing, if (standing == InviteStanding.ACTIVE) course.id else null)
            }!!
        }.subscribeOn(Schedulers.boundedElastic())
    }

    override fun accept(token: String, userId: String): Mono<InviteAcceptResponse> {
        return Mono.fromCallable {
            // Two tabs pressing Join at once: the second insert breaks the unique rule on course and
            // person. Its transaction is rollback-only, so the retry is a new transaction, and it finds
            // the row the first one committed.
            try {
                acceptOnce(token, userId)
            } catch (e: DataIntegrityViolationException) {
                acceptOnce(token, userId)
            }
        }.subscribeOn(Schedulers.boundedElastic())
    }

    private fun acceptOnce(token: String, userId: String): InviteAcceptResponse = transactionTemplate.execute {
        val course = liveInvite(token)
        if (course.createdBy.id != userId) {
            val now = clock.millis()
            // Locked: a teacher's Reject committing at the same moment is waited for and read, never
            // overwritten. With no row there is nothing to lock; the unique rule and the retry cover that.
            val enrollment = enrollmentRepo.lockByCourseIdAndUserId(course.id, userId)
            // Entity writes only: the freshness listener bumps the syllabus token from them.
            when (enrollment?.status) {
                null -> {
                    val user = userRepo.findById(userId).orElseThrow {
                        ResourceNotFoundException("User not found with id: $userId")
                    }
                    enrollmentRepo.saveAndFlush(
                        Enrollment(
                            course = course,
                            user = user,
                            role = EnrollmentRole.LEARNER,
                            status = EnrollmentStatus.ACTIVE,
                            joinedAt = now
                        )
                    )
                }
                // A request may carry the role the client asked for; the link never gives TEACHER.
                EnrollmentStatus.PENDING -> {
                    enrollment.status = EnrollmentStatus.ACTIVE
                    enrollment.role = EnrollmentRole.LEARNER
                    enrollment.joinedAt = now
                    enrollmentRepo.saveAndFlush(enrollment)
                }
                EnrollmentStatus.ACTIVE -> Unit
                // A teacher's "no" to one person outranks a link sent to a group.
                EnrollmentStatus.REJECTED, EnrollmentStatus.INACTIVE -> throw UnauthorizedException(CANNOT_JOIN)
            }
        }
        InviteAcceptResponse(course.id)
    }!!

    /**
     * The link's course, or the dead-link 404. One sentence for every kind of dead link (unknown,
     * expired, course hidden or gone), so the answer reveals nothing about which courses exist.
     * The course is read through `CourseRepo.findById`, whose filter makes a hidden course's link dead.
     */
    private fun liveInvite(token: String): Course {
        if (!TOKEN_SHAPE.matches(token)) throw deadLink()
        val invite = inviteRepo.findByToken(token) ?: throw deadLink()
        val expiresAt = invite.expiresAt
        if (expiresAt != null && expiresAt <= clock.millis()) throw deadLink()
        return courseRepo.findById(invite.courseId).orElseThrow { deadLink() }
    }

    private fun deadLink() = ResourceNotFoundException(DEAD_LINK)

    companion object {
        const val DEAD_LINK = "This invite link is no longer valid. Ask your teacher for a new one."
        const val CANNOT_JOIN = "You cannot join this course with a link. Ask your teacher to let you in."
        const val NOT_A_TEACHER = "Only teachers can copy the invite link."

        /** Anything else cannot be a token, and is not looked up. */
        private val TOKEN_SHAPE = Regex("^[A-Za-z0-9_-]{1,64}$")
    }
}
