package com.example.lib4gz.race.controller

import com.example.lib4gz.common.config.common.PZRequestHeader
import com.example.lib4gz.common.config.error.GlobalExceptionHandler
import com.example.lib4gz.auth.service.anyValue
import com.example.lib4gz.race.model.payload.AddGameQuestionsRequest
import com.example.lib4gz.race.model.payload.AnswerRequest
import com.example.lib4gz.race.model.payload.ChangeGameQuestionRequest
import com.example.lib4gz.race.model.payload.GameQuestionDraft
import com.example.lib4gz.race.model.payload.RaceQuestionItem
import com.example.lib4gz.race.model.payload.ReplaceRaceQuestionsRequest
import com.example.lib4gz.race.model.payload.DrawRequest
import com.example.lib4gz.race.model.payload.FinishRaceRequest
import com.example.lib4gz.race.model.payload.SaveLookRequest
import com.example.lib4gz.race.model.payload.StartRaceRequest
import com.example.lib4gz.race.service.RaceService
import org.junit.jupiter.api.Test
import org.mockito.Mockito.mock
import org.mockito.Mockito.times
import org.mockito.Mockito.verify
import org.mockito.Mockito.`when`
import org.mockito.Mockito.verifyNoInteractions
import org.springframework.http.MediaType
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.request
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.status
import org.springframework.test.web.servlet.setup.MockMvcBuilders
import reactor.core.publisher.Flux
import reactor.core.publisher.Mono

/**
 * Bad input on the race routes is a 4xx a person can read, never the 500 of an unhandled error.
 * The controller and the error handler only; no context, no database.
 */
class RaceControllerInputTest {

    private val raceService = mock(RaceService::class.java)
    private val mvc: MockMvc = MockMvcBuilders.standaloneSetup(RaceController(raceService))
        .setControllerAdvice(GlobalExceptionHandler())
        .build()

    private fun postJson(path: String, body: String?) = mvc.perform(
        post(path).header(PZRequestHeader.USER_ID, "usr_1").contentType(MediaType.APPLICATION_JSON).apply {
            if (body != null) content(body)
        }
    )

    private fun expectUnreadable(path: String, body: String?) {
        postJson(path, body)
            .andExpect(status().isBadRequest)
            .andExpect(jsonPath("$.errors[0].reason").value(GlobalExceptionHandler.UNREADABLE_REQUEST))
    }

    @Test
    fun `an answer with text for its number, no body, or no number is a 400`() {
        expectUnreadable("/v1/courses/crs_1/races/rce_1/answers", """{"seq":"abc","choice":1}""")
        expectUnreadable("/v1/courses/crs_1/races/rce_1/answers", null)
        expectUnreadable("/v1/courses/crs_1/races/rce_1/answers", """{"choice":1}""")
        verifyNoInteractions(raceService)
    }

    @Test
    fun `a number too large for its field is a 400`() {
        expectUnreadable("/v1/courses/crs_1/races", """{"questionCount":3000000000}""")
        expectUnreadable("/v1/courses/crs_1/races/rce_1/finish", """{"finishMs":3e9}""")
        verifyNoInteractions(raceService)
    }

    @Test
    fun `an unknown route is a 404, including the removed result post`() {
        postJson("/v1/courses/crs_1/race-results", """{"finishMs":1}""")
            .andExpect(status().isNotFound)
            .andExpect(jsonPath("$.errors[0].reason").value(GlobalExceptionHandler.NO_ROUTE))
    }

