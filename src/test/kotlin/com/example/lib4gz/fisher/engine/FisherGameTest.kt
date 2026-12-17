package com.example.lib4gz.fisher.engine

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.util.Random

private const val HOST = "host"

/** Every hook order in option order: hook h carries option h. */
private object InOrder : Random() {
    private fun readResolve(): Any = InOrder
    override fun nextInt(bound: Int) = bound - 1
}

/** Gives [values] in turn to `nextInt(bound)`, then `bound - 1` (option order), and records every bound read. */
private class Recorded(vararg values: Int) : Random() {
    private val left = ArrayDeque(values.toList())
    val bounds = mutableListOf<Int>()
    override fun nextInt(bound: Int): Int {
        bounds += bound
        val value = left.removeFirstOrNull() ?: (bound - 1)
        require(value in 0 until bound) { "Roll $value is outside 0 until $bound" }
        return value
    }
}

private val H = Question(Kind.CHOICE, "2 + 2?", listOf("4", "3", "5", "22"), 0, emptyList(), 20_000)
private val H2 = Question(Kind.CHOICE, "True?", listOf("yes", "no"), 1, emptyList(), 20_000)
private val H3 = Question(Kind.CHOICE, "A, B or C?", listOf("a", "b", "c"), 2, emptyList(), 20_000)
private val N = Question(Kind.FILL, "The capital of France is ___.", emptyList(), null, listOf("Paris"), 20_000)

/** Applies each event in turn and gathers the outputs. */
private class G(var game: Game) {
    val out = mutableListOf<Out>()
    var wakeAt: Long? = null

    fun apply(s: GameStep): G {
        game = s.game
        out += s.out
        wakeAt = s.wakeAt
        return this
    }

    fun join(p: String, at: Long, look: String = "tangerine") = apply(join(game, p, look, at))
    fun leave(p: String, at: Long) = apply(leave(game, p, at))
    fun look(p: String, look: String, at: Long) = apply(setLook(game, p, look, at))
    fun mode(p: String, plays: Boolean, at: Long) = apply(setMode(game, p, plays, at))
    fun ask(p: String, qs: List<Question>, at: Long) = apply(askStart(game, p, qs, at, InOrder))
    fun saved(id: Long, result: SaveResult, at: Long) = apply(saveDone(game, id, result, at))
    fun pause(p: String, at: Long) = apply(pause(game, p, at))
    fun resume(p: String, at: Long) = apply(resume(game, p, at))
    fun end(p: String, at: Long) = apply(end(game, p, at))
    fun tap(p: String, target: Target, at: Long) = apply(gameTap(game, p, target, at))
    fun hook(p: String, i: Int, at: Long) = tap(p, Target.Hook(i), at)
    fun answer(p: String, text: String, at: Long) = apply(gameAnswer(game, p, text, at))
    fun wake(at: Long) = apply(wakeGame(game, at))

    /** Start by the host at [at], its save answered OK at once: the start countdown runs. */
    fun counting(qs: List<Question>, at: Long): G {
        ask(HOST, qs, at)
        return saved(saves(SaveKind.START).last().id, SaveResult.OK, at)
    }

    /** Start by the host at [at], its save answered OK at once, then the start countdown run to its end. */
    fun start(qs: List<Question>, at: Long): G = counting(qs, at).wake(game.rest!!.until)

    inline fun <reified T : Out> all() = out.filterIsInstance<T>()
    fun saves(kind: SaveKind) = all<Out.Save>().filter { it.kind == kind }
    fun refusals(p: String) = all<Out.Refused>().filter { it.player == p }.map { it.reason }
    val round: Round get() = game.room.round!!
    val cs: Long get() = round.clockStart
    val lastReveal: Out.Revealed get() = all<Out.Revealed>().last()
    fun player(id: String) = game.room.players.first { it.id == id }

    /** Wakes until the current question ends, then at the end of its reveal, then at the end of the break after it. */
    fun finishQuestion(): G {
        while (round.isOpen) wake(wakeAt!!)
        wake(lastReveal.reveal.endedAt + testRules.revealMs)
        game.rest?.let { wake(it.until) }
        return this
    }

    /** From a reveal on screen through its break: the next question opens, unless a Pause or a wait comes first. */
    fun throughBreak(): G {
        wake(lastReveal.nextAt!!)
        return wake(game.rest!!.until)
    }
}

/** Question 1 of a game started at 1000 opens here, after the start countdown. */
private val Q1 = 1000 + testRules.startMs

/** A lobby opened at 0 by the host, with players p0.. joined at 100, 101, ... */
private fun lobby(count: Int): G {
    val g = G(openGame(testRules, HOST, 0))
    for (i in 0 until count) g.join("p$i", 100L + i)
    g.out.clear()
    return g
}

class FisherGameTest {

    // ---- Game states, Start and the host ----

    @Test
    fun `Game states - LOBBY, RUNNING once the Start save is written, FINISHED, a lobby ended is CLOSED`() {
        val g = lobby(1)
        assertEquals(GameState.LOBBY, g.game.state)
        g.ask(HOST, listOf(H), 1000)
        assertEquals(GameState.LOBBY, g.game.state)
        assertEquals(GameState.RUNNING, g.saves(SaveKind.START).single().saved.state)
        g.saved(g.saves(SaveKind.START).single().id, SaveResult.OK, 1000)
        assertEquals(GameState.RUNNING, g.game.state)
        g.wake(g.game.rest!!.until).finishQuestion()
        assertEquals(GameState.FINISHED, g.game.state)

        val closed = lobby(1).end(HOST, 500)
        assertEquals(GameState.CLOSED, closed.game.state)
        assertEquals(listOf(Out.Closed), closed.out.filter { it == Out.Closed })
        assertEquals(GameState.CLOSED, closed.saves(SaveKind.CLOSE).single().saved.state)
    }

    @Test
    fun `Start - refused while no player is in the room, and begins only when its save has succeeded`() {
        val empty = G(openGame(testRules, HOST, 0)).join(HOST, 10).ask(HOST, listOf(H), 1000)
        assertEquals(listOf(NO_PLAYERS), empty.refusals(HOST))

        val g = lobby(2).ask(HOST, listOf(H, N), 1000)
        val startSave = g.saves(SaveKind.START).single()
        assertEquals(listOf(H, N), startSave.saved.questions)
        assertTrue(g.all<Out.Opened>().isEmpty())
        g.join("late", 1100)
        assertEquals(Out.Turned("late", STARTING), g.all<Out.Turned>().single())
        g.look("p0", "koi", 1200)
        assertEquals(listOf(LOBBY_ONLY), g.refusals("p0"))
        g.ask(HOST, listOf(H), 1300)
        assertEquals(listOf(STARTING), g.refusals(HOST))

        g.saved(startSave.id, SaveResult.FAILED, 1500)
        assertEquals(listOf(STARTING, START_FAILED), g.refusals(HOST))
        assertEquals(GameState.LOBBY, g.game.state)
        g.start(listOf(H), 2000)
        assertEquals(2000 + testRules.startMs, g.all<Out.Opened>().single().opensAt - testRules.leadInMs)

        val later = lobby(1).ask(HOST, listOf(H), 1000)
        later.saved(later.saves(SaveKind.START).single().id, SaveResult.OK, 4000)
        assertEquals(4000 + testRules.startMs, later.game.rest!!.until) // the countdown starts at the save's OK
        later.wake(4000 + testRules.startMs)
        assertEquals(4000 + testRules.startMs + testRules.leadInMs, later.all<Out.Opened>().single().opensAt)

        val refused = lobby(1).ask(HOST, listOf(H), 1000)
        refused.saved(refused.saves(SaveKind.START).single().id, SaveResult.REFUSED, 1100)
        assertEquals(Out.Stop, refused.out.last())
        assertTrue(refused.game.stopped)
    }

    @Test
    fun `Start - refused while no counting player is connected, and for a quiz with no questions`() {
        val away = lobby(1).leave("p0", 500).ask(HOST, listOf(H), 1000)
        assertEquals(listOf(NOBODY), away.refusals(HOST))
        val empty = lobby(1).ask(HOST, emptyList(), 1000)
        assertEquals(listOf(NO_QUESTIONS), empty.refusals(HOST))
        for (g in listOf(away, empty)) {
            assertEquals(GameState.LOBBY, g.game.state)
            assertTrue(g.saves(SaveKind.START).isEmpty())
            assertNull(g.game.startSave)
        }
        empty.start(listOf(H), 2000)
        assertEquals(1, empty.all<Out.Opened>().size)
    }

    @Test
    fun `Start - a host who plays counts as a player, and Watch or Play is fixed from Start on`() {
        val g = G(openGame(testRules, HOST, 0)).join(HOST, 10).mode(HOST, true, 20)
        g.start(listOf(H), 1000)
        assertEquals(setOf(HOST), g.round.members)
        g.mode(HOST, false, 2000)
        assertEquals(listOf(LOBBY_ONLY), g.refusals(HOST))
        assertTrue(g.game.hostPlays)
    }

    @Test
    fun `Host - Start, Pause, Resume and End are refused from anyone but the host, and a game runs on without its host`() {
        val g = lobby(2)
        g.ask("p0", listOf(H), 1000)
        g.mode("p0", true, 1000)
        assertEquals(listOf(NOT_HOST, NOT_HOST), g.refusals("p0"))
        g.start(listOf(H, H), 1000) // the host never connected
        g.pause("p1", 2000)
        g.resume("p1", 2100)
        g.end("p1", 2200)
        assertEquals(listOf(NOT_HOST, NOT_HOST, NOT_HOST), g.refusals("p1"))
        g.finishQuestion().finishQuestion()
        assertFalse(g.all<Out.Ended>().single().early)
    }

    @Test
    fun `A host's player row - Play then Watch keeps the row out of the roster, the counts and the ranking`() {
        val g = G(openGame(testRules, HOST, 0)).join(HOST, 10).mode(HOST, true, 20)
        assertEquals(listOf(HOST), g.all<Out.Roster>().last().players.map { it.id })
        g.join("p0", 30)
        g.mode(HOST, false, 40)
        assertEquals(listOf("p0"), g.all<Out.Roster>().last().players.map { it.id })
        assertEquals(1, g.all<Out.Roster>().last().players.single().slot)
        g.join("p1", 50)
        assertEquals(2, g.game.room.players.last().slot) // the host's row keeps slot 0
        val save = g.saves(SaveKind.JOIN).last().saved
        assertEquals(HOST, save.benched!!.id)
        assertEquals(listOf("p0", "p1"), save.players.map { it.id })

        g.start(listOf(H), 1000)
        assertEquals(setOf("p0", "p1"), g.round.members)
        g.hook("p0", 0, g.cs).wake(g.cs + 2000)
        assertEquals(Out.Count(1, 2), g.all<Out.Count>().single())
        g.finishQuestion()
        assertEquals(listOf("p0", "p1"), g.all<Out.Ended>().single().ranking.map { it.id })
    }

    @Test
    fun `Looks - a look from the list, changed in the lobby only, an unknown look is refused`() {
        val g = G(openGame(testRules, HOST, 0))
        g.join("p0", 10, "shark")
        assertEquals("tangerine", g.all<Out.Roster>().last().players.single().look)
        g.join("p1", 20, "koi")
        assertEquals("koi", g.saves(SaveKind.JOIN).last().saved.players.last().look)
        g.look("p0", "puffer", 30)
        assertEquals("puffer", g.saves(SaveKind.LOOK).single().saved.players.first().look)
        assertEquals("puffer", g.all<Out.Roster>().last().players.first().look)
        g.look("p0", "shark", 40)
        assertEquals(listOf(NO_LOOK), g.refusals("p0"))
        g.start(listOf(H), 1000)
        g.look("p0", "koi", 2000)
        assertEquals(listOf(NO_LOOK, LOBBY_ONLY), g.refusals("p0"))
    }

