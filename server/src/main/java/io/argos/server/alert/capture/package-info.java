/* SPDX-License-Identifier: Apache-2.0 */

/**
 * Automatic evidence capture of a critical alert (ADR-0010 C-285 (6), rule option {@code
 * on_fire_capture}): thread dumps and heap histograms the server requests as actor {@code system}
 * through the remote command path, with the per-instance command limits and a server-wide cap.
 */
package io.argos.server.alert.capture;
