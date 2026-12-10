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

    /** Start by the host at [at], its save answered OK at once. */
    fun start(qs: List<Question>, at: Long): G {
        ask(HOST, qs, at)
        return saved(saves(SaveKind.START).last().id, SaveResult.OK, at)
    }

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
        g.finishQuestion()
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
        assertEquals(Out.Turned("late", STARTED), g.all<Out.Turned>().single())
        g.look("p0", "koi", 1200)
        assertEquals(listOf(LOBBY_ONLY), g.refusals("p0"))
        g.ask(HOST, listOf(H), 1300)
        assertEquals(listOf(STARTING), g.refusals(HOST))

        g.saved(startSave.id, SaveResult.FAILED, 1500)
        assertEquals(listOf(STARTING, START_FAILED), g.refusals(HOST))
        assertEquals(GameState.LOBBY, g.game.state)
        g.start(listOf(H), 2000)
        assertEquals(2000, g.all<Out.Opened>().single().opensAt - testRules.leadInMs)

        val later = lobby(1).ask(HOST, listOf(H), 1000)
        later.saved(later.saves(SaveKind.START).single().id, SaveResult.OK, 4000)
        assertEquals(9000, later.all<Out.Opened>().single().opensAt) // the lead-in starts at the save's OK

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
    fun `Reveal - 5 s, then a 5 s break, then the next question by itself, after the last one the game ends with no break`() {
        val g = lobby(1).start(listOf(H, N), 1000)
        assertEquals(Out.Opened(1, Kind.CHOICE, H.text, H.options, 20_000, 6000, 26_000, null, emptyList(), 2, 0), g.all<Out.Opened>().single())
        g.hook("p0", 0, 6000)
        g.wake(g.wakeAt!!)
        val first = g.lastReveal
        assertEquals(first.reveal.endedAt + 5000, first.nextAt) // nextAt stays the reveal's end
        assertEquals(first.nextAt, g.wakeAt)
        g.wake(first.nextAt!! - 1)
        assertTrue(g.all<Out.Break>().isEmpty())
        g.wake(first.nextAt!!)
        assertEquals(listOf<Out>(Out.Break(first.nextAt!! + 5000, "p0", emptyList())), g.out.takeLast(1))
        assertEquals(first.nextAt!! + 5000, g.wakeAt)
        g.wake(first.nextAt!! + 4999)
        assertEquals(1, g.all<Out.Opened>().size)
        g.wake(first.nextAt!! + 5000)
        val second = g.all<Out.Opened>().last()
        assertEquals(listOf(2, Kind.FILL, 3), listOf(second.n, second.kind, second.asker))
        assertEquals(first.nextAt!! + 10_000, second.opensAt)
        assertNull(g.game.rest)
        g.answer("p0", "Paris", second.opensAt)
        assertNull(g.lastReveal.nextAt)
        assertTrue(g.all<Out.Ended>().isEmpty())
        g.wake(g.lastReveal.reveal.endedAt + 5000)
        assertEquals(1, g.all<Out.Ended>().size)
        assertEquals(1, g.all<Out.Break>().size) // none before the ranking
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
        g.wake(26_000)
        assertEquals(31_000, g.lastReveal.nextAt)
        g.wake(31_000)
        assertEquals(Out.Break(36_000, null, listOf("p0", "p1")), g.out.last()) // the break runs with nobody there
        g.wake(36_000)
        assertEquals(Out.Paused(null), g.out.last())
        assertEquals(1, g.all<Out.Opened>().size)
        assertEquals(7100 + 300_000, g.wakeAt)
        g.join("p1", 40_000)
        assertEquals(listOf(Out.Resumed), g.out.filter { it == Out.Resumed })
        assertEquals(45_000, g.all<Out.Opened>().last().opensAt)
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

    @Test
    fun `Pause - takes effect when the current question ends, never inside one, and lifts by itself after 5 minutes`() {
        val g = lobby(1).start(listOf(H, H), 1000)
        g.pause(HOST, 7000)
        assertTrue(g.out.none { it is Out.Paused })
        g.hook("p0", 0, 8000)
        g.wake(g.wakeAt!!)
        val ended = g.lastReveal
        assertNull(ended.nextAt)
        assertEquals(1, g.lastReveal.reveal.n)
        val revealEnd = ended.reveal.endedAt + 5000
        g.wake(revealEnd)
        assertTrue(g.out.none { it is Out.Paused }) // the break runs first
        assertEquals(revealEnd + 5000, g.game.rest!!.until)
        val breakEnd = revealEnd + 5000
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
        assertEquals(listOf("Opened", "Revealed", "Break", "Opened", "Revealed", "Break", "Opened", "Revealed", "Ended"), kinds)
        val breaks = g.all<Out.Break>()
        val opened = g.all<Out.Opened>()
        val reveals = g.all<Out.Revealed>()
        for (i in 0..1) {
            assertEquals(reveals[i].nextAt!! + testRules.breakMs, breaks[i].until)
            assertEquals(breaks[i].until + testRules.leadInMs, opened[i + 1].opensAt)
            assertEquals(opened[i + 1].rainbow to opened[i + 1].slimed, breaks[i].rainbow to breaks[i].slimed)
        }
        assertEquals(Out.Break(reveals[0].nextAt!! + 5000, "p0", listOf("p1")), breaks[0])
        assertEquals(Out.Break(reveals[1].nextAt!! + 5000, "p1", listOf("p0")), breaks[1])
        assertNull(g.game.rest)
    }

    @Test
    fun `A break - every fish back on its slot as it starts, no swim sent, every fish in the snapshot`() {
        val g = lobby(2).join(HOST, 50).start(listOf(H, H), 1000)
        g.hook("p0", 2, g.cs).tap("p1", Target.Spot(Point(1500.0, 300.0)), g.cs)
        while (g.round.isOpen) g.wake(g.wakeAt!!)
        val start = g.lastReveal.nextAt!!
        g.out.clear()
        g.wake(start)
        assertEquals(listOf<Out>(Out.Break(start + 5000, null, listOf("p1"))), g.out) // p0 wrong, p1 no answer
        assertEquals(
            mapOf("p0" to Swim.still(testRules.slots[0], start), "p1" to Swim.still(testRules.slots[1], start)),
            g.game.room.swims
        )
        val seen = snapshot(g.game, "p1", start + 100)
        assertEquals(Phase.BREAK, seen.phase)
        assertEquals(g.game.rest, seen.rest)
        assertEquals(listOf("p0", "p1"), seen.swims.map { it.player })
        assertEquals(listOf(null, null, null, null, false), listOf(seen.question, seen.count, seen.clock, seen.reveal, seen.answered))
        assertNull(seen.until)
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
        assertEquals(g.all<Out.Break>().single().until, pausedAt)
        assertEquals(listOf("Revealed", "Break", "Paused"), g.out.filter { it is Out.Revealed || it is Out.Break || it is Out.Paused }.map { it::class.simpleName })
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
        assertEquals(start + 5000, g.wakeAt)
        g.wake(start + 5000)
        assertEquals(Out.Paused(null), g.out.last())
        assertEquals(WaitKind.NO_PLAYER, g.game.wait!!.kind)
        assertEquals(Phase.PAUSED, snapshot(g.game, "p0", start + 5000).phase)
        g.join("p0", start + 9000)
        assertEquals(start + 14_000, g.all<Out.Opened>().last().opensAt)

        while (g.round.isOpen) g.wake(g.wakeAt!!)
        val next = g.lastReveal.nextAt!!
        g.wake(next).leave("p0", next + 100).join("p0", next + 2000)
        val outs = g.out.size
        g.wake(next + 5000)
        assertEquals(next + 10_000, g.all<Out.Opened>().last().opensAt)
        assertTrue(g.out.drop(outs).none { it is Out.Paused || it == Out.Resumed })
        assertEquals(setOf("p0"), g.round.members)
    }

    @Test
    fun `A break - with nobody back 5 minutes after the last player left, the game ends early, a break on the way`() {
        val g = lobby(1).start(listOf(H, H), 1000)
        g.leave("p0", 2000)
        g.wake(400_000)
        assertEquals(1, g.all<Out.Break>().size)
        assertEquals(302_000, g.saves(SaveKind.END).single().saved.finishedAt)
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

    // ---- Taps taken ----

    private fun spot(x: Double, y: Double = 500.0) = Target.Spot(Point(x, y))

    @Test
    fun `Taps taken - a point in a break, a lead-in and an open question of either kind, a hook in an open hook question only`() {
        val g = lobby(2).start(listOf(H, N), 1000)
        fun swam() = g.all<Out.Swam>().map { it.player to it.swim.to }.also { g.out.clear() }
        g.out.clear()

        // The hook question's lead-in, 1000 to 6000: a point, no hook.
        g.hook("p0", 0, 2000)
        assertEquals(emptyList<Any>(), swam())
        g.tap("p0", spot(400.0), 2000)
        assertEquals(listOf("p0" to Point(400.0, 500.0)), swam())

        // Its clock: a hook and a point, from a member who has not answered.
        g.hook("p1", 0, 6000)
        g.tap("p0", spot(450.0), 6000)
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

        // The break: a point from its slot, no hook.
        g.wake(revealEnd)
        g.out.clear()
        g.hook("p0", 1, revealEnd + 100)
        assertEquals(emptyList<Any>(), swam())
        g.tap("p0", spot(600.0), revealEnd + 100)
        assertEquals(testRules.slots[0], g.all<Out.Swam>().single().swim.from)
        assertEquals(listOf("p0" to Point(600.0, 500.0)), swam())

        // The net question's lead-in and its clock: a point, no hook, before and after the player's answer.
        g.wake(revealEnd + 5000)
        g.out.clear()
        g.tap("p1", spot(700.0), revealEnd + 5100)
        g.hook("p1", 0, revealEnd + 5200)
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
        fun taken() = g.all<Out.Swam>().filter { it.swim.to.y == 500.0 }.map { it.swim.to.x }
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
        g.hook("p1", 0, 6000).finishQuestion()
        val save = g.saves(SaveKind.END).single().saved
        assertEquals(listOf(GameState.FINISHED, false), listOf(save.state, save.endedEarly))
        assertEquals(listOf(2, 1), save.players.map { it.place })
        assertEquals(listOf("p1", "p0"), g.all<Out.Ended>().single().ranking.map { it.id })
        assertNull(g.wakeAt)
    }

    @Test
    fun `Ending - End in a game saves the ranking as it stands, marked ended early`() {
        val g = lobby(2).start(listOf(H, H, H), 1000)
        g.hook("p0", 0, 6000).finishQuestion()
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
        g.leave("p0", 2000)
        g.wake(301_999)
        assertTrue(g.all<Out.Ended>().isEmpty())
        g.wake(302_000)
        assertEquals(true, g.all<Out.Ended>().single().early)
        assertEquals(302_000, g.saves(SaveKind.END).single().saved.finishedAt)
        g.join("p0", 303_000)
        assertEquals(Out.Turned("p0", OVER), g.out.last())
    }

    @Test
    fun `Ending - a return clears the empty-game clock 1 ms before the 5 minutes, not at them`() {
        val alive = lobby(1).start(listOf(H, H), 1000).leave("p0", 2000).join("p0", 301_999)
        assertTrue(alive.all<Out.Ended>().isEmpty())
        assertEquals(2, alive.all<Out.Opened>().size)
        alive.wake(700_000)
        assertTrue(alive.all<Out.Ended>().none { it.early })

        val late = lobby(1).start(listOf(H, H), 1000).leave("p0", 2000).join("p0", 302_000)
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
        g.pause(HOST, 2000)
        g.wake(26_000)
        assertEquals(26_000, g.saves(SaveKind.QUESTION_END).single().saved.lastActivity)
        g.wake(31_000).wake(36_000)
        assertEquals(36_000, g.saves(SaveKind.PAUSE).single().saved.lastActivity)
        g.resume(HOST, 40_000)
        assertEquals(40_000, g.saves(SaveKind.RESUME).single().saved.lastActivity)
        assertEquals(40_000, g.game.lastActivity)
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
        g.wake(26_000)
        g.saved(g.saves(SaveKind.QUESTION_END).single().id, SaveResult.REFUSED, 27_000)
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
        g.hook("p0", 0, 6000).hook("p1", 1, 6000).wake(26_000)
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
        val saved = lobby(2).start(listOf(H, H), 1000).wake(26_000).saves(SaveKind.QUESTION_END).single().saved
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
        val saved = lobby(1).start(listOf(H), 1000).wake(26_000).saves(SaveKind.QUESTION_END).single().saved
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
        val saved = lobby(1).start(listOf(H), 1000).wake(26_000).saves(SaveKind.QUESTION_END).single().saved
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
        val g = lobby(1).start(listOf(H), 1000).wake(26_000)
        assertNull(g.lastReveal.nextAt)
        g.end(HOST, 28_000)
        assertEquals(false, g.all<Out.Ended>().single().early)
        assertEquals(false, g.saves(SaveKind.END).single().saved.endedEarly)
    }

    @Test
    fun `an event stamped before the latest time seen is read at that time`() {
        val g = lobby(1).start(listOf(H, H), 1000)
        g.pause(HOST, 2000).wake(26_000).wake(31_000).wake(36_000)
        assertEquals(WaitKind.PAUSE, g.game.wait!!.kind)
        g.resume(HOST, 35_000) // stamped before the pause began
        assertEquals(36_000 + 5000, g.all<Out.Opened>().last().opensAt)
        assertEquals(36_000, g.saves(SaveKind.RESUME).single().saved.lastActivity)
    }

    @Test
    fun `the snapshot's reveal drops nextAt once a Pause is held`() {
        val g = lobby(1).start(listOf(H, H), 1000).wake(26_000)
        assertEquals(31_000, snapshot(g.game, "p0", 26_000).reveal!!.nextAt)
        g.pause(HOST, 27_000)
        assertEquals(31_000, g.lastReveal.nextAt)
        assertNull(snapshot(g.game, "p0", 27_000).reveal!!.nextAt)
        g.resume(HOST, 28_000)
        assertEquals(31_000, snapshot(g.game, "p0", 28_000).reveal!!.nextAt)
    }

    // ---- The snapshot ----

    @Test
    fun `the snapshot holds the phase, the question as sent, every swim, the answer, the count and the standings`() {
        val g = lobby(2)
        assertEquals(Phase.LOBBY, snapshot(g.game, "p0", 200).phase)
        g.start(listOf(H, H), 1000)
        val lead = snapshot(g.game, "p0", 2000)
        assertEquals(Phase.LEAD_IN, lead.phase)
        assertEquals(g.all<Out.Opened>().single(), lead.question)
        assertEquals(listOf("p0", "p1"), lead.swims.map { it.player })
        g.hook("p0", 0, 6000).wake(7000)
        val q = snapshot(g.game, "p0", 7000)
        assertEquals(listOf(Phase.QUESTION, true, false), listOf(q.phase, q.answered, snapshot(g.game, "p1", 7000).answered))
        assertEquals(Out.Count(1, 2), q.count)
        assertEquals(Swim(testRules.slots[0], testRules.hooks[0], 6000, 0, 1), q.swims.first().swim)
        g.wake(26_000)
        val reveal = snapshot(g.game, "p1", 26_000)
        assertEquals(Phase.REVEAL, reveal.phase)
        assertEquals(g.lastReveal, reveal.reveal)
        assertEquals(listOf("p0" to 1, "p1" to 2), reveal.standings.map { it.id to it.place })
        g.pause(HOST, 27_000).wake(31_000)
        val rest = snapshot(g.game, "p1", 31_000)
        assertEquals(listOf(Phase.BREAK, Out.Break(36_000, "p0", listOf("p1")), null, null, null), listOf(rest.phase, rest.rest, rest.question, rest.reveal, rest.until))
        g.wake(36_000)
        assertEquals(listOf(Phase.PAUSED, 336_000L, null), snapshot(g.game, "p1", 36_000).let { listOf(it.phase, it.until, it.rest) })
        g.end(HOST, 37_000)
        assertEquals(Phase.ENDED, snapshot(g.game, "p1", 37_000).phase)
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
        g.saved(g.saves(SaveKind.START).single().id, SaveResult.OK, 1000)
        assertEquals(listOf(null, "yes", "no", null), snapshot(g.game, "p0", 1000).question!!.options)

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