    @Test
    fun `Room cap - 30 players a room, the 31st is turned away`() {
        val g = lobby(30)
        assertEquals((0 until 30).toList(), g.game.room.players.map { it.slot })
        g.join("p30", 500)
        assertEquals(Out.Turned("p30", FULL), g.all<Out.Turned>().single())
        g.join(HOST, 600).mode(HOST, true, 600)
        assertEquals(listOf(FULL), g.refusals(HOST))
    }

    @Test
    fun `Taps taken - in the lobby a point only, under the limit`() {
        val g = lobby(1)
        g.hook("p0", 0, 200)
        assertTrue(g.out.isEmpty())
        for (i in 0 until 5) g.tap("p0", Target.Spot(Point(300.0 + i, 500.0)), 300L + i)
        assertEquals(4, g.all<Out.Swam>().size)
        assertEquals(Point(20.0, 200.0), g.tap("p0", Target.Spot(Point(0.0, 0.0)), 1400).all<Out.Swam>().last().swim.to)
    }

    @Test
    fun `One person two connections - a second connection is the same player connected again`() {
        val g = lobby(1)
        g.join("p0", 500)
        assertTrue(g.out.isEmpty())
        g.start(listOf(H), 1000)
        g.out.clear()
        g.join("p0", 2000)
        assertTrue(g.out.isEmpty())
        assertEquals(1, g.game.room.players.size)
    }

    // ---- The run of questions ----

    @Test
    fun `Reveal - 5 s, then a 10 s break, then the next question by itself, after the last one the game ends with no break`() {
        val g = lobby(1).start(listOf(H, N), 1000)
        assertEquals(Out.Opened(1, Kind.CHOICE, H.text, H.options, 20_000, Q1 + 5000, Q1 + 25_000, null, emptyList(), 2, 0), g.all<Out.Opened>().single())
        g.hook("p0", 0, Q1 + 5000)
        g.wake(g.wakeAt!!)
        val first = g.lastReveal
        assertEquals(first.reveal.endedAt + 5000, first.nextAt) // nextAt stays the reveal's end
        assertEquals(first.nextAt, g.wakeAt)
        g.wake(first.nextAt!! - 1)
        assertEquals(listOf(true), g.all<Out.Break>().map { it.first })
        g.wake(first.nextAt!!)
        // The fish that bit starts the break on its place under the hook.
        val hook0 = testRules.hooks[0]
        val bitten = Swim(hook0, Point(hook0.x, hook0.y + 70), first.reveal.endedAt, null, 1)
        assertEquals(listOf(Out.Break(first.nextAt!! + testRules.breakMs, "p0", emptyList()), Out.Swam("p0", bitten)), g.out.takeLast(2))
        assertEquals(first.nextAt!! + testRules.breakMs, g.wakeAt)
        g.wake(first.nextAt!! + testRules.breakMs - 1)
        assertEquals(1, g.all<Out.Opened>().size)
        g.wake(first.nextAt!! + testRules.breakMs)
        val second = g.all<Out.Opened>().last()
        assertEquals(listOf(2, Kind.FILL, 3), listOf(second.n, second.kind, second.asker))
        assertEquals(first.nextAt!! + testRules.breakMs + testRules.leadInMs, second.opensAt)
        assertNull(g.game.rest)
        g.answer("p0", "Paris", second.opensAt)
        assertNull(g.lastReveal.nextAt)
        assertTrue(g.all<Out.Ended>().isEmpty())
        g.wake(g.lastReveal.reveal.endedAt + 5000)
        assertEquals(1, g.all<Out.Ended>().size)
        assertEquals(listOf(true, false), g.all<Out.Break>().map { it.first }) // the countdown, then none before the ranking
    }

    @Test
    fun `the asker takes turns 0 to 3 on hook questions, the granddaughter, 3, asks every net question`() {
        val g = lobby(1).start(listOf(H, H, N, H, H, H, N), 1000)
        repeat(7) { g.finishQuestion() }
        assertEquals(listOf(0, 1, 3, 2, 3, 0, 3), g.all<Out.Opened>().map { it.asker })
        assertEquals(List(7) { 7 }, g.all<Out.Opened>().map { it.of })
    }

    @Test
    fun `No player connected - a question waits because no player is connected, and a watching host does not count`() {
        val g = lobby(2).join(HOST, 500).start(listOf(H, H), 1000)
        g.leave("p0", 7000).leave("p1", 7100)
        assertNull(g.game.room.round!!.reveal)
        g.wake(30_000)
        assertEquals(35_000, g.lastReveal.nextAt)
        val before = g.out.size
        g.wake(35_000)
        // The break runs with nobody there, its swims sent all the same.
        assertEquals(Out.Break(35_000 + testRules.breakMs, null, listOf("p0", "p1")), g.out[before])
        assertEquals(listOf("p0", "p1"), g.out.drop(before + 1).map { (it as Out.Swam).player })
        g.wake(35_000 + testRules.breakMs)
        assertEquals(Out.Paused(null), g.out.last())
        assertEquals(1, g.all<Out.Opened>().size)
        assertEquals(7100 + 300_000, g.wakeAt)
        g.join("p1", 35_000 + testRules.breakMs + 4000)
        assertEquals(listOf(Out.Resumed), g.out.filter { it == Out.Resumed })
        assertEquals(35_000 + testRules.breakMs + 4000 + testRules.leadInMs, g.all<Out.Opened>().last().opensAt)
        assertEquals(setOf("p1"), g.round.members)
    }

    @Test
    fun `Members of a question - fixed when it opens, a player who comes back between questions is a member of the next`() {
        val g = lobby(2).leave("p1", 900).start(listOf(H, H), 1000)
        assertEquals(setOf("p0"), g.round.members)
        g.join("p1", 2000)
        g.hook("p1", 0, g.cs)
        assertTrue(g.all<Out.Swam>().none { it.player == "p1" && it.swim.hook != null })
        g.finishQuestion()
        assertEquals(setOf("p0", "p1"), g.round.members)
        assertEquals(Outcome.NONE, g.lastReveal.reveal.players.first { it.id == "p1" }.outcome)
    }

    // ---- Joining late ----

    @Test
    fun `Joining late - a newcomer gets the next slot, 0 points, a JOIN save and a roster, and is no member of the open hook question`() {
        val g = lobby(2).start(listOf(H, H), 1000)
        g.hook("p0", 0, g.cs + 1000).wake(g.cs + 1500)
        assertTrue(g.all<Out.Locked>().any { it.player == "p0" })
        val (deadline, members) = g.round.deadline to g.round.members
        g.out.clear()

        g.join("late", g.cs + 2000, "koi")
        assertEquals(listOf(Out.Save::class, Out.Roster::class), g.out.map { it::class })
        val late = g.player("late")
        assertEquals(listOf(2, 0, 0, true), listOf(late.slot, late.points, late.streak, late.connected))
        val save = g.saves(SaveKind.JOIN).single().saved
        assertEquals(GameState.RUNNING, save.state)
        assertEquals(SavedPlayer("late", "koi", 2, 0, 0, 0, false), save.players.last())
        assertEquals(1000, save.lastActivity)
        assertEquals(listOf("p0", "p1", "late"), g.all<Out.Roster>().single().players.map { it.id })
        assertEquals(members to deadline, g.round.members to g.round.deadline)
        assertTrue(joinsLate(g.game, "next") && !joinsLate(g.game, "late") && !joinsLate(g.game, "p0") && !joinsLate(g.game, HOST))

        // Its tap on a hook takes nothing, and the question ends when its members have answered.
        g.hook("late", 0, g.cs + 2100).hook("p1", 1, g.cs + 2200)
        assertTrue(g.out.none { (it is Out.Swam && it.player == "late") || (it is Out.Locked && it.player == "late") })
        while (g.round.isOpen) g.wake(g.wakeAt!!)
        assertTrue(g.lastReveal.reveal.endedAt < deadline)
        assertTrue(g.all<Out.Count>().all { it.of == 2 })
        val line = g.lastReveal.reveal.players.single { it.id == "late" }
        assertEquals(listOf(Outcome.NONE, 0, 0), listOf(line.outcome, line.gained, line.points))

        // A member of the next one, where it scores.
        g.wake(g.lastReveal.nextAt!!).wake(g.game.rest!!.until)
        assertEquals(setOf("p0", "p1", "late"), g.round.members)
        g.hook("late", 0, g.cs)
        while (g.round.isOpen) g.wake(g.wakeAt!!)
        assertEquals(Outcome.RIGHT, g.lastReveal.reveal.players.single { it.id == "late" }.outcome)
    }

    @Test
    fun `Joining late - the snapshot says member false to a player who is no member of the question it holds, in its lead-in, clock and reveal, and only to them`() {
        val g = lobby(3).leave("p2", 500).start(listOf(H, N, H), 1000)
        g.join("late", Q1 + 100)                       // in question 1's lead-in
        fun member(p: String, at: Long) = snapshot(g.game, p, at).member
        assertFalse(member("late", Q1 + 100))
        g.join("p2", g.cs + 100)                       // away when it opened, back in its clock
        for (p in listOf("late", "p2")) assertFalse(member(p, g.cs + 100), p)
        for (p in listOf("p0", "p1", HOST, "nobody")) assertTrue(member(p, g.cs + 100), p)
        g.wake(g.round.deadline)                       // the reveal still holds the question
        assertEquals(Phase.REVEAL, snapshot(g.game, "late", g.round.deadline).phase)
        assertFalse(member("late", g.round.deadline))
        assertTrue(member("p0", g.round.deadline))
        g.wake(g.lastReveal.nextAt!!)                  // a break holds no question
        assertTrue(member("late", g.lastReveal.nextAt!!))
        g.wake(g.game.rest!!.until)                    // question 2, a net one: everyone a member
        for (p in listOf("p0", "p1", "p2", "late")) assertTrue(member(p, g.cs), p)
        g.leave("p1", g.cs + 1)
        g.answer("p0", "Paris", g.cs + 2).answer("p2", "Rome", g.cs + 3).answer("late", "Lyon", g.cs + 4)
        g.throughBreak()                               // question 3 opened without p1
        g.join("p1", g.cs + 10)
        assertFalse(member("p1", g.cs + 10))
        g.join("net", g.cs + 20)
        assertFalse(member("net", g.cs + 20))
        assertTrue(member("late", g.cs + 20))
    }

    @Test
    fun `Joining late - a newcomer is no member of the open net question, its answer refused, the count and the deadline unchanged`() {
        val g = lobby(2).start(listOf(N, H), 1000)
        g.answer("p0", "Paris", g.cs + 1000)
        val net = g.round as NetRound
        val (deadline, members) = net.deadline to net.members
        g.join("late", g.cs + 2000)
        g.answer("late", "Paris", g.cs + 2100)
        assertEquals(listOf(NOT_MEMBER), g.refusals("late"))
        val after = g.round as NetRound
        assertEquals(Triple(members, deadline, 1), Triple(after.members, after.deadline, after.answers.size))
        assertTrue(g.all<Out.Count>().all { it.of == 2 })
        g.answer("p1", "Rome", g.cs + 3000)
        assertEquals(Outcome.NONE, g.lastReveal.reveal.players.single { it.id == "late" }.outcome)
        g.throughBreak()
        assertEquals(setOf("p0", "p1", "late"), g.round.members)
    }

