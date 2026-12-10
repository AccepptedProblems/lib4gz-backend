package com.example.lib4gz.fisher.engine

import java.util.Random

/** A member's answer: the hook bitten, `elapsedMs` at the tap that led to the bite, that tap's [seq], and the bite's time. */
data class HookAnswer(val hook: Int, val elapsedMs: Long, val seq: Long, val at: Long)

/**
 * One hook question. [order] maps a hook spot to its option: spot `h` carries `options[order[h]]`, and nothing
 * where `order[h]` is null, a spot the question does not use. Taps are its answers.
 */
data class HookRound(
    override val n: Int,
    override val question: Question,
    val order: List<Int?>,
    override val openedAt: Long,
    override val clockStart: Long,
    override val deadline: Long,
    override val members: Set<String>,
    val answers: Map<String, HookAnswer> = emptyMap(),
    override val reveal: Reveal? = null
) : Round {
    val rightHook: Int get() = order.indexOf(question.correctIndex)
    override val answered: Set<String> get() = answers.keys
}

/**
 * A random hook order for a question of [options] options: one place per hook spot of [rules], null at a spot
 * the question does not use ([Rules.usedHooks]). The options are shuffled by Fisher-Yates from the last place
 * down, `random.nextInt(i + 1)` read once for each `i` from `options - 1` to 1, then dealt over the used spots
 * lowest first. With four options that is a shuffle of the four spots. Throws for a number of options no hook
 * question has.
 */
fun hookOrder(rules: Rules, options: Int, random: Random): List<Int?> {
    val used = rules.usedHooks(options)
    require(used.isNotEmpty() && used.all { it in rules.hooks.indices }) { "Not a hook question" }
    val dealt = MutableList(options) { it }
    for (i in options - 1 downTo 1) {
        val j = random.nextInt(i + 1)
        dealt[i] = dealt[j].also { dealt[j] = dealt[i] }
    }
    val order = MutableList<Int?>(rules.hooks.size) { null }
    used.forEachIndexed { k, spot -> order[spot] = dealt[k] }
    return order
}

/**
 * Opens hook question [n] at [at]: what fell due before [at] is settled first, then its lead-in starts, every
 * fish is put back on its slot, the hook order is drawn from [random], and the players connected now become its
 * members. Refused (an exception) while a question is still open or no player is connected: the caller waits
 * instead.
 */
fun openHook(room: Room, n: Int, question: Question, at: Long, random: Random): Step =
    openHookOrdered(room, n, question, at) { hookOrder(room.rules, question.options.size, random) }

/** [openHook] with the hook order given by [order]. */
internal fun openHookOrdered(room: Room, n: Int, question: Question, at: Long, order: () -> List<Int?>): Step {
    val rules = room.rules
    val used = rules.usedHooks(question.options.size)
    require(question.kind == Kind.CHOICE && used.isNotEmpty() && used.all { it in rules.hooks.indices }) { "Not a hook question" }
    require(question.correctIndex in question.options.indices) { "No right option" }
    val t = maxOf(at, room.lastAt)
    val out = mutableListOf<Out>()
    val r = settle(room, t, out)
    val members = membersNow(r)
    val hooks = order()
    require(
        hooks.size == rules.hooks.size && hooks.indices.filter { hooks[it] != null } == used &&
            hooks.filterNotNull().sorted() == question.options.indices.toList()
    ) { "Not a hook order" }
    val clockStart = t + rules.leadInMs
    val round = HookRound(n, question, hooks, t, clockStart, clockStart + question.clockMs, members)
    val swims = r.players.associate { it.id to Swim.still(rules.slots[it.slot], t) }
    out += Out.Opened(
        n, Kind.CHOICE, question.text, hooks.map { it?.let(question.options::get) }, question.clockMs, clockStart,
        round.deadline, r.rainbow, r.players.filter { it.slimed }.map { it.id }
    )
    r.players.forEach { out += Out.Swam(it.id, swims.getValue(it.id)) }
    return step(r.copy(round = round, swims = swims, lastAt = t), out)
}

/**
 * [player] tapped [target], received by the server at [at]. Taken only in an open hook question, from a
 * connected member who has not answered, inside the clock, under the tap limit; anything else is dropped with
 * no output. A hook the question does not use is broken, dropped before the limit counts it. A taken tap starts
 * a swim from where the fish is at [at]; a spot is clamped to the swim bounds. A game takes a spot in its other
 * phases itself ([gameTap]).
 */
