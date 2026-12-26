package com.example.lib4gz.courses.controller

import com.example.lib4gz.auth.job.RefreshTokenCleanupJob
import com.example.lib4gz.auth.job.RegistrationCleanupJob
import com.example.lib4gz.board.job.BoardAttachmentSweepJob
import com.example.lib4gz.common.config.common.PZRequestHeader
import com.example.lib4gz.common.notification.inbox.InboxCleanupJob
import com.example.lib4gz.courses.model.payload.InvitePreviewResponse
import com.example.lib4gz.courses.service.InviteService
import com.example.lib4gz.exercise.job.AttachmentSweepJob
import org.junit.jupiter.api.Test
import org.mockito.Mockito.verifyNoInteractions
import org.mockito.Mockito.`when`
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.test.context.bean.override.mockito.MockitoBean
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.asyncDispatch
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.request
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.status
import reactor.core.publisher.Mono

/**
 * The real security chain and `security.json`: the invite preview answers without an access token,
 * its two siblings do not. No database, for the reason given in `Lib4gzApplicationTests`.
 */
@SpringBootTest(
    properties = [
        "spring.flyway.enabled=false",
        "spring.jpa.hibernate.ddl-auto=none",
        "spring.jpa.properties.hibernate.boot.allow_jdbc_metadata_access=false",
    ]
)
@AutoConfigureMockMvc
class InvitePublicRoutesTest {

    // The real jobs sweep at startup: they would open a connection and delete expired rows in that database.
    @MockitoBean
    private lateinit var registrationCleanupJob: RegistrationCleanupJob

    @MockitoBean
    private lateinit var refreshTokenCleanupJob: RefreshTokenCleanupJob

    @MockitoBean
    private lateinit var inboxCleanupJob: InboxCleanupJob

    @MockitoBean
    private lateinit var attachmentSweepJob: AttachmentSweepJob

    @MockitoBean
    private lateinit var boardAttachmentSweepJob: BoardAttachmentSweepJob

    @MockitoBean
    private lateinit var inviteService: InviteService

    @Autowired
    private lateinit var mockMvc: MockMvc

    @Test
    fun `the preview answers without an access token`() {
        `when`(inviteService.preview("x")).thenReturn(Mono.just(InvitePreviewResponse("Algebra", "Ms Lan")))

        val started = mockMvc.perform(get("/v1/invites/x"))
            .andExpect(request().asyncStarted())
            .andReturn()

        mockMvc.perform(asyncDispatch(started))
            .andExpect(status().isOk)
            .andExpect(jsonPath("$.courseTitle").value("Algebra"))
    }

    @Test
    fun `standing and accept without an access token are 401, a forged caller header included`() {
        for (call in listOf(get("/v1/invites/x/standing"), post("/v1/invites/x/accept"))) {
            mockMvc.perform(call).andExpect(status().isUnauthorized)
        }
        for (call in listOf(get("/v1/invites/x/standing"), post("/v1/invites/x/accept"))) {
            mockMvc.perform(call.header(PZRequestHeader.USER_ID, "usr_forged")).andExpect(status().isUnauthorized)
        }
        verifyNoInteractions(inviteService)
    }

    @Test
    fun `copying a course's link without an access token is 401`() {
        mockMvc.perform(post("/v1/courses/crs_1/invite-link")).andExpect(status().isUnauthorized)
        verifyNoInteractions(inviteService)
    }
}
