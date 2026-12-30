package com.example.lib4gz.admin.repo

import com.example.lib4gz.admin.model.AdminUserResponse
import com.example.lib4gz.admin.model.CreatedCourseResponse
import com.example.lib4gz.admin.model.JoinedCourseResponse
import com.example.lib4gz.admin.model.PeopleFilter
import com.example.lib4gz.auth.model.entity.UserRole
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate
import org.springframework.stereotype.Repository
import java.sql.ResultSet
import java.time.LocalDate

data class PersonKey(val createdAt: Long, val id: String)

data class PersonFlags(val emailVerified: Boolean, val googleConnected: Boolean)

@Repository
class AdminPeopleRepo(private val jdbc: NamedParameterJdbcTemplate) {

    fun findPage(
        teachersOnly: Boolean,
        filter: PeopleFilter,
        searchPattern: String?,
        after: PersonKey?,
        today: LocalDate,
        max: Int
    ): List<AdminUserResponse> {
        val where = StringBuilder("u.deleted_at IS NULL")
        val params = MapSqlParameterSource("max", max)
            .addValue("since7", today.minusDays(6))
            .addValue("since30", today.minusDays(29))
        if (teachersOnly) where.append(" AND $IS_TEACHER")
        when (filter) {
            PeopleFilter.ALL -> {}
            PeopleFilter.ACTIVE_7 -> where.append(" AND EXISTS ($DAYS_OF_USER AND d.day >= :since7)")
            PeopleFilter.ACTIVE_30 -> where.append(" AND EXISTS ($DAYS_OF_USER AND d.day >= :since30)")
            PeopleFilter.INACTIVE_30 -> where.append(" AND NOT EXISTS ($DAYS_OF_USER AND d.day >= :since30)")
            PeopleFilter.BLOCKED -> where.append(" AND u.status = 'BANNED'")
            PeopleFilter.NO_COURSE ->
                where.append(" AND NOT EXISTS (SELECT 1 FROM courses c WHERE c.created_by = u.id AND c.deleted_at IS NULL)")
        }
        if (searchPattern != null) {
            where.append(
                " AND (LOWER(u.name) LIKE LOWER(:pattern) ESCAPE '!' OR LOWER(u.username) LIKE LOWER(:pattern) ESCAPE '!' " +
                    "OR LOWER(u.email) LIKE LOWER(:pattern) ESCAPE '!')"
            )
            params.addValue("pattern", searchPattern)
        }
        if (after != null) {
            where.append(" AND (u.created_at, u.id) < (:afterCreatedAt, :afterId)")
            params.addValue("afterCreatedAt", after.createdAt).addValue("afterId", after.id)
        }
        return jdbc.query(
            personRows("SELECT * FROM users u WHERE $where ORDER BY u.created_at DESC, u.id DESC LIMIT :max") +
                " ORDER BY p.created_at DESC, p.id DESC",
            params
        ) { row, _ -> toPerson(row) }
    }

    fun findOne(id: String): AdminUserResponse? =
        jdbc.query(personRows("SELECT * FROM users u WHERE u.id = :id AND u.deleted_at IS NULL"), mapOf("id" to id)) { row, _ ->
            toPerson(row)
        }.firstOrNull()

    fun flagsOf(id: String): PersonFlags =
        jdbc.query("SELECT email_verified, google_id IS NOT NULL AS google FROM users WHERE id = :id", mapOf("id" to id)) { row, _ ->
            PersonFlags(row.getBoolean("email_verified"), row.getBoolean("google"))
        }.first()

    fun activeDays(id: String, since: LocalDate): List<LocalDate> =
        jdbc.query(
            "SELECT day FROM user_activity_days WHERE user_id = :id AND day >= :since ORDER BY day",
            mapOf("id" to id, "since" to since)
        ) { row, _ -> row.getObject("day", LocalDate::class.java) }

