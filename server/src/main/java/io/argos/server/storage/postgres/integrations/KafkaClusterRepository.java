/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.storage.postgres.integrations;

import io.argos.server.integrations.CaBundle;
import io.argos.server.integrations.kafka.KafkaCluster;
import io.argos.server.integrations.kafka.KafkaSettings;
import io.argos.server.integrations.kafka.KafkaSettings.SaslMechanism;
import io.argos.server.integrations.kafka.KafkaSettings.Security;
import io.argos.server.integrations.kafka.KafkaSettings.WatchedTopic;
import io.argos.server.secrets.SecretField;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;
import java.util.UUID;
import javax.sql.DataSource;
import org.jspecify.annotations.Nullable;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

/**
 * {@code kafka_clusters} and {@code kafka_cluster_teams} (V048; docs/27 section 3.2.1, ADR-0011
 * C-335). The SASL password arrives and leaves as an envelope string ({@link
 * SecretField#KAFKA_PASSWORD}); this class never sees plaintext.
 */
@Repository
public class KafkaClusterRepository {

  /** Seconds a statement may take. */
  static final int QUERY_TIMEOUT_SECONDS = 10;

  private static final JsonMapper JSON = JsonMapper.builder().build();

  private static final String COLUMNS =
      "c.id, c.name, c.env, c.bootstrap_servers::text AS bootstrap_servers, c.security_protocol,"
          + " c.sasl_mechanism, c.username, c.password_enc, c.ca_bundle, c.tls_verify_hostname,"
          + " c.msk_cluster_arn, c.aws_role_arn, c.interval_seconds, c.group_include,"
          + " c.group_exclude, c.topic_include, c.topic_exclude,"
          + " c.watched_topics::text AS watched_topics, c.stall_window_seconds,"
          + " c.expected_brokers, c.enabled, c.entity_id, c.kafka_cluster_id,"
          + " c.seen_brokers::text AS seen_brokers, c.created_by, c.updated_by, c.created_at,"
          + " c.updated_at, cu.username AS created_by_name, uu.username AS updated_by_name,"
          + " ARRAY(SELECT t.team_id FROM argos.kafka_cluster_teams t WHERE t.cluster_id = c.id"
          + " ORDER BY t.team_id) AS team_ids";

  private static final String FROM =
      " FROM argos.kafka_clusters c LEFT JOIN argos.users cu ON cu.id = c.created_by"
          + " LEFT JOIN argos.users uu ON uu.id = c.updated_by";

  /**
   * A stored cluster with the names of the users that created and last changed it.
   *
   * @param cluster the cluster
   * @param createdByName the creator's user name, or null
   * @param updatedByName the last editor's user name, or null
   */
  public record Row(
      KafkaCluster cluster, @Nullable String createdByName, @Nullable String updatedByName) {}

  /** The name exists (without case). */
  public static final class NameConflict extends RuntimeException {
    private static final long serialVersionUID = 1L;

    NameConflict() {
      super("name", null, false, false);
    }
  }

  private final JdbcTemplate jdbc;
  private final TransactionTemplate tx;

  public KafkaClusterRepository(DataSource dataSource) {
    JdbcTemplate t = new JdbcTemplate(dataSource);
    t.setQueryTimeout(QUERY_TIMEOUT_SECONDS);
    this.jdbc = t;
    TransactionTemplate template =
        new TransactionTemplate(new DataSourceTransactionManager(dataSource));
    template.setTimeout(QUERY_TIMEOUT_SECONDS * 2);
    this.tx = template;
  }

  /** Every cluster, by name. */
  public List<Row> list(int limit) {
    return jdbc.query(
        "SELECT " + COLUMNS + FROM + " ORDER BY lower(c.name), c.id LIMIT ?",
        KafkaClusterRepository::map,
        limit);
  }

  /** The number of clusters. */
  public int count() {
    Integer n = jdbc.queryForObject("SELECT count(*) FROM argos.kafka_clusters", Integer.class);
    return n == null ? 0 : n;
  }

