/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.integrations.kafka;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import org.jspecify.annotations.Nullable;

/** Where the Kafka runner reads its clusters and keeps what it learnt across restarts. */
public interface KafkaSource {

  /** Every registered cluster (enabled or not). */
  List<KafkaCluster> clusters();

  /**
   * The SASL password of a cluster (opened from its envelope), or null when it has none.
   *
   * @throws KafkaFailure {@code secret_unavailable} when the stored password cannot be opened
   */
  @Nullable String password(KafkaCluster cluster);

  /**
   * Stores what a successful poll learnt (best effort; the source writes only what changed): the
   * cluster entity (with the cluster's teams assigned to it), the Kafka cluster id and the brokers
   * seen in the last 24 hours.
   */
  void learned(
      KafkaCluster cluster,
      long entityId,
      @Nullable String kafkaClusterId,
      Map<Integer, Instant> seenBrokers);
}
