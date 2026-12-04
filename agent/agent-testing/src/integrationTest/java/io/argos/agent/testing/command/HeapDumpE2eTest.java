/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.agent.testing.command;

import static org.assertj.core.api.Assertions.assertThat;

import io.argos.agent.testing.collector.BatchKind;
import io.argos.agent.testing.collector.CommandOutcome;
import io.argos.agent.testing.collector.FakeCollector;
import io.argos.agent.testing.collector.ReceivedArtifact;
import io.argos.agent.testing.collector.ReceivedBatch;
import io.argos.agent.testing.launcher.RunningApp;
import java.io.BufferedInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.time.Duration;
import java.time.Instant;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.stream.Stream;
import java.util.zip.GZIPInputStream;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * {@code HEAP_DUMP} on a real sample application (F-A39, ADR-0010 C-282 (3), T-AG-086j): shop-boot3
 * with a small heap ({@code -Xmx256m}) and {@code diagnostics.heap-dump.enabled=true} in its local
 * configuration answers {@code OK dumping}, writes a real HotSpot heap dump and uploads it over
 * {@code UploadArtifact} to the {@link FakeCollector}: a valid gzip whose content starts with the
 * HPROF header {@code JAVA PROFILE} and holds a sentinel the application JVM carries in its heap,
 * in messages of at most 1 MiB at no more than the configured rate. Requests sent to the
 * application during the upload keep producing transaction batches (the upload does not starve the
 * telemetry), and the local file is gone after the acknowledgement.
 */
@Tag("req:F-A39")
@Tag("req:SEC-94")
class HeapDumpE2eTest {
  /** The upload rate of this run (bytes per second): slow enough to watch batches meanwhile. */
  private static final long RATE = 2L << 20;

  @TempDir Path work;

