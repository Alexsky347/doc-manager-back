package com.document.manager.backend.grpc.service;

import com.document.manager.backend.grpc.config.GrpcConfig;
import com.document.manager.backend.grpc.entity.FileEntity;
import com.document.manager.backend.grpc.entity.FolderEntity;
import com.document.manager.backend.grpc.entity.ThumbnailState;
import io.quarkus.runtime.StartupEvent;
import io.quarkus.scheduler.Scheduled;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.event.Observes;
import jakarta.inject.Inject;
import lombok.extern.slf4j.Slf4j;

import java.time.Instant;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Keeps the storage and the catalog in step: at start-up, imports objects that have no
 * database row; every hour, deletes for good what stayed too long in the trash and uploads
 * that were never confirmed.
 */
@ApplicationScoped
@Slf4j
public class FileMaintenance {

    private final RustfsService storage;
    private final FileCatalog catalog;
    private final FolderCatalog folders;
    private final GrpcConfig config;

    @Inject
    FileMaintenance(final RustfsService storage, final FileCatalog catalog, final FolderCatalog folders,
                    final GrpcConfig config) {
        this.storage = storage;
        this.catalog = catalog;
        this.folders = folders;
        this.config = config;
    }

    void onStart(@Observes final StartupEvent event) {
        if (!this.config.rustfs().initAtStart()) {
            return;
        }
        this.storage.ensureBucket();
        this.importUntrackedObjects();
    }

    /**
     * Files uploaded before the catalog existed only live in the storage.
     */
    void importUntrackedObjects() {
        final Set<String> known = this.catalog.objectKeys();
        final AtomicInteger imported = new AtomicInteger();
        this.storage.forEachObject(object -> {
            if (object.size() > 0 && !known.contains(object.key())
                    && !object.key().startsWith(RustfsService.THUMBNAIL_PREFIX)) {
                this.catalog.importObject(object.key(), object.size(), object.lastModified());
                imported.incrementAndGet();
            }
        });
        if (imported.get() > 0) {
            log.info("Imported {} file(s) found in the storage into the catalog", imported.get());
        }
    }

    @Scheduled(every = "1h", delayed = "5m", concurrentExecution = Scheduled.ConcurrentExecution.SKIP)
    void purgeExpired() {
        final Instant now = Instant.now();
        final Instant trashedBefore = now.minus(this.config.files().trashRetention());
        final Instant pendingBefore = now.minus(this.config.files().pendingUploadExpiry());

        final List<FolderEntity> expiredFolders = this.folders.expired(trashedBefore);
        expiredFolders.forEach(folder -> this.purgeFolder(folder.getId()));
        int purged = expiredFolders.size();

        List<FileEntity> batch;
        while (!(batch = this.catalog.expired(trashedBefore, pendingBefore)).isEmpty()) {
            batch.forEach(this::purge);
            purged += batch.size();
        }
        if (purged > 0) {
            log.info("Deleted {} expired file(s) and folder(s)", purged);
        }
    }

    /**
     * Deletes for good what {@code owner} has in the trash, files by batches.
     *
     * @return how many files and folders were deleted (a folder counts for one, whatever it holds)
     */
    int emptyTrash(final String owner) {
        int purged = 0;
        List<FileEntity> batch;
        while (!(batch = this.catalog.trashOf(owner)).isEmpty()) {
            batch.forEach(this::purge);
            purged += batch.size();
        }
        final List<FolderEntity> trashedFolders = this.folders.trashOf(owner);
        trashedFolders.forEach(folder -> this.purgeFolder(folder.getId()));
        return purged + trashedFolders.size();
    }

    /**
     * Deletes a file for good: the object first, so that a failure leaves the row and
     * the next run retries.
     */
    void purge(final FileEntity file) {
        this.deleteContent(file);
        this.catalog.delete(file.getId());
    }

    /**
     * Deletes for good a folder deleted on its own, with what was trashed with it. Contents
     * first: a failure leaves the rows and the next run retries.
     */
    void purgeFolder(final UUID folderId) {
        this.folders.filesTrashedWith(folderId).forEach(this::deleteContent);
        this.folders.delete(folderId);
    }

    private void deleteContent(final FileEntity file) {
        this.storage.delete(file.getObjectKey());
        if (file.getThumbnail() == ThumbnailState.READY) {
            this.storage.delete(RustfsService.thumbnailKey(file.getId()));
        }
    }
}
