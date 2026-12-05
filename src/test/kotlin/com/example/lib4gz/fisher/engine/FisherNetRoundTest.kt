package com.example.lib4gz.fisher.engine

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/** Lead-in from 0 to 5000, clock from 5000 to 25000, the clock's cap at 45000. */
private const val START = 5000L
private const val DEADLINE = 25_000L
private const val CAP = 45_000L

private val Room.net: NetRound get() = round as NetRound

class FisherNetRoundTest {

    private val question = Question(Kind.FILL, "The capital of France is ___.", emptyList(), null, listOf("Paris", "Lutèce"), 20_000)

    private fun room(count: Int) = Room(testRules, List(count) { Player("p$it", it) })

    /** Applies each event in turn and gathers the outputs. */
    private class Run(var room: Room) {
        val out = mutableListOf<Out>()
        var wakeAt: Long? = null
        fun apply(step: Step): Run {
            room = step.room
            out += step.out
            wakeAt = step.wakeAt
            return this
        }
        fun answer(player: String, text: String, at: Long) = apply(answer(room, player, text, at))
        fun drop(player: String, at: Long) = apply(setConnected(room, player, false, at))
        fun back(player: String, at: Long) = apply(setConnected(room, player, true, at))
        fun wake(at: Long) = apply(wake(room, at))
        val reveal: Reveal? get() = room.round?.reveal
        fun result(player: String) = reveal!!.players.first { it.id == player }
        fun player(id: String) = room.players.first { it.id == id }
        fun refusals(player: String) = out.filterIsInstance<Out.Refused>().filter { it.player == player }.map { it.reason }
        val clocks get() = out.filterIsInstance<Out.Clock>()
    }

    private fun run(room: Room, q: Question = question, at: Long = 0): Run {
        val r = Run(room)
        r.apply(openNet(room, 1, q, at))
        r.out.clear()
        return r
    }

    // ---- Lead-in and Net traffic ----

    @Test
    fun `Lead-in - the question shows with no accepted answer, and the clock starts after it`() {
        val step = openNet(room(2), 1, question, 0)
        val opened = step.out.single() as Out.Opened
        assertEquals(Out.Opened(1, Kind.FILL, question.text, emptyList(), 20_000, START, DEADLINE, null, emptyList()), opened)
        assertEquals(DEADLINE, step.wakeAt)
    }

    @Test
    fun `Lead-in - an answer in the lead-in is refused and does not use up the answer`() {
        val r = run(room(2))
        r.answer("p0", "Paris", START - 1)
        assertEquals(listOf(NOT_YET), r.refusals("p0"))
        r.answer("p0", "Paris", START)
        assertEquals(setOf("p0"), r.room.net.answered)
    }

    @Test
    fun `Net traffic - the hook round's tap takes nothing in a net round, the game takes a spot there itself`() {
        val r = run(room(1))
        val step = tap(r.room, "p0", Target.Hook(0), START + 100)
        val spot = tap(r.room, "p0", Target.Spot(Point(500.0, 500.0)), START + 200)
        assertTrue(step.out.isEmpty() && spot.out.isEmpty())
        assertEquals(r.room.swims, spot.room.swims)
    }

    @Test
    fun `Net traffic - everyone gets each count and clock change, never an answer's text`() {
        val r = run(room(3))
        r.answer("p0", "Paris", START + 1000)
        r.answer("p1", "Rome", START + 2000)
        assertEquals(
            listOf(
                Out.Locked("p0", null), Out.Count(1, 3), Out.Clock(DEADLINE + 1000, false),
                Out.Locked("p1", null), Out.Count(2, 3)
            ),
            r.out
        )
    }

    // ---- The event table ----

    @Test
    fun `A right answer - one second more on the clock`() {
        val r = run(room(3))
        r.answer("p0", "Paris", START + 1000)
        assertEquals(DEADLINE + 1000, r.room.net.deadline)
        assertEquals(listOf(Out.Clock(DEADLINE + 1000, false)), r.clocks)
        assertEquals(DEADLINE + 1000, r.wakeAt)
    }

