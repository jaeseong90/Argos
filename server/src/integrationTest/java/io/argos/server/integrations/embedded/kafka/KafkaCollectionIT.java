/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.integrations.embedded.kafka;

import static org.assertj.core.api.Assertions.assertThat;

import io.argos.server.alert.AlertRuleService;
import io.argos.server.alert.engine.AlertEngine;
import io.argos.server.alert.rule.RuleCodec;
import io.argos.server.alert.templates.DefaultTemplates;
import io.argos.server.alert.templates.DefaultTemplates.Template;
import io.argos.server.alert.templates.KafkaTemplates;
import io.argos.server.auth.Role;
import io.argos.server.config.IntegrationLogs;
import io.argos.server.entity.EntitySync;
import io.argos.server.entity.api.EntityAliases;
import io.argos.server.entity.api.EntityIds;
import io.argos.server.entity.api.EntityKind;
import io.argos.server.entity.api.EntityRegistry;
import io.argos.server.entity.api.EntityUpsert;
import io.argos.server.entity.api.RelationKind;
import io.argos.server.integrations.kafka.KafkaRunner;
import io.argos.server.metricstore.api.Aggregation;
import io.argos.server.metricstore.api.MetricKind;
import io.argos.server.metricstore.api.MetricPoint;
import io.argos.server.metricstore.api.MetricQuery;
import io.argos.server.metricstore.api.MetricQueryResult;
import io.argos.server.metricstore.api.MetricQueryService;
import io.argos.server.metricstore.api.MetricSink;
import io.argos.server.testing.ServerTestEnvironment;
import io.argos.server.testing.ServerTestEnvironment.PgAccount;
import io.argos.server.testing.auth.ApiResponse;
import io.argos.server.testing.auth.ApiTestClient;
import io.argos.server.testing.auth.ArgosTestServer;
import io.argos.server.testing.auth.AuditLog;
import io.argos.server.testing.auth.MutableClock;
import io.argos.server.testing.auth.TestUsers;
import io.argos.storage.clickhouse.Account;
import io.argos.storage.clickhouse.ClickHouseHttp;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.security.SecureRandom;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import org.apache.kafka.clients.admin.Admin;
import org.apache.kafka.clients.admin.AdminClientConfig;
import org.apache.kafka.clients.admin.NewTopic;
import org.apache.kafka.clients.consumer.ConsumerConfig;
import org.apache.kafka.clients.consumer.ConsumerRecords;
import org.apache.kafka.clients.consumer.KafkaConsumer;
import org.apache.kafka.clients.consumer.OffsetAndMetadata;
import org.apache.kafka.clients.producer.KafkaProducer;
import org.apache.kafka.clients.producer.ProducerConfig;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.apache.kafka.common.TopicPartition;
import org.apache.kafka.common.serialization.StringDeserializer;
import org.apache.kafka.common.serialization.StringSerializer;
import org.awaitility.Awaitility;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestMethodOrder;
import org.testcontainers.kafka.KafkaContainer;
import org.testcontainers.utility.DockerImageName;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

/**
 * T-SV-625 to T-SV-633 (docs/27 section 3.2, ADR-0011 C-335, SEC-140, SEC-141): the Kafka
 * integration end to end on the real server (PostgreSQL, ClickHouse) against a real single-node
 * Kafka broker (apache/kafka in a container, PLAINTEXT). The test, not the server, produces and
 * consumes: a producer writes to {@code orders}; the group {@code billing} keeps a member that
 * stops committing (stalled), the group {@code audit} commits part and leaves (stopped with lag).
 * The server's runner polls on a test clock (its scheduler is off: {@code
 * argos.integrations.kafka.enabled=false}, {@link KafkaRunner#runDue()} drives it). The admin API
 * (validation, write-only password, audit, test), the views, the metrics in the generic metric
 * store, a template rule firing, the stopped broker ({@code kafka_cluster_up} 0), and no password
 * in a response, an audit row, a column or the server log. A registration at a closed port has its
 * entity from the start ({@code kafka-reg:<uuid>}): only the members of its team see it, it gets
 * {@code kafka_cluster_up} 0 and the unreachable rule fires, and deleting it stops the writes.
 */
