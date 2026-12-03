package com.document.manager.backend.grpc.service;

import com.document.manager.backend.grpc.entity.FileCategory;
import com.document.manager.backend.grpc.entity.FileEntity;
import com.document.manager.backend.grpc.entity.FolderEntity;
import com.document.manager.backend.grpc.entity.ShareLinkEntity;
import io.quarkus.example.CreateUploadUrlRequest;
import io.quarkus.example.CreateFolderRequest;
import io.quarkus.example.CreateFolderResponse;
import io.quarkus.example.CreateShareLinkRequest;
import io.quarkus.example.CreateShareLinkResponse;
import io.quarkus.example.CreateUploadUrlResponse;
import io.quarkus.example.EmptyTrashRequest;
import io.quarkus.example.FileDeleteRequest;
import io.quarkus.example.FileInfo;
import io.quarkus.example.FileOperationResponse;
import io.quarkus.example.FileRef;
import io.quarkus.example.FileRenameRequest;
import io.quarkus.example.FileService;
import io.quarkus.example.FolderInfo;
import io.quarkus.example.GetDownloadUrlRequest;
import io.quarkus.example.GetDownloadUrlResponse;
import io.quarkus.example.GetFileCountsRequest;
import io.quarkus.example.GetFileCountsResponse;
import io.quarkus.example.ListUserFilesRequest;
import io.quarkus.example.ListUserFilesResponse;
import io.quarkus.example.ListShareLinksResponse;
import io.quarkus.example.MoveRequest;
import io.quarkus.example.RenameFolderRequest;
import io.quarkus.example.ShareLinkInfo;
import io.quarkus.example.UsageStatsRequest;
import io.quarkus.example.UsageStatsResponse;
import io.quarkus.example.UserUsage;
import io.quarkus.grpc.GrpcService;
import io.quarkus.security.identity.SecurityIdentity;
import io.smallrye.common.annotation.RunOnVirtualThread;
import io.smallrye.mutiny.Uni;
import jakarta.annotation.security.RolesAllowed;
import jakarta.inject.Inject;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.lang3.StringUtils;

