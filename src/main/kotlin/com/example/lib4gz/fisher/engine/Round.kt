package com.example.lib4gz.fisher.engine

/**
 * One question of either kind. The lead-in runs from [openedAt] to [clockStart]; answers are taken from
 * [clockStart] up to, not including, [deadline]. [members] are the players connected at [openedAt]; [answered]
 * those of them whose answer was taken. [reveal] is set once the question has ended.
 */
sealed interface Round {
    val n: Int
    val question: Question
    val openedAt: Long
    val clockStart: Long
    val deadline: Long
    val members: Set<String>
    val answered: Set<String>
    val reveal: Reveal?
    val isOpen: Boolean get() = reveal == null
}

/**
 * `500 + round(500 * max(0, 1 - elapsedMs / clockMs))`, worked out exactly in whole numbers and rounded half up:
 * `500 + (1000 * (clockMs - e) + clockMs) / (2 * clockMs)` with whole-number division and `e` held to
 * 0..clockMs. Floating point puts some halves just under and must not be used.
 */
fun points(elapsedMs: Long, clockMs: Long): Int {
    val e = elapsedMs.coerceIn(0, clockMs)
    return (500 + (1000 * (clockMs - e) + clockMs) / (2 * clockMs)).toInt()
}

/** Each player's place, 1 first: points, then the lower [Player.rightMs], then the lower slot (join order). */
fun places(players: List<Player>): Map<String, Int> =
    players.sortedWith(compareByDescending<Player> { it.points }.thenBy { it.rightMs }.thenBy { it.slot })
        .mapIndexed { i, p -> p.id to i + 1 }
        .toMap()

/**
 * [player]'s connection dropped or came back at [at]. A swim under way goes on. The question ends here when
 * every member still connected has answered and one is connected.
 */
fun setConnected(room: Room, player: String, connected: Boolean, at: Long): Step {
    val out = mutableListOf<Out>()
    val t = maxOf(at, room.lastAt)
    var r = settle(room, t, out)
    r = r.copy(players = r.players.map { if (it.id == player) it.copy(connected = connected) else it })
    if (r.round?.isOpen == true && everyoneAnswered(r)) r = endRound(r, t, out)
    return step(r, out)
}

/** The caller's wake at [at], the time it really is. Settles everything due by then, each at its own time. */
fun wake(room: Room, at: Long): Step {
    val out = mutableListOf<Out>()
    return step(settle(room, maxOf(at, room.lastAt), out), out)
}

/** The next moment the state changes with no event: in a hook round the earliest bite to come, else the deadline. */
fun wakeAt(room: Room): Long? = when (val round = room.round?.takeIf { it.isOpen }) {
    null -> null
    is HookRound -> (pending(room, round).map { arrivesAt(it.second, room.rules.speed) } + round.deadline).min()
    is NetRound -> round.deadline
}

internal fun step(room: Room, out: List<Out>) = Step(room, out, wakeAt(room))

/** Everything due by [t], each at its own time, then the clock's end if [t] reached the deadline. */
internal fun settle(room: Room, t: Long, out: MutableList<Out>): Room {
    val r = room.copy(lastAt = t)
    return when (val round = r.round?.takeIf { it.isOpen }) {
        null -> r
        is HookRound -> settleHook(r, round, t, out)
        is NetRound -> if (t >= round.deadline) endNet(r, round.deadline, out) else r
    }
}

internal fun everyoneAnswered(room: Room): Boolean {
    val round = room.round!!
    val connected = room.players.filter { it.connected && it.id in round.members }
    return connected.isNotEmpty() && connected.all { it.id in round.answered }
}

internal fun endRound(room: Room, at: Long, out: MutableList<Out>): Room = when (room.round!!) {
    is HookRound -> endHook(room, at, out)
    is NetRound -> endNet(room, at, out)
}

/** The players connected now, refused as a question's members when there are none. */
internal fun membersNow(room: Room): Set<String> {
    require(room.round?.isOpen != true) { "A question is still open" }
    return room.players.filter { it.connected }.map { it.id }.toSet().also {
        require(it.isNotEmpty()) { "No player is connected" }
    }
}
