/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.hostagent;

import com.google.protobuf.ByteString;
import io.argos.server.config.ArgosProperties;
import io.argos.server.storage.api.BlockToken;
import io.argos.server.storage.api.Table;
import io.argos.server.storage.clickhouse.BlockInserter;
import io.argos.server.storage.clickhouse.ClickHouseBlockInserter;
import io.argos.server.storage.clickhouse.RowBinaryBuffer;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import java.security.SecureRandom;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * The ClickHouse writer of {@code host_processes} (CH V012, docs/27 section 3.3.12, ADR-0011 C-343
 * (1)): a bounded memory queue of encoded rows flushed by the thread {@value #THREAD} every {@link
 * #FLUSH_INTERVAL} as one block with an {@code insert_deduplication_token} of this process, so a
 * retry never duplicates rows (1 s doubling to 30 s, at most {@value #MAX_ATTEMPTS} attempts, then
 * the block is dropped and counted). No WAL, like the network event writer: rows not inserted when
 * the server dies are lost (the next scrape comes 30 s later). A full queue drops the rows and
 * counts them; the intake never waits.
 */
public final class HostProcessWriter implements HostProcessSink, AutoCloseable {

  /** The writer thread. */
  public static final String THREAD = "argos-host-process-writer";

  /**
   * Rows waiting at most: 1,000 hosts at 100 rows a scrape is 100,000 rows a 30 s scrape; the queue
   * holds about one scrape of such a fleet while ClickHouse is slow.
   */
  static final int QUEUE_ROWS = 100_000;

  /** Rows per block at most. */
  static final int FLUSH_ROWS = 20_000;

  /** How long rows wait for a block at most. */
  static final Duration FLUSH_INTERVAL = Duration.ofSeconds(2);

  static final int MAX_ATTEMPTS = 10;
  static final long BACKOFF_MAX_MS = 30_000;

  private static final Logger LOG = LoggerFactory.getLogger(HostProcessWriter.class);

  private final ArgosProperties.@Nullable ClickHouse clickhouse;
  private final ArrayBlockingQueue<byte[]> queue = new ArrayBlockingQueue<>(QUEUE_ROWS);
  private final Counter written;
  private final Counter queueFull;
  private final Counter writeFailed;
  private final String tokenId;
  private final long tokenEpoch;
  private final AtomicLong blockSeq = new AtomicLong();
  private final Object lifecycle = new Object();

  private volatile @Nullable BlockInserter inserter;
  private volatile boolean running;
  private volatile boolean paused;
  private volatile long backoffMinMs = 1_000;
  private @Nullable Thread writer; // guarded by lifecycle
  private @Nullable AutoCloseable ownedInserter; // guarded by lifecycle

  /** The writer of the server (inserts through {@code clickhouse}'s writer account). */
  public HostProcessWriter(ArgosProperties.ClickHouse clickhouse, MeterRegistry meters) {
    this(clickhouse, null, meters);
  }

  /** A writer on {@code inserter} (tests). */
  HostProcessWriter(
      ArgosProperties.@Nullable ClickHouse clickhouse,
      @Nullable BlockInserter inserter,
      MeterRegistry meters) {
    this.clickhouse = clickhouse;
    this.inserter = inserter;
    byte[] random = new byte[4];
    new SecureRandom().nextBytes(random);
    this.tokenId = "host-processes-" + HexFormat.of().formatHex(random);
    this.tokenEpoch = Math.max(1, System.currentTimeMillis());
    written =
        Counter.builder("argos.host.processes.written")
            .description("Top-process rows of the host agent inserted into ClickHouse")
            .register(meters);
    queueFull =
        Counter.builder("argos.host.processes.dropped")
            .description("Top-process rows of the host agent not stored, by reason")
            .tag("reason", "queue_full")
            .register(meters);
    writeFailed =
        Counter.builder("argos.host.processes.dropped")
            .description("Top-process rows of the host agent not stored, by reason")
            .tag("reason", "write_failed")
            .register(meters);
    Gauge.builder("argos.host.processes.queue", queue, ArrayBlockingQueue::size)
        .description("Top-process rows of the host agent waiting for the writer")
        .register(meters);
  }

  @Override
  public int add(List<HostProcessRow> rows) {
    int refused = 0;
    for (HostProcessRow r : rows) {
      RowBinaryBuffer b = new RowBinaryBuffer(64);
      encode(b, r);
      if (!queue.offer(b.toByteString().toByteArray())) {
        refused++;
      }
    }
    if (refused > 0) {
      queueFull.increment(refused);
    }
    return refused;
  }

  /** The row of {@code r} in {@link Table#HOST_PROCESSES} column order. */
  static void encode(RowBinaryBuffer b, HostProcessRow r) {
    // DateTime: UInt32 seconds.
    b.i32((int) Math.min(0xFFFF_FFFFL, Math.max(0, r.ts().getEpochSecond())));
    b.i64(r.entityId());
    b.string(r.name());
    b.i32(Math.max(0, r.processes()));
    // Float32: its IEEE 754 bits (NaN when the scrape had no CPU figure).
    b.i32(Float.floatToRawIntBits((float) r.cpuPercent()));
    b.i64(Math.max(0, r.rssBytes()));
  }

  /** Rows waiting. */
  public int queued() {
    return queue.size();
  }

  /** Pauses inserts (the emergency retention at 0.95 disk use); the queue still fills. */
  public void pauseInserts() {
    paused = true;
  }

  /** Resumes inserts. */
  public void resumeInserts() {
    paused = false;
  }

  /** Starts the writer thread. */
  public void start() {
    synchronized (lifecycle) {
      if (running) {
        return;
      }
      running = true;
      Thread t = new Thread(this::loop, THREAD);
      t.setDaemon(true);
      writer = t;
      t.start();
    }
  }

  /** Test hook: the shortest retry wait. */
  void backoffMinMs(long ms) {
    backoffMinMs = Math.max(1, ms);
  }

  private void loop() {
    while (running || !queue.isEmpty()) {
      try {
        long deadline = System.nanoTime() + FLUSH_INTERVAL.toNanos();
        while (running && System.nanoTime() < deadline && queue.size() < FLUSH_ROWS) {
          TimeUnit.MILLISECONDS.sleep(50);
        }
        List<byte[]> batch = new ArrayList<>();
        queue.drainTo(batch, FLUSH_ROWS);
        if (!batch.isEmpty()) {
          insert(batch);
        }
      } catch (InterruptedException e) {
        if (!running) {
          return;
        }
      } catch (RuntimeException e) {
        LOG.error("The host process writer failed on a block: {}", e.getClass().getName());
      }
    }
  }

  private void insert(List<byte[]> batch) throws InterruptedException {
    int size = 0;
    for (byte[] row : batch) {
      size += row.length;
    }
    RowBinaryBuffer rows = new RowBinaryBuffer(Math.max(64, size));
    for (byte[] row : batch) {
      rows.raw(row, 0, row.length);
    }
    ByteString block = RowBinaryBuffer.header(Table.HOST_PROCESSES).concat(rows.toByteString());
    long seq = blockSeq.incrementAndGet();
    BlockToken token = new BlockToken(tokenId, tokenEpoch, seq, seq);
    long backoff = backoffMinMs;
    for (int attempt = 1; ; attempt++) {
      while (paused && running) {
        Thread.sleep(200);
      }
      try {
        inserter().insert(Table.HOST_PROCESSES, token, block);
        written.increment(batch.size());
        return;
      } catch (InterruptedException e) {
        throw e;
      } catch (Exception e) {
        if (attempt >= MAX_ATTEMPTS || (!running && attempt >= 2)) {
          LOG.warn(
              "Dropping a block of {} top-process rows after {} failed inserts: {}",
              batch.size(),
              attempt,
              e.getClass().getName());
          writeFailed.increment(batch.size());
          return;
        }
        if (attempt == 1) {
          LOG.warn(
              "An insert of top-process rows failed ({}); retrying with the same token",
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
          ClickHouseBlockInserter opened =
              ClickHouseBlockInserter.open(Objects.requireNonNull(clickhouse, "clickhouse"));
          ownedInserter = opened;
          inserter = opened;
        }
        i = Objects.requireNonNull(inserter);
      }
    }
    return i;
  }

  @Override
  public void close() {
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
        t.join(5_000);
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
      }
      if (t.isAlive()) {
        t.interrupt();
      }
    }
    int left = queue.size();
    if (left > 0) {
      writeFailed.increment(left);
      queue.clear();
    }
    synchronized (lifecycle) {
      if (ownedInserter != null) {
        try {
          ownedInserter.close();
        } catch (Exception e) {
          LOG.debug("Closing the host process writer's client failed: {}", e.toString());
        }
        ownedInserter = null;
        inserter = null;
      }
    }
  }
}
