/* SPDX-License-Identifier: Apache-2.0 */

/**
 * Masking and signatures of Database Monitoring (docs/21 sections 2 and 6, ADR-0011 C-297, C-306):
 * query signatures from the shared SQL normalizer ({@link io.argos.server.dbm.text.SqlSignatures}),
 * plan documents ({@link io.argos.server.dbm.text.PlanDocuments}, {@link
 * io.argos.server.dbm.text.XmlMasker}) and the operational identifiers of sessions and settings
 * ({@link io.argos.server.dbm.text.Identifiers}).
 */
package io.argos.server.dbm.text;
