/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.entity;

import io.argos.server.entity.EntityStore.Writes;
import java.util.Objects;
import java.util.concurrent.TimeUnit;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * The write-behind of the entity catalog (ADR-0011 C-295 (1), 12 §4.6): the thread {@code
 * argos-entity-writer} takes the catalog's pending changes every {@value #INTERVAL_MS} ms and
 * writes them in one PostgreSQL transaction ({@link EntityStore#apply}). A failed batch goes back
 * under the newer changes ({@link EntityCatalog#restoreWrites}) and the next try waits {@value
 * #FIRST_BACKOFF_MS} ms, doubling up to {@value #MAX_BACKOFF_MS} ms; one WARN line a minute at most
 * (error class only, no row content). Producers never wait for it: an agent Hello or a dictionary
 * entry only changes memory.
 */
public final class EntityWriter implements AutoCloseable {

  private static final Logger LOG = LoggerFactory.getLogger(EntityWriter.class);

  /** Time between two batches. */
  static final long INTERVAL_MS = 1_000;

  /** First wait after a failed batch. */
  static final long FIRST_BACKOFF_MS = 5_000;

  /** Longest wait after failed batches. */
  static final long MAX_BACKOFF_MS = 60_000;

  private static final long WARN_INTERVAL_NANOS = TimeUnit.MINUTES.toNanos(1);

  private final EntityCatalog catalog;
  private final EntityStore store;
  private final EntityMetrics metrics;
  private final Object flushLock = new Object();
  private volatile Thread thread;
  private volatile boolean stopping;
  private long backoffMs;
  private long lastWarnNanos = Long.MIN_VALUE;

  public EntityWriter(EntityCatalog catalog, EntityStore store, EntityMetrics metrics) {
    this.catalog = Objects.requireNonNull(catalog, "catalog");
    this.store = Objects.requireNonNull(store, "store");
    this.metrics = Objects.requireNonNull(metrics, "metrics");
  }

  /** Starts the writer thread (the start-up step, after the catalog was loaded). */
  public synchronized void start() {
    if (thread != null) {
      return;
    }
    Thread t = new Thread(this::run, "argos-entity-writer");
    t.setDaemon(true);
    thread = t;
    t.start();
  }

  /** Whether the thread runs. */
  public boolean started() {
    return thread != null;
  }

  /**
   * Writes everything pending now on the calling thread (the administration runs it before its own
   * transaction so every entity it names is in PostgreSQL; tests).
   *
   * @return the rows written
   * @throws RuntimeException when PostgreSQL refused the batch (it is pending again)
   */
  public int flushNow() {
    synchronized (flushLock) {
      Writes w = catalog.drainWrites();
      if (w.isEmpty()) {
        return 0;
      }
      try {
        store.apply(w);
        return w.size();
      } catch (RuntimeException e) {
        catalog.restoreWrites(w);
        metrics.writeFailed();
        throw e;
      }
    }
  }

  private void run() {
    while (!stopping) {
      try {
        TimeUnit.MILLISECONDS.sleep(backoffMs > 0 ? backoffMs : INTERVAL_MS);
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
        break;
      }
      try {
        flushNow();
        backoffMs = 0;
      } catch (RuntimeException e) {
        backoffMs = backoffMs == 0 ? FIRST_BACKOFF_MS : Math.min(MAX_BACKOFF_MS, backoffMs * 2);
        long now = System.nanoTime();
        if (lastWarnNanos == Long.MIN_VALUE || now - lastWarnNanos >= WARN_INTERVAL_NANOS) {
          lastWarnNanos = now;
          LOG.warn(
              "Entity catalog changes were not written to PostgreSQL ({}); {} changes pending,"
                  + " next try in {} s",
              e.getClass().getSimpleName(),
              catalog.pendingSize(),
              backoffMs / 1000);
        }
      }
    }
    // The final batch runs without the interrupt that ended the loop (a JDBC call on an
    // interrupted thread may fail at once).
    boolean interrupted = Thread.interrupted();
    try {
      flushNow();
    } catch (RuntimeException e) {
      LOG.warn(
          "Entity catalog changes were not written at shutdown ({}); the next start rebuilds"
              + " them from the applications, instances and dictionary",
          e.getClass().getSimpleName());
    }
    if (interrupted) {
      Thread.currentThread().interrupt();
    }
  }

  @Override
  public void close() {
    stopping = true;
    Thread t = thread;
    if (t != null) {
      t.interrupt();
      try {
        t.join(TimeUnit.SECONDS.toMillis(5));
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
      }
    }
  }
}
