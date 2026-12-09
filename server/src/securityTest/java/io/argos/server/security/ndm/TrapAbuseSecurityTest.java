/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.security.ndm;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import io.argos.server.integrations.spi.snmp.AddressRange;
import io.argos.server.integrations.spi.snmp.AuthProtocol;
import io.argos.server.integrations.spi.snmp.DeviceDirectory;
import io.argos.server.integrations.spi.snmp.Oid;
import io.argos.server.integrations.spi.snmp.PrivProtocol;
import io.argos.server.integrations.spi.snmp.SecretBytes;
import io.argos.server.integrations.spi.snmp.SnmpCredential;
import io.argos.server.integrations.spi.snmp.SnmpPollTrigger;
import io.argos.server.integrations.spi.snmp.SnmpVersion;
import io.argos.server.integrations.spi.snmp.VarBind;
import io.argos.server.ndm.NdmPrivacy;
import io.argos.server.ndm.snmp4j.trap.Snmp4jTrapReceiverFactory;
import io.argos.server.ndm.trap.SourceGate;
import io.argos.server.ndm.trap.TrapCounters;
import io.argos.server.ndm.trap.TrapDefinitions;
import io.argos.server.ndm.trap.TrapLimits;
import io.argos.server.ndm.trap.TrapMatcher;
import io.argos.server.ndm.trap.TrapProcessor;
import io.argos.server.ndm.trap.TrapReceiver;
import io.argos.server.ndm.trap.TrapRecord;
import io.argos.server.ndm.trap.TrapResult;
import io.argos.server.ndm.trap.UnmatchedSources;
import io.argos.server.testing.snmp.FakeTrapSender;
import io.argos.server.testing.snmp.FakeTrapSender.V3User;
import java.lang.management.ManagementFactory;
import java.lang.management.MemoryMXBean;
import java.net.InetAddress;
import java.net.UnknownHostException;
import java.security.SecureRandom;
import java.time.Clock;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/**
 * T-SEC-119a~f: abuse of the SNMP trap listener (SEC-123, docs/24 section 8.3) on the loopback, the
 * SNMP4J core as the attacker: a flooding source is rate limited before decoding while another
 * device's trap is processed within 5 seconds; oversized datagrams and 129 varbinds are refused;
 * forged communities get no datagram back; v3 traps under random engine IDs are bounded by the
 * localization rate; an inform answer is never longer than the inform; a flood leaves the heap
 * bounded. Secrets are random per run.
 */
@Tag("req:SEC-123")
@Tag("req:C-307")
class TrapAbuseSecurityTest {

  private static final SecureRandom RANDOM = new SecureRandom();
  private static final Oid LINK_DOWN = Oid.parse("1.3.6.1.6.3.1.1.5.3");
  private static final Duration WAIT = Duration.ofSeconds(10);

  private final List<AutoCloseable> closing = new ArrayList<>();
  private final TrapCounters counters = new TrapCounters(null);
  private final List<TrapRecord> rows = new CopyOnWriteArrayList<>();
  private final String engineHex = HexFormat.of().formatHex(FakeTrapSender.randomEngineId());

  @AfterEach
  void close() throws Exception {
    for (int i = closing.size() - 1; i >= 0; i--) {
      closing.get(i).close();
    }
  }

  private static String secret(String prefix) {
    byte[] b = new byte[12];
    RANDOM.nextBytes(b);
    return prefix + HexFormat.of().formatHex(b);
  }

  private static InetAddress ip(String literal) {
    try {
      return InetAddress.getByName(literal);
    } catch (UnknownHostException e) {
      throw new IllegalArgumentException(e);
    }
  }

  private static SnmpCredential community(String community) {
    return new SnmpCredential(
        UUID.randomUUID(),
        "trap-v2c",
        SnmpVersion.V2C,
        false,
        true,
        List.of(AddressRange.parse("127.0.0.0/8")),
        SecretBytes.ofUtf8(community),
        null,
        null,
        null,
        null,
        null,
        null,
        100);
  }

