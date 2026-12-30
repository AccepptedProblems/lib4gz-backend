package com.example.lib4gz.admin.repo

import com.example.lib4gz.admin.model.AnnouncementResponse
import com.example.lib4gz.admin.model.AnnouncementState
import com.example.lib4gz.admin.model.Audience
import com.example.lib4gz.common.notification.inbox.ANNOUNCEMENT_LIFE_MS
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate
import org.springframework.stereotype.Repository

data class NewAnnouncement(
    val id: String,
    val audience: Audience,
    val title: String,
    val body: String,
    val link: String?,
    val publishAt: Long,
    val expiresAt: Long?
)

data class AnnouncementKey(val publishAt: Long, val id: String)

@Repository
class AnnouncementRepo(private val jdbc: NamedParameterJdbcTemplate) {

    fun insert(new: NewAnnouncement) {
        jdbc.update(
            "INSERT INTO announcements (id, audience, title, body, link, publish_at, expires_at) " +
                "VALUES (:id, :audience, :title, :body, :link, :publishAt, :expiresAt)",
            MapSqlParameterSource("id", new.id)
                .addValue("audience", new.audience.name)
                .addValue("title", new.title)
                .addValue("body", new.body)
                .addValue("link", new.link)
                .addValue("publishAt", new.publishAt)
                .addValue("expiresAt", new.expiresAt)
        )
    }

    /** False when it had ended already. One still scheduled never appears. */
    fun end(id: String, now: Long): Boolean =
        jdbc.update(
            "UPDATE announcements SET expires_at = :now WHERE id = :id AND (expires_at IS NULL OR expires_at > :now) " +
                "AND publish_at >= :oldest",
            mapOf("id" to id, "now" to now, "oldest" to now - ANNOUNCEMENT_LIFE_MS)
        ) > 0

    fun findOne(id: String, now: Long): AnnouncementResponse? =
        query("WHERE id = :id", MapSqlParameterSource("id", id), now).firstOrNull()

    fun findPage(after: AnnouncementKey?, now: Long, max: Int): List<AnnouncementResponse> {
        val params = MapSqlParameterSource("max", max)
        if (after != null) params.addValue("afterAt", after.publishAt).addValue("afterId", after.id)
        val from = if (after == null) "" else "WHERE (publish_at, id) < (:afterAt, :afterId) "
        return query(from + "ORDER BY publish_at DESC, id DESC LIMIT :max", params, now)
    }

    private fun query(rest: String, params: MapSqlParameterSource, now: Long): List<AnnouncementResponse> =
        jdbc.query("SELECT id, audience, title, body, link, publish_at, expires_at FROM announcements $rest", params) { row, _ ->
            val publishAt = row.getLong("publish_at")
            val expiresAt = row.longOrNull("expires_at")
            AnnouncementResponse(
                id = row.getString("id"),
                audience = Audience.valueOf(row.getString("audience")),
                title = row.getString("title"),
                body = row.getString("body"),
                link = row.getString("link"),
                publishAt = publishAt,
                expiresAt = expiresAt,
                state = when {
                    expiresAt != null && expiresAt <= now -> AnnouncementState.ENDED
                    publishAt < now - ANNOUNCEMENT_LIFE_MS -> AnnouncementState.ENDED
                    publishAt > now -> AnnouncementState.SCHEDULED
                    else -> AnnouncementState.LIVE
                }
            )
        }
}
