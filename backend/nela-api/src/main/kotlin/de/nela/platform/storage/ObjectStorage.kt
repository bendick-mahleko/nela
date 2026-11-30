package de.nela.platform.storage

// Adapted from ERIKA de/erika/platform/storage/ObjectStorage.kt (ADR 0002): keep behaviour in step when either side changes.

import org.springframework.boot.context.properties.ConfigurationProperties
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.stereotype.Component
import software.amazon.awssdk.auth.credentials.AwsBasicCredentials
import software.amazon.awssdk.auth.credentials.StaticCredentialsProvider
import software.amazon.awssdk.core.checksums.RequestChecksumCalculation
import software.amazon.awssdk.core.checksums.ResponseChecksumValidation
import software.amazon.awssdk.core.sync.RequestBody
import software.amazon.awssdk.regions.Region
import software.amazon.awssdk.services.s3.S3Client
import software.amazon.awssdk.services.s3.model.GetObjectRequest
import software.amazon.awssdk.services.s3.model.HeadBucketRequest
import software.amazon.awssdk.services.s3.model.HeadObjectRequest
import software.amazon.awssdk.services.s3.model.NoSuchKeyException
import software.amazon.awssdk.services.s3.model.PutObjectRequest
import software.amazon.awssdk.services.s3.model.S3Exception
import java.net.URI
import java.time.Duration
import java.util.UUID

/**
 * NELA's own S3 bucket (Software Design §2, §5): separate bucket and access keys from ERIKA's.
 * Receipts and PDFs are stored under `acc/<account>/<sha256>` ([ObjectKeys]); the database holds
 * only metadata. The bucket is provisioned outside the app (infra); the app never creates or
 * deletes buckets.
 */
@ConfigurationProperties("nela.storage")
data class StorageProperties(
    /** Custom endpoint for S3-compatible providers (SeaweedFS locally, Hetzner in production). */
    val endpoint: URI?,
    val region: String = "eu-central-1",
    val bucket: String = "nela",
    val accessKey: String,
    val secretKey: String,
    /** Path-style addressing (`endpoint/bucket/key`); needed for SeaweedFS. */
    val pathStyle: Boolean = true,
    val apiCallTimeout: Duration = Duration.ofSeconds(10),
)

@Configuration(proxyBeanMethods = false)
class StorageConfiguration {
    @Bean(destroyMethod = "close")
    fun s3Client(props: StorageProperties): S3Client =
        S3Client
            .builder()
            .region(Region.of(props.region))
            .credentialsProvider(StaticCredentialsProvider.create(AwsBasicCredentials.create(props.accessKey, props.secretKey)))
            .apply { props.endpoint?.takeIf { it.toString().isNotBlank() }?.let { endpointOverride(it) } }
            .forcePathStyle(props.pathStyle)
            // Newer SDKs send CRC checksums by default, which several S3-compatible providers
            // reject. Only send them when the operation requires it.
            .requestChecksumCalculation(RequestChecksumCalculation.WHEN_REQUIRED)
            .responseChecksumValidation(ResponseChecksumValidation.WHEN_REQUIRED)
            .overrideConfiguration { it.apiCallTimeout(props.apiCallTimeout) }
            .build()
}

/** Object keys inside the NELA bucket. All account data lives below `acc/<account>/`. */
object ObjectKeys {
    private val SHA256_HEX = Regex("^[0-9a-f]{64}$")

    /** A receipt or PDF, addressed by its content hash (write-once; Software Design §5). */
    fun accountFile(
        accountId: UUID,
        sha256: String,
    ): String {
        require(SHA256_HEX.matches(sha256)) { "Not a lower-case SHA-256 hex digest" }
        return "acc/$accountId/$sha256"
    }

    /** Operational objects that belong to no account (e.g. the deploy probe). */
    fun system(name: String): String {
        require(Regex("^[A-Za-z0-9._/-]{1,200}$").matches(name) && ".." !in name) { "Invalid system object name" }
        return "system/$name"
    }
}

/** Low-level access to the NELA bucket. Feature modules build on it (receipts in Stage 5, PDFs in Stage 7). */
interface ObjectStorage {
    /** Throws if the bucket can't be reached with the configured credentials. */
    fun checkAccess()

    fun put(
        key: String,
        bytes: ByteArray,
        contentType: String,
    )

    /** Reads an object, or null if it doesn't exist. */
    fun get(key: String): ByteArray?

    /** Size of an object, or null if it doesn't exist. */
    fun size(key: String): Long?
}

@Component
class S3ObjectStorage(
    private val s3: S3Client,
    private val props: StorageProperties,
) : ObjectStorage {
    override fun checkAccess() {
        s3.headBucket(HeadBucketRequest.builder().bucket(props.bucket).build())
    }

    override fun put(
        key: String,
        bytes: ByteArray,
        contentType: String,
    ) {
        s3.putObject(
            PutObjectRequest
                .builder()
                .bucket(props.bucket)
                .key(key)
                .contentType(contentType)
                .build(),
            RequestBody.fromBytes(bytes),
        )
    }

    override fun get(key: String): ByteArray? =
        try {
            s3
                .getObjectAsBytes(
                    GetObjectRequest
                        .builder()
                        .bucket(props.bucket)
                        .key(key)
                        .build(),
                ).asByteArray()
        } catch (e: NoSuchKeyException) {
            null
        }

    override fun size(key: String): Long? =
        try {
            s3
                .headObject(
                    HeadObjectRequest
                        .builder()
                        .bucket(props.bucket)
                        .key(key)
                        .build(),
                ).contentLength()
        } catch (e: NoSuchKeyException) {
            null
        } catch (e: S3Exception) {
            if (e.statusCode() == 404) null else throw e
        }
}
