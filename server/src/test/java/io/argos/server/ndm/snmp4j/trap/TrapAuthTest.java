/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.ndm.snmp4j.trap;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import io.argos.server.integrations.spi.snmp.AuthProtocol;
import io.argos.server.integrations.spi.snmp.Oid;
import io.argos.server.integrations.spi.snmp.PrivProtocol;
import io.argos.server.integrations.spi.snmp.SnmpCredential;
import io.argos.server.integrations.spi.snmp.VarBind;
import io.argos.server.ndm.trap.ReceivedTrap;
import io.argos.server.ndm.trap.SourceGate;
import io.argos.server.ndm.trap.TrapCounters;
import io.argos.server.ndm.trap.TrapLimits;
import io.argos.server.ndm.trap.TrapReceiver;
import io.argos.server.ndm.trap.TrapResult;
import io.argos.server.ndm.trap.TrapTestKit;
import io.argos.server.ndm.trap.TrapVersion;
import io.argos.server.testing.snmp.FakeTrapSender;
import io.argos.server.testing.snmp.FakeTrapSender.V3User;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.io.IOException;
import java.net.InetAddress;
import java.time.Clock;
import java.time.Duration;
import java.util.HexFormat;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/**
 * T-SV-341a~f: authentication of the trap listener (docs/24 section 8.2, SEC-123) with the SNMP4J
 * core sending on the loopback: v1/v2c community and source scope, silence towards unknown
 * communities and users, v3 traps localized to the sender's engine (cached), noAuthNoPriv refused
 * and authNoPriv flagged, informs answered only to authenticated senders and only with Argos's
 * engine ID, and the result counter {@code argos_ndm_traps_total{result}}. Secrets are random per
 * run.
 */
@Tag("req:C-307")
@Tag("req:SEC-123")
class TrapAuthTest {

  private static final InetAddress LO = InetAddress.getLoopbackAddress();
  private static final Oid LINK_DOWN = Oid.parse("1.3.6.1.6.3.1.1.5.3");
  private static final Duration WAIT = Duration.ofSeconds(5);

  private final SimpleMeterRegistry registry = new SimpleMeterRegistry();
  private final TrapCounters counters = new TrapCounters(registry);
  private final List<ReceivedTrap> received = new CopyOnWriteArrayList<>();
  private final String engineHex = HexFormat.of().formatHex(FakeTrapSender.randomEngineId());
  private Snmp4jTrapReceiver receiver;
  private FakeTrapSender sender;

  private void open(SnmpCredential... credentials) throws IOException {
    TrapReceiver.Config config =
        new TrapReceiver.Config(
            LO,
            0,
            1 << 20,
            engineHex,
            () -> 3,
            () -> 1_000L,
            new SourceGate(),
            counters,
            t -> {
              received.add(t);
              return true;
            });
    receiver =
        new Snmp4jTrapReceiver(config, List.of(credentials), Clock.systemUTC(), System::nanoTime);
    sender = FakeTrapSender.loopback(receiver.port());
  }

  @AfterEach
  void close() {
    if (sender != null) {
      sender.close();
    }
    if (receiver != null) {
      receiver.close();
    }
  }

  private void awaitCount(TrapResult result, long n) {
    await().atMost(WAIT).until(() -> counters.total(result) >= n);
  }

  @Test
  @DisplayName("T-SV-341a v1/v2c: the community of a trap credential and a source in its scope")
  void communityAndScope() throws Exception {
    String community = TrapTestKit.secret("c-");
    String elsewhere = TrapTestKit.secret("e-");
    open(
        TrapTestKit.community(community, "127.0.0.0/8"),
        TrapTestKit.community(elsewhere, "192.0.2.0/24"));
    sender.v2cTrap(
        community, LINK_DOWN, List.of(FakeTrapSender.integer("1.3.6.1.2.1.2.2.1.1.3", 3)));
    awaitCount(TrapResult.ACCEPTED, 1);
    assertThat(received)
        .singleElement()
        .satisfies(
            t -> {
              assertThat(t.version()).isEqualTo(TrapVersion.V2C);
              assertThat(t.trapOid()).isEqualTo(LINK_DOWN);
              assertThat(t.varbinds())
                  .extracting(VarBind::oid)
                  .containsExactly(Oid.parse("1.3.6.1.2.1.2.2.1.1.3"));
            });
    sender.v1Trap(community, Oid.parse("1.3.6.1.4.1.99999"), 2, 0, null, 77, List.of());
    awaitCount(TrapResult.ACCEPTED, 2);
    assertThat(received.get(1).version()).isEqualTo(TrapVersion.V1);
    // The right community of a credential whose scope does not hold the source.
    sender.v2cTrap(elsewhere, LINK_DOWN, List.of());
    awaitCount(TrapResult.UNKNOWN_COMMUNITY, 1);
    assertThat(received).hasSize(2);
  }

