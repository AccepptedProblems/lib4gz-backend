package com.example.lib4gz.courses.service

import com.example.lib4gz.auth.model.entity.User
import com.example.lib4gz.auth.repo.UserRepo
import com.example.lib4gz.auth.service.MarkingTransactionManager
import com.example.lib4gz.auth.service.RecordingNotifier
import com.example.lib4gz.auth.service.anyValue
import com.example.lib4gz.common.exception.BadRequestException
import com.example.lib4gz.common.exception.ResourceNotFoundException
import com.example.lib4gz.common.exception.UnauthorizedException
import com.example.lib4gz.common.paging.Cursor
import com.example.lib4gz.courses.model.entity.Course
import com.example.lib4gz.courses.model.entity.Enrollment
import com.example.lib4gz.courses.model.entity.EnrollmentRole
import com.example.lib4gz.courses.model.entity.EnrollmentStatus
import com.example.lib4gz.courses.model.mapper.EnrollmentMapper
import com.example.lib4gz.courses.model.payload.EnrollmentRequest
import com.example.lib4gz.courses.model.payload.UpdateEnrollmentRequest
import com.example.lib4gz.courses.repo.CourseRepo
import com.example.lib4gz.courses.repo.EnrollmentKey
import com.example.lib4gz.courses.repo.EnrollmentRepo
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.mockito.ArgumentMatchers
import org.mockito.Mockito.clearInvocations
import org.mockito.Mockito.inOrder
import org.mockito.Mockito.mock
import org.mockito.Mockito.never
import org.mockito.Mockito.times
import org.mockito.Mockito.verify
import org.mockito.Mockito.verifyNoInteractions
import org.mockito.Mockito.verifyNoMoreInteractions
import org.mockito.Mockito.`when`
import org.springframework.aop.framework.ProxyFactory
import org.springframework.transaction.TransactionManager
import org.springframework.transaction.annotation.AnnotationTransactionAttributeSource
import org.springframework.transaction.interceptor.TransactionInterceptor
import org.springframework.transaction.support.TransactionTemplate
import java.util.Optional

class EnrollmentServiceImplTest {

    private val enrollmentRepo = mock(EnrollmentRepo::class.java)
    private val courseRepo = mock(CourseRepo::class.java)
    private val userRepo = mock(UserRepo::class.java)
    private val notifier = RecordingNotifier()
    private val transactions = MarkingTransactionManager()
    private val service = EnrollmentServiceImpl(
        enrollmentRepo, courseRepo, userRepo, EnrollmentMapper(), TransactionTemplate(transactions), notifier.mock
    )

    private val teacher = User(id = "usr_teacher", email = "t@x.com", username = "teacher", name = "Teacher")
    private val student = User(id = "usr_student", email = "s@x.com", username = "student", name = "Student")
    private val course = Course(id = "crs_1", title = "Algebra", createdBy = teacher)

    /** Arguments of each `findCoursePage` call: courseId, statuses, pattern, after, max. */
    private val calls = mutableListOf<List<Any?>>()
    private var rows: List<Enrollment> = emptyList()

    @BeforeEach
    fun setUp() {
        `when`(courseRepo.findById("crs_1")).thenReturn(Optional.of(course))
        `when`(courseRepo.findById("crs_x")).thenReturn(Optional.empty())
        `when`(
            enrollmentRepo.findCoursePage(
                anyValue(), anyValue(), ArgumentMatchers.any(), ArgumentMatchers.any(), ArgumentMatchers.anyInt()
            )
        ).thenAnswer { calls += it.arguments.toList(); rows }
    }

    private fun page(
        user: String = "usr_teacher",
        limit: String? = "20",
        cursor: String? = null,
        status: String? = null,
        q: String? = null,
        courseId: String = "crs_1",
    ) = service.pageCourseEnrollments(courseId, user, limit, cursor, status, q).block()!!

    private fun enrollment(n: Int, createdAt: Long) = Enrollment(
        id = "enr_$n", course = course, user = student, role = EnrollmentRole.LEARNER,
        status = EnrollmentStatus.PENDING, createdAt = createdAt
    )

    private val statuses get() = calls.single()[1]
    private val pattern get() = calls.single()[2]
    private val after get() = calls.single()[3]
    private val max get() = calls.single()[4]

    @Test
    fun `a caller who is not a teacher is refused before any input is read or any row is asked for`() {
        for (input in listOf(
            Triple("not-a-cursor", "nope", "x".repeat(500)),
            Triple(null, null, null),
        )) {
            val error = assertThrows(UnauthorizedException::class.java) {
                page(user = "usr_student", cursor = input.first, status = input.second, q = input.third)
            }
            assertEquals("Only teachers can view all enrollments", error.message)
        }
        assertTrue(calls.isEmpty())
    }

