package com.document.manager.backend.grpc.service;

import com.document.manager.backend.grpc.config.GrpcConfig;
import com.document.manager.backend.grpc.entity.FileCategory;
import com.document.manager.backend.grpc.entity.FileEntity;
import com.document.manager.backend.grpc.entity.FileStatus;
import com.document.manager.backend.grpc.entity.ThumbnailState;
import io.quarkus.panache.common.Parameters;
import io.quarkus.panache.common.Sort;
import jakarta.annotation.Nullable;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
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
    // Serializes the uploads of one user, so that two at once cannot both pass the quota
    private static final String LOCK_OWNER = "SELECT 1 FROM pg_advisory_xact_lock(hashtext(:owner))";

    private final long userQuotaInBytes;

    @Inject
    FileCatalog(final GrpcConfig config) {
        this.userQuotaInBytes = config.files().userQuotaInBytes();
    }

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
     * Refused when it would take the owner over their quota.
     */
    @Transactional
    public FileEntity createPending(final String owner, @Nullable final UUID folderId, final String filename,
                                    final long size, final String contentType) {
        FileEntity.getEntityManager().createNativeQuery(LOCK_OWNER).setParameter("owner", owner).getSingleResult();
        final long used = this.usedBytes(owner);
        if (used + size > this.userQuotaInBytes) {
            throw new CatalogException("Storage quota exceeded: " + used + " of " + this.userQuotaInBytes
                    + " bytes used, " + size + " more requested");
        }
        final UUID id = UUID.randomUUID();
        final Instant now = Instant.now();
        final FileEntity file = new FileEntity();
        file.setId(id);
        file.setOwner(owner);
        file.setFolderId(folderId);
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

    /**
     * Bytes {@code owner} holds: files, trash and uploads in progress.
     */
    @Transactional
    public long usedBytes(final String owner) {
        return FileEntity.getEntityManager()
                .createQuery("select coalesce(sum(f.size), 0L) from FileEntity f where f.owner = :owner", Long.class)
                .setParameter("owner", owner)
                .getSingleResult();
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
     * One page of the user's files, newest first:
     * <ul>
     *     <li>trash: what was deleted on its own (files of a deleted folder come back with it);</li>
     *     <li>search or category filter: matching files of every folder;</li>
     *     <li>otherwise: the files of one folder ({@code folderId} null: the root).</li>
     * </ul>
     * Ordered by {@code sort}, newest first by default.
     * Keyset pagination: the page starts after {@code afterId}, so files added meanwhile do
     * not shift the next pages.
     */
    @Transactional
    public Page list(final String owner, final FileQuery request) {
        final StringBuilder query = new StringBuilder("owner = :owner and status = :active");
        final Parameters params = Parameters.with("owner", owner).and("active", FileStatus.ACTIVE);
        final String search = request.search();
        final FileCategory category = request.category();
        final UUID afterId = request.afterId();
        final int limit = request.limit();

        if (request.trash()) {
            query.append(" and deletedAt is not null and trashedBy is null");
        } else {
            query.append(" and deletedAt is null");
            if (!request.isFlat()) {
                if (request.folderId() == null) {
                    query.append(" and folderId is null");
                } else {
                    query.append(" and folderId = :folderId");
                    params.and("folderId", request.folderId());
                }
            }
        }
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
            if (cursor.isEmpty()) {
                // Deleted for good since the previous page: where it stood is unknown, and
                // starting over would list the first pages again
                return new Page(List.of(), false);
            }
            query.append(" and ").append(request.sort().afterCursor());
            params.and("cursorValue", request.sort().cursorValue(cursor.get())).and("cursorId", afterId);
        }

        final List<FileEntity> files = FileEntity.<FileEntity>find(query.toString(),
                        request.sort().toSort(), params)
                .range(0, limit) // one more than asked: tells whether there is a next page
                .list();
        final boolean hasMore = files.size() > limit;
        return new Page(hasMore ? files.subList(0, limit) : files, hasMore);
    }

    /**
     * Files by category over every folder, and items in the trash (files and folders
     * deleted on their own).
     */
    @Transactional
    public Counts count(final String owner, @Nullable final String search) {
        final boolean searching = StringUtils.isNotBlank(search);
        final String filter = "where f.owner = :owner and f.status = :active"
                + (searching ? " and lower(f.filename) like :pattern escape '\\'" : "");

        final var byCategory = FileEntity.getEntityManager().createQuery(
                "select f.category, count(f) from FileEntity f " + filter
                        + " and f.deletedAt is null group by f.category", Object[].class);
        final var trashed = FileEntity.getEntityManager().createQuery(
                "select count(f) from FileEntity f " + filter
                        + " and f.deletedAt is not null and f.trashedBy is null", Long.class);
        final var trashedFolders = FileEntity.getEntityManager().createQuery(
                "select count(f) from FolderEntity f where f.owner = :owner"
                        + (searching ? " and lower(f.name) like :pattern escape '\\'" : "")
                        + " and f.deletedAt is not null and f.trashedBy is null", Long.class);
        trashedFolders.setParameter("owner", owner);
        if (searching) {
            trashedFolders.setParameter("pattern", likePattern(search));
        }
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
                counts.getOrDefault(FileCategory.DOCUMENT, 0L),
                trashed.getSingleResult() + trashedFolders.getSingleResult());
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
     * Moves a file to the trash, or takes it out ({@code trashed} false). Only a file deleted
     * on its own can be restored alone; restored into a folder that is gone, it goes to the root.
     */
    @Transactional
    public boolean setTrashed(final String owner, final UUID id, final boolean trashed) {
        return this.find(owner, id)
                .filter(file -> file.isTrashed() != trashed)
                .filter(file -> trashed || file.getTrashedBy() == null)
                .map(file -> {
                    final Instant now = Instant.now();
                    file.setDeletedAt(trashed ? now : null);
                    file.setUpdatedAt(now);
                    if (!trashed && file.getFolderId() != null && !FolderCatalog.isActive(owner, file.getFolderId())) {
                        file.setFolderId(null);
                    }
                    return true;
                }).orElse(false);
    }

    /**
     * Moves a file into a folder ({@code folderId} null: the root).
     */
    @Transactional
    public boolean move(final String owner, final UUID id, @Nullable final UUID folderId) {
        if (folderId != null && !FolderCatalog.isActive(owner, folderId)) {
            throw new CatalogException("Destination folder not found");
        }
        return this.find(owner, id)
                .filter(file -> !file.isTrashed())
                .map(file -> {
                    file.setFolderId(folderId);
                    file.setUpdatedAt(Instant.now());
                    return true;
                }).orElse(false);
    }

    /**
     * Files deleted on their own (files of a deleted folder go with it). Bounded batch.
     */
    @Transactional
    public List<FileEntity> trashOf(final String owner) {
        return FileEntity.<FileEntity>find("owner = ?1 and status = ?2 and deletedAt is not null and trashedBy is null",
                        owner, FileStatus.ACTIVE)
                .range(0, PURGE_BATCH - 1)
                .list();
    }

    /**
     * Files to delete for good: deleted on their own since before {@code trashedBefore}, or
     * uploads never confirmed since before {@code pendingBefore}. Bounded batch.
     */
    @Transactional
    public List<FileEntity> expired(final Instant trashedBefore, final Instant pendingBefore) {
        return FileEntity.<FileEntity>find("(deletedAt < ?1 and trashedBy is null) or (status = ?2 and createdAt < ?3)",
                        trashedBefore, FileStatus.PENDING, pendingBefore)
                .range(0, PURGE_BATCH - 1)
                .list();
    }

    /**
     * Uploaded images (trash included) whose thumbnail is not made yet, oldest first.
     */
    @Transactional
    public List<FileEntity> withoutThumbnail(final int limit) {
        return FileEntity.<FileEntity>find("thumbnail is null and category = ?1 and status = ?2",
                        Sort.by("createdAt"), FileCategory.IMAGE, FileStatus.ACTIVE)
                .range(0, limit - 1)
                .list();
    }

    /**
     * @return false when the file no longer exists
     */
    @Transactional
    public boolean setThumbnail(final UUID id, final ThumbnailState state) {
        final Optional<FileEntity> file = FileEntity.findByIdOptional(id);
        file.ifPresent(found -> found.setThumbnail(state));
        return file.isPresent();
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

    /**
     * What to list, see {@link #list}.
     */
    public record FileQuery(boolean trash, @Nullable String search, @Nullable FileCategory category,
                            @Nullable UUID folderId, @Nullable UUID afterId, int limit, FileSort sort) {

        public FileQuery(final boolean trash, @Nullable final String search, @Nullable final FileCategory category,
                         @Nullable final UUID folderId, @Nullable final UUID afterId, final int limit) {
            this(trash, search, category, folderId, afterId, limit, FileSort.NEWEST);
        }

        /**
         * Search and category filters look into every folder.
         */
        public boolean isFlat() {
            return StringUtils.isNotBlank(this.search) || this.category != null;
        }
    }

    public record Page(List<FileEntity> files, boolean hasMore) {
    }

    public record Counts(long total, long images, long documents, long trash) {
    }
}
