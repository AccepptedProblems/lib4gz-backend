package com.example.lib4gz.race.model.payload

import com.fasterxml.jackson.databind.ObjectMapper
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.autoconfigure.json.JsonTest

/**
 * The finish reply through the application's own ObjectMapper: the game reads the key by question
 * number, so a withheld entry must stay in the list as null, never be dropped.
 */
@JsonTest
class RaceResultResponseJsonTest {

    @Autowired private lateinit var objectMapper: ObjectMapper

    @Test
    fun `the finish reply keeps every null entry and the deck's length`() {
        val reply = RaceResultResponse(
            id = "rrs_1", userId = "usr_1", courseId = "crs_1", moduleId = null, finishMs = 190_000,
            correctCount = 3, wrongCount = 2, seed = 9, createdAt = 1, answerKey = listOf(null, 2, null, 0, null),
            gold = 0, goldLimitReached = true
        )

        val json = objectMapper.readTree(objectMapper.writeValueAsString(reply))

        assertEquals("[null,2,null,0,null]", json["answerKey"].toString())
        assertTrue(json.has("moduleId") && json["moduleId"].isNull, "a null field is sent as null, not dropped")
    }

    private val fresh = WalletDraws(DrawGuarantees(10, 90), DrawGuarantees(1, 81))

    @Test
    fun `the wallet reply sends a missing look as null and a saved one as its two ids`() {
        val none = objectMapper.writeValueAsString(WalletResponse(gold = 0, look = null, owned = listOf("chr_bolt"), draws = fresh))
        val saved = objectMapper.writeValueAsString(
            WalletResponse(gold = 135, look = RaceLook("chr_nova", "krt_tank"), owned = listOf("chr_bolt", "krt_tubby"), draws = fresh)
        )

        val draws = """"draws":{"character":{"untilRare":10,"untilLegendary":90},"kart":{"untilRare":1,"untilLegendary":81}}"""
        assertEquals("""{"gold":0,"look":null,"owned":["chr_bolt"],$draws}""", none)
        assertEquals("""{"gold":135,"look":{"characterId":"chr_nova","kartId":"krt_tank"},"owned":["chr_bolt","krt_tubby"],$draws}""", saved)
    }

    @Test
    fun `the draw reply carries isNew under that name`() {
        val reply = DrawResponse(
            results = listOf(DrawResult("krt_tubby", "rare", isNew = true, refund = 0), DrawResult("krt_mint", "common", isNew = false, refund = 10)),
            gold = 1210, untilRare = 10, untilLegendary = 88
        )

        assertEquals(
            """{"results":[{"itemId":"krt_tubby","tier":"rare","isNew":true,"refund":0},""" +
                """{"itemId":"krt_mint","tier":"common","isNew":false,"refund":10}],"gold":1210,"untilRare":10,"untilLegendary":88}""",
            objectMapper.writeValueAsString(reply)
        )
    }
}
