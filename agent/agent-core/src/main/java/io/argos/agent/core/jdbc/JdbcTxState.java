/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.agent.core.jdbc;

import io.argos.agent.bootstrap.ConnTrack;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReferenceArray;

/**
 * The JDBC resource state of one transaction (10 §20.1): the borrows it made ({@value #MAX_TRACKS}
 * at most, more are only counted), the {@code jdbc_issue_flags} bits judged so far and the {@code
 * JDBC_ISSUE} steps written ({@value #MAX_STEPS} at most, more are only flags and counters).
 * Created by the transaction's first borrow; safe from any thread of the transaction (atomics only,
 * no lock).
 */
public final class JdbcTxState {
  /** Borrows kept per transaction (10 §20.1 "8개까지 둔다"). */
  public static final int MAX_TRACKS = 8;

  /** {@code JDBC_ISSUE} steps per transaction (10 §20.1, C-310). */
  public static final int MAX_STEPS = 8;

  private volatile AtomicReferenceArray<ConnTrack> tracks =
      new AtomicReferenceArray<ConnTrack>(MAX_TRACKS);
  private final AtomicInteger trackCount = new AtomicInteger();
  private final AtomicInteger flags = new AtomicInteger();
  private final AtomicInteger steps = new AtomicInteger();

  /** Keeps {@code track}; false when {@value #MAX_TRACKS} are kept already. */
  boolean add(ConnTrack track) {
    AtomicReferenceArray<ConnTrack> kept = tracks;
    if (kept == null) {
      return false;
    }
    int index = trackCount.getAndIncrement();
    if (index >= MAX_TRACKS) {
      return false;
    }
    kept.set(index, track);
    return true;
  }

  /** The borrows kept, then forgets them (transaction end: no statement state stays reachable). */
  ConnTrack[] drain() {
    AtomicReferenceArray<ConnTrack> kept = tracks;
    tracks = null;
    if (kept == null) {
      return new ConnTrack[0];
    }
    int n = Math.min(MAX_TRACKS, trackCount.get());
    ConnTrack[] out = new ConnTrack[n];
    for (int i = 0; i < n; i++) {
      out[i] = kept.get(i);
    }
    return out;
  }

  /** Adds the bit of {@code kind}. */
  void addFlag(int kind) {
    int bit = ConnTrack.bit(kind);
    while (true) {
      int current = flags.get();
      if ((current & bit) == bit || flags.compareAndSet(current, current | bit)) {
        return;
      }
    }
  }

  /** True while fewer than {@value #MAX_STEPS} steps were reserved; reserves one. */
  boolean reserveStep() {
    return steps.getAndIncrement() < MAX_STEPS;
  }

  /** {@code TransactionRecord.jdbc_issue_flags}. */
  public int flags() {
    return flags.get();
  }
}
