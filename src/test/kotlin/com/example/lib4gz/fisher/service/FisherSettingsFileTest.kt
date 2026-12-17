package com.example.lib4gz.fisher.service

import com.example.lib4gz.fisher.engine.testRules
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.springframework.boot.context.properties.EnableConfigurationProperties
import org.springframework.boot.test.context.ConfigDataApplicationContextInitializer
import org.springframework.boot.test.context.runner.ApplicationContextRunner
import org.springframework.context.annotation.Configuration
import org.springframework.core.io.ClassPathResource

/**
 * The real `application.yaml`, bound to [FisherProperties] the way the running app does it, with no
 * database and no other bean. Pins the plan's Settings row and the engine's numbers made from it.
 */
class FisherSettingsFileTest {

    @Configuration(proxyBeanMethods = false)
    @EnableConfigurationProperties(FisherProperties::class)
    class Binding

    private fun bound(): FisherProperties {
        var properties: FisherProperties? = null
        ApplicationContextRunner()
            .withInitializer(ConfigDataApplicationContextInitializer())
            .withUserConfiguration(Binding::class.java)
            .run { context ->
                assertEquals(null, context.startupFailure, "application.yaml must bind")
                properties = context.getBean(FisherProperties::class.java)
            }
        return properties!!
    }

    @Test
    fun `every number of the Settings row has its value`() {
        val p = bound()
        assertEquals(30, p.maxRooms)
        assertEquals(30, p.maxPlayers)
        assertEquals(5000, p.leadInMs)
        assertEquals(5000, p.revealMs)
        assertEquals(10_000, p.breakMs)
        assertEquals(4000, p.startMs)
        assertEquals(300_000, p.pauseMaxMs)
        assertEquals(300_000, p.emptyEndMs)
        assertEquals(20_000, p.restartWaitMs)
        assertEquals(1_800_000, p.lobbyExpiryMs)
        assertEquals(900_000, p.gameExpiryMs)
        assertEquals(1600, p.sea.width)
        assertEquals(900, p.sea.height)
        assertEquals(600.0, p.swimSpeed)
        assertEquals(listOf(260.0 to 330.0, 620.0 to 330.0, 980.0 to 330.0, 1340.0 to 330.0), p.hooks.map { it.x to it.y })
        assertEquals(4, p.tapsPerSecond)
        assertEquals(5000, p.signInMs)
        assertEquals(50, p.maxUnsigned)
        assertEquals(15_000, p.silentMs)
        assertEquals(4096, p.maxMessageBytes)
        assertEquals(listOf("tangerine", "clown", "puffer", "angel", "tang", "betta", "koi", "guppy"), p.looks)
    }

    @Test
    fun `the engine's rules made from the file are the plan's Fixed numbers, the Slots formula included`() {
        assertEquals(testRules, bound().rules)
    }

    @Test
    fun `the live switch and address come from the two environment variables, off and blank by default`() {
        // The values bound here depend on the shell and on a local .env, so the file's text is pinned.
        val yaml = ClassPathResource("application.yaml").inputStream.bufferedReader().readText()
        assertTrue(yaml.contains("enabled: \${FISHER_LIVE_ENABLED:false}"), "live.enabled")
        assertTrue(yaml.contains("url: \${FISHER_LIVE_URL:}"), "live.url")
    }

    @Test
    fun `the live address is the live copy's url plus the course's live path`() {
        val p = fisherProperties("wss://live.example/")
        assertEquals("wss://live.example/api/v1/courses/crs_1/games/tangerine-fisher/live", p.liveAddress("crs_1"))
        assertTrue(p.liveSwitchedOn)
        assertTrue(!fisherProperties(" ").liveSwitchedOn)
    }
}
