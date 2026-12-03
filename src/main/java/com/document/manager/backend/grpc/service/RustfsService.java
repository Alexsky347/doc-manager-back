package com.document.manager.backend.grpc.service;

import com.document.manager.backend.grpc.config.GrpcConfig;
import com.document.manager.backend.grpc.exception.CustomRunTimeException;
import jakarta.annotation.PreDestroy;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import lombok.Getter;
import lombok.extern.slf4j.Slf4j;
import software.amazon.awssdk.auth.credentials.AwsBasicCredentials;
import software.amazon.awssdk.core.sync.RequestBody;
import software.amazon.awssdk.auth.credentials.StaticCredentialsProvider;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.S3Configuration;
import software.amazon.awssdk.services.s3.model.CreateBucketRequest;
import software.amazon.awssdk.services.s3.model.DeleteBucketPolicyRequest;
import software.amazon.awssdk.services.s3.model.DeleteObjectRequest;
import software.amazon.awssdk.services.s3.model.GetObjectRequest;
import software.amazon.awssdk.services.s3.model.HeadBucketRequest;
import software.amazon.awssdk.services.s3.model.HeadObjectRequest;
import software.amazon.awssdk.services.s3.model.ListObjectsV2Request;
import software.amazon.awssdk.services.s3.model.NoSuchBucketException;
import software.amazon.awssdk.services.s3.model.NoSuchKeyException;
import software.amazon.awssdk.services.s3.model.PutObjectRequest;
import software.amazon.awssdk.services.s3.model.S3Object;
import software.amazon.awssdk.services.s3.presigner.S3Presigner;

import java.net.URI;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.UUID;
import java.util.function.Consumer;

/**
 * Object storage on RustFS (any S3-compatible server works). Holds file contents only;
 * metadata (names, owners, trash) is in {@link FileCatalog}.
 * <p>
 * Objects are private. The browser never sees the storage credentials: it gets presigned
 * URLs, valid for {@code presignedUrlExpiry} seconds, to upload (PUT) and read (GET) objects
 * directly, so file contents never go through the backend. Calls are blocking: the gRPC
 * services run on virtual threads.
 */
@ApplicationScoped
@Slf4j
public class RustfsService {

    // Thumbnails are kept apart from the users' folders ("owner/id"): never imported as files
    static final String THUMBNAIL_PREFIX = ".thumbnails/";
    private static final int UUID_LENGTH = 36;
    private static final int MAX_FILENAME_LENGTH = 200;

    @Getter
    private final String bucket;

    private final S3Client s3Client;
    private final S3Presigner presigner;
    private final Duration presignedUrlExpiry;
    @Getter
    private final long maxUploadSize;

    @Inject
    RustfsService(final S3Client s3Client, final GrpcConfig grpcConfig) {
        final GrpcConfig.Rustfs config = grpcConfig.rustfs();
        this.s3Client = s3Client;
        this.bucket = config.bucket();
        this.presignedUrlExpiry = Duration.ofSeconds(config.presignedUrlExpiry().orElse(3600));
        this.maxUploadSize = config.maxUploadSize();
        // Presigning is a local computation (no network call): the URLs point to the
        // address the browser goes through, which may differ from the internal one.
        this.presigner = S3Presigner.builder()
                .endpointOverride(URI.create(config.publicUrl().orElse(config.url())))
                .region(Region.US_EAST_1)
                .credentialsProvider(StaticCredentialsProvider.create(
                        AwsBasicCredentials.create(config.accessKey(), config.secretKey())))
                .serviceConfiguration(S3Configuration.builder().pathStyleAccessEnabled(true).build())
                .build();
    }

    @PreDestroy
    void close() {
        this.presigner.close();
    }

    /**
     * Extract original filename from a legacy object name.
     * Format is: username/uuid-filename
     */
    static String extractFilenameFromObjectName(final String objectName) {
        final String nameWithUuid = objectName.substring(objectName.lastIndexOf('/') + 1);
        final int dashIndex = nameWithUuid.indexOf('-', UUID_LENGTH);
        if (dashIndex >= 0 && dashIndex < nameWithUuid.length() - 1) {
            return nameWithUuid.substring(dashIndex + 1);
        }
        return nameWithUuid;
    }

    /**
     * Extract UUID from a legacy object name.
     * Format is: username/uuid-filename
     */
    static String extractUuidFromObjectName(final String objectName) {
        final String nameWithUuid = objectName.substring(objectName.lastIndexOf('/') + 1);
        if (nameWithUuid.length() > UUID_LENGTH && nameWithUuid.charAt(UUID_LENGTH) == '-') {
            return nameWithUuid.substring(0, UUID_LENGTH);
        }
        return null;
    }

    /**
     * Keep only the last path segment and drop control characters.
     */
    static String sanitizeFilename(final String filename) {
        if (filename == null) {
            return "";
        }
        final String lastSegment = filename.substring(Math.max(filename.lastIndexOf('/'), filename.lastIndexOf('\\')) + 1);
        final String cleaned = lastSegment.replaceAll("\\p{Cntrl}", "").strip();
        return cleaned.length() > MAX_FILENAME_LENGTH ? cleaned.substring(cleaned.length() - MAX_FILENAME_LENGTH) : cleaned;
    }

    /**
     * RFC 6266 Content-Disposition, safe for any filename (quotes, accents...).
     */
    static String contentDisposition(final String type, final String filename) {
        final String asciiFallback = filename.replaceAll("[^\\x20-\\x7E]|[\"\\\\]", "_");
        final String encoded = URLEncoder.encode(filename, StandardCharsets.UTF_8).replace("+", "%20");
        return type + "; filename=\"" + asciiFallback + "\"; filename*=UTF-8''" + encoded;
    }

