package com.example.lib4gz.race.service

import com.example.lib4gz.race.service.RaceProperties.Item
import com.example.lib4gz.race.service.RaceProperties.Item.Kind
import com.example.lib4gz.race.service.RaceProperties.Item.Tier
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.util.Random

/** The settings of `application.yaml`, for tests that build [RaceProperties] by hand. */
internal val testDraw = RaceProperties.Draw(
    priceOne = 100, priceTen = 900, legendaryChance = 60, rareChance = 510, rareWithin = 10, legendaryWithin = 90,
    refundCommon = 10, refundRare = 50, refundLegendary = 150
)

/** The 31 items of the plan's tables, in the order of `application.yaml`. */
internal val testItems: List<Item> =
    listOf("chr_bolt", "chr_nova", "chr_pip", "chr_rex").map { Item(it, Kind.CHARACTER, Tier.STARTER) } +
        listOf("krt_classic", "krt_rocket", "krt_tank").map { Item(it, Kind.KART, Tier.STARTER) } +
        listOf("chr_ember", "chr_frost", "chr_luna", "chr_coral", "chr_dash", "chr_moss", "chr_blaze", "chr_tusk").map { Item(it, Kind.CHARACTER, Tier.COMMON) } +
        listOf("chr_ace", "chr_mika", "chr_orbit").map { Item(it, Kind.CHARACTER, Tier.RARE) } +
        Item("chr_bones", Kind.CHARACTER, Tier.LEGENDARY) +
        listOf("krt_sunny", "krt_mint", "krt_grape", "krt_comet", "krt_inferno", "krt_night", "krt_desert", "krt_steel").map { Item(it, Kind.KART, Tier.COMMON) } +
        listOf("krt_bumble", "krt_hotrod", "krt_tubby").map { Item(it, Kind.KART, Tier.RARE) } +
        Item("krt_boneshaker", Kind.KART, Tier.LEGENDARY)

/**
 * A random source that gives [values] in turn to every `nextInt(bound)`, and refuses a value outside
 * the bound or a call past the last. Also used by `RaceDatabaseTest`.
 */
internal class Rolls(vararg values: Int) : Random() {
    private val left = ArrayDeque(values.toList())
    val unused: Int get() = left.size

    @Synchronized
    override fun nextInt(bound: Int): Int {
        val value = left.removeFirstOrNull() ?: error("The random source was read more times than expected")
        require(value in 0 until bound) { "Roll $value is outside 0 until $bound" }
        return value
    }
}

/** A roll that gives a Common, and a pick of the first item. Repeated, an endless run of the first Common. */
private const val COMMON_ROLL = 9_999

class LuckyDrawTest {

    private val properties = RaceProperties(
        laps = 3, lapLength = 2641.0, topSpeed = 44.0, boostSeconds = 5.0, doubleMultiplier = 1.7, maxQuestions = 48,
        gold = RaceProperties.Gold(10, 5, 4000, 10000, 240, 5, java.time.ZoneId.of("Asia/Ho_Chi_Minh")),
        items = testItems, draw = testDraw
    )
    private val characters = properties.pool(Kind.CHARACTER)

    private fun one(counters: DrawCounters, owned: Set<String> = emptySet(), vararg rolls: Int) =
        decideDraw(testDraw, characters, counters, owned, Rolls(*rolls))

    @Test
    fun `a tab holds 8 Common, 3 Rare and 1 Legendary of its kind`() {
        for (kind in Kind.entries) {
            val pool = properties.pool(kind)
            assertEquals(listOf(8, 3, 1), Tier.DRAWN.map { pool.getValue(it).size })
            assertTrue(pool.values.flatten().all { it.kind == kind })
        }
    }

    @Test
    fun `one roll decides the tier at the chances' edges`() {
        assertEquals(Tier.LEGENDARY, one(DrawCounters(), emptySet(), 0, 0).item.tier)
        assertEquals(Tier.LEGENDARY, one(DrawCounters(), emptySet(), 59, 0).item.tier)
        assertEquals(Tier.RARE, one(DrawCounters(), emptySet(), 60, 0).item.tier)
        assertEquals(Tier.RARE, one(DrawCounters(), emptySet(), 569, 0).item.tier)
        assertEquals(Tier.COMMON, one(DrawCounters(), emptySet(), 570, 0).item.tier)
        assertEquals(Tier.COMMON, one(DrawCounters(), emptySet(), 9_999, 0).item.tier)
    }

    @Test
    fun `the pick within a tier is the second read of the source`() {
        assertEquals("chr_tusk", one(DrawCounters(), emptySet(), COMMON_ROLL, 7).item.id)
        assertEquals("chr_orbit", one(DrawCounters(), emptySet(), 100, 2).item.id)
    }

