package com.example.lib4gz.exercise.service

import com.example.lib4gz.auth.model.entity.User
import com.example.lib4gz.auth.repo.UserRepo
import com.example.lib4gz.auth.service.MarkingTransactionManager
import com.example.lib4gz.auth.service.RecordingNotifier
import com.example.lib4gz.auth.service.anyValue
import com.example.lib4gz.auth.service.passThroughTransactionTemplate
import com.example.lib4gz.common.exception.BadRequestException
import com.example.lib4gz.common.exception.ResourceNotFoundException
import com.example.lib4gz.common.exception.UnauthorizedException
import com.example.lib4gz.courses.model.entity.Course
import com.example.lib4gz.courses.model.entity.Enrollment
import com.example.lib4gz.courses.model.entity.EnrollmentRole
import com.example.lib4gz.courses.model.entity.EnrollmentStatus
import com.example.lib4gz.courses.model.entity.Lesson
import com.example.lib4gz.courses.model.entity.Module
import com.example.lib4gz.courses.model.mapper.EnrollmentMapper
import com.example.lib4gz.courses.repo.CourseRepo
import com.example.lib4gz.courses.repo.EnrollmentRepo
import com.example.lib4gz.courses.repo.LessonCourseAuthView
import com.example.lib4gz.courses.repo.LessonRepo
import com.example.lib4gz.courses.service.EnrollmentServiceImpl
import com.example.lib4gz.exercise.model.entity.LessonReview
import com.example.lib4gz.exercise.model.entity.SubmissionStatus
import com.example.lib4gz.exercise.model.mapper.LessonReviewMapper
import com.example.lib4gz.exercise.model.payload.LessonReviewResponse
import com.example.lib4gz.exercise.repo.LessonReviewRepo
import jakarta.persistence.EntityManager
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.mockito.ArgumentMatchers.anyString
import org.mockito.Mockito.mock
import org.mockito.Mockito.mockingDetails
import org.mockito.Mockito.never
import org.mockito.Mockito.verify
import org.mockito.Mockito.verifyNoInteractions
import org.mockito.Mockito.`when`
import org.springframework.transaction.support.TransactionTemplate
import java.util.Optional

/**
 * Who may write and read a lesson review, and what a save does, against mocked repositories and a mocked entity
 * manager. Who is a teacher is decided by the real enrolment service.
 */
class LessonReviewServiceImplTest {

    private val lessonReviewRepo = mock(LessonReviewRepo::class.java)
    private val lessonRepo = mock(LessonRepo::class.java)
    private val enrollmentRepo = mock(EnrollmentRepo::class.java)
    private val courseRepo = mock(CourseRepo::class.java)
    private val userRepo = mock(UserRepo::class.java)
    private val entityManager = mock(EntityManager::class.java)

    private val notifier = RecordingNotifier()

    private val enrollmentService = EnrollmentServiceImpl(
        enrollmentRepo, courseRepo, userRepo, EnrollmentMapper(), passThroughTransactionTemplate(), notifier.mock
    )
    private val service = LessonReviewServiceImpl(
        lessonReviewRepo, lessonRepo, enrollmentRepo, userRepo, enrollmentService,
        LessonReviewMapper(), TransactionTemplate(MarkingTransactionManager()), entityManager, notifier.mock
    )

    private val creator = user("usr_creator")
    private val teacher = user("usr_teacher")
    private val learner = user("usr_learner")
    private val otherLearner = user("usr_other")
    private val course = Course(id = "crs_1", title = "C", createdBy = creator)

    private fun user(id: String) = User(id = id, email = "$id@x.com", username = id, name = "Name $id")

    private fun enrolled(user: User, role: EnrollmentRole) {
        val enrollment = Enrollment(course = course, user = user, role = role, status = EnrollmentStatus.ACTIVE)
        `when`(enrollmentRepo.findActiveEnrollment("crs_1", user.id)).thenReturn(enrollment)
    }

    /** A removed member, a stranger and another course's teacher have no active enrolment here. */
    @BeforeEach
    fun stubs() {
        `when`(lessonRepo.findCourseAuthByLessonId("les_1")).thenReturn(LessonCourseAuthView("crs_1", "usr_creator"))
        `when`(courseRepo.findById("crs_1")).thenReturn(Optional.of(course))
        enrolled(teacher, EnrollmentRole.TEACHER)
        enrolled(learner, EnrollmentRole.LEARNER)
        enrolled(otherLearner, EnrollmentRole.LEARNER)
        listOf(creator, teacher).forEach { `when`(userRepo.findById(it.id)).thenReturn(Optional.of(it)) }
        handedIn("usr_learner", 1)
    }

