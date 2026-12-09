-- SPDX-License-Identifier: Apache-2.0
--
-- Argos PostgreSQL schema V033: Database Monitoring missing index suggestions (docs/21 section 1,
-- ADR-0011 C-306; 02 data classification). Rules of V001 apply: never edited once released,
-- explicit grants for every new table.
--
-- dbm_missing_indexes: the optimizer's missing index suggestions of a database as last read (SQL
--   Server sys.dm_db_missing_index_*): database, schema and table, the equality, inequality and
--   included columns (names only, never a literal), the seeks and scans it would have served and
--   the average cost and expected impact (percent). Replaced per database entity at every index
--   read, like dbm_indexes; at most 200 rows per entity.

SET search_path TO argos, public;

CREATE TABLE IF NOT EXISTS argos.dbm_missing_indexes (
  entity_id            BIGINT          NOT NULL,
  ordinal              INTEGER         NOT NULL,
  database             VARCHAR(256)    NOT NULL DEFAULT '',
  schema_name          VARCHAR(256)    NOT NULL,
  table_name           VARCHAR(256)    NOT NULL,
  equality_columns     TEXT[]          NOT NULL DEFAULT '{}',
  inequality_columns   TEXT[]          NOT NULL DEFAULT '{}',
  included_columns     TEXT[]          NOT NULL DEFAULT '{}',
  seeks                BIGINT          NOT NULL DEFAULT 0,
  scans                BIGINT          NOT NULL DEFAULT 0,
  avg_total_user_cost  DOUBLE PRECISION,
  avg_user_impact      DOUBLE PRECISION,
  read_at              TIMESTAMPTZ     NOT NULL DEFAULT now(),
  PRIMARY KEY (entity_id, ordinal)
);

GRANT SELECT, INSERT, UPDATE, DELETE ON argos.dbm_missing_indexes TO argos_app;
GRANT SELECT ON argos.dbm_missing_indexes TO argos_backup;
