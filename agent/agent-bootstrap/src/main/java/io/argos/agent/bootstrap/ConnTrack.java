/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.agent.bootstrap;

import java.lang.ref.WeakReference;
import java.util.concurrent.atomic.AtomicIntegerFieldUpdater;

/**
 * One borrow of a JDBC connection (10 §20.1, ADR-0011 C-309, DSN-10-21): the value the JDBC helper
 * attaches to the connection object the application received from the outermost {@code
 * DataSource.getConnection()} ({@link DbInfo#track}) and the core lists in its borrow registry
 * until the connection is closed. A bootstrap value type (10 §5.3 A-9): numbers, {@link SqlState}s
 * of the statements made on this borrow and a weak reference to the connection, never a strong
 * reference to an application object or to the transaction (only its {@code tx_id}).
 *
 * <p>Writers: the application thread that uses the connection (plain fields: JDBC connections are
 * not meant to be shared between threads; a racing misuse only makes a count approximate, 10
 * §20.1), the closing thread ({@link #markClosed()}, once) and {@code argos-watch} ({@link
 * #heldLong}, volatile). No lock, no blocking.
 *
 * <p>The kind numbers are {@code JdbcIssueKind} of 11 §4.1: the {@code status} of a {@code
 * JDBC_ISSUE} step and bit {@code 1 << (kind - 1)} of {@code TransactionRecord.jdbc_issue_flags}.
 * Addition to 10 §3 (JENNIFER P0).
 */
public final class ConnTrack {
  /** The transaction ended while a connection it borrowed was not returned. */
  public static final int CONNECTION_NOT_CLOSED = 1;

  /** A Statement was still open when its connection was returned. */
  public static final int STATEMENT_NOT_CLOSED = 2;

  /** A Statement and its ResultSet were still open when the connection was returned. */
  public static final int RESULTSET_NOT_CLOSED = 3;

  /** autocommit=false, a write SQL, then the connection was returned without commit or rollback. */
  public static final int COMMIT_MISSING = 4;

  /** One Statement execution fetched at least {@code jdbc.fetch.excess-rows} rows. */
  public static final int FETCH_EXCESS = 5;

  /** The connection was held longer than {@code jdbc.leak.held-threshold-ms}. */
  public static final int CONNECTION_HELD_LONG = 6;

  /** The highest kind number. */
  public static final int MAX_KIND = 6;

  /** Statements of one borrow whose state is kept (10 §20.1 "sqlId 슬롯 8"); more are counted. */
  public static final int MAX_STATEMENTS = 8;

  /** {@link #autoCommit}: not observed. */
  public static final int AUTOCOMMIT_UNKNOWN = -1;

  /**
   * True while JDBC resource tracking is on ({@code jdbc.leak.enabled}, set by the core when its
   * tracker starts and at every change): the advice reads it before it does any tracking work. The
   * default is the default of the key; the first borrow starts the tracker, which corrects it.
   */
  public static volatile boolean enabled = true;

  /**
   * {@code jdbc.fetch.excess-rows} (set by the core; 0: off; default the key's default): the JDBC
   * helper copies it into each new {@link FetchState}, so that the per-row path compares two plain
   * fields.
   */
  public static volatile long fetchExcessRows = 10_000L;

  private static final AtomicIntegerFieldUpdater<ConnTrack> STATE =
      AtomicIntegerFieldUpdater.newUpdater(ConnTrack.class, "state");

  /** {@code System.nanoTime()} of the borrow. */
  public final long borrowNanos;

  /** {@code tx_id} of the transaction that borrowed the connection; 0 outside a transaction. */
  public final long txId;

  /** {@link Thread#getId()} of the borrowing thread. */
  public final long threadId;

  /**
   * {@code POOL} dictionary id of the pool (or data source class) that handed it out; 0 unknown.
   */
  public final long poolId;

  /** {@code DB_TARGET} id known at the borrow; 0 unknown. */
  public final long targetId;

  /** Sequence number of the borrow's DBC step in its transaction; -1 when none. */
  public final int dbcSeq;

  /**
   * The connection the application received, weakly: a borrow whose connection was collected
   * without {@code close()} is found by {@code argos-watch} (10 §20.1 {@code where=gc}).
   */
  public final WeakReference<Object> connection;

  /** Registry slot of the core (set once by the core), -1 when the borrow is not listed. */
  public int slot = -1;

  /** Acquisition stack as {@code FRAME} ids ({@code jdbc.leak.capture-stack}); null when none. */
  public long[] stack;

