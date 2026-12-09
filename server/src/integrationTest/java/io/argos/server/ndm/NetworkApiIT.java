/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.ndm;

import static org.assertj.core.api.Assertions.assertThat;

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
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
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
 * T-SV-328: the network device query API end to end (ADR-0011 C-307, docs/24 section 11) on the
 * real server with PostgreSQL and ClickHouse: one switch answered by the in-JVM fake agent on
 * loopback, two devices on loopback ports nothing answers. Summary, list (filters, sort, cursor,
 * limit), interfaces, hardware, neighbours, events (a restart), collection status, availability,
 * and the visibility of PD-5 (a {@code listed} viewer without a team sees nothing).
 */
@Tag("integration")
@Tag("req:C-307")
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class NetworkApiIT {

  static final String BASE = "/api/v1/network";

  private static ServerTestEnvironment env;
  private static ArgosTestServer server;
  private static ApiTestClient admin;
  private static ApiTestClient listed;
  private static FakeSnmpAgent agent;
  private static String switchEntity;
  private static String community;

  @BeforeAll
  static void start() throws Exception {
    env = ServerTestEnvironment.start();
    Map<String, Object> p = new LinkedHashMap<>();
    p.put("argos.ratelimit.api-per-user-per-second", "100000");
    p.put("argos.ratelimit.api-burst-per-user", "100000");
    p.put("argos.testing.ndm-allow-loopback", "true");
    p.put("argos.ndm.trap-port", "0"); // T-SV-328j turns trap reception on: an ephemeral port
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
    agent = NdmItData.agent(community, "sw-api-it");
    String cred = NdmItData.v2cCredential(admin, "api-v2c", community);
    ApiResponse sw = NdmItData.device(admin, "127.0.0.1", agent.port(), "sw-api-it", cred);
    assertThat(sw.status()).as(sw.toString()).isEqualTo(201);
    switchEntity = sw.json().path("data").path("entity_id").asString();
    assertThat(NdmItData.device(admin, "127.0.0.5", 1161, "dark-a", cred).status()).isEqualTo(201);
    assertThat(NdmItData.device(admin, "127.0.0.6", 1161, "dark-b", cred).status()).isEqualTo(201);
    Awaitility.await()
        .atMost(Duration.ofSeconds(90))
        .pollInterval(Duration.ofSeconds(1))
        .until(
            () -> {
              JsonNode d = admin.get(BASE + "/devices/" + switchEntity).json().path("data");
              return "up".equals(d.path("device").path("state").asString())
                  && d.path("device").path("interfaces_total").asInt() == 2;
            });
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
  @Order(0)
  @DisplayName("T-SV-328a summary: devices by state, down devices, collection errors")
  void summary() {
    Awaitility.await()
        .atMost(Duration.ofSeconds(60))
        .pollInterval(Duration.ofSeconds(1))
        .until(
            () ->
                admin
                        .get(BASE + "/summary")
                        .json()
                        .path("data")
                        .path("devices_by_state")
                        .path("up")
                        .asInt()
                    == 1);
    JsonNode s = admin.get(BASE + "/summary").json().path("data");
    assertThat(s.path("devices_total").asInt()).isEqualTo(3);
    assertThat(s.path("traps_1h").isNull()).as("trap reception is off").isTrue();
    assertThat(s.path("critical_links_down").asInt()).isZero();
    // The two dark devices never answer: unknown at first, then unresponsive or down.
    int other =
        s.path("devices_by_state").path("unknown").asInt()
            + s.path("devices_by_state").path("unresponsive").asInt()
            + s.path("devices_by_state").path("down").asInt();
    assertThat(other).isEqualTo(2);
    // PD-5: a listed viewer without a team sees no device.
    ApiResponse hidden = listed.get(BASE + "/summary");
    assertThat(hidden.status()).isEqualTo(200);
    assertThat(hidden.json().path("data").path("devices_total").asInt()).isZero();
  }

  @Test
  @Order(1)
  @DisplayName("T-SV-328b list: q, state and namespace filters, sort, limit and cursor")
  void list() {
    ApiResponse first = admin.get(BASE + "/devices?limit=2&sort=name");
    assertThat(first.status()).as(first.toString()).isEqualTo(200);
    JsonNode body = first.json();
    assertThat(body.path("data").size()).isEqualTo(2);
    assertThat(body.path("data").get(0).path("name").asString()).isEqualTo("dark-a");
    String cursor = body.path("meta").path("next_cursor").asString();
    assertThat(cursor).isNotBlank();
    JsonNode second = admin.get(BASE + "/devices?limit=2&sort=name&cursor=" + cursor).json();
    assertThat(second.path("data").size()).isEqualTo(1);
    assertThat(second.path("data").get(0).path("name").asString()).isEqualTo("sw-api-it");
    assertThat(
            second.path("meta").path("next_cursor").isMissingNode()
                || second.path("meta").path("next_cursor").isNull())
        .isTrue();
    JsonNode q = admin.get(BASE + "/devices?q=sw-api").json().path("data");
    assertThat(q.size()).isEqualTo(1);
    JsonNode row = q.get(0);
    assertThat(row.path("entity_id").asString()).isEqualTo(switchEntity);
    assertThat(row.path("sys_name").asString()).isEqualTo("sw-api-it");
    assertThat(row.path("interfaces_total").asInt()).isEqualTo(2);
    assertThat(row.path("interfaces_up").asInt()).isEqualTo(1);
    assertThat(row.path("response_ms").isNumber()).isTrue();
    assertThat(admin.get(BASE + "/devices?state=up").json().path("data").size()).isEqualTo(1);
    assertThat(admin.get(BASE + "/devices?namespace=other").json().path("data").size()).isZero();
    assertThat(admin.get(BASE + "/devices?limit=201").status()).isEqualTo(400);
    assertThat(admin.get(BASE + "/devices?sort=bogus").status()).isEqualTo(400);
    assertThat(admin.get(BASE + "/devices?cursor=%21%21").status()).isEqualTo(400);
    assertThat(listed.get(BASE + "/devices").json().path("data").size()).isZero();
    assertThat(listed.get(BASE + "/devices/" + switchEntity).status()).isEqualTo(404);
    assertThat(admin.get(BASE + "/devices/123").status()).isEqualTo(404);
    assertThat(admin.get(BASE + "/devices/not-a-number").status()).isEqualTo(400);
  }

  @Test
  @Order(2)
  @DisplayName(
      "T-SV-328c interfaces: monitored filter, status table, critical, the masked ifAlias, cursor")
  void interfaces() {
    JsonNode all =
        admin
            .get(BASE + "/devices/" + switchEntity + "/interfaces?monitored=all")
            .json()
            .path("data");
    assertThat(all.size()).isEqualTo(2);
    JsonNode up = all.get(0);
    assertThat(up.path("if_index").asLong()).isEqualTo(1);
    assertThat(up.path("name").asString()).isEqualTo("Gi0/1");
    assertThat(up.path("basis").asString()).isEqualTo("name:Gi0/1");
    assertThat(up.path("status").asString()).isEqualTo("up");
    assertThat(up.path("speed_bps").asLong()).isEqualTo(1_000_000_000L);
    assertThat(up.path("monitored").asBoolean()).isTrue();
    assertThat(up.path("entity_id").asString()).matches("^[0-9]{1,20}$");
    assertThat(up.path("if_alias").asString()).isEqualTo("uplink to core");
    assertThat(up.path("counter_bits").asInt()).isEqualTo(64);
    JsonNode down = all.get(1);
    assertThat(down.path("status").asString()).isEqualTo("down");
    assertThat(down.path("ever_up").asBoolean()).isFalse();
    JsonNode page =
        admin.get(BASE + "/devices/" + switchEntity + "/interfaces?monitored=all&limit=1").json();
    assertThat(page.path("data").size()).isEqualTo(1);
    assertThat(page.path("meta").path("next_cursor").asString()).isNotBlank();
    assertThat(
            admin
                .get(BASE + "/devices/" + switchEntity + "/interfaces?monitored=all&state=up")
                .json()
                .path("data")
                .size())
        .isEqualTo(1);
    assertThat(
            admin.get(BASE + "/devices/" + switchEntity + "/interfaces?monitored=maybe").status())
        .isEqualTo(400);
    JsonNode detail =
        admin.get(BASE + "/interfaces/" + up.path("entity_id").asString()).json().path("data");
    assertThat(detail.path("interface").path("if_index").asLong()).isEqualTo(1);
    assertThat(detail.path("device").path("entity_id").asString()).isEqualTo(switchEntity);
    assertThat(listed.get(BASE + "/interfaces/" + up.path("entity_id").asString()).status())
        .isEqualTo(404);
  }

  @Test
  @Order(3)
  @DisplayName("T-SV-328d hardware: the chassis node with class, model and serial")
  void hardware() {
    JsonNode hw = admin.get(BASE + "/devices/" + switchEntity + "/hardware").json().path("data");
    assertThat(hw.size()).isEqualTo(1);
    JsonNode chassis = hw.get(0);
    assertThat(chassis.path("class").asString()).isEqualTo("chassis");
    assertThat(chassis.path("model").asString()).isEqualTo("TS-1000");
    assertThat(chassis.path("serial").asString()).isEqualTo("SN-IT-0001");
    assertThat(chassis.path("parent_index").asLong()).isZero();
    JsonNode d = admin.get(BASE + "/devices/" + switchEntity).json().path("data");
    assertThat(d.path("device").path("model").asString()).isEqualTo("TS-1000");
    assertThat(d.path("serial").asString()).isEqualTo("SN-IT-0001");
    // Privacy defaults (docs/24 section 14): sysContact not collected, sysLocation masked.
    assertThat(d.path("sys_contact").isNull()).isTrue();
    assertThat(d.toString()).doesNotContain(NdmItData.CONTACT_SENTINEL);
    assertThat(d.path("sys_location").asString()).doesNotContain("010-1234-5678");
  }

  @Test
  @Order(4)
  @DisplayName("T-SV-328e neighbours: the LLDP entry with the local interface")
  void neighbors() {
    Awaitility.await()
        .atMost(Duration.ofSeconds(60))
        .pollInterval(Duration.ofSeconds(2))
        .until(
            () ->
                admin
                        .get(BASE + "/devices/" + switchEntity + "/neighbors")
                        .json()
                        .path("data")
                        .size()
                    == 1);
    JsonNode n =
        admin.get(BASE + "/devices/" + switchEntity + "/neighbors").json().path("data").get(0);
    assertThat(n.path("protocol").asString()).isEqualTo("lldp");
    assertThat(n.path("remote_sys_name").asString()).isEqualTo("core-1");
    assertThat(n.path("remote_port_id").asString()).isEqualTo("Gi1/0/24");
    assertThat(n.path("local_if_index").asLong()).isEqualTo(1);
    assertThat(n.path("local_interface").asString()).isEqualTo("Gi0/1");
    assertThat(n.path("matched_device").isNull()).isTrue();
  }

  @Test
  @Order(5)
  @DisplayName("T-SV-328f events: a restart of the device is a reboot event; range rules")
  void events() {
    // The agent starts with the tests: a restart shows as sysUpTime going back only once the
    // uptime seen by the poller exceeds a reachability interval (10 s).
    Awaitility.await()
        .atMost(Duration.ofSeconds(60))
        .pollInterval(Duration.ofSeconds(1))
        .until(
            () ->
                admin
                        .get(BASE + "/devices/" + switchEntity)
                        .json()
                        .path("data")
                        .path("device")
                        .path("uptime_seconds")
                        .asDouble()
                    >= 20);
    agent.reboot();
    Awaitility.await()
        .atMost(Duration.ofSeconds(60))
        .pollInterval(Duration.ofSeconds(1))
        .until(() -> types().contains("reboot"));
    Instant now = Instant.now();
    assertThat(
            admin
                .get(
                    BASE
                        + "/devices/"
                        + switchEntity
                        + "/events?from="
                        + now.minus(Duration.ofDays(91))
                        + "&to="
                        + now)
                .status())
        .isEqualTo(400);
    assertThat(admin.get(BASE + "/devices/" + switchEntity + "/events?limit=501").status())
        .isEqualTo(400);
  }

  private static List<String> types() {
    List<String> out = new ArrayList<>();
    for (JsonNode e :
        admin.get(BASE + "/devices/" + switchEntity + "/events").json().path("data")) {
      out.add(e.path("type").asString());
    }
    return out;
  }

  @Test
  @Order(6)
  @DisplayName("T-SV-328g monitoring: every item with status, reason and the request shape")
  void monitoring() {
    JsonNode m = admin.get(BASE + "/devices/" + switchEntity + "/monitoring").json().path("data");
    assertThat(m.path("entity_id").asString()).isEqualTo(switchEntity);
    assertThat(m.path("runner_enabled").asBoolean()).isTrue();
    List<String> items = new ArrayList<>();
    for (JsonNode i : m.path("items")) {
      items.add(i.path("item").asString());
      if (i.path("item").asString().equals("snmp_reachability")) {
        assertThat(i.path("status").asString()).isEqualTo("ok");
        assertThat(i.path("interval_seconds").asInt()).isEqualTo(10);
        assertThat(i.path("requests").asInt()).isPositive();
        assertThat(i.path("last_success_at").isNull()).isFalse();
      }
      if (i.path("item").asString().equals("ping")) {
        assertThat(i.path("reason").asString()).isEqualTo("icmp_unavailable");
      }
    }
    assertThat(items)
        .contains(
            "snmp_reachability",
            "ping",
            "snmp_if_state",
            "snmp_interfaces",
            "snmp_health",
            "snmp_inventory",
            "snmp_topology");
    JsonNode profiles = admin.get(BASE + "/profiles").json().path("data");
    assertThat(profiles.has("profiles")).isTrue();
    assertThat(profiles.path("builtin_conflicts").isArray()).isTrue();
  }

  @Test
  @Order(7)
  @DisplayName(
      "T-SV-328h availability = 1 - average of snmp_device_down (1.0 for an answering device)")
  void availability() {
    Awaitility.await()
        .atMost(Duration.ofSeconds(90))
        .pollInterval(Duration.ofSeconds(2))
        .until(
            () ->
                admin
                    .get(BASE + "/devices/" + switchEntity)
                    .json()
                    .path("data")
                    .path("availability")
                    .path("h24")
                    .isNumber());
    JsonNode a =
        admin.get(BASE + "/devices/" + switchEntity).json().path("data").path("availability");
    assertThat(a.path("h24").asDouble()).isEqualTo(1.0);
    // Longer ranges may read rollups that have no row yet: a number when present, never below 1.
    if (a.path("d30").isNumber()) {
      assertThat(a.path("d30").asDouble()).isEqualTo(1.0);
    }
  }

  @Test
  @Order(8)
  @DisplayName(
      "T-SV-328i interface rates after two counter polls, rate sorts, interface availability and"
          + " the events interface filter")
  void ratesAndInterfaceViews() {
    String list = BASE + "/devices/" + switchEntity + "/interfaces";
    Awaitility.await()
        .atMost(Duration.ofSeconds(90))
        .pollInterval(Duration.ofSeconds(2))
        .until(
            () ->
                admin
                    .get(list)
                    .json()
                    .path("data")
                    .path(0)
                    .path("rates")
                    .path("in_bps")
                    .isNumber());
    JsonNode first = admin.get(list).json().path("data").path(0);
    JsonNode rates = first.path("rates");
    // The fake agent's counters do not move: zero traffic, zero utilisation, no error percentage.
    assertThat(rates.path("in_bps").asDouble()).isZero();
    assertThat(rates.path("out_bps").asDouble()).isZero();
    assertThat(rates.path("in_utilization_percent").asDouble()).isZero();
    assertThat(rates.path("at").asString()).isNotBlank();
    for (String sort : List.of("utilization", "traffic", "errors", "index", "name", "status")) {
      ApiResponse r = admin.get(list + "?monitored=all&sort=" + sort);
      assertThat(r.status()).as(sort).isEqualTo(200);
      assertThat(r.json().path("data").size()).as(sort).isEqualTo(2);
    }
    assertThat(admin.get(list + "?sort=p95").status()).isEqualTo(400);

    String iface = first.path("entity_id").asString();
    Awaitility.await()
        .atMost(Duration.ofSeconds(90))
        .pollInterval(Duration.ofSeconds(2))
        .until(
            () ->
                admin
                    .get(BASE + "/interfaces/" + iface)
                    .json()
                    .path("data")
                    .path("availability")
                    .path("h24")
                    .isNumber());
    JsonNode detail = admin.get(BASE + "/interfaces/" + iface).json().path("data");
    assertThat(detail.path("availability").path("h24").asDouble()).isEqualTo(1.0);

    String events = BASE + "/devices/" + switchEntity + "/events";
    ApiResponse own = admin.get(events + "?interface=" + iface);
    assertThat(own.status()).as(own.toString()).isEqualTo(200);
    for (JsonNode e : own.json().path("data")) {
      assertThat(e.path("interface_entity_id").asString()).isEqualTo(iface);
    }
    assertThat(admin.get(events + "?interface=abc").status()).isEqualTo(400);
    assertThat(listed.get(events + "?interface=" + iface).status()).isEqualTo(404);
  }

  @Test
  @Order(9)
  @DisplayName(
      "T-SV-327a T-SV-327b T-SV-327c CH V010 ndm_event: one row per state change (the one reboot"
          + " of test 5 is one row), 90 days of retention, sorted by device and time; the events"
          + " API reads that table, newest first")
  void eventTable() {
    String device = Long.toUnsignedString(EntityIds.parse(switchEntity));
    ClickHouseHttp reader = env.clickHouse(Account.READER);
    String reboots =
        "SELECT count() FROM argos.ndm_event WHERE device_entity_id = "
            + device
            + " AND type = 'reboot'";
    Awaitility.await()
        .atMost(Duration.ofSeconds(30))
        .pollInterval(Duration.ofSeconds(1))
        .until(() -> reader.scalarLong(reboots) >= 1);
    assertThat(reader.scalarLong(reboots)).as("one reboot, one row").isEqualTo(1);

    ClickHouseHttp migrator = env.clickHouse(Account.MIGRATOR);
    assertThat(
            migrator.scalar(
                "SELECT sorting_key FROM system.tables WHERE database = 'argos'"
                    + " AND name = 'ndm_event'"))
        .isEqualTo("device_entity_id, ts");
    assertThat(
            migrator.scalar(
                "SELECT engine_full FROM system.tables WHERE database = 'argos'"
                    + " AND name = 'ndm_event'"))
        .containsAnyOf("toIntervalDay(90)", "INTERVAL 90 DAY");

    ApiResponse api = admin.get(BASE + "/devices/" + switchEntity + "/events?limit=500");
    assertThat(api.status()).as(api.toString()).isEqualTo(200);
    List<Instant> times = new ArrayList<>();
    List<String> types = new ArrayList<>();
    for (JsonNode e : api.json().path("data")) {
      times.add(Instant.parse(e.path("ts").asString()));
      types.add(e.path("type").asString());
    }
    assertThat(types).contains("reboot");
    for (int i = 1; i < times.size(); i++) {
      assertThat(times.get(i)).as("newest first").isBeforeOrEqualTo(times.get(i - 1));
    }
    long stored =
        reader.scalarLong(
            "SELECT count() FROM argos.ndm_event WHERE device_entity_id = "
                + device
                + " AND ts >= now64(3) - INTERVAL 1 DAY");
    assertThat((long) times.size())
        .as("the API rows come from the table")
        .isLessThanOrEqualTo(stored);
  }

  @Test
  @Order(10)
  @DisplayName(
      "T-SV-328j summary traps_1h: null while trap reception is off; with reception on the"
          + " notifications of the last hour (the sum of repeat_count: a repeat summary row counts"
          + " its repeats) on the visible devices, unmatched traps for administrators only, a"
          + " viewer without devices 0; off again is null")
  void trapsLastHour() {
    assertThat(admin.get(BASE + "/summary").json().path("data").path("traps_1h").isNull())
        .as("off by default")
        .isTrue();
    ApiResponse on = admin.put("/api/v1/admin/network/traps/settings", Map.of("enabled", true));
    assertThat(on.status()).as(on.toString()).isEqualTo(200);
    String device = Long.toUnsignedString(EntityIds.parse(switchEntity));
    String columns =
        "INSERT INTO argos.ndm_trap (id, ts, device_entity_id, source_ip, version, credential_id,"
            + " trap_oid, severity, match_method, flags, repeat_count) VALUES ";
    String linkDown = "'1.3.6.1.6.3.1.1.5.3'";
    env.clickHouse(Account.WRITER)
        .execute(
            columns
                // the first linkDown of a window: stored at once
                + "(generateUUIDv7(), now64(3) - INTERVAL 10 MINUTE, "
                + device
                + ", '::ffff:127.0.0.1', 'v2c', generateUUIDv4(), "
                + linkDown
                + ", 'warning', 'source', [], 1),"
                // its window-end summary: 4 repeats
                + " (generateUUIDv7(), now64(3) - INTERVAL 9 MINUTE, "
                + device
                + ", '::ffff:127.0.0.1', 'v2c', generateUUIDv4(), "
                + linkDown
                + ", 'warning', 'source', ['dedup_summary'], 4),"
                // unmatched (administrators only)
                + " (generateUUIDv7(), now64(3) - INTERVAL 5 MINUTE, 0, '::ffff:127.0.0.99',"
                + " 'v2c', generateUUIDv4(), '1.3.6.1.6.3.1.1.5.1', 'info', 'unmatched', [], 1),"
                // older than an hour
                + " (generateUUIDv7(), now64(3) - INTERVAL 2 HOUR, "
                + device
                + ", '::ffff:127.0.0.1', 'v2c', generateUUIDv4(), "
                + linkDown
                + ", 'warning', 'source', [], 1)");
    assertThat(admin.get(BASE + "/summary").json().path("data").path("traps_1h").asLong())
        .as("1 + 4 repeats + 1 unmatched")
        .isEqualTo(6);
    TestUsers.TestUser all =
        new TestUsers(env).create(Role.VIEWER, o -> o.mustChangePassword(false));
    ApiTestClient allViewer = server.client().newBrowser();
    assertThat(allViewer.login(all.username(), all.password()).status()).isEqualTo(200);
    JsonNode seen = allViewer.get(BASE + "/summary").json().path("data");
    assertThat(seen.path("devices_total").asInt())
        .as("an 'all' viewer sees every device")
        .isEqualTo(3);
    assertThat(seen.path("traps_1h").asLong()).as("without the unmatched trap").isEqualTo(5);
    JsonNode none = listed.get(BASE + "/summary").json().path("data");
    assertThat(none.path("traps_1h").isNull()).isFalse();
    assertThat(none.path("traps_1h").asLong()).as("no visible device, no trap").isZero();
    ApiResponse off = admin.put("/api/v1/admin/network/traps/settings", Map.of("enabled", false));
    assertThat(off.status()).as(off.toString()).isEqualTo(200);
    assertThat(admin.get(BASE + "/summary").json().path("data").path("traps_1h").isNull())
        .as("off is not zero traps")
        .isTrue();
  }
}
