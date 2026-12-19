package com.example.lib4gz.courses.controller

import com.example.lib4gz.common.config.common.PZRequestHeader
import com.example.lib4gz.courses.model.payload.InviteAcceptResponse
import com.example.lib4gz.courses.model.payload.InviteLinkResponse
import com.example.lib4gz.courses.model.payload.InvitePreviewResponse
import com.example.lib4gz.courses.model.payload.InviteStandingResponse
import com.example.lib4gz.courses.service.InviteService
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestHeader
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RestController
import reactor.core.publisher.Mono

@RestController
@RequestMapping("/v1")
class InviteController(
    private val inviteService: InviteService
) {

    /** The course's one invite link, made or given a new life from now. Teachers of the course only. */
    @PostMapping("/courses/{courseId}/invite-link")
    fun copyLink(
        @PathVariable courseId: String,
        @RequestHeader(PZRequestHeader.USER_ID) userId: String
    ): Mono<InviteLinkResponse> {
        return inviteService.copyLink(courseId, userId)
    }

    /**
     * The course's title and teacher, for anyone holding the link. Public in `security.json`, so it
     * declares no user header.
     */
    @GetMapping("/invites/{token}")
    fun preview(@PathVariable token: String): Mono<InvitePreviewResponse> {
        return inviteService.preview(token)
    }

    @GetMapping("/invites/{token}/standing")
    fun standing(
        @PathVariable token: String,
        @RequestHeader(PZRequestHeader.USER_ID) userId: String
    ): Mono<InviteStandingResponse> {
        return inviteService.standing(token, userId)
    }

    @PostMapping("/invites/{token}/accept")
    fun accept(
        @PathVariable token: String,
        @RequestHeader(PZRequestHeader.USER_ID) userId: String
    ): Mono<InviteAcceptResponse> {
        return inviteService.accept(token, userId)
    }
}
