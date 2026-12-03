package com.document.manager.backend.grpc.service;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class PasswordHasherTest {

    @Test
    void onlyTheRightPasswordMatches() {
        final String hash = PasswordHasher.hash("correct horse");

        assertTrue(PasswordHasher.matches("correct horse", hash));
        assertFalse(PasswordHasher.matches("correct horse ", hash));
        assertFalse(hash.contains("correct horse"));
    }

    @Test
    void theSamePasswordGivesDifferentHashes() {
        assertNotEquals(PasswordHasher.hash("secret"), PasswordHasher.hash("secret"));
    }

    @Test
    void malformedHashesNeverMatch() {
        assertFalse(PasswordHasher.matches("secret", "plain-text"));
        assertFalse(PasswordHasher.matches("secret", "md5$1$abc$def"));
    }
}
