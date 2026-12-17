package com.example.lib4gz.fisher.live

import com.example.lib4gz.fisher.engine.Game
import com.example.lib4gz.fisher.engine.GameState
import com.example.lib4gz.fisher.engine.GameStep
import com.example.lib4gz.fisher.engine.OVER
import com.example.lib4gz.fisher.engine.Out
import com.example.lib4gz.fisher.engine.Reveal
import com.example.lib4gz.fisher.engine.Rules
import com.example.lib4gz.fisher.engine.START_FAILED
import com.example.lib4gz.fisher.engine.STARTING
import com.example.lib4gz.fisher.engine.SaveKind
import com.example.lib4gz.fisher.engine.SaveResult
import com.example.lib4gz.fisher.engine.Target
import com.example.lib4gz.fisher.engine.askStart
import com.example.lib4gz.fisher.engine.end
import com.example.lib4gz.fisher.engine.gameAnswer
import com.example.lib4gz.fisher.engine.gameTap
import com.example.lib4gz.fisher.engine.join
import com.example.lib4gz.fisher.engine.joinsLate
import com.example.lib4gz.fisher.engine.leave
import com.example.lib4gz.fisher.engine.pause
import com.example.lib4gz.fisher.engine.rebuild
import com.example.lib4gz.fisher.engine.resume
import com.example.lib4gz.fisher.engine.saveDone
import com.example.lib4gz.fisher.engine.setLook
import com.example.lib4gz.fisher.engine.setMode
import com.example.lib4gz.fisher.engine.snapshot
import com.example.lib4gz.fisher.engine.wakeGame
import com.example.lib4gz.fisher.model.entity.FisherGameQuestion
import com.example.lib4gz.fisher.service.SaveAnswer
import com.example.lib4gz.fisher.service.TakenGame
import org.slf4j.LoggerFactory
import java.security.SecureRandom
import java.util.concurrent.Executor
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit

/** A message from a signed-in person, its shape already checked. */
sealed interface Command {
    data object Ping : Command
    data class Look(val id: String) : Command
    data class Mode(val plays: Boolean) : Command
    data object Start : Command
    data object Pause : Command
    data object Resume : Command
    data object End : Command
    data class Tap(val target: Target) : Command
    data class Answer(val text: String) : Command
    /** The fish picked on the fish screen, taken only from a connection asked to choose. */
    data class Enter(val look: String) : Command
}

/**
 * What every room of a registry shares. [blocking] runs the reads, [saves] the saves. [checkWaitMs] bounds an
 * arrival's wait for a check of the row. [retire] takes a room out of the registry.
 */
class RoomEnv(
    val rules: Rules,
    val backend: LiveBackend,
    val clock: LiveClock,
    val random: SecureRandom,
    val roomThreads: Executor,
    val blocking: Executor,
    val saves: Executor,
    val timer: ScheduledExecutorService,
    val saveRetryMs: List<Long>,
    val graceMs: Long,
    val checkWaitMs: Long = LiveRooms.CHECK_WAIT_MS,
    val retire: (LiveRoom) -> Unit
)

/**
 * One course's room on the live server: the engine's [Game] and the connections of its people.
 *
 * Every field below is touched on the room's thread alone, a [SerialQueue]: [connected], [received] and
 * [closed] only post to it. That thread never waits on the database or a socket. What blocks (finding and
 * taking over the game, a person's name and look, the questions at Start, every save) runs on
 * [RoomEnv.blocking] or [RoomEnv.saves] and comes back as a task on the room's thread. One timer for the whole
 * server posts each wake. A room holds one game for its whole life: rebuilt once from the database when its
 * first person arrives, so every save it answers came from that game.
 *
 * Every time handed to the engine is read where its event happens, before the task is posted, never when the
 * room's thread runs it: a task that runs late would otherwise carry its delay into every event queued behind
 * it, and a tap sent before the deadline would be read as after it.
 */
class LiveRoom(val courseId: String, private val env: RoomEnv) {

    private val queue = SerialQueue(env.roomThreads)

    // ---- Called from the connection layer's threads: each only posts ----

    // Each reads its time here, at the seam: a sign-in and a close as they happen, a message at its receipt.

