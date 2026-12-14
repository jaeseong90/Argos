/* SPDX-License-Identifier: Apache-2.0 */

/**
 * The server side of the Kafka integration (docs/27 section 3.2, ADR-0011 C-335): the Spring wiring
 * of {@link io.argos.server.integrations.kafka.KafkaRunner}, the PostgreSQL source of the
 * registered clusters, the password vault and the administration service. The Kafka client itself
 * lives in {@code client}, the only package that imports {@code org.apache.kafka} (SEC-140).
 */
package io.argos.server.integrations.embedded.kafka;
