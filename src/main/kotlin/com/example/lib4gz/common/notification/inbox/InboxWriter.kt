package com.example.lib4gz.common.notification.inbox

import com.example.lib4gz.common.utils.IdGenerator
import com.fasterxml.jackson.databind.ObjectMapper
import jakarta.persistence.EntityManager
import org.slf4j.LoggerFactory
import org.springframework.stereotype.Component
import org.springframework.transaction.support.TransactionTemplate

/**
 * Writes the lines of the bell: one unread line per recipient and group, however many events it stands for.
 * Deletes a person's lines about a course they are no longer in.
 */
@Component
class InboxWriter(
    private val em: EntityManager,
    private val objectMapper: ObjectMapper,
    private val transactionTemplate: TransactionTemplate
) {
    private val log = LoggerFactory.getLogger(InboxWriter::class.java)

    /**
     * Best effort: a failure is logged, writes no line of [event], and is never thrown. Call it after the
     * action's own transaction has committed: inside it, a failure here would roll the action back.
     */
    fun write(event: InboxEvent) {
        try {
            // Sorted: two events for the same people lock their lines in one order, so neither deadlocks.
            val recipients = event.recipientIds.distinct().sorted()
                .filter { it != event.actorId && wants(it, event.type) }
            if (recipients.isEmpty()) return
            val params = objectMapper.writeValueAsString(event.params)
            transactionTemplate.execute { recipients.forEach { upsert(it, event, params) } }
        } catch (e: Exception) {
            log.error("Writing the {} notification failed", event.type, e)
        }
    }

    /**
     * Deletes every line [person] has about [courseId], read or not. Best effort as [write] is, and called
     * after the commit for the same reason.
     */
    fun deleteLinesOfCourse(person: String, courseId: String) {
        try {
            transactionTemplate.execute {
                em.createNativeQuery("DELETE FROM notifications WHERE recipient_id = :person AND course_id = :course")
                    .setParameter("person", person)
                    .setParameter("course", courseId)
                    .executeUpdate()
            }
        } catch (e: Exception) {
            log.error("Deleting a person's notifications about course {} failed", courseId, e)
        }
    }

    /** The mute check goes here: false when [recipient] has turned [type] off. */
    @Suppress("UNUSED_PARAMETER")
    private fun wants(recipient: String, type: NotificationType) = true

    private fun upsert(recipient: String, event: InboxEvent, params: String) {
        val query = em.createNativeQuery(if (event.actorId == null) UPSERT_FROM_APP else UPSERT_FROM_PERSON)
            .setParameter("id", IdGenerator.generate("ntf"))
            .setParameter("recipient", recipient)
            .setParameter("type", event.type.name)
            .setParameter("groupKey", "${event.type}:${event.groupId}")
            .setParameter("courseId", event.courseId)
            .setParameter("lessonId", event.lessonId)
            .setParameter("params", params)
            .setParameter("now", System.currentTimeMillis())
        if (event.actorId != null) query.setParameter("actor", event.actorId)
        query.executeUpdate()
    }

    private companion object {
        val UPSERT_FROM_PERSON = upsertSql("ARRAY[:actor]::text[]")
        val UPSERT_FROM_APP = upsertSql("'{}'")

        /** The update reads the line under its lock, so events that arrive at once each keep their actor. */
        fun upsertSql(actors: String) =
            "INSERT INTO notifications (id, recipient_id, type, group_key, course_id, lesson_id, " +
                "actor_ids, params, created_at, updated_at) " +
                "VALUES (:id, :recipient, :type, :groupKey, :courseId, :lessonId, " +
                "$actors, CAST(:params AS jsonb), :now, :now) " +
                "ON CONFLICT (recipient_id, group_key) WHERE read_at IS NULL DO UPDATE SET " +
                "actor_ids = EXCLUDED.actor_ids || array_remove(notifications.actor_ids, EXCLUDED.actor_ids[1]), " +
                "params = EXCLUDED.params, " +
                "updated_at = EXCLUDED.updated_at"
    }
}
