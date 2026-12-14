/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.integrations.kafka;

import io.argos.server.integrations.CaBundle;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Pattern;
import org.jspecify.annotations.Nullable;

/**
 * What an administrator registers for one Kafka cluster (docs/27 section 3.2.1, {@code
 * kafka_clusters}, PG V048), validated ({@link KafkaRules}). The password is not here: the stored
 * row carries its envelope only ({@link KafkaCluster#passwordEnvelope()}).
 *
 * @param name the display name (also the {@code kafka_cluster} tag of the cluster entity)
 * @param env the environment of the cluster entity, or null
 * @param bootstrapServers {@code host:port} entries (1 to {@value KafkaRules#MAX_BOOTSTRAP})
 * @param security the transport
 * @param saslMechanism the SASL mechanism of {@code sasl_*}, else null
 * @param username the SASL user of SCRAM and PLAIN, else null
 * @param caBundle the CA certificates TLS trusts instead of the JDK's, or null
 * @param verifyHostname whether TLS checks the broker host name (on unless the operator turns it
 *     off)
 * @param mskClusterArn the AWS MSK cluster ARN: the cluster entity's identity (docs/27 section 2.1)
 * @param awsRoleArn the IAM role {@code AWS_MSK_IAM} assumes, or null for the server's default
 *     credentials
 * @param intervalSeconds the poll interval ({@value KafkaRules#MIN_INTERVAL} to {@value
 *     KafkaRules#MAX_INTERVAL})
 * @param groupInclude consumer groups to watch (a regular expression on the group id), or null for
 *     all
 * @param groupExclude consumer groups to leave out, or null
 * @param topicInclude topics to watch, or null for all
 * @param topicExclude topics to leave out, or null
 * @param watchedTopics the inflow watch (docs/27 section 3.2.4)
 * @param stallWindowSeconds how long a partition with lag may keep its committed offset before its
 *     consumer counts as stalled
 * @param expectedBrokers the operator's expected broker count, or null: the brokers seen in the
 *     last 24 hours
 * @param enabled whether the runner polls the cluster
 * @param teamIds the teams the cluster entity is assigned to (their members see it)
 */
public record KafkaSettings(
    String name,
    @Nullable String env,
    List<String> bootstrapServers,
    Security security,
    @Nullable SaslMechanism saslMechanism,
    @Nullable String username,
    @Nullable CaBundle caBundle,
    boolean verifyHostname,
    @Nullable String mskClusterArn,
    @Nullable String awsRoleArn,
    int intervalSeconds,
    @Nullable String groupInclude,
    @Nullable String groupExclude,
    @Nullable String topicInclude,
    @Nullable String topicExclude,
    List<WatchedTopic> watchedTopics,
    int stallWindowSeconds,
    @Nullable Integer expectedBrokers,
    boolean enabled,
    Set<UUID> teamIds) {

  /** Copies the lists. */
  public KafkaSettings {
    Objects.requireNonNull(name, "name");
    Objects.requireNonNull(security, "security");
    bootstrapServers = List.copyOf(bootstrapServers);
    watchedTopics = List.copyOf(watchedTopics);
    teamIds = Set.copyOf(teamIds);
  }

  /** Whether the transport uses TLS. */
  public boolean tls() {
    return security == Security.SSL || security == Security.SASL_SSL;
  }

  /** Whether the cluster signs in with AWS IAM ({@code AWS_MSK_IAM}). */
  public boolean awsIam() {
    return saslMechanism == SaslMechanism.AWS_MSK_IAM;
  }

  /** Whether the cluster needs a stored password (SCRAM and PLAIN). */
  public boolean needsPassword() {
    return saslMechanism != null && saslMechanism != SaslMechanism.AWS_MSK_IAM;
  }

  /** The AWS region of the MSK cluster ARN, if any. */
  public Optional<String> awsRegion() {
    if (mskClusterArn == null) {
      return Optional.empty();
    }
    String[] parts = mskClusterArn.split(":", 6);
    return parts.length >= 4 && !parts[3].isEmpty() ? Optional.of(parts[3]) : Optional.empty();
  }

  /**
   * Whether the stored password may be sent with these settings after {@code before}: the same
   * bootstrap servers, mechanism, user, CA bundle and a TLS that is the same or stronger (SEC-141,
   * as SEC-100 (2) for database targets). Otherwise the password must be entered again.
   */
  public boolean sameDestination(KafkaSettings before) {
    String ca = caBundle == null ? null : caBundle.sha256();
    String caBefore = before.caBundle == null ? null : before.caBundle.sha256();
    boolean weaker =
        (before.tls() && !tls()) || (before.tls() && before.verifyHostname && !verifyHostname);
    return bootstrapServers.equals(before.bootstrapServers)
        && saslMechanism == before.saslMechanism
        && Objects.equals(username, before.username)
        && Objects.equals(ca, caBefore)
        && !weaker;
  }

  /** The transport ({@code security.protocol}). */
  public enum Security {
    PLAINTEXT,
    SSL,
    SASL_PLAINTEXT,
    SASL_SSL;

    /** The API name. */
    public String key() {
      return name().toLowerCase(Locale.ROOT);
    }

    /** The value of an API name, or null. */
    public static @Nullable Security of(@Nullable String key) {
      if (key == null) {
        return null;
      }
      for (Security s : values()) {
        if (s.key().equals(key.strip().toLowerCase(Locale.ROOT))) {
          return s;
        }
      }
      return null;
    }
  }

  /** The SASL mechanism ({@code sasl.mechanism}). */
  public enum SaslMechanism {
    SCRAM_SHA_512("scram_sha_512", "SCRAM-SHA-512"),
    SCRAM_SHA_256("scram_sha_256", "SCRAM-SHA-256"),
    PLAIN("plain", "PLAIN"),
    AWS_MSK_IAM("aws_msk_iam", "AWS_MSK_IAM");

    private final String key;
    private final String kafkaName;

    SaslMechanism(String key, String kafkaName) {
      this.key = key;
      this.kafkaName = kafkaName;
    }

    /** The API name. */
    public String key() {
      return key;
    }

    /** The Kafka name. */
    public String kafkaName() {
      return kafkaName;
    }

    /** The value of an API name (or a Kafka name), or null. */
    public static @Nullable SaslMechanism of(@Nullable String key) {
      if (key == null) {
        return null;
      }
      String k = key.strip();
      for (SaslMechanism m : values()) {
        if (m.key.equalsIgnoreCase(k) || m.kafkaName.equalsIgnoreCase(k)) {
          return m;
        }
      }
      return null;
    }
  }

  /**
   * One entry of the inflow watch (docs/27 section 3.2.4).
   *
   * @param pattern a topic name, or a regular expression when {@code regex}
   * @param regex whether {@code pattern} is a regular expression (whole-name match)
   * @param maxIdleSeconds how long the topic may receive nothing before its inflow counts as
   *     stopped
   */
  public record WatchedTopic(String pattern, boolean regex, int maxIdleSeconds) {

    /** Checks the pattern. */
    public WatchedTopic {
      Objects.requireNonNull(pattern, "pattern");
    }

    /** Whether the topic is watched by this entry. */
    public boolean matches(String topic) {
      return regex ? Pattern.compile(pattern).matcher(topic).matches() : pattern.equals(topic);
    }
  }
}
