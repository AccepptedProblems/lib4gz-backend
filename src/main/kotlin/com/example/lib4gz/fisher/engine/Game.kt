package com.example.lib4gz.fisher.engine

import java.util.Random

enum class GameState { LOBBY, RUNNING, FINISHED, CLOSED }

/** What a (re)joining person is shown: the `snapshot`'s `phase`. */
enum class Phase { LOBBY, LEAD_IN, QUESTION, REVEAL, BREAK, PAUSED, ENDED }

/** Why a running game waits before its next lead-in. */
enum class WaitKind { PAUSE, NO_PLAYER, RESTART }

/** A wait from [since]; [until] is when it lifts by itself, null while no time is known. */
data class Wait(val kind: WaitKind, val since: Long, val until: Long?)

enum class SaveKind { JOIN, LOOK, MODE, START, QUESTION_END, PAUSE, RESUME, END, CLOSE }

/** The caller's answer to a save: written, refused (another server or a close over REST holds the game), or failed. */
enum class SaveResult { OK, REFUSED, FAILED }

/** A player row as saved. [place] is set once the game is `FINISHED`. */
data class SavedPlayer(
    val id: String,
    val look: String,
    val slot: Int,
    val points: Int,
    val streak: Int,
    val rightMs: Long,
    val slimed: Boolean,
    val place: Int? = null
)

/**
 * What a save writes, and what [rebuild] reads back: the game row and its player rows. [done] is the number of
 * questions ended. [players] leaves out [benched], the host's row while the host watches.
 */
data class Saved(
    val state: GameState,
    val host: String,
    val hostPlays: Boolean,
    val questions: List<Question>,
    val done: Int,
    val openedAt: Long,
    val lastActivity: Long,
    val startedAt: Long?,
    val finishedAt: Long?,
    val endedEarly: Boolean,
    val rainbow: String?,
    val players: List<SavedPlayer>,
    val benched: SavedPlayer?
)

data class RosterEntry(val id: String, val look: String, val slot: Int, val connected: Boolean)

data class Standing(val id: String, val look: String, val points: Int, val streak: Int, val place: Int)

/**
 * What a (re)joining [person] needs, unfiltered: every swim names its fish, so a caller can drop what the Hidden
 * phase row forbids. [question], [count], [clock] and [reveal] are the last ones sent for the current question;
 * [rest] is the `break` sent while a break runs. [member] is false only while [question] is set and [person] is a
 * player who is not one of its members (not connected when it opened): theirs alone, never anyone else's.
 */
data class Snapshot(
    val phase: Phase,
    val question: Out.Opened?,
    val swims: List<Out.Swam>,
    val answered: Boolean,
    val count: Out.Count?,
    val clock: Out.Clock?,
    val reveal: Out.Revealed?,
    val rest: Out.Break?,
    val until: Long?,
    val roster: List<RosterEntry>,
    val standings: List<Standing>,
    val member: Boolean = true
)

/**
 * A whole game around a [room]. [room]'s players are the players who count: a host who watches has their row in
 * [benched]. [done] counts the questions ended; [orders] holds each hook question's order, drawn at Start.
 * [startSave] is the id of a Start save not yet answered. [revealUntil] is the end of the reveal on screen, and
 * [rest] the break running: the one after a reveal, or the start countdown after the Start save's OK. [pauseAsked]
 * is a Pause that takes effect when the break ends.
 * [emptySince] is when the last player left a running game. [stopped] is a game whose save was refused.
 */
