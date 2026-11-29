package com.example.lib4gz.race.repo

import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.stereotype.Repository
import org.springframework.transaction.support.TransactionSynchronizationManager

/**
 * Lightning Kart's rows of `game_wallets`: one balance per person, per course, per game, in native
 * SQL with no entity. Every call runs inside the caller's transaction (the JPA transaction shares its
 * connection with this [JdbcTemplate]).
 */
@Repository
class RaceWalletRepo(private val jdbc: JdbcTemplate) {

    /**
     * Creates the wallet row when missing, then locks it until the transaction ends, and returns its
     * balance. Take this lock before any race row in the same transaction.
     */
    fun lock(userId: String, courseId: String, nowMs: Long): Int {
        check(TransactionSynchronizationManager.isActualTransactionActive()) {
            "The wallet lock needs a transaction: without one it is released at once"
        }
        jdbc.update(
            "INSERT INTO game_wallets (user_id, course_id, game, gold, updated_at) VALUES (?, ?, ?, 0, ?) " +
                "ON CONFLICT (user_id, course_id, game) DO NOTHING",
            userId, courseId, GAME, nowMs
        )
        return jdbc.queryForObject(
            "SELECT gold FROM game_wallets WHERE user_id = ? AND course_id = ? AND game = ? FOR UPDATE",
            Int::class.java, userId, courseId, GAME
        )!!
    }

    /** Adds [gold] to the balance; a draw passes a negative amount. Call it only on a row this transaction locked with [lock]. */
    fun add(userId: String, courseId: String, gold: Int, nowMs: Long) {
        jdbc.update(
            "UPDATE game_wallets SET gold = gold + ?, updated_at = ? WHERE user_id = ? AND course_id = ? AND game = ?",
            gold, nowMs, userId, courseId, GAME
        )
    }

    /** The balance, read without a lock, or null when the person has no row in the course. */
    fun balance(userId: String, courseId: String): Int? = jdbc.queryForList(
        "SELECT gold FROM game_wallets WHERE user_id = ? AND course_id = ? AND game = ?",
        Int::class.java, userId, courseId, GAME
    ).singleOrNull()

    companion object {
        /** The game's word on the Games page, and its name in `game_wallets.game`. */
        const val GAME = "lightning-kart"
    }
}
