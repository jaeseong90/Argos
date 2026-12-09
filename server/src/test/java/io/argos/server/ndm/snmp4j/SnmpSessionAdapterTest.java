/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.ndm.snmp4j;

import static io.argos.server.ndm.snmp4j.SnmpTestSupport.FAST;
import static io.argos.server.ndm.snmp4j.SnmpTestSupport.open;
import static io.argos.server.ndm.snmp4j.SnmpTestSupport.v2c;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.argos.server.integrations.spi.snmp.Oid;
import io.argos.server.integrations.spi.snmp.SnmpException;
import io.argos.server.integrations.spi.snmp.SnmpSession;
import io.argos.server.integrations.spi.snmp.SnmpTable;
import io.argos.server.integrations.spi.snmp.SnmpValue;
import io.argos.server.integrations.spi.snmp.VarBind;
import io.argos.server.ndm.poll.DeviceSession;
import io.argos.server.ndm.poll.DeviceTarget;
import io.argos.server.ndm.poll.RequestPolicy;
import io.argos.server.testing.snmp.FakeSnmpAgent;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.SortedMap;
import java.util.TreeMap;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/**
 * The SNMP4J session adapter against the in-JVM fake agent (docs/24 sections 2.4, 5.3; T-SV-300).
 * Loopback only; waits are short (150 ms) so the tests stay fast.
 */
@Tag("req:C-307")
class SnmpSessionAdapterTest {

  private static final Oid IF_DESCR = Oid.parse("1.3.6.1.2.1.2.2.1.2");
  private static final Oid IF_IN_OCTETS = Oid.parse("1.3.6.1.2.1.2.2.1.10");
  private static final Oid SYS = Oid.parse("1.3.6.1.2.1.1");

  private FakeSnmpAgent agent;
  private Snmp4jTransport transport;
  private final UUID device = UUID.randomUUID();

  @BeforeEach
  void start() {
    SortedMap<Oid, SnmpValue> mib = new TreeMap<>();
    mib.put(SYS.append(1, 0), SnmpValue.text("Test switch"));
    mib.put(SYS.append(2, 0), SnmpValue.oid(Oid.parse("1.3.6.1.4.1.9.1.1208")));
    mib.put(SYS.append(3, 0), SnmpValue.timeTicks(123_456));
    for (int i = 1; i <= 30; i++) {
      mib.put(IF_DESCR.append(i), SnmpValue.text("Gi0/" + i));
      mib.put(IF_IN_OCTETS.append(i), SnmpValue.counter32(1_000L * i));
    }
    agent = FakeSnmpAgent.builder().community("public").records(mib).start();
    transport = SnmpTestSupport.transport();
  }

  @AfterEach
  void stop() {
    transport.close();
    agent.close();
  }

  private DeviceSession session(RequestPolicy policy) {
    return open(transport, device, agent, v2c("public"), null, policy);
  }

