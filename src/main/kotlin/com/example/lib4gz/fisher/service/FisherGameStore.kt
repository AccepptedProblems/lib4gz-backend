package com.example.lib4gz.fisher.service

import com.example.lib4gz.common.utils.IdGenerator
import com.example.lib4gz.fisher.engine.GameState
import com.example.lib4gz.fisher.engine.Kind
import com.example.lib4gz.fisher.engine.Out
import com.example.lib4gz.fisher.engine.Question
import com.example.lib4gz.fisher.engine.SaveKind
import com.example.lib4gz.fisher.engine.SaveResult
import com.example.lib4gz.fisher.engine.Saved
import com.example.lib4gz.fisher.engine.SavedPlayer
import com.example.lib4gz.fisher.model.entity.FisherGame
import com.example.lib4gz.fisher.model.entity.FisherGamePlayer
import com.example.lib4gz.fisher.model.entity.FisherGameQuestion
import com.example.lib4gz.fisher.repo.FisherGamePlayerRepo
import com.example.lib4gz.fisher.repo.FisherGameRepo
import com.example.lib4gz.fisher.repo.FisherQuestionRepo
import com.example.lib4gz.fisher.repo.FisherQuizRepo
import com.fasterxml.jackson.databind.ObjectMapper
import org.slf4j.LoggerFactory
import org.springframework.dao.DataAccessException
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate
import org.springframework.stereotype.Component
import org.springframework.transaction.TransactionException
import org.springframework.transaction.support.TransactionTemplate
import java.sql.Types
import java.time.Clock

/**
 * A game this server has taken over. [counter] is the game's counter after the takeover: every save names
 * it. [saved] is the game as stored, for the engine's `rebuild`.
 */
data class TakenGame(
    val id: String,
    val courseId: String,
    val quizId: String,
    val counter: Int,
    val saved: Saved
)

/**
 * The quiz's questions for Start, read once: [questions] for the engine's `askStart`, and [copy], the same
 * questions with their quiz ids, which the START save writes into the game.
 */
data class StartQuestions(
    val questions: List<Question>,
    val copy: List<FisherGameQuestion>
)

/**
 * A save's answer. [closedByHost] is read only for a REFUSED answer, in the same transaction as the refused
 * update: true when the game's row says its host ended it with Close room over REST. Always false otherwise.
 */
data class SaveAnswer(val result: SaveResult, val closedByHost: Boolean = false)

/**
 * The saves of the One owner rule, for the live server's room thread. Every call blocks on the database
 * and assumes no web request: the caller runs it off the room's thread.
 */
