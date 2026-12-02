package com.document.manager.backend.grpc.service;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.*;

class RustfsServiceTest {
    // Reflection helpers to access private static methods
    private static String invokeExtractFilenameFromObjectName(final String objectName) {
        try {
            final var method = RustfsService.class.getDeclaredMethod("extractFilenameFromObjectName", String.class);
            method.setAccessible(true);
            return (String) method.invoke(null, objectName);
        } catch (final Exception e) {
            throw new RuntimeException(e);
        }
    }

    private static String invokeExtractUuidFromObjectName(final String objectName) {
        try {
            final var method = RustfsService.class.getDeclaredMethod("extractUuidFromObjectName", String.class);
            method.setAccessible(true);
            return (String) method.invoke(null, objectName);
        } catch (final Exception e) {
            throw new RuntimeException(e);
        }
    }

    private static String invokeGenerateObjectName(final String filename, final String username) {
        try {
            final var method = RustfsService.class.getDeclaredMethod("generateObjectName", String.class, String.class);
            method.setAccessible(true);
            return (String) method.invoke(null, filename, username);
        } catch (final Exception e) {
            throw new RuntimeException(e);
        }
    }

    @Test
    void testExtractFilenameFromObjectName_basic() {
        final String objectName = "user1/123e4567-e89b-12d3-a456-426614174000-myfile.txt";
        final String expected = "myfile.txt";
        assertEquals(expected, RustfsServiceTest.invokeExtractFilenameFromObjectName(objectName));
    }

    @Test
    void testExtractFilenameFromObjectName_noDash() {
        final String objectName = "user1/123e4567e89b12d3a456426614174000myfile.txt";
        final String expected = "123e4567e89b12d3a456426614174000myfile.txt";
        assertEquals(expected, RustfsServiceTest.invokeExtractFilenameFromObjectName(objectName));
    }

    @Test
    void testExtractFilenameFromObjectName_unexpectedFormat() {
        final String objectName = "user1/myfile.txt";
        final String expected = "myfile.txt";
        assertEquals(expected, RustfsServiceTest.invokeExtractFilenameFromObjectName(objectName));
    }

    @Test
    void testExtractUuidFromObjectName_basic() {
        final String objectName = "user1/123e4567-e89b-12d3-a456-426614174000-myfile.txt";
        final String expected = "123e4567-e89b-12d3-a456-426614174000";
        assertEquals(expected, RustfsServiceTest.invokeExtractUuidFromObjectName(objectName));
    }

    @Test
    void testExtractUuidFromObjectName_invalid() {
        final String objectName = "user1/myfile.txt";
        assertNull(RustfsServiceTest.invokeExtractUuidFromObjectName(objectName));
    }

    @Test
    void testGenerateObjectName() {
        final String filename = "myfile.txt";
        final String username = "user1";
        final String objectName = RustfsServiceTest.invokeGenerateObjectName(filename, username);
        assertTrue(objectName.startsWith(username + "/"));
        assertTrue(objectName.endsWith("-" + filename));
        final String uuid = objectName.substring(username.length() + 1, username.length() + 1 + 36);
        assertEquals(36, uuid.length());
    }

    @Test
    void testGenerateObjectName_blankFilename() {
        final String filename = "";
        final String username = "user1";
        final String objectName = RustfsServiceTest.invokeGenerateObjectName(filename, username);
        assertTrue(objectName.endsWith("-random"));
    }

    @Test
    void testSanitizeFilename_keepsOnlyLastSegment() {
        assertEquals("x.txt", RustfsService.sanitizeFilename("../other-user/x.txt"));
        assertEquals("x.txt", RustfsService.sanitizeFilename("C:\\Users\\me\\x.txt"));
    }

    @Test
    void testSanitizeFilename_dropsControlCharacters() {
        assertEquals("ab.txt", RustfsService.sanitizeFilename(" a\nb.txt\u0000 "));
        assertEquals("", RustfsService.sanitizeFilename(null));
    }

    @Test
    void testGenerateObjectName_cannotEscapeUserFolder() {
        final String objectName = RustfsService.generateObjectName("../../admin/secret.txt", "user1");
        assertTrue(objectName.startsWith("user1/"));
        assertEquals(1, objectName.chars().filter(c -> c == '/').count());
        assertTrue(objectName.endsWith("-secret.txt"));
    }

    @Test
    void testContentDisposition_encodesNonAsciiNames() {
        assertEquals("attachment; filename=\"r_sum_ _v1_.pdf\"; filename*=UTF-8''r%C3%A9sum%C3%A9%20%22v1%22.pdf",
                RustfsService.contentDisposition("attachment", "r\u00e9sum\u00e9 \"v1\".pdf"));
    }

    @Test
    void testInlineContentType_allowsDisplayableTypes() {
        assertEquals(Optional.of("application/pdf"), RustfsService.inlineContentType("Report.PDF"));
        assertEquals(Optional.of("image/jpeg"), RustfsService.inlineContentType("photo.jpeg"));
        assertEquals(Optional.of("text/plain; charset=utf-8"), RustfsService.inlineContentType("notes.md"));
    }

    @Test
    void testInlineContentType_refusesScriptableAndUnknownTypes() {
        for (final String name : List.of("page.html", "page.htm", "image.svg", "data.xml", "app.js", "noextension", "archive.zip")) {
            assertEquals(Optional.empty(), RustfsService.inlineContentType(name), name);
        }
    }
}