  @Test
  @DisplayName(
      "T-SV-300a GET, GETNEXT and GETBULK convert every SMIv2 type and the exceptions noSuchObject,"
          + " noSuchInstance and endOfMibView")
  void valueTypes() throws SnmpException {
    Oid base = Oid.parse("1.3.6.1.4.1.32473.1");
    agent.set(base.append(1, 0), SnmpValue.integer(-42));
    agent.set(base.append(2, 0), SnmpValue.octets(new byte[] {0, 1, (byte) 0xff}));
    agent.set(base.append(3, 0), SnmpValue.oid(Oid.parse("1.3.6.1.4.1.9")));
    agent.set(base.append(4, 0), SnmpValue.ipAddress(new byte[] {10, 1, 2, 3}));
    agent.set(base.append(5, 0), SnmpValue.counter32(4_294_967_295L));
    agent.set(base.append(6, 0), SnmpValue.gauge32(1_000_000_000L));
    agent.set(base.append(7, 0), SnmpValue.timeTicks(99));
    agent.set(base.append(8, 0), SnmpValue.opaque(new byte[] {9, 8}));
    agent.set(base.append(9, 0), SnmpValue.counter64(-1L));
    DeviceSession s = session(FAST);
    List<Oid> oids = new ArrayList<>();
    for (int i = 1; i <= 9; i++) {
      oids.add(base.append(i, 0));
    }
    oids.add(base.append(10, 0)); // no such object
    oids.add(base.append(1, 7)); // the object exists, not this instance
    List<VarBind> got = s.get(oids);
    assertThat(got).extracting(VarBind::oid).containsExactlyElementsOf(oids);
    assertThat(got.get(0).value()).isEqualTo(SnmpValue.integer(-42));
    assertThat(got.get(1).value().bytes()).containsExactly(0, 1, 0xff);
    assertThat(got.get(2).value().oidValue()).isEqualTo(Oid.parse("1.3.6.1.4.1.9"));
    assertThat(got.get(3).value().type()).isEqualTo(SnmpValue.Type.IP_ADDRESS);
    assertThat(got.get(3).value().text()).isEqualTo("10.1.2.3");
    assertThat(got.get(4).value()).isEqualTo(SnmpValue.counter32(4_294_967_295L));
    assertThat(got.get(5).value()).isEqualTo(SnmpValue.gauge32(1_000_000_000L));
    assertThat(got.get(6).value()).isEqualTo(SnmpValue.timeTicks(99));
    assertThat(got.get(7).value().type()).isEqualTo(SnmpValue.Type.OPAQUE);
    assertThat(got.get(8).value().type()).isEqualTo(SnmpValue.Type.COUNTER64);
    assertThat(got.get(8).value().doubleValue()).isEqualTo(1.8446744073709552E19);
    assertThat(got.get(9).value()).isEqualTo(SnmpValue.noSuchObject());
    assertThat(got.get(10).value()).isEqualTo(SnmpValue.noSuchInstance());

    List<VarBind> next = s.getNext(List.of(SYS, base.append(9, 0)));
    assertThat(next.get(0).oid()).isEqualTo(SYS.append(1, 0));
    assertThat(next.get(0).value().text()).isEqualTo("Test switch");
    assertThat(next.get(1).value()).isEqualTo(SnmpValue.endOfMibView());

    List<VarBind> walked = s.walk(base, 100);
    assertThat(walked).hasSize(9);
    assertThat(walked.get(8).value()).isEqualTo(SnmpValue.counter64(-1L));
    assertThat(agent.pduCounts()).containsEntry("get", 2).containsEntry("getnext", 1);
    assertThat(agent.pduCounts().get("getbulk")).isPositive();
  }

  @Test
  @DisplayName(
      "T-SV-304c a session stops at its varbind cap: a table read past it comes back truncated with"
          + " at most the cap, later walks and tables get nothing, and RequestPolicy.data clamps an"
          + " item's cap to 1 to 50,000 (10,000 is the default policy)")
  void varBindCap() throws SnmpException {
    DeviceSession s = session(new RequestPolicy(Duration.ofMillis(150), 1, 40));
    SnmpTable t = s.bulkTable(List.of(IF_DESCR, IF_IN_OCTETS), 1_000); // 30 rows x 2 = 60 varbinds
    assertThat(t.truncated()).isTrue();
    assertThat(t.size()).isBetween(1, 20);
    assertThat(s.varBinds()).isLessThanOrEqualTo(40);
    assertThat(s.walk(SYS, 100)).isEmpty();
    SnmpTable after = s.bulkTable(List.of(IF_DESCR), 10);
    assertThat(after.size()).isZero();
    assertThat(after.truncated()).isTrue();

    DeviceSession roomy = session(FAST);
    SnmpTable whole = roomy.bulkTable(List.of(IF_DESCR, IF_IN_OCTETS), 1_000);
    assertThat(whole.truncated()).isFalse();
    assertThat(whole.size()).isEqualTo(30);

    assertThat(RequestPolicy.data(SnmpSession.DEFAULT_VARBIND_CAP)).isEqualTo(RequestPolicy.DATA);
    assertThat(RequestPolicy.DATA.varBindCap()).isEqualTo(10_000);
    assertThat(RequestPolicy.data(1_000_000).varBindCap())
        .isEqualTo(SnmpSession.HARD_VARBIND_CAP)
        .isEqualTo(50_000);
    assertThat(RequestPolicy.data(0).varBindCap()).isEqualTo(1);
    assertThat(RequestPolicy.REACHABILITY.varBindCap()).isEqualTo(100);
  }

