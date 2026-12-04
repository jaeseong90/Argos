/* SPDX-License-Identifier: Apache-2.0 */

/**
 * The GC event and crash report API of an instance (14 §4.10, ADR-0010 C-282 (1), (2)): the GC
 * events of a range from the ClickHouse {@code gc_events} table (template {@code
 * sql/gc/events.sql}), the crash report list (viewer, application scope) and one report's body
 * (operator, decrypted on read).
 *
 * <p>Owner: C-282.
 */
package io.argos.server.api.crashes;
