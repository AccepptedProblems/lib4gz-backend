package com.example.lib4gz.race.controller

import com.example.lib4gz.common.config.common.PZRequestHeader
import com.example.lib4gz.common.paging.CursorPage
import com.example.lib4gz.common.config.error.GlobalExceptionHandler
import com.example.lib4gz.auth.service.anyValue
import com.example.lib4gz.race.model.payload.AddGameQuestionsRequest
import com.example.lib4gz.race.model.payload.AnswerRequest
import com.example.lib4gz.race.model.payload.ChangeGameQuestionRequest
import com.example.lib4gz.race.model.payload.GameQuestionDraft
import com.example.lib4gz.race.model.payload.DrawRequest
import com.example.lib4gz.race.model.payload.FinishRaceRequest
import com.example.lib4gz.race.model.payload.SaveLookRequest
import com.example.lib4gz.race.model.payload.StartRaceRequest
import com.example.lib4gz.race.service.RaceService
import org.junit.jupiter.api.Test
import org.mockito.Mockito.mock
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
        expectUnreadable("/v1/courses/crs_1/games/lightning-kart/races/rce_1/answers", """{"seq":"abc","choice":1}""")
        expectUnreadable("/v1/courses/crs_1/games/lightning-kart/races/rce_1/answers", null)
        expectUnreadable("/v1/courses/crs_1/games/lightning-kart/races/rce_1/answers", """{"choice":1}""")
        verifyNoInteractions(raceService)
    }

    @Test
    fun `a number too large for its field is a 400`() {
        expectUnreadable("/v1/courses/crs_1/games/lightning-kart/races", """{"questionCount":3000000000}""")
        expectUnreadable("/v1/courses/crs_1/games/lightning-kart/races/rce_1/finish", """{"finishMs":3e9}""")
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
        mvc.perform(get("/v1/courses/crs_1/games/lightning-kart/races").header(PZRequestHeader.USER_ID, "usr_1"))
            .andExpect(status().isMethodNotAllowed)
            .andExpect(jsonPath("$.errors[0].reason").value(GlobalExceptionHandler.METHOD_NOT_ALLOWED))
    }
    @Test
    fun `each race call answers on its address under the game`() {
        `when`(raceService.startRace(anyValue(), anyValue(), anyValue())).thenReturn(Mono.empty())
        `when`(raceService.answer(anyValue(), anyValue(), anyValue(), anyValue())).thenReturn(Mono.empty())
        `when`(raceService.finishRace(anyValue(), anyValue(), anyValue(), anyValue())).thenReturn(Mono.empty())
        `when`(raceService.leaderboard(anyValue(), anyValue(), anyValue())).thenReturn(Mono.empty())

        val base = "/v1/courses/crs_1/games/lightning-kart"
        postJson("$base/races", """{"questionCount":24}""")
            .andExpect(request().asyncStarted())
        postJson("$base/races/rce_1/answers", """{"seq":0,"choice":1,"elapsedMs":4500}""")
            .andExpect(request().asyncStarted())
        postJson("$base/races/rce_1/finish", """{"finishMs":190000}""")
            .andExpect(request().asyncStarted())
        mvc.perform(get("$base/leaderboard").param("moduleId", "mod_1").header(PZRequestHeader.USER_ID, "usr_1"))
            .andExpect(request().asyncStarted())

        verify(raceService).startRace("crs_1", "usr_1", StartRaceRequest(questionCount = 24))
        verify(raceService).answer("crs_1", "rce_1", "usr_1", AnswerRequest(seq = 0, choice = 1, elapsedMs = 4500))
        verify(raceService).finishRace("crs_1", "rce_1", "usr_1", FinishRaceRequest(190_000))
        verify(raceService).leaderboard("crs_1", "mod_1", "usr_1")
    }

    @Test
    fun `the old race, leaderboard and whole-bank addresses are gone`() {
        val old = "/v1/courses/crs_1"
        val calls = listOf(
            post("$old/races").contentType(MediaType.APPLICATION_JSON).content("""{"questionCount":24}"""),
            post("$old/races/rce_1/answers").contentType(MediaType.APPLICATION_JSON).content("""{"seq":0,"choice":1,"elapsedMs":4500}"""),
            post("$old/races/rce_1/finish").contentType(MediaType.APPLICATION_JSON).content("""{"finishMs":190000}"""),
            get("$old/race-leaderboard"),
            get("$old/race-questions"),
            put("$old/race-questions").contentType(MediaType.APPLICATION_JSON).content("""{"questions":[]}""")
        )
        for (call in calls) {
            mvc.perform(call.header(PZRequestHeader.USER_ID, "usr_1")).andExpect(status().isNotFound)
        }
        verifyNoInteractions(raceService)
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
    fun `the bank answers on game-questions`() {
        `when`(raceService.pageQuestions(anyValue(), anyValue(), anyValue(), anyValue(), anyValue()))
            .thenReturn(Mono.just(CursorPage(emptyList(), null)))
        `when`(raceService.addQuestions(anyValue(), anyValue(), anyValue())).thenReturn(Flux.empty())
        `when`(raceService.changeQuestion(anyValue(), anyValue(), anyValue(), anyValue())).thenReturn(Mono.empty())
        `when`(raceService.deleteQuestion(anyValue(), anyValue(), anyValue())).thenReturn(Mono.empty())

        mvc.perform(get("/v1/courses/crs_1/game-questions").header(PZRequestHeader.USER_ID, "usr_1")).andExpect(request().asyncStarted())
        postJson("/v1/courses/crs_1/game-questions", """{"moduleId":"mod_1","questions":[{"content":"Q?","options":["a","b"],"correctIndex":1}]}""")
            .andExpect(request().asyncStarted())
        mvc.perform(
            put("/v1/courses/crs_1/game-questions/rqn_1").header(PZRequestHeader.USER_ID, "usr_1").contentType(MediaType.APPLICATION_JSON)
                .content("""{"moduleId":"mod_1","content":"Q?","options":["a","b"],"correctIndex":0}""")
        ).andExpect(request().asyncStarted())
        mvc.perform(delete("/v1/courses/crs_1/game-questions/rqn_1").header(PZRequestHeader.USER_ID, "usr_1"))
            .andExpect(request().asyncStarted())

        verify(raceService).pageQuestions("crs_1", "usr_1", null, null, null)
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
