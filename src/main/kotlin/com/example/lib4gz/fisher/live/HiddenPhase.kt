package com.example.lib4gz.fisher.live

import com.example.lib4gz.fisher.engine.Game
import com.example.lib4gz.fisher.engine.HookRound
import com.example.lib4gz.fisher.engine.Out
import com.example.lib4gz.fisher.engine.Snapshot

/**
 * The plan's Hidden phase row, in this one place: the live path asks [receives], the snapshot [maySee].
 *
 * While a hook question is open, from its lead-in to its end, a player sees no other player's fish live: no swim
 * goes out to them. A snapshot gives them each other fish as the round held it at its open ([HookRound.held]),
 * which no tap of the question can have made, and leaves out a fish with nothing held (it joined after the open).
 * Their own fish they always see as it stands, and so does a host who watches, every fish. Outside a hook question
 * (the lobby, a break or the start countdown, a net question, a reveal) everyone sees every fish.
 * `locked` goes to its own player only and needs no filter.
 */
object HiddenPhase {

    /** May [viewer] see [fish]'s swims in [game] as it stands? */
    fun maySee(game: Game, viewer: String, fish: String): Boolean =
        viewer == fish || watchingHost(game, viewer) || !hookQuestionOpen(game)

    /**
     * Does [viewer] receive the live [swim] in [game] as it stands after the step? A swim marked [Out.Swam.toAll] (a
     * hook result's) goes to everyone; any other by [maySee]. Where the swim sits in a step's output decides nothing.
     */
    fun receives(game: Game, viewer: String, swim: Out.Swam): Boolean = swim.toAll || maySee(game, viewer, swim.player)

    /** [snapshot] for [viewer]: a swim they may not see is replaced by that fish's swim held at the open, or dropped. */
    fun filter(game: Game, viewer: String, snapshot: Snapshot): Snapshot {
        val held = (game.room.round as? HookRound)?.held.orEmpty()
        return snapshot.copy(swims = snapshot.swims.mapNotNull {
            if (maySee(game, viewer, it.player)) it else held[it.player]?.let { swim -> Out.Swam(it.player, swim) }
        })
    }

    private fun watchingHost(game: Game, viewer: String) = viewer == game.host && !game.hostPlays

    private fun hookQuestionOpen(game: Game): Boolean {
        val round = game.room.round
        return !game.isOver && round is HookRound && round.isOpen
    }
}
