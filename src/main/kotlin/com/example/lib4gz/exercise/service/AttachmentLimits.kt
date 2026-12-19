package com.example.lib4gz.exercise.service

import java.time.Duration

/** The photo limits on the server. The web app keeps its own in `src/app/shared/utils/attachment-limits.ts`. */
object AttachmentLimits {
    /** PENDING and READY photos on one submission. */
    const val MAX_PER_SUBMISSION = 5

    /** The largest file received: `spring.servlet.multipart.max-file-size: 3MB` is the same number. */
    const val MAX_BYTES = 3 * 1024 * 1024

    /** Longest side, in pixels, of a picture the server decodes. */
    const val MAX_SIDE = 2_560

    /** Quality of the JPEG the server writes. */
    const val JPEG_QUALITY = 0.85f

    /** Photo checks running at once. Each holds about 35 MB of heap for a 2,560 px picture. */
    const val PHOTO_CHECKS = 2

    /** Uploads waiting for a photo check; one more is refused as busy. */
    const val PHOTO_CHECKS_WAITING = 8

    /** How long a view link works. */
    val VIEW_LINK_TTL: Duration = Duration.ofHours(6)

    /** A PENDING row older than this is left from a crash and swept. */
    val PENDING_TTL: Duration = Duration.ofHours(1)
}
