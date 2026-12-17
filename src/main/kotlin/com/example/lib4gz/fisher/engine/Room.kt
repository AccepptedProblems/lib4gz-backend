package com.example.lib4gz.fisher.engine

/**
 * The numbers the engine is given, filled by the caller from `application.fisher` and the plan's Fixed numbers.
 * [speed] is in sea units a second. [hooks] are the four hook spots, indexed 0 to 3. [slots] holds every slot's point, by slot, at
 * least [maxPlayers] of them. [places] are where the fish that bit one hook go at its result ([placesUnder]).
 * [maxAnswerLength] is the longest typed answer, counted after Matching. [looks] are
 * the fish ids; the first is a new player's when the caller gives none it knows. Every `...Ms` is milliseconds.
 */
data class Rules(
    val seaWidth: Int,
    val seaHeight: Int,
    val swimMin: Point,
    val swimMax: Point,
    val speed: Double,
    val hooks: List<Point>,
    val slots: List<Point>,
    val places: Places,
    val leadInMs: Long,
    val tapsPerSecond: Int,
    val maxAnswerLength: Int,
    val revealMs: Long,
    val breakMs: Long,
    val startMs: Long,
    val pauseMaxMs: Long,
    val emptyEndMs: Long,
    val restartWaitMs: Long,
    val lobbyExpiryMs: Long,
    val gameExpiryMs: Long,
    val maxPlayers: Int,
    val looks: List<String>
) {
    fun clamp(p: Point) = Point(p.x.coerceIn(swimMin.x, swimMax.x), p.y.coerceIn(swimMin.y, swimMax.y))

    /**
     * The hook spots a hook question of [options] options uses, lowest first: all four for four, 0 to 2 for three,
     * the middle two, 1 and 2, for two. Empty for any other number: no such question opens.
     */
    fun usedHooks(options: Int): List<Int> = when (options) {
        4 -> listOf(0, 1, 2, 3)
        3 -> listOf(0, 1, 2)
        2 -> listOf(1, 2)
        else -> emptyList()
    }
}

/**
 * The places under one hook: rows of [perRow] fish, or more so that there are at most [maxRows] rows, [dx] apart on
 * a row centred on the hook's x, the first row [below] under the hook's y, each next row [dy] lower.
 */
data class Places(val perRow: Int, val dx: Double, val below: Double, val dy: Double, val maxRows: Int)

/** A player in a room. [id] is the person's id. [rightMs] is the total `elapsedMs` over right answers. */
data class Player(
    val id: String,
    val slot: Int,
    val connected: Boolean = true,
    val points: Int = 0,
    val streak: Int = 0,
    val rightMs: Long = 0,
    val slimed: Boolean = false
)

enum class Kind { CHOICE, FILL }

/** A question as copied into a game. [options] and [correctIndex] for a choice, [accepted] for a fill. */
data class Question(
    val kind: Kind,
    val text: String,
    val options: List<String>,
    val correctIndex: Int?,
    val accepted: List<String>,
    val clockMs: Long
)

/** What a tap points at: a spot of the sea, or a hook by index. */
sealed interface Target {
    data class Spot(val point: Point) : Target
    data class Hook(val index: Int) : Target
}

enum class Outcome { RIGHT, WRONG, NONE }

/** How a net round ended: more than half right tears the net, half or fewer pulls it out. */
enum class Net { TORN, PULLED }

/** One player's line of a reveal: the scores after the question. */
data class PlayerResult(
    val id: String,
    val outcome: Outcome,
    val gained: Int,
    val points: Int,
    val streak: Int,
    val place: Int
)

/**
 * The result of question [n]: the `reveal` message without `nextAt`, which is the caller's ([endedAt] plus its
 * reveal time). A hook question sets [rightHook], a net question [rightAnswer] (its first accepted answer) and
 * [net]. [fastest] is the rainbow of the next question.
 */
data class Reveal(
    val n: Int,
    val rightHook: Int?,
    val fastest: String?,
    val players: List<PlayerResult>,
    val endedAt: Long,
    val rightAnswer: String? = null,
    val net: Net? = null
)

/** What the caller must send. Each output that is one player's says whose in [player]. */
sealed interface Out {
    /**
     * A question's lead-in started. [options] are in hook order, one place per hook spot and null at a spot the
     * question does not use; empty for a fill. There is no key. [of] (the number of questions) and [asker] are set
     * by a game, 0 from a round opened alone.
     */
    data class Opened(
        val n: Int,
        val kind: Kind,
        val text: String,
        val options: List<String?>,
        val clockMs: Long,
        val opensAt: Long,
        val deadline: Long,
        val rainbow: String?,
        val slimed: List<String>,
        val of: Int = 0,
        val asker: Int = 0
    ) : Out

    /**
     * [player]'s fish swims [swim]. [toAll] marks a hook result's swim, made once the question ended, for everyone
     * whatever the hidden phase; it is never on the wire.
     */
    data class Swam(val player: String, val swim: Swim, val toAll: Boolean = false) : Out

    /** [player]'s answer was taken. [hook] in a hook round, null in a net round. */
    data class Locked(val player: String, val hook: Int?) : Out
    data class Count(val answered: Int, val of: Int) : Out

    /** A net round's clock changed: its deadline, or [safe] (more than half right). */
    data class Clock(val deadline: Long, val safe: Boolean) : Out

    /** [player]'s answer was refused; [reason] is worded for people. */
    data class Refused(val player: String, val reason: String) : Out
    /** A question ended. [nextAt] is when the next question opens, set by a game; null when none is due. */
    data class Revealed(val reveal: Reveal, val nextAt: Long? = null) : Out

    /** Who is in the room, on every change. A host who watches is not in it. */
    data class Roster(val players: List<RosterEntry>) : Out

    /**
     * A break began: open sea until [until]. One [Swam] per player follows it, each fish's swim as it stands.
     * [rainbow] and [slimed] are what the next question will carry. [first] marks the start countdown, the break
     * between the Start save's OK and question 1.
     */
    data class Break(val until: Long, val rainbow: String?, val slimed: List<String>, val first: Boolean = false) : Out

    /** A wait began or its end became known. [until] is when it lifts by itself, or null while no time is known. */
    data class Paused(val until: Long?) : Out
    data object Resumed : Out
    data class Ended(val early: Boolean, val ranking: List<Standing>) : Out

    /** A lobby closed with no game. The caller closes the room's connections with 4003 once its save ran. */
    data object Closed : Out

    /** A save was refused: another server or a close over REST took the game. Close every connection with 4003. */
    data object Stop : Out

    /** [person] may not be in this room; [reason] is worded for people. The caller closes with 4004. */
    data class Turned(val person: String, val reason: String) : Out

    /** Write [saved] as [kind] asks; answer with [saveDone] and this [id], in the order the saves were asked. */
    data class Save(val id: Long, val kind: SaveKind, val saved: Saved) : Out
}

/**
 * A room's state. [rainbow] is the fastest right answer of the last question ended. [swims] holds each fish's
 * last swim. [taps] holds each player's taps taken in the last second. [lastAt] is the latest event time seen.
 * [round] is the current or last question.
 */
data class Room(
    val rules: Rules,
    val players: List<Player>,
    val rainbow: String? = null,
    val swims: Map<String, Swim> = emptyMap(),
    val taps: Map<String, List<Long>> = emptyMap(),
    val tapSeq: Long = 0,
    val lastAt: Long = Long.MIN_VALUE,
    val round: Round? = null
)

/** One event's result: the new state, what to send, and the next moment the caller must call [wake], or null. */
data class Step(val room: Room, val out: List<Out>, val wakeAt: Long?)