    fun connected(handle: LiveHandle) {
        val at = env.clock.now()
        queue.post { event { onConnected(handle, at) } }
    }

    fun received(handle: LiveHandle, command: Command, at: Long) = queue.post { event { onReceived(handle, command, at) } }

    fun closed(handle: LiveHandle) {
        val at = env.clock.now()
        queue.post { event { onClosed(handle, at) } }
    }

    /** A check connection (`auth` with `check: true`): the room reads its row again, then closes it. It joins nothing. */
    fun check(handle: LiveHandle) = queue.post { event { onCheck(handle) } }

    // ---- The room's thread from here on ----

    private enum class Load { NOT_STARTED, LOADING, READY, NONE }

    /**
     * JOINING: waiting for the game or the person's name and look. CHOOSING: sent `choose`, waiting for `enter`;
     * no player, sent nothing of the game, its messages but `enter` dropped. IN: joined, sent to. OUT: closing,
     * never sent to.
     */
    private enum class State { JOINING, CHOOSING, IN, OUT }

    /**
     * [picked] is the fish taken from `enter`, set once, when the member leaves CHOOSING. [arrival] is the member's
     * place in [arrivals], counted again at `enter`: it joins only once [checkedUpTo] has reached it.
     */
    private class Member(val handle: LiveHandle, val person: String) {
        var state = State.JOINING
        val pending = ArrayList<Pair<Command, Long>>()
        var picked: String? = null
        var arrival = 0
    }

    /** One save to write; [copy] is the START save's copy of the questions. */
    private class PendingSave(val save: Out.Save, val copy: List<FisherGameQuestion>?)

    private var load = Load.NOT_STARTED
    private var gameId = ""
    private var quizId = ""
    private var counter = 0
    private var game: Game? = null
    private var lastAt = Long.MIN_VALUE

    /** Every connection of this room not yet closed, in arrival order; [current] is each person's newest. */
    private val members = LinkedHashMap<LiveHandle, Member>()
    private val current = HashMap<String, LiveHandle>()
    private val names = HashMap<String, String>()
    private val startLooks = HashMap<String, String>()
    private val lookingUp = HashSet<String>()
    /** Each person's `look` and `mode` messages taken in the last second, by time. */
    private val lookTimes = HashMap<String, ArrayDeque<Long>>()
    /**
     * The hook each player's fish bit in the current or last question, from its `Out.Locked` (a bite at the question's
     * end included), emptied when the next question opens: the `hook` of each reveal line. Outputs are dispatched in
     * order, so a reveal and the next question in one step still read the right question's bites.
     */
    private val bitten = HashMap<String, Int>()

    private val saves = ArrayDeque<PendingSave>()
    private var saving = false
    private var startCopy: List<FisherGameQuestion>? = null
    private var startFetching = false
    private var stopped = false
    /** From a REFUSED save's answer: the game's row says its host closed it over REST. Worded in [stop]'s close. */
    private var closedByHost = false

    /**
     * The check rule: nobody joins on a row this room has not read since they came. Every arrival (a connection, an
     * `enter`, a check connection) takes the next number of [arrivals]; [checkedUpTo] is the last one a read of the row
     * made after it covers, the load's takeover included. One read at a time ([checking]); those who come during it
     * share the next. A read that fails, or is still out after [RoomEnv.checkWaitMs] ([checkLate]), lets them join
     * unread, as before the rule: the save fence still stops a stale room at its next save.
     */
    private var arrivals = 0
    private var checkedUpTo = 0
    private var checking = false
    private var checkLate = false
    private var checkTask: ScheduledFuture<*>? = null
    /** Counts the reads: a wait timer acts only for the read it was armed for, never a later one. */
    private var checkRound = 0
    /** Check connections waiting for a read made after they came, with their number of [arrivals]. */
    private val probes = ArrayList<Pair<LiveHandle, Int>>()

    private var wakeAt: Long? = null
    private var wakeTask: ScheduledFuture<*>? = null
    private var graceTask: ScheduledFuture<*>? = null
    private var gone = false

    private inline fun event(body: () -> Unit) {
        body()
        maybeRetire()
    }

