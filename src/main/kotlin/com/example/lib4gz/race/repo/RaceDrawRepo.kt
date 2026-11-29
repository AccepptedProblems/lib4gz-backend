package com.example.lib4gz.race.repo

import com.example.lib4gz.common.utils.IdGenerator
import com.example.lib4gz.race.service.DrawOutcome
import com.example.lib4gz.race.service.RaceProperties.Item.Kind
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.stereotype.Repository

/**
 * Lucky Draw's two tables, in native SQL with no entity: `race_items`, what a person owns in a course
 * beyond the starters, and `race_draws`, one row per draw. Both are written only by a draw holding the
 * person's wallet lock in the course.
 */
@Repository
class RaceDrawRepo(private val jdbc: JdbcTemplate) {

    /** The ids the person has drawn in the course. The starters are never stored. */
    fun owned(userId: String, courseId: String): Set<String> = jdbc.queryForList(
        "SELECT item_id FROM race_items WHERE user_id = ? AND course_id = ?",
        String::class.java, userId, courseId
    ).toSet()

    /** True when the person has drawn [itemId] in the course. */
    fun owns(userId: String, courseId: String, itemId: String): Boolean = jdbc.queryForObject(
        "SELECT EXISTS (SELECT 1 FROM race_items WHERE user_id = ? AND course_id = ? AND item_id = ?)",
        Boolean::class.java, userId, courseId, itemId
    )!!

    /**
     * Grants [itemIds]. A plain insert: the draw never grants an item it read as owned under the lock,
     * so a duplicate key here is a fault and rolls the whole draw back.
     */
    fun grant(userId: String, courseId: String, itemIds: List<String>, nowMs: Long) {
        if (itemIds.isEmpty()) return
        jdbc.batchUpdate(
            "INSERT INTO race_items (user_id, course_id, item_id, created_at) VALUES (?, ?, ?, ?)",
            itemIds.map { arrayOf(userId, courseId, it, nowMs) }
        )
    }

    /** One `race_draws` row per outcome, with ids made in the order given. */
    fun record(userId: String, courseId: String, kind: Kind, outcomes: List<DrawOutcome>, nowMs: Long) {
        jdbc.batchUpdate(
            "INSERT INTO race_draws (id, user_id, course_id, kind, item_id, duplicate, refund, created_at) VALUES (?, ?, ?, ?, ?, ?, ?, ?)",
            outcomes.map { arrayOf(IdGenerator.generate("rdw"), userId, courseId, kind.wire, it.item.id, !it.isNew, it.refund, nowMs) }
        )
    }
}
