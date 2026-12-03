/* SPDX-License-Identifier: Apache-2.0 */

/**
 * The application map of the query API (14 §4.8 map, 15 §9.15, F-U11, ADR-0010 C-266): one
 * application with its callers, callees, databases and outgoing call hosts, and every application
 * of an environment. Every number is aggregated in ClickHouse; the package joins the aggregates and
 * caps the nodes.
 *
 * <p>Owner: C-266 (F-U11).
 */
package io.argos.server.api.map;
