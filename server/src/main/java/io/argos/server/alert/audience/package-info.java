/* SPDX-License-Identifier: Apache-2.0 */

/**
 * The people side of alert notifications (ADR-0010 C-284 (5), (6)): a team's notification settings
 * and the personal alert subscriptions of "My notifications". Routing reads them as an {@link
 * io.argos.server.alert.routing.Audience}; the delivery side ({@link
 * io.argos.server.alert.channel.PersonalMail}) checks every user again at the send.
 *
 * <p>Owner: C-284.
 */
package io.argos.server.alert.audience;
