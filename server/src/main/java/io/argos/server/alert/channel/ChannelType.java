/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.alert.channel;

import java.util.Locale;
import java.util.Optional;

/**
 * The channel types of 14 §4.13 ({@code notification_channels.type}, VARCHAR(16)): the first three
 * of WO-25 and the four of ADR-0011 C-315 (12 §5.14.2).
 */
public enum ChannelType {
  /** Mail through the configured SMTP server ({@code argos.alert.smtp.*}). */
  EMAIL("email"),
  /** A Slack incoming webhook. */
  SLACK("slack"),
  /** A generic HTTPS webhook with the {@code X-Argos-Signature} header. */
  WEBHOOK("webhook"),
  /** A Microsoft Teams workflow or connector webhook: an Adaptive Card 1.4 (C-315). */
  TEAMS("teams"),
  /** A Telegram bot's {@code sendMessage} (plain text, C-315). */
  TELEGRAM("telegram"),
  /** SNMPv2-Trap or InformRequest PDUs to an EMS (UDP, C-317). */
  SNMP_TRAP("snmp_trap"),
  /** A webhook whose body is an operator template: SMS and messenger relays (C-318). */
  TEMPLATED_WEBHOOK("webhook_template");

  private final String wire;

  ChannelType(String wire) {
    this.wire = wire;
  }

  /** The stored and API value ({@code email}, ..., {@code webhook_template}). */
  public String wire() {
    return wire;
  }

  /** The type of a stored or API value. */
  public static Optional<ChannelType> of(String value) {
    if (value == null) {
      return Optional.empty();
    }
    String v = value.strip().toLowerCase(Locale.ROOT);
    for (ChannelType t : values()) {
      if (t.wire.equals(v)) {
        return Optional.of(t);
      }
    }
    return Optional.empty();
  }

  /** Whether the API {@code target} is a URL (webhook, Slack, Teams, templated webhook). */
  public boolean urlTarget() {
    return this == SLACK || this == WEBHOOK || this == TEAMS || this == TEMPLATED_WEBHOOK;
  }

  /** Whether deliveries are HTTP requests (every type but e-mail and SNMP trap). */
  public boolean http() {
    return this != EMAIL && this != SNMP_TRAP;
  }

  /**
   * Whether the common delivery rules of 12 §5.14.2 apply (C-315): only HTTP 408, 429, 5xx, a
   * connection failure or a time-out are retried, and a 429 {@code Retry-After} of at most 30 s is
   * waited for. The three earlier types keep retrying every failure (12 §5.5).
   */
  public boolean classifiedRetry() {
    return this == TEAMS || this == TELEGRAM || this == SNMP_TRAP || this == TEMPLATED_WEBHOOK;
  }

  /** Whether requests may carry {@code X-Argos-Signature} with the channel's signing keys. */
  public boolean signable() {
    return this == WEBHOOK || this == TEMPLATED_WEBHOOK;
  }
}
