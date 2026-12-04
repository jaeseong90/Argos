/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.crash;

import io.argos.proto.ProtocolLimits;
import io.argos.proto.v1.CrashReport;
import io.argos.server.secrets.EnvelopeCipher;
import io.argos.server.secrets.SecretField;
import io.argos.server.secrets.SecretUnavailableException;
import io.argos.server.session.api.CrashReportSink;
import io.argos.server.storage.postgres.crash.CrashReportRepository;
import io.argos.server.storage.postgres.crash.CrashReportRepository.CrashRow;
import io.argos.server.storage.postgres.crash.CrashReportRepository.NewReport;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.zip.GZIPInputStream;
import java.util.zip.GZIPOutputStream;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.DisposableBean;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import tools.jackson.databind.json.JsonMapper;

/**
 * The JVM crash reports of the instances (ADR-0010 C-282 (2), 12 §4.5).
 *
 * <ul>
 *   <li>{@link #onReport} (the session stream's thread) hands each {@code CrashReport} to one
 *       worker thread ({@code argos-crash-reports}, queue of {@value #QUEUE_CAPACITY}; a full queue
 *       drops the report, which the next agent start reports again).
 *   <li>{@link #store}: the file is stored once per (instance, file name, size, modification time);
 *       the body is gzip-compressed and encrypted with the {@link EnvelopeCipher} (associated data
 *       {@code crash_reports:body_enc:<id>}, like command results, 16 §8.3) and an {@code events}
 *       row {@code crash} is written at the crash time (the file's {@code Time:}, else its
 *       modification time; a time more than 5 minutes ahead of the server is the server's now).
 *       Without a master key nothing is stored (WARN).
 *   <li>{@link #body}: the decrypted body for the API (operator and above).
 *   <li>The retention job deletes reports {@value #RETENTION_DAYS} days after they were received.
 * </ul>
 *
 * Log lines carry ids and exception types only (the body and the summary are collected data).
 */
@Component
public class CrashReportService implements CrashReportSink, DisposableBean {

  /** Reports waiting for the worker at most. */
  static final int QUEUE_CAPACITY = 64;

  /** Days a report is kept after it was received. */
  public static final int RETENTION_DAYS = 90;

  /** A crash time this far ahead of the server clock is replaced by the server's now. */
  static final Duration FUTURE_SKEW = Duration.ofMinutes(5);

  /** Reports of one instance listed at most. */
  public static final int MAX_LIST = 100;

  private static final Logger LOG = LoggerFactory.getLogger(CrashReportService.class);
  private static final JsonMapper JSON = JsonMapper.builder().build();

  private final CrashReportRepository repository;
  private final EnvelopeCipher cipher;
  private final Clock clock;
  private final ThreadPoolExecutor worker;
  private final AtomicLong dropped = new AtomicLong();

  public CrashReportService(CrashReportRepository repository, EnvelopeCipher cipher, Clock clock) {
    this.repository = repository;
    this.cipher = cipher;
    this.clock = clock;
    this.worker =
        new ThreadPoolExecutor(
            1,
            1,
            30,
            TimeUnit.SECONDS,
            new ArrayBlockingQueue<>(QUEUE_CAPACITY),
            r -> {
              Thread t = new Thread(r, "argos-crash-reports");
              t.setDaemon(true);
              return t;
            },
            (r, executor) -> dropped.incrementAndGet());
    this.worker.allowCoreThreadTimeOut(true);
  }

  @Override
  public void onReport(int appId, String env, int instanceId, CrashReport report) {
    worker.execute(
        () -> {
          try {
            store(appId, env, instanceId, report);
          } catch (RuntimeException e) {
            LOG.warn(
                "A JVM crash report of instance {} was not stored: {}",
                instanceId,
                e.getClass().getSimpleName());
          }
        });
  }