  private static SnmpCredential v3(String user, String auth, String priv) {
    return new SnmpCredential(
        UUID.randomUUID(),
        "trap-v3",
        SnmpVersion.V3,
        false,
        true,
        List.of(AddressRange.parse("127.0.0.0/8")),
        null,
        user,
        AuthProtocol.SHA256,
        SecretBytes.ofUtf8(auth),
        PrivProtocol.AES128,
        SecretBytes.ofUtf8(priv),
        null,
        100);
  }

  /** A started processor (no device directory: every trap unmatched) storing into {@link #rows}. */
  private TrapProcessor processor() {
    TrapDefinitions definitions = new TrapDefinitions(null, null);
    definitions.refresh();
    TrapProcessor p =
        new TrapProcessor(
            definitions,
            new TrapMatcher(() -> DeviceDirectory.EMPTY, null),
            new UnmatchedSources(),
            r -> rows.add(r),
            counters,
            () -> NdmPrivacy.Mode.MASKED,
            null,
            e -> {},
            SnmpPollTrigger.NOOP,
            Clock.systemUTC());
    p.start();
    closing.add(p);
    return p;
  }

  private TrapReceiver open(SourceGate gate, TrapReceiver.Handler handler, SnmpCredential... creds)
      throws Exception {
    TrapReceiver r =
        new Snmp4jTrapReceiverFactory(Clock.systemUTC())
            .open(
                new TrapReceiver.Config(
                    InetAddress.getLoopbackAddress(),
                    0,
                    4 << 20,
                    engineHex,
                    () -> 1,
                    () -> 10L,
                    gate,
                    counters,
                    handler),
                List.of(creds));
    closing.add(r);
    return r;
  }

  private FakeTrapSender sender(String bind, int port) {
    FakeTrapSender s = new FakeTrapSender(ip(bind), InetAddress.getLoopbackAddress(), port);
    closing.add(s);
    return s;
  }

  /** A gate whose per-source limits do not interfere (tests of other limits). */
  private static SourceGate unlimited() {
    return new SourceGate(System::nanoTime, 1e6, 1_000_000, 1e6, 1_000_000, 10_000);
  }

  @Test
  @DisplayName(
      "T-SEC-119a a flooding source is rate limited; another device's trap is processed in ≤ 5 s")
  void flood() throws Exception {
    String c = secret("c-");
    TrapReceiver r = open(new SourceGate(), processor(), community(c));
    FakeTrapSender attacker = sender("127.0.0.1", r.port());
    FakeTrapSender device = sender("127.0.0.3", r.port());
    Thread flood =
        new Thread(
            () -> {
              for (int i = 0; i < 3_000; i++) {
                attacker.v2cTrap(
                    c, LINK_DOWN, List.of(FakeTrapSender.integer("1.3.6.1.2.1.2.2.1.1." + i, i)));
              }
            },
            "trap-flood");
    flood.start();
    await().atMost(WAIT).until(() -> counters.total(TrapResult.RATE_LIMITED) > 100);
    long sentAt = System.nanoTime();
    device.v2cTrap(c, Oid.parse("1.3.6.1.4.1.99999.0.5"), List.of());
    await()
        .atMost(Duration.ofSeconds(5))
        .until(
            () ->
                rows.stream()
                    .anyMatch(
                        row ->
                            row.source().equals(ip("127.0.0.3"))
                                && row.trapOid().equals("1.3.6.1.4.1.99999.0.5")));
    long tookMs = (System.nanoTime() - sentAt) / 1_000_000;
    flood.join(60_000);
    assertThat(tookMs).isLessThanOrEqualTo(5_000);
    // 200 burst + 20/s: most of the 3,000 were dropped before decoding.
    assertThat(counters.total(TrapResult.RATE_LIMITED)).isGreaterThan(2_000);
    assertThat(counters.total(TrapResult.ACCEPTED)).isLessThan(1_000);
  }

