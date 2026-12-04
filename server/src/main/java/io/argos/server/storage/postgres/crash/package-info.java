/* SPDX-License-Identifier: Apache-2.0 */

/**
 * PostgreSQL access of the JVM crash reports (ADR-0010 C-282 (2); V021 {@code crash_reports}, 13
 * §12.8): the deduplicated insert with its {@code events} row {@code crash}, the list and the
 * envelope of a report (the envelope only; encryption is {@code
 * io.argos.server.secrets.EnvelopeCipher} in the caller), the window count of the alert metric
 * {@code jvm_crashes} and the 90-day retention.
 *
 * <p>Owner: C-282.
 */
package io.argos.server.storage.postgres.crash;
