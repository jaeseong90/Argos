-- SPDX-License-Identifier: Apache-2.0
--
-- Argos PostgreSQL schema V018: daily and weekly reports (F-S12, ADR-0010 C-275; 12 section 5.7,
-- 14 section 4.19, 15 section 9.17, 16 section 7.10). Rules of V001 apply: never edited once
-- released, explicit grants for every new table.
--
-- report_schedules: at most 50 rows (the server refuses the 51st). A schedule sends one report per
--   period through existing notification channels.
--   name          1 to 120 characters, user content, rendered as text only (16 section 9)
--   app_id, env   the scope: one application (app_id set, env NULL: the application's own env) or
--                 all applications (app_id NULL), optionally of one environment (env)
--   kind          daily (the previous day of argos.server.timezone) or weekly (the previous week,
--                 Monday to Sunday)
--   send_time     HH:mm in argos.server.timezone (default 08:00)
--   weekday       ISO day of week of a weekly send, 1 = Monday (default) to 7 = Sunday
--   channel_ids   1 to 10 notification channels (no foreign key on an array: the server checks
--                 them at save and skips deleted or disabled ones at send)
--   last_period_from
--                 start of the period whose report this schedule last claimed: a period is sent at
--                 most once (the claim is one UPDATE that only succeeds for a later period, also
--                 across server nodes); set to the latest due period when the schedule is saved,
--                 so that saving never sends a past period at once
--   last_run_at, last_status, last_report_id
--                 the last run (status ok or build_failed; a failed build is tried again after
--                 10 minutes within the 24-hour catch-up window)
--   created_by, updated_by: users (no foreign key, like dashboards.updated_by)
--
-- reports: one row per generated report (scheduled or on demand), the snapshot that was sent and
--   that the report page shows later (the same JSON).
--   schedule_id   the schedule that made it, NULL for an on-demand report (and after the schedule
--                 was deleted)
--   app_id, env   the scope as above (env: the application's env, or the all-applications filter)
--   kind          daily or weekly
--   period_from, period_to
--                 the period in UTC, [from, to); timezone the argos.server.timezone it was cut in
--   created_by    the user of an on-demand report, NULL for a scheduled one
--   body          the snapshot (JSON with schema_version, at most 512 KiB as compact UTF-8 text):
--                 aggregates, top lists with collected names (service names, normalized SQL,
--                 exception classes, host names; 02 data classification), alert counts and deploy
--                 markers; never user ids, client addresses or bind values
--   Rows older than argos.retention.reports (365 days) are deleted by the nightly report cleanup.
--
-- report_deliveries: one row per report and channel of a scheduled send, updated by every attempt
--   (attempt = attempts so far, status pending|sent|failed|dropped, status_code = HTTP status or
--   SMTP reply of the last attempt, error = an error code, never a response body). Rows go with
--   their report.
--
-- Grants (as V002): argos_app reads and writes; argos_backup reads.

SET search_path TO argos, public;

CREATE TABLE IF NOT EXISTS argos.report_schedules (
  id               UUID          PRIMARY KEY,
  name             VARCHAR(120)  NOT NULL,
  app_id           INT           REFERENCES argos.apps(id),
  env              VARCHAR(32),
  kind             VARCHAR(8)    NOT NULL CHECK (kind IN ('daily', 'weekly')),
  send_time        VARCHAR(5)    NOT NULL DEFAULT '08:00'
                   CHECK (send_time ~ '^([01][0-9]|2[0-3]):[0-5][0-9]$'),
  weekday          SMALLINT      NOT NULL DEFAULT 1 CHECK (weekday BETWEEN 1 AND 7),
  channel_ids      UUID[]        NOT NULL
                   CHECK (cardinality(channel_ids) BETWEEN 1 AND 10),
  enabled          BOOLEAN       NOT NULL DEFAULT TRUE,
  last_period_from TIMESTAMPTZ,
  last_run_at      TIMESTAMPTZ,
  last_status      VARCHAR(16)   CHECK (last_status IN ('ok', 'build_failed')),
  last_report_id   UUID,
  created_by       UUID,
  created_at       TIMESTAMPTZ   NOT NULL DEFAULT now(),
  updated_by       UUID,
  updated_at       TIMESTAMPTZ   NOT NULL DEFAULT now(),
  CHECK (app_id IS NULL OR env IS NULL)
);

CREATE TABLE IF NOT EXISTS argos.reports (
  id           UUID          PRIMARY KEY,
  schedule_id  UUID          REFERENCES argos.report_schedules(id) ON DELETE SET NULL,
  app_id       INT           REFERENCES argos.apps(id),
  env          VARCHAR(32),
  kind         VARCHAR(8)    NOT NULL CHECK (kind IN ('daily', 'weekly')),
  period_from  TIMESTAMPTZ   NOT NULL,
  period_to    TIMESTAMPTZ   NOT NULL,
  timezone     VARCHAR(64)   NOT NULL,
  created_at   TIMESTAMPTZ   NOT NULL DEFAULT now(),
  created_by   UUID,
  body         JSONB         NOT NULL,
  body_version INT           NOT NULL DEFAULT 1 CHECK (body_version >= 1),
  CHECK (period_to > period_from),
  CHECK (octet_length(body::text) <= 524288)
);

-- The list: newest first, all of them or one application's; the nightly cleanup by creation time.
CREATE INDEX IF NOT EXISTS ix_reports_created ON argos.reports (created_at DESC, id DESC);
CREATE INDEX IF NOT EXISTS ix_reports_app_created ON argos.reports (app_id, created_at DESC);
CREATE INDEX IF NOT EXISTS ix_reports_schedule ON argos.reports (schedule_id);

CREATE TABLE IF NOT EXISTS argos.report_deliveries (
  id           UUID          PRIMARY KEY,
  report_id    UUID          NOT NULL REFERENCES argos.reports(id) ON DELETE CASCADE,
  schedule_id  UUID          REFERENCES argos.report_schedules(id) ON DELETE SET NULL,
  channel_id   UUID          NOT NULL REFERENCES argos.notification_channels(id),
  status       VARCHAR(8)    NOT NULL CHECK (status IN ('pending', 'sent', 'failed', 'dropped')),
  attempt      INT           NOT NULL DEFAULT 0 CHECK (attempt >= 0),
  status_code  INT,
  error        VARCHAR(64),
  created_at   TIMESTAMPTZ   NOT NULL DEFAULT now(),
  updated_at   TIMESTAMPTZ   NOT NULL DEFAULT now()
);

-- The deliveries of a schedule, newest first (schedule list: last delivery; detail: history).
CREATE INDEX IF NOT EXISTS ix_report_deliveries_schedule
  ON argos.report_deliveries (schedule_id, created_at DESC);
CREATE INDEX IF NOT EXISTS ix_report_deliveries_report ON argos.report_deliveries (report_id);

GRANT SELECT, INSERT, UPDATE, DELETE
  ON argos.report_schedules, argos.reports, argos.report_deliveries TO argos_app;
GRANT SELECT ON argos.report_schedules, argos.reports, argos.report_deliveries TO argos_backup;
