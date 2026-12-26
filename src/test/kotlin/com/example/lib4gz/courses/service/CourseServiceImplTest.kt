package com.example.lib4gz.courses.service

import com.example.lib4gz.auth.model.entity.User
import com.example.lib4gz.auth.repo.UserRepo
import com.example.lib4gz.auth.service.passThroughTransactionTemplate
import com.example.lib4gz.board.repo.BoardNoteRepo
import com.example.lib4gz.common.utils.ExpandTokens
import com.example.lib4gz.courses.model.entity.Course
import com.example.lib4gz.courses.model.entity.Enrollment
import com.example.lib4gz.courses.model.entity.EnrollmentRole
import com.example.lib4gz.courses.model.entity.EnrollmentStatus
import com.example.lib4gz.courses.model.entity.Visibility
import com.example.lib4gz.courses.model.mapper.EnrollmentMapper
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
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.mockito.Mockito.mock
import org.mockito.Mockito.never
import org.mockito.Mockito.verify
import org.mockito.Mockito.`when`
import java.util.Optional

/** The course read's `?expand=pendingCount`. */
class CourseServiceImplTest {

    private val courseRepo = mock(CourseRepo::class.java)
    private val enrollmentRepo = mock(EnrollmentRepo::class.java)
    private val moduleRepo = mock(ModuleRepo::class.java)

    private val service = CourseServiceImpl(
        courseRepo = courseRepo,
        userRepo = mock(UserRepo::class.java),
        enrollmentRepo = enrollmentRepo,
        moduleRepo = moduleRepo,
        lessonRepo = mock(LessonRepo::class.java),
        exerciseRepo = mock(ExerciseRepo::class.java),
        questionRepo = mock(QuestionRepo::class.java),
        raceQuestionRepo = mock(RaceQuestionRepo::class.java),
        fisherQuizRepo = mock(FisherQuizRepo::class.java),
        fisherQuestionRepo = mock(FisherQuestionRepo::class.java),
        fisherGameEnding = mock(FisherGameEnding::class.java),
        enrollmentMapper = EnrollmentMapper(),
        progressService = mock(ProgressService::class.java),
        transactionTemplate = passThroughTransactionTemplate(),
        attachmentRepo = mock(SubmissionAttachmentRepo::class.java),
        attachmentSweepJob = mock(AttachmentSweepJob::class.java),
        boardNoteRepo = mock(BoardNoteRepo::class.java)
    )

    private val creator = User(id = "usr_creator", email = "c@x.com", username = "creator", name = "Creator")
    private val other = User(id = "usr_other", email = "o@x.com", username = "other", name = "Other")
    private val course = Course(id = "crs_1", title = "Algebra", visibility = Visibility.PUBLIC, createdBy = creator)

    private val pendingCountToken = ExpandTokens.parse("pendingCount")

    @BeforeEach
    fun setUp() {
        `when`(courseRepo.findById("crs_1")).thenReturn(Optional.of(course))
        `when`(moduleRepo.countByCourse_Id("crs_1")).thenReturn(2)
        `when`(enrollmentRepo.countByCourse_IdAndStatus("crs_1", EnrollmentStatus.ACTIVE)).thenReturn(5)
        `when`(enrollmentRepo.countByCourse_IdAndStatus("crs_1", EnrollmentStatus.PENDING)).thenReturn(3)
    }

    private fun enrolled(userId: String, role: EnrollmentRole, status: EnrollmentStatus) {
        `when`(enrollmentRepo.findByCourse_IdAndUser_Id("crs_1", userId))
            .thenReturn(Enrollment(course = course, user = other, role = role, status = status))
    }

    private fun read(userId: String, expand: ExpandTokens) = service.getCourseById("crs_1", userId, expand).block()!!

    @Test
    fun `the creator with the token gets the number of waiting requests`() {
        val response = read("usr_creator", pendingCountToken)
        assertEquals(3L, response.pendingEnrollmentCount)
        assertEquals(5, response.enrollmentCount)
    }

    @Test
    fun `an active teacher of the course with the token gets it, the token read without case`() {
        enrolled("usr_other", EnrollmentRole.TEACHER, EnrollmentStatus.ACTIVE)
        assertEquals(3L, read("usr_other", ExpandTokens.parse("PENDINGCOUNT")).pendingEnrollmentCount)
    }

    @Test
    fun `without the token the field is null and nothing is counted`() {
        assertNull(read("usr_creator", ExpandTokens.EMPTY).pendingEnrollmentCount)
        assertNull(read("usr_creator", ExpandTokens.parse("somethingElse")).pendingEnrollmentCount)
        verify(enrollmentRepo, never()).countByCourse_IdAndStatus("crs_1", EnrollmentStatus.PENDING)
    }

    @Test
    fun `anyone who is not a teacher of the course gets null and the count never runs`() {
        // An active learner, a teacher still waiting, a rejected teacher, and a stranger on a public course.
        enrolled("usr_learner", EnrollmentRole.LEARNER, EnrollmentStatus.ACTIVE)
        enrolled("usr_waiting", EnrollmentRole.TEACHER, EnrollmentStatus.PENDING)
        enrolled("usr_rejected", EnrollmentRole.TEACHER, EnrollmentStatus.REJECTED)
        for (user in listOf("usr_learner", "usr_waiting", "usr_rejected", "usr_stranger")) {
            assertNull(read(user, pendingCountToken).pendingEnrollmentCount, user)
        }
        verify(enrollmentRepo, never()).countByCourse_IdAndStatus("crs_1", EnrollmentStatus.PENDING)
    }
}
