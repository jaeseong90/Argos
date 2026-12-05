/* SPDX-License-Identifier: Apache-2.0 */

/**
 * REST of the people side of alert notifications (ADR-0010 C-284 (5), (6); 14 §4.14): a team's
 * notification settings ({@code /admin/teams/{teamId}/notifications}, administrators) and "My
 * notifications" ({@code /account/notifications}, every signed-in user for itself).
 *
 * <p>Owner: C-284.
 */
package io.argos.server.api.alerts.audience;
