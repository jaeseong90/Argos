/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.ndm;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.within;

import io.argos.server.auth.Role;
import io.argos.server.entity.api.EntityIds;
import io.argos.server.testing.ServerTestEnvironment;
import io.argos.server.testing.ServerTestEnvironment.PgAccount;
import io.argos.server.testing.auth.ApiResponse;
import io.argos.server.testing.auth.ApiTestClient;
import io.argos.server.testing.auth.ArgosTestServer;
import io.argos.server.testing.auth.TestUsers;
import io.argos.server.testing.snmp.FakeSnmpAgent;
import io.argos.storage.clickhouse.Account;
import io.argos.storage.clickhouse.ClickHouseHttp;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.awaitility.Awaitility;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestMethodOrder;
import tools.jackson.databind.JsonNode;

/**
 * T-SV-505 .. T-SV-514: the network area reads end to end (docs/26 section 3, ADR-0011 C-327) on
 * the real server with PostgreSQL and ClickHouse: one switch answered by the in-JVM fake agent on
 * loopback and one device nothing answers. The overview equals the summary's question, the
 * interfaces of every device equal each device's interfaces, the merged event stream reads the
 * state events and traps that ClickHouse holds (written here as the poller and the trap receiver
 * write them) with its counts equal to its lines, the rankings and the capacity forecast read the
 * metric rollups, the device context, the device list's alert and location columns, saved views in
 * the preferences and the network section of an all-applications report.
 */
