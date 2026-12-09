/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.ndm;

import static org.assertj.core.api.Assertions.assertThat;

import io.argos.server.alert.engine.AlertEngine;
import io.argos.server.alert.templates.NetworkTemplates;
import io.argos.server.auth.Role;
import io.argos.server.entity.api.EntityIds;
import io.argos.server.ndm.runner.ItemHealth;
import io.argos.server.ndm.runner.SnmpRunner;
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
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.awaitility.Awaitility;
import org.awaitility.core.ConditionTimeoutException;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestMethodOrder;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.SpringApplication;
import org.springframework.context.ConfigurableApplicationContext;

/**
 * T-SV-339a~b (ADR-0011 C-307, docs/24 sections 6.8, 10 and AS-5) on the real server with
 * PostgreSQL and ClickHouse: the time from a device going down to the FIRING of the recommended
 * {@code ndm_device_down} rule, measured on the server clock, and the NDM self metrics on the
 * management endpoint against the list of 12 §9.4.
 *
 * <p>The server runs on {@link OffsetClock}: the real time plus an offset the test raises to skip
 * the idle wait before each reachability run (the runner, the metric store and the rule cadence all
 * read that clock; requests and timeouts still take their real time). A standing clock does not
 * fit: the transport's per-device request shaping and deadlines read it too.
 */
