/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.agent.testing.active;

import static org.assertj.core.api.Assertions.assertThat;

import io.argos.agent.testing.collector.Collected;
import io.argos.agent.testing.collector.Collected.ActiveItem;
import io.argos.agent.testing.collector.Collected.ActiveSnapshot;
import io.argos.agent.testing.collector.CommandOutcome;
import io.argos.agent.testing.collector.FakeCollector;
import io.argos.agent.testing.launcher.AppLauncher;
import io.argos.agent.testing.launcher.HttpResult;
import io.argos.agent.testing.launcher.Jdk;
import io.argos.agent.testing.launcher.RunningApp;
import io.argos.agent.testing.launcher.SampleApp;
import io.argos.sample.extstub.ExtStub;
import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

/**
 * T-AG-120 (ADR-0011 C-319, 10 §20.2): the active detail of a real agent. shop-boot3 of {@code
 * -Pagent.e2e} (default {@code shop-boot3@21}) with the release agent jar, {@code
 * capture.sql-parameters: full}, to a TLS {@link FakeCollector}, and an ext-stub whose {@code
 * /timeout} never answers (the app's read timeout 8 s). Two 8-second requests run at once:
 *
 * <ul>
 *   <li>a: {@code /api/slow?ms=8000&sql=1} (H2 {@code CALL ARGOS_SLEEP_MS(?)}): an {@code IN_SQL}
 *       item with {@code step_elapsed_ms} that grows with the step, the H2 {@code DB_TARGET}, no
 *       rows (not fetching) and, past {@code active.detail-min-ms}, the bind value {@code 1=8000};
 *   <li>b: {@code /api/pay/1?timeout=1}: an {@code IN_HTTP} item whose {@code step_detail} is
 *       {@code "GET /timeout"} (no query, no host) and whose target is the ext-stub host;
 *   <li>c: {@code ACTIVE_PROFILE} of the SQL request while it runs answers OK with an approximate
 *       copy whose last SQL step is running; the same command after the end fails {@code
 *       not_active}, an unknown id {@code not_found}.
 * </ul>
 */
@Tag("req:F-U04")
@Tag("req:C-319")
class ActiveDetailE2eTest {
  static final String SQL_PATH = "/api/slow?ms=8000&sql=1";
  static final String HTTP_PATH = "/api/pay/1?timeout=1";

  /** One app on one JDK. */
  record Combo(String app, int jdk) {
    String name() {
      return app + "-jdk" + jdk;
    }

    @Override
    public String toString() {
      return app + "@" + jdk;
    }
  }

