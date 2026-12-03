package com.document.manager.backend.grpc.service;

import com.document.manager.backend.grpc.entity.FileCategory;
import com.document.manager.backend.grpc.entity.FileEntity;
import com.document.manager.backend.grpc.entity.FolderEntity;
import com.document.manager.backend.grpc.entity.ThumbnailState;
import io.quarkus.narayana.jta.QuarkusTransaction;
import io.quarkus.test.junit.QuarkusTest;
import jakarta.inject.Inject;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Against a real PostgreSQL started by Dev Services, schema from the Flyway migrations.
 */
@QuarkusTest
class FileCatalogTest {

    @Inject
    FileCatalog catalog;

    @BeforeEach
    void cleanDatabase() {
        QuarkusTransaction.requiringNew().run(() -> {
            FileEntity.deleteAll();
            FolderEntity.deleteAll();
        });
    }

    private FileEntity uploaded(final String owner, final String filename) {
        final FileEntity file = this.catalog.createPending(owner, null, filename, 10, "application/octet-stream");
        this.catalog.activate(file.getId());
        return file;
    }

    private static List<String> names(final FileCatalog.Page page) {
        return page.files().stream().map(FileEntity::getFilename).toList();
    }

    @Test
    void pendingUploadsAreNotListed() {
        this.catalog.createPending("alice", null, "not-yet.pdf", 10, "application/pdf");

        assertTrue(this.catalog.list("alice", new FileCatalog.FileQuery(false, null, null, null, null, 20)).files().isEmpty());
        assertEquals(0, this.catalog.count("alice", null).total());
    }

    @Test
    void pagesFollowEachOtherWithoutGapsOrDuplicates() {
        for (int i = 0; i < 5; i++) {
            this.uploaded("alice", "file" + i + ".txt");
        }

        final FileCatalog.Page first = this.catalog.list("alice", new FileCatalog.FileQuery(false, null, null, null, null, 2));
        final UUID cursor = first.files().getLast().getId();
        final FileCatalog.Page second = this.catalog.list("alice", new FileCatalog.FileQuery(false, null, null, null, cursor, 2));
        final FileCatalog.Page third = this.catalog.list("alice", new FileCatalog.FileQuery(false, null, null, null, second.files().getLast().getId(), 2));

        assertTrue(first.hasMore());
        assertTrue(second.hasMore());
        assertFalse(third.hasMore());
        assertEquals(List.of("file4.txt", "file3.txt", "file2.txt", "file1.txt", "file0.txt"),
                java.util.stream.Stream.of(first, second, third).flatMap(page -> names(page).stream()).toList());
    }

    @Test
    void aCursorDeletedMeanwhileEndsTheList() {
        for (int i = 0; i < 5; i++) {
            this.uploaded("alice", "file" + i + ".txt");
        }
        final FileCatalog.Page first = this.catalog.list("alice", new FileCatalog.FileQuery(false, null, null, null, null, 2));
        final UUID cursor = first.files().getLast().getId();
        this.catalog.delete(cursor);

        final FileCatalog.Page next = this.catalog.list("alice", new FileCatalog.FileQuery(false, null, null, null, cursor, 2));

        assertTrue(next.files().isEmpty(), "does not start over from the first page");
        assertFalse(next.hasMore());
    }

    @Test
    void searchAndCategoryFilterNarrowTheListAndCounts() {
        this.uploaded("alice", "Holiday.jpg");
        this.uploaded("alice", "holiday-plan.pdf");
        this.uploaded("alice", "100%_done.txt");

        assertEquals(List.of("holiday-plan.pdf", "Holiday.jpg"),
                names(this.catalog.list("alice", new FileCatalog.FileQuery(false, "HOLIDAY", null, null, null, 20))));
        assertEquals(List.of("Holiday.jpg"),
                names(this.catalog.list("alice", new FileCatalog.FileQuery(false, null, FileCategory.IMAGE, null, null, 20))));
        // % and _ are searched literally
        assertEquals(List.of("100%_done.txt"), names(this.catalog.list("alice", new FileCatalog.FileQuery(false, "%_", null, null, null, 20))));

        final FileCatalog.Counts counts = this.catalog.count("alice", "holiday");
        assertEquals(2, counts.total());
        assertEquals(1, counts.images());
        assertEquals(1, counts.documents());
    }

    @Test
    void trashedFilesMoveFromTheListToTheTrashAndBack() {
        final FileEntity file = this.uploaded("alice", "draft.txt");
        this.uploaded("alice", "keep.txt");

        assertTrue(this.catalog.setTrashed("alice", file.getId(), true));
        assertFalse(this.catalog.setTrashed("alice", file.getId(), true), "already in the trash");
        assertEquals(List.of("keep.txt"), names(this.catalog.list("alice", new FileCatalog.FileQuery(false, null, null, null, null, 20))));
        assertEquals(List.of("draft.txt"), names(this.catalog.list("alice", new FileCatalog.FileQuery(true, null, null, null, null, 20))));
        assertEquals(1, this.catalog.count("alice", null).trash());

        assertTrue(this.catalog.setTrashed("alice", file.getId(), false));
        assertEquals(2, this.catalog.list("alice", new FileCatalog.FileQuery(false, null, null, null, null, 20)).files().size());
    }