    /**
     * The time handed to the engine: [at], the event's own time, or the latest time already handed over when
     * that is later. The room's thread never reads the clock for the engine.
     */
    private fun stamp(at: Long): Long {
        lastAt = maxOf(lastAt, at)
        return lastAt
    }

    private fun onConnected(handle: LiveHandle, at: Long) {
        if (gone) {
            handle.close(LiveProtocol.ROOM_CLOSED, ROOM_GONE)
            return
        }
        val person = handle.userId
        val member = Member(handle, person)
        member.arrival = ++arrivals
        members[handle] = member
        // One person, two connections: the newest wins. The older one's close is not that person leaving.
        current.put(person, handle)?.takeIf { it !== handle }?.let { older ->
            members[older]?.state = State.OUT
            older.close(LiveProtocol.TAKEN_OVER, TAKEN_OVER)
        }
        if (load == Load.NOT_STARTED) startLoad() else needCheck()
        lookUp(person)
        tryJoin(member, at)
    }

    private fun onCheck(handle: LiveHandle) {
        if (gone || load == Load.NONE) return handle.close(LiveProtocol.CHECKED, LiveRooms.CHECKED)
        probes += handle to ++arrivals
        needCheck()
    }

    private fun onReceived(handle: LiveHandle, command: Command, at: Long) {
        if (command == Command.Ping) {
            handle.send(pongText())
            return
        }
        val member = members[handle] ?: return
        if (gone) return
        // `enter` is taken only while choosing, and dropped in every other state, never kept for later.
        if (command is Command.Enter) return enter(member, command.look, at)
        when (member.state) {
            State.JOINING -> if (member.pending.size < MAX_PENDING) {
                member.pending += command to at
            } else {
                member.state = State.OUT
                handle.close(LiveProtocol.NOT_UNDERSTOOD, TOO_MANY)
            }
            State.CHOOSING -> {}
            State.IN -> handle(member, command, at)
            State.OUT -> {}
        }
    }

    private fun onClosed(handle: LiveHandle, at: Long) {
        val member = members.remove(handle) ?: return
        if (current[member.person] !== handle) return
        current.remove(member.person)
        val g = game
        if (member.state == State.IN && g != null && !gone) apply(leave(g, member.person, stamp(at)))
    }

    // ---- Loading the game: the first person's arrival ----

    private fun startLoad() {
        load = Load.LOADING
        // The takeover reads the row after everyone counted so far came: it is their check.
        val covers = arrivals
        offThread({
            // The takeover's time, read on the blocking thread as it happens.
            val taken = env.backend.unfinishedGame(courseId)?.let { env.backend.takeOver(it, env.clock.now()) }
            val people = taken?.saved?.let { s -> (s.players + listOfNotNull(s.benched)).map { it.id } + s.host }.orEmpty()
            taken to env.backend.shownNames(people)
        }, { (taken, known), at -> loaded(taken, known, covers, at) }) { e ->
            log.error("Tangerine Fisher could not load the room of course {}", courseId, e)
            load = Load.NONE
            closeAll(LiveProtocol.SERVER_ERROR, SERVER_ERROR)
        }
    }

    private fun loaded(taken: TakenGame?, known: Map<String, String>, covers: Int, at: Long) {
        if (taken == null) {
            load = Load.NONE
            closeAll(LiveProtocol.REFUSED, NO_ROOM)
            return
        }
        checkedUpTo = covers
        gameId = taken.id
        quizId = taken.quizId
        counter = taken.counter
        known.forEach { (id, name) -> names.putIfAbsent(id, name) }
        val t = stamp(at)
        game = rebuild(env.rules, taken.saved, t, env.random)
        load = Load.READY
        apply(wakeGame(game!!, t))
        // Whoever came while the takeover was out waits for a read of its own.
        needCheck()
        members.values.toList().forEach { tryJoin(it, t) }
    }

    // ---- The check rule: a read of the row made after each arrival, before it joins ----

