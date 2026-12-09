/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.ndm;

import static org.assertj.core.api.Assertions.assertThat;

import com.google.protobuf.ByteString;
import io.argos.server.integrations.spi.snmp.NdmEvent;
import io.argos.server.storage.api.BlockToken;
import io.argos.server.storage.api.Table;
import io.argos.server.storage.clickhouse.RowBinaryBuffer;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import org.awaitility.Awaitility;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/** The ClickHouse writer of {@code ndm_event} (CH V010, docs/24 section 9.3, ADR-0011 C-307). */
@Tag("req:C-307")
class NdmEventWriterTest {

  private record Insert(Table table, BlockToken token, ByteString block) {}

  private static NdmEvent event(long device, int n) {
    return new NdmEvent(
        Instant.parse("2026-12-08T10:00:00Z").plusSeconds(n),
        device,
        0,
        NdmEvent.Type.DEVICE_DOWN,
        "up",
        "down",
        "test " + n);
  }

  @Test
  @DisplayName(
      "T-SV-327d events reach ndm_event as one block with the header of the table; a failed"
          + " insert is retried with the same deduplication token; a full queue drops the event"
          + " and counts it (the poller never waits)")
  void blocksRetriesAndDrops() {
    List<Insert> calls = new CopyOnWriteArrayList<>();
    AtomicInteger failures = new AtomicInteger(1);
    SimpleMeterRegistry meters = new SimpleMeterRegistry();
    try (NdmEventWriter writer =
        new NdmEventWriter(
            null,
            (table, token, block) -> {
              calls.add(new Insert(table, token, block));
              if (failures.getAndDecrement() > 0) {
                throw new IllegalStateException("insert failed");
              }
            },
            meters)) {
      writer.backoffMinMs(1);
      for (int i = 0; i < 3; i++) {
        assertThat(writer.add(event(42, i))).isTrue();
      }
      writer.start();
      Awaitility.await()
          .atMost(Duration.ofSeconds(10))
          .until(
              () -> meters.counter("argos.ndm.events.written", "table", "ndm_event").count() >= 3);
      assertThat(calls).hasSize(2);
      assertThat(calls.get(0).table()).isEqualTo(Table.NDM_EVENT);
      assertThat(calls.get(1).token()).isEqualTo(calls.get(0).token());
      assertThat(calls.get(1).block()).isEqualTo(calls.get(0).block());
      ByteString header = RowBinaryBuffer.header(Table.NDM_EVENT);
      assertThat(calls.get(0).block().startsWith(header)).isTrue();
      RowBinaryBuffer one = new RowBinaryBuffer(96);
      NdmEventWriter.encode(one, event(42, 0));
      assertThat(calls.get(0).block().size())
          .as("three rows of about the same size after the header")
          .isGreaterThan(header.size() + 2 * one.length());
    }

    SimpleMeterRegistry other = new SimpleMeterRegistry();
    try (NdmEventWriter idle = new NdmEventWriter(null, (t, k, b) -> {}, other)) {
      for (int i = 0; i < NdmEventWriter.QUEUE_ROWS; i++) {
        assertThat(idle.add(event(7, i))).isTrue();
      }
      assertThat(idle.add(event(7, -1))).isFalse();
      assertThat(idle.queued()).isEqualTo(NdmEventWriter.QUEUE_ROWS);
      assertThat(other.counter("argos.ndm.events.dropped", "reason", "queue_full").count())
          .isEqualTo(1.0);
    }
  }

  @Test
  @DisplayName(
      "T-SV-327d the event store writes every event through the writer and still answers from"
          + " memory without one")
  void storeWritesThrough() {
    SimpleMeterRegistry meters = new SimpleMeterRegistry();
    try (NdmEventWriter writer = new NdmEventWriter(null, (t, k, b) -> {}, meters)) {
      NdmEventStore stored = new NdmEventStore(writer);
      assertThat(stored.stored()).isTrue();
      stored.event(event(9, 1));
      assertThat(writer.queued()).isEqualTo(1);
      NdmEventStore memory = new NdmEventStore();
      assertThat(memory.stored()).isFalse();
      memory.event(event(9, 1));
      assertThat(
              memory.query(
                  9,
                  0,
                  Instant.parse("2026-12-08T00:00:00Z"),
                  Instant.parse("2026-12-09T00:00:00Z"),
                  10))
          .hasSize(1);
    }
  }
}