  static Stream<Combo> combos() {
    List<Combo> combos = new ArrayList<>();
    for (String item : System.getProperty("argos.test.e2e", "shop-boot3@21").split(",", -1)) {
      String[] parts = item.strip().split("@", -1);
      if (parts.length == 2 && parts[0].equals("shop-boot3")) {
        combos.add(new Combo(parts[0], Integer.parseInt(parts[1])));
      }
    }
    Assumptions.assumeFalse(combos.isEmpty(), "no shop-boot3 in -Pagent.e2e, e.g. shop-boot3@21");
    return combos.stream();
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("combos")
  @DisplayName(
      "T-AG-120a T-AG-120b T-AG-120c running SQL (step time, target, binds), running call ('GET /timeout'), partial"
          + " profile round trip with a running step; not_active after the end")
  void activeDetail(Combo combo) throws Exception {
    String name = "active-detail-" + combo.name();
    Path workRoot = Files.createTempDirectory("jp0-active-");
    String agentJar = System.getProperty("argos.test.releaseAgentJar");
    assertThat(agentJar).as("argos.test.releaseAgentJar").isNotBlank();
    Map<String, String> settings = new LinkedHashMap<>();
    settings.put("capture.sql-parameters", "full");
    try (ExtStub ext =
            ExtStub.start(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 16);
        FakeCollector collector = FakeCollector.builder().tls(true).start()) {
      AppLauncher launcher =
          AppLauncher.of(SampleApp.named(combo.app()), Jdk.of(combo.jdk()))
              .withEnv("SAMPLE_EXT_URL", ext.baseUri().toString())
              .withEnv("SAMPLE_EXT_TIMEOUT_MS", "8000")
              .workDir(workRoot.resolve(name))
              .readyTimeout(Duration.ofMinutes(4))
              .withAgent(Path.of(agentJar), settings);
      launcher.collector(collector);
      RunningApp app = launcher.start(Duration.ofMinutes(4));
      try {
        run(app, collector);
      } finally {
        app.close();
        keepEvidence(name, app);
      }
    } finally {
      deleteTree(workRoot);
    }
  }

  private static void run(RunningApp app, FakeCollector collector) throws Exception {
    long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(60);
    while (collector.batches().isEmpty()
        && !app.agentLog().contains("collector session established")) {
      assertThat(System.nanoTime() < deadline && app.isAlive())
          .as("collector session within 60 s\n%s", app.describe())
          .isTrue();
      Thread.sleep(100);
    }
    Collected collected = app.collected();
    assertThat(app.get("/api/slow?ms=1").status()).isEqualTo(200);

    long startMs = System.currentTimeMillis();
    CompletableFuture<HttpResult> sql = async(app, SQL_PATH);
    CompletableFuture<HttpResult> http = async(app, HTTP_PATH);

    // A snapshot past 1 s of both steps (detail-min-ms) while they still run (8 s, snapshots 5 s).
    ActiveSnapshot both = null;
    while (System.currentTimeMillis() - startMs < 7_800L) {
      for (ActiveSnapshot s : snapshots(collected)) {
        ActiveItem q = state(s, "IN_SQL");
        ActiveItem h = state(s, "IN_HTTP");
        if (s.snapshotTsMs() >= startMs
            && q != null
            && h != null
            && q.stepElapsedMs() >= 1_000L
            && h.stepElapsedMs() >= 1_000L) {
          both = s;
        }
      }
      if (both != null) {
        break;
      }
      Thread.sleep(100);
    }
    assertThat(both)
        .as("a snapshot with IN_SQL and IN_HTTP steps past 1 s; got %s", snapshots(collected))
        .isNotNull();
    System.out.println("[jp0-active] running " + both);
    ActiveItem inSql = state(both, "IN_SQL");
    ActiveItem inHttp = state(both, "IN_HTTP");

    // a: the running SQL.
    assertThat(inSql.stepElapsedMs()).isBetween(1_000L, inSql.elapsedMs());
    assertThat(inSql.stepTarget()).as("DB_TARGET of the H2 database").containsIgnoringCase("h2");
    assertThat(inSql.stepRows()).as("not fetching").isZero();
    assertThat(inSql.stepDetail())
        .as("bind value (capture.sql-parameters: full)")
        .isEqualTo("1=8000");
    // b: the running external call.
    assertThat(inHttp.stepElapsedMs()).isBetween(1_000L, inHttp.elapsedMs());
    assertThat(inHttp.stepDetail()).isEqualTo("GET /timeout").doesNotContain("?");
    assertThat(inHttp.stepTarget()).as("the ext-stub host").contains("127.0.0.1");

    // c: the partial profile of the running SQL request.
    String txId = Long.toUnsignedString(inSql.txId());
    CommandOutcome running =
        collector.command("ACTIVE_PROFILE", Map.of("tx_id", txId)).get(20, TimeUnit.SECONDS);
    System.out.println("[jp0-active] profile " + running.status() + " " + running.payloadText());
    assertThat(running.status()).as(running.toString()).isEqualTo("OK");
    String json = running.payloadText();
    assertThat(json)
        .contains("\"tx_id\":\"" + txId + "\"")
        .contains("\"approximate\":true")
        .contains("\"type\":\"SQL\"")
        .contains("\"running\":true");

    assertThat(sql.get(30, TimeUnit.SECONDS).status()).isEqualTo(200);
    assertThat(http.get(30, TimeUnit.SECONDS).status()).isEqualTo(504);
    Thread.sleep(1_100L); // the agent's 1 s cooldown of ACTIVE_PROFILE
    CommandOutcome ended =
        collector.command("ACTIVE_PROFILE", Map.of("tx_id", txId)).get(20, TimeUnit.SECONDS);
    assertThat(ended.status()).isEqualTo("FAILED");
    assertThat(ended.error()).endsWith("not_active");
    Thread.sleep(1_100L);
    CommandOutcome unknown =
        collector.command("ACTIVE_PROFILE", Map.of("tx_id", "12345")).get(20, TimeUnit.SECONDS);
    assertThat(unknown.status()).isEqualTo("FAILED");
    assertThat(unknown.error()).endsWith("not_found");
    System.out.println("[jp0-active] ended " + ended.error() + ", unknown " + unknown.error());
  }

  private static CompletableFuture<HttpResult> async(RunningApp app, String path) {
    return CompletableFuture.supplyAsync(
        () -> {
          try {
            return app.get(path);
          } catch (IOException e) {
            throw new IllegalStateException(e);
          } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(e);
          }
        });
  }

  private static List<ActiveSnapshot> snapshots(Collected collected) {
    Optional<List<ActiveSnapshot>> snapshots = collected.activeSnapshots();
    assertThat(snapshots).as("active snapshots (gRPC collector)").isPresent();
    return snapshots.get();
  }

  private static ActiveItem state(ActiveSnapshot snapshot, String state) {
    for (ActiveItem item : snapshot.items()) {
      if (state.equals(item.state())) {
        return item;
      }
    }
    return null;
  }

  private static void keepEvidence(String name, RunningApp app) {
    String reportDir = System.getProperty("argos.test.reportDir");
    if (reportDir == null || reportDir.isBlank()) {
      return;
    }
    try {
      Path dir = Files.createDirectories(Path.of(reportDir));
      Files.writeString(
          dir.resolve("jp0-" + name + "-agent.log"), app.agentLog(), StandardCharsets.UTF_8);
      Files.write(
          dir.resolve("jp0-" + name + "-stdout.log"), app.stdoutLines(), StandardCharsets.UTF_8);
    } catch (IOException e) {
      System.out.println("[jp0-active] cannot keep the evidence of " + name + ": " + e);
    }
  }

  private static void deleteTree(Path root) {
    if (root == null || !Files.exists(root)) {
      return;
    }
    try (Stream<Path> files = Files.walk(root)) {
      for (Path file : files.sorted(Comparator.reverseOrder()).toList()) {
        try {
          Files.deleteIfExists(file);
        } catch (IOException e) {
          // left behind; the next clean of the temp directory removes it
        }
      }
    } catch (IOException e) {
      // nothing more to do
    }
  }
}
