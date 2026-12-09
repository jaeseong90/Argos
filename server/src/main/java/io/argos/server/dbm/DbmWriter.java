/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.dbm;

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
import java.util.EnumMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.SmartLifecycle;
import org.springframework.stereotype.Component;

/**
 * The ClickHouse writer of Database Monitoring (ADR-0011 C-306, like the metric store, C-295 (2)):
 * one bounded memory queue per {@code DBM_*} table of encoded {@code RowBinary} rows, flushed by
 * the thread {@value #THREAD} every {@link #FLUSH_INTERVAL} (or at {@link #FLUSH_ROWS} rows) as one
 * block per table with an {@code insert_deduplication_token} of this process, so that a retry never
 * duplicates rows (1 s doubling to 30 s, at most {@value #MAX_ATTEMPTS} attempts, then the block is
 * dropped and counted). No WAL: rows not inserted when the server dies are lost; the collectors
 * read again at their next cycle. A full queue drops the row and counts it ({@code
 * argos_dbm_rows_dropped_total{table,reason}}): the collector thread never waits.
 */
@Component
public class DbmWriter implements SmartLifecycle {

  /** The writer thread. */
  static final String THREAD = "argos-dbm-writer";

  /** Rows waiting per table at most. */
  static final int QUEUE_ROWS = 200_000;

  /** Rows waiting at most for the tables of large documents (plans up to 512 KiB, deadlocks). */
  static final int DOCUMENT_QUEUE_ROWS = 2_000;

  /** Rows per block at most. */
  static final int FLUSH_ROWS = 20_000;

  /** Bytes per block at most (a block ends after the row that crosses it). */
  static final long FLUSH_BYTES = 16L * 1024 * 1024;

  /** How long rows wait for a block at most. */
  static final Duration FLUSH_INTERVAL = Duration.ofSeconds(1);

  static final int MAX_ATTEMPTS = 10;
  static final long BACKOFF_MAX_MS = 30_000;

  private static final Logger LOG = LoggerFactory.getLogger(DbmWriter.class);

  private final ArgosProperties.ClickHouse clickhouse;
  private final Map<Table, ArrayBlockingQueue<byte[]>> queues = new EnumMap<>(Table.class);
  private final Map<Table, Counter> written = new EnumMap<>(Table.class);
  private final Map<Table, Counter> queueFull = new EnumMap<>(Table.class);
  private final Map<Table, Counter> writeFailed = new EnumMap<>(Table.class);
  private final String tokenId;
  private final long tokenEpoch;
  private final AtomicLong blockSeq = new AtomicLong();
  private final Object lifecycle = new Object();

  private volatile BlockInserter inserter;
  private volatile boolean running;
  private volatile boolean paused;
  private volatile long backoffMinMs = 1_000;
  private Thread writer; // guarded by lifecycle
  private AutoCloseable ownedInserter; // guarded by lifecycle

  /** The bean of the server. */
  @Autowired
  public DbmWriter(ArgosProperties properties, MeterRegistry meters) {
    this.clickhouse = properties.clickhouse();
    byte[] random = new byte[4];
    new SecureRandom().nextBytes(random);
    this.tokenId = "dbm-" + HexFormat.of().formatHex(random);
    this.tokenEpoch = Math.max(1, System.currentTimeMillis());
    for (Table table : Table.values()) {
      if (!table.isDbm()) {
        continue;
      }
      ArrayBlockingQueue<byte[]> queue = new ArrayBlockingQueue<>(capacity(table));
      queues.put(table, queue);
      written.put(
          table,
          Counter.builder("argos.dbm.rows.written")
              .description("Database Monitoring rows inserted into ClickHouse (ADR-0011 C-306)")
              .tag("table", table.tableName())
              .register(meters));
      queueFull.put(
          table,
          Counter.builder("argos.dbm.rows.dropped")
              .description("Database Monitoring rows not stored, by table and reason")
              .tag("table", table.tableName())
              .tag("reason", "queue_full")
              .register(meters));
      writeFailed.put(
          table,
          Counter.builder("argos.dbm.rows.dropped")
              .description("Database Monitoring rows not stored, by table and reason")
              .tag("table", table.tableName())
              .tag("reason", "write_failed")
              .register(meters));
      Gauge.builder("argos.dbm.queue.rows", queue, ArrayBlockingQueue::size)
          .description("Database Monitoring rows waiting for the writer")
          .tag("table", table.tableName())
          .register(meters);
    }
  }

  /**
   * Queues one row of {@code table}: {@code encoder} writes its columns in catalogue order.
   *
   * @return whether the row was queued (false: the queue is full, the row is counted)
   */
  public boolean add(Table table, Consumer<RowBinaryBuffer> encoder) {
    ArrayBlockingQueue<byte[]> queue = queues.get(table);
    if (queue == null) {
      throw new IllegalArgumentException("not a DBM table: " + table);
    }
    RowBinaryBuffer row = new RowBinaryBuffer(256);
    encoder.accept(row);
    if (queue.offer(row.toByteString().toByteArray())) {
      return true;
    }
    queueFull.get(table).increment();
    return false;
  }

