package com.document.manager.backend.grpc.service;

import com.document.manager.backend.grpc.config.GrpcConfig;
import com.document.manager.backend.grpc.dto.FileInfoDto;
import com.document.manager.backend.grpc.exception.CustomRunTimeException;
import io.quarkus.runtime.ShutdownEvent;
import io.quarkus.runtime.StartupEvent;
import io.smallrye.mutiny.Uni;
import io.vertx.mutiny.core.Vertx;
import jakarta.annotation.Nullable;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.event.Observes;
import jakarta.inject.Inject;
import jakarta.validation.constraints.NotNull;
import lombok.Getter;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.lang3.StringUtils;
import software.amazon.awssdk.auth.credentials.AwsBasicCredentials;
import software.amazon.awssdk.auth.credentials.StaticCredentialsProvider;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.S3Configuration;
import software.amazon.awssdk.services.s3.model.CopyObjectRequest;
import software.amazon.awssdk.services.s3.model.CreateBucketRequest;
import software.amazon.awssdk.services.s3.model.DeleteBucketPolicyRequest;
import software.amazon.awssdk.services.s3.model.DeleteObjectRequest;
import software.amazon.awssdk.services.s3.model.GetObjectRequest;
import software.amazon.awssdk.services.s3.model.HeadBucketRequest;
import software.amazon.awssdk.services.s3.model.ListObjectsV2Request;
import software.amazon.awssdk.services.s3.model.NoSuchBucketException;
import software.amazon.awssdk.services.s3.model.PutObjectRequest;
import software.amazon.awssdk.services.s3.model.S3Object;
import software.amazon.awssdk.services.s3.presigner.S3Presigner;

import java.net.URI;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Date;
import java.util.HashSet;
import java.util.Iterator;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.Callable;

/**
 * Object storage on RustFS (any S3-compatible server works).
 * <p>
 * Objects are private. The browser never sees the storage credentials: it gets
 * presigned URLs, valid for {@code presignedUrlExpiry} seconds, to upload (PUT)
 * and read (GET) objects directly, so file contents never go through the backend.
 * Object keys are {@code username/uuid-filename}.
 */
@ApplicationScoped
@Slf4j
public class RustfsService {

    private static final int UUID_LENGTH = 36;
    private static final int MAX_FILENAME_LENGTH = 200;

    @Getter
    private final String bucket;

    private final Vertx vertx;
    private final S3Client s3Client;
    private final GrpcConfig.Rustfs config;
    private final Duration presignedUrlExpiry;
    private final long maxUploadSize;
    private S3Presigner presigner;

    @Inject
    RustfsService(final Vertx vertx, final S3Client s3Client, final GrpcConfig grpcConfig) {
        this.vertx = vertx;
        this.s3Client = s3Client;
        this.config = grpcConfig.rustfs();
        this.bucket = this.config.bucket();
        this.presignedUrlExpiry = Duration.ofSeconds(this.config.presignedUrlExpiry().orElse(3600));
        this.maxUploadSize = this.config.maxUploadSize();
    }

    /**
     * Extract original filename from object name.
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
     * Extract UUID from object name.
     * Format is: username/uuid-filename
     */
    static String extractUuidFromObjectName(final String objectName) {
        final String nameWithUuid = objectName.substring(objectName.lastIndexOf('/') + 1);
        if (nameWithUuid.length() > UUID_LENGTH && nameWithUuid.charAt(UUID_LENGTH) == '-') {
            return nameWithUuid.substring(0, UUID_LENGTH);
        }
        return null;
    }

    static String generateObjectName(final String filename, final String username) {
        return objectName(username, UUID.randomUUID().toString(), filename);
    }

    private static String objectName(final String username, final String uuid, final String filename) {
        final String safeName = sanitizeFilename(filename);
        return username + "/" + uuid + "-" + (StringUtils.isBlank(safeName) ? "random" : safeName);
    }

