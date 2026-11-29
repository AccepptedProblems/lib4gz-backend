package com.example.lib4gz.race.service

import com.example.lib4gz.race.service.RaceProperties.Item.Kind
import com.example.lib4gz.race.service.RaceProperties.Item.Tier
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import org.springframework.boot.context.properties.EnableConfigurationProperties
import org.springframework.boot.test.context.ConfigDataApplicationContextInitializer
import org.springframework.boot.test.context.runner.ApplicationContextRunner
import org.springframework.context.annotation.Configuration

/**
 * The real `application.yaml`, loaded and bound to [RaceProperties] the way the running app does it
 * (config data, then `@ConfigurationProperties` binding), with no database and no other bean. A wrong
 * tier, kind, chance or refund in that file mints or withholds gold, and the other tests use hand copies.
 * Pins the plan's two tables of items (approved 2026-11-25) and Lucky Draw's numbers.
 */
class RaceSettingsFileTest {

    @Configuration(proxyBeanMethods = false)
    @EnableConfigurationProperties(RaceProperties::class)
    class Binding

    private fun bound(): RaceProperties {
        var properties: RaceProperties? = null
        ApplicationContextRunner()
            .withInitializer(ConfigDataApplicationContextInitializer())
            .withUserConfiguration(Binding::class.java)
            .run { context ->
                assertEquals(null, context.startupFailure, "application.yaml must bind")
                properties = context.getBean(RaceProperties::class.java)
            }
        return properties!!
    }

    private val expected: Map<String, Pair<Kind, Tier>> =
        listOf("chr_bolt", "chr_nova", "chr_pip", "chr_rex").associateWith { Kind.CHARACTER to Tier.STARTER } +
            listOf("krt_classic", "krt_rocket", "krt_tank").associateWith { Kind.KART to Tier.STARTER } +
            listOf("chr_ember", "chr_frost", "chr_luna", "chr_coral", "chr_dash", "chr_moss", "chr_blaze", "chr_tusk")
                .associateWith { Kind.CHARACTER to Tier.COMMON } +
            listOf("chr_ace", "chr_mika", "chr_orbit").associateWith { Kind.CHARACTER to Tier.RARE } +
            mapOf("chr_bones" to (Kind.CHARACTER to Tier.LEGENDARY)) +
            listOf("krt_sunny", "krt_mint", "krt_grape", "krt_comet", "krt_inferno", "krt_night", "krt_desert", "krt_steel")
                .associateWith { Kind.KART to Tier.COMMON } +
            listOf("krt_bumble", "krt_hotrod", "krt_tubby").associateWith { Kind.KART to Tier.RARE } +
            mapOf("krt_boneshaker" to (Kind.KART to Tier.LEGENDARY))

    @Test
    fun `every item of the file has the kind and tier of the plan's tables, and nothing else is listed`() {
        val properties = bound()

        assertEquals(31, properties.items.size)
        assertEquals(expected, properties.items.associate { it.id to (it.kind to it.tier) })
    }

    @Test
    fun `each tab holds 8 Common, 3 Rare and 1 Legendary beside 4 or 3 starters`() {
        val properties = bound()
        fun count(kind: Kind, tier: Tier) = properties.items.count { it.kind == kind && it.tier == tier }

        assertEquals(listOf(4, 8, 3, 1), Tier.entries.map { count(Kind.CHARACTER, it) })
        assertEquals(listOf(3, 8, 3, 1), Tier.entries.map { count(Kind.KART, it) })
    }

    @Test
    fun `the draw's nine numbers are the owner's`() {
        val draw = bound().draw

        assertEquals(100 to 900, draw.priceOne to draw.priceTen)
        // Out of 10,000: 0.6% and 5.1%.
        assertEquals(60 to 510, draw.legendaryChance to draw.rareChance)
        assertEquals(10 to 90, draw.rareWithin to draw.legendaryWithin)
        assertEquals(Triple(10, 50, 150), Triple(draw.refundCommon, draw.refundRare, draw.refundLegendary))
    }
}
