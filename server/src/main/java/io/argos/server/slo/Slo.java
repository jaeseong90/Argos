/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.slo;

import io.argos.server.storage.postgres.slo.SloRepository.SloRow;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.Locale;
import java.util.UUID;
import org.jspecify.annotations.Nullable;

/**
 * One service level objective (ADR-0010 C-285 (9), PostgreSQL {@code slos} of V027): the HTTP
 * requests of an application, or of one of its services, measured by an SLI against a target over a
 * rolling window.
 *
 * @param id the SLO id ({@code slos.id}, the target id of its alert rules)
 * @param name the name (operator text, 1 to 100 characters)
 * @param description the description (operator text), or null
 * @param appId the application
 * @param serviceId the service ({@code xlog.service_id}, 64 bits), or null for every service
 * @param env the application's environment when given, or null
 * @param sliType what a good request is
 * @param latencyThreshold the latency threshold ({@link SliType#LATENCY} only), else null
 * @param targetPercent the target, 90.00 to 99.99
 * @param windowDays the rolling window, 7, 28 or 30 days
 * @param teamId the owning team, or null
 * @param createdBy the creating user, or null
 * @param updatedBy the user of the last change, or null
 * @param createdAt creation time
 * @param updatedAt time of the last change
 */
public record Slo(
    long id,
    String name,
    @Nullable String description,
    int appId,
    @Nullable Long serviceId,
    @Nullable String env,
    SliType sliType,
    @Nullable LatencyThreshold latencyThreshold,
    BigDecimal targetPercent,
    int windowDays,
    @Nullable UUID teamId,
    @Nullable UUID createdBy,
    @Nullable UUID updatedBy,
    Instant createdAt,
    Instant updatedAt) {

  /** The SLO of a stored row. */
  public static Slo of(SloRow r) {
    return new Slo(
        r.id(),
        r.name(),
        r.description(),
        r.appId(),
        r.serviceId(),
        r.env(),
        SliType.of(r.sliType()),
        LatencyThreshold.of(r.latencyThreshold()),
        r.targetPercent(),
        r.windowDays(),
        r.teamId(),
        r.createdBy(),
        r.updatedBy(),
        r.createdAt(),
        r.updatedAt());
  }

  /** The good requests of {@code c} by this SLO's SLI. */
  public long good(SloCounts c) {
    return switch (sliType) {
      case AVAILABILITY -> Math.max(0, c.total() - c.errors());
      case LATENCY ->
          latencyThreshold == LatencyThreshold.APDEX_4T
              ? c.satisfied() + c.tolerating()
              : c.satisfied();
    };
  }

  /** The bad requests of {@code c} by this SLO's SLI. */
  public long bad(SloCounts c) {
    return Math.max(0, c.total() - good(c));
  }

  /** What a good request is. */
  public enum SliType {
    /** Not an error (the error of the error rate: {@code xlog.error = 1}). */
    AVAILABILITY,
    /** At or under the latency threshold. */
    LATENCY;

    /** The stored and API value. */
    public String wire() {
      return name().toLowerCase(Locale.ROOT);
    }

    /** The type of a stored or API value, or null. */
    public static @Nullable SliType of(@Nullable String wire) {
      for (SliType t : values()) {
        if (t.wire().equals(wire)) {
          return t;
        }
      }
      return null;
    }
  }

  /**
   * The latency thresholds the rollups count (13 §4.2: {@code apdex_satisfied} and {@code
   * apdex_tolerating} at the Apdex T stamped on each request at receipt, the service's override or
   * the application's T).
   */
  public enum LatencyThreshold {
    /** Elapsed time at or under T ({@code apdex_satisfied}). */
    APDEX_T,
    /** Elapsed time at or under 4 T ({@code apdex_satisfied + apdex_tolerating}). */
    APDEX_4T;

    /** The stored and API value. */
    public String wire() {
      return name().toLowerCase(Locale.ROOT);
    }

    /** The threshold of a stored or API value, or null. */
    public static @Nullable LatencyThreshold of(@Nullable String wire) {
      for (LatencyThreshold t : values()) {
        if (t.wire().equals(wire)) {
          return t;
        }
      }
      return null;
    }
  }
}
