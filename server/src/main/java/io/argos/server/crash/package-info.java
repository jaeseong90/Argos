/* SPDX-License-Identifier: Apache-2.0 */

/**
 * JVM crash reports (ADR-0010 C-282 (2), 12 §4.5): the {@code CrashReport} messages of the session
 * stream are stored once per file (instance, file name, size, modification time) with the body
 * envelope-encrypted like command results (16 §8.3), an instance event {@code crash} at the crash
 * time, the 90-day retention and the alert metric {@code jvm_crashes}.
 *
 * <p>Owner: C-282.
 */
package io.argos.server.crash;
