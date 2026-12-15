/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.logs;

import com.google.protobuf.ByteString;
import io.argos.server.config.ArgosProperties;
import io.argos.server.logs.api.LogIntake;
import io.argos.server.logs.api.LogLine;
import io.argos.server.logs.api.LogOrigin;
import io.argos.server.storage.api.BlockToken;
import io.argos.server.storage.api.Table;
import io.argos.server.storage.clickhouse.BlockInserter;
import io.argos.server.storage.clickhouse.ClickHouseBlockInserter;
import io.argos.server.storage.clickhouse.RowBinaryBuffer;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.LongSupplier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.SmartLifecycle;
import org.springframework.stereotype.Component;

/**
 * The log component of the server (ADR-0010 C-280 (6), (10); 12 §3.10): one {@link LogIntake} for
 * every intake, with its own quota, queue, ClickHouse writer and self metrics, apart from the WAL,
 * the ingest dispatcher and the batch writer of transactions, profiles, metrics and statistics, so
 * a log flood or a slow {@code logs} insert never delays them.
 *
 * <ul>
 *   <li>{@link #accept} (the intake's thread, never waits for ClickHouse): the quota ({@link
 *       LogQuotas}), then the kept lines into a queue bounded by {@code argos.logs.queue-rows} and
 *       {@code queue-max-bytes}; a line beyond either is dropped and counted ({@code
 *       argos_logs_dropped_total{reason}}: {@code quota}, {@code queue_full}).
 *   <li>The writer thread {@code argos-log-writer}: at most {@code flush-rows} lines or {@code
 *       flush-interval}, the D-15 guard (a rejected line counts {@code timestamp}), the second
 *       masking ({@link LogMasking}), one {@code RowBinaryWithNamesAndTypes} block into {@code
 *       logs} as {@code argos_writer} with an {@code insert_deduplication_token} of this process,
 *       so a retry of the same block never duplicates rows. A failed insert is retried with the
 *       same token (1 s doubling to 30 s) for {@value #MAX_ATTEMPTS} attempts, then the block is
 *       dropped and counted ({@code write_failed}). The emergency retention can pause inserts (13
 *       §8).
 * </ul>
 *
 * <p>The queue is memory: lines not yet inserted when the process ends are lost (a graceful stop
 * flushes them first, at most {@value #STOP_FLUSH_MS} ms). This is the accepted trade-off of the
 * separate pipeline (C-280 (10)); every other dropped line is counted.
 */
@Component
public class LogIngestService implements LogIntake, SmartLifecycle {

  /** Insert attempts of one block before it is dropped. */
  static final int MAX_ATTEMPTS = 10;

  /** Backoff bounds of a failed insert. */
  static final long BACKOFF_MIN_MS = 1_000;

  static final long BACKOFF_MAX_MS = 30_000;

  /** Budget of the last flush at stop. */
  static final long STOP_FLUSH_MS = 5_000;

  private static final Logger LOG = LoggerFactory.getLogger(LogIngestService.class);

  private record Pending(LogOrigin origin, LogLine line, long bytes) {}

  private final ArgosProperties.Logs settings;
  private final ArgosProperties.ClickHouse clickhouse;
  private final LogQuotas quotas;
  private final LinkedBlockingQueue<Pending> queue;
  private final AtomicLong queuedBytes = new AtomicLong();
  private final long maxBytes;
  private final String tokenId;
  private final long tokenEpoch;
  private final AtomicLong blockSeq = new AtomicLong();
  private final Object lifecycle = new Object();

  private final Counter received;
  private final Counter written;
  private final Counter droppedQuota;
  private final Counter droppedQueue;
  private final Counter droppedTimestamp;
  private final Counter droppedWrite;
  private final Counter insertErrors;

  private volatile BlockInserter inserter;
  private volatile boolean running;
  private volatile boolean paused;
  private volatile long backoffMinMs = BACKOFF_MIN_MS;
  private Thread writer; // guarded by lifecycle
  private AutoCloseable ownedInserter;

  /**
   * The bean of the server: {@code argos.logs.*}, the writer account of {@code argos.clickhouse}.
   */
  @Autowired
  public LogIngestService(ArgosProperties properties, MeterRegistry registry) {
    this(properties.logs(), properties.clickhouse(), registry, System::nanoTime);
  }

