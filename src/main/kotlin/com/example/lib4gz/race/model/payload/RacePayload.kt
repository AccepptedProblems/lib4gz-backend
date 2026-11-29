package com.example.lib4gz.race.model.payload

import com.fasterxml.jackson.annotation.JsonProperty

// PUT /courses/{courseId}/race-questions: the whole bank. An item with an id updates that
// question; without one it is created; a question whose id is absent is hidden.
data class RaceQuestionItem(
    val id: String? = null,
    val moduleId: String,
    val content: String,
    val options: List<String>,
    val correctIndex: Int
)

data class ReplaceRaceQuestionsRequest(
    val questions: List<RaceQuestionItem>
)

// POST /courses/{courseId}/game-questions: 1 to 100 new questions, all in one module. A null item
// is let through to the service, which refuses it with its number.
data class AddGameQuestionsRequest(
    val moduleId: String,
    val questions: List<GameQuestionDraft?>
)

// `correctIndex` is nullable so that a missing or null one reaches the service, which refuses it.
// As an `Int`, Jackson would read either as 0 and mark the first option right.
data class GameQuestionDraft(
    val content: String,
    val options: List<String>,
    val correctIndex: Int? = null
)

// PUT /courses/{courseId}/game-questions/{questionId}: one question, keeping its id and place.
data class ChangeGameQuestionRequest(
    val moduleId: String,
    val content: String,
    val options: List<String>,
    val correctIndex: Int? = null
)

data class RaceQuestionResponse(
    val id: String,
    val courseId: String,
    val moduleId: String,
    val content: String,
    /** Empty unless the caller teaches the course. */
    val options: List<String>,
    /** The right option. Null unless the caller teaches the course. */
    val correctIndex: Int?,
    val orderIndex: Int,
    val createdAt: Long,
    val updatedAt: Long
)

// POST /courses/{courseId}/games/lightning-kart/races (and, until release 2, /courses/{courseId}/races)
data class StartRaceRequest(
    /** Null for a race over the whole course. */
    val moduleId: String? = null,
    /** How many questions the race needs. The server deals at most `application.race.max-questions`. */
    val questionCount: Int
)

data class DealtQuestion(
    /** The question number, from 0; the same as its position in the list. */
    val seq: Int,
    val questionId: String,
    val moduleId: String,
    val content: String,
    /** At most four, in the order to show. */
    val options: List<String>
)

data class StartRaceResponse(
    val raceId: String,
    val seed: Long,
    val questions: List<DealtQuestion>
)

// POST /courses/{courseId}/games/lightning-kart/races/{raceId}/answers (and the old address)
data class AnswerRequest(
    @param:JsonProperty(required = true)
    val seq: Int,
    /** The shown option pressed, from 0; null when the countdown ran out. */
    val choice: Int? = null,
    /**
     * The countdown's used time at the press, in whole ms, measured by the browser. Sets the gold a
     * right answer pays; missing, negative or past the countdown pays the least.
     */
    val elapsedMs: Int? = null
)

data class AnswerResponse(
    val seq: Int,
    val correct: Boolean,
    val correctCount: Int,
    val wrongCount: Int
)

// POST /courses/{courseId}/games/lightning-kart/races/{raceId}/finish (and the old address)
data class FinishRaceRequest(
    val finishMs: Int
)

data class RaceResultResponse(
    val id: String,
    val userId: String,
    val courseId: String,
    val moduleId: String?,
    val finishMs: Int,
    val correctCount: Int,
    val wrongCount: Int,
    val seed: Long,
    val createdAt: Long,
    /**
     * One entry per question number of the race: the right shown option for the first `MAX_SHOWN_KEYS`
     * questions judged wrong, a timeout included, and null for every other number. Sent only by a
     * successful finish.
     */
    val answerKey: List<Int?>,
    /** The gold this finish paid: 0 when the daily limit was already reached. */
    val gold: Int,
    /** True when the person had already finished the day's paid races in this course, so this one paid nothing. */
    val goldLimitReached: Boolean
)

/** A racer's look: a driver and a kart, by the ids in the game's catalogue. */
data class RaceLook(
    val characterId: String,
    val kartId: String
)

// PUT /courses/{courseId}/games/lightning-kart/look. Nullable so that a missing id gets a sentence
// for people from the service rather than the unreadable-body reply.
data class SaveLookRequest(
    val characterId: String? = null,
    val kartId: String? = null
)

/**
 * Draws until each guarantee of one tab: the draw that many from now is Rare or better, or Legendary,
 * at the latest. 10 and 90 on a fresh tab; never below 1.
 */
data class DrawGuarantees(
    val untilRare: Int,
    val untilLegendary: Int
)

data class WalletDraws(
    val character: DrawGuarantees,
    val kart: DrawGuarantees
)

// GET /courses/{courseId}/games/lightning-kart/wallet
data class WalletResponse(
    /** The caller's Lightning Kart gold in this course; 0 when they have no wallet row yet. */
    val gold: Int,
    /** The caller's look in this course, or null when none is saved (the game's default look). */
    val look: RaceLook?,
    /** Every item id the caller owns in this course, the seven starters included, in the settings' order. */
    val owned: List<String>,
    /** Draws until each guarantee, per tab. */
    val draws: WalletDraws
)

// POST /courses/{courseId}/games/lightning-kart/draws. Nullable so that a missing field gets a
// sentence for people from the service rather than the unreadable-body reply.
data class DrawRequest(
    /** The tab: `character` or `kart`. */
    val kind: String? = null,
    /** 1 or 10. */
    val count: Int? = null
)

data class DrawResult(
    val itemId: String,
    /** `common`, `rare` or `legendary`. */
    val tier: String,
    /** True when granted; false when already owned, so it turned into [refund] gold. */
    @get:JsonProperty("isNew")
    val isNew: Boolean,
    /** The gold it turned into; 0 when new. */
    val refund: Int
)

data class DrawResponse(
    /** One per draw, in the order drawn. */
    val results: List<DrawResult>,
    /** The balance after the price and the refunds. */
    val gold: Int,
    /** Draws until each guarantee in the drawn tab, after these draws. */
    val untilRare: Int,
    val untilLegendary: Int
)

data class LeaderboardRow(
    val userId: String,
    val username: String,
    val name: String,
    /** The racer's look in this course, or null when none is saved there. */
    val appearance: RaceLook?,
    val finishMs: Int,
    val correctCount: Int,
    val wrongCount: Int,
    val createdAt: Long
)

data class LeaderboardResponse(
    /** Ten fastest people in the scope, best result each, fastest first. */
    val rows: List<LeaderboardRow>,
    /** The caller's own best in the scope, or null when they have not finished a race there. */
    val mine: LeaderboardRow?
)
