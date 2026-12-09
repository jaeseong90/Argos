-- SPDX-License-Identifier: Apache-2.0
--
-- Argos PostgreSQL schema V041: Database Monitoring events, replication roles, plan cost baselines
-- and table scan statistics (docs/21 sections 1, 5.4 and 7, ADR-0011 C-323; 02 data
-- classification). Rules of V001 apply: never edited once released, explicit grants for every new
-- table. Every entity_id is a DATABASE entity (BIGINT bits), every signature an xxh3_64 (BIGINT
-- bits) as in V032; no foreign key to entities (rows expire with their own cleanup).
--
-- dbm_events: one row per Database Monitoring event of a database entity, newest read first:
--   role_change: the instance's replication role changed (from_role, to_role: primary, replica,
--     writer, reader, mixed or resolving; Aurora or RDS failover, a promoted standby or replica);
--     cluster_entity_id is the cluster entity the instance is a member of, so the events of every
--     member show on the cluster and on each member.
--   plan_cost_change: a query got a plan it had not used before that costs at least twice its
--     cheapest known plan (query_signature, plan_signature, previous_plan_signature = the cheapest
--     known plan, cost, previous_cost, cost_ratio = cost / previous_cost; database = the database
--     the statement ran in as the engine names it, '' when unknown).
--   No collected text: signatures, role names, costs and a database name only. Kept 90 days
--   (nightly cleanup of the DBM jobs).
--
-- dbm_roles: the last replication role seen per database entity (the core compares a new role with
--   it, also after a server restart, so a failover while the server was down still becomes an
--   event); changed_at: when it last changed (NULL: never seen changing), seen_at: last read.
--
-- dbm_plan_baselines: per entity and query signature, the cheapest plan seen (signature and cost)
--   and the plans known for it (at most 32, oldest first), so the plan cost change check survives a
--   server restart. seen_at moves at most once a day while plans are read; a row not seen for 30
--   days (the plan retention) is deleted.
--
-- dbm_table_stats: the scan statistics of the tables of a database as last read (PostgreSQL
--   pg_stat_user_tables: live rows, sequential scans and the rows they read, index scans, size),
--   the evidence of the missing index recommendation besides the stored plans. Replaced per
--   database entity at every index read, like dbm_indexes; at most 20,000 rows per entity.

SET search_path TO argos, public;

CREATE TABLE IF NOT EXISTS argos.dbm_events (
  id                       BIGSERIAL         PRIMARY KEY,
  entity_id                BIGINT            NOT NULL,
  cluster_entity_id        BIGINT,
  ts                       TIMESTAMPTZ       NOT NULL,
  type                     VARCHAR(32)       NOT NULL
    CONSTRAINT ck_dbm_events_type CHECK (type IN ('role_change', 'plan_cost_change')),
  from_role                VARCHAR(32),
  to_role                  VARCHAR(32),
  query_signature          BIGINT,
  plan_signature           BIGINT,
  previous_plan_signature  BIGINT,
  cost                     DOUBLE PRECISION,
  previous_cost            DOUBLE PRECISION,
  cost_ratio               DOUBLE PRECISION,
  database                 VARCHAR(256)      NOT NULL DEFAULT ''
);

CREATE INDEX IF NOT EXISTS ix_dbm_events_entity ON argos.dbm_events (entity_id, ts DESC);
CREATE INDEX IF NOT EXISTS ix_dbm_events_cluster ON argos.dbm_events (cluster_entity_id, ts DESC)
  WHERE cluster_entity_id IS NOT NULL;
-- The 90-day cleanup.
CREATE INDEX IF NOT EXISTS ix_dbm_events_ts ON argos.dbm_events (ts);

CREATE TABLE IF NOT EXISTS argos.dbm_roles (
  entity_id    BIGINT        PRIMARY KEY,
  role         VARCHAR(32)   NOT NULL,
  changed_at   TIMESTAMPTZ,
  seen_at      TIMESTAMPTZ   NOT NULL
);

CREATE TABLE IF NOT EXISTS argos.dbm_plan_baselines (
  entity_id                BIGINT            NOT NULL,
  query_signature          BIGINT            NOT NULL,
  cheapest_plan_signature  BIGINT            NOT NULL,
  cheapest_cost            DOUBLE PRECISION  NOT NULL CHECK (cheapest_cost > 0),
  plan_signatures          BIGINT[]          NOT NULL DEFAULT '{}'
    CHECK (cardinality(plan_signatures) <= 32),
  seen_at                  TIMESTAMPTZ       NOT NULL,
  PRIMARY KEY (entity_id, query_signature)
);

-- The 30-day cleanup.
CREATE INDEX IF NOT EXISTS ix_dbm_plan_baselines_seen ON argos.dbm_plan_baselines (seen_at);

CREATE TABLE IF NOT EXISTS argos.dbm_table_stats (
  entity_id      BIGINT          NOT NULL,
  database       VARCHAR(256)    NOT NULL DEFAULT '',
  schema_name    VARCHAR(256)    NOT NULL,
  table_name     VARCHAR(256)    NOT NULL,
  live_rows      BIGINT,
  seq_scans      BIGINT,
  seq_rows_read  BIGINT,
  index_scans    BIGINT,
  size_bytes     BIGINT,
  read_at        TIMESTAMPTZ     NOT NULL,
  PRIMARY KEY (entity_id, database, schema_name, table_name)
);

GRANT SELECT, INSERT, UPDATE, DELETE ON argos.dbm_events TO argos_app;
GRANT USAGE ON SEQUENCE argos.dbm_events_id_seq TO argos_app;
GRANT SELECT, INSERT, UPDATE, DELETE ON argos.dbm_roles TO argos_app;
GRANT SELECT, INSERT, UPDATE, DELETE ON argos.dbm_plan_baselines TO argos_app;
GRANT SELECT, INSERT, UPDATE, DELETE ON argos.dbm_table_stats TO argos_app;
GRANT SELECT ON argos.dbm_events TO argos_backup;
GRANT SELECT ON SEQUENCE argos.dbm_events_id_seq TO argos_backup;
GRANT SELECT ON argos.dbm_roles TO argos_backup;
GRANT SELECT ON argos.dbm_plan_baselines TO argos_backup;
GRANT SELECT ON argos.dbm_table_stats TO argos_backup;
