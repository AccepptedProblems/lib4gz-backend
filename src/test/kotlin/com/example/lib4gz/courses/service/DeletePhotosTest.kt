package com.example.lib4gz.courses.service

import com.example.lib4gz.auth.model.entity.User
import com.example.lib4gz.auth.repo.UserRepo
import com.example.lib4gz.auth.service.passThroughTransactionTemplate
import com.example.lib4gz.board.repo.BoardNoteRepo
import com.example.lib4gz.common.exception.UnauthorizedException
import com.example.lib4gz.courses.model.entity.Course
import com.example.lib4gz.courses.model.entity.Lesson
import com.example.lib4gz.courses.model.entity.Module
import com.example.lib4gz.courses.model.mapper.EnrollmentMapper
import com.example.lib4gz.courses.model.mapper.LessonMapper
import com.example.lib4gz.courses.model.mapper.ModuleMapper
import com.example.lib4gz.courses.model.mapper.SummaryMapper
import com.example.lib4gz.courses.repo.CourseRepo
import com.example.lib4gz.courses.repo.EnrollmentRepo
import com.example.lib4gz.courses.repo.LessonRepo
import com.example.lib4gz.courses.repo.ModuleRepo
import com.example.lib4gz.courses.repo.SummaryRepo
import com.example.lib4gz.exercise.job.AttachmentSweepJob
import com.example.lib4gz.exercise.repo.ExerciseRepo
import com.example.lib4gz.exercise.repo.QuestionRepo
import com.example.lib4gz.exercise.repo.SubmissionAttachmentRepo
import com.example.lib4gz.exercise.repo.SubmissionRepo
import com.example.lib4gz.exercise.service.ExerciseService
import com.example.lib4gz.fisher.repo.FisherQuestionRepo
import com.example.lib4gz.fisher.repo.FisherQuizRepo
import com.example.lib4gz.fisher.service.FisherGameEnding
import com.example.lib4gz.race.repo.RaceQuestionRepo
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.mockito.ArgumentMatchers.anyString
import org.mockito.Mockito.inOrder
import org.mockito.Mockito.mock
import org.mockito.Mockito.never
import org.mockito.Mockito.verify
import org.mockito.Mockito.verifyNoInteractions
import org.mockito.Mockito.`when`
import java.util.Optional

/**
 * The lesson, module and course deletes take their exercises' rows, hide the questions, then the exercises,
 * and mark their photos after that, delete the notes once the lessons are hidden, in the same transaction, and
 * run one sweep pass after it. The SQL of the
 * marks runs in `AttachmentDeleteDatabaseTest`, the locks in `DeleteLockDatabaseTest`.
 */
class DeletePhotosTest {

    private val courseRepo = mock(CourseRepo::class.java)
    private val moduleRepo = mock(ModuleRepo::class.java)
    private val lessonRepo = mock(LessonRepo::class.java)
    private val exerciseRepo = mock(ExerciseRepo::class.java)
    private val questionRepo = mock(QuestionRepo::class.java)
    private val attachmentRepo = mock(SubmissionAttachmentRepo::class.java)
    private val boardNoteRepo = mock(BoardNoteRepo::class.java)
    private val sweep = mock(AttachmentSweepJob::class.java)
    private val enrollmentService = mock(EnrollmentService::class.java)
    private val transactionTemplate = passThroughTransactionTemplate()

    private val teacher = User(id = "usr_t", email = "t@x.com", username = "teacher", name = "Teacher")
    private val course = Course(id = "crs_1", title = "C", createdBy = teacher)
    private val module = Module(id = "mod_1", course = course, title = "M", orderIndex = 0)
    private val lesson = Lesson(id = "les_1", module = module, title = "L", orderIndex = 0)

    private val lessons = LessonServiceImpl(
        lessonRepo, moduleRepo, mock(SummaryRepo::class.java), exerciseRepo, questionRepo,
        mock(SubmissionRepo::class.java), mock(ExerciseService::class.java), enrollmentService,
        mock(LessonMapper::class.java), mock(ModuleMapper::class.java), mock(SummaryMapper::class.java),
        transactionTemplate, attachmentRepo, sweep, boardNoteRepo
    )

    private val modules = ModuleServiceImpl(
        moduleRepo, courseRepo, lessonRepo, exerciseRepo, questionRepo,
        mock(RaceQuestionRepo::class.java), mock(SubmissionRepo::class.java), enrollmentService,
        mock(ModuleMapper::class.java), transactionTemplate, attachmentRepo, sweep, boardNoteRepo
    )

