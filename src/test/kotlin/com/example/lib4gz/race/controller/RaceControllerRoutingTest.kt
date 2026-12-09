package com.example.lib4gz.race.controller

import com.example.lib4gz.auth.service.anyValue
import com.example.lib4gz.common.config.common.PZRequestHeader
import com.example.lib4gz.common.paging.CursorPage
import com.example.lib4gz.race.model.payload.GameQuestionCountsResponse
import com.example.lib4gz.race.model.payload.GameQuestionModuleCount
import com.example.lib4gz.race.model.payload.RaceQuestionResponse
import com.example.lib4gz.race.service.RaceService
import org.junit.jupiter.api.Test
import org.mockito.Mockito.mock
import org.mockito.Mockito.never
import org.mockito.Mockito.reset
import org.mockito.Mockito.verify
import org.mockito.Mockito.`when`
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.asyncDispatch
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.status
import org.springframework.test.web.servlet.setup.MockMvcBuilders
import reactor.core.publisher.Mono

/**
 * One handler: a request with any `limit`, or none, gets a page. The literal `counts` below it
 * reaches the counts handler, whatever the query.
 */
class RaceControllerRoutingTest {

    private val service = mock(RaceService::class.java)
    private val mvc = MockMvcBuilders.standaloneSetup(RaceController(service)).build()

    private fun stub() {
        reset(service)
        `when`(service.pageQuestions(anyValue(), anyValue(), anyValue(), anyValue(), anyValue()))
            .thenReturn(Mono.just(CursorPage(emptyList<RaceQuestionResponse>(), null)))
        `when`(service.countQuestions(anyValue(), anyValue()))
            .thenReturn(Mono.just(GameQuestionCountsResponse(3, listOf(GameQuestionModuleCount("mod_1", 3)))))
    }

    private fun call(path: String) = mvc.perform(asyncDispatch(
        mvc.perform(get("/v1/courses/crs_1/game-questions$path").header(PZRequestHeader.USER_ID, "usr_1")).andReturn()
    ))

    @Test
    fun `any limit, none, empty or not a number, gets a page with the raw text passed on`() {
        for ((query, raw) in listOf("" to null, "?limit=" to "", "?limit=abc" to "abc", "?limit=20" to "20")) {
            stub()
            call(query)
                .andExpect(status().isOk)
                .andExpect(jsonPath("$.items").isArray)
                .andExpect(jsonPath("$.nextCursor").isEmpty)
            verify(service).pageQuestions("crs_1", "usr_1", raw, null, null)
            verify(service, never()).countQuestions(anyValue(), anyValue())
        }
        stub()
        call("?limit=5&moduleId=mod_1&cursor=c1").andExpect(status().isOk)
        verify(service).pageQuestions("crs_1", "usr_1", "5", "c1", "mod_1")
    }

    @Test
    fun `counts reaches the counts handler, with or without a limit, and never the page`() {
        for (query in listOf("", "?limit=20")) {
            stub()
            call("/counts$query")
                .andExpect(status().isOk)
                .andExpect(jsonPath("$.total").value(3))
                .andExpect(jsonPath("$.modules[0].moduleId").value("mod_1"))
                .andExpect(jsonPath("$.modules[0].count").value(3))
            verify(service).countQuestions("crs_1", "usr_1")
            verify(service, never()).pageQuestions(anyValue(), anyValue(), anyValue(), anyValue(), anyValue())
        }
    }
}