    @Test
    fun `Joining late - in the countdown, a break, a reveal or a pause the newcomer is a member of the next question`() {
        val counting = lobby(1).counting(listOf(H), 1000)
        counting.join("late", 2000)
        assertEquals(Phase.BREAK, snapshot(counting.game, "late", 2000).phase)
        counting.wake(counting.game.rest!!.until)
        assertEquals(setOf("p0", "late"), counting.round.members)

        val g = lobby(1).start(listOf(H, H, H, H), 1000)
        g.wake(g.round.deadline)
        g.join("inReveal", g.round.deadline + 100)
        assertTrue(g.lastReveal.reveal.players.none { it.id == "inReveal" })
        g.wake(g.lastReveal.nextAt!!)
        g.join("inBreak", g.game.rest!!.until - 100)
        g.wake(g.game.rest!!.until)
        assertEquals(setOf("p0", "inReveal", "inBreak"), g.round.members)
        g.pause(HOST, g.cs)
        g.wake(g.round.deadline).wake(g.lastReveal.reveal.endedAt + testRules.revealMs).wake(g.game.rest!!.until)
        assertEquals(WaitKind.PAUSE, g.game.wait?.kind)
        val pausedAt = g.game.wait!!.since
        g.out.clear()
        g.join("inPause", pausedAt + 100)
        assertEquals(WaitKind.PAUSE, g.game.wait?.kind)
        assertTrue(g.out.none { it is Out.Resumed || it is Out.Opened })
        g.resume(HOST, pausedAt + 200)
        assertEquals(setOf("p0", "inReveal", "inBreak", "inPause"), g.round.members)
        assertEquals(listOf(1, 2, 3, 4), listOf("p0", "inReveal", "inBreak", "inPause").map { g.player(it).slot + 1 })
    }

    @Test
    fun `Joining late - a newcomer lifts the wait for a player and clears the empty-game clock, and starts a restart wait's 20 s`() {
        val g = lobby(1).start(listOf(H, H), 1000)
        g.leave("p0", 7000)
        g.wake(30_000).wake(35_000).wake(35_000 + testRules.breakMs)
        assertEquals(Out.Paused(null), g.out.last())
        assertEquals(7000L, g.game.emptySince)
        val t = 35_000 + testRules.breakMs + 4000
        g.out.clear()
        g.join("late", t)
        assertEquals(listOf(Out.Save::class, Out.Roster::class, Out.Resumed::class, Out.Opened::class), g.out.take(4).map { it::class })
        assertNull(g.game.emptySince)
        assertNull(g.game.wait)
        assertEquals(setOf("late"), g.round.members)
        assertEquals(t + testRules.leadInMs, g.round.clockStart)
        assertEquals(30_000, g.saves(SaveKind.JOIN).single().saved.lastActivity)

        val saved = lobby(1).start(listOf(H, H), 1000).wake(30_000).saves(SaveKind.QUESTION_END).single().saved
        val rebuilt = G(rebuild(testRules, saved, 100_000, InOrder)).join("late", 101_000)
        assertEquals(Out.Paused(121_000), rebuilt.out.last { it is Out.Paused })
        assertEquals(listOf("p0", "late"), rebuilt.saves(SaveKind.JOIN).single().saved.players.map { it.id })
        rebuilt.wake(121_000)
        assertEquals(setOf("late"), rebuilt.round.members)
    }

    @Test
    fun `Joining late - turned away while the Start save is in flight, in a full room, a watching host's row counted, and after the end`() {
        val starting = lobby(1).ask(HOST, listOf(H), 1000).join("late", 1100)
        assertEquals(Out.Turned("late", STARTING), starting.all<Out.Turned>().single())
        assertFalse(joinsLate(starting.game, "late"))

        val full = lobby(30).start(listOf(H), 1000)
        assertFalse(joinsLate(full.game, "p30"))
        full.join("p30", 6000)
        assertEquals(Out.Turned("p30", FULL), full.all<Out.Turned>().single())

        val benched = lobby(29).join(HOST, 500).mode(HOST, true, 600).mode(HOST, false, 700).start(listOf(H), 1000)
        benched.join("p30", 6000)
        assertEquals(Out.Turned("p30", FULL), benched.all<Out.Turned>().single())

        val over = lobby(1).start(listOf(H), 1000).finishQuestion()
        assertFalse(joinsLate(over.game, "late"))
        over.out.clear()
        over.join("late", 40_000)
        assertEquals(listOf<Out>(Out.Turned("late", OVER)), over.out)
    }

    @Test
    fun `Joining late - a rebuild keeps the newcomer's row, its return is a player's return, and the final places count it`() {
        val g = lobby(2).start(listOf(H, H), 1000)
        g.join("late", g.cs + 100)
        g.finishQuestion()
        val saved = g.saves(SaveKind.QUESTION_END).last().saved
        assertEquals(listOf("p0", "p1", "late"), saved.players.map { it.id })

        val rebuilt = G(rebuild(testRules, saved, 100_000, InOrder))
        assertEquals(2, rebuilt.player("late").slot)
        assertFalse(joinsLate(rebuilt.game, "late"))
        rebuilt.join("late", 101_000)
        assertTrue(rebuilt.saves(SaveKind.JOIN).isEmpty())
        rebuilt.wake(121_000)
        rebuilt.hook("late", 0, rebuilt.cs)
        rebuilt.wake(rebuilt.round.deadline).wake(rebuilt.lastReveal.reveal.endedAt + testRules.revealMs)
        val ended = rebuilt.all<Out.Ended>().single()
        assertEquals("late", ended.ranking.first().id)
        val end = rebuilt.saves(SaveKind.END).single().saved
        assertEquals(mapOf("late" to 1, "p0" to 2, "p1" to 3), end.players.associate { it.id to it.place })
    }

    @Test
    fun `Pause - takes effect when the current question ends, never inside one, and lifts by itself after 5 minutes`() {
        val g = lobby(1).start(listOf(H, H), 1000)
        g.pause(HOST, 7000)
        assertTrue(g.out.none { it is Out.Paused })
        g.hook("p0", 0, 12_000)
        g.wake(g.wakeAt!!)
        val ended = g.lastReveal
        assertNull(ended.nextAt)
        assertEquals(1, g.lastReveal.reveal.n)
        val revealEnd = ended.reveal.endedAt + 5000
        g.wake(revealEnd)
        assertTrue(g.out.none { it is Out.Paused }) // the break runs first
        assertEquals(revealEnd + testRules.breakMs, g.game.rest!!.until)
        val breakEnd = revealEnd + testRules.breakMs
        g.wake(breakEnd)
        val until = breakEnd + 300_000
        assertEquals(Out.Paused(until), g.out.last { it is Out.Paused })
        assertEquals(1, g.all<Out.Opened>().size)
        g.pause(HOST, breakEnd + 10)
        assertEquals(listOf(ALREADY_PAUSED), g.refusals(HOST))
        g.wake(until - 1)
        assertEquals(1, g.all<Out.Opened>().size)
        g.wake(until)
        assertTrue(Out.Resumed in g.out)
        assertEquals(until + 5000, g.all<Out.Opened>().last().opensAt)
    }

    @Test
    fun `Pause - the host's Resume lifts it at once, and takes back a Pause not yet in effect`() {
        val g = lobby(1).start(listOf(H, H, H), 1000)
        g.pause(HOST, 7000).resume(HOST, 7100)
        g.finishQuestion()
        assertEquals(2, g.all<Out.Opened>().size)
        g.pause(HOST, g.cs).finishQuestion()
        assertEquals(2, g.all<Out.Opened>().size)
        val pausedAt = g.game.wait!!.since
        g.resume(HOST, pausedAt + 60_000)
        assertEquals(pausedAt + 60_000 + 5000, g.all<Out.Opened>().last().opensAt)
        g.resume(HOST, pausedAt + 70_000)
        assertEquals(listOf(NOT_PAUSED), g.refusals(HOST))
    }

    // ---- The break ----

    @Test
    fun `A break - after every result but the last, with the next question's rainbow and slime, and none before the ranking`() {
        val g = lobby(2).start(listOf(H, H, N), 1000)
        g.hook("p0", 0, g.cs).finishQuestion()     // p0 right, p1 no answer: slimed
        g.hook("p1", 0, g.cs).finishQuestion()     // p1 right, p0 no answer
        g.answer("p0", "Paris", g.cs)
        g.answer("p1", "Rome", g.cs + 10)
        g.wake(g.lastReveal.reveal.endedAt + 5000)
        assertTrue(g.game.isOver)

        val kinds = g.out.filter { it is Out.Revealed || it is Out.Break || it is Out.Opened || it is Out.Ended }.map { it::class.simpleName }
        assertEquals(listOf("Break", "Opened", "Revealed", "Break", "Opened", "Revealed", "Break", "Opened", "Revealed", "Ended"), kinds)
        assertEquals(listOf(true, false, false), g.all<Out.Break>().map { it.first })
        val breaks = g.all<Out.Break>().drop(1)
        val opened = g.all<Out.Opened>()
        val reveals = g.all<Out.Revealed>()
        for (i in 0..1) {
            assertEquals(reveals[i].nextAt!! + testRules.breakMs, breaks[i].until)
            assertEquals(breaks[i].until + testRules.leadInMs, opened[i + 1].opensAt)
            assertEquals(opened[i + 1].rainbow to opened[i + 1].slimed, breaks[i].rainbow to breaks[i].slimed)
        }
        assertEquals(Out.Break(reveals[0].nextAt!! + testRules.breakMs, "p0", listOf("p1")), breaks[0])
        assertEquals(Out.Break(reveals[1].nextAt!! + testRules.breakMs, "p1", listOf("p0")), breaks[1])
        assertNull(g.game.rest)
    }

    @Test
    fun `A break - every fish keeps its place as it starts, one swim each sent after the break, every fish in the snapshot`() {
        val g = lobby(2).join(HOST, 50).start(listOf(H, H), 1000)
        g.hook("p0", 2, g.cs).tap("p1", Target.Spot(Point(1500.0, 300.0)), g.cs)
        while (g.round.isOpen) g.wake(g.wakeAt!!)
        val start = g.lastReveal.nextAt!!
        g.out.clear()
        g.wake(start)
        // p0 bit hook 2 (wrong) and stays on its place under it; p1 gave no answer and stays where it swam.
        val hook2 = testRules.hooks[2]
        val p0 = Swim(hook2, Point(hook2.x, hook2.y + 70), g.round.deadline, null, 1)
        val p1 = Swim(testRules.slots[1], Point(1500.0, 300.0), g.cs, null, 2)
        assertEquals(listOf(Out.Break(start + testRules.breakMs, null, listOf("p1")), Out.Swam("p0", p0), Out.Swam("p1", p1)), g.out)
        assertEquals(mapOf("p0" to p0, "p1" to p1), g.game.room.swims)
        val seen = snapshot(g.game, "p1", start + 100)
        assertEquals(Phase.BREAK, seen.phase)
        assertEquals(g.game.rest, seen.rest)
        assertEquals(listOf("p0", "p1"), seen.swims.map { it.player })
        assertEquals(listOf(null, null, null, null, false), listOf(seen.question, seen.count, seen.clock, seen.reveal, seen.answered))
        assertNull(seen.until)
    }

