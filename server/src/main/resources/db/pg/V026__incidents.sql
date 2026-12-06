-- SPDX-License-Identifier: Apache-2.0
--
-- Argos PostgreSQL schema V026: incidents (ADR-0010 C-285 (8); 12 section 5.11, 14 section 4.22,
-- 15 section 9.20, 16 sections 7.10, 11.1; 02 data classification). Rules of V001 apply: never
-- edited once released, explicit grants for every new table.
--
-- incidents: one outage being handled, kept until an administrator deletes it.
--   number          INC-<number>, from incident_number_seq (gaps after a rolled-back declaration
--                   are fine).
--   title           1 to 200 characters, operator text (prefilled with the alert rule's name).
--   severity        SEV1 total outage, SEV2 major function down, SEV3 partial degradation,
--                   SEV4 minor (fixed meanings).
--   status          active -> stable (mitigated, cause under investigation) -> resolved; a
--                   resolved incident may be reopened (back to active) within 7 days of
--                   resolved_at (a server rule). At most 100 incidents are not resolved at a time
--                   (a server limit). resolved_at is set exactly while the status is resolved.
--   commander_id    the one user leading the response (default: the declaring user).
--   declared_by     the declaring user, NULL for an automatic declaration (rule option
--                   declare_incident = on_critical) or after the user was hard-deleted.
--   source          manual (incident list), alert (from an alert of the history or its detail),
--                   auto (the rule option); source_event_id the alert_events.id it came from.
--   started_at      the incident's start (default the declaration, the alert's FIRING time when
--                   declared from an alert); the timeline covers [started_at - 30 min,
--                   resolved_at + 10 min], "what changed" the 60 minutes before started_at.
--   impact          at most 2,000 characters; customer_impact_start/end optional.
--   summary, root_cause, postmortem: at most 20,000 characters each, plain text (newlines kept,
--                   never rendered as HTML).
--   All text is operator-typed: collected data (SQL, parameters, user ids, IP addresses, exception
--   messages, stacks) is never copied into an incident by the server (SEC-39).
--
-- incident_apps: the linked applications (at most 20 per incident, a server limit). An incident is
--   visible to a user who may see at least one of them; an incident without an application only to
--   users of the 'all' scope (ADR-0010 C-276). Applications are soft-deleted, so the foreign key
--   never blocks.
--
-- incident_channels: the channels picked at the declaration (at most 10, in position order); the
--   declaration, severity and status notifications go to them and to the notification settings of
--   the teams owning the linked applications (C-284 (5)). Channels are soft-deleted.
--
-- incident_alerts: the linked alerts (at most 500 per incident): the FIRING transition event of an
--   alert (alert_events.id and ts; no foreign key: alert_events is partitioned with PRIMARY KEY
--   (id, ts)), its rule and application. auto = attached by the server (a new FIRING alert of a
--   linked application while the incident is not resolved, or the rule option); operators may
--   detach any.
--
-- incident_timeline: notes (at most 1,000 per incident, 4,000 characters each, ts back-dated to at
--   most 24 hours before started_at) and the automatic rows of the incident's own changes
--   (declared, status, severity, commander, apps, alert_attached, alert_detached, notification);
--   at most 2,000 automatic rows per incident (server limits; later ones are not written). The
--   alert transitions, events, commands and captured evidence of the linked applications are not
--   copied here: the timeline API merges them read-only from their own tables.
--   detail: ids, enum values and counts only (no collected text).
--
-- No personal data: ids, operator-typed text, enum values and times.

SET search_path TO argos, public;

CREATE SEQUENCE IF NOT EXISTS argos.incident_number_seq AS BIGINT START WITH 1;

CREATE TABLE IF NOT EXISTS argos.incidents (
  id                     UUID          PRIMARY KEY,
  number                 BIGINT        NOT NULL UNIQUE,
  title                  VARCHAR(200)  NOT NULL CHECK (char_length(title) BETWEEN 1 AND 200),
  severity               VARCHAR(4)    NOT NULL CHECK (severity IN ('SEV1', 'SEV2', 'SEV3', 'SEV4')),
  status                 VARCHAR(8)    NOT NULL CHECK (status IN ('active', 'stable', 'resolved')),
  commander_id           UUID          REFERENCES argos.users(id) ON DELETE SET NULL,
  declared_by            UUID          REFERENCES argos.users(id) ON DELETE SET NULL,
  source                 VARCHAR(8)    NOT NULL CHECK (source IN ('manual', 'alert', 'auto')),
  source_event_id        UUID,
  started_at             TIMESTAMPTZ   NOT NULL,
  stable_at              TIMESTAMPTZ,
  resolved_at            TIMESTAMPTZ,
  impact                 VARCHAR(2000),
  customer_impact_start  TIMESTAMPTZ,
  customer_impact_end    TIMESTAMPTZ,
  summary                TEXT          CHECK (char_length(summary) <= 20000),
  root_cause             TEXT          CHECK (char_length(root_cause) <= 20000),
  postmortem             TEXT          CHECK (char_length(postmortem) <= 20000),
  created_at             TIMESTAMPTZ   NOT NULL DEFAULT now(),
  updated_at             TIMESTAMPTZ   NOT NULL DEFAULT now(),
  updated_by             UUID          REFERENCES argos.users(id) ON DELETE SET NULL,
  CHECK ((status = 'resolved') = (resolved_at IS NOT NULL)),
  CHECK (customer_impact_start IS NULL OR customer_impact_end IS NULL
         OR customer_impact_end >= customer_impact_start)
);

