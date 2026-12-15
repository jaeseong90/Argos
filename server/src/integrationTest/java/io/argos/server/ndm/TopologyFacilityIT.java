/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.ndm;

import static org.assertj.core.api.Assertions.assertThat;

import io.argos.server.api.network.TopologyService;
import io.argos.server.auth.Role;
import io.argos.server.entity.EntitySources;
import io.argos.server.entity.EntitySync;
import io.argos.server.entity.EntityWriter;
import io.argos.server.entity.api.DatabaseIdentity;
import io.argos.server.entity.api.EntityIds;
import io.argos.server.entity.api.EntityKind;
import io.argos.server.entity.api.EntityRegistry;
import io.argos.server.entity.api.EntityUpsert;
import io.argos.server.integrations.spi.snmp.Oid;
import io.argos.server.integrations.spi.snmp.SnmpValue;
import io.argos.server.metricstore.api.MetricKind;
import io.argos.server.metricstore.api.MetricPoint;
import io.argos.server.metricstore.api.MetricSink;
import io.argos.server.ndm.topology.TopologyGraph;
import io.argos.server.testing.ServerTestEnvironment;
import io.argos.server.testing.ServerTestEnvironment.PgAccount;
import io.argos.server.testing.auth.ApiResponse;
import io.argos.server.testing.auth.ApiTestClient;
import io.argos.server.testing.auth.ArgosTestServer;
import io.argos.server.testing.auth.AuditLog;
import io.argos.server.testing.auth.TestUsers;
import io.argos.server.testing.snmp.FakeSnmpAgent;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.SortedMap;
import java.util.UUID;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import org.awaitility.Awaitility;
import org.jspecify.annotations.Nullable;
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
 * T-SV-402~414: the network topology map and the facility views of docs/25 (ADR-0011 C-322) on the
 * real server with PostgreSQL and ClickHouse. Two in-JVM fake SNMP agents on loopback are two
 * switches whose interface status and counters the runner polls for real (a driver moves the octet
 * counter of one uplink, a test takes the other uplink down); a third device never answers. The
 * neighbour rows of {@code ndm_neighbors} are written as the topology item would write them (the
 * item itself is off so they stay as written). A host and a database entity carry metric points
 * written through the metric sink. No packet leaves loopback.
 */
