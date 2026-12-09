-- SPDX-License-Identifier: Apache-2.0
--
-- Argos PostgreSQL schema V037: SNMP trap reception (ADR-0011 C-307, docs/24 sections 8.5 and 9.4,
-- SEC-123). Rules of V001 apply.
--
-- ndm_trap_overrides: an administrator's severity or ignore setting for one notification OID
--   trap_oid     the numeric notification OID (v1 enterprise traps in the RFC 3584 form
--                <enterprise>.0.<specific>), at most 128 sub-identifiers
--   severity     info | warning | critical; NULL keeps the definition's severity (or info)
--   ignored      true: notifications of this OID are counted but neither stored nor counted in
--                snmp_trap_count
--   updated_by   the administrator (NULL after the user is deleted)
-- At most 2,000 rows (the API refuses more). The listener settings (enabled, retention) are the
-- settings key ndm.trap (a JSON object); the privacy mode of trap varbinds is in ndm.privacy.

SET search_path TO argos, public;

CREATE TABLE IF NOT EXISTS argos.ndm_trap_overrides (
  trap_oid    VARCHAR(600)  PRIMARY KEY
              CHECK (trap_oid ~ '^[0-9]+(\.[0-9]+)+$'),
  severity    VARCHAR(16)   CHECK (severity IS NULL OR severity IN ('info', 'warning', 'critical')),
  ignored     BOOLEAN       NOT NULL DEFAULT FALSE,
  updated_by  UUID          REFERENCES argos.users(id) ON DELETE SET NULL,
  updated_at  TIMESTAMPTZ   NOT NULL DEFAULT now(),
  CHECK (severity IS NOT NULL OR ignored)
);

GRANT SELECT, INSERT, UPDATE, DELETE ON argos.ndm_trap_overrides TO argos_app;
GRANT SELECT ON argos.ndm_trap_overrides TO argos_backup;
