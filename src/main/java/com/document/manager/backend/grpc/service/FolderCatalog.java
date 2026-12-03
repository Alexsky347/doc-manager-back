package com.document.manager.backend.grpc.service;

import com.document.manager.backend.grpc.entity.FileEntity;
import com.document.manager.backend.grpc.entity.FolderEntity;
import io.quarkus.panache.common.Parameters;
import io.quarkus.panache.common.Sort;
import jakarta.annotation.Nullable;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.transaction.Transactional;
import org.apache.commons.lang3.StringUtils;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Function;
import java.util.stream.Collectors;

/**
 * Folder tree of each user. Deleting a folder puts its whole content in the trash with it
 * ({@code trashed_by} = that folder); restoring or purging the folder applies to that content.
 * Every lookup is scoped to the owner.
 */
@ApplicationScoped
public class FolderCatalog {

    private static final int MAX_NAME_LENGTH = 255;

    /** Ids of {@code :root} and of all the folders under it. */
    private static final String SUBTREE = """
            WITH RECURSIVE tree AS (
                SELECT id FROM folders WHERE id = :root
                UNION ALL
                SELECT f.id FROM folders f JOIN tree t ON f.parent_id = t.id
            )
            SELECT id FROM tree""";

    /** Ids of {@code :id} and of all its ancestors, the folder itself first. */
    private static final String ANCESTORS = """
            WITH RECURSIVE path AS (
                SELECT id, parent_id, 0 AS depth FROM folders WHERE id = :id
                UNION ALL
                SELECT f.id, f.parent_id, p.depth + 1 FROM folders f JOIN path p ON f.id = p.parent_id
            )
            SELECT id FROM path ORDER BY depth""";

    /**
     * Whether {@code id} is a folder of {@code owner} outside the trash.
     */
    static boolean isActive(final String owner, final UUID id) {
        return FolderEntity.count("id = ?1 and owner = ?2 and deletedAt is null", id, owner) > 0;
    }

    /**
     * Folder name as stored: no path separator, no control character, not blank.
     */
    static String cleanName(final String name) {
        final String cleaned = StringUtils.strip(StringUtils.defaultString(name)
                .replaceAll("[/\\\\]", "-")
                .replaceAll("\\p{Cntrl}", ""));
        if (cleaned.isEmpty()) {
            throw new CatalogException("The folder name is empty");
        }
        return StringUtils.left(cleaned, MAX_NAME_LENGTH);
    }

    private static List<UUID> ids(final String sql, final String parameter, final UUID value) {
        @SuppressWarnings("unchecked")
        final List<UUID> ids = FolderEntity.getEntityManager().createNativeQuery(sql, UUID.class)
                .setParameter(parameter, value)
                .getResultList();
        return ids;
    }

    private static boolean nameTaken(final String owner, @Nullable final UUID parentId, final String name,
                                     @Nullable final UUID exceptId) {
        final StringBuilder query = new StringBuilder("owner = :owner and lower(name) = lower(:name) and deletedAt is null");
        final Parameters params = Parameters.with("owner", owner).and("name", name);
        appendParent(query, params, parentId);
        if (exceptId != null) {
            query.append(" and id <> :exceptId");
            params.and("exceptId", exceptId);
        }
        return FolderEntity.count(query.toString(), params) > 0;
    }

    private static void appendParent(final StringBuilder query, final Parameters params, @Nullable final UUID parentId) {
        if (parentId == null) {
            query.append(" and parentId is null");
        } else {
            query.append(" and parentId = :parentId");
            params.and("parentId", parentId);
        }
    }

    private static void requireFreeName(final String owner, @Nullable final UUID parentId, final String name,
                                        @Nullable final UUID exceptId) {
        if (nameTaken(owner, parentId, name, exceptId)) {
            throw new CatalogException("A folder named \"" + name + "\" already exists here");
        }
    }

    private static void requireActiveParent(final String owner, @Nullable final UUID parentId) {
        if (parentId != null && !isActive(owner, parentId)) {
            throw new CatalogException("Destination folder not found");
        }
    }

    /**
     * A folder of {@code owner}, in the trash or not.
     */
    @Transactional
    public Optional<FolderEntity> find(final String owner, final UUID id) {
        return FolderEntity.<FolderEntity>find("id = ?1 and owner = ?2", id, owner).firstResultOptional();
    }

    @Transactional
    public FolderEntity create(final String owner, @Nullable final UUID parentId, final String name) {
        final String cleaned = cleanName(name);
        requireActiveParent(owner, parentId);
        requireFreeName(owner, parentId, cleaned, null);

        final Instant now = Instant.now();
        final FolderEntity folder = new FolderEntity();
        folder.setId(UUID.randomUUID());
        folder.setOwner(owner);
        folder.setParentId(parentId);
        folder.setName(cleaned);
        folder.setCreatedAt(now);
        folder.setUpdatedAt(now);
        folder.persist();
        return folder;
    }

    /**
     * Sub-folders of {@code parentId} (null: the root), by name.
     */
    @Transactional
    public List<FolderEntity> children(final String owner, @Nullable final UUID parentId) {
        final StringBuilder query = new StringBuilder("owner = :owner and deletedAt is null");
        final Parameters params = Parameters.with("owner", owner);
        appendParent(query, params, parentId);
        return FolderEntity.list(query.toString(), Sort.ascending("name"), params);
    }

