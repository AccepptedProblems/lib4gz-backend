package com.example.lib4gz.fisher.controller

import com.example.lib4gz.common.config.common.PZRequestHeader
import com.example.lib4gz.common.paging.CursorPage
import com.example.lib4gz.fisher.model.payload.FisherFinishedGameResponse
import com.example.lib4gz.fisher.model.payload.FisherOpenRoomRequest
import com.example.lib4gz.fisher.model.payload.FisherOpenRoomResponse
import com.example.lib4gz.fisher.model.payload.FisherRankingResponse
import com.example.lib4gz.fisher.model.payload.FisherRoomResponse
import com.example.lib4gz.fisher.service.FisherGameService
import org.springframework.http.HttpStatus
import org.springframework.web.bind.annotation.DeleteMapping
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.RequestHeader
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RequestParam
import org.springframework.web.bind.annotation.ResponseStatus
import org.springframework.web.bind.annotation.RestController
import reactor.core.publisher.Flux
import reactor.core.publisher.Mono

/** A course's Tangerine Fisher rooms. The live connection is not here. */
@RestController
@RequestMapping("/v1/courses/{courseId}/games/tangerine-fisher")
class FisherGameController(
    private val fisherGameService: FisherGameService
) {

    @PostMapping("/rooms")
    @ResponseStatus(HttpStatus.CREATED)
    fun openRoom(
        @PathVariable courseId: String,
        @RequestBody request: FisherOpenRoomRequest,
        @RequestHeader(PZRequestHeader.USER_ID) userId: String
    ): Mono<FisherRoomResponse> {
        return fisherGameService.openRoom(courseId, userId, request)
    }

    @GetMapping("/rooms/open")
    fun openRoomOf(
        @PathVariable courseId: String,
        @RequestHeader(PZRequestHeader.USER_ID) userId: String
    ): Mono<FisherOpenRoomResponse> {
        return fisherGameService.openRoomOf(courseId, userId)
    }

    @GetMapping("/rooms/finished")
    fun listFinished(
        @PathVariable courseId: String,
        @RequestHeader(PZRequestHeader.USER_ID) userId: String
    ): Flux<FisherFinishedGameResponse> {
        return fisherGameService.listFinished(courseId, userId)
    }

    /**
     * The same list a page at a time, newest first. Chosen over the handler above whenever the
     * request names `limit`, even empty or not a number (then 20).
     */
    @GetMapping("/rooms/finished", params = ["limit"])
    fun pageFinished(
        @PathVariable courseId: String,
        @RequestParam(required = false) limit: String?,
        @RequestParam(required = false) cursor: String?,
        @RequestHeader(PZRequestHeader.USER_ID) userId: String
    ): Mono<CursorPage<FisherFinishedGameResponse>> {
        return fisherGameService.pageFinished(courseId, userId, limit, cursor)
    }

    @GetMapping("/rooms/{roomId}/ranking")
    fun ranking(
        @PathVariable courseId: String,
        @PathVariable roomId: String,
        @RequestHeader(PZRequestHeader.USER_ID) userId: String
    ): Mono<FisherRankingResponse> {
        return fisherGameService.ranking(courseId, roomId, userId)
    }

    @DeleteMapping("/rooms/{roomId}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    fun closeRoom(
        @PathVariable courseId: String,
        @PathVariable roomId: String,
        @RequestHeader(PZRequestHeader.USER_ID) userId: String
    ): Mono<Void> {
        return fisherGameService.closeRoom(courseId, roomId, userId)
    }
}