  /**
   * Stores one report: the new report id, or empty when the file was already stored or no master
   * key is configured.
   */
  public Optional<Long> store(int appId, String env, int instanceId, CrashReport report) {
    if (!cipher.available()) {
      LOG.warn(
          "A JVM crash report of instance {} was not stored: no master key to encrypt it",
          instanceId);
      return Optional.empty();
    }
    Instant now = clock.instant();
    Instant mtime = Instant.ofEpochMilli(Math.max(0L, report.getFileMtimeMs()));
    Instant crashTs =
        report.getCrashTsMs() > 0 ? Instant.ofEpochMilli(report.getCrashTsMs()) : mtime;
    if (crashTs.isAfter(now.plus(FUTURE_SKEW))) {
      crashTs = now;
    }
    byte[] plain = report.getBody().getBytes(StandardCharsets.UTF_8);
    byte[] compressed = gzip(plain);
    String summary = report.getSummary();
    NewReport row =
        new NewReport(
            appId,
            env == null ? "" : env,
            instanceId,
            report.getFileName(),
            report.getFileSize(),
            mtime,
            crashTs,
            Integer.toUnsignedLong(report.getPid()),
            summary,
            plain.length,
            report.getTruncated(),
            now);
    Optional<Long> id =
        repository.insert(
            row,
            rowId -> SecretField.CRASH_REPORT.encrypt(cipher, compressed, Long.toString(rowId)),
            rowId -> detail(rowId, row));
    Arrays.fill(plain, (byte) 0);
    id.ifPresent(value -> LOG.info("Stored JVM crash report {} of instance {}", value, instanceId));
    return id;
  }

  /** The event detail: ids and the masked first error line (shown with the instance's events). */
  static String detail(long id, NewReport row) {
    Map<String, Object> detail = new LinkedHashMap<>();
    detail.put("crash_id", id);
    detail.put("file_name", row.fileName());
    detail.put("pid", row.pid());
    detail.put("summary", row.summary());
    return JSON.writeValueAsString(detail);
  }

  /** The reports of an instance, newest first. */
  public List<CrashRow> list(int instanceId) {
    return repository.list(instanceId, MAX_LIST);
  }

  /** One report of an instance, without its body. */
  public Optional<CrashRow> find(int instanceId, long id) {
    return repository.find(instanceId, id);
  }

  /**
   * The decrypted body of report {@code id}.
   *
   * @throws SecretUnavailableException when the key that encrypted it is not loaded
   */
  public String body(long id) {
    String envelope = repository.envelope(id).orElse(null);
    if (envelope == null) {
      return "";
    }
    byte[] compressed = SecretField.CRASH_REPORT.decrypt(cipher, envelope, Long.toString(id));
    byte[] plain = gunzip(compressed);
    try {
      return new String(plain, StandardCharsets.UTF_8);
    } finally {
      Arrays.fill(plain, (byte) 0);
    }
  }

  /** Reports of an application (or one instance) in a window (alert metric {@code jvm_crashes}). */
  public long count(int appId, Integer instanceId, Instant from, Instant to) {
    return repository.count(appId, instanceId, from, to);
  }

  /** The daily retention: reports received more than {@value #RETENTION_DAYS} days ago. */
  @Scheduled(fixedDelayString = "PT24H", initialDelayString = "PT25M")
  public void retention() {
    try {
      int deleted =
          repository.deleteReceivedBefore(clock.instant().minus(Duration.ofDays(RETENTION_DAYS)));
      if (deleted > 0) {
        LOG.info("Deleted {} JVM crash reports older than {} days", deleted, RETENTION_DAYS);
      }
    } catch (RuntimeException e) {
      LOG.warn("JVM crash report retention failed: {}", e.getClass().getSimpleName());
    }
  }

  /** Reports dropped because the worker queue was full. */
  public long dropped() {
    return dropped.get();
  }

  @Override
  public void destroy() {
    worker.shutdown();
    try {
      worker.awaitTermination(5, TimeUnit.SECONDS);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
    }
  }

  static byte[] gzip(byte[] plain) {
    ByteArrayOutputStream out = new ByteArrayOutputStream(Math.max(64, plain.length / 4));
    try (GZIPOutputStream gz = new GZIPOutputStream(out)) {
      gz.write(plain);
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
    return out.toByteArray();
  }

  /** Decompresses at most the body cap (more is not a stored body). */
  static byte[] gunzip(byte[] compressed) {
    try (InputStream in = new GZIPInputStream(new ByteArrayInputStream(compressed))) {
      byte[] out = in.readNBytes(ProtocolLimits.MAX_CRASH_BODY_BYTES + 1);
      if (out.length > ProtocolLimits.MAX_CRASH_BODY_BYTES) {
        throw new IllegalStateException("A stored crash report body is larger than its cap");
      }
      return out;
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    } finally {
      Arrays.fill(compressed, (byte) 0);
    }
  }
}
