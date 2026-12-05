package com.example.lib4gz.fisher.live

import com.example.lib4gz.fisher.engine.Game
import com.example.lib4gz.fisher.engine.GameStep
import com.example.lib4gz.fisher.engine.Kind
import com.example.lib4gz.fisher.engine.Out
import com.example.lib4gz.fisher.engine.Point
import com.example.lib4gz.fisher.engine.Question
import com.example.lib4gz.fisher.engine.SaveKind
import com.example.lib4gz.fisher.engine.SaveResult
import com.example.lib4gz.fisher.engine.Target
import com.example.lib4gz.fisher.engine.askStart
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

    /** A game of [questions] whose host plays or watches, with players A and B, started at 1000. */
    private fun started(questions: List<Question>, hostPlays: Boolean): Played {
        val p = Played(openGame(testRules, HOST, 0))
        p.take(join(p.game, HOST, "koi", 10))
        p.take(join(p.game, A, "koi", 20))
        p.take(join(p.game, B, "koi", 30))
        if (hostPlays) p.take(setMode(p.game, HOST, true, 40))
        p.take(askStart(p.game, HOST, questions, 1_000, Random(1)))
        return p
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

    @Test
    fun `while a hook question is open, lead-in included, a player sees only their own fish`() {
        val p = started(listOf(hook), hostPlays = false)
        // The lead-in: every fish was put back on its slot, and still only one's own is seen.
        assertThat(HiddenPhase.maySee(p.game, A, B)).isFalse()
        assertThat(HiddenPhase.filter(p.game, A, snapshot(p.game, A, 1_100)).swims.map { it.player }).containsExactly(A)

        val clock = 1_000 + testRules.leadInMs
        p.take(gameTap(p.game, A, Target.Hook(0), clock + 10))
        p.take(gameTap(p.game, B, Target.Hook(1), clock + 20))
        assertThat(HiddenPhase.maySee(p.game, A, A)).isTrue()
        assertThat(HiddenPhase.maySee(p.game, A, B)).isFalse()
        assertThat(HiddenPhase.maySee(p.game, B, A)).isFalse()
        val seen = HiddenPhase.filter(p.game, B, snapshot(p.game, B, clock + 30))
        assertThat(seen.swims.map { it.player }).containsExactly(B)
    }

    @Test
    fun `a watching host sees every fish all the time, a playing host does not`() {
        val watching = started(listOf(hook), hostPlays = false)
        assertThat(HiddenPhase.maySee(watching.game, HOST, A)).isTrue()
        assertThat(HiddenPhase.filter(watching.game, HOST, snapshot(watching.game, HOST, 1_100)).swims.map { it.player })
            .containsExactlyInAnyOrder(A, B)

        val playing = started(listOf(hook), hostPlays = true)
        assertThat(HiddenPhase.maySee(playing.game, HOST, A)).isFalse()
        assertThat(HiddenPhase.maySee(playing.game, A, HOST)).isFalse()
        assertThat(HiddenPhase.filter(playing.game, HOST, snapshot(playing.game, HOST, 1_100)).swims.map { it.player })
            .containsExactly(HOST)
    }

    @Test
    fun `once the hook question ends, in its reveal, everyone sees every fish again`() {
        val p = started(listOf(hook, net), hostPlays = false)
        val deadline = 1_000 + testRules.leadInMs + hook.clockMs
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
        p.take(end(p.game, HOST, 1_100))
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
    }
}