  /**
   * Observed auto-commit mode: {@link #AUTOCOMMIT_UNKNOWN}, 0 (false) or 1 (true). From the pool's
   * default (getter, once per pool) at the borrow and {@code setAutoCommit} afterwards.
   */
  public int autoCommit = AUTOCOMMIT_UNKNOWN;

  /** A write SQL ran with auto-commit off since the borrow or the last commit or rollback. */
  public boolean dirty;

  /** SQL step of the last write that made the borrow {@link #dirty}; -1 when none recorded. */
  public int dirtySeq = -1;

  /** SQL id of the last write that made the borrow {@link #dirty}; 0 when none. */
  public long dirtySqlId;

  /** Statements made on this borrow and not closed yet (all of them, also beyond the slots). */
  public int openStatements;

  /** States of open statements, {@link #MAX_STATEMENTS} slots; null until the first statement. */
  public SqlState[] statements;

  /** True once a thread other than the borrowing one used the connection (10 §20.1 hand-off). */
  public boolean handedOff;

  /** True when the data source is XA or JTA, or its pool is ignored: no COMMIT_MISSING. */
  public boolean noCommitCheck;

  /** Set by {@code argos-watch} when the borrow passed the held threshold (once). */
  public volatile boolean heldLong;

  /** True once the HELD_LONG step of a transaction borrow was written (app thread). */
  public boolean heldLongRecorded;

  /** True once the transaction of the borrow ended (its later issues are outside it). */
  public volatile boolean txEnded;

  /** True when the transaction end reported this borrow as not closed. */
  public boolean notClosedReported;

  /** 0 while open, 1 once closed ({@link #markClosed()}). */
  private volatile int state;

  public ConnTrack(
      long borrowNanos,
      long txId,
      long threadId,
      long poolId,
      long targetId,
      int dbcSeq,
      Object connection) {
    this.borrowNanos = borrowNanos;
    this.txId = txId;
    this.threadId = threadId;
    this.poolId = poolId;
    this.targetId = targetId;
    this.dbcSeq = dbcSeq;
    this.connection = new WeakReference<Object>(connection);
  }

  /** The bit of {@code kind} in {@code jdbc_issue_flags}; 0 for an unknown kind. */
  public static int bit(int kind) {
    return kind >= 1 && kind <= MAX_KIND ? 1 << (kind - 1) : 0;
  }

  /** True until {@link #markClosed()}. */
  public boolean isOpen() {
    return state == 0;
  }

  /** Marks the borrow closed; true for the first call only (a close is judged once, DSN-10-21). */
  public boolean markClosed() {
    return STATE.compareAndSet(this, 0, 1);
  }

  /**
   * A statement made on this borrow ({@code createStatement}, {@code prepareStatement}, {@code
   * prepareCall}): counted open, kept in a free slot when there is one ({@link SqlState#owner},
   * {@link SqlState#ownerSlot}); a different thread than the borrowing one marks the hand-off.
   */
  public void statementOpened(SqlState statement, long currentThreadId) {
    if (currentThreadId != threadId) {
      handedOff = true;
    }
    if (openStatements < Integer.MAX_VALUE) {
      openStatements++;
    }
    statement.owner = this;
    statement.ownerSlot = -1;
    SqlState[] slots = statements;
    if (slots == null) {
      slots = new SqlState[MAX_STATEMENTS];
      statements = slots;
    }
    for (int i = 0; i < slots.length; i++) {
      if (slots[i] == null) {
        slots[i] = statement;
        statement.ownerSlot = i;
        return;
      }
    }
  }

  /** {@code Statement.close()} of a statement of this borrow (once per statement). */
  public void statementClosed(SqlState statement) {
    if (openStatements > 0) {
      openStatements--;
    }
    int i = statement.ownerSlot;
    SqlState[] slots = statements;
    if (slots != null && i >= 0 && i < slots.length && slots[i] == statement) {
      slots[i] = null;
    }
    statement.ownerSlot = -1;
  }

  /**
   * {@code setAutoCommit(value)} returned normally: the mode is known; switching auto-commit on
   * commits (JDBC), so the borrow is clean again.
   */
  public void autoCommitSet(boolean value) {
    autoCommit = value ? 1 : 0;
    if (value) {
      clean();
    }
  }

  /** {@code commit()} or {@code rollback()}: nothing written since. */
  public void clean() {
    dirty = false;
    dirtySeq = -1;
    dirtySqlId = 0L;
  }
}
