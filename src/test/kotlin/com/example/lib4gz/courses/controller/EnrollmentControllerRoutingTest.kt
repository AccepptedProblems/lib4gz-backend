package com.example.lib4gz.courses.controller

import com.example.lib4gz.common.config.common.PZRequestHeader
import com.example.lib4gz.common.paging.CursorPage
import com.example.lib4gz.courses.model.payload.EnrollmentResponse
import com.example.lib4gz.courses.service.EnrollmentService
import org.junit.jupiter.api.Test
import org.mockito.ArgumentMatchers.any
import org.mockito.ArgumentMatchers.anyString
import org.mockito.Mockito.mock
import org.mockito.Mockito.reset
import org.mockito.Mockito.verify
import org.mockito.Mockito.`when`
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.asyncDispatch
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.status
import org.springframework.test.web.servlet.setup.MockMvcBuilders
import reactor.core.publisher.Mono

/** One handler: a request with any `limit`, or none, gets a page. */
class EnrollmentControllerRoutingTest {

    private val service = mock(EnrollmentService::class.java)
    private val mvc = MockMvcBuilders.standaloneSetup(EnrollmentController(service)).build()

    private fun stub() {
        reset(service)
        `when`(service.pageCourseEnrollments(anyString(), anyString(), any(), any(), any(), any()))
            .thenReturn(Mono.just(CursorPage(emptyList<EnrollmentResponse>(), null)))
    }

    private fun call(query: String) = mvc.perform(asyncDispatch(
        mvc.perform(get("/v1/courses/crs_1/enrollments$query").header(PZRequestHeader.USER_ID, "usr_t")).andReturn()
    ))

    @Test
    fun `any limit, none, empty or not a number, gets a page with the raw text passed on`() {
        for ((query, raw) in listOf("" to null, "?limit=" to "", "?limit=abc" to "abc", "?limit=20" to "20")) {
            stub()
            call(query)
                .andExpect(status().isOk)
                .andExpect(jsonPath("$.items").isArray)
                .andExpect(jsonPath("$.nextCursor").isEmpty)
            verify(service).pageCourseEnrollments("crs_1", "usr_t", raw, null, null, null)
        }
    }

    @Test
    fun `the other query parameters reach the page whole`() {
        stub()
        call("?limit=5&status=pending,active&q=ann&cursor=c1").andExpect(status().isOk)
        verify(service).pageCourseEnrollments("crs_1", "usr_t", "5", "c1", "pending,active", "ann")
    }
}
