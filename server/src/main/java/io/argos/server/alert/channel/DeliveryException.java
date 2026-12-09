/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.alert.channel;

import java.time.Duration;

/**
 * A delivery attempt failed (12 §5.5). The message is a fixed error code, stored in {@code
 * notification_deliveries.error}: never a URL, host, address, credential, token or response text,
 * so the exception may be logged as it is. No stack trace (an expected outcome).
 *
 * <p>Codes: {@code connect_timeout}, {@code connect_failed}, {@code tls_failed}, {@code timeout},
 * {@code io_error}, {@code protocol_error}, {@code redirect}, {@code http_status}, {@code
 * starttls_unavailable}, {@code auth_failed}, {@code smtp_rejected}, {@code recipient_not_allowed},
 * {@code smtp_not_configured}, {@code destination_blocked}, {@code secret_unavailable}, {@code
 * no_signing_key}; for the channels of ADR-0011 C-315 also {@code unexpected_status} (a 2xx other
 * than Teams' 200 and 202), {@code telegram_not_ok} (an answer without {@code "ok": true}), {@code
 * success_match_failed} (the response body lacks the channel's success literal), {@code
 * rendered_too_long} (a rendered template above 16 KiB), {@code inform_timeout}, {@code
 * inform_error} (an SNMP inform answered with a non-zero error-status), {@code snmp_unavailable}
 * (the trap sender is not running) and {@code channel_not_supported} (a report to a channel type
 * that does not take reports).
 *
 * <p>The common retry rule of 12 §5.14.2 ({@link ChannelType#classifiedRetry()}): {@link
 * #retryable()} says whether another attempt may succeed (HTTP 408, 429, 5xx, a connection failure
 * or a time-out); {@link #retryAfter()} is the wait a 429 asked for ({@code Retry-After}, or
 * Telegram's {@code parameters.retry_after}).
 */
public final class DeliveryException extends Exception {

  private static final long serialVersionUID = 1L;

  private final String code;
  private final Integer statusCode;
  private final Boolean retryable;
  private final transient Duration retryAfter;

  /** A failure with a fixed code (not classified: every attempt is retried). */
  public DeliveryException(String code) {
    this(code, null);
  }

  /** A failure with a fixed code and the HTTP status or SMTP reply code that caused it. */
  public DeliveryException(String code, Integer statusCode) {
    this(code, statusCode, null, null);
  }

  private DeliveryException(
      String code, Integer statusCode, Boolean retryable, Duration retryAfter) {
    super(code, null, false, false);
    this.code = code;
    this.statusCode = statusCode;
    this.retryable = retryable;
    this.retryAfter = retryAfter;
  }

  /** A failure another attempt may fix (a connection failure, a time-out, HTTP 408 or 5xx). */
  public static DeliveryException transientFailure(String code, Integer statusCode) {
    return new DeliveryException(code, statusCode, Boolean.TRUE, null);
  }

  /** A 429 (or Telegram 429) with the wait the destination asked for, null when it gave none. */
  public static DeliveryException throttled(String code, Integer statusCode, Duration retryAfter) {
    return new DeliveryException(code, statusCode, Boolean.TRUE, retryAfter);
  }

  /** A failure another attempt will not fix (any other 4xx, a refused answer). */
  public static DeliveryException permanent(String code, Integer statusCode) {
    return new DeliveryException(code, statusCode, Boolean.FALSE, null);
  }

  /**
   * The failure of an HTTP answer by its status (12 §5.14.2): 408, 429 and 5xx are transient, every
   * other status permanent.
   */
  public static DeliveryException ofStatus(String code, int status, Duration retryAfter) {
    if (status == 429) {
      return throttled(code, status, retryAfter);
    }
    if (status == 408 || status >= 500) {
      return transientFailure(code, status);
    }
    return permanent(code, status);
  }

  /** The error code. */
  public String code() {
    return code;
  }

  /** The HTTP status or SMTP reply code, when the peer answered. */
  public Integer statusCode() {
    return statusCode;
  }

  /** Whether another attempt may succeed; null when the failure is not classified. */
  public Boolean retryable() {
    return retryable;
  }

  /** The wait a 429 asked for, or null. */
  public Duration retryAfter() {
    return retryAfter;
  }
}