    @Test
    void usersNeverReachEachOthersFiles() {
        final FileEntity file = this.uploaded("alice", "secret.txt");

        assertTrue(this.catalog.find("bob", file.getId()).isEmpty());
        assertFalse(this.catalog.rename("bob", file.getId(), "mine.txt"));
        assertFalse(this.catalog.setTrashed("bob", file.getId(), true));
        assertTrue(this.catalog.list("bob", new FileCatalog.FileQuery(false, null, null, null, null, 20)).files().isEmpty());
    }

    @Test
    void expiredTrashAndStaleUploadsAreSelectedForPurge() {
        final FileEntity old = this.uploaded("alice", "old.txt");
        final FileEntity recent = this.uploaded("alice", "recent.txt");
        final FileEntity stale = this.catalog.createPending("alice", null, "never-sent.txt", 10, "text/plain");
        this.catalog.setTrashed("alice", old.getId(), true);
        this.catalog.setTrashed("alice", recent.getId(), true);

        final Instant later = Instant.now().plus(1, ChronoUnit.MINUTES);
        final List<UUID> expired = this.catalog.expired(later, later).stream().map(FileEntity::getId).toList();
        assertTrue(expired.containsAll(List.of(old.getId(), recent.getId(), stale.getId())));

        final Instant earlier = Instant.now().minus(1, ChronoUnit.MINUTES);
        assertTrue(this.catalog.expired(earlier, earlier).isEmpty());
    }

    @Test
    void legacyObjectsAreImportedOnceWithTheirUuidAndName() {
        final String key = "alice/123e4567-e89b-12d3-a456-426614174000-scan.pdf";
        final Instant uploadedAt = Instant.parse("2026-03-01T10:00:00Z");

        this.catalog.importObject(key, 42, uploadedAt);
        this.catalog.importObject(key, 42, uploadedAt);

        final List<FileEntity> files = this.catalog.list("alice", new FileCatalog.FileQuery(false, null, null, null, null, 20)).files();
        assertEquals(1, files.size());
        assertEquals(UUID.fromString("123e4567-e89b-12d3-a456-426614174000"), files.getFirst().getId());
        assertEquals("scan.pdf", files.getFirst().getFilename());
        assertEquals(FileCategory.DOCUMENT, files.getFirst().getCategory());
        assertEquals(uploadedAt, files.getFirst().getCreatedAt());
    }

    private List<String> allPages(final FileSort sort) {
        final List<String> names = new java.util.ArrayList<>();
        UUID cursor = null;
        FileCatalog.Page page;
        do {
            page = this.catalog.list("alice", new FileCatalog.FileQuery(false, null, null, null, cursor, 2, sort));
            names.addAll(names(page));
            cursor = page.files().isEmpty() ? null : page.files().getLast().getId();
        } while (page.hasMore());
        return names;
    }

    @Test
    void everyOrderPagesWithoutGapsOrDuplicates() {
        for (final String name : List.of("b.txt", "a.txt", "d.txt", "c.txt", "e.txt")) {
            final FileEntity file = this.catalog.createPending("alice", null, name, name.charAt(0) * 10L, "text/plain");
            this.catalog.activate(file.getId());
        }
        // Same size: the id decides, pages must still not overlap
        this.catalog.activate(this.catalog.createPending("alice", null, "f.txt", 970, "text/plain").getId());

        assertEquals(List.of("a.txt", "b.txt", "c.txt", "d.txt", "e.txt", "f.txt"), this.allPages(FileSort.NAME));
        assertEquals(6, this.allPages(FileSort.LARGEST).size());
        assertEquals("e.txt", this.allPages(FileSort.LARGEST).getFirst());
        assertEquals(6, new java.util.HashSet<>(this.allPages(FileSort.SMALLEST)).size());
        assertEquals(this.allPages(FileSort.NEWEST).reversed(), this.allPages(FileSort.OLDEST));
        assertEquals(FileSort.NEWEST, FileSort.fromRequest("unknown"));
        assertEquals(FileSort.NAME_DESC, FileSort.fromRequest("name_desc"));
    }

    @Test
    void imagesWaitForTheirThumbnailUntilOneIsRecorded() {
        final FileEntity image = this.uploaded("alice", "photo.jpg");
        this.uploaded("alice", "notes.txt");
        this.catalog.createPending("alice", null, "not-yet.png", 10, "image/png");

        assertEquals(List.of(image.getId()), this.catalog.withoutThumbnail(10).stream().map(FileEntity::getId).toList());

        assertTrue(this.catalog.setThumbnail(image.getId(), ThumbnailState.READY));
        assertTrue(this.catalog.withoutThumbnail(10).isEmpty());
        assertFalse(this.catalog.setThumbnail(UUID.randomUUID(), ThumbnailState.NONE));
    }

    @Test
    void likePatternEscapesWildcards() {
        assertEquals("%100\\%\\_a\\\\b%", FileCatalog.likePattern("100%_A\\b"));
    }

    @Test
    void uploadsBeyondTheQuotaAreRefused() {
        // Default quota: 10 GiB, counting pending uploads
        this.catalog.createPending("alice", null, "big.bin", 10L * 1024 * 1024 * 1024 - 10, "application/octet-stream");
        this.catalog.createPending("alice", null, "fits.bin", 10, "application/octet-stream");

        assertThrows(CatalogException.class,
                () -> this.catalog.createPending("alice", null, "over.bin", 1, "application/octet-stream"));
        assertEquals(10L * 1024 * 1024 * 1024, this.catalog.usedBytes("alice"));
        this.catalog.createPending("bob", null, "other-user.bin", 1, "application/octet-stream");
    }
}
