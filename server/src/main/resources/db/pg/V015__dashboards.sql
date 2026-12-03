-- SPDX-License-Identifier: Apache-2.0
--
-- Argos PostgreSQL schema V015: user-defined dashboards (F-U15, ADR-0010 C-266; 15 section 9.14,
-- 14 section 4.18, 16 section 7.10). Rules of V001 apply: never edited once released, explicit
-- grants for every new table.
--
-- dashboards: one row per dashboard a signed-in user saved (/api/v1/dashboards). The owner and
--   administrators change and delete it; 'private' rows are read by their owner only, 'shared'
--   rows by every signed-in user. Users are never hard deleted (V012 anonymises them), so the
--   rows of a deleted user stay; the cascade covers a database cleaned by hand.
--   title (1 to 120 characters) and description (at most 500): user content, rendered as text
--   only (16 section 9). No personal data is expected (02 classification: internal).
--   definition: the layout and widgets as JSON (15 section 9.14), validated by the server before
--   it is stored (at most 256 KiB as compact UTF-8 JSON, at most 50 widgets, a closed list of
--   widget types and fields); definition_version is its format version (1).
--   revision: raised by every update; an update names the revision it read and fails with 409
--   invalid_state when another update came first (optimistic concurrency).
--   updated_by: the user of the last create or update (no foreign key, like mutes.created_by).

SET search_path TO argos, public;

CREATE TABLE IF NOT EXISTS argos.dashboards (
  id                 UUID         PRIMARY KEY,
  owner_id           UUID         NOT NULL REFERENCES argos.users(id) ON DELETE CASCADE,
  title              VARCHAR(120) NOT NULL,
  description        VARCHAR(500),
  visibility         VARCHAR(8)   NOT NULL DEFAULT 'private' CHECK (visibility IN ('private', 'shared')),
  definition         JSONB        NOT NULL,
  definition_version INT          NOT NULL DEFAULT 1 CHECK (definition_version >= 1),
  revision           INT          NOT NULL DEFAULT 1 CHECK (revision >= 1),
  created_at         TIMESTAMPTZ  NOT NULL DEFAULT now(),
  updated_at         TIMESTAMPTZ  NOT NULL DEFAULT now(),
  updated_by         UUID
);

-- The list: the user's own dashboards and the shared ones, newest change first.
CREATE INDEX IF NOT EXISTS ix_dashboards_owner_updated
  ON argos.dashboards (owner_id, updated_at DESC);
CREATE INDEX IF NOT EXISTS ix_dashboards_shared_updated
  ON argos.dashboards (updated_at DESC) WHERE visibility = 'shared';

GRANT SELECT, INSERT, UPDATE, DELETE ON argos.dashboards TO argos_app;
GRANT SELECT ON argos.dashboards TO argos_backup;
