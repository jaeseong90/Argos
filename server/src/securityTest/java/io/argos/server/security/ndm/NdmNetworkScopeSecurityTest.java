/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.security.ndm;

import static io.argos.server.security.ndm.NdmSecuritySupport.ADMIN;
import static io.argos.server.security.ndm.NdmSecuritySupport.credential;
import static io.argos.server.security.ndm.NdmSecuritySupport.detail;
import static io.argos.server.security.ndm.NdmSecuritySupport.device;
import static io.argos.server.security.ndm.NdmSecuritySupport.login;
import static io.argos.server.security.ndm.NdmSecuritySupport.loopback;
import static io.argos.server.security.ndm.NdmSecuritySupport.secret;
import static io.argos.server.security.ndm.NdmSecuritySupport.serverProperties;
import static io.argos.server.security.ndm.NdmSecuritySupport.test;
import static io.argos.server.security.ndm.NdmSecuritySupport.v2c;
import static org.assertj.core.api.Assertions.assertThat;

import io.argos.server.auth.Role;
import io.argos.server.security.SecuritySuiteAccess;
import io.argos.server.security.ndm.NdmSecuritySupport.Interceptor;
import io.argos.server.testing.ServerTestEnvironment;
import io.argos.server.testing.auth.ApiResponse;
import io.argos.server.testing.auth.ApiTestClient;
import io.argos.server.testing.auth.ArgosTestServer;
import io.argos.server.testing.auth.AuditLog;
import io.argos.server.testing.snmp.FakeSnmpAgent;
import java.io.UncheckedIOException;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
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
 * T-SEC-117a~d: the network scope of NDM (SEC-122, docs/24 sections 1, 3.5 and 7, ADR-0011 C-307)
 * on real servers with real login sessions: forbidden addresses (loopback without the development
 * key, unspecified, link-local, multicast, broadcast, reserved, anything but an IP literal) are
 * refused as 400 {@code invalid_request} {@code address_blocked_*}/{@code not_an_ip_literal} by the
 * device API, CSV import, connection test and discovery ranges, and nothing reaches the loopback
 * port behind them; discovery ranges keep their limits (IPv4, /20, 50 ranges, 65,536 addresses,
 * 1,000 excludes, public ranges confirmed, 1 to 500 pps, one run at a time); a run against 29
 * loopback agents probes at most the configured rate × 1.1 and never the excluded, network,
 * broadcast or out-of-range addresses; changes of devices, credentials, ranges, runs, trap settings
 * and profiles are audited without secrets. Only 127.0.0.0/8 is ever sent to.
 */
