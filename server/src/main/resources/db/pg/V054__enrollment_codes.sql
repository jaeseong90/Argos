-- SPDX-License-Identifier: Apache-2.0
--
-- Argos PostgreSQL schema V054: enrollment codes of the one-command installation (docs/27 section
-- 3.3.14, ADR-0011 C-346; 06 SEC-147; 02 data classification). Rules of V001 apply: never edited
-- once released, explicit grants for every new table.
--
-- enrollment_codes: a short-lived, use-limited code an administrator creates in the UI and puts in
--   the one-line installation command (curl .../install/host.sh | sudo sh -s -- --url ... --code
--   ...). POST /api/v1/enroll exchanges it for the long-lived credential of the installation, so the
--   long-lived token never shows in the command, the shell history or the process list.
--   kind            host (host agent) | java (Java agent)
--   name            the administrator's label, 1 to 64 characters; a host token issued by the code
--                   is named "<name>/<host name>"
--   code_hash       SHA-256 of the code (argos_e_ + 32 base32 characters, 160 bits), hex; the code
--                   itself is shown once in the creation response and stored nowhere
--   code_prefix     the first 12 characters (argos_e_ + 4), for lists and audit records
--   team_ids        host codes: the teams the issued host tokens give their hosts (<= 20; a team
--                   deleted later is left out at the next use)
--   profile_id      host codes: the default profile of the issued host tokens (NULL: Default; a
--                   deleted profile falls back to Default)
--   app_id, env     java codes: the application and environment of the installation
--   app_token_id    java codes: the agent token issued when the code was created (one token for
--                   every installation of the code; it counts towards the 5 active tokens of the app)
--   app_token_enc   java codes: that token as a master key envelope (SecretField
--                   ENROLLMENT_APP_TOKEN, AAD enrollment_codes:app_token_enc:<id>) while the code is
--                   active; set to NULL by a job every minute (and checked on every read) once the
--                   code is expired, used up or revoked. The token itself stays valid (revoked from
--                   the token list, not by the code)
--   max_uses        1 to 1000 (default 50); uses counts the successful exchanges
--   expires_at      creation + 1 to 168 hours (default 24)
--   revoked_at, revoked_by  the administrator's revocation
--   State (computed): revoked (revoked_at set), else expired (expires_at <= now), else exhausted
--   (uses >= max_uses), else active. At most 100 active codes (checked by the server).
--   Rows are deleted 90 days after they stopped being active (with their uses).
--
-- enrollment_uses: one row per successful exchange (at most max_uses per code).
--   used_at        the exchange time
--   host_name      the normalised host name the installation reported (operational metadata)
--   address        the client address of the exchange (an installer's machine, security record)
--   os, arch       what the bootstrap reported (os at most 32 characters, arch amd64 | arm64)
--   result         issued | bound_to_other_token (host codes: the host name was already bound to
--                  another host token, so the new token's reports are refused until an
--                  administrator rebinds the host; no automatic rebinding)
--   host_token_id  host codes: the host token issued for this use
--   entity_id      host codes: the host entity the host name resolves to
--
-- Personal data: none collected from applications. host_name and address are operational and
-- security metadata of the installing machine (02 classification); no code and no token in clear.

SET search_path TO argos, public;

CREATE TABLE IF NOT EXISTS argos.enrollment_codes (
  id             UUID          PRIMARY KEY,
  kind           VARCHAR(4)    NOT NULL CHECK (kind IN ('host', 'java')),
  name           VARCHAR(64)   NOT NULL CHECK (char_length(name) BETWEEN 1 AND 64),
  code_hash      CHAR(64)      NOT NULL UNIQUE,
  code_prefix    CHAR(12)      NOT NULL,
  team_ids       UUID[]        NOT NULL DEFAULT '{}' CHECK (cardinality(team_ids) <= 20),
  profile_id     UUID          REFERENCES argos.host_agent_profiles(id) ON DELETE SET NULL,
  app_id         INTEGER       REFERENCES argos.apps(id) ON DELETE CASCADE,
  env            VARCHAR(32),
  app_token_id   UUID,
  app_token_enc  BYTEA,
  max_uses       INTEGER       NOT NULL CHECK (max_uses BETWEEN 1 AND 1000),
  uses           INTEGER       NOT NULL DEFAULT 0 CHECK (uses >= 0),
  created_by     UUID          REFERENCES argos.users(id) ON DELETE SET NULL,
  created_at     TIMESTAMPTZ   NOT NULL DEFAULT now(),
  expires_at     TIMESTAMPTZ   NOT NULL,
  revoked_at     TIMESTAMPTZ,
  revoked_by     UUID          REFERENCES argos.users(id) ON DELETE SET NULL,
  CHECK (kind = 'java' OR (app_id IS NULL AND env IS NULL AND app_token_enc IS NULL)),
  CHECK (kind = 'host' OR (cardinality(team_ids) = 0 AND profile_id IS NULL))
);
CREATE INDEX IF NOT EXISTS ix_enrollment_codes_kind ON argos.enrollment_codes (kind, created_at DESC);
CREATE INDEX IF NOT EXISTS ix_enrollment_codes_open
  ON argos.enrollment_codes (expires_at) WHERE revoked_at IS NULL;

CREATE TABLE IF NOT EXISTS argos.enrollment_uses (
  id             UUID          PRIMARY KEY,
  code_id        UUID          NOT NULL REFERENCES argos.enrollment_codes(id) ON DELETE CASCADE,
  used_at        TIMESTAMPTZ   NOT NULL,
  host_name      VARCHAR(255),
  address        VARCHAR(64),
  os             VARCHAR(32),
  arch           VARCHAR(8),
  result         VARCHAR(24)   NOT NULL CHECK (result IN ('issued', 'bound_to_other_token')),
  host_token_id  UUID          REFERENCES argos.host_tokens(id) ON DELETE SET NULL,
  entity_id      BIGINT
);
CREATE INDEX IF NOT EXISTS ix_enrollment_uses_code ON argos.enrollment_uses (code_id, used_at DESC);

GRANT SELECT, INSERT, UPDATE, DELETE ON argos.enrollment_codes TO argos_app;
GRANT SELECT, INSERT, UPDATE, DELETE ON argos.enrollment_uses TO argos_app;
GRANT SELECT ON argos.enrollment_codes TO argos_backup;
GRANT SELECT ON argos.enrollment_uses TO argos_backup;