    private fun handedIn(studentId: String, count: Long) {
        `when`(lessonReviewRepo.countSubmissions(anyString(), anyString(), anyValue())).thenAnswer {
            if (it.arguments[1] == studentId) count else 0L
        }
    }

    private fun existing(writtenBy: User = teacher): LessonReview {
        val review = LessonReview(lessonId = "les_1", user = learner, writtenBy = writtenBy, content = "old")
        `when`(lessonReviewRepo.findForUpdate("les_1", "usr_learner")).thenReturn(review)
        return review
    }

    private fun save(
        content: String?,
        by: String = "usr_teacher",
        student: String = "usr_learner",
        lessonId: String = "les_1"
    ): LessonReviewResponse? =
        service.saveReview(lessonId = lessonId, studentId = student, teacherId = by, content = content).block()

    private fun calls(mock: Any, method: String) = mockingDetails(mock).invocations.filter { it.method.name == method }

    private fun persisted() = calls(entityManager, "persist").map { it.arguments[0] as LessonReview }

    private fun assertCreated(by: User) {
        val response = save("  Well done. \n", by = by.id)!!

        val review = persisted().single()
        assertEquals("les_1", review.lessonId)
        assertSame(learner, review.user)
        assertSame(by, review.writtenBy)
        assertEquals("Well done.", review.content)
        assertEquals("les_1", response.lessonId)
        assertEquals("usr_learner", response.userId)
        assertEquals("Well done.", response.content)
        assertEquals(by.id, response.writtenBy.id)
        assertEquals(by.name, response.writtenBy.name)
        assertEquals(by.email, response.writtenBy.email)
        assertEquals(by.avatarUrl, response.writtenBy.avatarUrl)
        assertEquals(review.updatedAt, response.updatedAt)
    }

    @Test
    fun `a teacher's first save creates the review`() = assertCreated(teacher)

    @Test
    fun `the creator with no enrolment creates a review too`() = assertCreated(creator)

    @Test
    fun `an overwrite of another teacher's review changes the same row`() {
        val review = existing(writtenBy = creator)

        val response = save("new")!!

        assertEquals("new", review.content)
        assertSame(teacher, review.writtenBy)
        assertEquals("new", response.content)
        assertEquals("usr_teacher", response.writtenBy.id)
        verifyNoInteractions(entityManager)
    }

    @Test
    fun `blank content removes the review and answers empty`() {
        listOf(null, "", " \t\n", "\u00A0").forEach { content ->
            val review = existing()
            assertNull(save(content))
            assertSame(review, calls(entityManager, "remove").last().arguments[0])
        }
        assertEquals(4, calls(entityManager, "remove").size)
        assertEquals(emptyList<Any>(), persisted())
    }

    @Test
    fun `blank content with no review removes nothing`() {
        assertNull(save(" "))
        verifyNoInteractions(entityManager)
    }

    /** Removed with nothing about the person asked: neither their enrolment nor their work. */
    private fun assertBlankSaveAsksNothingAbout(student: String) {
        val review = LessonReview(lessonId = "les_1", user = user(student), writtenBy = teacher, content = "old")
        `when`(lessonReviewRepo.findForUpdate("les_1", student)).thenReturn(review)

        assertNull(save("", student = student))

        assertSame(review, calls(entityManager, "remove").single().arguments[0])
        verify(enrollmentRepo, never()).findActiveEnrollment("crs_1", student)
        assertEquals(emptyList<Any>(), calls(lessonReviewRepo, "countSubmissions"))
    }

    @Test
    fun `a blank save removes the review of a removed member`() = assertBlankSaveAsksNothingAbout("usr_removed")

    @Test
    fun `a blank save removes the review of a student with nothing handed in`() =
        assertBlankSaveAsksNothingAbout("usr_other")

    @Test
    fun `a blank save for an id that is nobody answers empty like any other with no review`() {
        assertNull(save("", student = "usr_nobody"))
        verifyNoInteractions(entityManager)
    }

    @Test
    fun `a blank save in an unknown lesson is not found`() =
        assertRefused<ResourceNotFoundException>("Lesson not found with id: les_x") { save("", lessonId = "les_x") }

    @Test
    fun `exactly 5,000 characters with spaces around them are accepted`() {
        val text = "a".repeat(5_000)
        assertEquals(text, save("  $text  ")!!.content)
    }

    private inline fun <reified T : Throwable> assertRefused(sentence: String, crossinline action: () -> Unit) {
        val refusal = assertThrows(T::class.java) { action() }
        assertEquals(sentence, refusal.message)
        verifyNoInteractions(entityManager)
    }