data class Game(
    val room: Room,
    val host: String,
    val openedAt: Long,
    val hostPlays: Boolean = false,
    val benched: Player? = null,
    val looks: Map<String, String> = emptyMap(),
    val state: GameState = GameState.LOBBY,
    val lastActivity: Long = openedAt,
    val startedAt: Long? = null,
    val finishedAt: Long? = null,
    val endedEarly: Boolean = false,
    val questions: List<Question> = emptyList(),
    val orders: List<List<Int?>> = emptyList(),
    val done: Int = 0,
    val startSave: Long? = null,
    val revealUntil: Long? = null,
    val rest: Out.Break? = null,
    val pauseAsked: Boolean = false,
    val wait: Wait? = null,
    val emptySince: Long? = null,
    val stopped: Boolean = false,
    val question: Out.Opened? = null,
    val count: Out.Count? = null,
    val clock: Out.Clock? = null,
    val reveal: Out.Revealed? = null,
    val saves: Long = 0
) {
    val isOver: Boolean get() = stopped || state == GameState.FINISHED || state == GameState.CLOSED
}

/** One event's result: the new game, what to send, and the next moment the caller must call [wakeGame], or null. */
data class GameStep(val game: Game, val out: List<Out>, val wakeAt: Long?)

internal const val NOT_HOST = "Only the host can do that."
internal const val STARTED = "The game has already started."
internal const val FULL = "The room is full."
internal const val NO_LOOK = "That fish does not exist."
internal const val LOBBY_ONLY = "That can be changed in the lobby only."
internal const val STARTING = "The game is starting."
internal const val NO_PLAYERS = "No player has joined yet."
internal const val NOT_STARTED = "The game has not started."
internal const val ALREADY_PAUSED = "The game is already paused."
internal const val PAUSE_SET = "The game will pause before the next question."
internal const val NOT_PAUSED = "The game is not paused."
internal const val NOBODY = "No player is connected."
internal const val START_FAILED = "The game could not start. Try again."
internal const val NO_QUESTIONS = "This quiz has no questions."
internal const val OVER = "This game has ended."

/** A new lobby of [host], opened at [at]. */
fun openGame(rules: Rules, host: String, at: Long) = Game(Room(rules, emptyList(), lastAt = at), host, at)

/**
 * [person] connected at [at] with [look], the look of their latest player row in the course, or the fish they
 * picked. A new person gets a player row with the next slot, in the lobby and in a running game alike (joining
 * late: 0 points, no member of the question open now, a member of the next); while the Start save is in flight,
 * or in a full room, a new person is turned away. A person with a row is connected again. The host gets no row by
 * connecting.
 */
fun join(game: Game, person: String, look: String, at: Long): GameStep {
    if (game.isOver) return GameStep(game, listOf(Out.Turned(person, OVER)), null)
    val step = joinOpen(game, person, look, at)
    return if (step.game.isOver && step.out.none { it is Out.Turned }) step.copy(out = step.out + Out.Turned(person, OVER)) else step
}

private fun joinOpen(game: Game, person: String, look: String, at: Long): GameStep = event(game, at) { g, t, out ->
    val rules = g.room.rules
    when {
        playerOf(g, person) != null -> reconnect(g, person, t, out)
        person == g.host -> g.copy(looks = g.looks + (person to (g.looks[person] ?: known(rules, look))))
        g.startSave != null -> g.also { out += Out.Turned(person, STARTING) }
        rows(g) >= rules.maxPlayers -> g.also { out += Out.Turned(person, FULL) }
        else -> {
            // The open question's members stay those connected when it opened: a newcomer is none of them.
            val player = Player(person, rows(g))
            val ng = g.copy(room = g.room.copy(players = g.room.players + player), looks = g.looks + (person to known(rules, look)))
            arrived(roster(save(ng, SaveKind.JOIN, out), out), t, out)
        }
    }
}

/**
 * Whether [person], arriving now, would be a new player of a running game: no row, not the host, a free slot.
 * The live room asks a person who may pick a fish to pick one first only then; [join] still decides.
 */
fun joinsLate(game: Game, person: String): Boolean =
    !game.isOver && game.state == GameState.RUNNING && playerOf(game, person) == null && person != game.host &&
        rows(game) < game.room.rules.maxPlayers

