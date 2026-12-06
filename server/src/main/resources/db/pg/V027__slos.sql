-- SPDX-License-Identifier: Apache-2.0
--
-- Argos PostgreSQL schema V027: service level objectives (ADR-0010 C-285 (9); 12 section 5.10, 14
-- section 4.19, 15 section 9.19, 16 sections 7.10, 7.11, 11.1; 02 data classification). Rules of
-- V001 apply: never edited once released, explicit grants for every new table.
--
-- slos: one SLO of the HTTP requests of an application (kind HTTP only, batch jobs excluded), at
--   most 500 in all and 50 per application (server limits; the global one under an advisory lock).
--   id              a number (not a UUID): alert rules name it as their target (target type 'slo',
--                   target.ids), and the alert state and event tables keep a target as BIGINT
--   name            operator text, 1 to 100 characters, one line, unique per application ignoring
--                   case
--   description     operator text, at most 1,000 characters (plain text, line breaks kept)
--   app_id          the application; the SLO goes with it (a soft-deleted application's SLOs are
--                   left out of every list and evaluation)
--   service_id      a SERVICE dictionary key (xlog.service_id, 64 bits stored as BIGINT bits like
--                   service_apdex_overrides), or NULL for every service of the application
--   env             NULL, or the application's environment (an application has one environment,
--                   DSN-02-14; kept for the rule target and the display)
--   sli_type        availability  non-error requests / all requests (error as the error rate)
--                   latency       requests at or under the threshold / all requests
--   latency_threshold
--                   NULL for availability; for latency the threshold that the minute and hour
--                   rollups count: 'apdex_t' (elapsed <= the Apdex T stamped on each request at
--                   receipt, the apdex_satisfied counter) or 'apdex_4t' (elapsed <= 4 T, satisfied
--                   plus tolerating)
--   target_percent  90.00 to 99.99 (two decimals)
--   window_days     7, 28 or 30 (rolling)
--   team_id         the owning team, or NULL; deleting the team clears it
--   created_by, updated_by, created_at, updated_at
--                   the users and times (no audit meaning: SLO_CREATED and SLO_CHANGED in
--                   audit_logs record every change with before and after)
--
-- No personal data: ids, numbers and operator-typed text (never collected data, SEC-39).

SET search_path TO argos, public;

CREATE TABLE IF NOT EXISTS argos.slos (
  id                 BIGSERIAL     PRIMARY KEY,
  name               VARCHAR(100)  NOT NULL CHECK (char_length(name) BETWEEN 1 AND 100),
  description        VARCHAR(1000),
  app_id             INT           NOT NULL REFERENCES argos.apps(id) ON DELETE CASCADE,
  service_id         BIGINT,
  env                VARCHAR(32),
  sli_type           VARCHAR(16)   NOT NULL CHECK (sli_type IN ('availability', 'latency')),
  latency_threshold  VARCHAR(16)   CHECK (latency_threshold IN ('apdex_t', 'apdex_4t')),
  target_percent     NUMERIC(5, 2) NOT NULL CHECK (target_percent BETWEEN 90.00 AND 99.99),
  window_days        SMALLINT      NOT NULL CHECK (window_days IN (7, 28, 30)),
  team_id            UUID          REFERENCES argos.teams(id) ON DELETE SET NULL,
  created_by         UUID          REFERENCES argos.users(id) ON DELETE SET NULL,
  updated_by         UUID          REFERENCES argos.users(id) ON DELETE SET NULL,
  created_at         TIMESTAMPTZ   NOT NULL DEFAULT now(),
  updated_at         TIMESTAMPTZ   NOT NULL DEFAULT now(),
  CHECK ((sli_type = 'availability' AND latency_threshold IS NULL)
      OR (sli_type = 'latency' AND latency_threshold IS NOT NULL))
);

-- Names differ in more than case within an application.
CREATE UNIQUE INDEX IF NOT EXISTS ux_slos_app_name_lower ON argos.slos (app_id, lower(name));

-- The SLOs of a team (the team filter of the list).
CREATE INDEX IF NOT EXISTS ix_slos_team ON argos.slos (team_id) WHERE team_id IS NOT NULL;

GRANT SELECT, INSERT, UPDATE, DELETE ON argos.slos TO argos_app;
GRANT USAGE ON SEQUENCE argos.slos_id_seq TO argos_app;
GRANT SELECT ON argos.slos TO argos_backup;
GRANT SELECT ON SEQUENCE argos.slos_id_seq TO argos_backup;