    /** Refused before anything about the student or the content is looked at. */
    private fun assertNotATeacher(caller: String, student: String = "usr_learner") {
        listOf("text", "", "a".repeat(5_001)).forEach { content ->
            assertRefused<UnauthorizedException>("Only teachers can write a lesson review") {
                save(content, by = caller, student = student)
            }
        }
        if (student != caller) verify(enrollmentRepo, never()).findActiveEnrollment("crs_1", student)
        assertEquals(emptyList<Any>(), calls(lessonReviewRepo, "countSubmissions"))
        assertEquals(emptyList<Any>(), calls(lessonReviewRepo, "findForUpdate"))
    }

    @Test
    fun `a learner cannot review themselves`() = assertNotATeacher("usr_learner")

    @Test
    fun `a learner cannot review another learner`() = assertNotATeacher("usr_other")

    @Test
    fun `a removed member cannot write a review`() = assertNotATeacher("usr_removed")

    @Test
    fun `a stranger cannot write a review`() = assertNotATeacher("usr_stranger")

    @Test
    fun `a teacher of another course cannot write a review`() = assertNotATeacher("usr_elsewhere")

    @Test
    fun `an unknown lesson is not found`() =
        assertRefused<ResourceNotFoundException>("Lesson not found with id: les_x") { save("text", lessonId = "les_x") }

    @Test
    fun `5,001 characters are refused`() =
        assertRefused<BadRequestException>("A review can hold at most 5,000 characters.") { save("a".repeat(5_001)) }

    private fun assertNotAStudent(student: String, by: String = "usr_teacher") =
        assertRefused<BadRequestException>("This person is not a student of this course.") {
            save("text", by = by, student = student)
        }

    @Test
    fun `a removed member cannot be reviewed`() = assertNotAStudent("usr_removed")

    @Test
    fun `a stranger cannot be reviewed`() = assertNotAStudent("usr_stranger")

    @Test
    fun `a teacher of the course cannot be reviewed`() = assertNotAStudent("usr_teacher", by = "usr_creator")

    @Test
    fun `a student who handed in nothing cannot be reviewed`() {
        assertRefused<BadRequestException>("This student has handed in nothing in this lesson.") {
            save("text", student = "usr_other")
        }
        val asked = calls(lessonReviewRepo, "countSubmissions").single().arguments
        assertEquals("les_1", asked[0])
        assertEquals("usr_other", asked[1])
        assertEquals(
            listOf(SubmissionStatus.SUBMITTED, SubmissionStatus.APPROVED),
            (asked[2] as Collection<*>).toList()
        )
    }

    private fun mine(userId: String, lessonId: String = "les_1") = service.getMyReview(lessonId, userId).block()

    @Test
    fun `a learner reads their own review`() {
        val review = LessonReview(lessonId = "les_1", user = learner, writtenBy = teacher, content = "Good")
        `when`(lessonReviewRepo.findForStudent("les_1", "usr_learner")).thenReturn(review)

        assertEquals("Good", mine("usr_learner")!!.content)
        val asked = calls(lessonReviewRepo, "findForStudent").single().arguments
        assertEquals(listOf("les_1", "usr_learner"), asked.toList())
    }

    @Test
    fun `a learner with no review gets empty`() = assertNull(mine("usr_learner"))

    @Test
    fun `the creator with no enrolment and no review gets empty`() = assertNull(mine("usr_creator"))

    private fun assertCannotRead(userId: String) {
        assertRefused<UnauthorizedException>("You must be enrolled in the course to see your review") { mine(userId) }
        assertEquals(emptyList<Any>(), calls(lessonReviewRepo, "findForStudent"))
    }

    @Test
    fun `a removed member cannot read a review`() = assertCannotRead("usr_removed")

    @Test
    fun `a stranger cannot read a review`() = assertCannotRead("usr_stranger")

    @Test
    fun `reading in an unknown lesson is not found`() =
        assertRefused<ResourceNotFoundException>("Lesson not found with id: les_x") { mine("usr_learner", "les_x") }

    // Who is told

    private fun lessonHasTitle() {
        val module = Module(id = "mod_1", course = course, title = "M", orderIndex = 0)
        `when`(lessonRepo.findById("les_1"))
            .thenReturn(Optional.of(Lesson(id = "les_1", module = module, title = "Fractions", orderIndex = 0)))
    }

    @Test
    fun `a written review tells the student, after the commit`() {
        lessonHasTitle()

        save("Well done.")

        verify(notifier.mock).lessonReviewed("usr_teacher", "usr_learner", "crs_1", "C", "les_1", "Fractions")
        assertEquals(listOf(false), notifier.calledInTransaction)
    }

    @Test
    fun `a removed review tells nobody`() {
        lessonHasTitle()
        existing()

        save("  ")

        verifyNoInteractions(notifier.mock)
    }
}