  @Test
  @DisplayName(
      "T-SV-300b walk ends at the end of the subtree, at endOfMibView, at a device that does not"
          + " move forward and at the limit; bulkTable reads several columns into rows")
  void walkTermination() throws SnmpException {
    DeviceSession s = session(FAST);
    assertThat(s.walk(IF_DESCR, 1000)).hasSize(30).allMatch(vb -> vb.oid().startsWith(IF_DESCR));
    assertThat(s.walk(IF_DESCR, 7)).hasSize(7);
    // The last subtree of the view: the walk ends at endOfMibView.
    assertThat(s.walk(IF_IN_OCTETS, 1000)).hasSize(30);
    SnmpTable table = s.bulkTable(List.of(IF_DESCR, IF_IN_OCTETS), 1000);
    assertThat(table.size()).isEqualTo(30);
    assertThat(table.truncated()).isFalse();
    assertThat(table.value(Oid.of(5), IF_IN_OCTETS)).isEqualTo(SnmpValue.counter32(5_000));
    assertThat(table.value(Oid.of(5), IF_DESCR).text()).isEqualTo("Gi0/5");
    SnmpTable limited = s.bulkTable(List.of(IF_DESCR, IF_IN_OCTETS), 20);
    assertThat(limited.truncated()).isTrue();
    SnmpTable rows = s.getRows(List.of(IF_DESCR, IF_IN_OCTETS), List.of(Oid.of(2), Oid.of(29)));
    assertThat(rows.rows()).extracting(SnmpTable.Row::index).containsExactly(Oid.of(2), Oid.of(29));

    agent.nonIncreasing(true);
    int before = s.requests();
    List<VarBind> loop = s.walk(SYS, 1000);
    assertThat(loop).isEmpty();
    assertThat(s.requests() - before).isEqualTo(1);
  }

  @Test
  @DisplayName(
      "T-SV-300c tooBig halves the GET batch and GETBULK max-repetitions, the device keeps them,"
          + " one step back after 24 hours; two batched timeouts and a working single GET halve"
          + " the batch")
  void tooBigShape() throws SnmpException {
    SnmpTestSupport.OffsetClock clock = new SnmpTestSupport.OffsetClock();
    transport.close();
    transport = SnmpTestSupport.transport(clock);
    agent.tooBigAbove(4);
    List<Oid> ten = new ArrayList<>();
    for (int i = 1; i <= 10; i++) {
      ten.add(IF_DESCR.append(i));
    }
    DeviceSession s = session(FAST);
    assertThat(s.get(ten)).hasSize(10).noneMatch(vb -> vb.value().isException());
    assertThat(s.getBatch()).isEqualTo(2);
    assertThat(s.walk(IF_DESCR, 1000)).hasSize(30);
    assertThat(s.maxRepetitions()).isEqualTo(2);
    assertThat(agent.bulkMaxRepetitions()).startsWith(10, 5, 2);

    DeviceSession again = session(FAST);
    assertThat(again.get(ten)).hasSize(10);
    assertThat(again.getBatch()).isEqualTo(2);

    clock.advance(Duration.ofHours(23));
    DeviceSession early = session(FAST);
    early.get(ten.subList(0, 2));
    assertThat(early.getBatch()).isEqualTo(2);
    clock.advance(Duration.ofHours(1));
    agent.tooBigAbove(0);
    DeviceSession later = session(FAST);
    later.get(ten);
    later.walk(IF_DESCR, 5);
    assertThat(later.getBatch()).isEqualTo(4);
    assertThat(later.maxRepetitions()).isEqualTo(4);

    // A device that drops batches of more than 2 OIDs instead of answering tooBig.
    UUID other = UUID.randomUUID();
    DeviceSession warm = open(transport, other, agent, v2c("public"), null, FAST);
    warm.get(List.of(SYS.append(3, 0)));
    agent.silentAbove(2);
    DeviceSession shrink =
        open(
            transport,
            other,
            agent,
            v2c("public"),
            null,
            new RequestPolicy(Duration.ofMillis(100), 0, 100));
    assertThat(shrink.get(ten)).hasSize(10).noneMatch(vb -> vb.value().isException());
    assertThat(shrink.getBatch()).isLessThanOrEqualTo(2);
  }

