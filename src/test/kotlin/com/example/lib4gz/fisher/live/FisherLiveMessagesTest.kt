package com.example.lib4gz.fisher.live

import com.example.lib4gz.fisher.engine.Kind
import com.example.lib4gz.fisher.engine.Out
import com.example.lib4gz.fisher.engine.Outcome
import com.example.lib4gz.fisher.engine.Phase
import com.example.lib4gz.fisher.engine.PlayerResult
import com.example.lib4gz.fisher.engine.Reveal
import com.example.lib4gz.fisher.engine.Snapshot
import com.example.lib4gz.fisher.engine.Standing
import com.fasterxml.jackson.databind.ObjectMapper
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test

/** The exact text of the messages that carry a hook question's options, with a null at each unused hook spot. */
class FisherLiveMessagesTest {

    private val two = Out.Opened(1, Kind.CHOICE, "True?", listOf(null, "no", "yes", null), 20_000, 6000, 26_000, null, emptyList(), 3, 3)

    private val question2 =
        """{"t":"question","n":1,"of":3,"kind":"choice","text":"True?","options":[null,"no","yes",null],""" +
            """"clockMs":20000,"asker":3,"opensAt":6000,"rainbow":null,"slimed":[]}"""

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
}
