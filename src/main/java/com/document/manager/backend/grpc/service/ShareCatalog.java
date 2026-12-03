package com.document.manager.backend.grpc.service;

import com.document.manager.backend.grpc.config.GrpcConfig;
import com.document.manager.backend.grpc.entity.FileEntity;
import com.document.manager.backend.grpc.entity.FileStatus;
import com.document.manager.backend.grpc.entity.ShareLinkEntity;
import io.quarkus.panache.common.Sort;
import jakarta.annotation.Nullable;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import jakarta.transaction.Transactional;
import org.apache.commons.lang3.StringUtils;

import java.security.SecureRandom;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

/**
 * Public links to files. A link works only while it is not expired and its file is
 * uploaded and outside the trash.
 */
@ApplicationScoped
public class ShareCatalog {

    /** 256 random bits: the token cannot be guessed. */
    private static final int TOKEN_BYTES = 32;
    private static final int MIN_PASSWORD_LENGTH = 8;
    private static final int MAX_PASSWORD_LENGTH = 128;
    // Instance field: created when the bean is, at run time. A static one would be built into
    // the native image with a fixed seed.
    private final SecureRandom random = new SecureRandom();
    private final Duration maxValidity;

    @Inject
    ShareCatalog(final GrpcConfig config) {
        this.maxValidity = config.shares().maxLinkValidityDuration();
    }

    String newToken() {
        final byte[] bytes = new byte[TOKEN_BYTES];
        this.random.nextBytes(bytes);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
    }

    private static Optional<FileEntity> shareableFile(final String owner, final UUID fileId) {
        return FileEntity.<FileEntity>find("id = ?1 and owner = ?2 and status = ?3 and deletedAt is null",
                fileId, owner, FileStatus.ACTIVE).firstResultOptional();
    }

    /**
     * Creates a link to a file of {@code owner}.
     *
     * @param validity null: the link never expires; otherwise positive and at most
     *                 {@link GrpcConfig.Shares#maxLinkValidityDuration()}
     * @param password blank: no password
     */
    @Transactional
    public ShareLinkEntity create(final String owner, final UUID fileId, @Nullable final Duration validity,
                                  @Nullable final String password) {
        if (shareableFile(owner, fileId).isEmpty()) {
            throw new CatalogException("File not found");
        }
        if (validity != null && (!validity.isPositive() || validity.compareTo(this.maxValidity) > 0)) {
            throw new CatalogException("A link expires after 1 to " + this.maxValidity.toDays()
                    + " days, or never");
        }
        if (StringUtils.isNotEmpty(password) && password.length() < MIN_PASSWORD_LENGTH) {
            throw new CatalogException("The password must have at least " + MIN_PASSWORD_LENGTH + " characters");
        }
        if (password != null && password.length() > MAX_PASSWORD_LENGTH) {
            throw new CatalogException("The password must have at most " + MAX_PASSWORD_LENGTH + " characters");
        }
        final Instant now = Instant.now();
        final ShareLinkEntity link = new ShareLinkEntity();
        link.setId(UUID.randomUUID());
        link.setToken(this.newToken());
        link.setOwner(owner);
        link.setFileId(fileId);
        link.setPasswordHash(StringUtils.isEmpty(password) ? null : PasswordHasher.hash(password));
        link.setExpiresAt(validity == null ? null : now.plus(validity));
        link.setCreatedAt(now);
        link.persist();
        return link;
    }

    /**
     * Links of one file of {@code owner}, newest first, expired ones included.
     */
    @Transactional
    public List<ShareLinkEntity> linksOf(final String owner, final UUID fileId) {
        return ShareLinkEntity.list("owner = ?1 and fileId = ?2", Sort.descending("createdAt"), owner, fileId);
    }

    @Transactional
    public boolean revoke(final String owner, final UUID id) {
        return ShareLinkEntity.delete("id = ?1 and owner = ?2", id, owner) > 0;
    }

    /**
     * The link and its file, when the link currently works.
     */
    @Transactional
    public Optional<SharedFile> resolve(final String token) {
        if (StringUtils.isBlank(token)) {
            return Optional.empty();
        }
        final Instant now = Instant.now();
        return ShareLinkEntity.<ShareLinkEntity>find("token", token).firstResultOptional()
                .filter(link -> !link.isExpired(now))
                .flatMap(link -> shareableFile(link.getOwner(), link.getFileId())
                        .map(file -> new SharedFile(link, file)));
    }

    /**
     * Counts a download through a link.
     */
    @Transactional
    public void recordDownload(final UUID linkId) {
        ShareLinkEntity.update("downloadCount = downloadCount + 1, lastAccessAt = ?1 where id = ?2",
                Instant.now(), linkId);
    }

    public record SharedFile(ShareLinkEntity link, FileEntity file) {

        public boolean passwordRequired() {
            return this.link.getPasswordHash() != null;
        }

        public boolean passwordMatches(@Nullable final String password) {
            return !this.passwordRequired()
                    || (password != null && PasswordHasher.matches(password, this.link.getPasswordHash()));
        }
    }
}
