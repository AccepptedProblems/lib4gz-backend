package com.example.lib4gz.fisher.live

/**
 * The seam between the live connection and the rooms.
 *
 * For one connection the calls come one at a time and in order: [signedIn] once, then [received] for
 * each message, then [closed] once. [closed] comes only after [signedIn], and nothing comes after it.
 * They run on the connection layer's threads (the container's, the enrolment check's, the senders'),
 * never on a room's, under the connection's own lock: an implementation never blocks in them, and
 * never takes a lock in them that a thread holds while it waits for something. [LiveHandle.send] and
 * [LiveHandle.close] take no lock, so a room's thread may call them while holding its own.
 */
interface FisherLiveRooms {

    /** The token was good and [person] is enrolled in [LiveHandle.courseId]. */
    fun signedIn(person: LiveHandle)

    /** A message arrived: a JSON object with a known `t`, never `auth`. */
    fun received(person: LiveHandle, message: LiveProtocol.Message)

    /** The connection closed, whoever closed it. */
    fun closed(person: LiveHandle)
}

/** One signed-in connection: one person in one course's room. Safe to call from any thread, never blocks. */
interface LiveHandle {
    val userId: String
    val courseId: String

    /** The `auth` carried `choose: true`: the page can show the fish screen. Fixed at sign-in. */
    val chooses: Boolean get() = false

    /**
     * The `auth` carried `check: true`: not a person arriving but the host's page asking, after its Close room over REST,
     * that the course's room read its game row again. Joins nothing and makes no room. Fixed at sign-in.
     */
    val checks: Boolean get() = false

    /**
     * Queues [text] to be sent. False when the connection is closing, or was just dropped because its
     * queue grew past its limit.
     */
    fun send(text: String): Boolean

    /** Closes with [code] and a reason worded for people. Messages still queued are not sent. */
    fun close(code: Int, reason: String)

    /** Closes with [code] and a reason worded for people once the messages queued before it are sent. */
    fun closeWhenSent(code: Int, reason: String)
}
