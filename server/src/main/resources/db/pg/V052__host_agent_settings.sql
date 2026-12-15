-- SPDX-License-Identifier: Apache-2.0
--
-- Argos PostgreSQL schema V052: remote collection settings of the host agent (collection profiles),
-- their assignment to hosts and host tokens, and the settings sync state of each host (docs/27
-- section 3.3.11, ADR-0011 C-342, C-343 (5), C-344 (2); 06 SEC-145; 02 data classification). Rules
-- of V001 apply: never edited once released, explicit grants for every new table.
--
-- host_agent_profiles: a named, versioned set of collection options of the host agent, in the line
--   syntax of install.sh (C-342 (1)): one option a line, "--name" or "--name value", only the
--   options allowed remotely (--env, --process, --nginx-status-url, --log, --nginx-access-log,
--   --nginx-error-log, --journald, --top-processes, --http-check, --custom-metrics-otlp,
--   --custom-metrics-statsd), checked by the server with the rules of install.sh before they are
--   stored and checked again by every host (with its local policy) before they are applied.
--   name         unique (case-insensitive), 1 to 64 characters
--   description  the administrator's note, at most 512 characters
--   options      the normalised option lines (canonical option order, LF line ends), <= 64 KiB
--   version      1 at creation, +1 at every change of the options (the ETag of the host endpoint
--                is "<id>-<version>")
--   built_in     the "Default" profile: editable, never deleted; a host without an assigned profile
--                whose token has no default profile uses it
-- host_agent_profile_versions: the options of every version of a profile (what a host applied can
--   be shown after the profile changed: the log sources of a host are those of its applied version).
-- host_agent_profile_hosts: the profile an administrator assigned to a host entity. No row: the
--   host uses the default profile of the host token it is bound to, else "Default".
-- host_tokens.default_profile_id: the profile the hosts of a token use when they have no assigned
--   profile (NULL: "Default"). A profile in use (assigned or a token default) is not deleted (409).
--
-- host_agent_sync: the settings sync state of one host, written by the settings endpoints of the
--   host agent (GET /api/v1/host-agent/settings, POST /api/v1/host-agent/settings/status) and by the
--   OTLP intake (reported_*). One row per host entity (entity_id = the host entity, or the entity id
--   the host name will get when it has not reported yet: EntityIds.of(host, name)).
--   host_name        the normalised host name of the last call
--   token_id         the host token of the last call
--   offered_profile_id, offered_version  what the last 200 of the settings endpoint gave
--   applied_profile_id, applied_version  what the host reports as applied (0: none)
--   state            applied | rejected | pending | never (the last outcome; the API compares it with
--                    the profile's current version)
--   reason           the reason of the last rejection, at most 500 characters (a fixed text of the
--                    sync script: the option or policy rule that failed, never file contents)
--   rejected_profile_id, rejected_version  the version the host refused
--   last_check       the last call of either endpoint; last_status the last status report
--   agent_version, sync_version  the collector and the sync script versions the host reports
--   policy           the summary of the host's local policy (k=v,...: logs, log_roots, journald,
--                    process, http_check, custom_metrics, caps), at most 500 characters
--   os               the distribution and version the host reports
--   mode             remote (the status report) or local
--   reported_version, reported_mode, reported_at  argos.settings.version and argos.settings.mode of
--                    the host's exports (written by the OTLP intake when they change)
--
-- Personal data: none. Host names, paths and URLs in options are operational metadata entered by an
-- administrator (02 classification); options never hold secrets (no option takes a password or a
-- token, and URLs with user information are refused).

SET search_path TO argos, public;

CREATE TABLE IF NOT EXISTS argos.host_agent_profiles (
  id           UUID          PRIMARY KEY,
  name         VARCHAR(64)   NOT NULL CHECK (char_length(name) BETWEEN 1 AND 64),
  description  VARCHAR(512)  NOT NULL DEFAULT '',
  options      TEXT          NOT NULL DEFAULT '' CHECK (octet_length(options) <= 65536),
  version      INTEGER       NOT NULL DEFAULT 1 CHECK (version >= 1),
  built_in     BOOLEAN       NOT NULL DEFAULT FALSE,
  created_at   TIMESTAMPTZ   NOT NULL DEFAULT now(),
  updated_by   UUID          REFERENCES argos.users(id) ON DELETE SET NULL,
  updated_at   TIMESTAMPTZ   NOT NULL DEFAULT now()
);
CREATE UNIQUE INDEX IF NOT EXISTS ux_host_agent_profiles_name
  ON argos.host_agent_profiles (lower(name));