  /** A component with explicit settings (tests). */
  public LogIngestService(
      ArgosProperties.Logs settings,
      ArgosProperties.ClickHouse clickhouse,
      MeterRegistry registry,
      LongSupplier nanoTime) {
    this.settings = Objects.requireNonNull(settings, "settings");
    this.clickhouse = clickhouse;
    this.quotas =
        new LogQuotas(settings.instanceRowsPerSecond(), settings.appRowsPerSecond(), nanoTime);
    this.queue = new LinkedBlockingQueue<>(settings.queueRows());
    this.maxBytes = settings.queueMaxBytes().toBytes();
    byte[] random = new byte[4];
    new SecureRandom().nextBytes(random);
    this.tokenId = "logs-" + HexFormat.of().formatHex(random);
    this.tokenEpoch = Math.max(1, System.currentTimeMillis());
    this.received =
        counter(registry, "argos.logs.received", "Log lines handed to the log component");
    this.written = counter(registry, "argos.logs.written", "Log lines inserted into ClickHouse");
    this.droppedQuota = dropped(registry, "quota");
    this.droppedQueue = dropped(registry, "queue_full");
    this.droppedTimestamp = dropped(registry, "timestamp");
    this.droppedWrite = dropped(registry, "write_failed");
    this.insertErrors =
        counter(registry, "argos.logs.insert.errors", "Failed inserts of log blocks (retried)");
    Gauge.builder("argos.logs.queue.rows", queue, LinkedBlockingQueue::size)
        .description("Log lines waiting for the log writer")
        .register(registry);
    Gauge.builder("argos.logs.queue.bytes", queuedBytes, AtomicLong::get)
        .description("Estimated bytes of the log lines waiting for the log writer")
        .register(registry);
  }

  private static Counter counter(MeterRegistry registry, String name, String description) {
    return Counter.builder(name).description(description).register(registry);
  }

  private static Counter dropped(MeterRegistry registry, String reason) {
    return Counter.builder("argos.logs.dropped")
        .description("Log lines the log component did not store (ADR-0010 C-280, D-13)")
        .tag("reason", reason)
        .register(registry);
  }

  // --- LogIntake -----------------------------------------------------------------------------

  @Override
  public Result accept(LogOrigin origin, List<LogLine> lines) {
    Objects.requireNonNull(origin, "origin");
    int count = lines == null ? 0 : lines.size();
    if (count == 0) {
      return new Result(0, 0);
    }
    received.increment(count);
    // A host agent origin (ADR-0011 C-340) has no application or instance bucket: its intake
    // takes the token's and the host's budgets before and refuses a request that does not fit
    // as a whole (retryable, the agent keeps the lines on disk).
    int kept = origin.host() ? count : quotas.take(origin.appId(), origin.instanceId(), count);
    if (kept < count) {
      droppedQuota.increment(count - kept);
    }
    int accepted = 0;
    for (int i = 0; i < kept; i++) {
      LogLine line = lines.get(i);
      long bytes = line.estimatedBytes();
      if (queuedBytes.addAndGet(bytes) > maxBytes) {
        queuedBytes.addAndGet(-bytes);
        droppedQueue.increment(kept - i);
        break;
      }
      if (!queue.offer(new Pending(origin, line, bytes))) {
        queuedBytes.addAndGet(-bytes);
        droppedQueue.increment(kept - i);
        break;
      }
      accepted++;
    }
    return new Result(accepted, count - accepted);
  }

  @Override
  public boolean hasRoom(int lines, long bytes) {
    return queue.remainingCapacity() >= lines && queuedBytes.get() + bytes <= maxBytes;
  }

  // --- writer --------------------------------------------------------------------------------

  /** Starts {@code argos-log-writer}; the ClickHouse client opens at the first insert. */
  @Override
  public void start() {
    synchronized (lifecycle) {
      if (running) {
        return;
      }
      running = true;
      Thread t = new Thread(this::loop, "argos-log-writer");
      t.setDaemon(true);
      writer = t;
      t.start();
    }
  }

  /** Starts the writer with {@code inserter} (tests: a fake or a direct ClickHouse client). */
  public void start(BlockInserter value) {
    this.inserter = Objects.requireNonNull(value, "inserter");
    start();
  }

  /** Test hook: the shortest retry wait. */
  void backoffMinMs(long ms) {
    backoffMinMs = Math.max(1, ms);
  }

  /** Pauses inserts (the emergency retention at 0.95 disk use, 13 §8); the queue still fills. */
  public void pauseInserts() {
    paused = true;
  }

  /** Resumes inserts. */
  public void resumeInserts() {
    paused = false;
  }

