package com.document.manager.backend.grpc.entity;

/**
 * Where an image's thumbnail stands; a file with none set is still waiting for it.
 */
public enum ThumbnailState {
  /** Stored in the object storage. */
  READY,
  /** Not possible: unreadable format, or image too big. Not retried. */
  NONE
}