    @Test
    fun `A hook result - one swim per player right after the reveal, each as it stands, a fish that bit swimming to its place`() {
        val g = lobby(3).join(HOST, 50).start(listOf(H, H), 1000)
        g.hook("p0", 0, g.cs).hook("p1", 0, g.cs + 10).tap("p2", Target.Spot(Point(1500.0, 300.0)), g.cs + 20)
        val p2 = g.all<Out.Swam>().last().swim
        g.out.clear()
        while (g.round.isOpen) g.wake(g.wakeAt!!)
        val end = g.round.deadline
        val h0 = testRules.hooks[0]
        val p0 = Swim(h0, Point(h0.x - 38, h0.y + 70), end, null, 1)
        val p1 = Swim(h0, Point(h0.x + 38, h0.y + 70), end, null, 2)
        val afterReveal = g.out.dropWhile { it !is Out.Revealed }
        // Marked for everyone: the result's swims, and they alone.
        assertEquals(listOf(Out.Swam("p0", p0, true), Out.Swam("p1", p1, true), Out.Swam("p2", p2, true)), afterReveal.drop(1).take(3))
        assertEquals(3, g.all<Out.Swam>().count { it.toAll })
        assertTrue(afterReveal[4] is Out.Save)
        assertEquals(mapOf("p0" to p0, "p1" to p1, "p2" to p2), g.game.room.swims)
        // The reveal's snapshot carries the same, and so does the break's start.
        assertEquals(listOf(Out.Swam("p0", p0), Out.Swam("p1", p1), Out.Swam("p2", p2)), snapshot(g.game, "p2", end + 100).swims)
        val breakAt = g.lastReveal.nextAt!!
        g.out.clear()
        g.wake(breakAt)
        assertEquals(listOf(Out.Swam("p0", p0), Out.Swam("p1", p1), Out.Swam("p2", p2)), g.out.drop(1))
    }

    @Test
    fun `A hook result - when everyone has answered, the swims follow the reveal in the step of the last bite`() {
        val g = lobby(2).start(listOf(H, H), 1000)
        g.hook("p0", 1, g.cs).hook("p1", 2, g.cs)
        g.out.clear()
        while (g.round.isOpen) g.wake(g.wakeAt!!)
        val end = g.lastReveal.reveal.endedAt
        assertTrue(end < g.round.deadline)
        val h1 = testRules.hooks[1]
        val h2 = testRules.hooks[2]
        // p1's fish, farther, bites last: that step ends the question.
        assertEquals(listOf("Locked", "Count", "Revealed", "Swam", "Swam", "Save"), g.out.takeLast(6).map { it::class.simpleName })
        assertEquals(Out.Locked("p1", 2), g.out.takeLast(6).first())
        assertEquals(
            listOf(Out.Swam("p0", Swim(h1, Point(h1.x, h1.y + 70), end, null, 1), true), Out.Swam("p1", Swim(h2, Point(h2.x, h2.y + 70), end, null, 2), true)),
            g.out.dropWhile { it !is Out.Revealed }.drop(1).take(2)
        )
    }

    @Test
    fun `A hook result - a late wake that ends the question and runs on into the next hook question sends the result's swims first, then the break's, then the open's`() {
        val g = lobby(2).start(listOf(H, H), 1000)
        g.hook("p0", 0, g.cs)
        g.tap("p1", Target.Spot(Point(900.0, 700.0)), g.cs + 10)
        val p1 = g.all<Out.Swam>().last().swim
        val end = g.round.deadline
        g.out.clear()
        // One wake past the deadline, the reveal and the break: question 2 opens in the same step.
        g.wake(end + testRules.revealMs + testRules.breakMs + 1000)
        val h0 = testRules.hooks[0]
        val p0 = Swim(h0, Point(h0.x, h0.y + 70), end, null, 1)
        assertEquals(2, g.round.n)
        assertTrue(g.round.isOpen)
        val kinds = g.out.map { it::class.simpleName }
        assertEquals(
            listOf("Locked", "Count", "Revealed", "Swam", "Swam", "Save", "Break", "Swam", "Swam", "Opened", "Swam", "Swam"),
            kinds
        )
        val swims = g.out.filterIsInstance<Out.Swam>()
        // Only the result's swims are marked for everyone; the break's and the open's never are.
        assertEquals(
            listOf(Out.Swam("p0", p0, true), Out.Swam("p1", p1, true)) + List(2) { listOf(Out.Swam("p0", p0), Out.Swam("p1", p1)) }.flatten(),
            swims
        )
        // A tap's swim is never marked either.
        g.wake(g.cs)
        g.tap("p1", Target.Spot(Point(700.0, 700.0)), g.cs + 10)
        assertFalse(g.all<Out.Swam>().last().toAll)
        assertEquals(mapOf("p0" to p0, "p1" to p1), (g.round as HookRound).held)
    }

    @Test
    fun `A hook result - a player who dropped with a fish in flight gets its place, and finds it on return in the break and in the next question`() {
        val g = lobby(2).start(listOf(H, H), 1000)
        g.hook("p1", 3, g.cs).leave("p1", g.cs + 50)
        g.tap("p0", Target.Spot(Point(900.0, 700.0)), g.cs + 100)
        while (g.round.isOpen) g.wake(g.wakeAt!!)
        val h3 = testRules.hooks[3]
        val place = Swim(h3, Point(h3.x, h3.y + 70), g.lastReveal.reveal.endedAt, null, 1)
        assertEquals(place, g.game.room.swims.getValue("p1"))
        assertTrue(Out.Swam("p1", place, true) in g.out.dropWhile { it !is Out.Revealed })
        g.wake(g.lastReveal.nextAt!!)
        g.join("p1", g.lastReveal.nextAt!! + 100)
        assertEquals(place, snapshot(g.game, "p1", g.lastReveal.nextAt!! + 100).swims.first { it.player == "p1" }.swim)
        g.wake(g.game.rest!!.until)
        assertEquals(place, (g.round as HookRound).held.getValue("p1"))
        // In the next question p1 answers from its place.
        g.hook("p1", 0, g.cs)
        assertEquals(Point(h3.x, h3.y + 70), g.all<Out.Swam>().last().swim.from)
    }

    @Test
    fun `A break - End during a break ends the game early with the ranking as it stands, no question opens`() {
        val g = lobby(2).start(listOf(H, H), 1000)
        g.hook("p0", 0, g.cs)
        while (g.round.isOpen) g.wake(g.wakeAt!!)
        val start = g.lastReveal.nextAt!!
        g.wake(start + 100)
        assertEquals(Phase.BREAK, snapshot(g.game, "p0", start + 100).phase)
        g.end(HOST, start + 200)
        val ended = g.all<Out.Ended>().single()
        assertTrue(ended.early)
        assertEquals(listOf("p0", "p1"), ended.ranking.map { it.id })
        val save = g.saves(SaveKind.END).single().saved
        assertEquals(listOf(true, 1, start + 200), listOf(save.endedEarly, save.done, save.finishedAt))
        assertNull(g.game.rest)
        assertNull(g.wakeAt)
        g.wake(start + 60_000)
        assertEquals(1, g.all<Out.Opened>().size)
        assertEquals(Phase.ENDED, snapshot(g.game, "p0", start + 60_000).phase)
    }

    @Test
    fun `A break - a Pause pressed in a question takes effect after the break, one pressed in a break at its end, Resume takes it back`() {
        val g = lobby(1).start(listOf(H, H, H, H), 1000)
        g.pause(HOST, g.cs + 100).finishQuestion()
        val pausedAt = g.game.wait!!.since
        assertEquals(listOf(true, false), g.all<Out.Break>().map { it.first })
        assertEquals(g.all<Out.Break>().last().until, pausedAt)
        assertEquals(listOf("Break", "Revealed", "Break", "Paused"), g.out.filter { it is Out.Revealed || it is Out.Break || it is Out.Paused }.map { it::class.simpleName })
        g.resume(HOST, pausedAt + 1000)
        assertEquals(pausedAt + 1000 + 5000, g.all<Out.Opened>().last().opensAt)

        while (g.round.isOpen) g.wake(g.wakeAt!!)
        g.wake(g.lastReveal.nextAt!!)
        val rest = g.game.rest!!
        val before = g.out.size
        g.pause(HOST, rest.until - 1000)
        assertTrue(g.out.drop(before).isEmpty())
        assertEquals(rest, g.game.rest) // the break runs on
        g.wake(rest.until)
        assertEquals(Out.Paused(rest.until + 300_000), g.out.last { it is Out.Paused })
        assertEquals(rest.until, g.saves(SaveKind.PAUSE).last().saved.lastActivity)
        g.resume(HOST, rest.until + 10)

        while (g.round.isOpen) g.wake(g.wakeAt!!)
        g.wake(g.lastReveal.nextAt!!)
        val third = g.game.rest!!
        g.pause(HOST, third.until - 2000).resume(HOST, third.until - 1000)
        g.wake(third.until)
        assertEquals(third.until + 5000, g.all<Out.Opened>().last().opensAt)
        assertEquals(2, g.saves(SaveKind.PAUSE).size)
    }

    @Test
    fun `A break - with no player connected it runs to its end, then the game waits for a player, and a return in it changes nothing`() {
        val g = lobby(2).start(listOf(H, H, H), 1000)
        while (g.round.isOpen) g.wake(g.wakeAt!!)
        val start = g.lastReveal.nextAt!!
        g.wake(start)
        g.leave("p0", start + 100).leave("p1", start + 200)
        assertEquals(start + testRules.breakMs, g.wakeAt)
        g.wake(start + testRules.breakMs)
        assertEquals(Out.Paused(null), g.out.last())
        assertEquals(WaitKind.NO_PLAYER, g.game.wait!!.kind)
        assertEquals(Phase.PAUSED, snapshot(g.game, "p0", start + testRules.breakMs).phase)
        g.join("p0", start + testRules.breakMs + 4000)
        assertEquals(start + testRules.breakMs + 4000 + testRules.leadInMs, g.all<Out.Opened>().last().opensAt)

        while (g.round.isOpen) g.wake(g.wakeAt!!)
        val next = g.lastReveal.nextAt!!
        g.wake(next).leave("p0", next + 100).join("p0", next + 2000)
        val outs = g.out.size
        g.wake(next + testRules.breakMs)
        assertEquals(next + testRules.breakMs + testRules.leadInMs, g.all<Out.Opened>().last().opensAt)
        assertTrue(g.out.drop(outs).none { it is Out.Paused || it == Out.Resumed })
        assertEquals(setOf("p0"), g.round.members)
    }

    @Test
    fun `A break - with nobody back 5 minutes after the last player left, the game ends early, a break on the way`() {
        val g = lobby(1).start(listOf(H, H), 1000)
        g.leave("p0", 6000)
        g.wake(400_000)
        assertEquals(listOf(true, false), g.all<Out.Break>().map { it.first })
        assertEquals(306_000, g.saves(SaveKind.END).single().saved.finishedAt)
        assertTrue(g.all<Out.Ended>().single().early)
    }

    @Test
    fun `A break - not saved, so a game rebuilt after a question waits as before and opens the next with no break`() {
        val g = lobby(1).start(listOf(H, H), 1000)
        while (g.round.isOpen) g.wake(g.wakeAt!!)
        g.wake(g.lastReveal.nextAt!! + 100)
        assertTrue(g.game.rest != null)
        val saved = g.saves(SaveKind.QUESTION_END).single().saved
        val r = G(rebuild(testRules, saved, 100_000, InOrder)).join("p0", 101_000)
        assertNull(r.game.rest)
        assertEquals(Phase.PAUSED, snapshot(r.game, "p0", 101_000).phase)
        r.wake(121_000)
        assertEquals(126_000, r.all<Out.Opened>().single().opensAt)
        assertTrue(r.all<Out.Break>().isEmpty())
    }

