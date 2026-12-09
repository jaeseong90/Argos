/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.ndm;

import static org.assertj.core.api.Assertions.assertThat;

import io.argos.server.auth.Role;
import io.argos.server.entity.api.EntityIds;
import io.argos.server.integrations.spi.snmp.Oid;
import io.argos.server.integrations.spi.snmp.SnmpValue;
import io.argos.server.metricstore.MetricStoreLimits;
import io.argos.server.testing.ServerTestEnvironment;
import io.argos.server.testing.ServerTestEnvironment.PgAccount;
import io.argos.server.testing.auth.ApiResponse;
import io.argos.server.testing.auth.ApiTestClient;
import io.argos.server.testing.auth.ArgosTestServer;
import io.argos.server.testing.auth.TestUsers;
import io.argos.server.testing.snmp.FakeSnmpAgent;
import io.argos.storage.clickhouse.Account;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.SortedMap;
import java.util.TreeMap;
import org.awaitility.Awaitility;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestMethodOrder;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.databind.JsonNode;

/**
 * T-SV-325a~c: the metric store's series cap on a network device (ADR-0011 C-307, docs/24 section
 * 9.2) on the real server with PostgreSQL and ClickHouse. An operator profile in the profile
 * directory (self-made OIDs under the documentation enterprise 32473) maps a 2,100-row sensor table
 * of the in-JVM fake agent to one series per row, more than the 2,000 series one entity may have
 * ({@link MetricStoreLimits#MAX_SERIES_PER_ENTITY}, a constant of the store: the test reaches it
 * instead of lowering it).
 */