  @Test
  @DisplayName(
      "T-SV-300d retries: data 2, reachability 1, unresponsive 0; no request starts after the"
          + " deadline; the two-OID reachability GET of a device that just stopped answering is"
          + " one GET with those retries (no batch shrinking, docs/24 5.1), a data GET shrinks")
  void retries() throws SnmpException {
    Oid uptime = SYS.append(3, 0);
    agent.dropNext(2);
    DeviceSession data = session(new RequestPolicy(Duration.ofMillis(100), 2, 100));
    assertThat(data.get(List.of(uptime))).hasSize(1);
    assertThat(agent.requests()).isEqualTo(3);
    assertThat(data.timeouts()).isEqualTo(2);

    agent.resetCounters();
    agent.dropNext(2);
    DeviceSession reach = session(new RequestPolicy(Duration.ofMillis(100), 1, 100));
    assertThatThrownBy(() -> reach.get(List.of(uptime)))
        .isInstanceOfSatisfying(SnmpException.class, e -> assertThat(e.isTimeout()).isTrue());
    assertThat(agent.requests()).isEqualTo(2);

    agent.resetCounters();
    agent.dropAll(true);
    DeviceSession unresponsive = session(new RequestPolicy(Duration.ofMillis(100), 0, 100));
    assertThatThrownBy(() -> unresponsive.get(List.of(uptime))).isInstanceOf(SnmpException.class);
    assertThat(agent.requests()).isEqualTo(1);

    agent.resetCounters();
    DeviceSession bounded =
        transport.open(
            new DeviceTarget(device, agent.address(), agent.port(), v2c("public"), null),
            Instant.now().plusMillis(300),
            new RequestPolicy(Duration.ofSeconds(2), 2, 100));
    long start = System.nanoTime();
    assertThatThrownBy(() -> bounded.get(List.of(uptime))).isInstanceOf(SnmpException.class);
    assertThat(Duration.ofNanos(System.nanoTime() - start)).isLessThan(Duration.ofMillis(1_200));
    assertThat(agent.requests()).isEqualTo(1);

    // sysUpTime and sysObjectID (two OIDs, a batch) of a device that answered a moment ago.
    List<Oid> reachability = List.of(uptime, SYS.append(2, 0));
    agent.dropAll(false);
    assertThat(session(new RequestPolicy(Duration.ofMillis(100), 1, 100, false)).get(reachability))
        .hasSize(2);
    agent.dropAll(true);
    agent.resetCounters();
    DeviceSession reachTwo = session(new RequestPolicy(Duration.ofMillis(100), 1, 100, false));
    assertThatThrownBy(() -> reachTwo.get(reachability))
        .isInstanceOfSatisfying(SnmpException.class, e -> assertThat(e.isTimeout()).isTrue());
    assertThat(agent.requests()).isEqualTo(2);
    agent.resetCounters();
    DeviceSession unresponsiveTwo =
        session(new RequestPolicy(Duration.ofMillis(100), 0, 100, false));
    assertThatThrownBy(() -> unresponsiveTwo.get(reachability))
        .isInstanceOfSatisfying(SnmpException.class, e -> assertThat(e.isTimeout()).isTrue());
    assertThat(agent.requests()).isEqualTo(1);
    // A data GET of the same batch runs docs/24 5.3: the batch again, then a single GET.
    agent.resetCounters();
    DeviceSession dataTwo = session(new RequestPolicy(Duration.ofMillis(100), 1, 100));
    assertThatThrownBy(() -> dataTwo.get(reachability))
        .isInstanceOfSatisfying(SnmpException.class, e -> assertThat(e.isTimeout()).isTrue());
    assertThat(agent.requests()).isEqualTo(6);
    assertThat(RequestPolicy.REACHABILITY.tunesGetBatch()).isFalse();
    assertThat(RequestPolicy.UNRESPONSIVE.tunesGetBatch()).isFalse();
    assertThat(RequestPolicy.DATA.tunesGetBatch()).isTrue();
  }

