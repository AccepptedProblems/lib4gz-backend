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
import reactor.core.publisher.Flux
import reactor.core.publisher.Mono

/**
 * One path, two handlers: a request that names `limit` gets a page, any other the whole list. The
 * literal `counts` below it reaches the counts handler, whatever the query.
 */
class RaceControllerRoutingTest {

    private val service = mock(RaceService::class.java)
    private val mvc = MockMvcBuilders.standaloneSetup(RaceController(service)).build()

    private fun stub() {
        reset(service)
        `when`(service.listQuestions(anyValue(), anyValue())).thenReturn(Flux.empty())
        `when`(service.pageQuestions(anyValue(), anyValue(), anyValue(), anyValue(), anyValue()))
            .thenReturn(Mono.just(CursorPage(emptyList<RaceQuestionResponse>(), null)))
        `when`(service.countQuestions(anyValue(), anyValue()))
            .thenReturn(Mono.just(GameQuestionCountsResponse(3, listOf(GameQuestionModuleCount("mod_1", 3)))))
    }

    private fun call(path: String) = mvc.perform(asyncDispatch(
        mvc.perform(get("/v1/courses/crs_1/game-questions$path").header(PZRequestHeader.USER_ID, "usr_1")).andReturn()
    ))

    private fun verifyNoPageOrCounts() {
        verify(service, never()).pageQuestions(anyValue(), anyValue(), anyValue(), anyValue(), anyValue())
        verify(service, never()).countQuestions(anyValue(), anyValue())
    }

    @Test
    fun `without limit the old handler answers the bare array, whatever else is sent`() {
        for (query in listOf("", "?moduleId=mod_1", "?cursor=abc")) {
            stub()
            call(query).andExpect(status().isOk).andExpect(jsonPath("$").isArray)
            verify(service).listQuestions("crs_1", "usr_1")
            verifyNoPageOrCounts()
        }
    }

    @Test
    fun `any limit, even empty or not a number, gets a page with the raw text passed on`() {
        for ((query, raw) in listOf("?limit=20" to "20", "?limit=" to "", "?limit=abc" to "abc")) {
            stub()
            call("$query&moduleId=mod_1&cursor=c1")
                .andExpect(status().isOk)
                .andExpect(jsonPath("$.items").isArray)
            verify(service).pageQuestions("crs_1", "usr_1", raw, "c1", "mod_1")
            verify(service, never()).listQuestions(anyValue(), anyValue())
            verify(service, never()).countQuestions(anyValue(), anyValue())
        }
        stub()
        call("?limit=5").andExpect(status().isOk)
        verify(service).pageQuestions("crs_1", "usr_1", "5", null, null)
    }

    @Test
    fun `counts reaches the counts handler, with or without a limit, and never the list or the page`() {
        for (query in listOf("", "?limit=20")) {
            stub()
            call("/counts$query")
                .andExpect(status().isOk)
                .andExpect(jsonPath("$.total").value(3))
                .andExpect(jsonPath("$.modules[0].moduleId").value("mod_1"))
                .andExpect(jsonPath("$.modules[0].count").value(3))
            verify(service).countQuestions("crs_1", "usr_1")
            verify(service, never()).listQuestions(anyValue(), anyValue())
            verify(service, never()).pageQuestions(anyValue(), anyValue(), anyValue(), anyValue(), anyValue())
        }
    }
}
