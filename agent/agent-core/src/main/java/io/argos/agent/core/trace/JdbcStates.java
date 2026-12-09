/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.agent.core.trace;

import io.argos.agent.core.jdbc.JdbcTxState;
import java.util.concurrent.atomic.AtomicReferenceFieldUpdater;

/**
 * Holder of the updater of {@code Transaction.jdbc} (10 §20.1), outside {@link Transaction} so that
 * its fields keep the T-AG-004 types (as {@code EndState} does for {@code TraceContext}).
 */
final class JdbcStates {
  static final AtomicReferenceFieldUpdater<Transaction, JdbcTxState> UPDATER =
      AtomicReferenceFieldUpdater.newUpdater(Transaction.class, JdbcTxState.class, "jdbc");

  private JdbcStates() {}
}
