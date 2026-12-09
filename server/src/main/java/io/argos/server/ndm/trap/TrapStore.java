/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.ndm.trap;

import com.google.protobuf.ByteString;
import io.argos.server.config.ArgosProperties;
import io.argos.server.storage.api.BlockToken;
import io.argos.server.storage.api.Table;
import io.argos.server.storage.clickhouse.BlockInserter;
import io.argos.server.storage.clickhouse.ClickHouseBlockInserter;
import io.argos.server.storage.clickhouse.RowBinaryBuffer;
import java.net.InetAddress;
import java.security.SecureRandom;
import java.time.Duration;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.function.LongSupplier;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * The ClickHouse writer of {@code ndm_trap} (docs/24 sections 8.3 and 9.3, PD-8): rows wait in
 * memory and are inserted as one block about every second with an {@code
 * insert_deduplication_token} of this process; a failed block is retried as is (same token). While
 * ClickHouse does not take them, rows wait at most {@link TrapLimits#STORE_BUFFER_TIME} and at most
 * {@link TrapLimits#STORE_BUFFER_ROWS} rows wait; older rows and rows over the bound are dropped
 * and counted ({@code store_failed}). No WAL (PD-8: v1.x).
 */
public final class TrapStore implements TrapSink, AutoCloseable {

  /** The writer thread. */
  public static final String THREAD = "argos-ndm-trap-writer";

  /** Rows per block at most. */
  static final int BLOCK_ROWS = 10_000;

  private static final Logger LOG = LoggerFactory.getLogger(TrapStore.class);

  /** One encoded row and when it was buffered. */
  private static final class Pending {
    private final byte[] row;
    private final long enqueuedNanos;

    Pending(byte[] row, long enqueuedNanos) {
      this.row = row;
      this.enqueuedNanos = enqueuedNanos;
    }

    byte[] row() {
      return row;
    }

    long enqueuedNanos() {
      return enqueuedNanos;
    }
  }

  private record InFlight(List<Pending> rows, BlockToken token) {}

  private final ArgosProperties.@Nullable ClickHouse clickhouse;
  private final TrapCounters counters;
  private final LongSupplier nanos;
  private final int maxRows;
  private final long maxWaitNanos;
  private final String tokenId;
  private final long tokenEpoch;
  private final ArrayDeque<Pending> buffer = new ArrayDeque<>();
  private final Object lock = new Object();
  private long blockSeq;
  private long bufferedBytes; // guarded by lock
  private @Nullable InFlight inFlight; // writer thread only
  private volatile @Nullable BlockInserter inserter;
  private @Nullable AutoCloseable ownedInserter;
  private volatile boolean running;
  private volatile boolean paused;
  private volatile boolean failing;
  private @Nullable Thread writer;

  /** The writer of the server (inserts through {@code clickhouse}'s writer account). */
  public TrapStore(ArgosProperties.ClickHouse clickhouse, TrapCounters counters) {
    this(
        clickhouse,
        null,
        counters,
        System::nanoTime,
        TrapLimits.STORE_BUFFER_ROWS,
        TrapLimits.STORE_BUFFER_TIME);
  }

  /** A writer on {@code inserter} with other bounds (tests). */
  public TrapStore(
      ArgosProperties.@Nullable ClickHouse clickhouse,
      @Nullable BlockInserter inserter,
      TrapCounters counters,
      LongSupplier nanos,
      int maxRows,
      Duration maxWait) {
    this.clickhouse = clickhouse;
    this.inserter = inserter;
    this.counters = counters;
    this.nanos = nanos;
    this.maxRows = maxRows;
    this.maxWaitNanos = maxWait.toNanos();
    byte[] random = new byte[4];
    new SecureRandom().nextBytes(random);
    this.tokenId = "trap-" + HexFormat.of().formatHex(random);
    this.tokenEpoch = Math.max(1, System.currentTimeMillis());
  }

  /** Queues one row; false (counted {@code store_failed}) when {@link #maxRows} rows wait. */
  @Override
  public boolean add(TrapRecord record) {
    byte[] row = encode(record);
    synchronized (lock) {
      if (waitingLocked() >= maxRows
          || bufferedBytes + row.length > TrapLimits.STORE_BUFFER_BYTES) {
        counters.count(TrapResult.STORE_FAILED);
        return false;
      }
      buffer.addLast(new Pending(row, nanos.getAsLong()));
      bufferedBytes += row.length;
      return true;
    }
  }

  /** Rows waiting (buffer and the block being retried). */
  public int waiting() {
    synchronized (lock) {
      return waitingLocked();
    }
  }

  private int waitingLocked() {
    InFlight f = inFlight;
    return buffer.size() + (f == null ? 0 : f.rows().size());
  }

  /** Whether the last insert failed (the API shows a storage warning). */
  public boolean failing() {
    return failing;
  }

  /** Pauses inserts (emergency retention); rows keep waiting under the same bounds. */
  public void pauseInserts() {
    paused = true;
  }

  /** Resumes inserts. */
  public void resumeInserts() {
    paused = false;
  }

  /** Starts the writer thread. */
  public synchronized void start() {
    if (running) {
      return;
    }
    running = true;
    Thread t = new Thread(this::loop, THREAD);
    t.setDaemon(true);
    writer = t;
    t.start();
  }

  /** One cycle: expire, then insert the block in flight or a new one (tests call it directly). */
  public void flushOnce() {
    expire();
    InFlight f;
    synchronized (lock) {
      f = inFlight;
      if (f == null) {
        if (buffer.isEmpty()) {
          return;
        }
        List<Pending> rows = new ArrayList<>(Math.min(buffer.size(), BLOCK_ROWS));
        while (rows.size() < BLOCK_ROWS && !buffer.isEmpty()) {
          rows.add(buffer.pollFirst());
        }
        // The block in flight still counts towards the byte bound until it is inserted.
        blockSeq++;
        f = new InFlight(rows, new BlockToken(tokenId, tokenEpoch, blockSeq, blockSeq));
        inFlight = f;
      }
    }
    if (paused) {
      return;
    }
    try {
      inserter().insert(Table.NDM_TRAP, f.token(), block(f.rows()));
      synchronized (lock) {
        inFlight = null;
        bufferedBytes -= bytes(f.rows());
      }
      if (failing) {
        LOG.info("SNMP trap rows are stored again");
      }
      failing = false;
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
    } catch (Exception e) {
      if (!failing) {
        LOG.warn(
            "Storing SNMP trap rows failed ({}); rows wait in memory for up to {} s",
            e.getClass().getName(),
            TimeUnit.NANOSECONDS.toSeconds(maxWaitNanos));
      }
      failing = true;
    }
  }

  /** Drops rows that waited longer than the bound. */
  private void expire() {
    long now = nanos.getAsLong();
    int dropped = 0;
    synchronized (lock) {
      InFlight f = inFlight;
      if (f != null
          && !f.rows().isEmpty()
          && now - f.rows().get(0).enqueuedNanos() > maxWaitNanos) {
        dropped += f.rows().size();
        bufferedBytes -= bytes(f.rows());
        inFlight = null;
      }
      while (!buffer.isEmpty() && now - buffer.peekFirst().enqueuedNanos() > maxWaitNanos) {
        bufferedBytes -= buffer.pollFirst().row().length;
        dropped++;
      }
    }
    if (dropped > 0) {
      counters.count(TrapResult.STORE_FAILED, dropped);
    }
  }

  private void loop() {
    while (running) {
      try {
        Thread.sleep(failing ? 2_000 : 1_000);
        flushOnce();
        while (running && !failing && !paused && waiting() >= BLOCK_ROWS) {
          flushOnce();
        }
      } catch (InterruptedException e) {
        if (!running) {
          return;
        }
      } catch (RuntimeException e) {
        LOG.error("The SNMP trap writer failed on a block: {}", e.getClass().getName());
      }
    }
  }

  private static long bytes(List<Pending> rows) {
    long n = 0;
    for (Pending p : rows) {
      n += p.row().length;
    }
    return n;
  }

  private ByteString block(List<Pending> rows) {
    int size = 0;
    for (Pending p : rows) {
      size += p.row().length;
    }
    RowBinaryBuffer out = new RowBinaryBuffer(Math.max(64, size));
    for (Pending p : rows) {
      out.raw(p.row(), 0, p.row().length);
    }
    return RowBinaryBuffer.header(Table.NDM_TRAP).concat(out.toByteString());
  }

  private BlockInserter inserter() {
    BlockInserter i = inserter;
    if (i != null) {
      return i;
    }
    synchronized (lock) {
      if (inserter == null) {
        if (clickhouse == null) {
          throw new IllegalStateException("no ClickHouse");
        }
        ClickHouseBlockInserter opened = ClickHouseBlockInserter.open(clickhouse);
        ownedInserter = opened;
        inserter = opened;
      }
      return inserter;
    }
  }

  /** Encodes one row in the column order of {@link Table#NDM_TRAP}. */
  static byte[] encode(TrapRecord r) {
    RowBinaryBuffer b = new RowBinaryBuffer(256 + r.varbinds().size() * 64);
    uuid(b, r.id());
    b.i64(r.ts().toEpochMilli());
    b.i64(r.deviceEntityId());
    b.string(r.namespace());
    b.ipv6(r.source().getAddress());
    b.u8(r.version().code());
    uuid(b, r.credentialId());
    b.string(r.trapOid());
    b.string(r.trapName());
    b.string(r.trapMib());
    b.u8(
        switch (r.severity()) {
          case INFO -> 1;
          case WARNING -> 2;
          case CRITICAL -> 3;
        });
    ReceivedTrap.V1Fields v1 = r.v1();
    if (v1 == null) {
      b.u8(1);
      b.u8(1);
      b.u8(1);
      b.u8(1);
    } else {
      b.u8(0);
      b.string(v1.enterprise().toString());
      b.u8(0);
      b.u8(v1.generic());
      b.u8(0);
      b.i32((int) v1.specific());
      InetAddress agent = v1.agentAddr();
      if (agent == null) {
        b.u8(1);
      } else {
        b.u8(0);
        b.ipv6(agent.getAddress());
      }
    }
    b.string(r.engineIdHex());
    b.u8(r.matchMethod().code());
    b.varint(r.flags().size());
    for (String f : r.flags()) {
      b.string(f);
    }
    b.i32((int) Math.min(r.repeatCount(), 0xFFFF_FFFFL));
    Long up = r.uptimeTicks();
    if (up == null) {
      b.u8(1);
    } else {
      b.u8(0);
      b.i32((int) (up & 0xFFFF_FFFFL));
    }
    int n = r.varbinds().size();
    b.varint(n);
    for (TrapRecord.StoredVarbind v : r.varbinds()) {
      b.string(v.oid());
    }
    b.varint(n);
    for (TrapRecord.StoredVarbind v : r.varbinds()) {
      b.string(v.name());
    }
    b.varint(n);
    for (TrapRecord.StoredVarbind v : r.varbinds()) {
      b.string(v.type());
    }
    b.varint(n);
    for (TrapRecord.StoredVarbind v : r.varbinds()) {
      b.string(v.value());
    }
    return b.toByteString().toByteArray();
  }

  private static void uuid(RowBinaryBuffer b, UUID id) {
    b.i64(id.getMostSignificantBits());
    b.i64(id.getLeastSignificantBits());
  }

  /** Stops the writer: one last insert attempt, then the rest is counted {@code store_failed}. */
  @Override
  public void close() {
    Thread t;
    synchronized (this) {
      running = false;
      t = writer;
      writer = null;
    }
    if (t != null) {
      t.interrupt();
      try {
        t.join(5_000);
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
      }
    }
    if (!failing && !paused) {
      try {
        flushOnce();
        flushOnce();
      } catch (RuntimeException e) {
        LOG.debug("Last SNMP trap insert failed: {}", e.getClass().getName());
      }
    }
    int left;
    synchronized (lock) {
      left = waitingLocked();
      buffer.clear();
      inFlight = null;
      bufferedBytes = 0;
    }
    counters.count(TrapResult.STORE_FAILED, left);
    synchronized (lock) {
      if (ownedInserter != null) {
        try {
          ownedInserter.close();
        } catch (Exception e) {
          LOG.debug("Closing the trap writer's client failed: {}", e.getClass().getName());
        }
        ownedInserter = null;
        inserter = null;
      }
    }
  }
}
