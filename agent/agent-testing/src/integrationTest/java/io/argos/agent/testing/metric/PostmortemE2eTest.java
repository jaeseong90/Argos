/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.agent.testing.metric;

import static org.assertj.core.api.Assertions.assertThat;

import com.google.protobuf.Message;
import io.argos.agent.testing.collector.CommandOutcome;
import io.argos.agent.testing.collector.FakeCollector;
import io.argos.agent.testing.launcher.AppLauncher;
import io.argos.agent.testing.launcher.Jdk;
import io.argos.agent.testing.launcher.RunningApp;
import io.argos.agent.testing.launcher.SampleApp;
import io.argos.proto.v1.AgentMessage;
import io.argos.proto.v1.CrashReport;
import io.argos.proto.v1.GcEvent;
import io.argos.proto.v1.MetricBatch;
import io.argos.sample.extstub.ExtStub;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.DynamicTest;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.TestFactory;
import org.junit.jupiter.api.io.TempDir;

/**
 * T-AG-085l end to end (F-A38, ADR-0010 C-282 (1), (2)): a shop jar app of {@code -Pagent.e2e}
 * (shop-boot3@21 by default) with the release agent over gRPC to a TLS {@link FakeCollector}.
 *
 * <ul>
 *   <li>GC events: a {@code GC_RUN} command makes the JVM collect; a later {@code MetricBatch}
 *       carries a {@code GcEvent} with cause {@code System.gc()}, the D-25 labels and the heap
 *       before and after.
 *   <li>Crash log: an {@code hs_err_pid<pid>.log} of another pid planted in the app's working
 *       directory before the start is reported once, about 60 s after the start, as a {@code
 *       CrashReport} on the session stream with the allowed sections only: none of the sentinels
 *       planted in VM arguments, environment variables and registers reaches the collector.
 * </ul>
 */
@Tag("req:F-A38")
@Tag("req:SEC-20")
class PostmortemE2eTest {

  private static final String SENTINEL = "ARGOS_SENTINEL_E2E";

  @TempDir Path work;

  static String crashLog() {
    return String.join(
        "\n",
        "#",
        "# A fatal error has been detected by the Java Runtime Environment:",
        "#",
        "#  SIGSEGV (0xb) at pc=0x00007f3a2c1b4e50, pid=31337, tid=31338",
        "#",
        "# JRE version: OpenJDK Runtime Environment (21.0.5+11) (build 21.0.5+11)",
        "# Problematic frame:",
        "# C  [libnative.so+0x1234]  Java_com_example_Native_copy+0x44",
        "#",
        "",
        "---------------  S U M M A R Y ------------",
        "",
        "Command Line: -Xmx256m -Ddb.password=" + SENTINEL + "_CMD com.example.Shop",
        "",
        "Time: Thu Dec  3 10:15:30 2026 UTC elapsed time: 12.345 seconds (0d 0h 0m 12s)",
        "",
        "---------------  T H R E A D  ---------------",
        "",
        "Current thread (0x00007f3a24012345):  JavaThread \"main\" [_thread_in_native, id=31338]",
        "",
        "Native frames: (J=compiled Java code, j=interpreted, Vv=VM code, C=native code)",
        "C  [libnative.so+0x1234]  Java_com_example_Native_copy+0x44",
        "j  com.example.Native.copy(JJI)V+0",
        "",
        "Registers:",
        "RAX=0x" + SENTINEL + "_REG, RBX=0x0000000000000000",
        "",
        "---------------  P R O C E S S  ---------------",
        "",
        "Heap:",
        " garbage-first heap   total 262144K, used 123456K",
        "",
        "VM Arguments:",
        "jvm_args: -Xmx256m -Dapi.token=" + SENTINEL + "_JVM",
        "java_command: com.example.Shop",
        "",
        "Environment Variables:",
        "DB_PASSWORD=" + SENTINEL + "_ENV",
        "",
        "---------------  S Y S T E M  ---------------",
        "",
        "OS:",
        "PRETTY_NAME=\"Ubuntu 22.04.3 LTS\"",
        "",
        "Memory: 4k page, physical 16222188k(9123456k free)",
        "",
        "END.",
        "");
  }

  @TestFactory
  @DisplayName(
      "T-AG-085l GC events after GC_RUN and a planted crash log reported once with the allowed"
          + " sections only")
  Stream<DynamicTest> postmortem() {
    return MetricsE2eTest.combos().stream()
        .map(
            combo ->
                DynamicTest.dynamicTest(
                    "T-AG-085l " + combo + ": GC events and crash log", () -> check(combo)));
  }

