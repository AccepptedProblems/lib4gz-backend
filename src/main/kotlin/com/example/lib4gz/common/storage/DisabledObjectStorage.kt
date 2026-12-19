package com.example.lib4gz.common.storage

import org.slf4j.LoggerFactory
import org.springframework.boot.autoconfigure.condition.ConditionalOnExpression
import org.springframework.stereotype.Component
import java.time.Duration

/**
 * Storage switched off: the default, so a fresh checkout and every test run without a bucket.
 * Every call answers 503, `presignView` included, so nothing can hand out a link while it is off.
 *
 * Not `@ConditionalOnProperty`, for the reason `LoggingEmailSender` gives: `application.yaml`
 * always defines the property, and a blank `STORAGE_PROVIDER=` line must mean off.
 */
@Component
@ConditionalOnExpression(
    "'\${application.storage.provider:none}'.isBlank() or 'none'.equalsIgnoreCase('\${application.storage.provider:none}'.trim())"
)
class DisabledObjectStorage : ObjectStorage {

    init {
        LoggerFactory.getLogger(DisabledObjectStorage::class.java)
            .info("Photo storage is off. Set STORAGE_PROVIDER=r2 to switch it on.")
    }

    override val enabled = false

    override fun put(key: String, bytes: ByteArray, contentType: String) = throw StorageProperties.unavailable()

    override fun presignView(key: String, ttl: Duration): String = throw StorageProperties.unavailable()

    override fun delete(keys: List<String>) = throw StorageProperties.unavailable()
}
