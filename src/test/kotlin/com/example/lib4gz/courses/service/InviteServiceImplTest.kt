package com.example.lib4gz.courses.service

import com.example.lib4gz.auth.model.entity.User
import com.example.lib4gz.auth.repo.UserRepo
import com.example.lib4gz.auth.service.anyValue
import com.example.lib4gz.auth.service.passThroughTransactionTemplate
import com.example.lib4gz.common.exception.ResourceNotFoundException
import com.example.lib4gz.common.exception.UnauthorizedException
import com.example.lib4gz.courses.model.entity.Course
import com.example.lib4gz.courses.model.entity.CourseInvite
import com.example.lib4gz.courses.model.entity.Enrollment
import com.example.lib4gz.courses.model.entity.EnrollmentRole
import com.example.lib4gz.courses.model.entity.EnrollmentStatus
import com.example.lib4gz.courses.model.payload.InviteStanding
import com.example.lib4gz.courses.repo.CourseInviteRepo
import com.example.lib4gz.courses.repo.CourseRepo
import com.example.lib4gz.courses.repo.EnrollmentRepo
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.mockito.ArgumentMatchers
import org.mockito.ArgumentMatchers.anyLong
import org.mockito.ArgumentMatchers.anyString
import org.mockito.Mockito.doThrow
import org.mockito.Mockito.inOrder
import org.mockito.Mockito.mock
import org.mockito.Mockito.never
import org.mockito.Mockito.times
import org.mockito.Mockito.verify
import org.mockito.Mockito.verifyNoInteractions
import org.mockito.Mockito.`when`
import org.springframework.dao.DataIntegrityViolationException
import org.springframework.transaction.support.TransactionCallback
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import java.util.Optional

class InviteServiceImplTest {

    private val inviteRepo = mock(CourseInviteRepo::class.java)
    private val courseRepo = mock(CourseRepo::class.java)
    private val enrollmentRepo = mock(EnrollmentRepo::class.java)
    private val userRepo = mock(UserRepo::class.java)
    private val enrollmentService = mock(EnrollmentService::class.java)
    private val tx = passThroughTransactionTemplate()

    private fun service(ttlDays: Int? = null) = InviteServiceImpl(
        inviteRepo, courseRepo, enrollmentRepo, userRepo, enrollmentService, InviteProperties(ttlDays), tx,
        Clock.fixed(Instant.ofEpochMilli(NOW), ZoneOffset.UTC)
    )

    private val teacher = User(id = "usr_teacher", email = "t@x.com", username = "teacher", name = "Ms Lan")
    private val student = User(id = "usr_student", email = "s@x.com", username = "student", name = "Student")
    private val course = Course(id = "crs_1", title = "Algebra", createdBy = teacher)

    private val token = CourseInvite.newToken()

    /** Every enrollment handed to `saveAndFlush`, as it was at that moment. */
    private val saved = mutableListOf<Enrollment>()

    @BeforeEach
    fun setUp() {
        `when`(courseRepo.findById("crs_1")).thenReturn(Optional.of(course))
        `when`(courseRepo.findById("crs_x")).thenReturn(Optional.empty())
        `when`(inviteRepo.findByToken(token)).thenReturn(invite(expiresAt = null))
        `when`(userRepo.findById("usr_student")).thenReturn(Optional.of(student))
        `when`(enrollmentRepo.saveAndFlush(anyValue<Enrollment>())).thenAnswer {
            val e = it.arguments[0] as Enrollment
            saved += e.copy()
            e
        }
    }

    private fun invite(expiresAt: Long?, courseId: String = "crs_1") =
        CourseInvite(courseId = courseId, token = token, expiresAt = expiresAt, createdBy = "usr_teacher")

    private fun enrolled(status: EnrollmentStatus, role: EnrollmentRole = EnrollmentRole.LEARNER) =
        Enrollment(id = "enr_1", course = course, user = student, role = role, status = status).also {
            // Standing reads it plainly; accept reads it under a row lock.
            `when`(enrollmentRepo.findByCourse_IdAndUser_Id("crs_1", "usr_student")).thenReturn(it)
            `when`(enrollmentRepo.lockByCourseIdAndUserId("crs_1", "usr_student")).thenReturn(it)
        }

    private fun standing(user: String = "usr_student", t: String = token) = service().standing(t, user).block()!!
    private fun accept(user: String = "usr_student", t: String = token) = service().accept(t, user).block()!!

    // --- copy ---

    /** Kotlin-safe `eq`: Mockito's returns null for an object, which a non-null parameter rejects. */
    private fun <T> eqv(value: T): T {
        ArgumentMatchers.eq(value)
        return value
    }

