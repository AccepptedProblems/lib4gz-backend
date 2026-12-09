package com.example.lib4gz.fisher.controller

import com.example.lib4gz.common.config.common.PZRequestHeader
import com.example.lib4gz.common.paging.CursorPage
import com.example.lib4gz.fisher.model.payload.FisherFinishedGameResponse
import com.example.lib4gz.fisher.model.payload.FisherQuizSummary
import com.example.lib4gz.fisher.service.FisherGameService
import com.example.lib4gz.fisher.service.FisherQuizService
import org.junit.jupiter.api.Test
import org.mockito.ArgumentMatchers.any
import org.mockito.ArgumentMatchers.anyString
import org.mockito.Mockito.mock
import org.mockito.Mockito.verify
import org.mockito.Mockito.`when`
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.asyncDispatch
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.status
import org.springframework.test.web.servlet.setup.MockMvcBuilders
import reactor.core.publisher.Mono

/** Two paths, one handler each: a request with any `limit`, or none, gets a page. */
class FisherControllerRoutingTest {

    private val games = mock(FisherGameService::class.java)
    private val quizzes = mock(FisherQuizService::class.java)
    private val mvc = MockMvcBuilders.standaloneSetup(FisherGameController(games), FisherQuizController(quizzes)).build()

    private fun stub() {
        org.mockito.Mockito.reset(games, quizzes)
        `when`(games.pageFinished(anyString(), anyString(), any(), any()))
            .thenReturn(Mono.just(CursorPage(emptyList<FisherFinishedGameResponse>(), null)))
        `when`(quizzes.pageQuizzes(anyString(), anyString(), any(), any()))
            .thenReturn(Mono.just(CursorPage(emptyList<FisherQuizSummary>(), null)))
    }

    private fun call(path: String, query: String) = mvc.perform(asyncDispatch(
        mvc.perform(get("/v1/courses/crs_1/games/tangerine-fisher/$path$query").header(PZRequestHeader.USER_ID, "usr_t")).andReturn()
    ))

    private val limits = listOf("" to null, "?limit=" to "", "?limit=abc" to "abc", "?limit=20" to "20")

    @Test
    fun `finished games with any limit, or none, reach the page handler with the raw text`() {
        for ((query, raw) in limits) {
            stub()
            call("rooms/finished", query)
                .andExpect(status().isOk)
                .andExpect(jsonPath("$.items").isArray)
                .andExpect(jsonPath("$.nextCursor").isEmpty)
            verify(games).pageFinished("crs_1", "usr_t", raw, null)
        }
        stub()
        call("rooms/finished", "?limit=6&cursor=c1").andExpect(status().isOk)
        verify(games).pageFinished("crs_1", "usr_t", "6", "c1")
    }

    @Test
    fun `quizzes with any limit, or none, reach the page handler with the raw text`() {
        for ((query, raw) in limits) {
            stub()
            call("quizzes", query)
                .andExpect(status().isOk)
                .andExpect(jsonPath("$.items").isArray)
                .andExpect(jsonPath("$.nextCursor").isEmpty)
            verify(quizzes).pageQuizzes("crs_1", "usr_t", raw, null)
        }
        stub()
        call("quizzes", "?limit=6&cursor=c1").andExpect(status().isOk)
        verify(quizzes).pageQuizzes("crs_1", "usr_t", "6", "c1")
    }
}
