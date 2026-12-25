package com.example.lib4gz.exercise.controller

import com.example.lib4gz.common.notification.NotifierService
import com.example.lib4gz.auth.repo.UserRepo
import com.example.lib4gz.auth.service.passThroughTransactionTemplate
import com.example.lib4gz.common.config.common.PZRequestHeader
import com.example.lib4gz.common.config.error.GlobalExceptionHandler
import com.example.lib4gz.courses.service.EnrollmentService
import com.example.lib4gz.exercise.model.entity.AnswerMark
import com.example.lib4gz.exercise.model.entity.MarkSource
import com.example.lib4gz.exercise.model.mapper.SubmissionMapper
import com.example.lib4gz.exercise.model.payload.MarkRequest
import com.example.lib4gz.exercise.model.payload.StudentAnswerResponse
import com.example.lib4gz.exercise.repo.ExerciseRepo
import com.example.lib4gz.exercise.repo.QuestionRepo
import com.example.lib4gz.exercise.repo.StudentAnswerRepo
import com.example.lib4gz.exercise.repo.SubmissionAttachmentRepo
import com.example.lib4gz.exercise.repo.SubmissionRepo
import com.example.lib4gz.exercise.service.AttachmentReader
import com.example.lib4gz.exercise.service.ExerciseService
import com.example.lib4gz.exercise.service.SubmissionService
import com.example.lib4gz.exercise.service.SubmissionServiceImpl
import jakarta.persistence.EntityManager
import org.junit.jupiter.api.Test
import org.mockito.Mockito.mock
import org.mockito.Mockito.verify
import org.mockito.Mockito.verifyNoInteractions
import org.mockito.Mockito.`when`
import org.springframework.http.HttpStatus
import org.springframework.http.MediaType
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.ResultActions
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.asyncDispatch
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.request
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.status
import org.springframework.test.web.servlet.setup.MockMvcBuilders
import org.springframework.web.server.ResponseStatusException
import reactor.core.publisher.Mono

/** The mark route through the controller and the error handler, over a mocked service but for a refused body. */
class SubmissionControllerTest {

    private val service = mock(SubmissionService::class.java)
    private val mvc: MockMvc = MockMvcBuilders.standaloneSetup(SubmissionController(service))
        .setControllerAdvice(GlobalExceptionHandler())
        .build()

    private fun putMark(body: String) = mvc.perform(
        put("/v1/answers/ans_1/mark").header(PZRequestHeader.USER_ID, "usr_t")
            .contentType(MediaType.APPLICATION_JSON).content(body)
    )

    private fun answered(body: String): ResultActions {
        val started = putMark(body).andExpect(request().asyncStarted()).andReturn()
        return mvc.perform(asyncDispatch(started))
    }

    private fun response(mark: AnswerMark?) = StudentAnswerResponse(
        "ans_1", "qst_1", "Q", "a", null, 1, 2, mark, mark?.let { MarkSource.TEACHER }, 5
    )

    @Test
    fun `a mark reaches the service and the answer comes back`() {
        `when`(service.markAnswer("ans_1", "usr_t", MarkRequest("RIGHT", 5))).thenReturn(Mono.just(response(AnswerMark.RIGHT)))

        answered("""{"mark":"RIGHT","answeredAt":5}""")
            .andExpect(status().isOk)
            .andExpect(jsonPath("$.id").value("ans_1"))
            .andExpect(jsonPath("$.mark").value("RIGHT"))
            .andExpect(jsonPath("$.markSource").value("TEACHER"))
            .andExpect(jsonPath("$.answeredAt").value(5))

        verify(service).markAnswer("ans_1", "usr_t", MarkRequest("RIGHT", 5))
    }

    @Test
    fun `a null mark is passed on as null`() {
        `when`(service.markAnswer("ans_1", "usr_t", MarkRequest(null, 5))).thenReturn(Mono.just(response(null)))

        answered("""{"mark":null,"answeredAt":5}""").andExpect(status().isOk)

        verify(service).markAnswer("ans_1", "usr_t", MarkRequest(null, 5))
    }

    @Test
    fun `an answeredAt of 0 is passed on, as work handed in before marks existed has it`() {
        `when`(service.markAnswer("ans_1", "usr_t", MarkRequest("RIGHT", 0))).thenReturn(Mono.just(response(AnswerMark.RIGHT)))

        answered("""{"mark":"RIGHT","answeredAt":0}""").andExpect(status().isOk)
    }

    /** The body is refused by the service, so this runs the real one, whose repositories must stay untouched. */
    private fun refused(body: String, sentence: String) {
        val repos = listOf(
            mock(SubmissionRepo::class.java), mock(StudentAnswerRepo::class.java), mock(ExerciseRepo::class.java),
            mock(QuestionRepo::class.java), mock(UserRepo::class.java), mock(SubmissionAttachmentRepo::class.java)
        )
        val real = SubmissionServiceImpl(
            repos[0] as SubmissionRepo, repos[1] as StudentAnswerRepo, repos[2] as ExerciseRepo, repos[3] as QuestionRepo,
            repos[4] as UserRepo, mock(ExerciseService::class.java), mock(EnrollmentService::class.java), SubmissionMapper(),
            passThroughTransactionTemplate(), mock(EntityManager::class.java), mock(AttachmentReader::class.java),
            repos[5] as SubmissionAttachmentRepo, mock(NotifierService::class.java)
        )
        val realMvc = MockMvcBuilders.standaloneSetup(SubmissionController(real)).setControllerAdvice(GlobalExceptionHandler()).build()
        val started = realMvc.perform(
            put("/v1/answers/ans_1/mark").header(PZRequestHeader.USER_ID, "usr_t")
                .contentType(MediaType.APPLICATION_JSON).content(body)
        ).andExpect(request().asyncStarted()).andReturn()

        realMvc.perform(asyncDispatch(started))
            .andExpect(status().isBadRequest)
            .andExpect(jsonPath("$.errors[0].reason").value(sentence))
        verifyNoInteractions(*repos.toTypedArray())
    }

    @Test
    fun `a body with no answeredAt, missing or null, is a 400`() {
        for (body in listOf("""{}""", """{"mark":"RIGHT"}""", """{"mark":"RIGHT","answeredAt":null}""", """{"mark":null}""")) {
            refused(body, SubmissionServiceImpl.NO_ANSWERED_AT)
        }
    }

    @Test
    fun `a mark that is not the text RIGHT or WRONG is a 400, a number included`() {
        for (mark in listOf("\"MAYBE\"", "\"right\"", "\"\"", "\"0\"", "0", "1", "true")) {
            refused("""{"mark":$mark,"answeredAt":0}""", SubmissionServiceImpl.NO_SUCH_MARK)
        }
    }

    @Test
    fun `an answer that changed answers 409 with the sentence`() {
        `when`(service.markAnswer("ans_1", "usr_t", MarkRequest("RIGHT", 5))).thenReturn(
            Mono.error(ResponseStatusException(HttpStatus.CONFLICT, SubmissionServiceImpl.ANSWER_CHANGED))
        )

        answered("""{"mark":"RIGHT","answeredAt":5}""")
            .andExpect(status().isConflict)
            .andExpect(jsonPath("$.errors[0].reason").value(SubmissionServiceImpl.ANSWER_CHANGED))
    }
}
