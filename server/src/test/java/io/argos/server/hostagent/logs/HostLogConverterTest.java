/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.hostagent.logs;

import static org.assertj.core.api.Assertions.assertThat;

import com.google.protobuf.ByteString;
import io.argos.server.logs.api.LogLine;
import io.argos.server.logs.api.LogLine.Level;
import io.argos.server.metricstore.api.MetricPoint;
import io.argos.server.otlp.proto.common.v1.AnyValue;
import io.argos.server.otlp.proto.common.v1.KeyValue;
import io.argos.server.otlp.proto.common.v1.KeyValueList;
import io.argos.server.otlp.proto.logs.v1.LogRecord;
import io.argos.server.otlp.proto.logs.v1.ResourceLogs;
import io.argos.server.otlp.proto.logs.v1.ScopeLogs;
import io.argos.server.otlp.proto.logs.v1.SeverityNumber;
import io.argos.server.session.api.IpMode;
import java.time.Instant;
import java.util.HexFormat;
import java.util.List;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/**
 * The conversion of the host agent's OTLP log records into log lines (ADR-0011 C-340, docs/23
 * sections 2.2 to 4, SEC-143): sources, levels, multi-line entries, the journal fields read, and
 * the bounds.
 */
@Tag("req:C-340")
class HostLogConverterTest {

  private static final long NOW = Instant.parse("2026-12-14T01:00:30Z").toEpochMilli();

  private static KeyValue kv(String key, String value) {
    return KeyValue.newBuilder()
        .setKey(key)
        .setValue(AnyValue.newBuilder().setStringValue(value))
        .build();
  }

  private static LogRecord.Builder record(String source, String body) {
    LogRecord.Builder r =
        LogRecord.newBuilder()
            .setObservedTimeUnixNano(TimeUnit.MILLISECONDS.toNanos(NOW - 500))
            .setBody(AnyValue.newBuilder().setStringValue(body));
    if (source != null) {
      r.addAttributes(kv(HostLogConverter.SOURCE_ATTRIBUTE, source));
    }
    return r;
  }

  private static LogLine convert(LogRecord.Builder r) {
    return HostLogConverter.line(1, r.build(), IpMode.MASKED, NOW, null);
  }

  @Test
  @DisplayName(
      "T-SV-756: a file entry keeps its source name and file path; a multi-line entry with a"
          + " Java stack trace is one line (first line message, rest stack, exception class,"
          + " ERROR); the level comes from the severity, else a level word, else INFO; the time"
          + " is the record's, else the observed time")
  void fileEntries() {
    LogRecord.Builder stack =
        record(
                "tomcat",
                """
                2026-12-14 10:00:29 SEVERE [http-nio-8080-exec-1] Request failed
                java.lang.IllegalStateException: order 42 is closed
                \tat com.shop.Orders.close(Orders.java:88)
                \tat com.shop.Api.post(Api.java:12)
                Caused by: java.sql.SQLException: lock wait timeout
                \t... 12 more
                """)
            .addAttributes(kv(HostLogConverter.FILE_ATTRIBUTE, "/opt/shop/logs/catalina.out"));
    LogLine l = convert(stack);
    assertThat(l.source()).isEqualTo("tomcat");
    assertThat(l.file()).isEqualTo("/opt/shop/logs/catalina.out");
    assertThat(l.level()).isEqualTo(Level.ERROR);
    assertThat(l.message())
        .isEqualTo("2026-12-14 10:00:29 SEVERE [http-nio-8080-exec-1] Request failed");
    assertThat(l.stack())
        .startsWith("java.lang.IllegalStateException: order 42 is closed\n\tat com.shop")
        .endsWith("\t... 12 more");
    assertThat(l.exceptionClass()).isEqualTo("java.lang.IllegalStateException");
    assertThat(l.tsMs()).isEqualTo(NOW - 500);
    assertThat(l.attributes()).isEmpty();

    assertThat(convert(record(null, "plain text")).source()).isEqualTo(HostLogConverter.FILE);
    assertThat(convert(record("Bad Name", "x")).source()).isEqualTo(HostLogConverter.FILE);
    assertThat(convert(record("java", "x")).source()).isEqualTo(HostLogConverter.FILE);
    assertThat(convert(record(null, "INFO all good")).level()).isEqualTo(Level.INFO);
    assertThat(convert(record(null, "2026 WARN disk at 91%")).level()).isEqualTo(Level.WARN);
    assertThat(convert(record(null, "{\"level\":\"error\",\"msg\":\"x\"}")).level())
        .isEqualTo(Level.ERROR);
    assertThat(convert(record(null, "ts=1 level=warn msg=x")).level()).isEqualTo(Level.WARN);
    assertThat(convert(record(null, "ERRORS: 0 (Terror)")).level()).isEqualTo(Level.INFO);
    assertThat(
            convert(record(null, "x").setSeverityNumber(SeverityNumber.SEVERITY_NUMBER_WARN))
                .level())
        .isEqualTo(Level.WARN);
    assertThat(
            convert(
                    record(null, "ERROR but severity says info")
                        .setSeverityNumber(SeverityNumber.SEVERITY_NUMBER_INFO))
                .level())
        .isEqualTo(Level.INFO);
    long ts = Instant.parse("2026-12-14T00:59:00Z").toEpochMilli();
    assertThat(convert(record(null, "x").setTimeUnixNano(TimeUnit.MILLISECONDS.toNanos(ts))).tsMs())
        .isEqualTo(ts);
    assertThat(convert(record(null, "line\r\n")).message()).isEqualTo("line");
  }