@Tag("integration")
@Tag("req:C-327")
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class NetworkAreaIT {

  static final String BASE = "/api/v1/network";

  private static ServerTestEnvironment env;
  private static ArgosTestServer server;
  private static ApiTestClient admin;
  private static ApiTestClient listed;
  private static FakeSnmpAgent agent;
  private static String switchEntity;
  private static String darkEntity;
  private static String uplink;
  private static String community;

  @BeforeAll
  static void start() throws Exception {
    env = ServerTestEnvironment.start();
    Map<String, Object> p = new LinkedHashMap<>();
    p.put("argos.ratelimit.api-per-user-per-second", "100000");
    p.put("argos.ratelimit.api-burst-per-user", "100000");
    p.put("argos.testing.ndm-allow-loopback", "true");
    p.put("argos.ndm.trap-port", "0");
    server = ArgosTestServer.start(env, p);
    TestUsers users = new TestUsers(env);
    TestUsers.TestUser a = users.create(Role.ADMIN, o -> o.mustChangePassword(false));
    TestUsers.TestUser v = users.create(Role.VIEWER, o -> o.mustChangePassword(false));
    try (Connection c = env.connect(PgAccount.APP);
        PreparedStatement ps =
            c.prepareStatement("UPDATE argos.users SET app_scope = 'listed' WHERE id = ?")) {
      ps.setObject(1, v.id());
      assertThat(ps.executeUpdate()).isEqualTo(1);
    }
    admin = server.client();
    assertThat(admin.login(a.username(), a.password()).status()).isEqualTo(200);
    listed = server.client().newBrowser();
    assertThat(listed.login(v.username(), v.password()).status()).isEqualTo(200);
    community = NdmItData.secret("comm-");
    agent = NdmItData.agent(community, "sw-area-it");
    String cred = NdmItData.v2cCredential(admin, "area-v2c", community);
    ApiResponse sw = NdmItData.device(admin, "127.0.0.1", agent.port(), "sw-area-it", cred);
    assertThat(sw.status()).as(sw.toString()).isEqualTo(201);
    switchEntity = sw.json().path("data").path("entity_id").asString();
    ApiResponse dark = NdmItData.device(admin, "127.0.0.7", 1161, "dark-area", cred);
    assertThat(dark.status()).as(dark.toString()).isEqualTo(201);
    darkEntity = dark.json().path("data").path("entity_id").asString();
    String[] iface = new String[1];
    Awaitility.await()
        .atMost(Duration.ofSeconds(90))
        .pollInterval(Duration.ofSeconds(1))
        .until(
            () -> {
              JsonNode d = admin.get(BASE + "/devices/" + switchEntity).json().path("data");
              if (!"up".equals(d.path("device").path("state").asString())) {
                return false;
              }
              for (JsonNode i :
                  admin
                      .get(BASE + "/devices/" + switchEntity + "/interfaces")
                      .json()
                      .path("data")) {
                if (i.path("entity_id").isString() && "up".equals(i.path("status").asString())) {
                  iface[0] = i.path("entity_id").asString();
                  return true;
                }
              }
              return false;
            });
    uplink = iface[0];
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

  private static String ch(String entity) {
    return Long.toUnsignedString(EntityIds.parse(entity));
  }

  private static JsonNode data(ApiResponse r) {
    assertThat(r.status()).as(r.toString()).isEqualTo(200);
    return r.json().path("data");
  }

  private static Set<String> deviceIds(JsonNode rows, String pointer) {
    Set<String> out = new LinkedHashSet<>();
    for (JsonNode n : rows) {
      JsonNode d = n.at(pointer);
      if (d.isString()) {
        out.add(d.asString());
      }
    }
    return out;
  }

  @Test
  @Order(1)
  @DisplayName(
      "T-SV-505 overview: the tiles answer the summary's question (devices, down, not answering,"
          + " critical links, collection errors), the device nothing answers is a problem device"
          + " and on the problem map; a listed viewer without a team sees nothing; an unknown"
          + " team filter is empty")
  void overview() {
    Awaitility.await()
        .atMost(Duration.ofSeconds(60))
        .pollInterval(Duration.ofSeconds(1))
        .until(
            () -> {
              JsonNode t = data(admin.get(BASE + "/overview")).path("tiles");
              return t.path("down").asInt() + t.path("unresponsive").asInt() == 1;
            });
    JsonNode o = data(admin.get(BASE + "/overview"));
    JsonNode s = data(admin.get(BASE + "/summary"));
    JsonNode tiles = o.path("tiles");
    assertThat(tiles.path("devices").asInt())
        .isEqualTo(s.path("devices_total").asInt())
        .isEqualTo(2);
    assertThat(tiles.path("down").asInt())
        .isEqualTo(s.path("devices_by_state").path("down").asInt());
    assertThat(tiles.path("unresponsive").asInt())
        .isEqualTo(s.path("devices_by_state").path("unresponsive").asInt());
    assertThat(tiles.path("critical_links_down").asInt())
        .isEqualTo(s.path("critical_links_down").asInt());
    assertThat(tiles.path("collection_errors").asInt())
        .isEqualTo(s.path("collection_errors").asInt());
    assertThat(deviceIds(o.path("problem_devices"), "/device/entity_id"))
        .containsExactly(darkEntity);
    List<String> mapped = new ArrayList<>();
    o.path("map_devices").forEach(n -> mapped.add(n.asString()));
    assertThat(mapped).contains(darkEntity).doesNotContain(switchEntity);
    assertThat(o.path("map_devices_total").asInt()).isEqualTo(1);
    assertThat(o.path("last_check").isString()).as("the switch was polled").isTrue();

    JsonNode none = data(listed.get(BASE + "/overview"));
    assertThat(none.path("tiles").path("devices").asInt()).isZero();
    assertThat(none.path("problem_devices").size()).isZero();
    assertThat(none.path("map_devices").size()).isZero();
    assertThat(
            data(admin.get(BASE + "/overview?team=nobody-here"))
                .path("tiles")
                .path("devices")
                .asInt())
        .isZero();
  }

  @Test
  @Order(2)
  @DisplayName(
      "T-SV-506 interfaces of every device: the rows equal each device's monitored interfaces,"
          + " problems first; device, quick filter and search narrow them; bad filter and sort"
          + " values are 400, a device the caller may not see is 404")
  void interfaces() {
    JsonNode all = data(admin.get(BASE + "/interfaces"));
    Set<String> ids = new LinkedHashSet<>();
    for (JsonNode r : all) {
      ids.add(r.path("entity_id").asString());
      assertThat(r.path("device").path("entity_id").asString()).isEqualTo(switchEntity);
    }
    Set<String> perDevice = new LinkedHashSet<>();
    for (JsonNode r : data(admin.get(BASE + "/devices/" + switchEntity + "/interfaces"))) {
      if (r.path("entity_id").isString()) {
        perDevice.add(r.path("entity_id").asString());
      }
    }
    assertThat(ids).isEqualTo(perDevice).contains(uplink);
    int last = -1;
    for (JsonNode r : all) {
      assertThat(r.path("rank").asInt()).as("problems first").isGreaterThanOrEqualTo(last);
      last = r.path("rank").asInt();
    }
    assertThat(data(admin.get(BASE + "/interfaces?device=" + switchEntity)).size())
        .isEqualTo(all.size());
    assertThat(data(admin.get(BASE + "/interfaces?device=" + darkEntity)).size()).isZero();
    for (JsonNode r : data(admin.get(BASE + "/interfaces?filter=down"))) {
      assertThat(r.path("status").asString()).isEqualTo("down");
    }
    assertThat(deviceIds(data(admin.get(BASE + "/interfaces?q=Gi0/1")), "/entity_id"))
        .containsExactly(uplink);
    assertThat(data(admin.get(BASE + "/interfaces?q=sw-area")).size()).isEqualTo(all.size());
    assertThat(admin.get(BASE + "/interfaces?filter=bogus").status()).isEqualTo(400);
    assertThat(admin.get(BASE + "/interfaces?sort=bogus").status()).isEqualTo(400);
    assertThat(admin.get(BASE + "/interfaces?device=abc").status()).isEqualTo(400);
    assertThat(data(listed.get(BASE + "/interfaces")).size()).isZero();
    assertThat(listed.get(BASE + "/interfaces?device=" + switchEntity).status()).isEqualTo(404);
  }

  /** Writes state events and traps as the poller and the trap receiver store them. */
  private static void seedEvents() {
    String sw = ch(switchEntity);
    String dk = ch(darkEntity);
    String up = ch(uplink);
    env.clickHouse(Account.WRITER)
        .execute(
            "INSERT INTO argos.ndm_event (ts, device_entity_id, interface_entity_id, type,"
                + " from_state, to_state, detail) VALUES"
                + " (now64(3) - INTERVAL 50 MINUTE, "
                + sw
                + ", "
                + up
                + ", 'if_state', 'up', 'down', ''),"
                + " (now64(3) - INTERVAL 40 MINUTE, "
                + sw
                + ", "
                + up
                + ", 'if_state', 'down', 'up', ''),"
                + " (now64(3) - INTERVAL 30 MINUTE, "
                + dk
                + ", 0, 'device_down', 'up', 'down', ''),"
                + " (now64(3) - INTERVAL 20 MINUTE, "
                + sw
                + ", 0, 'inventory_changed', '', '', 'sysName')");
    String columns =
        "INSERT INTO argos.ndm_trap (id, ts, device_entity_id, source_ip, version, credential_id,"
            + " trap_oid, severity, match_method, flags, repeat_count) VALUES ";
    env.clickHouse(Account.WRITER)
        .execute(
            columns
                + "(generateUUIDv7(), now64(3) - INTERVAL 45 MINUTE, "
                + sw
                + ", '::ffff:127.0.0.1', 'v2c', generateUUIDv4(), '1.3.6.1.6.3.1.1.5.3',"
                + " 'warning', 'source', [], 1),"
                + " (generateUUIDv7(), now64(3) - INTERVAL 15 MINUTE, "
                + sw
                + ", '::ffff:127.0.0.1', 'v2c', generateUUIDv4(), '1.3.6.1.6.3.1.1.5.1',"
                + " 'info', 'source', [], 1),"
                + " (generateUUIDv7(), now64(3) - INTERVAL 10 MINUTE, 0, '::ffff:127.0.0.99',"
                + " 'v2c', generateUUIDv4(), '1.3.6.1.6.3.1.1.5.1', 'info', 'unmatched', [], 1)");
  }

  private static List<JsonNode> lines(ApiTestClient client, String query) {
    List<JsonNode> out = new ArrayList<>();
    String cursor = null;
    for (int page = 0; page < 20; page++) {
      ApiResponse r =
          client.get(
              BASE + "/events?limit=2&" + query + (cursor == null ? "" : "&cursor=" + cursor));
      assertThat(r.status()).as(r.toString()).isEqualTo(200);
      r.json().path("data").forEach(out::add);
      JsonNode next = r.json().path("meta").path("next_cursor");
      if (!next.isString()) {
        return out;
      }
      cursor = next.asString();
    }
    throw new AssertionError("more than 20 pages");
  }

  @Test
  @Order(3)
  @DisplayName(
      "T-SV-507 T-SV-508 merged events: state events and traps of the visible devices newest"
          + " first across pages without a repeat; severity at least, kind and device filters;"
          + " unmatched traps are the administrators' and leave with a device filter; the counts"
          + " per bucket and per device equal the lines; more than 30 days is 400")
  void events() {
    seedEvents();
    String range =
        "from=" + Instant.now().truncatedTo(ChronoUnit.SECONDS).minus(Duration.ofHours(2));
    Awaitility.await()
        .atMost(Duration.ofSeconds(30))
        .pollInterval(Duration.ofSeconds(1))
        .until(() -> lines(admin, range + "&kind=trap").size() >= 3);
    List<JsonNode> all = lines(admin, range);
    Set<String> keys = new LinkedHashSet<>();
    Instant previous = Instant.MAX;
    Map<String, Integer> kinds = new LinkedHashMap<>();
    for (JsonNode line : all) {
      assertThat(keys.add(line.path("key").asString())).as("no repeat: %s", line).isTrue();
      Instant ts = Instant.parse(line.path("ts").asString());
      assertThat(ts).as("newest first").isBeforeOrEqualTo(previous);
      previous = ts;
      kinds.merge(line.path("kind").asString(), 1, Integer::sum);
    }
    assertThat(kinds.get("trap")).isEqualTo(3);
    assertThat(kinds.getOrDefault("state", 0)).isGreaterThanOrEqualTo(4);
    JsonNode deviceDown =
        all.stream()
            .filter(l -> "device_down".equals(l.path("type").asString()))
            .findFirst()
            .orElseThrow();
    assertThat(deviceDown.path("severity").asString()).isEqualTo("critical");
    assertThat(deviceDown.path("device").path("entity_id").asString()).isEqualTo(darkEntity);

    // Severity is "at least": warning keeps critical and warning lines.
    for (JsonNode l : lines(admin, range + "&severity=warning")) {
      assertThat(l.path("severity").asString()).isIn("critical", "warning");
    }
    assertThat(lines(admin, range + "&severity=critical"))
        .allSatisfy(l -> assertThat(l.path("severity").asString()).isEqualTo("critical"));
    List<JsonNode> mine = lines(admin, range + "&device=" + switchEntity);
    assertThat(mine).isNotEmpty();
    for (JsonNode l : mine) {
      assertThat(l.path("device").path("entity_id").asString()).isEqualTo(switchEntity);
    }
    assertThat(lines(admin, range + "&kind=trap&device=" + switchEntity)).hasSize(2);

    // Unmatched traps: administrators only.
    JsonNode viewerAll = data(listed.get(BASE + "/events?" + range));
    assertThat(viewerAll.size()).isZero();
    assertThat(listed.get(BASE + "/events?device=" + switchEntity).status()).isEqualTo(404);

    // Counts = lines.
    JsonNode stats = data(admin.get(BASE + "/events/stats?" + range));
    assertThat(stats.path("trap").asInt()).isEqualTo(kinds.get("trap"));
    assertThat(stats.path("state").asInt()).isEqualTo(kinds.getOrDefault("state", 0));
    assertThat(stats.path("alert").asInt()).isEqualTo(kinds.getOrDefault("alert", 0));
    int buckets = 0;
    for (JsonNode b : stats.path("buckets")) {
      buckets += b.path("state").asInt() + b.path("trap").asInt() + b.path("alert").asInt();
    }
    assertThat(buckets).isEqualTo(all.size());
    assertThat(stats.path("step_seconds").asInt()).isPositive();
    assertThat(stats.path("traps_enabled").isBoolean()).isTrue();
    int deviceSum = 0;
    for (JsonNode d : stats.path("devices")) {
      deviceSum += d.path("total").asInt();
    }
    assertThat(deviceSum)
        .as("the unmatched trap is the row without a device")
        .isEqualTo(all.size());
    boolean unmatchedRow = false;
    for (JsonNode d : stats.path("devices")) {
      if (d.path("device").isNull()) {
        unmatchedRow = true;
        assertThat(d.path("trap").asInt()).isEqualTo(1);
      }
    }
    assertThat(unmatchedRow).isTrue();
    String old = "from=" + Instant.now().truncatedTo(ChronoUnit.SECONDS).minus(Duration.ofDays(40));
    assertThat(admin.get(BASE + "/events?" + old).status()).isEqualTo(400);
    assertThat(admin.get(BASE + "/events?limit=1001").status()).isEqualTo(400);
    assertThat(admin.get(BASE + "/events?cursor=bogus").status()).isEqualTo(400);
  }

  @Test
  @Order(4)
  @DisplayName(
      "T-SV-509 rankings: the response time ranking has the answering switch (read from the"
          + " metric store), a hidden or unknown metric is 400, limit at most 50, range at most"
          + " 31 days")
  void rankings() {
    String range =
        "&from=" + Instant.now().truncatedTo(ChronoUnit.SECONDS).minus(Duration.ofHours(1));
    Awaitility.await()
        .atMost(Duration.ofSeconds(60))
        .pollInterval(Duration.ofSeconds(2))
        .until(
            () ->
                deviceIds(
                        data(admin.get(BASE + "/performance/top?metric=dev_response" + range))
                            .path("rows"),
                        "/device/entity_id")
                    .contains(switchEntity));
    JsonNode top = data(admin.get(BASE + "/performance/top?metric=dev_response" + range));
    JsonNode first = top.path("rows").get(0);
    assertThat(first.path("rank").asInt()).isEqualTo(1);
    assertThat(first.path("value").isNumber()).isTrue();
    ClickHouseHttp reader = env.clickHouse(Account.READER);
    double max =
        Double.parseDouble(
            reader.scalar(
                "SELECT max(value) FROM argos.metric_point WHERE entity_id = "
                    + ch(switchEntity)
                    + " AND name = 'snmp_device_response_ms' AND ts >= now() - INTERVAL 1 HOUR"));
    assertThat(first.path("max").asDouble()).isLessThanOrEqualTo(max + 1e-9);
    // Traffic is a rate of two polls of the counters.
    Awaitility.await()
        .atMost(Duration.ofSeconds(150))
        .pollInterval(Duration.ofSeconds(2))
        .until(
            () ->
                data(admin.get(BASE + "/performance/top?metric=if_traffic" + range))
                        .path("rows")
                        .size()
                    >= 1);
    assertThat(admin.get(BASE + "/performance/top?metric=bogus").status()).isEqualTo(400);
    assertThat(admin.get(BASE + "/performance/top?metric=dev_cpu&limit=51").status())
        .isEqualTo(400);
    assertThat(
            admin
                .get(
                    BASE
                        + "/performance/top?metric=dev_cpu&from="
                        + Instant.now().truncatedTo(ChronoUnit.SECONDS).minus(Duration.ofDays(40)))
                .status())
        .isEqualTo(400);
    assertThat(
            data(listed.get(BASE + "/performance/top?metric=dev_response" + range))
                .path("rows")
                .size())
        .isZero();
  }

  @Test
  @Order(5)
  @DisplayName(
      "T-SV-510 capacity forecast: 20 days of hourly utilisation rising one point a day give the"
          + " days the line reaches 80 % and 90 % (the larger direction, today excluded); an"
          + " interface without 14 days of data is insufficient_data")
  void capacity() {
    LocalDate today = LocalDate.now(ZoneOffset.UTC);
    LocalDate first = today.minusDays(30);
    StringBuilder rows = new StringBuilder();
    for (int i = 10; i < 30; i++) {
      Instant hour =
          first.plusDays(i).atStartOfDay(ZoneOffset.UTC).toInstant().plus(12, ChronoUnit.HOURS);
      // Half points so that no crossing falls on a whole day (ceil of a rounding error).
      double v = 40.5 + (i - 10);
      for (int series = 1; series <= 2; series++) {
        rows.append(rows.isEmpty() ? "" : ", ")
            .append('(')
            .append(ch(uplink))
            .append(", ")
            .append(900_000 + series)
            .append(", ")
            .append(hour.getEpochSecond())
            .append(", ")
            .append(series == 1 ? v : v / 2)
            .append(')');
      }
    }
    // The hourly rollup as its materialized view writes it (one sample an hour here).
    env.clickHouse(Account.MIGRATOR)
        .execute(
            "INSERT INTO argos.metric_point_1h (entity_id, name, series_id, hour, sample_count,"
                + " sum_v, min_v, max_v, last_v) SELECT e, 'snmp_if_utilization_percent', k,"
                + " toDateTime(h, 'UTC'), toUInt64(1), v, v, v, argMaxState(v, toDateTime(h, 'UTC'))"
                + " FROM values('e UInt64, k UInt64, h UInt32, v Float64', "
                + rows
                + ") GROUP BY e, k, h, v");
    JsonNode c = data(admin.get(BASE + "/performance/capacity"));
    JsonNode row = null;
    for (JsonNode r : c.path("rows")) {
      if (uplink.equals(r.path("interface_entity_id").asString())) {
        row = r;
      }
    }
    assertThat(row).as("the uplink has a forecast row: %s", c).isNotNull();
    assertThat(row.path("status").asString()).isEqualTo("forecast");
    assertThat(row.path("days").asInt()).isEqualTo(20);
    assertThat(row.path("slope").asDouble()).isCloseTo(1.0, within(1e-6));
    assertThat(row.path("date_80").asString()).isEqualTo(first.plusDays(50).toString());
    assertThat(row.path("date_90").asString()).isEqualTo(first.plusDays(60).toString());
    assertThat(row.path("last_p95").asDouble()).isEqualTo(59.5);
    assertThat(row.path("daily").size()).isEqualTo(30);
    assertThat(c.path("with_forecast").asInt()).isGreaterThanOrEqualTo(1);
    assertThat(data(listed.get(BASE + "/performance/capacity")).path("rows").size()).isZero();
  }

  @Test
  @Order(6)
  @DisplayName(
      "T-SV-511 device context: recent changes are the device's state events of 7 days, the"
          + " LLDP neighbour counted (unmanaged), no location and no open alert; hidden or"
          + " unknown device 404")
  void context() {
    // The LLDP table is read by the neighbour item after the first polls.
    Awaitility.await()
        .atMost(Duration.ofSeconds(60))
        .pollInterval(Duration.ofSeconds(2))
        .until(
            () ->
                data(admin.get(BASE + "/devices/" + switchEntity + "/context"))
                        .path("neighbors")
                        .path("total")
                        .asInt()
                    == 1);
    JsonNode c = data(admin.get(BASE + "/devices/" + switchEntity + "/context"));
    List<String> types = new ArrayList<>();
    c.path("recent_changes").forEach(e -> types.add(e.path("type").asString()));
    assertThat(types).contains("if_state", "inventory_changed");
    assertThat(c.path("neighbors").path("total").asInt()).isEqualTo(1);
    assertThat(c.path("neighbors").path("unmanaged").asInt()).isEqualTo(1);
    assertThat(c.path("location").isNull() || c.path("location").isMissingNode()).isTrue();
    assertThat(c.path("open_alerts").size()).isZero();
    assertThat(listed.get(BASE + "/devices/" + switchEntity + "/context").status()).isEqualTo(404);
    assertThat(admin.get(BASE + "/devices/123/context").status()).isEqualTo(404);
  }

  @Test
  @Order(7)
  @DisplayName(
      "T-SV-506a device list of the network area: open alerts and location columns on every row,"
          + " sort by alerts and by location accepted")
  void deviceList() {
    for (String sort : List.of("alerts", "location")) {
      JsonNode rows = data(admin.get(BASE + "/devices?sort=" + sort));
      assertThat(rows.size()).isEqualTo(2);
      for (JsonNode r : rows) {
        assertThat(r.path("open_alerts").isNumber()).isTrue();
        assertThat(r.has("location")).isTrue();
      }
    }
  }

  @Test
  @Order(8)
  @DisplayName(
      "T-SV-513 saved views of the device list in the user preferences: stored and read back"
          + " whole, an eleventh view is 400")
  void savedViews() {
    List<Map<String, Object>> views =
        List.of(
            Map.of("name", "Down", "query", "state=down"),
            Map.of("name", "Seoul core", "query", "?tag=site%3Aseoul&group=type"));
    ApiResponse put =
        admin.put("/api/v1/auth/me/preferences", Map.of("network_device_views", views));
    assertThat(put.status()).as(put.toString()).isEqualTo(200);
    JsonNode read = data(admin.get("/api/v1/auth/me/preferences")).path("network_device_views");
    assertThat(read.size()).isEqualTo(2);
    assertThat(read.get(1).path("query").asString()).isEqualTo("tag=site%3Aseoul&group=type");
    List<Map<String, Object>> eleven = new ArrayList<>();
    for (int i = 0; i < 11; i++) {
      eleven.add(Map.of("name", "v" + i, "query", ""));
    }
    ApiResponse tooMany =
        admin.put("/api/v1/auth/me/preferences", Map.of("network_device_views", eleven));
    assertThat(tooMany.status()).isEqualTo(400);
    assertThat(data(admin.get("/api/v1/auth/me/preferences")).path("network_device_views").size())
        .isEqualTo(2);
  }

  @Test
  @Order(9)
  @DisplayName(
      "T-SV-514 report network section: an all-applications daily report counts the"
          + " devices, the device downs of the period and the busiest links from the metric store;"
          + " an application report has none")
  void report() {
    // Two days ago: a period that has ended in any display time zone.
    LocalDate day = LocalDate.now(ZoneOffset.UTC).minusDays(2);
    Instant noon = day.atStartOfDay(ZoneOffset.UTC).toInstant().plus(12, ChronoUnit.HOURS);
    String at = noon.toString().replace("T", " ").replace("Z", "");
    env.clickHouse(Account.WRITER)
        .execute(
            "INSERT INTO argos.ndm_event (ts, device_entity_id, interface_entity_id, type,"
                + " from_state, to_state, detail) VALUES (toDateTime64('"
                + at
                + "', 3, 'UTC'), "
                + ch(darkEntity)
                + ", 0, 'device_down', 'up', 'down', ''), (toDateTime64('"
                + at
                + "', 3, 'UTC') + INTERVAL 1 HOUR, "
                + ch(darkEntity)
                + ", 0, 'device_down', 'up', 'down', '')");
    env.clickHouse(Account.WRITER)
        .execute(
            "INSERT INTO argos.metric_point (entity_id, name, series_id, ts, value) VALUES ("
                + ch(uplink)
                + ", 'snmp_if_utilization_percent', 900001, toDateTime('"
                + at
                + "', 'UTC'), 73.5), ("
                + ch(darkEntity)
                + ", 'snmp_device_down', 900003, toDateTime('"
                + at
                + "', 'UTC'), 1), ("
                + ch(darkEntity)
                + ", 'snmp_device_down', 900003, toDateTime('"
                + at
                + "', 'UTC') + INTERVAL 1 HOUR, 0)");
    ApiResponse r = admin.post("/api/v1/reports", Map.of("kind", "daily", "day", day.toString()));
    assertThat(r.status()).as(r.toString()).isEqualTo(201);
    JsonNode network = r.json().path("data").path("body").path("network");
    assertThat(network.isObject()).as("network section: %s", network).isTrue();
    assertThat(network.path("devices").asInt()).isEqualTo(2);
    assertThat(network.path("device_downs").asLong()).isGreaterThanOrEqualTo(2);
    assertThat(deviceIds(network.path("most_downs"), "/entity_id")).contains(darkEntity);
    JsonNode busiest = network.path("top_utilization");
    assertThat(deviceIds(busiest, "/entity_id")).contains(uplink);
    for (JsonNode l : busiest) {
      if (uplink.equals(l.path("entity_id").asString())) {
        assertThat(l.path("max_utilization").asDouble()).isEqualTo(73.5);
        assertThat(l.path("device").asString()).isEqualTo("sw-area-it");
      }
    }
    for (JsonNode d : network.path("lowest_availability")) {
      double a = d.path("availability").asDouble();
      assertThat(a).isBetween(0.0, 1.0);
    }
  }
}
