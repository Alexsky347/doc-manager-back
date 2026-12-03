package com.document.manager.backend.grpc.service;

import jakarta.annotation.Nullable;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import jakarta.ws.rs.ForbiddenException;
import jakarta.ws.rs.NotFoundException;

import java.time.Instant;

/**
 * What a visitor without an account can do with a share link: see what the file is, then
 * get a presigned URL to display or download it (after the password, when there is one).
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

    public SharedFileView view(final String token) {
        final ShareCatalog.SharedFile shared = this.resolve(token);
        return new SharedFileView(shared.file().getFilename(), shared.file().getSize(),
                RustfsService.inlineContentType(shared.file().getFilename()).isPresent(),
                shared.passwordRequired(), shared.link().getExpiresAt());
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
        if (shared.passwordRequired()
                && !this.attempts.check(shared.link().getId(), () -> shared.passwordMatches(password))) {
            throw new ForbiddenException("Wrong password");
        }
        if (!inline) {
            this.shares.recordDownload(shared.link().getId());
        }
        return this.storage.presignDownload(shared.file().getObjectKey(), shared.file().getFilename(), !inline);
    }

    /**
     * @param previewable whether the browser may display the file (see {@code RustfsService.inlineContentType})
     * @param expiresAt   null: the link never expires
     */
    public record SharedFileView(String filename, long size, boolean previewable, boolean passwordRequired,
                                 @Nullable Instant expiresAt) {
    }
}