    @Test
    fun `an active teacher who did not create the course may read the page`() {
        `when`(enrollmentRepo.findActiveEnrollment("crs_1", "usr_co")).thenReturn(
            Enrollment(course = course, user = student, role = EnrollmentRole.TEACHER, status = EnrollmentStatus.ACTIVE)
        )
        page(user = "usr_co")
        assertEquals(1, calls.size)
    }

    @Test
    fun `an unknown course is a not-found, worded as the old list words it`() {
        val error = assertThrows(ResourceNotFoundException::class.java) { page(courseId = "crs_x") }
        assertEquals("Course not found with id: crs_x", error.message)
        assertTrue(calls.isEmpty())
    }

    @Test
    fun `an unknown state is a bad request and no row is asked for`() {
        val error = assertThrows(BadRequestException::class.java) { page(status = "pending,archived") }
        assertEquals("The state filter can only hold pending, active, rejected or inactive.", error.message)
        assertTrue(calls.isEmpty())
    }

    @Test
    fun `the state list ignores case and blanks`() {
        page(status = " Pending, ,ACTIVE,active ,")
        assertEquals(setOf(EnrollmentStatus.PENDING, EnrollmentStatus.ACTIVE), statuses)
    }

    @Test
    fun `no state, an empty one or only commas means every state`() {
        for (raw in listOf(null, "", " , ,")) {
            calls.clear()
            page(status = raw)
            assertEquals(emptySet<EnrollmentStatus>(), statuses)
        }
    }

    @Test
    fun `the search is trimmed, and blank means no search`() {
        page(q = "  ann  ")
        assertEquals("%ann%", pattern)
        for (raw in listOf(null, "", "   ")) {
            calls.clear()
            page(q = raw)
            assertNull(pattern)
        }
    }

    @Test
    fun `NUL characters are removed from the search before it is trimmed and cut, and only NULs means no search`() {
        page(q = " a\u0000n\u0000n ")
        assertEquals("%ann%", pattern)
        calls.clear()
        page(q = "\u0000 b " + "\u0000".repeat(150))
        assertEquals("%b%", pattern)
        calls.clear()
        page(q = "\u0000".repeat(50) + "c".repeat(100) + "d")
        assertEquals("%" + "c".repeat(100) + "%", pattern)
        for (raw in listOf("\u0000", "\u0000\u0000", " \u0000 ")) {
            calls.clear()
            page(q = raw)
            assertNull(pattern)
        }
    }

    @Test
    fun `a search longer than 100 characters is cut to its first 100`() {
        page(q = "  " + "a".repeat(100) + "bcd")
        assertEquals("%" + "a".repeat(100) + "%", pattern)
    }

    @Test
    fun `percent, underscore and the escape character are escaped so they match themselves`() {
        page(q = "50%_off!")
        assertEquals("%50!%!_off!!%", pattern)
    }

    @Test
    fun `one row more than the limit is asked for, the limit clamped and never refused`() {
        val cases = mapOf(null to 21, "" to 21, "abc" to 21, "5" to 6, "0" to 2, "-3" to 2, "1000" to 101, "99999999999999999999" to 101)
        for ((raw, expected) in cases) {
            calls.clear()
            page(limit = raw)
            assertEquals(expected, max, "limit=$raw")
        }
    }

    @Test
    fun `a full page carries a cursor for the next one, built from its last row`() {
        rows = listOf(enrollment(3, 300), enrollment(2, 200), enrollment(1, 200))

        val first = page(limit = "2")

        assertEquals(listOf("enr_3", "enr_2"), first.items.map { it.id })
        assertEquals(Cursor.encode(200L, "enr_2"), first.nextCursor)
        assertEquals("Algebra", first.items[0].courseName)
        assertNull(after)

        calls.clear()
        rows = listOf(enrollment(1, 200))
        val second = page(limit = "2", cursor = first.nextCursor)

        assertEquals(EnrollmentKey(200L, "enr_2"), after)
        assertEquals(listOf("enr_1"), second.items.map { it.id })
        assertNull(second.nextCursor)
    }

    @Test
    fun `a page with exactly the limit has no next cursor`() {
        rows = listOf(enrollment(2, 200), enrollment(1, 100))
        val result = page(limit = "2")
        assertEquals(2, result.items.size)
        assertNull(result.nextCursor)
    }