  /** Lines waiting for the writer. */
  public int queuedRows() {
    return queue.size();
  }

  private void loop() {
    long flushNanos =
        TimeUnit.MILLISECONDS.toNanos(Math.max(10, settings.flushInterval().toMillis()));
    List<Pending> batch = new ArrayList<>();
    while (running || !queue.isEmpty()) {
      try {
        Pending first = queue.poll(200, TimeUnit.MILLISECONDS);
        if (first == null) {
          continue;
        }
        batch.add(first);
        long deadline = System.nanoTime() + flushNanos;
        while (batch.size() < settings.flushRows()) {
          long wait = deadline - System.nanoTime();
          if (wait <= 0 || !running) {
            queue.drainTo(batch, settings.flushRows() - batch.size());
            break;
          }
          Pending next = queue.poll(wait, TimeUnit.NANOSECONDS);
          if (next == null) {
            break;
          }
          batch.add(next);
        }
        long bytes = 0;
        for (Pending p : batch) {
          bytes += p.bytes();
        }
        queuedBytes.addAndGet(-bytes);
        insert(batch);
      } catch (InterruptedException e) {
        droppedWrite.increment(batch.size());
        if (!running) {
          return;
        }
      } catch (RuntimeException e) {
        LOG.error("The log writer failed on a block; its lines are dropped: {}", e.toString());
        droppedWrite.increment(batch.size());
      } finally {
        batch.clear();
      }
    }
  }

  /** Encodes and inserts one block, retrying with the same token. */
  private void insert(List<Pending> batch) throws InterruptedException {
    RowBinaryBuffer rows = new RowBinaryBuffer(Math.min(1 << 22, batch.size() * 256));
    int count = 0;
    for (Pending p : batch) {
      int mark = rows.length();
      try {
        if (LogRows.write(rows, p.origin(), p.line()) == LogRows.Outcome.REJECTED) {
          droppedTimestamp.increment();
          continue;
        }
        count++;
      } catch (RuntimeException e) {
        rows.truncate(mark);
        droppedWrite.increment();
      }
    }
    if (count == 0) {
      return;
    }
    ByteString block = RowBinaryBuffer.header(Table.LOGS).concat(rows.toByteString());
    long seq = blockSeq.incrementAndGet();
    BlockToken token = new BlockToken(tokenId, tokenEpoch, seq, seq);
    long backoff = backoffMinMs;
    for (int attempt = 1; ; attempt++) {
      while (paused && running) {
        Thread.sleep(200);
      }
      try {
        inserter().insert(Table.LOGS, token, block);
        written.increment(count);
        return;
      } catch (InterruptedException e) {
        throw e;
      } catch (Exception e) {
        insertErrors.increment();
        if (attempt >= MAX_ATTEMPTS || (!running && attempt >= 2)) {
          LOG.warn(
              "Dropping a block of {} log lines after {} failed inserts into logs: {}",
              count,
              attempt,
              e.getClass().getName());
          droppedWrite.increment(count);
          return;
        }
        if (attempt == 1) {
          LOG.warn(
              "An insert into logs failed ({}); retrying with the same token",
              e.getClass().getName());
        }
        Thread.sleep(backoff);
        backoff = Math.min(BACKOFF_MAX_MS, backoff * 2);
      }
    }
  }

  private BlockInserter inserter() {
    BlockInserter i = inserter;
    if (i == null) {
      synchronized (lifecycle) {
        if (inserter == null) {
          ClickHouseBlockInserter opened = ClickHouseBlockInserter.open(clickhouse);
          ownedInserter = opened;
          inserter = opened;
        }
        i = inserter;
      }
    }
    return i;
  }

  @Override
  public void stop() {
    Thread t;
    synchronized (lifecycle) {
      if (!running) {
        return;
      }
      running = false;
      t = writer;
    }
    if (t != null) {
      try {
        t.join(STOP_FLUSH_MS);
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
      }
      if (t.isAlive()) {
        t.interrupt();
      }
    }
    int left = queue.size();
    if (left > 0) {
      droppedWrite.increment(left);
      LOG.info("{} log lines not inserted at stop", left);
      queue.clear();
    }
    synchronized (lifecycle) {
      if (ownedInserter != null) {
        try {
          ownedInserter.close();
        } catch (Exception e) {
          LOG.debug("Closing the log writer's client failed: {}", e.toString());
        }
        ownedInserter = null;
        inserter = null;
      }
    }
  }

  @Override
  public boolean isRunning() {
    return running;
  }
}
