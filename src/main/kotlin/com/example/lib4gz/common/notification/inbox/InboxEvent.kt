package com.example.lib4gz.common.notification.inbox

/**
 * Something that happened, and who is told. [actorId] is the person who did it, null for the app itself.
 * A person's unread lines of one [type] and [groupId] are one line. [params] holds the titles as they are now.
 */
data class InboxEvent(
    val type: NotificationType,
    val recipientIds: Collection<String>,
    val actorId: String?,
    val courseId: String?,
    val lessonId: String?,
    val groupId: String,
    val params: Map<String, String>
)
