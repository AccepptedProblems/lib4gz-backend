package com.example.lib4gz.fisher.engine

import java.text.Normalizer
import java.util.Locale

/**
 * A member's typed answer: its [text] after Matching, whether it is [right], whether it [repeated] an earlier
 * wrong answer's text, `elapsedMs` at the answer, and [seq], the order the round took it in.
 */
data class NetAnswer(val text: String, val right: Boolean, val repeated: Boolean, val elapsedMs: Long, val seq: Int, val at: Long)

/**
 * One net question. [keys] are its accepted answers after Matching. The deadline follows the Net deadline row
 * from the counts of the answers taken, so it is never stored.
 */
data class NetRound(
    override val n: Int,
    override val question: Question,
    override val openedAt: Long,
    override val clockStart: Long,
    override val members: Set<String>,
    val keys: Set<String>,
    val answers: Map<String, NetAnswer> = emptyMap(),
    override val reveal: Reveal? = null
) : Round {
    val right: Int get() = answers.values.count { it.right }
    val repeatedWrong: Int get() = answers.values.count { it.repeated }

    /** More than half of the members right: the net stops climbing and will tear. */
    val safe: Boolean get() = 2 * right > members.size

    /** `clockStart + clockMs + 1000 * right - 500 * repeatedWrong`, never later than `clockStart + 2 * clockMs`. */
    override val deadline: Long
        get() = minOf(
            clockStart + question.clockMs + 1000L * right - 500L * repeatedWrong,
            clockStart + 2 * question.clockMs
        )
    override val answered: Set<String> get() = answers.keys
}

/**
 * Matching: Unicode NFC, every run of whitespace (Kotlin's `Char.isWhitespace`) made one space, none at either
 * end, then lower case in `Locale.ROOT` whatever the default locale. Accents are kept.
 */
fun matchText(text: String): String {
    val out = StringBuilder()
    var space = false
    for (c in Normalizer.normalize(text, Normalizer.Form.NFC)) {
        if (c.isWhitespace()) {
            space = true
        } else {
            if (space && out.isNotEmpty()) out.append(' ')
            space = false
            out.append(c)
        }
    }
    return out.toString().lowercase(Locale.ROOT)
}

/** True when [text] has no visible character: only whitespace and Unicode format characters (category Cf). */
fun isBlankAnswer(text: String): Boolean = text.codePoints().allMatch {
    Character.isWhitespace(it) || Character.isSpaceChar(it) || Character.getType(it) == Character.FORMAT.toInt()
}

internal const val NO_QUESTION = "There is no question to type an answer to now."
internal const val NOT_YET = "The question has not started yet."
internal const val NOT_MEMBER = "You joined after this question opened. You can answer the next one."
internal const val ALREADY = "You have already answered this question."
internal const val BLANK = "Type an answer first."

/**
 * Opens net question [n] at [at]: what fell due before [at] is settled first, then its lead-in starts and the
 * players connected now become its members. The fish stay where they are. Refused (an exception) while a
 * question is still open or no player is connected.
 */
fun openNet(room: Room, n: Int, question: Question, at: Long): Step {
    require(question.kind == Kind.FILL && question.accepted.isNotEmpty()) { "Not a net question" }
    val t = maxOf(at, room.lastAt)
    val out = mutableListOf<Out>()
    val settled = settle(room, t, out)
    val members = membersNow(settled)
    val round = NetRound(n, question, t, t + settled.rules.leadInMs, members, question.accepted.map(::matchText).toSet())
    val opened = Out.Opened(
        n, Kind.FILL, question.text, emptyList(), question.clockMs, round.clockStart, round.deadline,
        settled.rainbow, settled.players.filter { it.slimed }.map { it.id }
    )
    out += opened
    return step(settled.copy(round = round, lastAt = t), out)
}

/**
 * [player] typed [text], received by the server at [at]. Taken once from a connected member inside the clock;
 * anything else is refused with a reason, and a refused answer does not use up the player's one answer.
 */
fun answer(room: Room, player: String, text: String, at: Long): Step {
    val out = mutableListOf<Out>()
    val t = maxOf(at, room.lastAt)
    var r = settle(room, t, out)
    val round = r.round
    val p = r.players.find { it.id == player }
    val matched = matchText(text)
    val reason = when {
        round !is NetRound || !round.isOpen -> NO_QUESTION
        t < round.clockStart -> NOT_YET
        p == null || !p.connected || player !in round.members -> NOT_MEMBER
        player in round.answers -> ALREADY
        isBlankAnswer(matched) -> BLANK
        matched.length > r.rules.maxAnswerLength -> "An answer can be at most ${r.rules.maxAnswerLength} characters."
        else -> null
    }
    if (reason != null) {
        out += Out.Refused(player, reason)
        return step(r, out)
    }
    round as NetRound
    val right = matched in round.keys
    val repeated = !right && round.answers.values.any { !it.right && it.text == matched }
    val next = round.copy(
        answers = round.answers + (player to NetAnswer(matched, right, repeated, t - round.clockStart, round.answers.size + 1, t))
    )
    r = r.copy(round = next)
    out += Out.Locked(player, null)
    out += Out.Count(next.answers.size, next.members.size)
    if (next.deadline != round.deadline || next.safe != round.safe) out += Out.Clock(next.deadline, next.safe)
    if (next.deadline <= t || everyoneAnswered(r)) r = endNet(r, t, out)
    return step(r, out)
}

/**
 * Ends the open net question at [at]. Torn (more than half right): right answers score and their streak grows,
 * the rest get streak 0. Pulled: right answers score, every streak is 0. Nobody is slimed.
 */
internal fun endNet(room: Room, at: Long, out: MutableList<Out>): Room {
    val round = room.round as NetRound
    val torn = round.safe
    val answers = round.answers
    val fastest = answers.filter { it.value.right }.entries
        .minWithOrNull(compareBy({ it.value.elapsedMs }, { it.value.seq }))?.key
    val gained = mutableMapOf<String, Int>()
    val outcomes = mutableMapOf<String, Outcome>()
    val players = room.players.map { p ->
        val a = answers[p.id]
        when {
            a == null -> p.copy(streak = 0, slimed = false).also { outcomes[p.id] = Outcome.NONE }
            a.right -> {
                val g = points(a.elapsedMs, round.question.clockMs)
                gained[p.id] = g
                outcomes[p.id] = Outcome.RIGHT
                p.copy(
                    points = p.points + g, streak = if (torn) p.streak + 1 else 0,
                    rightMs = p.rightMs + a.elapsedMs, slimed = false
                )
            }
            else -> p.copy(streak = 0, slimed = false).also { outcomes[p.id] = Outcome.WRONG }
        }
    }
    val place = places(players)
    val reveal = Reveal(
        round.n, null, fastest,
        players.map { PlayerResult(it.id, outcomes.getValue(it.id), gained[it.id] ?: 0, it.points, it.streak, place.getValue(it.id)) },
        at, round.question.accepted.first(), if (torn) Net.TORN else Net.PULLED
    )
    out += Out.Revealed(reveal)
    return room.copy(players = players, rainbow = fastest, round = round.copy(reveal = reveal))
}
