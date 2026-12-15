/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.hostagent;

/**
 * Why the host agent's OTLP intake did not store data (docs/27 section 3.3.2, ADR-0011 C-339): the
 * reason codes of {@code argos_collector_rejected_total{reason}} and of the audit records. The
 * partial success message a collector logs names the reason in words, never a token.
 */
public final class HostAgentReasons {

  /** The host is bound to another host token (C-339 (2)). */
  public static final String BOUND_TO_OTHER_TOKEN = "host_bound_to_other_token";

  /** More requests a second of one host than allowed. */
  public static final String RATE = "host_rate";

  /** The token has its most hosts ({@code argos.host-agent.max-hosts-per-token}). */
  public static final String TOKEN_HOSTS = "host_token_hosts";

  /** The token added its most hosts this minute ({@code argos.host-agent.new-hosts-per-minute}). */
  public static final String NEW_HOSTS = "host_new_hosts";

  /** The server tracks its most host agent hosts (20,000). */
  public static final String HOST_LIMIT = "host_limit";

  /** The token sent more data points than {@code argos.host-agent.points-per-second} allows. */
  public static final String TOKEN_POINTS = "host_token_points";

  /** A label value of a point is longer than 128 characters. */
  public static final String LABEL_TOO_LONG = "host_label_too_long";

  /** A host reported more than 64 file systems, disks or network interfaces. */
  public static final String LABEL_VALUES = "host_label_values";

  /** A resource without a usable {@code host.name}. */
  public static final String NO_HOST_NAME = "host_no_host_name";

  /** A log request with more than {@code HostLogIntake.MAX_LOG_RECORDS} records (C-340). */
  public static final String LOG_RECORDS = "host_log_records";

  /**
   * The token sent more log lines or bytes than {@code argos.host-agent.log-lines-per-second} or
   * {@code log-bytes-per-second} allow (C-340, C-339 (3)); refused retryably, the agent keeps the
   * lines.
   */
  public static final String LOG_TOKEN_RATE = "host_log_token_rate";

  /**
   * One host sent more log lines or bytes than {@code
   * argos.host-agent.log-lines-per-host-per-second} or {@code log-bytes-per-host-per-second} allow;
   * refused retryably.
   */
  public static final String LOG_HOST_RATE = "host_log_host_rate";

  /** The log component's queue is full; refused retryably. */
  public static final String LOG_QUEUE_FULL = "host_log_queue_full";

  private HostAgentReasons() {}
}
