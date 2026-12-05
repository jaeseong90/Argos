-- SPDX-License-Identifier: Apache-2.0
--
-- Argos PostgreSQL schema V023: teams, their members and services, team dashboards and the user
-- e-mail address (ADR-0010 C-284 (1) to (4); 14 section 4.14, 15 section 9.12, 16 sections 7.3,
-- 7.11, 11.1; 02 data classification). Rules of V001 apply: never edited once released, explicit
-- grants for every new table.
--
-- users.email: optional address of the user (at most 254 characters, format checked by the server,
--   no confirmation mail). Personal data (02 classification): read by administrators and the user
--   only, never written to logs or audit details, used only to send alert notifications
--   (C-284 (5), (6)). An anonymised (deleted) user loses it.
--
-- teams: a flat list (no parent; a parent_id can be added later without breaking anything) of at
--   most 200 teams (a server limit). name 1 to 64 characters, unique ignoring case; description at
--   most 256 characters. Operator-typed text, rendered as text only. A team has no role: the role
--   stays one per user (C-284 (1)). Created, changed and deleted by administrators only.
--   created_by: the administrator (no audit meaning: TEAM_CREATED in audit_logs records it).
--
-- team_members: a user in a team. A user may belong to several teams (at most 20 per user), a team
--   holds at most 500 users (server limits). Deleting a team or a user removes its rows.
--
-- team_apps: the services of a team, in the two kinds of user_app_grants (V019):
--   kind 'app'   app_id is one application (apps.id); a soft-deleted application keeps its rows.
--   kind 'group' app_group is an application group name (apps.app_group, case-sensitive, 1 to 64
--                characters): every application in that group now or later, also a group that has
--                no application yet.
--   At most 200 rows per team (a server limit). A 'listed' user sees its personal grants plus the
--   services of every team it belongs to (C-284 (2)); 'all' users and administrators see everything
--   whatever their teams.
--   added_by, added_at (both tables): the administrator and the time (no audit meaning:
--   TEAM_MEMBERS_CHANGED and TEAM_APPS_CHANGED record every change with before and after).
--
-- dashboard_teams: the teams a dashboard with visibility 'team' is shared with (at most 10 per
--   dashboard, a server limit). Such a dashboard is read by the members of those teams, its owner
--   and administrators (C-284 (3)).
--
-- No personal data besides users.email: ids, operator-typed names and descriptions.

SET search_path TO argos, public;

ALTER TABLE argos.users ADD COLUMN IF NOT EXISTS email VARCHAR(254) NULL;

CREATE TABLE IF NOT EXISTS argos.teams (
  id          UUID          PRIMARY KEY,
  name        VARCHAR(64)   NOT NULL CHECK (char_length(name) BETWEEN 1 AND 64),
  description VARCHAR(256),
  created_by  UUID          REFERENCES argos.users(id) ON DELETE SET NULL,
  created_at  TIMESTAMPTZ   NOT NULL DEFAULT now(),
  updated_at  TIMESTAMPTZ   NOT NULL DEFAULT now()
);

-- Names differ in more than case.
CREATE UNIQUE INDEX IF NOT EXISTS ux_teams_name_lower ON argos.teams (lower(name));

CREATE TABLE IF NOT EXISTS argos.team_members (
  team_id   UUID          NOT NULL REFERENCES argos.teams(id) ON DELETE CASCADE,
  user_id   UUID          NOT NULL REFERENCES argos.users(id) ON DELETE CASCADE,
  added_by  UUID          REFERENCES argos.users(id) ON DELETE SET NULL,
  added_at  TIMESTAMPTZ   NOT NULL DEFAULT now(),
  PRIMARY KEY (team_id, user_id)
);

-- The teams of a user (visibility, "my teams").
CREATE INDEX IF NOT EXISTS ix_team_members_user ON argos.team_members (user_id);

CREATE TABLE IF NOT EXISTS argos.team_apps (
  team_id     UUID          NOT NULL REFERENCES argos.teams(id) ON DELETE CASCADE,
  kind        VARCHAR(8)    NOT NULL CHECK (kind IN ('app', 'group')),
  app_id      INT           REFERENCES argos.apps(id) ON DELETE CASCADE,
  app_group   VARCHAR(64),
  added_by    UUID          REFERENCES argos.users(id) ON DELETE SET NULL,
  added_at    TIMESTAMPTZ   NOT NULL DEFAULT now(),
  CHECK ((kind = 'app' AND app_id IS NOT NULL AND app_group IS NULL)
      OR (kind = 'group' AND app_group IS NOT NULL AND app_id IS NULL
          AND char_length(app_group) BETWEEN 1 AND 64))
);

-- One row per team and application, one per team and group.
CREATE UNIQUE INDEX IF NOT EXISTS ux_team_apps_app
  ON argos.team_apps (team_id, app_id) WHERE kind = 'app';
CREATE UNIQUE INDEX IF NOT EXISTS ux_team_apps_group
  ON argos.team_apps (team_id, app_group) WHERE kind = 'group';
-- The teams of an application or a group (team filters, the teams an alert is routed to).
CREATE INDEX IF NOT EXISTS ix_team_apps_app ON argos.team_apps (app_id) WHERE kind = 'app';
CREATE INDEX IF NOT EXISTS ix_team_apps_group ON argos.team_apps (app_group) WHERE kind = 'group';

CREATE TABLE IF NOT EXISTS argos.dashboard_teams (
  dashboard_id  UUID  NOT NULL REFERENCES argos.dashboards(id) ON DELETE CASCADE,
  team_id       UUID  NOT NULL REFERENCES argos.teams(id) ON DELETE CASCADE,
  PRIMARY KEY (dashboard_id, team_id)
);

-- The dashboards shared with a team (the list of a member).
CREATE INDEX IF NOT EXISTS ix_dashboard_teams_team ON argos.dashboard_teams (team_id);

-- dashboards.visibility gains 'team' (V015 declared the check inline: its name is the default one).
ALTER TABLE argos.dashboards DROP CONSTRAINT IF EXISTS dashboards_visibility_check;
ALTER TABLE argos.dashboards
  ADD CONSTRAINT dashboards_visibility_check CHECK (visibility IN ('private', 'shared', 'team'));

GRANT SELECT, INSERT, UPDATE, DELETE ON argos.teams TO argos_app;
GRANT SELECT, INSERT, UPDATE, DELETE ON argos.team_members TO argos_app;
GRANT SELECT, INSERT, UPDATE, DELETE ON argos.team_apps TO argos_app;
GRANT SELECT, INSERT, UPDATE, DELETE ON argos.dashboard_teams TO argos_app;
GRANT SELECT ON argos.teams TO argos_backup;
GRANT SELECT ON argos.team_members TO argos_backup;
GRANT SELECT ON argos.team_apps TO argos_backup;
GRANT SELECT ON argos.dashboard_teams TO argos_backup;
