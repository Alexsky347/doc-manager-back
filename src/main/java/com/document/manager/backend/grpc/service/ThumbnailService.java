package com.document.manager.backend.grpc.service;

import com.document.manager.backend.grpc.config.GrpcConfig;
import com.document.manager.backend.grpc.entity.FileCategory;
import com.document.manager.backend.grpc.entity.FileEntity;
import com.document.manager.backend.grpc.entity.ThumbnailState;
import io.quarkus.scheduler.Scheduled;
import jakarta.annotation.PreDestroy;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import lombok.extern.slf4j.Slf4j;
import software.amazon.awssdk.core.exception.SdkException;

import java.io.IOException;
import java.util.Optional;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Makes the thumbnails of uploaded images and stores them next to the files. One image at a
 * time, in the background: an upload never waits for its thumbnail, and memory stays low on
 * a small server. Images whose thumbnail could not be made yet (storage unavailable, files
 * uploaded before thumbnails existed) are picked up by a periodic job.
 */
@ApplicationScoped
@Slf4j
public class ThumbnailService {

    private static final int CATCH_UP_BATCH = 50;

    private final RustfsService storage;
    private final FileCatalog catalog;
    private final GrpcConfig.Thumbnails config;
    private final ExecutorService worker = Executors.newSingleThreadExecutor(Thread.ofVirtual().name("thumbnails").factory());

    @Inject
    ThumbnailService(final RustfsService storage, final FileCatalog catalog, final GrpcConfig config) {
        this.storage = storage;
        this.catalog = catalog;
        this.config = config.thumbnails();
    }

    @PreDestroy
    void close() {
        this.worker.shutdownNow();
    }

    /**
     * Queues the thumbnail of a file just uploaded; does nothing for files that are not images.
     */
    void requestFor(final FileEntity file) {
        if (file.getCategory() == FileCategory.IMAGE) {
            this.worker.execute(() -> this.make(file));
        }
    }

    @Scheduled(every = "2m", delayed = "1m", concurrentExecution = Scheduled.ConcurrentExecution.SKIP)
    void catchUp() {
        this.catalog.withoutThumbnail(CATCH_UP_BATCH).forEach(this::make);
    }

    /**
     * Stores the thumbnail and records the outcome. A storage failure records nothing, so
     * that the periodic job tries again.
     */
    void make(final FileEntity file) {
        if (file.getSize() > this.config.maxSourceSize()) {
            this.catalog.setThumbnail(file.getId(), ThumbnailState.NONE);
            return;
        }
        final String key = RustfsService.thumbnailKey(file.getId());
        try {
            final Optional<byte[]> thumbnail = ThumbnailMaker.make(this.storage.read(file.getObjectKey()), this.config.maxSide());
            if (thumbnail.isEmpty()) {
                log.info("No thumbnail for file {} ({}): not an image format the server reads, or too big",
                        file.getId(), file.getFilename());
                this.catalog.setThumbnail(file.getId(), ThumbnailState.NONE);
                return;
            }
            this.storage.write(key, thumbnail.get(), "image/jpeg");
            if (!this.catalog.setThumbnail(file.getId(), ThumbnailState.READY)) {
                // Deleted for good meanwhile
                this.storage.delete(key);
            }
        } catch (final SdkException e) {
            log.warn("Thumbnail of file {} not made, the storage failed; will retry", file.getId(), e);
        } catch (final IOException | RuntimeException e) {
            log.warn("Thumbnail of file {} ({}) not made, the image cannot be read", file.getId(), file.getFilename(), e);
            this.catalog.setThumbnail(file.getId(), ThumbnailState.NONE);
        } catch (final OutOfMemoryError e) {
            // The decoded image is unreachable once here, so its memory can be reclaimed.
            // Recorded so that the periodic job does not decode it again.
            log.error("Thumbnail of file {} ({}, {} bytes) not made, decoding the image needs too much memory",
                    file.getId(), file.getFilename(), file.getSize(), e);
            this.catalog.setThumbnail(file.getId(), ThumbnailState.NONE);
        }
    }

    /**
     * Presigned URL of the thumbnail, empty while there is none.
     */
    Optional<String> url(final FileEntity file) {
        if (file.getThumbnail() != ThumbnailState.READY) {
            return Optional.empty();
        }
        return Optional.of(this.storage.presignDownload(RustfsService.thumbnailKey(file.getId()), "thumbnail.jpg", false));
    }
}
