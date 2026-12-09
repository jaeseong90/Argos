/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.metricstore;

import java.time.Duration;

/**
 * The hard limits of the generic metric store (ADR-0011 C-290, C-295 (2); 12 §3.11, 13 §6.5, 14
 * §4.24). Constants, not configuration: they bound memory and query cost on every installation.
 */
public final class MetricStoreLimits {

  private MetricStoreLimits() {}

  // --- write side ------------------------------------------------------------------------------

  /** Active series per entity (C-295 (2)). */
  public static final int MAX_SERIES_PER_ENTITY = 2_000;

  /** Active series per metric name (C-295 (2)). */
  public static final int MAX_SERIES_PER_NAME = 50_000;

  /**
   * Active series in all: bounds the server's memory (about 100 bytes each, about 60 MB). 600,000
   * since network device monitoring (ADR-0011 C-307 (13) PD-3: 1,000 devices with 24 monitored
   * interfaces of 19 series each need about 500,000); was 200,000.
   */
  public static final int MAX_SERIES_TOTAL = 600_000;

  /** Distinct metric names in the dictionary. */
  public static final int MAX_NAMES = 10_000;

  /** A series is active while it was seen within this time (the caps count active series). */
  public static final Duration ACTIVE_WINDOW = Duration.ofHours(24);

  /** Points waiting for the writer; more are dropped and counted ({@code queue_full}). */
  public static final int QUEUE_POINTS = 200_000;

  /** The writer flushes at least this often (C-295 (2): 1 to 5 s). */
  public static final Duration FLUSH_INTERVAL = Duration.ofSeconds(2);

  /** Points per ClickHouse block. */
  public static final int FLUSH_POINTS = 50_000;

  /** How often {@code metric_series.last_seen} is persisted for active series. */
  public static final Duration LAST_SEEN_PERSIST = Duration.ofHours(1);

  /** Oldest accepted point (older points are invalid: {@code timestamp}). */
  public static final Duration MAX_POINT_AGE = Duration.ofHours(24);

  /** Newest accepted point ahead of the server clock. */
  public static final Duration MAX_POINT_FUTURE = Duration.ofMinutes(5);

  /** Characters of a unit. */
  public static final int MAX_UNIT_CHARS = 32;

  // --- read side -------------------------------------------------------------------------------

  /** Queries of one {@code POST /api/v1/metrics/query} (C-295 (2)). */
  public static final int MAX_QUERIES_PER_REQUEST = 10;

  /** Filter keys of one query ({@code MetricQuery}). */
  public static final int MAX_FILTER_KEYS = 20;

  /** Values of one filter key ({@code MetricQuery}). */
  public static final int MAX_FILTER_VALUES = 32;

  /** Group-by keys of one query ({@code MetricQuery}). */
  public static final int MAX_GROUP_BY = 4;

  /** Result series of one query ({@code MetricQuery}). */
  public static final int MAX_RESULT_SERIES = 500;

  /**
   * Values (series times steps) of one result: the reader profile returns at most 200,000 rows, so
   * a step with more than 380 buckets keeps fewer than 500 series.
   */
  public static final int MAX_RESULT_VALUES = 190_000;

  /** Steps of an automatic step ({@code MetricQuery}). */
  public static final int AUTO_MAX_STEPS = 300;

  /** Series a query may read (matched by name and filters); more is 400 {@code limit_exceeded}. */
  public static final int MAX_QUERY_SERIES = 5_000;

  /** Entities whose series a query may read (the entity-first pruning list). */
  public static final int MAX_QUERY_ENTITIES = 5_000;

  /** Names of one catalog page. */
  public static final int MAX_CATALOG_NAMES = 1_000;

  /** Values of one tag value page. */
  public static final int MAX_CATALOG_VALUES = 1_000;

  /** Characters of a catalog prefix. */
  public static final int MAX_PREFIX_CHARS = 128;
}
