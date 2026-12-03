package com.document.manager.backend.grpc.entity;

import io.quarkus.hibernate.orm.panache.PanacheEntityBase;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import lombok.Getter;
import lombok.Setter;
import lombok.ToString;

import java.time.Instant;
import java.util.UUID;

/**
 * Public link to a file: whoever has {@link #token} can read the file until the link
 * expires or is revoked. Schema: db/migration.
 */
@Entity
@Table(name = "share_links")
@Getter
@Setter
@ToString(exclude = {"token", "passwordHash"})
public class ShareLinkEntity extends PanacheEntityBase {

    @Id
    private UUID id;

    /** Secret part of the public URL. */
    @Column(nullable = false, unique = true)
    private String token;

    /** Keycloak username of the owner of the file. */
    @Column(nullable = false)
    private String owner;

    @Column(name = "file_id", nullable = false)
    private UUID fileId;

    /** PBKDF2 hash, see {@code PasswordHasher}; null when the link has no password. */
    @Column(name = "password_hash")
    private String passwordHash;

    /** Null: the link never expires. */
    @Column(name = "expires_at")
    private Instant expiresAt;

    @Column(name = "created_at", nullable = false)
    private Instant createdAt;

    @Column(name = "download_count", nullable = false)
    private int downloadCount;

    @Column(name = "last_access_at")
    private Instant lastAccessAt;

    public boolean isExpired(final Instant now) {
        return this.expiresAt != null && !now.isBefore(this.expiresAt);
    }
}
