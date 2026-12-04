/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.agent.testing.messaging;

import static org.assertj.core.api.Assertions.assertThat;

import io.argos.agent.testing.collector.Collected;
import io.argos.agent.testing.collector.FakeCollector;
import io.argos.agent.testing.collector.ReceivedBatch;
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
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.function.Predicate;
import org.testcontainers.containers.GenericContainer;

/**
 * One shop-messaging run with the release agent jar over gRPC to a TLS {@link FakeCollector}, for
 * the MongoDB and RabbitMQ suites (ADR-0010 C-281): one service container each (pinned by digest,
 * memory-limited, development only), the app's environment pointing at it. The agent log and
 * console are kept as {@code c281-<label>-*} in {@code argos.test.reportDir}.
 */
final class MessagingRun implements AutoCloseable {
  static final String APP = "shop-messaging";
  static final Duration WAIT = Duration.ofSeconds(60);

  /** Container memory limit of the service containers (MiB). */
  static final long CONTAINER_MEMORY_MB = 512;

  final FakeCollector collector;
  final RunningApp app;
  private final String label;

  private MessagingRun(String label, FakeCollector collector, RunningApp app) {
    this.label = label;
    this.collector = collector;
    this.app = app;
  }

  /** Starts the app of {@code combo} ({@code shop-messaging@<jdk>}) with {@code env}. */
  static MessagingRun start(String label, String combo, Map<String, String> env) throws Exception {
    int jdk = Integer.parseInt(combo.substring(combo.indexOf('@') + 1));
    Path workDir = Files.createTempDirectory("c281-" + label + "-");
    Map<String, String> settings = new LinkedHashMap<>();
    settings.put("sampling.profile.normal-rate", "1.0");
    AppLauncher launcher =
        AppLauncher.of(SampleApp.named(APP), Jdk.of(jdk))
            .workDir(workDir.resolve("app"))
            .readyTimeout(Duration.ofMinutes(4))
            .withAgent(Path.of(required("argos.test.releaseAgentJar")), settings);
    for (Map.Entry<String, String> e : env.entrySet()) {
      launcher = launcher.withEnv(e.getKey(), e.getValue());
    }
    FakeCollector collector = FakeCollector.builder().tls(true).start();
    launcher.collector(collector);
    RunningApp app = launcher.start(Duration.ofMinutes(4));
    long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(60);
    while (collector.batches().isEmpty()
        && !app.agentLog().contains("collector session established")) {
      assertThat(System.nanoTime() < deadline && app.isAlive())
          .as("collector session within 60 s\n%s", app.describe())
          .isTrue();
      Thread.sleep(100);
    }
    return new MessagingRun(label, collector, app);
  }

  /** A container memory limit of {@link #CONTAINER_MEMORY_MB}. */
  static GenericContainer<?> limited(GenericContainer<?> container) {
    return container.withCreateContainerCmdModifier(
        cmd -> {
          var host = cmd.getHostConfig();
          if (host != null) {
            host.withMemory(CONTAINER_MEMORY_MB * 1024L * 1024L);
            host.withMemorySwap(CONTAINER_MEMORY_MB * 1024L * 1024L);
          }
        });
  }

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

  Collected collected() {
    return app.collected();
  }

  HttpResult call(String method, String path, int status) throws IOException, InterruptedException {
    HttpResult result = app.call(method, path, Map.of());
    assertThat(result.status()).as("%s %s: %s", method, path, result.body()).isEqualTo(status);
    return result;
  }

  TransactionRecord awaitOne(Predicate<TransactionRecord> filter) {
    List<TransactionRecord> found = awaitAtLeast(filter, 1);
    return found.get(found.size() - 1);
  }

  List<TransactionRecord> awaitAtLeast(Predicate<TransactionRecord> filter, int count) {
    Predicate<TransactionRecord> complete = filter.and(MessagingRun::complete);
    List<TransactionRecord> found = collected().awaitTransactions(complete, count, WAIT);
    assertThat(found)
        .as("transactions within %s; received %s", WAIT, collected().transactions())
        .hasSizeGreaterThanOrEqualTo(count);
    return found;
  }

  /**
   * The hosts of the external-call statistics once {@code host} is among them (the statistics come
   * in 10-second windows), or what arrived within {@link #WAIT}.
   */
  List<String> awaitExtHost(String host) throws InterruptedException {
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

  /** Everything the collector received as text: batch bytes, dictionary texts, session messages. */
  String receivedText() {
    StringBuilder out = new StringBuilder();
    for (ReceivedBatch batch : collector.batches()) {
      if (batch.body() != null) {
        out.append(batch.body().toByteString().toString(StandardCharsets.UTF_8)).append('\n');
      }
    }
    collector.dictionaryEntries().forEach(entry -> out.append(entry.text()).append('\n'));
    collector.sessionMessages().forEach(message -> out.append(message).append('\n'));
    return out.toString();
  }

  /** Prints the transformed classes of the agent's transform list that contain {@code part}. */
  void printTransformed(String part) throws IOException {
    Path list = app.workDir().resolve("out").resolve("transformed.txt");
    if (Files.isRegularFile(list)) {
      System.out.println(
          "[c281-"
              + label
              + "-transformed] "
              + Files.readAllLines(list, StandardCharsets.UTF_8).stream()
                  .filter(l -> l.contains(part))
                  .toList());
    }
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

  @Override
  public void close() {
    try {
      app.close();
      keepEvidence();
    } finally {
      collector.close();
    }
  }

  private void keepEvidence() {
    String reportDir = System.getProperty("argos.test.reportDir");
    if (reportDir == null || reportDir.isBlank()) {
      return;
    }
    try {
      Path dir = Files.createDirectories(Path.of(reportDir));
      Files.writeString(
          dir.resolve("c281-" + label + "-agent.log"), app.agentLog(), StandardCharsets.UTF_8);
      Files.write(
          dir.resolve("c281-" + label + "-stdout.log"), app.stdoutLines(), StandardCharsets.UTF_8);
    } catch (IOException e) {
      System.out.println("[c281-" + label + "] cannot keep the evidence: " + e);
    }
  }
}