/** [person]'s connection closed at [at]. A newer connection of the same person must not report this. */
fun leave(game: Game, person: String, at: Long): GameStep = event(game, at) { g, t, out ->
    if (playerOf(g, person)?.connected != true) return@event g
    var ng = absorb(g, setConnected(g.room, person, false, t), out)
    if (ng.state == GameState.RUNNING && ng.room.players.none { it.connected }) ng = ng.copy(emptySince = t)
    roster(ng, out)
}

/** [person] picked [look], in the lobby only. */
fun setLook(game: Game, person: String, look: String, at: Long): GameStep = event(game, at) { g, _, out ->
    when {
        playerOf(g, person) == null -> g
        g.state != GameState.LOBBY || g.startSave != null -> refuse(g, person, LOBBY_ONLY, out)
        look !in g.room.rules.looks -> refuse(g, person, NO_LOOK, out)
        g.looks[person] == look -> g
        else -> roster(save(g.copy(looks = g.looks + (person to look)), SaveKind.LOOK, out), out)
    }
}

/** The host chose Play ([plays]) or Watch, in the lobby only. Their row is kept while they watch. */
fun setMode(game: Game, person: String, plays: Boolean, at: Long): GameStep = event(game, at) { g, _, out ->
    val rules = g.room.rules
    when {
        person != g.host -> refuse(g, person, NOT_HOST, out)
        g.state != GameState.LOBBY || g.startSave != null -> refuse(g, person, LOBBY_ONLY, out)
        plays == g.hostPlays -> g
        plays && g.benched == null && rows(g) >= rules.maxPlayers -> refuse(g, person, FULL, out)
        plays -> {
            val row = (g.benched ?: Player(person, rows(g))).copy(connected = true)
            val ng = g.copy(
                room = g.room.copy(players = (g.room.players + row).sortedBy { it.slot }), benched = null, hostPlays = true,
                looks = g.looks + (person to (g.looks[person] ?: rules.looks.first()))
            )
            roster(save(ng, SaveKind.MODE, out), out)
        }
        else -> {
            val row = playerOf(g, person)!!
            val ng = g.copy(room = g.room.copy(players = g.room.players - row), benched = row, hostPlays = false)
            roster(save(ng, SaveKind.MODE, out), out)
        }
    }
}

/**
 * The host asked to start with [questions], the quiz as copied into the game, at [at]. The hook orders are drawn
 * from [random] now. The game starts only when [saveDone] answers OK to the Start save; until then the lobby
 * takes no join of a new person, no look and no mode.
 */
fun askStart(game: Game, person: String, questions: List<Question>, at: Long, random: Random): GameStep =
    event(game, at) { g, t, out ->
        when {
            person != g.host -> refuse(g, person, NOT_HOST, out)
            g.state != GameState.LOBBY -> refuse(g, person, STARTED, out)
            g.startSave != null -> refuse(g, person, STARTING, out)
            g.room.players.isEmpty() -> refuse(g, person, NO_PLAYERS, out)
            g.room.players.none { it.connected } -> refuse(g, person, NOBODY, out)
            questions.isEmpty() -> refuse(g, person, NO_QUESTIONS, out)
            else -> {
                val orders = questions.map { if (it.kind == Kind.CHOICE) hookOrder(g.room.rules, it.options.size, random) else emptyList() }
                val ng = g.copy(questions = questions, orders = orders, startedAt = t, lastActivity = t)
                val saved = save(ng, SaveKind.START, out, GameState.RUNNING)
                saved.copy(startSave = saved.saves)
            }
        }
    }

/**
 * The caller's answer to save [id] at [at]. A refused save of any kind stops the game. The Start save's OK starts
 * the game with the start countdown: a break from [at] to [at] plus `startMs`, marked first, after which question 1
 * opens as after any break. Its failure leaves the lobby as it was and tells the host.
 */
