/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.ndm;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.within;

import io.argos.server.auth.Role;
import io.argos.server.entity.api.EntityIds;
import io.argos.server.integrations.spi.snmp.Oid;
import io.argos.server.integrations.spi.snmp.SnmpValue;
import io.argos.server.testing.ServerTestEnvironment;
import io.argos.server.testing.ServerTestEnvironment.PgAccount;
import io.argos.server.testing.auth.ApiResponse;
import io.argos.server.testing.auth.ApiTestClient;
import io.argos.server.testing.auth.ArgosTestServer;
import io.argos.server.testing.auth.TestUsers;
import io.argos.server.testing.snmp.FakeSnmpAgent;
import io.argos.server.testing.snmp.Snmprec;
import io.argos.storage.clickhouse.Account;
import io.micrometer.core.instrument.FunctionCounter;
import io.micrometer.core.instrument.MeterRegistry;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.SortedMap;
import java.util.TreeMap;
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
 * T-SV-314a~d: interfaces end to end (ADR-0011 C-307, docs/24 sections 5.6, 6.2, 6.3) on the real
 * server with PostgreSQL and ClickHouse. Five in-JVM fake agents on loopback serve the committed
 * synthetic recording {@code test/ndm/recordings/if-mib.snmprec} (self-generated, no device data);
 * a driver thread replays traffic on it by moving the octet and unicast packet counters of eth0 and
 * eth1 at fixed rates from the recorded values, so every stored rate has a known expected value.
 * Devices: a 15 s device (ifAlias with personal data), a 60 s device, a device without the 64-bit
 * columns whose 32-bit counter wraps, a device that reboots and a device whose interfaces are
 * renumbered.
 */