    @Test
    fun `The first wrong answer of its kind - no change`() {
        val r = run(room(3))
        r.answer("p0", "Rome", START + 1000)
        r.answer("p1", "Berlin", START + 1500)
        assertEquals(DEADLINE, r.room.net.deadline)
        assertTrue(r.clocks.isEmpty())
    }

    @Test
    fun `Each later wrong answer with the same text - half a second less`() {
        val r = run(room(4))
        r.answer("p0", "Rome", START + 1000)
        r.answer("p1", "  ROME ", START + 1500)
        r.answer("p2", "rome", START + 2000)
        assertEquals(DEADLINE - 1000, r.room.net.deadline)
        assertEquals(listOf(Out.Clock(DEADLINE - 500, false), Out.Clock(DEADLINE - 1000, false)), r.clocks)
        assertEquals(listOf(false, true, true), listOf("p0", "p1", "p2").map { r.room.net.answers.getValue(it).repeated })
    }

    @Test
    fun `More than half the players right - the net stops climbing and the question stays open for the others`() {
        val r = run(room(3))
        r.answer("p0", "Paris", START + 1000)
        r.answer("p1", "paris", START + 2000)
        assertEquals(Out.Clock(DEADLINE + 2000, true), r.clocks.last())
        assertTrue(r.room.net.safe)
        assertNull(r.reveal)
        r.answer("p2", "Rome", START + 3000)
        assertEquals(Outcome.WRONG, r.result("p2").outcome)
        assertEquals(Net.TORN, r.reveal!!.net)
    }

    @Test
    fun `The clock ends - the result shows`() {
        val r = run(room(2))
        r.answer("p0", "Paris", START + 1000)
        assertEquals(DEADLINE + 1000, r.wakeAt)
        r.wake(DEADLINE + 999)
        assertNull(r.reveal)
        r.wake(DEADLINE + 1000)
        assertEquals(DEADLINE + 1000, r.reveal!!.endedAt)
        assertNull(r.wakeAt)
    }

    @Test
    fun `Everyone has answered - the result shows`() {
        val r = run(room(2))
        r.answer("p0", "Paris", START + 1000)
        r.answer("p1", "Lyon", START + 4000)
        assertEquals(START + 4000, r.reveal!!.endedAt)
        assertEquals("Paris", r.reveal!!.rightAnswer)
        assertNull(r.reveal!!.rightHook)
    }

    // ---- The result table ----

    @Test
    fun `More than half were right - the net tears, right answers score and grow, the rest score nothing from zero`() {
        val start = room(4).let { it.copy(players = it.players.map { p -> p.copy(streak = 2, points = 100) }) }
        val r = run(start)
        r.answer("p0", "Paris", START)
        r.answer("p1", "Paris", START + 10_000)
        r.answer("p2", "Lutèce", START + 12_000)
        r.answer("p3", "Rome", START + 13_000)
        val reveal = r.reveal!!
        assertEquals(Net.TORN, reveal.net)
        assertEquals(PlayerResult("p0", Outcome.RIGHT, 1000, 1100, 3, 1), r.result("p0"))
        assertEquals(PlayerResult("p1", Outcome.RIGHT, 750, 850, 3, 2), r.result("p1"))
        assertEquals(PlayerResult("p2", Outcome.RIGHT, 700, 800, 3, 3), r.result("p2"))
        assertEquals(PlayerResult("p3", Outcome.WRONG, 0, 100, 0, 4), r.result("p3"))
    }

    @Test
    fun `More than half were right - no answer scores nothing and starts from zero`() {
        val start = room(3).let { it.copy(players = it.players.map { p -> p.copy(streak = 2) }) }
        val r = run(start)
        r.answer("p0", "Paris", START)
        r.answer("p1", "Paris", START)
        r.wake(CAP)
        assertEquals(Net.TORN, r.reveal!!.net)
        assertEquals(PlayerResult("p2", Outcome.NONE, 0, 0, 0, 3), r.result("p2"))
    }

