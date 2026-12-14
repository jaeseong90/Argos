-- SPDX-License-Identifier: Apache-2.0
--
-- Argos PostgreSQL schema V048: the Kafka integration (docs/27 section 3.2, ADR-0011 C-335;
-- 02 data classification, 06 SEC-140, SEC-141). Rules of V001 apply: never edited once released,
-- explicit grants for every new table.
--
-- kafka_clusters: one row per Kafka cluster the server watches through the Kafka Admin API (self-run
--   Kafka or AWS MSK). Only the registered bootstrap servers and the brokers they advertise are
--   ever contacted (and, for AWS_MSK_IAM, the STS endpoint of the cluster's region when a role is
--   assumed). The collector never reads or writes records and never changes offsets (SEC-140).
--   id                  the row id (AAD row id of the password envelope)
--   name                the display name (also the kafka_cluster tag), unique without case
--   env                 the environment of the cluster entity (optional)
--   bootstrap_servers   1 to 10 host:port entries (JSON array of strings)
--   security_protocol   plaintext | ssl | sasl_plaintext | sasl_ssl
--   sasl_mechanism      scram_sha_512 | scram_sha_256 | plain | aws_msk_iam (sasl_* only;
--                       aws_msk_iam only with sasl_ssl)
--   username            the SASL user of SCRAM and PLAIN (operator-typed configuration)
--   password_enc        the SASL password of SCRAM and PLAIN as a master key envelope (SecretField
--                       KAFKA_PASSWORD, AAD kafka_clusters:password_enc:<id>); never plaintext,
--                       never returned by the API (write-only), re-encrypted by argos-admin secrets
--                       rekey
--   ca_bundle           PEM certificates TLS trusts instead of the JDK's (optional, TLS only)
--   tls_verify_hostname whether TLS checks the broker host names (default on)
--   msk_cluster_arn     the AWS MSK cluster ARN: the identity of the cluster entity (docs/27 section
--                       2.1), shared with the AWS integration's MSK discovery
--   aws_role_arn        the IAM role AWS_MSK_IAM assumes (optional; without it the server's default
--                       AWS credential chain signs in)
--   interval_seconds    the poll interval: 30 (default), 15 to 300
--   group_include, group_exclude, topic_include, topic_exclude
--                       regular expressions (whole-name match) choosing the consumer groups and
--                       topics read (optional, at most 256 characters each)
--   watched_topics      the inflow watch (docs/27 section 3.2.4): JSON array of at most 50
--                       {"pattern": name or regex, "regex": bool, "max_idle_seconds": 60..86400}
--   stall_window_seconds how long a partition with lag may keep its committed offset before its
--                       consumer counts as stalled: 300 (default), 60 to 3600
--   expected_brokers    the operator's expected broker count (optional; else the brokers seen in
--                       the last 24 hours)
--   enabled             whether the Kafka runner polls the cluster
--   entity_id           the kafka_cluster entity, once known (the runner writes it)
--   kafka_cluster_id    the Kafka cluster id (cluster.id) last seen (the runner writes it)
--   seen_brokers        broker id -> epoch seconds it was last in the metadata, the last 24 hours
--                       (JSON object; the runner writes it so a restart keeps the expected count)
--   created_by, updated_by, created_at, updated_at
--                       the users and times (KAFKA_CLUSTER_* audit events record every change)
--
-- kafka_cluster_teams: the teams a cluster is assigned to (their members see the cluster entity,
--   its brokers and consumer groups; the runner copies them to team_entities once the entity is
--   known).
--
-- inhibition_rules: kafka_cluster_unreachable (and the AWS lane's msk_cluster_not_active, same
--   cluster) inhibit the other kafka and msk alerts of the same kafka_cluster (docs/27 section 2.3).
--
-- Personal data: none collected. Topic and consumer group names may be business names; they are
-- not masked and the include/exclude filters leave them out (02 data classification).

SET search_path TO argos, public;