    @Test
    fun `a wrong method is a 405`() {
        mvc.perform(get("/v1/courses/crs_1/races").header(PZRequestHeader.USER_ID, "usr_1"))
            .andExpect(status().isMethodNotAllowed)
            .andExpect(jsonPath("$.errors[0].reason").value(GlobalExceptionHandler.METHOD_NOT_ALLOWED))
    }
    @Test
    fun `each race call answers on its address under the game and on its old one`() {
        `when`(raceService.startRace(anyValue(), anyValue(), anyValue())).thenReturn(Mono.empty())
        `when`(raceService.answer(anyValue(), anyValue(), anyValue(), anyValue())).thenReturn(Mono.empty())
        `when`(raceService.finishRace(anyValue(), anyValue(), anyValue(), anyValue())).thenReturn(Mono.empty())
        `when`(raceService.leaderboard(anyValue(), anyValue(), anyValue())).thenReturn(Mono.empty())

        for (base in listOf("/v1/courses/crs_1/games/lightning-kart", "/v1/courses/crs_1")) {
            postJson("$base/races", """{"questionCount":24}""")
                .andExpect(request().asyncStarted())
            postJson("$base/races/rce_1/answers", """{"seq":0,"choice":1,"elapsedMs":4500}""")
                .andExpect(request().asyncStarted())
            postJson("$base/races/rce_1/finish", """{"finishMs":190000}""")
                .andExpect(request().asyncStarted())
        }
        for (path in listOf("/v1/courses/crs_1/games/lightning-kart/leaderboard", "/v1/courses/crs_1/race-leaderboard")) {
            mvc.perform(get(path).param("moduleId", "mod_1").header(PZRequestHeader.USER_ID, "usr_1"))
                .andExpect(request().asyncStarted())
        }

        verify(raceService, times(2)).startRace("crs_1", "usr_1", StartRaceRequest(questionCount = 24))
        verify(raceService, times(2)).answer("crs_1", "rce_1", "usr_1", AnswerRequest(seq = 0, choice = 1, elapsedMs = 4500))
        verify(raceService, times(2)).finishRace("crs_1", "rce_1", "usr_1", FinishRaceRequest(190_000))
        verify(raceService, times(2)).leaderboard("crs_1", "mod_1", "usr_1")
    }

    @Test
    fun `the wallet and the look answer under the game only`() {
        `when`(raceService.wallet(anyValue(), anyValue())).thenReturn(Mono.empty())
        `when`(raceService.saveLook(anyValue(), anyValue(), anyValue())).thenReturn(Mono.empty())

        mvc.perform(get("/v1/courses/crs_1/games/lightning-kart/wallet").header(PZRequestHeader.USER_ID, "usr_1"))
            .andExpect(request().asyncStarted())
        mvc.perform(
            put("/v1/courses/crs_1/games/lightning-kart/look").header(PZRequestHeader.USER_ID, "usr_1")
                .contentType(MediaType.APPLICATION_JSON).content("""{"characterId":"chr_nova","kartId":"krt_tank"}""")
        ).andExpect(request().asyncStarted())

        verify(raceService).wallet("crs_1", "usr_1")
        verify(raceService).saveLook("crs_1", "usr_1", SaveLookRequest("chr_nova", "krt_tank"))
    }

    @Test
    fun `a draw answers under the game and passes the tab and the count on`() {
        `when`(raceService.draw(anyValue(), anyValue(), anyValue())).thenReturn(Mono.empty())

        postJson("/v1/courses/crs_1/games/lightning-kart/draws", """{"kind":"kart","count":10}""")
            .andExpect(request().asyncStarted())
        postJson("/v1/courses/crs_1/games/lightning-kart/draws", """{}""")
            .andExpect(request().asyncStarted())

        verify(raceService).draw("crs_1", "usr_1", DrawRequest(kind = "kart", count = 10))
        verify(raceService).draw("crs_1", "usr_1", DrawRequest())
    }

    @Test
    fun `a draw body of the wrong shape is a 400`() {
        expectUnreadable("/v1/courses/crs_1/games/lightning-kart/draws", null)
        expectUnreadable("/v1/courses/crs_1/games/lightning-kart/draws", "[]")
        expectUnreadable("/v1/courses/crs_1/games/lightning-kart/draws", """{"kind":"kart","count":"ten"}""")
        expectUnreadable("/v1/courses/crs_1/games/lightning-kart/draws", """{"kind":"kart","count":3000000000}""")
        verifyNoInteractions(raceService)
    }

    @Test
    fun `a look body that is not an object of two texts is a 400`() {
        for (body in listOf(null, "[]", """{"characterId":{"id":"chr_bolt"},"kartId":"krt_tank"}""")) {
            mvc.perform(
                put("/v1/courses/crs_1/games/lightning-kart/look").header(PZRequestHeader.USER_ID, "usr_1")
                    .contentType(MediaType.APPLICATION_JSON).apply { if (body != null) content(body) }
            )
                .andExpect(status().isBadRequest)
                .andExpect(jsonPath("$.errors[0].reason").value(GlobalExceptionHandler.UNREADABLE_REQUEST))
        }
        verifyNoInteractions(raceService)
    }

