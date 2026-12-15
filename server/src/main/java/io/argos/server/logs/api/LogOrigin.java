/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.logs.api;

import io.argos.server.session.api.IpMode;
import java.util.Objects;

/**
 * Where a set of log lines comes from (ADR-0010 C-280 (10)).
 *
 * @param intake the intake that received them ({@code grpc}, {@code otlp}; a metric label, fixed
 *     values only)
 * @param appId application
 * @param env environment
 * @param instanceId instance
 * @param ipMode the origin's IP collection mode: addresses in the lines are masked by it
 * @param receivedAtMs server receive time, epoch milliseconds (the D-15 guard)
 * @param tsCorrectionMs milliseconds subtracted from the line times (ADR-0010 C-129), at least 0
 * @param entityId the host entity of a host agent origin (ADR-0011 C-340; {@code appId} and {@code
 *     instanceId} are then 0), 0 for a Java agent origin
 */
public record LogOrigin(
    String intake,
    int appId,
    String env,
    int instanceId,
    IpMode ipMode,
    long receivedAtMs,
    long tsCorrectionMs,
    long entityId) {

  /** A Java agent origin. */
  public LogOrigin(
      String intake,
      int appId,
      String env,
      int instanceId,
      IpMode ipMode,
      long receivedAtMs,
      long tsCorrectionMs) {
    this(intake, appId, env, instanceId, ipMode, receivedAtMs, tsCorrectionMs, 0L);
  }

  /** A host agent origin (ADR-0011 C-340): no application, no instance. */
  public static LogOrigin host(
      String intake, long entityId, String env, IpMode ipMode, long receivedAtMs) {
    return new LogOrigin(intake, 0, env, 0, ipMode, receivedAtMs, 0L, entityId);
  }

  /** Whether the lines come from a host agent. */
  public boolean host() {
    return entityId != 0;
  }

  /** Validates. */
  public LogOrigin {
    Objects.requireNonNull(intake, "intake");
    Objects.requireNonNull(env, "env");
    Objects.requireNonNull(ipMode, "ipMode");
    if (tsCorrectionMs < 0) {
      throw new IllegalArgumentException("tsCorrectionMs < 0: " + tsCorrectionMs);
    }
  }
}
