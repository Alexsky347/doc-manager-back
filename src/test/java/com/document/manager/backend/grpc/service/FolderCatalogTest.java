package com.document.manager.backend.grpc.service;

import com.document.manager.backend.grpc.entity.FileEntity;
import com.document.manager.backend.grpc.entity.FolderEntity;
import io.quarkus.narayana.jta.QuarkusTransaction;
import io.quarkus.test.junit.QuarkusTest;
import jakarta.inject.Inject;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Against a real PostgreSQL started by Dev Services, schema from the Flyway migrations.
 */
@QuarkusTest
class FolderCatalogTest {

    @Inject
    FolderCatalog folders;

    @Inject
    FileCatalog files;

    @BeforeEach
    void cleanDatabase() {
        QuarkusTransaction.requiringNew().run(() -> {
            FileEntity.deleteAll();
            FolderEntity.deleteAll();
        });
    }

    private FileEntity uploaded(final UUID folderId, final String filename) {
        final FileEntity file = this.files.createPending("alice", folderId, filename, 10, "text/plain");
        this.files.activate(file.getId());
        return file;
    }

    private List<String> filesIn(final UUID folderId) {
        return this.files.list("alice", new FileCatalog.FileQuery(false, null, null, folderId, null, 50))
                .files().stream().map(FileEntity::getFilename).toList();
    }

    private List<String> folderNames(final UUID parentId) {
        return this.folders.children("alice", parentId).stream().map(FolderEntity::getName).toList();
    }

    @Test
    void foldersHoldTheirOwnFilesAndSubFolders() {
        final FolderEntity work = this.folders.create("alice", null, "Work");
        final FolderEntity reports = this.folders.create("alice", work.getId(), "Reports");
        this.uploaded(null, "root.txt");
        this.uploaded(work.getId(), "plan.txt");

        assertEquals(List.of("Work"), this.folderNames(null));
        assertEquals(List.of("Reports"), this.folderNames(work.getId()));
        assertEquals(List.of("root.txt"), this.filesIn(null));
        assertEquals(List.of("plan.txt"), this.filesIn(work.getId()));
        assertEquals(List.of("Work", "Reports"),
                this.folders.path("alice", reports.getId()).stream().map(FolderEntity::getName).toList());
    }

    @Test
    void thePathGoesFromTheRootDownToTheFolderInADeepTree() {
        final List<String> names = List.of("a", "b", "c", "d", "e", "f", "g", "h");
        UUID parentId = null;
        for (final String name : names) {
            // A sibling at each level: only the ancestors are in the path
            this.folders.create("alice", parentId, name + "-sibling");
            parentId = this.folders.create("alice", parentId, name).getId();
        }

        assertEquals(names, this.folders.path("alice", parentId).stream().map(FolderEntity::getName).toList());
        assertTrue(this.folders.path("bob", parentId).isEmpty(), "only the owner sees the path");
    }

    @Test
    void namesAreUniqueAmongSiblingsIgnoringCase() {
        this.folders.create("alice", null, "Photos");

        assertThrows(CatalogException.class, () -> this.folders.create("alice", null, "photos"));
        assertThrows(CatalogException.class, () -> this.folders.create("alice", null, "  "));
        this.folders.create("bob", null, "Photos");
        assertEquals("a-b", this.folders.create("alice", null, "a/b").getName());
    }

    @Test
    void aFolderCannotBeMovedIntoItsOwnSubtree() {
        final FolderEntity a = this.folders.create("alice", null, "A");
        final FolderEntity b = this.folders.create("alice", a.getId(), "B");

        assertThrows(CatalogException.class, () -> this.folders.move("alice", a.getId(), b.getId()));
        assertThrows(CatalogException.class, () -> this.folders.move("alice", a.getId(), a.getId()));
        assertTrue(this.folders.move("alice", b.getId(), null));
        assertEquals(List.of("A", "B"), this.folderNames(null));
    }

    @Test
    void deletingAFolderTrashesItsContentAndRestoringBringsItBack() {
        final FolderEntity work = this.folders.create("alice", null, "Work");
        final FolderEntity reports = this.folders.create("alice", work.getId(), "Reports");
        this.uploaded(work.getId(), "plan.txt");
        this.uploaded(reports.getId(), "q1.txt");
        final FileEntity alreadyTrashed = this.uploaded(reports.getId(), "old.txt");
        this.files.setTrashed("alice", alreadyTrashed.getId(), true);

        assertTrue(this.folders.trash("alice", work.getId()));
        assertTrue(this.folderNames(null).isEmpty());
        // The trash shows the folder and the file deleted on its own, not the content of the folder
        assertEquals(List.of("Work"), this.folders.trashOf("alice").stream().map(FolderEntity::getName).toList());
        assertEquals(List.of("old.txt"), this.files.trashOf("alice").stream().map(FileEntity::getFilename).toList());
        assertEquals(2, this.files.count("alice", null).trash());
        assertEquals(0, this.files.count("alice", null).total());

        assertTrue(this.folders.restore("alice", work.getId()));
        assertEquals(List.of("plan.txt"), this.filesIn(work.getId()));
        assertEquals(List.of("q1.txt"), this.filesIn(reports.getId()));
        assertEquals(List.of("old.txt"), this.files.trashOf("alice").stream().map(FileEntity::getFilename).toList());
    }

