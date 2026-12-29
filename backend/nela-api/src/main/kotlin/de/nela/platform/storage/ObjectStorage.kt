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
import software.amazon.awssdk.services.s3.S3Configuration
import software.amazon.awssdk.services.s3.model.DeleteObjectRequest
import software.amazon.awssdk.services.s3.model.GetObjectRequest
import software.amazon.awssdk.services.s3.model.HeadBucketRequest
import software.amazon.awssdk.services.s3.model.HeadObjectRequest
import software.amazon.awssdk.services.s3.model.ListObjectVersionsRequest
import software.amazon.awssdk.services.s3.model.ListObjectsV2Request
import software.amazon.awssdk.services.s3.model.NoSuchKeyException
import software.amazon.awssdk.services.s3.model.PutObjectRequest
import software.amazon.awssdk.services.s3.model.S3Exception
import software.amazon.awssdk.services.s3.presigner.S3Presigner
import software.amazon.awssdk.services.s3.presigner.model.GetObjectPresignRequest
import software.amazon.awssdk.services.s3.presigner.model.PutObjectPresignRequest
import java.net.URI
import java.nio.file.Path
import java.time.Duration
import java.time.Instant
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
    /** Endpoint the browser uses for pre-signed links, if it differs from [endpoint] (e.g. localhost vs. the compose name). */
    val publicEndpoint: URI? = null,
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

    @Bean(destroyMethod = "close")
    fun s3Presigner(props: StorageProperties): S3Presigner =
        S3Presigner
            .builder()
            .region(Region.of(props.region))
            .credentialsProvider(StaticCredentialsProvider.create(AwsBasicCredentials.create(props.accessKey, props.secretKey)))
            .apply {
                (props.publicEndpoint ?: props.endpoint)?.takeIf { it.toString().isNotBlank() }?.let { endpointOverride(it) }
            }.serviceConfiguration(S3Configuration.builder().pathStyleAccessEnabled(props.pathStyle).build())
            .build()
}

/** A pre-signed PUT the browser sends the file with; [headers] must be sent exactly as signed. */
data class PresignedUpload(
    val url: String,
    val headers: Map<String, String>,
    val expiresAt: Instant,
)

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

    /**
     * Quarantine for a browser upload before the virus scan (Stage 5). Nothing reads it except the
     * scanning job, which deletes it; a lifecycle rule removes leftovers after a day.
     */
    fun upload(
        accountId: UUID,
        id: UUID,
    ): String = "upload/$accountId/$id"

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

    /** Stores a file from disk without reading it into memory (large archives). */
    fun putFile(
        key: String,
        file: Path,
        contentType: String,
    )

    /** Reads an object, or null if it doesn't exist. */
    fun get(key: String): ByteArray?

    /** Size of an object, or null if it doesn't exist. */
    fun size(key: String): Long?

    /** Deletes an object; no error if it doesn't exist. */
    fun delete(key: String)

    /**
     * Deletes every object whose key starts with [prefix] (account deletion, AC-03), including the older
     * versions a versioned bucket keeps for 30 days, so nothing of a deleted account stays recoverable.
     * Returns how many keys were removed.
     */
    fun deletePrefix(prefix: String): Int

    /** A link the browser can PUT exactly [size] bytes of [contentType] to, valid for [validFor]. */
    fun presignUpload(
        key: String,
        contentType: String,
        size: Long,
        validFor: Duration,
    ): PresignedUpload

    /** A short-lived link to download an object under [fileName]. */
    fun presignDownload(
        key: String,
        fileName: String,
        contentType: String,
        validFor: Duration,
    ): String
}

@Component
class S3ObjectStorage(
    private val s3: S3Client,
    private val presigner: S3Presigner,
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

    override fun putFile(
        key: String,
        file: Path,
        contentType: String,
    ) {
        s3.putObject(
            PutObjectRequest
                .builder()
                .bucket(props.bucket)
                .key(key)
                .contentType(contentType)
                .build(),
            RequestBody.fromFile(file),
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

    override fun delete(key: String) {
        s3.deleteObject(
            DeleteObjectRequest
                .builder()
                .bucket(props.bucket)
                .key(key)
                .build(),
        )
    }

    override fun deletePrefix(prefix: String): Int {
        require(prefix.endsWith("/") && prefix.count { it == '/' } >= 2) { "Refusing to delete a broad prefix" }
        val keys = HashSet<String>()
        purgeVersions(prefix, keys)
        // Whatever the version listing didn't cover (an unversioned store without that call).
        s3
            .listObjectsV2Paginator(
                ListObjectsV2Request
                    .builder()
                    .bucket(props.bucket)
                    .prefix(prefix)
                    .build(),
            ).contents()
            .forEach {
                delete(it.key())
                keys += it.key()
            }
        return keys.size
    }

    /** Deletes every version and delete marker under [prefix] for good; a store without versioning is skipped. */
    private fun purgeVersions(
        prefix: String,
        keys: MutableSet<String>,
    ) {
        val pages =
            try {
                s3
                    .listObjectVersionsPaginator(
                        ListObjectVersionsRequest
                            .builder()
                            .bucket(props.bucket)
                            .prefix(prefix)
                            .build(),
                    ).toList()
            } catch (e: S3Exception) {
                if (e.statusCode() in UNSUPPORTED) return else throw e
            }
        val versions =
            pages.flatMap { page ->
                page.versions().map { it.key() to it.versionId() } +
                    page.deleteMarkers().map { it.key() to it.versionId() }
            }
        versions.forEach { (key, version) ->
            s3.deleteObject(
                DeleteObjectRequest
                    .builder()
                    .bucket(props.bucket)
                    .key(key)
                    .apply { if (version != null) versionId(version) }
                    .build(),
            )
            keys += key
        }
    }

    private companion object {
        /** Answers of a store that doesn't implement version listing. */
        val UNSUPPORTED = setOf(400, 404, 405, 501)
    }

    override fun presignUpload(
        key: String,
        contentType: String,
        size: Long,
        validFor: Duration,
    ): PresignedUpload {
        val put =
            PutObjectRequest
                .builder()
                .bucket(props.bucket)
                .key(key)
                .contentType(contentType)
                .contentLength(size)
                .build()
        val signed =
            presigner.presignPutObject(
                PutObjectPresignRequest
                    .builder()
                    .signatureDuration(validFor)
                    .putObjectRequest(put)
                    .build(),
            )
        // The browser sets Host and Content-Length itself; it must send the rest as signed.
        val headers =
            signed
                .signedHeaders()
                .filterKeys { !it.equals("host", ignoreCase = true) && !it.equals("content-length", ignoreCase = true) }
                .mapValues { (_, values) -> values.joinToString(",") }
        return PresignedUpload(signed.url().toString(), headers, signed.expiration())
    }

    override fun presignDownload(
        key: String,
        fileName: String,
        contentType: String,
        validFor: Duration,
    ): String {
        val ascii = fileName.replace(Regex("[^A-Za-z0-9._-]"), "_")
        val get =
            GetObjectRequest
                .builder()
                .bucket(props.bucket)
                .key(key)
                .responseContentDisposition("attachment; filename=\"$ascii\"")
                .responseContentType(contentType)
                .build()
        return presigner
            .presignGetObject(
                GetObjectPresignRequest
                    .builder()
                    .signatureDuration(validFor)
                    .getObjectRequest(get)
                    .build(),
            ).url()
            .toString()
    }
}