  @Test
  @DisplayName(
      "T-AG-086j a real heap dump: gzip hprof with the JAVA PROFILE header and the heap's"
          + " sentinel, <= 1 MiB messages at the rate cap, transactions keep flowing during the"
          + " upload, local file deleted")
  void realHeapDump() throws Exception {
    List<Integer> jdks = CommandRuns.shopJdks();
    Assumptions.assumeFalse(jdks.isEmpty(), "no shop-boot3@<jdk> in -Pagent.e2e");
    int jdk = jdks.get(jdks.size() - 1);
    Path dumps = Files.createDirectories(work.resolve("dumps"));
    String sentinel = "ARGOSHEAPSENTINEL" + UUID.randomUUID().toString().replace("-", "");
    Map<String, String> settings = new LinkedHashMap<>();
    settings.put("diagnostics.heap-dump.enabled", "true");
    settings.put("diagnostics.heap-dump.dir", dumps.toString());
    settings.put("diagnostics.heap-dump.max-rate", Long.toString(RATE));
    try (FakeCollector collector = FakeCollector.builder().tls(true).start()) {
      RunningApp app =
          CommandRuns.shop(work.resolve("app"), jdk, collector, settings)
              .jvmOptions("-Xmx256m", "-Dsample.heap-sentinel=" + sentinel)
              .start(Duration.ofMinutes(4));
      try {
        CommandRuns.awaitEstablished(app, collector);
        for (int i = 0; i < 5; i++) {
          assertThat(app.get("/api/orders/1").status()).isEqualTo(200);
        }
        CommandOutcome outcome = CommandRuns.run(collector, "HEAP_DUMP", Map.of());
        assertThat(outcome.status()).as(outcome.error()).isEqualTo("OK");
        assertThat(outcome.payloadText()).contains("\"state\":\"dumping\"");
        String id = outcome.commandId();

        // Load during the upload: one request every 100 ms until the trailer arrives.
        long deadline = System.nanoTime() + Duration.ofMinutes(5).toNanos();
        int requests = 0;
        ReceivedArtifact artifact = null;
        while (System.nanoTime() < deadline) {
          assertThat(app.get("/api/orders/1").status()).isEqualTo(200);
          requests++;
          artifact = collector.awaitArtifact(id, Duration.ofMillis(100));
          if (artifact != null) {
            break;
          }
        }
        assertThat(artifact).as("the upload of %s within 5 minutes", id).isNotNull();
        assertThat(artifact.end()).as(artifact.detail()).isEqualTo("ARTIFACT_END_COMPLETE");
        assertThat(artifact.kind()).isEqualTo("ARTIFACT_KIND_HEAP_DUMP");
        assertThat(artifact.contentEncoding()).isEqualTo("gzip");
        assertThat(artifact.fileName()).isEqualTo("argos-heap-" + id + ".hprof");
        assertThat(artifact.bytes()).isEqualTo(artifact.encodedBytes()).isPositive();
        assertThat(artifact.largestMessage()).isLessThanOrEqualTo(1 << 20);
        assertThat(artifact.lastSourceOffset()).isEqualTo(artifact.sourceBytes());
        byte[] digest =
            MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(artifact.file()));
        assertThat(artifact.sha256()).isEqualTo(HexFormat.of().formatHex(digest));

        // The rate cap: the data took at least (bytes - one chunk) / rate.
        Duration upload = Duration.between(artifact.firstDataAt(), artifact.lastDataAt());
        long minimumMs = Math.max(0L, (artifact.bytes() - (1 << 20)) * 1000L / RATE);
        assertThat(upload.toMillis())
            .as("upload time at %d B/s", RATE)
            .isGreaterThanOrEqualTo(minimumMs * 9 / 10);

        // Telemetry during the upload: transaction batches kept arriving.
        long during = 0;
        for (ReceivedBatch batch : collector.batches(BatchKind.TRANSACTIONS)) {
          Instant at = batch.receivedAt();
          if (!at.isBefore(artifact.firstDataAt()) && !at.isAfter(artifact.lastDataAt())) {
            during++;
          }
        }
        System.out.println(
            "[t-ag-086j] jdk="
                + jdk
                + " source="
                + artifact.sourceBytes()
                + " encoded="
                + artifact.bytes()
                + " messages="
                + artifact.dataMessages()
                + " upload_ms="
                + upload.toMillis()
                + " requests="
                + requests
                + " tx_batches_during_upload="
                + during);
        if (upload.toMillis() >= 2_000) {
          assertThat(during)
              .as("transaction batches received while the heap dump was uploading")
              .isGreaterThanOrEqualTo(upload.toMillis() / 1_000 / 2);
        }

        // A real HPROF with the heap's sentinel.
        assertThat(head(artifact.file(), 18)).isEqualTo("JAVA PROFILE 1.0.2");
        assertThat(contains(artifact.file(), sentinel.getBytes(StandardCharsets.ISO_8859_1)))
            .as("the sentinel of the application's heap is in the dump")
            .isTrue();

        // The local file is deleted after the acknowledgement.
        long fileDeadline = System.nanoTime() + Duration.ofSeconds(20).toNanos();
        while (hprofFiles(dumps) > 0 && System.nanoTime() < fileDeadline) {
          Thread.sleep(100);
        }
        assertThat(hprofFiles(dumps)).as("heap dump files left in %s", dumps).isZero();
        assertThat(app.agentLog()).contains("heap dump uploaded:");
      } finally {
        app.close();
        CommandRuns.keepEvidence("heapdump-" + jdk, app);
      }
    }
  }

  private static long hprofFiles(Path dir) throws IOException {
    try (Stream<Path> files = Files.list(dir)) {
      return files.filter(p -> p.getFileName().toString().endsWith(".hprof")).count();
    }
  }

  private static String head(Path gz, int bytes) throws IOException {
    try (InputStream in = new GZIPInputStream(Files.newInputStream(gz))) {
      return new String(in.readNBytes(bytes), StandardCharsets.ISO_8859_1);
    }
  }

  /** Whether the gunzipped content of {@code gz} contains {@code needle} (streamed). */
  static boolean contains(Path gz, byte[] needle) throws IOException {
    try (InputStream in =
        new BufferedInputStream(new GZIPInputStream(Files.newInputStream(gz)), 1 << 16)) {
      int matched = 0;
      int b;
      while ((b = in.read()) >= 0) {
        if (b == (needle[matched] & 0xff)) {
          matched++;
          if (matched == needle.length) {
            return true;
          }
        } else {
          matched = b == (needle[0] & 0xff) ? 1 : 0;
        }
      }
      return false;
    }
  }
}