  @Test
  @DisplayName("T-SEC-119b datagrams over 16 KiB and notifications of 129 varbinds are refused")
  void oversized() throws Exception {
    String c = secret("c-");
    List<Object> taken = new CopyOnWriteArrayList<>();
    TrapReceiver r = open(unlimited(), t -> taken.add(t), community(c));
    FakeTrapSender s = sender("127.0.0.1", r.port());
    FakeTrapSender.raw(
        ip("127.0.0.1"), ip("127.0.0.1"), r.port(), new byte[TrapLimits.PACKET_MAX_BYTES + 1]);
    FakeTrapSender.raw(ip("127.0.0.1"), ip("127.0.0.1"), r.port(), new byte[60_000]);
    await().atMost(WAIT).until(() -> counters.total(TrapResult.TOO_BIG) == 2);
    // sysUpTime.0 + snmpTrapOID.0 + 126 = 128 varbinds: taken; one more: refused.
    List<VarBind> v126 = new ArrayList<>();
    for (int i = 0; i < 126; i++) {
      v126.add(FakeTrapSender.integer("1.3.6.1.4.1.99999.1." + i, i));
    }
    s.v2cTrap(c, LINK_DOWN, v126);
    await().atMost(WAIT).until(() -> taken.size() == 1);
    List<VarBind> v127 = new ArrayList<>(v126);
    v127.add(FakeTrapSender.integer("1.3.6.1.4.1.99999.1.126", 126));
    s.v2cTrap(c, LINK_DOWN, v127);
    await().atMost(WAIT).until(() -> counters.total(TrapResult.TOO_BIG) == 3);
    assertThat(taken).hasSize(1);
    assertThat(TrapLimits.VARBINDS_MAX).isEqualTo(128);
  }

  @Test
  @DisplayName("T-SEC-119c forged communities: not one datagram is sent back")
  void forgedCommunities() throws Exception {
    String c = secret("c-");
    TrapReceiver r = open(unlimited(), t -> true, community(c));
    FakeTrapSender s = sender("127.0.0.1", r.port());
    for (int i = 0; i < 200; i++) {
      s.v2cInform(secret("forged-"), LINK_DOWN, List.of(), Duration.ofMillis(5));
      s.v1Trap(secret("forged-"), Oid.parse("1.3.6.1.4.1.99999"), 0, 0, null, 1, List.of());
    }
    await().atMost(WAIT).until(() -> counters.total(TrapResult.UNKNOWN_COMMUNITY) == 400);
    Thread.sleep(500);
    assertThat(s.datagramsReceived()).isZero();
    assertThat(counters.total(TrapResult.ACCEPTED)).isZero();
  }

  @Test
  @DisplayName(
      "T-SEC-119d v3 traps under random engine IDs: new localizations ≤ 50/s, the rest refused")
  void randomEngineIds() throws Exception {
    String auth = secret("a-");
    String priv = secret("p-");
    TrapReceiver r = open(unlimited(), t -> true, v3("victim", auth, priv));
    FakeTrapSender s = sender("127.0.0.1", r.port());
    V3User user = new V3User("victim", AuthProtocol.SHA256, auth, PrivProtocol.AES128, priv);
    int n = 600;
    long start = System.nanoTime();
    for (int i = 0; i < n; i++) {
      s.v3Trap(user, FakeTrapSender.randomEngineId(), LINK_DOWN, List.of());
    }
    await()
        .atMost(Duration.ofSeconds(30))
        .until(
            () ->
                counters.total(TrapResult.ACCEPTED) + counters.total(TrapResult.AUTH_FAILED) >= n);
    double seconds = (System.nanoTime() - start) / 1e9;
    long accepted = counters.total(TrapResult.ACCEPTED);
    long allowed =
        (long) TrapLimits.LOCALIZATIONS_PER_SECOND
            + (long) Math.ceil(TrapLimits.LOCALIZATIONS_PER_SECOND * seconds)
            + 5;
    assertThat(accepted).as("accepted in %.2f s", seconds).isLessThanOrEqualTo(allowed);
    assertThat(accepted).isPositive();
    assertThat(counters.total(TrapResult.AUTH_FAILED)).isEqualTo(n - accepted);
    assertThat(s.datagramsReceived()).as("no report to unauthenticated engines").isZero();
  }

