-- SPDX-License-Identifier: Apache-2.0
--
-- Argos PostgreSQL schema V031: the groups of metric query alert rules (ADR-0011 C-292, C-295 (3)).
-- Rules of V001 apply: never edited once released, explicit grants for every new table (none
-- here: two columns on tables that argos_app already reads and writes, V001 and V007).
--
-- A rule of the metric metric_query evaluates a generic metric query (the spec's query: name,
-- filters, time and space aggregation, group-by) and keeps one alert unit per combination of the
-- group-by values. The unit key is 'query' (no group-by) or 'group:' and the xxh3 of the values (16
-- hexadecimal digits), so it fits alert_states.unit_key VARCHAR(64) whatever the values; the values
-- themselves are stored here:
--
-- alert_states.group_values: the group-by values of a metric_query unit as a JSON object of strings
--   in the rule's group-by order ({"db_instance": "db1.example:5432"}); NULL for every other
--   unit. The engine restores a unit's labels and display text from it after a restart.
-- alert_events.group_values: the same values on every transition of such a unit (the history and
--   the event detail show them; the routing labels of the notification were built from them).
--   Added on the partitioned parent, so every monthly partition (now and future) has it.
--
-- The values are entity tags and series labels of the generic metric store (database instance
-- addresses, service, host and environment names, operator tags): operational identifiers, never
-- personal data (02 data classification). Each value is at most 256 characters, at most 4 keys.
-- target_name keeps the display text 'key=value, key=value' (at most 256 characters) as before.

SET search_path TO argos, public;

ALTER TABLE argos.alert_states ADD COLUMN IF NOT EXISTS group_values JSONB;
ALTER TABLE argos.alert_events ADD COLUMN IF NOT EXISTS group_values JSONB;

DO $$
BEGIN
  IF NOT EXISTS (SELECT 1 FROM pg_constraint WHERE conname = 'ck_alert_states_group_values') THEN
    ALTER TABLE argos.alert_states
      ADD CONSTRAINT ck_alert_states_group_values
      CHECK (group_values IS NULL
             OR (jsonb_typeof(group_values) = 'object' AND octet_length(group_values::text) <= 4096));
  END IF;
  IF NOT EXISTS (SELECT 1 FROM pg_constraint WHERE conname = 'ck_alert_events_group_values') THEN
    ALTER TABLE argos.alert_events
      ADD CONSTRAINT ck_alert_events_group_values
      CHECK (group_values IS NULL
             OR (jsonb_typeof(group_values) = 'object' AND octet_length(group_values::text) <= 4096));
  END IF;
END
$$;
