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
 * A folder of a user. Folders form a tree through {@link #parentId} (null at the root).
 * Schema: db/migration.
 */
@Entity
@Table(name = "folders")
@Getter
@Setter
@ToString
public class FolderEntity extends PanacheEntityBase {

    @Id
    private UUID id;

    /** Keycloak username of the owner. */
    @Column(nullable = false)
    private String owner;

    @Column(name = "parent_id")
    private UUID parentId;

    @Column(nullable = false)
    private String name;

    @Column(name = "created_at", nullable = false)
    private Instant createdAt;

    @Column(name = "updated_at", nullable = false)
    private Instant updatedAt;

    /** Set when the folder is in the trash. */
    @Column(name = "deleted_at")
    private Instant deletedAt;

    /** Folder whose deletion trashed this one; null when trashed on its own. */
    @Column(name = "trashed_by")
    private UUID trashedBy;

    public boolean isTrashed() {
        return this.deletedAt != null;
    }
}
