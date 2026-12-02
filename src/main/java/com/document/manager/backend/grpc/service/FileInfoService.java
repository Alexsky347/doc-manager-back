package com.document.manager.backend.grpc.service;

import io.quarkus.example.CreateUploadUrlRequest;
import io.quarkus.example.CreateUploadUrlResponse;
import io.quarkus.example.FileInfo;
import io.quarkus.example.FileService;
import io.quarkus.example.GetDownloadUrlRequest;
import io.quarkus.example.GetDownloadUrlResponse;
import io.quarkus.example.ListUserFilesRequest;
import io.quarkus.example.ListUserFilesResponse;
import io.quarkus.grpc.GrpcService;
import io.quarkus.security.identity.SecurityIdentity;
import io.smallrye.common.annotation.RunOnVirtualThread;
import io.smallrye.mutiny.Uni;
import jakarta.annotation.security.RolesAllowed;
import jakarta.inject.Inject;
import lombok.extern.slf4j.Slf4j;

import java.security.Principal;

import static com.document.manager.backend.grpc.security.Role.ADMIN;
import static com.document.manager.backend.grpc.security.Role.USER;

@GrpcService
@Slf4j
public class FileInfoService implements FileService {


    private final RustfsService rustfsService;
    private final SecurityIdentity identity;

