-- SPDX-License-Identifier: Apache-2.0
--
-- Argos PostgreSQL schema V042: the CloudWatch collection of AWS-hosted monitoring targets
-- (docs/21 section 5.4, ADR-0011 C-301; 02 data classification, 06 SEC-100, 16 section 8.3). Rules
-- of V001 apply: never edited once released, explicit grants for every new table.
--
-- integration_cloudwatch: at most one row per integration target of variant aws_rds or
--   aws_aurora; without a row the target has no CloudWatch collection. The region is the target's
--   integration_targets.aws_region. Only the CloudWatch, RDS and STS endpoints of that region (and
--   partition) are ever called (DSN-02-22).
--   target_id           the integration target (row id of the secret envelope's AAD)
--   enabled             whether the CloudWatch runner polls this target
--   auth                access_key: an IAM user's long-term access key below;
--                       instance_role: the credentials of the host Argos runs on (EC2 instance
--                       profile through IMDSv2, ECS/EKS container credentials or a web identity
--                       token file), chosen explicitly by the operator
--   access_key_id       the IAM access key id (AKIA..., 20 characters; temporary ASIA keys are
--                       refused because they expire): access_key only. Shown masked (last 4)
--   secret_enc          the secret access key as a master key envelope (SecretField
--                       INTEGRATION_AWS_SECRET, AAD integration_cloudwatch:secret_enc:<target id>);
--                       never plaintext, never returned by the API (write-only), never sent over
--                       the network (SigV4 signs with it), re-encrypted by argos-admin secrets rekey
--   role_arn            an IAM role to assume with STS before every credential refresh (optional,
--                       either auth): arn:<partition>:iam::<account>:role/<path/name>
--   external_id         the AssumeRole external id the role's trust policy requires (optional, only
--                       with role_arn)
--   instance_identifier the RDS DB instance identifier (DBInstanceIdentifier dimension), lower case;
--                       the runner derives it from the host when the host is an RDS endpoint and
--                       this is NULL
--   interval_seconds    the poll interval: 60 (default; CloudWatch's RDS resolution) to 3600
--   last_point_at       the newest CloudWatch data point the runner wrote: after a server restart
--                       the first poll fills the gap from here (at most 3 hours) without writing a
--                       point twice
--   created_by, updated_by, created_at, updated_at
--                       the users and times (INTEGRATION_TARGET_UPDATED records every change)
--
-- dbm_events (V041) gains the type aws_event: an RDS event (DescribeEvents) of the instance or its
--   Aurora cluster: failover, failure, availability, maintenance, restart, notification ...
--   aws_category        the RDS event category (lower case, e.g. failover)
--   aws_message         the event message, at most 512 characters (AWS text; untrusted in the UI)
--   aws_source          db-instance or db-cluster
--   ux_dbm_events_aws   the same event polled twice is stored once
--
-- Personal data: none collected. The key id, role and identifiers are operator-typed configuration.

SET search_path TO argos, public;

CREATE TABLE IF NOT EXISTS argos.integration_cloudwatch (
  target_id           UUID          PRIMARY KEY
                      REFERENCES argos.integration_targets(id) ON DELETE CASCADE,
  enabled             BOOLEAN       NOT NULL DEFAULT TRUE,
  auth                VARCHAR(16)   NOT NULL CHECK (auth IN ('access_key', 'instance_role')),
  access_key_id       VARCHAR(20)   CHECK (access_key_id ~ '^AKIA[A-Z0-9]{16}$'),
  secret_enc          BYTEA,
  role_arn            VARCHAR(2048) CHECK (char_length(role_arn) BETWEEN 20 AND 2048),
  external_id         VARCHAR(1224) CHECK (char_length(external_id) BETWEEN 2 AND 1224),
  instance_identifier VARCHAR(63)   CHECK (instance_identifier ~ '^[a-z][a-z0-9-]{0,62}$'),
  interval_seconds    INT           NOT NULL DEFAULT 60 CHECK (interval_seconds BETWEEN 60 AND 3600),
  last_point_at       TIMESTAMPTZ,
  created_by          UUID          REFERENCES argos.users(id) ON DELETE SET NULL,
  updated_by          UUID          REFERENCES argos.users(id) ON DELETE SET NULL,
  created_at          TIMESTAMPTZ   NOT NULL DEFAULT now(),
  updated_at          TIMESTAMPTZ   NOT NULL DEFAULT now(),
  CHECK ((auth = 'access_key') = (access_key_id IS NOT NULL)),
  CHECK ((access_key_id IS NULL) = (secret_enc IS NULL)),
  CHECK (external_id IS NULL OR role_arn IS NOT NULL)
);

GRANT SELECT, INSERT, UPDATE, DELETE ON argos.integration_cloudwatch TO argos_app;
GRANT SELECT ON argos.integration_cloudwatch TO argos_backup;

ALTER TABLE argos.dbm_events DROP CONSTRAINT IF EXISTS ck_dbm_events_type;
ALTER TABLE argos.dbm_events
  ADD CONSTRAINT ck_dbm_events_type
  CHECK (type IN ('role_change', 'plan_cost_change', 'aws_event'));

ALTER TABLE argos.dbm_events
  ADD COLUMN IF NOT EXISTS aws_category VARCHAR(32),
  ADD COLUMN IF NOT EXISTS aws_message  VARCHAR(512),
  ADD COLUMN IF NOT EXISTS aws_source   VARCHAR(16)
    CHECK (aws_source IS NULL OR aws_source IN ('db-instance', 'db-cluster'));

ALTER TABLE argos.dbm_events DROP CONSTRAINT IF EXISTS ck_dbm_events_aws;
ALTER TABLE argos.dbm_events
  ADD CONSTRAINT ck_dbm_events_aws
  CHECK ((type = 'aws_event') = (aws_message IS NOT NULL AND aws_category IS NOT NULL));

CREATE UNIQUE INDEX IF NOT EXISTS ux_dbm_events_aws
  ON argos.dbm_events (entity_id, ts, md5(aws_message))
  WHERE type = 'aws_event';
