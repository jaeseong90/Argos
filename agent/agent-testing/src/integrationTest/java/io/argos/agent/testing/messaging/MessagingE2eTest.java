/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.agent.testing.messaging;

import static org.assertj.core.api.Assertions.assertThat;

import io.argos.agent.testing.collector.Collected;
import io.argos.agent.testing.collector.FakeCollector;
import io.argos.agent.testing.export.TransactionRecord;
import io.argos.agent.testing.launcher.AppLauncher;
import io.argos.agent.testing.launcher.HttpResult;
import io.argos.agent.testing.launcher.Jdk;
import io.argos.agent.testing.launcher.RunningApp;
import io.argos.agent.testing.launcher.SampleApp;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.function.Predicate;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.api.TestMethodOrder;
import org.junit.jupiter.api.Timeout;
import org.testcontainers.DockerClientFactory;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.wait.strategy.Wait;
import org.testcontainers.kafka.KafkaContainer;
import org.testcontainers.utility.DockerImageName;

/**
 * T-AG-081j (ADR-0010 C-279 A, F-A16): shop-messaging with the release agent jar over gRPC to a TLS
 * {@link FakeCollector}, a Redis-compatible server and a Kafka broker in containers pinned by
 * digest (development only) and the app's embedded Artemis broker. One run of the first {@code
 * shop-messaging} combination of {@code -Pagent.e2e} (none in the default matrix: skipped with the
 * reason). Checks Redis (Lettuce through Spring Data Redis, Jedis) as external calls of {@code
 * redis://host:port}, a Kafka send as a MESSAGE step whose record joins the consumer's MESSAGE
 * transaction into one trace, a batch listener as one transaction per batch, the JMS listeners as
 * MESSAGE transactions, and the application's Micrometer meters as {@code app_} series. The agent
 * log and console are kept as {@code c279-messaging-*} in {@code argos.test.reportDir}.
 */