@Tag("integration")
@Tag("req:C-335")
@Tag("req:SEC-140")
@Tag("req:SEC-141")
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class KafkaCollectionIT {

  /** apache/kafka:3.9.1 (Apache-2.0, KRaft single node), index digest of 2026-12-04. */
  static final String KAFKA_IMAGE =
      "apache/kafka:3.9.1"
          + "@sha256:4ceccc577f03f51f6af8dbfda55194d0d892f4fa7913ffbded567ce3895622ed";

  static final String ADMIN = "/api/v1/admin/kafka-clusters";
  static final String VIEW = "/api/v1/kafka/clusters";
  static final String TOPIC = "orders";
  static final int PARTITIONS = 3;

  private static final MutableClock CLOCK = new MutableClock();
  private static final SecureRandom RANDOM = new SecureRandom();

  private static KafkaContainer kafka;
  private static String bootstrap;
  private static ServerTestEnvironment env;
  private static ArgosTestServer server;
  private static ApiTestClient admin;
  private static ApiTestClient viewer;
  private static TestUsers users;
  private static String secret;
  private static long logOffset;
  private static String clusterId;
  private static String entityId;
  private static UUID unreachableRule;
  private static String closedId;
  private static String closedEntity;
  private static KafkaProducer<String, String> producer;
  private static KafkaConsumer<String, String> stuck;
  private static Thread stuckPoller;
  private static final AtomicBoolean STOP = new AtomicBoolean();

  @BeforeAll
  static void start() throws Exception {
    IntegrationLogs.ensureLogPath();
    logOffset = IntegrationLogs.offset();
    secret = "kafka-" + HexFormat.of().formatHex(RANDOM.generateSeed(12)) + "\"\\;";
    kafka =
        new KafkaContainer(
                DockerImageName.parse(KAFKA_IMAGE).asCompatibleSubstituteFor("apache/kafka"))
            .withEnv("KAFKA_HEAP_OPTS", "-Xms192m -Xmx192m");
    kafka.start();
    bootstrap = kafka.getBootstrapServers().replaceFirst("^[A-Za-z_]+://", "");
    try (Admin a = Admin.create(Map.of(AdminClientConfig.BOOTSTRAP_SERVERS_CONFIG, bootstrap))) {
      a.createTopics(List.of(new NewTopic(TOPIC, PARTITIONS, (short) 1)))
          .all()
          .get(30, TimeUnit.SECONDS);
    }
    Properties pp = new Properties();
    pp.put(ProducerConfig.BOOTSTRAP_SERVERS_CONFIG, bootstrap);
    pp.put(ProducerConfig.KEY_SERIALIZER_CLASS_CONFIG, StringSerializer.class.getName());
    pp.put(ProducerConfig.VALUE_SERIALIZER_CLASS_CONFIG, StringSerializer.class.getName());
    producer = new KafkaProducer<>(pp);

    env = ServerTestEnvironment.start();
    Map<String, Object> p = new LinkedHashMap<>();
    p.put("argos.ratelimit.api-per-user-per-second", "100000");
    p.put("argos.ratelimit.api-burst-per-user", "100000");
    p.put("argos.integrations.kafka.enabled", "false");
    server = ArgosTestServer.start(env, p, CLOCK.installer());
    users = new TestUsers(env);
    TestUsers.TestUser a = users.create(Role.ADMIN, o -> o.mustChangePassword(false));
    admin = server.client();
    assertThat(admin.login(a.username(), a.password()).status()).isEqualTo(200);
    TestUsers.TestUser v = users.create(Role.VIEWER, o -> o.mustChangePassword(false));
    viewer = server.client();
    assertThat(viewer.login(v.username(), v.password()).status()).isEqualTo(200);
  }

  @AfterAll
  static void stop() throws Exception {
    STOP.set(true);
    try {
      if (stuckPoller != null) {
        stuckPoller.join(10_000);
      }
      String log = IntegrationLogs.since(logOffset);
      assertThat(log).as("server log").doesNotContain(secret);
    } finally {
      if (producer != null) {
        producer.close(Duration.ofSeconds(5));
      }
      if (server != null) {
        server.close();
      }
      if (env != null) {
        env.close();
      }
      if (kafka != null) {
        kafka.stop();
      }
    }
  }

  private static Map<String, Object> plaintext(String name) {
    Map<String, Object> b = new LinkedHashMap<>();
    b.put("name", name);
    b.put("env", "prod");
    b.put("bootstrap_servers", List.of(bootstrap));
    b.put("security_protocol", "plaintext");
    b.put("interval_seconds", 15);
    b.put("stall_window_seconds", 60);
    b.put("watched_topics", List.of(Map.of("topic", TOPIC, "max_idle_seconds", 60)));
    return b;
  }

  private static void produce(int n) throws Exception {
    List<java.util.concurrent.Future<?>> sent = new ArrayList<>();
    for (int i = 0; i < n; i++) {
      sent.add(producer.send(new ProducerRecord<>(TOPIC, "k" + i, "v" + i)));
    }
    producer.flush();
    for (java.util.concurrent.Future<?> f : sent) {
      f.get(30, TimeUnit.SECONDS);
    }
  }

  private static KafkaConsumer<String, String> consumer(String group) {
    Properties cp = new Properties();
    cp.put(ConsumerConfig.BOOTSTRAP_SERVERS_CONFIG, bootstrap);
    cp.put(ConsumerConfig.GROUP_ID_CONFIG, group);
    cp.put(ConsumerConfig.ENABLE_AUTO_COMMIT_CONFIG, "false");
    cp.put(ConsumerConfig.AUTO_OFFSET_RESET_CONFIG, "earliest");
    cp.put(ConsumerConfig.KEY_DESERIALIZER_CLASS_CONFIG, StringDeserializer.class.getName());
    cp.put(ConsumerConfig.VALUE_DESERIALIZER_CLASS_CONFIG, StringDeserializer.class.getName());
    return new KafkaConsumer<>(cp);
  }

  /** Reads every record there is now, committing each poll when {@code commit}. */
  private static int drain(KafkaConsumer<String, String> c, int expected, boolean commit) {
    int read = 0;
    long until = System.nanoTime() + TimeUnit.SECONDS.toNanos(60);
    while (read < expected && System.nanoTime() < until) {
      ConsumerRecords<String, String> r = c.poll(Duration.ofMillis(500));
      read += r.count();
      if (commit && !r.isEmpty()) {
        c.commitSync();
      }
    }
    return read;
  }

  private static KafkaRunner runner() {
    return server.bean(KafkaRunner.class);
  }

  /** One poll of every due cluster at the test clock's now. */
  private static void poll() {
    runner().runDue();
  }

  private static ClickHouseHttp ch() {
    return env.clickHouse(Account.MIGRATOR);
  }

  private static double latest(String entity, String metric) {
    return Double.parseDouble(
        ch().scalar(
                "SELECT argMax(value, ts) FROM argos.metric_point WHERE entity_id = "
                    + entity
                    + " AND name = '"
                    + metric
                    + "'"));
  }

  private static JsonNode group(JsonNode detail, String id) {
    for (JsonNode g : detail.path("groups")) {
      if (g.path("group_id").asString().equals(id)) {
        return g;
      }
    }
    throw new AssertionError("no group " + id + " in " + detail);
  }

  @Test
  @Order(0)
  @DisplayName(
      "T-SV-625a validation and roles: missing bootstrap servers, SASL without a mechanism, a"
          + " password with PLAINTEXT and an IAM role without AWS_MSK_IAM answer 400 with the"
          + " field; viewers may not read or change clusters (403)")
  void validationAndRoles() {
    Map<String, Object> none = plaintext("x");
    none.remove("bootstrap_servers");
    assertThat(admin.post(ADMIN, none).body()).contains("bootstrap_servers");
    Map<String, Object> sasl = plaintext("x");
    sasl.put("security_protocol", "sasl_ssl");
    ApiResponse noMech = admin.post(ADMIN, sasl);
    assertThat(noMech.status()).isEqualTo(400);
    assertThat(noMech.body()).contains("sasl_mechanism");
    Map<String, Object> pw = plaintext("x");
    pw.put("password", "never-stored");
    ApiResponse notApplicable = admin.post(ADMIN, pw);
    assertThat(notApplicable.status()).isEqualTo(400);
    assertThat(notApplicable.body()).contains("password").doesNotContain("never-stored");
    Map<String, Object> role = plaintext("x");
    role.put("aws_role_arn", "arn:aws:iam::123456789012:role/argos");
    assertThat(admin.post(ADMIN, role).status()).isEqualTo(400);
    assertThat(viewer.get(ADMIN).status()).isEqualTo(403);
    assertThat(viewer.post(ADMIN, plaintext("x")).status()).isEqualTo(403);
    assertThat(viewer.post(ADMIN + "/test", Map.of("cluster", plaintext("x"))).status())
        .isEqualTo(403);
  }

  @Test
  @Order(1)
  @DisplayName(
      "T-SV-625b create and test a PLAINTEXT cluster: 201 with health pending, audit"
          + " KAFKA_CLUSTER_CREATED, the dry test and the stored test reach the broker (connect,"
          + " topics, offsets, groups ok, one broker) and are audited")
  void createAndTest() {
    ApiResponse dry = admin.post(ADMIN + "/test", Map.of("cluster", plaintext("orders-kafka")));
    assertThat(dry.status()).as(dry.toString()).isEqualTo(200);
    JsonNode d = dry.json().path("data");
    assertThat(d.path("status").asString()).as(dry.body()).isIn("ok", "warning");
    assertThat(d.path("facts").path("brokers").asString()).isEqualTo("1");
    assertThat(d.path("steps").get(0).path("status").asString()).isEqualTo("ok");

    ApiResponse created = admin.post(ADMIN, plaintext("orders-kafka"));
    assertThat(created.status()).as(created.toString()).isEqualTo(201);
    JsonNode c = created.json().path("data");
    clusterId = c.path("id").asString();
    assertThat(c.path("security_protocol").asString()).isEqualTo("plaintext");
    assertThat(c.path("password_set").asBoolean()).isFalse();
    assertThat(c.path("health").path("state").asString()).isIn("pending", "unknown");
    assertThat(c.path("watched_topics").get(0).path("max_idle_seconds").asInt()).isEqualTo(60);
    assertThat(AuditLog.rows(env, "KAFKA_CLUSTER_CREATED"))
        .anySatisfy(r -> assertThat(r.targetId()).isEqualTo(clusterId));

    ApiResponse stored = admin.post(ADMIN + "/" + clusterId + "/test", null);
    assertThat(stored.status()).as(stored.toString()).isEqualTo(200);
    assertThat(stored.json().path("data").path("status").asString()).isIn("ok", "warning");
    assertThat(AuditLog.rows(env, "KAFKA_CLUSTER_TESTED")).hasSizeGreaterThanOrEqualTo(2);
    assertThat(admin.post(ADMIN, plaintext("ORDERS-kafka")).status()).isEqualTo(409);
  }

  @Test
  @Order(2)
  @DisplayName(
      "T-SV-626 lag, stall, a group stopped with lag and the inflow watch on a real broker: billing"
          + " keeps a member and stops committing (stalled after the 60 s window), audit commits"
          + " part and leaves (inactive with lag), orders stops receiving (idle 60 s, inflow"
          + " stopped); the views and the metric store show it")
  void collection() throws Exception {
    produce(300);
    // billing reads everything and commits, then keeps polling without committing.
    stuck = consumer("billing");
    stuck.subscribe(List.of(TOPIC));
    assertThat(drain(stuck, 300, true)).isEqualTo(300);
    // audit commits 50 records of each partition and leaves.
    try (KafkaConsumer<String, String> audit = consumer("audit")) {
      audit.subscribe(List.of(TOPIC));
      assertThat(drain(audit, 300, false)).isEqualTo(300);
      Map<TopicPartition, OffsetAndMetadata> part = new LinkedHashMap<>();
      for (int i = 0; i < PARTITIONS; i++) {
        part.put(new TopicPartition(TOPIC, i), new OffsetAndMetadata(1));
      }
      audit.commitSync(part);
    }
    stuckPoller =
        new Thread(
            () -> {
              while (!STOP.get()) {
                stuck.poll(Duration.ofMillis(200));
              }
              stuck.close();
            },
            "kafka-it-stuck-consumer");
    stuckPoller.setDaemon(true);
    stuckPoller.start();

    poll();
    JsonNode first = admin.get(ADMIN + "/" + clusterId).json().path("data");
    assertThat(first.path("health").path("state").asString()).as(first.toString()).isEqualTo("ok");
    entityId = first.path("entity_id").asString();
    // The registration is the identity; the learned cluster id is its alias (docs/27 2.1).
    long registration = EntityIds.of(EntityKind.KAFKA_CLUSTER, "kafka-reg:" + clusterId);
    assertThat(entityId).isEqualTo(Long.toUnsignedString(registration));
    String kafkaClusterId = first.path("kafka_cluster_id").asString();
    assertThat(kafkaClusterId).isNotBlank();
    assertThat(
            server
                .bean(EntityAliases.class)
                .resolve(EntityKind.KAFKA_CLUSTER, "kafka:" + kafkaClusterId))
        .isEqualTo(registration);

    produce(60);
    CLOCK.advance(Duration.ofSeconds(30));
    poll();
    CLOCK.advance(Duration.ofSeconds(30));
    poll();
    CLOCK.advance(Duration.ofSeconds(30));
    poll();

    ApiResponse list = admin.get(VIEW);
    assertThat(list.status()).as(list.toString()).isEqualTo(200);
    JsonNode row = null;
    for (JsonNode r : list.json().path("data").path("clusters")) {
      if (r.path("entity_id").asString().equals(entityId)) {
        row = r;
      }
    }
    assertThat(row).as(list.body()).isNotNull();
    assertThat(row.path("name").asString()).isEqualTo("orders-kafka");
    assertThat(row.path("sources").toString()).contains("admin_client");
    assertThat(row.path("state").asString()).isEqualTo("up");
    assertThat(row.path("brokers_up").asInt()).isEqualTo(1);
    assertThat(row.path("brokers_expected").asInt()).isEqualTo(1);
    assertThat(row.path("controller_present").asBoolean()).isTrue();
    assertThat(row.path("groups_stalled").asInt()).isEqualTo(1);
    assertThat(row.path("groups_inactive_with_lag").asInt()).isEqualTo(1);
    assertThat(row.path("topics_inflow_stopped").asInt()).isEqualTo(1);

    ApiResponse detail = admin.get(VIEW + "/" + entityId);
    assertThat(detail.status()).as(detail.toString()).isEqualTo(200);
    JsonNode dd = detail.json().path("data");
    JsonNode orders = null;
    for (JsonNode t : dd.path("topics")) {
      if (t.path("name").asString().equals(TOPIC)) {
        orders = t;
      }
    }
    assertThat(orders).as(dd.toString()).isNotNull();
    assertThat(orders.path("partitions").asInt()).isEqualTo(PARTITIONS);
    assertThat(orders.path("watched").asBoolean()).isTrue();
    assertThat(orders.path("idle_seconds").asDouble()).isGreaterThanOrEqualTo(60.0);
    assertThat(orders.path("inflow_stopped").asBoolean()).isTrue();
    JsonNode billing = group(dd, "billing");
    assertThat(billing.path("members").asInt()).isEqualTo(1);
    assertThat(billing.path("lag").asLong()).isEqualTo(60);
    assertThat(billing.path("stalled").asBoolean()).isTrue();
    assertThat(billing.path("lag_seconds").asDouble()).isGreaterThan(0.0);
    JsonNode audit = group(dd, "audit");
    assertThat(audit.path("members").asInt()).isZero();
    assertThat(audit.path("lag").asLong()).isEqualTo(360 - PARTITIONS);
    assertThat(audit.path("inactive_with_lag").asBoolean()).isTrue();
    assertThat(audit.path("stalled").asBoolean()).isFalse();

    String billingId = billing.path("entity_id").asString();
    ApiResponse g = admin.get(VIEW + "/" + entityId + "/groups/" + billingId);
    assertThat(g.status()).as(g.toString()).isEqualTo(200);
    JsonNode gd = g.json().path("data");
    assertThat(gd.path("cluster_name").asString()).isEqualTo("orders-kafka");
    assertThat(gd.path("topics").get(0).path("topic").asString()).isEqualTo(TOPIC);
    assertThat(gd.path("topics").get(0).path("stalled").asBoolean()).isTrue();
    assertThat(gd.path("topics").get(0).path("lag").asLong()).isEqualTo(60);
    // A group of another cluster, an unknown entity and a malformed id.
    assertThat(admin.get(VIEW + "/" + entityId + "/groups/" + entityId).status()).isEqualTo(404);
    assertThat(admin.get(VIEW + "/0000000000000001").status()).isEqualTo(404);
    assertThat(admin.get(VIEW + "/not-an-id").status()).isEqualTo(400);

    // The metric store: the gauges per entity (the API and ClickHouse both use unsigned decimal).
    String cluster = entityId;
    String billingEntity = billingId;
    String auditEntity = audit.path("entity_id").asString();
    Awaitility.await()
        .atMost(Duration.ofSeconds(60))
        .pollInterval(Duration.ofSeconds(1))
        .until(
            () ->
                ch().scalarLong(
                            "SELECT count() FROM argos.metric_point WHERE entity_id = "
                                + billingEntity
                                + " AND name = 'kafka_consumer_stalled' AND value = 1")
                    > 0);
    assertThat(latest(cluster, "kafka_cluster_up")).isEqualTo(1.0);
    assertThat(latest(cluster, "kafka_brokers")).isEqualTo(1.0);
    assertThat(latest(cluster, "kafka_topic_idle_seconds")).isGreaterThanOrEqualTo(60.0);
    assertThat(latest(cluster, "kafka_topic_inflow_stopped")).isEqualTo(1.0);
    assertThat(latest(auditEntity, "kafka_consumer_inactive_with_lag")).isEqualTo(1.0);
    assertThat(latest(auditEntity, "kafka_consumer_group_members")).isZero();
    assertThat(latest(billingEntity, "kafka_consumer_lag")).isEqualTo(60.0);
    assertThat(
            ch().rows(
                    "SELECT DISTINCT name FROM argos.metric_point WHERE entity_id = "
                        + cluster
                        + " ORDER BY name"))
        .extracting(r -> r.get(0))
        .contains(
            "argos_integration_status",
            "kafka_brokers_expected",
            "kafka_controller_present",
            "kafka_partitions_offline",
            "kafka_partitions_under_replicated",
            "kafka_topic_messages_in");
  }

  @Test
  @Order(3)
  @DisplayName(
      "T-SV-627 the kafka_consumer_no_members template rule fires for the audit group over the"
          + " real metric store")
  void templateRuleFires() throws Exception {
    UUID rule = createRule(KafkaTemplates.CONSUMER_NO_MEMBERS);
    waitQueryable("kafka_consumer_inactive_with_lag", "consumer_group");
    CLOCK.advance(Duration.ofSeconds(31));
    poll();
    server.bean(AlertEngine.class).evaluateNow();
    CLOCK.advance(Duration.ofSeconds(31));
    poll();
    server.bean(AlertEngine.class).evaluateNow();
    List<List<Object>> firing =
        rows(
            "SELECT target_name, severity FROM argos.alert_events WHERE rule_id = ? AND to_state"
                + " = 'FIRING'",
            rule);
    assertThat(firing).as("FIRING events of %s", rule).isNotEmpty();
    assertThat((String) firing.get(0).get(0)).contains("consumer_group=audit");
    assertThat(firing.get(0).get(1)).isEqualTo("critical");
  }

  @Test
  @Order(4)
  @Tag("req:C-341")
  @DisplayName(
      "T-SV-628 the broker stops: the next poll writes kafka_cluster_up 0, the health turns"
          + " critical kafka_unreachable (or timeout), the list shows the cluster down and the"
          + " kafka_cluster_unreachable template rule fires; T-SV-747 the brokers are unknown"
          + " (up null, brokers_up null) with their last_seen kept")
  void brokerStops() throws Exception {
    UUID rule = createRule(KafkaTemplates.CLUSTER_UNREACHABLE);
    unreachableRule = rule;
    JsonNode before = admin.get(VIEW + "/" + entityId).json().path("data").path("brokers").get(0);
    assertThat(before.path("up").asBoolean()).isTrue();
    String seen = before.path("last_seen").asString();
    assertThat(seen).isNotBlank();
    STOP.set(true);
    stuckPoller.join(15_000);
    producer.close(Duration.ofSeconds(5));
    producer = null;
    kafka.stop();
    CLOCK.advance(Duration.ofMinutes(3));
    poll();
    JsonNode c = admin.get(ADMIN + "/" + clusterId).json().path("data");
    assertThat(c.path("health").path("state").asString()).isEqualTo("critical");
    assertThat(c.path("health").path("reason").asString())
        .isIn("kafka_unreachable", "kafka_timeout");
    assertThat(c.path("health").path("hint").asString()).isNotBlank();
    JsonNode row = null;
    for (JsonNode r : admin.get(VIEW).json().path("data").path("clusters")) {
      if (r.path("entity_id").asString().equals(entityId)) {
        row = r;
      }
    }
    assertThat(row).isNotNull();
    assertThat(row.path("state").asString()).isEqualTo("down");
    // T-SV-747 ADR-0011 C-341 (4): the brokers of the last snapshot are unknown, not up.
    assertThat(row.path("brokers_up").isNull()).as(row.toString()).isTrue();
    JsonNode broker = admin.get(VIEW + "/" + entityId).json().path("data").path("brokers").get(0);
    assertThat(broker.path("up").isNull()).as(broker.toString()).isTrue();
    assertThat(broker.path("last_seen").asString()).isEqualTo(seen);
    String cluster = entityId;
    Awaitility.await()
        .atMost(Duration.ofSeconds(60))
        .pollInterval(Duration.ofSeconds(1))
        .until(() -> latest(cluster, "kafka_cluster_up") == 0.0);
    waitQueryable("kafka_cluster_up", "kafka_cluster");
    CLOCK.advance(Duration.ofSeconds(61));
    server.bean(AlertEngine.class).evaluateNow();
    List<List<Object>> firing =
        rows(
            "SELECT target_name FROM argos.alert_events WHERE rule_id = ? AND to_state ="
                + " 'FIRING'",
            rule);
    assertThat(firing).as("FIRING events of %s", rule).isNotEmpty();
    assertThat((String) firing.get(0).get(0)).contains("kafka_cluster=orders-kafka");
  }

  @Test
  @Order(5)
  @DisplayName(
      "T-SV-629 SEC-141 the SCRAM password is write-only: create answers password_set only, the"
          + " column holds an envelope, the test and a poll against a broker that cannot sign in"
          + " fail without it, a change of bootstrap servers needs it again, the audit rows and"
          + " the server log never hold it; delete answers 204 and audits")
  void passwordWriteOnly() throws Exception {
    Map<String, Object> b = new LinkedHashMap<>();
    b.put("name", "scram-kafka");
    b.put("bootstrap_servers", List.of("127.0.0.1:1"));
    b.put("security_protocol", "sasl_plaintext");
    b.put("sasl_mechanism", "scram_sha_512");
    b.put("username", "argos-monitor");
    b.put("password", secret);
    ApiResponse created = admin.post(ADMIN, b);
    assertThat(created.status()).as(created.toString()).isEqualTo(201);
    assertThat(created.body()).doesNotContain(secret);
    JsonNode c = created.json().path("data");
    assertThat(c.path("password_set").asBoolean()).isTrue();
    assertThat(c.has("password")).isFalse();
    String id = c.path("id").asString();
    try (Connection pg = env.connect(PgAccount.APP);
        PreparedStatement ps =
            pg.prepareStatement(
                "SELECT password_enc FROM argos.kafka_clusters WHERE id = ?::uuid")) {
      ps.setString(1, id);
      try (ResultSet rs = ps.executeQuery()) {
        assertThat(rs.next()).isTrue();
        byte[] enc = rs.getBytes(1);
        assertThat(enc).isNotEmpty();
        assertThat(new String(enc, java.nio.charset.StandardCharsets.ISO_8859_1))
            .doesNotContain(secret);
      }
    }
    ApiResponse test = admin.post(ADMIN + "/" + id + "/test", null);
    assertThat(test.status()).isEqualTo(200);
    assertThat(test.json().path("data").path("status").asString()).isEqualTo("failed");
    assertThat(test.body()).doesNotContain(secret);
    poll();
    ApiResponse got = admin.get(ADMIN + "/" + id);
    assertThat(got.body()).doesNotContain(secret);
    assertThat(got.json().path("data").path("health").path("state").asString())
        .isEqualTo("critical");

    Map<String, Object> moved = new LinkedHashMap<>(b);
    moved.remove("password");
    moved.put("bootstrap_servers", List.of("127.0.0.1:2"));
    ApiResponse refused = admin.put(ADMIN + "/" + id, moved);
    assertThat(refused.status()).isEqualTo(400);
    assertThat(refused.body()).contains("password");
    Map<String, Object> renamed = new LinkedHashMap<>(b);
    renamed.remove("password");
    renamed.put("name", "scram-kafka-2");
    ApiResponse kept = admin.put(ADMIN + "/" + id, renamed);
    assertThat(kept.status()).as(kept.toString()).isEqualTo(200);
    assertThat(kept.json().path("data").path("password_set").asBoolean()).isTrue();
    // The rename is audited with the changed fields only; the kept password is a flag, not a value.
    assertThat(AuditLog.rows(env, "KAFKA_CLUSTER_UPDATED"))
        .anySatisfy(
            r -> {
              assertThat(r.targetId()).isEqualTo(id);
              assertThat(r.targetName()).isEqualTo("scram-kafka-2");
              assertThat(r.before()).contains("scram-kafka").doesNotContain("bootstrap");
              assertThat(r.after())
                  .contains("scram-kafka-2")
                  .containsPattern("\"password_changed\":\\s*false")
                  .doesNotContain(secret);
            });

    List<AuditLog.Row> audit = new ArrayList<>(AuditLog.all(env));
    assertThat(audit)
        .filteredOn(r -> r.action().startsWith("KAFKA_CLUSTER_"))
        .isNotEmpty()
        .allSatisfy(
            r -> {
              assertThat(String.valueOf(r.before())).doesNotContain(secret);
              assertThat(String.valueOf(r.after())).doesNotContain(secret);
              assertThat(String.valueOf(r.reason())).doesNotContain(secret);
            });
    assertThat(admin.delete(ADMIN + "/" + id).status()).isEqualTo(204);
    assertThat(admin.get(ADMIN + "/" + id).status()).isEqualTo(404);
    assertThat(AuditLog.rows(env, "KAFKA_CLUSTER_DELETED"))
        .anySatisfy(r -> assertThat(r.targetId()).isEqualTo(id));
  }

  @Test
  @Order(6)
  @DisplayName(
      "T-SV-631 an MSK cluster only the AWS integration found (no Admin API registration): the"
          + " list shows it with source cloudwatch, its state, controller, partitions, topics and"
          + " lag from the aws_msk_* metrics; the detail lists its brokers and groups with"
          + " CloudWatch figures; the group view gives the lag per topic; a viewer sees it too")
  void mskOnly() throws Exception {
    String arn = "arn:aws:kafka:ap-northeast-2:123456789012:cluster/orders-msk/0a1b2c3d-1";
    EntityRegistry reg = server.bean(EntityRegistry.class);
    long cluster =
        reg.upsert(
            new EntityUpsert(
                EntityKind.KAFKA_CLUSTER,
                arn,
                "orders-msk",
                "prod",
                Map.of("msk_cluster_arn", arn),
                "integration"));
    long broker =
        reg.upsert(
            new EntityUpsert(
                EntityKind.KAFKA_BROKER, arn + "/1", "1", "prod", Map.of(), "integration"));
    reg.relate(broker, RelationKind.MEMBER_OF, cluster, "integration");
    long group =
        reg.upsert(
            new EntityUpsert(
                EntityKind.KAFKA_CONSUMER_GROUP,
                arn + "/payments",
                "payments",
                "prod",
                Map.of(),
                "integration"));
    reg.relate(group, RelationKind.MEMBER_OF, cluster, "integration");
    Instant now = CLOCK.instant();
    Map<String, String> topic = Map.of("topic", TOPIC);
    List<MetricPoint> points =
        List.of(
            gauge(cluster, "aws_msk_cluster_active", Map.of(), 1, now),
            gauge(cluster, "aws_msk_active_controller_count", Map.of(), 1, now),
            gauge(cluster, "aws_msk_offline_partitions", Map.of(), 0, now),
            gauge(cluster, "aws_msk_global_topics", Map.of(), 12, now),
            gauge(broker, "aws_msk_cpu_user_percent", Map.of(), 42.5, now),
            gauge(group, "aws_msk_consumer_estimated_max_time_lag_seconds", topic, 95, now),
            gauge(group, "aws_msk_consumer_sum_offset_lag", topic, 1200, now),
            gauge(group, "aws_msk_consumer_max_offset_lag", topic, 700, now));
    assertThat(server.bean(MetricSink.class).write(points).accepted()).isEqualTo(points.size());
    waitQueryable("aws_msk_cluster_active", "kafka_cluster");
    waitQueryable("aws_msk_consumer_sum_offset_lag", "consumer_group");
    waitQueryable("aws_msk_cpu_user_percent", "kafka_broker");

    String id = Long.toUnsignedString(cluster);
    JsonNode row = null;
    for (JsonNode r : viewer.get(VIEW).json().path("data").path("clusters")) {
      if (r.path("entity_id").asString().equals(id)) {
        row = r;
      }
    }
    assertThat(row).as("the viewer list").isNotNull();
    assertThat(row.path("sources").toString())
        .contains("cloudwatch")
        .doesNotContain("admin_client");
    assertThat(row.path("state").asString()).isEqualTo("up");
    assertThat(row.path("msk_cluster_arn").asString()).isEqualTo(arn);
    assertThat(row.path("controller_present").asBoolean()).isTrue();
    assertThat(row.path("partitions_offline").asInt()).isZero();
    assertThat(row.path("topics").asInt()).isEqualTo(12);
    assertThat(row.path("brokers_expected").asInt()).isEqualTo(1);
    assertThat(row.path("consumer_groups").asInt()).isEqualTo(1);
    assertThat(row.path("max_lag_seconds").asDouble()).isEqualTo(95.0);

    JsonNode d = admin.get(VIEW + "/" + id).json().path("data");
    assertThat(d.path("topics")).isEmpty();
    assertThat(d.path("brokers").get(0).path("broker_id").asString()).isEqualTo("1");
    assertThat(d.path("brokers").get(0).path("cpu_user_percent").asDouble()).isEqualTo(42.5);
    JsonNode g = group(d, "payments");
    assertThat(g.path("lag").asLong()).isEqualTo(1200);
    assertThat(g.path("lag_seconds").asDouble()).isEqualTo(95.0);

    JsonNode gd =
        admin.get(VIEW + "/" + id + "/groups/" + Long.toUnsignedString(group)).json().path("data");
    assertThat(gd.path("sources").toString()).contains("cloudwatch");
    assertThat(gd.path("topics").get(0).path("topic").asString()).isEqualTo(TOPIC);
    assertThat(gd.path("topics").get(0).path("lag").asLong()).isEqualTo(1200);
    assertThat(gd.path("topics").get(0).path("lag_max").asLong()).isEqualTo(700);
    assertThat(gd.path("topics").get(0).path("lag_seconds").asDouble()).isEqualTo(95.0);
  }

  @Test
  @Order(7)
  @DisplayName(
      "T-SV-632 team visibility of a registration: its cluster entity (kafka-reg:<registration"
          + " uuid>, named by the registration) exists from the registration on, before any poll;"
          + " a viewer whose team is not assigned gets no row in the list and 404 on the detail, a"
          + " member of the assigned team sees both")
  void teamVisibility() throws Exception {
    String teamA = createTeam("kafka-it-a-" + UUID.randomUUID().toString().substring(0, 8));
    String teamB = createTeam("kafka-it-b-" + UUID.randomUUID().toString().substring(0, 8));
    TestUsers.TestUser memberUser = listedViewer();
    TestUsers.TestUser otherUser = listedViewer();
    assertThat(members(teamA, memberUser.id()).status()).isEqualTo(200);
    assertThat(members(teamB, otherUser.id()).status()).isEqualTo(200);

    Map<String, Object> b = new LinkedHashMap<>();
    b.put("name", "closed-kafka");
    b.put("env", "prod");
    b.put("bootstrap_servers", List.of("127.0.0.1:" + closedPort()));
    b.put("security_protocol", "plaintext");
    b.put("interval_seconds", 15);
    b.put("team_ids", List.of(teamA));
    ApiResponse created = admin.post(ADMIN, b);
    assertThat(created.status()).as(created.toString()).isEqualTo(201);
    JsonNode c = created.json().path("data");
    closedId = c.path("id").asString();
    closedEntity =
        Long.toUnsignedString(EntityIds.of(EntityKind.KAFKA_CLUSTER, "kafka-reg:" + closedId));
    assertThat(c.path("entity_id").asString()).as(created.body()).isEqualTo(closedEntity);
    assertThat(c.path("kafka_cluster_id").isNull() || c.path("kafka_cluster_id").isMissingNode())
        .isTrue();
    server.bean(EntitySync.class).refreshContext();

    ApiTestClient other = login(otherUser);
    assertThat(clusterRow(other, closedEntity)).as("the other team's list").isNull();
    ApiResponse hidden = other.get(VIEW + "/" + closedEntity);
    assertThat(hidden.status()).as(hidden.toString()).isEqualTo(404);
    assertThat(hidden.body()).doesNotContain("closed-kafka");

    ApiTestClient member = login(memberUser);
    JsonNode row = clusterRow(member, closedEntity);
    assertThat(row).as("the assigned team's list").isNotNull();
    assertThat(row.path("name").asString()).isEqualTo("closed-kafka");
    ApiResponse detail = member.get(VIEW + "/" + closedEntity);
    assertThat(detail.status()).as(detail.toString()).isEqualTo(200);
    // The admin sees every cluster.
    assertThat(clusterRow(admin, closedEntity)).isNotNull();
  }

  @Test
  @Order(8)
  @DisplayName(
      "T-SV-633 a cluster that never answers (a closed port): the first poll writes"
          + " kafka_cluster_up 0 on the registration's entity, the health is critical, the"
          + " kafka_cluster_unreachable template rule fires for it; after the registration is"
          + " deleted, later polls write nothing more for it")
  void neverAnswers() throws Exception {
    assertThat(closedId).as("T-SV-632 registered the cluster").isNotNull();
    UUID rule =
        unreachableRule != null ? unreachableRule : createRule(KafkaTemplates.CLUSTER_UNREACHABLE);
    CLOCK.advance(Duration.ofSeconds(31));
    poll();
    JsonNode c = admin.get(ADMIN + "/" + closedId).json().path("data");
    assertThat(c.path("health").path("state").asString()).as(c.toString()).isEqualTo("critical");
    assertThat(c.path("entity_id").asString()).isEqualTo(closedEntity);
    String entity = closedEntity;
    Awaitility.await()
        .atMost(Duration.ofSeconds(60))
        .pollInterval(Duration.ofSeconds(1))
        .until(() -> upPoints(entity, 0) > 0);
    assertThat(upPoints(entity, 1)).isZero();
    waitQueryable("kafka_cluster_up", "kafka_cluster");
    CLOCK.advance(Duration.ofSeconds(61));
    server.bean(AlertEngine.class).evaluateNow();
    List<List<Object>> firing =
        rows(
            "SELECT target_name, severity FROM argos.alert_events WHERE rule_id = ? AND to_state"
                + " = 'FIRING'",
            rule);
    assertThat(firing)
        .as("FIRING events of %s", rule)
        .anySatisfy(
            r -> {
              assertThat((String) r.get(0)).contains("kafka_cluster=closed-kafka");
              assertThat(r.get(1)).isEqualTo("critical");
            });

    assertThat(admin.delete(ADMIN + "/" + closedId).status()).isEqualTo(204);
    // A deleted self-run registration is not listed any more (PM, its entity stays in the catalog);
    // checked before the clock moves on (the session would expire).
    assertThat(clusterRow(admin, closedEntity)).as("deleted registration listed").isNull();
    long written = upPoints(entity, 0);
    for (int i = 0; i < 3; i++) {
      CLOCK.advance(Duration.ofMinutes(5));
      poll();
    }
    assertThat(runner().entities()).doesNotContainKey(UUID.fromString(closedId));
    Awaitility.await()
        .during(Duration.ofSeconds(3))
        .atMost(Duration.ofSeconds(15))
        .pollInterval(Duration.ofMillis(500))
        .until(() -> upPoints(entity, 0) == written);
  }

  /** A loopback port nothing listens on (bound, then released). */
  private static int closedPort() throws Exception {
    try (ServerSocket s = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
      return s.getLocalPort();
    }
  }

  /** The number of kafka_cluster_up points of {@code value} on an entity. */
  private static long upPoints(String entity, int value) {
    return ch().scalarLong(
            "SELECT count() FROM argos.metric_point WHERE entity_id = "
                + entity
                + " AND name = 'kafka_cluster_up' AND value = "
                + value);
  }

  private static @org.jspecify.annotations.Nullable JsonNode clusterRow(
      ApiTestClient client, String entity) {
    ApiResponse list = client.get(VIEW);
    assertThat(list.status()).as(list.toString()).isEqualTo(200);
    for (JsonNode r : list.json().path("data").path("clusters")) {
      if (r.path("entity_id").asString().equals(entity)) {
        return r;
      }
    }
    return null;
  }

  private static String createTeam(String name) {
    ApiResponse created = admin.post("/api/v1/admin/teams", Map.of("name", name));
    assertThat(created.status()).as(created.toString()).isEqualTo(201);
    return created.json().path("data").path("team").path("id").asString();
  }

  private static ApiResponse members(String team, UUID... ids) {
    List<String> list = new ArrayList<>();
    for (UUID id : ids) {
      list.add(id.toString());
    }
    return admin.put("/api/v1/admin/teams/" + team + "/members", Map.of("user_ids", list));
  }

  /** A viewer with selected access and no personal grant: it sees only what its teams see. */
  private static TestUsers.TestUser listedViewer() {
    TestUsers.TestUser user = users.create(Role.VIEWER, o -> o.mustChangePassword(false));
    ApiResponse patched =
        admin.patch(
            "/api/v1/admin/users/" + user.id(),
            Map.of(
                "app_access", Map.of("scope", "listed", "apps", List.of(), "groups", List.of())));
    assertThat(patched.status()).as(patched.toString()).isEqualTo(200);
    return user;
  }

  private static ApiTestClient login(TestUsers.TestUser user) {
    ApiTestClient client = server.client();
    assertThat(client.login(user.username(), user.password()).status()).isEqualTo(200);
    return client;
  }

  private static MetricPoint gauge(
      long entity, String name, Map<String, String> labels, double value, Instant at) {
    return new MetricPoint(entity, name, labels, MetricKind.GAUGE, "1", at, value);
  }

  private static UUID createRule(String key) {
    Template t = DefaultTemplates.standard().get(key).orElseThrow();
    ObjectNode body =
        RuleCodec.toJson(DefaultTemplates.instantiate(t, t.parts().get(0), null, null));
    body.put("for", "0s");
    return server.bean(AlertRuleService.class).create(body, null).id();
  }

  /** Waits until the store answers a query of {@code metric} grouped by {@code tag}. */
  private static void waitQueryable(String metric, String tag) {
    MetricQueryService store = server.bean(MetricQueryService.class);
    Awaitility.await()
        .atMost(60, TimeUnit.SECONDS)
        .pollInterval(Duration.ofMillis(500))
        .until(
            () -> {
              Instant now = CLOCK.instant();
              MetricQueryResult q =
                  store.query(
                      new MetricQuery(
                          metric,
                          Map.of(),
                          Aggregation.LAST,
                          Aggregation.MAX,
                          List.of(tag),
                          now.minus(Duration.ofMinutes(5)),
                          now.plusSeconds(1),
                          null),
                      null);
              return !q.series().isEmpty();
            });
  }

  private static List<List<Object>> rows(String sql, Object... args) throws Exception {
    try (Connection c = env.connect(PgAccount.APP);
        PreparedStatement ps = c.prepareStatement(sql)) {
      for (int i = 0; i < args.length; i++) {
        ps.setObject(i + 1, args[i]);
      }
      List<List<Object>> out = new ArrayList<>();
      try (ResultSet rs = ps.executeQuery()) {
        int n = rs.getMetaData().getColumnCount();
        while (rs.next()) {
          List<Object> row = new ArrayList<>();
          for (int i = 1; i <= n; i++) {
            row.add(rs.getObject(i));
          }
          out.add(row);
        }
      }
      return out;
    }
  }
}
