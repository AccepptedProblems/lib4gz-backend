package com.example.lib4gz.courses.controller

import com.example.lib4gz.common.config.common.PZRequestHeader
import com.example.lib4gz.courses.model.payload.InviteAcceptResponse
import com.example.lib4gz.courses.model.payload.InviteLinkResponse
import com.example.lib4gz.courses.model.payload.InvitePreviewResponse
import com.example.lib4gz.courses.model.payload.InviteStanding
import com.example.lib4gz.courses.model.payload.InviteStandingResponse
import com.example.lib4gz.courses.service.InviteService
import org.junit.jupiter.api.Test
import org.mockito.Mockito.mock
import org.mockito.Mockito.verify
import org.mockito.Mockito.`when`
import org.springframework.test.web.servlet.RequestBuilder
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.asyncDispatch
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.status
import org.springframework.test.web.servlet.setup.MockMvcBuilders
import reactor.core.publisher.Mono

/** The four calls of the contract reach the service with the path's values and the caller. */
class InviteControllerRoutingTest {

    private val service = mock(InviteService::class.java)
    private val mvc = MockMvcBuilders.standaloneSetup(InviteController(service)).build()

    private fun call(request: RequestBuilder) = mvc.perform(asyncDispatch(mvc.perform(request).andReturn()))

    @Test
    fun `copy is a POST on the course and answers the token`() {
        `when`(service.copyLink("crs_1", "usr_t")).thenReturn(Mono.just(InviteLinkResponse("tok")))
        call(post("/v1/courses/crs_1/invite-link").header(PZRequestHeader.USER_ID, "usr_t"))
            .andExpect(status().isOk)
            .andExpect(jsonPath("$.token").value("tok"))
    }

    @Test
    fun `the preview needs no caller and answers title and teacher only`() {
        `when`(service.preview("tok")).thenReturn(Mono.just(InvitePreviewResponse("Algebra", "Ms Lan")))
        call(get("/v1/invites/tok"))
            .andExpect(status().isOk)
            .andExpect(jsonPath("$.courseTitle").value("Algebra"))
            .andExpect(jsonPath("$.teacherName").value("Ms Lan"))
            .andExpect(jsonPath("$.length()").value(2))
        verify(service).preview("tok")
    }

    @Test
    fun `standing answers the state and a null course id`() {
        `when`(service.standing("tok", "usr_s")).thenReturn(Mono.just(InviteStandingResponse(InviteStanding.PENDING, null)))
        call(get("/v1/invites/tok/standing").header(PZRequestHeader.USER_ID, "usr_s"))
            .andExpect(status().isOk)
            .andExpect(jsonPath("$.standing").value("PENDING"))
            .andExpect(jsonPath("$.courseId").isEmpty)
    }

    @Test
    fun `accept is a POST and answers the course id with 200`() {
        `when`(service.accept("tok", "usr_s")).thenReturn(Mono.just(InviteAcceptResponse("crs_1")))
        call(post("/v1/invites/tok/accept").header(PZRequestHeader.USER_ID, "usr_s"))
            .andExpect(status().isOk)
            .andExpect(jsonPath("$.courseId").value("crs_1"))
    }
}
