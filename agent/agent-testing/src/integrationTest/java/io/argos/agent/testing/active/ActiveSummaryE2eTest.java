/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.agent.testing.active;

import static org.assertj.core.api.Assertions.assertThat;

import io.argos.agent.testing.collector.Collected;
import io.argos.agent.testing.collector.Collected.ActiveSnapshot;
import io.argos.agent.testing.collector.Collected.ActiveSummary;
import io.argos.agent.testing.collector.FakeCollector;
import io.argos.agent.testing.collector.SessionInfo;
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
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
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
 * The 1-second active summary of a real agent (ADR-0011 C-329 (5), 10 §11, 11 §4.4 fields 6 and 7).
 * shop-boot3 of {@code -Pagent.e2e} (default {@code shop-boot3@21}) with the release agent jar over
 * gRPC to a TLS {@link FakeCollector} that announces {@code active_summary} in {@code
 * ServerHello.features}. While one 14-second request runs:
 *
 * <ul>
 *   <li>about one summary a second arrives ({@code summary_only}, no items, {@code total_active}
 *       counting the request, {@code elapsed_ms} descending and growing), none on the tick of a
 *       full 5-second snapshot, and the full snapshots keep coming;
 *   <li>after the collector stops announcing the feature and the session is re-established, no
 *       summary arrives on the new session while the full snapshots go on.
 * </ul>
 */