fun saveDone(game: Game, id: Long, result: SaveResult, at: Long): GameStep {
    val out = mutableListOf<Out>()
    if (game.stopped) return GameStep(game, out, null)
    val t = maxOf(at, game.room.lastAt)
    var g = clamp(advance(game, t, out), t)
    when {
        result == SaveResult.REFUSED -> {
            g = g.copy(stopped = true)
            out += Out.Stop
        }
        id != g.startSave || g.state != GameState.LOBBY -> {}
        result == SaveResult.FAILED -> {
            g = g.copy(startSave = null, questions = emptyList(), orders = emptyList(), startedAt = null, lastActivity = g.openedAt)
            out += Out.Refused(g.host, START_FAILED)
        }
        else -> {
            g = g.copy(startSave = null, state = GameState.RUNNING)
            if (g.room.players.none { it.connected }) g = g.copy(emptySince = t)
            g = startRest(g, Out.Break(t + g.room.rules.startMs, null, emptyList(), first = true), t, out)
        }
    }
    return GameStep(g, out, nextDue(g)?.first)
}

/** The host's Pause: it takes effect when the next break ends, or now while the game waits for a player. */
fun pause(game: Game, person: String, at: Long): GameStep = event(game, at) { g, t, out ->
    val rules = g.room.rules
    when {
        person != g.host -> refuse(g, person, NOT_HOST, out)
        g.state != GameState.RUNNING -> refuse(g, person, NOT_STARTED, out)
        g.wait?.kind == WaitKind.PAUSE || g.wait?.kind == WaitKind.RESTART -> refuse(g, person, ALREADY_PAUSED, out)
        g.wait?.kind == WaitKind.NO_PLAYER -> {
            val until = t + rules.pauseMaxMs
            out += Out.Paused(until)
            save(g.copy(wait = Wait(WaitKind.PAUSE, t, until), lastActivity = t), SaveKind.PAUSE, out)
        }
        g.pauseAsked -> refuse(g, person, PAUSE_SET, out)
        else -> g.copy(pauseAsked = true)
    }
}

/** The host's Resume: lifts a pause or the wait after a restart, or takes back a Pause not yet in effect. */
fun resume(game: Game, person: String, at: Long): GameStep = event(game, at) { g, t, out ->
    when {
        person != g.host -> refuse(g, person, NOT_HOST, out)
        g.state != GameState.RUNNING -> refuse(g, person, NOT_STARTED, out)
        g.wait?.kind == WaitKind.PAUSE || g.wait?.kind == WaitKind.RESTART -> lift(g, t, out)
        g.pauseAsked -> g.copy(pauseAsked = false)
        g.wait?.kind == WaitKind.NO_PLAYER -> refuse(g, person, NOBODY, out)
        else -> refuse(g, person, NOT_PAUSED, out)
    }
}

/** The host's End: a lobby closes; a started game ends early, ranked as it stands. */
fun end(game: Game, person: String, at: Long): GameStep = event(game, at) { g, t, out ->
    when {
        person != g.host -> refuse(g, person, NOT_HOST, out)
        g.state == GameState.LOBBY -> close(g, t, out)
        else -> finish(g, t, true, out)
    }
}

/**
 * A tap by a connected player, by the Taps taken row: a spot in the lobby, in a break, in a lead-in and in an open
 * net question; in an open hook question's clock, the hook round's [tap], which alone takes a hook. Nothing in a
 * reveal, a pause or a wait.
 */
fun gameTap(game: Game, person: String, target: Target, at: Long): GameStep = event(game, at) { g, t, out ->
    val p = playerOf(g, person)
    val round = g.room.round?.takeIf { it.isOpen }
    val swimOnly = g.state == GameState.LOBBY || g.rest != null || round is NetRound || (round != null && t < round.clockStart)
    when {
        p == null || !p.connected || g.wait != null -> g
        swimOnly -> if (target !is Target.Spot) g else g.copy(room = takeTap(g.room, p, target, t, out) ?: g.room)
        round is HookRound -> absorb(g, tap(g.room, person, target, t), out)
        else -> g
    }
}

