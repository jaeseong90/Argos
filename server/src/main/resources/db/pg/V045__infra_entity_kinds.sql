-- SPDX-License-Identifier: Apache-2.0
--
-- Argos PostgreSQL schema V045: entity kinds of Kafka monitoring (ADR-0011 C-333, docs/27 section
-- 2.1). Rules of V001 apply: never edited once released, explicit grants for every new table.
--
-- Entity catalog (V028, V034): the kinds kafka_cluster, kafka_broker and kafka_consumer_group.
-- Hosts of the host agent and of AWS EC2 use the existing kind host. kafka_consumer_group is 20
-- characters: the kind columns are 32 since V034. No new relation (member_of and runs_on exist).
--
-- No new table and no personal data.

SET search_path TO argos, public;

ALTER TABLE argos.entities DROP CONSTRAINT IF EXISTS entities_kind_check;
ALTER TABLE argos.entities ADD CONSTRAINT entities_kind_check
  CHECK (kind IN ('service', 'instance', 'host', 'database', 'network_device', 'network_interface',
                  'kafka_cluster', 'kafka_broker', 'kafka_consumer_group'));

ALTER TABLE argos.entity_aliases DROP CONSTRAINT IF EXISTS entity_aliases_kind_check;
ALTER TABLE argos.entity_aliases ADD CONSTRAINT entity_aliases_kind_check
  CHECK (kind IN ('service', 'instance', 'host', 'database', 'network_device', 'network_interface',
                  'kafka_cluster', 'kafka_broker', 'kafka_consumer_group'));

ALTER TABLE argos.metric_series DROP CONSTRAINT IF EXISTS metric_series_entity_kind_check;
ALTER TABLE argos.metric_series ADD CONSTRAINT metric_series_entity_kind_check
  CHECK (entity_kind IN ('service', 'instance', 'host', 'database', 'network_device',
                         'network_interface', 'kafka_cluster', 'kafka_broker',
                         'kafka_consumer_group'));