  private static List<CrashReport> crashReports(FakeCollector collector) {
    List<CrashReport> out = new ArrayList<>();
    for (Message m : collector.sessionMessages()) {
      if (m instanceof AgentMessage message && message.hasCrashReport()) {
        out.add(message.getCrashReport());
      }
    }
    return out;
  }

  private void check(String combo) throws Exception {
    String app = combo.substring(0, combo.indexOf('@'));
    int jdk = Integer.parseInt(combo.substring(combo.indexOf('@') + 1));
    Path dir = Files.createDirectories(work.resolve(app + "-jdk" + jdk));
    Files.writeString(dir.resolve("hs_err_pid31337.log"), crashLog(), StandardCharsets.UTF_8);
    long started = System.nanoTime();
    try (ExtStub ext =
            ExtStub.start(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 4);
        FakeCollector collector = FakeCollector.builder().tls(true).start();
        RunningApp running =
            AppLauncher.of(SampleApp.named(app), Jdk.of(jdk))
                .withEnv("SAMPLE_EXT_URL", ext.baseUri().toString())
                .workDir(dir)
                .readyTimeout(Duration.ofMinutes(4))
                .withAgent(MetricRuns.releaseJar())
                .collector(collector)
                .start(Duration.ofMinutes(4))) {
      assertThat(running.get("/api/orders/1").status()).isEqualTo(200);
      CommandOutcome gc = collector.command("GC_RUN", Map.of()).get(60, TimeUnit.SECONDS);
      assertThat(gc.status()).as("GC_RUN: %s", gc.error()).isEqualTo("OK");
      GcEvent systemGc = null;
      long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(40);
      while (systemGc == null && System.nanoTime() < deadline) {
        for (MetricBatch batch : MetricRuns.batches(collector)) {
          for (GcEvent e : batch.getGcEventsList()) {
            if (e.getCause().equals("System.gc()")) {
              systemGc = e;
            }
          }
        }
        if (systemGc == null) {
          Thread.sleep(500);
        }
      }
      assertThat(systemGc).as("a GcEvent of the System.gc() of GC_RUN").isNotNull();
      assertThat(systemGc.getCollector()).isNotEmpty();
      assertThat(systemGc.getGc()).isNotEmpty();
      assertThat(systemGc.getHeapBeforeBytes()).isPositive();
      assertThat(systemGc.getPoolsCount()).isBetween(1, 4);
      int events = 0;
      for (MetricBatch batch : MetricRuns.batches(collector)) {
        events += batch.getGcEventsCount();
      }
      System.out.println(
          "[c282-gc] "
              + combo
              + ": "
              + events
              + " GC events, System.gc() "
              + systemGc.getCollector()
              + " "
              + systemGc.getDurationMs()
              + " ms");

      // The crash log scan runs 60 s after the agent start.
      List<CrashReport> reports = crashReports(collector);
      long crashDeadline = started + TimeUnit.SECONDS.toNanos(150);
      while (reports.isEmpty() && System.nanoTime() < crashDeadline) {
        Thread.sleep(1_000);
        reports = crashReports(collector);
      }
      assertThat(reports).as("the planted crash log").hasSize(1);
      // Reported once: nothing more after a while.
      Thread.sleep(3_000);
      assertThat(crashReports(collector)).hasSize(1);
      CrashReport report = reports.get(0);
      assertThat(report.getFileName()).isEqualTo("hs_err_pid31337.log");
      assertThat(report.getPid()).isEqualTo(31337);
      assertThat(report.getSummary()).startsWith("SIGSEGV (0xb)");
      assertThat(report.getBody())
          .contains("Native frames:")
          .contains("j  com.example.Native.copy(JJI)V+0")
          .contains("garbage-first heap")
          .contains("-Ddb.password=****(len=")
          .doesNotContain(SENTINEL)
          .doesNotContain("Registers:")
          .doesNotContain("Environment Variables");
      assertThat(report.toString()).doesNotContain(SENTINEL);
      assertThat(Files.exists(dir.resolve("hs_err_pid31337.log"))).as("never deleted").isTrue();
      System.out.println(
          "[c282-crash] "
              + combo
              + ": reported after "
              + TimeUnit.NANOSECONDS.toSeconds(System.nanoTime() - started)
              + " s, body "
              + report.getBody().length()
              + " chars");
    }
  }
}