@Component
class FisherGameStore(
    private val fisherGameRepo: FisherGameRepo,
    private val fisherGamePlayerRepo: FisherGamePlayerRepo,
    private val fisherQuizRepo: FisherQuizRepo,
    private val fisherQuestionRepo: FisherQuestionRepo,
    private val fisherGameEnding: FisherGameEnding,
    private val fisherProperties: FisherProperties,
    private val fisherServerName: FisherServerName,
    private val jdbc: NamedParameterJdbcTemplate,
    private val objectMapper: ObjectMapper,
    private val transactionTemplate: TransactionTemplate,
    private val clock: Clock = Clock.systemUTC()
) {
    private val log = LoggerFactory.getLogger(FisherGameStore::class.java)

    /**
     * Takes [gameId] over for this server at [at]: writes this server's name, raises the counter and writes
     * the last activity, under the game's row lock. Null when the game is missing, over, or found expired
     * (and ended here by the Expiry row).
     */
    fun takeOver(gameId: String, at: Long): TakenGame? = transactionTemplate.execute {
        val game = fisherGameRepo.lockById(gameId) ?: return@execute null
        val settled = fisherGameEnding.settleLocked(game, at)
        if (settled.state !in UNFINISHED) return@execute null
        settled.serverName = fisherServerName.value
        settled.serverCounter += 1
        settled.lastActivityAt = at
        val taken = fisherGameRepo.saveAndFlush(settled)
        TakenGame(taken.id, taken.courseId, taken.quizId, taken.serverCounter, saved(taken, fisherGamePlayerRepo.findByGameIdOrderBySlotAsc(taken.id)))
    }

    /**
     * Writes one engine save: the game row, then every player row it carries, the host's benched row
     * included, in one transaction. The game row is written only while its counter is still [counter] and
     * the game is unfinished; otherwise nothing is written and the answer is REFUSED, with the row's
     * `closed_by_host` read in the same transaction (a save that writes reads nothing more). A database error
     * writes nothing and answers FAILED. A save of an END or a CLOSE already written with the same counter
     * writes the same values again and answers OK, so a retry after a lost answer is safe.
     *
     * The START save also writes the game's copy of the questions: [startCopy], from the same
     * [questionsForStart] whose questions went to `askStart`. It must match the save's questions.
     */
    fun save(gameId: String, counter: Int, save: Out.Save, startCopy: List<FisherGameQuestion>? = null): SaveAnswer {
        if (save.kind == SaveKind.START) {
            requireNotNull(startCopy) { "A START save needs the copy of the questions" }
            require(startCopy.map(::engineQuestion) == save.saved.questions) { "The copy is not the questions this game starts with" }
        }
        return try {
            transactionTemplate.execute { write(gameId, counter, save, startCopy) }!!
        } catch (e: DataAccessException) {
            log.error("Tangerine Fisher save {} ({}) of game {} failed", save.id, save.kind, gameId, e)
            SaveAnswer(SaveResult.FAILED)
        } catch (e: TransactionException) {
            log.error("Tangerine Fisher save {} ({}) of game {} failed", save.id, save.kind, gameId, e)
            SaveAnswer(SaveResult.FAILED)
        }
    }

    /**
     * Whether a room that took [gameId] over with [counter] still holds it: one read of the row by its key, no lock and
     * no write. OK while the row's counter is still [counter]; REFUSED, with the row's `closed_by_host`, once a close,
     * an expiry, a course delete or another server's takeover has raised it, or when the row is missing. A save of
     * that room would be refused the same way. A database error is thrown: the room logs it and lets its people in.
     */
    fun check(gameId: String, counter: Int): SaveAnswer {
        val row = jdbc.query(CHECK_GAME, MapSqlParameterSource("id", gameId)) { rs, _ -> rs.getInt(1) to rs.getBoolean(2) }.singleOrNull()
        return when {
            row == null -> SaveAnswer(SaveResult.REFUSED)
            row.first != counter -> SaveAnswer(SaveResult.REFUSED, row.second)
            else -> SaveAnswer(SaveResult.OK)
        }
    }

    /** The look a person joining a room of [courseId] starts with: that of their latest player row there, or the first fish. */
    fun startLook(userId: String, courseId: String): String {
        val looks = fisherProperties.looks
        return fisherGamePlayerRepo.latestLook(userId, courseId)?.takeIf { it in looks } ?: looks.first()
    }

    /**
     * The quiz's questions in play order, for Start: read once, under the quiz's row lock, so a reorder or
     * an edit lands wholly before or wholly after. Empty when the quiz is gone or has none, which Start
     * refuses.
     */
    fun questionsForStart(courseId: String, quizId: String): StartQuestions = transactionTemplate.execute {
        val quiz = fisherQuizRepo.lockByIdAndCourseId(quizId, courseId) ?: return@execute StartQuestions(emptyList(), emptyList())
        val copy = fisherQuestionRepo.findByQuizIdOrderByOrderIndexAsc(quiz.id).map {
            FisherGameQuestion(it.id, it.kind, it.content, it.options, it.correctIndex, it.accepted, it.seconds)
        }
        StartQuestions(copy.map(::engineQuestion), copy)
    }!!

    private fun write(gameId: String, counter: Int, save: Out.Save, startCopy: List<FisherGameQuestion>?): SaveAnswer {
        val s = save.saved
        val game = MapSqlParameterSource()
            .addValue("id", gameId)
            .addValue("counter", counter)
            .addValue("state", s.state.name)
            .addValue("hostPlays", s.hostPlays)
            .addValue("done", s.done)
            .addValue("lastActivity", s.lastActivity)
            .addValue("startedAt", s.startedAt, Types.BIGINT)
            .addValue("finishedAt", s.finishedAt, Types.BIGINT)
            .addValue("endedEarly", s.endedEarly)
            .addValue("rainbow", s.rainbow, Types.VARCHAR)
        val sql = if (save.kind == SaveKind.START) {
            game.addValue("questions", objectMapper.writeValueAsString(startCopy), Types.VARCHAR)
            SAVE_GAME.replace("/*questions*/", "questions = CAST(:questions AS jsonb),")
        } else {
            SAVE_GAME
        }
        // The game row first: a close, a takeover or another save of this game waits on its lock, so the
        // player rows below are only ever written by the holder of the current counter.
        val courseId = jdbc.query(sql, game) { rs, _ -> rs.getString(1) }.singleOrNull()
            ?: return SaveAnswer(SaveResult.REFUSED, closedByHost(gameId))
        val now = clock.millis()
        val rows = (s.players + listOfNotNull(s.benched)).map { p ->
            MapSqlParameterSource()
                .addValue("id", IdGenerator.generate("fgp"))
                .addValue("gameId", gameId)
                .addValue("userId", p.id)
                .addValue("courseId", courseId)
                .addValue("look", p.look)
                .addValue("slot", p.slot)
                .addValue("points", p.points)
                .addValue("streak", p.streak)
                .addValue("rightMs", p.rightMs)
                .addValue("slimed", p.slimed)
                .addValue("joinedAt", now)
                .addValue("place", p.place, Types.INTEGER)
        }
        if (rows.isNotEmpty()) jdbc.batchUpdate(UPSERT_PLAYER, rows.toTypedArray())
        return SaveAnswer(SaveResult.OK)
    }

    /**
     * The row's `closed_by_host`, read only after the update above wrote nothing, in its transaction. The update
     * waited on any close that held the row's lock, and this new statement sees what that close committed. A
     * missing row reads false.
     */
    private fun closedByHost(gameId: String): Boolean =
        jdbc.query(CLOSED_BY_HOST, MapSqlParameterSource("id", gameId)) { rs, _ -> rs.getBoolean(1) }.singleOrNull() ?: false

    private fun saved(game: FisherGame, rows: List<FisherGamePlayer>): Saved {
        val playing = rows.filter { game.hostPlays || it.userId != game.hostId }
        val benched = if (game.hostPlays) null else rows.find { it.userId == game.hostId }
        return Saved(
            state = GameState.valueOf(game.state.name),
            host = game.hostId,
            hostPlays = game.hostPlays,
            questions = game.questions.orEmpty().map(::engineQuestion),
            done = game.questionsDone,
            openedAt = game.openedAt,
            lastActivity = game.lastActivityAt,
            startedAt = game.startedAt,
            finishedAt = game.finishedAt,
            endedEarly = game.endedEarly,
            rainbow = game.fastestUserId,
            players = playing.map(::savedPlayer),
            benched = benched?.let(::savedPlayer)
        )
    }

    private fun savedPlayer(row: FisherGamePlayer) =
        SavedPlayer(row.userId, row.look, row.slot, row.points, row.streak, row.rightMs, row.slimed, row.place)

    private fun engineQuestion(q: FisherGameQuestion) =
        Question(Kind.valueOf(q.kind.name), q.content, q.options, q.correctIndex, q.accepted, q.seconds * 1000L)

    private companion object {
        /**
         * Answers the game's course when it wrote the row, no row when the counter or the state refused it. A
         * finished or closed game takes only a save of its own state again: a retried END or CLOSE.
         */
        const val SAVE_GAME = "UPDATE fisher_games SET state = :state, host_plays = :hostPlays, /*questions*/ " +
            "questions_done = :done, last_activity_at = :lastActivity, started_at = :startedAt, finished_at = :finishedAt, " +
            "ended_early = :endedEarly, fastest_user_id = :rainbow " +
            "WHERE id = :id AND server_counter = :counter AND (state IN ('LOBBY', 'RUNNING') OR state = :state) RETURNING course_id"

        /** Read only for a refused save. */
        const val CLOSED_BY_HOST = "SELECT closed_by_host FROM fisher_games WHERE id = :id"

        /** A live room's check that its takeover still holds. */
        const val CHECK_GAME = "SELECT server_counter, closed_by_host FROM fisher_games WHERE id = :id"

        /** A new row at a join; every later save writes the scores, the look and the place. Slot and join time stay. */
        const val UPSERT_PLAYER = "INSERT INTO fisher_game_players " +
            "(id, game_id, user_id, course_id, look, slot, points, streak, right_ms, slimed, joined_at, place) " +
            "VALUES (:id, :gameId, :userId, :courseId, :look, :slot, :points, :streak, :rightMs, :slimed, :joinedAt, :place) " +
            "ON CONFLICT (game_id, user_id) DO UPDATE SET look = EXCLUDED.look, points = EXCLUDED.points, " +
            "streak = EXCLUDED.streak, right_ms = EXCLUDED.right_ms, slimed = EXCLUDED.slimed, place = EXCLUDED.place"
    }
}
