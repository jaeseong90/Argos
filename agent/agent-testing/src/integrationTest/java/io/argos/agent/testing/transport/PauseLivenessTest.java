/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.agent.testing.transport;

import static org.assertj.core.api.Assertions.assertThat;

import com.google.protobuf.Descriptors.FieldDescriptor;
import com.google.protobuf.Message;
import io.argos.agent.testing.collector.FakeCollector;
import io.argos.agent.testing.collector.HeartbeatRecord;
import io.argos.agent.testing.launcher.AppLauncher;
import io.argos.agent.testing.launcher.Jdk;
import io.argos.agent.testing.launcher.RunningApp;
import io.argos.agent.testing.launcher.SampleApp;
import io.argos.agent.testing.log.AgentLogAssert;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.CleanupMode;
import org.junit.jupiter.api.io.TempDir;

/**
 * T-AG-126 (ADR-0011 C-320, 10 §20.3): the liveness signals of a real agent in a paused JVM,
 * against a {@link FakeCollector} that asks for a 5 s heartbeat (the new server's interval).
 *
 * <ul>
 *   <li>a: the JVM is stopped with {@code SIGSTOP} for 15 s and continued: the first heartbeat
 *       after the resume is early ({@code early = true}) and reports {@code stall_max_ms >= 15,000}
 *       (the watch tick's delay). Linux only ({@code kill -STOP}); skipped with the reason
 *       elsewhere.
 *   <li>b: with the Serial collector a full GC ({@code jcmd GC.run}) is reported by the next
 *       heartbeat as {@code gc_pause_max_ms > 0} with {@code gc_pause_total_ms >= gc_pause_max_ms}
 *       and a heap-after-GC share in permille; any operating system.
 * </ul>
 */
@Tag("req:F-S28")
@Tag("req:C-320")
class PauseLivenessTest {

  /** Seconds the JVM stays stopped (T-AG-126a). */
  private static final int STOP_SECONDS = 15;

  @TempDir(cleanup = CleanupMode.NEVER)
  Path work;

  @AfterEach
  void deleteRun() {
    TransportRuns.deleteRun(work);
  }

  private static boolean linux() {
    return System.getProperty("os.name", "").toLowerCase(Locale.ROOT).startsWith("linux");
  }

  private RunningApp jarApp(FakeCollector collector, String run, String... jvmOptions)
      throws Exception {
    String combo = TransportRuns.firstJarCombo();
    Assumptions.assumeTrue(combo != null, "no jar app in -Pagent.e2e");
    return AppLauncher.of(
            SampleApp.named(TransportRuns.appOf(combo)), Jdk.of(TransportRuns.jdkOf(combo)))
        .withAgent(TransportRuns.releaseJar())
        .withJvmOptions(jvmOptions)
        .collector(collector)
        .workDir(work.resolve(run))
        .start(Duration.ofMinutes(4));
  }

  private static long field(HeartbeatRecord record, String name) {
    // The record holds the session envelope (AgentMessage); its heartbeat field is the Heartbeat.
    Message envelope = record.heartbeat();
    FieldDescriptor inner = envelope.getDescriptorForType().findFieldByName("heartbeat");
    Message hb =
        inner != null && inner.getJavaType() == FieldDescriptor.JavaType.MESSAGE
            ? (Message) envelope.getField(inner)
            : envelope;
    FieldDescriptor f = hb.getDescriptorForType().findFieldByName(name);
    assertThat(f).as("Heartbeat." + name + " (11 §4.2, C-320)").isNotNull();
    Object value = hb.getField(f);
    if (value instanceof Boolean b) {
      return b ? 1 : 0;
    }
    return Integer.toUnsignedLong(((Number) value).intValue());
  }

  /** The first heartbeat received at or after {@code after}, waiting up to {@code timeout}. */
  private static HeartbeatRecord firstAfter(
      FakeCollector collector, Instant after, Duration timeout) throws InterruptedException {
    long deadline = System.nanoTime() + timeout.toNanos();
    while (System.nanoTime() < deadline) {
      List<HeartbeatRecord> all = collector.heartbeats();
      for (HeartbeatRecord r : all) {
        if (!r.receivedAt().isBefore(after)) {
          return r;
        }
      }
      TimeUnit.MILLISECONDS.sleep(100);
    }
    throw new AssertionError("no heartbeat after " + after + " within " + timeout);
  }