    @Test
    fun `the tenth draw is Rare or better, and the ninth may be Common`() {
        val ninth = one(DrawCounters(sinceRare = 8, sinceLegendary = 8), emptySet(), COMMON_ROLL, 0)
        val tenth = one(DrawCounters(sinceRare = 9, sinceLegendary = 9), emptySet(), COMMON_ROLL, 0)

        assertEquals(Tier.COMMON, ninth.item.tier)
        assertEquals(Tier.RARE, tenth.item.tier)

        // From a fresh tab, ten draws of the worst roll: nine Commons, then a Rare.
        val ten = decideDraws(testDraw, characters, DrawCounters(), emptySet(), 10, Rolls(*IntArray(20) { if (it % 2 == 0) COMMON_ROLL else 0 }))
        assertEquals(List(9) { Tier.COMMON } + Tier.RARE, ten.map { it.item.tier })
    }

    @Test
    fun `the guaranteed Rare can still roll a Legendary`() {
        assertEquals(Tier.LEGENDARY, one(DrawCounters(sinceRare = 9, sinceLegendary = 9), emptySet(), 10, 0).item.tier)
    }

    @Test
    fun `the ninetieth draw is Legendary with no roll`() {
        val rolls = Rolls(0)
        val ninetieth = decideDraw(testDraw, characters, DrawCounters(sinceRare = 3, sinceLegendary = 89), emptySet(), rolls)

        assertEquals("chr_bones", ninetieth.item.id)
        assertEquals(0, rolls.unused, "only the pick is read")
        assertEquals(Tier.COMMON, one(DrawCounters(sinceRare = 3, sinceLegendary = 88), emptySet(), COMMON_ROLL, 0).item.tier)

        // Ninety draws of the worst roll from a fresh tab: a Rare every tenth draw, and the ninetieth Legendary.
        val rollsFor90 = mutableListOf<Int>()
        repeat(89) { rollsFor90 += listOf(COMMON_ROLL, 0) }
        rollsFor90 += 0
        val ninety = decideDraws(testDraw, characters, DrawCounters(), emptySet(), 90, Rolls(*rollsFor90.toIntArray()))
        assertEquals(Tier.LEGENDARY, ninety.last().item.tier)
        assertEquals(1, ninety.count { it.item.tier == Tier.LEGENDARY })
        assertEquals((1..8).map { it * 10 - 1 }, ninety.withIndex().filter { it.value.item.tier == Tier.RARE }.map { it.index })
    }

    @Test
    fun `a Legendary zeroes both counts, a Rare the first, a Common adds one to both`() {
        assertEquals(DrawCounters(0, 0), one(DrawCounters(4, 40), emptySet(), 0, 0).counters)
        assertEquals(DrawCounters(0, 41), one(DrawCounters(4, 40), emptySet(), 100, 0).counters)
        assertEquals(DrawCounters(5, 41), one(DrawCounters(4, 40), emptySet(), COMMON_ROLL, 0).counters)
    }

    @Test
    fun `an owned result turns into its tier's gold and a new one is granted for nothing`() {
        val owned = setOf("chr_ember", "chr_ace", "chr_bones")

        val common = one(DrawCounters(), owned, COMMON_ROLL, 0)
        val rare = one(DrawCounters(), owned, 100, 0)
        val legendary = one(DrawCounters(), owned, 0, 0)
        val fresh = one(DrawCounters(), owned, COMMON_ROLL, 1)

        assertEquals(listOf(false to 10, false to 50, false to 150), listOf(common, rare, legendary).map { it.isNew to it.refund })
        assertEquals("chr_frost", fresh.item.id)
        assertTrue(fresh.isNew)
        assertEquals(0, fresh.refund)
    }

    @Test
    fun `an item drawn twice in one run is new once and gold after`() {
        val outcomes = decideDraws(testDraw, characters, DrawCounters(), emptySet(), 3, Rolls(COMMON_ROLL, 0, COMMON_ROLL, 0, COMMON_ROLL, 1))

        assertEquals(listOf("chr_ember", "chr_ember", "chr_frost"), outcomes.map { it.item.id })
        assertEquals(listOf(true, false, true), outcomes.map { it.isNew })
        assertEquals(listOf(0, 10, 0), outcomes.map { it.refund })
        assertEquals(DrawCounters(3, 3), outcomes.last().counters)
    }

