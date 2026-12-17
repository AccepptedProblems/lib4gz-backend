package com.example.lib4gz.fisher.live

import com.example.lib4gz.fisher.engine.Game
import com.example.lib4gz.fisher.engine.GameState
import com.example.lib4gz.fisher.engine.GameStep
import com.example.lib4gz.fisher.engine.HookRound
import com.example.lib4gz.fisher.engine.Kind
import com.example.lib4gz.fisher.engine.Out
import com.example.lib4gz.fisher.engine.Point
import com.example.lib4gz.fisher.engine.Question
import com.example.lib4gz.fisher.engine.SaveKind
import com.example.lib4gz.fisher.engine.SaveResult
import com.example.lib4gz.fisher.engine.Saved
import com.example.lib4gz.fisher.engine.SavedPlayer
import com.example.lib4gz.fisher.engine.Swim
import com.example.lib4gz.fisher.engine.Target
import com.example.lib4gz.fisher.engine.arrivesAt
import com.example.lib4gz.fisher.engine.askStart
import com.example.lib4gz.fisher.engine.rebuild
import com.example.lib4gz.fisher.engine.end
import com.example.lib4gz.fisher.engine.gameTap
import com.example.lib4gz.fisher.engine.join
import com.example.lib4gz.fisher.engine.openGame
import com.example.lib4gz.fisher.engine.saveDone
import com.example.lib4gz.fisher.engine.setMode
import com.example.lib4gz.fisher.engine.snapshot
import com.example.lib4gz.fisher.engine.testRules
import com.example.lib4gz.fisher.engine.wakeGame
import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.databind.node.ObjectNode
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import java.util.Random

/** The Hidden phase row's one home, [HiddenPhase], tested on engine games directly; and the shapes of incoming messages. */
class FisherHiddenPhaseTest {

    private val hook = Question(Kind.CHOICE, "Two and two?", listOf("3", "4", "5", "6"), 1, emptyList(), 10_000)
    private val net = Question(Kind.FILL, "The sky is ___", emptyList(), null, listOf("blue"), 10_000)

    private class Played(var game: Game) {
        fun take(step: GameStep): GameStep {
            game = step.game
            step.out.filterIsInstance<Out.Save>().forEach { save ->
                if (save.kind == SaveKind.START) take(saveDone(game, save.id, SaveResult.OK, game.room.lastAt))
            }
            return step
        }
    }

    /** A game of [questions] whose host plays or watches, with players A and B, started at 1000: in its start countdown. */
    private fun counting(questions: List<Question>, hostPlays: Boolean): Played {
        val p = Played(openGame(testRules, HOST, 0))
        p.take(join(p.game, HOST, "koi", 10))
        p.take(join(p.game, A, "koi", 20))
        p.take(join(p.game, B, "koi", 30))
        if (hostPlays) p.take(setMode(p.game, HOST, true, 40))
        p.take(askStart(p.game, HOST, questions, 1_000, Random(1)))
        return p
    }

    /** [counting], its countdown run to its end: question 1 opened at [OPEN]. */
    private fun started(questions: List<Question>, hostPlays: Boolean): Played =
        counting(questions, hostPlays).also { it.take(wakeGame(it.game, OPEN)) }

    @Test
    fun `in the start countdown everyone sees every fish`() {
        val p = counting(listOf(hook), hostPlays = false)
        p.take(gameTap(p.game, A, Target.Spot(Point(500.0, 500.0)), 1_500))
        assertThat(p.game.rest!!.first).isTrue()
        assertThat(HiddenPhase.maySee(p.game, B, A)).isTrue()
        assertThat(HiddenPhase.filter(p.game, B, snapshot(p.game, B, 1_500)).swims.map { it.player }).containsExactly(A, B)
    }

