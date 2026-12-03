package com.document.manager.backend.grpc.entity;

import io.quarkus.hibernate.orm.panache.PanacheEntityBase;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import lombok.Getter;
import lombok.Setter;
import lombok.ToString;

import java.time.Instant;
import java.util.UUID;

/**
 * Metadata of a stored file. The content is in the object storage under {@link #objectKey};
 * renaming or trashing a file only changes this row. Schema: db/migration.
 */
@Entity
@Table(name = "files")
@Getter
@Setter
@ToString
public class FileEntity extends PanacheEntityBase {

  @Id
  private UUID id;

  /** Keycloak username of the owner. */
  @Column(nullable = false)
  private String owner;

  @Column(nullable = false)
  private String filename;

  @Column(name = "object_key", nullable = false, unique = true)
  private String objectKey;

  @Column(nullable = false)
  private long size;

  @Column(name = "content_type", nullable = false)
  private String contentType;

  @Enumerated(EnumType.STRING)
  @Column(nullable = false)
  private FileCategory category;

  @Enumerated(EnumType.STRING)
  @Column(nullable = false)
  private FileStatus status;

  @Column(name = "created_at", nullable = false)
  private Instant createdAt;

  @Column(name = "updated_at", nullable = false)
  private Instant updatedAt;

  /** Folder containing the file; null at the root. */
  @Column(name = "folder_id")
  private UUID folderId;

  /** Set when the file is in the trash. */
  @Column(name = "deleted_at")
  private Instant deletedAt;

  /** Folder whose deletion trashed this file; null when trashed on its own. */
  @Column(name = "trashed_by")
  private UUID trashedBy;

  /** Thumbnail of an image; null while not made yet. */
  @Enumerated(EnumType.STRING)
  @Column(name = "thumbnail")
  private ThumbnailState thumbnail;

  public boolean isTrashed() {
    return this.deletedAt != null;
  }
}
