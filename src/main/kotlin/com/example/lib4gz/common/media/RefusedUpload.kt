package com.example.lib4gz.common.media

/**
 * An upload the photo check refused. [message] is the sentence shown to the person; it names
 * only the name rule and the size, so a sender never learns which content check caught a file.
 */
class RefusedUpload(val reason: Reason, cause: Throwable? = null) : RuntimeException(reason.sentence, cause) {

    enum class Reason(val sentence: String) {
        NAME("Only photo files can be uploaded."),
        TOO_LARGE("That photo is too large."),
        PROGRAM(NOT_A_PHOTO),
        SCRIPT(NOT_A_PHOTO),
        NOT_JPEG(NOT_A_PHOTO),
        TOO_MANY_PIXELS(NOT_A_PHOTO),
        UNREADABLE(NOT_A_PHOTO),
    }
}

private const val NOT_A_PHOTO = "This file is not a photo. Only photos can be uploaded."
