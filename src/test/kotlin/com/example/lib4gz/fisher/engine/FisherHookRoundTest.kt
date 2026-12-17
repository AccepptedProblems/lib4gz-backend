package com.example.lib4gz.fisher.engine

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.DynamicTest
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestFactory
import java.util.Random
import kotlin.math.abs

/** The plan's Fixed numbers, as the caller's settings would fill them. */
internal val testRules = Rules(
    seaWidth = 1600, seaHeight = 900,
    swimMin = Point(20.0, 200.0), swimMax = Point(1580.0, 880.0),
    speed = 600.0,
    hooks = listOf(Point(260.0, 330.0), Point(620.0, 330.0), Point(980.0, 330.0), Point(1340.0, 330.0)),
    slots = List(30) { Point(125.0 + 150 * (it % 10), 560.0 + 110 * (it / 10)) },
    places = Places(perRow = 3, dx = 76.0, below = 70.0, dy = 58.0, maxRows = 8),
    leadInMs = 5000, tapsPerSecond = 4, maxAnswerLength = 200,
    revealMs = 5000, breakMs = 10_000, startMs = 4000, pauseMaxMs = 300_000, emptyEndMs = 300_000, restartWaitMs = 20_000,
    lobbyExpiryMs = 1_800_000, gameExpiryMs = 900_000, maxPlayers = 30,
    looks = listOf("tangerine", "clown", "puffer", "angel", "tang", "betta", "koi", "guppy")
)

/** A random source that gives [values] in turn to every `nextInt(bound)` and refuses anything else. */
private class Rolls(vararg values: Int) : Random() {
    private val left = ArrayDeque(values.toList())
    override fun nextInt(bound: Int): Int {
        val value = left.removeFirstOrNull() ?: error("The random source was read more times than expected")
        require(value in 0 until bound) { "Roll $value is outside 0 until $bound" }
        return value
    }

    /** Every roll given was read. */
    val used: Boolean get() = left.isEmpty()
}

/** The open or last question, as a hook round. */
private val Room.hook: HookRound get() = round as HookRound

/** Rolls that keep the hooks in option order: hook h carries option h. */
private fun inOrder() = Rolls(3, 2, 1)

/** Positions are compared within this many sea units. */
private const val TOLERANCE = 1e-6

/** Lead-in from 0 to 5000, clock from 5000 to 25000. */
private const val OPEN = 0L
private const val START = 5000L
private const val DEADLINE = 25000L

class FisherHookRoundTest {

    private val question = Question(Kind.CHOICE, "2 + 2?", listOf("4", "3", "5", "22"), 0, emptyList(), 20_000)

    private fun room(count: Int) = Room(testRules, List(count) { Player("p$it", it) })

    private fun open(room: Room, q: Question = question, at: Long = OPEN, random: Random = inOrder()) =
        openHook(room, 1, q, at, random)