    private val courses = CourseServiceImpl(
        courseRepo = courseRepo,
        userRepo = mock(UserRepo::class.java),
        enrollmentRepo = mock(EnrollmentRepo::class.java),
        moduleRepo = moduleRepo,
        lessonRepo = lessonRepo,
        exerciseRepo = exerciseRepo,
        questionRepo = questionRepo,
        raceQuestionRepo = mock(RaceQuestionRepo::class.java),
        fisherQuizRepo = mock(FisherQuizRepo::class.java),
        fisherQuestionRepo = mock(FisherQuestionRepo::class.java),
        fisherGameEnding = mock(FisherGameEnding::class.java),
        enrollmentMapper = EnrollmentMapper(),
        progressService = mock(ProgressService::class.java),
        transactionTemplate = transactionTemplate,
        attachmentRepo = attachmentRepo,
        attachmentSweepJob = sweep,
        boardNoteRepo = boardNoteRepo
    )

    @BeforeEach
    fun stubs() {
        `when`(lessonRepo.findById("les_1")).thenReturn(Optional.of(lesson))
        `when`(moduleRepo.findById("mod_1")).thenReturn(Optional.of(module))
        `when`(courseRepo.findById("crs_1")).thenReturn(Optional.of(course))
        `when`(enrollmentService.isTeacherInCourse("crs_1", "usr_t")).thenReturn(true)
        `when`(exerciseRepo.lockForDeleteByLessonId("les_1")).thenReturn(listOf("exc_1", "exc_2"))
        `when`(exerciseRepo.lockForDeleteByModuleId("mod_1")).thenReturn(listOf("exc_1", "exc_2"))
        `when`(exerciseRepo.lockForDeleteByCourseId("crs_1")).thenReturn(listOf("exc_1", "exc_2"))
    }

    @Test
    fun `a lesson delete takes its exercises, hides their questions and them, marks its photos, then runs one pass`() {
        lessons.deleteLesson("les_1", "usr_t").block()

        val order = inOrder(exerciseRepo, questionRepo, attachmentRepo, lessonRepo, boardNoteRepo, sweep)
        order.verify(exerciseRepo).lockForDeleteByLessonId("les_1")
        order.verify(questionRepo).hideByLockedExercises(listOf("exc_1", "exc_2"))
        order.verify(exerciseRepo).hideLocked(listOf("exc_1", "exc_2"))
        order.verify(attachmentRepo).markDeletingByLessonId("les_1")
        order.verify(lessonRepo).delete(lesson)
        order.verify(boardNoteRepo).deleteUnder("les_1")
        order.verify(sweep).passAfterDelete()
    }

    @Test
    fun `a module delete takes its exercises, hides their questions and them, marks its photos, then runs one pass`() {
        modules.deleteModule("mod_1", "usr_t").block()

        val order = inOrder(exerciseRepo, questionRepo, attachmentRepo, lessonRepo, boardNoteRepo, moduleRepo, sweep)
        order.verify(exerciseRepo).lockForDeleteByModuleId("mod_1")
        order.verify(questionRepo).hideByLockedExercises(listOf("exc_1", "exc_2"))
        order.verify(exerciseRepo).hideLocked(listOf("exc_1", "exc_2"))
        order.verify(attachmentRepo).markDeletingByModuleId("mod_1")
        order.verify(lessonRepo).hideByModuleId("mod_1")
        order.verify(boardNoteRepo).deleteUnder("mod_1")
        order.verify(moduleRepo).delete(module)
        order.verify(sweep).passAfterDelete()
    }

    @Test
    fun `a course delete takes its exercises, hides their questions and them, marks its photos, then runs one pass`() {
        courses.deleteCourse("crs_1", "usr_t").block()

        val order = inOrder(exerciseRepo, questionRepo, attachmentRepo, lessonRepo, boardNoteRepo, courseRepo, sweep)
        order.verify(exerciseRepo).lockForDeleteByCourseId("crs_1")
        order.verify(questionRepo).hideByLockedExercises(listOf("exc_1", "exc_2"))
        order.verify(exerciseRepo).hideLocked(listOf("exc_1", "exc_2"))
        order.verify(attachmentRepo).markDeletingByCourseId("crs_1")
        order.verify(lessonRepo).hideByCourseId("crs_1")
        order.verify(boardNoteRepo).deleteUnder("crs_1")
        order.verify(courseRepo).delete(course)
        order.verify(sweep).passAfterDelete()
    }

    @Test
    fun `a refused delete marks nothing and runs no pass`() {
        assertThrows(UnauthorizedException::class.java) { lessons.deleteLesson("les_1", "usr_other").block() }
        assertThrows(UnauthorizedException::class.java) { modules.deleteModule("mod_1", "usr_other").block() }
        assertThrows(UnauthorizedException::class.java) { courses.deleteCourse("crs_1", "usr_other").block() }

        verifyNoInteractions(exerciseRepo, questionRepo, boardNoteRepo)
        verify(attachmentRepo, never()).markDeletingByLessonId(anyString())
        verify(attachmentRepo, never()).markDeletingByModuleId(anyString())
        verify(attachmentRepo, never()).markDeletingByCourseId(anyString())
        verify(sweep, never()).passAfterDelete()
    }
}