  @Test
  @DisplayName("T-SV-341b unknown communities and users get no answer at all")
  void silence() throws Exception {
    String community = TrapTestKit.secret("c-");
    String auth = TrapTestKit.secret("a-");
    open(
        TrapTestKit.community(community, "127.0.0.0/8"),
        TrapTestKit.v3("known", AuthProtocol.SHA256, auth, null, null));
    assertThat(
            sender.v2cInform(
                TrapTestKit.secret("wrong-"), LINK_DOWN, List.of(), Duration.ofMillis(800)))
        .isNull();
    awaitCount(TrapResult.UNKNOWN_COMMUNITY, 1);
    V3User stranger = new V3User("stranger", AuthProtocol.SHA256, auth, null, null);
    assertThat(sender.v3Inform(stranger, engineHex, LINK_DOWN, List.of(), Duration.ofMillis(800)))
        .isNull();
    sender.v3Trap(stranger, LINK_DOWN, List.of());
    awaitCount(TrapResult.AUTH_FAILED, 2);
    // A known user with a wrong passphrase: no report either.
    V3User wrong = new V3User("known", AuthProtocol.SHA256, TrapTestKit.secret("x-"), null, null);
    assertThat(sender.v3Inform(wrong, engineHex, LINK_DOWN, List.of(), Duration.ofMillis(800)))
        .isNull();
    awaitCount(TrapResult.AUTH_FAILED, 3);
    Thread.sleep(300);
    assertThat(sender.datagramsReceived()).as("datagrams sent back").isZero();
    assertThat(received).isEmpty();
  }

  @Test
  @DisplayName(
      "T-SV-341c v3 traps: keys localized to the sender's engine ID once, then from the cache")
  void v3Trap() throws Exception {
    String auth = TrapTestKit.secret("a-");
    String priv = TrapTestKit.secret("p-");
    open(TrapTestKit.v3("trapper", AuthProtocol.SHA256, auth, PrivProtocol.AES128, priv));
    V3User user = new V3User("trapper", AuthProtocol.SHA256, auth, PrivProtocol.AES128, priv);
    sender.v3Trap(user, LINK_DOWN, List.of(FakeTrapSender.text("1.3.6.1.2.1.2.2.1.2.3", "Gi0/3")));
    awaitCount(TrapResult.ACCEPTED, 1);
    ReceivedTrap t = received.get(0);
    assertThat(t.version()).isEqualTo(TrapVersion.V3);
    assertThat(t.engineIdHex()).isEqualTo(sender.engineIdHex());
    assertThat(t.authNoPriv()).isFalse();
    assertThat(t.inform()).isFalse();
    assertThat(receiver.cachedKeys()).isEqualTo(1);
    sender.v3Trap(user, LINK_DOWN, List.of());
    awaitCount(TrapResult.ACCEPTED, 2);
    assertThat(receiver.cachedKeys()).as("no second localization").isEqualTo(1);
    // Another sender engine: a second entry.
    sender.v3Trap(user, FakeTrapSender.randomEngineId(), LINK_DOWN, List.of());
    awaitCount(TrapResult.ACCEPTED, 3);
    assertThat(receiver.cachedKeys()).isEqualTo(2);
    assertThat(TrapLimits.LOCALIZED_KEYS).isEqualTo(10_000);
    assertThat(TrapLimits.ENGINES_TRACKED).isEqualTo(10_000);
  }

  @Test
  @DisplayName("T-SV-341d v3 noAuthNoPriv is refused, authNoPriv is accepted with a flag")
  void securityLevels() throws Exception {
    String auth = TrapTestKit.secret("a-");
    open(TrapTestKit.v3("authonly", AuthProtocol.SHA256, auth, null, null));
    sender.v3Trap(new V3User("authonly", null, null, null, null), LINK_DOWN, List.of());
    awaitCount(TrapResult.AUTH_FAILED, 1);
    assertThat(received).isEmpty();
    sender.v3Trap(
        new V3User("authonly", AuthProtocol.SHA256, auth, null, null), LINK_DOWN, List.of());
    awaitCount(TrapResult.ACCEPTED, 1);
    assertThat(received.get(0).authNoPriv()).isTrue();
  }

