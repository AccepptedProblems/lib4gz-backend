package com.example.lib4gz.fisher.model.payload

// POST .../tangerine-fisher/rooms. Nullable, so a missing id reaches the service, which refuses it.
data class FisherOpenRoomRequest(
    val quizId: String? = null
)

/** An unfinished game. `liveUrl` is the full Live address of the course's room. */
data class FisherRoomResponse(
    val id: String,
    val quizId: String,
    /** The game's own copy, kept after the quiz is renamed or deleted. */
    val quizTitle: String,
    val hostId: String,
    val hostName: String,
    /** `LOBBY` or `RUNNING`. */
    val state: String,
    val openedAt: Long,
    val liveUrl: String
)

/** GET .../rooms/open: the course's unfinished room, or null. */
data class FisherOpenRoomResponse(
    val room: FisherRoomResponse?
)

/** One row of GET .../rooms/finished. `players` counts the players who rank. */
data class FisherFinishedGameResponse(
    val id: String,
    val quizTitle: String,
    val finishedAt: Long,
    val endedEarly: Boolean,
    val players: Int
)

/** One player of a ranking. `id` is the person's id; `name` their name, or their username when it is blank. */
data class FisherRankingRow(
    val id: String,
    val name: String,
    val look: String,
    val points: Int,
    val place: Int
)

data class FisherRankingResponse(
    val id: String,
    val quizTitle: String,
    val finishedAt: Long,
    val endedEarly: Boolean,
    /** In place order. */
    val ranking: List<FisherRankingRow>
)