  @Test
  @DisplayName(
      "T-SV-878: the entries the host agent's recombine rule sends (log line, exception header,"
          + " frames in one body): the first line is the message, the rest the stack, the"
          + " exception class also for java.lang.Exception, java.lang.Error and a header without a"
          + " message, an uncaught 'Exception in thread' trace is ERROR with its class")
  void recombinedEntries() {
    record Case(String body, String message, String exception, Level level) {}
    List<Case> cases =
        List.of(
            new Case(
                """
                2026-12-15 10:00:01.002 ERROR [exec-1] c.e.shop.Orders - Order 7 failed
                java.lang.IllegalStateException: order 7 is broken
                \tat com.example.shop.Orders.place(Orders.java:42)
                \tSuppressed: java.io.IOException: close failed
                \t\t... 2 more
                Caused by: java.sql.SQLException: connection reset
                \t... 5 common frames omitted""",
                "2026-12-15 10:00:01.002 ERROR [exec-1] c.e.shop.Orders - Order 7 failed",
                "java.lang.IllegalStateException",
                Level.ERROR),
            new Case(
                """
                10:00:02.003 [main] WARN  com.example.shop.Shop - a bare exception
                java.lang.Exception: plain
                \tat com.example.shop.Shop.run(Shop.java:1) ~[shop.jar:?]""",
                "10:00:02.003 [main] WARN  com.example.shop.Shop - a bare exception",
                "java.lang.Exception",
                Level.WARN),
            new Case(
                """
                10:00:03.004 [main] ERROR com.example.shop.Shop - too deep
                java.lang.StackOverflowError
                \tat com.example.shop.Tree.walk(Tree.java:12) ~[shop.jar:?]""",
                "10:00:03.004 [main] ERROR com.example.shop.Shop - too deep",
                "java.lang.StackOverflowError",
                Level.ERROR),
            new Case(
                """
                2026-12-15 10:00:04 INFO worker
                java.lang.Error: fatal
                \tat a.B.c(B.java:1)""",
                "2026-12-15 10:00:04 INFO worker",
                "java.lang.Error",
                Level.ERROR),
            new Case(
                """
                2026-12-15T10:00:00.001+09:00 ERROR 1234 --- [main] o.s.b.SpringApplication : run failed
                org.springframework.beans.factory.BeanCreationException: Error creating
                \tat org.springframework.beans.factory.support.Factory.create(F.java:1)
                Caused by: com.example.shop.Config$MissingError: no datasource
                \tat com.example.shop.Config.load(Config.java:2)""",
                "2026-12-15T10:00:00.001+09:00 ERROR 1234 --- [main] o.s.b.SpringApplication : run failed",
                "org.springframework.beans.factory.BeanCreationException",
                Level.ERROR),
            new Case(
                """
                Exception in thread "worker-1" java.lang.NullPointerException: order is null
                \tat com.example.shop.Worker.run(Worker.java:3)""",
                "Exception in thread \"worker-1\" java.lang.NullPointerException: order is null",
                "java.lang.NullPointerException",
                Level.ERROR));
    for (Case c : cases) {
      LogLine l = convert(record("app", c.body()));
      assertThat(l.message()).as(c.body()).isEqualTo(c.message());
      assertThat(l.stack()).as(c.body()).isEqualTo(c.body().substring(c.message().length() + 1));
      assertThat(l.exceptionClass()).as(c.body()).isEqualTo(c.exception());
      assertThat(l.level()).as(c.body()).isEqualTo(c.level());
    }
    // An ordinary line that only mentions an exception name keeps no class and no stack.
    LogLine prose = convert(record("app", "java.lang.Exception thrown somewhere in prose"));
    assertThat(prose.exceptionClass()).isEmpty();
    assertThat(prose.stack()).isEmpty();
  }

