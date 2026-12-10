/* SPDX-License-Identifier: Apache-2.0 */

/**
 * The nightly clean-up of the stored database recommendations (V043, docs/26 section 2.6, ADR-0011
 * C-326): {@link io.argos.server.ops.dbm.DbmRecommendationCleanupJob} deletes the recommendations
 * resolved more than 90 days ago ({@code argos.ops.dbm-recommendation-cleanup.cron}, default 04:20
 * server time) with {@link io.argos.server.storage.postgres.dbm.DbmRecommendationStore}.
 *
 * <p>Owner: lane DB-ANALYSIS (ADR-0011 C-326).
 */
package io.argos.server.ops.dbm;