    /** Reads the row unless a read is out or nobody waits for one; a read out is followed by another when it answers. */
    private fun needCheck() {
        if (load != Load.READY || arrivals <= checkedUpTo) return
        if (checking) {
            // The read out is late: whoever comes now joins unread too (the caller tries the join).
            if (checkLate) passUnread()
            return
        }
        checking = true
        val round = ++checkRound
        val covers = arrivals
        val id = gameId
        val count = counter
        offThread({ env.backend.check(id, count) }, { answer, at -> checked(covers, answer, at) }) { e ->
            if (checkLate) log.debug("Tangerine Fisher's late check of game {} failed", id, e)
            else log.warn("Tangerine Fisher could not check game {}; those waiting join unread", id, e)
            checked(covers, SaveAnswer(SaveResult.FAILED), lastAt, logged = true)
        }
        checkTask = try {
            env.timer.schedule({
                // The time the wait ran out, read as the timer fires.
                val at = env.clock.now()
                queue.post { event { if (!gone && checking && !checkLate && round == checkRound) late(at) } }
            }, env.checkWaitMs, TimeUnit.MILLISECONDS)
        } catch (e: RejectedExecutionException) {
            null
        }
    }

    /** The read out has not answered within [RoomEnv.checkWaitMs]: everyone waiting joins unread, and so does whoever comes before it answers. */
    private fun late(at: Long) {
        checkLate = true
        log.warn("Tangerine Fisher's check of game {} is still out after {} ms; those waiting join unread", gameId, env.checkWaitMs)
        passUnread()
        members.values.toList().forEach { tryJoin(it, at) }
    }

    private fun passUnread() {
        checkedUpTo = arrivals
        releaseProbes(arrivals)
    }

    /**
     * A check's answer for everyone up to [covers]. OK: they join. REFUSED: the row was ended over REST or taken over
     * elsewhere since this room took it, so the room stops as for a refused save, its reason included. FAILED: they
     * join unread, with one warning, as before the check rule; the next arrival reads again.
     */
    private fun checked(covers: Int, answer: SaveAnswer, at: Long, logged: Boolean = false) {
        val wasLate = checkLate
        checking = false
        checkLate = false
        checkTask?.cancel(false)
        checkTask = null
        when (answer.result) {
            SaveResult.REFUSED -> {
                closedByHost = answer.closedByHost
                stop()
                return
            }
            SaveResult.OK -> {}
            SaveResult.FAILED -> if (!logged && !wasLate) log.warn("Tangerine Fisher could not check game {}; those waiting join unread", gameId)
        }
        checkedUpTo = maxOf(checkedUpTo, covers)
        releaseProbes(checkedUpTo)
        members.values.toList().forEach { tryJoin(it, at) }
        needCheck()
    }

    /** Closes the check connections up to [upTo]: their read is answered. */
    private fun releaseProbes(upTo: Int) {
        val done = probes.filter { it.second <= upTo }
        probes.removeAll(done)
        done.forEach { it.first.close(LiveProtocol.CHECKED, LiveRooms.CHECKED) }
    }

    // ---- Joining ----

    /** A person's shown name and start look, read once, at their first join to this room. */
    private fun lookUp(person: String) {
        if ((person in names && person in startLooks) || !lookingUp.add(person)) return
        offThread({
            env.backend.shownNames(listOf(person))[person].orEmpty() to env.backend.startLook(person, courseId)
        }, { (name, look), at ->
            lookingUp.remove(person)
            names[person] = name
            startLooks[person] = look
            members.values.filter { it.person == person }.forEach { tryJoin(it, at) }
        }) { e ->
            lookingUp.remove(person)
            log.error("Tangerine Fisher could not read a person's name or look", e)
            members.values.filter { it.person == person && it.state == State.JOINING }.forEach {
                it.state = State.OUT
                it.handle.close(LiveProtocol.SERVER_ERROR, SERVER_ERROR)
            }
        }
    }