  @Test
  @DisplayName("T-SEC-119e an inform answer is never longer than the inform")
  void noAmplification() throws Exception {
    String c = secret("c-");
    String auth = secret("a-");
    String priv = secret("p-");
    TrapReceiver r = open(unlimited(), t -> true, community(c), v3("informer", auth, priv));
    FakeTrapSender s = sender("127.0.0.1", r.port());
    for (int i = 0; i < 5; i++) {
      List<VarBind> vbs = new ArrayList<>();
      for (int j = 0; j < i * 10; j++) {
        vbs.add(FakeTrapSender.text("1.3.6.1.4.1.99999.2." + j, "x".repeat(j)));
      }
      assertThat(s.v2cInform(c, LINK_DOWN, vbs, WAIT)).isNotNull();
    }
    V3User user = new V3User("informer", AuthProtocol.SHA256, auth, PrivProtocol.AES128, priv);
    assertThat(s.v3Inform(user, engineHex, LINK_DOWN, List.of(), WAIT)).isNotNull();
    List<Integer> sent = s.sentLengths();
    List<Integer> got = s.receivedLengths();
    assertThat(got).isNotEmpty();
    int largestRequest = sent.stream().mapToInt(Integer::intValue).max().orElseThrow();
    assertThat(got).allSatisfy(len -> assertThat(len).isLessThanOrEqualTo(largestRequest));
    // The v2c answers come one per inform, each no longer than its inform.
    for (int i = 0; i < 5; i++) {
      assertThat(got.get(i)).isLessThanOrEqualTo(sent.get(i));
    }
  }

  @Test
  @DisplayName("T-SEC-119f a flood of accepted notifications leaves the heap bounded")
  void heapBound() throws Exception {
    String c = secret("c-");
    TrapProcessor p = processor();
    TrapReceiver r = open(unlimited(), p, community(c));
    FakeTrapSender s = sender("127.0.0.1", r.port());
    MemoryMXBean memory = ManagementFactory.getMemoryMXBean();
    System.gc();
    long before = memory.getHeapMemoryUsage().getUsed();
    String big = "v".repeat(900);
    for (int i = 0; i < 20_000; i++) {
      s.v2cTrap(
          c,
          Oid.parse("1.3.6.1.4.1.99999.0." + (i % 5_000)),
          List.of(FakeTrapSender.text("1.3.6.1.4.1.99999.3.1.0", big + i)));
    }
    // Wait until everything that arrived was handled (UDP may drop some under load).
    long[] last = {-1};
    await()
        .atMost(Duration.ofSeconds(60))
        .pollInterval(Duration.ofSeconds(1))
        .until(
            () -> {
              long t = counters.total(TrapResult.ACCEPTED) + counters.total(TrapResult.QUEUE_FULL);
              boolean stable = t == last[0] && p.queueDepth() == 0;
              last[0] = t;
              return stable;
            });
    assertThat(counters.total(TrapResult.ACCEPTED)).isPositive();
    System.gc();
    long after = memory.getHeapMemoryUsage().getUsed();
    long grownMiB = Math.max(0, after - before) / (1024 * 1024);
    // Bounded by the queue (10,000 notifications, 32 MiB), the repeat windows (10,000 keys) and
    // the rows held by this test's sink (16 KiB values at most each).
    assertThat(p.queueDepth()).isLessThanOrEqualTo(TrapLimits.QUEUE);
    assertThat(grownMiB).as("heap growth in MiB").isLessThan(256);
  }
}
