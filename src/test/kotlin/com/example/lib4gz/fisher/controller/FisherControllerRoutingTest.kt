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
import org.mockito.Mockito.never
import org.mockito.Mockito.verify
import org.mockito.Mockito.`when`
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.asyncDispatch
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.status
import org.springframework.test.web.servlet.setup.MockMvcBuilders
import reactor.core.publisher.Flux
import reactor.core.publisher.Mono

/** Two paths, each with two handlers: a request that names `limit` gets a page, any other the whole list. */
class FisherControllerRoutingTest {

    private val games = mock(FisherGameService::class.java)
    private val quizzes = mock(FisherQuizService::class.java)
    private val mvc = MockMvcBuilders.standaloneSetup(FisherGameController(games), FisherQuizController(quizzes)).build()

    private fun stub() {
        org.mockito.Mockito.reset(games, quizzes)
        `when`(games.listFinished(anyString(), anyString())).thenReturn(Flux.empty())
        `when`(games.pageFinished(anyString(), anyString(), any(), any()))
            .thenReturn(Mono.just(CursorPage(emptyList<FisherFinishedGameResponse>(), null)))
        `when`(quizzes.listQuizzes(anyString(), anyString())).thenReturn(Flux.empty())
        `when`(quizzes.pageQuizzes(anyString(), anyString(), any(), any()))
            .thenReturn(Mono.just(CursorPage(emptyList<FisherQuizSummary>(), null)))
    }

    private fun call(path: String, query: String) = mvc.perform(asyncDispatch(
        mvc.perform(get("/v1/courses/crs_1/games/tangerine-fisher/$path$query").header(PZRequestHeader.USER_ID, "usr_t")).andReturn()
    ))

    @Test
    fun `finished games without limit reach the old handler and the bare array`() {
        for (query in listOf("", "?cursor=abc")) {
            stub()
            call("rooms/finished", query).andExpect(status().isOk).andExpect(jsonPath("$").isArray)
            verify(games).listFinished("crs_1", "usr_t")
            verify(games, never()).pageFinished(anyString(), anyString(), any(), any())
        }
    }

    @Test
    fun `finished games with any limit, even empty or not a number, reach the page handler with the raw text`() {
        for ((query, raw) in listOf("?limit=6" to "6", "?limit=" to "", "?limit=abc" to "abc")) {
            stub()
            call("rooms/finished", "$query&cursor=c1").andExpect(status().isOk).andExpect(jsonPath("$.items").isArray)
            verify(games).pageFinished("crs_1", "usr_t", raw, "c1")
            verify(games, never()).listFinished(anyString(), anyString())
        }
    }

    @Test
    fun `quizzes without limit reach the old handler and the bare array`() {
        for (query in listOf("", "?cursor=abc")) {
            stub()
            call("quizzes", query).andExpect(status().isOk).andExpect(jsonPath("$").isArray)
            verify(quizzes).listQuizzes("crs_1", "usr_t")
            verify(quizzes, never()).pageQuizzes(anyString(), anyString(), any(), any())
        }
    }

    @Test
    fun `quizzes with any limit, even empty or not a number, reach the page handler with the raw text`() {
        for ((query, raw) in listOf("?limit=6" to "6", "?limit=" to "", "?limit=abc" to "abc")) {
            stub()
            call("quizzes", "$query&cursor=c1").andExpect(status().isOk).andExpect(jsonPath("$.items").isArray)
            verify(quizzes).pageQuizzes("crs_1", "usr_t", raw, "c1")
            verify(quizzes, never()).listQuizzes(anyString(), anyString())
        }
    }
}