    @Test
    fun `the bank answers on game-questions, and the old race-questions list and save still answer`() {
        `when`(raceService.listQuestions(anyValue(), anyValue())).thenReturn(Flux.empty())
        `when`(raceService.replaceQuestions(anyValue(), anyValue(), anyValue())).thenReturn(Flux.empty())
        `when`(raceService.addQuestions(anyValue(), anyValue(), anyValue())).thenReturn(Flux.empty())
        `when`(raceService.changeQuestion(anyValue(), anyValue(), anyValue(), anyValue())).thenReturn(Mono.empty())
        `when`(raceService.deleteQuestion(anyValue(), anyValue(), anyValue())).thenReturn(Mono.empty())

        for (path in listOf("/v1/courses/crs_1/game-questions", "/v1/courses/crs_1/race-questions")) {
            mvc.perform(get(path).header(PZRequestHeader.USER_ID, "usr_1")).andExpect(request().asyncStarted())
        }
        mvc.perform(
            put("/v1/courses/crs_1/race-questions").header(PZRequestHeader.USER_ID, "usr_1").contentType(MediaType.APPLICATION_JSON)
                .content("""{"questions":[{"moduleId":"mod_1","content":"Q?","options":["a","b","c","d","e"],"correctIndex":4}]}""")
        ).andExpect(request().asyncStarted())
        postJson("/v1/courses/crs_1/game-questions", """{"moduleId":"mod_1","questions":[{"content":"Q?","options":["a","b"],"correctIndex":1}]}""")
            .andExpect(request().asyncStarted())
        mvc.perform(
            put("/v1/courses/crs_1/game-questions/rqn_1").header(PZRequestHeader.USER_ID, "usr_1").contentType(MediaType.APPLICATION_JSON)
                .content("""{"moduleId":"mod_1","content":"Q?","options":["a","b"],"correctIndex":0}""")
        ).andExpect(request().asyncStarted())
        mvc.perform(delete("/v1/courses/crs_1/game-questions/rqn_1").header(PZRequestHeader.USER_ID, "usr_1"))
            .andExpect(request().asyncStarted())

        verify(raceService, times(2)).listQuestions("crs_1", "usr_1")
        verify(raceService).replaceQuestions(
            "crs_1", "usr_1",
            ReplaceRaceQuestionsRequest(listOf(RaceQuestionItem(null, "mod_1", "Q?", listOf("a", "b", "c", "d", "e"), 4)))
        )
        verify(raceService).addQuestions("crs_1", "usr_1", AddGameQuestionsRequest("mod_1", listOf(GameQuestionDraft("Q?", listOf("a", "b"), 1))))
        verify(raceService).changeQuestion("crs_1", "rqn_1", "usr_1", ChangeGameQuestionRequest("mod_1", "Q?", listOf("a", "b"), 0))
        verify(raceService).deleteQuestion("crs_1", "rqn_1", "usr_1")
    }

    @Test
    fun `an Add or a change of the wrong shape is a 400`() {
        expectUnreadable("/v1/courses/crs_1/game-questions", null)
        expectUnreadable("/v1/courses/crs_1/game-questions", """{"questions":[]}""")
        expectUnreadable("/v1/courses/crs_1/game-questions", """{"moduleId":"mod_1","questions":[{"content":"Q?","options":"a","correctIndex":0}]}""")
        val changes = listOf(
            null,
            """{"moduleId":"mod_1","content":"Q?","options":"a","correctIndex":0}"""
        )
        for (body in changes) {
            mvc.perform(
                put("/v1/courses/crs_1/game-questions/rqn_1").header(PZRequestHeader.USER_ID, "usr_1")
                    .contentType(MediaType.APPLICATION_JSON).apply { if (body != null) content(body) }
            )
                .andExpect(status().isBadRequest)
                .andExpect(jsonPath("$.errors[0].reason").value(GlobalExceptionHandler.UNREADABLE_REQUEST))
        }
        verifyNoInteractions(raceService)
    }
}