@Tag("integration")
@Tag("req:C-307")
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class NdmSeriesCapIT {

  static final String BASE = "/api/v1/network";
  static final int ROWS = 2_100;
  static final String SYS_OBJECT_ID = "1.3.6.1.4.1.32473.99.1";
  static final String SENSOR_TABLE = "1.3.6.1.4.1.32473.99.2";
  static final String SENSOR_VALUE = SENSOR_TABLE + ".1.2";
  static final String METRIC = "snmp_temperature_celsius";

  @TempDir static Path dir;

  private static ServerTestEnvironment env;
  private static ArgosTestServer server;
  private static ApiTestClient admin;
  private static FakeSnmpAgent agent;
  private static String metricsToken;
  private static String entity;
  private static long deviceEntity;

  @BeforeAll
  static void start() throws Exception {
    Path profiles = Files.createDirectories(dir.resolve("profiles"));
    Files.writeString(
        profiles.resolve("it-cap.yaml"),
        String.join(
            "\n",
            "# SPDX-License-Identifier: Apache-2.0",
            "# Integration test profile: self-made OIDs under the documentation enterprise 32473.",
            "profile: it-cap",
            "version: 1",
            "description: A sensor table with more rows than one entity may have series.",
            "match:",
            "  sys_object_id: [\"" + SYS_OBJECT_ID + "\"]",
            "metrics:",
            "  - name: " + METRIC,
            "    source: \"ARGOS-IT-SENSOR::value\"",
            "    table: " + SENSOR_TABLE,
            "    column: " + SENSOR_VALUE,
            "    kind: gauge",
            "    unit: celsius",
            "    labels:",
            "      sensor:",
            "        index: true",
            ""));
    env = ServerTestEnvironment.start();
    Map<String, Object> p = new LinkedHashMap<>();
    p.put("argos.ratelimit.api-per-user-per-second", "100000");
    p.put("argos.ratelimit.api-burst-per-user", "100000");
    p.put("argos.testing.ndm-allow-loopback", "true");
    p.put("argos.ndm.profile-dir", profiles.toString());
    metricsToken = NdmSelfMetrics.configure(p, dir);
    server = ArgosTestServer.start(env, p);
    TestUsers.TestUser a = new TestUsers(env).create(Role.ADMIN, o -> o.mustChangePassword(false));
    admin = server.client();
    assertThat(admin.login(a.username(), a.password()).status()).isEqualTo(200);

    String community = NdmItData.secret("comm-");
    SortedMap<Oid, SnmpValue> m = new TreeMap<>();
    m.put(Oid.parse("1.3.6.1.2.1.1.1.0"), SnmpValue.text("Argos series cap test device"));
    m.put(Oid.parse("1.3.6.1.2.1.1.2.0"), SnmpValue.oid(Oid.parse(SYS_OBJECT_ID)));
    m.put(FakeSnmpAgent.SYS_UP_TIME, SnmpValue.timeTicks(0));
    m.put(Oid.parse("1.3.6.1.2.1.1.5.0"), SnmpValue.text("cap-it"));
    m.put(Oid.parse("1.3.6.1.2.1.2.1.0"), SnmpValue.integer(0));
    for (int i = 1; i <= ROWS; i++) {
      m.put(Oid.parse(SENSOR_VALUE + "." + i), SnmpValue.gauge32(20 + i % 30));
    }
    agent = FakeSnmpAgent.builder().community(community).records(m).liveSysUpTime().start();
    String cred = NdmItData.v2cCredential(admin, "cap-v2c", community);
    Map<String, Object> b = new LinkedHashMap<>();
    b.put("address", "127.0.0.1");
    b.put("port", agent.port());
    b.put("name", "cap-it");
    b.put("credential_id", cred);
    b.put("profile_pin", "it-cap");
    b.put(
        "items",
        Map.of(
            "snmp_reachability", Map.of("enabled", true, "interval_seconds", 10),
            "snmp_health", Map.of("enabled", true, "interval_seconds", 60)));
    ApiResponse r = admin.post("/api/v1/admin/network/devices", b);
    assertThat(r.status()).as(r.toString()).isEqualTo(201);
    entity = r.json().path("data").path("entity_id").asString();
    deviceEntity = EntityIds.parse(entity);
    Awaitility.await()
        .atMost(Duration.ofSeconds(150))
        .pollInterval(Duration.ofSeconds(1))
        .until(() -> "warning".equals(health().path("status").asString()));
  }

  @AfterAll
  static void stop() {
    try {
      if (agent != null) {
        agent.close();
      }
      if (server != null) {
        server.close();
      }
    } finally {
      if (env != null) {
        env.close();
      }
    }
  }

  @Test
  @Order(1)
  @DisplayName(
      "T-SV-325a at the series cap the new series are dropped: the device entity keeps exactly"
          + " 2,000 series (its reachability series and the first sensor rows), ClickHouse has"
          + " points of those series only, and the kept series keep receiving points on the next"
          + " run")
  void newSeriesDropped() throws Exception {
    Awaitility.await()
        .atMost(Duration.ofSeconds(30))
        .pollInterval(Duration.ofSeconds(1))
        .until(() -> pgCount("SELECT count(*) FROM argos.metric_series WHERE entity_id = ?") > 0);
    Awaitility.await()
        .atMost(Duration.ofSeconds(30))
        .pollInterval(Duration.ofSeconds(1))
        .until(
            () ->
                pgCount("SELECT count(*) FROM argos.metric_series WHERE entity_id = ?")
                    == MetricStoreLimits.MAX_SERIES_PER_ENTITY);
    long sensors =
        pgCount(
            "SELECT count(*) FROM argos.metric_series WHERE entity_id = ? AND name = '"
                + METRIC
                + "'");
    long others = MetricStoreLimits.MAX_SERIES_PER_ENTITY - sensors;
    assertThat(sensors).as("sensor rows over the cap are dropped").isLessThan(ROWS);
    assertThat(others).as("the reachability series came first").isBetween(4L, 50L);
    assertThat(
            pgCount(
                "SELECT count(*) FROM argos.metric_series WHERE entity_id = ?"
                    + " AND name = 'snmp_device_reachable'"))
        .isEqualTo(1);
    String ch = Long.toUnsignedString(deviceEntity);
    Awaitility.await()
        .atMost(Duration.ofSeconds(30))
        .pollInterval(Duration.ofSeconds(1))
        .until(
            () ->
                env.clickHouse(Account.READER)
                        .scalarLong(
                            "SELECT uniqExact(series_id) FROM argos.metric_point WHERE"
                                + " entity_id = "
                                + ch
                                + " AND name = '"
                                + METRIC
                                + "'")
                    == sensors);
    // The next health run (60 s later): the kept series get a second point, no series is added.
    String perSeries =
        "SELECT min(c) FROM (SELECT series_id, count() AS c FROM argos.metric_point WHERE"
            + " entity_id = "
            + ch
            + " AND name = '"
            + METRIC
            + "' GROUP BY series_id)";
    Awaitility.await()
        .atMost(Duration.ofSeconds(120))
        .pollInterval(Duration.ofSeconds(2))
        .until(() -> env.clickHouse(Account.READER).scalarLong(perSeries) >= 2);
    assertThat(pgCount("SELECT count(*) FROM argos.metric_series WHERE entity_id = ?"))
        .isEqualTo(MetricStoreLimits.MAX_SERIES_PER_ENTITY);
    assertThat(
            env.clickHouse(Account.READER)
                .scalarLong(
                    "SELECT uniqExact(series_id) FROM argos.metric_point WHERE entity_id = "
                        + ch
                        + " AND name = '"
                        + METRIC
                        + "'"))
        .isEqualTo(sensors);
    System.out.printf(
        "[T-SV-325a] series of the device=%d (sensors %d, other %d) of %d rows%n",
        MetricStoreLimits.MAX_SERIES_PER_ENTITY, sensors, others, ROWS);
  }

  @Test
  @Order(2)
  @DisplayName(
      "T-SV-325b argos_ndm_dropped_total{reason=\"series_cap\"} counts the runs the cap cut, on"
          + " the management endpoint")
  void droppedCounter() throws Exception {
    double dropped =
        NdmSelfMetrics.value(
            NdmSelfMetrics.scrape(server, metricsToken),
            "argos_ndm_dropped_total",
            Map.of("reason", "series_cap"));
    assertThat(dropped).isGreaterThanOrEqualTo(2.0);
    System.out.printf("[T-SV-325b] argos_ndm_dropped_total{reason=series_cap} %.0f%n", dropped);
  }

  @Test
  @Order(3)
  @DisplayName(
      "T-SV-325c the device's collection status: snmp_health WARNING series_cap with its hint,"
          + " the device overall warning, reachability still ok")
  void collectionState() {
    JsonNode h = health();
    assertThat(h.path("status").asString()).isEqualTo("warning");
    assertThat(h.path("reason").asString()).isEqualTo("series_cap");
    assertThat(h.path("hint").asString()).contains("series cap");
    JsonNode mon = monitoring();
    assertThat(mon.path("overall").asString()).isEqualTo("warning");
    assertThat(mon.path("state").asString()).isEqualTo("up");
    for (JsonNode i : mon.path("items")) {
      if ("snmp_reachability".equals(i.path("item").asString())) {
        assertThat(i.path("status").asString()).isEqualTo("ok");
      }
    }
  }

  // --- helpers ---------------------------------------------------------------------------------

  private static JsonNode monitoring() {
    ApiResponse r = admin.get(BASE + "/devices/" + entity + "/monitoring");
    assertThat(r.status()).as(r.toString()).isEqualTo(200);
    return r.json().path("data");
  }

  private static JsonNode health() {
    for (JsonNode i : monitoring().path("items")) {
      if ("snmp_health".equals(i.path("item").asString())) {
        return i;
      }
    }
    throw new AssertionError("no snmp_health item");
  }

  /** A count with the device entity as the only parameter. */
  private static long pgCount(String sql) throws SQLException {
    try (Connection c = env.connect(PgAccount.APP);
        PreparedStatement ps = c.prepareStatement(sql)) {
      ps.setLong(1, deviceEntity);
      try (ResultSet rs = ps.executeQuery()) {
        rs.next();
        return rs.getLong(1);
      }
    }
  }
}
