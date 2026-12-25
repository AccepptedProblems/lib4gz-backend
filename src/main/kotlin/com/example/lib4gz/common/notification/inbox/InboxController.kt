package com.example.lib4gz.common.notification.inbox

import com.example.lib4gz.common.config.common.PZRequestHeader
import com.example.lib4gz.common.paging.CursorPage
import org.springframework.http.HttpStatus
import org.springframework.web.bind.annotation.*
import reactor.core.publisher.Mono

/** The bell. Every call acts on the caller's own lines; none takes a person's id. */
@RestController
@RequestMapping("/v1/notifications")
class InboxController(private val inboxService: InboxService) {

    /** The caller's lines and the live announcements, newest first. A missing or non-numeric `limit` gives 20. */
    @GetMapping
    fun page(
        @RequestParam(required = false) limit: String?,
        @RequestParam(required = false) cursor: String?,
        @RequestHeader(PZRequestHeader.USER_ID) userId: String
    ): Mono<CursorPage<InboxItemResponse>> = inboxService.page(userId, limit, cursor)

    /** What arrived since the caller last opened the bell. */
    @GetMapping("/unseen-count")
    fun unseenCount(@RequestHeader(PZRequestHeader.USER_ID) userId: String): Mono<UnseenCountResponse> =
        inboxService.unseenCount(userId)

    /** The caller opened the bell. */
    @PostMapping("/seen")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    fun markSeen(@RequestHeader(PZRequestHeader.USER_ID) userId: String): Mono<Void> = inboxService.markSeen(userId)

    /** An announcement has no read state: its id answers 404. */
    @PostMapping("/{id}/read")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    fun markRead(@PathVariable id: String, @RequestHeader(PZRequestHeader.USER_ID) userId: String): Mono<Void> =
        inboxService.markRead(userId, id)

    @PostMapping("/read-all")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    fun markAllRead(@RequestHeader(PZRequestHeader.USER_ID) userId: String): Mono<Void> = inboxService.markAllRead(userId)
}
