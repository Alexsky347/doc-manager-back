package com.document.manager.backend.grpc.service;

import com.document.manager.backend.grpc.entity.FileEntity;
import com.document.manager.backend.grpc.entity.FolderEntity;
import io.quarkus.narayana.jta.QuarkusTransaction;
import io.quarkus.test.InjectMock;
import io.quarkus.test.junit.QuarkusTest;
import jakarta.inject.Inject;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;

/**
 * Against a real PostgreSQL started by Dev Services; the object storage is mocked.
 */
@QuarkusTest
class FileMaintenanceTest {

    // More than one purge batch
    private static final int TRASHED_FILES = 150;

    @Inject
    FileMaintenance maintenance;

    @Inject
    FileCatalog files;

    @Inject
    FolderCatalog folders;

    @InjectMock
    RustfsService storage;

    @BeforeEach
    void cleanDatabase() {
        QuarkusTransaction.requiringNew().run(() -> {
            FileEntity.deleteAll();
            FolderEntity.deleteAll();
        });
    }

    private FileEntity uploaded(final String owner, final UUID folderId, final String filename) {
        final FileEntity file = this.files.createPending(owner, folderId, filename, 10, "text/plain");
        this.files.activate(file.getId());
        return file;
    }

    @Test
    void emptyTrash_WhenTheTrashHoldsSeveralBatches_DeletesEverythingOfTheOwnerOnly() {
        QuarkusTransaction.requiringNew().run(() -> {
            for (int i = 0; i < TRASHED_FILES; i++) {
                this.files.setTrashed("alice", this.uploaded("alice", null, "old" + i + ".txt").getId(), true);
            }
        });
        final FolderEntity work = this.folders.create("alice", null, "Work");
        this.uploaded("alice", work.getId(), "plan.txt");
        this.folders.trash("alice", work.getId());
        final FileEntity kept = this.uploaded("alice", null, "keep.txt");
        final FileEntity bobs = this.uploaded("bob", null, "bob.txt");
        this.files.setTrashed("bob", bobs.getId(), true);

        // Each file deleted on its own, plus the folder
        assertEquals(TRASHED_FILES + 1, this.maintenance.emptyTrash("alice"));

        assertEquals(0, this.files.count("alice", null).trash());
        assertTrue(this.files.find("alice", kept.getId()).isPresent());
        assertTrue(this.files.find("bob", bobs.getId()).isPresent());
        assertEquals(1, this.files.count("bob", null).trash());
        // The objects of the trashed files and of the folder content
        verify(this.storage, times(TRASHED_FILES + 1)).delete(anyString());
    }
}
