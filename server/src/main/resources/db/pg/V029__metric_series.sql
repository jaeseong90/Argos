-- SPDX-License-Identifier: Apache-2.0
--
-- Argos PostgreSQL schema V029: the series dictionary of the generic metric store (ADR-0011 C-290,
-- C-295 (2); docs/13 sections 3.8 and 6.5, 12 section 3.11, 14 section 4.24; 02 data
-- classification). The values are in ClickHouse metric_point and its rollups (ClickHouse V006).
-- Rules of V001 apply: never edited once released, explicit grants for every new table.
--
-- metric_names: one row per metric name written through the metric store. The first point of a
--   name decides its kind and unit; a later point with another kind is dropped and counted
--   (kind_conflict). name follows MetricTags.NAME ([a-z_][a-z0-9_]{0,127}, OpenMetrics style).
--   created_at: when the first point arrived.
--
-- metric_series: one row per series: entity id, name and labels.
--   series_id    xxh3_64 of "<entity id unsigned>|<name>|<k1>=<v1>|<k2>=<v2>..." with the labels
--                sorted by key (MetricSeriesIds), 64 bits stored as BIGINT bits
--   entity_id    the entity the series belongs to (ADR-0011 C-288 entity id, BIGINT bits). No
--                foreign key: a series keeps its history after the entity catalog prunes the entity
--   entity_kind  the entity's kind when the series appeared (service, instance, host, database)
--   name         the metric name (metric_names.name)
--   labels       the series labels: keys MetricTags.KEY, never a reserved tag key, at most 16,
--                values 1 to 256 characters. Collected data (for example the logical database
--                name of a DBM series): rendered as text only
--   first_seen   the time of the earliest point the store accepted for the series (a later point
--                may be up to 24 hours older still: queries allow that slack)
--   last_seen    when the store last accepted a point, moved forward at most every hour (the active
--                series of the cardinality caps are those seen in the last 24 hours)
--   The cardinality caps (2,000 active series per entity, 50,000 per metric name, 200,000 in all)
--   are enforced by the server in memory; a dictionary row stays until last_seen is older than the
--   hour rollup retention (argos.retention.rollup-1h, the nightly cleanup of the metric store), so
--   old points stay readable.
--
-- No personal data by design: producers are server-side integrations whose labels are object names
-- (databases, tables, wait events), never user input. Labels are still treated as collected text.

SET search_path TO argos, public;

CREATE TABLE IF NOT EXISTS argos.metric_names (
  name        VARCHAR(128) PRIMARY KEY CHECK (name ~ '^[a-z_][a-z0-9_]{0,127}$'),
  kind        VARCHAR(8)   NOT NULL CHECK (kind IN ('gauge', 'counter')),
  unit        VARCHAR(32),
  created_at  TIMESTAMPTZ  NOT NULL DEFAULT now()
);

CREATE TABLE IF NOT EXISTS argos.metric_series (
  series_id    BIGINT        PRIMARY KEY,
  entity_id    BIGINT        NOT NULL,
  entity_kind  VARCHAR(16)   NOT NULL
                             CHECK (entity_kind IN ('service', 'instance', 'host', 'database')),
  name         VARCHAR(128)  NOT NULL REFERENCES argos.metric_names(name) ON DELETE CASCADE,
  labels       JSONB         NOT NULL DEFAULT '{}'::jsonb CHECK (jsonb_typeof(labels) = 'object'),
  first_seen   TIMESTAMPTZ   NOT NULL DEFAULT now(),
  last_seen    TIMESTAMPTZ   NOT NULL DEFAULT now()
);

-- The series of a name (query resolution, name counts), entity next (visibility filter).
CREATE INDEX IF NOT EXISTS ix_metric_series_name_entity ON argos.metric_series (name, entity_id);

-- The series of an entity (entity screens, per-entity cap after a restart).
CREATE INDEX IF NOT EXISTS ix_metric_series_entity ON argos.metric_series (entity_id);

-- The active series loaded at start and the nightly cleanup.
CREATE INDEX IF NOT EXISTS ix_metric_series_last_seen ON argos.metric_series (last_seen);

GRANT SELECT, INSERT, UPDATE, DELETE ON argos.metric_names TO argos_app;
GRANT SELECT, INSERT, UPDATE, DELETE ON argos.metric_series TO argos_app;
GRANT SELECT ON argos.metric_names TO argos_backup;
GRANT SELECT ON argos.metric_series TO argos_backup;
