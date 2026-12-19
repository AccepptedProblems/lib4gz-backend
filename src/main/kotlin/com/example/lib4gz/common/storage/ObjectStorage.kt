package com.example.lib4gz.common.storage

import java.time.Duration

/**
 * Where uploaded files live. Exactly one implementation is in the context, chosen by
 * `application.storage.provider`. Blocking.
 *
 * Only the server writes: there is no way to sign an upload, so a browser can never write to the
 * bucket. A view link is the only thing a person ever receives.
 */
interface ObjectStorage {
    /** False when no provider is set up. `put` and `delete` then throw 503. */
    val enabled: Boolean

    /** Stores [bytes] under [key] with [contentType], replacing whatever was there. */
    fun put(key: String, bytes: ByteArray, contentType: String)

    /** A link anyone holding it can read [key] through until [ttl] runs out. Makes no network call. */
    fun presignView(key: String, ttl: Duration): String

    /** Deletes every key. A key that is already gone counts as deleted. Throws when any one fails. */
    fun delete(keys: List<String>)
}
