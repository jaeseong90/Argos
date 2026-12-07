-- SPDX-License-Identifier: Apache-2.0
--
-- Argos PostgreSQL schema V028: the entity catalog (ADR-0011 C-288, C-289, C-295 (1); 20 section 3,
-- 12 section 4.6, 13 section 12, 14 section 4.23, 16 sections 7.10, 7.11, 11.1; 02 data
-- classification). Rules of V001 apply: never edited once released, explicit grants for every new
-- table.
--
-- entities: every monitored thing (service, instance, host, database), at most 50,000 (a server
--   limit; the catalog refuses new entities beyond it and counts them).
--   entity_id     xxh3_64(kind || ':' || identity_key) stored as signed BIGINT bits (the API shows
--                 the unsigned decimal), so every producer gives the same thing the same id
--   kind          service | instance | host | database
--   identity_key  service 'app:<apps.id>', instance 'instance:<instances.id>', host the host name
--                 as the agent sent it, lower case, trailing dots removed, database
--                 'vendor://host:port' (Oracle '/SERVICE' added; DatabaseIdentity), 1 to 512
--                 characters
--   name          display name (an application, instance or host name, a database address or an
--                 operator-typed name), at most 255 characters, rendered as text only. The API shows
--                 the current application and instance names, not this copy.
--   env           the environment (apps.env) of a service or instance, NULL otherwise
--   app_id        the application of a service or instance (no foreign key: the entity follows the
--                 application row and goes when the application is deleted, 12 section 4.6)
--   instance_id   the instance of an instance entity
--   first_seen, last_seen  first registration, last refresh by any producer
--
-- entity_sources: which producers registered an entity and when each last refreshed it: agent (an
--   agent Hello), discovery (a db_target dictionary entry), integration (a monitoring target),
--   admin (an administrator). Host and database entities whose sources are all agent or discovery
--   and none of which refreshed them for 90 days are deleted by the catalog's nightly clean-up;
--   an entity with an admin or integration source, a team assignment or an operator tag stays.
--
-- entity_tags: the tags of each producer separately (one producer never removes another's tags).
--   Keys [a-z_][a-z0-9_]{0,31}, values 1 to 128 characters, at most 32 per entity and source.
--   source 'admin' holds the operator tags of the administration (reserved keys refused: env,
--   team, service, instance, host, db_instance, db_vendor and version are computed by the server
--   from the current applications, instances and team assignments). Operator text, rendered as
--   text only.
--
-- entity_relations: directed relations: instance_of (instance -> service), runs_on (instance ->
--   host), uses (service -> database, from db_target), hosted_on (database -> host), calls (service
--   -> service), member_of (database instance -> database cluster, e.g. an AWS Aurora writer or
--   reader in its cluster, ADR-0011 C-301). One row per producer; at most 200,000 in all (a server
--   limit). Relations of the agent and discovery producers not refreshed for 90 days are deleted
--   with the entities.
--
-- entity_aliases: another identity key of an entity of the same kind (ADR-0011 C-301): a second
--   host name or IP of the same database server ("this address is the same database", 20 section
--   3), or an Aurora/RDS cluster endpoint or reader endpoint that stands for the cluster entity. A
--   producer that only knows an address (the agent's db_target) resolves it first, so an alias
--   always wins over a new discovered entity; an entity that already existed under the alias key
--   is merged into the target when the alias is added (its relations and team rows move). source
--   is the producer that added it (admin or integration; only that producer removes it). At most
--   20 per entity (a server limit).
--
-- team_entities: the database entities assigned to a team (ADR-0011 C-289: members of the team see
--   the database). At most 200 per team (a server limit). Deleting the team or the entity removes
--   the row.
--
-- ix_dictionary_db_target: the db_target rows of the dictionary for the catalog's start-up backfill
--   and its ten-minute reconcile (partial: the dictionary holds millions of SQL texts).
--
-- No personal data: ids, host names and database addresses (02 classification: operational
-- metadata), operator-typed names and tags.

SET search_path TO argos, public;

CREATE TABLE IF NOT EXISTS argos.entities (
  entity_id     BIGINT        PRIMARY KEY,
  kind          VARCHAR(16)   NOT NULL CHECK (kind IN ('service', 'instance', 'host', 'database')),
  identity_key  VARCHAR(512)  NOT NULL CHECK (char_length(identity_key) BETWEEN 1 AND 512),
  name          VARCHAR(255)  NOT NULL CHECK (char_length(name) BETWEEN 1 AND 255),
  env           VARCHAR(32),
  app_id        INT,
  instance_id   INT,
  first_seen    TIMESTAMPTZ   NOT NULL DEFAULT now(),
  last_seen     TIMESTAMPTZ   NOT NULL DEFAULT now(),
  UNIQUE (kind, identity_key)
);

CREATE TABLE IF NOT EXISTS argos.entity_sources (
  entity_id     BIGINT        NOT NULL REFERENCES argos.entities(entity_id) ON DELETE CASCADE,
  source        VARCHAR(16)   NOT NULL
                  CHECK (source IN ('agent', 'discovery', 'integration', 'admin')),
  first_seen    TIMESTAMPTZ   NOT NULL DEFAULT now(),
  last_seen     TIMESTAMPTZ   NOT NULL DEFAULT now(),
  PRIMARY KEY (entity_id, source)
);

CREATE TABLE IF NOT EXISTS argos.entity_tags (
  entity_id     BIGINT        NOT NULL REFERENCES argos.entities(entity_id) ON DELETE CASCADE,
  source        VARCHAR(16)   NOT NULL
                  CHECK (source IN ('agent', 'discovery', 'integration', 'admin')),
  key           VARCHAR(32)   NOT NULL CHECK (key ~ '^[a-z_][a-z0-9_]{0,31}$'),
  value         VARCHAR(128)  NOT NULL CHECK (char_length(value) BETWEEN 1 AND 128),
  updated_at    TIMESTAMPTZ   NOT NULL DEFAULT now(),
  PRIMARY KEY (entity_id, source, key)
);

CREATE TABLE IF NOT EXISTS argos.entity_relations (
  from_id       BIGINT        NOT NULL REFERENCES argos.entities(entity_id) ON DELETE CASCADE,
  rel           VARCHAR(16)   NOT NULL
                  CHECK (rel IN ('instance_of', 'runs_on', 'uses', 'hosted_on', 'calls',
                                 'member_of')),
  to_id         BIGINT        NOT NULL REFERENCES argos.entities(entity_id) ON DELETE CASCADE,
  source        VARCHAR(16)   NOT NULL
                  CHECK (source IN ('agent', 'discovery', 'integration', 'admin')),
  first_seen    TIMESTAMPTZ   NOT NULL DEFAULT now(),
  last_seen     TIMESTAMPTZ   NOT NULL DEFAULT now(),
  PRIMARY KEY (from_id, rel, to_id, source),
  CHECK (from_id <> to_id)
);

-- The relations that point at an entity (the "used by" and "runs here" side).
CREATE INDEX IF NOT EXISTS ix_entity_relations_to ON argos.entity_relations (to_id);

CREATE TABLE IF NOT EXISTS argos.entity_aliases (
  kind          VARCHAR(16)   NOT NULL CHECK (kind IN ('service', 'instance', 'host', 'database')),
  alias_key     VARCHAR(512)  NOT NULL CHECK (char_length(alias_key) BETWEEN 1 AND 512),
  entity_id     BIGINT        NOT NULL REFERENCES argos.entities(entity_id) ON DELETE CASCADE,
  source        VARCHAR(16)   NOT NULL CHECK (source IN ('admin', 'integration')),
  created_by    UUID          REFERENCES argos.users(id) ON DELETE SET NULL,
  created_at    TIMESTAMPTZ   NOT NULL DEFAULT now(),
  PRIMARY KEY (kind, alias_key)
);

-- The aliases of an entity.
CREATE INDEX IF NOT EXISTS ix_entity_aliases_entity ON argos.entity_aliases (entity_id);

CREATE TABLE IF NOT EXISTS argos.team_entities (
  team_id       UUID          NOT NULL REFERENCES argos.teams(id) ON DELETE CASCADE,
  entity_id     BIGINT        NOT NULL REFERENCES argos.entities(entity_id) ON DELETE CASCADE,
  added_by      UUID          REFERENCES argos.users(id) ON DELETE SET NULL,
  added_at      TIMESTAMPTZ   NOT NULL DEFAULT now(),
  PRIMARY KEY (team_id, entity_id)
);

-- The teams of an entity (the computed team tag, the visibility of a database).
CREATE INDEX IF NOT EXISTS ix_team_entities_entity ON argos.team_entities (entity_id);

-- The db_target texts for the catalog's backfill and reconcile.
CREATE INDEX IF NOT EXISTS ix_dictionary_db_target
  ON argos.dictionary (app_id) WHERE kind = 'db_target';

GRANT SELECT, INSERT, UPDATE, DELETE ON argos.entities TO argos_app;
GRANT SELECT, INSERT, UPDATE, DELETE ON argos.entity_sources TO argos_app;
GRANT SELECT, INSERT, UPDATE, DELETE ON argos.entity_tags TO argos_app;
GRANT SELECT, INSERT, UPDATE, DELETE ON argos.entity_relations TO argos_app;
GRANT SELECT, INSERT, UPDATE, DELETE ON argos.entity_aliases TO argos_app;
GRANT SELECT, INSERT, UPDATE, DELETE ON argos.team_entities TO argos_app;
GRANT SELECT ON argos.entities TO argos_backup;
GRANT SELECT ON argos.entity_sources TO argos_backup;
GRANT SELECT ON argos.entity_tags TO argos_backup;
GRANT SELECT ON argos.entity_relations TO argos_backup;
GRANT SELECT ON argos.entity_aliases TO argos_backup;
GRANT SELECT ON argos.team_entities TO argos_backup;
