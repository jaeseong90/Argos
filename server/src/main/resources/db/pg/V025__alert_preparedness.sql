-- SPDX-License-Identifier: Apache-2.0
--
-- Argos PostgreSQL schema V025: outage preparedness of the alert engine (ADR-0010 C-285 (2) to
-- (7); 12 sections 5.4 to 5.8, 14 section 4.13, 16 section 11.1, 02 data classification). Rules of
-- V001 apply: never edited once released, explicit grants for every new table. Builds on V007
-- (alert_states, mutes), V009 (alert_events.reason), V017 (routing), V024 (team notifications).
--
-- maintenance_windows: planned maintenance (at most 200 rows, a server limit; one-off windows that
--   ended more than 30 days ago and weekly windows past their last day for 30 days are deleted by
--   the engine's housekeeping). While a window covers an alert, the engine keeps evaluating it and
--   recording its transitions; only its firing, renotify, escalation and other "still firing"
--   notices are held (alert_events.maintenance_id names the window). When the window ends
--   (naturally or early) every covered alert that is still FIRING and not acknowledged gets one
--   "still firing after maintenance" notice.
--   name             operator text, 1 to 100 characters
--   reason           operator text, at most 512 characters (never collected data, SEC-39)
--   origin           maintenance (the maintenance screen) | mute (POST /alerts/mutes, the quick
--                    mute of an alert row, and the rows copied from the mutes table of V007)
--   all_apps         every application and the server's own rules (only users of the 'all' scope)
--   app_ids, app_groups, team_ids
--                    the applications in scope; a team means its services (team_apps) resolved
--                    at every evaluation. At least one of all_apps, app_ids, app_groups, team_ids.
--   envs, instance_ids, rule_ids
--                    optional narrowing (each at most 50, AND between the lists, OR inside one)
--   schedule_kind    once: starts_at to ends_at (end exclusive, at most 30 days)
--                    weekly: on the weekdays (bit 0 Monday .. bit 6 Sunday) at start_time in the
--                    server's display time zone (argos.server.timezone) for duration_minutes (5 to
--                    1,440; an occurrence may run past midnight), until until_date (inclusive,
--                    the last day an occurrence starts) when set
--   ended_early_at   the time an operator ended the window early ("end now")
--   skip_until       weekly: the window is not active before this time (the end of the occurrence
--                    that was ended early); NULL otherwise
--   start_event_for, end_event_for
--                    the occurrence start whose events (type maintenance, phase start or end) were
--                    written, so a server restart writes them once
--   created_by, updated_by: users (no foreign key, like the mutes of V007). version: raised by every
--   change.
--
-- mutes (V007) are migrated into maintenance_windows (origin mute; the application of the instance
--   or rule when the mute named none of its own; a mute of no application at all becomes all_apps)
--   and the table is dropped. GET|POST|DELETE /alerts/mutes keep their shape on top of the new rows.
--
-- alert_events.maintenance_id: the window that held the notification of this transition (NULL: not
--   held by maintenance). alert_events.ack_expires_at: on an ACKED row, when the acknowledgement
--   expires (NULL: never). Both added on the partitioned parent. reason gains 'unacked' (an operator
--   took the acknowledgement back: ACKED -> FIRING) and 'ack_expired' (the acknowledgement expired
--   while the alert was still firing: ACKED -> FIRING).
--
-- alert_states (the engine's restore):
--   maintenance_id      the window that covers the unit's current firing, NULL otherwise
--   ack_expires_at      the expiry of the current acknowledgement, NULL: none
--   escalation_base_at  where the escalation clock of the current firing started (the firing, an
--                       un-acknowledgement, an acknowledgement expiry or the end of a maintenance)
--   escalation_sent     the escalation steps already sent for it ('p:<policy>:<n>', 't:<team>:<n>')
--   renotify_count      renotifications sent for the current firing (the "repeat #n" of a notice)
--   captured            whether the current firing already started its automatic evidence capture
--
-- notification_deliveries.escalation_step: 1 to 3 for a delivery of an escalation step, NULL for
--   every other notification.
--
-- team_notification_settings.escalation: the team's escalation steps (JSON array, at most 2:
--   after_minutes 5 to 1,440, include_warn, channels at most 10, teams at most 10, users at most 20).
--
-- alert_event_captures: the automatic evidence of an alert episode (rule option on_fire_capture,
--   C-285 (6)): one row per instance and kind the server tried, with the command it issued as actor
--   system or the reason it did not. event_id/event_ts name the episode's FIRING row of
--   alert_events (no foreign key: alert_events is partitioned with PRIMARY KEY (id, ts)). Rows older
--   than the command result retention (30 days) are deleted with the commands.
--   kind         thread_dump | heap_histogram
--   skip_reason  no_instance | server_cap | in_flight | rate_limited | cooldown | instance_offline |
--                secret_unavailable | maintenance | error
--   instance_name is the instance's name at the time (collected text, at most 256 characters).
--
-- commands.requested_by: NULL for a command the server issued itself (actor system, C-285 (6)).
--
-- No personal data: names and reasons are operator text, ids are server values.

