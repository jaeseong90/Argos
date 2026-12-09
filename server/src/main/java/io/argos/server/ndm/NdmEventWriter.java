/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.ndm;

import com.google.protobuf.ByteString;
import io.argos.server.config.ArgosProperties;
import io.argos.server.integrations.spi.snmp.NdmEvent;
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
 * The ClickHouse writer of {@code ndm_event} (CH V010, docs/24 section 9.3): a bounded memory queue
 * of encoded rows flushed by the thread {@value #THREAD} every {@link #FLUSH_INTERVAL} as one block
 * with an {@code insert_deduplication_token} of this process, so a retry never duplicates rows (1 s
 * doubling to 30 s, at most {@value #MAX_ATTEMPTS} attempts, then the block is dropped and
 * counted). No WAL, like the DBM tables (ADR-0011 C-306): events not inserted when the server dies
 * are lost. A full queue drops the event and counts it; the poller never waits.
 */
public final class NdmEventWriter implements AutoCloseable {

  /** The writer thread. */
  public static final String THREAD = "argos-ndm-event-writer";

  /** Events waiting at most. */
  static final int QUEUE_ROWS = 50_000;

  /** Events per block at most. */
  static final int FLUSH_ROWS = 10_000;

  /** How long events wait for a block at most. */
  static final Duration FLUSH_INTERVAL = Duration.ofSeconds(1);

  static final int MAX_ATTEMPTS = 10;
  static final long BACKOFF_MAX_MS = 30_000;

  private static final Logger LOG = LoggerFactory.getLogger(NdmEventWriter.class);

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
  public NdmEventWriter(ArgosProperties.ClickHouse clickhouse, MeterRegistry meters) {
    this(clickhouse, null, meters);
  }

  /** A writer on {@code inserter} (tests). */
  NdmEventWriter(
      ArgosProperties.@Nullable ClickHouse clickhouse,
      @Nullable BlockInserter inserter,
      MeterRegistry meters) {
    this.clickhouse = clickhouse;
    this.inserter = inserter;
    byte[] random = new byte[4];
    new SecureRandom().nextBytes(random);
    this.tokenId = "ndm-event-" + HexFormat.of().formatHex(random);
    this.tokenEpoch = Math.max(1, System.currentTimeMillis());
    String table = Table.NDM_EVENT.tableName();
    written =
        Counter.builder("argos.ndm.events.written")
            .description("Network device state events inserted into ClickHouse")
            .tag("table", table)
            .register(meters);
    queueFull =
        Counter.builder("argos.ndm.events.dropped")
            .description("Network device state events not stored, by reason")
            .tag("reason", "queue_full")
            .register(meters);
    writeFailed =
        Counter.builder("argos.ndm.events.dropped")
            .description("Network device state events not stored, by reason")
            .tag("reason", "write_failed")
            .register(meters);
    Gauge.builder("argos.ndm.events.queue", queue, ArrayBlockingQueue::size)
        .description("Network device state events waiting for the writer")
        .register(meters);
  }

  /** Queues one event; false (counted) when the queue is full. */
  public boolean add(NdmEvent e) {
    RowBinaryBuffer b = new RowBinaryBuffer(96);
    encode(b, e);
    if (queue.offer(b.toByteString().toByteArray())) {
      return true;
    }
    queueFull.increment();
    return false;
  }

  /** The row of {@code e} in {@link Table#NDM_EVENT} column order. */
  static void encode(RowBinaryBuffer b, NdmEvent e) {
    b.i64(e.ts().toEpochMilli());
    b.i64(e.deviceEntityId());
    b.i64(e.interfaceEntityId());
    b.string(e.type().key());
    b.string(e.from() == null ? "" : e.from());
    b.string(e.to() == null ? "" : e.to());
    b.string(e.detail() == null ? "" : e.detail());
  }

  /** Events waiting. */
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
        LOG.error("The network event writer failed on a block: {}", e.getClass().getName());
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
    ByteString block = RowBinaryBuffer.header(Table.NDM_EVENT).concat(rows.toByteString());
    long seq = blockSeq.incrementAndGet();
    BlockToken token = new BlockToken(tokenId, tokenEpoch, seq, seq);
    long backoff = backoffMinMs;
    for (int attempt = 1; ; attempt++) {
      while (paused && running) {
        Thread.sleep(200);
      }
      try {
        inserter().insert(Table.NDM_EVENT, token, block);
        written.increment(batch.size());
        return;
      } catch (InterruptedException e) {
        throw e;
      } catch (Exception e) {
        if (attempt >= MAX_ATTEMPTS || (!running && attempt >= 2)) {
          LOG.warn(
              "Dropping a block of {} network events after {} failed inserts: {}",
              batch.size(),
              attempt,
              e.getClass().getName());
          writeFailed.increment(batch.size());
          return;
        }
        if (attempt == 1) {
          LOG.warn(
              "An insert of network events failed ({}); retrying with the same token",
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
          LOG.debug("Closing the network event writer's client failed: {}", e.toString());
        }
        ownedInserter = null;
        inserter = null;
      }
    }
  }
}
