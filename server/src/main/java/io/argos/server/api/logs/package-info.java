/* SPDX-License-Identifier: Apache-2.0 */

/**
 * The log API (14 §4.20, ADR-0010 C-280 (7)): the search with keyset paging, the CSV export, the
 * level histogram, the loggers of a range and the lines of a trace, read from the ClickHouse {@code
 * logs} table through the templates {@code sql/logs/*}.
 *
 * <p>Owner: C-280.
 */
package io.argos.server.api.logs;