  @Test
  @DisplayName(
      "T-SV-300e one outstanding PDU per device address, and at most 20 requests per second per"
          + " device")
  void concurrencyAndRate() throws Exception {
    agent.delay(Duration.ofMillis(60));
    ExecutorService pool = Executors.newFixedThreadPool(2);
    try {
      List<CompletableFuture<Void>> runs = new ArrayList<>();
      for (int t = 0; t < 2; t++) {
        runs.add(
            CompletableFuture.runAsync(
                () -> {
                  try {
                    DeviceSession s = session(new RequestPolicy(Duration.ofMillis(500), 1, 100));
                    for (int i = 0; i < 3; i++) {
                      s.get(List.of(SYS.append(3, 0)));
                    }
                  } catch (SnmpException e) {
                    throw new IllegalStateException(e.reason(), e);
                  }
                },
                pool));
      }
      CompletableFuture.allOf(runs.toArray(new CompletableFuture<?>[0])).get(10, TimeUnit.SECONDS);
    } finally {
      pool.shutdownNow();
    }
    assertThat(agent.requests()).isEqualTo(6);
    assertThat(agent.maxConcurrent()).isEqualTo(1);

    agent.delay(Duration.ZERO);
    try (Snmp4jTransport rated =
        new Snmp4jTransport(
            new Snmp4jTransport.Settings(
                1, 1 << 20, SnmpSession.MAX_REQUESTS_PER_SECOND, Clock.systemUTC()))) {
      DeviceSession s = open(rated, UUID.randomUUID(), agent, v2c("public"), null, FAST);
      long start = System.nanoTime();
      for (int i = 0; i < 9; i++) {
        s.get(List.of(SYS.append(3, 0)));
      }
      // One token at once, then one every 50 ms: eight waits.
      assertThat(Duration.ofNanos(System.nanoTime() - start))
          .isGreaterThanOrEqualTo(Duration.ofMillis(350));
    }
  }

  @Test
  @DisplayName(
      "T-SV-300f an answer with another request id or a datagram that is not SNMP is ignored; the"
          + " retry gets the value")
  void mismatchedAndMalformed() throws SnmpException {
    Oid descr = SYS.append(1, 0);
    agent.wrongRequestIdNext(1);
    DeviceSession s = session(FAST);
    assertThat(s.get(List.of(descr)).get(0).value().bytes())
        .isEqualTo("Test switch".getBytes(StandardCharsets.UTF_8));
    assertThat(s.timeouts()).isEqualTo(1);
    assertThat(agent.requests()).isEqualTo(2);

    agent.resetCounters();
    agent.malformedNext(1);
    DeviceSession m = session(FAST);
    assertThat(m.get(List.of(descr))).hasSize(1);
    assertThat(m.timeouts()).isEqualTo(1);
    assertThat(agent.requests()).isEqualTo(2);
    assertThat(transport.stats().getTimeout()).isGreaterThanOrEqualTo(2);
    assertThat(transport.stats().varBinds()).isPositive();
  }
}