  /** One cluster. */
  public Optional<Row> find(UUID id) {
    return jdbc
        .query("SELECT " + COLUMNS + FROM + " WHERE c.id = ?", KafkaClusterRepository::map, id)
        .stream()
        .findFirst();
  }

  /**
   * Inserts a cluster with its teams.
   *
   * @throws NameConflict when the name exists
   */
  public void insert(
      UUID id,
      KafkaSettings s,
      @Nullable String passwordEnvelope,
      @Nullable UUID userId,
      Instant now) {
    try {
      tx.executeWithoutResult(
          status -> {
            jdbc.update(
                "INSERT INTO argos.kafka_clusters (id, name, env, bootstrap_servers,"
                    + " security_protocol, sasl_mechanism, username, password_enc, ca_bundle,"
                    + " tls_verify_hostname, msk_cluster_arn, aws_role_arn, interval_seconds,"
                    + " group_include, group_exclude, topic_include, topic_exclude, watched_topics,"
                    + " stall_window_seconds, expected_brokers, enabled, created_by, updated_by,"
                    + " created_at, updated_at) VALUES (?, ?, ?, CAST(? AS jsonb), ?, ?, ?, ?, ?,"
                    + " ?, ?, ?, ?, ?, ?, ?, ?, CAST(? AS jsonb), ?, ?, ?,"
                    + " (SELECT u.id FROM argos.users u WHERE u.id = ?),"
                    + " (SELECT u.id FROM argos.users u WHERE u.id = ?), ?, ?)",
                id,
                s.name(),
                s.env(),
                bootstrapJson(s.bootstrapServers()),
                s.security().key(),
                s.saslMechanism() == null ? null : s.saslMechanism().key(),
                s.username(),
                passwordEnvelope == null ? null : SecretField.stored(passwordEnvelope),
                s.caBundle() == null ? null : s.caBundle().pem(),
                s.verifyHostname(),
                s.mskClusterArn(),
                s.awsRoleArn(),
                s.intervalSeconds(),
                s.groupInclude(),
                s.groupExclude(),
                s.topicInclude(),
                s.topicExclude(),
                watchedJson(s.watchedTopics()),
                s.stallWindowSeconds(),
                s.expectedBrokers(),
                s.enabled(),
                userId,
                userId,
                Timestamp.from(now),
                Timestamp.from(now));
            replaceTeams(id, s.teamIds());
          });
    } catch (DuplicateKeyException e) {
      throw new NameConflict();
    }
  }

