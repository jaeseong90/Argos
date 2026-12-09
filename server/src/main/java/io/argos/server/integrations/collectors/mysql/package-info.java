/* SPDX-License-Identifier: Apache-2.0 */
/**
 * The MySQL Database Monitoring collectors (docs/21, ADR-0011 C-306): statement statistics from the
 * Performance Schema digest table, session snapshots with row and metadata lock blocking, EXPLAIN
 * plans through the setup SQL's procedures, generic {@code mysql_*} metrics, settings and indexes,
 * for MySQL 5.6 to 9.x (self-hosted, Amazon RDS and Aurora MySQL; MariaDB as far as its Performance
 * Schema goes). Version and feature differences are checked at run time ({@link
 * io.argos.server.integrations.collectors.mysql.MysqlProbe}); every statement is a fixed read.
 * Portable core: no Spring, no other server packages.
 */
package io.argos.server.integrations.collectors.mysql;