    @Test
    fun `in the lobby everyone sees every fish`() {
        val p = Played(openGame(testRules, HOST, 0))
        p.take(join(p.game, A, "koi", 10))
        p.take(join(p.game, B, "koi", 20))
        p.take(gameTap(p.game, A, Target.Spot(Point(500.0, 500.0)), 30))
        assertThat(HiddenPhase.maySee(p.game, B, A)).isTrue()
        assertThat(HiddenPhase.filter(p.game, B, snapshot(p.game, B, 30)).swims.map { it.player }).containsExactly(A)
    }

    /** The swims of [viewer]'s snapshot at [at], filtered by the hidden phase, by fish. */
    private fun seen(p: Played, viewer: String, at: Long): Map<String, Swim> =
        HiddenPhase.filter(p.game, viewer, snapshot(p.game, viewer, at)).swims.associate { it.player to it.swim }

    private fun held(p: Played) = (p.game.room.round as HookRound).held

    @Test
    fun `while a hook question is open, lead-in included, a player sees only their own fish live, and the others as held at its open in a snapshot`() {
        val p = started(listOf(hook), hostPlays = false)
        // The lead-in: every fish kept its swim; live only one's own is seen, a snapshot shows the others as held.
        assertThat(HiddenPhase.maySee(p.game, A, B)).isFalse()
        assertThat(seen(p, A, OPEN + 100)).isEqualTo(held(p))

        val clock = OPEN + testRules.leadInMs
        p.take(gameTap(p.game, A, Target.Hook(0), clock + 10))
        p.take(gameTap(p.game, B, Target.Hook(1), clock + 20))
        assertThat(HiddenPhase.maySee(p.game, A, A)).isTrue()
        assertThat(HiddenPhase.maySee(p.game, A, B)).isFalse()
        assertThat(HiddenPhase.maySee(p.game, B, A)).isFalse()
        val swims = p.game.room.swims
        assertThat(seen(p, B, clock + 30)).isEqualTo(mapOf(A to held(p).getValue(A), B to swims.getValue(B)))
        assertThat(seen(p, A, clock + 30)).isEqualTo(mapOf(A to swims.getValue(A), B to held(p).getValue(B)))
    }

    @Test
    fun `a watching host sees every fish all the time, a playing host does not`() {
        val watching = started(listOf(hook), hostPlays = false)
        assertThat(HiddenPhase.maySee(watching.game, HOST, A)).isTrue()
        assertThat(HiddenPhase.filter(watching.game, HOST, snapshot(watching.game, HOST, OPEN + 100)).swims.map { it.player })
            .containsExactlyInAnyOrder(A, B)

        val playing = started(listOf(hook), hostPlays = true)
        assertThat(HiddenPhase.maySee(playing.game, HOST, A)).isFalse()
        assertThat(HiddenPhase.maySee(playing.game, A, HOST)).isFalse()
        playing.take(gameTap(playing.game, A, Target.Spot(Point(400.0, 800.0)), OPEN + 50))
        assertThat(seen(playing, HOST, OPEN + 100)).isEqualTo(held(playing))
        assertThat(seen(playing, HOST, OPEN + 100).getValue(A)).isNotEqualTo(playing.game.room.swims.getValue(A))
    }

