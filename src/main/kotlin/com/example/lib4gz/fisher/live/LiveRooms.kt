package com.example.lib4gz.fisher.live

import com.example.lib4gz.fisher.engine.Point
import com.example.lib4gz.fisher.engine.Rules
import com.example.lib4gz.fisher.engine.Target
import com.fasterxml.jackson.databind.node.ObjectNode
import org.springframework.beans.factory.DisposableBean
import java.security.SecureRandom
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.ThreadFactory
import java.util.concurrent.atomic.AtomicInteger

/**
 * The live server's rooms, one per course with someone connected or a game running, behind the
 * [FisherLiveRooms] seam. A connection goes to its course's room at sign-in and stays with that room until
 * it closes. Here, on the connection layer's threads, a message's shape is checked (4008 when wrong) and its
 * receive time read; everything else happens on the room's thread.
 *
 * Threads: [ROOM_THREADS] run every room's work, a room holding one only while it has work; [BLOCKING_THREADS]
 * make the database reads and [SAVE_THREADS] the saves; one timer posts every wake and every pause between
 * save tries.
 */
class LiveRooms(
    rules: Rules,
    backend: LiveBackend,
    private val clock: LiveClock,
    saveRetryMs: List<Long> = SAVE_RETRY_MS,
    graceMs: Long = GRACE_MS,
    checkWaitMs: Long = CHECK_WAIT_MS
) : FisherLiveRooms, DisposableBean {

    private val rooms = ConcurrentHashMap<String, LiveRoom>()
    private val assigned = ConcurrentHashMap<LiveHandle, LiveRoom>()
    private val roomThreads = Executors.newFixedThreadPool(ROOM_THREADS, daemon("fisher-live-room"))
    private val blocking = Executors.newFixedThreadPool(BLOCKING_THREADS, daemon("fisher-live-db"))
    private val saves = Executors.newFixedThreadPool(SAVE_THREADS, daemon("fisher-live-save"))
    private val timer = ScheduledThreadPoolExecutor(1, daemon("fisher-live-timer")).apply {
        removeOnCancelPolicy = true
        executeExistingDelayedTasksAfterShutdownPolicy = false
    }
    private val env = RoomEnv(
        rules, backend, clock, SecureRandom(), roomThreads, blocking, saves, timer, saveRetryMs, graceMs, checkWaitMs,
        retire = { room -> rooms.remove(room.courseId, room) }
    )

    override fun signedIn(person: LiveHandle) {
        // A check joins nothing and makes no room: the course's room in memory, if any, reads its row and closes it.
        if (person.checks) {
            val room = rooms[person.courseId] ?: return person.close(LiveProtocol.CHECKED, CHECKED)
            room.check(person)
            return
        }
        // Inside compute, so a room cannot leave the registry between being found and being told.
        rooms.compute(person.courseId) { courseId, room ->
            (room ?: LiveRoom(courseId, env)).also {
                assigned[person] = it
                it.connected(person)
            }
        }
    }

    override fun received(person: LiveHandle, message: LiveProtocol.Message) {
        val at = clock.now()
        val room = assigned[person] ?: return
        val command = command(message) ?: return person.close(LiveProtocol.NOT_UNDERSTOOD, NOT_UNDERSTOOD)
        room.received(person, command, at)
    }

    override fun closed(person: LiveHandle) {
        // Told first, then forgotten: once [connectionsOf] drops, the room has the close queued.
        assigned[person]?.closed(person)
        assigned.remove(person)
    }

    /** Rooms in memory. */
    fun roomCount(): Int = rooms.size

    fun hasRoom(courseId: String): Boolean = rooms.containsKey(courseId)

    /** Connections held by [courseId]'s rooms whose close has not reached the room yet. */
    fun connectionsOf(courseId: String): Int = assigned.keys.count { it.courseId == courseId }

    override fun destroy() {
        timer.shutdownNow()
        roomThreads.shutdownNow()
        blocking.shutdownNow()
        saves.shutdownNow()
    }

    companion object {
        const val ROOM_THREADS = 2
        const val BLOCKING_THREADS = 8
        const val SAVE_THREADS = 4

        /** The pauses before each new try of a failed END or CLOSE save; then the room gives up and logs it. */
        val SAVE_RETRY_MS = listOf(500L, 1_000L, 2_000L, 4_000L, 8_000L)

        /** How long a room whose game is over waits for its last connections to close. */
        const val GRACE_MS = 10_000L

        /** How long arrivals wait for a check of the row; past it they join unread until that check answers. */
        const val CHECK_WAIT_MS = 2_000L

        private const val NOT_UNDERSTOOD = "A message was too large or not understood."
        internal const val CHECKED = "Checked."

        /**
         * The shapes the engine does not check: `tap` a finite `x` and `y` or an integer `hook`, `answer` a
         * string `text`, `look` a string `id`, `mode` a boolean `plays`, `enter` a string `look`. Null when wrong.
         */
        fun command(message: LiveProtocol.Message): Command? {
            val body = message.body
            return when (message.t) {
                LiveProtocol.PING -> Command.Ping
                LiveProtocol.LOOK -> body.get("id")?.takeIf { it.isTextual }?.let { Command.Look(it.asText()) }
                LiveProtocol.MODE -> body.get("plays")?.takeIf { it.isBoolean }?.let { Command.Mode(it.booleanValue()) }
                LiveProtocol.START -> Command.Start
                LiveProtocol.PAUSE -> Command.Pause
                LiveProtocol.RESUME -> Command.Resume
                LiveProtocol.END -> Command.End
                LiveProtocol.TAP -> tap(body)?.let { Command.Tap(it) }
                LiveProtocol.ANSWER -> body.get("text")?.takeIf { it.isTextual }?.let { Command.Answer(it.asText()) }
                LiveProtocol.ENTER -> body.get("look")?.takeIf { it.isTextual }?.let { Command.Enter(it.asText()) }
                else -> null
            }
        }

        private fun tap(body: ObjectNode): Target? {
            val hook = body.get("hook")
            if (hook != null) return if (hook.isIntegralNumber && hook.canConvertToInt()) Target.Hook(hook.intValue()) else null
            val x = body.get("x")?.takeIf { it.isNumber }?.doubleValue() ?: return null
            val y = body.get("y")?.takeIf { it.isNumber }?.doubleValue() ?: return null
            return if (x.isFinite() && y.isFinite()) Target.Spot(Point(x, y)) else null
        }

        private fun daemon(name: String): ThreadFactory {
            val count = AtomicInteger()
            return ThreadFactory { task -> Thread(task, "$name-${count.incrementAndGet()}").apply { isDaemon = true } }
        }
    }
}