@Tag("req:SEC-122")
@Tag("req:C-307")
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class NdmNetworkScopeSecurityTest {

  private static final List<String> SECRETS = new ArrayList<>();
  private static final List<String> DEVICES = new ArrayList<>();
  private static final List<String> CREDENTIALS = new ArrayList<>();
  private static final List<String> RANGES = new ArrayList<>();

  private static ServerTestEnvironment env;

  /** Without the development key and without polling (refusals only). */
  private static ArgosTestServer strict;

  /** With the development key: loopback devices and ranges. */
  private static ArgosTestServer dev;

  private static ApiTestClient strictAdmin;
  private static ApiTestClient admin;
  private static Instant started;

  @BeforeAll
  static void start() {
    started = Instant.now().minusSeconds(1);
    env = SecuritySuiteAccess.environment();
    Map<String, Object> p = serverProperties(false);
    p.put("argos.ndm.enabled", "false");
    strict = ArgosTestServer.start(env, p);
    dev = ArgosTestServer.start(env, serverProperties(true));
    strictAdmin = login(env, strict, Role.ADMIN);
    admin = login(env, dev, Role.ADMIN);
  }

  @AfterAll
  static void stop() {
    try {
      if (admin != null) {
        for (String id : RANGES) {
          admin.delete(ADMIN + "/discovery/ranges/" + id);
        }
        for (String id : DEVICES) {
          admin.delete(ADMIN + "/devices/" + id);
        }
        for (String id : CREDENTIALS) {
          admin.delete(ADMIN + "/credentials/" + id);
        }
      }
    } finally {
      try {
        if (dev != null) {
          dev.close();
        }
      } finally {
        if (strict != null) {
          strict.close();
        }
      }
    }
    String log = NdmSecuritySupport.serverLog();
    for (String s : SECRETS) {
      assertThat(log).as("server log").doesNotContain(s);
    }
  }

  /** Forbidden device addresses and the reason the API gives (null: not an IP literal). */
  private static final Map<String, String> FORBIDDEN = forbidden();

  private static Map<String, String> forbidden() {
    Map<String, String> m = new LinkedHashMap<>();
    m.put("127.0.0.1", "loopback");
    m.put("127.255.255.254", "loopback");
    m.put("::1", "loopback");
    m.put("::ffff:127.0.0.1", "loopback");
    m.put("0.0.0.0", "reserved");
    m.put("::", "reserved");
    m.put("169.254.10.1", "reserved");
    m.put("fe80::1", "reserved");
    m.put("240.0.0.1", "reserved");
    m.put("224.0.0.9", "multicast");
    m.put("239.255.255.250", "multicast");
    m.put("ff02::1", "multicast");
    m.put("255.255.255.255", "broadcast");
    m.put("localhost", null);
    m.put("printer.example", null);
    m.put("2130706433", null);
    m.put("0x7f000001", null);
    m.put("127.1", null);
    m.put("0177.0.0.1", null);
    m.put("fe80::1%1", null);
    return m;
  }

  private static void refusedAddress(String address, String kind, String reason) {
    if (kind == null) {
      assertThat(reason).as(address).isEqualTo("not_an_ip_literal");
    } else if (address.startsWith("::ffff:")) {
      // IPv4-mapped: read as IPv4 (loopback); a stricter literal check is also a refusal.
      assertThat(reason).as(address).isIn("address_blocked_" + kind, "not_an_ip_literal");
    } else {
      assertThat(reason).as(address).isEqualTo("address_blocked_" + kind);
    }
  }

  private static Map<String, Object> range(String name, List<String> cidrs) {
    Map<String, Object> b = new LinkedHashMap<>();
    b.put("name", name);
    b.put("cidrs", cidrs);
    b.put("auto_monitor", false);
    b.put("enabled", false);
    return b;
  }

  private static void refusedRange(Map<String, Object> body, String field, String reason) {
    ApiResponse r = admin.post(ADMIN + "/discovery/ranges", body);
    assertThat(r.status()).as(field + " " + reason + ": " + r).isEqualTo(400);
    assertThat(r.errorCode()).hasValue("invalid_request");
    assertThat(detail(r, field)).as(r.body()).isEqualTo(reason);
  }

  private static String acceptedRange(Map<String, Object> body) {
    ApiResponse r = admin.post(ADMIN + "/discovery/ranges", body);
    assertThat(r.status()).as(r.toString()).isEqualTo(201);
    String id = r.json().path("data").path("id").asString();
    RANGES.add(id);
    return id;
  }

  private static void deleteRange(String id) {
    ApiResponse r = admin.delete(ADMIN + "/discovery/ranges/" + id);
    assertThat(r.status()).as(r.toString()).isEqualTo(204);
    RANGES.remove(id);
  }

  private static List<String> slash24s(int count) {
    List<String> out = new ArrayList<>();
    for (int i = 0; i < count; i++) {
      out.add("10.200." + i + ".0/24");
    }
    return out;
  }

  @Test
  @Order(1)
  @DisplayName(
      "T-SEC-117a forbidden addresses are refused (400 invalid_request address_blocked_* or"
          + " not_an_ip_literal) by device create and update, CSV import, connection test and"
          + " discovery ranges; nothing reaches the loopback port behind them")
  void forbiddenAddresses() throws InterruptedException {
    try (Interceptor port = new Interceptor(loopback(1));
        Interceptor base = new Interceptor(loopback(9))) {
      // Create and update.
      for (Map.Entry<String, String> e : FORBIDDEN.entrySet()) {
        ApiResponse r =
            strictAdmin.post(ADMIN + "/devices", device(e.getKey(), port.port(), "sec-117a", null));
        assertThat(r.status()).as(e.getKey() + ": " + r).isEqualTo(400);
        assertThat(r.errorCode()).hasValue("invalid_request");
        refusedAddress(e.getKey(), e.getValue(), detail(r, "address"));
      }
      // A device to update: stored through the development server on a loopback address no
      // credential covers (nothing is sent to it either).
      ApiResponse stored =
          admin.post(
              ADMIN + "/devices", device(base.address(), base.port(), "sec-117a-base", null));
      assertThat(stored.status()).as(stored.toString()).isEqualTo(201);
      String id = stored.json().path("data").path("device_id").asString();
      DEVICES.add(id);
      for (Map.Entry<String, String> e : FORBIDDEN.entrySet()) {
        Map<String, Object> change = new LinkedHashMap<>();
        change.put("address", e.getKey());
        ApiResponse r = strictAdmin.put(ADMIN + "/devices/" + id, change);
        assertThat(r.status()).as("update " + e.getKey() + ": " + r).isEqualTo(400);
        refusedAddress(e.getKey(), e.getValue(), detail(r, "address"));
      }
      assertThat(admin.get(ADMIN + "/devices/" + id).json().path("data").path("address").asString())
          .isEqualTo(base.address());

      // CSV import: every row refused, nothing created.
      StringBuilder csv = new StringBuilder("address,port,name\n");
      List<String> order = new ArrayList<>(FORBIDDEN.keySet());
      order.removeIf(a -> a.contains(","));
      for (String a : order) {
        csv.append(a).append(',').append(port.port()).append(",sec-117a-csv\n");
      }
      ApiResponse imported =
          strictAdmin.post(ADMIN + "/devices/import", Map.of("csv", csv.toString()));
      assertThat(imported.status()).as(imported.toString()).isEqualTo(200);
      JsonNode result = imported.json().path("data");
      assertThat(result.path("created").asInt()).isZero();
      for (int i = 0; i < order.size(); i++) {
        String reason = result.path("refused").path(String.valueOf(i + 1)).asString();
        refusedAddress(order.get(i), FORBIDDEN.get(order.get(i)), reason);
      }

      // Connection test: the address step fails and nothing else runs. Only vectors that stay on
      // this machine even if a check failed (loopback, unspecified, no literal).
      ApiTestClient tester = login(env, strict, Role.ADMIN);
      for (String a :
          List.of("127.0.0.1", "::1", "::ffff:127.0.0.1", "0.0.0.0", "::", "localhost", "127.1")) {
        ApiResponse r = tester.post(ADMIN + "/devices/test", test(a, port.port(), null));
        assertThat(r.status()).as(a + ": " + r).isEqualTo(200);
        JsonNode steps = r.json().path("data").path("steps");
        assertThat(r.json().path("data").path("ok").asBoolean()).isFalse();
        assertThat(steps.size()).as(a + ": " + r.body()).isEqualTo(1);
        assertThat(steps.get(0).path("step").asString()).isEqualTo("address");
        assertThat(steps.get(0).path("reason").asString()).isEqualTo("address_blocked");
      }

      // Discovery ranges.
      for (String cidr :
          List.of(
              "127.0.0.0/24",
              "0.0.0.0/24",
              "169.254.1.0/24",
              "224.0.0.0/24",
              "239.255.255.0/24",
              "240.0.0.0/24",
              "255.255.255.0/24")) {
        ApiResponse r =
            strictAdmin.post(ADMIN + "/discovery/ranges", range("sec-117a", List.of(cidr)));
        assertThat(r.status()).as(cidr + ": " + r).isEqualTo(400);
        assertThat(detail(r, "cidrs")).as(cidr).isEqualTo("address_blocked");
      }
      Map<String, Object> inExclude = range("sec-117a", List.of("10.201.0.0/24"));
      inExclude.put("excludes", List.of("printer.example"));
      ApiResponse r = strictAdmin.post(ADMIN + "/discovery/ranges", inExclude);
      assertThat(r.status()).isEqualTo(400);
      assertThat(detail(r, "excludes")).isEqualTo("not_a_cidr");

      // A device at the base address with no credential in scope: the development server does
      // not send to it either. Give its runner two reachability intervals.
      Thread.sleep(22_000);
      assertThat(port.received()).as("datagrams to the refused loopback port").isZero();
      assertThat(base.received()).as("datagrams to a device without a credential").isZero();
      assertThat(admin.delete(ADMIN + "/devices/" + id).status()).isEqualTo(204);
      DEVICES.remove(id);
    }
  }

  @Test
  @Order(2)
  @DisplayName(
      "T-SEC-117b discovery range limits: IPv4 only, /20 or narrower, at most 50 ranges and 65,536"
          + " addresses, at most 1,000 excludes, public ranges only when confirmed, 1 to 500 pps,"
          + " ports 1 to 65535, at most 5 credentials")
  void rangeLimits() {
    String name = "sec-117b-" + UUID.randomUUID().toString().substring(0, 8);
    refusedRange(range(name, List.of("10.1.0.0/19")), "cidrs", "prefix_at_least_20");
    refusedRange(range(name, slash24s(51)), "cidrs", "max_50");
    deleteRange(acceptedRange(range(name, slash24s(50))));
    List<String> seventeen = new ArrayList<>();
    for (int i = 0; i < 17; i++) {
      seventeen.add("10." + (100 + i) + ".0.0/20");
    }
    refusedRange(range(name, seventeen), "cidrs", "max_addresses_65536");
    deleteRange(acceptedRange(range(name, seventeen.subList(0, 16))));
    List<String> excludes = new ArrayList<>();
    for (int i = 0; i < 1001; i++) {
      excludes.add("10.1." + (i / 250) + "." + (i % 250 + 1));
    }
    Map<String, Object> tooMany = range(name, List.of("10.1.0.0/20"));
    tooMany.put("excludes", excludes);
    refusedRange(tooMany, "excludes", "max_1000");
    Map<String, Object> enough = range(name, List.of("10.1.0.0/20"));
    enough.put("excludes", excludes.subList(0, 1000));
    deleteRange(acceptedRange(enough));
    refusedRange(range(name, List.of("fd00::/120")), "cidrs", "ipv4_only");
    refusedRange(range(name, List.of("203.0.113.0/24")), "cidrs", "public_needs_confirmation");
    Map<String, Object> confirmed = range(name, List.of("203.0.113.0/24"));
    confirmed.put("public_ranges", true);
    deleteRange(acceptedRange(confirmed));
    for (int pps : new int[] {0, -1, 501}) {
      Map<String, Object> b = range(name, List.of("10.1.0.0/24"));
      b.put("pps", pps);
      refusedRange(b, "pps", "range");
    }
    for (int port : new int[] {0, 65_536}) {
      Map<String, Object> b = range(name, List.of("10.1.0.0/24"));
      b.put("port", port);
      refusedRange(b, "port", "range");
    }
    Map<String, Object> creds = range(name, List.of("10.1.0.0/24"));
    List<String> six = new ArrayList<>();
    for (int i = 0; i < 6; i++) {
      six.add(UUID.randomUUID().toString());
    }
    creds.put("credential_ids", six);
    refusedRange(creds, "credential_ids", "max_5");
    Map<String, Object> fastest = range(name, List.of("10.1.0.0/24"));
    fastest.put("pps", 500);
    String id = acceptedRange(fastest);
    JsonNode stored = admin.get(ADMIN + "/discovery/ranges/" + id).json().path("data");
    assertThat(stored.path("pps").asInt()).isEqualTo(500);
    Map<String, Object> defaults = range(name + "-d", List.of("10.1.0.0/24"));
    String d = acceptedRange(defaults);
    assertThat(admin.get(ADMIN + "/discovery/ranges/" + d).json().path("data").path("pps").asInt())
        .as("default rate")
        .isEqualTo(50);
    deleteRange(id);
    deleteRange(d);
  }

  @Test
  @Order(3)
  @DisplayName(
      "T-SEC-117c a discovery run against 29 loopback agents probes at most pps x 1.1 (10 and 50"
          + " pps), one run at a time, never the excluded, network, broadcast or out-of-range"
          + " addresses")
  void measuredRate() throws Exception {
    String community = secret("comm-117c-");
    SECRETS.add(community);
    Agents agents = Agents.start(community);
    try {
      String cred =
          credential(
              admin, v2c("sec-117c-" + UUID.randomUUID(), community, List.of("127.0.0.0/26")));
      CREDENTIALS.add(cred);
      Map<String, Object> body = range("sec-117c-" + UUID.randomUUID(), List.of("127.0.0.0/27"));
      body.put("excludes", List.of("127.0.0.5"));
      body.put("pps", 10);
      body.put("port", agents.port);
      body.put("credential_ids", List.of(cred));
      ApiResponse created = admin.post(ADMIN + "/discovery/ranges", body);
      assertThat(created.status()).as(created.toString()).isEqualTo(201);
      String id = created.json().path("data").path("id").asString();
      RANGES.add(id);
      assertThat(created.json().path("data").path("addresses").asLong()).isEqualTo(29);

      for (int pps : new int[] {10, 50}) {
        body.put("pps", pps);
        ApiResponse changed = admin.put(ADMIN + "/discovery/ranges/" + id, body);
        assertThat(changed.status()).as(changed.toString()).isEqualTo(200);
        agents.reset();
        Sampler sampler = new Sampler(agents.list);
        sampler.start();
        JsonNode run;
        try {
          ApiResponse r = admin.post(ADMIN + "/discovery/ranges/" + id + "/run", Map.of());
          assertThat(r.status()).as(r.toString()).isEqualTo(202);
          String runId = r.json().path("data").path("id").asString();
          ApiResponse second = admin.post(ADMIN + "/discovery/ranges/" + id + "/run", Map.of());
          assertThat(second.status()).as("one run at a time: " + second).isEqualTo(409);
          assertThat(second.errorCode()).hasValue("invalid_state");
          Awaitility.await()
              .atMost(Duration.ofSeconds(60))
              .pollInterval(Duration.ofMillis(250))
              .until(
                  () ->
                      !"running"
                          .equals(
                              admin
                                  .get(ADMIN + "/discovery/ranges/" + id + "/runs")
                                  .json()
                                  .path("data")
                                  .path(0)
                                  .path("status")
                                  .asString()));
          run = admin.get(ADMIN + "/discovery/ranges/" + id + "/runs").json().path("data").path(0);
          assertThat(run.path("id").asString()).isEqualTo(runId);
        } finally {
          sampler.stop();
        }
        assertThat(run.path("status").asString()).as(run.toString()).isEqualTo("done");
        assertThat(run.path("probed").asInt()).isEqualTo(29);
        assertThat(run.path("found").asInt()).isEqualTo(29);
        assertThat(run.path("new_devices").asInt()).as("auto_monitor off").isZero();
        // One probe per address (docs/24 section 7): the GET of sysObjectID, sysName and sysDescr,
        // and for a v2c answer the ENTITY-MIB serial read of the duplicate rule (one GETBULK).
        assertThat(agents.requests()).as("two requests per answering address").isEqualTo(58);
        for (FakeSnmpAgent agent : agents.list) {
          assertThat(agent.pduCounts())
              .as("the probe of %s", agent.address().getHostAddress())
              .containsEntry("get", 1)
              .containsEntry("getbulk", 1)
              .containsEntry("getnext", 0)
              .containsEntry("set", 0);
        }

        long[] times = sampler.firstSeen();
        assertThat(times).as("every agent was probed").doesNotContain(0L);
        Arrays.sort(times);
        double seconds = (times[times.length - 1] - times[0]) / 1e9;
        double rate = (times.length - 1) / seconds;
        int window = 0;
        for (int i = 0, j = 0; i < times.length; i++) {
          while (j < times.length && times[j] < times[i] + 1_000_000_000L) {
            j++;
          }
          window = Math.max(window, j - i);
        }
        System.out.printf(
            "[t-sec-117c] pps=%d measured=%.2f max-in-1s=%d span=%.3fs%n",
            pps, rate, window, seconds);
        assertThat(rate).as("measured probes per second").isLessThanOrEqualTo(pps * 1.1);
        assertThat(window)
            .as("probes in any 1-second window")
            .isLessThanOrEqualTo((int) Math.floor(pps * 1.1));

        Set<String> probed = new HashSet<>();
        for (JsonNode row :
            admin
                .get(ADMIN + "/discovery/runs/" + run.path("id").asString() + "/results")
                .json()
                .path("data")) {
          probed.add(row.path("address").asString());
        }
        assertThat(probed).hasSize(29).doesNotContain("127.0.0.0", "127.0.0.5", "127.0.0.31");
      }
      assertThat(agents.excluded.received()).as("the excluded address").isZero();
      assertThat(agents.broadcast.received()).as("the range's broadcast address").isZero();
      assertThat(agents.outside.received()).as("an address outside the range").isZero();
      if (agents.network != null) {
        assertThat(agents.network.received()).as("the range's network address").isZero();
      }
      deleteRange(id);
    } finally {
      agents.close();
    }
  }

  @Test
  @Order(4)
  @DisplayName(
      "T-SEC-117d changes of devices, credentials, discovery ranges, runs, trap settings and"
          + " profiles are audited with the administrator and without secrets")
  void audited() throws Exception {
    String community = secret("comm-117d-");
    SECRETS.add(community);
    String credName = "sec-117d-" + UUID.randomUUID().toString().substring(0, 8);
    String cred = credential(admin, v2c(credName, community, List.of("127.0.0.10/32")));
    Map<String, Object> rename = new LinkedHashMap<>();
    rename.put("name", credName + "-r");
    rename.put("version", "v2c");
    rename.put("scope", List.of("127.0.0.10/32"));
    assertThat(admin.put(ADMIN + "/credentials/" + cred, rename).status()).isEqualTo(200);

    ApiResponse created =
        admin.post(ADMIN + "/devices", device("127.0.0.10", 16_161, "sec-117d", cred));
    assertThat(created.status()).as(created.toString()).isEqualTo(201);
    String deviceId = created.json().path("data").path("device_id").asString();
    Map<String, Object> change = device("127.0.0.10", 16_161, "sec-117d-renamed", cred);
    assertThat(admin.put(ADMIN + "/devices/" + deviceId, change).status()).isEqualTo(200);
    assertThat(admin.delete(ADMIN + "/devices/" + deviceId).status()).isEqualTo(204);
    assertThat(admin.delete(ADMIN + "/credentials/" + cred).status()).isEqualTo(204);

    String rangeName = "sec-117d-" + UUID.randomUUID().toString().substring(0, 8);
    String range = acceptedRange(range(rangeName, List.of("10.202.0.0/24")));
    Map<String, Object> slower = range(rangeName, List.of("10.202.0.0/24"));
    slower.put("pps", 5);
    assertThat(admin.put(ADMIN + "/discovery/ranges/" + range, slower).status()).isEqualTo(200);
    deleteRange(range);

    JsonNode settings = admin.get(ADMIN + "/traps/settings").json().path("data");
    int retention = settings.path("retention_days").asInt();
    int other = retention == 31 ? 32 : 31;
    try {
      ApiResponse r = admin.put(ADMIN + "/traps/settings", Map.of("retention_days", other));
      assertThat(r.status()).as(r.toString()).isEqualTo(200);
    } finally {
      assertThat(admin.put(ADMIN + "/traps/settings", Map.of("retention_days", retention)).status())
          .isEqualTo(200);
    }
    assertThat(admin.post(ADMIN + "/profiles/reload", Map.of()).status()).isEqualTo(200);

    List<AuditLog.Row> rows =
        AuditLog.all(env).stream()
            .filter(r -> r.ts().isAfter(started) && r.action().startsWith("NDM_"))
            .toList();
    for (String event :
        List.of(
            "NDM_DEVICE_CREATED",
            "NDM_DEVICE_UPDATED",
            "NDM_DEVICE_DELETED",
            "NDM_DEVICE_IMPORTED",
            "NDM_DEVICE_TESTED",
            "NDM_CREDENTIAL_CREATED",
            "NDM_CREDENTIAL_UPDATED",
            "NDM_CREDENTIAL_DELETED",
            "NDM_DISCOVERY_RANGE_CREATED",
            "NDM_DISCOVERY_RANGE_UPDATED",
            "NDM_DISCOVERY_RANGE_DELETED",
            "NDM_DISCOVERY_RUN",
            "NDM_TRAP_SETTINGS_CHANGED",
            "NDM_PROFILE_RELOADED")) {
      List<AuditLog.Row> of = rows.stream().filter(r -> event.equals(r.action())).toList();
      assertThat(of).as(event).isNotEmpty();
      for (AuditLog.Row r : of) {
        assertThat(r.actorType()).as(event).isEqualTo("user");
        assertThat(r.actorName()).as(event).isNotBlank();
        for (String s : SECRETS) {
          assertThat(r.toString()).as(event).doesNotContain(s);
        }
      }
    }
    assertThat(rows)
        .filteredOn(r -> "NDM_CREDENTIAL_CREATED".equals(r.action()))
        .extracting(AuditLog.Row::targetName)
        .contains(credName);
    assertThat(rows)
        .filteredOn(r -> "NDM_DISCOVERY_RANGE_UPDATED".equals(r.action()))
        .extracting(AuditLog.Row::targetName)
        .contains(rangeName);
    List<AuditLog.Row> runs =
        rows.stream().filter(r -> "NDM_DISCOVERY_RUN".equals(r.action())).toList();
    assertThat(runs).extracting(AuditLog.Row::reason).contains("started", "finished");
    List<AuditLog.Row> trapSettings =
        rows.stream().filter(r -> "NDM_TRAP_SETTINGS_CHANGED".equals(r.action())).toList();
    assertThat(trapSettings).hasSizeGreaterThanOrEqualTo(2);
    assertThat(trapSettings.get(0).before()).contains("\"retention_days\": " + retention);
    assertThat(trapSettings.get(0).after()).contains("\"retention_days\": " + other);
  }

  /** In-JVM agents on 127.0.0.1 to .30 but .5 at one port; interceptors at .0, .5, .31, .40. */
  private static final class Agents implements AutoCloseable {
    final List<FakeSnmpAgent> list = new ArrayList<>();
    int port;
    Interceptor excluded;
    Interceptor broadcast;
    Interceptor outside;
    Interceptor network;

    static Agents start(String community) {
      Agents a = new Agents();
      RuntimeException last = null;
      for (int attempt = 0; attempt < 10 && a.list.isEmpty(); attempt++) {
        int candidate = 20_000 + NdmSecuritySupport.RANDOM.nextInt(30_000);
        List<FakeSnmpAgent> started = new ArrayList<>();
        List<Interceptor> traps = new ArrayList<>();
        try {
          for (int host = 1; host <= 30; host++) {
            if (host == 5) {
              continue;
            }
            started.add(
                FakeSnmpAgent.builder()
                    .bind(loopback(host), candidate)
                    .community(community)
                    .records(NdmSecuritySupport.plainSwitch("sw-117c-" + host))
                    .liveSysUpTime()
                    .start());
          }
          traps.add(new Interceptor(loopback(5), candidate));
          traps.add(new Interceptor(loopback(31), candidate));
          traps.add(new Interceptor(loopback(40), candidate));
          a.list.addAll(started);
          a.excluded = traps.get(0);
          a.broadcast = traps.get(1);
          a.outside = traps.get(2);
          a.port = candidate;
        } catch (UncheckedIOException e) {
          started.forEach(FakeSnmpAgent::close);
          traps.forEach(Interceptor::close);
          last = e;
        }
      }
      assertThat(a.list).as("agents on 127.0.0.1 to .30: %s", String.valueOf(last)).hasSize(29);
      try {
        a.network = new Interceptor(loopback(0), a.port);
      } catch (UncheckedIOException e) {
        a.network = null; // some systems do not bind 127.0.0.0
      }
      return a;
    }

    void reset() {
      list.forEach(FakeSnmpAgent::resetCounters);
    }

    int requests() {
      return list.stream().mapToInt(FakeSnmpAgent::requests).sum();
    }

    @Override
    public void close() {
      list.forEach(FakeSnmpAgent::close);
      for (Interceptor i : Arrays.asList(excluded, broadcast, outside, network)) {
        if (i != null) {
          i.close();
        }
      }
    }
  }

  /** Records when each agent saw its first request (a spinning thread: timer-independent). */
  private static final class Sampler {
    private final List<FakeSnmpAgent> agents;
    private final long[] first;
    private final AtomicBoolean running = new AtomicBoolean(true);
    private final Thread thread;

    Sampler(List<FakeSnmpAgent> agents) {
      this.agents = agents;
      this.first = new long[agents.size()];
      this.thread = new Thread(this::run, "ndm-sec-117c-sampler");
      thread.setDaemon(true);
    }

    void start() {
      thread.start();
    }

    private void run() {
      while (running.get()) {
        long now = System.nanoTime();
        for (int i = 0; i < first.length; i++) {
          if (first[i] == 0 && agents.get(i).requests() > 0) {
            first[i] = now;
          }
        }
        Thread.onSpinWait();
      }
    }

    void stop() throws InterruptedException {
      running.set(false);
      thread.join(5_000);
    }

    long[] firstSeen() {
      return first.clone();
    }
  }
}