@Tag("req:F-A16")
@Timeout(value = 10, unit = TimeUnit.MINUTES)
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class MessagingE2eTest {
  static final String APP = "shop-messaging";

  /** valkey/valkey:8.1.4-alpine (BSD-3-Clause, Redis protocol), index digest of 2026-12-04. */
  static final String REDIS_IMAGE =
      "valkey/valkey:8.1.4-alpine"
          + "@sha256:e706d1213aaba6896c162bb6a3a9e1894e1a435f28f8f856d14fab2e10aa098b";

  /** apache/kafka:3.9.1 (Apache-2.0, KRaft single node), index digest of 2026-12-04. */
  static final String KAFKA_IMAGE =
      "apache/kafka:3.9.1"
          + "@sha256:4ceccc577f03f51f6af8dbfda55194d0d892f4fa7913ffbded567ce3895622ed";

  static final Duration WAIT = Duration.ofSeconds(60);

  /**
   * Series prefixes the agent's Micrometer bridge must not send for this app: its own JVM and HTTP
   * server families, and the client, executor and log event meters Spring Boot binds (C-279 (9)).
   */
  static final List<String> SKIPPED_FAMILIES =
      List.of(
          "app_jvm_",
          "app_http_server_",
          "app_kafka_",
          "app_spring_kafka_",
          "app_lettuce_",
          "app_spring_data_redis_",
          "app_jedis_",
          "app_executor_",
          "app_logback_",
          "app_log4j2_");

  private GenericContainer<?> redis;
  private KafkaContainer kafka;
  private FakeCollector collector;
  private RunningApp app;
  private String redisHost;
  private String kafkaHost;
  private Path workDir;

  @BeforeAll
  void start() throws Exception {
    String combo = combo();
    Assumptions.assumeTrue(
        combo != null,
        "no "
            + APP
            + " combination in -Pagent.e2e (the default matrix has none), e.g."
            + " -Pagent.e2e=shop-messaging@21");
    Assumptions.assumeTrue(
        DockerClientFactory.instance().isDockerAvailable(),
        "Docker is not available: the messaging suite needs the Redis and Kafka containers");
    int jdk = Integer.parseInt(combo.substring(combo.indexOf('@') + 1));
    redis =
        new GenericContainer<>(DockerImageName.parse(REDIS_IMAGE))
            .withExposedPorts(6379)
            .waitingFor(Wait.forLogMessage(".*Ready to accept connections.*", 1));
    redis.start();
    kafka =
        new KafkaContainer(
            DockerImageName.parse(KAFKA_IMAGE).asCompatibleSubstituteFor("apache/kafka"));
    kafka.start();
    String bootstrap = kafka.getBootstrapServers();
    kafkaHost = "kafka://" + bootstrap.replaceFirst("^[A-Za-z_]+://", "");
    redisHost = "redis://" + redis.getHost() + ":" + redis.getMappedPort(6379);

    workDir = Files.createTempDirectory("c279-messaging-");
    Map<String, String> settings = new LinkedHashMap<>();
    settings.put("sampling.profile.normal-rate", "1.0");
    AppLauncher launcher =
        AppLauncher.of(SampleApp.named(APP), Jdk.of(jdk))
            .withEnv("SAMPLE_REDIS_HOST", redis.getHost())
            .withEnv("SAMPLE_REDIS_PORT", String.valueOf(redis.getMappedPort(6379)))
            .withEnv("SAMPLE_KAFKA_BOOTSTRAP", bootstrap.replaceFirst("^[A-Za-z_]+://", ""))
            .withEnv("SAMPLE_KAFKA_LISTENERS", "true")
            .workDir(workDir.resolve("app"))
            .readyTimeout(Duration.ofMinutes(4))
            .withAgent(Path.of(required("argos.test.releaseAgentJar")), settings);
    collector = FakeCollector.builder().tls(true).start();
    launcher.collector(collector);
    app = launcher.start(Duration.ofMinutes(4));
    System.out.println(
        "[c279-messaging] " + combo + ": port " + app.port() + ", " + redisHost + ", " + kafkaHost);
    long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(60);
    while (collector.batches().isEmpty()
        && !app.agentLog().contains("collector session established")) {
      assertThat(System.nanoTime() < deadline && app.isAlive())
          .as("collector session within 60 s\n%s", app.describe())
          .isTrue();
      Thread.sleep(100);
    }
  }

  @AfterAll
  void stop() {
    try {
      if (app != null) {
        app.close();
        keepEvidence();
      }
    } finally {
      if (collector != null) {
        collector.close();
      }
      if (kafka != null) {
        kafka.stop();
      }
      if (redis != null) {
        redis.stop();
      }
    }
  }

  @Test
  @Order(1)
  @DisplayName(
      "T-AG-081j: Spring Data Redis (Lettuce) and Jedis commands are external-call steps and"
          + " statistics of redis://host:port with the command name as operation, no value")
  void redis() throws Exception {
    call("GET", "/api/redis/lettuce?key=order:11", 200);
    call("GET", "/api/redis/jedis?key=order:12", 200);
    printTransformed("redis", "lettuce");
    printTransformed("jedis", "redis.clients");

    for (String path : List.of("/api/redis/lettuce", "/api/redis/jedis")) {
      TransactionRecord tx = awaitOne(t -> path.equals(t.path()) && "HTTP".equals(t.kind()));
      List<TransactionRecord.StepRecord> calls =
          tx.steps("HTTP").stream().filter(s -> redisHost.equals(s.name())).toList();
      System.out.println("[c279-redis] " + path + ": " + calls);
      assertThat(calls).as("%s redis steps of %s", path, tx.steps()).hasSizeGreaterThanOrEqualTo(2);
      assertThat(calls).extracting(TransactionRecord.StepRecord::detail).contains("SET", "GET");
      assertThat(calls).allMatch(s -> !String.valueOf(s.detail()).contains("value-of-"));
      assertThat(calls).noneMatch(TransactionRecord.StepRecord::error);
    }
    assertThat(awaitExtHost(redisHost)).contains(redisHost);
  }

  @Test
  @Order(2)
  @DisplayName(
      "T-AG-081j: a KafkaTemplate send is a MESSAGE step of kafka://<bootstrap> (operation = topic)"
          + " and the @KafkaListener invocation is a MESSAGE transaction 'kafka:orders' in the same"
          + " trace, child of the sending transaction")
  void kafkaProducerToConsumer() throws Exception {
    call("POST", "/api/kafka/send?topic=orders", 200);
    TransactionRecord producer =
        awaitOne(t -> "/api/kafka/send".equals(t.path()) && "HTTP".equals(t.kind()));
    List<TransactionRecord.StepRecord> sends =
        producer.steps("MESSAGE").stream().filter(s -> kafkaHost.equals(s.name())).toList();
    assertThat(sends).as("send steps of %s", producer.steps()).hasSize(1);
    assertThat(sends.get(0).detail()).isEqualTo("orders");
    assertThat(sends.get(0).error()).isFalse();

    TransactionRecord consumer =
        awaitOne(t -> "MESSAGE".equals(t.kind()) && "kafka:orders".equals(t.service()));
    System.out.println(
        "[c279-kafka] producer " + producer.traceId() + " consumer " + consumer.traceId());
    assertThat(consumer.traceId()).isEqualTo(producer.traceId());
    assertThat(consumer.field("incoming_trace")).isEqualTo(true);
    assertThat(consumer.field("parent_span_id")).isEqualTo(producer.field("span_id"));
    assertThat(consumer.error()).isFalse();
    assertThat(awaitExtHost(kafkaHost)).contains(kafkaHost);
  }

  @Test
  @Order(3)
  @DisplayName(
      "T-AG-081j: a batch listener invocation is one MESSAGE transaction 'kafka:orders-batch' for"
          + " the whole batch")
  void kafkaBatch() throws Exception {
    call("POST", "/api/kafka/send?topic=orders-batch&count=5", 200);
    List<TransactionRecord> batches =
        awaitAtLeast(t -> "kafka:orders-batch".equals(t.service()), 1);
    long invocations = 0;
    long messages = 0;
    long deadline = System.nanoTime() + WAIT.toNanos();
    String received = "";
    while (messages < 5 && System.nanoTime() < deadline) {
      received = call("GET", "/api/received", 200).body();
      java.util.regex.Matcher m =
          java.util.regex.Pattern.compile(
                  "\"kafka-batch:orders-batch\"\\s*:\\s*\\{\"messages\"\\s*:\\s*(\\d+),"
                      + "\"invocations\"\\s*:\\s*(\\d+)")
              .matcher(received);
      if (m.find()) {
        messages = Long.parseLong(m.group(1));
        invocations = Long.parseLong(m.group(2));
      }
      Thread.sleep(250);
    }
    System.out.println("[c279-batch] " + received);
    assertThat(messages).as("records the batch listener received: %s", received).isEqualTo(5);
    List<TransactionRecord> all =
        awaitAtLeast(t -> "kafka:orders-batch".equals(t.service()), (int) invocations);
    assertThat(all).as("one transaction per batch invocation").hasSize((int) invocations);
    assertThat(batches).allMatch(t -> "MESSAGE".equals(t.kind()));
  }

  @Test
  @Order(4)
  @DisplayName(
      "T-AG-081j: the @JmsListener and the plain MessageListener of the embedded Artemis broker"
          + " are MESSAGE transactions 'jms:orders.queue' and 'jms:audit.queue'")
  void jms() throws Exception {
    call("POST", "/api/jms/send?queue=orders.queue&text=hello", 200);
    call("POST", "/api/jms/send?queue=audit.queue&text=audit", 200);
    printTransformed("jms", "ms.");
    TransactionRecord orders = awaitOne(t -> "jms:orders.queue".equals(t.service()));
    TransactionRecord audit = awaitOne(t -> "jms:audit.queue".equals(t.service()));
    assertThat(orders.kind()).isEqualTo("MESSAGE");
    assertThat(audit.kind()).isEqualTo("MESSAGE");
    assertThat(orders.error()).isFalse();
  }

  @Test
  @Order(5)
  @DisplayName(
      "T-AG-081j: the application's Micrometer meters arrive as app_ series (counter, gauge, timer,"
          + " summary); the user.email tag is dropped, a 100-character tag value is cut at 64, the"
          + " jvm./http.server. families and the Kafka, Lettuce, executor and Logback meters Spring"
          + " Boot binds are not copied, so the default cap of 200 is not reached (C-279 (9))")
  void micrometer() throws Exception {
    for (int i = 0; i < 3; i++) {
      call("POST", "/api/meters?amount=120&millis=200&depth=4", 200);
    }
    long deadline = System.nanoTime() + WAIT.toNanos();
    List<Collected.MetricPoint> app = List.of();
    while (System.nanoTime() < deadline) {
      app =
          collected().metrics().orElseThrow().stream()
              .filter(p -> p.name().startsWith("app_"))
              .toList();
      // The meters exist (at 0) from the start: wait for a collection after the three orders.
      if (app.stream()
          .anyMatch(p -> p.name().equals("app_shop_orders_created_total") && p.value() >= 3.0)) {
        break;
      }
      Thread.sleep(500);
    }
    List<String> names = new ArrayList<>(app.stream().map(Collected.MetricPoint::name).toList());
    List<String> distinct = names.stream().distinct().sorted().toList();
    System.out.println("[c279-micrometer] names=" + distinct.size() + " " + distinct);
    assertThat(names)
        .contains(
            "app_shop_orders_created_total",
            "app_shop_queue_depth",
            "app_shop_checkout_seconds_count",
            "app_shop_checkout_seconds_sum",
            "app_shop_checkout_seconds_max",
            "app_shop_order_amount_count",
            "app_shop_order_amount_sum",
            "app_shop_order_amount_max",
            "app_shop_logins_total");
    assertThat(names).noneMatch(n -> SKIPPED_FAMILIES.stream().anyMatch(n::startsWith));
    // Spring Boot binds hundreds of Kafka client meters; skipped, they do not fill the cap.
    List<Collected.MetricPoint> overflow =
        collected().metrics().orElseThrow().stream()
            .filter(
                p ->
                    p.name().equals("argos_agent_registry_overflow_total")
                        && "micrometer".equals(p.labels().get("registry")))
            .toList();
    System.out.println("[c279-micrometer-overflow] " + overflow.size() + " samples");
    assertThat(overflow).allSatisfy(p -> assertThat(p.value()).isZero());
    Collected.MetricPoint created = last(app, "app_shop_orders_created_total");
    assertThat(created.kind()).isEqualTo("COUNTER");
    assertThat(created.labels()).containsEntry("region", "kr");
    assertThat(created.value()).isGreaterThanOrEqualTo(3.0);
    Collected.MetricPoint logins = last(app, "app_shop_logins_total");
    assertThat(logins.labels()).containsEntry("channel", "web").doesNotContainKey("user_email");
    Collected.MetricPoint labelled = last(app, "app_shop_labelled_total");
    assertThat(labelled.labels().get("note")).hasSize(64);
    assertThat(last(app, "app_shop_queue_depth").value()).isEqualTo(4.0);
  }

  /** Prints the transformed classes of the agent's transform list that contain {@code part}. */
  private void printTransformed(String label, String part) throws IOException {
    Path list = app.workDir().resolve("out").resolve("transformed.txt");
    if (Files.isRegularFile(list)) {
      System.out.println(
          "[c279-transformed-"
              + label
              + "] "
              + Files.readAllLines(list, StandardCharsets.UTF_8).stream()
                  .filter(l -> l.contains(part))
                  .toList());
    }
  }

  private static Collected.MetricPoint last(List<Collected.MetricPoint> points, String name) {
    Collected.MetricPoint found = null;
    for (Collected.MetricPoint p : points) {
      if (p.name().equals(name)) {
        found = p;
      }
    }
    assertThat(found).as("series %s", name).isNotNull();
    return found;
  }

  // --- helpers ---------------------------------------------------------------------------------

  /** The first shop-messaging combination of {@code -Pagent.e2e}, or null. */
  static String combo() {
    for (String item : System.getProperty("argos.test.e2e", "shop-boot3@21").split(",", -1)) {
      String c = item.strip();
      if (c.startsWith(APP + "@")) {
        return c;
      }
    }
    return null;
  }

  static String required(String name) {
    String value = System.getProperty(name);
    assertThat(value)
        .as("system property %s (set by agent-testing integrationTest)", name)
        .isNotBlank();
    return value;
  }

  private Collected collected() {
    return app.collected();
  }

  /**
   * The hosts of the external-call statistics once {@code host} is among them (the statistics come
   * in 10-second windows), or what arrived within {@link #WAIT}.
   */
  private List<String> awaitExtHost(String host) throws InterruptedException {
    long deadline = System.nanoTime() + WAIT.toNanos();
    List<String> hosts = List.of();
    while (System.nanoTime() < deadline) {
      hosts = collected().extStats().orElseThrow().stream().map(Collected.ExtStat::host).toList();
      if (hosts.contains(host)) {
        break;
      }
      Thread.sleep(500);
    }
    return hosts;
  }

  private HttpResult call(String method, String path, int status)
      throws IOException, InterruptedException {
    HttpResult result = app.call(method, path, Map.of());
    assertThat(result.status()).as("%s %s: %s", method, path, result.body()).isEqualTo(status);
    return result;
  }

  private TransactionRecord awaitOne(Predicate<TransactionRecord> filter) {
    List<TransactionRecord> found = awaitAtLeast(filter, 1);
    return found.get(found.size() - 1);
  }

  private List<TransactionRecord> awaitAtLeast(Predicate<TransactionRecord> filter, int count) {
    Predicate<TransactionRecord> complete = filter.and(MessagingE2eTest::complete);
    List<TransactionRecord> found = collected().awaitTransactions(complete, count, WAIT);
    assertThat(found)
        .as("transactions within %s; received %s", WAIT, collected().transactions())
        .hasSizeGreaterThanOrEqualTo(count);
    return found;
  }

  /** The profile and the dictionary texts of {@code tx} arrived. */
  static boolean complete(TransactionRecord tx) {
    if (Boolean.TRUE.equals(tx.profileCaptured()) && tx.totalSteps() == null) {
      return false;
    }
    if (tx.service() != null && tx.service().startsWith("#")) {
      return false;
    }
    for (TransactionRecord.StepRecord step : tx.steps()) {
      if (step.name() != null && step.name().startsWith("#")) {
        return false;
      }
    }
    return true;
  }

  private void keepEvidence() {
    String reportDir = System.getProperty("argos.test.reportDir");
    if (reportDir == null || reportDir.isBlank()) {
      return;
    }
    try {
      Path dir = Files.createDirectories(Path.of(reportDir));
      Files.writeString(
          dir.resolve("c279-messaging-agent.log"), app.agentLog(), StandardCharsets.UTF_8);
      Files.write(
          dir.resolve("c279-messaging-stdout.log"), app.stdoutLines(), StandardCharsets.UTF_8);
    } catch (IOException e) {
      System.out.println("[c279-messaging] cannot keep the evidence: " + e);
    }
  }
}
