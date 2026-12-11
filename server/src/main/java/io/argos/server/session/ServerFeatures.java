/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.session;

import java.nio.charset.StandardCharsets;
import java.util.List;

/**
 * The additive features this server accepts, announced in {@code ServerHello.features} (11 §4.2,
 * DSN-11-12, ADR-0011 C-310). An agent sends a feature's data only when its name is in the list; an
 * older server sends none, and an agent ignores names it does not know.
 *
 * <p>A name goes into {@link #ANNOUNCED} only once this server stores the data end to end (for
 * {@link #JDBC_ISSUE_STEP}: the ClickHouse {@code profile_step.type} value 12 and its writer).
 */
public final class ServerFeatures {

  /** The server stores {@code StepType.JDBC_ISSUE} steps (ADR-0011 C-310). */
  public static final String JDBC_ISSUE_STEP = "jdbc_issue_step";

  /**
   * The server takes 1-second {@code ActiveTransactionSnapshot} summaries ({@code summary_only},
   * {@code elapsed_ms}) between full snapshots and uses them for the live console's {@code pulse}
   * only, never storing them (ADR-0011 C-329 (5)).
   */
  public static final String ACTIVE_SUMMARY = "active_summary";

  /** 11 §4.2: at most 32 names. */
  public static final int MAX_FEATURES = 32;

  /** 11 §4.2: each name at most 32 bytes (UTF-8). */
  public static final int MAX_NAME_BYTES = 32;

  /**
   * The names sent in every accepted {@code ServerHello}. Empty until a JENNIFER P0 lane makes its
   * feature storable (the lane that adds the storage adds the name here).
   */
  public static final List<String> ANNOUNCED = List.of(JDBC_ISSUE_STEP, ACTIVE_SUMMARY);

  static {
    check(ANNOUNCED);
  }

  private ServerFeatures() {}

  /**
   * Fails when {@code names} breaks the 11 §4.2 caps (more than 32 names, an empty name or one over
   * 32 bytes, a duplicate).
   */
  static void check(List<String> names) {
    if (names.size() > MAX_FEATURES) {
      throw new IllegalStateException("At most " + MAX_FEATURES + " ServerHello.features");
    }
    for (int i = 0; i < names.size(); i++) {
      String name = names.get(i);
      int bytes = name.getBytes(StandardCharsets.UTF_8).length;
      if (bytes == 0 || bytes > MAX_NAME_BYTES) {
        throw new IllegalStateException(
            "A ServerHello.features name has 1 to " + MAX_NAME_BYTES + " bytes: " + name);
      }
      if (names.subList(0, i).contains(name)) {
        throw new IllegalStateException("Duplicate ServerHello.features name: " + name);
      }
    }
  }
}
