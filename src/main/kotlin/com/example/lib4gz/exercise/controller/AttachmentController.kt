package com.example.lib4gz.exercise.controller

import com.example.lib4gz.common.config.common.PZRequestHeader
import com.example.lib4gz.exercise.model.payload.UploadAttachmentResponse
import com.example.lib4gz.exercise.service.AttachmentService
import org.springframework.http.HttpStatus
import org.springframework.web.bind.annotation.*
import org.springframework.web.multipart.MultipartFile
import reactor.core.publisher.Mono

@RestController
@RequestMapping("/v1")
class AttachmentController(
    private val attachmentService: AttachmentService
) {

    /**
     * One part named `file`. Its content type is never read, and its name only for the name rule. The
     * part waits in a temporary file until the photo check reads it; Spring removes that file once the
     * answer is sent. No `consumes`: a request that is not a form must reach the 400 for a missing part.
     */
    @PostMapping("/exercises/{exerciseId}/attachments")
    @ResponseStatus(HttpStatus.CREATED)
    fun upload(
        @PathVariable exerciseId: String,
        @RequestPart("file") file: MultipartFile,
        @RequestHeader(PZRequestHeader.USER_ID) userId: String
    ): Mono<UploadAttachmentResponse> {
        return attachmentService.upload(exerciseId, userId, file)
    }

    @DeleteMapping("/attachments/{attachmentId}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    fun remove(
        @PathVariable attachmentId: String,
        @RequestHeader(PZRequestHeader.USER_ID) userId: String
    ): Mono<Void> {
        return attachmentService.remove(attachmentId, userId)
    }
}