    @Test
    fun `a malformed cursor is a bad request and no row is asked for`() {
        for (raw in listOf("not-a-cursor", Cursor.encode("yesterday", "enr_1"), Cursor.encode(1L))) {
            assertThrows(BadRequestException::class.java) { page(cursor = raw) }
        }
        assertTrue(calls.isEmpty())
    }

    // Remove (Q19). The row is read with the locked read by id.

    private val coTeacher = User(id = "usr_co", email = "c@x.com", username = "co", name = "Co")
    private val stranger = User(id = "usr_other", email = "o@x.com", username = "other", name = "Other")

    /** The row Remove reads, its saves recorded as they were at that moment. */
    private fun row(owner: User, status: EnrollmentStatus, role: EnrollmentRole = EnrollmentRole.LEARNER): Enrollment {
        val e = Enrollment(id = "enr_r", course = course, user = owner, role = role, status = status)
        `when`(enrollmentRepo.lockById("enr_r")).thenReturn(e)
        return e
    }

    private val saves = mutableListOf<EnrollmentStatus>()

    private fun recordSaves() {
        `when`(enrollmentRepo.saveAndFlush(anyValue<Enrollment>())).thenAnswer {
            val e = it.arguments[0] as Enrollment
            saves += e.status
            e
        }
    }

    private fun activeCoTeacher() {
        `when`(enrollmentRepo.findActiveEnrollment("crs_1", "usr_co")).thenReturn(
            Enrollment(course = course, user = coTeacher, role = EnrollmentRole.TEACHER, status = EnrollmentStatus.ACTIVE)
        )
    }

    private fun remove(caller: String) = service.removeEnrollment("enr_r", caller).block()

    @Test
    fun `a teacher's Remove turns a row of any state INACTIVE through the entity and deletes nothing`() {
        recordSaves()
        activeCoTeacher()
        for (caller in listOf("usr_teacher", "usr_co")) {
            for (status in listOf(EnrollmentStatus.PENDING, EnrollmentStatus.ACTIVE, EnrollmentStatus.REJECTED)) {
                saves.clear()
                val e = row(student, status)
                remove(caller)
                assertEquals(EnrollmentStatus.INACTIVE, e.status, "$caller on $status")
                assertEquals(listOf(EnrollmentStatus.INACTIVE), saves, "$caller on $status")
            }
        }
        verify(enrollmentRepo, never()).delete(anyValue())
        verify(enrollmentRepo, never()).findById(anyValue())
    }

    @Test
    fun `a teacher's Remove of a row already INACTIVE changes nothing`() {
        recordSaves()
        val e = row(student, EnrollmentStatus.INACTIVE)
        remove("usr_teacher")
        assertEquals(EnrollmentStatus.INACTIVE, e.status)
        assertTrue(saves.isEmpty())
        verify(enrollmentRepo, never()).delete(anyValue())
    }

    @Test
    fun `a teacher removing their own row is treated as a teacher, the creator included`() {
        recordSaves()
        activeCoTeacher()
        val own = row(coTeacher, EnrollmentStatus.ACTIVE, EnrollmentRole.TEACHER)
        remove("usr_co")
        assertEquals(EnrollmentStatus.INACTIVE, own.status)

        // The creator's own PENDING or REJECTED row is a teacher's Remove too: INACTIVE, never deleted
        // and never refused.
        for (status in listOf(EnrollmentStatus.PENDING, EnrollmentStatus.REJECTED)) {
            val creatorRow = row(teacher, status, EnrollmentRole.TEACHER)
            remove("usr_teacher")
            assertEquals(EnrollmentStatus.INACTIVE, creatorRow.status)
        }
        verify(enrollmentRepo, never()).delete(anyValue())
    }

    @Test
    fun `a person withdrawing their own PENDING request deletes the row`() {
        recordSaves()
        val e = row(student, EnrollmentStatus.PENDING)
        remove("usr_student")
        verify(enrollmentRepo).delete(e)
        assertTrue(saves.isEmpty())
    }

    @Test
    fun `a person leaving while ACTIVE becomes INACTIVE`() {
        recordSaves()
        val e = row(student, EnrollmentStatus.ACTIVE)
        remove("usr_student")
        assertEquals(EnrollmentStatus.INACTIVE, e.status)
        assertEquals(listOf(EnrollmentStatus.INACTIVE), saves)
        verify(enrollmentRepo, never()).delete(anyValue())
    }

    @Test
    fun `a person cannot erase their own REJECTED or INACTIVE row`() {
        recordSaves()
        for (status in listOf(EnrollmentStatus.REJECTED, EnrollmentStatus.INACTIVE)) {
            val e = row(student, status)
            val error = assertThrows(UnauthorizedException::class.java) { remove("usr_student") }
            assertEquals("Ask your teacher to let you back into this course.", error.message)
            assertEquals(status, e.status)
        }
        assertTrue(saves.isEmpty())
        verify(enrollmentRepo, never()).delete(anyValue())
    }

