package com.example.lib4gz.courses.controller

import com.example.lib4gz.common.config.common.PZRequestHeader
import com.example.lib4gz.common.paging.CursorPage
import com.example.lib4gz.courses.model.payload.EnrollmentResponse
import com.example.lib4gz.courses.service.EnrollmentService
import org.junit.jupiter.api.Test
import org.mockito.ArgumentMatchers.any
import org.mockito.ArgumentMatchers.anyString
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

/** One path, two handlers: a request that names `limit` gets a page, any other the whole list. */
class EnrollmentControllerRoutingTest {

    private val service = mock(EnrollmentService::class.java)
    private val mvc = MockMvcBuilders.standaloneSetup(EnrollmentController(service)).build()

    private fun stub() {
        reset(service)
        `when`(service.listCourseEnrollments(anyString(), anyString())).thenReturn(Flux.empty())
        `when`(service.pageCourseEnrollments(anyString(), anyString(), any(), any(), any(), any()))
            .thenReturn(Mono.just(CursorPage(emptyList<EnrollmentResponse>(), null)))
    }

    private fun call(query: String) = mvc.perform(asyncDispatch(
        mvc.perform(get("/v1/courses/crs_1/enrollments$query").header(PZRequestHeader.USER_ID, "usr_t")).andReturn()
    ))

    @Test
    fun `without limit the old handler answers the bare array, whatever else is sent`() {
        for (query in listOf("", "?status=pending", "?cursor=abc&q=ann")) {
            stub()
            call(query).andExpect(status().isOk).andExpect(jsonPath("$").isArray)
            verify(service).listCourseEnrollments("crs_1", "usr_t")
            verify(service, never()).pageCourseEnrollments(anyString(), anyString(), any(), any(), any(), any())
        }
    }

    @Test
    fun `any limit, even empty or not a number, gets a page with the raw text passed on`() {
        for ((query, raw) in listOf("?limit=" to "", "?limit=abc" to "abc", "?limit=5" to "5")) {
            stub()
            call("$query&status=pending,active&q=ann&cursor=c1")
                .andExpect(status().isOk)
                .andExpect(jsonPath("$.items").isArray)
            verify(service).pageCourseEnrollments("crs_1", "usr_t", raw, "c1", "pending,active", "ann")
            verify(service, never()).listCourseEnrollments(anyString(), anyString())
        }
    }
}
