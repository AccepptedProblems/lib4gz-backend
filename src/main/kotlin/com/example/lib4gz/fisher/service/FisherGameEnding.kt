package com.example.lib4gz.fisher.service

import com.example.lib4gz.fisher.engine.Expiry
import com.example.lib4gz.fisher.engine.GameState
import com.example.lib4gz.fisher.engine.SavedPlayer
import com.example.lib4gz.fisher.engine.expiry
import com.example.lib4gz.fisher.engine.finalPlaces
import com.example.lib4gz.fisher.model.entity.FisherGame
import com.example.lib4gz.fisher.model.entity.FisherGameState
import com.example.lib4gz.fisher.repo.FisherGamePlayerRepo
import com.example.lib4gz.fisher.repo.FisherGameRepo
import org.springframework.stereotype.Component

/** The unfinished states: a game in one blocks its course and its quiz, and counts toward the room cap. */
internal val UNFINISHED = listOf(FisherGameState.LOBBY, FisherGameState.RUNNING)

/**
 * Every way a game ends outside the live server: the Expiry row, a close over REST and a course delete.
 * Each function runs inside its caller's transaction, on game rows that transaction has locked, and
 * raises the game's counter, so the live server's next save is refused. An end is flushed at once:
 * Hibernate runs inserts before updates, so an open's new room would otherwise meet the unique index
 * before the expired room it replaces had left the unfinished states.
 */
@Component
class FisherGameEnding(
    private val fisherGameRepo: FisherGameRepo,
    private val fisherGamePlayerRepo: FisherGamePlayerRepo,
    fisherProperties: FisherProperties
) {
    private val rules = fisherProperties.rules

    /** The Expiry row for [game]'s stored times at [now], or null while it applies to neither state. */
    fun expiryOf(game: FisherGame, now: Long): Expiry? =
        expiry(rules, GameState.valueOf(game.state.name), game.openedAt, game.lastActivityAt, now)

    /**
     * Ends [game], locked by this transaction, if its stored times say it expired by [now]: a lobby is
     * closed, a started game finished early. Its end is dated at the moment it expired.
     */
    fun settleLocked(game: FisherGame, now: Long): FisherGame = when (expiryOf(game, now)) {
        null -> game
        Expiry.CLOSE -> close(game, game.openedAt + rules.lobbyExpiryMs)
        Expiry.FINISH_EARLY -> finishEarly(game, game.lastActivityAt + rules.gameExpiryMs)
    }

    /**
     * The Close over REST row on [game], locked by this transaction: a lobby closes, a started game finishes early.
     * [byHost] marks the row `closed_by_host` in the same write: true for the host's Close room alone. A game
     * already over is left as it is, its mark included.
     */
    fun endNow(game: FisherGame, now: Long, byHost: Boolean = false): FisherGame = when (game.state) {
        FisherGameState.LOBBY -> close(game, now, byHost)
        FisherGameState.RUNNING -> finishEarly(game, now, byHost)
        FisherGameState.FINISHED, FisherGameState.CLOSED -> game
    }

    /**
     * True when [quizId] has a game that is unfinished and not expired. Expired ones are ended here. Runs
     * under the quiz's row lock, so no room opens on the quiz meanwhile.
     */
    fun hasUnfinished(quizId: String, now: Long): Boolean =
        fisherGameRepo.lockByQuizIdAndStateIn(quizId, UNFINISHED)
            .map { settleLocked(it, now) }
            .any { it.state in UNFINISHED }

    /**
     * A course delete ends the course's unfinished game as its host's close would, after the course's quizzes are
     * hidden, but with no host's mark: the host closed nothing.
     */
    fun endCourse(courseId: String, now: Long) {
        fisherGameRepo.lockByCourseIdAndStateIn(courseId, UNFINISHED).forEach { endNow(it, now) }
    }

    private fun close(game: FisherGame, at: Long, byHost: Boolean = false): FisherGame {
        game.state = FisherGameState.CLOSED
        game.finishedAt = at
        game.closedByHost = byHost
        game.serverCounter += 1
        return fisherGameRepo.saveAndFlush(game)
    }

    /** Finished early and ranked from the saved points. The host's row ranks only while the host plays. */
    private fun finishEarly(game: FisherGame, at: Long, byHost: Boolean = false): FisherGame {
        val rows = fisherGamePlayerRepo.findByGameIdOrderBySlotAsc(game.id)
        val ranked = rows.filter { game.hostPlays || it.userId != game.hostId }
        val places = finalPlaces(ranked.map { SavedPlayer(it.userId, it.look, it.slot, it.points, it.streak, it.rightMs, it.slimed) })
        rows.forEach { it.place = places[it.userId] }
        fisherGamePlayerRepo.saveAll(rows)
        game.state = FisherGameState.FINISHED
        game.endedEarly = true
        game.finishedAt = at
        game.closedByHost = byHost
        game.lastActivityAt = maxOf(game.lastActivityAt, at)
        game.serverCounter += 1
        return fisherGameRepo.saveAndFlush(game)
    }
}