CREATE TABLE IF NOT EXISTS argos.host_agent_profile_versions (
  profile_id   UUID          NOT NULL REFERENCES argos.host_agent_profiles(id) ON DELETE CASCADE,
  version      INTEGER       NOT NULL CHECK (version >= 1),
  options      TEXT          NOT NULL CHECK (octet_length(options) <= 65536),
  changed_by   UUID          REFERENCES argos.users(id) ON DELETE SET NULL,
  changed_at   TIMESTAMPTZ   NOT NULL DEFAULT now(),
  PRIMARY KEY (profile_id, version)
);

CREATE TABLE IF NOT EXISTS argos.host_agent_profile_hosts (
  entity_id    BIGINT        PRIMARY KEY,
  profile_id   UUID          NOT NULL REFERENCES argos.host_agent_profiles(id) ON DELETE RESTRICT,
  assigned_by  UUID          REFERENCES argos.users(id) ON DELETE SET NULL,
  assigned_at  TIMESTAMPTZ   NOT NULL DEFAULT now()
);
CREATE INDEX IF NOT EXISTS ix_host_agent_profile_hosts_profile
  ON argos.host_agent_profile_hosts (profile_id);

ALTER TABLE argos.host_tokens ADD COLUMN IF NOT EXISTS default_profile_id UUID
  REFERENCES argos.host_agent_profiles(id) ON DELETE RESTRICT;

CREATE TABLE IF NOT EXISTS argos.host_agent_sync (
  entity_id            BIGINT        PRIMARY KEY,
  host_name            VARCHAR(255)  NOT NULL CHECK (char_length(host_name) BETWEEN 1 AND 255),
  token_id             UUID          REFERENCES argos.host_tokens(id) ON DELETE SET NULL,
  offered_profile_id   UUID          REFERENCES argos.host_agent_profiles(id) ON DELETE SET NULL,
  offered_version      INTEGER,
  applied_profile_id   UUID          REFERENCES argos.host_agent_profiles(id) ON DELETE SET NULL,
  applied_version      INTEGER       NOT NULL DEFAULT 0 CHECK (applied_version >= 0),
  state                VARCHAR(8)    NOT NULL DEFAULT 'never'
                                     CHECK (state IN ('applied', 'rejected', 'pending', 'never')),
  reason               VARCHAR(500),
  rejected_profile_id  UUID          REFERENCES argos.host_agent_profiles(id) ON DELETE SET NULL,
  rejected_version     INTEGER,
  last_check           TIMESTAMPTZ,
  last_status          TIMESTAMPTZ,
  agent_version        VARCHAR(64),
  sync_version         VARCHAR(64),
  policy               VARCHAR(500),
  os                   VARCHAR(128),
  mode                 VARCHAR(8)    CHECK (mode IS NULL OR mode IN ('remote', 'local')),
  reported_version     INTEGER       CHECK (reported_version IS NULL OR reported_version >= 0),
  reported_mode        VARCHAR(8)    CHECK (reported_mode IS NULL OR reported_mode IN ('remote', 'local')),
  reported_at          TIMESTAMPTZ
);
CREATE INDEX IF NOT EXISTS ix_host_agent_sync_token ON argos.host_agent_sync (token_id);

GRANT SELECT, INSERT, UPDATE, DELETE ON argos.host_agent_profiles TO argos_app;
GRANT SELECT, INSERT, UPDATE, DELETE ON argos.host_agent_profile_versions TO argos_app;
GRANT SELECT, INSERT, UPDATE, DELETE ON argos.host_agent_profile_hosts TO argos_app;
GRANT SELECT, INSERT, UPDATE, DELETE ON argos.host_agent_sync TO argos_app;
GRANT SELECT ON argos.host_agent_profiles TO argos_backup;
GRANT SELECT ON argos.host_agent_profile_versions TO argos_backup;
GRANT SELECT ON argos.host_agent_profile_hosts TO argos_backup;
GRANT SELECT ON argos.host_agent_sync TO argos_backup;

-- The built-in profile "Default" (C-342 (1)): the host metrics and the top 20 processes. Fixed id
-- so that the insert is idempotent; an administrator may edit it, never delete it.
INSERT INTO argos.host_agent_profiles (id, name, description, options, version, built_in)
VALUES ('686f7374-7072-4f66-8000-000000000001', 'Default',
        'Host metrics and the top 20 processes by CPU and memory', E'--top-processes 20\n', 1, TRUE)
ON CONFLICT (id) DO NOTHING;
INSERT INTO argos.host_agent_profile_versions (profile_id, version, options)
VALUES ('686f7374-7072-4f66-8000-000000000001', 1, E'--top-processes 20\n')
ON CONFLICT (profile_id, version) DO NOTHING;
