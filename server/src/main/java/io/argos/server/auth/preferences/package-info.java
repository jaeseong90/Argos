/* SPDX-License-Identifier: Apache-2.0 */

/**
 * A user's alert sound and desktop notification settings (JENNIFER P0 (3), ADR-0011 C-313, C-314;
 * 12 §5.14.3, 14 §4.1, 16 §8.9): the key allow list with its value ranges and defaults, and the
 * service behind {@code GET·PUT /auth/me/preferences}. The server never decides a sound or a
 * notification; the browser does, from the WebSocket {@code alert} push and these settings.
 */
package io.argos.server.auth.preferences;