    /**
     * Joins [member] once the game, their name and their look are all known, and they are still the newest. [at]
     * is the time of the event that made the last of them known. A new person of a running game whose page can
     * show the fish screen is asked to pick a fish first (`choose`) and joins at their `enter`; every check of the
     * join is made then, by the engine, as for anyone.
     */
    private fun tryJoin(member: Member, at: Long) {
        val g = game ?: return
        val person = member.person
        if (gone || member.state != State.JOINING || current[person] !== member.handle) return
        if (member.arrival > checkedUpTo) return
        val look = startLooks[person] ?: return
        if (person !in names) return
        val t = stamp(at)
        // What fell due goes out first, to those already in, so the snapshot below needs no wake of its own.
        apply(wakeGame(g, t))
        val woken = game!!
        if (woken.isOver) return endedFor(member, woken, t)
        if (member.handle.chooses && member.picked == null && joinsLate(woken, person)) {
            member.state = State.CHOOSING
            member.pending.clear()
            member.handle.send(LiveMessages.text(LiveMessages.choose(look)))
            return
        }
        val step = join(woken, person, member.picked ?: look, t)
        if (step.out.any { it is Out.Turned && it.person == person }) return apply(step)
        member.state = State.IN
        game = step.game
        member.handle.send(joinedText(person, t))
        dispatch(step.out)
        // A second tab and a host's join change no roster, and the newcomer needs one all the same.
        if (step.out.none { it is Out.Roster }) member.handle.send(rosterText())
        arm(step.wakeAt)
        val pending = member.pending.toList()
        member.pending.clear()
        for ((command, at) in pending) if (member.state == State.IN) handle(member, command, at)
    }

    /**
     * The fish [look] picked by a choosing [member] at [at]: an id that is no fish means the start look. The member
     * joins now, by the same path as any other; `enter` in any other state is dropped.
     */
    private fun enter(member: Member, look: String, at: Long) {
        if (member.state != State.CHOOSING) return
        member.picked = look.takeIf { it in env.rules.looks } ?: startLooks[member.person] ?: env.rules.looks.first()
        member.state = State.JOINING
        // The join comes now: it waits for a read of the row made after the enter.
        member.arrival = ++arrivals
        needCheck()
        tryJoin(member, at)
    }

    /**
     * A person who comes back to a game that is over. One of its players, or its host, still gets the ranking
     * of a finished game before the close, so a player who dropped in the last reveal sees the result.
     */
    private fun endedFor(member: Member, g: Game, t: Long) {
        member.state = State.OUT
        if (g.stopped || g.state == GameState.CLOSED) {
            member.handle.closeWhenSent(LiveProtocol.ROOM_CLOSED, ROOM_GONE)
            return
        }
        val person = member.person
        val inGame = person == g.host || g.room.players.any { it.id == person } || g.benched?.id == person
        if (inGame) {
            member.handle.send(joinedText(person, t))
            val ranking = snapshot(g, person, t).standings
            member.handle.send(LiveMessages.text(LiveMessages.ended(g.endedEarly, ranking, ::nameOf)))
        }
        member.handle.closeWhenSent(LiveProtocol.REFUSED, OVER)
    }

    /**
     * The snapshot is the game at [t], the join's time. `now` is the clock read as the message is built for sending,
     * for the browser's clock offset alone: a join handled late would otherwise set every countdown of the session late.
     */
    private fun joinedText(person: String, t: Long): String {
        val g = game!!
        val seen = HiddenPhase.filter(g, person, snapshot(g, person, t))
        return LiveMessages.text(LiveMessages.joined(person, g.host, g.hostPlays, env.clock.now(), env.rules, LiveMessages.snapshot(seen, bitten)))
    }

    /** `now` is the clock read as the pong is built for sending, for the browser's clock offset alone. */
    private fun pongText() = LiveMessages.text(LiveMessages.pong(env.clock.now()))

    private fun rosterText(): String = LiveMessages.text(LiveMessages.roster(snapshot(game!!, "", lastAt).roster, ::nameOf))

    private fun nameOf(person: String) = names[person].orEmpty()

    // ---- Messages ----

    private fun handle(member: Member, command: Command, at: Long) {
        val g = game ?: return
        val person = member.person
        val t = stamp(at)
        when (command) {
            is Command.Look -> if (lookTaken(person, t)) apply(setLook(g, person, command.id, t))
            is Command.Mode -> if (lookTaken(person, t)) apply(setMode(g, person, command.plays, t))
            Command.Start -> start(member, g, t)
            Command.Pause -> apply(pause(g, person, t))
            Command.Resume -> apply(resume(g, person, t))
            Command.End -> apply(end(g, person, t))
            is Command.Tap -> apply(gameTap(g, person, command.target, t))
            is Command.Answer -> apply(gameAnswer(g, person, command.text, t))
            Command.Ping -> member.handle.send(pongText())
            is Command.Enter -> {}   // taken before the state is read, never here
        }
    }

