package com.example.lib4gz.race.service

import com.example.lib4gz.race.service.RaceProperties.Draw
import com.example.lib4gz.race.service.RaceProperties.Item
import java.util.Random

/** One tab's two counts towards the guarantees. */
data class DrawCounters(
    /** Draws since the last Rare or better. */
    val sinceRare: Int = 0,
    /** Draws since the last Legendary. */
    val sinceLegendary: Int = 0
)

/** One draw decided: the item, whether it is new, the gold it turned into (0 when new), and the counts after it. */
class DrawOutcome(val item: Item, val isNew: Boolean, val refund: Int, val counters: DrawCounters)

/**
 * One draw, touching no database, in the order of the plan's Decisions row "In what order is one draw
 * decided?":
 * 1. With `legendaryWithin - 1` draws since the last Legendary: a Legendary, with no roll.
 * 2. Otherwise one roll out of [Draw.CHANCE_SCALE]: under the Legendary's chance a Legendary; else under
 *    both chances together, or with `rareWithin - 1` draws since the last Rare or better, a Rare; else a Common.
 * 3. One item of that tier in [pool], each equally likely.
 * 4. Owned: its tier's refund. Not owned: granted.
 * 5. A Legendary zeroes both counts; a Rare zeroes the Rare count and adds one to the Legendary count; a
 *    Common adds one to both.
 * [random] is read once for the roll (not at all when step 1 decides) and once for the item.
 */
fun decideDraw(
    draw: Draw,
    pool: Map<Item.Tier, List<Item>>,
    counters: DrawCounters,
    owned: Set<String>,
    random: Random
): DrawOutcome {
    val tier = when {
        counters.sinceLegendary >= draw.legendaryWithin - 1 -> Item.Tier.LEGENDARY
        else -> {
            val roll = random.nextInt(Draw.CHANCE_SCALE)
            when {
                roll < draw.legendaryChance -> Item.Tier.LEGENDARY
                roll < draw.legendaryChance + draw.rareChance || counters.sinceRare >= draw.rareWithin - 1 -> Item.Tier.RARE
                else -> Item.Tier.COMMON
            }
        }
    }
    val items = pool[tier].orEmpty()
    check(items.isNotEmpty()) { "No ${tier.wire} item in this tab" }
    val item = items[random.nextInt(items.size)]
    val isNew = item.id !in owned
    val after = when (tier) {
        Item.Tier.LEGENDARY -> DrawCounters(0, 0)
        Item.Tier.RARE -> DrawCounters(0, counters.sinceLegendary + 1)
        else -> DrawCounters(counters.sinceRare + 1, counters.sinceLegendary + 1)
    }
    return DrawOutcome(item, isNew, if (isNew) 0 else draw.refund(tier), after)
}

/**
 * [count] draws in a row, each seeing the one before: an item drawn twice is new once and gold after.
 * Touches no database.
 */
fun decideDraws(
    draw: Draw,
    pool: Map<Item.Tier, List<Item>>,
    counters: DrawCounters,
    owned: Set<String>,
    count: Int,
    random: Random
): List<DrawOutcome> {
    val ownedNow = owned.toMutableSet()
    var now = counters
    return List(count) {
        decideDraw(draw, pool, now, ownedNow, random).also { outcome ->
            ownedNow += outcome.item.id
            now = outcome.counters
        }
    }
}

/**
 * How many draws until a Legendary is certain: the draw that many from now is one at the latest. 90 on
 * a fresh tab and right after a Legendary, 1 when the next draw is the guaranteed one, never below 1.
 */
fun untilLegendary(draw: Draw, counters: DrawCounters): Int = maxOf(1, draw.legendaryWithin - counters.sinceLegendary)

/**
 * How many draws until a Rare or better is certain, counted the same way: 10 on a fresh tab and right
 * after a Rare or a Legendary. Never more than [untilLegendary], since the Legendary guarantee gives a
 * Rare or better too.
 */
fun untilRare(draw: Draw, counters: DrawCounters): Int =
    minOf(maxOf(1, draw.rareWithin - counters.sinceRare), untilLegendary(draw, counters))
