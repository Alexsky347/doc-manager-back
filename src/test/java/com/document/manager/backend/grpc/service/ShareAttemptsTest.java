package com.document.manager.backend.grpc.service;

import jakarta.ws.rs.WebApplicationException;
import jakarta.ws.rs.core.Response;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

class ShareAttemptsTest {

    private static final int MAX_FAILURES = 3;
    private static final Duration LOCKOUT = Duration.ofMinutes(15);

    private final MutableClock clock = new MutableClock();
    private ShareAttempts attempts;

    @BeforeEach
    void createAttempts() {
        this.attempts = new ShareAttempts(MAX_FAILURES, LOCKOUT, 1, this.clock);
    }

    private void failTimes(final UUID link, final int times) {
        for (int i = 0; i < times; i++) {
            assertFalse(this.attempts.check(link, () -> false));
        }
    }

    private void assertTooManyRequests(final UUID link) {
        final WebApplicationException e = assertThrows(WebApplicationException.class,
                () -> this.attempts.check(link, () -> true));
        assertEquals(Response.Status.TOO_MANY_REQUESTS.getStatusCode(), e.getResponse().getStatus());
    }

    @Test
    void check_WhenPasswordIsRight_ExpectTrue() {
        assertTrue(this.attempts.check(UUID.randomUUID(), () -> true));
    }

    @Test
    void check_WhenFailuresReachTheLimit_ExpectLinkLockedOthersNot() {
        final UUID link = UUID.randomUUID();
        this.failTimes(link, MAX_FAILURES);

        this.assertTooManyRequests(link);
        assertTrue(this.attempts.check(UUID.randomUUID(), () -> true), "other links are not locked");
    }

    @Test
    void check_WhenLockoutDurationIsOver_ExpectLinkUnlocked() {
        final UUID link = UUID.randomUUID();
        this.failTimes(link, MAX_FAILURES);
        this.clock.advance(LOCKOUT);

        assertTrue(this.attempts.check(link, () -> true));
    }

    @Test
    void check_WhenRightPasswordFollowsFailures_ExpectCountCleared() {
        final UUID link = UUID.randomUUID();
        this.failTimes(link, MAX_FAILURES - 1);
        assertTrue(this.attempts.check(link, () -> true));

        this.failTimes(link, MAX_FAILURES - 1);
        assertTrue(this.attempts.check(link, () -> true));
    }

    @Test
    void check_WhenTooManyChecksRunAtOnce_ExpectTooManyRequests() throws InterruptedException {
        final CountDownLatch started = new CountDownLatch(1);
        final CountDownLatch release = new CountDownLatch(1);
        final AtomicReference<Throwable> failure = new AtomicReference<>();
        final Thread slow = Thread.ofVirtual().start(() -> {
            try {
                this.attempts.check(UUID.randomUUID(), () -> {
                    started.countDown();
                    try {
                        release.await();
                    } catch (final InterruptedException e) {
                        Thread.currentThread().interrupt();
                    }
                    return true;
                });
            } catch (final RuntimeException e) {
                failure.set(e);
            }
        });
        started.await();
        try {
            this.assertTooManyRequests(UUID.randomUUID());
        } finally {
            release.countDown();
            slow.join();
        }
        assertNull(failure.get());
        assertTrue(this.attempts.check(UUID.randomUUID(), () -> true), "the slot is free again");
    }

    @Test
    void forgetOldFailures_WhenLockoutDurationIsOver_ExpectFreshCount() {
        final UUID link = UUID.randomUUID();
        this.failTimes(link, MAX_FAILURES - 1);
        this.clock.advance(LOCKOUT);
        this.attempts.forgetOldFailures();

        this.failTimes(link, MAX_FAILURES - 1);
        assertTrue(this.attempts.check(link, () -> true), "old failures no longer count");
    }

    private static final class MutableClock extends Clock {

        private Instant now = Instant.parse("2026-01-01T00:00:00Z");

        void advance(final Duration duration) {
            this.now = this.now.plus(duration);
        }

        @Override
        public ZoneId getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(final ZoneId zone) {
            return this;
        }

        @Override
        public Instant instant() {
            return this.now;
        }
    }
}