    // ---- The start countdown ----

    @Test
    fun `The start countdown - a break marked first from the Start save's OK, never saved, then question 1 with its full lead-in`() {
        val g = lobby(2).ask(HOST, listOf(H, H), 1000)
        val id = g.saves(SaveKind.START).single().id
        g.out.clear()
        g.saved(id, SaveResult.OK, 1200)
        val until = 1200 + testRules.startMs
        assertEquals(GameState.RUNNING, g.game.state)
        assertEquals(
            listOf(
                Out.Break(until, null, emptyList(), first = true),
                Out.Swam("p0", Swim.still(testRules.slots[0], 1200)), Out.Swam("p1", Swim.still(testRules.slots[1], 1200))
            ),
            g.out
        )
        assertEquals(until, g.wakeAt)
        val seen = snapshot(g.game, "p0", 2000)
        assertEquals(listOf(Phase.BREAK, g.game.rest, null, null, null), listOf(seen.phase, seen.rest, seen.question, seen.reveal, seen.until))
        assertTrue(seen.rest!!.first)
        assertEquals(listOf("p0", "p1"), seen.swims.map { it.player })

        g.wake(until - 1)
        assertTrue(g.all<Out.Opened>().isEmpty())
        g.wake(until)
        assertEquals(until + testRules.leadInMs, g.all<Out.Opened>().single().opensAt)
        assertNull(g.game.rest)
        assertTrue(g.all<Out.Save>().isEmpty())
        assertEquals(1000, g.game.lastActivity)

        while (g.round.isOpen) g.wake(g.wakeAt!!)
        g.wake(g.lastReveal.nextAt!!)
        assertEquals(listOf(true, false), g.all<Out.Break>().map { it.first }) // every later break is an ordinary one
        assertEquals(Phase.BREAK, snapshot(g.game, "p0", g.game.room.lastAt).phase)
        assertFalse(snapshot(g.game, "p0", g.game.room.lastAt).rest!!.first)
    }

    @Test
    fun `The start countdown - moves no fish, a swim from the lobby goes on, and one in flight when question 1 opens arrives`() {
        val g = lobby(2)
        g.tap("p0", spot(1525.0, 560.0), 500) // 1400 units from slot 0: arrives 2334 ms later
        val lobbySwim = g.all<Out.Swam>().single().swim
        g.counting(listOf(H), 1000)
        val p1 = Swim.still(testRules.slots[1], 1000)
        assertEquals(listOf<Out>(Out.Swam("p0", lobbySwim), Out.Swam("p1", p1)), g.out.dropWhile { it !is Out.Break }.drop(1))

        g.tap("p0", spot(125.0, 860.0), Q1 - 500) // about 2.4 s from (1525, 560): still swimming at question 1's open
        val countdownSwim = g.all<Out.Swam>().last().swim
        assertEquals(Point(1525.0, 560.0), countdownSwim.from)
        g.out.clear()
        g.wake(Q1)
        assertEquals(listOf<Out>(Out.Swam("p0", countdownSwim), Out.Swam("p1", p1)), g.out.filterIsInstance<Out.Swam>())
        assertTrue(positionAt(countdownSwim, Q1, testRules.speed) != countdownSwim.to)
        assertEquals(Point(125.0, 860.0), positionAt(g.game.room.swims.getValue("p0"), g.cs, testRules.speed))

        // It answers from where it stands.
        g.hook("p0", 0, g.cs)
        val arrival = arrivesAt(Swim(Point(125.0, 860.0), testRules.hooks[0], g.cs), testRules.speed)
        g.wake(arrival)
        assertEquals(arrival, (g.round as HookRound).answers.getValue("p0").at)
    }

    @Test
    fun `The start countdown - a point from a connected player is taken, a hook, a watching host and an absent player take nothing`() {
        val g = lobby(2).join(HOST, 50).leave("p1", 500).counting(listOf(H), 1000)
        g.out.clear()
        g.hook("p0", 0, 1500)
        g.tap("p1", spot(400.0), 1500)
        g.tap(HOST, spot(400.0), 1500)
        assertTrue(g.out.isEmpty())
        g.tap("p0", spot(400.0), 1600)
        assertEquals(listOf("p0" to Point(400.0, 500.0)), g.all<Out.Swam>().map { it.player to it.swim.to })
    }

    @Test
    fun `The start countdown - a Pause pressed in it takes effect at its end, Resume takes one back, End ends the game early`() {
        val g = lobby(1).counting(listOf(H, H), 1000)
        g.pause(HOST, 2000)
        g.pause(HOST, 2100)
        assertEquals(listOf(PAUSE_SET), g.refusals(HOST))
        assertTrue(g.out.none { it is Out.Paused })
        g.wake(Q1)
        assertEquals(Out.Paused(Q1 + testRules.pauseMaxMs), g.out.last { it is Out.Paused })
        assertTrue(g.all<Out.Opened>().isEmpty())
        assertEquals(Q1, g.saves(SaveKind.PAUSE).single().saved.lastActivity)
        g.resume(HOST, Q1 + 1000)
        assertEquals(Q1 + 1000 + testRules.leadInMs, g.all<Out.Opened>().single().opensAt)

        val back = lobby(1).counting(listOf(H, H), 1000).pause(HOST, 2000).resume(HOST, 3000).wake(Q1)
        assertEquals(Q1 + testRules.leadInMs, back.all<Out.Opened>().single().opensAt)
        assertTrue(back.saves(SaveKind.PAUSE).isEmpty())

        val ended = lobby(1).counting(listOf(H, H), 1000).end(HOST, 2000)
        assertTrue(ended.all<Out.Ended>().single().early)
        val save = ended.saves(SaveKind.END).single().saved
        assertEquals(listOf(true, 0, 2000L), listOf(save.endedEarly, save.done, save.finishedAt))
        assertNull(ended.game.rest)
        assertNull(ended.wakeAt)
        ended.wake(Q1 + 60_000)
        assertTrue(ended.all<Out.Opened>().isEmpty())
    }

    @Test
    fun `The start countdown - with no player connected it runs to its end and the game waits for a player, a return in it changes nothing`() {
        val g = lobby(2).counting(listOf(H), 1000)
        g.leave("p0", 2000).leave("p1", 2100)
        assertEquals(Q1, g.wakeAt)
        g.wake(Q1)
        assertEquals(Out.Paused(null), g.out.last())
        assertEquals(WaitKind.NO_PLAYER, g.game.wait!!.kind)
        assertTrue(g.all<Out.Opened>().isEmpty())
        assertEquals(2100 + testRules.emptyEndMs, g.wakeAt)
        g.join("p1", Q1 + 3000)
        assertTrue(Out.Resumed in g.out)
        assertEquals(Q1 + 3000 + testRules.leadInMs, g.all<Out.Opened>().single().opensAt)
        assertEquals(setOf("p1"), g.round.members)

        val back = lobby(2).counting(listOf(H), 1000)
        back.out.clear()
        back.leave("p0", 2000).join("p0", 3000)
        assertTrue(back.out.all { it is Out.Roster })
        val seen = snapshot(back.game, "p0", 3000)
        assertEquals(Phase.BREAK, seen.phase)
        assertTrue(seen.rest!!.first)
        back.wake(Q1)
        assertEquals(Q1 + testRules.leadInMs, back.all<Out.Opened>().single().opensAt)
        assertEquals(setOf("p0", "p1"), back.round.members)

        // Nobody connected when the Start save is answered: the countdown runs and the empty clock starts then.
        val gone = lobby(1).ask(HOST, listOf(H), 1000).leave("p0", 1100)
        gone.saved(gone.saves(SaveKind.START).single().id, SaveResult.OK, 1200)
        assertTrue(gone.game.rest!!.first)
        assertEquals(1200L, gone.game.emptySince)
        gone.wake(1200 + testRules.startMs)
        assertEquals(Out.Paused(null), gone.out.last())
    }

    @Test
    fun `The start countdown - a game rebuilt from its Start save plays none and waits as after any restart, every fish on its slot`() {
        val saved = lobby(1).counting(listOf(H), 1000).saves(SaveKind.START).single().saved
        assertEquals(listOf(GameState.RUNNING, 0), listOf(saved.state, saved.done))
        val r = G(rebuild(testRules, saved, 100_000, InOrder))
        assertNull(r.game.rest)
        assertEquals(Wait(WaitKind.RESTART, 100_000, null), r.game.wait)
        r.join("p0", 101_000)
        assertEquals(Out.Paused(121_000), r.out.last { it is Out.Paused })
        assertEquals(Phase.PAUSED, snapshot(r.game, "p0", 101_000).phase)
        r.wake(121_000)
        assertEquals(126_000, r.all<Out.Opened>().single().opensAt)
        assertTrue(r.all<Out.Break>().isEmpty())
        // The swims are never saved: after a restart each fish stands on its slot until it swims.
        assertEquals(Out.Swam("p0", Swim.still(testRules.slots[0], 121_000)), r.all<Out.Swam>().single())
    }

    @Test
    fun `The start countdown - its time is the later of the save's answer and the latest event, and an End or a Pause before the answer behaves as today`() {
        val g = lobby(1).ask(HOST, listOf(H), 1000)
        g.tap("p0", spot(400.0), 1500) // the lobby still takes a point while the save is out
        g.pause(HOST, 1500)
        assertEquals(listOf(NOT_STARTED), g.refusals(HOST))
        g.saved(g.saves(SaveKind.START).single().id, SaveResult.OK, 1200)
        assertEquals(Out.Break(1500 + testRules.startMs, null, emptyList(), first = true), g.game.rest)
        assertEquals(Swim(testRules.slots[0], Point(400.0, 500.0), 1500, null, 1), g.all<Out.Swam>().last().swim)

        val closed = lobby(1).ask(HOST, listOf(H), 1000).end(HOST, 1100)
        closed.saved(closed.saves(SaveKind.START).single().id, SaveResult.OK, 1200)
        assertEquals(GameState.CLOSED, closed.game.state)
        assertTrue(closed.all<Out.Break>().isEmpty())
        assertNull(closed.wakeAt)
    }

    @Test
    fun `The start countdown - a Start save's OK answered after the lobby expired starts nothing, the lobby closes`() {
        val g = lobby(1).ask(HOST, listOf(H), 1000)
        g.saved(g.saves(SaveKind.START).single().id, SaveResult.OK, testRules.lobbyExpiryMs + 5)
        assertEquals(GameState.CLOSED, g.game.state)
        assertEquals(GameState.CLOSED, g.saves(SaveKind.CLOSE).single().saved.state)
        assertTrue(Out.Closed in g.out)
        assertTrue(g.all<Out.Break>().isEmpty())
        assertTrue(g.all<Out.Swam>().isEmpty())
        assertNull(g.game.rest)
        assertNull(g.wakeAt)
    }

    // ---- Fish keep their places ----

