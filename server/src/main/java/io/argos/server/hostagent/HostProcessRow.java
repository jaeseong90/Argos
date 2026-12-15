/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.hostagent;

import java.time.Instant;

/**
 * One row of {@code host_processes} (CH V012, docs/27 section 3.3.12, ADR-0011 C-343 (1)): the
 * processes of one executable name in one top-process scrape of one host, added up. No pid, command
 * line, argument, owner or path (SEC-143).
 *
 * @param ts the scrape time (seconds)
 * @param entityId the host entity
 * @param name the executable name (at most 128 characters, untrusted)
 * @param processes the processes of that name
 * @param cpuPercent CPU percent of one core summed over the processes and CPU states, NaN when the
 *     scrape had no CPU figure (the collector's first scrape)
 * @param rssBytes resident memory summed over the processes
 */
public record HostProcessRow(
    Instant ts, long entityId, String name, int processes, double cpuPercent, long rssBytes) {}