    /**
     * A `look` or a `mode` from [person] at [t] is taken when fewer than [LiveProtocol.LOOKS_PER_SECOND] were
     * taken in the second up to [t]; the others are dropped, unanswered, as the engine drops extra taps. Each
     * one taken sends a roster to everyone and asks for a save.
     */
    private fun lookTaken(person: String, t: Long): Boolean {
        val times = lookTimes.getOrPut(person) { ArrayDeque() }
        while (times.isNotEmpty() && times.first() <= t - 1_000) times.removeFirst()
        if (times.size >= LiveProtocol.LOOKS_PER_SECOND) return false
        times.addLast(t)
        return true
    }

    /**
     * Start reads the quiz off the room's thread, then asks the engine. A Start the engine would refuse with no
     * questions (not the host, not a lobby, a Start in flight, no player connected, a game over) is refused at
     * once by the engine, which reads no random number for a refusal: the quiz's row lock is never taken for
     * it. The START save carries the copy from that same read.
     */
    private fun start(member: Member, g: Game, t: Long) {
        val refusedAnyway = member.person != g.host || g.isOver || g.state != GameState.LOBBY || g.startSave != null ||
            g.room.players.none { it.connected }
        if (refusedAnyway) return apply(askStart(g, member.person, emptyList(), t, env.random))
        if (startFetching) {
            member.handle.send(LiveMessages.text(LiveMessages.refused(STARTING)))
            return
        }
        startFetching = true
        val quiz = quizId   // read here: the read below runs on a blocking thread
        offThread({ env.backend.questionsForStart(courseId, quiz) }, { start, at ->
            startFetching = false
            game?.let { lobby ->
                startCopy = start.copy
                apply(askStart(lobby, lobby.host, start.questions, stamp(at), env.random))
                startCopy = null
            }
        }) { e ->
            startFetching = false
            log.error("Tangerine Fisher could not read the questions for Start", e)
            sendTo(game?.host, LiveMessages.refused(START_FAILED))
        }
    }

    /** Takes an engine step: the new game, its outputs, its next wake. */
    private fun apply(step: GameStep) {
        game = step.game
        dispatch(step.out)
        arm(step.wakeAt)
    }

    /** Each output to the people it is for, judged against the game after the step; a swim by [HiddenPhase.receives]. */
    private fun dispatch(out: List<Out>) {
        for (o in out) {
            when (o) {
                is Out.Opened -> {
                    bitten.clear()
                    broadcast(LiveMessages.question(o))
                }
                is Out.Swam -> {
                    val g = game!!
                    val text by lazy { LiveMessages.text(LiveMessages.swim(o)) }
                    for (m in members.values) if (m.state == State.IN && HiddenPhase.receives(g, m.person, o)) m.handle.send(text)
                }
                is Out.Locked -> {
                    o.hook?.let { bitten[o.player] = it }
                    sendTo(o.player, LiveMessages.locked(o))
                }
                is Out.Count -> broadcast(LiveMessages.count(o))
                is Out.Clock -> broadcast(LiveMessages.clock(o))
                is Out.Refused -> sendTo(o.player, LiveMessages.refused(o.reason))
                is Out.Revealed -> {
                    logEnd(o.reveal)
                    broadcast(LiveMessages.reveal(o, bitten))
                }
                is Out.Roster -> broadcast(LiveMessages.roster(o.players, ::nameOf))
                is Out.Break -> broadcast(LiveMessages.rest(o))
                is Out.Paused -> broadcast(LiveMessages.paused(o.until))
                Out.Resumed -> broadcast(LiveMessages.resumed())
                is Out.Ended -> broadcast(LiveMessages.ended(o.early, o.ranking, ::nameOf))
                Out.Closed -> {}   // the CLOSE save's answer closes the room's connections
                Out.Stop -> stop()
                is Out.Turned -> current[o.person]?.let { handle ->
                    members[handle]?.state = State.OUT
                    handle.closeWhenSent(LiveProtocol.REFUSED, o.reason)
                }
                is Out.Save -> {
                    saves.addLast(PendingSave(o, if (o.kind == SaveKind.START) startCopy else null))
                    pumpSaves()
                }
            }
        }
    }

