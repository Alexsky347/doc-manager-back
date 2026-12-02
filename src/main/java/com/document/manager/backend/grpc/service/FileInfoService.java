package com.document.manager.backend.grpc.service;

import com.document.manager.backend.grpc.entity.FileCategory;
import com.document.manager.backend.grpc.entity.FileEntity;
import io.quarkus.example.CreateUploadUrlRequest;
import io.quarkus.example.CreateUploadUrlResponse;
import io.quarkus.example.EmptyTrashRequest;
import io.quarkus.example.FileDeleteRequest;
import io.quarkus.example.FileInfo;
import io.quarkus.example.FileOperationResponse;
import io.quarkus.example.FileRef;
import io.quarkus.example.FileRenameRequest;
import io.quarkus.example.FileService;
import io.quarkus.example.GetDownloadUrlRequest;
import io.quarkus.example.GetDownloadUrlResponse;
import io.quarkus.example.GetFileCountsRequest;
import io.quarkus.example.GetFileCountsResponse;
import io.quarkus.example.ListUserFilesRequest;
import io.quarkus.example.ListUserFilesResponse;
import io.quarkus.grpc.GrpcService;
import io.quarkus.security.identity.SecurityIdentity;
import io.smallrye.common.annotation.RunOnVirtualThread;
import io.smallrye.mutiny.Uni;
import jakarta.annotation.security.RolesAllowed;
import jakarta.inject.Inject;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.lang3.StringUtils;

import java.security.Principal;
import java.util.List;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.UUID;
import java.util.function.Function;
import java.util.function.Supplier;

import static com.document.manager.backend.grpc.security.Role.ADMIN;
import static com.document.manager.backend.grpc.security.Role.USER;

/**
 * gRPC API of the file manager. Methods run on virtual threads and call the catalog
 * (PostgreSQL) and the storage (RustFS) with plain blocking code.
 */
@GrpcService
@Slf4j
public class FileInfoService implements FileService {

    private static final int MAX_PAGE_SIZE = 100;
    private static final String NOT_FOUND = "File not found";

    private final RustfsService storage;
    private final FileCatalog catalog;
    private final FileMaintenance maintenance;
    private final SecurityIdentity identity;

    @Inject
    public FileInfoService(final RustfsService storage, final FileCatalog catalog,
                           final FileMaintenance maintenance, final SecurityIdentity identity) {
        this.storage = storage;
        this.catalog = catalog;
        this.maintenance = maintenance;
        this.identity = identity;
    }

    /**
     * Runs {@code action} and turns an unexpected error into a failure response. The client
     * gets a generic message; the details are logged with an id to find them.
     */
    private static <T> Uni<T> respond(final String operation, final Supplier<T> action, final Function<String, T> failure) {
        try {
            return Uni.createFrom().item(action.get());
        } catch (final SecurityException e) {
            throw e;
        } catch (final Exception e) {
            final String errorId = UUID.randomUUID().toString();
            log.error("{} failed, errorId[{}]", operation, errorId, e);
            return Uni.createFrom().item(failure.apply(operation + " failed (error " + errorId + ")"));
        }
    }

    private static FileOperationResponse result(final boolean success, final String message) {
        return FileOperationResponse.newBuilder().setSuccess(success).setMessage(message).build();
    }

    private static FileOperationResponse failed(final String message) {
        return result(false, message);
    }

    /**
     * Helper method to safely extract username from SecurityIdentity
     */
    private String getUsername() {
        if (this.identity == null || this.identity.isAnonymous()) {
            log.warn("SecurityIdentity is null or anonymous");
            throw new SecurityException("User not authenticated");
        }

        final Principal principal = this.identity.getPrincipal();
        if (principal == null || principal.getName() == null) {
            log.warn("Principal or principal name is null");
            throw new SecurityException("User principal not available");
        }

        return principal.getName();
    }

    private Optional<FileEntity> findFile(final String uuid) {
        return FileCatalog.parseUuid(uuid).flatMap(id -> this.catalog.find(this.getUsername(), id));
    }

