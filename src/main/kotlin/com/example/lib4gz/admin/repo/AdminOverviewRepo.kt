package com.example.lib4gz.admin.repo

import com.example.lib4gz.admin.model.DayCount
import com.example.lib4gz.admin.model.TeacherCounts
import com.example.lib4gz.admin.model.UserCounts
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate
import org.springframework.stereotype.Repository
import java.time.LocalDate

@Repository
class AdminOverviewRepo(private val jdbc: NamedParameterJdbcTemplate) {

    fun userCounts(since7: LocalDate, since30: LocalDate, start7: Long, start30: Long): UserCounts =
        jdbc.queryForObject(
            "SELECT COUNT(*) AS total, COUNT(*) FILTER (WHERE a.last_day >= :since7) AS active7, " +
                "COUNT(a.last_day) AS active30, COUNT(*) FILTER (WHERE u.created_at >= :start7) AS new7, " +
                "COUNT(*) FILTER (WHERE u.created_at >= :start30) AS new30, " +
                "COUNT(*) FILTER (WHERE u.status = 'BANNED') AS blocked " +
                "FROM users u LEFT JOIN $LAST_DAYS a ON a.user_id = u.id WHERE u.deleted_at IS NULL",
            mapOf("since7" to since7, "since30" to since30, "start7" to start7, "start30" to start30)
        ) { row, _ ->
            UserCounts(
                row.getLong("total"), row.getLong("active7"), row.getLong("active30"),
                row.getLong("new7"), row.getLong("new30"), row.getLong("blocked")
            )
        }!!

    fun teacherCounts(since7: LocalDate, since30: LocalDate): TeacherCounts =
        jdbc.queryForObject(
            "SELECT COUNT(*) AS total, COUNT(*) FILTER (WHERE t.last_day >= :since7) AS active7, " +
                "COUNT(*) FILTER (WHERE t.last_day >= :since30) AS active30, COUNT(*) FILTER (WHERE t.has_course) AS with_course " +
                "FROM (SELECT (SELECT MAX(d.day) FROM user_activity_days d WHERE d.user_id = u.id) AS last_day, " +
                "EXISTS (SELECT 1 FROM courses c WHERE c.created_by = u.id AND c.deleted_at IS NULL) AS has_course " +
                "FROM users u WHERE u.deleted_at IS NULL " +
                "AND u.id IN (SELECT r.user_id FROM user_global_roles r WHERE r.role = 'TEACHER')) t",
            mapOf("since7" to since7, "since30" to since30)
        ) { row, _ ->
            TeacherCounts(row.getLong("total"), row.getLong("active7"), row.getLong("active30"), row.getLong("with_course"))
        }!!

    fun courseCount(): Long =
        jdbc.queryForObject("SELECT COUNT(*) FROM courses WHERE deleted_at IS NULL", emptyMap<String, Any>(), Long::class.java)!!

    /** One row for each day from [since] to [today], the days nobody came included. */
    fun daily(since: LocalDate, today: LocalDate, start: Long, zone: String): List<DayCount> =
        jdbc.query(
            "SELECT g.day, COALESCE(a.people, 0) AS active, COALESCE(j.people, 0) AS joined " +
                "FROM (SELECT CAST(generate_series(CAST(:since AS timestamp), CAST(:today AS timestamp), INTERVAL '1 day') AS date) AS day) g " +
                "LEFT JOIN (SELECT d.day, COUNT(*) AS people FROM user_activity_days d WHERE d.day >= :since GROUP BY d.day) a ON a.day = g.day " +
                "LEFT JOIN (SELECT CAST(to_timestamp(u.created_at / 1000.0) AT TIME ZONE :zone AS date) AS day, COUNT(*) AS people " +
                "FROM users u WHERE u.deleted_at IS NULL AND u.created_at >= :start GROUP BY 1) j ON j.day = g.day ORDER BY g.day",
            mapOf("since" to since, "today" to today, "start" to start, "zone" to zone)
        ) { row, _ -> DayCount(row.getObject("day", LocalDate::class.java), row.getLong("active"), row.getLong("joined")) }

    fun recordedFrom(): LocalDate? =
        jdbc.query(
            "SELECT day FROM user_activity_days WHERE NOT recovered ORDER BY day LIMIT 1", emptyMap<String, Any>()
        ) { row, _ -> row.getObject("day", LocalDate::class.java) }.firstOrNull()

    private companion object {
        const val LAST_DAYS =
            "(SELECT d.user_id, MAX(d.day) AS last_day FROM user_activity_days d WHERE d.day >= :since30 GROUP BY d.user_id)"
    }
}