    /** The line step 17 reads: each question's planned end and the moment this thread really ended it. */
    private fun logEnd(reveal: Reveal) {
        // When this thread handled the end, for this line alone, never for the engine.
        val real = env.clock.now()
        log.info(
            "Tangerine Fisher game {} question {}: planned end {}, real end {}, late {} ms",
            gameId, reveal.n, reveal.endedAt, real, real - reveal.endedAt
        )
    }

    private fun broadcast(message: Map<String, Any?>) {
        val text = LiveMessages.text(message)
        for (m in members.values) if (m.state == State.IN) m.handle.send(text)
    }

    private fun sendTo(person: String?, message: Map<String, Any?>) {
        val handle = current[person ?: return] ?: return
        if (members[handle]?.state == State.IN) handle.send(LiveMessages.text(message))
    }

    // ---- Saves: one at a time, in the order the engine asked ----

    /**
     * Writes the next saves. Every save carries the whole game row and every player row, so a run of saves
     * waiting together is written once, as its last, and each is answered with that result in order. A START
     * save is never folded into another: it alone writes the copy of the questions.
     */
    private fun pumpSaves() {
        if (saving || stopped || saves.isEmpty()) return
        val batch = arrayListOf(saves.removeFirst())
        if (batch[0].save.kind != SaveKind.START) {
            while (saves.isNotEmpty() && saves.first().save.kind != SaveKind.START) batch += saves.removeFirst()
        }
        saving = true
        write(batch, 0)
    }

    private fun write(batch: List<PendingSave>, tries: Int) {
        val last = batch.last()
        val id = gameId
        val count = counter
        val task = Runnable {
            // A caller bug or a JSON error throws: the save failed, and the room goes on.
            val answer = try {
                env.backend.save(id, count, last.save, last.copy)
            } catch (e: Throwable) {
                log.error("Tangerine Fisher save {} ({}) of game {} threw", last.save.id, last.save.kind, id, e)
                SaveAnswer(SaveResult.FAILED)
            }
            // The answer's time: when the save returned, not when the room's thread gets to it.
            val at = env.clock.now()
            queue.post { event { saved(batch, answer, tries, at) } }
        }
        try {
            env.saves.execute(task)
        } catch (e: RejectedExecutionException) {
            // Shutting down.
        }
    }

    private fun saved(batch: List<PendingSave>, answer: SaveAnswer, tries: Int, at: Long) {
        if (stopped) return
        val result = answer.result
        // Kept before the engine is told: its Stop, in the same step, closes everyone with the reason this decides.
        if (result == SaveResult.REFUSED) closedByHost = answer.closedByHost
        val last = batch.last().save
        val ending = last.kind == SaveKind.END || last.kind == SaveKind.CLOSE
        // The engine never asks again for an END or a CLOSE: a failed one is tried again here.
        if (result == SaveResult.FAILED && ending && tries < env.saveRetryMs.size) {
            log.warn("Tangerine Fisher {} save of game {} failed; trying again ({} of {})", last.kind, gameId, tries + 1, env.saveRetryMs.size)
            try {
                env.timer.schedule({ queue.post { event { if (!stopped) write(batch, tries + 1) } } }, env.saveRetryMs[tries], TimeUnit.MILLISECONDS)
            } catch (e: RejectedExecutionException) {
                // Shutting down.
            }
            return
        }
        if (result == SaveResult.FAILED && ending) {
            log.error("Tangerine Fisher {} save of game {} failed for good: the game stays unfinished until it expires", last.kind, gameId)
        }
        saving = false
        val t = stamp(at)
        for (s in batch) {
            log.debug("Tangerine Fisher save {} ({}) of game {} answered {}", s.save.id, s.save.kind, gameId, result)
            apply(saveDone(game ?: return, s.save.id, result, t))
            if (stopped) return
        }
        if (last.kind == SaveKind.END) closeAll(LiveProtocol.REFUSED, OVER)
        if (last.kind == SaveKind.CLOSE) closeAll(LiveProtocol.ROOM_CLOSED, ROOM_GONE)
        pumpSaves()
    }

