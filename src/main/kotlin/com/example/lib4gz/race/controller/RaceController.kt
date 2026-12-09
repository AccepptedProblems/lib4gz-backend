package com.example.lib4gz.race.controller

import com.example.lib4gz.common.config.common.PZRequestHeader
import com.example.lib4gz.common.paging.CursorPage
import com.example.lib4gz.race.model.payload.AddGameQuestionsRequest
import com.example.lib4gz.race.model.payload.AnswerRequest
import com.example.lib4gz.race.model.payload.AnswerResponse
import com.example.lib4gz.race.model.payload.ChangeGameQuestionRequest
import com.example.lib4gz.race.model.payload.DrawRequest
import com.example.lib4gz.race.model.payload.DrawResponse
import com.example.lib4gz.race.model.payload.FinishRaceRequest
import com.example.lib4gz.race.model.payload.GameQuestionCountsResponse
import com.example.lib4gz.race.model.payload.LeaderboardResponse
import com.example.lib4gz.race.model.payload.RaceLook
import com.example.lib4gz.race.model.payload.RaceQuestionResponse
import com.example.lib4gz.race.model.payload.RaceResultResponse
import com.example.lib4gz.race.model.payload.SaveLookRequest
import com.example.lib4gz.race.model.payload.StartRaceRequest
import com.example.lib4gz.race.model.payload.StartRaceResponse
import com.example.lib4gz.race.model.payload.WalletResponse
import com.example.lib4gz.race.service.RaceService
import org.springframework.http.HttpStatus
import org.springframework.web.bind.annotation.DeleteMapping
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.PutMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.RequestHeader
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RequestParam
import org.springframework.web.bind.annotation.ResponseStatus
import org.springframework.web.bind.annotation.RestController
import reactor.core.publisher.Flux
import reactor.core.publisher.Mono

@RestController
@RequestMapping("/v1")
class RaceController(
    private val raceService: RaceService
) {

    // The course's bank, for every game.

    @GetMapping("/courses/{courseId}/game-questions")
    fun listQuestions(
        @PathVariable courseId: String,
        @RequestHeader(PZRequestHeader.USER_ID) userId: String
    ): Flux<RaceQuestionResponse> {
        return raceService.listQuestions(courseId, userId)
    }

    /**
     * The same list a page at a time, in the same order. Chosen over the handler above whenever the
     * request names `limit`, even empty or not a number (then 20). `moduleId` narrows it to one module.
     */
    @GetMapping("/courses/{courseId}/game-questions", params = ["limit"])
    fun pageQuestions(
        @PathVariable courseId: String,
        @RequestParam(required = false) limit: String?,
        @RequestParam(required = false) cursor: String?,
        @RequestParam(required = false) moduleId: String?,
        @RequestHeader(PZRequestHeader.USER_ID) userId: String
    ): Mono<CursorPage<RaceQuestionResponse>> {
        return raceService.pageQuestions(courseId, userId, limit, cursor, moduleId)
    }

    @GetMapping("/courses/{courseId}/game-questions/counts")
    fun countQuestions(
        @PathVariable courseId: String,
        @RequestHeader(PZRequestHeader.USER_ID) userId: String
    ): Mono<GameQuestionCountsResponse> {
        return raceService.countQuestions(courseId, userId)
    }

    @PostMapping("/courses/{courseId}/game-questions")
    @ResponseStatus(HttpStatus.CREATED)
    fun addQuestions(
        @PathVariable courseId: String,
        @RequestBody request: AddGameQuestionsRequest,
        @RequestHeader(PZRequestHeader.USER_ID) userId: String
    ): Flux<RaceQuestionResponse> {
        return raceService.addQuestions(courseId, userId, request)
    }

    @PutMapping("/courses/{courseId}/game-questions/{questionId}")
    fun changeQuestion(
        @PathVariable courseId: String,
        @PathVariable questionId: String,
        @RequestBody request: ChangeGameQuestionRequest,
        @RequestHeader(PZRequestHeader.USER_ID) userId: String
    ): Mono<RaceQuestionResponse> {
        return raceService.changeQuestion(courseId, questionId, userId, request)
    }

    @DeleteMapping("/courses/{courseId}/game-questions/{questionId}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    fun deleteQuestion(
        @PathVariable courseId: String,
        @PathVariable questionId: String,
        @RequestHeader(PZRequestHeader.USER_ID) userId: String
    ): Mono<Void> {
        return raceService.deleteQuestion(courseId, questionId, userId)
    }

    // Each race call answers on its address under the game.

    @PostMapping("/courses/{courseId}/games/lightning-kart/races")
    @ResponseStatus(HttpStatus.CREATED)
    fun startRace(
        @PathVariable courseId: String,
        @RequestBody request: StartRaceRequest,
        @RequestHeader(PZRequestHeader.USER_ID) userId: String
    ): Mono<StartRaceResponse> {
        return raceService.startRace(courseId, userId, request)
    }

    @PostMapping("/courses/{courseId}/games/lightning-kart/races/{raceId}/answers")
    fun answer(
        @PathVariable courseId: String,
        @PathVariable raceId: String,
        @RequestBody request: AnswerRequest,
        @RequestHeader(PZRequestHeader.USER_ID) userId: String
    ): Mono<AnswerResponse> {
        return raceService.answer(courseId, raceId, userId, request)
    }

    @PostMapping("/courses/{courseId}/games/lightning-kart/races/{raceId}/finish")
    @ResponseStatus(HttpStatus.CREATED)
    fun finishRace(
        @PathVariable courseId: String,
        @PathVariable raceId: String,
        @RequestBody request: FinishRaceRequest,
        @RequestHeader(PZRequestHeader.USER_ID) userId: String
    ): Mono<RaceResultResponse> {
        return raceService.finishRace(courseId, raceId, userId, request)
    }

    @GetMapping("/courses/{courseId}/games/lightning-kart/leaderboard")
    fun leaderboard(
        @PathVariable courseId: String,
        @RequestParam(required = false) moduleId: String?,
        @RequestHeader(PZRequestHeader.USER_ID) userId: String
    ): Mono<LeaderboardResponse> {
        return raceService.leaderboard(courseId, moduleId, userId)
    }

    @GetMapping("/courses/{courseId}/games/lightning-kart/wallet")
    fun wallet(
        @PathVariable courseId: String,
        @RequestHeader(PZRequestHeader.USER_ID) userId: String
    ): Mono<WalletResponse> {
        return raceService.wallet(courseId, userId)
    }

    @PutMapping("/courses/{courseId}/games/lightning-kart/look")
    fun saveLook(
        @PathVariable courseId: String,
        @RequestBody request: SaveLookRequest,
        @RequestHeader(PZRequestHeader.USER_ID) userId: String
    ): Mono<RaceLook> {
        return raceService.saveLook(courseId, userId, request)
    }

    @PostMapping("/courses/{courseId}/games/lightning-kart/draws")
    fun draw(
        @PathVariable courseId: String,
        @RequestBody request: DrawRequest,
        @RequestHeader(PZRequestHeader.USER_ID) userId: String
    ): Mono<DrawResponse> {
        return raceService.draw(courseId, userId, request)
    }
}
