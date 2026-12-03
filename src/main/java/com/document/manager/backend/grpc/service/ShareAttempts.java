package com.document.manager.backend.grpc.service;

import com.document.manager.backend.grpc.config.GrpcConfig;
import io.quarkus.scheduler.Scheduled;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import jakarta.ws.rs.WebApplicationException;
import jakarta.ws.rs.core.Response;
import lombok.extern.slf4j.Slf4j;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Semaphore;
import java.util.function.BooleanSupplier;

/**
 * Limits password guesses on share links, whoever makes them: a link refuses any attempt once
 * it has seen too many wrong passwords in a row, for a while, and only a few passwords are
 * checked at the same time. Counts are kept in memory, per server instance.
 */
@ApplicationScoped
@Slf4j
class ShareAttempts {

    private final int maxFailures;
    private final Duration lockout;
    private final Semaphore checks;
    private final Clock clock;
    private final Map<UUID, Failures> failures = new ConcurrentHashMap<>();

    @Inject
    ShareAttempts(final GrpcConfig config) {
        this(config.shares().maxPasswordFailures(), config.shares().passwordLockoutDuration(),
                config.shares().maxConcurrentPasswordChecks(), Clock.systemUTC());
    }

    /**
     * See {@link GrpcConfig.Shares} for the meaning of the limits.
     */
    ShareAttempts(final int maxFailures, final Duration lockout, final int maxConcurrentChecks, final Clock clock) {
        this.maxFailures = maxFailures;
        this.lockout = lockout;
        this.checks = new Semaphore(maxConcurrentChecks);
        this.clock = clock;
    }

    private static WebApplicationException tooManyRequests() {
        return new WebApplicationException(Response.Status.TOO_MANY_REQUESTS);
    }

    /**
     * Runs {@code check} for link {@code linkId} and counts a false result as a wrong password;
     * a right one clears the count.
     *
     * @return the result of {@code check}
     * @throws WebApplicationException 429 when the link is locked, or when too many passwords
     *                                 are being checked already
     */
    boolean check(final UUID linkId, final BooleanSupplier check) {
        final Failures current = this.failures.get(linkId);
        if (current != null && current.locks(this.maxFailures, this.lockout, this.clock.instant())) {
            throw tooManyRequests();
        }
        if (!this.checks.tryAcquire()) {
            throw tooManyRequests();
        }
        final boolean matches;
        try {
            matches = check.getAsBoolean();
        } finally {
            this.checks.release();
        }
        if (matches) {
            this.failures.remove(linkId);
        } else {
            final Instant now = this.clock.instant();
            final Failures updated = this.failures.merge(linkId, new Failures(1, now),
                    (old, one) -> old.expired(this.lockout, now) ? one : new Failures(old.count() + 1, old.since()));
            if (updated.count() == this.maxFailures) {
                log.warn("Share link {} locked for {} after {} wrong passwords", linkId, this.lockout, this.maxFailures);
            }
        }
        return matches;
    }

    @Scheduled(every = "15m", delayed = "15m", concurrentExecution = Scheduled.ConcurrentExecution.SKIP)
    void forgetOldFailures() {
        final Instant now = this.clock.instant();
        this.failures.values().removeIf(failures -> failures.expired(this.lockout, now));
    }

    /**
     * Wrong passwords of one link since {@code since}, the first of them.
     */
    private record Failures(int count, Instant since) {

        boolean expired(final Duration lockout, final Instant now) {
            return !now.isBefore(this.since.plus(lockout));
        }

        boolean locks(final int maxFailures, final Duration lockout, final Instant now) {
            return this.count >= maxFailures && !this.expired(lockout, now);
        }
    }
}
