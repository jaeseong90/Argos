/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.hostagent;

import java.util.List;

/** Where the host agent intake puts the top-process rows ({@link HostProcessWriter}). */
@FunctionalInterface
public interface HostProcessSink {

  /**
   * Queues rows for {@code host_processes}; never blocks.
   *
   * @return the rows not queued (a full queue), counted by the sink
   */
  int add(List<HostProcessRow> rows);
}