@Tag("integration")
@Tag("req:C-307")
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class InterfacesIT {

  static final String BASE = "/api/v1/network";
  static final long TWO_32 = 1L << 32;
  static final long MASK_32 = TWO_32 - 1;

  /** The relative tolerance of a stored rate (driver tick 20 ms over intervals of 15 s or more). */
  static final double TOLERANCE = 0.03;

  static final String IF_ENTRY = "1.3.6.1.2.1.2.2.1";
  static final String IFX_ENTRY = "1.3.6.1.2.1.31.1.1.1";
  static final String IF_INDEX = IF_ENTRY + ".1";
  static final String IN_OCTETS = IF_ENTRY + ".10";
  static final String IN_UCAST = IF_ENTRY + ".11";
  static final String OUT_OCTETS = IF_ENTRY + ".16";
  static final String OUT_UCAST = IF_ENTRY + ".17";
  static final String HC_IN_OCTETS = IFX_ENTRY + ".6";
  static final String HC_IN_UCAST = IFX_ENTRY + ".7";
  static final String HC_OUT_OCTETS = IFX_ENTRY + ".10";
  static final String HC_OUT_UCAST = IFX_ENTRY + ".11";
  static final String IF_ALIAS = IFX_ENTRY + ".18";
  static final Oid IF_TABLE_LAST_CHANGE = Oid.parse("1.3.6.1.2.1.31.1.5.0");

  /** Personal data in an ifAlias: masked by default (docs/24 section 14). */
  static final String EMAIL = "kim.cs@example.com";

  static final String PHONE = "010-9876-5432";

  /** Octets per second {in, out} of eth0 (ifIndex 1) and eth1 (ifIndex 2). */
  static final long[] ETH0 = {12_500_000L, 3_750_000L};

  static final long[] ETH1 = {2_500_000L, 1_250_000L};

  /** eth0 of the wrapping device: 400 Mbit/s in, so the 32-bit counter wraps every 86 s. */
  static final long[] ETH0_WRAP = {50_000_000L, 25_000_000L};

  /** The 19 series of one monitored interface (11 core + 8 extended, docs/24 section 6.2). */
  static final Set<String> SERIES_19 =
      Set.of(
          "snmp_if_speed_bits_per_second",
          "snmp_if_bits_per_second/in",
          "snmp_if_bits_per_second/out",
          "snmp_if_utilization_percent/in",
          "snmp_if_utilization_percent/out",
          "snmp_if_errors/in",
          "snmp_if_errors/out",
          "snmp_if_discards/in",
          "snmp_if_discards/out",
          "snmp_if_status",
          "snmp_if_link_down",
          "snmp_if_packets_per_second/in",
          "snmp_if_packets_per_second/out",
          "snmp_if_error_percent/in",
          "snmp_if_error_percent/out",
          "snmp_if_discard_percent/in",
          "snmp_if_discard_percent/out",
          "snmp_if_flaps",
          "snmp_if_speed_degraded");

  private static ServerTestEnvironment env;
  private static ArgosTestServer server;
  private static ApiTestClient admin;
  private static ScheduledExecutorService ticker;
  private static final List<Dev> DEVICES = new ArrayList<>();
  private static Dev rec15;
  private static Dev rec60;
  private static Dev wrap;
  private static Dev reboot;
  private static Dev renumber;

  @BeforeAll
  static void start() throws Exception {
    env = ServerTestEnvironment.start();
    Map<String, Object> p = new LinkedHashMap<>();
    p.put("argos.ratelimit.api-per-user-per-second", "100000");
    p.put("argos.ratelimit.api-burst-per-user", "100000");
    p.put("argos.testing.ndm-allow-loopback", "true");
    server = ArgosTestServer.start(env, p);
    TestUsers.TestUser a = new TestUsers(env).create(Role.ADMIN, o -> o.mustChangePassword(false));
    admin = server.client();
    assertThat(admin.login(a.username(), a.password()).status()).isEqualTo(200);

    String community = NdmItData.secret("comm-");
    String cred = NdmItData.v2cCredential(admin, "if-v2c", community);
    SortedMap<Oid, SnmpValue> recording =
        Snmprec.read(
            Path.of(
                System.getProperty("argos.repositoryRoot", "."),
                "test",
                "ndm",
                "recordings",
                "if-mib.snmprec"));

    SortedMap<Oid, SnmpValue> withAlias = new TreeMap<>(recording);
    withAlias.put(
        Oid.parse(IF_ALIAS + ".2"),
        SnmpValue.text("Server rack A7, owner " + EMAIL + ", call " + PHONE));
    rec15 = new Dev("if-rec-15", agent(community, withAlias), true, ETH0, 15);
    rec60 = new Dev("if-rec-60", agent(community, recording), true, ETH0, 60);
    SortedMap<Oid, SnmpValue> low = new TreeMap<>();
    for (Map.Entry<Oid, SnmpValue> e : recording.entrySet()) {
      if (!hcColumn(e.getKey())) {
        low.put(e.getKey(), e.getValue());
      }
    }
    wrap = new Dev("if-wrap-32", agent(community, low), false, ETH0_WRAP, 15);
    // The 32-bit in-octets of eth0 start 40 s of traffic below the wrap.
    wrap.bases.put(IN_OCTETS + ".1", TWO_32 - ETH0_WRAP[0] * 40);
    reboot = new Dev("if-reboot", agent(community, recording), true, ETH0, 15);
    renumber = new Dev("if-renumber", agent(community, recording), true, ETH0, 15);
    DEVICES.addAll(List.of(rec15, rec60, wrap, reboot, renumber));
    ticker =
        Executors.newSingleThreadScheduledExecutor(
            r -> {
              Thread t = new Thread(r, "if-it-replay");
              t.setDaemon(true);
              return t;
            });
    java.util.concurrent.Future<?> unused =
        ticker.scheduleAtFixedRate(() -> DEVICES.forEach(Dev::tick), 0, 20, TimeUnit.MILLISECONDS);

    for (Dev d : DEVICES) {
      ApiResponse r = register(d, cred);
      assertThat(r.status()).as(r.toString()).isEqualTo(201);
      d.deviceId = r.json().path("data").path("device_id").asString();
      d.entity = r.json().path("data").path("entity_id").asString();
    }
    Awaitility.await()
        .atMost(Duration.ofSeconds(150))
        .pollInterval(Duration.ofSeconds(1))
        .until(
            () -> {
              for (Dev d : DEVICES) {
                JsonNode dev = admin.get(BASE + "/devices/" + d.entity).json().path("data");
                if (!"up".equals(dev.path("device").path("state").asString())
                    || dev.path("device").path("interfaces_total").asInt() != 5) {
                  return false;
                }
              }
              return true;
            });
    for (Dev d : DEVICES) {
      d.eth0 = EntityIds.parse(interfaces(d).get("eth0").path("entity_id").asString());
    }
  }

  @AfterAll
  static void stop() {
    try {
      if (ticker != null) {
        ticker.shutdownNow();
      }
      for (Dev d : DEVICES) {
        d.agent.close();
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
      "T-SV-314b the PostgreSQL inventory rows of the replayed recording: 5 interfaces by identity"
          + " basis, eth0 to eth2 monitored with an interface entity, eth3 never up and"
          + " administratively down, lo a software loopback, 64-bit counters, speeds and status,"
          + " and the ifAlias masked by default in the row and in the API")
  void inventoryRows() throws Exception {
    List<List<Object>> rows =
        rows(
            "SELECT basis, if_index, entity_id, if_name, if_alias, if_type, speed, high_speed,"
                + " counter_bits, monitored, filter_reason, status, ever_up"
                + " FROM argos.ndm_interfaces WHERE device_id = ?::uuid ORDER BY if_index",
            rec15.deviceId);
    assertThat(rows).hasSize(5);
    Map<String, List<Object>> byName = new HashMap<>();
    for (List<Object> r : rows) {
      byName.put((String) r.get(3), r);
    }
    assertThat(byName.keySet()).containsExactlyInAnyOrder("eth0", "eth1", "eth2", "eth3", "lo");
    for (String n : List.of("eth0", "eth1", "eth2", "eth3", "lo")) {
      assertThat(byName.get(n).get(0)).as(n + " basis").isEqualTo("name:" + n);
      assertThat(((Number) byName.get(n).get(8)).intValue()).as(n + " counter_bits").isEqualTo(64);
    }
    List<Object> eth0 = byName.get("eth0");
    assertThat(((Number) eth0.get(1)).longValue()).isEqualTo(1);
    assertThat(((Number) eth0.get(2)).longValue()).isEqualTo(rec15.eth0);
    assertThat(eth0.get(4)).isEqualTo("Uplink to core (circuit EXAMPLE-0001)");
    assertThat(((Number) eth0.get(5)).intValue()).isEqualTo(6);
    assertThat(((Number) eth0.get(6)).longValue()).isEqualTo(1_000_000_000L);
    assertThat(((Number) eth0.get(7)).longValue()).isEqualTo(1000);
    assertThat(eth0.get(9)).isEqualTo(true);
    assertThat(eth0.get(10)).isNull();
    assertThat(eth0.get(11)).isEqualTo("up");
    assertThat(eth0.get(12)).isEqualTo(true);
    for (String n : List.of("eth1", "eth2")) {
      assertThat(byName.get(n).get(9)).as(n + " monitored").isEqualTo(true);
      assertThat(byName.get(n).get(2)).as(n + " entity").isNotNull();
    }
    assertThat(byName.get("eth2").get(11)).isEqualTo("down");
    List<Object> eth3 = byName.get("eth3");
    assertThat(eth3.get(9)).isEqualTo(false);
    assertThat(eth3.get(10)).isEqualTo("never_up_admin_down");
    assertThat(eth3.get(2)).as("no entity when not monitored").isNull();
    assertThat(eth3.get(11)).isEqualTo("off");
    List<Object> lo = byName.get("lo");
    assertThat(lo.get(9)).isEqualTo(false);
    assertThat(lo.get(10)).isEqualTo("software_loopback");
    assertThat(lo.get(2)).isNull();

    String alias = (String) byName.get("eth1").get(4);
    assertThat(alias)
        .as("ifAlias masked by default")
        .startsWith("Server rack A7, owner ")
        .contains("<email>", "<phone>")
        .doesNotContain(EMAIL, PHONE);
    JsonNode api = interfaces(rec15).get("eth1");
    assertThat(api.path("if_alias").asString()).isEqualTo(alias);
    for (Dev d : List.of(rec15, rec60, reboot, renumber)) {
      assertThat(
              rows(
                  "SELECT count(*) FROM argos.ndm_interfaces WHERE device_id = ?::uuid"
                      + " AND if_alias LIKE ?",
                  d.deviceId,
                  "%" + EMAIL + "%"))
          .containsExactly(List.of(0L));
    }
  }

  @Test
  @Order(2)
  @DisplayName(
      "T-SV-314a the replay stored in metric_point: eth0 of the 15 s device has the 19 series of"
          + " an interface (core and extended), one point per 15 s grid slot without gaps, and the"
          + " bit rate, utilisation, packet rate, speed and zero error values of the replayed"
          + " counters")
  void replayStored() throws Exception {
    List<Pt> in = awaitPoints(rec15.eth0, "snmp_if_bits_per_second", "in", 5, 180);
    assertGrid(in, 15, true);
    for (Pt pt : in) {
      assertRate(pt, ETH0[0] * 8.0, "eth0 bits in");
    }
    for (Pt pt : awaitPoints(rec15.eth0, "snmp_if_bits_per_second", "out", 3, 60)) {
      assertRate(pt, ETH0[1] * 8.0, "eth0 bits out");
    }
    for (Pt pt : awaitPoints(rec15.eth0, "snmp_if_utilization_percent", "in", 3, 60)) {
      assertThat(pt.max()).isCloseTo(ETH0[0] * 8.0 / 1e9 * 100.0, within(0.3));
    }
    for (Pt pt : awaitPoints(rec15.eth0, "snmp_if_packets_per_second", "in", 3, 60)) {
      assertRate(pt, ETH0[0] / 1000.0, "eth0 packets in");
    }
    for (Pt pt : awaitPoints(rec15.eth0, "snmp_if_speed_bits_per_second", null, 3, 60)) {
      assertThat(pt.min()).isEqualTo(1e9);
      assertThat(pt.max()).isEqualTo(1e9);
    }
    for (Pt pt : awaitPoints(rec15.eth0, "snmp_if_errors", "in", 3, 60)) {
      assertThat(pt.max()).isZero();
    }
    for (Pt pt : awaitPoints(rec15.eth0, "snmp_if_status", null, 3, 60)) {
      assertThat(pt.max()).as("status up").isZero();
      assertThat(pt.ts() % 15).isZero();
    }
    for (Pt pt : awaitPoints(rec15.eth1(), "snmp_if_bits_per_second", "in", 3, 60)) {
      assertRate(pt, ETH1[0] * 8.0, "eth1 bits in");
    }
    Awaitility.await()
        .atMost(Duration.ofSeconds(60))
        .pollInterval(Duration.ofSeconds(1))
        .until(() -> series(rec15.eth0).equals(SERIES_19));
    assertThat(series(rec15.eth0)).isEqualTo(SERIES_19);
  }

  @Test
  @Order(3)
  @DisplayName(
      "T-SV-314c the docs/24 section 6.3 rules in the stored results: a 32-bit counter that wraps"
          + " is corrected (consecutive slots, every value the replayed rate); a reboot drops the"
          + " interval (no spike or negative value, a missing slot, the reboot event,"
          + " argos_ndm_dropped_total{reason=counter_reset}); a renumbered ifIndex keeps the"
          + " interface entity and its series after a missing slot")
  void counterRules() throws Exception {
    // Wrap: no 64-bit columns, so the device reads the 32-bit ones.
    assertThat(
            rows(
                "SELECT DISTINCT counter_bits::int FROM argos.ndm_interfaces"
                    + " WHERE device_id = ?::uuid",
                wrap.deviceId))
        .containsExactly(List.of(32));

    awaitPoints(reboot.eth0, "snmp_if_bits_per_second", "in", 2, 120);
    awaitPoints(renumber.eth0, "snmp_if_bits_per_second", "in", 2, 120);
    long renumberSeries = seriesId(renumber.eth0, "snmp_if_bits_per_second", "in");
    double resetsBefore = counterResets();
    Instant rebootAt = Instant.now();
    reboot.reboot();
    Instant renumberAt = Instant.now();
    renumber.renumber(100);

    // Reboot.
    String rebootDevice = Long.toUnsignedString(EntityIds.parse(reboot.entity));
    Awaitility.await()
        .atMost(Duration.ofSeconds(60))
        .pollInterval(Duration.ofSeconds(1))
        .until(
            () ->
                env.clickHouse(Account.READER)
                        .scalarLong(
                            "SELECT count() FROM argos.ndm_event WHERE device_entity_id = "
                                + rebootDevice
                                + " AND type = 'reboot'")
                    >= 1);
    List<Pt> rebooted =
        awaitPoints(
            reboot.eth0,
            "snmp_if_bits_per_second",
            "in",
            pts -> pts.stream().filter(pt -> pt.ts() > rebootAt.getEpochSecond()).count() >= 2,
            150);
    for (Pt pt : rebooted) {
      assertRate(pt, ETH0[0] * 8.0, "eth0 bits in around the reboot (no spike, no negative)");
    }
    assertThat(maxGap(rebooted, rebootAt))
        .as("the interval across the reboot is dropped: at least one missing 15 s slot")
        .isGreaterThanOrEqualTo(30);
    assertThat(counterResets() - resetsBefore)
        .as("argos_ndm_dropped_total{reason=counter_reset}")
        .isGreaterThanOrEqualTo(1);

    // Renumber: ifIndex + 100, the same identity basis.
    Awaitility.await()
        .atMost(Duration.ofSeconds(90))
        .pollInterval(Duration.ofSeconds(1))
        .until(
            () ->
                rows(
                        "SELECT if_index, entity_id FROM argos.ndm_interfaces"
                            + " WHERE device_id = ?::uuid AND basis = 'name:eth0'",
                        renumber.deviceId)
                    .equals(List.of(List.of(101L, renumber.eth0))));
    assertThat(
            rows(
                "SELECT count(*) FROM argos.ndm_interfaces WHERE device_id = ?::uuid"
                    + " AND if_index < 100",
                renumber.deviceId))
        .containsExactly(List.of(0L));
    assertThat(EntityIds.parse(interfaces(renumber).get("eth0").path("entity_id").asString()))
        .isEqualTo(renumber.eth0);
    List<Pt> renumbered =
        awaitPoints(
            renumber.eth0,
            "snmp_if_bits_per_second",
            "in",
            pts -> pts.stream().filter(pt -> pt.ts() > renumberAt.getEpochSecond()).count() >= 2,
            150);
    assertThat(seriesId(renumber.eth0, "snmp_if_bits_per_second", "in"))
        .as("the same series")
        .isEqualTo(renumberSeries);
    assertThat(series(renumber.eth0)).as("no new series").isEqualTo(SERIES_19);
    for (Pt pt : renumbered) {
      assertRate(pt, ETH0[0] * 8.0, "eth0 bits in around the renumbering");
    }
    assertThat(maxGap(renumbered, renumberAt))
        .as("the renumbered interface starts a new baseline: a missing slot")
        .isGreaterThanOrEqualTo(30);

    // Wrap: at least 90 s of consecutive slots (the counter wraps every 86 s).
    List<Pt> wrapped =
        awaitPoints(
            wrap.eth0,
            "snmp_if_bits_per_second",
            "in",
            pts -> pts.size() >= 2 && pts.get(pts.size() - 1).ts() - pts.get(0).ts() >= 90,
            180);
    assertGrid(wrapped, 15, true);
    for (Pt pt : wrapped) {
      assertRate(pt, ETH0_WRAP[0] * 8.0, "32-bit eth0 bits in across the wrap");
    }
    for (Pt pt : points(wrap.eth0, "snmp_if_bits_per_second", "out")) {
      assertRate(pt, ETH0_WRAP[1] * 8.0, "32-bit eth0 bits out");
    }
    System.out.printf(
        "[T-SV-314c] wrap points=%d over %d s; reboot max gap %d s; renumber max gap %d s;"
            + " counter_reset +%.0f%n",
        wrapped.size(),
        wrapped.get(wrapped.size() - 1).ts() - wrapped.get(0).ts(),
        maxGap(rebooted, rebootAt),
        maxGap(renumbered, renumberAt),
        counterResets() - resetsBefore);
  }

  @Test
  @Order(4)
  @DisplayName(
      "T-SV-314d a 15 s device and a 60 s device polled together: each stores on its own grid"
          + " (ts multiples of 15 and 60 without gaps) with the replayed rate, and the 15 s"
          + " device has four points per 60 s point")
  void mixedIntervals() throws Exception {
    List<Pt> slow = awaitPoints(rec60.eth0, "snmp_if_bits_per_second", "in", 2, 180);
    assertGrid(slow, 60, true);
    for (Pt pt : slow) {
      assertRate(pt, ETH0[0] * 8.0, "60 s eth0 bits in");
    }
    for (Pt pt : points(rec60.eth0, "snmp_if_status", null)) {
      assertThat(pt.ts() % 60).as("if_state of the 60 s device on its grid").isZero();
    }
    long from = slow.get(0).ts();
    long to = slow.get(slow.size() - 1).ts();
    List<Pt> fast = points(rec15.eth0, "snmp_if_bits_per_second", "in");
    assertGrid(fast, 15, true);
    long overlap = fast.stream().filter(pt -> pt.ts() >= from && pt.ts() <= to).count();
    assertThat(overlap)
        .as("15 s points between the first and last 60 s point")
        .isEqualTo((to - from) / 15 + 1);
    System.out.printf(
        "[T-SV-314d] 60 s points=%d, 15 s points in the same span=%d%n", slow.size(), overlap);
  }

  // --- the replay ------------------------------------------------------------------------------

  /** One device: its agent and the counters the replay moves. */
  static final class Dev {
    final String name;
    final FakeSnmpAgent agent;
    final boolean hc;
    final Map<Integer, long[]> rates = new LinkedHashMap<>();
    final int intervalSeconds;

    /** Recorded values of the moving counters, by column + "." + original ifIndex. */
    final Map<String, Long> bases = new HashMap<>();

    long t0 = System.nanoTime();
    int offset;
    String deviceId;
    String entity;
    long eth0;

    Dev(String name, FakeSnmpAgent agent, boolean hc, long[] eth0Rates, int intervalSeconds) {
      this.name = name;
      this.agent = agent;
      this.hc = hc;
      this.intervalSeconds = intervalSeconds;
      rates.put(1, eth0Rates);
      rates.put(2, ETH1);
      SortedMap<Oid, SnmpValue> values = agent.snapshot();
      for (int i : rates.keySet()) {
        for (String c :
            List.of(
                IN_OCTETS,
                OUT_OCTETS,
                IN_UCAST,
                OUT_UCAST,
                HC_IN_OCTETS,
                HC_OUT_OCTETS,
                HC_IN_UCAST,
                HC_OUT_UCAST)) {
          SnmpValue v = values.get(Oid.parse(c + "." + i));
          bases.put(c + "." + i, v == null ? 0L : v.longValue());
        }
      }
    }

    long eth1() throws Exception {
      return EntityIds.parse(interfaces(this).get("eth1").path("entity_id").asString());
    }

    synchronized void tick() {
      double s = (System.nanoTime() - t0) / 1e9;
      for (Map.Entry<Integer, long[]> e : rates.entrySet()) {
        int i = e.getKey();
        long in = e.getValue()[0];
        long out = e.getValue()[1];
        int idx = i + offset;
        if (hc) {
          set64(HC_IN_OCTETS, i, idx, in * s);
          set64(HC_OUT_OCTETS, i, idx, out * s);
          set64(HC_IN_UCAST, i, idx, in / 1000.0 * s);
          set64(HC_OUT_UCAST, i, idx, out / 1000.0 * s);
        }
        set32(IN_OCTETS, i, idx, in * s);
        set32(OUT_OCTETS, i, idx, out * s);
        set32(IN_UCAST, i, idx, in / 1000.0 * s);
        set32(OUT_UCAST, i, idx, out / 1000.0 * s);
      }
    }

    private void set64(String column, int i, int idx, double grown) {
      agent.set(
          Oid.parse(column + "." + idx),
          SnmpValue.counter64(bases.get(column + "." + i) + (long) grown));
    }

    private void set32(String column, int i, int idx, double grown) {
      agent.set(
          Oid.parse(column + "." + idx),
          SnmpValue.counter32((bases.get(column + "." + i) + (long) grown) & MASK_32));
    }

    /** A restart: sysUpTime and engine boots from zero, every moving counter from zero. */
    synchronized void reboot() {
      agent.reboot();
      bases.replaceAll((k, v) -> 0L);
      t0 = System.nanoTime();
    }

    /**
     * Renumbers every ifTable and ifXTable row by {@code by} (same names, so the same identity
     * basis) and changes ifTableLastChange, as after a line card change.
     */
    synchronized void renumber(int by) {
      SortedMap<Oid, SnmpValue> next = new TreeMap<>();
      Oid ifEntry = Oid.parse(IF_ENTRY);
      Oid ifxEntry = Oid.parse(IFX_ENTRY);
      for (Map.Entry<Oid, SnmpValue> e : agent.snapshot().entrySet()) {
        Oid oid = e.getKey();
        int[] parts = oid.toIntArray();
        boolean row =
            (oid.startsWith(ifEntry) && parts.length == ifEntry.toIntArray().length + 2)
                || (oid.startsWith(ifxEntry) && parts.length == ifxEntry.toIntArray().length + 2);
        if (!row) {
          next.put(oid, e.getValue());
          continue;
        }
        int index = parts[parts.length - 1] + by;
        parts[parts.length - 1] = index;
        Oid moved = Oid.of(parts);
        next.put(
            moved,
            moved.toString().startsWith(IF_INDEX + ".") ? SnmpValue.integer(index) : e.getValue());
      }
      next.put(IF_TABLE_LAST_CHANGE, SnmpValue.timeTicks(9_000));
      offset = by;
      agent.replaceAll(next);
    }
  }

  // --- helpers ---------------------------------------------------------------------------------

  /** A stored point (one per slot unless duplicated): ts in epoch seconds. */
  record Pt(long ts, long n, double min, double max) {}

  private static FakeSnmpAgent agent(String community, Map<Oid, SnmpValue> records) {
    return FakeSnmpAgent.builder().community(community).records(records).liveSysUpTime().start();
  }

  private static boolean hcColumn(Oid oid) {
    String s = oid.toString();
    for (int c = 6; c <= 13; c++) {
      if (s.startsWith(IFX_ENTRY + "." + c + ".")) {
        return true;
      }
    }
    return false;
  }

  private static ApiResponse register(Dev d, String credentialId) {
    Map<String, Object> b = new LinkedHashMap<>();
    b.put("address", "127.0.0.1");
    b.put("port", d.agent.port());
    b.put("name", d.name);
    b.put("credential_id", credentialId);
    Map<String, Object> items = new LinkedHashMap<>();
    items.put("snmp_reachability", Map.of("enabled", true, "interval_seconds", 10));
    items.put("snmp_if_state", Map.of("enabled", true, "interval_seconds", d.intervalSeconds));
    items.put("snmp_interfaces", Map.of("enabled", true, "interval_seconds", d.intervalSeconds));
    b.put("items", items);
    return admin.post("/api/v1/admin/network/devices", b);
  }

  /** The device's interfaces by ifName (the API, every interface). */
  static Map<String, JsonNode> interfaces(Dev d) {
    ApiResponse r = admin.get(BASE + "/devices/" + d.entity + "/interfaces?monitored=all");
    assertThat(r.status()).as(r.toString()).isEqualTo(200);
    Map<String, JsonNode> out = new LinkedHashMap<>();
    for (JsonNode i : r.json().path("data")) {
      out.put(i.path("name").asString(), i);
    }
    return out;
  }

  private static String labels(@Nullable String direction) {
    return direction == null ? "{}" : "{\"direction\": \"" + direction + "\"}";
  }

  /** The series id of an interface series, or null before its first point. */
  private static @Nullable Long seriesIdOrNull(long entity, String name, @Nullable String direction)
      throws SQLException {
    List<List<Object>> r =
        rows(
            "SELECT series_id FROM argos.metric_series WHERE entity_id = ? AND name = ?"
                + " AND labels = ?::jsonb",
            entity,
            name,
            labels(direction));
    return r.isEmpty() ? null : ((Number) r.get(0).get(0)).longValue();
  }

  private static long seriesId(long entity, String name, @Nullable String direction)
      throws SQLException {
    return java.util.Objects.requireNonNull(
        seriesIdOrNull(entity, name, direction), name + " " + direction);
  }

  /** The series of an entity as name or name/direction. */
  private static Set<String> series(long entity) throws SQLException {
    Set<String> out = new HashSet<>();
    for (List<Object> r :
        rows(
            "SELECT name, labels->>'direction' FROM argos.metric_series WHERE entity_id = ?",
            entity)) {
      out.add(r.get(1) == null ? (String) r.get(0) : r.get(0) + "/" + r.get(1));
    }
    return out;
  }

  /** The stored points of a series, oldest first. */
  static List<Pt> points(long entity, String name, @Nullable String direction) throws SQLException {
    Long series = seriesIdOrNull(entity, name, direction);
    List<Pt> out = new ArrayList<>();
    if (series == null) {
      return out;
    }
    for (List<String> r :
        env.clickHouse(Account.READER)
            .rows(
                "SELECT toUnixTimestamp(ts) AS t, count(), min(value), max(value)"
                    + " FROM argos.metric_point WHERE entity_id = "
                    + Long.toUnsignedString(entity)
                    + " AND name = '"
                    + name
                    + "' AND series_id = "
                    + Long.toUnsignedString(series)
                    + " GROUP BY t ORDER BY t")) {
      out.add(
          new Pt(
              Long.parseLong(r.get(0)),
              Long.parseLong(r.get(1)),
              number(r.get(2)),
              number(r.get(3))));
    }
    return out;
  }

  /** A ClickHouse Float64 in TSV (nan and inf included). */
  private static double number(String text) {
    return switch (text) {
      case "nan", "-nan" -> Double.NaN;
      case "inf", "+inf" -> Double.POSITIVE_INFINITY;
      case "-inf" -> Double.NEGATIVE_INFINITY;
      default -> Double.parseDouble(text);
    };
  }

  private static List<Pt> awaitPoints(
      long entity, String name, @Nullable String direction, int count, int seconds) {
    return awaitPoints(entity, name, direction, pts -> pts.size() >= count, seconds);
  }

  private static List<Pt> awaitPoints(
      long entity,
      String name,
      @Nullable String direction,
      java.util.function.Predicate<List<Pt>> done,
      int seconds) {
    List<List<Pt>> last = new ArrayList<>();
    Awaitility.await()
        .atMost(Duration.ofSeconds(seconds))
        .pollInterval(Duration.ofSeconds(1))
        .until(
            () -> {
              List<Pt> pts = points(entity, name, direction);
              last.clear();
              last.add(pts);
              return done.test(pts);
            });
    return last.get(0);
  }

  /** One point per slot on the grid; with {@code consecutive} no slot missing. */
  private static void assertGrid(List<Pt> pts, int seconds, boolean consecutive) {
    for (int i = 0; i < pts.size(); i++) {
      Pt pt = pts.get(i);
      assertThat(pt.ts() % seconds).as("ts %d on the %d s grid", pt.ts(), seconds).isZero();
      assertThat(pt.n()).as("one point at %d", pt.ts()).isEqualTo(1);
      if (consecutive && i > 0) {
        assertThat(pt.ts() - pts.get(i - 1).ts())
            .as("no missing slot before %d", pt.ts())
            .isEqualTo(seconds);
      }
    }
  }

  private static void assertRate(Pt pt, double expected, String what) {
    assertThat(pt.n()).as(what + ": one point at " + pt.ts()).isEqualTo(1);
    assertThat(pt.min())
        .as(what + " at " + pt.ts())
        .isCloseTo(expected, within(expected * TOLERANCE));
  }

  /** The largest distance between two consecutive points around {@code at}, in seconds. */
  private static long maxGap(List<Pt> pts, Instant at) {
    long gap = 0;
    for (int i = 1; i < pts.size(); i++) {
      if (pts.get(i).ts() > at.getEpochSecond() - 15
          && pts.get(i - 1).ts() < at.getEpochSecond() + 60) {
        gap = Math.max(gap, pts.get(i).ts() - pts.get(i - 1).ts());
      }
    }
    return gap;
  }

  private static double counterResets() {
    FunctionCounter c =
        server
            .bean(MeterRegistry.class)
            .find("argos.ndm.dropped")
            .tag("reason", "counter_reset")
            .functionCounter();
    assertThat(c).isNotNull();
    return c.count();
  }

  /** Rows of a PostgreSQL query (app account) with one parameter per {@code ?}. */
  static List<List<Object>> rows(String sql, Object... args) throws SQLException {
    try (Connection c = env.connect(PgAccount.APP);
        PreparedStatement ps = c.prepareStatement(sql)) {
      for (int i = 0; i < args.length; i++) {
        ps.setObject(i + 1, args[i]);
      }
      List<List<Object>> out = new ArrayList<>();
      try (ResultSet rs = ps.executeQuery()) {
        int n = rs.getMetaData().getColumnCount();
        while (rs.next()) {
          List<Object> row = new ArrayList<>();
          for (int i = 1; i <= n; i++) {
            row.add(rs.getObject(i));
          }
          out.add(row);
        }
      }
      return out;
    }
  }
}