    /**
     * A save was refused: another server or an end over REST holds the game. Every connection closes, the room goes.
     * The reason is the host's sentence only when the refused save read the host's mark on the row.
     */
    private fun stop() {
        stopped = true
        saves.clear()
        closeAll(LiveProtocol.ROOM_CLOSED, if (closedByHost) LiveProtocol.HOST_CLOSED else ROOM_GONE)
        releaseProbes(Int.MAX_VALUE)
    }

    private fun closeAll(code: Int, reason: String) {
        for (m in members.values) {
            m.state = State.OUT
            m.handle.closeWhenSent(code, reason)
        }
    }

    // ---- Wakes ----

    /** Arms the one wake this room needs, at [at] or never; a wake already armed for another time is cancelled. */
    private fun arm(at: Long?) {
        if (gone || (at == wakeAt && wakeTask != null)) return
        wakeTask?.cancel(false)
        wakeTask = null
        wakeAt = at
        if (at == null) return
        wakeTask = try {
            env.timer.schedule({
                // The wake's time: when the timer fired, not when the room's thread gets to it.
                val firedAt = env.clock.now()
                queue.post { event { onWake(at, firedAt) } }
            }, maxOf(0, env.clock.nanosUntil(at)), TimeUnit.NANOSECONDS)
        } catch (e: RejectedExecutionException) {
            null
        }
    }

    private fun onWake(at: Long, firedAt: Long) {
        if (gone || wakeAt != at) return
        wakeTask = null
        wakeAt = null
        game?.let { apply(wakeGame(it, stamp(firedAt))) }
    }

    // ---- Leaving memory ----

    /**
     * A room leaves memory once nothing is left for it to do: at once when a save was refused or there was no
     * game; when its game is over and its saves are written, as soon as its last connection is gone or after
     * [RoomEnv.graceMs], whichever comes first.
     */
    private fun maybeRetire() {
        if (gone) return
        if (stopped || load == Load.NONE) return retireNow()
        if (game?.isOver != true || saving || saves.isNotEmpty()) return
        if (members.isEmpty()) return retireNow()
        if (graceTask == null) {
            graceTask = try {
                // No time: the grace's end calls no engine step.
                env.timer.schedule({
                    queue.post { if (!gone) { closeAll(LiveProtocol.ROOM_CLOSED, ROOM_GONE); retireNow() } }
                }, env.graceMs, TimeUnit.MILLISECONDS)
            } catch (e: RejectedExecutionException) {
                null
            }
        }
    }

    private fun retireNow() {
        gone = true
        releaseProbes(Int.MAX_VALUE)
        wakeTask?.cancel(false)
        graceTask?.cancel(false)
        checkTask?.cancel(false)
        checkTask = null
        wakeTask = null
        graceTask = null
        env.retire(this)
    }

    /**
     * Runs [work] on a blocking thread and hands its result, with the time it came back, or what it threw, back to
     * the room's thread.
     */
    private fun <T> offThread(work: () -> T, done: (T, Long) -> Unit, failed: (Throwable) -> Unit) {
        try {
            env.blocking.execute {
                val result = try {
                    Result.success(work())
                } catch (e: Throwable) {
                    Result.failure(e)
                }
                // The result's time: when the read returned, not when the room's thread gets to it.
                val at = env.clock.now()
                queue.post { event { if (!gone) result.fold({ done(it, at) }, failed) } }
            }
        } catch (e: RejectedExecutionException) {
            // Shutting down.
        }
    }

    private companion object {
        val log = LoggerFactory.getLogger(LiveRoom::class.java)

        /** Messages a person may send before their join is done; one more is not understood. */
        const val MAX_PENDING = 32

        const val TAKEN_OVER = "You opened the game somewhere else. Play there."
        const val ROOM_GONE = "The room closed."
        const val NO_ROOM = "This course has no open room."
        const val SERVER_ERROR = "Something went wrong. Try again."
        const val TOO_MANY = "Too many messages arrived before you joined."
    }
}
