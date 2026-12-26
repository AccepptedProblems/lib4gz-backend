package com.example.lib4gz.courses.controller

import com.example.lib4gz.auth.service.anyValue
import com.example.lib4gz.common.config.common.PZRequestHeader
import com.example.lib4gz.common.config.error.GlobalExceptionHandler
import com.example.lib4gz.common.exception.BadRequestException
import com.example.lib4gz.courses.model.payload.CreateOutlineRequest
import com.example.lib4gz.courses.model.payload.OutlineModuleDraft
import com.example.lib4gz.courses.model.payload.OutlineResponse
import com.example.lib4gz.courses.service.OutlineService
import org.junit.jupiter.api.Test
import org.mockito.Mockito.mock
import org.mockito.Mockito.verify
import org.mockito.Mockito.verifyNoInteractions
import org.mockito.Mockito.`when`
import org.springframework.http.MediaType
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.asyncDispatch
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.content
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.status
import org.springframework.test.web.servlet.setup.MockMvcBuilders
import reactor.core.publisher.Mono

/** The JSON the web app sends and reads. The controller and the error handler only; no context, no database. */
class OutlineControllerTest {

    private val service = mock(OutlineService::class.java)
    private val mvc = MockMvcBuilders.standaloneSetup(OutlineController(service))
        .setControllerAdvice(GlobalExceptionHandler())
        .build()

    private fun send(body: String) = mvc.perform(
        post("/v1/courses/crs_1/outline").header(PZRequestHeader.USER_ID, "usr_t")
            .contentType(MediaType.APPLICATION_JSON).content(body)
    )

    private fun answer(body: String) = mvc.perform(asyncDispatch(send(body).andReturn()))

    @Test
    fun `an outline is a 201 with the counts and ids, and a missing or empty lessons is none`() {
        `when`(service.createOutline(anyValue(), anyValue(), anyValue()))
            .thenReturn(Mono.just(OutlineResponse(2, 1, listOf("mod_1", "mod_2"))))

        answer("""{"modules":[{"title":"Present","lessons":["Simple"]},{"title":"Past"},{"title":"Future","lessons":[]}]}""")
            .andExpect(status().isCreated)
            .andExpect(content().json("""{"addedModules":2,"addedLessons":1,"changedModuleIds":["mod_1","mod_2"]}""", true))

        verify(service).createOutline(
            "crs_1", "usr_t",
            CreateOutlineRequest(
                listOf(
                    OutlineModuleDraft("Present", listOf("Simple")),
                    OutlineModuleDraft("Past", emptyList()),
                    OutlineModuleDraft("Future", emptyList())
                )
            )
        )
    }

    @Test
    fun `nothing new is a 201 with zeros and an empty list`() {
        `when`(service.createOutline(anyValue(), anyValue(), anyValue())).thenReturn(Mono.just(OutlineResponse(0, 0, emptyList())))
        answer("""{"modules":[{"title":"Present"}]}""")
            .andExpect(status().isCreated)
            .andExpect(content().json("""{"addedModules":0,"addedLessons":0,"changedModuleIds":[]}""", true))
    }

    @Test
    fun `a refusal is a 400 that carries its sentence`() {
        `when`(service.createOutline(anyValue(), anyValue(), anyValue()))
            .thenReturn(Mono.error(BadRequestException("Module 1 has no title.")))
        answer("""{"modules":[{"title":" "}]}""")
            .andExpect(status().isBadRequest)
            .andExpect(jsonPath("$.errors[0].reason").value("Module 1 has no title."))
    }

    @Test
    fun `a module with no title field is a 400`() {
        send("""{"modules":[{"lessons":["Simple"]}]}""").andExpect(status().isBadRequest)
        verifyNoInteractions(service)
    }
}
