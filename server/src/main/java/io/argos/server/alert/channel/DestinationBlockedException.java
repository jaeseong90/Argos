/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.alert.channel;

import io.argos.server.api.error.ApiException;
import io.argos.server.api.error.ErrorCode;

/**
 * A notification destination failed the validation of 16 §8.1 (SEC-51): 422 {@code
 * webhook_destination_blocked} with the detail {@code {field: "target", reason}} (14 §8 example 4).
 * The URL, host name and resolved addresses are never part of it.
 *
 * <p>Reasons: {@code invalid_url}, {@code scheme} (not https and http not allowed), {@code
 * userinfo}, {@code dns} (no address, or the lookup timed out), a blocked range of {@link
 * BlockedRanges} ({@code loopback}, {@code private}, {@code link_local}, ...) and {@code
 * own_address} (an address of this server or of its public origin); {@code invalid_host} for a
 * malformed SNMP receiver host or port.
 */
public final class DestinationBlockedException extends ApiException {

  private static final long serialVersionUID = 1L;

  private final String reason;

  /** The exception with a fixed reason code, about the field {@code target}. */
  public DestinationBlockedException(String reason) {
    this("target", reason);
  }

  /**
   * The exception with a fixed reason code about another field: {@code api_base} of a Telegram
   * channel, {@code host} of an SNMP trap channel (12 §5.14.2, C-316).
   */
  public DestinationBlockedException(String field, String reason) {
    super(ErrorCode.WEBHOOK_DESTINATION_BLOCKED, "The destination is not allowed");
    this.reason = reason;
    detail(field, reason);
  }

  /** The same refusal about {@code field}. */
  public DestinationBlockedException about(String field) {
    return new DestinationBlockedException(field, reason);
  }

  /** The reason code. */
  public String reason() {
    return reason;
  }
}
