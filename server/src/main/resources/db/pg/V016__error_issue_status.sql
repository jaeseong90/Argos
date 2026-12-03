-- SPDX-License-Identifier: Apache-2.0
--
-- Argos PostgreSQL schema V016: error issue status and regression (ADR-0010 C-266; 15 section 9.7,
-- 14 section 4.8, 16 section 7.10). Rules of V001 apply: never edited once released, explicit
-- grants for every new table.
--
-- error_issue_status: the current status of one error group of an application, as an operator or
--   administrator last set it (PUT /api/v1/apps/{appId}/errors/groups/{groupId}/status). A group
--   without a row is open. status is open, resolved or ignored; resolved_in_version (1 to 128
--   characters, only with resolved) names the application version that carries the fix. The
--   stored status never changes by itself: a resolved group that occurs again after changed_at
--   (in resolved_in_version or a later version when one is set) is reported as regressed and
--   treated as open by the query API, computed on read (14 section 4.8), until a user sets a new
--   status. note (at most 500 characters, line breaks allowed) is user content, rendered as text
--   only (16 section 9). changed_by: the user of the last change (no foreign key, like
--   dashboards.updated_by: users are anonymised, never deleted, V012).
--   No foreign key to error_groups: the nightly clean-up deletes groups unseen for 90 days
--   (C-255 (5)) and a resolved group that comes back after that is a regression, so its status
--   stays. Rows exist only for groups a user acted on (the API refuses unknown groups).
-- error_issue_history: every status change, newest first per group in the detail view. The
--   server keeps the latest 100 changes of a group and deletes older ones in the same transaction
--   as the change.

SET search_path TO argos, public;

CREATE TABLE IF NOT EXISTS argos.error_issue_status (
  app_id              INT          NOT NULL REFERENCES argos.apps(id),
  group_id            BIGINT       NOT NULL,
  status              VARCHAR(8)   NOT NULL CHECK (status IN ('open', 'resolved', 'ignored')),
  resolved_in_version VARCHAR(128),
  note                VARCHAR(500),
  changed_by          UUID,
  changed_at          TIMESTAMPTZ  NOT NULL DEFAULT now(),
  PRIMARY KEY (app_id, group_id),
  CHECK (resolved_in_version IS NULL OR status = 'resolved')
);

-- The list filter reads the rows of one application that are not open.
CREATE INDEX IF NOT EXISTS ix_error_issue_status_app_status
  ON argos.error_issue_status (app_id, status) WHERE status <> 'open';

CREATE TABLE IF NOT EXISTS argos.error_issue_history (
  id                  BIGSERIAL    PRIMARY KEY,
  app_id              INT          NOT NULL REFERENCES argos.apps(id),
  group_id            BIGINT       NOT NULL,
  status              VARCHAR(8)   NOT NULL CHECK (status IN ('open', 'resolved', 'ignored')),
  resolved_in_version VARCHAR(128),
  note                VARCHAR(500),
  changed_by          UUID,
  changed_at          TIMESTAMPTZ  NOT NULL DEFAULT now(),
  CHECK (resolved_in_version IS NULL OR status = 'resolved')
);

-- The detail: the changes of one group, newest first.
CREATE INDEX IF NOT EXISTS ix_error_issue_history_group
  ON argos.error_issue_history (app_id, group_id, changed_at DESC, id DESC);

GRANT SELECT, INSERT, UPDATE, DELETE ON argos.error_issue_status, argos.error_issue_history
  TO argos_app;
GRANT USAGE ON SEQUENCE argos.error_issue_history_id_seq TO argos_app;
GRANT SELECT ON argos.error_issue_status, argos.error_issue_history TO argos_backup;
GRANT SELECT ON SEQUENCE argos.error_issue_history_id_seq TO argos_backup;
