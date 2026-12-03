package com.document.manager.backend.grpc.service;

import com.document.manager.backend.grpc.entity.FileEntity;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.transaction.Transactional;

import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/**
 * Storage used by each user, for administrators.
 */
@ApplicationScoped
public class UsageCatalog {

    private static final String FILES = """
            SELECT owner,
                   count(*) FILTER (WHERE deleted_at IS NULL),
                   coalesce(sum(size) FILTER (WHERE deleted_at IS NULL), 0),
                   count(*) FILTER (WHERE deleted_at IS NOT NULL),
                   coalesce(sum(size) FILTER (WHERE deleted_at IS NOT NULL), 0)
            FROM files WHERE status = 'ACTIVE' GROUP BY owner""";
    private static final String FOLDERS = "SELECT owner, count(*) FROM folders WHERE deleted_at IS NULL GROUP BY owner";
    private static final String LINKS = "SELECT owner, count(*) FROM share_links GROUP BY owner";

    @SuppressWarnings("unchecked")
    private static List<Object[]> rows(final String sql) {
        return FileEntity.getEntityManager().createNativeQuery(sql).getResultList();
    }

    private static long number(final Object value) {
        return ((Number) value).longValue();
    }

    /**
     * One entry per user owning anything, biggest storage first.
     */
    @Transactional
    public List<UserUsage> usage() {
        final Map<String, UserUsage> byOwner = new TreeMap<>();
        for (final Object[] row : rows(FILES)) {
            byOwner.put((String) row[0], new UserUsage((String) row[0], number(row[1]), number(row[2]),
                    number(row[3]), number(row[4]), 0, 0));
        }
        for (final Object[] row : rows(FOLDERS)) {
            byOwner.merge((String) row[0], new UserUsage((String) row[0], 0, 0, 0, 0, number(row[1]), 0),
                    (usage, folders) -> usage.withFolders(folders.folders()));
        }
        for (final Object[] row : rows(LINKS)) {
            byOwner.merge((String) row[0], new UserUsage((String) row[0], 0, 0, 0, 0, 0, number(row[1])),
                    (usage, links) -> usage.withShareLinks(links.shareLinks()));
        }
        return byOwner.values().stream()
                .sorted(Comparator.comparingLong(UserUsage::totalBytes).reversed())
                .toList();
    }

    public record UserUsage(String username, long files, long bytes, long trashFiles, long trashBytes,
                            long folders, long shareLinks) {

        public long totalBytes() {
            return this.bytes + this.trashBytes;
        }

        UserUsage withFolders(final long count) {
            return new UserUsage(this.username, this.files, this.bytes, this.trashFiles, this.trashBytes,
                    count, this.shareLinks);
        }

        UserUsage withShareLinks(final long count) {
            return new UserUsage(this.username, this.files, this.bytes, this.trashFiles, this.trashBytes,
                    this.folders, count);
        }
    }
}
