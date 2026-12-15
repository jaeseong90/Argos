-- SPDX-License-Identifier: Apache-2.0
--
-- Argos PostgreSQL schema V050: host-to-token binding and the teams of a host token (docs/27
-- section 3.3, ADR-0011 C-339 (2), C-341 (1); 06 SEC-142; 02 data classification). Rules of V001
-- apply: never edited once released, explicit grants for every new table.
--
-- host_agents.token_id now means the host token the host is BOUND to (C-339 (2)): a host is bound
--   to the first host token that reported it, and the reports of the same host (its name, or its
--   entity) through another host token are refused (OTLP partial success, reason
--   host_bound_to_other_token). NULL = unbound: an administrator's "rebind" cleared it and the next
--   accepted report binds the host again. The rows of V049 keep the token of their last report,
--   which becomes their binding.
-- host_agents.bound_at: when the current binding was made (NULL for rows of V049 and unbound hosts).
--
-- host_token_teams: the teams a host token gives (C-341 (1)), chosen by the administrator who
--   issues the token (0 or more). A host bound to the token gets these teams (team_entities) when it
--   is bound; an administrator may later add or remove teams of the host entity directly.
--
-- Personal data: none.

SET search_path TO argos, public;

ALTER TABLE argos.host_agents ADD COLUMN IF NOT EXISTS bound_at TIMESTAMPTZ;

CREATE TABLE IF NOT EXISTS argos.host_token_teams (
  token_id  UUID  NOT NULL REFERENCES argos.host_tokens(id) ON DELETE CASCADE,
  team_id   UUID  NOT NULL REFERENCES argos.teams(id) ON DELETE CASCADE,
  PRIMARY KEY (token_id, team_id)
);

GRANT SELECT, INSERT, UPDATE, DELETE ON argos.host_token_teams TO argos_app;
GRANT SELECT ON argos.host_token_teams TO argos_backup;
