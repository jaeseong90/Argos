-- SPDX-License-Identifier: Apache-2.0
--
-- Argos PostgreSQL schema V024: team notification settings, personal alert subscriptions and the
-- target of a notification delivery (ADR-0010 C-284 (5) to (7); 12 sections 5.4, 5.5, 14 sections
-- 4.13, 4.14, 16 section 11.1, 06 SEC-96, 02 data classification). Rules of V001 apply: never
-- edited once released, explicit grants for every new table. Builds on V023 (teams, team_members,
-- team_apps, users.email).
--
-- team_notification_settings: how a team is notified (one row per team; a team without a row has
--   the defaults: no channel, no member e-mail, minimum severity warn, resolved notices on, which
--   reaches nobody). The alerts of the team's services (team_apps) reach it by these settings
--   automatically, and a notification policy may name the team as a target (spec.teams).
--   member_email      send each member an e-mail to its users.email (default off)
--   min_severity      warn | critical: the lowest severity the team receives
--   include_resolved  also send the RESOLVED notices (default on)
--   updated_by, updated_at: the administrator and the time of the last change (no audit meaning:
--   TEAM_NOTIFICATION_CHANGED in audit_logs records every change with before and after).
--
-- team_notification_channels: the alert channels of a team (at most 10, a server limit), in
--   position order. A deleted channel keeps its row (notification_channels rows are soft-deleted;
--   delivery skips a deleted or disabled channel); deleting a channel a team uses answers 409, as
--   for a rule or a policy.
--
-- user_alert_subscriptions: the alerts a user receives by e-mail ("My notifications", at most 50
--   per user, a server limit). At every send the server checks again that the user is enabled, not
--   deleted, has an e-mail address and may see the alert's application (AppAccessPolicy), and skips
--   the user otherwise.
--   kind 'app'      app_id is one application (apps.id); the user must see it when saving
--   kind 'group'    app_group is an application group name (apps.app_group, case-sensitive, 1 to 64
--                   characters): every application in that group now or later
--   kind 'my_teams' the services of every team the user belongs to at the time of the alert
--   min_severity, include_resolved: as for a team.
--   Deleting a user (an anonymisation, users rows stay) deletes its rows in the server; a hard
--   delete cascades.
--
-- notification_deliveries.target_kind, target_id, recipient_user_id (one row per alert event and
--   target as before):
--   target_kind 'channel'  a channel of the rule or of a notification policy; target_id the
--                          channel (NULL on the rows written before V024: channel_id holds it)
--   target_kind 'team'     a team: one of its channels (channel_id set) or the e-mail to one of its
--                          members (channel_id NULL, recipient_user_id the member); target_id the
--                          team
--   target_kind 'user'     the e-mail to one user (a policy's user target or a personal
--                          subscription); target_id and recipient_user_id the user
--   policy_id (V017) still names the policy the target came from (NULL: the rule's own channels,
--   the teams owning the application, personal subscriptions). No address is ever stored: the
--   e-mail address is read from users.email at the send and only handed to the SMTP server. No
--   foreign keys, like policy_id: a deleted team or user keeps the ids of its past deliveries.
--
-- No personal data: ids, flags and operator-typed group names. users.email (V023) stays the only
-- address column.

SET search_path TO argos, public;

CREATE TABLE IF NOT EXISTS argos.team_notification_settings (
  team_id          UUID         PRIMARY KEY REFERENCES argos.teams(id) ON DELETE CASCADE,
  member_email     BOOLEAN      NOT NULL DEFAULT FALSE,
  min_severity     VARCHAR(8)   NOT NULL DEFAULT 'warn' CHECK (min_severity IN ('warn', 'critical')),
  include_resolved BOOLEAN      NOT NULL DEFAULT TRUE,
  updated_by       UUID         REFERENCES argos.users(id) ON DELETE SET NULL,
  updated_at       TIMESTAMPTZ  NOT NULL DEFAULT now()
);

