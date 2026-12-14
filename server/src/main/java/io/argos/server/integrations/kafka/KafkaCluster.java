/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.integrations.kafka;

import java.time.Instant;
import java.util.Map;
import java.util.Objects;
import java.util.TreeMap;
import java.util.UUID;
import org.jspecify.annotations.Nullable;

/**
 * One registered Kafka cluster as stored ({@code kafka_clusters}, PG V048): the settings, the
 * envelope of the SASL password (never plaintext), what the runner learnt and keeps across restarts
 * (the cluster entity, the Kafka cluster id and the brokers seen in the last 24 hours), and who
 * changed it when.
 *
 * @param id the row id (the AAD row id of the password envelope)
 * @param settings the administrator's settings
 * @param passwordEnvelope the envelope of the SASL password, or null
 * @param entityId the {@code kafka_cluster} entity, or null before the first successful poll of a
 *     cluster without an MSK ARN
 * @param kafkaClusterId the Kafka cluster id ({@code cluster.id}) last seen, or null
 * @param seenBrokers broker id to the last time it was in the metadata (the last 24 hours)
 * @param createdAt when it was registered
 * @param createdBy who registered it, or null
 * @param updatedAt when its settings last changed
 * @param updatedBy who changed them, or null
 */
public record KafkaCluster(
    UUID id,
    KafkaSettings settings,
    @Nullable String passwordEnvelope,
    @Nullable Long entityId,
    @Nullable String kafkaClusterId,
    Map<Integer, Instant> seenBrokers,
    Instant createdAt,
    @Nullable UUID createdBy,
    Instant updatedAt,
    @Nullable UUID updatedBy) {

  /** Copies the broker map in id order. */
  public KafkaCluster {
    Objects.requireNonNull(id, "id");
    Objects.requireNonNull(settings, "settings");
    seenBrokers = Map.copyOf(new TreeMap<>(seenBrokers));
  }

  /** Whether a password is stored. */
  public boolean passwordSet() {
    return passwordEnvelope != null && !passwordEnvelope.isEmpty();
  }

  /** Whether the runner polls it. */
  public boolean active() {
    return settings.enabled();
  }

  /** Never the envelope. */
  @Override
  public String toString() {
    return "KafkaCluster[" + id + ", " + settings.name() + "]";
  }
}
