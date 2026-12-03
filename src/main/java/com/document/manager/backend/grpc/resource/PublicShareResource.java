package com.document.manager.backend.grpc.resource;

import com.document.manager.backend.grpc.service.ShareAccess;
import jakarta.annotation.security.PermitAll;
import jakarta.inject.Inject;
import jakarta.ws.rs.Consumes;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.POST;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.PathParam;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.core.MediaType;

/**
 * Share links opened without an account. Errors: 404 for a link that does not work
 * (unknown, expired, revoked, file deleted), 403 for a wrong password, 429 after too many.
 */
@Path("/public/shares/{token}")
@PermitAll
@Produces(MediaType.APPLICATION_JSON)
public class PublicShareResource {

    @Inject
    ShareAccess shareAccess;

    @GET
    public ShareAccess.SharedFileView view(@PathParam("token") final String token) {
        return this.shareAccess.view(token);
    }

    /**
     * Describes the file of a password-protected link, once the password is given.
     */
    @POST
    @Path("/unlock")
    @Consumes(MediaType.APPLICATION_JSON)
    public ShareAccess.SharedFileView unlock(@PathParam("token") final String token, final UnlockRequest request) {
        return this.shareAccess.unlock(token, request == null ? null : request.password());
    }

    @POST
    @Path("/access")
    @Consumes(MediaType.APPLICATION_JSON)
    public AccessResponse access(@PathParam("token") final String token, final AccessRequest request) {
        final AccessRequest body = request == null ? new AccessRequest(null, false) : request;
        return new AccessResponse(this.shareAccess.accessUrl(token, body.password(), body.inline()));
    }

    /**
     * @param inline true to display the file, false to download it
     */
    public record AccessRequest(String password, boolean inline) {
    }

    public record UnlockRequest(String password) {
    }

    public record AccessResponse(String url) {
    }
}
