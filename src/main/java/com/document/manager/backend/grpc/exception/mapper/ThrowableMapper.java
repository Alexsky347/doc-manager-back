package com.document.manager.backend.grpc.exception.mapper;

import com.document.manager.backend.grpc.exception.data.EntityResponse;
import io.quarkus.logging.Log;
import jakarta.ws.rs.WebApplicationException;
import jakarta.ws.rs.core.Response;
import jakarta.ws.rs.ext.ExceptionMapper;
import jakarta.ws.rs.ext.Provider;

import java.util.MissingResourceException;
import java.util.ResourceBundle;
import java.util.UUID;

/**
 * This class is a JAX-RS exception mapper that handles all uncaught exceptions and converts them
 * into a standardized error response format. Errors raised on purpose with a status (404, 401...)
 * keep it; anything else becomes a 500 with a unique error ID that is logged with the stack trace,
 * so that the client never sees internal details but support can find them.
 */
@Provider
public class ThrowableMapper implements ExceptionMapper<Throwable> {
  private static String getErrorMessage() {
    try {
      return ResourceBundle.getBundle("ValidationMessages").getString("System.error");
    } catch (final MissingResourceException e) {
      Log.warn("ValidationMessages resource bundle not found, using fallback message", e);
      return "An unexpected error occurred. Please contact support with the error ID.";
    }
  }

  @Override
  public Response toResponse(final Throwable e) {
    final String errorId = UUID.randomUUID().toString();
    if (e instanceof final WebApplicationException webException
        && webException.getResponse().getStatus() < 500) {
      Log.debugf("errorId[%s] client error: %s", errorId, e.getMessage());
      final Response.StatusType status = webException.getResponse().getStatusInfo();
      return Response.status(status)
          .entity(new EntityResponse(errorId, status.getReasonPhrase(), false))
          .build();
    }
    Log.errorf(e, "errorId[%s]", errorId);
    final EntityResponse entityResponse = new EntityResponse(errorId, getErrorMessage(), false);
    return Response.status(Response.Status.INTERNAL_SERVER_ERROR).entity(entityResponse).build();
  }
}
