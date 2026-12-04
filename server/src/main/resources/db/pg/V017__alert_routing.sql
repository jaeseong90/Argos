-- SPDX-License-Identifier: Apache-2.0
--
-- Argos PostgreSQL schema V017: alert label routing and inhibition (ADR-0010 C-274; 12 section 5.4,
-- 5.5, 14 section 4.13, 16 section 7.10). Rules of V001 apply: never edited once released, explicit
-- grants for every new table. Rule labels need no column: they are part of alert_rules.spec
-- (`labels`, at most 10 keys).
--
-- notification_policies: the ordered notification policies (at most 100, a server limit). The
--   engine evaluates the enabled ones from the lowest position up, stops at the first match unless
--   that policy continues, and sends to the rule's own channels plus the channels of every matched
--   policy (each channel once). position: 0..n-1, unique (deferred, so a reorder can swap rows in
--   one transaction). spec: the canonical policy JSON (matchers, channels, continue, group_by,
--   renotify_interval; name and enabled repeated as columns for the list). version: raised by
--   every change. created_by, updated_by: users (no foreign key, like mutes.created_by). Matcher
--   values and the name are operator text.
--
-- inhibition_rules: at most 50 (a server limit). While an alert that matches source is FIRING or
--   ACKED, the notifications of the alerts that match target and share the values of every `equal`
--   label are held (their state and history are kept). spec: source and target matchers, equal.
--
-- alert_policy_history: every change of a policy, an inhibition rule or the policy order (C-274
--   (6): no audit event; this table is the change record, like alert_rule_history for rules).
--   object_kind policy | inhibition | policy_order (object_id NULL for policy_order), action
--   created | updated | deleted | reordered, spec the object after the change (the deleted object for
--   deleted, the ordered id list for reordered). Kept for ever (a few rows per change).
--
-- notification_deliveries.policy_id: the policy whose channels a delivery came from, NULL when the
--   channel is one of the rule's own (or a server self alert to every other channel). No foreign
--   key: a deleted policy's deliveries keep the id (like alert_event_id).
--
-- alert_events.inhibited_by: the alert_events.id of the source firing that held the notification
--   of this transition (NULL: not held). Added on the partitioned parent (every partition gets it).
--
-- alert_states.inhibited_by, firing_notified: the engine's inhibition state of a unit, restored at
--   a start: inhibited_by is the source firing that holds the unit's notifications now (NULL: none);
--   firing_notified is false while the current firing's notification has not been sent (held), so
--   its RESOLVED is held too and the release after the source resolves sends it once. TRUE for the
--   rows written before V017 (they were notified as before).
--
-- No personal data: names and matcher values are operator text; ids are server values.

SET search_path TO argos, public;

CREATE TABLE IF NOT EXISTS argos.notification_policies (
  id          UUID         PRIMARY KEY,
  position    INT          NOT NULL CHECK (position >= 0),
  name        VARCHAR(128) NOT NULL,
  enabled     BOOLEAN      NOT NULL DEFAULT TRUE,
  spec        JSONB        NOT NULL,
  version     INT          NOT NULL DEFAULT 1 CHECK (version >= 1),
  created_by  UUID,
  created_at  TIMESTAMPTZ  NOT NULL DEFAULT now(),
  updated_by  UUID,
  updated_at  TIMESTAMPTZ  NOT NULL DEFAULT now(),
  CONSTRAINT uq_notification_policies_position UNIQUE (position) DEFERRABLE INITIALLY DEFERRED
);

CREATE TABLE IF NOT EXISTS argos.inhibition_rules (
  id          UUID         PRIMARY KEY,
  name        VARCHAR(128) NOT NULL,
  enabled     BOOLEAN      NOT NULL DEFAULT TRUE,
  spec        JSONB        NOT NULL,
  version     INT          NOT NULL DEFAULT 1 CHECK (version >= 1),
  created_by  UUID,
  created_at  TIMESTAMPTZ  NOT NULL DEFAULT now(),
  updated_by  UUID,
  updated_at  TIMESTAMPTZ  NOT NULL DEFAULT now()
);

CREATE TABLE IF NOT EXISTS argos.alert_policy_history (
  id          UUID         PRIMARY KEY,
  object_kind VARCHAR(16)  NOT NULL CHECK (object_kind IN ('policy', 'inhibition', 'policy_order')),
  object_id   UUID,
  name        VARCHAR(128),
  version     INT,
  action      VARCHAR(16)  NOT NULL CHECK (action IN ('created', 'updated', 'deleted', 'reordered')),
  spec        JSONB,
  changed_by  UUID,
  changed_at  TIMESTAMPTZ  NOT NULL DEFAULT now(),
  CHECK ((object_kind = 'policy_order') = (object_id IS NULL))
);

-- The history list: newest first.
CREATE INDEX IF NOT EXISTS ix_alert_policy_history_changed
  ON argos.alert_policy_history (changed_at DESC, id DESC);

ALTER TABLE argos.notification_deliveries ADD COLUMN IF NOT EXISTS policy_id UUID;

ALTER TABLE argos.alert_events ADD COLUMN IF NOT EXISTS inhibited_by UUID;

ALTER TABLE argos.alert_states
  ADD COLUMN IF NOT EXISTS inhibited_by UUID,
  ADD COLUMN IF NOT EXISTS firing_notified BOOLEAN NOT NULL DEFAULT TRUE;

GRANT SELECT, INSERT, UPDATE, DELETE
  ON argos.notification_policies, argos.inhibition_rules, argos.alert_policy_history
  TO argos_app;
GRANT SELECT ON argos.notification_policies, argos.inhibition_rules, argos.alert_policy_history
  TO argos_backup;