/** A typed answer: the net round's [answer], refused outside a running game. */
fun gameAnswer(game: Game, person: String, text: String, at: Long): GameStep = event(game, at) { g, t, out ->
    if (g.state != GameState.RUNNING) refuse(g, person, NO_QUESTION, out) else absorb(g, answer(g.room, person, text, t), out)
}

/** The caller's wake at [at], the time it really is. Everything due by then happens, each at its own time. */
fun wakeGame(game: Game, at: Long): GameStep = event(game, at) { g, _, _ -> g }

/** What [person] needs on (re)joining at [at], unfiltered. Call [wakeGame] first so nothing due is pending. */
fun snapshot(game: Game, person: String, at: Long): Snapshot {
    val round = game.room.round
    val running = game.state == GameState.RUNNING
    val phase = when {
        game.isOver -> Phase.ENDED
        game.state == GameState.LOBBY -> Phase.LOBBY
        game.wait != null -> Phase.PAUSED
        round?.isOpen == true -> if (at < round.clockStart) Phase.LEAD_IN else Phase.QUESTION
        game.revealUntil != null -> Phase.REVEAL
        game.rest != null -> Phase.BREAK
        else -> Phase.PAUSED
    }
    val current = running && round != null && (round.isOpen || game.revealUntil != null)
    return Snapshot(
        phase,
        if (current) game.question else null,
        game.room.players.mapNotNull { p -> game.room.swims[p.id]?.let { Out.Swam(p.id, it) } },
        round?.isOpen == true && running && person in round.answered,
        if (current) game.count else null,
        if (current) game.clock else null,
        if (phase != Phase.REVEAL) null else if (game.pauseAsked) game.reveal?.copy(nextAt = null) else game.reveal,
        if (phase == Phase.BREAK) game.rest else null,
        game.wait?.until,
        rosterOf(game),
        standings(game),
        member = !(current && playerOf(game, person) != null && person !in round!!.members)
    )
}

/**
 * A game read back from [saved] at [at], every player disconnected and the hook orders drawn again from
 * [random]. A running game waits before its next question: 20 s (`restartWaitMs`) after the first player's
 * return, or until the host's Resume.
 */
fun rebuild(rules: Rules, saved: Saved, at: Long, random: Random): Game {
    require(saved.state == GameState.LOBBY || saved.state == GameState.RUNNING) { "Only an unfinished game is rebuilt" }
    fun player(s: SavedPlayer) = Player(s.id, s.slot, false, s.points, s.streak, s.rightMs, s.slimed)
    val all = saved.players + listOfNotNull(saved.benched)
    val game = Game(
        room = Room(rules, saved.players.map(::player).sortedBy { it.slot }, rainbow = saved.rainbow, lastAt = at),
        host = saved.host,
        openedAt = saved.openedAt,
        hostPlays = saved.hostPlays,
        benched = saved.benched?.let(::player),
        looks = all.associate { it.id to it.look },
        state = saved.state,
        lastActivity = saved.lastActivity,
        startedAt = saved.startedAt,
        questions = saved.questions,
        orders = saved.questions.map { if (it.kind == Kind.CHOICE) hookOrder(rules, it.options.size, random) else emptyList() },
        done = saved.done
    )
    return when {
        saved.state != GameState.RUNNING -> game
        // Nothing left to ask: the wait lifts at the first wake, which ends the game.
        saved.done >= saved.questions.size -> game.copy(wait = Wait(WaitKind.RESTART, at, at), emptySince = at)
        else -> game.copy(wait = Wait(WaitKind.RESTART, at, null), emptySince = at)
    }
}

enum class Expiry { CLOSE, FINISH_EARLY }

