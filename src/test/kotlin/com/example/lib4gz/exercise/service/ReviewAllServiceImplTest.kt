package com.example.lib4gz.exercise.service

import com.example.lib4gz.auth.service.passThroughTransactionTemplate
import com.example.lib4gz.common.exception.ResourceNotFoundException
import com.example.lib4gz.common.exception.UnauthorizedException
import com.example.lib4gz.courses.repo.LessonCourseAuthView
import com.example.lib4gz.courses.repo.LessonRepo
import com.example.lib4gz.courses.service.EnrollmentService
import com.example.lib4gz.exercise.model.payload.ReviewAllResponse
import com.example.lib4gz.exercise.repo.ReviewAllRepo
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test
import org.mockito.ArgumentMatchers.anyLong
import org.mockito.ArgumentMatchers.eq
import org.mockito.Mockito.inOrder
import org.mockito.Mockito.mock
import org.mockito.Mockito.verifyNoInteractions
import org.mockito.Mockito.`when`

/** Who may mark a lesson as reviewed. What it changes is in `ReviewReadDatabaseTest`. */
class ReviewAllServiceImplTest {

    private val repo = mock(ReviewAllRepo::class.java)
    private val lessonRepo = mock(LessonRepo::class.java)
    private val enrollmentService = mock(EnrollmentService::class.java)
    private val service = ReviewAllServiceImpl(repo, lessonRepo, enrollmentService, passThroughTransactionTemplate())

    init {
        `when`(lessonRepo.findCourseAuthByLessonId("les_1")).thenReturn(LessonCourseAuthView("crs_1", "usr_creator"))
        `when`(enrollmentService.isTeacherInCourse("crs_1", "usr_t")).thenReturn(true)
    }

    @Test
    fun `a teacher's call takes the locks first and answers how many students moved`() {
        `when`(repo.settle(eq("les_1") ?: "", anyLong())).thenReturn(3)
        assertEquals(ReviewAllResponse(3), service.markAllReviewed("les_1", "usr_t").block())
        inOrder(repo).apply {
            verify(repo).lock("les_1")
            verify(repo).settle(eq("les_1") ?: "", anyLong())
        }
    }

    @Test
    fun `anyone else is refused and nothing is written`() {
        val refusal = assertThrows(UnauthorizedException::class.java) { service.markAllReviewed("les_1", "usr_s").block() }
        assertEquals("Only teachers can review students' work", refusal.message)
        verifyNoInteractions(repo)
    }

    @Test
    fun `an unknown lesson is not found`() {
        assertThrows(ResourceNotFoundException::class.java) { service.markAllReviewed("les_x", "usr_t").block() }
        verifyNoInteractions(repo)
    }
}