    @Test
    fun `Half or fewer were right - the net is pulled, every streak is 0 and right answers keep their points`() {
        val start = room(3).let { it.copy(players = it.players.map { p -> p.copy(streak = 4) }) }
        val r = run(start)
        r.answer("p0", "Paris", START + 10_000)
        r.answer("p1", "Rome", START + 11_000)
        r.wake(CAP)
        assertEquals(Net.PULLED, r.reveal!!.net)
        assertEquals(PlayerResult("p0", Outcome.RIGHT, 750, 750, 0, 1), r.result("p0"))
        assertEquals(10_000, r.player("p0").rightMs)
        assertEquals(0, r.result("p1").streak)
        assertEquals(0, r.result("p2").streak)
    }

    @Test
    fun `exactly half right - pulled`() {
        val r = run(room(4))
        r.answer("p0", "Paris", START)
        r.answer("p1", "Paris", START)
        assertFalse(r.room.net.safe)
        r.answer("p2", "Rome", START)
        r.answer("p3", "Lyon", START)
        assertEquals(Net.PULLED, r.reveal!!.net)
    }

    @Test
    fun `one player alone - torn when right`() {
        val r = run(room(1))
        r.answer("p0", "Paris", START + 500)
        assertEquals(Net.TORN, r.reveal!!.net)
        assertEquals(1, r.result("p0").streak)
        val alone = run(room(1))
        alone.answer("p0", "Rome", START + 500)
        assertEquals(Net.PULLED, alone.reveal!!.net)
    }

    // ---- Net deadline ----

    @Test
    fun `Net deadline - start plus clockMs plus 1000 a right answer less 500 a repeated wrong one`() {
        val r = run(room(8))
        r.answer("p0", "Paris", START + 100)
        r.answer("p1", "Rome", START + 200)
        r.answer("p2", "Rome", START + 300)
        r.answer("p3", "Paris", START + 400)
        r.answer("p4", "Rome", START + 500)
        r.answer("p5", "Lyon", START + 600)
        assertEquals(START + 20_000 + 2 * 1000 - 2 * 500, r.room.net.deadline)
    }

    @Test
    fun `Net deadline - a deadline pushed to twice the time and no further`() {
        val r = run(room(30))
        for (i in 0 until 25) r.answer("p$i", "Paris", START + 100L * i)
        assertEquals(CAP, r.room.net.deadline)
        assertEquals(Out.Clock(CAP, true), r.clocks.last())
        assertEquals(20, r.clocks.size) // the 20th right answer reaches the cap; the last five change nothing
        r.answer("p25", "Rome", START + 3000)
        r.answer("p26", "Rome", START + 3100)
        assertEquals(CAP, r.room.net.deadline) // 25 right less one repeat is still past the cap
    }

    @Test
    fun `Net deadline - a cut that ends the question at once`() {
        val r = run(room(4), question.copy(clockMs = 5000))
        r.answer("p0", "Rome", 9000)
        r.answer("p1", "Rome", 9000)
        assertNull(r.reveal)
        r.answer("p2", "Rome", 9000) // 5000 + 5000 - 1000 = 9000, at the answer's time
        assertEquals(9000, r.reveal!!.endedAt)
        assertEquals(Net.PULLED, r.reveal!!.net)
        assertEquals(Outcome.NONE, r.result("p3").outcome)
    }

    @Test
    fun `Net deadline - an answer at or after the deadline is refused`() {
        val r = run(room(2))
        r.answer("p0", "Paris", DEADLINE)
        assertEquals(listOf(NO_QUESTION), r.refusals("p0"))
        assertEquals(DEADLINE, r.reveal!!.endedAt)
    }

    // ---- Points ----

    @Test
    fun `Points - at the answer, against the starting clock, so an answer after it scores 500`() {
        val r = run(room(3))
        r.answer("p2", "Paris", START)
        r.answer("p0", "Paris", START + 5000)
        r.answer("p1", "Paris", DEADLINE + 1500) // the clock stretched to 27000
        r.wake(CAP)
        assertEquals(points(5000, 20_000), r.result("p0").gained)
        assertEquals(500, r.result("p1").gained)
        assertEquals(21_500, r.player("p1").rightMs)
    }

