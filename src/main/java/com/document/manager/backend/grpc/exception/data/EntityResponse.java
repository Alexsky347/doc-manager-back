package com.document.manager.backend.grpc.exception.data;

import io.quarkus.runtime.annotations.RegisterForReflection;
import lombok.Getter;
import lombok.Setter;

import java.time.LocalDateTime;

/** Standard error response format for REST APIs */
// Serialized by Jackson as an error body: native images need its getters registered
@RegisterForReflection
@Setter
@Getter
public class EntityResponse {
  private String errorId;
  private EntityMessage entityMessage;
  private LocalDateTime timestamp;

  public EntityResponse(final String errorId, final String message, final boolean success) {
    this.errorId = errorId;
    this.entityMessage = new EntityMessage(message, success);
    this.timestamp = LocalDateTime.now();
  }
}
