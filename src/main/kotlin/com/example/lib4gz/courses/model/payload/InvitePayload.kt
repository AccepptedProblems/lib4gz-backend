package com.example.lib4gz.courses.model.payload

/** The secret part of the course's invite link. The web app builds the page address from it. */
data class InviteLinkResponse(
    val token: String
)

/** What anyone holding a live link may read, signed in or not. Nothing else leaves the preview. */
data class InvitePreviewResponse(
    val courseTitle: String,
    val teacherName: String
)

/** The caller's place in the link's course. [courseId] is set only for [InviteStanding.ACTIVE]. */
data class InviteStandingResponse(
    val standing: InviteStanding,
    val courseId: String?
)

data class InviteAcceptResponse(
    val courseId: String
)

enum class InviteStanding {
    NEW,
    PENDING,
    ACTIVE,
    REJECTED,
    INACTIVE
}
