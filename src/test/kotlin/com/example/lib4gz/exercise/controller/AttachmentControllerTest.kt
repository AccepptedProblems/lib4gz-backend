package com.example.lib4gz.exercise.controller

import com.example.lib4gz.auth.model.entity.User
import com.example.lib4gz.auth.repo.UserRepo
import com.example.lib4gz.auth.service.passThroughTransactionTemplate
import com.example.lib4gz.common.config.common.PZRequestHeader
import com.example.lib4gz.common.config.error.GlobalExceptionHandler
import com.example.lib4gz.common.storage.ObjectStorage
import com.example.lib4gz.courses.model.entity.Course
import com.example.lib4gz.courses.model.entity.Lesson
import com.example.lib4gz.courses.model.entity.Module
import com.example.lib4gz.courses.service.EnrollmentService
import com.example.lib4gz.exercise.model.entity.Exercise
import com.example.lib4gz.exercise.model.entity.ExerciseType
import com.example.lib4gz.exercise.model.mapper.AttachmentMapper
import com.example.lib4gz.exercise.repo.ExerciseRepo
import com.example.lib4gz.exercise.repo.QuestionRepo
import com.example.lib4gz.exercise.repo.StudentAnswerRepo
import com.example.lib4gz.exercise.repo.SubmissionAttachmentRepo
import com.example.lib4gz.exercise.repo.SubmissionRepo
import com.example.lib4gz.exercise.service.AttachmentServiceImpl
import com.example.lib4gz.exercise.service.ExerciseService
import jakarta.persistence.EntityManager
import jakarta.servlet.http.HttpServletRequest
import jakarta.servlet.http.HttpServletResponse
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import org.mockito.Mockito.mock
import org.mockito.Mockito.verifyNoInteractions
import org.mockito.Mockito.`when`
import org.springframework.http.MediaType
import org.springframework.mock.web.MockMultipartFile
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.asyncDispatch
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.multipart
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.request
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.status
import org.springframework.test.web.servlet.setup.MockMvcBuilders
import org.springframework.web.multipart.MaxUploadSizeExceededException
import org.springframework.web.servlet.HandlerInterceptor
import java.time.Duration
import java.util.Optional

/**
 * The upload route through the controller, the real service with the real photo check, and the error
 * handler. Repositories are mocked and storage is a recorder: no context, no database, no bucket.
 * A mock request is never size-checked, so "too large" is raised where the form would be read, before
 * the controller; the real limit is proved against a running server.
 */
class AttachmentControllerTest {

    private class RecordingStorage : ObjectStorage {
        override val enabled = true
        val calls = mutableListOf<String>()
        override fun put(key: String, bytes: ByteArray, contentType: String) { calls += "put $key" }
        override fun presignView(key: String, ttl: Duration): String { calls += "sign $key"; return "https://view.test/$key" }
        override fun delete(keys: List<String>) { calls += "delete $keys" }
    }

    private val storage = RecordingStorage()
    private val exerciseRepo = mock(ExerciseRepo::class.java)
    private val submissionRepo = mock(SubmissionRepo::class.java)
    private val attachmentRepo = mock(SubmissionAttachmentRepo::class.java)
    private val exerciseService = mock(ExerciseService::class.java)
    private val enrollmentService = mock(EnrollmentService::class.java)
    private val entityManager = mock(EntityManager::class.java)

    private val service = AttachmentServiceImpl(
        exerciseRepo, submissionRepo, attachmentRepo, mock(StudentAnswerRepo::class.java), mock(QuestionRepo::class.java),
        mock(UserRepo::class.java), exerciseService, enrollmentService,
        storage, AttachmentMapper(storage), passThroughTransactionTemplate(), entityManager
    )

    private val tooLarge = object : HandlerInterceptor {
        override fun preHandle(request: HttpServletRequest, response: HttpServletResponse, handler: Any): Boolean {
            if (request.getHeader("X-Test-Too-Large") != null) throw MaxUploadSizeExceededException(3L * 1024 * 1024)
            return true
        }
    }

    private val mvc: MockMvc = MockMvcBuilders.standaloneSetup(AttachmentController(service))
        .setControllerAdvice(GlobalExceptionHandler())
        .addInterceptors(tooLarge)
        .build()

    init {
        val owner = User(id = "usr_t", email = "t@x.com", username = "t", name = "T")
        val course = Course(id = "crs_1", title = "C", createdBy = owner)
        val lesson = Lesson(id = "les_1", module = Module(id = "mod_1", course = course, title = "M", orderIndex = 0), title = "L", orderIndex = 0)
        val exercise = Exercise(
            id = "exc_1", lesson = lesson, title = "Draw", type = ExerciseType.OPEN_ANSWER,
            settings = mapOf("allowPhotos" to true), orderIndex = 0
        )
        `when`(exerciseRepo.findById("exc_1")).thenReturn(Optional.of(exercise))
        `when`(exerciseService.getCourseIdByExercise("exc_1")).thenReturn("crs_1")
        `when`(enrollmentService.isEnrolledInCourse("crs_1", "usr_s")).thenReturn(true)
    }

    @AfterEach
    fun closeScheduler() = service.destroy()

    private val path = "/v1/exercises/exc_1/attachments"

    @Test
    fun `a part named a dot exe dot jpg answers 400 before any storage call`() {
        // Real JPEG bytes would not matter: the name rule is the check's first step.
        val part = MockMultipartFile("file", "a.exe.jpg", "image/jpeg", byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0))
        val started = mvc.perform(multipart(path).file(part).header(PZRequestHeader.USER_ID, "usr_s"))
            .andExpect(request().asyncStarted())
            .andReturn()
        mvc.perform(asyncDispatch(started))
            .andExpect(status().isBadRequest)
            .andExpect(jsonPath("$.errors[0].reason").value("Only photo files can be uploaded."))
        assertEquals(emptyList<String>(), storage.calls)
        verifyNoInteractions(entityManager)
    }

    @Test
    fun `a file over the limit answers 400 with the too large sentence`() {
        val part = MockMultipartFile("file", "a.jpg", "image/jpeg", ByteArray(10))
        mvc.perform(multipart(path).file(part).header(PZRequestHeader.USER_ID, "usr_s").header("X-Test-Too-Large", "1"))
            .andExpect(status().isBadRequest)
            .andExpect(jsonPath("$.errors[0].reason").value("That photo is too large."))
        verifyNoInteractions(exerciseRepo)
    }

    @Test
    fun `a form with no file part answers 400 with the name sentence`() {
        val part = MockMultipartFile("photo", "a.jpg", "image/jpeg", ByteArray(10))
        mvc.perform(multipart(path).file(part).header(PZRequestHeader.USER_ID, "usr_s"))
            .andExpect(status().isBadRequest)
            .andExpect(jsonPath("$.errors[0].reason").value("Only photo files can be uploaded."))
        verifyNoInteractions(exerciseRepo)
    }

    @Test
    fun `a request that is not a form answers 400 with the name sentence`() {
        mvc.perform(post(path).header(PZRequestHeader.USER_ID, "usr_s").contentType(MediaType.APPLICATION_JSON).content("{}"))
            .andExpect(status().isBadRequest)
            .andExpect(jsonPath("$.errors[0].reason").value("Only photo files can be uploaded."))
        mvc.perform(post(path).header(PZRequestHeader.USER_ID, "usr_s"))
            .andExpect(status().isBadRequest)
            .andExpect(jsonPath("$.errors[0].reason").value("Only photo files can be uploaded."))
        verifyNoInteractions(exerciseRepo)
    }
}