    private fun copyCalls(expiresAt: Long?) = inviteRepo.copyToken(
        anyString(), eqv("crs_1"), anyString(), eqv(expiresAt), eqv("usr_teacher"), eqv(NOW)
    )

    @Test
    fun `a teacher's copy hands out the token the one statement returns, forever by default`() {
        `when`(enrollmentService.isTeacherInCourse("crs_1", "usr_teacher")).thenReturn(true)
        `when`(copyCalls(null)).thenReturn("tok_kept")

        assertEquals("tok_kept", service().copyLink("crs_1", "usr_teacher").block()!!.token)
        val order = inOrder(enrollmentService, inviteRepo)
        order.verify(enrollmentService).isTeacherInCourse("crs_1", "usr_teacher")
        order.verify(inviteRepo).copyToken(anyString(), anyString(), anyString(), ArgumentMatchers.any(), anyString(), anyLong())
    }

    @Test
    fun `with a setting of 30 days a copy dates the link 30 days from now`() {
        `when`(enrollmentService.isTeacherInCourse("crs_1", "usr_teacher")).thenReturn(true)
        `when`(copyCalls(NOW + 30 * DAY)).thenReturn("tok_dated")

        assertEquals("tok_dated", service(ttlDays = 30).copyLink("crs_1", "usr_teacher").block()!!.token)
    }

    @Test
    fun `a copy by someone who is not a teacher is a 403 and writes nothing`() {
        val error = assertThrows(UnauthorizedException::class.java) {
            service().copyLink("crs_1", "usr_student").block()
        }
        assertEquals("Only teachers can copy the invite link.", error.message)
        verifyNoInteractions(inviteRepo)
    }

    @Test
    fun `a copy for an unknown course is a 404 and writes nothing`() {
        assertThrows(ResourceNotFoundException::class.java) { service().copyLink("crs_x", "usr_teacher").block() }
        verifyNoInteractions(inviteRepo, enrollmentService)
    }

    // --- dead links ---

    @Test
    fun `an unknown, expired, deleted-course or malformed link is the same 404 on all three calls`() {
        val unknown = CourseInvite.newToken()
        val expired = CourseInvite.newToken()
        val hidden = CourseInvite.newToken()
        `when`(inviteRepo.findByToken(expired)).thenReturn(invite(expiresAt = NOW))
        `when`(inviteRepo.findByToken(hidden)).thenReturn(invite(expiresAt = null, courseId = "crs_x"))

        val calls = listOf<(String) -> Any?>(
            { service().preview(it).block() },
            { service().standing(it, "usr_student").block() },
            { service().accept(it, "usr_student").block() },
        )
        for (dead in listOf(unknown, expired, hidden, "not a token", "x".repeat(65), "")) {
            for (call in calls) {
                val error = assertThrows(ResourceNotFoundException::class.java) { call(dead) }
                assertEquals("This invite link is no longer valid. Ask your teacher for a new one.", error.message)
            }
        }
        verify(enrollmentRepo, never()).saveAndFlush(anyValue<Enrollment>())
    }

    @Test
    fun `a link one millisecond before its end date still works`() {
        `when`(inviteRepo.findByToken(token)).thenReturn(invite(expiresAt = NOW + 1))
        assertEquals("Algebra", service().preview(token).block()!!.courseTitle)
    }

    // --- preview ---

    @Test
    fun `the preview gives the course title and the creator's name, nothing more`() {
        val preview = service().preview(token).block()!!
        assertEquals("Algebra", preview.courseTitle)
        assertEquals("Ms Lan", preview.teacherName)
        verifyNoInteractions(enrollmentRepo, userRepo, enrollmentService)
    }

    // --- standing ---

    @Test
    fun `no enrollment is NEW, without a course id`() {
        val s = standing()
        assertEquals(InviteStanding.NEW, s.standing)
        assertNull(s.courseId)
    }

    @Test
    fun `PENDING, REJECTED and INACTIVE come back as they are, without a course id`() {
        for ((status, expected) in listOf(
            EnrollmentStatus.PENDING to InviteStanding.PENDING,
            EnrollmentStatus.REJECTED to InviteStanding.REJECTED,
            EnrollmentStatus.INACTIVE to InviteStanding.INACTIVE,
        )) {
            enrolled(status)
            val s = standing()
            assertEquals(expected, s.standing)
            assertNull(s.courseId)
        }
    }

    @Test
    fun `an ACTIVE member, learner or teacher, is ACTIVE with the course id`() {
        for (role in EnrollmentRole.entries) {
            enrolled(EnrollmentStatus.ACTIVE, role)
            val s = standing()
            assertEquals(InviteStanding.ACTIVE, s.standing)
            assertEquals("crs_1", s.courseId)
        }
    }