    @Test
    fun `inside the next hook question a snapshot gives the others as held at its open and one's own as it stands, never a swim made by a tap of that question`() {
        val p = started(listOf(hook, hook), hostPlays = false)
        val clock1 = OPEN + testRules.leadInMs
        p.take(gameTap(p.game, A, Target.Hook((p.game.room.round as HookRound).rightHook), clock1 + 10))
        val deadline1 = clock1 + hook.clockMs
        p.take(wakeGame(p.game, deadline1))
        val breakAt = deadline1 + testRules.revealMs
        p.take(wakeGame(p.game, breakAt))
        p.take(gameTap(p.game, B, Target.Spot(Point(900.0, 700.0)), breakAt + 100))
        val open2 = breakAt + testRules.breakMs
        val opened = p.take(wakeGame(p.game, open2))
        assertThat(p.game.room.round!!.n).isEqualTo(2)
        val atOpen = opened.out.dropWhile { it !is Out.Opened }.filterIsInstance<Out.Swam>().associate { it.player to it.swim }
        assertThat(held(p)).isEqualTo(atOpen)
        // A stands on its place from question 1, B where it swam in the break.
        assertThat(atOpen.getValue(A).hook).isNull()
        assertThat(atOpen.getValue(B).to).isEqualTo(Point(900.0, 700.0))

        // The lead-in: A swims to a spot.
        p.take(gameTap(p.game, A, Target.Spot(Point(400.0, 800.0)), open2 + 100))
        val aNow = p.game.room.swims.getValue(A)
        assertThat(aNow).isNotEqualTo(atOpen.getValue(A))
        assertThat(seen(p, B, open2 + 200)).isEqualTo(atOpen)
        assertThat(seen(p, A, open2 + 200)).isEqualTo(mapOf(A to aNow, B to atOpen.getValue(B)))

        // The clock: B taps a hook and bites before A's snapshot.
        val clock2 = open2 + testRules.leadInMs
        p.take(gameTap(p.game, B, Target.Hook(0), clock2 + 10))
        val bHook = p.game.room.swims.getValue(B)
        val bites = arrivesAt(bHook, testRules.speed)
        p.take(wakeGame(p.game, bites))
        assertThat((p.game.room.round as HookRound).answers.keys).containsExactly(B)
        assertThat(p.game.room.round!!.isOpen).isTrue()
        assertThat(seen(p, A, bites + 10)).isEqualTo(mapOf(A to aNow, B to atOpen.getValue(B)))
        assertThat(seen(p, B, bites + 10)).isEqualTo(mapOf(A to atOpen.getValue(A), B to bHook))
        assertThat(seen(p, HOST, bites + 10)).isEqualTo(mapOf(A to aNow, B to bHook))
        assertThat(held(p)).isEqualTo(atOpen)
    }

    @Test
    fun `a swim is received by its mark or else by maySee, never by its place in a step's output`() {
        val p = started(listOf(hook, hook), hostPlays = false)
        val clock1 = OPEN + testRules.leadInMs
        p.take(gameTap(p.game, A, Target.Hook((p.game.room.round as HookRound).rightHook), clock1 + 10))
        p.take(gameTap(p.game, B, Target.Spot(Point(900.0, 700.0)), clock1 + 20))
        // One late wake: the bite, the result, its break and question 2's open.
        val step = p.take(wakeGame(p.game, clock1 + hook.clockMs + testRules.revealMs + testRules.breakMs + 100))
        assertThat(p.game.room.round!!.n to p.game.room.round!!.isOpen).isEqualTo(2 to true)
        val i = step.out.indexOfFirst { it is Out.Revealed }
        val result = step.out.drop(i + 1).takeWhile { it is Out.Swam }.map { it as Out.Swam }
        assertThat(result.map { it.player }).containsExactly(A, B)
        assertThat(result.all { it.toAll }).isTrue()
        for (s in result) for (viewer in listOf(A, B, HOST)) assertThat(HiddenPhase.receives(p.game, viewer, s)).isTrue()
        // The same swim unmarked, at the same place right after the reveal, is judged by maySee: filtered.
        val unmarked = result.single { it.player == B }.copy(toAll = false)
        assertThat(HiddenPhase.receives(p.game, A, unmarked)).isFalse()
        assertThat(HiddenPhase.receives(p.game, B, unmarked)).isTrue()
        assertThat(HiddenPhase.receives(p.game, HOST, unmarked)).isTrue()
        // The break's and the open's swims of that step are unmarked: A receives only its own.
        val later = step.out.drop(i + 1 + result.size).filterIsInstance<Out.Swam>()
        assertThat(later).hasSize(4)
        assertThat(later.none { it.toAll }).isTrue()
        assertThat(later.filter { HiddenPhase.receives(p.game, A, it) }.map { it.player }).containsOnly(A)
    }

