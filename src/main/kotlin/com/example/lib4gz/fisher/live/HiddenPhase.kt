package com.example.lib4gz.fisher.live

import com.example.lib4gz.fisher.engine.Game
import com.example.lib4gz.fisher.engine.HookRound
import com.example.lib4gz.fisher.engine.Snapshot

/**
 * The plan's Hidden phase row, in this one place: the live path and the snapshot both ask [maySee].
 *
 * While a hook question is open, from its lead-in to its end, a player sees no other player's fish: no swim,
 * live or in a snapshot. Their own fish they always see, and so does a host who watches, every fish. Outside a
 * hook question (the lobby, a break, a net question, a reveal) everyone sees every fish. `locked` goes to its own
 * player only and needs no filter.
 */
object HiddenPhase {

    /** May [viewer] see [fish]'s swims in [game] as it stands? */
    fun maySee(game: Game, viewer: String, fish: String): Boolean =
        viewer == fish || watchingHost(game, viewer) || !hookQuestionOpen(game)

    /** [snapshot] for [viewer], with every swim they may not see dropped. */
    fun filter(game: Game, viewer: String, snapshot: Snapshot): Snapshot =
        snapshot.copy(swims = snapshot.swims.filter { maySee(game, viewer, it.player) })

    private fun watchingHost(game: Game, viewer: String) = viewer == game.host && !game.hostPlays

    private fun hookQuestionOpen(game: Game): Boolean {
        val round = game.room.round
        return !game.isOver && round is HookRound && round.isOpen
    }
}
