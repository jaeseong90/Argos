/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.integrations.embedded.kafka;

import io.argos.server.entity.EntityAdministration;
import io.argos.server.integrations.kafka.KafkaCluster;
import io.argos.server.integrations.kafka.KafkaFailure;
import io.argos.server.integrations.kafka.KafkaReasons;
import io.argos.server.integrations.kafka.KafkaRules;
import io.argos.server.integrations.kafka.KafkaSource;
import io.argos.server.secrets.SecretUnavailableException;
import io.argos.server.storage.postgres.integrations.KafkaClusterRepository;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Component;

/**
 * The Kafka runner's view of PostgreSQL: {@code kafka_clusters} (V048), the password opened through
 * {@link KafkaVault}, and what the runner learned written back (the cluster entity, the Kafka
 * cluster id, the brokers seen in the last 24 hours). The cluster's teams are copied to the cluster
 * entity once it is known; its brokers and consumer groups follow the cluster's visibility.
 */
@Component
public class PostgresKafkaSource implements KafkaSource {

  private static final Logger LOG = LoggerFactory.getLogger(PostgresKafkaSource.class);

  private final KafkaClusterRepository repository;
  private final KafkaVault vault;
  private final ObjectProvider<EntityAdministration> entities;

  /** The entity and teams last copied per cluster (to write only changes). */
  private final Map<UUID, Applied> applied = new ConcurrentHashMap<>();

  private record Applied(long entityId, Set<UUID> teams) {}

  public PostgresKafkaSource(
      KafkaClusterRepository repository,
      KafkaVault vault,
      ObjectProvider<EntityAdministration> entities) {
    this.repository = repository;
    this.vault = vault;
    this.entities = entities;
  }

  @Override
  public List<KafkaCluster> clusters() {
    return repository.list(KafkaRules.MAX_CLUSTERS + 1).stream()
        .map(KafkaClusterRepository.Row::cluster)
        .toList();
  }

  @Override
  public @Nullable String password(KafkaCluster cluster) {
    if (!cluster.settings().needsPassword()) {
      return null;
    }
    String envelope = cluster.passwordEnvelope();
    if (envelope == null || envelope.isEmpty()) {
      throw new KafkaFailure(KafkaReasons.AUTH_FAILED, "no password stored");
    }
    try {
      return vault.open(cluster.id(), envelope);
    } catch (SecretUnavailableException e) {
      throw new KafkaFailure(KafkaReasons.SECRET_UNAVAILABLE, null);
    }
  }

  @Override
  public void learned(
      KafkaCluster cluster,
      long entityId,
      @Nullable String kafkaClusterId,
      Map<Integer, Instant> seenBrokers) {
    repository.learned(cluster.id(), entityId, kafkaClusterId, seenBrokers);
    Set<UUID> teams = cluster.settings().teamIds();
    Applied next = new Applied(entityId, teams);
    if (Objects.equals(applied.get(cluster.id()), next)) {
      return;
    }
    EntityAdministration admin = entities.getIfAvailable();
    if (admin == null) {
      return;
    }
    try {
      admin.replaceDeviceTeams(entityId, teams, null);
      applied.put(cluster.id(), next);
    } catch (RuntimeException e) {
      // A team deleted since the cluster was saved: the next settings read drops it (ON DELETE
      // CASCADE), so this is tried again then.
      LOG.debug("Copying the teams of a Kafka cluster failed: {}", e.getClass().getSimpleName());
    }
  }

  /** Forgets what was copied for a cluster (its settings changed or it was deleted). */
  void forget(UUID clusterId) {
    applied.remove(clusterId);
  }
}
