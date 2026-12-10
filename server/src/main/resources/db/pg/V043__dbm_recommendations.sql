-- SPDX-License-Identifier: Apache-2.0
--
-- Argos PostgreSQL schema V043: the stored results of the Database Monitoring recommendation
-- monitor (docs/26 section 2.6, ADR-0011 C-326; docs/21 section 5.6; 02 data classification). Rules
-- of V001 apply: never edited once released, explicit grants for every new table.
--
-- dbm_recommendations: one row per recommendation of a DATABASE entity, keyed by the entity, the
--   kind and target_key (32 hexadecimal digits: the first 128 bits of SHA-256 over the
--   recommendation's identity, i.e. kind, database, schema, table, index, query signature and
--   evidence source, the same identity the monitor's db_recommendations_new metric uses). Written
--   by the 5-minute recommendation monitor (DbmRecommendationMonitor) only:
--   severity            info, warning or critical as last computed
--   database, schema_name, table_name, index_name
--                       the target as the engine names it (collected identifiers, masked by the
--                       core; text only in the UI), '' when the kind has none
--   query_signature     the masked statement's signature (xxh3_64 bits as in V032), NULL when none;
--                       the text is read from dbm_query_text, never copied here
--   source              the evidence source of the detail (optimizer, seq_scan, cloudwatch) or ''
--   detail              the numbers behind the recommendation (kind-specific keys, the API's
--                       detail object) as JSON, at most 4 KiB (a larger detail keeps its numbers
--                       and drops its lists, with "truncated": true); may hold collected column and
--                       index names (text only)
--   first_seen          when the monitor first found it (again: a resolved row found again is
--                       reopened with a new first_seen)
--   last_seen           the last run that found it
--   resolved_at         NULL while open; the first run that no longer found it
--   A resolved row is deleted 90 days after resolved_at by the nightly clean-up
--   (argos.ops.dbm-recommendation-cleanup.*), and so is an open row of a database the monitor has
--   not evaluated for 90 days (monitoring removed or the database gone). At most 2,000 open rows
--   per entity (the monitor's key cap); no foreign key to entities (rows expire with their own
--   clean-up, like V041).
--
-- dbm_recommendation_runs: per DATABASE entity the last run of the monitor that evaluated it
--   (evaluated_at) and the open recommendations it left (open_count), so a database evaluated with
--   no recommendation is told apart from one never evaluated. Deleted with the entity's last
--   resolved row when not evaluated for 90 days.
--
-- Personal data: none (02). Schema, table, index and column names are operational identifiers of
-- the monitored database; the diagnostic bundle carries counts only.

SET search_path TO argos, public;

CREATE TABLE IF NOT EXISTS argos.dbm_recommendations (
  entity_id        BIGINT        NOT NULL,
  kind             VARCHAR(32)   NOT NULL
    CONSTRAINT ck_dbm_recommendations_kind CHECK (kind IN ('long_running', 'high_impact_blocker',
      'many_rows', 'missing_index', 'unused_index', 'duplicate_index', 'temp_spill',
      'query_regression', 'disk_queue_depth', 'low_storage')),
  target_key       CHAR(32)      NOT NULL,
  severity         VARCHAR(8)    NOT NULL
    CONSTRAINT ck_dbm_recommendations_severity CHECK (severity IN ('info', 'warning', 'critical')),
  database         VARCHAR(256)  NOT NULL DEFAULT '',
  schema_name      VARCHAR(256)  NOT NULL DEFAULT '',
  table_name       VARCHAR(256)  NOT NULL DEFAULT '',
  index_name       VARCHAR(256)  NOT NULL DEFAULT '',
  query_signature  BIGINT,
  source           VARCHAR(16)   NOT NULL DEFAULT '',
  detail           JSONB         NOT NULL DEFAULT '{}'::jsonb
    CONSTRAINT ck_dbm_recommendations_detail
      CHECK (jsonb_typeof(detail) = 'object' AND octet_length(detail::text) <= 4096),
  first_seen       TIMESTAMPTZ   NOT NULL,
  last_seen        TIMESTAMPTZ   NOT NULL,
  resolved_at      TIMESTAMPTZ,
  PRIMARY KEY (entity_id, kind, target_key)
);

-- The fleet list: open rows of the visible databases, newest first.
CREATE INDEX IF NOT EXISTS ix_dbm_recommendations_open
  ON argos.dbm_recommendations (entity_id, last_seen DESC) WHERE resolved_at IS NULL;
-- The 90-day clean-up of resolved rows.
CREATE INDEX IF NOT EXISTS ix_dbm_recommendations_resolved
  ON argos.dbm_recommendations (resolved_at) WHERE resolved_at IS NOT NULL;

CREATE TABLE IF NOT EXISTS argos.dbm_recommendation_runs (
  entity_id     BIGINT        PRIMARY KEY,
  evaluated_at  TIMESTAMPTZ   NOT NULL,
  open_count    INT           NOT NULL DEFAULT 0 CHECK (open_count >= 0)
);

GRANT SELECT, INSERT, UPDATE, DELETE ON argos.dbm_recommendations TO argos_app;
GRANT SELECT, INSERT, UPDATE, DELETE ON argos.dbm_recommendation_runs TO argos_app;
GRANT SELECT ON argos.dbm_recommendations TO argos_backup;
GRANT SELECT ON argos.dbm_recommendation_runs TO argos_backup;
