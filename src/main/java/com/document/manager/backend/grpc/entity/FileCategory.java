package com.document.manager.backend.grpc.entity;

import java.util.Set;

/**
 * Kind of file, from its extension. Stored with each file so that the "images" and
 * "documents" filters and counters are plain database queries.
 */
public enum FileCategory {
  IMAGE,
  DOCUMENT,
  OTHER;

  private static final Set<String> IMAGES =
      Set.of("jpg", "jpeg", "png", "gif", "bmp", "webp", "svg", "ico", "avif");
  private static final Set<String> DOCUMENTS =
      Set.of("pdf", "doc", "docx", "txt", "xls", "xlsx", "ppt", "pptx", "odt", "ods", "csv", "rtf", "md");

  public static FileCategory of(final String filename) {
    final int dot = filename.lastIndexOf('.');
    final String extension = dot < 0 ? "" : filename.substring(dot + 1).toLowerCase();
    if (IMAGES.contains(extension)) {
      return IMAGE;
    }
    if (DOCUMENTS.contains(extension)) {
      return DOCUMENT;
    }
    return OTHER;
  }

  /**
   * Category matching a list filter sent by the frontend: "images", "documents";
   * null for "all" or anything else.
   */
  public static FileCategory fromFilter(final String filter) {
    if (filter == null) {
      return null;
    }
    return switch (filter.toLowerCase()) {
      case "images" -> IMAGE;
      case "documents" -> DOCUMENT;
      default -> null;
    };
  }
}
