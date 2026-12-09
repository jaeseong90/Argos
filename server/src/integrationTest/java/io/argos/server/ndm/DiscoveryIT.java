/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.ndm;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assumptions.assumeThat;

import io.argos.server.auth.Role;
import io.argos.server.testing.ServerTestEnvironment;
import io.argos.server.testing.auth.ApiResponse;
import io.argos.server.testing.auth.ApiTestClient;
import io.argos.server.testing.auth.ArgosTestServer;
import io.argos.server.testing.auth.AuditLog;
import io.argos.server.testing.auth.TestUsers;
import io.argos.server.testing.snmp.FakeSnmpAgent;
import java.io.UncheckedIOException;
import java.net.InetAddress;
import java.net.UnknownHostException;
import java.security.SecureRandom;
import java.time.Duration;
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
 * T-SV-335: network discovery end to end (ADR-0011 C-307, docs/24 section 7, SEC-122) on the real
 * server with PostgreSQL and ClickHouse. Two in-JVM fake agents listen on 127.0.0.2 and 127.0.0.3
 * with the same UDP port (the range's {@code port}); the range 127.0.0.0/29 with exclusions probes
 * .2, .3 and the silent .4. Loopback ranges are accepted only with the development key {@code
 * argos.testing.ndm-allow-loopback=true}; no packet leaves loopback.
 */
@Tag("integration")
@Tag("req:C-307")
@Tag("req:SEC-122")
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class DiscoveryIT {

  static final String BASE = "/api/v1/admin/network";

  private static ServerTestEnvironment env;
  private static ArgosTestServer server;
  private static ApiTestClient admin;
  private static ApiTestClient viewer;
  private static final List<FakeSnmpAgent> agents = new ArrayList<>();
  private static String community;
  private static int port;
  private static String rangeId;
  private static Map<String, Object> range;

  @BeforeAll
  static void start() {
    community = NdmItData.secret("disc-");
    startAgents();
    env = ServerTestEnvironment.start();
    Map<String, Object> p = new LinkedHashMap<>();
    p.put("argos.ratelimit.api-per-user-per-second", "100000");
    p.put("argos.ratelimit.api-burst-per-user", "100000");
    p.put("argos.testing.ndm-allow-loopback", "true");
    server = ArgosTestServer.start(env, p);
    TestUsers users = new TestUsers(env);
    TestUsers.TestUser a = users.create(Role.ADMIN, o -> o.mustChangePassword(false));
    TestUsers.TestUser v = users.create(Role.VIEWER, o -> o.mustChangePassword(false));
    admin = server.client();
    assertThat(admin.login(a.username(), a.password()).status()).isEqualTo(200);
    viewer = server.client().newBrowser();
    assertThat(viewer.login(v.username(), v.password()).status()).isEqualTo(200);
  }

  /** Two agents on 127.0.0.2 and 127.0.0.3 with one free port (a few tries). */
  private static void startAgents() {
    SecureRandom random = new SecureRandom();
    RuntimeException last = null;
    for (int attempt = 0; attempt < 10 && agents.isEmpty(); attempt++) {
      int candidate = 20_000 + random.nextInt(30_000);
      List<FakeSnmpAgent> started = new ArrayList<>();
      try {
        for (int host = 2; host <= 3; host++) {
          started.add(
              FakeSnmpAgent.builder()
                  .bind(loopback(host), candidate)
                  .community(community)
                  .records(NdmItData.switchRecords("sw-disc-" + host))
                  .liveSysUpTime()
                  .start());
        }
        agents.addAll(started);
        port = candidate;
      } catch (UncheckedIOException e) {
        started.forEach(FakeSnmpAgent::close);
        last = e;
      }
    }
    // Some systems route only 127.0.0.1 to loopback (macOS without aliases): skip there.
    assumeThat(agents).as("agents on 127.0.0.2 and .3: %s", String.valueOf(last)).hasSize(2);
  }

  private static InetAddress loopback(int host) {
    try {
      return InetAddress.getByAddress(new byte[] {127, 0, 0, (byte) host});
    } catch (UnknownHostException e) {
      throw new IllegalStateException(e);
    }
  }

  @AfterAll
  static void stop() {
    try {
      agents.forEach(FakeSnmpAgent::close);
      if (server != null) {
        server.close();
      }
    } finally {
      if (env != null) {
        env.close();
      }
    }
  }

  private static JsonNode lastRun() {
    ApiResponse runs = admin.get(BASE + "/discovery/ranges/" + rangeId + "/runs");
    assertThat(runs.status()).as(runs.toString()).isEqualTo(200);
    return runs.json().path("data").path(0);
  }

  private static JsonNode runToEnd() {
    ApiResponse started = admin.post(BASE + "/discovery/ranges/" + rangeId + "/run", Map.of());
    assertThat(started.status()).as(started.toString()).isBetween(200, 202);
    String runId = started.json().path("data").path("id").asString();
    Awaitility.await()
        .atMost(Duration.ofSeconds(60))
        .pollInterval(Duration.ofMillis(300))
        .until(() -> !"running".equals(lastRun().path("status").asString()));
    JsonNode run = lastRun();
    assertThat(run.path("id").asString()).isEqualTo(runId);
    return run;
  }

  @Test
  @Order(0)
  @DisplayName(
      "T-SV-335a a run finds the two agents, registers them with the range's port and polling"
          + " starts; a second run calls them known")
  void findsAndMonitors() {
    assertThat(viewer.get(BASE + "/discovery/ranges").status()).isEqualTo(403);
    String credential = NdmItData.v2cCredential(admin, "disc-v2c", community);
    range = new LinkedHashMap<>();
    range.put("name", "it-loopback");
    range.put("cidrs", List.of("127.0.0.0/29"));
    range.put("excludes", List.of("127.0.0.1/32", "127.0.0.5/32", "127.0.0.6/32"));
    range.put("pps", 20);
    range.put("port", port);
    range.put("credential_ids", List.of(credential));
    range.put("auto_monitor", true);
    range.put("interval_hours", null);
    ApiResponse created = admin.post(BASE + "/discovery/ranges", range);
    assertThat(created.status()).as(created.toString()).isEqualTo(201);
    JsonNode r = created.json().path("data");
    rangeId = r.path("id").asString();
    assertThat(r.path("addresses").asLong()).isEqualTo(3);
    assertThat(r.path("port").asInt()).isEqualTo(port);
    // A forbidden range stays forbidden for other loopback-free blocks.
    Map<String, Object> bad = new LinkedHashMap<>(range);
    bad.put("name", "it-bad");
    bad.put("cidrs", List.of("224.0.0.0/24"));
    assertThat(admin.post(BASE + "/discovery/ranges", bad).status()).isEqualTo(400);

    JsonNode run = runToEnd();
    assertThat(run.path("status").asString()).isEqualTo("done");
    assertThat(run.path("probed").asInt()).isEqualTo(3);
    assertThat(run.path("found").asInt()).isEqualTo(2);
    assertThat(run.path("new_devices").asInt()).isEqualTo(2);
    ApiResponse results =
        admin.get(BASE + "/discovery/runs/" + run.path("id").asString() + "/results");
    assertThat(results.status()).isEqualTo(200);
    Map<String, String> outcomes = new LinkedHashMap<>();
    for (JsonNode row : results.json().path("data")) {
      outcomes.put(row.path("address").asString(), row.path("outcome").asString());
      assertThat(row.toString()).doesNotContain(community);
    }
    assertThat(outcomes).containsEntry("127.0.0.2", "new").containsEntry("127.0.0.3", "new");
    assertThat(outcomes).doesNotContainKey("127.0.0.4");

    JsonNode devices = admin.get(BASE + "/devices").json().path("data");
    List<String> names = new ArrayList<>();
    for (JsonNode d : devices) {
      if ("discovery".equals(d.path("source").asString())) {
        names.add(d.path("name").asString());
        assertThat(d.path("port").asInt()).isEqualTo(port);
      }
    }
    assertThat(names).containsExactlyInAnyOrder("sw-disc-2", "sw-disc-3");
    // Polling starts: both become up.
    Awaitility.await()
        .atMost(Duration.ofSeconds(90))
        .pollInterval(Duration.ofSeconds(1))
        .untilAsserted(
            () -> {
              List<String> up = new ArrayList<>();
              admin
                  .get(BASE + "/devices")
                  .json()
                  .path("data")
                  .forEach(
                      d -> {
                        if ("up".equals(d.path("state").asString())) {
                          up.add(d.path("name").asString());
                        }
                      });
              assertThat(up).contains("sw-disc-2", "sw-disc-3");
            });

    JsonNode again = runToEnd();
    assertThat(again.path("found").asInt()).isEqualTo(2);
    assertThat(again.path("new_devices").asInt()).isZero();
    ApiResponse second =
        admin.get(BASE + "/discovery/runs/" + again.path("id").asString() + "/results");
    for (JsonNode row : second.json().path("data")) {
      assertThat(row.path("outcome").asString()).isIn("known", "duplicate");
    }
  }

  @Test
  @Order(1)
  @DisplayName(
      "T-SV-335b range changes and runs are audited (created, updated, run started and finished,"
          + " deleted) without the community")
  void audited() {
    Map<String, Object> change = new LinkedHashMap<>(range);
    change.put("pps", 10);
    ApiResponse updated = admin.put(BASE + "/discovery/ranges/" + rangeId, change);
    assertThat(updated.status()).as(updated.toString()).isEqualTo(200);
    assertThat(updated.json().path("data").path("pps").asInt()).isEqualTo(10);
    assertThat(admin.delete(BASE + "/discovery/ranges/" + rangeId).status()).isEqualTo(204);
    assertThat(admin.get(BASE + "/discovery/ranges/" + rangeId).status()).isEqualTo(404);

    assertThat(AuditLog.rows(env, "NDM_DISCOVERY_RANGE_CREATED")).hasSize(1);
    assertThat(AuditLog.rows(env, "NDM_DISCOVERY_RANGE_UPDATED")).hasSize(1);
    assertThat(AuditLog.rows(env, "NDM_DISCOVERY_RANGE_DELETED")).hasSize(1);
    List<AuditLog.Row> runs = AuditLog.rows(env, "NDM_DISCOVERY_RUN");
    // Two runs: started and finished each.
    assertThat(runs).hasSize(4);
    assertThat(runs).extracting(AuditLog.Row::targetName).containsOnly("it-loopback");
    assertThat(runs.get(1).after()).contains("\"new_devices\": 2").contains("\"found\": 2");
    for (String event :
        List.of(
            "NDM_DISCOVERY_RANGE_CREATED",
            "NDM_DISCOVERY_RANGE_UPDATED",
            "NDM_DISCOVERY_RANGE_DELETED",
            "NDM_DISCOVERY_RUN")) {
      for (AuditLog.Row row : AuditLog.rows(env, event)) {
        assertThat(String.valueOf(row.before()) + row.after() + row.reason())
            .as(event)
            .doesNotContain(community);
      }
    }
  }
}
