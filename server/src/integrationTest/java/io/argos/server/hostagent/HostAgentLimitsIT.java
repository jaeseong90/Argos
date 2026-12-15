/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.hostagent;

import static io.argos.server.testing.hostagent.OtlpRequests.host;
import static io.argos.server.testing.hostagent.OtlpRequests.hostScrape;
import static io.argos.server.testing.hostagent.OtlpRequests.resource;
import static org.assertj.core.api.Assertions.assertThat;

import io.argos.server.auth.Role;
import io.argos.server.entity.api.EntityKind;
import io.argos.server.entity.api.EntityRegistry;
import io.argos.server.entity.api.EntityUpsert;
import io.argos.server.hostagent.HostAgentIntakeIT.OffsetClock;
import io.argos.server.metricstore.api.MetricKind;
import io.argos.server.metricstore.api.MetricPoint;
import io.argos.server.metricstore.api.MetricSink;
import io.argos.server.otlp.proto.collector.metrics.v1.ExportMetricsServiceRequest;
import io.argos.server.otlp.proto.metrics.v1.ResourceMetrics;
import io.argos.server.testing.ServerTestEnvironment;
import io.argos.server.testing.auth.ApiResponse;
import io.argos.server.testing.auth.ApiTestClient;
import io.argos.server.testing.auth.ArgosTestServer;
import io.argos.server.testing.auth.TestUsers;
import io.argos.server.testing.hostagent.OtlpClient;
import io.argos.server.testing.hostagent.OtlpClient.Result;
import io.grpc.Status;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/**
 * The host agent's share of the metric store on the real server with PostgreSQL and ClickHouse
 * (ADR-0011 C-339 (3), SEC-142): about 300 hosts of one host token, added at the token's 60 new
 * hosts a minute, fill at most half of the store's series (a small total cap through the
 * development key {@code argos.testing.metric-series-total}); the rest of their series are dropped
 * and counted as {@code cap_origin}, and database and Kafka series are still admitted.
 */
@Tag("integration")
@Tag("req:C-339")
@Tag("req:SEC-142")
class HostAgentLimitsIT {

  /** The store's total cap in this test: the host agent may take half of it. */
  static final int TOTAL = 4_000;

  static final OffsetClock CLOCK = new OffsetClock();

  private static ServerTestEnvironment env;
  private static ArgosTestServer server;
  private static ApiTestClient admin;
  private static OtlpClient otlp;

  @BeforeAll
  static void start() throws Exception {
    env = ServerTestEnvironment.start();
    Map<String, Object> p = new LinkedHashMap<>();
    p.put("argos.ratelimit.api-per-user-per-second", "100000");
    p.put("argos.ratelimit.api-burst-per-user", "100000");
    // the test clock jumps over more than the 15-minute access token lifetime
    p.put("argos.auth.access-ttl", "6h");
    p.put("argos.testing.metric-series-total", Integer.toString(TOTAL));
    server = ArgosTestServer.start(env, p, CLOCK.installer());
    TestUsers users = new TestUsers(env);
    TestUsers.TestUser a = users.create(Role.ADMIN, o -> o.mustChangePassword(false));
    admin = server.client();
    assertThat(admin.login(a.username(), a.password()).status()).isEqualTo(200);
    otlp = OtlpClient.tls(server.collectorPort(), env.collectorCaCertificate());
  }

  @AfterAll
  static void stop() {
    if (otlp != null) {
      otlp.close();
    }
    if (server != null) {
      server.close();
    }
    if (env != null) {
      env.close();
    }
  }

  private static Map<String, Double> cpu() {
    Map<String, Double> m = new LinkedHashMap<>();
    m.put("user", 1.0);
    m.put("system", 1.0);
    m.put("idle", 2.0);
    return m;
  }

  private static double hostAgentSeries() {
    Gauge g = server.bean(MeterRegistry.class).find("argos.metricstore.series.host.agent").gauge();
    assertThat(g).isNotNull();
    return g.value();
  }

  private static double dropped(String reason) {
    Counter c =
        server
            .bean(MeterRegistry.class)
            .find("argos.metricstore.dropped")
            .tag("reason", reason)
            .counter();
    return c == null ? 0 : c.count();
  }

  @Test
  @DisplayName(
      "T-SV-713: 300 hosts of one host token (60 new hosts a minute) take at most half of the"
          + " metric store's series; their other series are dropped as cap_origin; database and"
          + " Kafka series are still admitted")
  void hostAgentTakesAtMostHalfTheStore() {
    ApiResponse issued = admin.post("/api/v1/admin/host-agents/tokens", Map.of("name", "it-flood"));
    assertThat(issued.status()).as(issued.toString()).isEqualTo(201);
    String token = issued.json().path("data").path("token").asString();
    long rejected = 0;
    for (int round = 0; round < 5; round++) {
      Instant at = CLOCK.instant();
      Instant start = at.minusSeconds(3600);
      List<ResourceMetrics> resources = new ArrayList<>();
      for (int i = 0; i < 61; i++) {
        resources.add(
            resource(
                host(String.format("flood-%d-%02d", round, i)), hostScrape(start, at, cpu(), 1)));
      }
      Result r =
          otlp.export(
              token,
              ExportMetricsServiceRequest.newBuilder().addAllResourceMetrics(resources).build());
      assertThat(r.code()).as(r.toString()).isEqualTo(Status.Code.OK);
      // the 61st host of each minute is refused (60 new hosts a minute)
      assertThat(r.errorMessage()).contains("more than 60 new hosts per minute");
      rejected += r.rejectedDataPoints();
      CLOCK.jumpTo(CLOCK.instant().plusSeconds(61));
    }
    assertThat(rejected).isPositive();
    assertThat(server.bean(HostAgentTracker.class).list()).hasSize(300);
    assertThat(hostAgentSeries()).isLessThanOrEqualTo(TOTAL / 2.0).isGreaterThan(TOTAL / 4.0);
    assertThat(dropped("cap_origin")).isPositive();
    assertThat(dropped("cap_total")).isZero();

    EntityRegistry entities = server.bean(EntityRegistry.class);
    long db =
        entities.upsert(
            new EntityUpsert(
                EntityKind.DATABASE,
                "postgresql://limits-db:5432",
                "limits-db",
                "prod",
                Map.of(),
                "integration"));
    long kafka =
        entities.upsert(
            new EntityUpsert(
                EntityKind.KAFKA_CLUSTER,
                "kafka://limits-cluster",
                "limits-cluster",
                "prod",
                Map.of(),
                "integration"));
    Instant now = CLOCK.instant();
    List<MetricPoint> others = new ArrayList<>();
    for (int i = 0; i < 50; i++) {
      others.add(
          new MetricPoint(
              db, "db_it_sessions", Map.of("state", "s" + i), MetricKind.GAUGE, "1", now, i));
      others.add(
          new MetricPoint(
              kafka, "kafka_it_lag", Map.of("group", "g" + i), MetricKind.GAUGE, "1", now, i));
    }
    MetricSink.WriteResult w = server.bean(MetricSink.class).write(others);
    assertThat(w.accepted()).as("%s", w).isEqualTo(100);
    assertThat(w.droppedByCap()).isZero();
  }
}
