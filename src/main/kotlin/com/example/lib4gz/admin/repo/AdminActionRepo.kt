package com.example.lib4gz.admin.repo

import com.example.lib4gz.admin.model.AdminAction
import com.example.lib4gz.admin.model.AdminActionResponse
import com.example.lib4gz.common.utils.IdGenerator
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate
import org.springframework.stereotype.Repository

data class ActionKey(val at: Long, val id: String)

@Repository
class AdminActionRepo(private val jdbc: NamedParameterJdbcTemplate) {

    /** Call it in the transaction of the change it tells about. */
    fun add(adminId: String, action: AdminAction, targetUserId: String? = null, detail: String? = null) {
        jdbc.update(
            "INSERT INTO admin_actions (id, admin_id, action, target_user_id, detail, created_at) " +
                "VALUES (:id, :adminId, :action, :target, :detail, :now)",
            MapSqlParameterSource("id", IdGenerator.generate("act"))
                .addValue("adminId", adminId)
                .addValue("action", action.name)
                .addValue("target", targetUserId)
                .addValue("detail", detail)
                .addValue("now", System.currentTimeMillis())
        )
    }

    fun findPage(after: ActionKey?, max: Int): List<AdminActionResponse> {
        val params = MapSqlParameterSource("max", max)
        val from = if (after == null) "" else "WHERE (h.created_at, h.id) < (:afterAt, :afterId) "
        if (after != null) params.addValue("afterAt", after.at).addValue("afterId", after.id)
        return jdbc.query(
            "SELECT h.id, h.action, h.admin_id, h.target_user_id, h.detail, h.created_at, " +
                "COALESCE(NULLIF(TRIM(a.name), ''), a.username) AS admin_name, " +
                "COALESCE(NULLIF(TRIM(t.name), ''), t.username) AS target_name " +
                "FROM admin_actions h JOIN users a ON a.id = h.admin_id LEFT JOIN users t ON t.id = h.target_user_id " +
                from + "ORDER BY h.created_at DESC, h.id DESC LIMIT :max",
            params
        ) { row, _ ->
            AdminActionResponse(
                id = row.getString("id"),
                action = AdminAction.valueOf(row.getString("action")),
                adminId = row.getString("admin_id"),
                adminName = row.getString("admin_name"),
                targetUserId = row.getString("target_user_id"),
                targetName = row.getString("target_name"),
                detail = row.getString("detail"),
                at = row.getLong("created_at")
            )
        }
    }
}