    /**
     * Keep only the last path segment and drop control characters, so that a
     * filename can never change the object key prefix (another user's folder).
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
     * Check if filename matches the specified file type filter.
     *
     * @param filename       the filename to check
     * @param fileTypeFilter the filter type: "images", "documents", or "all"
     * @return true if the filename matches the filter
     */
    static boolean matchesFileType(final String filename, final String fileTypeFilter) {
        final String lowerFilename = filename.toLowerCase();

        return switch (fileTypeFilter.toLowerCase()) {
            case "images" -> lowerFilename.endsWith(".jpg") || lowerFilename.endsWith(".jpeg") ||
                    lowerFilename.endsWith(".png") || lowerFilename.endsWith(".gif") ||
                    lowerFilename.endsWith(".bmp") || lowerFilename.endsWith(".webp") ||
                    lowerFilename.endsWith(".svg") || lowerFilename.endsWith(".ico");
            case "documents" -> lowerFilename.endsWith(".pdf") || lowerFilename.endsWith(".doc") ||
                    lowerFilename.endsWith(".docx") || lowerFilename.endsWith(".txt") ||
                    lowerFilename.endsWith(".xls") || lowerFilename.endsWith(".xlsx") ||
                    lowerFilename.endsWith(".ppt") || lowerFilename.endsWith(".pptx") ||
                    lowerFilename.endsWith(".odt") || lowerFilename.endsWith(".ods") ||
                    lowerFilename.endsWith(".csv") || lowerFilename.endsWith(".rtf");
            default -> true; // "all" or unknown filter - return all files
        };
    }

    /**
     * RFC 6266 Content-Disposition, safe for any filename (quotes, accents...).
     */
    static String contentDisposition(final String type, final String filename) {
        final String asciiFallback = filename.replaceAll("[^\\x20-\\x7E]|[\"\\\\]", "_");
        final String encoded = URLEncoder.encode(filename, StandardCharsets.UTF_8).replace("+", "%20");
        return type + "; filename=\"" + asciiFallback + "\"; filename*=UTF-8''" + encoded;
    }

    void onStart(@Observes final StartupEvent ev) {
        log.info("Initializing RustFS storage, bucket '{}'", this.bucket);
        // Presigning is a local computation (no network call): the URLs point to the
        // address the browser goes through, which may differ from the internal one.
        this.presigner = S3Presigner.builder()
                .endpointOverride(URI.create(this.config.publicUrl().orElse(this.config.url())))
                .region(Region.US_EAST_1)
                .credentialsProvider(StaticCredentialsProvider.create(
                        AwsBasicCredentials.create(this.config.accessKey(), this.config.secretKey())))
                .serviceConfiguration(S3Configuration.builder().pathStyleAccessEnabled(true).build())
                .build();
        this.createBucketIfNotExists();
    }

    void onStop(@Observes final ShutdownEvent ev) {
        if (this.presigner != null) {
            this.presigner.close();
        }
    }

    private void createBucketIfNotExists() {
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
        this.removePublicReadPolicy();
    }

    /**
     * Earlier versions made the bucket publicly readable: objects are private now.
     */
    private void removePublicReadPolicy() {
        try {
            this.s3Client.deleteBucketPolicy(DeleteBucketPolicyRequest.builder().bucket(this.bucket).build());
        } catch (final Exception e) {
            log.debug("No bucket policy removed for '{}': {}", this.bucket, e.getMessage());
        }
    }

    private <T> Uni<T> blocking(final Callable<T> action) {
        // Unordered: storage calls of different requests must not wait for each other
        return this.vertx.executeBlocking(action, false);
    }

    /**
     * Presigned PUT URL for a new object owned by {@code username}.
     * Content type and length are part of the signature: the browser must send exactly those.
     */
    Uni<UploadTicket> createUploadUrl(final String username, final String filename, final long size, final String contentType) {
        if (size <= 0 || size > this.maxUploadSize) {
            return Uni.createFrom().failure(new IllegalArgumentException(
                    "File size must be between 1 byte and " + this.maxUploadSize + " bytes"));
        }
        final String uuid = UUID.randomUUID().toString();
        final String objectName = objectName(username, uuid, filename);
        final String type = StringUtils.defaultIfBlank(contentType, "application/octet-stream");

        return this.blocking(() -> {
            final var presigned = this.presigner.presignPutObject(r -> r
                    .signatureDuration(this.presignedUrlExpiry)
                    .putObjectRequest(PutObjectRequest.builder()
                            .bucket(this.bucket)
                            .key(objectName)
                            .contentType(type)
                            .contentLength(size)
                            .build()));
            return new UploadTicket(uuid, presigned.url().toString(), type, presigned.expiration());
        });
    }

