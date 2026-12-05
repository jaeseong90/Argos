/* SPDX-License-Identifier: Apache-2.0 */

/**
 * Teams (ADR-0010 C-284): administration of teams, their members and services, and what every
 * signed-in user sees of them (the team list and the {@code team} filter). A {@code listed} user
 * sees its personal grants plus the services of its teams; the decision stays in {@code
 * AppAccessPolicy}.
 */
package io.argos.server.auth.teams;
