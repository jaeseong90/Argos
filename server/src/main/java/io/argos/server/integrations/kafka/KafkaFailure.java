/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.integrations.kafka;

import java.util.Objects;
import org.jspecify.annotations.Nullable;

/**
 * A failed Kafka call as the runner sees it: a reason code of {@link KafkaReasons} and a short
 * detail (the error class, never a password, a JAAS configuration or record data).
 */
public final class KafkaFailure extends RuntimeException {
  private static final long serialVersionUID = 1L;

  /** At most this much of a detail is kept. */
  static final int MAX_DETAIL = 200;

  private final String reason;
  private final @Nullable String detail;

  public KafkaFailure(String reason, @Nullable String detail) {
    super(reason, null, false, false);
    this.reason = Objects.requireNonNull(reason, "reason");
    this.detail = detail == null ? null : sanitize(detail);
  }

  /** The reason code. */
  public String reason() {
    return reason;
  }

  /** The detail, or null. */
  public @Nullable String detail() {
    return detail;
  }

  /** One line, cut to {@value #MAX_DETAIL} characters. */
  static String sanitize(String text) {
    String oneLine = text.replaceAll("[\\r\\n\\t]+", " ");
    return oneLine.length() <= MAX_DETAIL ? oneLine : oneLine.substring(0, MAX_DETAIL) + "...";
  }
}
