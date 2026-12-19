package com.example.lib4gz.common.storage

import org.springframework.boot.context.properties.ConfigurationProperties
import org.springframework.http.HttpStatus
import org.springframework.web.server.ResponseStatusException

/**
 * The providers `application.storage.provider` may name, so a typo such as `STORAGE_PROVIDER=r3`
 * fails at property binding, naming the property and the value.
 */
enum class StorageProvider { NONE, R2 }

/** What every provider shares. Credentials live in the provider's own block (`application.storage.r2`). */
@ConfigurationProperties("application.storage")
class StorageProperties(
    val provider: StorageProvider = StorageProvider.NONE,
    /** Longest a single storage call may take, retries included. */
    val timeoutMs: Long = 10_000
) {
    companion object {
        /** The 503 for storage that is off or failing. Its text is shown to the person. */
        fun unavailable() =
            ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "Photo uploads are not available right now.")
    }
}
