package com.example.lib4gz.exercise.service

import com.example.lib4gz.auth.model.entity.User
import com.example.lib4gz.auth.service.passThroughTransactionTemplate
import com.example.lib4gz.common.exception.UnauthorizedException
import com.example.lib4gz.common.storage.ObjectStorage
import com.example.lib4gz.common.storage.StorageProperties
import com.example.lib4gz.courses.model.entity.Course
import com.example.lib4gz.courses.model.entity.Lesson
import com.example.lib4gz.courses.model.entity.Module
import com.example.lib4gz.courses.repo.LessonRepo
import com.example.lib4gz.courses.service.EnrollmentService
import com.example.lib4gz.exercise.job.AttachmentSweepJob
import com.example.lib4gz.exercise.model.entity.Exercise
import com.example.lib4gz.exercise.model.entity.ExerciseType
import com.example.lib4gz.exercise.model.mapper.AttachmentMapper
import com.example.lib4gz.exercise.model.mapper.ExerciseMapper
import com.example.lib4gz.exercise.model.mapper.QuestionMapper
import com.example.lib4gz.exercise.model.mapper.SubmissionMapper
import com.example.lib4gz.exercise.repo.DeletingRow
import com.example.lib4gz.exercise.repo.ExerciseRepo
import com.example.lib4gz.exercise.repo.QuestionRepo
import com.example.lib4gz.exercise.repo.StudentAnswerRepo
import com.example.lib4gz.exercise.repo.SubmissionAttachmentRepo
import com.example.lib4gz.exercise.repo.SubmissionRepo
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.mockito.ArgumentMatchers.any
import org.mockito.ArgumentMatchers.anyCollection
import org.mockito.ArgumentMatchers.anyInt
import org.mockito.ArgumentMatchers.anyLong
import org.mockito.Mockito.inOrder
import org.mockito.Mockito.mock
import org.mockito.Mockito.never
import org.mockito.Mockito.verify
import org.mockito.Mockito.verifyNoInteractions
import org.mockito.Mockito.`when`
import org.springframework.data.domain.Limit
import java.time.Duration
import java.util.Optional

/** An exercise delete marks its photos after the hide and deletes them in the same call, through the real sweep. */
class ExerciseDeletePhotosTest {

    private val exerciseRepo = mock(ExerciseRepo::class.java)
    private val questionRepo = mock(QuestionRepo::class.java)
    private val attachmentRepo = mock(SubmissionAttachmentRepo::class.java)
    private val enrollmentService = mock(EnrollmentService::class.java)

    /** Records each delete call; [failWith] makes the next ones throw. */
    private class RecordingStorage : ObjectStorage {
        override val enabled = true
        val deleted = mutableListOf<List<String>>()
        var failWith: Exception? = null
        override fun put(key: String, bytes: ByteArray, contentType: String) = error("not called")
        override fun presignView(key: String, ttl: Duration) = "https://view.test/$key"
        override fun delete(keys: List<String>) {
            deleted += keys
            failWith?.let { throw it }
        }
    }

    private val storage = RecordingStorage()
    private val transactionTemplate = passThroughTransactionTemplate()
    private val sweep = AttachmentSweepJob(attachmentRepo, storage, transactionTemplate)

    private val service = ExerciseServiceImpl(
        exerciseRepo, mock(LessonRepo::class.java), questionRepo, mock(SubmissionRepo::class.java),
        mock(StudentAnswerRepo::class.java), enrollmentService, ExerciseMapper(), QuestionMapper(), SubmissionMapper(),
        transactionTemplate, AttachmentReader(attachmentRepo, AttachmentMapper(storage), storage),
        attachmentRepo, sweep
    )

    private val teacher = User(id = "usr_t", email = "t@x.com", username = "teacher", name = "Teacher")
    private val course = Course(id = "crs_1", title = "C", createdBy = teacher)
    private val module = Module(id = "mod_1", course = course, title = "M", orderIndex = 0)
    private val lesson = Lesson(id = "les_1", module = module, title = "L", orderIndex = 0)
    private val exercise = Exercise(id = "exc_1", lesson = lesson, title = "Draw", type = ExerciseType.OPEN_ANSWER, orderIndex = 0)
    private val key = "submissions/sub_1/att_1.jpg"

    @BeforeEach
    fun stubs() {
        `when`(exerciseRepo.findById("exc_1")).thenReturn(Optional.of(exercise))
        `when`(exerciseRepo.lockForDelete("exc_1")).thenReturn("exc_1")
        `when`(enrollmentService.isTeacherInCourse("crs_1", "usr_t")).thenReturn(true)
        `when`(attachmentRepo.markDeletingByExerciseId("exc_1")).thenReturn(1)
        `when`(attachmentRepo.findDeleting(any(Limit::class.java) ?: Limit.of(1))).thenReturn(listOf(DeletingRow("att_1", key)))
        `when`(attachmentRepo.deleteDeletingIn(anyCollection())).thenReturn(1)
    }

    @Test
    fun `a delete hides the exercise, then marks its photos, then deletes them from storage in the same call`() {
        service.deleteExercise("exc_1", "usr_t").block()

        assertEquals(listOf(listOf(key)), storage.deleted)
        val order = inOrder(questionRepo, exerciseRepo, attachmentRepo)
        order.verify(exerciseRepo).lockForDelete("exc_1")
        order.verify(questionRepo).hideByExerciseId("exc_1")
        order.verify(exerciseRepo).delete(exercise)
        order.verify(exerciseRepo).flush()
        order.verify(attachmentRepo).markDeletingByExerciseId("exc_1")
        order.verify(attachmentRepo).markStalePendingDeleting(anyLong(), anyLong(), anyInt())
        order.verify(attachmentRepo).deleteDeletingIn(listOf("att_1"))
    }

    @Test
    fun `the delete still succeeds when storage throws, and the rows stay`() {
        for (failure in listOf(StorageProperties.unavailable(), IllegalStateException("not the SDK's"))) {
            storage.failWith = failure

            service.deleteExercise("exc_1", "usr_t").block()  // a throw here fails the test
        }

        assertEquals(2, storage.deleted.size)
        verify(attachmentRepo, never()).deleteDeletingIn(anyCollection())
    }

    @Test
    fun `a delete whose exercise another delete hid meanwhile succeeds and writes nothing`() {
        `when`(exerciseRepo.lockForDelete("exc_1")).thenReturn(null)

        service.deleteExercise("exc_1", "usr_t").block()  // a throw here fails the test

        verifyNoInteractions(questionRepo)
        verify(exerciseRepo, never()).delete(exercise)
        verify(attachmentRepo, never()).markDeletingByExerciseId("exc_1")
    }

    @Test
    fun `a refused delete marks nothing and calls no storage`() {
        assertThrows(UnauthorizedException::class.java) { service.deleteExercise("exc_1", "usr_other").block() }

        verify(exerciseRepo, never()).lockForDelete("exc_1")
        verify(attachmentRepo, never()).markDeletingByExerciseId("exc_1")
        assertEquals(emptyList<List<String>>(), storage.deleted)
    }
}
