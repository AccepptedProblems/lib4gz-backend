package com.example.lib4gz.fisher.live

import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.context.ApplicationContext
import org.springframework.test.util.ReflectionTestUtils

private const val WIRING_TEST_KEY = "BwgJCgsMDQ4PEBESExQVFhcYGRobHB0eHyAhIiMkJSYnKCkqKywtLi8wMTIzNDU2"

/**
 * The live server as production builds it, with no database: no bean replaced, none marked primary. The room and
 * sign-in tests replace the rooms, so only this test fails when a stand-in reaches the handler of the real server.
 */
@SpringBootTest(
    webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
    properties = [
        "spring.flyway.enabled=false",
        "spring.jpa.hibernate.ddl-auto=none",
        "spring.jpa.properties.hibernate.boot.allow_jdbc_metadata_access=false",
        "application.security.jwt.secret-key=$WIRING_TEST_KEY",
        "application.fisher.live.enabled=true",
    ]
)
class FisherLiveWiringTest {

    @Autowired lateinit var handler: FisherLiveHandler
    @Autowired lateinit var context: ApplicationContext

    @Test
    fun `the live handler holds the one rooms bean, the real rooms on the real store`() {
        val rooms = ReflectionTestUtils.getField(handler, "rooms")
        assertThat(rooms).isInstanceOf(LiveRooms::class.java)
        assertThat(context.getBeansOfType(FisherLiveRooms::class.java).values).containsExactly(rooms as FisherLiveRooms)
        val env = ReflectionTestUtils.getField(rooms, "env") as RoomEnv
        assertThat(env.backend).isInstanceOf(StoreBackend::class.java)
    }
}
