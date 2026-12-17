package com.example.lib4gz.fisher.live

import com.example.lib4gz.fisher.engine.Kind
import com.example.lib4gz.fisher.engine.Net
import com.example.lib4gz.fisher.engine.Out
import com.example.lib4gz.fisher.engine.Phase
import com.example.lib4gz.fisher.engine.Point
import com.example.lib4gz.fisher.engine.RosterEntry
import com.example.lib4gz.fisher.engine.Rules
import com.example.lib4gz.fisher.engine.Snapshot
import com.example.lib4gz.fisher.engine.Standing
import com.example.lib4gz.fisher.live.LiveProtocol as P

/**
 * The plan's Live messages from the server, field for field: every server message is built here and nowhere
 * else. A message is a map of `t` and its fields, in the table's order; [text] writes it. Names come from the
 * room, which reads each person's shown name once, at their join.
 */
object LiveMessages {

    fun text(message: Map<String, Any?>): String = P.message(message[T] as String, message - T)

    /** The one who signed in. [snapshot] is already filtered for [you] by the Hidden phase row; [now] is the clock as it is sent. */
    fun joined(you: String, host: String, hostPlays: Boolean, now: Long, rules: Rules, snapshot: Map<String, Any?>) = msg(
        P.JOINED,
        "you" to you,
        "host" to host,
        "hostPlays" to hostPlays,
        "now" to now,
        "sea" to linkedMapOf(
            "width" to rules.seaWidth,
            "height" to rules.seaHeight,
            "speed" to rules.speed,
            "hooks" to rules.hooks.map(::point)
        ),
        "looks" to rules.looks,
        "snapshot" to snapshot
    )

    /** To a new person of a running game who can pick a fish: [look] is the fish they start with, marked on the fish screen. */
    fun choose(look: String) = msg(P.CHOOSE, "look" to look)

    fun roster(players: List<RosterEntry>, names: (String) -> String) = msg(
        P.ROSTER,
        "players" to players.map {
            linkedMapOf("id" to it.id, "name" to names(it.id), "look" to it.look, "slot" to it.slot, "connected" to it.connected)
        }
    )

    /**
     * Never a key: `options` are in hook order, one place per hook spot with null at a spot the question does not
     * use, and only for a choice. The engine's `deadline` is not sent either.
     */
    fun question(o: Out.Opened): Map<String, Any?> {
        val fields = mutableListOf<Pair<String, Any?>>(
            "n" to o.n,
            "of" to o.of,
            "kind" to kind(o.kind),
            "text" to o.text
        )
        if (o.kind == Kind.CHOICE) fields += "options" to o.options
        fields += listOf(
            "clockMs" to o.clockMs,
            "asker" to o.asker,
            "opensAt" to o.opensAt,
            "rainbow" to o.rainbow,
            "slimed" to o.slimed
        )
        return msg(P.QUESTION, *fields.toTypedArray())
    }

    fun swim(o: Out.Swam) = msg(
        P.SWIM,
        "player" to o.player,
        "from" to point(o.swim.from),
        "to" to point(o.swim.to),
        "at" to o.swim.at
    )

    /** `hook` in a hook round only. */
    fun locked(o: Out.Locked) = if (o.hook != null) msg(P.LOCKED, "hook" to o.hook) else msg(P.LOCKED)

    fun refused(reason: String) = msg(P.REFUSAL, "reason" to reason)

    fun count(o: Out.Count) = msg(P.COUNT, "answered" to o.answered, "of" to o.of)

    fun clock(o: Out.Clock) = msg(P.CLOCK, "deadline" to o.deadline, "safe" to o.safe)

    /**
     * `right` is the right hook's index, or a net question's first accepted answer, sent only now the question has ended.
     * A player's `hook` is the hook their fish bit, from [bitten], or null for no answer; null for everyone in a net round.
     */
    fun reveal(o: Out.Revealed, bitten: Map<String, Int>): Map<String, Any?> {
        val r = o.reveal
        val hookRound = r.rightHook != null
        return msg(
            P.REVEAL,
            "n" to r.n,
            "right" to (r.rightHook ?: r.rightAnswer),
            "net" to when (r.net) {
                Net.TORN -> "torn"
                Net.PULLED -> "pulled"
                null -> null
            },
            "fastest" to r.fastest,
            "players" to r.players.map {
                linkedMapOf(
                    "id" to it.id, "outcome" to it.outcome.name.lowercase(),
                    "hook" to (if (hookRound) bitten[it.id] else null), "gained" to it.gained,
                    "points" to it.points, "streak" to it.streak, "place" to it.place
                )
            },
            "nextAt" to o.nextAt
        )
    }

    /**
     * A break began: open sea until `until`; `rainbow` and `slimed` are what the next `question` will carry. `first`
     * is written only for the start countdown, and only as true, so a page that knows no such field reads a break.
     */
    fun rest(o: Out.Break): Map<String, Any?> {
        val fields = mutableListOf<Pair<String, Any?>>("until" to o.until, "rainbow" to o.rainbow, "slimed" to o.slimed)
        if (o.first) fields += "first" to true
        return msg(P.BREAK, *fields.toTypedArray())
    }

    fun paused(until: Long?) = msg(P.PAUSED, "until" to until)

    fun resumed() = msg(P.RESUMED)

    fun ended(early: Boolean, ranking: List<Standing>, names: (String) -> String) = msg(
        P.ENDED,
        "early" to early,
        "ranking" to ranking.map {
            linkedMapOf("id" to it.id, "name" to names(it.id), "look" to it.look, "points" to it.points, "place" to it.place)
        }
    )

    /** [now] is the server's clock as the pong is sent. */
    fun pong(now: Long) = msg(P.PONG, "now" to now)

    /**
     * The `snapshot` of `joined`: [s] with its swims already filtered. `question`, `swims`, `count`, `clock`,
     * `reveal` and `break` hold the messages themselves, `t` included; [bitten] is [reveal]'s. The `question` alone
     * may carry one field more, `member: false`, when the reader is a player who is not a member of it; a member
     * and a watching host get no `member` field, and the live `question` message never has one.
     */
    fun snapshot(s: Snapshot, bitten: Map<String, Int>) = linkedMapOf(
        "phase" to phase(s.phase),
        "question" to s.question?.let { q -> if (s.member) question(q) else question(q) + ("member" to false) },
        "swims" to s.swims.map(::swim),
        "answered" to s.answered,
        "count" to s.count?.let(::count),
        "clock" to s.clock?.let(::clock),
        "reveal" to s.reveal?.let { reveal(it, bitten) },
        "break" to s.rest?.let(::rest),
        "until" to s.until,
        "players" to s.standings.map { linkedMapOf("id" to it.id, "points" to it.points, "streak" to it.streak, "place" to it.place) }
    )

    private const val T = "t"

    private fun msg(t: String, vararg fields: Pair<String, Any?>): Map<String, Any?> =
        linkedMapOf<String, Any?>(T to t).apply { fields.forEach { put(it.first, it.second) } }

    private fun point(p: Point) = linkedMapOf("x" to p.x, "y" to p.y)

    private fun kind(k: Kind) = if (k == Kind.CHOICE) "choice" else "fill"

    private fun phase(p: Phase) = when (p) {
        Phase.LOBBY -> "lobby"
        Phase.LEAD_IN -> "lead-in"
        Phase.QUESTION -> "question"
        Phase.REVEAL -> "reveal"
        Phase.BREAK -> "break"
        Phase.PAUSED -> "paused"
        Phase.ENDED -> "ended"
    }
}
