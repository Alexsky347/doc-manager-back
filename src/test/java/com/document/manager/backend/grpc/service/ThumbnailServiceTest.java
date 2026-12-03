package com.document.manager.backend.grpc.service;

import com.document.manager.backend.grpc.config.GrpcConfig;
import com.document.manager.backend.grpc.entity.FileCategory;
import com.document.manager.backend.grpc.entity.FileEntity;
import com.document.manager.backend.grpc.entity.ThumbnailState;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import software.amazon.awssdk.core.exception.SdkClientException;
import software.amazon.awssdk.services.s3.model.NoSuchKeyException;

import java.util.UUID;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class ThumbnailServiceTest {

    private final RustfsService storage = mock(RustfsService.class);
    private final FileCatalog catalog = mock(FileCatalog.class);
    private ThumbnailService service;

    @BeforeEach
    void setUp() {
        final GrpcConfig config = mock(GrpcConfig.class);
        final GrpcConfig.Thumbnails thumbnails = mock(GrpcConfig.Thumbnails.class);
        when(config.thumbnails()).thenReturn(thumbnails);
        when(thumbnails.maxSide()).thenReturn(640);
        when(thumbnails.maxSourceSize()).thenReturn(1_000_000L);
        this.service = new ThumbnailService(this.storage, this.catalog, config);
    }

    @AfterEach
    void tearDown() {
        this.service.close();
    }

    private static FileEntity image() {
        final FileEntity file = new FileEntity();
        file.setId(UUID.randomUUID());
        file.setFilename("photo.jpg");
        file.setObjectKey("alice/photo");
        file.setCategory(FileCategory.IMAGE);
        file.setSize(100);
        return file;
    }

    @Test
    void make_WhenTheObjectIsMissing_RecordsNoThumbnail() {
        final FileEntity file = image();
        when(this.storage.read("alice/photo")).thenThrow(NoSuchKeyException.builder().message("missing").build());

        this.service.make(file);

        verify(this.catalog).setThumbnail(file.getId(), ThumbnailState.NONE);
    }

    @Test
    void make_WhenTheStorageFails_RecordsNothingToRetryLater() {
        final FileEntity file = image();
        when(this.storage.read("alice/photo")).thenThrow(SdkClientException.create("connection refused"));

        this.service.make(file);

        verify(this.catalog, never()).setThumbnail(any(), any());
    }
}
