package com.example.lib4gz.common.storage.r2

import org.springframework.boot.context.properties.ConfigurationProperties

/** Cloudflare R2's own settings. The account id and the bucket's name are not secrets; the two keys are. */
@ConfigurationProperties("application.storage.r2")
class R2Properties(
    val accountId: String = "",
    val bucket: String = "",
    val accessKeyId: String = "",
    val secretAccessKey: String = ""
) {
    /**
     * Fails the boot naming every value that is blank (the variable, or the property for the account id and the bucket), e.g.
     * `application.storage.provider=r2 needs: application.storage.r2.bucket, R2_SECRET_ACCESS_KEY`.
     */
    fun requireConfigured() {
        val missing = listOfNotNull(
            "application.storage.r2.account-id".takeIf { accountId.isBlank() },
            "application.storage.r2.bucket".takeIf { bucket.isBlank() },
            "R2_ACCESS_KEY_ID".takeIf { accessKeyId.isBlank() },
            "R2_SECRET_ACCESS_KEY".takeIf { secretAccessKey.isBlank() },
        )
        check(missing.isEmpty()) { "application.storage.provider=r2 needs: ${missing.joinToString(", ")}" }
    }
}
