/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.logs;

import static org.assertj.core.api.Assertions.assertThat;

import com.google.protobuf.ByteString;
import io.argos.server.config.ArgosProperties;
import io.argos.server.logs.api.LogIntake;
import io.argos.server.logs.api.LogLine;
import io.argos.server.logs.api.LogOrigin;
import io.argos.server.session.api.IpMode;
import io.argos.server.storage.api.BlockToken;
import io.argos.server.storage.api.Table;
import io.argos.server.storage.clickhouse.BlockInserter;
import io.argos.server.storage.clickhouse.RowBinaryBuffer;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.util.unit.DataSize;

/**
 * The log component (ADR-0010 C-280 (6), (10)): quotas per instance and application, the bounded
 * queue, its own writer with one deduplication token per block and retries, the D-15 guard, the
 * second masking, and its counters.
 */
@Tag("req:F-S13")
@Tag("req:D-13")
class LogIngestServiceTest {

  private final SimpleMeterRegistry registry = new SimpleMeterRegistry();
  private final AtomicLong nanos = new AtomicLong(1_000_000_000L);
  private LogIngestService service;

  @AfterEach
  void stop() {
    if (service != null) {
      service.stop();
    }
  }

  private LogIngestService service(int instanceRate, int appRate, int queueRows) {
    ArgosProperties.Logs settings =
        new ArgosProperties.Logs(
            instanceRate,
            appRate,
            queueRows,
            DataSize.ofMegabytes(64),
            Duration.ofMillis(20),
            1_000);
    service = new LogIngestService(settings, null, registry, nanos::get);
    return service;
  }

  private static LogOrigin origin(int app, int instance, long receivedMs) {
    return new LogOrigin("grpc", app, "prod", instance, IpMode.MASKED, receivedMs, 0);
  }

  private static LogLine line(long tsMs, String message) {
    return new LogLine(
        tsMs,
        LogLine.Level.ERROR,
        "com.app.X",
        "main",
        message,
        7L,
        1L,
        2L,
        3L,
        "",
        "",
        false,
        Map.of());
  }

  private static List<LogLine> lines(int n, long tsMs) {
    List<LogLine> out = new ArrayList<>();
    for (int i = 0; i < n; i++) {
      out.add(line(tsMs, "line " + i));
    }
    return out;
  }

  private double dropped(String reason) {
    return registry.get("argos.logs.dropped").tag("reason", reason).counter().count();
  }

  @Test
  @DisplayName("T-SV-063b quotas: per instance (twice the rate) and per application")
  void quotas() {
    LogIngestService s = service(100, 250, 10_000);
    long now = System.currentTimeMillis();
    LogIntake.Result first = s.accept(origin(1, 10, now), lines(300, now));
    assertThat(first.accepted()).isEqualTo(200); // instance bucket: 2 x 100
    assertThat(first.dropped()).isEqualTo(100);
    LogIntake.Result second = s.accept(origin(1, 11, now), lines(300, now));
    assertThat(second.accepted()).isEqualTo(200);
    LogIntake.Result third = s.accept(origin(1, 12, now), lines(300, now));
    assertThat(third.accepted()).isEqualTo(100); // app bucket: 2 x 250 = 500 in all
    assertThat(dropped("quota")).isEqualTo(400);
    nanos.addAndGet(1_000_000_000L);
    assertThat(s.accept(origin(2, 20, now), lines(10, now)).accepted()).isEqualTo(10);
  }

  @Test
  @DisplayName("T-SV-063c a full queue drops new lines and counts them")
  void queueFull() {
    LogIngestService s = service(10_000, 10_000, 5);
    long now = System.currentTimeMillis();
    LogIntake.Result r = s.accept(origin(1, 1, now), lines(8, now));
    assertThat(r.accepted()).isEqualTo(5);
    assertThat(r.dropped()).isEqualTo(3);
    assertThat(dropped("queue_full")).isEqualTo(3);
    assertThat(s.queuedRows()).isEqualTo(5);
  }

  @Test
  @DisplayName("T-SV-063d the writer inserts blocks into logs, masked, with a token per block")
  void writer() throws Exception {
    LogIngestService s = service(10_000, 10_000, 10_000);
    Recording inserter = new Recording(0);
    s.start(inserter);
    long now = System.currentTimeMillis();
    List<LogLine> batch = new ArrayList<>(lines(3, now));
    batch.add(line(now, "user kim@example.com password=secret"));
    batch.add(line(now - Duration.ofDays(8).toMillis(), "too old"));
    s.accept(origin(5, 50, now), batch);
    awaitWritten(4);
    assertThat(inserter.tables).containsOnly(Table.LOGS);
    String bytes = inserter.blocks.get(0).toString(StandardCharsets.UTF_8);
    assertThat(bytes).contains("user <email> password=****").doesNotContain("kim@example.com");
    assertThat(bytes)
        .startsWith(RowBinaryBuffer.header(Table.LOGS).toString(StandardCharsets.UTF_8));
    assertThat(dropped("timestamp")).isEqualTo(1);
  }

