/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.logs.api;

import io.argos.server.session.api.IpMode;
import java.util.Objects;

/**
 * Where a set of log lines comes from (ADR-0010 C-280 (10)).
 *
 * @param intake the intake that received them ({@code grpc}; a metric label, fixed values only)
 * @param appId application
 * @param env environment
 * @param instanceId instance
 * @param ipMode the origin's IP collection mode: addresses in the lines are masked by it
 * @param receivedAtMs server receive time, epoch milliseconds (the D-15 guard)
 * @param tsCorrectionMs milliseconds subtracted from the line times (ADR-0010 C-129), at least 0
 */
public record LogOrigin(
    String intake,
    int appId,
    String env,
    int instanceId,
    IpMode ipMode,
    long receivedAtMs,
    long tsCorrectionMs) {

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