import java.security.Principal;
import java.time.Duration;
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
    private final FolderCatalog folders;
    private final ShareCatalog shares;
    private final UsageCatalog usage;
    private final FileMaintenance maintenance;
    private final ThumbnailService thumbnails;
    private final SecurityIdentity identity;

    @Inject
    public FileInfoService(final RustfsService storage, final FileCatalog catalog, final FolderCatalog folders,
                           final ShareCatalog shares, final UsageCatalog usage,
                           final FileMaintenance maintenance, final ThumbnailService thumbnails,
                           final SecurityIdentity identity) {
        this.shares = shares;
        this.usage = usage;
        this.storage = storage;
        this.catalog = catalog;
        this.folders = folders;
        this.maintenance = maintenance;
        this.thumbnails = thumbnails;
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
        } catch (final CatalogException e) {
            log.debug("{} refused: {}", operation, e.getMessage(), e);
            return Uni.createFrom().item(failure.apply(e.getMessage()));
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

            final String owner = this.getUsername();
            final UUID folderId = this.optionalFolder(owner, request.getFolderUuid());
            final FileEntity file = this.catalog.createPending(owner, folderId, filename, size, contentType);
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
            this.thumbnails.requestFor(file);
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
            final String owner = this.getUsername();
            final List<FileEntity> trash = this.catalog.trashOf(owner);
            trash.forEach(this.maintenance::purge);
            final List<FolderEntity> trashedFolders = this.folders.trashOf(owner);
            trashedFolders.forEach(folder -> this.maintenance.purgeFolder(folder.getId()));
            return result(true, (trash.size() + trashedFolders.size()) + " item(s) deleted for good");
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
            final String owner = this.getUsername();
            final int limit = request.getLimit() > 0 ? Math.min(request.getLimit(), MAX_PAGE_SIZE) : 20;
            final UUID folderId = this.optionalFolder(owner, request.getFolderUuid());
            final UUID afterId = FileCatalog.parseUuid(request.getLastUuid()).orElse(null);
            final FileCatalog.FileQuery query = new FileCatalog.FileQuery(request.getTrash(), request.getSearch(),
                    FileCategory.fromFilter(request.getFilter()), folderId, afterId, limit,
                    FileSort.fromRequest(request.getSort()));
            final FileCatalog.Page page = this.catalog.list(owner, query);

            final ListUserFilesResponse.Builder response = ListUserFilesResponse.newBuilder()
                    .setSuccess(true)
                    .setHasMore(page.hasMore())
                    .addAllFiles(page.files().stream().map(this::toFileInfo).toList());
            // Folders come first, on the first page only
            if (afterId == null) {
                final List<FolderEntity> shownFolders = request.getTrash() ? this.folders.trashOf(owner)
                        : query.isFlat() ? List.of() : this.folders.children(owner, folderId);
                response.addAllFolders(shownFolders.stream().map(FileInfoService::toFolderInfo).toList());
            }
            if (folderId != null && !request.getTrash() && !query.isFlat()) {
                response.addAllPath(this.folders.path(owner, folderId).stream().map(FileInfoService::toFolderInfo).toList());
            }
            return response.build();
        }, message -> ListUserFilesResponse.newBuilder().setSuccess(false).setMessage(message).build());
    }

    private static FolderInfo toFolderInfo(final FolderEntity folder) {
        return FolderInfo.newBuilder()
                .setUuid(folder.getId().toString())
                .setName(folder.getName())
                .setParentUuid(folder.getParentId() == null ? "" : folder.getParentId().toString())
                .setCreatedAt(folder.getCreatedAt().toEpochMilli())
                .setDeletedAt(folder.isTrashed() ? folder.getDeletedAt().toEpochMilli() : 0)
                .build();
    }

    /**
     * Folder designated by a request field: null when empty (the root). A folder that is
     * not one of the user's, or is in the trash, is refused.
     */
    private UUID optionalFolder(final String owner, final String uuid) {
        if (StringUtils.isBlank(uuid)) {
            return null;
        }
        return FileCatalog.parseUuid(uuid)
                .filter(id -> FolderCatalog.isActive(owner, id))
                .orElseThrow(() -> new CatalogException("Folder not found"));
    }

    @RolesAllowed({USER, ADMIN})
    @RunOnVirtualThread
    @Override
    public Uni<CreateFolderResponse> createFolder(final CreateFolderRequest request) {
        return respond("Create folder", () -> {
            final String owner = this.getUsername();
            final FolderEntity folder = this.folders.create(owner, this.optionalFolder(owner, request.getParentUuid()),
                    request.getName());
            return CreateFolderResponse.newBuilder()
                    .setSuccess(true)
                    .setMessage("Folder created")
                    .setFolder(toFolderInfo(folder))
                    .build();
        }, message -> CreateFolderResponse.newBuilder().setSuccess(false).setMessage(message).build());
    }

    @RolesAllowed({USER, ADMIN})
    @RunOnVirtualThread
    @Override
    public Uni<FileOperationResponse> renameFolder(final RenameFolderRequest request) {
        return respond("Rename folder", () -> FileCatalog.parseUuid(request.getUuid())
                        .filter(id -> this.folders.rename(this.getUsername(), id, request.getName()))
                        .map(id -> result(true, "Folder renamed"))
                        .orElseGet(() -> failed("Folder not found")),
                FileInfoService::failed);
    }

    /**
     * Moves a folder and everything under it to the trash.
     */
    @RolesAllowed({USER, ADMIN})
    @RunOnVirtualThread
    @Override
    public Uni<FileOperationResponse> deleteFolder(final FileRef request) {
        return respond("Delete folder", () -> FileCatalog.parseUuid(request.getUuid())
                        .filter(id -> this.folders.trash(this.getUsername(), id))
                        .map(id -> result(true, "Folder moved to the trash"))
                        .orElseGet(() -> failed("Folder not found")),
                FileInfoService::failed);
    }

    @RolesAllowed({USER, ADMIN})
    @RunOnVirtualThread
    @Override
    public Uni<FileOperationResponse> restoreFolder(final FileRef request) {
        return respond("Restore folder", () -> FileCatalog.parseUuid(request.getUuid())
                        .filter(id -> this.folders.restore(this.getUsername(), id))
                        .map(id -> result(true, "Folder restored"))
                        .orElseGet(() -> failed("Folder not found in the trash")),
                FileInfoService::failed);
    }

    /**
     * Deletes for good a folder in the trash, with what was trashed with it.
     */
    @RolesAllowed({USER, ADMIN})
    @RunOnVirtualThread
    @Override
    public Uni<FileOperationResponse> purgeFolder(final FileRef request) {
        return respond("Permanent folder delete", () -> FileCatalog.parseUuid(request.getUuid())
                        .flatMap(id -> this.folders.find(this.getUsername(), id))
                        .filter(folder -> folder.isTrashed() && folder.getTrashedBy() == null)
                        .map(folder -> {
                            this.maintenance.purgeFolder(folder.getId());
                            return result(true, "Folder deleted for good");
                        })
                        .orElseGet(() -> failed("Folder not found in the trash")),
                FileInfoService::failed);
    }

    @RolesAllowed({USER, ADMIN})
    @RunOnVirtualThread
    @Override
    public Uni<FileOperationResponse> moveFile(final MoveRequest request) {
        return respond("Move file", () -> {
            final String owner = this.getUsername();
            final UUID folderId = this.optionalFolder(owner, request.getFolderUuid());
            return FileCatalog.parseUuid(request.getUuid())
                    .filter(id -> this.catalog.move(owner, id, folderId))
                    .map(id -> result(true, "File moved"))
                    .orElseGet(() -> failed(NOT_FOUND));
        }, FileInfoService::failed);
    }

    @RolesAllowed({USER, ADMIN})
    @RunOnVirtualThread
    @Override
    public Uni<FileOperationResponse> moveFolder(final MoveRequest request) {
        return respond("Move folder", () -> {
            final String owner = this.getUsername();
            final UUID parentId = this.optionalFolder(owner, request.getFolderUuid());
            return FileCatalog.parseUuid(request.getUuid())
                    .filter(id -> this.folders.move(owner, id, parentId))
                    .map(id -> result(true, "Folder moved"))
                    .orElseGet(() -> failed("Folder not found"));
        }, FileInfoService::failed);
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
                .setFolderUuid(file.getFolderId() == null ? "" : file.getFolderId().toString())
                .setThumbnailUrl(this.thumbnails.url(file).orElse(""))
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

    private static ShareLinkInfo toShareLinkInfo(final ShareLinkEntity link) {
        return ShareLinkInfo.newBuilder()
                .setUuid(link.getId().toString())
                .setToken(link.getToken())
                .setCreatedAt(link.getCreatedAt().toEpochMilli())
                .setExpiresAt(link.getExpiresAt() == null ? 0 : link.getExpiresAt().toEpochMilli())
                .setHasPassword(link.getPasswordHash() != null)
                .setDownloadCount(link.getDownloadCount())
                .setLastAccessAt(link.getLastAccessAt() == null ? 0 : link.getLastAccessAt().toEpochMilli())
                .build();
    }

    /**
     * Creates a public link to a file; anyone with the link can read the file.
     */
    @RolesAllowed({USER, ADMIN})
    @RunOnVirtualThread
    @Override
    public Uni<CreateShareLinkResponse> createShareLink(final CreateShareLinkRequest request) {
        return respond("Share", () -> {
            final UUID fileId = FileCatalog.parseUuid(request.getFileUuid())
                    .orElseThrow(() -> new CatalogException(NOT_FOUND));
            final Duration validity = request.getExpiresInDays() > 0 ? Duration.ofDays(request.getExpiresInDays()) : null;
            final ShareLinkEntity link = this.shares.create(this.getUsername(), fileId, validity, request.getPassword());
            return CreateShareLinkResponse.newBuilder()
                    .setSuccess(true)
                    .setMessage("Link created")
                    .setLink(toShareLinkInfo(link))
                    .build();
        }, message -> CreateShareLinkResponse.newBuilder().setSuccess(false).setMessage(message).build());
    }

    @RolesAllowed({USER, ADMIN})
    @RunOnVirtualThread
    @Override
    public Uni<ListShareLinksResponse> listShareLinks(final FileRef request) {
        return respond("List links", () -> ListShareLinksResponse.newBuilder()
                        .setSuccess(true)
                        .addAllLinks(FileCatalog.parseUuid(request.getUuid())
                                .map(fileId -> this.shares.linksOf(this.getUsername(), fileId))
                                .orElse(List.of())
                                .stream().map(FileInfoService::toShareLinkInfo).toList())
                        .build(),
                message -> ListShareLinksResponse.newBuilder().setSuccess(false).setMessage(message).build());
    }

    @RolesAllowed({USER, ADMIN})
    @RunOnVirtualThread
    @Override
    public Uni<FileOperationResponse> revokeShareLink(final FileRef request) {
        return respond("Revoke link", () -> FileCatalog.parseUuid(request.getUuid())
                        .filter(id -> this.shares.revoke(this.getUsername(), id))
                        .map(id -> result(true, "Link revoked"))
                        .orElseGet(() -> failed("Link not found")),
                FileInfoService::failed);
    }

    /**
     * Storage used by each user. Administrators only.
     */
    @RolesAllowed(ADMIN)
    @RunOnVirtualThread
    @Override
    public Uni<UsageStatsResponse> getUsageStats(final UsageStatsRequest request) {
        return respond("Usage statistics", () -> {
            final List<UsageCatalog.UserUsage> users = this.usage.usage();
            return UsageStatsResponse.newBuilder()
                    .setSuccess(true)
                    .setTotalBytes(users.stream().mapToLong(UsageCatalog.UserUsage::totalBytes).sum())
                    .addAllUsers(users.stream().map(user -> UserUsage.newBuilder()
                            .setUsername(user.username())
                            .setFiles(user.files())
                            .setBytes(user.bytes())
                            .setTrashFiles(user.trashFiles())
                            .setTrashBytes(user.trashBytes())
                            .setFolders(user.folders())
                            .setShareLinks(user.shareLinks())
                            .build()).toList())
                    .build();
        }, message -> UsageStatsResponse.newBuilder().setSuccess(false).setMessage(message).build());
    }
}
