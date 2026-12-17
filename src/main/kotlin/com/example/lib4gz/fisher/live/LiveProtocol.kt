package com.example.lib4gz.fisher.live

import com.fasterxml.jackson.core.JsonParser
import com.fasterxml.jackson.databind.DeserializationFeature
import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.databind.node.ObjectNode

/** The plan's Live messages: every message name and close code of the live connection, in this one place. */
object LiveProtocol {

    /**
     * Message names from the browser. `auth` carries `token`, and may carry `choose`, a boolean (any other type is
     * not understood): true from a page that can show the fish screen, which a new person of a running game is
     * then asked to pass with `choose` before joining.
     */
    const val AUTH = "auth"
    const val LOOK = "look"
    const val MODE = "mode"
    const val START = "start"
    const val PAUSE = "pause"
    const val RESUME = "resume"
    const val END = "end"
    const val TAP = "tap"
    const val ANSWER = "answer"
    const val PING = "ping"
    /** The fish picked on the fish screen, after `choose`: `look`, a string. */
    const val ENTER = "enter"

    /** Message names from the server. Their fields are built in `LiveMessages` alone. */
    const val JOINED = "joined"
    const val ROSTER = "roster"
    const val QUESTION = "question"
    const val SWIM = "swim"
    const val LOCKED = "locked"
    const val REFUSAL = "refused"    // the message; [REFUSED] is the close code
    const val COUNT = "count"
    const val CLOCK = "clock"
    const val REVEAL = "reveal"
    const val BREAK = "break"
    const val PAUSED = "paused"
    const val RESUMED = "resumed"
    const val ENDED = "ended"
    const val PONG = "pong"
    /** In place of `joined`, to a new person of a running game whose `auth` asked for it: pick a fish, then `enter`. */
    const val CHOOSE = "choose"

    /** Every `t` a browser may send. Anything else is not understood (4008). */
    val FROM_BROWSER: Set<String> = setOf(AUTH, LOOK, MODE, START, PAUSE, RESUME, END, TAP, ANSWER, PING, ENTER)

    /**
     * Frames one connection may send in one second, parts of a message and pings included; one more closes
     * it with [NOT_UNDERSTOOD]. A player sends at most 4 taps a second (the browser holds to the engine's
     * limit), a ping now and then and one answer.
     */
    const val MAX_FRAMES_PER_SECOND = 30

    /**
     * `look` and `mode` messages a room takes from one person in one second; the extra ones are dropped with no
     * answer, the connection stays. Each one taken sends a roster to everyone and asks for a save.
     */
    const val LOOKS_PER_SECOND = 2

    /** The plan's close codes. */
    const val SIGN_IN_FAILED = 4001
    const val TAKEN_OVER = 4002
    const val ROOM_CLOSED = 4003
    const val REFUSED = 4004
    const val NOT_UNDERSTOOD = 4008

    /**
     * The reason of the [ROOM_CLOSED] close when a room stops because its save was refused and the game's row says
     * its host closed it over REST. The web app compares a 4003's reason with exactly this sentence; a close frame's
     * reason holds at most 123 bytes.
     */
    const val HOST_CLOSED = "The host closed the room."

    /**
     * The close of a check connection (`auth` with `check: true`) once the course's room has read its row, or at once
     * when the course has no room here. Only a check connection gets it; the page that sent it reads nothing from it.
     */
    const val CHECKED = 1000

    /** Codes outside the plan's table, which the browser treats as "reconnect with back-off". */
    const val SILENT = 1001          // going away: nothing heard for silent-ms, or a send that could not get through
    const val SERVER_ERROR = 1011
    const val TRY_LATER = 1013       // too many connections not yet signed in, found after the handshake

    /** One parsed message: an object whose `t` is in [FROM_BROWSER]. */
    class Message(val t: String, val body: ObjectNode)

    // Strict: `{"t":"ping"} junk` and `{"t":"auth","t":"ping"}` are not understood.
    private val reader = ObjectMapper()
        .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
        .enable(JsonParser.Feature.STRICT_DUPLICATE_DETECTION)

    private val writer = ObjectMapper()

    /** The message in [text], or null when it is not a JSON object with a known `t`. */
    fun parse(text: String): Message? {
        val node: JsonNode = try {
            reader.readTree(text)
        } catch (e: Exception) {
            return null
        } ?: return null
        if (node !is ObjectNode) return null
        val t = node.get("t")?.takeIf { it.isTextual }?.asText() ?: return null
        return if (t in FROM_BROWSER) Message(t, node) else null
    }

    /** `{ "t": name, ...fields }` as text. */
    fun message(t: String, fields: Map<String, Any?> = emptyMap()): String =
        writer.writeValueAsString(linkedMapOf<String, Any?>("t" to t).apply { putAll(fields) })
}
