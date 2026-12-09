-- SPDX-License-Identifier: Apache-2.0
--
-- TEST FIXTURE (T-ST-052): a MODIFY COLUMN type change, forbidden by 13 section 13.2 (new table and
-- the 4-step replacement instead). Named V004 here; MigrationApps.withFixture renames it to the
-- version after the last bundled script.
ALTER TABLE {db}.{p}xlog MODIFY COLUMN sql_count UInt32;
