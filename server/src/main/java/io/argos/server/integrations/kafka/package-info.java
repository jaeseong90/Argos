/* SPDX-License-Identifier: Apache-2.0 */

/**
 * The Kafka integration (docs/27 section 3.2, ADR-0011 C-335): self-run Kafka and AWS MSK clusters
 * seen through the Kafka Admin API only (cluster metadata, topic partitions, end offsets, consumer
 * group offsets and members). The runner ({@link io.argos.server.integrations.kafka.KafkaRunner},
 * threads {@code argos-kafka-*}) polls every registered cluster at its interval, one poll per
 * cluster at a time, at most a few clusters at a time, with the integration runner's backoff.
 *
 * <p>What it writes: the {@code kafka_*} metrics of docs/27 section 2.2 on the {@code
 * kafka_cluster}, {@code kafka_broker} and {@code kafka_consumer_group} entities (section 2.1), the
 * estimated time lag of consumer groups (end offset history, section 3.2.3), the inflow watch of
 * the topics the operator chose (section 3.2.4), and the {@code
 * argos_integration_status{item=kafka}} gauge of the cluster entity.
 *
 * <p>SEC-140: the collector never reads, writes or deletes records and never changes offsets or
 * groups. The calls go through {@link io.argos.server.integrations.kafka.KafkaAdmin}, a read-only
 * interface; its implementation on {@code kafka-clients} is {@code
 * io.argos.server.integrations.embedded.kafka.client}, the only package that imports {@code
 * org.apache.kafka} (ArchUnit, with the allowed Admin calls).
 *
 * <p>Portability boundary (as {@code io.argos.server.integrations.runner}): plain Java 21, no
 * Spring, no Kafka client, no server package other than {@code entity.api} and {@code
 * metricstore.api}.
 */
package io.argos.server.integrations.kafka;