    @Test
    fun `Fish keep their places - a hook question opens with each fish where it swam in the break, and it answers from there`() {
        val g = lobby(2).start(listOf(H, H), 1000)
        g.hook("p0", 1, g.cs)
        while (g.round.isOpen) g.wake(g.wakeAt!!)
        val breakStart = g.lastReveal.nextAt!!
        g.wake(breakStart)
        g.tap("p1", spot(800.0, 700.0), breakStart + 100)
        val p1Swim = g.all<Out.Swam>().last().swim
        val p0Swim = g.game.room.swims.getValue("p0")
        val hook1 = testRules.hooks[1]
        assertEquals(Swim(hook1, Point(hook1.x, hook1.y + 70), Q1 + 5000 + H.clockMs, null, 1), p0Swim)
        g.out.clear()
        g.wake(g.game.rest!!.until)
        assertEquals(listOf("Opened", "Swam", "Swam"), g.out.map { it::class.simpleName })
        assertEquals(listOf(Out.Swam("p0", p0Swim), Out.Swam("p1", p1Swim)), g.out.drop(1))
        assertEquals(Point(800.0, 700.0), positionAt(g.game.room.swims.getValue("p1"), g.cs, testRules.speed))

        g.hook("p1", 0, g.cs)
        assertEquals(Swim(Point(800.0, 700.0), testRules.hooks[0], g.cs, 0, 3), g.all<Out.Swam>().last().swim)
        val arrival = arrivesAt(Swim(Point(800.0, 700.0), testRules.hooks[0], g.cs), testRules.speed)
        g.wake(g.round.deadline)
        val answers = (g.round as HookRound).answers
        assertEquals(arrival, answers.getValue("p1").at)
        // p0 stood on its place under the hook it bit in question 1 and never tapped: no answer in question 2.
        assertEquals(setOf("p1"), answers.keys)
        assertEquals(Outcome.NONE, g.lastReveal.reveal.players.first { it.id == "p0" }.outcome)
    }

    @Test
    fun `Fish keep their places - a fish standing at a hook bites it at once when tapped`() {
        val g = lobby(1).start(listOf(H, H), 1000)
        g.hook("p0", 0, g.cs)
        while (g.round.isOpen) g.wake(g.wakeAt!!)
        // In the break p0 swims from its place under hook 0 back onto the hook's point, then waits there.
        g.wake(g.lastReveal.nextAt!!)
        g.tap("p0", Target.Spot(testRules.hooks[0]), g.lastReveal.nextAt!! + 100)
        g.wake(g.game.rest!!.until)
        g.out.clear()
        g.hook("p0", 0, g.cs + 300)
        // The bite ends the question (p0 is the only player): the result's swim follows the reveal.
        assertEquals(Swim(testRules.hooks[0], testRules.hooks[0], g.cs + 300, 0, 3), g.all<Out.Swam>().first().swim)
        assertEquals(Out.Locked("p0", 0), g.all<Out.Locked>().single())
        assertEquals(300, (g.round as HookRound).answers.getValue("p0").elapsedMs)
    }

    @Test
    fun `Fish keep their places - after a net question each fish starts the break where it swam, a player who never swam on its slot`() {
        val g = lobby(2).start(listOf(N, H), 1000)
        g.tap("p0", spot(900.0, 400.0), g.cs)
        val swim = g.all<Out.Swam>().last().swim
        g.answer("p0", "Paris", g.cs + 100).answer("p1", "Rome", g.cs + 200)
        val breakStart = g.lastReveal.nextAt!!
        g.out.clear()
        g.wake(breakStart)
        assertEquals(
            listOf<Out>(Out.Swam("p0", swim), Out.Swam("p1", Swim.still(testRules.slots[1], 1000))),
            g.out.dropWhile { it !is Out.Break }.drop(1)
        )
    }

    @Test
    fun `Fish keep their places - a player who drops in a break and returns in the lead-in finds their fish where it was`() {
        val g = lobby(2).start(listOf(H, H), 1000)
        while (g.round.isOpen) g.wake(g.wakeAt!!)
        val breakStart = g.lastReveal.nextAt!!
        g.wake(breakStart)
        g.tap("p1", spot(800.0, 700.0), breakStart + 100)
        val swim = g.game.room.swims.getValue("p1")
        g.leave("p1", breakStart + 200)
        g.wake(g.game.rest!!.until)
        assertEquals(Out.Swam("p1", swim), g.all<Out.Swam>().last()) // sent for an absent player too
        g.join("p1", g.round.openedAt + 1000)
        assertEquals(swim, g.game.room.swims.getValue("p1"))
        assertEquals(swim, snapshot(g.game, "p1", g.round.openedAt + 1000).swims.first { it.player == "p1" }.swim)
    }

    // ---- Taps taken ----

    private fun spot(x: Double, y: Double = 500.0) = Target.Spot(Point(x, y))

    @Test
    fun `Taps taken - a point in a break, a lead-in and an open question of either kind, a hook in an open hook question only`() {
        val g = lobby(2).start(listOf(H, N), 1000)
        fun swam() = g.all<Out.Swam>().map { it.player to it.swim.to }.also { g.out.clear() }
        g.out.clear()

        // The hook question's lead-in, Q1 to Q1 + 5000: a point, no hook.
        g.hook("p0", 0, Q1 + 1000)
        assertEquals(emptyList<Any>(), swam())
        g.tap("p0", spot(400.0), Q1 + 1000)
        assertEquals(listOf("p0" to Point(400.0, 500.0)), swam())

        // Its clock: a hook and a point, from a member who has not answered.
        g.hook("p1", 0, Q1 + 5000)
        g.tap("p0", spot(450.0), Q1 + 5000)
        assertEquals(listOf("p1" to testRules.hooks[0], "p0" to Point(450.0, 500.0)), swam())
        g.wake(g.wakeAt!!)                           // p1 bites
        g.tap("p1", spot(450.0), g.game.room.lastAt) // locked on its hook: nothing
        assertEquals(emptyList<Any>(), swam())

        // The reveal: nothing.
        while (g.round.isOpen) g.wake(g.wakeAt!!)
        val revealEnd = g.lastReveal.nextAt!!
        g.out.clear()
        g.tap("p0", spot(500.0), revealEnd - 100)
        g.hook("p0", 1, revealEnd - 99)
        assertEquals(emptyList<Any>(), swam())

        // The break: a point from where the fish stands, no hook.
        g.wake(revealEnd)
        g.out.clear()
        g.hook("p0", 1, revealEnd + 100)
        assertEquals(emptyList<Any>(), swam())
        g.tap("p0", spot(600.0), revealEnd + 100)
        assertEquals(Point(450.0, 500.0), g.all<Out.Swam>().single().swim.from)
        assertEquals(listOf("p0" to Point(600.0, 500.0)), swam())

        // The net question's lead-in and its clock: a point, no hook, before and after the player's answer.
        g.wake(revealEnd + testRules.breakMs)
        g.out.clear()
        g.tap("p1", spot(700.0), revealEnd + testRules.breakMs + 100)
        g.hook("p1", 0, revealEnd + testRules.breakMs + 200)
        assertEquals(listOf("p1" to Point(700.0, 500.0)), swam())
        val cs = g.cs
        g.tap("p1", spot(750.0), cs + 100)
        g.answer("p1", "Paris", cs + 200)
        g.tap("p1", spot(800.0), cs + 300)
        g.hook("p1", 0, cs + 400)
        assertEquals(listOf("p1" to Point(750.0, 500.0), "p1" to Point(800.0, 500.0)), swam())
    }

    @Test
    fun `Taps taken - nothing while paused or in the wait after a restart, nothing from a player not connected`() {
        val g = lobby(2).start(listOf(H, H), 1000)
        g.pause(HOST, 2000).finishQuestion()
        assertEquals(WaitKind.PAUSE, g.game.wait!!.kind)
        val saved = g.saves(SaveKind.QUESTION_END).single().saved
        g.out.clear()
        g.tap("p0", spot(500.0), g.game.wait!!.since + 100)
        assertTrue(g.out.isEmpty())

        val r = G(rebuild(testRules, saved, 500_000, InOrder)).join("p0", 501_000)
        r.out.clear()
        r.tap("p0", spot(500.0), 502_000)
        r.tap("p1", spot(500.0), 502_000)
        assertTrue(r.out.isEmpty())

        val b = lobby(2).start(listOf(H, H), 1000)
        while (b.round.isOpen) b.wake(b.wakeAt!!)
        b.wake(b.lastReveal.nextAt!!).leave("p1", b.game.room.lastAt + 10)
        b.out.clear()
        b.tap("p1", spot(500.0), b.game.room.lastAt + 10)
        assertTrue(b.out.isEmpty())
    }

    @Test
    fun `Taps taken - the limit of 4 a second runs on across a break's end into the lead-in`() {
        val g = lobby(1).start(listOf(H, H), 1000)
        while (g.round.isOpen) g.wake(g.wakeAt!!)
        g.wake(g.lastReveal.nextAt!!)
        val end = g.game.rest!!.until
        // A swim sent again unchanged at the next question's open is no tap taken.
        fun taken() = g.all<Out.Swam>().map { it.swim }.distinct().filter { it.to.y == 500.0 }.map { it.to.x }
        for (i in 1..4) g.tap("p0", spot(300.0 + i), end - 1000 + 100L * i)
        assertEquals(listOf(301.0, 302.0, 303.0, 304.0), taken())
        g.tap("p0", spot(400.0), end - 500)          // a fifth in the same second: dropped
        g.tap("p0", spot(410.0), end + 50)           // the lead-in has begun, four still in the last second
        assertEquals(4, taken().size)
        assertEquals(Phase.LEAD_IN, snapshot(g.game, "p0", end + 50).phase)
        g.tap("p0", spot(420.0), end + 101)          // the first of the four has left the second
        assertEquals(listOf(301.0, 302.0, 303.0, 304.0, 420.0), taken())
    }

    // ---- Ranking, endings, saves ----

    @Test
    fun `Ranking - points, then the lower total time over right answers, then who joined first`() {
        fun row(id: String, slot: Int, points: Int, rightMs: Long) = SavedPlayer(id, "tangerine", slot, points, 0, rightMs, false)
        val rows = listOf(row("a", 0, 1000, 4000), row("b", 1, 1000, 3000), row("c", 2, 1000, 3000), row("d", 3, 1200, 9000))
        val saved = Saved(GameState.RUNNING, HOST, false, listOf(H), 0, 0, 500, 500, null, false, null, rows, null)
        val g = G(rebuild(testRules, saved, 1000, InOrder)).end(HOST, 2000)
        val ended = g.all<Out.Ended>().single()
        assertTrue(ended.early)
        assertEquals(listOf("d" to 1, "b" to 2, "c" to 3, "a" to 4), ended.ranking.map { it.id to it.place })
        assertEquals(mapOf("d" to 1, "b" to 2, "c" to 3, "a" to 4), finalPlaces(rows))
        assertEquals(listOf(4, 2, 3, 1), g.saves(SaveKind.END).single().saved.players.map { it.place })
    }

    @Test
    fun `Ending - when the questions run out, the ranking is saved`() {
        val g = lobby(2).start(listOf(H), 1000)
        g.hook("p1", 0, g.cs).finishQuestion()
        val save = g.saves(SaveKind.END).single().saved
        assertEquals(listOf(GameState.FINISHED, false), listOf(save.state, save.endedEarly))
        assertEquals(listOf(2, 1), save.players.map { it.place })
        assertEquals(listOf("p1", "p0"), g.all<Out.Ended>().single().ranking.map { it.id })
        assertNull(g.wakeAt)
    }