    fun createdCourses(id: String): List<CreatedCourseResponse> =
        jdbc.query(
            "SELECT c.id, c.title, c.visibility, c.created_at, " +
                "(SELECT COUNT(*) FROM enrollments e WHERE e.course_id = c.id AND $IS_STUDENT) AS students, " +
                "(SELECT COUNT(*) FROM lessons l JOIN modules m ON m.id = l.module_id " +
                "WHERE m.course_id = c.id AND m.deleted_at IS NULL AND l.deleted_at IS NULL) AS lessons " +
                "FROM courses c WHERE c.created_by = :id AND c.deleted_at IS NULL " +
                "ORDER BY c.created_at DESC, c.id DESC LIMIT $MAX_COURSES",
            mapOf("id" to id)
        ) { row, _ ->
            CreatedCourseResponse(
                row.getString("id"), row.getString("title"), row.getString("visibility"),
                row.getLong("students"), row.getLong("lessons"), row.getLong("created_at")
            )
        }

    /** Courses someone else created, whatever the state of the request. */
    fun joinedCourses(id: String): List<JoinedCourseResponse> =
        jdbc.query(
            "SELECT c.id, c.title, e.role, e.status, e.created_at, e.last_visited_at " +
                "FROM enrollments e JOIN courses c ON c.id = e.course_id " +
                "WHERE e.user_id = :id AND c.created_by <> :id AND c.deleted_at IS NULL " +
                "ORDER BY e.created_at DESC, e.id DESC LIMIT $MAX_COURSES",
            mapOf("id" to id)
        ) { row, _ ->
            JoinedCourseResponse(
                row.getString("id"), row.getString("title"), row.getString("role"), row.getString("status"),
                row.getLong("created_at"), row.longOrNull("last_visited_at")
            )
        }

    /** The figures are worked out for the rows of [people] alone, after its LIMIT. */
    private fun personRows(people: String) =
        "SELECT p.id, p.name, p.username, p.email, p.avatar_url, p.status, p.created_at, " +
            "(SELECT string_agg(DISTINCT r.role, ',') FROM user_global_roles r WHERE r.user_id = p.id) AS roles, " +
            "(SELECT MAX(d.day) FROM user_activity_days d WHERE d.user_id = p.id) AS last_active_day, " +
            "(SELECT COUNT(*) FROM enrollments e JOIN courses c ON c.id = e.course_id " +
            "WHERE e.user_id = p.id AND e.status = 'ACTIVE' AND c.created_by <> p.id AND c.deleted_at IS NULL) AS courses_joined, " +
            "o.courses_created, o.last_course_at, " +
            "(SELECT COUNT(DISTINCT e.user_id) FROM courses c JOIN enrollments e ON e.course_id = c.id " +
            "WHERE c.created_by = p.id AND c.deleted_at IS NULL AND $IS_STUDENT) AS students " +
            "FROM ($people) p CROSS JOIN LATERAL (SELECT COUNT(*) AS courses_created, MAX(c.created_at) AS last_course_at " +
            "FROM courses c WHERE c.created_by = p.id AND c.deleted_at IS NULL) o"

    private fun toPerson(row: ResultSet) = AdminUserResponse(
        id = row.getString("id"),
        name = row.getString("name").ifBlank { row.getString("username") },
        username = row.getString("username"),
        email = row.getString("email"),
        avatarUrl = row.getString("avatar_url"),
        roles = row.getString("roles")?.split(',')?.map(UserRole::valueOf).orEmpty(),
        blocked = row.getString("status") == "BANNED",
        joinedAt = row.getLong("created_at"),
        lastActiveDay = row.getObject("last_active_day", LocalDate::class.java),
        coursesJoined = row.getLong("courses_joined"),
        coursesCreated = row.getLong("courses_created"),
        students = row.getLong("students"),
        lastCourseAt = row.longOrNull("last_course_at")
    )

    private companion object {
        const val MAX_COURSES = 100
        const val IS_TEACHER = "EXISTS (SELECT 1 FROM user_global_roles r WHERE r.user_id = u.id AND r.role = 'TEACHER')"
        const val IS_STUDENT = "e.status = 'ACTIVE' AND e.role = 'LEARNER'"
        const val DAYS_OF_USER = "SELECT 1 FROM user_activity_days d WHERE d.user_id = u.id"
    }
}

fun ResultSet.longOrNull(column: String): Long? = getLong(column).takeUnless { wasNull() }