CREATE TABLE IF NOT EXISTS argos.team_notification_channels (
  team_id     UUID      NOT NULL REFERENCES argos.teams(id) ON DELETE CASCADE,
  channel_id  UUID      NOT NULL REFERENCES argos.notification_channels(id),
  position    SMALLINT  NOT NULL CHECK (position >= 0),
  PRIMARY KEY (team_id, channel_id)
);

-- The teams that use a channel (the 409 of a channel deletion).
CREATE INDEX IF NOT EXISTS ix_team_notification_channels_channel
  ON argos.team_notification_channels (channel_id);

CREATE TABLE IF NOT EXISTS argos.user_alert_subscriptions (
  id                UUID         PRIMARY KEY,
  user_id           UUID         NOT NULL REFERENCES argos.users(id) ON DELETE CASCADE,
  kind              VARCHAR(8)   NOT NULL CHECK (kind IN ('app', 'group', 'my_teams')),
  app_id            INT          REFERENCES argos.apps(id) ON DELETE CASCADE,
  app_group         VARCHAR(64),
  min_severity      VARCHAR(8)   NOT NULL DEFAULT 'warn'
                                 CHECK (min_severity IN ('warn', 'critical')),
  include_resolved  BOOLEAN      NOT NULL DEFAULT TRUE,
  position          SMALLINT     NOT NULL DEFAULT 0 CHECK (position >= 0),
  created_at        TIMESTAMPTZ  NOT NULL DEFAULT now(),
  CHECK ((kind = 'app' AND app_id IS NOT NULL AND app_group IS NULL)
      OR (kind = 'group' AND app_group IS NOT NULL AND app_id IS NULL
          AND char_length(app_group) BETWEEN 1 AND 64)
      OR (kind = 'my_teams' AND app_id IS NULL AND app_group IS NULL))
);

-- One subscription per user and application, per user and group, and one "my teams" per user.
CREATE UNIQUE INDEX IF NOT EXISTS ux_user_alert_subscriptions_app
  ON argos.user_alert_subscriptions (user_id, app_id) WHERE kind = 'app';
CREATE UNIQUE INDEX IF NOT EXISTS ux_user_alert_subscriptions_group
  ON argos.user_alert_subscriptions (user_id, app_group) WHERE kind = 'group';
CREATE UNIQUE INDEX IF NOT EXISTS ux_user_alert_subscriptions_my_teams
  ON argos.user_alert_subscriptions (user_id) WHERE kind = 'my_teams';

ALTER TABLE argos.notification_deliveries
  ADD COLUMN IF NOT EXISTS target_kind VARCHAR(8) NOT NULL DEFAULT 'channel',
  ADD COLUMN IF NOT EXISTS target_id UUID,
  ADD COLUMN IF NOT EXISTS recipient_user_id UUID;

DO $$
BEGIN
  IF NOT EXISTS (SELECT 1 FROM pg_constraint WHERE conname = 'ck_deliveries_target_kind') THEN
    ALTER TABLE argos.notification_deliveries
      ADD CONSTRAINT ck_deliveries_target_kind
        CHECK (target_kind IN ('channel', 'team', 'user'));
  END IF;
  IF NOT EXISTS (SELECT 1 FROM pg_constraint WHERE conname = 'ck_deliveries_target_channel') THEN
    -- A row without a channel is an e-mail to one user (NOT VALID: rows written before V024 are
    -- not checked again).
    ALTER TABLE argos.notification_deliveries
      ADD CONSTRAINT ck_deliveries_target_channel
        CHECK (channel_id IS NOT NULL OR recipient_user_id IS NOT NULL) NOT VALID;
  END IF;
END
$$;

GRANT SELECT, INSERT, UPDATE, DELETE
  ON argos.team_notification_settings, argos.team_notification_channels,
     argos.user_alert_subscriptions
  TO argos_app;
GRANT SELECT
  ON argos.team_notification_settings, argos.team_notification_channels,
     argos.user_alert_subscriptions
  TO argos_backup;