  /** The queue capacity of {@code table} in rows. */
  static int capacity(Table table) {
    return table == Table.DBM_PLAN || table == Table.DBM_DEADLOCK
        ? DOCUMENT_QUEUE_ROWS
        : QUEUE_ROWS;
  }

  /** Rows waiting for {@code table}. */
  public int queued(Table table) {
    ArrayBlockingQueue<byte[]> q = queues.get(table);
    return q == null ? 0 : q.size();
  }

  /** Pauses inserts (the emergency retention at 0.95 disk use); the queues still fill. */
  public void pauseInserts() {
    paused = true;
  }

  /** Resumes inserts. */
  public void resumeInserts() {
    paused = false;
  }

  @Override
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

  /** Starts with {@code value} as the inserter (tests). */
  void start(BlockInserter value) {
    this.inserter = Objects.requireNonNull(value, "inserter");
    start();
  }

  /** Test hook: the shortest retry wait. */
  void backoffMinMs(long ms) {
    backoffMinMs = Math.max(1, ms);
  }

  private void loop() {
    while (running || anyQueued()) {
      try {
        long deadline = System.nanoTime() + FLUSH_INTERVAL.toNanos();
        while (running && System.nanoTime() < deadline && !anyFull()) {
          TimeUnit.MILLISECONDS.sleep(50);
        }
        for (Map.Entry<Table, ArrayBlockingQueue<byte[]>> e : queues.entrySet()) {
          List<byte[]> batch = new ArrayList<>();
          long bytes = 0;
          byte[] row;
          while (batch.size() < FLUSH_ROWS
              && bytes < FLUSH_BYTES
              && (row = e.getValue().poll()) != null) {
            batch.add(row);
            bytes += row.length;
          }
          if (!batch.isEmpty()) {
            insert(e.getKey(), batch);
          }
        }
      } catch (InterruptedException e) {
        if (!running) {
          return;
        }
      } catch (RuntimeException e) {
        LOG.error("The DBM writer failed on a block: {}", e.getClass().getName());
      }
    }
  }

  private boolean anyQueued() {
    return queues.values().stream().anyMatch(q -> !q.isEmpty());
  }

  private boolean anyFull() {
    return queues.values().stream().anyMatch(q -> q.size() >= FLUSH_ROWS);
  }

  private void insert(Table table, List<byte[]> batch) throws InterruptedException {
    int size = 0;
    for (byte[] row : batch) {
      size += row.length;
    }
    RowBinaryBuffer rows = new RowBinaryBuffer(Math.max(64, size));
    for (byte[] row : batch) {
      rows.raw(row, 0, row.length);
    }
    ByteString block = RowBinaryBuffer.header(table).concat(rows.toByteString());
    long seq = blockSeq.incrementAndGet();
    BlockToken token = new BlockToken(tokenId, tokenEpoch, seq, seq);
    long backoff = backoffMinMs;
    for (int attempt = 1; ; attempt++) {
      while (paused && running) {
        Thread.sleep(200);
      }
      try {
        inserter().insert(table, token, block);
        written.get(table).increment(batch.size());
        return;
      } catch (InterruptedException e) {
        throw e;
      } catch (Exception e) {
        if (attempt >= MAX_ATTEMPTS || (!running && attempt >= 2)) {
          LOG.warn(
              "Dropping a block of {} rows after {} failed inserts into {}: {}",
              batch.size(),
              attempt,
              table.tableName(),
              e.getClass().getName());
          writeFailed.get(table).increment(batch.size());
          return;
        }
        if (attempt == 1) {
          LOG.warn(
              "An insert into {} failed ({}); retrying with the same token",
              table.tableName(),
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

  /** Waits until every queue is empty and the last block inserted (tests). */
  boolean awaitDrained(Duration timeout) throws InterruptedException {
    long deadline = System.nanoTime() + timeout.toNanos();
    while (System.nanoTime() < deadline) {
      if (!anyQueued()) {
        Thread.sleep(FLUSH_INTERVAL.toMillis() + 500);
        if (!anyQueued()) {
          return true;
        }
      }
      Thread.sleep(100);
    }
    return !anyQueued();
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
        t.join(5_000);
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
      }
      if (t.isAlive()) {
        t.interrupt();
      }
    }
    for (Map.Entry<Table, ArrayBlockingQueue<byte[]>> e : queues.entrySet()) {
      int left = e.getValue().size();
      if (left > 0) {
        writeFailed.get(e.getKey()).increment(left);
        e.getValue().clear();
      }
    }
    synchronized (lifecycle) {
      if (ownedInserter != null) {
        try {
          ownedInserter.close();
        } catch (Exception e) {
          LOG.debug("Closing the DBM writer's client failed: {}", e.toString());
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