    /**
     * First half of an upload: records the file as pending and returns a presigned PUT URL.
     * The browser sends the file straight to the storage, then calls {@link #confirmUpload}.
     */
    @RolesAllowed({USER, ADMIN})
    @Override
    @RunOnVirtualThread
    public Uni<CreateUploadUrlResponse> createUploadUrl(final CreateUploadUrlRequest request) {
        return respond("Upload", () -> {
            final long size = request.getSize();
            if (size <= 0 || size > this.storage.getMaxUploadSize()) {
                return CreateUploadUrlResponse.newBuilder().setSuccess(false)
                        .setMessage("File size must be between 1 byte and " + this.storage.getMaxUploadSize() + " bytes")
                        .build();
            }
            final String filename = StringUtils.defaultIfBlank(RustfsService.sanitizeFilename(request.getFilename()), "file");
            final String contentType = StringUtils.defaultIfBlank(request.getContentType(), "application/octet-stream");

            final FileEntity file = this.catalog.createPending(this.getUsername(), filename, size, contentType);
            final RustfsService.UploadTicket ticket = this.storage.presignUpload(file.getObjectKey(), size, contentType);
            return CreateUploadUrlResponse.newBuilder()
                    .setSuccess(true)
                    .setMessage("Upload URL created")
                    .setUuid(file.getId().toString())
                    .setUploadUrl(ticket.uploadUrl())
                    .setContentType(contentType)
                    .setExpiresAt(ticket.expiresAt().toEpochMilli())
                    .build();
        }, message -> CreateUploadUrlResponse.newBuilder().setSuccess(false).setMessage(message).build());
    }

    /**
     * Second half of an upload: checks that the object arrived with the announced size,
     * then lists the file. Calling it again for an uploaded file is harmless.
     */
    @RolesAllowed({USER, ADMIN})
    @Override
    @RunOnVirtualThread
    public Uni<FileOperationResponse> confirmUpload(final FileRef request) {
        return respond("Upload confirmation", () -> {
            final String owner = this.getUsername();
            final Optional<UUID> id = FileCatalog.parseUuid(request.getUuid());
            final Optional<FileEntity> pending = id.flatMap(value -> this.catalog.findPending(owner, value));
            if (pending.isEmpty()) {
                final boolean alreadyUploaded = id.flatMap(value -> this.catalog.find(owner, value)).isPresent();
                return alreadyUploaded ? result(true, "File uploaded") : failed(NOT_FOUND);
            }

            final FileEntity file = pending.get();
            final OptionalLong stored = this.storage.objectSize(file.getObjectKey());
            if (stored.isEmpty()) {
                return failed("The file has not been received yet");
            }
            if (stored.getAsLong() != file.getSize()) {
                this.maintenance.purge(file);
                return failed("The received file does not have the announced size");
            }
            this.catalog.activate(file.getId());
            return result(true, "File uploaded");
        }, FileInfoService::failed);
    }

    /**
     * Presigned GET URL for one of the user's files, to display or download it.
     */
    @RolesAllowed({USER, ADMIN})
    @Override
    @RunOnVirtualThread
    public Uni<GetDownloadUrlResponse> getDownloadUrl(final GetDownloadUrlRequest request) {
        return respond("Download", () -> this.findFile(request.getUuid())
                .map(file -> GetDownloadUrlResponse.newBuilder()
                        .setSuccess(true)
                        .setUrl(this.storage.presignDownload(file.getObjectKey(), file.getFilename(), !request.getInline()))
                        .build())
                .orElseGet(() -> GetDownloadUrlResponse.newBuilder().setSuccess(false).setMessage(NOT_FOUND).build()),
                message -> GetDownloadUrlResponse.newBuilder().setSuccess(false).setMessage(message).build());
    }

    /**
     * Moves a file to the trash. It is deleted for good after the retention period.
     */
    @RolesAllowed({USER, ADMIN})
    @RunOnVirtualThread
    @Override
    public Uni<FileOperationResponse> deleteFile(final FileDeleteRequest request) {
        return respond("Delete", () -> FileCatalog.parseUuid(request.getUuid())
                        .filter(id -> this.catalog.setTrashed(this.getUsername(), id, true))
                        .map(id -> result(true, "File moved to the trash"))
                        .orElseGet(() -> failed(NOT_FOUND)),
                FileInfoService::failed);
    }

    @RolesAllowed({USER, ADMIN})
    @RunOnVirtualThread
    @Override
    public Uni<FileOperationResponse> restoreFile(final FileRef request) {
        return respond("Restore", () -> FileCatalog.parseUuid(request.getUuid())
                        .filter(id -> this.catalog.setTrashed(this.getUsername(), id, false))
                        .map(id -> result(true, "File restored"))
                        .orElseGet(() -> failed("File not found in the trash")),
                FileInfoService::failed);
    }

