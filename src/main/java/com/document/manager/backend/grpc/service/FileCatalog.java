package com.document.manager.backend.grpc.service;

import com.document.manager.backend.grpc.entity.FileCategory;
import com.document.manager.backend.grpc.entity.FileEntity;
import com.document.manager.backend.grpc.entity.FileStatus;
import io.quarkus.panache.common.Parameters;
import io.quarkus.panache.common.Sort;
import jakarta.annotation.Nullable;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.transaction.Transactional;
import org.apache.commons.lang3.StringUtils;

import java.time.Instant;
import java.util.EnumMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

/**
 * File metadata in PostgreSQL: what exists, who owns it, its name, whether it is in the trash.
 * Every lookup is scoped to the owner, so a user can never reach someone else's file.
 */
@ApplicationScoped
public class FileCatalog {

    private static final int PURGE_BATCH = 100;

    /**
     * {@code %}, {@code _} and {@code \} typed by the user are searched literally.
     */
    static String likePattern(final String search) {
        final String escaped = search.toLowerCase()
                .replace("\\", "\\\\")
                .replace("%", "\\%")
                .replace("_", "\\_");
        return "%" + escaped + "%";
    }

    static Optional<UUID> parseUuid(final String value) {
        try {
            return Optional.of(UUID.fromString(value));
        } catch (final IllegalArgumentException e) {
            return Optional.empty();
        }
    }

    /**
     * Records a file about to be uploaded. It is not listed until {@link #activate} is called.
     */
    @Transactional
    public FileEntity createPending(final String owner, final String filename, final long size, final String contentType) {
        final UUID id = UUID.randomUUID();
        final Instant now = Instant.now();
        final FileEntity file = new FileEntity();
        file.setId(id);
        file.setOwner(owner);
        file.setFilename(filename);
        file.setObjectKey(owner + "/" + id);
        file.setSize(size);
        file.setContentType(contentType);
        file.setCategory(FileCategory.of(filename));
        file.setStatus(FileStatus.PENDING);
        file.setCreatedAt(now);
        file.setUpdatedAt(now);
        file.persist();
        return file;
    }

    @Transactional
    public Optional<FileEntity> findPending(final String owner, final UUID id) {
        return FileEntity.<FileEntity>find("id = ?1 and owner = ?2 and status = ?3", id, owner, FileStatus.PENDING)
                .firstResultOptional();
    }

    @Transactional
    public void activate(final UUID id) {
        FileEntity.<FileEntity>findByIdOptional(id).ifPresent(file -> {
            file.setStatus(FileStatus.ACTIVE);
            file.setUpdatedAt(Instant.now());
        });
    }

    /**
     * An uploaded file of {@code owner}, in the trash or not.
     */
    @Transactional
    public Optional<FileEntity> find(final String owner, final UUID id) {
        return FileEntity.<FileEntity>find("id = ?1 and owner = ?2 and status = ?3", id, owner, FileStatus.ACTIVE)
                .firstResultOptional();
    }

    /**
     * One page of the user's files (or trash), newest first. Keyset pagination: the page
     * starts after {@code afterId}, so files added meanwhile do not shift the next pages.
     */
    @Transactional
    public Page list(final String owner, final boolean trash, @Nullable final String search,
                     @Nullable final FileCategory category, @Nullable final UUID afterId, final int limit) {
        final StringBuilder query = new StringBuilder("owner = :owner and status = :active and deletedAt is ")
                .append(trash ? "not null" : "null");
        final Parameters params = Parameters.with("owner", owner).and("active", FileStatus.ACTIVE);

        if (StringUtils.isNotBlank(search)) {
            query.append(" and lower(filename) like :pattern escape '\\'");
            params.and("pattern", likePattern(search));
        }
        if (category != null) {
            query.append(" and category = :category");
            params.and("category", category);
        }
        if (afterId != null) {
            final Optional<FileEntity> cursor = this.find(owner, afterId);
            if (cursor.isPresent()) {
                query.append(" and (createdAt < :cursorDate or (createdAt = :cursorDate and id < :cursorId))");
                params.and("cursorDate", cursor.get().getCreatedAt()).and("cursorId", afterId);
            }
        }

        final List<FileEntity> files = FileEntity.<FileEntity>find(query.toString(),
                        Sort.descending("createdAt", "id"), params)
                .range(0, limit) // one more than asked: tells whether there is a next page
                .list();
        final boolean hasMore = files.size() > limit;
        return new Page(hasMore ? files.subList(0, limit) : files, hasMore);
    }