  @Test
  @DisplayName(
      "T-SV-341e informs: answered to authenticated senders with Argos's engine ID, never longer")
  void informs() throws Exception {
    String community = TrapTestKit.secret("c-");
    String auth = TrapTestKit.secret("a-");
    String priv = TrapTestKit.secret("p-");
    open(
        TrapTestKit.community(community, "127.0.0.0/8"),
        TrapTestKit.v3(
            "informer", AuthProtocol.SHA512, auth, PrivProtocol.AES256_BLUMENTHAL, priv));
    List<VarBind> v2 =
        sender.v2cInform(
            community,
            LINK_DOWN,
            List.of(FakeTrapSender.integer("1.3.6.1.2.1.2.2.1.1.5", 5)),
            WAIT);
    assertThat(v2).as("v2c inform answered").isNotNull();
    assertThat(v2).extracting(VarBind::oid).contains(Oid.parse("1.3.6.1.2.1.2.2.1.1.5"));
    V3User user =
        new V3User("informer", AuthProtocol.SHA512, auth, PrivProtocol.AES256_BLUMENTHAL, priv);
    List<VarBind> v3 = sender.v3Inform(user, engineHex, LINK_DOWN, List.of(), WAIT);
    assertThat(v3).as("v3 inform answered after the time window report").isNotNull();
    await().atMost(WAIT).until(() -> received.size() == 2);
    assertThat(received).allSatisfy(t -> assertThat(t.inform()).isTrue());
    ReceivedTrap v3Received = received.get(1);
    assertThat(v3Received.version()).isEqualTo(TrapVersion.V3);
    assertThat(v3Received.engineIdHex()).as("an inform's engine is Argos's").isNull();
    // A sender that targets another engine ID gets nothing back (no answer, no report) and the
    // inform is not taken.
    int back = sender.datagramsReceived();
    assertThat(
            sender.v3Inform(
                user,
                HexFormat.of().formatHex(FakeTrapSender.randomEngineId()),
                LINK_DOWN,
                List.of(),
                Duration.ofMillis(800)))
        .isNull();
    assertThat(sender.datagramsReceived()).as("datagrams sent back").isEqualTo(back);
    assertThat(received).hasSize(2);
  }

  @Test
  @DisplayName("T-SV-341f argos_ndm_traps_total{result} counts each datagram once by result")
  void counter() throws Exception {
    String community = TrapTestKit.secret("c-");
    open(TrapTestKit.community(community, "127.0.0.0/8"));
    sender.v2cTrap(community, LINK_DOWN, List.of());
    sender.v2cTrap(TrapTestKit.secret("w-"), LINK_DOWN, List.of());
    FakeTrapSender.raw(LO, LO, receiver.port(), new byte[] {0x30, 0x06, 0x02, 0x01, 0x07, 0, 0, 0});
    FakeTrapSender.raw(LO, LO, receiver.port(), new byte[TrapLimits.PACKET_MAX_BYTES + 1]);
    awaitCount(TrapResult.ACCEPTED, 1);
    awaitCount(TrapResult.UNKNOWN_COMMUNITY, 1);
    awaitCount(TrapResult.MALFORMED, 1);
    awaitCount(TrapResult.TOO_BIG, 1);
    for (TrapResult r :
        List.of(
            TrapResult.ACCEPTED,
            TrapResult.UNKNOWN_COMMUNITY,
            TrapResult.MALFORMED,
            TrapResult.TOO_BIG)) {
      assertThat(registry.get("argos.ndm.traps").tag("result", r.label()).counter().count())
          .as(r.label())
          .isEqualTo(1.0);
    }
    assertThat(registry.get("argos.ndm.traps").counters()).hasSize(TrapResult.values().length);
    assertThat(List.of(TrapResult.values()).stream().map(TrapResult::label).toList())
        .containsExactly(
            "accepted",
            "rate_limited",
            "too_big",
            "auth_failed",
            "unknown_community",
            "malformed",
            "queue_full",
            "store_failed",
            "deduplicated");
  }
}
