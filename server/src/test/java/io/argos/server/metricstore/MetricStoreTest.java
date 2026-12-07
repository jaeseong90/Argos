/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.metricstore;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.google.protobuf.ByteString;
import io.argos.server.auth.AuthTestProperties;
import io.argos.server.entity.api.EntityKind;
import io.argos.server.metricstore.api.MetricKind;
import io.argos.server.metricstore.api.MetricPoint;
import io.argos.server.metricstore.api.MetricSink.WriteResult;
import io.argos.server.storage.api.BlockToken;
import io.argos.server.storage.api.Table;
import io.argos.server.storage.clickhouse.BlockInserter;
import io.argos.server.storage.postgres.metricstore.MetricSeriesRepository;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DataAccessResourceFailureException;

/**
 * T-SV-128 (ADR-0011 C-295 (2)): the metric store's write path with a recording ClickHouse and a
 * stubbed dictionary: results, drop counters, the never-silent drop log, retries with the same
 * deduplication token, and failures of PostgreSQL that never reach the producer.
 */
@Tag("req:C-290")
class MetricStoreTest {

  private final FakeEntities entities = new FakeEntities();
  private final MetricSeriesRepository repository = mock(MetricSeriesRepository.class);
  private final ApmMetricCatalog apm = mock(ApmMetricCatalog.class);
  private final SimpleMeterRegistry meters = new SimpleMeterRegistry();
  private final Instant now = Instant.now().truncatedTo(java.time.temporal.ChronoUnit.SECONDS);
  private MetricStore store;

  /** Records every insert; fails the first {@code failures} attempts. */
  private static final class Recorder implements BlockInserter {
    final List<String> tokens = Collections.synchronizedList(new ArrayList<>());
    final List<ByteString> blocks = Collections.synchronizedList(new ArrayList<>());
    final AtomicInteger failures = new AtomicInteger();

    @Override
    public void insert(Table table, BlockToken token, ByteString rowBinary) throws Exception {
      assertThat(table).isEqualTo(Table.METRIC_POINT);
      tokens.add(token.value());
      if (failures.getAndDecrement() > 0) {
        throw new java.io.IOException("ClickHouse down");
      }
      blocks.add(rowBinary);
    }
  }

  private MetricStore store() {
    MetricStore s =
        new MetricStore(
            entities.registryProvider(),
            repository,
            apm,
            AuthTestProperties.defaults(),
            meters,
            Clock.fixed(now, ZoneOffset.UTC));
    store = s;
    return s;
  }

  @AfterEach
  void stop() {
    if (store != null) {
      store.stop();
    }
  }

  private MetricPoint point(long entity, String name, Map<String, String> labels, double v) {
    return new MetricPoint(entity, name, labels, MetricKind.GAUGE, "1", now, v);
  }

  private double dropped(String reason) {
    return meters.counter("argos.metricstore.dropped", "reason", reason).count();
  }

  @Test
  @DisplayName(
      "T-SV-128a write() answers accepted, invalid and capped counts, counts every drop by reason"
          + " and remembers the drops of the name for the API; unknown entities are invalid")
  void writeResult() {
    long db = entities.add(EntityKind.DATABASE, "postgresql://db:5432", Map.of("env", "prod"));
    MetricStore s = store();
    List<MetricPoint> batch = new ArrayList<>();
    batch.add(point(db, "pg_connections", Map.of("database", "shop"), 3));
    batch.add(point(db, "Bad", Map.of(), 1));
    batch.add(point(12345, "pg_connections", Map.of(), 1));
    batch.add(point(db, "pg_connections", Map.of("env", "x"), 1));
    WriteResult r = s.write(batch);
    assertThat(r).isEqualTo(new WriteResult(1, 3, 0));
    assertThat(dropped("invalid_name")).isEqualTo(1);
    assertThat(dropped("unknown_entity")).isEqualTo(1);
    assertThat(dropped("invalid_label")).isEqualTo(1);
    assertThat(s.queuedPoints()).isEqualTo(1);
    assertThat(s.drops().forName("pg_connections", now))
        .extracting(DropLog.Drop::reason)
        .containsExactlyInAnyOrder("unknown_entity", "invalid_label");
    assertThat(s.write(List.of())).isEqualTo(new WriteResult(0, 0, 0));
    assertThat(s.write(null)).isEqualTo(new WriteResult(0, 0, 0));
  }

  @Test
  @DisplayName(
      "T-SV-128b points of new series beyond 2,000 per entity are dropped as cap_entity and shown;"
          + " the series already admitted keep flowing")
  void entityCap() {
    long db = entities.add(EntityKind.DATABASE, "mysql://db:3306", Map.of());
    MetricStore s = store();
    List<MetricPoint> batch = new ArrayList<>();
    for (int i = 0; i < MetricStoreLimits.MAX_SERIES_PER_ENTITY + 5; i++) {
      batch.add(point(db, "mysql_table_rows", Map.of("table", "t" + i), i));
    }
    WriteResult r = s.write(batch);
    assertThat(r.accepted()).isEqualTo(MetricStoreLimits.MAX_SERIES_PER_ENTITY);
    assertThat(r.droppedByCap()).isEqualTo(5);
    assertThat(dropped("cap_entity")).isEqualTo(5);
    assertThat(s.drops().forEntity(db, now))
        .singleElement()
        .satisfies(d -> assertThat(d.points()).isEqualTo(5));
    // Known series at the cap still pass.
    assertThat(s.write(List.of(point(db, "mysql_table_rows", Map.of("table", "t1"), 9))).accepted())
        .isEqualTo(1);
  }

