package com.example.lib4gz.courses.controller

import com.example.lib4gz.common.config.common.PZRequestHeader
import com.example.lib4gz.courses.model.payload.CreateOutlineRequest
import com.example.lib4gz.courses.model.payload.OutlineResponse
import com.example.lib4gz.courses.service.OutlineService
import org.springframework.http.HttpStatus
import org.springframework.web.bind.annotation.*
import reactor.core.publisher.Mono

@RestController
@RequestMapping("/v1")
class OutlineController(
    private val outlineService: OutlineService
) {

    /**
     * Adds many modules and lessons at once, all or none. A title the course already has is not added
     * again: a module's new lessons join the one there. All repeats is a 201 with zeros.
     */
    @PostMapping("/courses/{courseId}/outline")
    @ResponseStatus(HttpStatus.CREATED)
    fun createOutline(
        @PathVariable courseId: String,
        @RequestBody request: CreateOutlineRequest,
        @RequestHeader(PZRequestHeader.USER_ID) userId: String
    ): Mono<OutlineResponse> {
        return outlineService.createOutline(courseId, userId, request)
    }
}
