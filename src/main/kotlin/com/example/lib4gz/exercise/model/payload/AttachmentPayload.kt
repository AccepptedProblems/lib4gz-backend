package com.example.lib4gz.exercise.model.payload

import com.example.lib4gz.exercise.model.entity.AttachmentKind

/** A READY attachment. [url] is a view link that works until [urlExpiresAt] (epoch milliseconds). */
data class AttachmentResponse(
    val id: String,
    val kind: AttachmentKind,
    val contentType: String,
    val sizeBytes: Long,
    val url: String,
    val urlExpiresAt: Long,
    val createdAt: Long
)

/** The answer to an upload: the caller's submission, created by the upload when it had none. */
data class UploadAttachmentResponse(
    val submissionId: String,
    val attachment: AttachmentResponse
)