    @Test
    fun `Ending - End in a game saves the ranking as it stands, marked ended early`() {
        val g = lobby(2).start(listOf(H, H, H), 1000)
        g.hook("p0", 0, g.cs).finishQuestion()
        g.hook("p1", 0, g.cs + 10) // question 2 never scores
        g.end(HOST, g.cs + 5000)
        val ended = g.all<Out.Ended>().single()
        assertEquals(true, ended.early)
        assertEquals(listOf("p0", "p1"), ended.ranking.map { it.id })
        assertEquals(0, ended.ranking.last().points)
        val save = g.saves(SaveKind.END).single().saved
        assertEquals(listOf(true, 1), listOf(save.endedEarly, save.done))
    }

    @Test
    fun `Ending - no player connected for 5 minutes ends the game, a watching host not counting`() {
        val g = lobby(1).join(HOST, 500).start(listOf(H, H), 1000)
        g.leave("p0", 6000)
        g.wake(305_999)
        assertTrue(g.all<Out.Ended>().isEmpty())
        g.wake(306_000)
        assertEquals(true, g.all<Out.Ended>().single().early)
        assertEquals(306_000, g.saves(SaveKind.END).single().saved.finishedAt)
        g.join("p0", 307_000)
        assertEquals(Out.Turned("p0", OVER), g.out.last())
    }

    @Test
    fun `Ending - a return clears the empty-game clock 1 ms before the 5 minutes, not at them`() {
        val alive = lobby(1).start(listOf(H, H), 1000).leave("p0", 6000).join("p0", 305_999)
        assertTrue(alive.all<Out.Ended>().isEmpty())
        assertEquals(2, alive.all<Out.Opened>().size)
        alive.wake(700_000)
        assertTrue(alive.all<Out.Ended>().none { it.early })

        val late = lobby(1).start(listOf(H, H), 1000).leave("p0", 6000).join("p0", 306_000)
        assertEquals(true, late.all<Out.Ended>().single().early)
        assertEquals(Out.Turned("p0", OVER), late.out.last())
    }

    @Test
    fun `a join into a game that is over is turned away`() {
        val g = lobby(1).start(listOf(H), 1000).finishQuestion()
        assertEquals(GameState.FINISHED, g.game.state)
        g.out.clear()
        g.join("p0", 40_000).join("p9", 40_001)
        assertEquals(listOf(Out.Turned("p0", OVER), Out.Turned("p9", OVER)), g.out)
    }

    @Test
    fun `Last activity - written at Start, each question's end, Pause and Resume, not at a join or a look`() {
        val g = lobby(1)
        g.look("p0", "koi", 300)
        assertEquals(0, g.saves(SaveKind.LOOK).single().saved.lastActivity)
        g.start(listOf(H, H), 1000)
        assertEquals(1000, g.saves(SaveKind.START).single().saved.lastActivity)
        g.pause(HOST, 6000)
        g.wake(30_000)
        assertEquals(30_000, g.saves(SaveKind.QUESTION_END).single().saved.lastActivity)
        g.wake(35_000).wake(35_000 + testRules.breakMs)
        assertEquals(35_000 + testRules.breakMs, g.saves(SaveKind.PAUSE).single().saved.lastActivity)
        g.resume(HOST, 35_000 + testRules.breakMs + 4000)
        assertEquals(35_000 + testRules.breakMs + 4000, g.saves(SaveKind.RESUME).single().saved.lastActivity)
        assertEquals(35_000 + testRules.breakMs + 4000, g.game.lastActivity)
    }

    @Test
    fun `Expiry - a lobby 30 minutes after it opened, a started game 15 minutes after its last activity, from stored times`() {
        assertNull(expiry(testRules, GameState.LOBBY, 1000, 1000, 1000 + 1_799_999))
        assertEquals(Expiry.CLOSE, expiry(testRules, GameState.LOBBY, 1000, 1000, 1000 + 1_800_000))
        assertNull(expiry(testRules, GameState.RUNNING, 0, 50_000, 50_000 + 899_999))
        assertEquals(Expiry.FINISH_EARLY, expiry(testRules, GameState.RUNNING, 0, 50_000, 50_000 + 900_000))
        assertNull(expiry(testRules, GameState.FINISHED, 0, 0, 10_000_000))
        assertNull(expiry(testRules, GameState.CLOSED, 0, 0, 10_000_000))

        val g = lobby(1)
        g.wake(1_799_999)
        assertTrue(g.out.isEmpty())
        g.wake(1_800_000)
        assertEquals(GameState.CLOSED, g.saves(SaveKind.CLOSE).single().saved.state)
        assertTrue(Out.Closed in g.out)
    }

    @Test
    fun `Close over REST - a refused save of any kind stops the room`() {
        val g = lobby(2).start(listOf(H, H), 1000)
        g.wake(30_000)
        g.saved(g.saves(SaveKind.QUESTION_END).single().id, SaveResult.REFUSED, 31_000)
        assertEquals(Out.Stop, g.out.last())
        assertNull(g.wakeAt)
        g.out.clear()
        g.wake(40_000).end(HOST, 42_000).hook("p0", 0, 43_000)
        assertTrue(g.out.isEmpty())
        g.join("p0", 44_000)
        assertEquals(listOf<Out>(Out.Turned("p0", OVER)), g.out)
    }

    @Test
    fun `Rainbow and slime - saved with the scores at each question's end`() {
        val g = lobby(3).start(listOf(H), 1000)
        g.hook("p0", 0, g.cs).hook("p1", 1, g.cs).wake(g.round.deadline)
        val save = g.saves(SaveKind.QUESTION_END).single().saved
        assertEquals("p0", save.rainbow)
        assertEquals(listOf(false, false, true), save.players.map { it.slimed })
        assertEquals(listOf(1, 0, 0), save.players.map { it.streak })
    }

    @Test
    fun `After a restart - a game rebuilt after question 3 waits, then question 4 starts with the saved points, streaks, rainbow and slime`() {
        val g = lobby(3).start(listOf(H, H, H, H, N), 1000)
        g.hook("p1", 1, g.cs + 500).hook("p0", 0, g.cs + 1000).finishQuestion()
        g.hook("p2", 2, g.cs).hook("p1", 0, g.cs + 1000).hook("p0", 0, g.cs + 2000).finishQuestion()
        g.hook("p1", 0, g.cs + 300).hook("p0", 3, g.cs + 400).wake(g.round.deadline)
        val saved = g.saves(SaveKind.QUESTION_END).last().saved
        assertEquals(3, saved.done)

        val rebuilt = G(rebuild(testRules, saved, 100_000, InOrder))
        val p0 = rebuilt.player("p0")
        val p1 = rebuilt.player("p1")
        val p2 = rebuilt.player("p2")
        assertEquals(listOf(points(1000, 20_000) + points(2000, 20_000), 0, false), listOf(p0.points, p0.streak, p0.slimed))
        assertEquals(listOf(points(1000, 20_000) + points(300, 20_000), 2, false), listOf(p1.points, p1.streak, p1.slimed))
        assertEquals(listOf(0, 0, true), listOf(p2.points, p2.streak, p2.slimed))
        assertEquals("p1", rebuilt.game.room.rainbow)
        assertTrue(rebuilt.game.room.players.none { it.connected })
        assertEquals(Wait(WaitKind.RESTART, 100_000, null), rebuilt.game.wait)

        rebuilt.join("p0", 101_000)
        assertEquals(Out.Paused(121_000), rebuilt.out.last { it is Out.Paused })
        rebuilt.wake(120_999)
        assertTrue(rebuilt.all<Out.Opened>().isEmpty())
        rebuilt.wake(121_000)
        val q4 = rebuilt.all<Out.Opened>().single()
        assertTrue(rebuilt.all<Out.Break>().isEmpty())
        assertEquals(listOf(4, 5, 3), listOf(q4.n, q4.of, q4.asker))
        assertEquals("p1", q4.rainbow)
        assertEquals(listOf("p2"), q4.slimed)
        rebuilt.hook("p0", 0, rebuilt.cs).wake(rebuilt.round.deadline)
        assertEquals(p0.points + 1000, rebuilt.lastReveal.reveal.players.first { it.id == "p0" }.points)
        assertEquals(1, rebuilt.lastReveal.reveal.players.first { it.id == "p0" }.streak)
        assertEquals(p1.points, rebuilt.lastReveal.reveal.players.first { it.id == "p1" }.points)
    }

    @Test
    fun `After a restart - the host's Resume continues before the 20 s are up`() {
        val saved = lobby(2).start(listOf(H, H), 1000).wake(30_000).saves(SaveKind.QUESTION_END).single().saved
        val g = G(rebuild(testRules, saved, 100_000, InOrder))
        g.resume(HOST, 100_500)
        assertEquals(Out.Paused(null), g.out.last()) // nobody back yet: it waits for a player
        g.join("p1", 101_000)
        assertEquals(106_000, g.all<Out.Opened>().single().opensAt)

        val h = G(rebuild(testRules, saved, 100_000, InOrder)).join("p0", 101_000).resume(HOST, 105_000)
        assertTrue(Out.Resumed in h.out)
        assertEquals(110_000, h.all<Out.Opened>().single().opensAt)
    }

    @Test
    fun `After a restart - a game rebuilt after its last question ends as the questions ran out at its first event`() {
        val saved = lobby(1).start(listOf(H), 1000).wake(30_000).saves(SaveKind.QUESTION_END).single().saved
        assertEquals(1, saved.done)

        val byReturn = G(rebuild(testRules, saved, 100_000, InOrder)).join("p0", 101_000)
        assertEquals(false, byReturn.all<Out.Ended>().single().early)
        val end = byReturn.saves(SaveKind.END).single().saved
        assertEquals(listOf(GameState.FINISHED, false, 100_000L), listOf(end.state, end.endedEarly, end.finishedAt))
        assertEquals(Out.Turned("p0", OVER), byReturn.out.last())
        byReturn.wake(130_000).join("p0", 131_000).end(HOST, 132_000)

        val byResume = G(rebuild(testRules, saved, 100_000, InOrder)).resume(HOST, 102_000)
        assertEquals(false, byResume.all<Out.Ended>().single().early)
        assertEquals(100_000, byResume.saves(SaveKind.END).single().saved.finishedAt)
        assertTrue(byResume.all<Out.Opened>().isEmpty())
    }

    @Test
    fun `After a restart - a game rebuilt with no question left ends at the first wake, not early, though nobody returns`() {
        val saved = lobby(1).start(listOf(H), 1000).wake(30_000).saves(SaveKind.QUESTION_END).single().saved
        val g = G(rebuild(testRules, saved, 100_000, InOrder))
        assertEquals(100_000, g.game.wait!!.until)
        g.wake(100_000)
        assertEquals(false, g.all<Out.Ended>().single().early)
        g.wake(400_000)
        val end = g.saves(SaveKind.END).single().saved
        assertEquals(listOf(false, 100_000L), listOf(end.endedEarly, end.finishedAt))

        val late = G(rebuild(testRules, saved, 100_000, InOrder)).wake(400_000)
        assertEquals(false, late.saves(SaveKind.END).single().saved.endedEarly)
        val ended = G(rebuild(testRules, saved, 100_000, InOrder)).end(HOST, 100_000)
        assertEquals(false, ended.saves(SaveKind.END).single().saved.endedEarly)
    }

    @Test
    fun `Ending - End during the last reveal is not early, the questions ran out`() {
        val g = lobby(1).start(listOf(H), 1000).wake(30_000)
        assertNull(g.lastReveal.nextAt)
        g.end(HOST, 32_000)
        assertEquals(false, g.all<Out.Ended>().single().early)
        assertEquals(false, g.saves(SaveKind.END).single().saved.endedEarly)
    }