    /**
     * Content type a file may be displayed with in the browser, from its extension only.
     * Files are served from the application's origin: a type able to run scripts (HTML, SVG,
     * XML...) would give an uploaded file full access to the app (stored XSS). Those, and any
     * unknown type, are never displayed inline. The type the uploader declared is not trusted
     * either: the storage is told which type to answer with.
     */
    static Optional<String> inlineContentType(final String filename) {
        final int dot = filename.lastIndexOf('.');
        if (dot < 0) {
            return Optional.empty();
        }
        return Optional.ofNullable(switch (filename.substring(dot + 1).toLowerCase()) {
            case "jpg", "jpeg" -> "image/jpeg";
            case "png" -> "image/png";
            case "gif" -> "image/gif";
            case "webp" -> "image/webp";
            case "bmp" -> "image/bmp";
            case "avif" -> "image/avif";
            case "pdf" -> "application/pdf";
            case "mp4", "m4v" -> "video/mp4";
            case "webm" -> "video/webm";
            case "mp3" -> "audio/mpeg";
            case "m4a" -> "audio/mp4";
            case "ogg", "oga" -> "audio/ogg";
            case "wav" -> "audio/wav";
            case "flac" -> "audio/flac";
            case "txt", "log", "md", "csv" -> "text/plain; charset=utf-8";
            default -> null;
        });
    }

    void ensureBucket() {
        try {
            this.s3Client.headBucket(HeadBucketRequest.builder().bucket(this.bucket).build());
            log.info("Bucket already exists: {}", this.bucket);
        } catch (final NoSuchBucketException e) {
            log.info("Creating bucket: {}", this.bucket);
            this.s3Client.createBucket(CreateBucketRequest.builder().bucket(this.bucket).build());
        } catch (final Exception e) {
            log.error("Error checking/creating bucket '{}': {}", this.bucket, e.getMessage(), e);
            throw new CustomRunTimeException("Failed to create or access bucket: " + this.bucket, e);
        }
        // Earlier versions made the bucket publicly readable: objects are private now
        try {
            this.s3Client.deleteBucketPolicy(DeleteBucketPolicyRequest.builder().bucket(this.bucket).build());
        } catch (final Exception e) {
            log.debug("No bucket policy removed for '{}': {}", this.bucket, e.getMessage());
        }
    }

    /**
     * Presigned PUT URL. Content type and length are part of the signature: the browser
     * must send exactly those.
     */
    UploadTicket presignUpload(final String objectKey, final long size, final String contentType) {
        final var presigned = this.presigner.presignPutObject(r -> r
                .signatureDuration(this.presignedUrlExpiry)
                .putObjectRequest(PutObjectRequest.builder()
                        .bucket(this.bucket)
                        .key(objectKey)
                        .contentType(contentType)
                        .contentLength(size)
                        .build()));
        return new UploadTicket(presigned.url().toString(), presigned.expiration());
    }

    /**
     * Presigned GET. {@code attachment} false asks for an inline display, granted only to
     * the types of {@link #inlineContentType(String)}; anything else is a download, saved
     * under {@code filename}.
     */
    String presignDownload(final String objectKey, final String filename, final boolean attachment) {
        final Optional<String> inlineType = attachment ? Optional.empty() : inlineContentType(filename);
        final GetObjectRequest.Builder request = GetObjectRequest.builder()
                .bucket(this.bucket)
                .key(objectKey)
                .responseContentDisposition(contentDisposition(inlineType.isPresent() ? "inline" : "attachment", filename));
        inlineType.ifPresent(request::responseContentType);

        return this.presigner.presignGetObject(r -> r
                        .signatureDuration(this.presignedUrlExpiry)
                        .getObjectRequest(request.build()))
                .url().toString();
    }

    /**
     * Size of a stored object, empty when it does not exist (upload not done).
     */
    OptionalLong objectSize(final String objectKey) {
        try {
            return OptionalLong.of(this.s3Client.headObject(HeadObjectRequest.builder()
                    .bucket(this.bucket)
                    .key(objectKey)
                    .build()).contentLength());
        } catch (final NoSuchKeyException e) {
            return OptionalLong.empty();
        }
    }

    static String thumbnailKey(final UUID fileId) {
        return THUMBNAIL_PREFIX + fileId + ".jpg";
    }

    /**
     * Whole content of an object, for files small enough to be held in memory.
     */
    byte[] read(final String objectKey) {
        return this.s3Client.getObjectAsBytes(GetObjectRequest.builder()
                .bucket(this.bucket)
                .key(objectKey)
                .build()).asByteArray();
    }

    void write(final String objectKey, final byte[] content, final String contentType) {
        this.s3Client.putObject(PutObjectRequest.builder()
                .bucket(this.bucket)
                .key(objectKey)
                .contentType(contentType)
                .build(), RequestBody.fromBytes(content));
    }

    void delete(final String objectKey) {
        // S3 deletes are idempotent: no error if the object is already gone
        this.s3Client.deleteObject(DeleteObjectRequest.builder()
                .bucket(this.bucket)
                .key(objectKey)
                .build());
    }

    void forEachObject(final Consumer<S3Object> action) {
        this.s3Client.listObjectsV2Paginator(ListObjectsV2Request.builder().bucket(this.bucket).build())
                .contents()
                .forEach(action);
    }

    /**
     * Presigned upload URL and its expiry.
     */
    record UploadTicket(String uploadUrl, Instant expiresAt) {
    }
}
