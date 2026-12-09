/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.ndm.trap;

import java.time.Duration;

/** The limits of the trap listener (docs/24 sections 8.2, 8.3 and 8.6, SEC-123). */
public final class TrapLimits {

  /** Bytes of one datagram at most; a longer one is dropped before decoding ({@code too_big}). */
  public static final int PACKET_MAX_BYTES = 16 * 1024;

  /** Datagrams per second and source on average. */
  public static final double PER_SOURCE_PER_SECOND = 20;

  /** Datagrams one source may send at once. */
  public static final int PER_SOURCE_BURST = 200;

  /** Datagrams per second of all sources on average. */
  public static final double GLOBAL_PER_SECOND = 1_000;

  /** Datagrams all sources may send at once. */
  public static final int GLOBAL_BURST = 5_000;

  /** Sources tracked at most (least recently seen dropped first). */
  public static final int SOURCES_TRACKED = 10_000;

  /** Varbinds of one notification at most; more is {@code too_big}. */
  public static final int VARBINDS_MAX = 128;

  /** Bytes of one varbind value at most; longer values are cut and the trap flagged. */
  public static final int VALUE_MAX_BYTES = 1024;

  /** Bytes of all varbind values of one notification at most; the rest is cut. */
  public static final int VALUES_TOTAL_MAX_BYTES = 16 * 1024;

  /** Decoded notifications waiting for the processor at most ({@code queue_full}). */
  public static final int QUEUE = 10_000;

  /** Bytes of decoded notifications waiting for the processor at most ({@code queue_full}). */
  public static final long QUEUE_BYTES = 32L * 1024 * 1024;

  /** Bytes of encoded rows waiting for ClickHouse at most ({@code store_failed}). */
  public static final long STORE_BUFFER_BYTES = 64L * 1024 * 1024;

  /** Rows kept in memory while ClickHouse does not take them, at most (PD-8). */
  public static final int STORE_BUFFER_ROWS = 50_000;

  /** How long rows wait in memory for ClickHouse at most (PD-8). */
  public static final Duration STORE_BUFFER_TIME = Duration.ofSeconds(60);

  /** The window of the repeat summary (docs/24 section 8.6). */
  public static final Duration DEDUP_WINDOW = Duration.ofSeconds(60);

  /** Open repeat windows at most (one per device, trap OID and varbind hash). */
  public static final int DEDUP_KEYS = 10_000;

  /** v3 engines (time entries) tracked at most. */
  public static final int ENGINES_TRACKED = 10_000;

  /** Localized v3 user keys kept at most (user x engine, least recently used dropped first). */
  public static final int LOCALIZED_KEYS = 10_000;

  /** New key localizations (user x engine not cached) per second of all senders. */
  public static final double LOCALIZATIONS_PER_SECOND = 50;

  /** Unmatched sources counted at most. */
  public static final int UNMATCHED_SOURCES = 1_000;

  /** Distinct {@code trap} label values of {@code snmp_trap_count} per device at most. */
  public static final int TRAP_LABELS_PER_DEVICE = 200;

  private TrapLimits() {}
}
