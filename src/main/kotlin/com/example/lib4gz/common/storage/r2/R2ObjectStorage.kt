package com.example.lib4gz.common.storage.r2

import com.example.lib4gz.common.storage.ObjectStorage
import com.example.lib4gz.common.storage.StorageProperties
import org.slf4j.LoggerFactory
import org.springframework.beans.factory.DisposableBean
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty
import org.springframework.stereotype.Component
import software.amazon.awssdk.auth.credentials.AwsBasicCredentials
import software.amazon.awssdk.auth.credentials.StaticCredentialsProvider
import software.amazon.awssdk.core.exception.SdkException
import software.amazon.awssdk.core.checksums.RequestChecksumCalculation
import software.amazon.awssdk.core.checksums.ResponseChecksumValidation
import software.amazon.awssdk.core.sync.RequestBody
import software.amazon.awssdk.http.urlconnection.UrlConnectionHttpClient
import software.amazon.awssdk.regions.Region
import software.amazon.awssdk.services.s3.S3Client
import software.amazon.awssdk.services.s3.S3Configuration
import software.amazon.awssdk.services.s3.model.ObjectIdentifier
import software.amazon.awssdk.services.s3.presigner.S3Presigner
import java.net.URI
import java.time.Duration

/**
 * Cloudflare R2 through its S3 API, path-style at `https://<account>.r2.cloudflarestorage.com`,
 * region `auto`.
 *
 * Checksums only where an operation requires one, and no chunked upload encoding: R2 refuses some
 * of what recent SDK versions add by default. Building the client and signing a link make no
 * network call.
 */
@Component
@ConditionalOnProperty(name = ["application.storage.provider"], havingValue = "r2")
class R2ObjectStorage(
    storage: StorageProperties,
    private val r2: R2Properties
) : ObjectStorage, DisposableBean {

    private val logger = LoggerFactory.getLogger(R2ObjectStorage::class.java)

    init {
        r2.requireConfigured()
    }

    private val endpoint = URI.create("https://${r2.accountId}.r2.cloudflarestorage.com")
    private val region = Region.of("auto")
    private val credentials =
        StaticCredentialsProvider.create(AwsBasicCredentials.create(r2.accessKeyId, r2.secretAccessKey))
    private val timeout = Duration.ofMillis(storage.timeoutMs)

    private val client: S3Client = S3Client.builder()
        .httpClient(UrlConnectionHttpClient.builder().connectionTimeout(timeout).socketTimeout(timeout).build())
        .endpointOverride(endpoint)
        .region(region)
        .credentialsProvider(credentials)
        .serviceConfiguration(
            S3Configuration.builder().pathStyleAccessEnabled(true).chunkedEncodingEnabled(false).build()
        )
        .requestChecksumCalculation(RequestChecksumCalculation.WHEN_REQUIRED)
        .responseChecksumValidation(ResponseChecksumValidation.WHEN_REQUIRED)
        .overrideConfiguration { it.apiCallTimeout(timeout) }
        .build()

    private val presigner: S3Presigner = S3Presigner.builder()
        .endpointOverride(endpoint)
        .region(region)
        .credentialsProvider(credentials)
        .serviceConfiguration(S3Configuration.builder().pathStyleAccessEnabled(true).build())
        .build()

    override val enabled = true

    override fun put(key: String, bytes: ByteArray, contentType: String) {
        try {
            client.putObject(
                { it.bucket(r2.bucket).key(key).contentType(contentType).contentLength(bytes.size.toLong()) },
                RequestBody.fromBytes(bytes)
            )
        } catch (e: SdkException) {
            logger.error("Could not store {} in R2: {}", key, e.message)
            throw StorageProperties.unavailable()
        }
    }

    /** A plain signed GET: no response overrides, the object already carries its content type. */
    override fun presignView(key: String, ttl: Duration): String =
        presigner.presignGetObject { p ->
            p.signatureDuration(ttl).getObjectRequest { it.bucket(r2.bucket).key(key) }
        }.url().toString()

    override fun delete(keys: List<String>) {
        for (batch in keys.chunked(MAX_KEYS_PER_DELETE)) {
            val failed = try {
                client.deleteObjects { req ->
                    req.bucket(r2.bucket).delete { d ->
                        d.objects(batch.map { ObjectIdentifier.builder().key(it).build() }).quiet(true)
                    }
                }.errors()
            } catch (e: SdkException) {
                logger.error("Could not delete {} objects from R2: {}", batch.size, e.message)
                throw StorageProperties.unavailable()
            }
            if (failed.isNotEmpty()) {
                logger.error(
                    "R2 did not delete {} of {} objects, first {}: {}",
                    failed.size, batch.size, failed[0].key(), failed[0].code()
                )
                throw StorageProperties.unavailable()
            }
        }
    }

    override fun destroy() {
        presigner.close()
        client.close()
    }

    private companion object {
        /** The S3 API's limit for one batch delete. */
        const val MAX_KEYS_PER_DELETE = 1000
    }
}