  @Test
  @DisplayName(
      "T-SV-128c an agent metric name is refused (apm_name); the other kind of a stored name is a"
          + " kind_conflict")
  void namesOfTheAdapterAndKinds() {
    long host = entities.add(EntityKind.HOST, "web-1", Map.of());
    when(apm.isApmName("jvm_memory_used_bytes")).thenReturn(true);
    MetricStore s = store();
    assertThat(s.write(List.of(point(host, "jvm_memory_used_bytes", Map.of(), 1))).droppedInvalid())
        .isEqualTo(1);
    assertThat(dropped("apm_name")).isEqualTo(1);
    assertThat(s.write(List.of(point(host, "host_load", Map.of(), 1))).accepted()).isEqualTo(1);
    MetricPoint counter =
        new MetricPoint(host, "host_load", Map.of("cpu", "1"), MetricKind.COUNTER, null, now, 1);
    assertThat(s.write(List.of(counter)).droppedInvalid()).isEqualTo(1);
    assertThat(dropped("kind_conflict")).isEqualTo(1);
  }

  @Test
  @DisplayName(
      "T-SV-128d a failed insert is retried with the same insert_deduplication_token; the block"
          + " is written once, the dictionary first")
  void retrySameToken() throws Exception {
    long db = entities.add(EntityKind.DATABASE, "sqlserver://db:1433", Map.of());
    MetricStore s = store();
    s.backoffMinMs(5);
    Recorder recorder = new Recorder();
    recorder.failures.set(2);
    s.start(recorder);
    s.write(
        List.of(point(db, "mssql_sessions", Map.of(), 4), point(db, "mssql_waits", Map.of(), 1)));
    assertThat(s.awaitDrained(Duration.ofSeconds(20))).isTrue();
    long deadline = System.nanoTime() + Duration.ofSeconds(20).toNanos();
    while (recorder.blocks.isEmpty() && System.nanoTime() < deadline) {
      Thread.sleep(50);
    }
    assertThat(recorder.blocks).hasSize(1);
    assertThat(recorder.tokens).hasSize(3);
    assertThat(recorder.tokens.stream().distinct()).hasSize(1);
    assertThat(recorder.tokens.get(0)).matches("metrics-[0-9a-f]{8}:[1-9][0-9]*:1-1");
    assertThat(meters.counter("argos.metricstore.points.written").count()).isEqualTo(2);
    assertThat(meters.counter("argos.metricstore.insert.errors").count()).isEqualTo(2);
    org.mockito.Mockito.verify(repository).insertNames(any());
    org.mockito.Mockito.verify(repository).upsertSeries(any());
  }

  @Test
  @DisplayName(
      "T-SV-128e PostgreSQL down at the first write: the points are dropped as store_unavailable,"
          + " the producer gets no exception")
  void dictionaryUnavailable() {
    long db = entities.add(EntityKind.DATABASE, "oracle://db:1521/ORCL", Map.of());
    when(repository.names(anyInt())).thenThrow(new DataAccessResourceFailureException("down"));
    MetricStore s = store();
    WriteResult r = s.write(List.of(point(db, "oracle_sessions", Map.of(), 1)));
    assertThat(r).isEqualTo(new WriteResult(0, 0, 0));
    assertThat(dropped("store_unavailable")).isEqualTo(1);
  }

  @Test
  @DisplayName(
      "T-SV-128f a failed dictionary write is retried at the next round; the points still reach"
          + " ClickHouse")
  void dictionaryWriteRetried() throws Exception {
    long db = entities.add(EntityKind.DATABASE, "postgresql://db2:5432", Map.of());
    doThrow(new DataAccessResourceFailureException("down"))
        .doNothing()
        .when(repository)
        .upsertSeries(any());
    MetricStore s = store();
    s.write(List.of(point(db, "pg_locks", Map.of(), 1)));
    s.writeDictionary();
    assertThat(s.registry().drainPending().series()).as("given back after the failure").hasSize(1);
  }

  @Test
  @DisplayName("T-SV-128g after 10 failed attempts the block is dropped as write_failed and shown")
  void writeFailed() throws Exception {
    long db = entities.add(EntityKind.DATABASE, "postgresql://db3:5432", Map.of());
    MetricStore s = store();
    s.backoffMinMs(1);
    Recorder recorder = new Recorder();
    recorder.failures.set(100);
    s.start(recorder);
    s.write(List.of(point(db, "pg_deadlocks", Map.of(), 1)));
    long deadline = System.nanoTime() + Duration.ofSeconds(60).toNanos();
    while (dropped("write_failed") < 1 && System.nanoTime() < deadline) {
      Thread.sleep(50);
    }
    assertThat(dropped("write_failed")).isEqualTo(1);
    assertThat(recorder.tokens).hasSize(MetricStore.MAX_ATTEMPTS);
    assertThat(s.drops().forName("pg_deadlocks", Instant.now()))
        .extracting(DropLog.Drop::reason)
        .contains("write_failed");
  }
}