  /**
   * Replaces a cluster's settings and teams. The password: {@code keepPassword} keeps the stored
   * envelope, otherwise {@code passwordEnvelope} replaces it (null clears it). The learned entity,
   * Kafka cluster id and broker memory are cleared when the destination changed ({@code
   * forgetLearned}).
   *
   * @return whether the cluster exists
   * @throws NameConflict when another cluster has the name
   */
  public boolean update(
      UUID id,
      KafkaSettings s,
      boolean keepPassword,
      @Nullable String passwordEnvelope,
      boolean forgetLearned,
      @Nullable UUID userId,
      Instant now) {
    try {
      Boolean found =
          tx.execute(
              status -> {
                int n =
                    jdbc.update(
                        "UPDATE argos.kafka_clusters SET name = ?, env = ?,"
                            + " bootstrap_servers = CAST(? AS jsonb), security_protocol = ?,"
                            + " sasl_mechanism = ?, username = ?,"
                            + " password_enc = CASE WHEN ? THEN password_enc ELSE ? END,"
                            + " ca_bundle = ?, tls_verify_hostname = ?, msk_cluster_arn = ?,"
                            + " aws_role_arn = ?, interval_seconds = ?, group_include = ?,"
                            + " group_exclude = ?, topic_include = ?, topic_exclude = ?,"
                            + " watched_topics = CAST(? AS jsonb), stall_window_seconds = ?,"
                            + " expected_brokers = ?, enabled = ?,"
                            + " entity_id = CASE WHEN ? THEN NULL ELSE entity_id END,"
                            + " kafka_cluster_id = CASE WHEN ? THEN NULL ELSE kafka_cluster_id END,"
                            + " seen_brokers = CASE WHEN ? THEN '{}'::jsonb ELSE seen_brokers END,"
                            + " updated_by = (SELECT u.id FROM argos.users u WHERE u.id = ?),"
                            + " updated_at = ? WHERE id = ?",
                        s.name(),
                        s.env(),
                        bootstrapJson(s.bootstrapServers()),
                        s.security().key(),
                        s.saslMechanism() == null ? null : s.saslMechanism().key(),
                        s.username(),
                        keepPassword,
                        passwordEnvelope == null ? null : SecretField.stored(passwordEnvelope),
                        s.caBundle() == null ? null : s.caBundle().pem(),
                        s.verifyHostname(),
                        s.mskClusterArn(),
                        s.awsRoleArn(),
                        s.intervalSeconds(),
                        s.groupInclude(),
                        s.groupExclude(),
                        s.topicInclude(),
                        s.topicExclude(),
                        watchedJson(s.watchedTopics()),
                        s.stallWindowSeconds(),
                        s.expectedBrokers(),
                        s.enabled(),
                        forgetLearned,
                        forgetLearned,
                        forgetLearned,
                        userId,
                        Timestamp.from(now),
                        id);
                if (n == 0) {
                  return false;
                }
                replaceTeams(id, s.teamIds());
                return true;
              });
      return Boolean.TRUE.equals(found);
    } catch (DuplicateKeyException e) {
      throw new NameConflict();
    }
  }

  /** Deletes a cluster (its encrypted password and team rows go with it). */
  public boolean delete(UUID id) {
    return jdbc.update("DELETE FROM argos.kafka_clusters WHERE id = ?", id) > 0;
  }

  /**
   * Stores what the runner learned: the cluster entity, the Kafka cluster id and the brokers seen
   * in the last 24 hours. Writes only when something changed.
   *
   * @return whether the row changed
   */
  public boolean learned(
      UUID id, long entityId, @Nullable String kafkaClusterId, Map<Integer, Instant> seenBrokers) {
    String brokers = brokersJson(seenBrokers);
    return jdbc.update(
            "UPDATE argos.kafka_clusters SET entity_id = ?, kafka_cluster_id = ?,"
                + " seen_brokers = CAST(? AS jsonb) WHERE id = ? AND (entity_id IS DISTINCT FROM ?"
                + " OR kafka_cluster_id IS DISTINCT FROM ? OR seen_brokers <> CAST(? AS jsonb))",
            entityId,
            cut(kafkaClusterId, 64),
            brokers,
            id,
            entityId,
            cut(kafkaClusterId, 64),
            brokers)
        > 0;
  }

  private void replaceTeams(UUID id, Set<UUID> teamIds) {
    jdbc.update("DELETE FROM argos.kafka_cluster_teams WHERE cluster_id = ?", id);
    for (UUID team : teamIds) {
      jdbc.update(
          "INSERT INTO argos.kafka_cluster_teams (cluster_id, team_id) VALUES (?, ?)", id, team);
    }
  }