/**
 * The Expiry row from stored times alone: a lobby is closed from [openedAt] plus `lobbyExpiryMs` on, a started
 * game finished early from [lastActivity] plus `gameExpiryMs` on. Null while neither applies.
 */
fun expiry(rules: Rules, state: GameState, openedAt: Long, lastActivity: Long, now: Long): Expiry? = when {
    state == GameState.LOBBY && now >= openedAt + rules.lobbyExpiryMs -> Expiry.CLOSE
    state == GameState.RUNNING && now >= lastActivity + rules.gameExpiryMs -> Expiry.FINISH_EARLY
    else -> null
}

/** Final places of saved rows, by the Ranking row; the host's row while the host watches is left out by the caller. */
fun finalPlaces(players: List<SavedPlayer>): Map<String, Int> =
    places(players.map { Player(it.id, it.slot, false, it.points, it.streak, it.rightMs, it.slimed) })

// ---- Inside ----

private enum class Due { ROUND, REVEAL_END, BREAK_END, WAIT_END, EMPTY, EXPIRE }

/** The next thing due with no event, and its time. */
private fun nextDue(g: Game): Pair<Long, Due>? {
    if (g.isOver) return null
    val rules = g.room.rules
    val dues = mutableListOf<Pair<Long, Due>>()
    if (g.state == GameState.LOBBY) dues += g.openedAt + rules.lobbyExpiryMs to Due.EXPIRE
    if (g.state == GameState.RUNNING) {
        wakeAt(g.room)?.let { dues += it to Due.ROUND }
        g.revealUntil?.let { dues += it to Due.REVEAL_END }
        g.rest?.let { dues += it.until to Due.BREAK_END }
        g.wait?.until?.let { dues += it to Due.WAIT_END }
        g.emptySince?.let { dues += it + rules.emptyEndMs to Due.EMPTY }
    }
    return dues.minWithOrNull(compareBy({ it.first }, { it.second }))
}

/** Everything due by [now], in time order, each at its own time. */
private fun advance(game: Game, now: Long, out: MutableList<Out>): Game {
    var g = game
    while (true) {
        val (time, due) = nextDue(g) ?: return g
        if (time > now) return g
        g = when (due) {
            Due.ROUND -> absorb(g, wake(g.room, time), out)
            Due.REVEAL_END -> afterReveal(g, time, out)
            Due.BREAK_END -> afterBreak(g, time, out)
            Due.WAIT_END -> lift(g, time, out)
            Due.EMPTY -> finish(g, time, true, out)
            Due.EXPIRE -> close(g, time, out)
        }
    }
}

private inline fun event(game: Game, at: Long, body: (Game, Long, MutableList<Out>) -> Game): GameStep {
    val out = mutableListOf<Out>()
    if (game.isOver) return GameStep(game, out, null)
    val t = maxOf(at, game.room.lastAt)
    var g = clamp(advance(game, t, out), t)
    if (!g.isOver) g = body(g, t, out)
    return GameStep(g, out, nextDue(g)?.first)
}

/** Records [t] as the latest time seen, so no later event is read as earlier. */
private fun clamp(g: Game, t: Long) = g.copy(room = g.room.copy(lastAt = maxOf(t, g.room.lastAt)))

/** Takes a round's step into the game; a question that just ended is saved and its reveal timed. */
private fun absorb(g: Game, step: Step, out: MutableList<Out>): Game {
    val wasOpen = g.room.round?.isOpen == true
    var ng = g.copy(room = step.room)
    for (o in step.out) {
        out += o
        ng = when (o) {
            is Out.Opened -> ng.copy(question = o, count = null, clock = null, reveal = null)
            is Out.Count -> ng.copy(count = o)
            is Out.Clock -> ng.copy(clock = o)
            else -> ng
        }
    }
    val round = ng.room.round
    if (wasOpen && round != null && !round.isOpen) ng = questionEnded(ng, round.reveal!!, out)
    return ng
}

