package com.document.manager.backend.grpc.exception.mapper;

import com.document.manager.backend.grpc.exception.data.EntityResponse;
import jakarta.ws.rs.NotFoundException;
import jakarta.ws.rs.ServiceUnavailableException;
import jakarta.ws.rs.core.Response;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;

class ThrowableMapperTest {

  private final ThrowableMapper mapper = new ThrowableMapper();

  @Test
  void keepsClientErrorStatus() {
    final Response response = this.mapper.toResponse(new NotFoundException("missing"));

    assertEquals(404, response.getStatus());
    final EntityResponse body = (EntityResponse) response.getEntity();
    assertEquals("Not Found", body.getEntityMessage().getMessage());
  }

  @Test
  void hidesUnexpectedErrorsBehindAnId() {
    final Response response = this.mapper.toResponse(new IllegalStateException("db password is wrong"));

    assertEquals(500, response.getStatus());
    final EntityResponse body = (EntityResponse) response.getEntity();
    assertNotNull(body.getErrorId());
    assertEquals(false, body.getEntityMessage().getMessage().contains("password"));
  }

  @Test
  void serverErrorsRaisedOnPurposeAreStillHidden() {
    final Response response = this.mapper.toResponse(new ServiceUnavailableException());

    assertEquals(500, response.getStatus());
  }
}