@Tag("integration")
@Tag("req:C-307")
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class NdmDeviceDownIT {

  static final String BASE = "/api/v1/network";
  static final int REACHABILITY_SECONDS = 15;

  /**
   * The bound of AS-5 ("about 2 minutes": two reachability failures, the 1-minute average and the
   * 1-minute duration of the rule) plus the phases the measurement cannot choose: one metric rule
   * cadence (60 s, AlertEngine.METRIC_QUERY_INTERVAL_MS), the phase of the first failed run within
   * its interval and the evaluation granularity (one reachability interval each).
   */
  static final Duration FIRING_BOUND =
      Duration.ofSeconds(
          120 + AlertEngine.METRIC_QUERY_INTERVAL_MS / 1000 + 2L * REACHABILITY_SECONDS);

  static final OffsetClock CLOCK = new OffsetClock();

  @TempDir static Path dir;

  private static ServerTestEnvironment env;
  private static ArgosTestServer server;
  private static ApiTestClient admin;
  private static FakeSnmpAgent agent;
  private static String metricsToken;
  private static String entity;
  private static UUID deviceId;

  @BeforeAll
  static void start() throws Exception {
    env = ServerTestEnvironment.start();
    Map<String, Object> p = new LinkedHashMap<>();
    p.put("argos.ratelimit.api-per-user-per-second", "100000");
    p.put("argos.ratelimit.api-burst-per-user", "100000");
    p.put("argos.testing.ndm-allow-loopback", "true");
    metricsToken = NdmSelfMetrics.configure(p, Files.createDirectories(dir.resolve("m")));
    server = ArgosTestServer.start(env, p, CLOCK.installer());
    TestUsers.TestUser a = new TestUsers(env).create(Role.ADMIN, o -> o.mustChangePassword(false));
    admin = server.client();
    assertThat(admin.login(a.username(), a.password()).status()).isEqualTo(200);
    String community = NdmItData.secret("comm-");
    agent = NdmItData.agent(community, "down-it");
    String cred = NdmItData.v2cCredential(admin, "down-v2c", community);
    Map<String, Object> b = new LinkedHashMap<>();
    b.put("address", "127.0.0.1");
    b.put("port", agent.port());
    b.put("name", "down-it");
    b.put("credential_id", cred);
    b.put(
        "items",
        Map.of(
            "snmp_reachability",
            Map.of("enabled", true, "interval_seconds", REACHABILITY_SECONDS)));
    ApiResponse r = admin.post("/api/v1/admin/network/devices", b);
    assertThat(r.status()).as(r.toString()).isEqualTo(201);
    entity = r.json().path("data").path("entity_id").asString();
    deviceId = UUID.fromString(r.json().path("data").path("device_id").asString());
    Awaitility.await()
        .atMost(Duration.ofSeconds(90))
        .pollInterval(Duration.ofSeconds(1))
        .until(
            () ->
                "up"
                    .equals(
                        admin
                            .get(BASE + "/devices/" + entity)
                            .json()
                            .path("data")
                            .path("device")
                            .path("state")
                            .asString()));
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
      "T-SV-339a a device that stops answering: the recommended ndm_device_down rule fires about"
          + " 2 minutes later on the server clock (after the device state is down, within AS-5's 2"
          + " minutes plus one rule cadence and two reachability intervals)")
  void downToFiring() throws Exception {
    ApiResponse applied =
        admin.post(
            "/api/v1/admin/network/recommended-rules/apply",
            Map.of("keys", List.of(NetworkTemplates.DEVICE_DOWN)));
    assertThat(applied.status()).as(applied.toString()).isEqualTo(200);
    assertThat(applied.json().path("data").path("created").size()).isEqualTo(1);
    UUID rule = UUID.fromString(applied.json().path("data").path("created").get(0).asString());
    AlertEngine engine = server.bean(AlertEngine.class);
    SnmpRunner runner = server.bean(SnmpRunner.class);
    // The rule evaluates the device as up first (a group with the value 0).
    Awaitility.await()
        .atMost(Duration.ofSeconds(150))
        .pollInterval(Duration.ofSeconds(2))
        .until(
            () -> {
              engine.evaluateNow();
              AlertEngine.MetricRuleStatus s = engine.metricRuleStatus().get(rule);
              return s != null && "ok".equals(s.state()) && s.groups() == 1;
            });
    assertThat(firstFiring(rule)).isNull();

    Instant killed = CLOCK.instant();
    agent.dropAll(true);
    Instant down = null;
    Instant firing = null;
    List<String> steps = new ArrayList<>();
    String ch = Long.toUnsignedString(EntityIds.parse(entity));
    for (int step = 0; step < 40 && firing == null; step++) {
      Instant last = reachabilityRun(runner);
      CLOCK.jumpTo(last.plusSeconds(REACHABILITY_SECONDS - 1));
      Awaitility.await()
          .atMost(Duration.ofSeconds(60))
          .pollInterval(Duration.ofMillis(100))
          .until(() -> reachabilityRun(runner).isAfter(last) && runner.busyWorkers() == 0);
      Instant run = reachabilityRun(runner);
      long slot = run.getEpochSecond() - Math.floorMod(run.getEpochSecond(), REACHABILITY_SECONDS);
      awaitDownPoint(ch, slot, runner);
      if (down == null && "down".equals(runner.state(deviceId).orElse(""))) {
        down = run;
      }
      engine.evaluateNow();
      AlertEngine.MetricRuleStatus s = engine.metricRuleStatus().get(rule);
      firing = firstFiring(rule);
      steps.add(
          Duration.between(killed, run).toSeconds()
              + "s:"
              + runner.state(deviceId).orElse("?")
              + "/"
              + (s == null ? "-" : s.state() + "@" + s.lastEvaluatedAt()));
    }
    assertThat(firing).as("FIRING within the steps %s", steps).isNotNull();
    assertThat(down).as("the device state went down first").isNotNull().isBefore(firing);
    Duration toFiring = Duration.between(killed, firing);
    System.out.printf(
        "[T-SV-339a] device down after %d s, ndm_device_down FIRING after %d s (bound %d s);"
            + " steps %s%n",
        Duration.between(killed, down).toSeconds(),
        toFiring.toSeconds(),
        FIRING_BOUND.toSeconds(),
        steps);
    assertThat(toFiring)
        .as("two failed reachability runs and the rule's 1-minute duration")
        .isGreaterThanOrEqualTo(Duration.ofSeconds(60 + REACHABILITY_SECONDS));
    assertThat(toFiring).isLessThanOrEqualTo(FIRING_BOUND);
  }

  @Test
  @Order(2)
  @DisplayName(
      "T-SV-339b the NDM self metrics on the management endpoint are the list of 12 §9.4: every"
          + " documented name with every documented label value, no other argos_ndm_ name or"
          + " label value, and the live values (the down device in argos_ndm_devices, the item"
          + " durations, the requests that timed out)")
  void selfMetrics() throws Exception {
    Map<String, Map<String, Set<String>>> documented = documented();
    assertThat(documented)
        .as("12 §9.4 names")
        .containsKeys(
            "argos_ndm_devices",
            "argos_ndm_poll_duration_seconds",
            "argos_ndm_poll_lag_seconds",
            "argos_ndm_workers_busy",
            "argos_ndm_requests_total",
            "argos_ndm_varbinds_total",
            "argos_ndm_dropped_total",
            "argos_ndm_utilization_clamped_total",
            "argos_ndm_discovery_probes_total",
            "argos_ndm_traps_total",
            "argos_ndm_trap_queue_depth");
    List<NdmSelfMetrics.Sample> samples = NdmSelfMetrics.scrape(server, metricsToken);

    List<String> missing = new ArrayList<>();
    for (Map.Entry<String, Map<String, Set<String>>> e : documented.entrySet()) {
      for (Map<String, String> combo : combinations(e.getValue())) {
        boolean found = false;
        for (NdmSelfMetrics.Sample s : samples) {
          if ((s.name().equals(e.getKey()) || s.name().equals(e.getKey() + "_count"))
              && matches(s.labels(), combo, e.getValue().keySet())) {
            found = true;
            break;
          }
        }
        if (!found) {
          missing.add(e.getKey() + combo);
        }
      }
    }
    assertThat(missing).as("documented but not exposed").isEmpty();

    List<String> extra = new ArrayList<>();
    for (NdmSelfMetrics.Sample s : samples) {
      if (!s.name().startsWith("argos_ndm_")) {
        continue;
      }
      String base = base(s.name(), documented.keySet());
      if (base == null) {
        extra.add(s.name());
        continue;
      }
      for (Map.Entry<String, Set<String>> label : documented.get(base).entrySet()) {
        String v = s.labels().get(label.getKey());
        if (!label.getValue().isEmpty() && v != null && !label.getValue().contains(v)) {
          extra.add(s.name() + "{" + label.getKey() + "=" + v + "}");
        }
      }
    }
    assertThat(extra).as("exposed but not in 12 §9.4").isEmpty();

    assertThat(NdmSelfMetrics.value(samples, "argos_ndm_devices", Map.of("state", "down")))
        .as("the device of T-SV-339a")
        .isEqualTo(1.0);
    assertThat(NdmSelfMetrics.value(samples, "argos_ndm_devices", Map.of("state", "up"))).isZero();
    assertThat(
            NdmSelfMetrics.value(
                samples,
                "argos_ndm_poll_duration_seconds_count",
                Map.of("item", "snmp_reachability")))
        .isGreaterThanOrEqualTo(5.0);
    assertThat(
            NdmSelfMetrics.value(
                samples, "argos_ndm_requests_total", Map.of("type", "get", "result", "timeout")))
        .as("the reachability GETs of the down device")
        .isGreaterThanOrEqualTo(2.0);
    assertThat(
            NdmSelfMetrics.value(
                samples, "argos_ndm_requests_total", Map.of("type", "get", "result", "ok")))
        .isGreaterThanOrEqualTo(1.0);
    assertThat(NdmSelfMetrics.value(samples, "argos_ndm_varbinds_total", Map.of()))
        .isGreaterThan(0.0);
    System.out.printf(
        "[T-SV-339b] documented names=%d, argos_ndm_ samples=%d%n",
        documented.size(), samples.stream().filter(s -> s.name().startsWith("argos_ndm_")).count());
  }

  // --- helpers ---------------------------------------------------------------------------------

  /** The start of the device's last reachability run on the server clock. */
  private static Instant reachabilityRun(SnmpRunner runner) {
    for (ItemHealth h : runner.health(deviceId)) {
      if ("snmp_reachability".equals(h.item()) && h.lastRunAt() != null) {
        return h.lastRunAt();
      }
    }
    return Instant.EPOCH;
  }

  /**
   * Waits for the {@code snmp_device_down} point of the reachability run in {@code slot} (every run
   * writes one, a failed run too, docs/24 section 5.5); fails with the stored points and the item
   * health when it does not come.
   */
  private static void awaitDownPoint(String ch, long slot, SnmpRunner runner) {
    try {
      Awaitility.await()
          .atMost(Duration.ofSeconds(30))
          .pollInterval(Duration.ofMillis(200))
          .until(
              () ->
                  env.clickHouse(Account.READER)
                          .scalarLong(
                              "SELECT count() FROM argos.metric_point WHERE entity_id = "
                                  + ch
                                  + " AND name = 'snmp_device_down' AND ts = toDateTime("
                                  + slot
                                  + ")")
                      >= 1);
    } catch (ConditionTimeoutException e) {
      List<String> stored = new ArrayList<>();
      for (List<String> r :
          env.clickHouse(Account.READER)
              .rows(
                  "SELECT toUnixTimestamp(ts) AS t, name, value FROM argos.metric_point"
                      + " WHERE entity_id = "
                      + ch
                      + " AND name IN ('snmp_device_down', 'snmp_device_reachable') AND ts >="
                      + " toDateTime("
                      + (slot - 120)
                      + ") ORDER BY t, name")) {
        stored.add(String.join(" ", r));
      }
      String health = "-";
      for (ItemHealth h : runner.health(deviceId)) {
        if ("snmp_reachability".equals(h.item())) {
          health =
              h.status() + "/" + h.reason() + " at " + h.lastRunAt() + " " + h.durationMs() + " ms";
        }
      }
      throw new AssertionError(
          "no snmp_device_down point in the slot "
              + slot
              + " of the last reachability run ("
              + health
              + "); stored since slot - 120 s: "
              + stored,
          e);
    }
  }

  private static @Nullable Instant firstFiring(UUID rule) throws SQLException {
    try (Connection c = env.connect(PgAccount.APP);
        PreparedStatement ps =
            c.prepareStatement(
                "SELECT ts FROM argos.alert_events WHERE rule_id = ? AND to_state = 'FIRING'"
                    + " ORDER BY ts LIMIT 1")) {
      ps.setObject(1, rule);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getObject(1, java.time.OffsetDateTime.class).toInstant() : null;
      }
    }
  }

  private static final Pattern COMMA = Pattern.compile(",");
  private static final Pattern BAR = Pattern.compile("[|]");

  private static final Pattern DOC_METRIC =
      Pattern.compile("`(argos_ndm_[a-z_]+)(?:\\{([^}]*)\\})?`");

  /**
   * The NDM metrics of 12 §9.4 (docs/12-server-design.md): name to label key to its documented
   * values (empty: any value).
   */
  static Map<String, Map<String, Set<String>>> documented() throws Exception {
    Path doc =
        Path.of(System.getProperty("argos.repositoryRoot", "."), "docs", "12-server-design.md");
    Map<String, Map<String, Set<String>>> out = new TreeMap<>();
    Matcher m = DOC_METRIC.matcher(Files.readString(doc));
    while (m.find()) {
      Map<String, Set<String>> labels = out.computeIfAbsent(m.group(1), k -> new TreeMap<>());
      if (m.group(2) == null) {
        continue;
      }
      for (String part : COMMA.split(m.group(2), -1)) {
        String[] kv = part.strip().split("=", 2);
        Set<String> values = labels.computeIfAbsent(kv[0], k -> new LinkedHashSet<>());
        if (kv.length == 2) {
          for (String v : BAR.split(kv[1], -1)) {
            values.add(v.strip());
          }
        }
      }
    }
    return out;
  }

  /** Every combination of the enumerated label values. */
  private static List<Map<String, String>> combinations(Map<String, Set<String>> labels) {
    List<Map<String, String>> out = new ArrayList<>();
    out.add(Map.of());
    for (Map.Entry<String, Set<String>> e : labels.entrySet()) {
      if (e.getValue().isEmpty()) {
        continue;
      }
      List<Map<String, String>> next = new ArrayList<>();
      for (Map<String, String> c : out) {
        for (String v : e.getValue()) {
          Map<String, String> n = new TreeMap<>(c);
          n.put(e.getKey(), v);
          next.add(n);
        }
      }
      out = next;
    }
    return out;
  }

  private static boolean matches(
      Map<String, String> labels, Map<String, String> combo, Set<String> keys) {
    for (String k : keys) {
      if (!labels.containsKey(k)) {
        return false;
      }
    }
    return labels.entrySet().containsAll(combo.entrySet());
  }

  /** The documented name of an exposed sample name (timers add _count, _sum and _max). */
  private static @Nullable String base(String name, Set<String> documented) {
    if (documented.contains(name)) {
      return name;
    }
    for (String suffix : List.of("_count", "_sum", "_max", "_bucket", "_created")) {
      if (name.endsWith(suffix)) {
        String b = name.substring(0, name.length() - suffix.length());
        if (documented.contains(b)) {
          return b;
        }
      }
    }
    return null;
  }

  /**
   * A clock at the real time plus an offset that only grows: time keeps running (request deadlines
   * and shaping work), and {@link #jumpTo} skips idle time.
   */
  static final class OffsetClock extends Clock {
    private final AtomicLong offsetMillis = new AtomicLong();

    /** Moves the clock forward to {@code target} (never back). */
    void jumpTo(Instant target) {
      long ahead = target.toEpochMilli() - millis();
      if (ahead > 0) {
        offsetMillis.addAndGet(ahead);
      }
    }

    /** Registers this clock as the server's {@code Clock} bean. */
    Consumer<SpringApplication> installer() {
      return app ->
          app.addInitializers(
              (ConfigurableApplicationContext context) ->
                  context.getBeanFactory().registerSingleton("testClock", this));
    }

    @Override
    public long millis() {
      return System.currentTimeMillis() + offsetMillis.get();
    }

    @Override
    public Instant instant() {
      return Instant.ofEpochMilli(millis());
    }

    @Override
    public ZoneId getZone() {
      return ZoneOffset.UTC;
    }

    @Override
    public Clock withZone(ZoneId zone) {
      return this;
    }
  }
}
