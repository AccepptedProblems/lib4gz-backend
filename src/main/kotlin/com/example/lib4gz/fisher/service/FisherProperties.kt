package com.example.lib4gz.fisher.service

import com.example.lib4gz.fisher.engine.Places
import com.example.lib4gz.fisher.engine.Point
import com.example.lib4gz.fisher.engine.Rules
import org.springframework.boot.context.properties.ConfigurationProperties

/**
 * `application.fisher`: the plan's Settings row. [rules] turns it into the engine's [Rules]; the live
 * connection reads the rest ([live], [signInMs], [maxUnsigned], [silentMs], [maxMessageBytes]).
 */
@ConfigurationProperties("application.fisher")
class FisherProperties(
    val live: Live = Live(),
    /** Unfinished games over all courses. */
    val maxRooms: Int,
    val maxPlayers: Int,
    val leadInMs: Long,
    val revealMs: Long,
    /** Open sea between a reveal and the next question. */
    val breakMs: Long,
    /** Open sea between the Start save's OK and question 1: the start countdown. */
    val startMs: Long,
    val pauseMaxMs: Long,
    val emptyEndMs: Long,
    val restartWaitMs: Long,
    val lobbyExpiryMs: Long,
    val gameExpiryMs: Long,
    val sea: Sea,
    /** Sea units a second. */
    val swimSpeed: Double,
    val hooks: List<Hook>,
    val tapsPerSecond: Int,
    val signInMs: Long,
    val maxUnsigned: Int,
    val silentMs: Long,
    val maxMessageBytes: Int,
    /** The fish ids, never renamed. The first is a new player's. */
    val looks: List<String>
) {
    /** [url] is the live copy's address, such as `wss://...`; blank means rooms are switched off. */
    class Live(val enabled: Boolean = false, val url: String = "")

    class Sea(val width: Int, val height: Int)

    class Hook(val x: Double, val y: Double)

    init {
        require(maxRooms > 0 && maxPlayers > 0) { "application.fisher: max-rooms and max-players must be above zero" }
        require(hooks.size == HOOKS) { "application.fisher.hooks must list $HOOKS hooks" }
        require(looks.isNotEmpty() && looks.all { it.isNotBlank() } && looks.toSet().size == looks.size) {
            "application.fisher.looks: at least one id, each set and listed once"
        }
    }

    /** The engine's numbers. The plan's Fixed numbers that are not settings live here, in this one place. */
    val rules: Rules = Rules(
        seaWidth = sea.width,
        seaHeight = sea.height,
        // The Sea row: fish swim inside x 20 to 1580, y 200 to 880.
        swimMin = Point(20.0, 200.0),
        swimMax = Point(sea.width - 20.0, sea.height - 20.0),
        speed = swimSpeed,
        hooks = hooks.map { Point(it.x, it.y) },
        // The Slots row: x = 125 + 150 × (slot mod 10), y = 560 + 110 × (slot div 10).
        slots = List(maxPlayers) { Point(125.0 + 150 * (it % 10), 560.0 + 110 * (it / 10)) },
        // The places under a hook: 3 a row (more past 24 fish, so at most 8 rows), 76 apart, 70 under it, rows 58 apart.
        places = Places(perRow = 3, dx = 76.0, below = 70.0, dy = 58.0, maxRows = 8),
        leadInMs = leadInMs,
        tapsPerSecond = tapsPerSecond,
        // The Text limits row: a typed answer over 200 is refused, the length of an accepted answer.
        maxAnswerLength = MAX_ACCEPTED_LENGTH,
        revealMs = revealMs,
        breakMs = breakMs,
        startMs = startMs,
        pauseMaxMs = pauseMaxMs,
        emptyEndMs = emptyEndMs,
        restartWaitMs = restartWaitMs,
        lobbyExpiryMs = lobbyExpiryMs,
        gameExpiryMs = gameExpiryMs,
        maxPlayers = maxPlayers,
        looks = looks
    )

    /** True when rooms may open: the live copy's address is set. */
    val liveSwitchedOn: Boolean get() = live.url.isNotBlank()

    /** The Live address row: one connection is one person in [courseId]'s room. */
    fun liveAddress(courseId: String): String =
        "${live.url.trim().trimEnd('/')}/api/v1/courses/$courseId/games/tangerine-fisher/live"

    private companion object {
        const val HOOKS = 4
    }
}
