/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.integrations.spi.snmp;

import java.util.Objects;
import org.jspecify.annotations.Nullable;

/**
 * A failed SNMP request, classified (docs/24 section 3.6). The message is the reason code and a
 * fixed English hint only: never a community, key, value or device-provided text (SEC-120).
 */
public final class SnmpException extends Exception {

  private static final long serialVersionUID = 1L;

  /** No response after the retries. */
  public static final String TIMEOUT = "timeout";

  /** The device has no such v3 user. */
  public static final String USM_UNKNOWN_USER = "usm_unknown_user";

  /** Authentication password or protocol mismatch. */
  public static final String USM_WRONG_DIGEST = "usm_wrong_digest";

  /** Privacy password, protocol or key extension mismatch. */
  public static final String USM_DECRYPTION_ERROR = "usm_decryption_error";

  /** Time window resynchronisation failed. */
  public static final String USM_NOT_IN_TIME_WINDOW = "usm_not_in_time_window";

  /** The device refuses the security level. */
  public static final String USM_UNSUPPORTED_SECURITY_LEVEL = "usm_unsupported_security_level";

  /** The response did not fit even at the smallest batch. */
  public static final String TOO_BIG = "too_big";

  /** The device answered with an error status (genErr, noAccess, ...). */
  public static final String SNMP_ERROR = "snmp_error";

  /** A malformed or unexpected response. */
  public static final String MALFORMED = "malformed_response";

  /** The address is outside the credential scope (never sent). */
  public static final String CREDENTIAL_OUT_OF_SCOPE = "credential_out_of_scope";

  /** The address is not allowed (loopback, broadcast, ...: never sent, SEC-122). */
  public static final String ADDRESS_BLOCKED = "address_blocked";

  /** The run's budget ended. */
  public static final String BUDGET = "poll_budget_exceeded";

  /** A local I/O failure (socket). */
  public static final String IO = "io_error";

  private final String reason;
  private final @Nullable String hint;

  /**
   * A classified failure.
   *
   * @param reason a reason code ({@code [a-z_]+})
   * @param hint a fixed English hint, or null
   */
  public SnmpException(String reason, @Nullable String hint) {
    super(Objects.requireNonNull(reason, "reason"));
    this.reason = reason;
    this.hint = hint;
  }

  /** The reason code. */
  public String reason() {
    return reason;
  }

  /** The hint, or null. */
  public @Nullable String hint() {
    return hint;
  }

  /** Whether the device did not answer at all. */
  public boolean isTimeout() {
    return TIMEOUT.equals(reason);
  }
}
