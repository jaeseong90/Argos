/* SPDX-License-Identifier: Apache-2.0 */

/**
 * Dynamic method profiling sessions (F-A18, ADR-0010 C-279 (6); 12 §6.3, 14 §4.10, 16 §5.6): {@link
 * io.argos.server.admin.profiling.ProfilingService} starts temporary custom method rules with a TTL
 * on one instance through a {@code ConfigPush}, records their answer, their early stop and their
 * end (the agent reverts them by itself), and summarizes the METHOD steps of the session window.
 */
package io.argos.server.admin.profiling;
