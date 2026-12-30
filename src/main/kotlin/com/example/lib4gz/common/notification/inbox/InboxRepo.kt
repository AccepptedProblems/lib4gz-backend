package com.example.lib4gz.common.notification.inbox

import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.module.kotlin.readValue
import jakarta.persistence.EntityManager
import org.springframework.stereotype.Repository

/** How long an announcement with no end date stays in the bell. */
const val ANNOUNCEMENT_LIFE_MS = 90L * 24 * 60 * 60 * 1000

/** Sort values of the last item of a page: the next page starts after it. */
data class InboxKey(val at: Long, val id: String)

/**
 * The bell of one person, in native SQL: `caller` is that person in every call. Every statement on
 * `notifications` or `notification_cursors` names the caller itself, so no id a request carries reaches
 * another person's line.
 */
@Repository
class InboxRepo(private val em: EntityManager, private val objectMapper: ObjectMapper) {

    /** The caller's lines and the announcements live for them, newest first by (at, id). [after] null means the first page. */
    fun findPage(caller: String, after: InboxKey?, now: Long, max: Int): List<InboxItemResponse> {
        // `\\:` is a colon Hibernate does not read as the start of a parameter.
        val sql = StringBuilder(
            "SELECT i.id, i.type, i.course_id, i.lesson_id, " +
                "(SELECT CAST(json_agg(json_build_object('id', u.id, 'name', u.name) ORDER BY p.place) AS text) " +
                "FROM unnest(i.actor_ids[1\\:2]) WITH ORDINALITY AS p(id, place) JOIN users u ON u.id = p.id) AS actors, " +
                "cardinality(i.actor_ids) AS actor_count, i.params, i.title, i.body, i.link, i.happened_at, i.is_read " +
                "FROM (" +
                "SELECT n.id, n.type, n.course_id, n.lesson_id, n.actor_ids, CAST(n.params AS text) AS params, " +
                "NULL AS title, NULL AS body, NULL AS link, n.updated_at AS happened_at, n.read_at IS NOT NULL AS is_read " +
                "FROM notifications n WHERE n.recipient_id = :caller " +
                "UNION ALL " +
                "SELECT a.id, NULL, NULL, NULL, CAST('{}' AS text[]), '{}', " +
                "a.title, a.body, a.link, a.publish_at, a.publish_at <= $SEEN_AT " +
                "FROM $LIVE_ANNOUNCEMENTS) i"
        )
        // Both sides compare in the collation of the id columns, the one ORDER BY sorts in.
        if (after != null) sql.append(" WHERE (i.happened_at, i.id) < (:afterAt, :afterId)")
        sql.append(" ORDER BY i.happened_at DESC, i.id DESC")

        val query = em.createNativeQuery(sql.toString())
            .setParameter("caller", caller)
            .setParameter("now", now)
            .setParameter("oldest", now - ANNOUNCEMENT_LIFE_MS)
            .setMaxResults(max)
        if (after != null) {
            query.setParameter("afterAt", after.at)
            query.setParameter("afterId", after.id)
        }
        return query.resultList.map { toItem(it as Array<*>) }
    }

    /** What arrived since the caller last opened the bell. */
    fun countUnseen(caller: String, now: Long): Long =
        (em.createNativeQuery(
            "SELECT (SELECT COUNT(*) FROM notifications n WHERE n.recipient_id = :caller " +
                "AND n.read_at IS NULL AND n.updated_at > $SEEN_AT) + " +
                "(SELECT COUNT(*) FROM $LIVE_ANNOUNCEMENTS AND a.publish_at > $SEEN_AT)"
        )
            .setParameter("caller", caller)
            .setParameter("now", now)
            .setParameter("oldest", now - ANNOUNCEMENT_LIFE_MS)
            .singleResult as Number).toLong()

    /** Needs a transaction, as the two marks below do. */
    fun markSeen(caller: String, now: Long) {
        em.createNativeQuery(
            "INSERT INTO notification_cursors (user_id, seen_at) VALUES (:caller, :now) " +
                "ON CONFLICT (user_id) DO UPDATE SET seen_at = EXCLUDED.seen_at"
        )
            .setParameter("caller", caller)
            .setParameter("now", now)
            .executeUpdate()
    }

    /** False when the caller has no such line. A line already read is left as it is. */
    fun markRead(caller: String, id: String, now: Long): Boolean {
        val changed = em.createNativeQuery(
            "UPDATE notifications SET read_at = :now WHERE id = :id AND recipient_id = :caller AND read_at IS NULL"
        )
            .setParameter("caller", caller)
            .setParameter("id", id)
            .setParameter("now", now)
            .executeUpdate()
        return changed > 0 || em.createNativeQuery("SELECT n.id FROM notifications n WHERE n.id = :id AND n.recipient_id = :caller")
            .setParameter("caller", caller)
            .setParameter("id", id)
            .resultList.isNotEmpty()
    }

    fun markAllRead(caller: String, now: Long) {
        em.createNativeQuery("UPDATE notifications SET read_at = :now WHERE recipient_id = :caller AND read_at IS NULL")
            .setParameter("caller", caller)
            .setParameter("now", now)
            .executeUpdate()
    }

    private fun toItem(row: Array<*>): InboxItemResponse {
        val type = row[1] as String?
        return InboxItemResponse(
            id = row[0] as String,
            kind = if (type == null) InboxItemKind.ANNOUNCEMENT else InboxItemKind.NOTIFICATION,
            type = type?.let(NotificationType::valueOf),
            courseId = row[2] as String?,
            lessonId = row[3] as String?,
            actors = (row[4] as String?)?.let { objectMapper.readValue<List<InboxActorResponse>>(it) }.orEmpty(),
            actorCount = (row[5] as Number).toInt(),
            params = objectMapper.readValue<Map<String, String>>(row[6] as String),
            title = row[7] as String?,
            body = row[8] as String?,
            link = row[9] as String?,
            at = (row[10] as Number).toLong(),
            read = row[11] as Boolean
        )
    }

    private companion object {
        /** When the caller last opened the bell, 0 for never. */
        const val SEEN_AT =
            "COALESCE((SELECT c.seen_at FROM notification_cursors c WHERE c.user_id = :caller), 0)"

        /** Ends inside its WHERE: a condition can follow with AND. */
        const val LIVE_ANNOUNCEMENTS = "announcements a WHERE a.publish_at <= :now AND a.publish_at >= :oldest " +
            "AND (a.expires_at IS NULL OR a.expires_at > :now) " +
            "AND (a.audience = 'ALL' OR (a.audience = 'TEACHERS' AND EXISTS " +
            "(SELECT 1 FROM user_global_roles r WHERE r.user_id = :caller AND r.role = 'TEACHER')))"
    }
}