  private static void signal(long pid, String sig) throws Exception {
    Process p = new ProcessBuilder("kill", "-" + sig, Long.toString(pid)).inheritIO().start();
    assertThat(p.waitFor(10, TimeUnit.SECONDS)).isTrue();
    assertThat(p.exitValue()).as("kill -%s %d", sig, pid).isZero();
  }

  @Test
  @DisplayName(
      "T-AG-126a SIGSTOP 15 s then SIGCONT: the first heartbeat after the resume is early and"
          + " reports stall_max_ms >= 15,000 (Linux only)")
  void stoppedJvmReportsTheStall() throws Exception {
    Assumptions.assumeTrue(linux(), "SIGSTOP needs Linux (T-AG-126a); skipped on this OS");
    try (FakeCollector collector =
            FakeCollector.builder().tls(true).tlsDirectory(work).heartbeatIntervalS(5).start();
        RunningApp app = jarApp(collector, "sigstop")) {
      assertThat(collector.awaitSessions(1, Duration.ofSeconds(60))).isNotEmpty();
      collector.awaitHeartbeats(2, Duration.ofSeconds(30));
      signal(app.pid(), "STOP");
      TimeUnit.SECONDS.sleep(STOP_SECONDS);
      Instant resumed = Instant.now();
      signal(app.pid(), "CONT");
      HeartbeatRecord first = firstAfter(collector, resumed, Duration.ofSeconds(10));
      long stall = field(first, "stall_max_ms");
      long early = field(first, "early");
      System.out.printf(
          Locale.ROOT,
          "[jp0-liveness] sigstop stop_s=%d stall_max_ms=%d early=%d%n",
          STOP_SECONDS,
          stall,
          early);
      assertThat(early).as("the first heartbeat after the resume is early").isEqualTo(1);
      assertThat(stall).isGreaterThanOrEqualTo(STOP_SECONDS * 1_000L);
      assertThat(app.isAlive()).isTrue();
      AgentLogAssert.assertThatAgentLog(app.agentLog()).hasNoErrors();
    }
  }

  @Test
  @DisplayName(
      "T-AG-126b Serial GC: a full GC (jcmd GC.run) is reported by the next heartbeat as"
          + " gc_pause_max_ms > 0, gc_pause_total_ms >= gc_pause_max_ms and heap after GC in"
          + " permille")
  void fullGcIsReported() throws Exception {
    try (FakeCollector collector =
            FakeCollector.builder().tls(true).tlsDirectory(work).heartbeatIntervalS(5).start();
        RunningApp app = jarApp(collector, "serial-gc", "-XX:+UseSerialGC", "-Xmx512m")) {
      assertThat(collector.awaitSessions(1, Duration.ofSeconds(60))).isNotEmpty();
      collector.awaitHeartbeats(2, Duration.ofSeconds(30));
      Instant before = Instant.now();
      app.jcmd().gcRun();
      long max = 0;
      long total = 0;
      long heap = 0;
      long deadline = System.nanoTime() + Duration.ofSeconds(20).toNanos();
      while (max == 0 && System.nanoTime() < deadline) {
        HeartbeatRecord next = firstAfter(collector, before, Duration.ofSeconds(15));
        before = next.receivedAt().plusMillis(1);
        max = field(next, "gc_pause_max_ms");
        total = field(next, "gc_pause_total_ms");
        heap = field(next, "heap_after_gc_permille");
      }
      System.out.printf(
          Locale.ROOT,
          "[jp0-liveness] serial-gc gc_pause_max_ms=%d gc_pause_total_ms=%d"
              + " heap_after_gc_permille=%d%n",
          max,
          total,
          heap);
      assertThat(max).as("a full Serial GC pauses the JVM").isPositive();
      assertThat(total).isGreaterThanOrEqualTo(max);
      assertThat(heap).isBetween(1L, 1_000L);
      AgentLogAssert.assertThatAgentLog(app.agentLog()).hasNoErrors();
    }
  }
}