  @Test
  @DisplayName("T-SV-063e a failed insert is retried with the same token, written once")
  void retry() throws Exception {
    LogIngestService s = service(10_000, 10_000, 10_000);
    s.backoffMinMs(1);
    Recording inserter = new Recording(2);
    s.start(inserter);
    long now = System.currentTimeMillis();
    s.accept(origin(5, 50, now), lines(2, now));
    awaitWritten(2);
    assertThat(inserter.attempts.get()).isEqualTo(3);
    assertThat(inserter.tokens).hasSize(3);
    assertThat(inserter.tokens.stream().map(BlockToken::value).distinct()).hasSize(1);
    assertThat(registry.get("argos.logs.insert.errors").counter().count()).isEqualTo(2);
  }

  @Test
  @DisplayName(
      "T-SV-762: a host agent line (ADR-0011 C-340) is written with its host entity, source, file"
          + " and attributes, the attribute values masked like the message; the application"
          + " quotas do not apply to host lines (the intake's host budgets do) and hasRoom tells"
          + " whether the queue takes a request")
  void hostLines() throws Exception {
    LogIngestService s = service(1, 1, 10);
    Recording inserter = new Recording(0);
    s.start(inserter);
    long now = System.currentTimeMillis();
    LogLine host =
        new LogLine(
            now,
            LogLine.Level.WARN,
            "nginx",
            "",
            "GET /x 404 from ARGOS_SEED_HOSTLOG kim@example.com",
            0,
            0,
            0,
            0,
            "",
            "",
            false,
            Map.of(),
            "nginx",
            "/var/log/nginx/access.log",
            Map.of("http.status", "404", "http.user_agent", "curl kim@example.com"));
    List<LogLine> batch = new ArrayList<>();
    for (int i = 0; i < 5; i++) {
      batch.add(host);
    }
    LogIntake.Result r =
        s.accept(LogOrigin.host("otlp", 0xFFFF_0000_0000_0001L, "prod", IpMode.MASKED, now), batch);
    // quotas of 1 line a second would keep 2 of 5 application lines
    assertThat(r.accepted()).isEqualTo(5);
    assertThat(dropped("quota")).isZero();
    awaitWritten(5);
    String bytes = inserter.blocks.get(0).toString(StandardCharsets.ISO_8859_1);
    assertThat(bytes)
        .contains("/var/log/nginx/access.log")
        .contains("http.status")
        .contains("curl <email>")
        .doesNotContain("kim@example.com");
    // entity_id 0xFFFF000000000001 little-endian in the row
    assertThat(bytes)
        .contains(new String(new byte[] {1, 0, 0, 0, 0, 0, -1, -1}, StandardCharsets.ISO_8859_1));
    assertThat(s.hasRoom(5, 1_000)).isTrue();
    assertThat(s.hasRoom(11, 1_000)).isFalse();
    assertThat(LogOrigin.host("otlp", 1, "", IpMode.OFF, now).host()).isTrue();
    assertThat(origin(1, 1, now).host()).isFalse();
  }

  private void awaitWritten(double expected) throws InterruptedException {
    long deadline = System.nanoTime() + Duration.ofSeconds(10).toNanos();
    while (System.nanoTime() < deadline) {
      if (registry.get("argos.logs.written").counter().count() >= expected) {
        return;
      }
      Thread.sleep(10);
    }
    assertThat(registry.get("argos.logs.written").counter().count()).isEqualTo(expected);
  }

  /** A fake ClickHouse: fails the first {@code failures} inserts, records the rest. */
  private static final class Recording implements BlockInserter {
    final List<Table> tables = new CopyOnWriteArrayList<>();
    final List<ByteString> blocks = new CopyOnWriteArrayList<>();
    final List<BlockToken> tokens = new CopyOnWriteArrayList<>();
    final AtomicInteger attempts = new AtomicInteger();
    private final int failures;

    Recording(int failures) {
      this.failures = failures;
    }

    @Override
    public void insert(Table table, BlockToken token, ByteString rowBinary) throws Exception {
      tokens.add(token);
      if (attempts.incrementAndGet() <= failures) {
        throw new java.io.IOException("ClickHouse unavailable");
      }
      tables.add(table);
      blocks.add(rowBinary);
    }
  }
}
