/* SPDX-License-Identifier: Apache-2.0 */

/**
 * The Database Monitoring part of the integrations plug-in interface (docs/21 sections 2 and 3,
 * ADR-0011 C-306): what an engine collector of stage 2 hands to the DBM core.
 *
 * <p>Split of work: a collector (one per engine) runs fixed SQL through {@link
 * io.argos.server.integrations.spi.SqlSession} and reports what the database says, in the vendor's
 * own terms and as cumulative counters. The core ({@link DbmSink}'s implementation) does everything
 * that is the same for every engine: masking and signing statement texts with the shared SQL
 * normalizer, deltas and reset detection (docs/21 section 3.2), top 200 plus "other", plan caps and
 * plan signatures, storage, derived {@code db_*} metrics (section 3.4) and the APM link (section
 * 4). Collectors never store, log or mask anything themselves, and never keep raw texts past the
 * call.
 *
 * <p>Owner: DBM-CORE lane (C-306). The PostgreSQL, MySQL, SQL Server and Oracle collector lanes
 * build against it; a change is agreed with them first.
 */
package io.argos.server.integrations.spi.dbm;
