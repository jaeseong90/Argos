/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.logs.api;

import java.util.List;

/**
 * The service boundary of the log pipeline (ADR-0010 C-280 (6), (10); 12 §3.10): an intake hands
 * already decoded log lines of one origin to the log component, which owns everything after this
 * call (quota, masking, its queue, its ClickHouse writer, its self metrics; the retention is {@code
 * argos.retention.logs}). The gRPC {@code SendLogs} path of the collector is one intake; a later
 * file shipper or HTTP intake (1.x) calls the same method and needs no part of the gRPC path.
 *
 * <p>An intake does its own protocol checks (limits, deduplication of resent batches) before the
 * call. The call never blocks on ClickHouse: it decides the quota, queues the kept lines and
 * returns; lines it cannot keep are counted and reported in {@link Result#dropped()}.
 */
public interface LogIntake {

  /**
   * Takes the lines of one origin.
   *
   * @param origin who sent them and when they were received
   * @param lines decoded lines, in the order received
   * @return how many were queued and how many dropped (quota, full queue)
   */
  Result accept(LogOrigin origin, List<LogLine> lines);

  /**
   * Whether {@code lines} lines of about {@code bytes} bytes fit the queue now (ADR-0011 C-340): an
   * intake whose sender keeps lines until they are taken (the host agent's disk queue) asks first
   * and answers a retryable refusal instead of handing in lines {@link #accept} would drop. A true
   * answer is no promise: a concurrent intake may fill the queue meanwhile.
   */
  default boolean hasRoom(int lines, long bytes) {
    return true;
  }

  /**
   * The outcome of {@link #accept}.
   *
   * @param accepted lines queued for the writer
   * @param dropped lines not kept (counted in {@code argos_logs_dropped_total})
   */
  record Result(int accepted, int dropped) {}
}
