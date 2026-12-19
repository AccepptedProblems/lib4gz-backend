package com.example.lib4gz.common.storage

import com.example.lib4gz.common.storage.r2.R2ObjectStorage
import com.example.lib4gz.common.storage.r2.R2Properties
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.Test
import org.springframework.boot.context.properties.EnableConfigurationProperties
import org.springframework.boot.test.context.runner.ApplicationContextRunner
import org.springframework.context.annotation.Import
import org.springframework.http.HttpStatus
import org.springframework.web.server.ResponseStatusException
import java.net.URI
import java.time.Duration

/**
 * No test here reaches the network: the R2 storage is built with dummy values and only signs links,
 * which is local work.
 */
class ObjectStorageTest {

    private val r2Values = arrayOf(
        "application.storage.r2.account-id=acc0123456789",
        "application.storage.r2.bucket=lib4gz-photos",
        "application.storage.r2.access-key-id=dummy-key-id",
        "application.storage.r2.secret-access-key=dummy-secret",
    )

    private val runner = ApplicationContextRunner()
        .withUserConfiguration(StorageProvidersConfig::class.java)

    private fun r2Storage() = R2ObjectStorage(
        StorageProperties(provider = StorageProvider.R2),
        R2Properties(
            accountId = "acc0123456789",
            bucket = "lib4gz-photos",
            accessKeyId = "dummy-key-id",
            secretAccessKey = "dummy-secret"
        )
    )

    @Test
    fun `a view link names the account's host, the bucket and the key, and lasts 6 hours`() {
        val storage = r2Storage()
        try {
            val url = URI.create(storage.presignView("submissions/sub_1/att_1.jpg", Duration.ofHours(6)))

            assertThat(url.scheme).isEqualTo("https")
            assertThat(url.host).isEqualTo("acc0123456789.r2.cloudflarestorage.com")
            assertThat(url.path).isEqualTo("/lib4gz-photos/submissions/sub_1/att_1.jpg")
            val query = url.query.split("&").associate { it.substringBefore("=") to it.substringAfter("=") }
            assertThat(query["X-Amz-Expires"]).isEqualTo("21600")
            assertThat(query["X-Amz-SignedHeaders"]).isEqualTo("host")
            assertThat(query).containsKey("X-Amz-Signature")
            // A plain read: nothing that changes how the object is served.
            assertThat(query.keys.filter { it.startsWith("response-") }).isEmpty()
        } finally {
            storage.destroy()
        }
    }

    @Test
    fun `the interface can store, sign a view and delete, and nothing else, so it cannot sign an upload`() {
        val methods = ObjectStorage::class.java.declaredMethods.map { it.name }.toSet()
        assertThat(methods).containsExactlyInAnyOrder("getEnabled", "put", "presignView", "delete")
    }

    @Test
    fun `the R2 storage has no public method beyond the interface that signs anything`() {
        val signing = R2ObjectStorage::class.java.methods.map { it.name }.filter { it.contains("presign", ignoreCase = true) }
        assertThat(signing).containsExactly("presignView")
    }

    @Test
    fun `storage off answers 503 with the sentence for people`() {
        val storage = DisabledObjectStorage()
        assertThat(storage.enabled).isFalse()

        listOf<() -> Unit>(
            { storage.put("k", byteArrayOf(1), "image/jpeg") },
            { storage.delete(listOf("k")) },
            { storage.presignView("k", Duration.ofHours(6)) },
        ).forEach { call ->
            assertThatThrownBy { call() }
                .isInstanceOfSatisfying(ResponseStatusException::class.java) {
                    assertThat(it.statusCode).isEqualTo(HttpStatus.SERVICE_UNAVAILABLE)
                    assertThat(it.reason).isEqualTo("Photo uploads are not available right now.")
                }
        }
    }

    @Test
    fun `an unset provider is storage off, so a fresh checkout and every test boot without a bucket`() {
        runner.run { context ->
            assertThat(context).hasSingleBean(ObjectStorage::class.java)
            assertThat(context).hasSingleBean(DisabledObjectStorage::class.java)
            assertThat(context.getBean(ObjectStorage::class.java).enabled).isFalse()
        }
    }

    @Test
    fun `a blank or none provider is storage off too`() {
        listOf("", "none", "NONE").forEach { value ->
            runner.withPropertyValues("application.storage.provider=$value").run { context ->
                assertThat(context).hasSingleBean(ObjectStorage::class.java)
                assertThat(context).hasSingleBean(DisabledObjectStorage::class.java)
            }
        }
    }

    @Test
    fun `provider r2 with its values puts the R2 storage in the context and nothing else`() {
        runner.withPropertyValues("application.storage.provider=r2", *r2Values).run { context ->
            assertThat(context).hasSingleBean(ObjectStorage::class.java)
            assertThat(context).hasSingleBean(R2ObjectStorage::class.java)
            assertThat(context.getBean(ObjectStorage::class.java).enabled).isTrue()
        }
    }

    @Test
    fun `provider r2 with values missing fails the boot naming each missing variable`() {
        runner.withPropertyValues(
            "application.storage.provider=r2",
            "application.storage.r2.account-id=acc0123456789",
            "application.storage.r2.access-key-id=dummy-key-id",
        ).run { context ->
            assertThat(context).hasFailed()
            assertThat(context.startupFailure)
                .hasStackTraceContaining("application.storage.provider=r2 needs: application.storage.r2.bucket, R2_SECRET_ACCESS_KEY")
        }
    }

    @Test
    fun `a misspelt provider fails the boot at binding, naming the property and the value`() {
        runner.withPropertyValues("application.storage.provider=r3").run { context ->
            assertThat(context).hasFailed()
            assertThat(context.startupFailure)
                .hasStackTraceContaining("application.storage.provider")
                .hasStackTraceContaining("r3")
        }
    }

    @EnableConfigurationProperties(StorageProperties::class, R2Properties::class)
    @Import(DisabledObjectStorage::class, R2ObjectStorage::class)
    class StorageProvidersConfig
}
