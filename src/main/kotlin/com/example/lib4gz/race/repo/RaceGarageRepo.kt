package com.example.lib4gz.race.repo

import com.example.lib4gz.race.model.payload.RaceLook
import com.example.lib4gz.race.service.DrawCounters
import com.example.lib4gz.race.service.RaceProperties.Item.Kind
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.jdbc.core.RowCallbackHandler
import org.springframework.jdbc.core.RowMapper
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate
import org.springframework.stereotype.Repository

/**
 * `race_garages`: what the kart keeps per person and course apart from gold, in native SQL with no
 * entity: the look (null is the game's default) and each tab's two counts towards Lucky Draw's guarantees.
 */
@Repository
class RaceGarageRepo(private val jdbc: JdbcTemplate) {

    private val named = NamedParameterJdbcTemplate(jdbc)

    /** The person's look in the course, or null without a row or with a null look. */
    fun look(userId: String, courseId: String): RaceLook? = jdbc.query(
        "SELECT $LOOK_COLUMNS FROM race_garages WHERE user_id = ? AND course_id = ?",
        LOOK, userId, courseId
    ).singleOrNull()

    /** The saved looks of [userIds] in the course, in one query. A person with no look is absent. */
    fun looks(courseId: String, userIds: Collection<String>): Map<String, RaceLook> {
        if (userIds.isEmpty()) return emptyMap()
        val byUser = mutableMapOf<String, RaceLook>()
        named.query(
            "SELECT user_id, $LOOK_COLUMNS FROM race_garages WHERE course_id = :courseId AND user_id IN (:userIds)",
            mapOf("courseId" to courseId, "userIds" to userIds),
            RowCallbackHandler { rs -> LOOK.mapRow(rs, 0)?.let { byUser[rs.getString("user_id")] = it } }
        )
        return byUser
    }

    /**
     * Saves the look in one statement: inserts the row, or changes its `look` and `updated_at` alone
     * and leaves every other column as it is. Returns the look as stored.
     */
    fun saveLook(userId: String, courseId: String, look: RaceLook, nowMs: Long): RaceLook = jdbc.query(
        "INSERT INTO race_garages (user_id, course_id, look, updated_at) " +
            "VALUES (?, ?, jsonb_build_object('characterId', CAST(? AS text), 'kartId', CAST(? AS text)), ?) " +
            "ON CONFLICT (user_id, course_id) DO UPDATE SET look = EXCLUDED.look, updated_at = EXCLUDED.updated_at " +
            "RETURNING $LOOK_COLUMNS",
        LOOK, userId, courseId, look.characterId, look.kartId, nowMs
    ).single()!!

    /**
     * Creates the person's row in the course when missing, with the default look and every count at 0,
     * and changes nothing in a row that exists. A draw calls it holding the wallet lock.
     */
    fun create(userId: String, courseId: String, nowMs: Long) {
        jdbc.update(
            "INSERT INTO race_garages (user_id, course_id, look, updated_at) VALUES (?, ?, NULL, ?) " +
                "ON CONFLICT (user_id, course_id) DO NOTHING",
            userId, courseId, nowMs
        )
    }

    /**
     * The two counts of the [kind] tab, 0 and 0 without a row. Read and written only by a draw holding
     * the person's wallet lock in the course, so a plain read sees the last draw's write.
     */
    fun counters(userId: String, courseId: String, kind: Kind): DrawCounters = jdbc.query(
        "SELECT ${sinceRare(kind)} AS since_rare, ${sinceLegendary(kind)} AS since_legendary " +
            "FROM race_garages WHERE user_id = ? AND course_id = ?",
        COUNTERS, userId, courseId
    ).singleOrNull() ?: DrawCounters()

    /** The counts of both tabs, read without a lock, 0 where there is no row. */
    fun allCounters(userId: String, courseId: String): Map<Kind, DrawCounters> =
        Kind.entries.associateWith { counters(userId, courseId, it) }

    /**
     * Writes the [kind] tab's two counts alone: the look, `updated_at` and the other tab's counts stay
     * as they are, so a look saved at the same moment is kept. Call it holding the wallet lock, on a row
     * [create] made sure of.
     */
    fun saveCounters(userId: String, courseId: String, kind: Kind, counters: DrawCounters) {
        val changed = jdbc.update(
            "UPDATE race_garages SET ${sinceRare(kind)} = ?, ${sinceLegendary(kind)} = ? WHERE user_id = ? AND course_id = ?",
            counters.sinceRare, counters.sinceLegendary, userId, courseId
        )
        check(changed == 1) { "No race_garages row to write the counts to" }
    }

    private companion object {
        // Column names from the enum alone, never from a request.
        fun sinceRare(kind: Kind) = "${kind.wire}_since_rare"
        fun sinceLegendary(kind: Kind) = "${kind.wire}_since_legendary"

        val COUNTERS = RowMapper { rs, _ -> DrawCounters(rs.getInt("since_rare"), rs.getInt("since_legendary")) }

        const val LOOK_COLUMNS = "look ->> 'characterId' AS character_id, look ->> 'kartId' AS kart_id"

        /** Null for a null look, or one missing either id. */
        val LOOK = RowMapper<RaceLook?> { rs, _ ->
            val characterId = rs.getString("character_id")
            val kartId = rs.getString("kart_id")
            if (characterId != null && kartId != null) RaceLook(characterId, kartId) else null
        }
    }
}
