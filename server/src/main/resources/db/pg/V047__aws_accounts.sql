-- SPDX-License-Identifier: Apache-2.0
--
-- Argos PostgreSQL schema V047: AWS account connections of the EC2 and MSK collection (ADR-0011
-- C-334, docs/27 section 3.1, SEC-141). Rules of V001 apply: never edited once released, explicit
-- grants for every new table.
--
-- aws_accounts: one connection per row. The server polls every enabled account in each of its
--   regions (at most 10) with read-only calls only: EC2 DescribeInstances and
--   DescribeInstanceStatus, MSK ListClustersV2 and ListNodes, CloudWatch GetMetricData and
--   ListMetrics, STS GetCallerIdentity (and AssumeRole when role_arn is set).
--   auth: 'instance_role' (the server's own credential chain: web identity token file, container
--   credentials, EC2 instance profile through IMDSv2) or 'access_key' (access_key_id as text, the
--   secret access key as a master key envelope in secret_enc, AAD aws_accounts:secret_enc:<id>,
--   SecretField AWS_ACCOUNT_SECRET_KEY; write-only in the API, never logged or audited).
--   settings (JSON, validated by the server): regions, services ('ec2', 'msk'), the EC2 discovery
--   tag filters (key = value, all must match), the EC2 tag keys mapped to env, team and the entity
--   name, the MSK cluster names whose inflow is watched, the status and CloudWatch poll intervals
--   and the monthly CloudWatch cost cap (USD) that a save may not exceed.
--
-- inhibition_rules: msk_cluster_not_active inhibits the other MSK and Kafka alerts of the same
--   kafka_cluster (docs/27 section 2.3). Fixed id so that the insert is idempotent; an
--   administrator may change or disable it. It matches the rule label infra=<key> of the templates.
--
-- Personal data: none. EC2 tags are read for the discovery filter and the operator's mapped keys
-- only; only the mapped values (env, team, name) are kept, as entity tags (02 classification).

SET search_path TO argos, public;

CREATE TABLE IF NOT EXISTS argos.aws_accounts (
  id             UUID          PRIMARY KEY,
  name           VARCHAR(64)   NOT NULL CHECK (char_length(name) BETWEEN 1 AND 64),
  enabled        BOOLEAN       NOT NULL DEFAULT TRUE,
  auth           VARCHAR(16)   NOT NULL CHECK (auth IN ('instance_role', 'access_key')),
  access_key_id  VARCHAR(32),
  secret_enc     BYTEA,
  role_arn       VARCHAR(2048),
  external_id    VARCHAR(1224),
  settings       JSONB         NOT NULL DEFAULT '{}'::jsonb,
  created_at     TIMESTAMPTZ   NOT NULL DEFAULT now(),
  updated_at     TIMESTAMPTZ   NOT NULL DEFAULT now(),
  updated_by     UUID,
  CONSTRAINT ck_aws_accounts_key CHECK (
    auth <> 'access_key' OR (access_key_id IS NOT NULL AND secret_enc IS NOT NULL)),
  CONSTRAINT ck_aws_accounts_external_id CHECK (external_id IS NULL OR role_arn IS NOT NULL)
);

CREATE UNIQUE INDEX IF NOT EXISTS ux_aws_accounts_name ON argos.aws_accounts (lower(name));

GRANT SELECT, INSERT, UPDATE, DELETE ON argos.aws_accounts TO argos_app;
GRANT SELECT ON argos.aws_accounts TO argos_backup;

INSERT INTO argos.inhibition_rules (id, name, enabled, spec) VALUES
  ('6177736d-0000-4000-8000-000000000001',
   'MSK cluster not active inhibits its other MSK and Kafka alerts', TRUE,
   '{"name": "MSK cluster not active inhibits its other MSK and Kafka alerts", "enabled": true,
     "source": [{"label": "infra", "op": "=", "value": "msk_cluster_not_active"}],
     "target": [{"label": "infra", "op": "in", "values": ["msk_no_active_controller",
       "msk_offline_partitions", "msk_under_replicated", "msk_under_min_isr", "msk_disk_used",
       "msk_cpu", "msk_consumer_lag", "msk_inflow_stopped", "kafka_cluster_unreachable",
       "kafka_broker_down", "kafka_no_controller", "kafka_offline_partitions",
       "kafka_under_replicated", "kafka_under_min_isr", "kafka_consumer_lag",
       "kafka_consumer_stalled", "kafka_consumer_no_members", "kafka_topic_inflow_stopped"]}],
     "equal": ["kafka_cluster"]}'::jsonb)
ON CONFLICT (id) DO NOTHING;
