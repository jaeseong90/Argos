/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.integrations.kafka;

import java.util.List;
import org.jspecify.annotations.Nullable;

/** Opens the read-only Admin view of a cluster ({@link KafkaAdmin}). */
public interface KafkaAdminFactory {

  /**
   * How to reach and sign in to a cluster. {@link #toString()} never shows the password.
   *
   * @param clientId the Kafka client id the brokers log ({@code argos-monitor-...})
   * @param bootstrapServers {@code host:port} entries
   * @param security the transport
   * @param saslMechanism the SASL mechanism, or null
   * @param username the SASL user of SCRAM and PLAIN, else null
   * @param password the SASL password of SCRAM and PLAIN (plaintext, in memory only), else null
   * @param caPem the PEM certificates TLS trusts instead of the JDK's, or null
   * @param verifyHostname whether TLS checks the broker host names
   * @param awsRoleArn the IAM role {@code AWS_MSK_IAM} assumes, or null
   * @param awsRegion the AWS region of the cluster (STS of that region), or null
   */
  record Connection(
      String clientId,
      List<String> bootstrapServers,
      KafkaSettings.Security security,
      KafkaSettings.@Nullable SaslMechanism saslMechanism,
      @Nullable String username,
      @Nullable String password,
      @Nullable String caPem,
      boolean verifyHostname,
      @Nullable String awsRoleArn,
      @Nullable String awsRegion) {

    /** Copies the list. */
    public Connection {
      bootstrapServers = List.copyOf(bootstrapServers);
    }

    @Override
    public String toString() {
      return "Connection[servers="
          + bootstrapServers
          + ", security="
          + security.key()
          + ", sasl="
          + (saslMechanism == null ? "none" : saslMechanism.key())
          + ", password="
          + (password == null ? "none" : "****")
          + "]";
    }
  }

  /**
   * The Admin view of a cluster. Nothing is sent until the first call.
   *
   * @throws KafkaFailure {@code kafka_configuration} when the settings cannot be used
   */
  KafkaAdmin open(Connection connection);
}
