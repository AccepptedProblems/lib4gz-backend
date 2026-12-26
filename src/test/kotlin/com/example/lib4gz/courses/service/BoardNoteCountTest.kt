package com.example.lib4gz.courses.service

import com.example.lib4gz.auth.model.entity.User
import com.example.lib4gz.auth.service.passThroughTransactionTemplate
import com.example.lib4gz.board.repo.BoardNoteRepo
import com.example.lib4gz.common.utils.ExpandTokens
import com.example.lib4gz.courses.model.entity.Course
import com.example.lib4gz.courses.model.entity.Lesson
import com.example.lib4gz.courses.model.entity.Module
import com.example.lib4gz.courses.model.mapper.LessonMapper
import com.example.lib4gz.courses.model.mapper.ModuleMapper
import com.example.lib4gz.courses.model.mapper.SummaryMapper
import com.example.lib4gz.courses.repo.CourseRepo
import com.example.lib4gz.courses.repo.LessonRepo
import com.example.lib4gz.courses.repo.ModuleRepo
import com.example.lib4gz.courses.repo.SummaryRepo
import com.example.lib4gz.exercise.job.AttachmentSweepJob
import com.example.lib4gz.exercise.repo.ExerciseRepo
import com.example.lib4gz.exercise.repo.QuestionRepo
import com.example.lib4gz.exercise.repo.SubmissionAttachmentRepo
import com.example.lib4gz.exercise.repo.SubmissionRepo
import com.example.lib4gz.exercise.service.ExerciseService
import com.example.lib4gz.race.repo.RaceQuestionRepo
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.mockito.Mockito.mock
import org.mockito.Mockito.verifyNoInteractions
import org.mockito.Mockito.`when`
import java.util.Optional

/** `?expand=submissionCount,boardNoteCount` on the lesson and the module read: each token on its own, teachers only. */
class BoardNoteCountTest {

    private val lessonRepo = mock(LessonRepo::class.java)
    private val moduleRepo = mock(ModuleRepo::class.java)
    private val submissionRepo = mock(SubmissionRepo::class.java)
    private val boardNoteRepo = mock(BoardNoteRepo::class.java)
    private val enrollmentService = mock(EnrollmentService::class.java)

    private val lessons = LessonServiceImpl(
        lessonRepo, moduleRepo, mock(SummaryRepo::class.java), mock(ExerciseRepo::class.java), mock(QuestionRepo::class.java),
        submissionRepo, mock(ExerciseService::class.java), enrollmentService, LessonMapper(), ModuleMapper(), SummaryMapper(),
        passThroughTransactionTemplate(), mock(SubmissionAttachmentRepo::class.java), mock(AttachmentSweepJob::class.java), boardNoteRepo
    )
    private val modules = ModuleServiceImpl(
        moduleRepo, mock(CourseRepo::class.java), lessonRepo, mock(ExerciseRepo::class.java), mock(QuestionRepo::class.java),
        mock(RaceQuestionRepo::class.java), submissionRepo, enrollmentService, ModuleMapper(), passThroughTransactionTemplate(),
        mock(SubmissionAttachmentRepo::class.java), mock(AttachmentSweepJob::class.java), boardNoteRepo
    )

    @BeforeEach
    fun stubs() {
        val creator = User(id = "usr_t", email = "t@x.com", username = "t", name = "T")
        val module = Module(id = "mod_1", course = Course(id = "crs_1", title = "C", createdBy = creator), title = "M", orderIndex = 0)
        `when`(moduleRepo.findById("mod_1")).thenReturn(Optional.of(module))
        `when`(lessonRepo.findById("les_1")).thenReturn(Optional.of(Lesson(id = "les_1", module = module, title = "L", orderIndex = 0)))
        for (user in listOf("usr_t", "usr_s")) `when`(enrollmentService.isEnrolledInCourse("crs_1", user)).thenReturn(true)
        `when`(enrollmentService.isTeacherInCourse("crs_1", "usr_t")).thenReturn(true)
        `when`(submissionRepo.countByLessonId("les_1")).thenReturn(3)
        `when`(submissionRepo.countByModuleId("mod_1")).thenReturn(5)
        `when`(boardNoteRepo.countByLessonId("les_1")).thenReturn(2)
        `when`(boardNoteRepo.countByModuleId("mod_1")).thenReturn(4)
    }

    /** Submissions and notes, of the lesson then of the module. */
    private fun counts(user: String, expand: String?): List<Int?> {
        val tokens = ExpandTokens.parse(expand)
        val lesson = lessons.getLessonById("les_1", user, tokens).block()!!
        val module = modules.getModuleById("mod_1", user, tokens).block()!!
        return listOf(lesson.submissionCount, lesson.boardNoteCount, module.submissionCount, module.boardNoteCount)
    }

    @Test
    fun `a teacher gets the count each token asks for`() {
        assertEquals(listOf(3, 2, 5, 4), counts("usr_t", "submissionCount,boardNoteCount"))
        assertEquals(listOf(null, 2, null, 4), counts("usr_t", "boardNoteCount"))
        assertEquals(listOf(3, null, 5, null), counts("usr_t", "submissionCount,somethingNew"))
    }

    @Test
    fun `without the token nothing is counted, nor for a learner`() {
        assertEquals(listOf(null, null, null, null), counts("usr_t", null))
        assertEquals(listOf(null, null, null, null), counts("usr_s", "submissionCount,boardNoteCount"))
        verifyNoInteractions(boardNoteRepo)
    }
}