    @Test
    fun `with everything owned every result is gold, and the rules roll on as usual`() {
        val everything = characters.values.flatten().map { it.id }.toSet()
        val rolls = IntArray(20) { if (it % 2 == 0) listOf(0, 100, COMMON_ROLL)[(it / 2) % 3] else 0 }

        val outcomes = decideDraws(testDraw, characters, DrawCounters(), everything, 10, Rolls(*rolls))

        assertTrue(outcomes.none { it.isNew })
        assertTrue(outcomes.all { it.refund == testDraw.refund(it.item.tier) && it.refund > 0 })
        assertEquals(Tier.LEGENDARY, outcomes[0].item.tier)
        assertEquals(Tier.RARE, outcomes[1].item.tier)
        assertEquals(Tier.COMMON, outcomes[2].item.tier)
    }

    @Test
    fun `draws until each guarantee`() {
        assertEquals(10 to 90, untilRare(testDraw, DrawCounters()) to untilLegendary(testDraw, DrawCounters()))
        // Right after a Rare that came on the 25th draw since the last Legendary.
        assertEquals(10 to 65, untilRare(testDraw, DrawCounters(0, 25)) to untilLegendary(testDraw, DrawCounters(0, 25)))
        assertEquals(1, untilRare(testDraw, DrawCounters(9, 9)))
        assertEquals(1, untilLegendary(testDraw, DrawCounters(0, 89)))
        // The Legendary guarantee comes first, and a Legendary is Rare or better.
        assertEquals(1, untilRare(testDraw, DrawCounters(3, 89)))
        assertEquals(3, untilRare(testDraw, DrawCounters(1, 87)))
        // Counts past the guarantee, as after the settings were lowered, still say the next draw.
        assertEquals(1 to 1, untilRare(testDraw, DrawCounters(30, 200)) to untilLegendary(testDraw, DrawCounters(30, 200)))
    }

    @Test
    fun `draw settings out of order, and a tab missing a tier, are refused`() {
        fun d(one: Int = 100, legendary: Int = 60, rare: Int = 510, within: Int = 10, refund: Int = 10) =
            RaceProperties.Draw(one, 900, legendary, rare, within, 90, refund, 50, 150)

        d()
        assertThrows(IllegalArgumentException::class.java) { d(one = 0) }
        assertThrows(IllegalArgumentException::class.java) { d(legendary = -1) }
        assertThrows(IllegalArgumentException::class.java) { d(rare = 9_950) }
        assertThrows(IllegalArgumentException::class.java) { d(within = 0) }
        assertThrows(IllegalArgumentException::class.java) { d(refund = -1) }
        assertEquals(listOf(100, 900, null, null), listOf(1, 10, 2, 0).map { testDraw.price(it) })

        val noKartLegendary = testItems.filterNot { it.id == "krt_boneshaker" }
        val e = assertThrows(IllegalArgumentException::class.java) {
            RaceProperties(3, 2641.0, 44.0, 5.0, 1.7, 48, properties.gold, noKartLegendary, testDraw)
        }
        assertTrue(e.message!!.contains("kart has no legendary"), e.message)
        assertFalse(properties.isStarter(Kind.CHARACTER, "chr_ember"))
    }

    @Test
    fun `prices and refunds that would mint gold or read backwards are refused at start`() {
        fun d(one: Int = 100, ten: Int = 900, common: Int = 10, rare: Int = 50, legendary: Int = 150) =
            RaceProperties.Draw(one, ten, 60, 510, 10, 90, common, rare, legendary)

        // The owner's numbers pass, a Legendary refund above the price of one included.
        d()
        // The price of ten: above 0, at most ten times the price of one.
        d(ten = 1000)
        assertThrows(IllegalArgumentException::class.java) { d(ten = 0) }
        assertThrows(IllegalArgumentException::class.java) { d(ten = 1001) }
        // Refunds: not negative, rising from Common to Legendary.
        d(common = 0)
        assertThrows(IllegalArgumentException::class.java) { d(common = -1) }
        assertThrows(IllegalArgumentException::class.java) { d(rare = 10) }
        assertThrows(IllegalArgumentException::class.java) { d(rare = 5) }
        assertThrows(IllegalArgumentException::class.java) { d(legendary = 50) }
        assertThrows(IllegalArgumentException::class.java) { d(legendary = 40) }
        // A Common's refund below a tenth of the price of ten: ten owned Commons return less than they cost.
        d(common = 89, rare = 100, legendary = 200)
        assertThrows(IllegalArgumentException::class.java) { d(common = 90, rare = 100, legendary = 200) }
        assertThrows(IllegalArgumentException::class.java) { d(ten = 500, common = 50, rare = 60, legendary = 70) }
    }
}