    @Inject
    public FileInfoService(final RustfsService rustfsService, final SecurityIdentity identity) {
        this.rustfsService = rustfsService;
        this.identity = identity;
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

    /**
     * First half of an upload: returns a presigned PUT URL. The browser then sends the
     * file straight to the storage, so its content never goes through the backend.
     */
    @RolesAllowed({USER, ADMIN})
    @Override
    @RunOnVirtualThread
    public Uni<CreateUploadUrlResponse> createUploadUrl(final CreateUploadUrlRequest request) {
        return Uni.createFrom().item(this::getUsername)
                .onItem().transformToUni(user ->
                        this.rustfsService.createUploadUrl(user, request.getFilename(), request.getSize(), request.getContentType()))
                .onItem().transform(ticket -> CreateUploadUrlResponse.newBuilder()
                        .setSuccess(true)
                        .setMessage("Upload URL created")
                        .setUuid(ticket.uuid())
                        .setUploadUrl(ticket.uploadUrl())
                        .setContentType(ticket.contentType())
                        .setExpiresAt(ticket.expiresAt().toEpochMilli())
                        .build())
                .onFailure().recoverWithItem(th -> {
                    log.error("Create upload URL failed", th);
                    return CreateUploadUrlResponse.newBuilder()
                            .setSuccess(false)
                            .setMessage("Upload failed: " + th.getMessage())
                            .build();
                });
    }

    /**
     * Presigned GET URL for one of the user's files, to display or download it.
     */
    @RolesAllowed({USER, ADMIN})
    @Override
    @RunOnVirtualThread
    public Uni<GetDownloadUrlResponse> getDownloadUrl(final GetDownloadUrlRequest request) {
        return Uni.createFrom().item(this::getUsername)
                .onItem().transformToUni(user ->
                        this.rustfsService.createDownloadUrl(user, request.getUuid(), !request.getInline()))
                .onItem().transform(url -> url
                        .map(value -> GetDownloadUrlResponse.newBuilder().setSuccess(true).setUrl(value))
                        .orElseGet(() -> GetDownloadUrlResponse.newBuilder()
                                .setSuccess(false)
                                .setMessage("File not found with uuid: " + request.getUuid()))
                        .build())
                .onFailure().recoverWithItem(th -> {
                    log.error("Create download URL failed", th);
                    return GetDownloadUrlResponse.newBuilder()
                            .setSuccess(false)
                            .setMessage("Download failed: " + th.getMessage())
                            .build();
                });
    }

    /**
     * Implementation of the deleteFile method from the FileService interface.
     */
    @RolesAllowed({USER, ADMIN})
    @RunOnVirtualThread
    @Override
    public Uni<io.quarkus.example.FileOperationResponse> deleteFile(final io.quarkus.example.FileDeleteRequest request) {
        final String uuid = request.getUuid();

        return Uni.createFrom().item(this::getUsername)
                .onItem().transformToUni(user ->
                        this.rustfsService.findObjectName(user, uuid)
                                .onItem().transformToUni(found -> {
                                    if (found.isEmpty()) {
                                        return Uni.createFrom().item(io.quarkus.example.FileOperationResponse.newBuilder()
                                                .setSuccess(false)
                                                .setMessage("File not found with uuid: " + uuid)
                                                .build());
                                    }
                                    return this.rustfsService.deleteFile(found.get())
                                            .onItem().transform(success -> io.quarkus.example.FileOperationResponse.newBuilder()
                                                    .setSuccess(success)
                                                    .setMessage(success ? "File deleted successfully" : "Failed to delete file")
                                                    .build());
                                })
                )
                .onFailure().recoverWithItem(th -> {
                    log.error("Delete failed", th);
                    return io.quarkus.example.FileOperationResponse.newBuilder()
                            .setSuccess(false)
                            .setMessage("Delete failed: " + th.getMessage())
                            .build();
                });
    }

    /**
     * Implementation of the renameFile method from the FileService interface.
     */
    @RunOnVirtualThread
    @RolesAllowed({USER, ADMIN})
    @Override
    public Uni<io.quarkus.example.FileOperationResponse> renameFile(final io.quarkus.example.FileRenameRequest request) {
        final String uuid = request.getUuid();
        final String newFilename = request.getNewFilename();

        return Uni.createFrom().item(this::getUsername)
                .onItem().transformToUni(user ->
                        this.rustfsService.findObjectName(user, uuid)
                                .onItem().transformToUni(found -> {
                                    if (found.isEmpty()) {
                                        return Uni.createFrom().item(io.quarkus.example.FileOperationResponse.newBuilder()
                                                .setSuccess(false)
                                                .setMessage("File not found with uuid: " + uuid)
                                                .build());
                                    }
                                    return this.rustfsService.renameFile(found.get(), newFilename, user)
                                            .onItem().transform(success -> io.quarkus.example.FileOperationResponse.newBuilder()
                                                    .setSuccess(success)
                                                    .setMessage(success ? "File renamed successfully" : "Failed to rename file")
                                                    .build());
                                })
                )
                .onFailure().recoverWithItem(th -> {
                    log.error("Rename failed", th);
                    return io.quarkus.example.FileOperationResponse.newBuilder()
                            .setSuccess(false)
                            .setMessage("Rename failed: " + th.getMessage())
                            .build();
                });
    }

    /**
     * Implementation of the listUserFiles method from the FileService interface.
     * Lists all files for a specific user from RustFS storage with support for:
     * - Search filtering by filename
     * - File type filtering (all, images, documents)
     * - Cursor-based pagination using UUID
     * - Configurable page limit
     */
    @RunOnVirtualThread
    @RolesAllowed({USER, ADMIN})
    @Override
    public Uni<ListUserFilesResponse> listUserFiles(final ListUserFilesRequest request) {
        return Uni.createFrom().item(this::getUsername)
                .onItem().transformToUni(username -> {
                    // Extract request parameters
                    final String search = request.getSearch();
                    final String filter = request.getFilter();
                    final String lastUuid = request.getLastUuid();
                    final int limit = request.getLimit() > 0 ? request.getLimit() : 20; // Default to 20

                    return this.rustfsService.listUserFiles(username, lastUuid, search, filter, limit)
                            .onItem().transform(result -> {
                                final ListUserFilesResponse.Builder responseBuilder = ListUserFilesResponse.newBuilder()
                                        .setSuccess(true)
                                        .setMessage("Files retrieved successfully for user: " + username)
                                        .setHasMore(result.hasMore()); // Set the has_more flag

                                // Convert from DTO FileInfo to gRPC FileInfo
                                responseBuilder.addAllFiles(result.files().stream().map(file -> FileInfo.newBuilder()
                                        .setObjectName(file.objectName())
                                        .setFilename(file.filename())
                                        .setSize(file.size())
                                        .setLastModified(file.lastModified().getTime())
                                        .setFileUrl(file.fileUrl())
                                        .setUuid(file.uuid())
                                        .build()).toList());

                                return responseBuilder.build();
                            });
                })
                .onFailure().recoverWithItem(th -> {
                    log.error("List files failed", th);
                    return ListUserFilesResponse.newBuilder()
                            .setSuccess(false)
                            .setMessage("Failed to retrieve files: " + th.getMessage())
                            .setHasMore(false)
                            .build();
                });
    }

    /**
     * Implementation of the getFileCounts method from the FileService interface.
     * Returns statistics about user's files including:
     * - Total number of files
     * - Count of images
     * - Count of documents
     * Supports optional search filtering by filename.
     */
    @RunOnVirtualThread
    @RolesAllowed({USER, ADMIN})
    @Override
    public Uni<io.quarkus.example.GetFileCountsResponse> getFileCounts(final io.quarkus.example.GetFileCountsRequest request) {
        return Uni.createFrom().item(this::getUsername)
                .onItem().transformToUni(username -> {
                    final String search = request.getSearch();

                    return this.rustfsService.getFileCounts(username, search)
                            .onItem().transform(result ->
                                    io.quarkus.example.GetFileCountsResponse.newBuilder()
                                            .setTotal(result.total())
                                            .setImages(result.images())
                                            .setDocuments(result.documents())
                                            .build()
                            );
                })
                .onFailure().recoverWithItem(th -> {
                    log.error("Get file counts failed", th);
                    return io.quarkus.example.GetFileCountsResponse.newBuilder()
                            .setTotal(0)
                            .setImages(0)
                            .setDocuments(0)
                            .build();
                });
    }
}