  @Test
  @DisplayName(
      "T-SV-756a: an empty record is no line; a message is cut to 8 KiB and a stack to 16 KiB"
          + " (truncated); a record's trace and span ids are kept")
  void bounds() {
    assertThat(convert(record(null, "  "))).isNull();
    assertThat(convert(LogRecord.newBuilder())).isNull();
    LogLine big = convert(record(null, "m".repeat(20_000)));
    assertThat(big.message()).hasSize(HostLogConverter.MAX_MESSAGE);
    assertThat(big.truncated()).isTrue();
    LogLine stack =
        convert(
            record(
                null,
                "boom\njava.lang.RuntimeException: x\n" + "\tat a.B.c(B.java:1)\n".repeat(2_000)));
    assertThat(stack.stack()).hasSize(HostLogConverter.MAX_STACK);
    assertThat(stack.truncated()).isTrue();
    byte[] trace = HexFormat.of().parseHex("0af7651916cd43dd8448eb211c80319c");
    LogLine traced =
        convert(
            record(null, "x")
                .setTraceId(ByteString.copyFrom(trace))
                .setSpanId(ByteString.copyFrom(HexFormat.of().parseHex("00f067aa0ba902b7"))));
    assertThat(traced.traceIdHi()).isEqualTo(0x0af7651916cd43ddL);
    assertThat(traced.traceIdLo()).isEqualTo(0x8448eb211c80319cL);
    assertThat(traced.spanId()).isEqualTo(0x00f067aa0ba902b7L);
  }

  @Test
  @DisplayName(
      "T-SV-757 (SEC-143): a journal entry reads MESSAGE, PRIORITY, SYSLOG_IDENTIFIER and"
          + " _SYSTEMD_UNIT only: the level from the priority (0-3 ERROR, 4 WARN), the logger from"
          + " the identifier; command line, user, process id and every other field are dropped")
  void journal() {
    KeyValueList.Builder fields = KeyValueList.newBuilder();
    fields.addValues(kv("MESSAGE", "Failed password for invalid user from 203.0.113.9"));
    fields.addValues(kv("PRIORITY", "3"));
    fields.addValues(kv("SYSLOG_IDENTIFIER", "sshd"));
    fields.addValues(kv("_SYSTEMD_UNIT", "sshd.service"));
    fields.addValues(kv("_CMDLINE", "/usr/sbin/sshd -D -o ARGOSSEEDCMDLINE"));
    fields.addValues(kv("_PID", "4242"));
    fields.addValues(kv("_UID", "0"));
    fields.addValues(kv("_HOSTNAME", "web-1"));
    LogRecord.Builder r =
        LogRecord.newBuilder()
            .setObservedTimeUnixNano(TimeUnit.MILLISECONDS.toNanos(NOW))
            .setBody(AnyValue.newBuilder().setKvlistValue(fields))
            .addAttributes(kv(HostLogConverter.SOURCE_ATTRIBUTE, "journald"));
    LogLine l = convert(r);
    assertThat(l.source()).isEqualTo(HostLogConverter.JOURNALD);
    assertThat(l.level()).isEqualTo(Level.ERROR);
    assertThat(l.logger()).isEqualTo("sshd");
    assertThat(l.message()).isEqualTo("Failed password for invalid user from 203.0.113.9");
    assertThat(l.attributes())
        .containsOnlyKeys(Attributes.UNIT, Attributes.IDENTIFIER, Attributes.PRIORITY)
        .containsEntry(Attributes.UNIT, "sshd.service");
    assertThat(l.toString()).doesNotContain("ARGOSSEEDCMDLINE").doesNotContain("4242");
    assertThat(l.file()).isEmpty();

    // a map body without the source attribute is the journal too
    LogRecord.Builder warn =
        LogRecord.newBuilder()
            .setBody(
                AnyValue.newBuilder()
                    .setKvlistValue(
                        KeyValueList.newBuilder()
                            .addValues(kv("MESSAGE", "disk almost full"))
                            .addValues(kv("PRIORITY", "4"))
                            .addValues(kv("_SYSTEMD_UNIT", "app.service"))));
    LogLine w = convert(warn);
    assertThat(w.source()).isEqualTo(HostLogConverter.JOURNALD);
    assertThat(w.level()).isEqualTo(Level.WARN);
    assertThat(w.logger()).isEqualTo("app.service");
    assertThat(w.tsMs()).isEqualTo(NOW);
    assertThat(
            convert(
                LogRecord.newBuilder()
                    .setBody(
                        AnyValue.newBuilder()
                            .setKvlistValue(
                                KeyValueList.newBuilder().addValues(kv("PRIORITY", "6"))))))
        .isNull();
  }

