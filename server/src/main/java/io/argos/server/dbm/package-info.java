/* SPDX-License-Identifier: Apache-2.0 */

/**
 * The Database Monitoring core (docs/21, ADR-0011 C-306): {@link io.argos.server.dbm.DbmCore}
 * implements the collectors' {@code DbmSink} (increases of statement statistics, top 200 and the
 * other row, masking and signatures, activity analysis and the {@code db_*} metrics, plans,
 * settings, indexes, deadlocks), {@link io.argos.server.dbm.DbmWriter} writes the ClickHouse tables
 * of V007, {@link io.argos.server.dbm.DbmJobs} cleans up and links the agents' statements to query
 * signatures.
 */
package io.argos.server.dbm;
