/* SPDX-License-Identifier: Apache-2.0 */

/**
 * The {@code kafka-clients} implementation of {@link
 * io.argos.server.integrations.kafka.KafkaAdmin}: the only package that imports {@code
 * org.apache.kafka} (ArchUnit, SEC-140). It creates Admin clients only (never a consumer, producer,
 * share consumer or streams client) and calls only the read Admin calls the rule lists (describe
 * cluster, topics, groups and configurations, list topics, groups and offsets, close). The AWS MSK
 * IAM sign-in module is named by class in the client configuration.
 */
package io.argos.server.integrations.embedded.kafka.client;
