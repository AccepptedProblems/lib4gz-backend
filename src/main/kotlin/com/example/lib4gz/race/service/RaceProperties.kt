package com.example.lib4gz.race.service

import org.springframework.boot.context.properties.ConfigurationProperties
import java.time.Instant
import java.time.ZoneId

/**
 * `application.race`: the numbers behind the finish-time floor, copied from the game's constants
 * in the frontend, the most questions one race may deal, the gold a race pays, every driver and kart,
 * and Lucky Draw.
 */
@ConfigurationProperties("application.race")
class RaceProperties(
    val laps: Int,
    /** Units per lap. */
    val lapLength: Double,
    /** Units per second with no boost. */
    val topSpeed: Double,
    val boostSeconds: Double,
    /** A Double Boost's speed multiplier, the fastest the kart goes. */
    val doubleMultiplier: Double,
    val maxQuestions: Int,
    val gold: Gold,
    /** Every driver and kart the game knows, by the id in the game's catalogue. */
    val items: List<Item> = emptyList(),
    val draw: Draw
) {
    init {
        require(laps > 0 && lapLength > 0 && topSpeed > 0 && boostSeconds >= 0 && maxQuestions > 0) {
            "application.race: laps, lap-length, top-speed and max-questions must be above zero, boost-seconds not below"
        }
        require(doubleMultiplier >= 1) { "application.race.double-multiplier must be at least 1" }
        require(items.all { it.id.isNotBlank() } && items.map { it.id }.toSet().size == items.size) {
            "application.race.items: every id must be set and appear once"
        }
        for (kind in Item.Kind.entries) {
            for (tier in Item.Tier.DRAWN) {
                require(items.any { it.kind == kind && it.tier == tier }) {
                    "application.race.items: every kind needs at least one item of every drawn tier; ${kind.wire} has no ${tier.wire}"
                }
            }
        }
    }

    private val byId: Map<String, Item> = items.associateBy { it.id }

    /** The item with [id], or null when the game knows no such id. */
    fun item(id: String): Item? = byId[id]

    /** True when [id] is a starter of [kind]: owned by everyone in every course. */
    fun isStarter(kind: Item.Kind, id: String): Boolean = byId[id]?.let { it.kind == kind && it.tier == Item.Tier.STARTER } == true

    /** The ids of every starter, both kinds. */
    val starterIds: List<String> = items.filter { it.tier == Item.Tier.STARTER }.map { it.id }

    /** The drawn items of [kind] by tier, in settings order: what one tab of Lucky Draw holds. */
    fun pool(kind: Item.Kind): Map<Item.Tier, List<Item>> =
        Item.Tier.DRAWN.associateWith { tier -> items.filter { it.kind == kind && it.tier == tier } }

    /** `application.race.items[]`: one driver or kart. The game's catalogue holds its drawing under the same id. */
    class Item(val id: String, val kind: Kind, val tier: Tier) {
        enum class Kind {
            CHARACTER, KART;

            /** The word in the settings and in the calls. */
            val wire: String get() = name.lowercase()

            companion object {
                fun fromWire(word: String?): Kind? = entries.firstOrNull { it.wire == word }
            }
        }

        /** A starter is owned by everyone and never drawn; the other three are what Lucky Draw gives. */
        enum class Tier {
            STARTER, COMMON, RARE, LEGENDARY;

            /** The word in the settings and in the calls. */
            val wire: String get() = name.lowercase()

            companion object {
                val DRAWN = listOf(COMMON, RARE, LEGENDARY)
            }
        }
    }

    /**
     * `application.race.draw`: Lucky Draw's prices, chances, guarantees and refunds. A chance is out of
     * [CHANCE_SCALE] (10,000), so 0.6% is 60.
     */
    class Draw(
        /** Gold for one draw. */
        val priceOne: Int,
        /** Gold for ten draws at once. */
        val priceTen: Int,
        /** A Legendary's chance in one roll, out of 10,000. */
        val legendaryChance: Int,
        /** A Rare's chance in one roll, out of 10,000, on top of the Legendary's. */
        val rareChance: Int,
        /** A Rare or better at the latest on this draw since the last Rare or better. */
        val rareWithin: Int,
        /** A Legendary at the latest on this draw since the last Legendary. */
        val legendaryWithin: Int,
        /** Gold a draw of an owned item turns into, by its tier. */
        val refundCommon: Int,
        val refundRare: Int,
        val refundLegendary: Int
    ) {
        init {
            require(priceOne > 0 && priceTen > 0) { "application.race.draw: price-one and price-ten must be above zero" }
            require(priceTen <= 10 * priceOne) { "application.race.draw: price-ten must be at most ten times price-one" }
            require(legendaryChance >= 0 && rareChance >= 0 && legendaryChance + rareChance <= CHANCE_SCALE) {
                "application.race.draw: legendary-chance and rare-chance must not be below 0 and add up to at most $CHANCE_SCALE"
            }
            require(rareWithin >= 1 && legendaryWithin >= 1) { "application.race.draw: rare-within and legendary-within must be at least 1" }
            require(refundCommon >= 0 && refundRare >= 0 && refundLegendary >= 0) { "application.race.draw: refunds must not be below 0" }
            require(refundCommon < refundRare && refundRare < refundLegendary) {
                "application.race.draw: refunds must rise from refund-common to refund-rare to refund-legendary"
            }
            // Ten Commons already owned must return less than the ten-draw cost, or drawing mints gold.
            require(refundCommon * 10 < priceTen) { "application.race.draw: refund-common must be below a tenth of price-ten" }
        }

        /** The price of [count] draws at once, or null when [count] is not one the draw sells. */
        fun price(count: Int): Int? = when (count) {
            1 -> priceOne
            10 -> priceTen
            else -> null
        }

        fun refund(tier: Item.Tier): Int = when (tier) {
            Item.Tier.COMMON -> refundCommon
            Item.Tier.RARE -> refundRare
            Item.Tier.LEGENDARY -> refundLegendary
            Item.Tier.STARTER -> error("A starter is never drawn")
        }

        companion object {
            const val CHANCE_SCALE = 10_000
        }
    }

    /**
     * The fastest finish [correct] right answers allow, in ms: the no-boost time less what one
     * Double Boost saves per right answer, and never under the no-boost time at Double Boost speed
     * the whole way.
     */
    fun floorMs(correct: Int): Double {
        val noBoost = lapLength * laps / topSpeed
        val savedPerBoost = boostSeconds * (doubleMultiplier - 1)
        return maxOf(noBoost - correct * savedPerBoost, noBoost / doubleMultiplier) * 1000
    }

    /** `application.race.gold`: what a right answer pays, and the limits on what a finish pays. */
    class Gold(
        /** Gold for a right answer at or under [fullPayMs]. */
        val max: Int,
        /** Gold for a right answer at the end of the countdown. */
        val min: Int,
        val fullPayMs: Int,
        /** The game's question countdown, in ms. */
        val countdownMs: Int,
        /** The most one finish pays, whatever the race holds. */
        val maxPerRace: Int,
        /** Finished races per person, per course, per day that pay. */
        val paidRacesPerDay: Int,
        /** Where the day turns over at midnight. */
        val zone: ZoneId
    ) {
        init {
            require(min in 0..max) { "application.race.gold: min must be between 0 and max" }
            require(fullPayMs in 0 until countdownMs) { "application.race.gold: full-pay-ms must be at least 0 and under countdown-ms" }
            require(maxPerRace >= 0 && paidRacesPerDay >= 0) { "application.race.gold: max-per-race and paid-races-per-day must not be below 0" }
        }

        /**
         * The gold a right answer pays after [elapsedMs]: [max] up to [fullPayMs], then a straight line
         * down to [min] at [countdownMs], rounded to the nearest whole number, halves up. Missing,
         * negative or past the countdown pays [min].
         */
        fun forAnswer(elapsedMs: Int?): Int {
            if (elapsedMs == null || elapsedMs < 0 || elapsedMs > countdownMs) return min
            if (elapsedMs <= fullPayMs) return max
            // gold = max - (max - min) * (elapsed - fullPay) / span, in whole numbers: gold * span = x.
            val span = (countdownMs - fullPayMs).toLong()
            val x = max * span - (max - min).toLong() * (elapsedMs - fullPayMs)
            return ((2 * x + span) / (2 * span)).toInt()
        }

        /** Today's midnight in [zone], as epoch ms, for the moment [nowMs]. */
        fun dayStartMs(nowMs: Long): Long =
            Instant.ofEpochMilli(nowMs).atZone(zone).toLocalDate().atStartOfDay(zone).toInstant().toEpochMilli()
    }
}