    /**
     * Deletes a file for good. Only files already in the trash can be purged.
     */
    @RolesAllowed({USER, ADMIN})
    @RunOnVirtualThread
    @Override
    public Uni<FileOperationResponse> purgeFile(final FileRef request) {
        return respond("Permanent delete", () -> this.findFile(request.getUuid())
                        .filter(FileEntity::isTrashed)
                        .map(file -> {
                            this.maintenance.purge(file);
                            return result(true, "File deleted for good");
                        })
                        .orElseGet(() -> failed("File not found in the trash")),
                FileInfoService::failed);
    }

    @RolesAllowed({USER, ADMIN})
    @RunOnVirtualThread
    @Override
    public Uni<FileOperationResponse> emptyTrash(final EmptyTrashRequest request) {
        return respond("Empty trash", () -> {
            final List<FileEntity> trash = this.catalog.trashOf(this.getUsername());
            trash.forEach(this.maintenance::purge);
            return result(true, trash.size() + " file(s) deleted for good");
        }, FileInfoService::failed);
    }

    /**
     * Renaming only changes the catalog: the stored object keeps its key.
     */
    @RunOnVirtualThread
    @RolesAllowed({USER, ADMIN})
    @Override
    public Uni<FileOperationResponse> renameFile(final FileRenameRequest request) {
        return respond("Rename", () -> {
            final String filename = RustfsService.sanitizeFilename(request.getNewFilename());
            if (filename.isEmpty()) {
                return failed("The new name is empty");
            }
            return FileCatalog.parseUuid(request.getUuid())
                    .filter(id -> this.catalog.rename(this.getUsername(), id, filename))
                    .map(id -> result(true, "File renamed"))
                    .orElseGet(() -> failed(NOT_FOUND));
        }, FileInfoService::failed);
    }

    /**
     * One page of the user's files, or of the trash: search by name, filter by type,
     * cursor = last UUID of the previous page.
     */
    @RunOnVirtualThread
    @RolesAllowed({USER, ADMIN})
    @Override
    public Uni<ListUserFilesResponse> listUserFiles(final ListUserFilesRequest request) {
        return respond("List files", () -> {
            final int limit = request.getLimit() > 0 ? Math.min(request.getLimit(), MAX_PAGE_SIZE) : 20;
            final FileCatalog.Page page = this.catalog.list(this.getUsername(), request.getTrash(),
                    request.getSearch(), FileCategory.fromFilter(request.getFilter()),
                    FileCatalog.parseUuid(request.getLastUuid()).orElse(null), limit);

            return ListUserFilesResponse.newBuilder()
                    .setSuccess(true)
                    .setHasMore(page.hasMore())
                    .addAllFiles(page.files().stream().map(this::toFileInfo).toList())
                    .build();
        }, message -> ListUserFilesResponse.newBuilder().setSuccess(false).setMessage(message).build());
    }

    private FileInfo toFileInfo(final FileEntity file) {
        return FileInfo.newBuilder()
                .setUuid(file.getId().toString())
                .setObjectName(file.getObjectKey())
                .setFilename(file.getFilename())
                .setSize(file.getSize())
                .setLastModified(file.getCreatedAt().toEpochMilli())
                .setFileUrl(this.storage.presignDownload(file.getObjectKey(), file.getFilename(), false))
                .setDeletedAt(file.isTrashed() ? file.getDeletedAt().toEpochMilli() : 0)
                .build();
    }

    /**
     * Number of files by type, and in the trash. Supports optional search filtering by filename.
     */
    @RunOnVirtualThread
    @RolesAllowed({USER, ADMIN})
    @Override
    public Uni<GetFileCountsResponse> getFileCounts(final GetFileCountsRequest request) {
        return respond("Count files", () -> {
            final FileCatalog.Counts counts = this.catalog.count(this.getUsername(), request.getSearch());
            return GetFileCountsResponse.newBuilder()
                    .setTotal((int) counts.total())
                    .setImages((int) counts.images())
                    .setDocuments((int) counts.documents())
                    .setTrash((int) counts.trash())
                    .build();
        }, message -> GetFileCountsResponse.getDefaultInstance());
    }
}
