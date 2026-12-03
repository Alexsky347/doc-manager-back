package com.document.manager.backend.grpc.service;

import jakarta.annotation.Nullable;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import jakarta.ws.rs.ForbiddenException;
import jakarta.ws.rs.NotFoundException;

import java.time.Instant;

/**
 * What a visitor without an account can do with a share link: see what the file is, then
 * get a presigned URL to display or download it. Behind a password, the file is described
 * and served only once the password is given.
 * A link that does not work is reported as not found, whatever the reason.
 */
@ApplicationScoped
public class ShareAccess {

    private final ShareCatalog shares;
    private final RustfsService storage;
    private final ShareAttempts attempts;

    @Inject
    ShareAccess(final ShareCatalog shares, final RustfsService storage, final ShareAttempts attempts) {
        this.shares = shares;
        this.storage = storage;
        this.attempts = attempts;
    }

    private ShareCatalog.SharedFile resolve(final String token) {
        return this.shares.resolve(token).orElseThrow(NotFoundException::new);
    }

    private static SharedFileView describe(final ShareCatalog.SharedFile shared) {
        return new SharedFileView(shared.file().getFilename(), shared.file().getSize(),
                RustfsService.inlineContentType(shared.file().getFilename()).isPresent(),
                shared.passwordRequired(), shared.link().getExpiresAt());
    }

    /**
     * The file behind a link. Behind a password, only says so: see {@link #unlock}.
     */
    public SharedFileView view(final String token) {
        final ShareCatalog.SharedFile shared = this.resolve(token);
        if (shared.passwordRequired()) {
            return new SharedFileView(null, null, false, true, null);
        }
        return describe(shared);
    }

    /**
     * The file behind a link, described in full once its password is given.
     *
     * @throws ForbiddenException wrong or missing password
     * @throws jakarta.ws.rs.WebApplicationException 429 after too many wrong passwords (see {@link ShareAttempts})
     */
    public SharedFileView unlock(final String token, @Nullable final String password) {
        final ShareCatalog.SharedFile shared = this.resolve(token);
        this.requirePassword(shared, password);
        return describe(shared);
    }

    private void requirePassword(final ShareCatalog.SharedFile shared, @Nullable final String password) {
        if (shared.passwordRequired()
                && !this.attempts.check(shared.link().getId(), () -> shared.passwordMatches(password))) {
            throw new ForbiddenException("Wrong password");
        }
    }

    /**
     * Presigned URL of the shared file. {@code inline}: to display it, only for the types
     * that may be displayed; otherwise a download, which is counted.
     *
     * @throws ForbiddenException wrong or missing password
     * @throws jakarta.ws.rs.WebApplicationException 429 after too many wrong passwords (see {@link ShareAttempts})
     */
    public String accessUrl(final String token, @Nullable final String password, final boolean inline) {
        final ShareCatalog.SharedFile shared = this.resolve(token);
        this.requirePassword(shared, password);
        if (!inline) {
            this.shares.recordDownload(shared.link().getId());
        }
        return this.storage.presignDownload(shared.file().getObjectKey(), shared.file().getFilename(), !inline);
    }

    /**
     * @param filename    null while a password is required
     * @param size        null while a password is required
     * @param previewable whether the browser may display the file (see {@code RustfsService.inlineContentType})
     * @param expiresAt   null: the link never expires, or a password is required
     */
    public record SharedFileView(@Nullable String filename, @Nullable Long size, boolean previewable,
                                 boolean passwordRequired, @Nullable Instant expiresAt) {
    }
}