    private fun hook(i: Int) = Target.Hook(i)
    private fun spot(x: Double, y: Double) = Target.Spot(Point(x, y))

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
        fun tap(player: String, target: Target, at: Long) = apply(tap(room, player, target, at))
        fun drop(player: String, at: Long) = apply(setConnected(room, player, false, at))
        fun back(player: String, at: Long) = apply(setConnected(room, player, true, at))
        fun wake(at: Long) = apply(wake(room, at))
        val reveal: Reveal? get() = room.round?.reveal
        fun result(player: String) = reveal!!.players.first { it.id == player }
        fun swims(player: String) = out.filterIsInstance<Out.Swam>().filter { it.player == player }
        fun player(id: String) = room.players.first { it.id == id }
    }

    private fun run(room: Room, q: Question = question, random: Random = inOrder()): Run {
        val r = Run(room)
        r.apply(open(room, q, random = random))
        r.out.clear()
        return r
    }

    /** When a fish now resting at its slot, tapping [hook] at [at], reaches it. */
    private fun arrival(slot: Int, hook: Int, at: Long) =
        arrivesAt(Swim(testRules.slots[slot], testRules.hooks[hook], at), testRules.speed)

    private fun assertNear(expected: Point, actual: Point, message: String = "") {
        assertTrue(abs(expected.x - actual.x) <= TOLERANCE && abs(expected.y - actual.y) <= TOLERANCE) {
            "$message: expected $expected, got $actual"
        }
    }

    // ---- The shared cases file ----

    private val cases: JsonNode = ObjectMapper().readTree(javaClass.getResourceAsStream("/fisher/cases.json"))

    private fun JsonNode.point() = Point(get("x").asDouble(), get("y").asDouble())

    @TestFactory
    fun `every swim case of the shared file`(): List<DynamicTest> = cases.get("swim").map { c ->
        DynamicTest.dynamicTest(c.get("name").asText()) {
            val swim = Swim(c.get("from").point(), c.get("to").point(), 0)
            val speed = c.get("speed").asDouble()
            assertEquals(c.get("arrivesMs").asLong(), arrivesAt(swim, speed))
            assertNear(c.get("expect").point(), positionAt(swim, c.get("atMs").asLong(), speed), c.get("name").asText())
        }
    }

    @TestFactory
    fun `every points case of the shared file`(): List<DynamicTest> = cases.get("points").map { c ->
        DynamicTest.dynamicTest(c.get("name").asText()) {
            assertEquals(c.get("expect").asInt(), points(c.get("elapsedMs").asLong(), c.get("clockMs").asLong()))
        }
    }

    @Test
    fun `the shared file holds every kind of case where two implementations could differ`() {
        val swims = cases.get("swim").toList()
        fun duration(c: JsonNode) = durationMs(c.get("from").point(), c.get("to").point(), c.get("speed").asDouble())
        assertTrue(swims.any { it.get("from") == it.get("to") }) { "a zero-length swim" }
        assertTrue(swims.any { it.get("atMs").asLong() < 0 }) { "a time before the start" }
        assertTrue(swims.any { it.get("atMs").asLong() > it.get("arrivesMs").asLong() }) { "a time after the arrival" }
        assertTrue(swims.any { duration(it) % 1.0 != 0.0 }) { "a length in time that is not a whole millisecond" }
        assertTrue(swims.any { duration(it) % 1.0 == 0.0 && duration(it) > 0 && it.get("from").get("x") != it.get("to").get("x") && it.get("from").get("y") != it.get("to").get("y") }) {
            "a diagonal swim of a whole number of milliseconds, where hypot can round up one millisecond late"
        }
        val points = cases.get("points").toList()
        fun floating(c: JsonNode): Int {
            val e = c.get("elapsedMs").asDouble()
            val clock = c.get("clockMs").asDouble()
            return 500 + Math.round(500 * maxOf(0.0, 1 - e / clock)).toInt()
        }
        assertTrue(points.any { it.get("elapsedMs").asLong() == 0L }) { "points at 0" }
        assertTrue(points.any { it.get("elapsedMs") == it.get("clockMs") }) { "points at the clock" }
        assertTrue(points.any { it.get("elapsedMs").asLong() > it.get("clockMs").asLong() }) { "points past the clock" }
        assertTrue(points.any { floating(it) != it.get("expect").asInt() }) { "a half that floating point rounds down" }
    }

    // ---- Sea and Taps taken (Fixed numbers) ----

    @Test
    fun `Sea - a spot outside the swim bounds is clamped`() {
        val r = run(room(2))
        r.tap("p0", spot(-50.0, 0.0), START)
        r.tap("p1", spot(5000.0, 5000.0), START)
        assertEquals(Point(20.0, 200.0), r.swims("p0").last().swim.to)
        assertEquals(Point(1580.0, 880.0), r.swims("p1").last().swim.to)
    }

    @Test
    fun `Taps taken - a spot or a hook in an open hook question, and a broken tap is dropped`() {
        val r = run(room(1))
        r.tap("p0", spot(Double.NaN, 300.0), START)
        r.tap("p0", spot(400.0, Double.POSITIVE_INFINITY), START)
        r.tap("p0", hook(4), START)
        r.tap("p0", hook(-1), START)
        assertTrue(r.out.isEmpty())
        r.tap("p0", spot(400.0, 300.0), START)
        r.tap("p0", hook(2), START + 100)
        assertEquals(listOf(null, 2), r.swims("p0").map { it.swim.hook })
    }

    // ---- Swim ----

    @Test
    fun `Swim - a fish's position is worked out from its last tap's start, target, receive time and speed`() {
        val r = run(room(1))
        r.tap("p0", spot(725.0, 560.0), START)
        val swim = r.swims("p0").single().swim
        assertEquals(Swim(Point(125.0, 560.0), Point(725.0, 560.0), START, null, 1), swim)
        assertEquals(START + 1000, arrivesAt(swim, testRules.speed))
        assertNear(Point(425.0, 560.0), positionAt(swim, START + 500, testRules.speed))
    }

    @Test
    fun `Swim - a new tap starts from where the fish is at that moment`() {
        val r = run(room(1))
        r.tap("p0", spot(725.0, 560.0), START)
        r.tap("p0", spot(575.0, 860.0), START + 250)
        val second = r.swims("p0").last().swim
        assertNear(Point(275.0, 560.0), second.from)
        assertEquals(START + 250, second.at)
        assertEquals(START + 250 + 708, arrivesAt(second, testRules.speed)) // 300 * sqrt(2) units at 600 a second
    }

    @Test
    fun `Swim - a fifth tap in one second is dropped and nothing else happens`() {
        val r = run(room(1))
        for (i in 0 until 4) r.tap("p0", spot(200.0 + 100 * i, 500.0), START + 100L * i)
        val before = r.room
        val step = tap(before, "p0", spot(900.0, 500.0), START + 999)
        assertTrue(step.out.isEmpty())
        assertEquals(before.copy(lastAt = START + 999), step.room)
        r.apply(step)
        r.tap("p0", spot(900.0, 500.0), START + 1000)
        assertEquals(5, r.swims("p0").size)
        assertEquals(Point(900.0, 500.0), r.swims("p0").last().swim.to)
    }

    // ---- Lead-in ----

    @Test
    fun `Lead-in - the question shows with its options and no key, and the clock starts after it`() {
        val step = open(room(2))
        val opened = step.out.filterIsInstance<Out.Opened>().single()
        assertEquals(listOf("4", "3", "5", "22"), opened.options)
        assertEquals(START, opened.opensAt)
        assertEquals(DEADLINE, opened.deadline)
        assertEquals(START, step.room.hook.clockStart)
        assertEquals(DEADLINE, step.wakeAt)
    }

    @Test
    fun `Lead-in - the round's tap takes nothing in the lead-in, so no hook is taken there`() {
        val r = run(room(1))
        r.tap("p0", hook(0), OPEN)
        r.tap("p0", spot(500.0, 500.0), START - 1)
        assertTrue(r.out.isEmpty())
        assertTrue(r.room.taps.isEmpty())
        r.tap("p0", hook(0), START)
        assertEquals(1, r.swims("p0").size)
    }

    @Test
    fun `Lead-in - no fish moves at the open, each swim is sent again as it stands, a fish with no swim on its slot`() {
        val r = run(room(3))
        assertEquals((0..2).map { Swim.still(testRules.slots[it], OPEN) }, (0..2).map { r.room.swims.getValue("p$it") })
        r.tap("p1", spot(1500.0, 300.0), START)
        r.tap("p0", hook(2), START)
        r.wake(DEADLINE)
        val next = openHook(r.room, 2, question, DEADLINE + 5000, inOrder())
        val swims = next.out.filterIsInstance<Out.Swam>()
        assertEquals(listOf("p0", "p1", "p2"), swims.map { it.player })
        val hook2 = testRules.hooks[2]
        assertEquals(
            listOf(
                Swim(hook2, Point(hook2.x, hook2.y + 70), DEADLINE, null, 2),   // on its place under the hook it bit
                Swim(testRules.slots[1], Point(1500.0, 300.0), START, null, 1),
                Swim.still(testRules.slots[2], OPEN)
            ),
            swims.map { it.swim }
        )
        assertEquals(swims.associate { it.player to it.swim }, next.room.swims)

        val fresh = openHook(next.room.copy(round = null, swims = next.room.swims - "p2"), 3, question, DEADLINE + 6000, inOrder())
        assertEquals(Swim.still(testRules.slots[2], DEADLINE + 6000), fresh.room.swims.getValue("p2"))
    }

    @Test
    fun `Lead-in - a swim in flight at the open keeps its start and arrives, and a swim aimed at a hook before the open never bites`() {
        val far = Swim(testRules.slots[0], Point(1500.0, 800.0), OPEN - 100, null, 1)
        val aimed = Swim(testRules.slots[1], testRules.hooks[1], OPEN - 100, 1, 2)
        val r = Run(room(2).copy(swims = mapOf("p0" to far, "p1" to aimed), tapSeq = 2))
        r.apply(open(r.room))
        assertEquals(listOf(Out.Swam("p0", far), Out.Swam("p1", aimed.copy(hook = null))), r.out.filterIsInstance<Out.Swam>())
        assertEquals(DEADLINE, r.wakeAt)
        assertEquals(Point(1500.0, 800.0), positionAt(r.room.swims.getValue("p0"), arrivesAt(far, testRules.speed), testRules.speed))
        r.tap("p0", hook(3), START)
        assertEquals(Point(1500.0, 800.0), r.swims("p0").last().swim.from)
        r.wake(DEADLINE)
        assertEquals(setOf("p0"), r.room.hook.answers.keys)
        assertEquals(Outcome.NONE, r.result("p1").outcome)
    }

    @Test
    fun `Lead-in - the round holds every swim as held at its open, and no tap of the lead-in or the clock changes it`() {
        val far = Swim(testRules.slots[0], Point(1500.0, 800.0), OPEN - 100, null, 1)
        val aimed = Swim(testRules.slots[1], testRules.hooks[1], OPEN - 100, 1, 2)
        val r = Run(room(3).copy(swims = mapOf("p0" to far, "p1" to aimed), tapSeq = 2))
        r.apply(open(r.room))
        val held = mapOf("p0" to far, "p1" to aimed.copy(hook = null), "p2" to Swim.still(testRules.slots[2], OPEN))
        assertEquals(held, r.room.hook.held)
        assertEquals(r.out.filterIsInstance<Out.Swam>().associate { it.player to it.swim }, r.room.hook.held)
        r.tap("p0", hook(0), START)
        r.tap("p2", spot(900.0, 600.0), START + 10)
        r.wake(arrivesAt(r.swims("p0").last().swim, testRules.speed))
        assertEquals(setOf("p0"), r.room.hook.answers.keys)
        assertEquals(held, r.room.hook.held)
        r.wake(DEADLINE)
        assertEquals(held, r.room.hook.held)
    }

    // ---- Places under a hook ----

    /** [n] fish whose streaks repeat 0 to 4, so the order by streak and then by id is not the order given. */
    private fun fish(n: Int) = List(n) { Player("f${(it * 7) % n}".padEnd(4, 'x') + it, it, streak = (it * 3) % 5) }

    @Test
    fun `Places under a hook - 1, 3, 4, 9, 24, 25 and 30 fish, in rows of 3 or more, at most 8 rows, ordered by streak then id`() {
        val hook = testRules.hooks[1]
        for (n in listOf(1, 3, 4, 9, 24, 25, 30)) {
            val given = fish(n)
            val places = placesUnder(testRules, hook, given)
            val perRow = maxOf(3, (n + 7) / 8)
            assertEquals(given.sortedWith(compareByDescending<Player> { it.streak }.thenBy { it.id }).map { it.id }, places.map { it.first }, "$n: the order")
            val points = places.map { it.second }
            assertEquals(n, points.toSet().size, "$n: no two on one point")
            assertTrue(points.all { testRules.clamp(it) == it }, "$n: inside the swim bounds")
            val rows = points.groupBy { it.y }.toSortedMap()
            assertTrue(rows.size <= 8, "$n: at most 8 rows")
            assertEquals(hook.y + 70, rows.firstKey(), "$n: the first row 70 under the hook")
            rows.keys.zipWithNext().forEach { (a, b) -> assertEquals(58.0, b - a, "$n: rows 58 apart") }
            rows.values.forEachIndexed { i, row ->
                assertEquals(if (i < rows.size - 1) perRow else n - perRow * (rows.size - 1), row.size, "$n: row $i is full but the last")
                assertEquals(hook.x, row.sumOf { it.x } / row.size, 1e-9, "$n: row $i centred on the hook")
                row.map { it.x }.sorted().zipWithNext().forEach { (a, b) -> assertEquals(76.0, b - a, 1e-9, "$n: 76 apart") }
            }
            // Filled row by row in that order, left to right.
            assertEquals(points, points.sortedWith(compareBy({ it.y }, { it.x })), "$n: rows filled in order")
        }
        assertEquals(listOf("a" to Point(hook.x, hook.y + 70)), placesUnder(testRules, hook, listOf(Player("a", 0))))
        assertEquals(
            listOf(Point(hook.x - 76, hook.y + 70), Point(hook.x, hook.y + 70), Point(hook.x + 76, hook.y + 70), Point(hook.x, hook.y + 128)),
            placesUnder(testRules, hook, List(4) { Player("p$it", it) }).map { it.second }
        )
        assertEquals(emptyList<Pair<String, Point>>(), placesUnder(testRules, hook, emptyList()))
    }

    @Test
    fun `Places under a hook - 30 fish on each hook share no point, and a place past the swim bounds is clamped`() {
        val all = testRules.hooks.flatMap { h -> placesUnder(testRules, h, fish(30)).map { it.second } }
        assertEquals(120, all.toSet().size)
        val corner = placesUnder(testRules, Point(30.0, 850.0), fish(9)).map { it.second }
        assertTrue(corner.all { testRules.clamp(it) == it })
        assertTrue(corner.any { it.x == 20.0 } && corner.any { it.y == 880.0 })
    }

    @Test
    fun `Places under a hook - each fish that bit swims from its hook's point to its place from the result, a fish that did not bite keeps its swim`() {
        // Streaks before this result: p1 2, p0 1, so p1 stands first; both bite hook 1, wrong, so both are 0 after it
        // and an order by the streak after would put p0 first.
        val start = room(5).let { it.copy(players = it.players.map { p -> p.copy(streak = mapOf("p0" to 1, "p1" to 2)[p.id] ?: 0) }) }
        val r = run(start)
        r.tap("p0", hook(1), START)
        r.tap("p1", hook(1), START + 10)
        r.tap("p2", hook(0), START + 20)
        r.tap("p3", spot(900.0, 700.0), START + 30)
        r.tap("p4", hook(3), DEADLINE - 10) // still swimming at the deadline: it bites at the end
        val p3Swim = r.swims("p3").last().swim
        val p4Tap = r.swims("p4").last().swim
        val seqs = (0..4).associate { "p$it" to r.swims("p$it").last().swim.seq }
        r.wake(DEADLINE)
        assertEquals(setOf("p0", "p1", "p2", "p4"), r.room.hook.answers.keys)
        val h1 = testRules.hooks[1]
        val h0 = testRules.hooks[0]
        val h3 = testRules.hooks[3]
        assertEquals(Swim(h1, Point(h1.x - 38, h1.y + 70), DEADLINE, null, seqs.getValue("p1")), r.room.swims.getValue("p1"))
        assertEquals(Swim(h1, Point(h1.x + 38, h1.y + 70), DEADLINE, null, seqs.getValue("p0")), r.room.swims.getValue("p0"))
        assertEquals(Swim(h0, Point(h0.x, h0.y + 70), DEADLINE, null, seqs.getValue("p2")), r.room.swims.getValue("p2"))
        // p4 was still on its way at the deadline: its place swim starts where it was then, not at the hook's point.
        val p4At = positionAt(p4Tap, DEADLINE, testRules.speed)
        assertTrue(p4At != h3)
        assertEquals(Swim(p4At, Point(h3.x, h3.y + 70), DEADLINE, null, seqs.getValue("p4")), r.room.swims.getValue("p4"))
        assertEquals(p3Swim, r.room.swims.getValue("p3"))
        assertEquals(5L, r.room.tapSeq)
        assertEquals(listOf(0, 0), listOf(r.player("p0").streak, r.player("p1").streak))

        // The next question: a fish answers from its place, its arrival worked out from there.
        val next = Run(r.room).apply(openHook(r.room, 2, question, DEADLINE + 15_000, inOrder()))
        val cs = next.room.hook.clockStart
        assertEquals(Point(h1.x + 38, h1.y + 70), positionAt(next.room.swims.getValue("p0"), cs, testRules.speed))
        assertNull(next.room.swims.getValue("p0").hook)
        next.tap("p0", hook(0), cs)
        val tapSwim = next.swims("p0").last().swim
        assertEquals(Swim(Point(h1.x + 38, h1.y + 70), h0, cs, 0, 6), tapSwim)
        next.wake(arrivesAt(tapSwim, testRules.speed))
        assertEquals(arrivesAt(tapSwim, testRules.speed), next.room.hook.answers.getValue("p0").at)
        next.wake(next.room.hook.deadline)
        // Standing on a place, a fish that does not tap gives no answer.
        assertEquals(setOf("p0"), next.room.hook.answers.keys)
    }

    @Test
    fun `a question does not open while another is open or no player is connected`() {
        val opened = open(room(1)).room
        assertThrows(IllegalArgumentException::class.java) { open(opened) }
        val away = room(2).let { it.copy(players = it.players.map { p -> p.copy(connected = false) }) }
        assertThrows(IllegalArgumentException::class.java) { open(away) }
    }

    // ---- Clock ----

    @Test
    fun `Clock - elapsedMs is the server's receive time less the clock start`() {
        val r = run(room(1))
        r.tap("p0", hook(0), 8000)
        r.wake(DEADLINE)
        assertEquals(3000, r.room.hook.answers.getValue("p0").elapsedMs)
        assertEquals(3000, r.player("p0").rightMs)
    }

    @Test
    fun `Clock - the clock is the question's own time`() {
        val r = run(room(1), question.copy(clockMs = 7000))
        assertEquals(12_000, r.room.hook.deadline)
        assertEquals(12_000, r.wakeAt)
        r.wake(11_999)
        assertNull(r.reveal)
        r.wake(12_000)
        assertEquals(12_000, r.reveal!!.endedAt)
    }

    @Test
    fun `Clock - a tap after the deadline is dropped`() {
        val r = run(room(1))
        r.tap("p0", hook(0), DEADLINE)
        assertTrue(r.swims("p0").isEmpty())
        r.tap("p0", hook(0), DEADLINE + 3000)
        assertTrue(r.swims("p0").isEmpty())
        assertEquals(Outcome.NONE, r.result("p0").outcome)
        assertEquals(DEADLINE, r.reveal!!.endedAt)
    }

    // ---- Hook order ----

    @Test
    fun `Hook order - one order per question from the passed random source, the same for everyone`() {
        // Fisher-Yates over [0, 1, 2, 3]: swap 3 with 0, 2 with 0, 1 with 0, giving [1, 2, 3, 0].
        val step = open(room(2), random = Rolls(0, 0, 0))
        val round = step.room.hook
        assertEquals(listOf(1, 2, 3, 0), round.order)
        assertEquals(listOf("3", "5", "22", "4"), step.out.filterIsInstance<Out.Opened>().single().options)
        assertEquals(3, round.rightHook)
        val r = Run(step.room).tap("p0", hook(3), START).tap("p1", hook(0), START).wake(DEADLINE)
        assertEquals(Outcome.RIGHT, r.result("p0").outcome)
        assertEquals(Outcome.WRONG, r.result("p1").outcome)
        assertEquals(3, r.reveal!!.rightHook)
    }

    @Test
    fun `Hook order - each question draws its own`() {
        val first = open(room(1), random = Rolls(0, 0, 0))
        val ended = wake(first.room, DEADLINE).room
        val second = openHook(ended, 2, question, DEADLINE + 5000, Rolls(3, 0, 1))
        assertEquals(listOf(1, 2, 3, 0), first.room.hook.order)
        assertEquals(listOf(2, 1, 0, 3), second.room.hook.order)
    }

    // ---- Two to four options ----

    private val two = Question(Kind.CHOICE, "True?", listOf("yes", "no"), 1, emptyList(), 20_000)
    private val three = Question(Kind.CHOICE, "A, B or C?", listOf("a", "b", "c"), 2, emptyList(), 20_000)

    @Test
    fun `Used hooks - all four for four options, the first three for three, the middle two for two, none otherwise`() {
        assertEquals(listOf(0, 1, 2, 3), testRules.usedHooks(4))
        assertEquals(listOf(0, 1, 2), testRules.usedHooks(3))
        assertEquals(listOf(1, 2), testRules.usedHooks(2))
        for (n in listOf(0, 1, 5, 6)) assertEquals(emptyList<Int>(), testRules.usedHooks(n))
    }

    @Test
    fun `Hook order - reads the random source once per option but the last, and deals the options over the used spots`() {
        // Four: three reads, nextInt(4), nextInt(3), nextInt(2), the same shuffle of the four spots as ever.
        val four = Rolls(0, 0, 0)
        assertEquals(listOf(1, 2, 3, 0), hookOrder(testRules, 4, four))
        assertTrue(four.used)
        val four2 = Rolls(3, 0, 1)
        assertEquals(listOf(2, 1, 0, 3), hookOrder(testRules, 4, four2))
        assertTrue(four2.used)
        // Three: nextInt(3) then nextInt(2): [0, 1, 2] -> [2, 1, 0] -> [1, 2, 0] on spots 0, 1, 2; spot 3 unused.
        val threeRolls = Rolls(0, 0)
        assertEquals(listOf(1, 2, 0, null), hookOrder(testRules, 3, threeRolls))
        assertTrue(threeRolls.used)
        assertEquals(listOf(0, 1, 2, null), hookOrder(testRules, 3, Rolls(2, 1)))
        // Two: one read, nextInt(2), on the middle spots.
        val twoRolls = Rolls(0)
        assertEquals(listOf(null, 1, 0, null), hookOrder(testRules, 2, twoRolls))
        assertTrue(twoRolls.used)
        assertEquals(listOf(null, 0, 1, null), hookOrder(testRules, 2, Rolls(1)))
        // No other number, and nothing read for it.
        for (n in listOf(1, 5)) {
            assertThrows(IllegalArgumentException::class.java) { hookOrder(testRules, n, Rolls()) }
        }
    }

    @Test
    fun `Two to four options - the question shows four places, nothing at an unused spot, and the right spot carries the key`() {
        val q2 = open(room(1), two, random = Rolls(0))
        assertEquals(listOf(null, "no", "yes", null), q2.out.filterIsInstance<Out.Opened>().single().options)
        assertEquals(1, q2.room.hook.rightHook)
        val q3 = open(room(1), three, random = Rolls(0, 0))
        assertEquals(listOf("b", "c", "a", null), q3.out.filterIsInstance<Out.Opened>().single().options)
        assertEquals(1, q3.room.hook.rightHook)
        val q4 = open(room(1), random = Rolls(0, 0, 0))
        assertEquals(listOf("3", "5", "22", "4"), q4.out.filterIsInstance<Out.Opened>().single().options)
        assertEquals(3, q4.room.hook.rightHook)
    }

    @Test
    fun `Two to four options - a question of one option or of five, or an order off the used spots, does not open`() {
        for (options in listOf(listOf("a"), listOf("a", "b", "c", "d", "e"))) {
            val q = Question(Kind.CHOICE, "?", options, 0, emptyList(), 20_000)
            assertThrows(IllegalArgumentException::class.java) { open(room(1), q, random = Rolls()) }
        }
        for (order in listOf(listOf(0, 1, null, null), listOf(null, 0, 0, null), listOf(null, 1, 0), listOf(null, 1, 0, null, null))) {
            assertThrows(IllegalArgumentException::class.java) { openHookOrdered(room(1), 1, two, OPEN) { order } }
        }
        assertEquals(listOf(null, 1, 0, null), openHookOrdered(room(1), 1, two, OPEN) { listOf(null, 1, 0, null) }.room.hook.order)
    }

    @Test
    fun `Two to four options - a tap on an unused hook is dropped as broken, and the tap limit does not count it`() {
        val r = run(room(1), two, Rolls(0))
        r.tap("p0", hook(0), START)
        r.tap("p0", hook(3), START)
        assertTrue(r.out.isEmpty())
        assertTrue(r.room.taps.isEmpty())
        for (i in 1..3) r.tap("p0", spot(400.0 + i, 500.0), START + i)
        r.tap("p0", hook(3), START + 4)
        r.tap("p0", hook(2), START + 5) // the fourth taken in this second
        r.tap("p0", spot(500.0, 500.0), START + 6) // the fifth: over the limit
        assertEquals(listOf(null, null, null, 2), r.swims("p0").map { it.swim.hook })
        val r3 = run(room(1), three, Rolls(0, 0))
        r3.tap("p0", hook(3), START)
        assertTrue(r3.out.isEmpty())
        r3.tap("p0", hook(0), START)
        assertEquals(listOf<Int?>(0), r3.swims("p0").map { it.swim.hook })
    }

    @Test
    fun `Two to four options - a fish bites a used spot, and the reveal's right hook is the spot that carries the key`() {
        // Two: "no" (the key) on spot 1, "yes" on spot 2.
        val r2 = run(room(2), two, Rolls(0))
        r2.tap("p0", hook(1), START).tap("p1", hook(2), START).wake(DEADLINE)
        assertEquals(listOf(Out.Locked("p0", 1), Out.Locked("p1", 2)), r2.out.filterIsInstance<Out.Locked>().sortedBy { it.player })
        assertEquals(1, r2.reveal!!.rightHook)
        assertEquals(listOf(Outcome.RIGHT, Outcome.WRONG), listOf(r2.result("p0").outcome, r2.result("p1").outcome))
        assertEquals(1000, r2.result("p0").gained)
        // Three: "b", "c", "a" on spots 0, 1, 2; the key "c" on spot 1.
        val r3 = run(room(2), three, Rolls(0, 0))
        r3.tap("p0", hook(1), START).tap("p1", hook(0), START).wake(DEADLINE)
        assertEquals(1, r3.reveal!!.rightHook)
        assertEquals(listOf(Outcome.RIGHT, Outcome.WRONG), listOf(r3.result("p0").outcome, r3.result("p1").outcome))
        // Four, as ever: spot 3 carries the key "4".
        val r4 = run(room(2), random = Rolls(0, 0, 0))
        r4.tap("p0", hook(3), START).tap("p1", hook(0), START).wake(DEADLINE)
        assertEquals(3, r4.reveal!!.rightHook)
        assertEquals(listOf(Outcome.RIGHT, Outcome.WRONG), listOf(r4.result("p0").outcome, r4.result("p1").outcome))
    }

    // ---- Hook answer ----

    @Test
    fun `Hook answer - a fish bites the tapped hook on arrival and not before`() {
        val r = run(room(2))
        r.tap("p0", hook(1), START)
        val arrives = arrival(0, 1, START)
        assertEquals(arrives, r.wakeAt)
        r.wake(arrives - 1)
        assertTrue(r.out.none { it is Out.Locked })
        r.wake(arrives)
        assertEquals(Out.Locked("p0", 1), r.out.filterIsInstance<Out.Locked>().single())
        assertEquals(Out.Count(1, 2), r.out.filterIsInstance<Out.Count>().single())
        assertEquals(HookAnswer(1, 0, 1, arrives), r.room.hook.answers.getValue("p0"))
    }

    @Test
    fun `Hook answer - a new tap before arrival changes course`() {
        val r = run(room(1))
        r.tap("p0", hook(3), START)
        r.tap("p0", hook(0), START + 300)
        val swim = r.swims("p0").last().swim
        r.wake(DEADLINE)
        val answer = r.room.hook.answers.getValue("p0")
        assertEquals(0, answer.hook)
        assertEquals(300, answer.elapsedMs)
        assertEquals(arrivesAt(swim, testRules.speed), answer.at)
        assertEquals(Outcome.RIGHT, r.result("p0").outcome)
    }

    @Test
    fun `Hook answer - swimming past a hook never bites`() {
        val r = run(room(1))
        r.tap("p0", spot(100.0, 330.0), START)
        r.tap("p0", spot(1500.0, 330.0), START + 2000) // straight through all four hooks
        r.wake(DEADLINE)
        assertTrue(r.out.none { it is Out.Locked })
        assertEquals(Outcome.NONE, r.result("p0").outcome)
    }

    @Test
    fun `Hook answer - locked on arrival, so a later tap is dropped`() {
        val r = run(room(2))
        r.tap("p0", hook(1), START)
        r.wake(arrival(0, 1, START))
        r.out.clear()
        r.tap("p0", hook(0), START + 2000)
        r.tap("p0", spot(500.0, 500.0), START + 3000)
        assertTrue(r.out.isEmpty())
        r.wake(DEADLINE)
        assertEquals(Outcome.WRONG, r.result("p0").outcome)
    }

    @Test
    fun `Hook answer - a tap on the hook the fish sits at bites at once`() {
        val r = run(room(2))
        r.tap("p0", spot(260.0, 330.0), START)
        r.wake(START + 2000)
        r.tap("p0", hook(0), START + 2000)
        assertEquals(START + 2000, r.room.hook.answers.getValue("p0").at)
    }

    @Test
    fun `Hook answer - a fish still swimming to a hook when the clock ends has bitten it`() {
        val r = run(room(1))
        r.tap("p0", hook(0), DEADLINE - 10)
        assertTrue(arrival(0, 0, DEADLINE - 10) > DEADLINE)
        assertEquals(DEADLINE, r.wakeAt)
        r.wake(DEADLINE)
        assertEquals(HookAnswer(0, 19_990, 1, DEADLINE), r.room.hook.answers.getValue("p0"))
        assertEquals(Outcome.RIGHT, r.result("p0").outcome)
        assertEquals(500, r.result("p0").gained)
    }

    @Test
    fun `Hook answer - a tap whose player drops before arrival stands`() {
        val r = run(room(2))
        r.tap("p0", hook(0), START)
        r.drop("p0", START + 100)
        assertNull(r.reveal)
        r.wake(arrival(0, 0, START))
        assertEquals(0, r.room.hook.answers.getValue("p0").hook)
        r.wake(DEADLINE)
        assertEquals(Outcome.RIGHT, r.result("p0").outcome)
        assertEquals(1000, r.result("p0").gained)
    }

    @Test
    fun `Hook answer - a dropped player's fish still swimming when the others end the question has bitten`() {
        val r = run(room(2))
        r.tap("p0", hook(3), START) // far: slot 0 to hook 3
        r.drop("p0", START + 50)
        r.tap("p1", hook(0), START + 100) // near
        val p1Arrives = arrival(1, 0, START + 100)
        assertTrue(p1Arrives < arrival(0, 3, START))
        r.wake(DEADLINE)
        assertEquals(p1Arrives, r.reveal!!.endedAt)
        assertEquals(Outcome.WRONG, r.result("p0").outcome)
        assertEquals(p1Arrives, r.room.hook.answers.getValue("p0").at)
    }

    // ---- Points ----

    @Test
    fun `Points - a right answer scores 500 plus up to 500 for speed, at the tap that led to the bite`() {
        val r = run(room(2))
        r.tap("p0", hook(0), START)
        r.tap("p1", hook(0), START + 10_000)
        r.wake(DEADLINE)
        assertEquals(1000, r.result("p0").gained)
        assertEquals(750, r.result("p1").gained)
        assertEquals(points(10_000, 20_000), r.result("p1").gained)
    }

    @Test
    fun `Points - speed counts from the tap, so a fish that starts far away loses nothing`() {
        val r = run(room(10))
        r.tap("p0", hook(0), START + 1000)
        r.tap("p9", hook(0), START + 1000)
        assertTrue(arrival(9, 0, START + 1000) > arrival(0, 0, START + 1000) + 1000)
        r.wake(DEADLINE)
        assertEquals(r.result("p0").gained, r.result("p9").gained)
        assertEquals(points(1000, 20_000), r.result("p9").gained)
    }

    // ---- Members and Every player has answered ----

    @Test
    fun `Members - a player away when the question opened cannot answer and counts as no answer`() {
        val base = room(2).let { it.copy(players = it.players.map { p -> if (p.id == "p1") p.copy(connected = false) else p }) }
        val r = run(base)
        assertEquals(setOf("p0"), r.room.hook.members)
        r.back("p1", START)
        r.tap("p1", hook(0), START + 100)
        assertTrue(r.swims("p1").isEmpty())
        r.wake(DEADLINE)
        assertEquals(Outcome.NONE, r.result("p1").outcome)
        assertTrue(r.player("p1").slimed)
    }

    @Test
    fun `Members - a member who drops and returns before the end may still answer`() {
        val r = run(room(2))
        r.drop("p1", START + 100)
        r.back("p1", START + 2000)
        r.tap("p1", hook(0), START + 2500)
        r.wake(DEADLINE)
        assertEquals(Outcome.RIGHT, r.result("p1").outcome)
    }

    @Test
    fun `Every player has answered - the question ends at the last member's bite`() {
        val r = run(room(2))
        r.tap("p0", hook(0), START)
        r.tap("p1", hook(2), START + 100)
        val last = arrival(1, 2, START + 100)
        assertEquals(arrival(0, 0, START), r.wakeAt)
        r.wake(arrival(0, 0, START))
        assertNull(r.reveal)
        assertEquals(last, r.wakeAt)
        r.wake(last)
        assertEquals(last, r.reveal!!.endedAt)
        assertNull(r.wakeAt)
        assertEquals(Out.Count(2, 2), r.out.filterIsInstance<Out.Count>().last())
    }

    @Test
    fun `Every player has answered - checked again when a member drops`() {
        val r = run(room(2))
        r.tap("p0", hook(0), START)
        r.wake(START + 1000)
        assertNull(r.reveal)
        r.drop("p1", START + 4000)
        assertEquals(START + 4000, r.reveal!!.endedAt)
        assertEquals(Outcome.NONE, r.result("p1").outcome)
    }

    @Test
    fun `Every player has answered - with no member connected the clock runs to its end`() {
        val r = run(room(2))
        r.tap("p0", hook(0), START)
        r.drop("p0", START + 10)
        r.drop("p1", START + 20)
        r.wake(START + 5000)
        assertNull(r.reveal)
        assertEquals(DEADLINE, r.wakeAt)
        r.back("p0", START + 6000) // answered and alone connected: everyone connected has answered
        assertEquals(START + 6000, r.reveal!!.endedAt)
    }

    @Test
    fun `nothing right or wrong leaves before the end`() {
        val r = run(room(2))
        r.tap("p0", hook(1), START)
        r.wake(START + 2000)
        assertTrue(r.out.none { it is Out.Revealed })
        assertTrue(r.out.all { it is Out.Swam || it is Out.Locked || it is Out.Count })
    }

    // ---- The hook outcome table ----

    @Test
    fun `Right - points, the streak grows and the fish stays free`() {
        var room = room(1)
        for (n in 1..2) {
            val at = (n - 1) * 30_000L
            room = openHook(room, n, question, at, inOrder()).room
            room = tap(room, "p0", hook(0), at + START + 1000).room
            room = wake(room, at + DEADLINE).room
        }
        val p0 = room.players.single()
        assertEquals(2 * points(1000, 20_000), p0.points)
        assertEquals(2, p0.streak)
        assertFalse(p0.slimed)
        assertEquals(Outcome.RIGHT, room.hook.reveal!!.players.single().outcome)
    }

    @Test
    fun `Wrong - no points, the streak back to 0`() {
        val start = room(1).let { it.copy(players = listOf(it.players.single().copy(points = 900, streak = 4))) }
        val r = run(start)
        r.tap("p0", hook(2), START)
        r.wake(DEADLINE)
        assertEquals(PlayerResult("p0", Outcome.WRONG, 0, 900, 0, 1), r.result("p0"))
        assertFalse(r.player("p0").slimed)
    }

    @Test
    fun `No answer - no points, streak 0, slimed through the next question`() {
        val start = room(2).let { it.copy(players = it.players.map { p -> p.copy(streak = 3) }) }
        val r = run(start)
        r.tap("p0", hook(0), START)
        r.wake(DEADLINE)
        assertEquals(PlayerResult("p1", Outcome.NONE, 0, 0, 0, 2), r.result("p1"))
        assertTrue(r.player("p1").slimed)
        val next = openHook(r.room, 2, question, DEADLINE + 5000, inOrder())
        assertEquals(listOf("p1"), next.out.filterIsInstance<Out.Opened>().single().slimed)
        val after = Run(next.room).tap("p1", hook(1), DEADLINE + 10_000).wake(DEADLINE + 30_000)
        assertFalse(after.player("p1").slimed)
    }

    @Test
    fun `Fastest right answer - the rainbow through the next question`() {
        val r = run(room(3))
        r.tap("p2", hook(1), START) // faster, but wrong
        r.tap("p1", hook(0), START + 500)
        r.tap("p0", hook(0), START + 900)
        r.wake(DEADLINE)
        assertEquals("p1", r.reveal!!.fastest)
        assertEquals("p1", r.room.rainbow)
        val next = openHook(r.room, 2, question, DEADLINE + 5000, inOrder())
        assertEquals("p1", next.out.filterIsInstance<Out.Opened>().single().rainbow)
        val after = Run(next.room).tap("p0", hook(0), DEADLINE + 10_000).wake(DEADLINE + 30_000)
        assertEquals("p0", after.room.rainbow)
        val none = Run(after.room).apply(openHook(after.room, 3, question, DEADLINE + 40_000, inOrder()))
            .wake(DEADLINE + 70_000)
        assertNull(none.room.rainbow)
    }

    @Test
    fun `Fastest right answer - a tie goes to the tap the server took first`() {
        val r = run(room(10))
        r.tap("p9", hook(0), START + 700) // taken first, from far away
        r.tap("p0", hook(0), START + 700)
        r.wake(DEADLINE)
        assertEquals("p9", r.reveal!!.fastest)
    }

    // ---- Fatness and the reveal ----

    @Test
    fun `Fatness - the engine keeps the streak only, past 10`() {
        var room = room(1)
        for (n in 1..11) {
            val at = (n - 1) * 30_000L
            room = openHook(room, n, question, at, inOrder()).room
            room = wake(tap(room, "p0", hook(0), at + START).room, at + DEADLINE).room
        }
        assertEquals(11, room.players.single().streak)
    }

    @Test
    fun `Reveal - the right hook, and places by points then time over right answers then join order`() {
        val r = run(room(4))
        r.tap("p3", hook(0), START)
        r.tap("p1", hook(0), START + 1000)
        r.tap("p2", hook(0), START + 1000)
        r.wake(DEADLINE)
        val reveal = r.reveal!!
        assertEquals(1, reveal.n)
        assertEquals(0, reveal.rightHook)
        assertEquals(listOf("p3" to 1, "p1" to 2, "p2" to 3, "p0" to 4), reveal.players.sortedBy { it.place }.map { it.id to it.place })
    }

    @Test
    fun `Reveal - equal points rank the lower time over right answers first, before join order`() {
        val start = room(2).let { it.copy(players = listOf(Player("p0", 0, points = 900, rightMs = 5000), Player("p1", 1, points = 900, rightMs = 3000))) }
        val r = run(start)
        r.wake(DEADLINE)
        assertEquals(listOf("p1" to 1, "p0" to 2), r.reveal!!.players.sortedBy { it.place }.map { it.id to it.place })
    }

    @Test
    fun `a member who dropped cannot tap until they return`() {
        val r = run(room(2))
        r.drop("p0", START)
        r.tap("p0", hook(0), START + 100)
        r.tap("p0", spot(500.0, 500.0), START + 200)
        assertTrue(r.swims("p0").isEmpty())
        r.back("p0", START + 300)
        r.tap("p0", hook(0), START + 400)
        assertEquals(1, r.swims("p0").size)
    }

    @Test
    fun `opening a question settles the one before it first`() {
        val first = open(room(1)).room
        val second = openHook(first, 2, question, 40_000, inOrder())
        assertEquals(DEADLINE, second.out.filterIsInstance<Out.Revealed>().single().reveal.endedAt)
        assertEquals(2, second.room.hook.n)
    }

    // ---- Timing ----

    @Test
    fun `a late wake changes no result`() {
        val onTime = run(room(2))
        onTime.tap("p0", hook(0), START)
        onTime.tap("p1", hook(1), START + 200)
        onTime.wake(onTime.wakeAt!!)
        onTime.wake(onTime.wakeAt!!)

        val late = run(room(2))
        late.tap("p0", hook(0), START)
        late.tap("p1", hook(1), START + 200)
        late.wake(DEADLINE + 4000)

        assertEquals(onTime.reveal, late.reveal)
        assertEquals(onTime.room.hook.answers, late.room.hook.answers)
        assertEquals(arrival(1, 1, START + 200), late.reveal!!.endedAt)
    }

    @Test
    fun `a tap received after a bite was due finds the fish already locked`() {
        val r = run(room(2))
        r.tap("p0", hook(1), START)
        val arrives = arrival(0, 1, START)
        r.tap("p0", hook(0), arrives + 5) // no wake came in between
        assertEquals(1, r.room.hook.answers.getValue("p0").hook)
        assertEquals(1, r.swims("p0").size)
    }

    @Test
    fun `an event time earlier than the last one is read as the last one`() {
        val r = run(room(1))
        r.wake(START + 1000)
        r.tap("p0", hook(0), START + 10)
        assertEquals(START + 1000, r.swims("p0").single().swim.at)
    }
}