fun tap(room: Room, player: String, target: Target, at: Long): Step {
    val out = mutableListOf<Out>()
    val t = maxOf(at, room.lastAt)
    var r = settle(room, t, out)
    val round = r.round as? HookRound
    val p = r.players.find { it.id == player }
    val inClock = round != null && round.isOpen && t >= round.clockStart && t < round.deadline
    if (!inClock || p == null || !p.connected || player !in round!!.members || player in round.answers) {
        return step(r, out)
    }
    if (target is Target.Hook && round.order.getOrNull(target.index) == null) return step(r, out)
    r = takeTap(r, p, target, t, out) ?: return step(r, out)
    return step(settle(r, t, out), out)
}

/**
 * A tap by [player] at [t] made a swim, with no rule of a round checked: a spot is clamped, a broken target or a
 * tap over the limit gives null. Shared by the hook round and the lobby.
 */
internal fun takeTap(room: Room, player: Player, target: Target, t: Long, out: MutableList<Out>): Room? {
    val rules = room.rules
    val to = when (target) {
        is Target.Spot -> target.point.takeIf { it.x.isFinite() && it.y.isFinite() }?.let(rules::clamp)
        is Target.Hook -> rules.hooks.getOrNull(target.index)
    } ?: return null
    val recent = room.taps[player.id].orEmpty().filter { it > t - 1000 }
    if (recent.size >= rules.tapsPerSecond) return null
    val from = room.swims[player.id]?.let { positionAt(it, t, rules.speed) } ?: rules.slots[player.slot]
    val seq = room.tapSeq + 1
    val swim = Swim(from, to, t, (target as? Target.Hook)?.index, seq)
    out += Out.Swam(player.id, swim)
    return room.copy(swims = room.swims + (player.id to swim), taps = room.taps + (player.id to recent + t), tapSeq = seq)
}

/** Members' swims to a hook not yet bitten, in the order their taps were taken. */
internal fun pending(room: Room, round: HookRound): List<Pair<String, Swim>> =
    round.members.filter { it !in round.answers }
        .mapNotNull { id -> room.swims[id]?.takeIf { it.hook != null }?.let { id to it } }
        .sortedBy { it.second.seq }

/** Every bite due by [t] in time order, each at its arrival, then the clock's end if [t] reached it. */
internal fun settleHook(room: Room, round: HookRound, t: Long, out: MutableList<Out>): Room {
    var r = room
    val speed = r.rules.speed
    val due = pending(r, round)
        .map { Triple(it.first, it.second, arrivesAt(it.second, speed)) }
        .filter { it.third <= minOf(t, round.deadline) }
        .sortedWith(compareBy({ it.third }, { it.second.seq }))
    for ((id, swim, arrives) in due) {
        r = bite(r, id, swim, arrives, out)
        if (everyoneAnswered(r)) return endHook(r, arrives, out)
    }
    return if (t >= round.deadline) endHook(r, round.deadline, out) else r
}

private fun bite(room: Room, player: String, swim: Swim, at: Long, out: MutableList<Out>): Room {
    val round = room.round as HookRound
    val hook = swim.hook!!
    val answers = round.answers + (player to HookAnswer(hook, swim.at - round.clockStart, swim.seq, at))
    out += Out.Locked(player, hook)
    out += Out.Count(answers.size, round.members.size)
    return room.copy(round = round.copy(answers = answers))
}

/** Ends the open hook question at [at]: a fish still swimming to a hook bites it, then every player is scored. */
internal fun endHook(room: Room, at: Long, out: MutableList<Out>): Room {
    var r = room
    for ((id, swim) in pending(r, r.round as HookRound)) r = bite(r, id, swim, at, out)
    val round = r.round as HookRound
    val right = round.rightHook
    val answers = round.answers
    val fastest = answers.filter { it.value.hook == right }.entries
        .minWithOrNull(compareBy({ it.value.elapsedMs }, { it.value.seq }))?.key
    val gained = mutableMapOf<String, Int>()
    val outcomes = mutableMapOf<String, Outcome>()
    val players = r.players.map { p ->
        val a = answers[p.id]
        when {
            a == null -> p.copy(streak = 0, slimed = true).also { outcomes[p.id] = Outcome.NONE }
            a.hook == right -> {
                val g = points(a.elapsedMs, round.question.clockMs)
                gained[p.id] = g
                outcomes[p.id] = Outcome.RIGHT
                p.copy(points = p.points + g, streak = p.streak + 1, rightMs = p.rightMs + a.elapsedMs, slimed = false)
            }
            else -> p.copy(streak = 0, slimed = false).also { outcomes[p.id] = Outcome.WRONG }
        }
    }
    val place = places(players)
    val reveal = Reveal(
        round.n, right, fastest,
        players.map { PlayerResult(it.id, outcomes.getValue(it.id), gained[it.id] ?: 0, it.points, it.streak, place.getValue(it.id)) },
        at
    )
    out += Out.Revealed(reveal)
    return r.copy(players = players, rainbow = fastest, round = round.copy(reveal = reveal))
}