    /**
     * Presigned GET URL; {@code attachment} makes the browser save the file under its original name.
     */
    Uni<Optional<String>> createDownloadUrl(final String username, final String uuid, final boolean attachment) {
        return this.findObjectName(username, uuid)
                .onItem().transform(found -> found.map(objectName -> this.presignGet(objectName, attachment)));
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

    /**
     * Presigned GET. {@code attachment} false asks for an inline display, granted only to
     * the types of {@link #inlineContentType(String)}; anything else is a download.
     */
    private String presignGet(final String objectName, final boolean attachment) {
        final String filename = extractFilenameFromObjectName(objectName);
        final Optional<String> inlineType = attachment ? Optional.empty() : inlineContentType(filename);
        final GetObjectRequest.Builder request = GetObjectRequest.builder()
                .bucket(this.bucket)
                .key(objectName)
                .responseContentDisposition(contentDisposition(inlineType.isPresent() ? "inline" : "attachment", filename));
        inlineType.ifPresent(request::responseContentType);

        return this.presigner.presignGetObject(r -> r
                        .signatureDuration(this.presignedUrlExpiry)
                        .getObjectRequest(request.build()))
                .url().toString();
    }

    /**
     * Object key of the file {@code uuid} of {@code username}, looked up by prefix:
     * a user can only ever reach keys under their own folder.
     */
    Uni<Optional<String>> findObjectName(final String username, final String uuid) {
        if (StringUtils.isBlank(uuid) || uuid.length() != UUID_LENGTH || uuid.contains("/")) {
            return Uni.createFrom().item(Optional.empty());
        }
        return this.blocking(() -> this.s3Client.listObjectsV2(ListObjectsV2Request.builder()
                        .bucket(this.bucket)
                        .prefix(username + "/" + uuid + "-")
                        .maxKeys(1)
                        .build())
                .contents().stream()
                .map(S3Object::key)
                .findFirst());
    }

    Uni<Boolean> deleteFile(final String objectName) {
        return this.blocking(() -> {
            this.s3Client.deleteObject(DeleteObjectRequest.builder()
                    .bucket(this.bucket)
                    .key(objectName)
                    .build());
            return Boolean.TRUE;
        });
    }

    /**
     * S3 has no rename: copy to the new key (same UUID), then delete the old one.
     */
    Uni<Boolean> renameFile(final String oldObjectName, final String newFilename, final String username) {
        final String uuid = extractUuidFromObjectName(oldObjectName);
        final String newObjectName = uuid == null
                ? generateObjectName(newFilename, username)
                : objectName(username, uuid, newFilename);

        return this.blocking(() -> {
            this.s3Client.copyObject(CopyObjectRequest.builder()
                    .sourceBucket(this.bucket)
                    .sourceKey(oldObjectName)
                    .destinationBucket(this.bucket)
                    .destinationKey(newObjectName)
                    .build());
            this.s3Client.deleteObject(DeleteObjectRequest.builder()
                    .bucket(this.bucket)
                    .key(oldObjectName)
                    .build());
            return Boolean.TRUE;
        });
    }

    private Iterator<S3Object> listUserObjects(final String username) {
        return this.s3Client.listObjectsV2Paginator(ListObjectsV2Request.builder()
                        .bucket(this.bucket)
                        .prefix(username + "/")
                        .build())
                .contents().iterator();
    }

    /**
     * List all files for a specific user with search, filter, and pagination support.
     *
     * @param username          the username whose files to list
     * @param lastUuid          cursor for pagination - last UUID from previous page
     * @param searchNamePattern search pattern to filter filenames
     * @param fileTypeFilter    filter by file type: "all", "images", "documents"
     * @param limit             number of items per page (default: 20)
     * @return FileListResult containing list of file objects with metadata and hasMore flag
     */
    Uni<FileListResult> listUserFiles(@NotNull final String username,
                                      @Nullable final String lastUuid,
                                      @Nullable final String searchNamePattern,
                                      @Nullable final String fileTypeFilter,
                                      final int limit) {
        final int actualLimit = limit > 0 ? limit : 20;

        return this.blocking(() -> {
            final Iterator<S3Object> iterator = this.listUserObjects(username);
            final List<FileInfoDto> files = new ArrayList<>();
            final Set<String> seenUuids = new HashSet<>();
            boolean foundLastUuid = StringUtils.isBlank(lastUuid);

            while (iterator.hasNext() && files.size() <= actualLimit) {
                final FileInfoDto fileInfoDto = this.mapFile(iterator.next());

                if (Objects.isNull(fileInfoDto) || StringUtils.isBlank(fileInfoDto.uuid())) {
                    continue;
                }
                if (!foundLastUuid) {
                    foundLastUuid = fileInfoDto.uuid().equals(lastUuid);
                    continue;
                }
                if (!seenUuids.add(fileInfoDto.uuid())) {
                    log.warn("Duplicate UUID found: {} for user: {}", fileInfoDto.uuid(), username);
                    continue;
                }

                boolean matches = true;
                if (StringUtils.isNotBlank(searchNamePattern)) {
                    matches = fileInfoDto.filename().toLowerCase().contains(searchNamePattern.toLowerCase());
                }
                if (matches && StringUtils.isNotBlank(fileTypeFilter) && !"all".equalsIgnoreCase(fileTypeFilter)) {
                    matches = matchesFileType(fileInfoDto.filename(), fileTypeFilter);
                }
                if (matches) {
                    files.add(fileInfoDto);
                }
            }

            final boolean hasMore = files.size() > actualLimit;
            if (hasMore) {
                files.removeLast();
            }
            return new FileListResult(files, hasMore);
        });
    }

    /**
     * Get file counts and statistics for a specific user.
     *
     * @param username      the username whose files to count
     * @param searchPattern optional search filter to apply to filenames
     * @return FileCountsResult containing counts by type
     */
    Uni<FileCountsResult> getFileCounts(@NotNull final String username, @Nullable final String searchPattern) {
        return this.blocking(() -> {
            final Iterator<S3Object> iterator = this.listUserObjects(username);
            int total = 0;
            int images = 0;
            int documents = 0;

            while (iterator.hasNext()) {
                final S3Object item = iterator.next();
                if (item.size() <= 0 || item.key().endsWith("/")) {
                    continue;
                }
                final String filename = extractFilenameFromObjectName(item.key());
                if (StringUtils.isNotBlank(searchPattern)
                        && !filename.toLowerCase().contains(searchPattern.toLowerCase())) {
                    continue;
                }
                total++;
                if (matchesFileType(filename, "images")) {
                    images++;
                } else if (matchesFileType(filename, "documents")) {
                    documents++;
                }
            }
            return new FileCountsResult(total, images, documents);
        });
    }

    private FileInfoDto mapFile(final S3Object item) {
        if (item.size() <= 0 || item.key().endsWith("/")) {
            return null;
        }
        final String objectName = item.key();
        return new FileInfoDto(
                objectName,
                extractFilenameFromObjectName(objectName),
                item.size(),
                Date.from(item.lastModified()),
                this.presignGet(objectName, false),
                extractUuidFromObjectName(objectName)
        );
    }

    /**
     * Everything the browser needs to upload one file directly to the storage.
     */
    record UploadTicket(String uuid, String uploadUrl, String contentType, Instant expiresAt) {
    }

    /**
     * Result object containing the list of files and pagination metadata.
     */
    record FileListResult(List<FileInfoDto> files, boolean hasMore) {
    }

    /**
     * Result object containing file counts by type.
     */
    record FileCountsResult(int total, int images, int documents) {
    }
}
