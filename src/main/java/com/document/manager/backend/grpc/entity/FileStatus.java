package com.document.manager.backend.grpc.entity;

public enum FileStatus {
  /** Upload URL issued, the file may not be in the storage yet: never listed. */
  PENDING,
  /** Uploaded and confirmed. */
  ACTIVE
}