  @Test
  @DisplayName(
      "T-SV-758: nginx records become parsed lines (an unparsable one a plain line) and feed the"
          + " nginx log metrics; records of a request are counted")
  void nginx() {
    NginxLogMetrics metrics = new NginxLogMetrics();
    long t = Instant.parse("2026-12-14T01:00:00Z").toEpochMilli();
    ResourceLogs rl =
        ResourceLogs.newBuilder()
            .addScopeLogs(
                ScopeLogs.newBuilder()
                    .addLogRecords(
                        record(
                            "nginx",
                            "10.0.0.1 - - [14/Dec/2026:10:00:00 +0900] \"GET /a HTTP/1.1\" 503"
                                + " 0 \"-\" \"x\" rt=0.250"))
                    .addLogRecords(
                        record(
                            "nginx",
                            "10.0.0.1 - - [14/Dec/2026:10:00:01 +0900] \"GET /b HTTP/1.1\" 200"
                                + " 10 \"-\" \"x\" rt=0.050"))
                    .addLogRecords(record("nginx", "garbage line"))
                    .addLogRecords(
                        record(
                            "nginx_error",
                            "2026/12/14 10:00:02 [crit] 1#1: *1 SSL_do_handshake() failed while"
                                + " SSL handshaking to upstream"))
                    .addLogRecords(record("nginx", "")))
            .build();
    HostLogConverter.Converted c =
        HostLogConverter.convert(7, List.of(rl), IpMode.MASKED, t + 30_000, metrics);
    assertThat(HostLogConverter.records(List.of(rl))).isEqualTo(5);
    assertThat(c.empty()).isEqualTo(1);
    assertThat(c.lines()).hasSize(4);
    LogLine first = c.lines().get(0);
    assertThat(first.source()).isEqualTo("nginx");
    assertThat(first.level()).isEqualTo(Level.ERROR);
    assertThat(first.tsMs()).isEqualTo(t);
    assertThat(first.attributes()).containsEntry(Attributes.CLIENT_IP, "10.0.0.0");
    assertThat(c.lines().get(2).message()).isEqualTo("garbage line");
    assertThat(c.lines().get(2).level()).isEqualTo(Level.INFO);
    LogLine error = c.lines().get(3);
    assertThat(error.source()).isEqualTo("nginx_error");
    assertThat(error.level()).isEqualTo(Level.ERROR);
    assertThat(error.attributes()).containsEntry(Attributes.UPSTREAM_FAILURE, "tls_handshake");
    List<MetricPoint> points = metrics.drainAll();
    assertThat(points)
        .filteredOn(p -> p.name().equals(NginxLogMetrics.REQUESTS))
        .extracting(p -> p.labels().get("status_class") + "=" + p.value())
        .containsExactlyInAnyOrder("5xx=1.0", "2xx=1.0");
    assertThat(points).allMatch(p -> p.entityId() == 7);
  }
}