CREATE TABLE IF NOT EXISTS argos.kafka_clusters (
  id                   UUID          PRIMARY KEY,
  name                 VARCHAR(64)   NOT NULL CHECK (char_length(name) BETWEEN 1 AND 64),
  env                  VARCHAR(64),
  bootstrap_servers    JSONB         NOT NULL
                       CHECK (jsonb_typeof(bootstrap_servers) = 'array'
                              AND jsonb_array_length(bootstrap_servers) BETWEEN 1 AND 10),
  security_protocol    VARCHAR(16)   NOT NULL
                       CHECK (security_protocol IN ('plaintext', 'ssl', 'sasl_plaintext', 'sasl_ssl')),
  sasl_mechanism       VARCHAR(16)
                       CHECK (sasl_mechanism IN ('scram_sha_512', 'scram_sha_256', 'plain', 'aws_msk_iam')),
  username             VARCHAR(256),
  password_enc         BYTEA,
  ca_bundle            TEXT          CHECK (octet_length(ca_bundle) <= 1048576),
  tls_verify_hostname  BOOLEAN       NOT NULL DEFAULT TRUE,
  msk_cluster_arn      VARCHAR(256),
  aws_role_arn         VARCHAR(2048) CHECK (char_length(aws_role_arn) BETWEEN 20 AND 2048),
  interval_seconds     INT           NOT NULL DEFAULT 30 CHECK (interval_seconds BETWEEN 15 AND 300),
  group_include        VARCHAR(256),
  group_exclude        VARCHAR(256),
  topic_include        VARCHAR(256),
  topic_exclude        VARCHAR(256),
  watched_topics       JSONB         NOT NULL DEFAULT '[]'::jsonb
                       CHECK (jsonb_typeof(watched_topics) = 'array'
                              AND jsonb_array_length(watched_topics) <= 50),
  stall_window_seconds INT           NOT NULL DEFAULT 300
                       CHECK (stall_window_seconds BETWEEN 60 AND 3600),
  expected_brokers     INT           CHECK (expected_brokers BETWEEN 1 AND 1000),
  enabled              BOOLEAN       NOT NULL DEFAULT TRUE,
  entity_id            BIGINT,
  kafka_cluster_id     VARCHAR(64),
  seen_brokers         JSONB         NOT NULL DEFAULT '{}'::jsonb
                       CHECK (jsonb_typeof(seen_brokers) = 'object'),
  created_by           UUID          REFERENCES argos.users(id) ON DELETE SET NULL,
  updated_by           UUID          REFERENCES argos.users(id) ON DELETE SET NULL,
  created_at           TIMESTAMPTZ   NOT NULL DEFAULT now(),
  updated_at           TIMESTAMPTZ   NOT NULL DEFAULT now(),
  CHECK ((security_protocol IN ('sasl_plaintext', 'sasl_ssl')) = (sasl_mechanism IS NOT NULL)),
  CHECK (sasl_mechanism <> 'aws_msk_iam' OR security_protocol = 'sasl_ssl'),
  CHECK ((sasl_mechanism IN ('scram_sha_512', 'scram_sha_256', 'plain')) = (username IS NOT NULL)),
  CHECK (password_enc IS NULL OR username IS NOT NULL),
  CHECK (aws_role_arn IS NULL OR sasl_mechanism = 'aws_msk_iam'),
  CHECK (ca_bundle IS NULL OR security_protocol IN ('ssl', 'sasl_ssl'))
);

CREATE UNIQUE INDEX IF NOT EXISTS ux_kafka_clusters_name ON argos.kafka_clusters (lower(name));

GRANT SELECT, INSERT, UPDATE, DELETE ON argos.kafka_clusters TO argos_app;
GRANT SELECT ON argos.kafka_clusters TO argos_backup;

CREATE TABLE IF NOT EXISTS argos.kafka_cluster_teams (
  cluster_id  UUID  NOT NULL REFERENCES argos.kafka_clusters(id) ON DELETE CASCADE,
  team_id     UUID  NOT NULL REFERENCES argos.teams(id) ON DELETE CASCADE,
  PRIMARY KEY (cluster_id, team_id)
);

GRANT SELECT, INSERT, UPDATE, DELETE ON argos.kafka_cluster_teams TO argos_app;
GRANT SELECT ON argos.kafka_cluster_teams TO argos_backup;

INSERT INTO argos.inhibition_rules (id, name, enabled, spec) VALUES
  ('6b61666b-0000-4000-8000-000000000001',
   'Kafka cluster unreachable inhibits its other Kafka and MSK alerts', TRUE,
   '{"name": "Kafka cluster unreachable inhibits its other Kafka and MSK alerts", "enabled": true,
     "source": [{"label": "infra", "op": "=", "value": "kafka_cluster_unreachable"}],
     "target": [{"label": "infra", "op": "in", "values": ["kafka_broker_down",
       "kafka_no_controller", "kafka_offline_partitions", "kafka_under_replicated",
       "kafka_under_min_isr", "kafka_consumer_lag", "kafka_consumer_stalled",
       "kafka_consumer_no_members", "kafka_topic_inflow_stopped", "msk_no_active_controller",
       "msk_offline_partitions", "msk_under_replicated", "msk_under_min_isr", "msk_disk_used",
       "msk_cpu", "msk_consumer_lag", "msk_inflow_stopped"]}],
     "equal": ["kafka_cluster"]}'::jsonb)
ON CONFLICT (id) DO NOTHING;