    @Test
    fun `anyone else is refused as before and nothing is written`() {
        recordSaves()
        // An ACTIVE LEARNER of the course is not a teacher.
        `when`(enrollmentRepo.findActiveEnrollment("crs_1", "usr_other")).thenReturn(
            Enrollment(course = course, user = stranger, role = EnrollmentRole.LEARNER, status = EnrollmentStatus.ACTIVE)
        )
        for (status in EnrollmentStatus.entries) {
            val e = row(student, status)
            val error = assertThrows(UnauthorizedException::class.java) { remove("usr_other") }
            assertEquals("You can only remove your own enrollment or be a teacher", error.message)
            assertEquals(status, e.status)
        }
        assertTrue(saves.isEmpty())
        verify(enrollmentRepo, never()).delete(anyValue())
    }

    @Test
    fun `an unknown enrollment is a not-found`() {
        val error = assertThrows(ResourceNotFoundException::class.java) {
            service.removeEnrollment("enr_none", "usr_teacher").block()
        }
        assertEquals("Enrollment not found with id: enr_none", error.message)
    }

    // Who is told

    /** `usr_student`, or [user], finds no row yet in `crs_1`, whose other active teacher is `usr_co`. */
    private fun canJoin(user: User = student, teachers: List<String> = listOf("usr_co", "usr_teacher")) {
        `when`(userRepo.findById(user.id)).thenReturn(Optional.of(user))
        `when`(enrollmentRepo.save(anyValue<Enrollment>())).thenAnswer { it.arguments[0] }
        `when`(enrollmentRepo.findActiveTeacherIds("crs_1")).thenReturn(teachers)
    }

    private fun join(user: User = student, on: EnrollmentService = service) =
        on.requestEnrollment("crs_1", user.id, EnrollmentRequest()).block()!!

    private fun pendingRow(status: EnrollmentStatus) = Enrollment(
        id = "enr_9", course = course, user = student, role = EnrollmentRole.LEARNER, status = status
    ).also {
        `when`(enrollmentRepo.findById("enr_9")).thenReturn(Optional.of(it))
        `when`(enrollmentRepo.save(anyValue<Enrollment>())).thenAnswer { saved -> saved.arguments[0] }
    }

    @Test
    fun `a join request tells every teacher of the course once, the creator included`() {
        canJoin()

        join()

        verify(notifier.mock).enrollmentRequested("usr_student", listOf("usr_co", "usr_teacher"), "crs_1", "Algebra")
        assertEquals(listOf(false), notifier.calledInTransaction)
    }

    @Test
    fun `the creator is among the teachers without a row of their own`() {
        `when`(enrollmentRepo.findActiveTeacherIds("crs_1")).thenReturn(listOf("usr_co"))
        assertEquals(listOf("usr_co", "usr_teacher"), service.teacherIdsOfCourse("crs_1"))
        assertEquals(emptyList<String>(), service.teacherIdsOfCourse("crs_x"))
    }

    @Test
    fun `asking again, with a row already there, tells nobody`() {
        canJoin()
        `when`(enrollmentRepo.findByCourse_IdAndUser_Id("crs_1", "usr_student")).thenReturn(enrollment(1, 100))

        join()

        verifyNoInteractions(notifier.mock)
    }

    @Test
    fun `the creator enrolling in their own course tells nobody`() {
        canJoin(teacher)

        join(teacher)

        verifyNoInteractions(notifier.mock)
    }

    @Test
    fun `a join request still answers when the teachers cannot be looked up`() {
        canJoin()
        `when`(enrollmentRepo.findActiveTeacherIds("crs_1")).thenThrow(IllegalStateException("down"))

        assertEquals(EnrollmentStatus.PENDING, join().status)

        verifyNoInteractions(notifier.mock)
    }

    @Test
    fun `approving a row that was not active tells its person`() {
        for (status in EnrollmentStatus.entries - EnrollmentStatus.ACTIVE) {
            pendingRow(status)
            service.approveEnrollment("enr_9", "usr_teacher").block()
        }

        verify(notifier.mock, times(3)).enrollmentApproved("usr_teacher", "usr_student", "crs_1", "Algebra")
        assertEquals(listOf(false, false, false), notifier.calledInTransaction)
    }

    @Test
    fun `approving someone who is already in tells nobody`() {
        pendingRow(EnrollmentStatus.ACTIVE)

        service.approveEnrollment("enr_9", "usr_teacher").block()

        verifyNoInteractions(notifier.mock)
    }

