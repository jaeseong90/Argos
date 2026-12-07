-- SPDX-License-Identifier: Apache-2.0
--
-- Argos PostgreSQL schema V030: the monitoring targets of the server-embedded integrations runner
-- (ADR-0011 C-287, C-295 (4); 02 data classification, 06 SEC-100, 12, 13, 14, 16 sections 8.3 and
-- 11.1). Rules of V001 apply: never edited once released, explicit grants for every new table.
--
-- integration_targets: one database server instance an administrator registered for monitoring,
--   at most 200 (server limit). Only these hosts are ever connected to (SEC-100 (2)).
--   id                  UUID v4 (the API id; the row id of the password envelope's AAD)
--   vendor              postgresql, mysql, sqlserver or oracle
--   variant             self_hosted, aws_rds or aws_aurora (Aurora: postgresql and mysql only)
--   name                operator text, 1 to 100 characters, unique ignoring case
--   host, port          the instance endpoint (validated: DNS name or IP literal, 1 to 65535)
--   oracle_service      the Oracle service name: required for Oracle, NULL for the others
--   database_name       the initial database (not for Oracle), or NULL for the vendor default
--   username            the monitoring account (operator text; sent only as a driver property)
--   password_enc        the account's password as a master key envelope (SecretField
--                       INTEGRATION_PASSWORD, AAD integration_targets:password_enc:<id>); never
--                       plaintext, never returned by the API (write-only), re-encrypted by
--                       argos-admin secrets rekey
--   tls_mode            verify_full (default), require (not Oracle), native_encryption (Oracle
--                       native network encryption only) or disable
--   ca_bundle           an uploaded PEM CA bundle (public certificates, e.g. the AWS RDS bundle) the
--                       verification trusts instead of the JVM trust store; only with verify_full;
--                       at most 1 MiB
--   driver              the selected JDBC driver: 'shipped' or a jar file name of the driver
--                       directory; NULL for automatic selection (the newest driver that supports
--                       the server version)
--   aws_region, cluster_identifier, cluster_endpoint, reader_endpoint
--                       AWS variants only (all NULL for self_hosted): the region (stored for the
--                       CloudWatch collection of stage 2), the DB cluster identifier (lower-case;
--                       needs the region) and its endpoints (aliases of the cluster entity)
--   items               the operator's choice per collection item id: {"<item>": {"enabled": bool,
--                       "interval_seconds": int|null}}; items not listed use their defaults
--   enabled             whether the runner collects from it
--   entity_id           the DATABASE entity of the instance (xxh3_64 of the identity, as
--                       EntityIds.of; 64 bits stored as BIGINT bits); no foreign key: the entity
--                       catalog may be rebuilt, the id is a pure function of the identity
--   identity_key        the instance identity (DatabaseIdentity.key), unique: one target per
--                       server instance
--   server_version, server_version_text, server_version_at
--                       the last server version the runner saw (major.minor and the server's own
--                       text): automatic driver selection after a restart
--   created_by, updated_by, created_at, updated_at
--                       the users and times (INTEGRATION_TARGET_* in audit_logs record every change)
--
-- Personal data: none collected. The account name and the host are operator-typed configuration.

SET search_path TO argos, public;

CREATE TABLE IF NOT EXISTS argos.integration_targets (
  id                  UUID          PRIMARY KEY,
  vendor              VARCHAR(16)   NOT NULL
                      CHECK (vendor IN ('postgresql', 'mysql', 'sqlserver', 'oracle')),
  variant             VARCHAR(16)   NOT NULL DEFAULT 'self_hosted'
                      CHECK (variant IN ('self_hosted', 'aws_rds', 'aws_aurora')),
  name                VARCHAR(100)  NOT NULL CHECK (char_length(name) BETWEEN 1 AND 100),
  host                VARCHAR(253)  NOT NULL CHECK (char_length(host) BETWEEN 1 AND 253),
  port                INT           NOT NULL CHECK (port BETWEEN 1 AND 65535),
  oracle_service      VARCHAR(128),
  database_name       VARCHAR(128),
  username            VARCHAR(128)  NOT NULL CHECK (char_length(username) BETWEEN 1 AND 128),
  password_enc        BYTEA         NOT NULL,
  tls_mode            VARCHAR(20)   NOT NULL DEFAULT 'verify_full'
                      CHECK (tls_mode IN ('verify_full', 'require', 'native_encryption', 'disable')),
  ca_bundle           TEXT          CHECK (octet_length(ca_bundle) <= 1048576),
  driver              VARCHAR(210),
  aws_region          VARCHAR(32),
  cluster_identifier  VARCHAR(63),
  cluster_endpoint    VARCHAR(253),
  reader_endpoint     VARCHAR(253),
  items               JSONB         NOT NULL DEFAULT '{}'::jsonb,
  enabled             BOOLEAN       NOT NULL DEFAULT TRUE,
  entity_id           BIGINT        NOT NULL,
  identity_key        VARCHAR(400)  NOT NULL,
  server_version      VARCHAR(32),
  server_version_text VARCHAR(256),
  server_version_at   TIMESTAMPTZ,
  created_by          UUID          REFERENCES argos.users(id) ON DELETE SET NULL,
  updated_by          UUID          REFERENCES argos.users(id) ON DELETE SET NULL,
  created_at          TIMESTAMPTZ   NOT NULL DEFAULT now(),
  updated_at          TIMESTAMPTZ   NOT NULL DEFAULT now(),
  CHECK ((vendor = 'oracle') = (oracle_service IS NOT NULL)),
  CHECK (vendor <> 'oracle' OR database_name IS NULL),
  CHECK (variant <> 'aws_aurora' OR vendor IN ('postgresql', 'mysql')),
  CHECK (tls_mode <> 'require' OR vendor <> 'oracle'),
  CHECK (tls_mode <> 'native_encryption' OR vendor = 'oracle'),
  CHECK (ca_bundle IS NULL OR tls_mode = 'verify_full'),
  CHECK (variant <> 'self_hosted'
         OR (aws_region IS NULL AND cluster_identifier IS NULL
             AND cluster_endpoint IS NULL AND reader_endpoint IS NULL)),
  CHECK (cluster_identifier IS NULL OR aws_region IS NOT NULL),
  CHECK (jsonb_typeof(items) = 'object')
);

-- One target per database server instance (the same entity).
CREATE UNIQUE INDEX IF NOT EXISTS ux_integration_targets_identity
  ON argos.integration_targets (identity_key);

-- Names differ in more than case.
CREATE UNIQUE INDEX IF NOT EXISTS ux_integration_targets_name_lower
  ON argos.integration_targets (lower(name));

GRANT SELECT, INSERT, UPDATE, DELETE ON argos.integration_targets TO argos_app;
GRANT SELECT ON argos.integration_targets TO argos_backup;