/**
 * A question ended: the reveal gets its `nextAt` and the result is saved. After a hook question every fish's swim
 * as it stands, the places of the fish that bit included, follows the reveal at once, one [Out.Swam] per player,
 * each marked [Out.Swam.toAll]: the only swims ever marked.
 */
private fun questionEnded(g: Game, reveal: Reveal, out: MutableList<Out>): Game {
    val done = g.done + 1
    val revealMs = g.room.rules.revealMs
    val nextAt = if (done >= g.questions.size || g.pauseAsked) null else reveal.endedAt + revealMs
    val i = out.indexOfLast { it is Out.Revealed }
    val revealed = (out[i] as Out.Revealed).copy(nextAt = nextAt)
    out[i] = revealed
    var room = g.room
    if (room.round is HookRound) {
        val swims = mutableListOf<Out>()
        room = holdSwims(room, reveal.endedAt, swims)
        out.addAll(i + 1, swims.map { (it as Out.Swam).copy(toAll = true) })
    }
    val ng = g.copy(room = room, done = done, revealUntil = reveal.endedAt + revealMs, lastActivity = reveal.endedAt, reveal = revealed)
    return save(ng, SaveKind.QUESTION_END, out)
}

/** The reveal ended at [t]: after the last question the game ends; otherwise a break starts. */
private fun afterReveal(game: Game, t: Long, out: MutableList<Out>): Game {
    val g = game.copy(revealUntil = null)
    if (g.done >= g.questions.size) return finish(g, t, false, out)
    val room = g.room
    return startRest(g, Out.Break(t + room.rules.breakMs, room.rainbow, room.players.filter { it.slimed }.map { it.id }), t, out)
}

/** A break, [rest], starts at [t]: sent, then every fish's swim as it stands, no fish moved. */
private fun startRest(g: Game, rest: Out.Break, t: Long, out: MutableList<Out>): Game {
    out += rest
    return g.copy(room = holdSwims(g.room, t, out), rest = rest)
}

/** The break ended at [t]: a Pause asked takes effect, else the next question opens or the game waits for a player. */
private fun afterBreak(game: Game, t: Long, out: MutableList<Out>): Game {
    val g = game.copy(rest = null)
    return when {
        g.pauseAsked -> {
            val until = t + g.room.rules.pauseMaxMs
            out += Out.Paused(until)
            save(g.copy(pauseAsked = false, wait = Wait(WaitKind.PAUSE, t, until), lastActivity = t), SaveKind.PAUSE, out)
        }
        else -> openNext(g, t, out)
    }
}

/** Opens the next question at [t], or waits for a player while none is connected. Never called with no question left. */
private fun openNext(g: Game, t: Long, out: MutableList<Out>): Game {
    if (g.room.players.none { it.connected }) {
        if (g.wait?.kind == WaitKind.NO_PLAYER) return g
        out += Out.Paused(null)
        return g.copy(wait = Wait(WaitKind.NO_PLAYER, t, null))
    }
    val q = g.questions[g.done]
    val n = g.done + 1
    val step = if (q.kind == Kind.CHOICE) openHookOrdered(g.room, n, q, t) { g.orders[g.done] } else openNet(g.room, n, q, t)
    val asker = if (q.kind == Kind.CHOICE) g.questions.take(g.done).count { it.kind == Kind.CHOICE } % 4 else 3
    val patched = step.copy(out = step.out.map { if (it is Out.Opened) it.copy(of = g.questions.size, asker = asker) else it })
    return absorb(g.copy(wait = null), patched, out)
}

/** A pause or the restart wait ends at [t]: the next question opens, the game waits for a player, or, with no question left, it ends. */
private fun lift(game: Game, t: Long, out: MutableList<Out>): Game {
    if (game.done >= game.questions.size) return finish(game.copy(wait = null), t, false, out)
    val g = save(game.copy(wait = null, lastActivity = t), SaveKind.RESUME, out)
    if (g.room.players.none { it.connected }) {
        out += Out.Paused(null)
        return g.copy(wait = Wait(WaitKind.NO_PLAYER, t, null))
    }
    out += Out.Resumed
    return openNext(g, t, out)
}

