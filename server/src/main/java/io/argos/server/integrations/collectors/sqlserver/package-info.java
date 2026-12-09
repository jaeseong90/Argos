/* SPDX-License-Identifier: Apache-2.0 */
/**
 * The SQL Server Database Monitoring collectors (docs/21, ADR-0011 C-306): query metrics from the
 * plan cache, session snapshots with blocking chains, cached plans, deadlock reports from extended
 * events, generic {@code sqlserver_*} metrics, settings and indexes, for SQL Server 2012 to 2025
 * (self-hosted and Amazon RDS). Version differences are checked at run time ({@link
 * io.argos.server.integrations.collectors.sqlserver.SqlServerProbe}); every statement is a fixed
 * read of catalog views and dynamic management views ({@link
 * io.argos.server.integrations.collectors.sqlserver.SqlServerSql}). Portable core: no Spring, no
 * other server packages.
 */
package io.argos.server.integrations.collectors.sqlserver;
