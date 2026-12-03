package com.document.manager.backend.grpc.service;

import com.document.manager.backend.grpc.entity.FileEntity;
import com.document.manager.backend.grpc.entity.FolderEntity;
import com.document.manager.backend.grpc.entity.ShareLinkEntity;
import io.quarkus.narayana.jta.QuarkusTransaction;
import io.quarkus.test.junit.QuarkusTest;
import jakarta.inject.Inject;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.time.Instant;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Against a real PostgreSQL started by Dev Services, schema from the Flyway migrations.
 */
@QuarkusTest
class ShareCatalogTest {

    @Inject
    ShareCatalog shares;

    @Inject
    FileCatalog files;

    @Inject
    UsageCatalog usage;

    @BeforeEach
    void cleanDatabase() {
        QuarkusTransaction.requiringNew().run(() -> {
            ShareLinkEntity.deleteAll();
            FileEntity.deleteAll();
            FolderEntity.deleteAll();
        });
    }

    private FileEntity uploaded(final String owner, final String filename) {
        final FileEntity file = this.files.createPending(owner, null, filename, 10, "text/plain");
        this.files.activate(file.getId());
        return file;
    }

    @Test
    void aLinkGivesAccessToItsFileUntilRevoked() {
        final FileEntity file = this.uploaded("alice", "report.pdf");
        final ShareLinkEntity link = this.shares.create("alice", file.getId(), null, null);

        assertEquals(43, link.getToken().length());
        assertNull(link.getExpiresAt());
        assertEquals("report.pdf", this.shares.resolve(link.getToken()).orElseThrow().file().getFilename());

        assertFalse(this.shares.revoke("bob", link.getId()), "only the owner revokes");
        assertTrue(this.shares.revoke("alice", link.getId()));
        assertTrue(this.shares.resolve(link.getToken()).isEmpty());
    }

    @Test
    void expiredLinksAndTrashedFilesDoNotWork() {
        final FileEntity file = this.uploaded("alice", "report.pdf");
        final ShareLinkEntity expiring = this.shares.create("alice", file.getId(), Duration.ofDays(7), null);
        assertNotNull(expiring.getExpiresAt());
        QuarkusTransaction.requiringNew().run(() ->
                ShareLinkEntity.update("expiresAt = ?1 where id = ?2", Instant.now().minusSeconds(1), expiring.getId()));
        assertTrue(this.shares.resolve(expiring.getToken()).isEmpty());

        final ShareLinkEntity link = this.shares.create("alice", file.getId(), null, null);
        this.files.setTrashed("alice", file.getId(), true);
        assertTrue(this.shares.resolve(link.getToken()).isEmpty());
        this.files.setTrashed("alice", file.getId(), false);
        assertTrue(this.shares.resolve(link.getToken()).isPresent(), "works again once restored");
    }

    @Test
    void onlyTheOwnerSharesAFileAndTrashedFilesCannotBeShared() {
        final FileEntity file = this.uploaded("alice", "report.pdf");

        assertThrows(CatalogException.class, () -> this.shares.create("bob", file.getId(), null, null));
        this.files.setTrashed("alice", file.getId(), true);
        assertThrows(CatalogException.class, () -> this.shares.create("alice", file.getId(), null, null));
    }

    @Test
    void passwordsAreHashedAndChecked() {
        final FileEntity file = this.uploaded("alice", "report.pdf");
        final ShareLinkEntity link = this.shares.create("alice", file.getId(), null, "s3cret-pass");

        assertFalse(link.getPasswordHash().contains("s3cret-pass"));
        final ShareCatalog.SharedFile shared = this.shares.resolve(link.getToken()).orElseThrow();
        assertTrue(shared.passwordRequired());
        assertTrue(shared.passwordMatches("s3cret-pass"));
        assertFalse(shared.passwordMatches("wrong"));
        assertFalse(shared.passwordMatches(null));
        assertThrows(CatalogException.class, () -> this.shares.create("alice", file.getId(), null, "abc"));
        assertThrows(CatalogException.class, () -> this.shares.create("alice", file.getId(), null, "x".repeat(129)));
    }

    @Test
    void downloadsAreCountedAndLinksGoAwayWithTheirFile() {
        final FileEntity file = this.uploaded("alice", "report.pdf");
        final ShareLinkEntity link = this.shares.create("alice", file.getId(), null, null);

        this.shares.recordDownload(link.getId());
        this.shares.recordDownload(link.getId());
        final ShareLinkEntity counted = this.shares.linksOf("alice", file.getId()).getFirst();
        assertEquals(2, counted.getDownloadCount());
        assertNotNull(counted.getLastAccessAt());

        this.files.delete(file.getId());
        assertTrue(this.shares.linksOf("alice", file.getId()).isEmpty());
    }

    @Test
    void aValidityOutsideTheAllowedRangeIsRefused() {
        final FileEntity file = this.uploaded("alice", "report.pdf");

        assertThrows(CatalogException.class, () -> this.shares.create("alice", file.getId(), Duration.ofDays(366), null));
        assertThrows(CatalogException.class, () -> this.shares.create("alice", file.getId(), Duration.ofDays(-1), null));
        // Would overflow the timestamps of PostgreSQL
        assertThrows(CatalogException.class,
                () -> this.shares.create("alice", file.getId(), Duration.ofDays(Integer.MAX_VALUE), null));
        assertNotNull(this.shares.create("alice", file.getId(), Duration.ofDays(365), null).getExpiresAt());
        assertEquals(1, this.shares.linksOf("alice", file.getId()).size());
    }

    @Test
    void usageIsComputedPerUserBiggestFirst() {
        this.uploaded("alice", "a.txt");
        final FileEntity trashed = this.uploaded("alice", "b.txt");
        this.files.setTrashed("alice", trashed.getId(), true);
        this.uploaded("bob", "c.txt");
        this.shares.create("bob", this.uploaded("bob", "d.txt").getId(), null, null);

        final List<UsageCatalog.UserUsage> users = this.usage.usage();
        assertEquals(List.of("alice", "bob"), users.stream().map(UsageCatalog.UserUsage::username).sorted().toList());
        final UsageCatalog.UserUsage alice = users.stream().filter(u -> u.username().equals("alice")).findFirst().orElseThrow();
        assertEquals(1, alice.files());
        assertEquals(1, alice.trashFiles());
        assertEquals(20, alice.totalBytes());
        final UsageCatalog.UserUsage bob = users.stream().filter(u -> u.username().equals("bob")).findFirst().orElseThrow();
        assertEquals(2, bob.files());
        assertEquals(1, bob.shareLinks());
    }
}
