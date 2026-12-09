-- SPDX-License-Identifier: Apache-2.0
--
-- Argos PostgreSQL schema V032: Database Monitoring (docs/21 sections 2, 4 and 6, ADR-0011 C-306;
-- 02 data classification). The statistics, session samples, plans and deadlocks are in ClickHouse
-- (V007); PostgreSQL keeps what is looked up by key and rarely written. Rules of V001 apply: never
-- edited once released, explicit grants for every new table.
--
-- Every entity_id is the database entity of the monitored target (ADR-0011 C-288, BIGINT bits),
-- every query_signature the xxh3_64 of the signature-normalized masked text (C-297, BIGINT bits).
-- No foreign key to entities: the rows of a database whose entity the catalog prunes expire with
-- their own cleanup (texts 90 days after last use, history 400 days).
--
-- dbm_query_text: one row per entity and query signature: the masked normalized SQL (literals ?,
--   bind markers ?, never the raw text or a bind value, docs/21 section 6), at most 16,384
--   characters (truncated when the database or the core cut it: no plan is asked then). command:
--   the statement's first keyword (SELECT, INSERT, ...). procedure: the module the statement
--   belongs to (SQL Server schema.name), or NULL. Deleted 90 days after last_seen (nightly job).
--
-- dbm_settings: the current server settings of a database (name, value, unit, built-in default,
--   source, pending restart); value_changed_at: when the core last saw the value change. Values of
--   settings whose name suggests a secret (password, secret, key, token, credential) are stored as
--   '****'.
--
-- dbm_settings_history: one row per detected change (old and new value as above), kept 400 days.
--
-- dbm_indexes: the indexes of a database as last read (for the missing and unused index
--   recommendations): key columns (expressions with literals masked), unique, primary, scans since
--   the statistics reset, size. Replaced per database at every read.
--
-- dbm_apm_links: which statements of the agents' SQL dictionary are the same query as a DBM query
--   signature (docs/21 section 4, statement level): app_id and sql_id (dictionary hash64 of kind
--   'sql') against entity_id and query_signature, only where the application's db_target is the
--   database entity or one of its aliases. Rebuilt by the link job; last_seen moves while the
--   statement is still in the dictionary.

SET search_path TO argos, public;

CREATE TABLE IF NOT EXISTS argos.dbm_query_text (
  entity_id        BIGINT        NOT NULL,
  query_signature  BIGINT        NOT NULL,
  text             TEXT          NOT NULL CHECK (char_length(text) <= 16384),
  truncated        BOOLEAN       NOT NULL DEFAULT false,
  command          VARCHAR(32)   NOT NULL DEFAULT '',
  procedure        VARCHAR(512),
  first_seen       TIMESTAMPTZ   NOT NULL DEFAULT now(),
  last_seen        TIMESTAMPTZ   NOT NULL DEFAULT now(),
  PRIMARY KEY (entity_id, query_signature)
);

-- The 90-day cleanup.
CREATE INDEX IF NOT EXISTS ix_dbm_query_text_last_seen ON argos.dbm_query_text (last_seen);

CREATE TABLE IF NOT EXISTS argos.dbm_settings (
  entity_id         BIGINT        NOT NULL,
  name              VARCHAR(256)  NOT NULL,
  value             TEXT,
  unit              VARCHAR(64),
  default_value     TEXT,
  source            VARCHAR(128),
  pending_restart   BOOLEAN       NOT NULL DEFAULT false,
  value_changed_at  TIMESTAMPTZ,
  read_at           TIMESTAMPTZ   NOT NULL DEFAULT now(),
  PRIMARY KEY (entity_id, name)
);

CREATE TABLE IF NOT EXISTS argos.dbm_settings_history (
  id          BIGSERIAL     PRIMARY KEY,
  entity_id   BIGINT        NOT NULL,
  name        VARCHAR(256)  NOT NULL,
  old_value   TEXT,
  new_value   TEXT,
  changed_at  TIMESTAMPTZ   NOT NULL
);

CREATE INDEX IF NOT EXISTS ix_dbm_settings_history_entity
  ON argos.dbm_settings_history (entity_id, changed_at DESC);
CREATE INDEX IF NOT EXISTS ix_dbm_settings_history_changed ON argos.dbm_settings_history (changed_at);

CREATE TABLE IF NOT EXISTS argos.dbm_indexes (
  entity_id     BIGINT         NOT NULL,
  database      VARCHAR(256)   NOT NULL DEFAULT '',
  schema_name   VARCHAR(256)   NOT NULL,
  table_name    VARCHAR(256)   NOT NULL,
  index_name    VARCHAR(256)   NOT NULL,
  columns       TEXT[]         NOT NULL DEFAULT '{}',
  is_unique     BOOLEAN        NOT NULL DEFAULT false,
  is_primary    BOOLEAN        NOT NULL DEFAULT false,
  scans         BIGINT,
  size_bytes    BIGINT,
  read_at       TIMESTAMPTZ    NOT NULL DEFAULT now(),
  PRIMARY KEY (entity_id, database, schema_name, table_name, index_name)
);

CREATE TABLE IF NOT EXISTS argos.dbm_apm_links (
  app_id           INTEGER      NOT NULL,
  sql_id           BIGINT       NOT NULL,
  entity_id        BIGINT       NOT NULL,
  query_signature  BIGINT       NOT NULL,
  last_seen        TIMESTAMPTZ  NOT NULL DEFAULT now(),
  PRIMARY KEY (app_id, sql_id, entity_id)
);

-- The services calling a query (query detail), by database.
CREATE INDEX IF NOT EXISTS ix_dbm_apm_links_signature
  ON argos.dbm_apm_links (entity_id, query_signature);

GRANT SELECT, INSERT, UPDATE, DELETE ON argos.dbm_query_text TO argos_app;
GRANT SELECT, INSERT, UPDATE, DELETE ON argos.dbm_settings TO argos_app;
GRANT SELECT, INSERT, UPDATE, DELETE ON argos.dbm_settings_history TO argos_app;
GRANT USAGE ON SEQUENCE argos.dbm_settings_history_id_seq TO argos_app;
GRANT SELECT, INSERT, UPDATE, DELETE ON argos.dbm_indexes TO argos_app;
GRANT SELECT, INSERT, UPDATE, DELETE ON argos.dbm_apm_links TO argos_app;
GRANT SELECT ON argos.dbm_query_text TO argos_backup;
GRANT SELECT ON argos.dbm_settings TO argos_backup;
GRANT SELECT ON argos.dbm_settings_history TO argos_backup;
GRANT SELECT ON argos.dbm_indexes TO argos_backup;
GRANT SELECT ON argos.dbm_apm_links TO argos_backup;
GRANT SELECT ON SEQUENCE argos.dbm_settings_history_id_seq TO argos_backup;
