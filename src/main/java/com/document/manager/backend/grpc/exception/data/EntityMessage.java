package com.document.manager.backend.grpc.exception.data;

import io.quarkus.runtime.annotations.RegisterForReflection;
import lombok.Getter;
import lombok.Setter;

/**
 * ErrorMessage class represents a structured error response. It contains fields for the error
 * message, success status, timestamp, and request path.
 */
// Serialized by Jackson as an error body: native images need its getters registered
@RegisterForReflection
@Setter
@Getter
public class EntityMessage {

  private String message;
  private boolean success;

  public EntityMessage(final String message, final boolean success) {
    this.message = message;
    this.success = success;
  }
}