    @Test
    fun `an event stamped before the latest time seen is read at that time`() {
        val g = lobby(1).start(listOf(H, H), 1000)
        g.pause(HOST, 6000).wake(30_000).wake(35_000).wake(35_000 + testRules.breakMs)
        assertEquals(WaitKind.PAUSE, g.game.wait!!.kind)
        g.resume(HOST, 39_000) // stamped before the pause began
        assertEquals(35_000 + testRules.breakMs + testRules.leadInMs, g.all<Out.Opened>().last().opensAt)
        assertEquals(35_000 + testRules.breakMs, g.saves(SaveKind.RESUME).single().saved.lastActivity)
    }

    @Test
    fun `the snapshot's reveal drops nextAt once a Pause is held`() {
        val g = lobby(1).start(listOf(H, H), 1000).wake(30_000)
        assertEquals(35_000, snapshot(g.game, "p0", 30_000).reveal!!.nextAt)
        g.pause(HOST, 31_000)
        assertEquals(35_000, g.lastReveal.nextAt)
        assertNull(snapshot(g.game, "p0", 31_000).reveal!!.nextAt)
        g.resume(HOST, 32_000)
        assertEquals(35_000, snapshot(g.game, "p0", 32_000).reveal!!.nextAt)
    }

    // ---- The snapshot ----

    @Test
    fun `the snapshot holds the phase, the question as sent, every swim, the answer, the count and the standings`() {
        val g = lobby(2)
        assertEquals(Phase.LOBBY, snapshot(g.game, "p0", 200).phase)
        g.start(listOf(H, H), 1000)
        val lead = snapshot(g.game, "p0", 6000)
        assertEquals(Phase.LEAD_IN, lead.phase)
        assertEquals(g.all<Out.Opened>().single(), lead.question)
        assertEquals(listOf("p0", "p1"), lead.swims.map { it.player })
        g.hook("p0", 0, 10_000).wake(11_000)
        val q = snapshot(g.game, "p0", 11_000)
        assertEquals(listOf(Phase.QUESTION, true, false), listOf(q.phase, q.answered, snapshot(g.game, "p1", 11_000).answered))
        assertEquals(Out.Count(1, 2), q.count)
        assertEquals(Swim(testRules.slots[0], testRules.hooks[0], 10_000, 0, 1), q.swims.first().swim)
        g.wake(30_000)
        val reveal = snapshot(g.game, "p1", 30_000)
        assertEquals(Phase.REVEAL, reveal.phase)
        assertEquals(g.lastReveal, reveal.reveal)
        assertEquals(listOf("p0" to 1, "p1" to 2), reveal.standings.map { it.id to it.place })
        g.pause(HOST, 31_000).wake(35_000)
        val rest = snapshot(g.game, "p1", 35_000)
        assertEquals(listOf(Phase.BREAK, Out.Break(35_000 + testRules.breakMs, "p0", listOf("p1")), null, null, null), listOf(rest.phase, rest.rest, rest.question, rest.reveal, rest.until))
        g.wake(35_000 + testRules.breakMs)
        assertEquals(listOf(Phase.PAUSED, 35_000 + testRules.breakMs + 300_000, null), snapshot(g.game, "p1", 35_000 + testRules.breakMs).let { listOf(it.phase, it.until, it.rest) })
        g.end(HOST, 35_000 + testRules.breakMs + 1000)
        assertEquals(Phase.ENDED, snapshot(g.game, "p1", 35_000 + testRules.breakMs + 1000).phase)
    }

    // ---- A whole class ----

    @Test
    fun `a game of 30 played to the ranking`() {
        val g = lobby(30).start(listOf(H, N, H, N), 1000)
        val points = IntArray(30)
        val rightMs = LongArray(30)
        fun right(i: Int, elapsed: Long) {
            points[i] += points(elapsed, 20_000)
            rightMs[i] += elapsed
        }

        var cs = g.cs // question 1: player i taps hook i mod 4; hook 0 is right
        for (i in 0 until 30) g.hook("p$i", i % 4, cs + 100L * i)
        while (g.round.isOpen) g.wake(g.wakeAt!!)
        for (i in 0 until 30) if (i % 4 == 0) right(i, 100L * i)
        g.throughBreak()

        cs = g.cs // question 2: two in three right, so the net tears
        for (i in 0 until 30) g.answer("p$i", if (i % 3 != 0) "  PARIS " else "Rome", cs + 100L * i)
        assertEquals(Net.TORN, g.lastReveal.reveal.net)
        for (i in 0 until 30) if (i % 3 != 0) right(i, 100L * i)
        g.throughBreak()

        cs = g.cs // question 3: player i taps hook (i + 1) mod 4
        for (i in 0 until 30) g.hook("p$i", (i + 1) % 4, cs + 100L * i)
        while (g.round.isOpen) g.wake(g.wakeAt!!)
        for (i in 0 until 30) if (i % 4 == 3) right(i, 100L * i)
        g.throughBreak()

        cs = g.cs // question 4: ten right, so the net is pulled
        for (i in 0 until 30) g.answer("p$i", if (i < 10) "paris" else "Lyon", cs + 100L * i)
        assertEquals(Net.PULLED, g.lastReveal.reveal.net)
        for (i in 0 until 10) right(i, 100L * i)
        assertNull(g.lastReveal.nextAt)
        g.wake(g.lastReveal.reveal.endedAt + 5000)

        val ranking = g.all<Out.Ended>().single().ranking
        val expected = (0 until 30).sortedWith(compareBy({ -points[it] }, { rightMs[it] }, { it })).map { "p$it" }
        assertEquals(expected, ranking.map { it.id })
        assertEquals(expected.map { points[it.drop(1).toInt()] }, ranking.map { it.points })
        assertEquals((1..30).toList(), ranking.map { it.place })
        assertTrue(ranking.all { it.streak == 0 })
        assertEquals(4, g.saves(SaveKind.QUESTION_END).size)
        assertFalse(g.game.endedEarly)
    }

    // ---- Two to four options ----

    /** P0 taps the [right] spot, P1 first an [unused] one, which takes nothing, then the [wrong] one; then the question runs out. */
    private fun G.playHook(right: Int, wrong: Int, unused: Int?): G {
        val cs = cs
        if (unused != null) {
            val before = all<Out.Swam>().count { it.player == "p1" }
            hook("p1", unused, cs)
            assertEquals(before, all<Out.Swam>().count { it.player == "p1" })
        }
        return hook("p0", right, cs).hook("p1", wrong, cs).finishQuestion()
    }

    @Test
    fun `Two to four options - a mixed game has four places with nothing at an unused spot, one read per option but the last at Start, and the asker unchanged`() {
        val g = lobby(2)
        val random = Recorded()
        g.apply(askStart(g.game, HOST, listOf(H2, H, N, H3, H2), 1000, random))
        assertEquals(listOf(2, 4, 3, 2, 3, 2, 2), random.bounds)
        assertEquals(listOf(listOf(null, 0, 1, null), listOf(0, 1, 2, 3), emptyList<Int>(), listOf(0, 1, 2, null), listOf(null, 0, 1, null)), g.game.orders)
        g.saved(g.saves(SaveKind.START).single().id, SaveResult.OK, 1000).wake(Q1)
        assertEquals(listOf(null, "yes", "no", null), snapshot(g.game, "p0", Q1).question!!.options)

        g.playHook(right = 2, wrong = 1, unused = 0)
        g.playHook(right = 0, wrong = 1, unused = null)
        g.answer("p0", "Paris", g.cs).finishQuestion()
        g.playHook(right = 2, wrong = 0, unused = 3)
        g.playHook(right = 2, wrong = 1, unused = 3)

        val opened = g.all<Out.Opened>()
        assertEquals(
            listOf(listOf(null, "yes", "no", null), listOf("4", "3", "5", "22"), emptyList<String>(), listOf("a", "b", "c", null), listOf(null, "yes", "no", null)),
            opened.map { it.options }
        )
        // The asker goes round the four anglers on hook questions, a resting angler included (3 on the last).
        assertEquals(listOf(0, 1, 3, 2, 3), opened.map { it.asker })
        val reveals = g.all<Out.Revealed>().map { it.reveal }
        assertEquals(listOf(2, 0, null, 2, 2), reveals.map { it.rightHook })
        assertEquals(List(5) { Outcome.RIGHT }, reveals.map { r -> r.players.first { it.id == "p0" }.outcome })
        assertEquals(listOf(Outcome.WRONG, Outcome.WRONG, Outcome.NONE, Outcome.WRONG, Outcome.WRONG), reveals.map { r -> r.players.first { it.id == "p1" }.outcome })
        assertEquals(listOf(1, 1, 0, 1), g.all<Out.Locked>().filter { it.player == "p1" }.map { it.hook })
        assertEquals(1, g.all<Out.Ended>().size)
    }

    @Test
    fun `Two to four options - a game rebuilt mid-game draws every order again for its sizes and plays on with them`() {
        val g = lobby(2).start(listOf(H2, H3, H, H2), 1000)
        g.playHook(right = 2, wrong = 1, unused = 0)
        g.hook("p0", 2, g.cs).hook("p1", 0, g.cs)
        while (g.round.isOpen) g.wake(g.wakeAt!!)
        val saved = g.saves(SaveKind.QUESTION_END).last().saved
        assertEquals(2, saved.done)

        // Reads: two options 1, three options 2, four options 3, two options 1, in question order.
        val random = Recorded(1, 2, 1, 0, 0, 0, 0)
        val r = G(rebuild(testRules, saved, 100_000, random))
        assertEquals(listOf(2, 3, 2, 4, 3, 2, 2), random.bounds)
        assertEquals(listOf(listOf(null, 0, 1, null), listOf(0, 1, 2, null), listOf(1, 2, 3, 0), listOf(null, 1, 0, null)), r.game.orders)
        r.join("p0", 101_000).join("p1", 101_000).wake(121_000)

        val q3 = r.all<Out.Opened>().single()
        assertEquals(listOf(3, listOf("3", "5", "22", "4"), 2), listOf(q3.n, q3.options, q3.asker))
        r.hook("p0", 3, r.cs).hook("p1", 0, r.cs).finishQuestion()
        val q4 = r.all<Out.Opened>().last()
        assertEquals(listOf(4, listOf(null, "no", "yes", null), 3), listOf(q4.n, q4.options, q4.asker))
        r.playHook(right = 1, wrong = 2, unused = 3)
        assertEquals(listOf(3, 1), r.all<Out.Revealed>().map { it.reveal.rightHook })
        assertEquals(List(2) { Outcome.RIGHT }, r.all<Out.Revealed>().map { rv -> rv.reveal.players.first { it.id == "p0" }.outcome })
        assertEquals(1, r.all<Out.Ended>().size)
    }

    @Test
    fun `Two to four options - a four-option game saved before the release is rebuilt with the orders it always drew`() {
        val saved = lobby(1).start(listOf(H, N, H), 1000).saves(SaveKind.START).single().saved
        val random = Recorded(0, 0, 0, 3, 0, 1)
        val r = G(rebuild(testRules, saved, 100_000, random))
        assertEquals(listOf(4, 3, 2, 4, 3, 2), random.bounds)
        assertEquals(listOf(listOf(1, 2, 3, 0), emptyList<Int>(), listOf(2, 1, 0, 3)), r.game.orders)
        r.join("p0", 101_000).wake(121_000)
        assertEquals(listOf("3", "5", "22", "4"), r.all<Out.Opened>().single().options)
    }
}