  static Row map(ResultSet rs, int n) throws SQLException {
    Security security = Security.of(rs.getString("security_protocol"));
    if (security == null) {
      throw new SQLException("unknown security_protocol in kafka_clusters");
    }
    String caText = rs.getString("ca_bundle");
    CaBundle ca = caText == null ? null : CaBundle.parse(caText);
    Set<UUID> teams = new HashSet<>();
    java.sql.Array array = rs.getArray("team_ids");
    if (array != null) {
      for (Object o : (Object[]) array.getArray()) {
        if (o instanceof UUID u) {
          teams.add(u);
        }
      }
    }
    Integer expected = (Integer) rs.getObject("expected_brokers");
    KafkaSettings settings =
        new KafkaSettings(
            rs.getString("name"),
            rs.getString("env"),
            bootstrap(rs.getString("bootstrap_servers")),
            security,
            SaslMechanism.of(rs.getString("sasl_mechanism")),
            rs.getString("username"),
            ca,
            rs.getBoolean("tls_verify_hostname"),
            rs.getString("msk_cluster_arn"),
            rs.getString("aws_role_arn"),
            rs.getInt("interval_seconds"),
            rs.getString("group_include"),
            rs.getString("group_exclude"),
            rs.getString("topic_include"),
            rs.getString("topic_exclude"),
            watched(rs.getString("watched_topics")),
            rs.getInt("stall_window_seconds"),
            expected,
            rs.getBoolean("enabled"),
            teams);
    Long entityId = (Long) rs.getObject("entity_id");
    KafkaCluster cluster =
        new KafkaCluster(
            rs.getObject("id", UUID.class),
            settings,
            SecretField.envelope(rs.getBytes("password_enc")),
            entityId,
            rs.getString("kafka_cluster_id"),
            brokers(rs.getString("seen_brokers")),
            rs.getTimestamp("created_at").toInstant(),
            rs.getObject("created_by", UUID.class),
            rs.getTimestamp("updated_at").toInstant(),
            rs.getObject("updated_by", UUID.class));
    return new Row(cluster, rs.getString("created_by_name"), rs.getString("updated_by_name"));
  }

  static String bootstrapJson(List<String> servers) {
    ArrayNode a = JSON.createArrayNode();
    servers.forEach(a::add);
    return a.toString();
  }

  static List<String> bootstrap(@Nullable String json) {
    List<String> out = new ArrayList<>();
    JsonNode root = parse(json);
    if (root != null && root.isArray()) {
      for (JsonNode n : root) {
        if (n.isString()) {
          out.add(n.asString());
        }
      }
    }
    return out;
  }

  static String watchedJson(List<WatchedTopic> watched) {
    ArrayNode a = JSON.createArrayNode();
    for (WatchedTopic w : watched) {
      ObjectNode o = a.addObject();
      o.put("pattern", w.pattern());
      o.put("regex", w.regex());
      o.put("max_idle_seconds", w.maxIdleSeconds());
    }
    return a.toString();
  }

  static List<WatchedTopic> watched(@Nullable String json) {
    List<WatchedTopic> out = new ArrayList<>();
    JsonNode root = parse(json);
    if (root != null && root.isArray()) {
      for (JsonNode n : root) {
        JsonNode pattern = n.path("pattern");
        if (!pattern.isString() || pattern.asString().isEmpty()) {
          continue;
        }
        out.add(
            new WatchedTopic(
                pattern.asString(),
                n.path("regex").asBoolean(false),
                n.path("max_idle_seconds").asInt(600)));
      }
    }
    return out;
  }

  static String brokersJson(Map<Integer, Instant> seen) {
    ObjectNode o = JSON.createObjectNode();
    new TreeMap<>(seen).forEach((id, at) -> o.put(Integer.toString(id), at.getEpochSecond()));
    return o.toString();
  }

  static Map<Integer, Instant> brokers(@Nullable String json) {
    Map<Integer, Instant> out = new HashMap<>();
    JsonNode root = parse(json);
    if (root != null && root.isObject()) {
      for (Map.Entry<String, JsonNode> e : root.properties()) {
        try {
          int id = Integer.parseInt(e.getKey());
          if (e.getValue().isIntegralNumber()) {
            out.put(id, Instant.ofEpochSecond(e.getValue().asLong()));
          }
        } catch (NumberFormatException ignored) {
          // Written by learned(); anything else is left out.
        }
      }
    }
    return out;
  }

  private static @Nullable JsonNode parse(@Nullable String json) {
    if (json == null || json.isBlank()) {
      return null;
    }
    try {
      return JSON.readTree(json);
    } catch (RuntimeException e) {
      return null;
    }
  }

  private static @Nullable String cut(@Nullable String s, int max) {
    return s == null || s.length() <= max ? s : s.substring(0, max);
  }
}