    @Test
    fun `a playing host's snapshot inside the next hook question gives the others as held at its open and their own as it stands`() {
        val p = started(listOf(hook, hook), hostPlays = true)
        val clock1 = OPEN + testRules.leadInMs
        p.take(gameTap(p.game, A, Target.Hook((p.game.room.round as HookRound).rightHook), clock1 + 10))
        val breakAt = clock1 + hook.clockMs + testRules.revealMs
        p.take(wakeGame(p.game, breakAt))
        p.take(gameTap(p.game, B, Target.Spot(Point(900.0, 700.0)), breakAt + 100))
        val open2 = breakAt + testRules.breakMs
        p.take(wakeGame(p.game, open2))
        val atOpen = held(p)
        assertThat(atOpen.keys).containsExactlyInAnyOrder(HOST, A, B)
        // The lead-in: the host swims; the clock: B taps a hook and bites, A taps a spot.
        p.take(gameTap(p.game, HOST, Target.Spot(Point(400.0, 800.0)), open2 + 100))
        val clock2 = open2 + testRules.leadInMs
        p.take(gameTap(p.game, B, Target.Hook(0), clock2 + 10))
        p.take(gameTap(p.game, A, Target.Spot(Point(1200.0, 800.0)), clock2 + 20))
        val bites = arrivesAt(p.game.room.swims.getValue(B), testRules.speed)
        p.take(wakeGame(p.game, bites))
        assertThat((p.game.room.round as HookRound).answers.keys).containsExactly(B)
        val swims = p.game.room.swims
        assertThat(seen(p, HOST, bites + 10)).isEqualTo(mapOf(HOST to swims.getValue(HOST), A to atOpen.getValue(A), B to atOpen.getValue(B)))
        assertThat(swims.getValue(A)).isNotEqualTo(atOpen.getValue(A))
        assertThat(swims.getValue(B)).isNotEqualTo(atOpen.getValue(B))
        assertThat(swims.getValue(HOST)).isNotEqualTo(atOpen.getValue(HOST))
    }

    @Test
    fun `a fish that joined after the open has nothing held and is left out of the others' snapshots, and the newcomer gets the others as held`() {
        val p = started(listOf(hook), hostPlays = false)
        p.take(join(p.game, C, "koi", OPEN + 100))
        p.take(gameTap(p.game, C, Target.Spot(Point(700.0, 700.0)), OPEN + 200))
        assertThat(held(p).keys).containsExactlyInAnyOrder(A, B)
        val swims = p.game.room.swims
        assertThat(seen(p, A, OPEN + 300)).isEqualTo(mapOf(A to swims.getValue(A), B to held(p).getValue(B)))
        assertThat(seen(p, C, OPEN + 300)).isEqualTo(held(p) + (C to swims.getValue(C)))
        assertThat(seen(p, HOST, OPEN + 300)).isEqualTo(swims)
    }

    @Test
    fun `a rebuilt game holds nothing until its next hook question opens, which holds every fish on its slot`() {
        val saved = Saved(
            GameState.RUNNING, HOST, false, listOf(hook, hook), 1, 0, 50_000, 1_000, null, false, null,
            listOf(SavedPlayer(A, "koi", 0, 900, 1, 3_000, false), SavedPlayer(B, "koi", 1, 0, 0, 0, true)), null
        )
        val p = Played(rebuild(testRules, saved, 100_000, Random(1)))
        p.take(join(p.game, A, "koi", 100_100))
        assertThat(seen(p, A, 100_100)).isEmpty()
        p.take(wakeGame(p.game, 100_100 + testRules.restartWaitMs))
        val open = 100_100 + testRules.restartWaitMs
        assertThat(p.game.room.round!!.isOpen).isTrue()
        val slots = mapOf(A to Swim.still(testRules.slots[0], open), B to Swim.still(testRules.slots[1], open))
        assertThat(held(p)).isEqualTo(slots)
        p.take(gameTap(p.game, A, Target.Spot(Point(400.0, 800.0)), open + 100))
        p.take(join(p.game, B, "koi", open + 200))
        assertThat(seen(p, B, open + 300)).isEqualTo(slots)
    }