SET search_path TO argos, public;

CREATE TABLE IF NOT EXISTS argos.maintenance_windows (
  id               UUID          PRIMARY KEY,
  name             VARCHAR(100)  NOT NULL CHECK (char_length(name) BETWEEN 1 AND 100),
  reason           VARCHAR(512),
  origin           VARCHAR(12)   NOT NULL DEFAULT 'maintenance'
                                 CHECK (origin IN ('maintenance', 'mute')),
  all_apps         BOOLEAN       NOT NULL DEFAULT FALSE,
  app_ids          INT[]         NOT NULL DEFAULT '{}',
  app_groups       TEXT[]        NOT NULL DEFAULT '{}',
  team_ids         UUID[]        NOT NULL DEFAULT '{}',
  envs             TEXT[]        NOT NULL DEFAULT '{}',
  instance_ids     INT[]         NOT NULL DEFAULT '{}',
  rule_ids         UUID[]        NOT NULL DEFAULT '{}',
  schedule_kind    VARCHAR(8)    NOT NULL CHECK (schedule_kind IN ('once', 'weekly')),
  starts_at        TIMESTAMPTZ,
  ends_at          TIMESTAMPTZ,
  weekdays         SMALLINT,
  start_time       TIME,
  duration_minutes INT,
  until_date       DATE,
  ended_early_at   TIMESTAMPTZ,
  skip_until       TIMESTAMPTZ,
  start_event_for  TIMESTAMPTZ,
  end_event_for    TIMESTAMPTZ,
  created_by       UUID,
  created_at       TIMESTAMPTZ   NOT NULL DEFAULT now(),
  updated_by       UUID,
  updated_at       TIMESTAMPTZ   NOT NULL DEFAULT now(),
  version          INT           NOT NULL DEFAULT 1 CHECK (version >= 1),
  CONSTRAINT ck_maintenance_scope CHECK (
    all_apps OR cardinality(app_ids) + cardinality(app_groups) + cardinality(team_ids) > 0),
  CONSTRAINT ck_maintenance_lists CHECK (
    cardinality(app_ids) <= 50 AND cardinality(app_groups) <= 50 AND cardinality(team_ids) <= 50
    AND cardinality(envs) <= 50 AND cardinality(instance_ids) <= 50
    AND cardinality(rule_ids) <= 50),
  CONSTRAINT ck_maintenance_schedule CHECK (
    (schedule_kind = 'once' AND starts_at IS NOT NULL AND ends_at IS NOT NULL
      AND ends_at > starts_at)
    OR (schedule_kind = 'weekly' AND weekdays BETWEEN 1 AND 127 AND start_time IS NOT NULL
      AND duration_minutes BETWEEN 5 AND 1440))
);

-- The housekeeping and the lists: by end and start.
CREATE INDEX IF NOT EXISTS ix_maintenance_windows_ends ON argos.maintenance_windows (ends_at);

