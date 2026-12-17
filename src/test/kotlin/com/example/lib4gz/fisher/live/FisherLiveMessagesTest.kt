package com.example.lib4gz.fisher.live

import com.example.lib4gz.fisher.engine.Kind
import com.example.lib4gz.fisher.engine.Out
import com.example.lib4gz.fisher.engine.Outcome
import com.example.lib4gz.fisher.engine.Phase
import com.example.lib4gz.fisher.engine.PlayerResult
import com.example.lib4gz.fisher.engine.Point
import com.example.lib4gz.fisher.engine.Reveal
import com.example.lib4gz.fisher.engine.Snapshot
import com.example.lib4gz.fisher.engine.Standing
import com.example.lib4gz.fisher.engine.Swim
import com.fasterxml.jackson.databind.ObjectMapper
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test

/**
 * The exact text of the messages that carry a hook question's options, with a null at each unused hook spot, and of
 * the two forms of `break`.
 */
class FisherLiveMessagesTest {

    private val two = Out.Opened(1, Kind.CHOICE, "True?", listOf(null, "no", "yes", null), 20_000, 6000, 26_000, null, emptyList(), 3, 3)

    private val question2 =
        """{"t":"question","n":1,"of":3,"kind":"choice","text":"True?","options":[null,"no","yes",null],""" +
            """"clockMs":20000,"asker":3,"opensAt":6000,"rainbow":null,"slimed":[]}"""

    @Test
    fun `a hook result's swim, marked for everyone, is written with exactly the fields of any swim`() {
        val swim = Swim(Point(620.0, 330.0), Point(582.0, 400.0), 26_000, null, 4)
        val text = """{"t":"swim","player":"usr_a","from":{"x":620.0,"y":330.0},"to":{"x":582.0,"y":400.0},"at":26000}"""
        assertThat(LiveMessages.text(LiveMessages.swim(Out.Swam("usr_a", swim, toAll = true)))).isEqualTo(text)
        assertThat(LiveMessages.text(LiveMessages.swim(Out.Swam("usr_a", swim)))).isEqualTo(text)
    }

    @Test
    fun `a question of two options sends four places, null at the outer spots`() {
        assertThat(LiveMessages.text(LiveMessages.question(two))).isEqualTo(question2)
    }

    @Test
    fun `a question of three options sends four places, null at the last spot`() {
        val three = Out.Opened(2, Kind.CHOICE, "A, B or C?", listOf("b", "c", "a", null), 10_000, 100, 10_100, "p0", listOf("p1"), 5, 1)
        assertThat(LiveMessages.text(LiveMessages.question(three))).isEqualTo(
            """{"t":"question","n":2,"of":5,"kind":"choice","text":"A, B or C?","options":["b","c","a",null],""" +
                """"clockMs":10000,"asker":1,"opensAt":100,"rainbow":"p0","slimed":["p1"]}"""
        )
    }

    @Test
    fun `the snapshot of joined carries the open question with its nulls, and the reveal's hooks are spot indexes`() {
        val reveal = Out.Revealed(
            Reveal(1, 1, "p0", listOf(PlayerResult("p0", Outcome.RIGHT, 1000, 1000, 1, 1), PlayerResult("p1", Outcome.WRONG, 0, 0, 0, 2)), 7000),
            12_000
        )
        val snapshot = Snapshot(
            Phase.REVEAL, two, emptyList(), false, Out.Count(2, 2), null, reveal, null, null, emptyList(),
            listOf(Standing("p0", "koi", 1000, 1, 1), Standing("p1", "tangerine", 0, 0, 2))
        )
        assertThat(ObjectMapper().writeValueAsString(LiveMessages.snapshot(snapshot, mapOf("p0" to 1, "p1" to 2)))).isEqualTo(
            """{"phase":"reveal","question":$question2,"swims":[],"answered":false,"count":{"t":"count","answered":2,"of":2},""" +
                """"clock":null,"reveal":{"t":"reveal","n":1,"right":1,"net":null,"fastest":"p0","players":[""" +
                """{"id":"p0","outcome":"right","hook":1,"gained":1000,"points":1000,"streak":1,"place":1},""" +
                """{"id":"p1","outcome":"wrong","hook":2,"gained":0,"points":0,"streak":0,"place":2}],"nextAt":12000},""" +
                """"break":null,"until":null,"players":[{"id":"p0","points":1000,"streak":1,"place":1},""" +
                """{"id":"p1","points":0,"streak":0,"place":2}]}"""
        )
    }

    @Test
    fun `the snapshot's question carries member false for a player who is no member of it, and no member field otherwise`() {
        val member = Snapshot(Phase.QUESTION, two, emptyList(), false, Out.Count(0, 2), null, null, null, null, emptyList(), emptyList())
        val rest = ""","swims":[],"answered":false,"count":{"t":"count","answered":0,"of":2},"clock":null,"reveal":null,""" +
            """"break":null,"until":null,"players":[]}"""
        assertThat(ObjectMapper().writeValueAsString(LiveMessages.snapshot(member, emptyMap())))
            .isEqualTo("""{"phase":"question","question":$question2$rest""")
        val outsider = member.copy(member = false)
        assertThat(ObjectMapper().writeValueAsString(LiveMessages.snapshot(outsider, emptyMap())))
            .isEqualTo("""{"phase":"question","question":${question2.dropLast(1)},"member":false}$rest""")
        // The live message is the same for everyone: never a member field.
        assertThat(LiveMessages.text(LiveMessages.question(two))).isEqualTo(question2)
    }

    @Test
    fun `a break carries first only for the start countdown, and only as true, in the message and in the snapshot`() {
        assertThat(LiveMessages.text(LiveMessages.rest(Out.Break(9000, "p0", listOf("p1"))))).isEqualTo(
            """{"t":"break","until":9000,"rainbow":"p0","slimed":["p1"]}"""
        )
        val countdown = Out.Break(5000, null, emptyList(), first = true)
        val text = """{"t":"break","until":5000,"rainbow":null,"slimed":[],"first":true}"""
        assertThat(LiveMessages.text(LiveMessages.rest(countdown))).isEqualTo(text)
        val snapshot = Snapshot(Phase.BREAK, null, emptyList(), false, null, null, null, countdown, null, emptyList(), emptyList())
        assertThat(ObjectMapper().writeValueAsString(LiveMessages.snapshot(snapshot, emptyMap()))).isEqualTo(
            """{"phase":"break","question":null,"swims":[],"answered":false,"count":null,"clock":null,"reveal":null,""" +
                """"break":$text,"until":null,"players":[]}"""
        )
    }
}