    // ---- Matching ----

    @Test
    fun `Matching - NFC, trimmed, inner spaces made one, case ignored, accents kept`() {
        assertEquals("ho chi minh", matchText("  Ho \t Chi  MINH \n"))
        assertEquals("má", matchText("MÁ"))
        assertEquals(matchText("Lutèce"), matchText("LUTÈCE"))
        assertEquals("", matchText(" \t\n "))
        val r = run(room(3))
        r.answer("p0", "  lUTÈCE  ", START)
        assertTrue(r.room.net.answers.getValue("p0").right)
    }

    @Test
    fun `ma against má`() {
        val q = question.copy(text = "Con ___ ơi", accepted = listOf("má"))
        val r = run(room(3), q)
        r.answer("p0", "ma", START)
        r.answer("p1", "Má", START)
        r.answer("p2", "má", START)
        assertEquals(listOf(Outcome.WRONG, Outcome.RIGHT, Outcome.RIGHT), listOf("p0", "p1", "p2").map { r.result(it).outcome })
    }

    @Test
    fun `a blank answer is refused and does not use up the answer`() {
        val r = run(room(2))
        r.answer("p0", "", START)
        r.answer("p0", "   \t ", START + 10)
        assertEquals(listOf(BLANK, BLANK), r.refusals("p0"))
        assertTrue(r.room.net.answers.isEmpty())
        r.answer("p0", "Paris", START + 20)
        assertTrue(r.room.net.answers.getValue("p0").right)
    }

    @Test
    fun `Matching - lower case ignores the default locale`() {
        val before = java.util.Locale.getDefault()
        try {
            java.util.Locale.setDefault(java.util.Locale.forLanguageTag("tr-TR"))
            assertEquals("i", matchText("I"))
            assertEquals(matchText("paris"), matchText("PARIS"))
            val r = run(room(2))
            r.answer("p0", "PARIS", START)
            assertTrue(r.room.net.answers.getValue("p0").right)
        } finally {
            java.util.Locale.setDefault(before)
        }
    }

    @Test
    fun `an answer of only invisible format characters is blank and does not use up the answer`() {
        val r = run(room(2))
        r.answer("p0", "\u200b", START)
        r.answer("p0", " \ufeff\u200b ", START + 10)
        assertEquals(listOf(BLANK, BLANK), r.refusals("p0"))
        assertTrue(r.room.net.answers.isEmpty())
        r.answer("p0", "Pa\u200bris", START + 20) // a visible answer keeps its format characters: not "paris"
        assertFalse(r.room.net.answers.getValue("p0").right)
    }

    @Test
    fun `a member who dropped cannot answer until they return`() {
        val r = run(room(2))
        r.drop("p0", START)
        r.answer("p0", "Paris", START + 100)
        assertEquals(listOf(NOT_MEMBER), r.refusals("p0"))
        r.back("p0", START + 200)
        r.answer("p0", "Paris", START + 300)
        assertTrue(r.room.net.answers.getValue("p0").right)
    }

    @Test
    fun `an answer over the limit is refused and does not use up the answer`() {
        val r = run(room(2))
        r.answer("p0", "a".repeat(201), START)
        assertEquals(listOf("An answer can be at most 200 characters."), r.refusals("p0"))
        r.answer("p0", "  " + "a".repeat(200) + "  ", START + 10)
        assertEquals(setOf("p0"), r.room.net.answered)
    }

    @Test
    fun `a second answer from one player is refused and the first stands`() {
        val r = run(room(2))
        r.answer("p0", "Rome", START)
        r.answer("p0", "Paris", START + 100)
        assertEquals(listOf(ALREADY), r.refusals("p0"))
        assertEquals("rome", r.room.net.answers.getValue("p0").text)
        r.wake(CAP)
        assertEquals(Outcome.WRONG, r.result("p0").outcome)
    }

    // ---- Members and Every player has answered ----

