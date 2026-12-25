package com.example.lib4gz.common.notification.inbox

enum class InboxItemKind { NOTIFICATION, ANNOUNCEMENT }

/** One person behind a line. */
data class InboxActorResponse(val id: String, val name: String)

/**
 * One line of the bell. A notification has [type], ids and [params], and the web app words it; an announcement
 * has [title], [body] and [link]. [actors] holds the two newest people of [actorCount]; 0 means the app itself.
 */
data class InboxItemResponse(
    val id: String,
    val kind: InboxItemKind,
    val type: NotificationType?,
    val courseId: String?,
    val lessonId: String?,
    val actors: List<InboxActorResponse>,
    val actorCount: Int,
    val params: Map<String, String>,
    val title: String?,
    val body: String?,
    val link: String?,
    val at: Long,
    val read: Boolean
)

data class UnseenCountResponse(val count: Long)
