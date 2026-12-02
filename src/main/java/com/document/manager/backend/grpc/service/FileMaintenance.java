package com.document.manager.backend.grpc.service;

import com.document.manager.backend.grpc.config.GrpcConfig;
import com.document.manager.backend.grpc.entity.FileEntity;
import io.quarkus.runtime.StartupEvent;
import io.quarkus.scheduler.Scheduled;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.event.Observes;
import jakarta.inject.Inject;
import lombok.extern.slf4j.Slf4j;

import java.time.Instant;
import java.util.List;
import java.util.Set;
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
    private final GrpcConfig config;

    @Inject
    FileMaintenance(final RustfsService storage, final FileCatalog catalog, final GrpcConfig config) {
        this.storage = storage;
        this.catalog = catalog;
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
            if (object.size() > 0 && !known.contains(object.key())) {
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

        List<FileEntity> batch;
        int purged = 0;
        while (!(batch = this.catalog.expired(trashedBefore, pendingBefore)).isEmpty()) {
            batch.forEach(this::purge);
            purged += batch.size();
        }
        if (purged > 0) {
            log.info("Deleted {} expired file(s)", purged);
        }
    }

    /**
     * Deletes a file for good: the object first, so that a failure leaves the row and
     * the next run retries.
     */
    void purge(final FileEntity file) {
        this.storage.delete(file.getObjectKey());
        this.catalog.delete(file.getId());
    }
}