    @Test
    void contentTrashedWithAFolderCannotBeRestoredAlone() {
        final FolderEntity work = this.folders.create("alice", null, "Work");
        final FileEntity plan = this.uploaded(work.getId(), "plan.txt");
        this.folders.trash("alice", work.getId());

        assertFalse(this.files.setTrashed("alice", plan.getId(), false));
    }

    @Test
    void restoredItemsWhoseFolderIsGoneGoToTheRoot() {
        final FolderEntity work = this.folders.create("alice", null, "Work");
        final FolderEntity reports = this.folders.create("alice", work.getId(), "Reports");
        final FileEntity plan = this.uploaded(work.getId(), "plan.txt");
        this.files.setTrashed("alice", plan.getId(), true);
        this.folders.trash("alice", reports.getId());
        this.folders.trash("alice", work.getId());

        assertTrue(this.files.setTrashed("alice", plan.getId(), false));
        assertTrue(this.folders.restore("alice", reports.getId()));
        assertEquals(List.of("plan.txt"), this.filesIn(null));
        assertNull(this.folders.find("alice", reports.getId()).orElseThrow().getParentId());
    }

    @Test
    void aRestoredFolderWhoseNameIsTakenGetsASuffix() {
        final FolderEntity first = this.folders.create("alice", null, "Docs");
        this.folders.trash("alice", first.getId());
        this.folders.create("alice", null, "Docs");

        assertTrue(this.folders.restore("alice", first.getId()));
        assertEquals(List.of("Docs", "Docs (2)"), this.folderNames(null));
    }

    @Test
    void purgingAFolderRemovesItsSubtreeAndTheFilesTrashedWithIt() {
        final FolderEntity work = this.folders.create("alice", null, "Work");
        final FolderEntity reports = this.folders.create("alice", work.getId(), "Reports");
        this.uploaded(reports.getId(), "q1.txt");
        this.folders.trash("alice", work.getId());

        assertEquals(List.of("q1.txt"), this.folders.filesTrashedWith(work.getId()).stream()
                .map(FileEntity::getFilename).toList());
        assertTrue(this.folders.expired(Instant.now().plus(1, ChronoUnit.MINUTES)).stream()
                .anyMatch(folder -> folder.getId().equals(work.getId())));

        this.folders.delete(work.getId());
        assertTrue(this.folders.find("alice", reports.getId()).isEmpty());
        assertEquals(0L, QuarkusTransaction.requiringNew().call(() -> FileEntity.count()).longValue());
    }

    @Test
    void delete_WhenASubFolderWasTrashedBeforeIt_ExpectSubFolderKeptInTheTrashAtTheRoot() {
        final FolderEntity work = this.folders.create("alice", null, "Work");
        final FolderEntity reports = this.folders.create("alice", work.getId(), "Reports");
        final FileEntity q1 = this.uploaded(reports.getId(), "q1.txt");
        this.folders.trash("alice", reports.getId());
        this.folders.trash("alice", work.getId());

        assertTrue(this.folders.filesTrashedWith(work.getId()).isEmpty());
        this.folders.delete(work.getId());

        final FolderEntity kept = this.folders.find("alice", reports.getId()).orElseThrow();
        assertTrue(kept.isTrashed());
        assertNull(kept.getParentId());
        assertEquals(List.of("Reports"), this.folders.trashOf("alice").stream().map(FolderEntity::getName).toList());
        assertEquals(reports.getId(), QuarkusTransaction.requiringNew()
                .call(() -> FileEntity.<FileEntity>findById(q1.getId()).getTrashedBy()));

        assertTrue(this.folders.restore("alice", reports.getId()));
        assertEquals(List.of("Reports"), this.folderNames(null));
        assertEquals(List.of("q1.txt"), this.filesIn(reports.getId()));
    }

    @Test
    void filesMoveBetweenFoldersOfTheirOwnerOnly() {
        final FolderEntity work = this.folders.create("alice", null, "Work");
        final FolderEntity bobs = this.folders.create("bob", null, "Bob");
        final FileEntity plan = this.uploaded(null, "plan.txt");

        assertTrue(this.files.move("alice", plan.getId(), work.getId()));
        assertEquals(List.of("plan.txt"), this.filesIn(work.getId()));
        assertThrows(CatalogException.class, () -> this.files.move("alice", plan.getId(), bobs.getId()));
        assertTrue(this.files.move("alice", plan.getId(), null));
        assertEquals(List.of("plan.txt"), this.filesIn(null));
    }
}
