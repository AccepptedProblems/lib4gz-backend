package com.example.lib4gz.common.notification.inbox

/** What a line of the bell is about. `notifications_type_check` lists the same names: a new one needs a migration. */
enum class NotificationType {
    ENROLLMENT_REQUESTED,
    ENROLLMENT_APPROVED,
    SUBMISSION_HANDED_IN,
    SUBMISSION_APPROVED,
    REVISION_REQUESTED,
    ANSWERS_REVIEWED,
    LESSON_REVIEWED,

    /** Nothing produces it yet. */
    BILL_DUE,

    BOARD_NOTE_COMMENTED,

    BOARD_COMMENT_REPLIED,

    BOARD_MENTIONED
}
