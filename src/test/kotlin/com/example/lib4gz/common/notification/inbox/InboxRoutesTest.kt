package com.example.lib4gz.common.notification.inbox

import com.example.lib4gz.auth.job.RefreshTokenCleanupJob
import com.example.lib4gz.auth.job.RegistrationCleanupJob
import com.example.lib4gz.auth.model.entity.User
import com.example.lib4gz.board.job.BoardAttachmentSweepJob
import com.example.lib4gz.common.config.common.PZRequestHeader
import com.example.lib4gz.common.config.security.CustomUserDetailService
import com.example.lib4gz.common.config.security.JwtProvider
import com.example.lib4gz.common.exception.ResourceNotFoundException
import com.example.lib4gz.common.paging.CursorPage
import com.example.lib4gz.exercise.job.AttachmentSweepJob
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import org.mockito.Mockito.verify
import org.mockito.Mockito.verifyNoInteractions
import org.mockito.Mockito.`when`
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.http.HttpMethod
import org.springframework.test.context.bean.override.mockito.MockitoBean
import org.springframework.test.json.JsonCompareMode
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.ResultActions
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.asyncDispatch
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.request
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.content
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.status
import reactor.core.publisher.Mono

/**
 * The real security chain and `security.json`: the bell's five calls need an access token, and act for the
 * person it names. No database, for the reason given in `Lib4gzApplicationTests`.
 */
@SpringBootTest(
    properties = [
        "spring.flyway.enabled=false",
        "spring.jpa.hibernate.ddl-auto=none",
        "spring.jpa.properties.hibernate.boot.allow_jdbc_metadata_access=false",
    ]
)
@AutoConfigureMockMvc
class InboxRoutesTest {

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

    // The token filter reads the caller's account: the real one would open a connection.
    @MockitoBean
    private lateinit var userDetailService: CustomUserDetailService

    @MockitoBean
    private lateinit var inboxService: InboxService

    @Autowired
    private lateinit var mockMvc: MockMvc

    @Autowired
    private lateinit var jwtProvider: JwtProvider

    private val caller = User(username = "an", name = "An", email = "an@school.test")

    @BeforeEach
    fun knowTheCaller() {
        `when`(userDetailService.loadUserByUsername(caller.username))
            .thenReturn(org.springframework.security.core.userdetails.User(caller.username, "", emptyList()))
    }

    /** A signed-in call that also forges another person's id. */
    private fun call(method: HttpMethod, path: String): ResultActions = mockMvc.perform(
        asyncDispatch(
            mockMvc.perform(
                request(method, path)
                    .header("access_token", jwtProvider.generateAccessToken(caller).token)
                    .header(PZRequestHeader.USER_ID, "usr_forged")
            ).andReturn()
        )
    )

    @ParameterizedTest
    @CsvSource(
        "GET, /v1/notifications",
        "GET, /v1/notifications/unseen-count",
        "POST, /v1/notifications/seen",
        "POST, /v1/notifications/ntf_1/read",
        "POST, /v1/notifications/read-all",
    )
    fun `without an access token a call is 401, a forged caller header included`(method: String, path: String) {
        val verb = HttpMethod.valueOf(method)
        mockMvc.perform(request(verb, path)).andExpect(status().isUnauthorized)
        mockMvc.perform(request(verb, path).header(PZRequestHeader.USER_ID, "usr_forged")).andExpect(status().isUnauthorized)
        verifyNoInteractions(inboxService)
    }

    @Test
    fun `a page answers the contract's fields, for the person of the token`() {
        val line = InboxItemResponse(
            "ntf_1", InboxItemKind.NOTIFICATION, NotificationType.SUBMISSION_HANDED_IN, "crs_1", "les_1",
            listOf(InboxActorResponse("usr_b", "Binh")), 30, mapOf("lessonTitle" to "Lesson"),
            null, null, null, 1766400000000, false
        )
        `when`(inboxService.page(caller.id, "5", "c1")).thenReturn(Mono.just(CursorPage(listOf(line), "c2")))

        call(HttpMethod.GET, "/v1/notifications?limit=5&cursor=c1")
            .andExpect(status().isOk)
            .andExpect(
                content().json(
                    """{"items":[{"id":"ntf_1","kind":"NOTIFICATION","type":"SUBMISSION_HANDED_IN","courseId":"crs_1",
                    "lessonId":"les_1","actors":[{"id":"usr_b","name":"Binh"}],"actorCount":30,
                    "params":{"lessonTitle":"Lesson"},"title":null,"body":null,"link":null,"at":1766400000000,
                    "read":false}],"nextCursor":"c2"}""",
                    JsonCompareMode.STRICT
                )
            )
    }

    @Test
    fun `the count answers a number`() {
        `when`(inboxService.unseenCount(caller.id)).thenReturn(Mono.just(UnseenCountResponse(3)))
        call(HttpMethod.GET, "/v1/notifications/unseen-count").andExpect(status().isOk)
            .andExpect(content().json("""{"count":3}""", JsonCompareMode.STRICT))
    }

    @Test
    fun `the three marks answer 204, for the person of the token`() {
        `when`(inboxService.markSeen(caller.id)).thenReturn(Mono.empty())
        `when`(inboxService.markRead(caller.id, "ntf_1")).thenReturn(Mono.empty())
        `when`(inboxService.markAllRead(caller.id)).thenReturn(Mono.empty())
        for (path in listOf("seen", "ntf_1/read", "read-all")) {
            call(HttpMethod.POST, "/v1/notifications/$path").andExpect(status().isNoContent)
        }
        verify(inboxService).markSeen(caller.id)
        verify(inboxService).markRead(caller.id, "ntf_1")
        verify(inboxService).markAllRead(caller.id)
    }

    @Test
    fun `a line that is not there is 404 with its sentence`() {
        `when`(inboxService.markRead(caller.id, "ntf_x"))
            .thenReturn(Mono.error(ResourceNotFoundException("This notification is no longer here.")))
        call(HttpMethod.POST, "/v1/notifications/ntf_x/read")
            .andExpect(status().isNotFound)
            .andExpect(jsonPath("$.errors[0].reason").value("This notification is no longer here."))
    }
}