    @Transactional
    public Counts count(final String owner, @Nullable final String search) {
        final boolean searching = StringUtils.isNotBlank(search);
        final String filter = "where f.owner = :owner and f.status = :active"
                + (searching ? " and lower(f.filename) like :pattern escape '\\'" : "");

        final var byCategory = FileEntity.getEntityManager().createQuery(
                "select f.category, count(f) from FileEntity f " + filter
                        + " and f.deletedAt is null group by f.category", Object[].class);
        final var trashed = FileEntity.getEntityManager().createQuery(
                "select count(f) from FileEntity f " + filter + " and f.deletedAt is not null", Long.class);
        for (final var query : List.of(byCategory, trashed)) {
            query.setParameter("owner", owner).setParameter("active", FileStatus.ACTIVE);
            if (searching) {
                query.setParameter("pattern", likePattern(search));
            }
        }

        final Map<FileCategory, Long> counts = new EnumMap<>(FileCategory.class);
        for (final Object[] row : byCategory.getResultList()) {
            counts.put((FileCategory) row[0], (Long) row[1]);
        }
        final long total = counts.values().stream().mapToLong(Long::longValue).sum();
        return new Counts(total, counts.getOrDefault(FileCategory.IMAGE, 0L),
                counts.getOrDefault(FileCategory.DOCUMENT, 0L), trashed.getSingleResult());
    }

    @Transactional
    public boolean rename(final String owner, final UUID id, final String filename) {
        return this.find(owner, id).map(file -> {
            file.setFilename(filename);
            file.setCategory(FileCategory.of(filename));
            file.setUpdatedAt(Instant.now());
            return true;
        }).orElse(false);
    }

    /**
     * Moves a file to the trash, or takes it out ({@code trashed} false).
     */
    @Transactional
    public boolean setTrashed(final String owner, final UUID id, final boolean trashed) {
        return this.find(owner, id)
                .filter(file -> file.isTrashed() != trashed)
                .map(file -> {
                    final Instant now = Instant.now();
                    file.setDeletedAt(trashed ? now : null);
                    file.setUpdatedAt(now);
                    return true;
                }).orElse(false);
    }

    @Transactional
    public List<FileEntity> trashOf(final String owner) {
        return FileEntity.list("owner = ?1 and status = ?2 and deletedAt is not null", owner, FileStatus.ACTIVE);
    }

    /**
     * Files to delete for good: in the trash since before {@code trashedBefore}, or uploads
     * never confirmed since before {@code pendingBefore}. Bounded batch.
     */
    @Transactional
    public List<FileEntity> expired(final Instant trashedBefore, final Instant pendingBefore) {
        return FileEntity.<FileEntity>find("deletedAt < ?1 or (status = ?2 and createdAt < ?3)",
                        trashedBefore, FileStatus.PENDING, pendingBefore)
                .range(0, PURGE_BATCH - 1)
                .list();
    }

    @Transactional
    public void delete(final UUID id) {
        FileEntity.deleteById(id);
    }

    @Transactional
    public Set<String> objectKeys() {
        return new HashSet<>(FileEntity.getEntityManager()
                .createQuery("select f.objectKey from FileEntity f", String.class)
                .getResultList());
    }

    /**
     * Records an object found in the storage with no database row (files uploaded before the
     * catalog existed). Their key is {@code owner/uuid-filename}.
     */
    @Transactional
    public void importObject(final String objectKey, final long size, final Instant lastModified) {
        final int slash = objectKey.indexOf('/');
        if (slash <= 0 || FileEntity.count("objectKey", objectKey) > 0) {
            return;
        }
        final String filename = RustfsService.extractFilenameFromObjectName(objectKey);
        final UUID id = Optional.ofNullable(RustfsService.extractUuidFromObjectName(objectKey))
                .flatMap(FileCatalog::parseUuid)
                .filter(uuid -> FileEntity.findById(uuid) == null)
                .orElseGet(UUID::randomUUID);

        final FileEntity file = new FileEntity();
        file.setId(id);
        file.setOwner(objectKey.substring(0, slash));
        file.setFilename(filename);
        file.setObjectKey(objectKey);
        file.setSize(size);
        file.setContentType(RustfsService.inlineContentType(filename).orElse("application/octet-stream"));
        file.setCategory(FileCategory.of(filename));
        file.setStatus(FileStatus.ACTIVE);
        file.setCreatedAt(lastModified);
        file.setUpdatedAt(lastModified);
        file.persist();
    }

    public record Page(List<FileEntity> files, boolean hasMore) {
    }

    public record Counts(long total, long images, long documents, long trash) {
    }
}