    /**
     * Folders deleted on their own, last deleted first.
     */
    @Transactional
    public List<FolderEntity> trashOf(final String owner) {
        return FolderEntity.list("owner = ?1 and deletedAt is not null and trashedBy is null",
                Sort.descending("deletedAt"), owner);
    }

    /**
     * Folders from the root down to {@code id} included, for a breadcrumb.
     */
    @Transactional
    public List<FolderEntity> path(final String owner, final UUID id) {
        if (this.find(owner, id).isEmpty()) {
            return List.of();
        }
        final List<UUID> ids = ids(ANCESTORS, "id", id);
        final Map<UUID, FolderEntity> byId = FolderEntity.<FolderEntity>list("id in ?1", ids).stream()
                .collect(Collectors.toMap(FolderEntity::getId, Function.identity()));
        final List<FolderEntity> path = new ArrayList<>();
        for (final UUID folderId : ids) {
            path.add(byId.get(folderId));
        }
        Collections.reverse(path);
        return path;
    }

    @Transactional
    public boolean rename(final String owner, final UUID id, final String name) {
        final String cleaned = cleanName(name);
        return this.find(owner, id).filter(folder -> !folder.isTrashed()).map(folder -> {
            requireFreeName(owner, folder.getParentId(), cleaned, id);
            folder.setName(cleaned);
            folder.setUpdatedAt(Instant.now());
            return true;
        }).orElse(false);
    }

    /**
     * Moves a folder, with its content, under {@code parentId} (null: the root).
     */
    @Transactional
    public boolean move(final String owner, final UUID id, @Nullable final UUID parentId) {
        final Optional<FolderEntity> found = this.find(owner, id).filter(folder -> !folder.isTrashed());
        if (found.isEmpty()) {
            return false;
        }
        requireActiveParent(owner, parentId);
        if (parentId != null && ids(SUBTREE, "root", id).contains(parentId)) {
            throw new CatalogException("A folder cannot be moved into itself");
        }
        final FolderEntity folder = found.get();
        requireFreeName(owner, parentId, folder.getName(), id);
        folder.setParentId(parentId);
        folder.setUpdatedAt(Instant.now());
        return true;
    }

    /**
     * Puts a folder in the trash with everything under it that is not already there.
     */
    @Transactional
    public boolean trash(final String owner, final UUID id) {
        final Optional<FolderEntity> found = this.find(owner, id).filter(folder -> !folder.isTrashed());
        if (found.isEmpty()) {
            return false;
        }
        final Instant now = Instant.now();
        final List<UUID> subtree = ids(SUBTREE, "root", id);
        final FolderEntity folder = found.get();
        folder.setDeletedAt(now);
        folder.setUpdatedAt(now);

        FolderEntity.update("deletedAt = ?1, updatedAt = ?1, trashedBy = ?2 where id in ?3 and id <> ?2 and deletedAt is null",
                now, id, subtree);
        FileEntity.update("deletedAt = ?1, updatedAt = ?1, trashedBy = ?2 where folderId in ?3 and deletedAt is null",
                now, id, subtree);
        return true;
    }

    /**
     * Takes a folder deleted on its own out of the trash, with what was deleted with it. It
     * goes back to its parent, or to the root when the parent is gone; a name already used
     * there gets a suffix.
     */
    @Transactional
    public boolean restore(final String owner, final UUID id) {
        final Optional<FolderEntity> found = this.find(owner, id)
                .filter(FolderEntity::isTrashed)
                .filter(folder -> folder.getTrashedBy() == null);
        if (found.isEmpty()) {
            return false;
        }
        final FolderEntity folder = found.get();
        if (folder.getParentId() != null && !isActive(owner, folder.getParentId())) {
            folder.setParentId(null);
        }
        String name = folder.getName();
        for (int i = 2; nameTaken(owner, folder.getParentId(), name, id); i++) {
            name = folder.getName() + " (" + i + ")";
        }
        final Instant now = Instant.now();
        folder.setName(name);
        folder.setDeletedAt(null);
        folder.setUpdatedAt(now);

        FolderEntity.update("deletedAt = null, trashedBy = null, updatedAt = ?1 where trashedBy = ?2", now, id);
        FileEntity.update("deletedAt = null, trashedBy = null, updatedAt = ?1 where trashedBy = ?2", now, id);
        return true;
    }

    /**
     * Files that go with a folder purged for good: the caller deletes their content, then
     * calls {@link #delete}.
     */
    @Transactional
    public List<FileEntity> filesTrashedWith(final UUID id) {
        return FileEntity.list("trashedBy", id);
    }

    /**
     * Deletes the rows of a folder deleted on its own, of its sub-folders and of the files
     * trashed with it. Sub-folders put in the trash on their own before it stay there, with
     * their content, and move to the root (where restoring them would put them anyway).
     * Files put in the trash on their own lose their folder the same way (ON DELETE SET NULL).
     */
    @Transactional
    public void delete(final UUID id) {
        FolderEntity.update("parentId = null where id in ?1 and id <> ?2 and deletedAt is not null and trashedBy is null",
                ids(SUBTREE, "root", id), id);
        FileEntity.delete("trashedBy", id);
        FolderEntity.deleteById(id); // sub-folders: ON DELETE CASCADE
    }

    /**
     * Folders deleted on their own since before {@code trashedBefore}.
     */
    @Transactional
    public List<FolderEntity> expired(final Instant trashedBefore) {
        return FolderEntity.list("deletedAt < ?1 and trashedBy is null", trashedBefore);
    }
}