-- The incidents that are not resolved (the 100 limit, the shell count, auto attachment).
CREATE INDEX IF NOT EXISTS ix_incidents_open
  ON argos.incidents (started_at DESC) WHERE status <> 'resolved';
-- The list (newest start first) and the statistics windows.
CREATE INDEX IF NOT EXISTS ix_incidents_started ON argos.incidents (started_at DESC, id DESC);

CREATE TABLE IF NOT EXISTS argos.incident_apps (
  incident_id  UUID  NOT NULL REFERENCES argos.incidents(id) ON DELETE CASCADE,
  app_id       INT   NOT NULL REFERENCES argos.apps(id),
  PRIMARY KEY (incident_id, app_id)
);

-- The incidents of an application (visibility, auto attachment, the team filter).
CREATE INDEX IF NOT EXISTS ix_incident_apps_app ON argos.incident_apps (app_id);

CREATE TABLE IF NOT EXISTS argos.incident_channels (
  incident_id  UUID      NOT NULL REFERENCES argos.incidents(id) ON DELETE CASCADE,
  channel_id   UUID      NOT NULL REFERENCES argos.notification_channels(id),
  position     SMALLINT  NOT NULL CHECK (position >= 0),
  PRIMARY KEY (incident_id, channel_id)
);

CREATE TABLE IF NOT EXISTS argos.incident_alerts (
  incident_id  UUID         NOT NULL REFERENCES argos.incidents(id) ON DELETE CASCADE,
  event_id     UUID         NOT NULL,
  event_ts     TIMESTAMPTZ  NOT NULL,
  rule_id      UUID         NOT NULL,
  app_id       INT,
  auto         BOOLEAN      NOT NULL DEFAULT FALSE,
  attached_at  TIMESTAMPTZ  NOT NULL DEFAULT now(),
  attached_by  UUID         REFERENCES argos.users(id) ON DELETE SET NULL,
  PRIMARY KEY (incident_id, event_id)
);

-- The incidents an alert event is linked to (the alert detail).
CREATE INDEX IF NOT EXISTS ix_incident_alerts_event ON argos.incident_alerts (event_id);

CREATE TABLE IF NOT EXISTS argos.incident_timeline (
  id           UUID          PRIMARY KEY,
  incident_id  UUID          NOT NULL REFERENCES argos.incidents(id) ON DELETE CASCADE,
  ts           TIMESTAMPTZ   NOT NULL,
  kind         VARCHAR(16)   NOT NULL CHECK (kind IN ('note', 'declared', 'status', 'severity',
                                                      'commander', 'apps', 'alert_attached',
                                                      'alert_detached', 'notification')),
  body         TEXT          CHECK (char_length(body) <= 4000),
  detail       JSONB,
  author_id    UUID          REFERENCES argos.users(id) ON DELETE SET NULL,
  created_at   TIMESTAMPTZ   NOT NULL DEFAULT now()
);

-- The timeline of an incident in time order (and the per-kind limits).
CREATE INDEX IF NOT EXISTS ix_incident_timeline_incident
  ON argos.incident_timeline (incident_id, ts);

GRANT SELECT, INSERT, UPDATE, DELETE
  ON argos.incidents, argos.incident_apps, argos.incident_channels, argos.incident_alerts,
     argos.incident_timeline
  TO argos_app;
GRANT USAGE, SELECT ON SEQUENCE argos.incident_number_seq TO argos_app;
GRANT SELECT
  ON argos.incidents, argos.incident_apps, argos.incident_channels, argos.incident_alerts,
     argos.incident_timeline
  TO argos_backup;
GRANT SELECT ON SEQUENCE argos.incident_number_seq TO argos_backup;
