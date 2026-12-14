-- SPDX-License-Identifier: Apache-2.0
--
-- Argos PostgreSQL schema V046: incidents of alerts without an application (ADR-0011 C-337,
-- docs/27 section 3.4, SEC-144). Rules of V001 apply: never edited once released, explicit grants
-- for every new table.
--
-- incident_teams: the teams of an incident (at most 20, a server limit). An incident declared from
--   an alert without an application (a metric_query rule about a host, a Kafka cluster, a network
--   device, a database) takes the teams the alert engine sent that firing to: the matched routing
--   policies' teams and the teams of the entities the alert's group names. The members of these
--   teams see the incident when it has no application (besides administrators and users of the
--   'all' scope), and its declaration, severity and status notifications go to the teams'
--   notification settings like those of the teams owning a linked application (C-284 (5)). A team
--   deleted later drops out (cascade).
--
-- incident_entities: the affected entities (at most 50 per incident, a server limit): the entities
--   the group-by values of the linked alerts name (a host, a Kafka broker, a consumer group, ...),
--   in the order they were added. kind and name are copied when the row is written so the incident
--   keeps showing them after the entity is archived or removed (infrastructure names, not personal
--   data; rendered as text only). No foreign key: entities are removed by the catalog's clean-up.
--
-- No personal data: ids, entity kinds and infrastructure names.

SET search_path TO argos, public;

CREATE TABLE IF NOT EXISTS argos.incident_teams (
  incident_id  UUID         NOT NULL REFERENCES argos.incidents(id) ON DELETE CASCADE,
  team_id      UUID         NOT NULL REFERENCES argos.teams(id) ON DELETE CASCADE,
  added_at     TIMESTAMPTZ  NOT NULL DEFAULT now(),
  PRIMARY KEY (incident_id, team_id)
);

-- The incidents of a team (the list filter of its members).
CREATE INDEX IF NOT EXISTS ix_incident_teams_team ON argos.incident_teams (team_id);

CREATE TABLE IF NOT EXISTS argos.incident_entities (
  incident_id  UUID          NOT NULL REFERENCES argos.incidents(id) ON DELETE CASCADE,
  entity_id    BIGINT        NOT NULL,
  kind         VARCHAR(32)   NOT NULL CHECK (char_length(kind) BETWEEN 1 AND 32),
  name         VARCHAR(255)  NOT NULL CHECK (char_length(name) BETWEEN 1 AND 255),
  position     SMALLINT      NOT NULL CHECK (position >= 0),
  added_at     TIMESTAMPTZ   NOT NULL DEFAULT now(),
  PRIMARY KEY (incident_id, entity_id)
);

GRANT SELECT, INSERT, UPDATE, DELETE ON argos.incident_teams, argos.incident_entities TO argos_app;
GRANT SELECT ON argos.incident_teams, argos.incident_entities TO argos_backup;