    @Test
    fun `the creator with no enrollment row is ACTIVE with the course id`() {
        val s = standing(user = "usr_teacher")
        assertEquals(InviteStanding.ACTIVE, s.standing)
        assertEquals("crs_1", s.courseId)
    }

    // --- accept ---

    @Test
    fun `a newcomer becomes an ACTIVE LEARNER at once, through the entity`() {
        assertEquals("crs_1", accept().courseId)

        val e = saved.single()
        assertEquals(EnrollmentRole.LEARNER, e.role)
        assertEquals(EnrollmentStatus.ACTIVE, e.status)
        assertEquals(NOW, e.joinedAt)
        assertEquals("crs_1", e.course.id)
        assertEquals("usr_student", e.user.id)
    }

    @Test
    fun `a waiting request that asked to teach ends ACTIVE as a LEARNER`() {
        val e = enrolled(EnrollmentStatus.PENDING, EnrollmentRole.TEACHER)
        assertEquals("crs_1", accept().courseId)

        assertEquals(1, saved.size)
        assertEquals("enr_1", saved[0].id)
        assertEquals(EnrollmentRole.LEARNER, e.role)
        assertEquals(EnrollmentStatus.ACTIVE, e.status)
        assertEquals(NOW, e.joinedAt)
    }

    @Test
    fun `an ACTIVE member, a teacher included, changes nothing`() {
        val e = enrolled(EnrollmentStatus.ACTIVE, EnrollmentRole.TEACHER)
        assertEquals("crs_1", accept().courseId)
        assertEquals(EnrollmentRole.TEACHER, e.role)
        verify(enrollmentRepo, never()).saveAndFlush(anyValue<Enrollment>())
    }

    @Test
    fun `the creator changes nothing`() {
        assertEquals("crs_1", accept(user = "usr_teacher").courseId)
        verify(enrollmentRepo, never()).lockByCourseIdAndUserId(anyString(), anyString())
        verify(enrollmentRepo, never()).findByCourse_IdAndUser_Id(anyString(), anyString())
        verify(enrollmentRepo, never()).saveAndFlush(anyValue<Enrollment>())
    }

    @Test
    fun `a REJECTED or INACTIVE person is a 403 and nothing changes`() {
        for (status in listOf(EnrollmentStatus.REJECTED, EnrollmentStatus.INACTIVE)) {
            val e = enrolled(status)
            val error = assertThrows(UnauthorizedException::class.java) { accept() }
            assertEquals("You cannot join this course with a link. Ask your teacher to let you in.", error.message)
            assertEquals(status, e.status)
        }
        verify(enrollmentRepo, never()).saveAndFlush(anyValue<Enrollment>())
    }

    @Test
    fun `accept reads the caller's enrollment under the row lock, never plainly`() {
        enrolled(EnrollmentStatus.PENDING)
        accept()
        verify(enrollmentRepo).lockByCourseIdAndUserId("crs_1", "usr_student")
        verify(enrollmentRepo, never()).findByCourse_IdAndUser_Id(anyString(), anyString())
    }

    @Test
    fun `a clash on the unique rule from a second tab runs the whole block once more, in a new transaction`() {
        val winner = Enrollment(course = course, user = student, role = EnrollmentRole.LEARNER, status = EnrollmentStatus.ACTIVE)
        `when`(enrollmentRepo.lockByCourseIdAndUserId("crs_1", "usr_student")).thenReturn(null, winner)
        doThrow(DataIntegrityViolationException("duplicate key")).`when`(enrollmentRepo).saveAndFlush(anyValue<Enrollment>())

        assertEquals("crs_1", accept().courseId)
        verify(tx, times(2)).execute(ArgumentMatchers.any<TransactionCallback<Any>>())
        verify(inviteRepo, times(2)).findByToken(token)
        verify(enrollmentRepo, times(2)).lockByCourseIdAndUserId("crs_1", "usr_student")
        verify(enrollmentRepo, times(1)).saveAndFlush(anyValue<Enrollment>())
    }

    @Test
    fun `a second clash is not retried again`() {
        doThrow(DataIntegrityViolationException("fk")).`when`(enrollmentRepo).saveAndFlush(anyValue<Enrollment>())

        assertThrows(DataIntegrityViolationException::class.java) { accept() }
        verify(enrollmentRepo, times(2)).saveAndFlush(anyValue<Enrollment>())
    }

    private companion object {
        const val NOW = 1_800_000_000_000L
        const val DAY = 86_400_000L
    }
}
