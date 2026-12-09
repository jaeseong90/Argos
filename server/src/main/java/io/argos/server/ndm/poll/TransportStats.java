/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.ndm.poll;

/**
 * Engine-wide counters since start (self-metrics {@code argos_ndm_requests_total{type,result}} and
 * {@code argos_ndm_varbinds_total}, docs/24 section 6.8).
 *
 * @param getOk GET requests answered
 * @param getTimeout GET requests without answer (each try)
 * @param getError GET requests answered with an error or report
 * @param getNextOk GETNEXT answered
 * @param getNextTimeout GETNEXT without answer
 * @param getNextError GETNEXT errors
 * @param getBulkOk GETBULK answered
 * @param getBulkTimeout GETBULK without answer
 * @param getBulkError GETBULK errors
 * @param varBinds varbinds received
 * @param sockets open polling sockets
 */
public record TransportStats(
    long getOk,
    long getTimeout,
    long getError,
    long getNextOk,
    long getNextTimeout,
    long getNextError,
    long getBulkOk,
    long getBulkTimeout,
    long getBulkError,
    long varBinds,
    int sockets) {

  /** All zero. */
  public static final TransportStats ZERO = new TransportStats(0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0);
}