@Tag("integration")
@Tag("req:C-322")
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class TopologyFacilityIT {

  private static final String TOPO = "/api/v1/network/topology";
  private static final String FAC = "/api/v1/facility";
  private static final String SUFFIX = NdmItData.secret("").substring(0, 6);

  /** ifHCInOctets and ifInOctets of ifIndex 1. */
  private static final Oid HC_IN_1 = Oid.parse("1.3.6.1.2.1.31.1.1.1.6.1");

  private static final Oid IN_1 = Oid.parse("1.3.6.1.2.1.2.2.1.10.1");
  private static final Oid OPER_1 = Oid.parse("1.3.6.1.2.1.2.2.1.8.1");

  /** ifAdminStatus of ifIndex 2. */
  private static final Oid ADMIN_2 = Oid.parse("1.3.6.1.2.1.2.2.1.7.2");

  /** 120,000 octets per second on a 1 Mbit/s uplink: 96 percent. */
  private static final long DRIVEN_OCTETS_PER_SECOND = 120_000L;

  private static ServerTestEnvironment env;
  private static ArgosTestServer server;
  private static ApiTestClient admin;
  private static ApiTestClient operator;
  private static FakeSnmpAgent agentA;
  private static FakeSnmpAgent agentB;
  private static ScheduledExecutorService driver;
  private static volatile long drivenSince;

  private static String nameA;
  private static String nameB;
  private static String nameC;
  private static UUID deviceA;
  private static UUID deviceB;
  private static UUID deviceC;
  private static String entA;
  private static String entB;
  private static String entC;
  private static String hostEnt;
  private static String dbEnt;
  private static String hostName;

  private static String linkAb;
  private static String phoneNode;
  private static String siteId;
  private static String roomId;
  private static String rackId;
  private static String itemA;

  @BeforeAll
  static void start() throws Exception {
    env = ServerTestEnvironment.start();
    Map<String, Object> p = new LinkedHashMap<>();
    p.put("argos.ratelimit.api-per-user-per-second", "100000");
    p.put("argos.ratelimit.api-burst-per-user", "100000");
    p.put("argos.testing.ndm-allow-loopback", "true");
    server = ArgosTestServer.start(env, p);
    TestUsers users = new TestUsers(env);
    TestUsers.TestUser a = users.create(Role.ADMIN, o -> o.mustChangePassword(false));
    TestUsers.TestUser o = users.create(Role.OPERATOR, x -> x.mustChangePassword(false));
    admin = server.client();
    assertThat(admin.login(a.username(), a.password()).status()).isEqualTo(200);
    operator = server.client().newBrowser();
    assertThat(operator.login(o.username(), o.password()).status()).isEqualTo(200);

    String community = NdmItData.secret("comm-");
    nameA = "sw-topo-a-" + SUFFIX;
    nameB = "sw-topo-b-" + SUFFIX;
    nameC = "sw-topo-c-" + SUFFIX;
    // Switch A: its uplink Gi0/1 is 1 Mbit/s, so the driver can fill it. Gi0/2 of both switches
    // is administratively down and was never up, so it is not monitored (the CDP member's ends).
    SortedMap<Oid, SnmpValue> recordsA = NdmItData.switchRecords(nameA);
    recordsA.put(Oid.parse("1.3.6.1.2.1.31.1.1.1.15.1"), SnmpValue.gauge32(1));
    recordsA.put(Oid.parse("1.3.6.1.2.1.2.2.1.5.1"), SnmpValue.gauge32(1_000_000L));
    recordsA.put(ADMIN_2, SnmpValue.integer(2));
    agentA = FakeSnmpAgent.builder().community(community).records(recordsA).liveSysUpTime().start();
    SortedMap<Oid, SnmpValue> recordsB = NdmItData.switchRecords(nameB);
    recordsB.put(ADMIN_2, SnmpValue.integer(2));
    agentB = FakeSnmpAgent.builder().community(community).records(recordsB).liveSysUpTime().start();
    String cred = NdmItData.v2cCredential(admin, "topo-v2c-" + SUFFIX, community);
    JsonNode a1 = register("127.0.0.1", agentA.port(), nameA, cred);
    JsonNode b1 = register("127.0.0.1", agentB.port(), nameB, cred);
    JsonNode c1 = register("127.0.0.7", 1161, nameC, cred);
    deviceA = UUID.fromString(a1.path("device_id").asString());
    deviceB = UUID.fromString(b1.path("device_id").asString());
    deviceC = UUID.fromString(c1.path("device_id").asString());
    entA = a1.path("entity_id").asString();
    entB = b1.path("entity_id").asString();
    entC = c1.path("entity_id").asString();
    for (String e : List.of(entA, entB)) {
      Awaitility.await()
          .atMost(Duration.ofSeconds(120))
          .pollInterval(Duration.ofSeconds(1))
          .until(
              () -> {
                JsonNode d =
                    admin.get("/api/v1/network/devices/" + e).json().path("data").path("device");
                return "up".equals(d.path("state").asString())
                    && d.path("interfaces_total").asInt() == 2
                    && d.path("interfaces_up").asInt() == 1;
              });
    }
    driver = Executors.newSingleThreadScheduledExecutor();
    java.util.concurrent.Future<?> unused =
        driver.scheduleAtFixedRate(TopologyFacilityIT::drive, 0, 100, TimeUnit.MILLISECONDS);

    // A host and a database with metric points.
    EntityRegistry registry = server.bean(EntityRegistry.class);
    hostName = "web-topo-" + SUFFIX;
    long host =
        registry.upsert(
            new EntityUpsert(
                EntityKind.HOST, hostName, hostName, null, Map.of(), EntitySources.AGENT));
    long db =
        registry.upsert(
            new EntityUpsert(
                EntityKind.DATABASE,
                DatabaseIdentity.key(
                    DatabaseIdentity.Vendor.POSTGRESQL, "db-topo-" + SUFFIX + ".test", 5432, null),
                "db-topo-" + SUFFIX,
                null,
                Map.of(),
                EntitySources.INTEGRATION));
    hostEnt = EntityIds.format(host);
    dbEnt = EntityIds.format(db);
    Instant ts = Instant.now().minusSeconds(30);
    List<MetricPoint> points = new ArrayList<>();
    points.add(gauge(host, "system_cpu_usage_ratio", Map.of(), "ratio", ts, 0.42));
    points.add(gauge(host, "system_memory_used_bytes", Map.of(), "bytes", ts, 4e9));
    points.add(gauge(host, "system_memory_total_bytes", Map.of(), "bytes", ts, 8e9));
    points.add(gauge(host, "system_disk_used_bytes", Map.of("mount", "/"), "bytes", ts, 30e9));
    points.add(gauge(host, "system_disk_total_bytes", Map.of("mount", "/"), "bytes", ts, 40e9));
    points.add(gauge(host, "system_disk_used_bytes", Map.of("mount", "/data"), "bytes", ts, 1e9));
    points.add(
        gauge(host, "system_disk_total_bytes", Map.of("mount", "/data"), "bytes", ts, 100e9));
    points.add(gauge(db, "db_active_sessions", Map.of("wait_group", "cpu"), "1", ts, 3));
    points.add(gauge(db, "db_active_sessions", Map.of("wait_group", "io"), "1", ts, 2));
    points.add(gauge(db, "db_blocked_sessions", Map.of(), "1", ts, 1));
    MetricSink.WriteResult w = server.bean(MetricSink.class).write(points);
    assertThat(w.accepted()).as(w.toString()).isEqualTo(points.size());
  }

  @AfterAll
  static void stop() {
    try {
      if (driver != null) {
        driver.shutdownNow();
      }
      for (FakeSnmpAgent x : new FakeSnmpAgent[] {agentA, agentB}) {
        if (x != null) {
          x.close();
        }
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

  private static MetricPoint gauge(
      long entity, String name, Map<String, String> labels, String unit, Instant ts, double v) {
    return new MetricPoint(entity, name, labels, MetricKind.GAUGE, unit, ts, v);
  }

  /** Moves the octet counter of A's uplink while the driver is on. */
  private static void drive() {
    long since = drivenSince;
    if (since == 0) {
      return;
    }
    long octets = 10_000L + DRIVEN_OCTETS_PER_SECOND * (System.currentTimeMillis() - since) / 1000;
    agentA.set(HC_IN_1, SnmpValue.counter64(octets));
    agentA.set(IN_1, SnmpValue.counter32(octets & 0xFFFF_FFFFL));
  }

  private static JsonNode register(String address, int port, String name, String cred) {
    Map<String, Object> b = new LinkedHashMap<>();
    b.put("address", address);
    b.put("port", port);
    b.put("name", name);
    b.put("credential_id", cred);
    Map<String, Object> items = new LinkedHashMap<>();
    items.put("snmp_reachability", Map.of("enabled", true, "interval_seconds", 10));
    items.put("snmp_if_state", Map.of("enabled", true, "interval_seconds", 15));
    items.put("snmp_interfaces", Map.of("enabled", true, "interval_seconds", 15));
    // The neighbour rows of this test are written directly; the item would replace them.
    items.put("snmp_topology", Map.of("enabled", false));
    b.put("items", items);
    ApiResponse r = admin.post("/api/v1/admin/network/devices", b);
    assertThat(r.status()).as(r.toString()).isEqualTo(201);
    return r.json().path("data");
  }

  private static void neighbor(
      UUID device,
      String protocol,
      long localIf,
      String chassis,
      String port,
      String sysName,
      @Nullable String mgmt,
      @Nullable UUID matched,
      Instant lastSeen)
      throws Exception {
    try (Connection c = env.connect(PgAccount.APP);
        PreparedStatement ps =
            c.prepareStatement(
                "INSERT INTO argos.ndm_neighbors (device_id, protocol, local_if_index,"
                    + " remote_chassis_id, remote_port_id, remote_sys_name, remote_mgmt_addr,"
                    + " matched_device_id, first_seen, last_seen)"
                    + " VALUES (?, ?, ?, ?, ?, ?, ?::inet, ?, ?, ?)")) {
      ps.setObject(1, device);
      ps.setString(2, protocol);
      ps.setLong(3, localIf);
      ps.setString(4, chassis);
      ps.setString(5, port);
      ps.setString(6, sysName);
      ps.setString(7, mgmt);
      ps.setObject(8, matched);
      ps.setTimestamp(9, Timestamp.from(lastSeen));
      ps.setTimestamp(10, Timestamp.from(lastSeen));
      assertThat(ps.executeUpdate()).isEqualTo(1);
    }
  }

  private static JsonNode graph(ApiTestClient c, String query) {
    ApiResponse r = c.get(TOPO + query);
    assertThat(r.status()).as(r.toString()).isEqualTo(200);
    return r.json().path("data");
  }

  private static Map<String, JsonNode> byId(JsonNode array) {
    Map<String, JsonNode> m = new HashMap<>();
    for (JsonNode n : array) {
      m.put(n.path("id").asString(), n);
    }
    return m;
  }

  private static @Nullable JsonNode link(JsonNode g, String id) {
    for (JsonNode l : g.path("links")) {
      if (l.path("id").asString().equals(id)) {
        return l;
      }
    }
    return null;
  }

  private static String reason(ApiResponse r, String field) {
    for (JsonNode d : r.json().path("error").path("details")) {
      if (d.path("field").asString().equals(field)) {
        return d.path("reason").asString();
      }
    }
    return "(none in " + r.body() + ")";
  }

  private static String code(ApiResponse r) {
    return r.json().path("error").path("code").asString();
  }

  // =============================================================================================
  // topology
  // =============================================================================================

  @Test
  @Order(1)
  @DisplayName(
      "T-SV-402a the graph of the visible devices: one link per device pair with its members"
          + " (both sides by LLDP, one side by CDP), the unmanaged neighbour by chassis id, the"
          + " administrator dependency between devices without a link, stable ids, freshness")
  void graphFromNeighbours() throws Exception {
    Instant now = Instant.now();
    neighbor(deviceA, "lldp", 1, "chassis-b", "Gi0/1", nameB, null, deviceB, now);
    neighbor(deviceB, "lldp", 1, "chassis-a", "Gi0/1", nameA, null, deviceA, now);
    neighbor(deviceA, "cdp", 2, "chassis-b", "Gi0/2", nameB, null, deviceB, now);
    neighbor(
        deviceC,
        "lldp",
        3,
        "00:aa:bb:cc:dd:ee",
        "port 7",
        "lobby-phone",
        "10.20.30.40",
        null,
        now.minus(Duration.ofHours(2)));
    try (Connection c = env.connect(PgAccount.APP);
        PreparedStatement ps =
            c.prepareStatement(
                "INSERT INTO argos.ndm_dependencies (child_device_id, parent_device_id, source)"
                    + " VALUES (?, ?, 'admin')")) {
      ps.setObject(1, deviceC);
      ps.setObject(2, deviceA);
      assertThat(ps.executeUpdate()).isEqualTo(1);
    }
    server.bean(TopologyService.class).invalidate();

    JsonNode g = graph(admin, "?include_unmanaged=true&include_dependencies=true");
    assertThat(g.path("truncated").asBoolean()).isFalse();
    assertThat(g.path("hidden_devices").asInt()).isZero();
    assertThat(g.path("util_threshold").asInt()).isEqualTo(80);
    assertThat(g.path("as_of").asString()).isNotBlank();
    Map<String, JsonNode> nodes = byId(g.path("nodes"));
    phoneNode = TopologyGraph.unmanagedId("00:aa:bb:cc:dd:ee");
    assertThat(nodes.keySet()).containsExactlyInAnyOrder(entA, entB, entC, phoneNode);
    JsonNode a = nodes.get(entA);
    assertThat(a.path("kind").asString()).isEqualTo("device");
    assertThat(a.path("entity_id").asString()).isEqualTo(entA);
    assertThat(a.path("name").asString()).isEqualTo(nameA);
    assertThat(a.path("state").asString()).isEqualTo("up");
    assertThat(a.path("neighbors_stale").asBoolean()).isFalse();
    assertThat(nodes.get(entC).path("neighbors_stale").asBoolean()).as("2 h old rows").isTrue();
    JsonNode phone = nodes.get(phoneNode);
    assertThat(phone.path("kind").asString()).isEqualTo("unmanaged");
    assertThat(phone.path("name").asString()).isEqualTo("lobby-phone");
    assertThat(phone.path("address").asString()).isEqualTo("10.20.30.40");
    assertThat(phone.path("chassis_id").asString()).isEqualTo("00:aa:bb:cc:dd:ee");
    assertThat(phone.path("state").asString()).isEqualTo("unknown");

    linkAb = TopologyGraph.linkId(entA, entB);
    JsonNode ab = link(g, linkAb);
    assertThat(ab).as("link A-B " + g.path("links")).isNotNull();
    String lo = entA.compareTo(entB) <= 0 ? entA : entB;
    assertThat(ab.path("a").path("node").asString()).isEqualTo(lo);
    assertThat(ab.path("members").asInt()).isEqualTo(2);
    assertThat(ab.path("observed").asString())
        .as("the CDP member is one side")
        .isEqualTo("one_side");
    assertThat(ab.path("status").asString())
        .as("Gi0/1 up both ends, Gi0/2 not monitored")
        .isEqualTo("ok");
    assertThat(ab.path("members_down").asInt()).isZero();
    assertThat(ab.path("speed_bps").asLong()).isEqualTo(1_000_000_000L);
    assertThat(ab.path("protocols").toString()).contains("lldp").contains("cdp");
    assertThat(ab.path("stale").asBoolean()).isFalse();
    JsonNode cPhone = link(g, TopologyGraph.linkId(entC, phoneNode));
    assertThat(cPhone).isNotNull();
    assertThat(cPhone.path("status").asString()).isEqualTo("unknown");
    assertThat(cPhone.path("stale").asBoolean()).isTrue();
    assertThat(g.path("links").size()).isEqualTo(2);
    assertThat(g.path("dependencies").size()).isEqualTo(1);
    assertThat(g.path("dependencies").get(0).path("from").asString()).isEqualTo(entC);
    assertThat(g.path("dependencies").get(0).path("to").asString()).isEqualTo(entA);

    // The same question within 15 s is answered from the cache, and the ids are the same after.
    JsonNode again = graph(admin, "?include_unmanaged=true&include_dependencies=true");
    assertThat(again.path("as_of").asString()).isEqualTo(g.path("as_of").asString());
    server.bean(TopologyService.class).invalidate();
    JsonNode fresh = graph(admin, "?include_dependencies=true&include_unmanaged=true");
    assertThat(link(fresh, linkAb)).isNotNull();
    assertThat(byId(fresh.path("nodes")).keySet()).isEqualTo(nodes.keySet());
  }

  @Test
  @Order(2)
  @DisplayName(
      "T-SV-402b scope: device, namespace and type filters, include_unmanaged and"
          + " include_dependencies off, the threshold echoed; invalid parameters answer 400")
  void scope() {
    JsonNode onlyA = graph(admin, "?device=" + entA);
    assertThat(byId(onlyA.path("nodes")).keySet()).containsExactly(entA);
    assertThat(onlyA.path("links").size()).as("the other end is out of scope").isZero();
    JsonNode ab =
        graph(
            admin,
            "?device="
                + entA
                + "&device="
                + entB
                + "&include_unmanaged=false"
                + "&include_dependencies=false&util_threshold=60");
    assertThat(byId(ab.path("nodes")).keySet()).containsExactlyInAnyOrder(entA, entB);
    assertThat(ab.path("links").size()).isEqualTo(1);
    assertThat(ab.path("dependencies").size()).isZero();
    assertThat(ab.path("util_threshold").asInt()).isEqualTo(60);
    assertThat(graph(admin, "?namespace=elsewhere").path("nodes").size()).isZero();
    assertThat(graph(admin, "?namespace=default&include_unmanaged=false").path("nodes").size())
        .isEqualTo(3);
    ApiResponse low = admin.get(TOPO + "?util_threshold=49");
    assertThat(low.status()).isEqualTo(400);
    assertThat(reason(low, "util_threshold")).isEqualTo("out_of_range");
    assertThat(admin.get(TOPO + "?device=abc").status()).isEqualTo(400);
    assertThat(admin.get(TOPO + "?type=toaster").status()).isEqualTo(400);
  }

  @Test
  @Order(3)
  @DisplayName(
      "T-SV-403a high_util from the real counters: the polled uplink at 96 percent of 1 Mbit/s"
          + " makes its member and link high_util with the utilisation, the detail shows the"
          + " rates of both ends")
  void highUtilisation() {
    drivenSince = System.currentTimeMillis();
    Awaitility.await()
        .atMost(Duration.ofSeconds(150))
        .pollInterval(Duration.ofSeconds(3))
        .until(
            () -> {
              JsonNode l = link(graph(admin, "?include_unmanaged=false"), linkAb);
              return l != null && "high_util".equals(l.path("status").asString());
            });
    JsonNode l = link(graph(admin, "?include_unmanaged=false"), linkAb);
    assertThat(l.path("utilization_percent").asDouble()).isBetween(80.0, 100.0);
    ApiResponse r = admin.get(TOPO + "/links/" + linkAb);
    assertThat(r.status()).as(r.toString()).isEqualTo(200);
    JsonNode d = r.json().path("data");
    assertThat(d.path("id").asString()).isEqualTo(linkAb);
    assertThat(d.path("status").asString()).isEqualTo("high_util");
    assertThat(d.path("util_threshold").asInt()).isEqualTo(80);
    assertThat(d.path("members").size()).isEqualTo(2);
    JsonNode first = d.path("members").get(0);
    assertThat(first.path("status").asString()).isEqualTo("high_util");
    assertThat(first.path("observed").asString()).isEqualTo("both_sides");
    assertThat(first.path("protocols").toString()).isEqualTo("[\"lldp\"]");
    JsonNode endA =
        first.path("a").path("node").asString().equals(entA) ? first.path("a") : first.path("b");
    assertThat(endA.path("interface").asString()).isEqualTo("Gi0/1");
    assertThat(endA.path("monitored").asBoolean()).isTrue();
    assertThat(endA.path("in_utilization_percent").asDouble()).isBetween(80.0, 100.0);
    assertThat(endA.path("in_bps").asDouble()).isBetween(800_000.0, 1_100_000.0);
    JsonNode second = d.path("members").get(1);
    assertThat(second.path("observed").asString()).isEqualTo("one_side");
    assertThat(second.path("status").asString()).isEqualTo("unknown");
    assertThat(second.path("protocols").toString()).isEqualTo("[\"cdp\"]");
    // A higher threshold of the same question: ok again.
    ApiResponse high = admin.get(TOPO + "/links/" + linkAb + "?util_threshold=99");
    assertThat(high.json().path("data").path("status").asString()).isEqualTo("ok");
  }

  @Test
  @Order(4)
  @DisplayName(
      "T-SV-403b down from the real status: B's uplink goes down, its member and the link are"
          + " down with members_down 1 (down outranks high_util)")
  void linkDown() {
    agentB.set(OPER_1, SnmpValue.integer(2));
    Awaitility.await()
        .atMost(Duration.ofSeconds(120))
        .pollInterval(Duration.ofSeconds(3))
        .until(
            () -> {
              JsonNode l = link(graph(admin, "?include_unmanaged=false"), linkAb);
              return l != null && "down".equals(l.path("status").asString());
            });
    JsonNode l = link(graph(admin, "?include_unmanaged=false"), linkAb);
    assertThat(l.path("members_down").asInt()).isEqualTo(1);
    drivenSince = 0;
  }

  @Test
  @Order(5)
  @DisplayName(
      "T-SV-404 link detail: an unknown link answers 404, an invalid id 400, and an unmanaged"
          + " end carries the advertised port")
  void linkDetail() {
    assertThat(admin.get(TOPO + "/links/0123456789abcdef").status()).isEqualTo(404);
    assertThat(admin.get(TOPO + "/links/xyz").status()).isEqualTo(400);
    ApiResponse r = admin.get(TOPO + "/links/" + TopologyGraph.linkId(entC, phoneNode));
    assertThat(r.status()).as(r.toString()).isEqualTo(200);
    JsonNode m = r.json().path("data").path("members").get(0);
    JsonNode phoneEnd =
        m.path("a").path("node").asString().equals(phoneNode) ? m.path("a") : m.path("b");
    assertThat(phoneEnd.path("interface").asString()).isEqualTo("port 7");
    assertThat(phoneEnd.path("monitored").asBoolean()).isFalse();
    assertThat(m.path("stale").asBoolean()).isTrue();
  }

  @Test
  @Order(6)
  @DisplayName(
      "T-SV-405 saved maps: create, list, get, the map's graph with its layout, replace with the"
          + " version read, 409 version_conflict on a stale version, 409 already_exists on a taken"
          + " name, invalid layouts refused, delete; each write is audited")
  void savedMaps() {
    int auditBefore = AuditLog.rows(env, "TOPOLOGY_MAP_CHANGED").size();
    Map<String, Object> scope = new LinkedHashMap<>();
    scope.put("devices", List.of(entA, entB));
    scope.put("include_unmanaged", false);
    Map<String, Object> body = new LinkedHashMap<>();
    body.put("name", "Core " + SUFFIX);
    body.put("description", "Core and access");
    body.put("scope", scope);
    body.put("layout_mode", "manual");
    body.put("layout", Map.of(entA, List.of(100, 200), entB, List.of(300, 200)));
    ApiResponse created = operator.post(TOPO + "/maps", body);
    assertThat(created.status()).as(created.toString()).isEqualTo(201);
    JsonNode map = created.json().path("data");
    String id = map.path("id").asString();
    assertThat(map.path("version").asInt()).isEqualTo(1);
    assertThat(map.path("layout").path(entA).toString()).isEqualTo("[100,200]");
    JsonNode list = operator.get(TOPO + "/maps").json().path("data");
    assertThat(list.toString()).contains(id).contains("\"positions\":2");
    assertThat(operator.get(TOPO + "/maps/" + id).status()).isEqualTo(200);
    JsonNode g = graph(operator, "?map=" + id);
    assertThat(byId(g.path("nodes")).keySet()).containsExactlyInAnyOrder(entA, entB);
    assertThat(g.path("map").path("id").asString()).isEqualTo(id);
    assertThat(g.path("map").path("layout").path(entB).toString()).isEqualTo("[300,200]");

    body.put("name", "Core renamed " + SUFFIX);
    body.put("version", 1);
    ApiResponse replaced = operator.put(TOPO + "/maps/" + id, body);
    assertThat(replaced.status()).as(replaced.toString()).isEqualTo(200);
    assertThat(replaced.json().path("data").path("version").asInt()).isEqualTo(2);
    ApiResponse stale = operator.put(TOPO + "/maps/" + id, body);
    assertThat(stale.status()).isEqualTo(409);
    assertThat(code(stale)).isEqualTo("version_conflict");
    assertThat(reason(stale, "version")).isEqualTo("stale");

    Map<String, Object> twin = new LinkedHashMap<>(body);
    twin.remove("version");
    twin.put("name", "CORE RENAMED " + SUFFIX);
    ApiResponse taken = operator.post(TOPO + "/maps", twin);
    assertThat(taken.status()).isEqualTo(409);
    assertThat(code(taken)).isEqualTo("already_exists");
    assertThat(reason(taken, "name")).isEqualTo("taken");

    Map<String, Object> bad = new LinkedHashMap<>(twin);
    bad.put("name", "Bad " + SUFFIX);
    bad.put("layout", Map.of("not-a-node", List.of(1, 2), entA, List.of(-1, 20_000)));
    ApiResponse refused = operator.post(TOPO + "/maps", bad);
    assertThat(refused.status()).isEqualTo(400);
    assertThat(refused.body()).contains("layout");

    assertThat(operator.delete(TOPO + "/maps/" + id + "?version=1").status()).isEqualTo(409);
    assertThat(operator.delete(TOPO + "/maps/" + id + "?version=2").status()).isEqualTo(204);
    assertThat(operator.get(TOPO + "/maps/" + id).status()).isEqualTo(404);
    assertThat(admin.get(TOPO + "?map=" + id).status()).isEqualTo(404);
    List<AuditLog.Row> rows = AuditLog.rows(env, "TOPOLOGY_MAP_CHANGED");
    assertThat(rows.size() - auditBefore).as("create, replace, delete").isEqualTo(3);
    AuditLog.Row last = rows.get(rows.size() - 1);
    assertThat(last.targetType()).isEqualTo("topology_map");
    assertThat(last.targetId()).isEqualTo(id);
    assertThat(last.reason()).isEqualTo("deleted");
  }

  @Test
  @Order(7)
  @Tag("req:C-345")
  @DisplayName(
      "T-SV-846 a disabled device (monitoring off) draws none of the LLDP or CDP neighbours it"
          + " reported before: its unmanaged neighbour and that link leave the topology, its own"
          + " node stays with what enabled devices see of it; enabled again, they are back")
  void disabledDeviceNeighbours() {
    String query = "?include_unmanaged=true&include_dependencies=true";
    server.bean(TopologyService.class).invalidate();
    JsonNode before = graph(admin, query);
    assertThat(byId(before.path("nodes")).keySet()).contains(entC, phoneNode);
    assertThat(link(before, TopologyGraph.linkId(entC, phoneNode))).isNotNull();

    ApiResponse off =
        admin.put(
            "/api/v1/admin/network/devices/" + deviceC,
            Map.of("address", "127.0.0.7", "enabled", false));
    assertThat(off.status()).as(off.body()).isEqualTo(200);
    assertThat(off.json().path("data").path("enabled").asBoolean()).isFalse();
    try {
      server.bean(TopologyService.class).invalidate();
      JsonNode g = graph(admin, query);
      Map<String, JsonNode> nodes = byId(g.path("nodes"));
      assertThat(nodes.keySet())
          .as("the disabled device stays; its old neighbour does not")
          .contains(entA, entB, entC)
          .doesNotContain(phoneNode);
      assertThat(link(g, TopologyGraph.linkId(entC, phoneNode))).isNull();
      assertThat(nodes.get(entC).path("neighbors_stale").asBoolean())
          .as("a disabled device's neighbour table is not stale, it is not read")
          .isFalse();
      assertThat(link(g, linkAb)).as("the enabled devices' link").isNotNull();
      assertThat(g.path("dependencies").size())
          .as("the administrator dependency is not a neighbour row")
          .isEqualTo(1);
      // the topology impact list reads the same graph
      assertThat(g.toString()).doesNotContain("lobby-phone");
    } finally {
      ApiResponse on =
          admin.put(
              "/api/v1/admin/network/devices/" + deviceC,
              Map.of("address", "127.0.0.7", "enabled", true));
      assertThat(on.status()).as(on.body()).isEqualTo(200);
    }
    server.bean(TopologyService.class).invalidate();
    JsonNode back = graph(admin, query);
    assertThat(byId(back.path("nodes")).keySet()).contains(entC, phoneNode);
    assertThat(link(back, TopologyGraph.linkId(entC, phoneNode))).isNotNull();
  }

  // =============================================================================================
  // facility
  // =============================================================================================

  @Test
  @Order(10)
  @DisplayName(
      "T-SV-408a sites, rooms, racks and structures: create, names unique ignoring case, the grid"
          + " limits, racks and structures never overlap and stay inside the grid, the version"
          + " read is required to change (409 version_conflict otherwise)")
  void floorPlan() {
    ApiResponse site = operator.post(FAC + "/sites", Map.of("name", "Seoul DC " + SUFFIX));
    assertThat(site.status()).as(site.toString()).isEqualTo(201);
    siteId = site.json().path("data").path("id").asString();
    ApiResponse twin = operator.post(FAC + "/sites", Map.of("name", "SEOUL dc " + SUFFIX));
    assertThat(twin.status()).isEqualTo(409);
    assertThat(reason(twin, "name")).isEqualTo("taken");

    Map<String, Object> room = new LinkedHashMap<>();
    room.put("site_id", siteId);
    room.put("name", "Hall A");
    room.put("grid_cols", 61);
    room.put("grid_rows", 10);
    ApiResponse wide = operator.post(FAC + "/rooms", room);
    assertThat(wide.status()).isEqualTo(400);
    assertThat(reason(wide, "grid_cols")).isEqualTo("out_of_range");
    room.put("grid_cols", 20);
    ApiResponse r = operator.post(FAC + "/rooms", room);
    assertThat(r.status()).as(r.toString()).isEqualTo(201);
    roomId = r.json().path("data").path("id").asString();
    assertThat(r.json().path("data").path("status").asString()).isEqualTo("empty");

    ApiResponse rack = operator.post(FAC + "/racks", rack("A01", 0, 0, 1, 1, null));
    assertThat(rack.status()).as(rack.toString()).isEqualTo(201);
    rackId = rack.json().path("data").path("id").asString();
    assertThat(rack.json().path("data").path("u_height").asInt()).isEqualTo(42);
    assertThat(rack.json().path("data").path("numbering").asString()).isEqualTo("bottom_up");
    ApiResponse over = operator.post(FAC + "/racks", rack("A02", 0, 0, 1, 1, null));
    assertThat(over.status()).isEqualTo(400);
    assertThat(reason(over, "x")).isEqualTo("overlap");
    ApiResponse outside = operator.post(FAC + "/racks", rack("A02", 19, 0, 2, 1, null));
    assertThat(reason(outside, "x")).isEqualTo("outside_grid");
    assertThat(operator.post(FAC + "/racks", rack("A02", 2, 0, 2, 1, null)).status())
        .isEqualTo(201);

    Map<String, Object> aisle = new LinkedHashMap<>();
    aisle.put("room_id", roomId);
    aisle.put("kind", "aisle");
    aisle.put("label", "Cold aisle");
    aisle.put("x", 0);
    aisle.put("y", 1);
    aisle.put("w", 20);
    aisle.put("h", 1);
    assertThat(operator.post(FAC + "/structures", aisle).status()).isEqualTo(201);
    Map<String, Object> door = new LinkedHashMap<>(aisle);
    door.put("kind", "door");
    door.put("w", 1);
    ApiResponse overAisle = operator.post(FAC + "/structures", door);
    assertThat(reason(overAisle, "x")).as("structures do not overlap either").isEqualTo("overlap");

    JsonNode current = operator.get(FAC + "/rooms/" + roomId).json().path("data");
    assertThat(current.path("racks").size()).isEqualTo(2);
    assertThat(current.path("structures").size()).isEqualTo(1);
    Map<String, Object> shrink = new LinkedHashMap<>(room);
    shrink.remove("site_id");
    shrink.put("grid_cols", 3);
    shrink.put("version", current.path("version").asInt());
    ApiResponse small = operator.put(FAC + "/rooms/" + roomId, shrink);
    assertThat(small.status()).isEqualTo(400);
    assertThat(reason(small, "grid_cols")).as("min 4").isEqualTo("out_of_range");
    shrink.put("grid_cols", 10);
    assertThat(reason(operator.put(FAC + "/rooms/" + roomId, shrink), "grid_cols"))
        .as("the aisle spans 20 columns")
        .isEqualTo("outside_grid");
    shrink.put("grid_cols", 24);
    shrink.put("notes", "Second floor");
    ApiResponse grown = operator.put(FAC + "/rooms/" + roomId, shrink);
    assertThat(grown.status()).as(grown.toString()).isEqualTo(200);
    assertThat(grown.json().path("data").path("version").asInt())
        .isEqualTo(current.path("version").asInt() + 1);
    ApiResponse stale = operator.put(FAC + "/rooms/" + roomId, shrink);
    assertThat(stale.status()).isEqualTo(409);
    assertThat(code(stale)).isEqualTo("version_conflict");
    Map<String, Object> move = new LinkedHashMap<>(shrink);
    move.put("site_id", UUID.randomUUID().toString());
    move.put("version", grown.json().path("data").path("version").asInt());
    assertThat(reason(operator.put(FAC + "/rooms/" + roomId, move), "site_id"))
        .isEqualTo("immutable");
  }

  private static Map<String, Object> rack(
      String name, int x, int y, int w, int h, @Nullable Integer version) {
    Map<String, Object> b = new LinkedHashMap<>();
    b.put("room_id", roomId);
    b.put("name", name);
    b.put("x", x);
    b.put("y", y);
    b.put("w", w);
    b.put("h", h);
    if (version != null) {
      b.put("version", version);
    }
    return b;
  }

  private static Map<String, Object> item(
      int uStart, int uSize, String face, @Nullable String entity, @Nullable String label) {
    Map<String, Object> b = new LinkedHashMap<>();
    b.put("rack_id", rackId);
    b.put("u_start", uStart);
    b.put("u_size", uSize);
    b.put("face", face);
    if (entity != null) {
      b.put("entity_id", entity);
    }
    if (label != null) {
      b.put("label", label);
    }
    return b;
  }

  @Test
  @Order(11)
  @DisplayName(
      "T-SV-408b rack items: an entity or a label, U ranges per face (full takes both), inside the"
          + " rack, an unknown entity is entity_not_found, the rack's height cannot drop below an"
          + " item")
  void rackItems() {
    ApiResponse a = operator.post(FAC + "/items", item(10, 1, "front", entA, null));
    assertThat(a.status()).as(a.toString()).isEqualTo(201);
    itemA = a.json().path("data").path("id").asString();
    assertThat(a.json().path("data").path("target").asString()).isEqualTo("entity");
    assertThat(a.json().path("data").path("kind").asString()).isEqualTo("device");
    assertThat(operator.post(FAC + "/items", item(12, 1, "front", entB, null)).status())
        .isEqualTo(201);
    assertThat(operator.post(FAC + "/items", item(14, 1, "front", entC, null)).status())
        .isEqualTo(201);
    assertThat(operator.post(FAC + "/items", item(20, 2, "front", hostEnt, null)).status())
        .isEqualTo(201);
    assertThat(operator.post(FAC + "/items", item(30, 1, "front", dbEnt, null)).status())
        .isEqualTo(201);
    assertThat(operator.post(FAC + "/items", item(10, 1, "rear", null, "Patch P1")).status())
        .as("the rear of U10 is free")
        .isEqualTo(201);
    assertThat(reason(operator.post(FAC + "/items", item(21, 1, "full", null, "PDU")), "u_start"))
        .isEqualTo("overlap");
    assertThat(reason(operator.post(FAC + "/items", item(42, 2, "front", null, "x")), "u_start"))
        .isEqualTo("outside_rack");
    assertThat(reason(operator.post(FAC + "/items", item(40, 1, "front", null, null)), "label"))
        .isEqualTo("required");
    assertThat(
            reason(
                operator.post(FAC + "/items", item(40, 1, "front", "123456", null)), "entity_id"))
        .isEqualTo("entity_not_found");
    JsonNode r = operator.get(FAC + "/racks/" + rackId).json().path("data");
    ApiResponse low = operator.put(FAC + "/racks/" + rackId, rackUpdate(r, 25));
    assertThat(low.status()).isEqualTo(400);
    assertThat(reason(low, "u_height")).isEqualTo("outside_rack");
    ApiResponse stale = operator.put(FAC + "/racks/" + rackId, rackUpdate(r, 42));
    assertThat(stale.status()).as(stale.toString()).isEqualTo(200);
    assertThat(operator.put(FAC + "/racks/" + rackId, rackUpdate(r, 42)).status()).isEqualTo(409);
  }

  private static Map<String, Object> rackUpdate(JsonNode r, int uHeight) {
    Map<String, Object> b = rack(r.path("name").asString(), 0, 0, 1, 1, r.path("version").asInt());
    b.remove("room_id");
    b.put("u_height", uHeight);
    b.put("notes", "Row A");
    return b;
  }

  @Test
  @Order(12)
  @DisplayName(
      "T-SV-410 statuses and figures per kind: a device's status follows its state and active"
          + " alerts with CPU, memory, interfaces and alerts from the runner, a host's from its"
          + " instances with CPU, memory and the fullest disk from the metric store, a database's"
          + " from its collection targets with active and blocked sessions; a figure without a"
          + " source is null; the rack, room and site roll the worst status up")
  void statusesAndFigures() {
    Awaitility.await()
        .atMost(Duration.ofSeconds(60))
        .pollInterval(Duration.ofSeconds(2))
        .until(
            () -> {
              JsonNode items =
                  operator.get(FAC + "/racks/" + rackId).json().path("data").path("items");
              for (JsonNode i : items) {
                if (hostEnt.equals(i.path("entity").path("id").asString())) {
                  return i.path("metrics").path("cpu_percent").isNumber();
                }
              }
              return false;
            });
    JsonNode rack = operator.get(FAC + "/racks/" + rackId).json().path("data");
    Map<String, JsonNode> byEntity = new HashMap<>();
    List<String> statuses = new ArrayList<>();
    for (JsonNode i : rack.path("items")) {
      if (i.path("target").asString().equals("entity")) {
        byEntity.put(i.path("entity").path("id").asString(), i);
        statuses.add(i.path("status").asString());
      }
    }
    for (String e : List.of(entA, entB, entC)) {
      JsonNode i = byEntity.get(e);
      JsonNode device =
          admin.get("/api/v1/network/devices/" + e).json().path("data").path("device");
      String state = device.path("state").asString();
      assertThat(i.path("entity").path("state").asString()).isEqualTo(state);
      assertThat(i.path("entity").path("kind").asString()).isEqualTo("network_device");
      int alerts = i.path("metrics").path("open_alerts").asInt();
      String expected =
          switch (state) {
            case "down" -> "down";
            case "unresponsive" -> "warning";
            case "up" -> alerts > 0 ? "warning" : "ok";
            default -> "unknown";
          };
      assertThat(i.path("status").asString()).as(e + " " + state).isEqualTo(expected);
    }
    JsonNode a = byEntity.get(entA).path("metrics");
    assertThat(a.path("interfaces_total").asInt()).isEqualTo(2);
    assertThat(a.path("interfaces_up").asInt()).isEqualTo(1);
    assertThat(a.path("temperature_max_c").isNull())
        .as("the switch profile has no temperature sensor")
        .isTrue();
    assertThat(byEntity.get(entA).path("entity").path("name").asString()).isEqualTo(nameA);
    JsonNode host = byEntity.get(hostEnt);
    assertThat(host.path("entity").path("kind").asString()).isEqualTo("host");
    assertThat(host.path("status").asString()).as("no agent instance").isEqualTo("unknown");
    assertThat(host.path("metrics").path("instances").asInt()).isZero();
    assertThat(host.path("metrics").path("cpu_percent").asDouble()).isEqualTo(42.0);
    assertThat(host.path("metrics").path("memory_percent").asDouble()).isEqualTo(50.0);
    assertThat(host.path("metrics").path("disk_max_percent").asDouble()).isEqualTo(75.0);
    assertThat(host.path("metrics").path("interfaces_total").isNull()).isTrue();
    JsonNode db = byEntity.get(dbEnt);
    assertThat(db.path("status").asString()).isEqualTo("unknown");
    assertThat(db.path("metrics").path("collection_status").asString()).isEqualTo("not_monitored");
    assertThat(db.path("metrics").path("active_sessions").asDouble()).isEqualTo(5.0);
    assertThat(db.path("metrics").path("blocked_sessions").asDouble()).isEqualTo(1.0);
    assertThat(db.path("metrics").path("cpu_percent").isNull()).isTrue();

    String worst = worst(statuses);
    assertThat(rack.path("status").asString()).isEqualTo(worst);
    JsonNode counts = rack.path("counts");
    assertThat(
            counts.path("down").asInt()
                + counts.path("warning").asInt()
                + counts.path("unknown").asInt()
                + counts.path("ok").asInt())
        .isEqualTo(5);
    JsonNode room = operator.get(FAC + "/rooms/" + roomId).json().path("data");
    List<String> rackStatuses = new ArrayList<>();
    for (JsonNode k : room.path("racks")) {
      if (!k.path("status").asString().equals("empty")) {
        rackStatuses.add(k.path("status").asString());
      }
      if (k.path("id").asString().equals(rackId)) {
        assertThat(k.path("status").asString()).isEqualTo(worst);
        assertThat(k.path("items").asInt()).isEqualTo(6);
      } else {
        assertThat(k.path("status").asString()).isEqualTo("empty");
      }
    }
    assertThat(room.path("status").asString()).isEqualTo(worst(rackStatuses));
    JsonNode sites = operator.get(FAC + "/sites").json().path("data");
    JsonNode summary = null;
    for (JsonNode s : sites) {
      if (s.path("id").asString().equals(siteId)) {
        summary = s.path("rooms").get(0);
      }
    }
    assertThat(summary).isNotNull();
    assertThat(summary.path("status").asString()).isEqualTo(room.path("status").asString());
    assertThat(summary.path("racks").asInt()).isEqualTo(2);
  }

  private static String worst(List<String> statuses) {
    for (String s : List.of("down", "warning", "unknown", "ok")) {
      if (statuses.contains(s)) {
        return s;
      }
    }
    return "empty";
  }

  @Test
  @Order(13)
  @DisplayName(
      "T-SV-412 locate: an entity's places (site, room, rack, U), none for an entity not mounted,"
          + " 404 for an unknown entity; the topology node carries its first place")
  void locate() {
    ApiResponse r = operator.get(FAC + "/locate?entity=" + entA);
    assertThat(r.status()).as(r.toString()).isEqualTo(200);
    JsonNode l = r.json().path("data");
    assertThat(l.size()).isEqualTo(1);
    assertThat(l.get(0).path("site").asString()).isEqualTo("Seoul DC " + SUFFIX);
    assertThat(l.get(0).path("room").asString()).isEqualTo("Hall A");
    assertThat(l.get(0).path("rack").asString()).isEqualTo("A01");
    assertThat(l.get(0).path("rack_id").asString()).isEqualTo(rackId);
    assertThat(l.get(0).path("item_id").asString()).isEqualTo(itemA);
    assertThat(l.get(0).path("u_start").asInt()).isEqualTo(10);
    assertThat(l.get(0).path("face").asString()).isEqualTo("front");
    assertThat(operator.get(FAC + "/locate?entity=" + entA.substring(0, 3) + "9").status())
        .isEqualTo(404);
    assertThat(operator.get(FAC + "/locate?entity=abc").status()).isEqualTo(400);
    server.bean(TopologyService.class).invalidate();
    JsonNode node = byId(graph(operator, "?device=" + entA).path("nodes")).get(entA);
    assertThat(node.path("location").path("rack").asString()).isEqualTo("A01");
    assertThat(node.path("location").path("u_start").asInt()).isEqualTo(10);
  }

  @Test
  @Order(14)
  @DisplayName(
      "T-SV-411 an entity that goes keeps its rack item as a deleted target with its last name;"
          + " the rack counts it as deleted and leaves it out of the status")
  void deletedEntity() throws Exception {
    EntityRegistry registry = server.bean(EntityRegistry.class);
    String gone = "gone-host-" + SUFFIX;
    long id =
        registry.upsert(
            new EntityUpsert(EntityKind.HOST, gone, gone, null, Map.of(), EntitySources.AGENT));
    ApiResponse created =
        operator.post(FAC + "/items", item(35, 1, "front", EntityIds.format(id), null));
    assertThat(created.status()).as(created.toString()).isEqualTo(201);
    String itemId = created.json().path("data").path("id").asString();
    // The catalogue writes behind: the row is in PostgreSQL after a flush.
    server.bean(EntityWriter.class).flushNow();
    try (Connection c = env.connect(PgAccount.APP);
        PreparedStatement ps =
            c.prepareStatement("DELETE FROM argos.entities WHERE entity_id = ?")) {
      ps.setLong(1, id);
      assertThat(ps.executeUpdate()).isEqualTo(1);
    }
    server.bean(EntitySync.class).refreshContext();
    JsonNode rack = operator.get(FAC + "/racks/" + rackId).json().path("data");
    JsonNode item = null;
    for (JsonNode i : rack.path("items")) {
      if (i.path("id").asString().equals(itemId)) {
        item = i;
      }
    }
    assertThat(item).isNotNull();
    assertThat(item.path("target").asString()).isEqualTo("deleted");
    assertThat(item.path("label").asString()).isEqualTo(gone);
    assertThat(item.path("status").isNull()).isTrue();
    assertThat(rack.path("counts").path("deleted").asInt()).isEqualTo(1);
    assertThat(
            operator
                .delete(FAC + "/items/" + itemId + "?version=" + item.path("version").asInt())
                .status())
        .isEqualTo(204);
  }

  @Test
  @Order(15)
  @DisplayName(
      "T-SV-413 CSV import: the dry run answers per line and writes nothing, the import creates"
          + " the missing site, room and rack, updates the item at the same rack, face and U,"
          + " and refuses the bad lines with their reason; both are audited")
  void csvImport() {
    int auditBefore = AuditLog.rows(env, "FACILITY_IMPORTED").size();
    String site = "Seoul DC " + SUFFIX;
    String busan = "Busan DC " + SUFFIX;
    String csv =
        "site,room,rack,u_start,u_size,face,entity,label,kind\n"
            + site
            + ",Hall A,A01,25,1,front,"
            + entB
            + ",,\n"
            + busan
            + ",Hall 1,R01,5,2,rear,"
            + nameA
            + ",,\n"
            + site
            + ",hall a,a01,10,1,rear,,Patch P1 renamed,patch_panel\n"
            + site
            + ",Hall A,A01,25,1,front,,dup,other\n"
            + site
            + ",Hall A,A01,41,3,front,,x,other\n"
            + site
            + ",Hall A,A01,1,1,side,,x,other\n"
            + site
            + ",Hall A,A01,2,1,front,no-such-device,,\n"
            + site
            + ",Hall A,A01,3,1,front,,,\n"
            + site
            + ",Hall A,A01,21,1,front,,over the host,other\n";
    ApiResponse dry = operator.post(FAC + "/import", Map.of("csv", csv, "dry_run", true));
    assertThat(dry.status()).as(dry.toString()).isEqualTo(200);
    JsonNode d = dry.json().path("data");
    assertThat(d.path("dry_run").asBoolean()).isTrue();
    assertThat(d.path("rows").asInt()).isEqualTo(9);
    assertThat(d.path("created").asInt()).isEqualTo(2);
    assertThat(d.path("updated").asInt()).isEqualTo(1);
    assertThat(d.path("failed").asInt()).isEqualTo(6);
    assertThat(d.path("sites_created").asInt()).isEqualTo(1);
    assertThat(d.path("rooms_created").asInt()).isEqualTo(1);
    assertThat(d.path("racks_created").asInt()).isEqualTo(1);
    List<String> reasons = new ArrayList<>();
    for (JsonNode row : d.path("results")) {
      reasons.add(
          row.path("line").asInt()
              + ":"
              + row.path("action").asString()
              + ":"
              + (row.path("reason").isNull() ? "" : row.path("reason").asString()));
    }
    assertThat(reasons)
        .containsExactly(
            "1:create:",
            "2:create:",
            "3:update:",
            "4:error:duplicate_row",
            "5:error:outside_rack",
            "6:error:invalid_face",
            "7:error:entity_not_found",
            "8:error:label_required",
            "9:error:overlap");
    assertThat(operator.get(FAC + "/sites").body()).doesNotContain(busan);

    ApiResponse applied = operator.post(FAC + "/import", Map.of("csv", csv, "dry_run", false));
    assertThat(applied.status()).as(applied.toString()).isEqualTo(200);
    JsonNode x = applied.json().path("data");
    assertThat(x.path("created").asInt()).isEqualTo(2);
    assertThat(x.path("updated").asInt()).isEqualTo(1);
    assertThat(x.path("results").get(0).path("item_id").asString()).isNotBlank();
    JsonNode rack = operator.get(FAC + "/racks/" + rackId).json().path("data");
    assertThat(rack.toString()).contains("Patch P1 renamed").contains(entB);
    JsonNode locB = operator.get(FAC + "/locate?entity=" + entB).json().path("data");
    assertThat(locB.size()).as("U12 and U25").isEqualTo(2);
    JsonNode locA = operator.get(FAC + "/locate?entity=" + entA).json().path("data");
    assertThat(locA.toString()).contains(busan).contains("R01");
    List<AuditLog.Row> rows = AuditLog.rows(env, "FACILITY_IMPORTED");
    assertThat(rows.size() - auditBefore).isEqualTo(2);
    assertThat(rows.get(rows.size() - 2).reason()).isEqualTo("dry_run");
    assertThat(rows.get(rows.size() - 1).reason()).isEqualTo("applied");
    assertThat(rows.get(rows.size() - 1).after()).contains("\"created\"").contains("2");

    String header = "site,room,rack,u_start,face\n";
    ApiResponse unknown =
        operator.post(FAC + "/import", Map.of("csv", "site,owner\n", "dry_run", true));
    assertThat(unknown.status()).isEqualTo(400);
    assertThat(reason(unknown, "csv")).isEqualTo("unknown_column:owner");
    StringBuilder many = new StringBuilder(header);
    for (int i = 0; i < 2001; i++) {
      many.append("S,R,K,1,front\n");
    }
    ApiResponse tooMany =
        operator.post(FAC + "/import", Map.of("csv", many.toString(), "dry_run", true));
    assertThat(tooMany.status()).isEqualTo(400);
    assertThat(code(tooMany)).isEqualTo("limit_exceeded");
  }

  @Test
  @Order(16)
  @DisplayName(
      "T-SV-409 limits: at most 120 items in one rack (limit_exceeded), deleting a site takes its"
          + " rooms, racks and items")
  void limits() {
    String site = "Limit DC " + SUFFIX;
    StringBuilder csv = new StringBuilder("site,room,rack,u_start,face,label\n");
    for (int u = 1; u <= 42; u++) {
      csv.append(site).append(",L1,L01,").append(u).append(",front,f").append(u).append('\n');
      csv.append(site).append(",L1,L01,").append(u).append(",rear,r").append(u).append('\n');
    }
    for (int u = 1; u <= 36; u++) {
      csv.append(site).append(",L1,L02,").append(u).append(",front,g").append(u).append('\n');
    }
    ApiResponse filled =
        operator.post(FAC + "/import", Map.of("csv", csv.toString(), "dry_run", false));
    assertThat(filled.status()).as(filled.toString()).isEqualTo(200);
    assertThat(filled.json().path("data").path("created").asInt()).isEqualTo(120);
    // Put 120 into one rack: L02 gets taller first, then the rest arrives through the API.
    String l02 = null;
    String limitSite = null;
    for (JsonNode s : operator.get(FAC + "/sites").json().path("data")) {
      if (s.path("name").asString().equals(site)) {
        limitSite = s.path("id").asString();
        String room = s.path("rooms").get(0).path("id").asString();
        for (JsonNode k : operator.get(FAC + "/rooms/" + room).json().path("data").path("racks")) {
          if (k.path("name").asString().equals("L01")) {
            l02 = k.path("id").asString();
          }
        }
      }
    }
    assertThat(l02).isNotNull();
    JsonNode full = operator.get(FAC + "/racks/" + l02).json().path("data");
    assertThat(full.path("items").size()).isEqualTo(84);
    Map<String, Object> taller = new LinkedHashMap<>();
    taller.put("name", "L01");
    taller.put("u_height", 60);
    taller.put("x", full.path("x").asInt());
    taller.put("y", full.path("y").asInt());
    taller.put("version", full.path("version").asInt());
    assertThat(operator.put(FAC + "/racks/" + l02, taller).status()).isEqualTo(200);
    for (int u = 43; u <= 60; u++) {
      for (String face : List.of("front", "rear")) {
        Map<String, Object> b = new LinkedHashMap<>();
        b.put("rack_id", l02);
        b.put("u_start", u);
        b.put("face", face);
        b.put("label", face + u);
        ApiResponse r = operator.post(FAC + "/items", b);
        assertThat(r.status()).as(r.toString()).isEqualTo(201);
      }
    }
    Map<String, Object> extra = new LinkedHashMap<>();
    extra.put("rack_id", l02);
    extra.put("u_start", 1);
    extra.put("face", "front");
    extra.put("label", "one too many");
    ApiResponse over = operator.post(FAC + "/items", extra);
    assertThat(over.status()).isEqualTo(400);
    assertThat(code(over)).isEqualTo("limit_exceeded");
    assertThat(reason(over, "items_per_rack")).isEqualTo("too_many");
    JsonNode s = null;
    for (JsonNode x : operator.get(FAC + "/sites").json().path("data")) {
      if (x.path("id").asString().equals(limitSite)) {
        s = x;
      }
    }
    ApiResponse deleted =
        operator.delete(FAC + "/sites/" + limitSite + "?version=" + s.path("version").asInt());
    assertThat(deleted.status()).isEqualTo(204);
    assertThat(operator.get(FAC + "/racks/" + l02).status()).isEqualTo(404);
    assertThat(operator.delete(FAC + "/sites/" + limitSite + "?version=1").status()).isEqualTo(404);
  }

  @Test
  @Order(17)
  @DisplayName(
      "T-SV-414 status grid: every visible entity of a kind with the same status as its rack item,"
          + " problems first, counts and total; filters; type and namespace for devices only")
  void statusGrid() {
    ApiResponse r = operator.get("/api/v1/status-grid?kind=network_device");
    assertThat(r.status()).as(r.toString()).isEqualTo(200);
    JsonNode g = r.json().path("data");
    assertThat(g.path("total").asInt()).isEqualTo(3);
    assertThat(g.path("more").asInt()).isZero();
    JsonNode rack = operator.get(FAC + "/racks/" + rackId).json().path("data");
    Map<String, String> rackStatus = new HashMap<>();
    for (JsonNode i : rack.path("items")) {
      if (i.path("target").asString().equals("entity")) {
        rackStatus.put(i.path("entity").path("id").asString(), i.path("status").asString());
      }
    }
    List<String> order = List.of("down", "warning", "unknown", "ok");
    int last = -1;
    Map<String, Integer> counted = new HashMap<>();
    for (JsonNode t : g.path("tiles")) {
      String status = t.path("status").asString();
      assertThat(t.path("kind").asString()).isEqualTo("network_device");
      assertThat(status).isEqualTo(rackStatus.get(t.path("entity_id").asString()));
      assertThat(order.indexOf(status)).as("problems first").isGreaterThanOrEqualTo(last);
      last = order.indexOf(status);
      counted.merge(status, 1, Integer::sum);
    }
    for (String s : order) {
      assertThat(g.path("counts").path(s).asInt()).isEqualTo(counted.getOrDefault(s, 0));
    }
    JsonNode byName = operator.get("/api/v1/status-grid?kind=network_device&sort=name").json();
    List<String> names = new ArrayList<>();
    for (JsonNode t : byName.path("data").path("tiles")) {
      names.add(t.path("name").asString());
    }
    assertThat(names).containsExactly(nameA, nameB, nameC);
    JsonNode hosts = operator.get("/api/v1/status-grid?kind=host").json().path("data");
    assertThat(hosts.toString()).contains(hostEnt);
    JsonNode dbs = operator.get("/api/v1/status-grid?kind=database").json().path("data");
    assertThat(dbs.path("tiles").get(0).path("entity_id").asString()).isEqualTo(dbEnt);
    assertThat(
            operator
                .get("/api/v1/status-grid?kind=network_device&namespace=elsewhere")
                .json()
                .path("data")
                .path("total")
                .asInt())
        .isZero();
    assertThat(
            operator
                .get(
                    "/api/v1/status-grid?kind=network_device&team="
                        + URLEncoder.encode("No such team", StandardCharsets.UTF_8))
                .json()
                .path("data")
                .path("total")
                .asInt())
        .isZero();
    ApiResponse typeForDb = operator.get("/api/v1/status-grid?kind=database&type=switch");
    assertThat(typeForDb.status()).isEqualTo(400);
    assertThat(reason(typeForDb, "type")).isEqualTo("not_applicable");
    assertThat(reason(operator.get("/api/v1/status-grid?kind=host&namespace=x"), "namespace"))
        .isEqualTo("not_applicable");
    assertThat(operator.get("/api/v1/status-grid?kind=service").status()).isEqualTo(400);
    assertThat(operator.get("/api/v1/status-grid").status()).isEqualTo(400);
  }

  @Test
  @Order(18)
  @DisplayName(
      "T-SV-415f a dashboard with the four view widgets saves, also when its map, room and racks"
          + " no longer exist")
  void dashboardWidgets() {
    String missing = UUID.randomUUID().toString();
    List<Map<String, Object>> widgets =
        List.of(
            widget("w1", "network_topology", 0, 0, 6, 8, Map.of("map", missing)),
            widget("w2", "facility_room", 6, 0, 4, 3, Map.of("room", roomId)),
            widget("w3", "facility_rack", 6, 3, 3, 4, Map.of("racks", List.of(rackId, missing))),
            widget("w4", "status_grid", 0, 8, 3, 2, Map.of("kind", "network_device")));
    Map<String, Object> body = new LinkedHashMap<>();
    body.put("title", "Operations wall " + SUFFIX);
    body.put("visibility", "private");
    body.put("definition", Map.of("version", 1, "variables", Map.of(), "widgets", widgets));
    ApiResponse r = operator.post("/api/v1/dashboards", body);
    assertThat(r.status()).as(r.toString()).isEqualTo(201);
    String id = r.json().path("data").path("dashboard_id").asString();
    JsonNode stored = operator.get("/api/v1/dashboards/" + id).json().path("data");
    assertThat(stored.path("definition").toString()).contains(missing).contains("facility_rack");
  }

  @Test
  @Order(19)
  @DisplayName(
      "T-SV-417 a discovered database merged into another by an administrator alias keeps its rack"
          + " item: the item follows to the surviving entity (not a deleted target)")
  void mergeKeepsRackItem() {
    String host = "db-merge-" + SUFFIX + ".test";
    long discovered =
        server
            .bean(EntityRegistry.class)
            .upsert(
                new EntityUpsert(
                    EntityKind.DATABASE,
                    DatabaseIdentity.key(DatabaseIdentity.Vendor.POSTGRESQL, host, 5432, null),
                    host,
                    null,
                    Map.of(),
                    EntitySources.AGENT));
    ApiResponse created =
        operator.post(FAC + "/items", item(38, 1, "front", EntityIds.format(discovered), null));
    assertThat(created.status()).as(created.toString()).isEqualTo(201);
    String itemId = created.json().path("data").path("id").asString();
    ApiResponse alias =
        admin.post(
            "/api/v1/admin/entities/" + dbEnt + "/aliases",
            Map.of("alias", "postgresql://" + host + ":5432"));
    assertThat(alias.status()).as(alias.toString()).isEqualTo(200);
    JsonNode item = null;
    for (JsonNode i : operator.get(FAC + "/racks/" + rackId).json().path("data").path("items")) {
      if (i.path("id").asString().equals(itemId)) {
        item = i;
      }
    }
    assertThat(item).isNotNull();
    assertThat(item.path("target").asString()).isEqualTo("entity");
    assertThat(item.path("entity").path("id").asString()).isEqualTo(dbEnt);
    assertThat(operator.get(FAC + "/locate?entity=" + EntityIds.format(discovered)).status())
        .isEqualTo(404);
    assertThat(operator.get(FAC + "/locate?entity=" + dbEnt).json().path("data").toString())
        .contains(itemId);
  }

  private static Map<String, Object> widget(
      String id, String type, int x, int y, int w, int h, Map<String, Object> options) {
    Map<String, Object> m = new LinkedHashMap<>();
    m.put("id", id);
    m.put("type", type);
    m.put("x", x);
    m.put("y", y);
    m.put("w", w);
    m.put("h", h);
    m.put("options", options);
    return m;
  }
}