    @Test
    fun `once the hook question ends, in its reveal, everyone sees every fish again`() {
        val p = started(listOf(hook, net), hostPlays = false)
        val deadline = OPEN + testRules.leadInMs + hook.clockMs
        p.take(wakeGame(p.game, deadline))
        assertThat(p.game.room.round!!.isOpen).isFalse()
        assertThat(HiddenPhase.maySee(p.game, A, B)).isTrue()
        assertThat(HiddenPhase.filter(p.game, A, snapshot(p.game, A, deadline)).swims.map { it.player }).containsExactlyInAnyOrder(A, B)
    }

    @Test
    fun `a net question hides nothing`() {
        val p = started(listOf(net), hostPlays = false)
        assertThat(p.game.room.round!!.isOpen).isTrue()
        assertThat(HiddenPhase.maySee(p.game, A, B)).isTrue()
    }

    @Test
    fun `a game ended in the middle of a hook question hides nothing`() {
        val p = started(listOf(hook), hostPlays = false)
        p.take(end(p.game, HOST, OPEN + 100))
        assertThat(p.game.isOver).isTrue()
        assertThat(HiddenPhase.maySee(p.game, A, B)).isTrue()
    }

    // ---- The shapes the engine does not check ----

    private val json = ObjectMapper()

    private fun command(text: String): Command? {
        val node = json.readTree(text) as ObjectNode
        return LiveRooms.command(LiveProtocol.Message(node.get("t").asText(), node))
    }

    @Test
    fun `a tap needs a finite x and y or an integer hook`() {
        assertThat(command("""{"t":"tap","x":10,"y":20.5}""")).isEqualTo(Command.Tap(Target.Spot(Point(10.0, 20.5))))
        assertThat(command("""{"t":"tap","hook":3}""")).isEqualTo(Command.Tap(Target.Hook(3)))
        // Out of range is the engine's to drop, not a broken shape.
        assertThat(command("""{"t":"tap","hook":9}""")).isEqualTo(Command.Tap(Target.Hook(9)))
        assertThat(command("""{"t":"tap","hook":1.5}""")).isNull()
        assertThat(command("""{"t":"tap","hook":"1"}""")).isNull()
        assertThat(command("""{"t":"tap","hook":null}""")).isNull()
        assertThat(command("""{"t":"tap","hook":99999999999}""")).isNull()
        assertThat(command("""{"t":"tap","x":10}""")).isNull()
        assertThat(command("""{"t":"tap","x":"10","y":20}""")).isNull()
        assertThat(command("""{"t":"tap","x":1e400,"y":20}""")).isNull()
        assertThat(command("""{"t":"tap"}""")).isNull()
    }

    @Test
    fun `answer needs a string text, look a string id, mode a boolean plays`() {
        assertThat(command("""{"t":"answer","text":" Blue "}""")).isEqualTo(Command.Answer(" Blue "))
        assertThat(command("""{"t":"answer","text":5}""")).isNull()
        assertThat(command("""{"t":"answer"}""")).isNull()
        assertThat(command("""{"t":"look","id":"koi"}""")).isEqualTo(Command.Look("koi"))
        assertThat(command("""{"t":"look","id":["koi"]}""")).isNull()
        assertThat(command("""{"t":"mode","plays":true}""")).isEqualTo(Command.Mode(true))
        assertThat(command("""{"t":"mode","plays":"true"}""")).isNull()
        assertThat(command("""{"t":"start"}""")).isEqualTo(Command.Start)
        assertThat(command("""{"t":"ping"}""")).isEqualTo(Command.Ping)
    }

    private companion object {
        const val HOST = "usr_host"
        const val A = "usr_a"
        const val B = "usr_b"
        const val C = "usr_c"

        /** Question 1 of a game started at 1000 opens here, after the start countdown. */
        val OPEN = 1_000 + testRules.startMs
    }
}
