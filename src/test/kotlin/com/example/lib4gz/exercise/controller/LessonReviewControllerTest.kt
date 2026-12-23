package com.example.lib4gz.exercise.controller

import com.example.lib4gz.common.config.common.PZRequestHeader
import com.example.lib4gz.common.config.error.GlobalExceptionHandler
import com.example.lib4gz.common.exception.BadRequestException
import com.example.lib4gz.common.exception.ResourceNotFoundException
import com.example.lib4gz.common.exception.UnauthorizedException
import com.example.lib4gz.courses.model.payload.UserSummary
import com.example.lib4gz.exercise.model.payload.LessonReviewResponse
import com.example.lib4gz.exercise.service.LessonReviewService
import org.junit.jupiter.api.Test
import org.mockito.Mockito.mock
import org.mockito.Mockito.verify
import org.mockito.Mockito.verifyNoMoreInteractions
import org.mockito.Mockito.`when`
import org.springframework.dao.DataIntegrityViolationException
import org.springframework.http.MediaType
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.ResultActions
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.asyncDispatch
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.content
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.request
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.status
import org.springframework.test.web.servlet.setup.MockMvcBuilders
import reactor.core.publisher.Mono
import java.sql.SQLException

/** The two review routes and their answers, with a mocked service and the real error handler. */
class LessonReviewControllerTest {

    private val service = mock(LessonReviewService::class.java)
    private val mvc: MockMvc = MockMvcBuilders.standaloneSetup(LessonReviewController(service))
        .setControllerAdvice(GlobalExceptionHandler())
        .build()

    private val review = LessonReviewResponse(
        lessonId = "les_1",
        userId = "usr_s",
        content = "Good work",
        writtenBy = UserSummary(id = "usr_t", name = "T", email = "t@x.com", avatarUrl = null),
        updatedAt = 5
    )

    private fun saveAnswers(result: Mono<LessonReviewResponse>) {
        `when`(service.saveReview("les_1", "usr_s", "usr_t", "Good work")).thenReturn(result)
    }

    private fun myReviewAnswers(result: Mono<LessonReviewResponse>) {
        `when`(service.getMyReview("les_1", "usr_s")).thenReturn(result)
    }

    private fun answer(call: MockHttpServletRequestBuilder): ResultActions {
        val started = mvc.perform(call)
            .andExpect(request().asyncStarted())
            .andReturn()
        return mvc.perform(asyncDispatch(started))
    }

    private fun save() = answer(
        put("/v1/lessons/les_1/reviews/usr_s")
            .header(PZRequestHeader.USER_ID, "usr_t")
            .contentType(MediaType.APPLICATION_JSON)
            .content("""{"content":"Good work"}""")
    )

    private fun myReview() = answer(get("/v1/lessons/les_1/reviews/me").header(PZRequestHeader.USER_ID, "usr_s"))

    private fun ResultActions.andExpectReview() {
        andExpect(status().isOk)
            .andExpect(jsonPath("$.lessonId").value("les_1"))
            .andExpect(jsonPath("$.userId").value("usr_s"))
            .andExpect(jsonPath("$.content").value("Good work"))
            .andExpect(jsonPath("$.writtenBy.id").value("usr_t"))
            .andExpect(jsonPath("$.updatedAt").value(5))
    }

    private fun ResultActions.andExpectNoContent() {
        andExpect(status().isNoContent).andExpect(content().string(""))
    }

    @Test
    fun `a save answers 200 with the review, the path naming the student and the header the teacher`() {
        saveAnswers(Mono.just(review))
        save().andExpectReview()
    }

    @Test
    fun `a save that removed the review answers 204 with no body`() {
        saveAnswers(Mono.empty())
        save().andExpectNoContent()
    }

    @Test
    fun `my review answers 200`() {
        myReviewAnswers(Mono.just(review))
        myReview().andExpectReview()
    }

    @Test
    fun `my review ignores a userId parameter and asks for the caller`() {
        myReviewAnswers(Mono.just(review))
        answer(get("/v1/lessons/les_1/reviews/me?userId=usr_other").header(PZRequestHeader.USER_ID, "usr_s"))
            .andExpectReview()
        verify(service).getMyReview("les_1", "usr_s")
        verifyNoMoreInteractions(service)
    }

    @Test
    fun `no review of mine answers 204 with no body`() {
        myReviewAnswers(Mono.empty())
        myReview().andExpectNoContent()
    }

    private fun assertError(error: Throwable, code: Int, reason: String?) {
        saveAnswers(Mono.error(error))
        save()
            .andExpect(status().`is`(code))
            .andExpect(jsonPath("$.errors[0].reason").value(reason!!))
    }

    @Test
    fun `an unauthorized save answers 403 with its sentence`() =
        assertError(UnauthorizedException("No."), 403, "No.")

    @Test
    fun `a missing lesson answers 404 with its sentence`() =
        assertError(ResourceNotFoundException("Gone."), 404, "Gone.")

    @Test
    fun `a bad save answers 400 with its sentence`() =
        assertError(BadRequestException("Too long."), 400, "Too long.")

    @Test
    fun `a save that collided with another answers 409`() = assertError(
        DataIntegrityViolationException("duplicate", SQLException("duplicate key", "23505")),
        409,
        GlobalExceptionHandler.CONFLICT
    )
}