    @Test
    fun `a reject of someone who is not in calls nothing`() {
        for (status in EnrollmentStatus.entries - EnrollmentStatus.ACTIVE) {
            pendingRow(status)
            service.rejectEnrollment("enr_9", "usr_teacher").block()
        }

        verifyNoInteractions(notifier.mock)
    }

    // The end of an enrollment deletes the person's lines about the course.

    private fun update(status: EnrollmentStatus? = null, role: EnrollmentRole? = null, on: EnrollmentService = service) =
        on.updateEnrollment("enr_9", "usr_teacher", UpdateEnrollmentRequest(role, status)).block()

    /** The row was saved, then the notifier was called once, for the student and `crs_1`, in no transaction. */
    private fun verifyEndedAfter(save: EnrollmentRepo.() -> Unit) {
        val order = inOrder(enrollmentRepo, notifier.mock)
        order.verify(enrollmentRepo).save()
        order.verify(notifier.mock).enrollmentEnded("usr_student", "crs_1")
        verifyNoMoreInteractions(notifier.mock)
        assertEquals(listOf(false), notifier.calledInTransaction)
    }

    private fun forgetCalls() {
        clearInvocations(enrollmentRepo, notifier.mock)
        notifier.calledInTransaction.clear()
    }

    @Test
    fun `an update that takes someone out of ACTIVE ends their enrollment`() {
        for (status in EnrollmentStatus.entries - EnrollmentStatus.ACTIVE) {
            forgetCalls()
            val e = pendingRow(EnrollmentStatus.ACTIVE)
            update(status)
            verifyEndedAfter { save(e) }
        }
    }

    @Test
    fun `a reject of someone who is in ends their enrollment`() {
        val e = pendingRow(EnrollmentStatus.ACTIVE)
        service.rejectEnrollment("enr_9", "usr_teacher").block()
        verifyEndedAfter { save(e) }
    }

    @Test
    fun `an update from REJECTED to PENDING calls nothing`() {
        pendingRow(EnrollmentStatus.REJECTED)
        update(EnrollmentStatus.PENDING)
        verifyNoInteractions(notifier.mock)
    }

    @Test
    fun `a role change, or an update to the state ACTIVE already, calls nothing`() {
        pendingRow(EnrollmentStatus.ACTIVE)
        update(role = EnrollmentRole.TEACHER)
        update(EnrollmentStatus.ACTIVE)
        verifyNoInteractions(notifier.mock)
    }

    @Test
    fun `a Remove that leaves the row INACTIVE ends the enrollment, after its transaction`() {
        recordSaves()
        for (caller in listOf("usr_teacher", "usr_student")) {
            forgetCalls()
            val e = row(student, EnrollmentStatus.ACTIVE)
            remove(caller)
            verifyEndedAfter { saveAndFlush(e) }
        }
    }

    @Test
    fun `a withdrawn request ends the enrollment, after its transaction`() {
        val e = row(student, EnrollmentStatus.PENDING)
        remove("usr_student")
        verifyEndedAfter { delete(e) }
    }

    @Test
    fun `a refused Remove calls nothing`() {
        row(student, EnrollmentStatus.REJECTED)
        assertThrows(UnauthorizedException::class.java) { remove("usr_student") }
        assertThrows(UnauthorizedException::class.java) { remove("usr_other") }
        verifyNoInteractions(notifier.mock)
    }

    /** The class is `@Transactional`. That transaction ends when the method hands back its `Mono`. */
    @Test
    fun `through the transaction proxy the notifier is still called outside a transaction`() {
        canJoin()
        recordSaves()
        val proxy = ProxyFactory(service).apply {
            addAdvice(TransactionInterceptor(transactions as TransactionManager, AnnotationTransactionAttributeSource()))
        }.proxy as EnrollmentService
        pendingRow(EnrollmentStatus.PENDING)

        join(on = proxy)
        proxy.approveEnrollment("enr_9", "usr_teacher").block()
        pendingRow(EnrollmentStatus.ACTIVE)
        update(EnrollmentStatus.INACTIVE, on = proxy)
        pendingRow(EnrollmentStatus.ACTIVE)
        proxy.rejectEnrollment("enr_9", "usr_teacher").block()
        row(student, EnrollmentStatus.ACTIVE)
        proxy.removeEnrollment("enr_r", "usr_teacher").block()

        // One for each call, and the block of Remove.
        assertEquals(6, transactions.begun)
        assertEquals(List(5) { false }, notifier.calledInTransaction)
    }
}
