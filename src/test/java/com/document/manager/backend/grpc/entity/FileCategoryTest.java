package com.document.manager.backend.grpc.entity;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

class FileCategoryTest {

  @Test
  void categoryComesFromTheExtension() {
    assertEquals(FileCategory.IMAGE, FileCategory.of("Photo.JPG"));
    assertEquals(FileCategory.DOCUMENT, FileCategory.of("report.final.pdf"));
    assertEquals(FileCategory.OTHER, FileCategory.of("archive.zip"));
    assertEquals(FileCategory.OTHER, FileCategory.of("README"));
  }

  @Test
  void filterNamesMapToCategories() {
    assertEquals(FileCategory.IMAGE, FileCategory.fromFilter("images"));
    assertEquals(FileCategory.DOCUMENT, FileCategory.fromFilter("Documents"));
    assertNull(FileCategory.fromFilter("all"));
    assertNull(FileCategory.fromFilter(null));
  }
}