DO $$
BEGIN
  IF to_regclass('argos.mutes') IS NOT NULL THEN
    INSERT INTO argos.maintenance_windows (id, name, reason, origin, all_apps, app_ids, envs,
        instance_ids, rule_ids, schedule_kind, starts_at, ends_at, created_by, created_at,
        updated_by, updated_at)
    SELECT m.id, 'Mute', m.reason, 'mute',
           COALESCE(m.app_id, i.app_id, r.app_id) IS NULL,
           CASE WHEN COALESCE(m.app_id, i.app_id, r.app_id) IS NULL THEN '{}'::INT[]
                ELSE ARRAY[COALESCE(m.app_id, i.app_id, r.app_id)] END,
           CASE WHEN m.env IS NULL THEN '{}'::TEXT[] ELSE ARRAY[m.env::TEXT] END,
           CASE WHEN m.instance_id IS NULL THEN '{}'::INT[] ELSE ARRAY[m.instance_id] END,
           CASE WHEN m.rule_id IS NULL THEN '{}'::UUID[] ELSE ARRAY[m.rule_id] END,
           'once', m.starts_at, m.ends_at, m.created_by, m.created_at, m.created_by, m.created_at
      FROM argos.mutes m
      LEFT JOIN argos.instances i ON i.id = m.instance_id
      LEFT JOIN argos.alert_rules r ON r.id = m.rule_id
     WHERE m.ends_at > now() - INTERVAL '30 days'
    ON CONFLICT (id) DO NOTHING;
    DROP TABLE argos.mutes;
  END IF;
END
$$;

ALTER TABLE argos.alert_events
  ADD COLUMN IF NOT EXISTS maintenance_id UUID,
  ADD COLUMN IF NOT EXISTS ack_expires_at TIMESTAMPTZ;

ALTER TABLE argos.alert_events DROP CONSTRAINT IF EXISTS ck_alert_events_reason;
ALTER TABLE argos.alert_events ADD CONSTRAINT ck_alert_events_reason CHECK (reason IN (
    'condition', 'cleared', 'escalated', 'acked', 'resolved', 'target_gone', 'rule_disabled',
    'rule_deleted', 'no_data', 'data_returned', 'unacked', 'ack_expired'));

ALTER TABLE argos.alert_states
  ADD COLUMN IF NOT EXISTS maintenance_id UUID,
  ADD COLUMN IF NOT EXISTS ack_expires_at TIMESTAMPTZ,
  ADD COLUMN IF NOT EXISTS escalation_base_at TIMESTAMPTZ,
  ADD COLUMN IF NOT EXISTS escalation_sent TEXT[] NOT NULL DEFAULT '{}',
  ADD COLUMN IF NOT EXISTS renotify_count INT NOT NULL DEFAULT 0,
  ADD COLUMN IF NOT EXISTS captured BOOLEAN NOT NULL DEFAULT FALSE;

ALTER TABLE argos.notification_deliveries
  ADD COLUMN IF NOT EXISTS escalation_step SMALLINT;

DO $$
BEGIN
  IF NOT EXISTS (SELECT 1 FROM pg_constraint WHERE conname = 'ck_deliveries_escalation_step') THEN
    ALTER TABLE argos.notification_deliveries
      ADD CONSTRAINT ck_deliveries_escalation_step
        CHECK (escalation_step IS NULL OR escalation_step BETWEEN 1 AND 3);
  END IF;
END
$$;

ALTER TABLE argos.team_notification_settings
  ADD COLUMN IF NOT EXISTS escalation JSONB NOT NULL DEFAULT '[]'::JSONB;

CREATE TABLE IF NOT EXISTS argos.alert_event_captures (
  id             UUID          PRIMARY KEY,
  event_id       UUID          NOT NULL,
  event_ts       TIMESTAMPTZ   NOT NULL,
  rule_id        UUID          NOT NULL,
  app_id         INT,
  instance_id    INT,
  instance_name  VARCHAR(256),
  kind           VARCHAR(16)   NOT NULL CHECK (kind IN ('thread_dump', 'heap_histogram')),
  command_id     UUID,
  skip_reason    VARCHAR(24)   CHECK (skip_reason IN ('no_instance', 'server_cap', 'in_flight',
                                 'rate_limited', 'cooldown', 'instance_offline',
                                 'secret_unavailable', 'maintenance', 'error')),
  created_at     TIMESTAMPTZ   NOT NULL DEFAULT now(),
  CONSTRAINT ck_alert_event_captures_outcome CHECK ((command_id IS NULL) <> (skip_reason IS NULL))
);

CREATE INDEX IF NOT EXISTS ix_alert_event_captures_event
  ON argos.alert_event_captures (event_id);
CREATE INDEX IF NOT EXISTS ix_alert_event_captures_created
  ON argos.alert_event_captures (created_at);

ALTER TABLE argos.commands ALTER COLUMN requested_by DROP NOT NULL;

GRANT SELECT, INSERT, UPDATE, DELETE ON argos.maintenance_windows, argos.alert_event_captures
  TO argos_app;
GRANT SELECT ON argos.maintenance_windows, argos.alert_event_captures TO argos_backup;
