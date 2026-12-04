-- SPDX-License-Identifier: Apache-2.0
--
-- Argos PostgreSQL schema V019: per-application user permissions (ADR-0010 C-276; 12 section 7.3,
-- 14 section 4.14, 16 sections 7.3, 7.10, 7.11). Rules of V001 apply: never edited once released,
-- explicit grants for every new table.
--
-- users.app_scope: the application scope of a user next to its one role. 'all' (the default, the
--   behaviour before V019: every existing user migrates to it) sees every application; 'listed'
--   sees only the applications of its user_app_grants rows. An administrator is always 'all'
--   (the check below; the API answers 400 before it is reached).
--
-- user_app_grants: the grants of a 'listed' user (rows of an 'all' user are removed by the server
--   when the scope becomes 'all').
--   kind 'app'   app_id is one application (apps.id); a soft-deleted application keeps its rows
--                (its data stays until the retention ends, and every application answer already
--                refuses a deleted application).
--   kind 'group' app_group is an application group name (apps.app_group, case-sensitive, 1 to 64
--                characters): every application in that group now or later, also a group that has
--                no application yet.
--   granted_by, granted_at: the administrator and the time (no audit meaning: APP_ACCESS_CHANGED in
--   audit_logs records every change with before and after).
--   At most 500 rows per user (a server limit).
--
-- No personal data: ids and operator-typed group names.

SET search_path TO argos, public;

ALTER TABLE argos.users
  ADD COLUMN IF NOT EXISTS app_scope VARCHAR(8) NOT NULL DEFAULT 'all'
    CHECK (app_scope IN ('all', 'listed'));

ALTER TABLE argos.users
  ADD CONSTRAINT users_admin_app_scope_all CHECK (role <> 'ADMIN' OR app_scope = 'all');

CREATE TABLE IF NOT EXISTS argos.user_app_grants (
  user_id     UUID          NOT NULL REFERENCES argos.users(id) ON DELETE CASCADE,
  kind        VARCHAR(8)    NOT NULL CHECK (kind IN ('app', 'group')),
  app_id      INT           REFERENCES argos.apps(id) ON DELETE CASCADE,
  app_group   VARCHAR(64),
  granted_by  UUID          REFERENCES argos.users(id) ON DELETE SET NULL,
  granted_at  TIMESTAMPTZ   NOT NULL DEFAULT now(),
  CHECK ((kind = 'app' AND app_id IS NOT NULL AND app_group IS NULL)
      OR (kind = 'group' AND app_group IS NOT NULL AND app_id IS NULL
          AND char_length(app_group) BETWEEN 1 AND 64))
);

-- One row per user and application, one per user and group.
CREATE UNIQUE INDEX IF NOT EXISTS ux_user_app_grants_app
  ON argos.user_app_grants (user_id, app_id) WHERE kind = 'app';
CREATE UNIQUE INDEX IF NOT EXISTS ux_user_app_grants_group
  ON argos.user_app_grants (user_id, app_group) WHERE kind = 'group';

GRANT SELECT, INSERT, UPDATE, DELETE ON argos.user_app_grants TO argos_app;
GRANT SELECT ON argos.user_app_grants TO argos_backup;