@Tag("req:C-329")
@Tag("req:F-U04")
class ActiveSummaryE2eTest {
  static final String SLOW_PATH = "/api/slow?ms=14000";
  static final List<String> WITH_SUMMARY = List.of("jdbc_issue_step", "active_summary");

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
      "T-AG-138 a real agent sends about one active summary a second (none on a full snapshot's"
          + " tick) to a collector that announces active_summary, and none after a reconnect to one"
          + " that does not")
  void summariesFollowTheFeature(Combo combo) throws Exception {
    String name = "active-summary-" + combo.name();
    Path workRoot = Files.createTempDirectory("c329-active-summary-");
    String agentJar = System.getProperty("argos.test.releaseAgentJar");
    assertThat(agentJar).as("argos.test.releaseAgentJar").isNotBlank();
    try (FakeCollector collector =
        FakeCollector.builder().tls(true).features(WITH_SUMMARY).start()) {
      AppLauncher launcher =
          AppLauncher.of(SampleApp.named(combo.app()), Jdk.of(combo.jdk()))
              .workDir(workRoot.resolve(name))
              .readyTimeout(Duration.ofMinutes(4))
              .withAgent(Path.of(agentJar), new LinkedHashMap<>());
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
    collector.awaitSessions(1, Duration.ofSeconds(60));
    Collected collected = app.collected();
    assertThat(app.get("/api/slow?ms=1").status()).isEqualTo(200);

    // Phase 1: the collector announces active_summary.
    CompletableFuture<HttpResult> slow = async(app, SLOW_PATH);
    Thread.sleep(1_500L);
    long from = System.currentTimeMillis();
    Thread.sleep(10_000L);
    long to = System.currentTimeMillis();
    List<ActiveSummary> window = new ArrayList<>();
    for (ActiveSummary s : summaries(collected)) {
      if (s.snapshotTsMs() >= from && s.snapshotTsMs() < to) {
        window.add(s);
      }
    }
    window.sort(Comparator.comparingLong(ActiveSummary::snapshotTsMs));
    List<ActiveSnapshot> fulls = new ArrayList<>();
    for (ActiveSnapshot s : snapshots(collected)) {
      if (s.snapshotTsMs() >= from - 1_000L && s.snapshotTsMs() < to + 1_000L) {
        fulls.add(s);
      }
    }
    System.out.printf(
        "[c329-summary] window %d ms: %d summaries, %d full snapshots; summary ts %s%n",
        to - from,
        window.size(),
        fulls.size(),
        window.stream().map(ActiveSummary::snapshotTsMs).toList());
    assertThat(fulls).as("full snapshots keep coming every 5 s").hasSizeBetween(2, 4);
    // 10 s at one a second, minus the two ticks of a full snapshot: 8 (jitter of the tick: 6..10).
    assertThat(window).as("about one summary a second").hasSizeBetween(6, 10);
    for (ActiveSummary s : window) {
      assertThat(s.items()).as("no items in a summary").isZero();
      assertThat(s.totalActive()).as("the running request").isGreaterThanOrEqualTo(1L);
      assertThat(s.elapsedMs()).hasSize((int) Math.min(s.totalActive(), 500L));
      assertThat(s.elapsedMs()).isSortedAccordingTo(Comparator.reverseOrder());
      for (ActiveSnapshot full : fulls) {
        assertThat(Math.abs(s.snapshotTsMs() - full.snapshotTsMs()))
            .as("no summary on the tick of a full snapshot")
            .isGreaterThanOrEqualTo(500L);
      }
    }
    for (int i = 1; i < window.size(); i++) {
      assertThat(window.get(i).elapsedMs().get(0))
          .as("the 14 s request's elapsed time grows")
          .isGreaterThan(window.get(i - 1).elapsedMs().get(0));
      assertThat(window.get(i).snapshotTsMs() - window.get(i - 1).snapshotTsMs())
          .as("1 s apart, 2 s across a full snapshot's tick")
          .isBetween(500L, 2_600L);
    }
    assertThat(slow.get(30, TimeUnit.SECONDS).status()).isEqualTo(200);

    // Phase 2: the collector stops announcing it; the next session must not get summaries.
    collector.features(FakeCollector.DEFAULT_FEATURES);
    collector.faults().closeStream();
    List<SessionInfo> sessions = collector.awaitSessions(2, Duration.ofSeconds(60));
    long reconnectedMs = sessions.get(sessions.size() - 1).openedAt().toEpochMilli();
    CompletableFuture<HttpResult> second = async(app, "/api/slow?ms=8000");
    Thread.sleep(7_000L);
    long after = 0;
    for (ActiveSummary s : summaries(collected)) {
      if (s.receivedAtMs() >= reconnectedMs) {
        after++;
      }
    }
    long fullAfter = 0;
    for (ActiveSnapshot s : snapshots(collected)) {
      if (s.receivedAtMs() >= reconnectedMs) {
        fullAfter++;
      }
    }
    System.out.printf(
        "[c329-summary] after the reconnect without the feature: %d summaries, %d full snapshots%n",
        after, fullAfter);
    assertThat(after).as("no summary to a server without active_summary").isZero();
    assertThat(fullAfter).as("the full snapshots go on").isGreaterThanOrEqualTo(1L);
    assertThat(second.get(30, TimeUnit.SECONDS).status()).isEqualTo(200);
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

  private static List<ActiveSummary> summaries(Collected collected) {
    Optional<List<ActiveSummary>> summaries = collected.activeSummaries();
    assertThat(summaries).as("active summaries (gRPC collector)").isPresent();
    return summaries.get();
  }

  private static List<ActiveSnapshot> snapshots(Collected collected) {
    Optional<List<ActiveSnapshot>> snapshots = collected.activeSnapshots();
    assertThat(snapshots).as("active snapshots (gRPC collector)").isPresent();
    return snapshots.get();
  }

  private static void keepEvidence(String name, RunningApp app) {
    String reportDir = System.getProperty("argos.test.reportDir");
    if (reportDir == null || reportDir.isBlank()) {
      return;
    }
    try {
      Path dir = Files.createDirectories(Path.of(reportDir));
      Files.writeString(
          dir.resolve("c329-" + name + "-agent.log"), app.agentLog(), StandardCharsets.UTF_8);
      Files.write(
          dir.resolve("c329-" + name + "-stdout.log"), app.stdoutLines(), StandardCharsets.UTF_8);
    } catch (IOException e) {
      System.out.println("[c329-summary] cannot keep the evidence of " + name + ": " + e);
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