    @Test
    fun `Members - a player away at the open cannot answer, counts as no answer and not in more than half`() {
        val base = room(3).let { it.copy(players = it.players.map { p -> if (p.id == "p2") p.copy(connected = false) else p }) }
        val r = run(base)
        assertEquals(setOf("p0", "p1"), r.room.net.members)
        r.back("p2", START)
        r.answer("p2", "Paris", START + 100)
        assertEquals(listOf(NOT_MEMBER), r.refusals("p2"))
        r.answer("p0", "Paris", START + 200)
        r.answer("p1", "Paris", START + 300)
        assertEquals(Net.TORN, r.reveal!!.net) // 2 of 2 members; p2 does not count
        assertEquals(Outcome.NONE, r.result("p2").outcome)
    }

    @Test
    fun `Members - a member who drops and returns before the end may still answer`() {
        val r = run(room(2))
        r.drop("p1", START + 100)
        r.back("p1", START + 2000)
        r.answer("p1", "Paris", START + 2500)
        r.wake(CAP)
        assertEquals(Outcome.RIGHT, r.result("p1").outcome)
    }

    @Test
    fun `Every player has answered - checked on a drop and on a return`() {
        val r = run(room(3))
        r.answer("p0", "Paris", START)
        r.drop("p1", START + 100)
        assertNull(r.reveal)
        r.drop("p2", START + 200)
        assertEquals(START + 200, r.reveal!!.endedAt)

        val back = run(room(2))
        back.answer("p0", "Paris", START)
        back.drop("p0", START + 10)
        back.drop("p1", START + 20)
        back.wake(START + 5000)
        assertNull(back.reveal) // no member connected: the clock runs
        back.back("p0", START + 6000)
        assertEquals(START + 6000, back.reveal!!.endedAt)
    }

    // ---- Rainbow and slime, and the wake rule ----

    @Test
    fun `Rainbow and slime - the fastest right answer gets the rainbow, a tie goes to the answer taken first, nobody is slimed`() {
        val start = room(3).let { it.copy(players = it.players.map { p -> p.copy(slimed = p.id == "p2") }, rainbow = "p2") }
        val r = run(start)
        r.answer("p1", "Paris", START + 700)
        r.answer("p0", "Paris", START + 700)
        r.wake(CAP)
        assertEquals("p1", r.reveal!!.fastest)
        assertEquals("p1", r.room.rainbow)
        assertTrue(r.room.players.none { it.slimed })
        assertEquals(Outcome.NONE, r.result("p2").outcome)
    }

    @Test
    fun `no right answer leaves no rainbow`() {
        val r = run(room(2).copy(rainbow = "p0"))
        r.answer("p0", "Rome", START)
        r.wake(CAP)
        assertNull(r.room.rainbow)
    }

    @Test
    fun `a hook question after a net one opens with the net's rainbow and no slime`() {
        val r = run(room(2))
        r.answer("p0", "Paris", START)
        r.wake(CAP)
        val hook = Question(Kind.CHOICE, "2 + 2?", listOf("4", "3", "5", "22"), 0, emptyList(), 20_000)
        val next = openHook(r.room, 2, hook, CAP + 5000, java.util.Random(1))
        val opened = next.out.filterIsInstance<Out.Opened>().single()
        assertEquals("p0", opened.rainbow)
        assertEquals(emptyList<String>(), opened.slimed)
    }

    @Test
    fun `a late wake changes no result`() {
        val onTime = run(room(3))
        onTime.answer("p0", "Paris", START + 100)
        onTime.wake(onTime.wakeAt!!)
        val late = run(room(3))
        late.answer("p0", "Paris", START + 100)
        late.wake(DEADLINE + 60_000)
        assertEquals(onTime.reveal, late.reveal)
        assertEquals(DEADLINE + 1000, late.reveal!!.endedAt)
    }

    @Test
    fun `a net question does not open while another is open or no player is connected`() {
        val opened = openNet(room(1), 1, question, 0).room
        assertThrows(IllegalArgumentException::class.java) { openNet(opened, 2, question, 1) }
        val away = room(1).let { it.copy(players = it.players.map { p -> p.copy(connected = false) }) }
        assertThrows(IllegalArgumentException::class.java) { openNet(away, 1, question, 0) }
    }
}
