/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.api.databases;

import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.jspecify.annotations.Nullable;

/**
 * The two managed database recommendations from CloudWatch (docs/21 section 5.4): a sustained disk
 * queue ({@code disk_queue_depth}) and low free storage ({@code low_storage}). Only a database
 * whose CloudWatch metrics are collected has the figures; the others get nothing.
 *
 * <ul>
 *   <li>{@code disk_queue_depth}: the average {@code DiskQueueDepth} of the last hour (at least
 *       {@link #MIN_POINTS} minutes of data) at least {@link #QUEUE_WARNING} is a warning, at least
 *       {@link #QUEUE_CRITICAL} critical: I/O requests wait for the volume (provisioned IOPS or
 *       throughput too low for the load, or queries reading too much).
 *   <li>{@code low_storage}: the last free storage below {@link #STORAGE_WARNING_PERCENT} % of the
 *       allocated storage is a warning, below {@link #STORAGE_CRITICAL_PERCENT} % critical; with
 *       storage autoscaling and room left below the maximum, one level lower (RDS grows the volume
 *       by itself).
 * </ul>
 */
final class ManagedRecommendations {

  /** The window of the disk queue figure. */
  static final Duration WINDOW = Duration.ofHours(1);

  static final int MIN_POINTS = 10;
  static final double QUEUE_WARNING = 5;
  static final double QUEUE_CRITICAL = 20;
  static final double STORAGE_WARNING_PERCENT = 20;
  static final double STORAGE_CRITICAL_PERCENT = 10;

  static final String DISK_QUEUE_DEPTH = "aws_rds_disk_queue_depth";
  static final String FREE_PERCENT = "aws_rds_free_storage_space_percent";
  static final String FREE_BYTES = "aws_rds_free_storage_space_bytes";
  static final String ALLOCATED = "aws_rds_allocated_storage_bytes";
  static final String MAX_ALLOCATED = "aws_rds_max_allocated_storage_bytes";

  /** One metric's figures in the window. */
  record Figure(double avg, double max, double last, long points) {}

  private ManagedRecommendations() {}

  /** The recommendations of a database's figures by metric name (none without figures). */
  static void add(Map<String, Figure> figures, List<DbmViews.Recommendation> out) {
    Figure queue = figures.get(DISK_QUEUE_DEPTH);
    if (queue != null
        && queue.points() >= MIN_POINTS
        && Double.isFinite(queue.avg())
        && queue.avg() >= QUEUE_WARNING) {
      Map<String, Object> d = new LinkedHashMap<>();
      d.put("source", "cloudwatch");
      d.put("avg_disk_queue_depth", round(queue.avg()));
      d.put("max_disk_queue_depth", round(queue.max()));
      d.put("minutes", queue.points());
      out.add(
          recommendation(
              "disk_queue_depth", queue.avg() >= QUEUE_CRITICAL ? "critical" : "warning", d));
    }
    Figure free = figures.get(FREE_PERCENT);
    if (free != null && Double.isFinite(free.last()) && free.last() < STORAGE_WARNING_PERCENT) {
      int level = free.last() < STORAGE_CRITICAL_PERCENT ? 2 : 1;
      Figure allocated = figures.get(ALLOCATED);
      Figure max = figures.get(MAX_ALLOCATED);
      boolean autoscaling =
          allocated != null
              && max != null
              && max.last() > allocated.last()
              && allocated.last() < 0.9 * max.last();
      if (autoscaling) {
        level--;
      }
      Map<String, Object> d = new LinkedHashMap<>();
      d.put("source", "cloudwatch");
      d.put("free_storage_percent", round(free.last()));
      Figure bytes = figures.get(FREE_BYTES);
      if (bytes != null) {
        d.put("free_storage_bytes", (long) bytes.last());
      }
      if (allocated != null) {
        d.put("allocated_storage_bytes", (long) allocated.last());
      }
      if (max != null) {
        d.put("max_allocated_storage_bytes", (long) max.last());
      }
      d.put("storage_autoscaling", autoscaling);
      out.add(
          recommendation(
              "low_storage", level >= 2 ? "critical" : level == 1 ? "warning" : "info", d));
    }
  }

  private static DbmViews.Recommendation recommendation(
      String kind, String severity, Map<String, Object> detail) {
    return new DbmViews.Recommendation(kind, severity, null, null, null, null, null, null, detail);
  }

  private static double round(double v) {
    return Math.round(v * 100) / 100.0;
  }

  /** A figure from a query row's values (null values count as absent). */
  static @Nullable Figure figure(
      @Nullable Double avg, @Nullable Double max, @Nullable Double last, long points) {
    if (avg == null || max == null || last == null) {
      return null;
    }
    return new Figure(avg, max, last, points);
  }
}
