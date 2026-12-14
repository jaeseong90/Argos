/* SPDX-License-Identifier: Apache-2.0 */

/**
 * The Kafka views (docs/27 section 4, ADR-0011 C-335): the visible Kafka and MSK clusters with
 * their sources ({@code admin_client}, {@code cloudwatch}), one cluster's brokers, topics and
 * consumer groups, and one consumer group's lag per topic.
 *
 * <p>Owner: INFRA-KAFKA lane.
 */
package io.argos.server.api.kafka;
