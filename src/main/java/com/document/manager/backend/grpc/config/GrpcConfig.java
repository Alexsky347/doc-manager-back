package com.document.manager.backend.grpc.config;

import io.smallrye.config.ConfigMapping;
import io.smallrye.config.WithDefault;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Positive;

import java.time.Duration;
import java.util.Optional;
import java.util.OptionalInt;

@ConfigMapping(prefix = "grpc-file")
public interface GrpcConfig {
  @Valid
  Rustfs rustfs();

  @Valid
  Files files();

  @Valid
  Thumbnails thumbnails();

  @Valid
  Shares shares();

  @Valid
  Health health();

  interface Rustfs {
    /**
     * S3 endpoint as reached by the backend.
     */
    @NotBlank
    String url();

    /**
     * S3 endpoint as reached by the browser, used in presigned URLs. Defaults to {@link #url()}:
     * the frontends proxy /file-uploads to that same address, keeping its Host header.
     */
    Optional<String> publicUrl();

    @NotBlank
    String accessKey();

    @NotBlank
    String secretKey();

    @NotBlank
    String bucket();

    /**
     * Presigned URL expiry duration in seconds. Defaults to 3600 (1 hour).
     */
    OptionalInt presignedUrlExpiry();

    /**
     * Largest accepted upload, in bytes. Defaults to 5 GiB (S3 single PUT limit).
     */
    @Positive
    @WithDefault("5368709120")
    long maxUploadSize();

    /**
     * Create the bucket and import objects missing from the database at start-up.
     */
    @WithDefault("true")
    boolean initAtStart();
  }

  interface Files {
    /**
     * How long files stay in the trash before being deleted for good.
     */
    @WithDefault("P30D")
    Duration trashRetention();

    /**
     * Delay after which upload URLs never used, or uploads never confirmed, are cleaned.
     */
    @WithDefault("P1D")
    Duration pendingUploadExpiry();

    /**
     * Storage each user may fill, in bytes: files, trash and uploads in progress together.
     * Defaults to 10 GiB.
     */
    @Positive
    @WithDefault("10737418240")
    long userQuotaInBytes();
  }

  interface Thumbnails {
    /**
     * Longest side of a thumbnail, in pixels.
     */
    @Positive
    @WithDefault("640")
    int maxSide();

    /**
     * Images bigger than this, in bytes, get no thumbnail: they would be read into memory.
     */
    @Positive
    @WithDefault("52428800")
    long maxSourceSize();
  }

  interface Shares {
    /**
     * Wrong passwords accepted for one link before it refuses any attempt for
     * {@link #passwordLockoutDuration()}.
     */
    @Positive
    @WithDefault("10")
    int maxPasswordFailures();

    /**
     * How long a link refuses password attempts once {@link #maxPasswordFailures()} is reached,
     * counted from its first wrong password.
     */
    @WithDefault("PT15M")
    Duration passwordLockoutDuration();

    /**
     * Password checks run at the same time, all links together. Each one is CPU-heavy on
     * purpose; visitors beyond this are told to retry.
     */
    @Positive
    @WithDefault("4")
    int maxConcurrentPasswordChecks();

    /**
     * Longest validity a link can be given; links that never expire are not concerned.
     */
    @WithDefault("P365D")
    Duration maxLinkValidityDuration();
  }

  interface Health {
    /**
     * Health watch streams open at the same time; clients beyond this are refused.
     */
    @Positive
    @WithDefault("50")
    int maxWatchStreams();

    /**
     * How long a health watch stream lasts before the server ends it; clients reconnect.
     */
    @WithDefault("PT5M")
    Duration maxWatchDuration();
  }
}