private fun reconnect(g: Game, person: String, t: Long, out: MutableList<Out>): Game {
    if (playerOf(g, person)!!.connected) return g
    return arrived(roster(absorb(g, setConnected(g.room, person, true, t), out), out), t, out)
}

/**
 * A player is connected at [t], back or new. In a running game: nobody is missing any more, the wait for a player
 * lifts and the next question opens, and the wait after a restart learns its end.
 */
private fun arrived(g: Game, t: Long, out: MutableList<Out>): Game {
    var ng = g.copy(emptySince = null)
    if (ng.state != GameState.RUNNING) return ng
    val wait = ng.wait
    if (wait?.kind == WaitKind.NO_PLAYER) {
        out += Out.Resumed
        ng = openNext(ng.copy(wait = null), t, out)
    } else if (wait?.kind == WaitKind.RESTART && wait.until == null) {
        val until = t + ng.room.rules.restartWaitMs
        out += Out.Paused(until)
        ng = ng.copy(wait = wait.copy(until = until))
    }
    return ng
}

/** Ends the game at [t]. With no question left it is never early: the questions ran out. */
private fun finish(g: Game, t: Long, early: Boolean, out: MutableList<Out>): Game {
    val ng = g.copy(
        state = GameState.FINISHED, finishedAt = t, endedEarly = early && g.done < g.questions.size, wait = null, revealUntil = null,
        rest = null, pauseAsked = false, emptySince = null, lastActivity = t
    )
    out += Out.Ended(ng.endedEarly, standings(ng))
    return save(ng, SaveKind.END, out)
}

private fun close(g: Game, t: Long, out: MutableList<Out>): Game {
    val ng = g.copy(state = GameState.CLOSED, finishedAt = t, startSave = null)
    out += Out.Closed
    return save(ng, SaveKind.CLOSE, out)
}

private fun save(g: Game, kind: SaveKind, out: MutableList<Out>, state: GameState = g.state): Game {
    val id = g.saves + 1
    val place = if (state == GameState.FINISHED) places(g.room.players) else emptyMap()
    fun row(p: Player) = SavedPlayer(p.id, lookOf(g, p.id), p.slot, p.points, p.streak, p.rightMs, p.slimed, place[p.id])
    val saved = Saved(
        state, g.host, g.hostPlays, g.questions, g.done, g.openedAt, g.lastActivity, g.startedAt, g.finishedAt,
        g.endedEarly, g.room.rainbow, g.room.players.map(::row), g.benched?.let(::row)
    )
    out += Out.Save(id, kind, saved)
    return g.copy(saves = id)
}

private fun refuse(g: Game, person: String, reason: String, out: MutableList<Out>): Game {
    out += Out.Refused(person, reason)
    return g
}

private fun roster(g: Game, out: MutableList<Out>): Game {
    out += Out.Roster(rosterOf(g))
    return g
}

private fun rosterOf(g: Game) = g.room.players.map { RosterEntry(it.id, lookOf(g, it.id), it.slot, it.connected) }

private fun standings(g: Game): List<Standing> {
    val place = places(g.room.players)
    return g.room.players.map { Standing(it.id, lookOf(g, it.id), it.points, it.streak, place.getValue(it.id)) }
        .sortedBy { it.place }
}

private fun playerOf(g: Game, person: String) = g.room.players.find { it.id == person }

/** Player rows held, the host's benched row included: the next slot. */
private fun rows(g: Game) = g.room.players.size + (if (g.benched != null) 1 else 0)

private fun lookOf(g: Game, person: String) = g.looks[person] ?: g.room.rules.looks.first()

private fun known(rules: Rules, look: String) = if (look in rules.looks) look else rules.looks.first()
