/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.hostagent;

import static org.assertj.core.api.Assertions.assertThat;

import com.google.protobuf.ByteString;
import io.argos.server.storage.api.BlockToken;
import io.argos.server.storage.api.Table;
import io.argos.server.storage.clickhouse.RowBinaryBuffer;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import org.awaitility.Awaitility;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/** The ClickHouse writer of {@code host_processes} (CH V012, ADR-0011 C-343 (1)). */
@Tag("req:C-343")
class HostProcessWriterTest {

  private record Insert(Table table, BlockToken token, ByteString block) {}

  private static HostProcessRow row(int n) {
    return new HostProcessRow(
        Instant.parse("2026-12-14T08:00:00Z").plusSeconds(30L * n), 42, "java", 3, 12.5, 1 << 20);
  }

  @Test
  @DisplayName(
      "T-SV-813: top-process rows reach host_processes as one block with the table's header and"
          + " the columns ts, entity_id, name, processes, cpu_percent (Float32, NaN when"
          + " unknown), rss_bytes; a failed insert is retried with the same token; a full queue"
          + " refuses the rows and counts them (the intake never waits)")
  void blocksRetriesAndDrops() {
    assertThat(Table.HOST_PROCESSES.columns().stream().map(c -> c.name()).toList())
        .containsExactly("ts", "entity_id", "name", "processes", "cpu_percent", "rss_bytes");
    RowBinaryBuffer one = new RowBinaryBuffer(64);
    HostProcessWriter.encode(one, row(0));
    ByteBuffer b = ByteBuffer.wrap(one.toByteString().toByteArray()).order(ByteOrder.LITTLE_ENDIAN);
    assertThat(b.getInt()).isEqualTo((int) Instant.parse("2026-12-14T08:00:00Z").getEpochSecond());
    assertThat(b.getLong()).isEqualTo(42);
    int len = b.get();
    byte[] name = new byte[len];
    b.get(name);
    assertThat(new String(name, StandardCharsets.UTF_8)).isEqualTo("java");
    assertThat(b.getInt()).isEqualTo(3);
    assertThat(b.getFloat()).isEqualTo(12.5f);
    assertThat(b.getLong()).isEqualTo(1 << 20);
    assertThat(b.remaining()).isZero();
    RowBinaryBuffer nan = new RowBinaryBuffer(64);
    HostProcessWriter.encode(nan, new HostProcessRow(Instant.EPOCH, 1, "x", 1, Double.NaN, 0));
    ByteBuffer n = ByteBuffer.wrap(nan.toByteString().toByteArray()).order(ByteOrder.LITTLE_ENDIAN);
    n.position(4 + 8 + 2 + 4);
    assertThat(Float.isNaN(n.getFloat())).isTrue();

    List<Insert> calls = new CopyOnWriteArrayList<>();
    AtomicInteger failures = new AtomicInteger(1);
    SimpleMeterRegistry meters = new SimpleMeterRegistry();
    try (HostProcessWriter writer =
        new HostProcessWriter(
            null,
            (table, token, block) -> {
              calls.add(new Insert(table, token, block));
              if (failures.getAndDecrement() > 0) {
                throw new IllegalStateException("insert failed");
              }
            },
            meters)) {
      writer.backoffMinMs(1);
      assertThat(writer.add(List.of(row(0), row(1), row(2)))).isZero();
      writer.start();
      Awaitility.await()
          .atMost(Duration.ofSeconds(10))
          .until(() -> meters.counter("argos.host.processes.written").count() >= 3);
      assertThat(calls).hasSize(2);
      assertThat(calls.get(0).table()).isEqualTo(Table.HOST_PROCESSES);
      assertThat(calls.get(1).token()).isEqualTo(calls.get(0).token());
      assertThat(calls.get(1).block()).isEqualTo(calls.get(0).block());
      ByteString header = RowBinaryBuffer.header(Table.HOST_PROCESSES);
      assertThat(calls.get(0).block().startsWith(header)).isTrue();
      assertThat(calls.get(0).block().size()).isEqualTo(header.size() + 3 * one.length());
    }

    SimpleMeterRegistry other = new SimpleMeterRegistry();
    try (HostProcessWriter idle = new HostProcessWriter(null, (t, k, x) -> {}, other)) {
      List<HostProcessRow> full = new ArrayList<>();
      for (int i = 0; i < HostProcessWriter.QUEUE_ROWS; i++) {
        full.add(row(i));
      }
      assertThat(idle.add(full)).isZero();
      assertThat(idle.add(List.of(row(-1), row(-2)))).isEqualTo(2);
      assertThat(idle.queued()).isEqualTo(HostProcessWriter.QUEUE_ROWS);
      assertThat(other.counter("argos.host.processes.dropped", "reason", "queue_full").count())
          .isEqualTo(2.0);
    }
  }
}
