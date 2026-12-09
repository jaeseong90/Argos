/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.ndm.trap;

import static io.argos.server.ndm.trap.TrapTestKit.device;
import static io.argos.server.ndm.trap.TrapTestKit.ip;
import static org.assertj.core.api.Assertions.assertThat;

import io.argos.server.integrations.spi.snmp.DeviceDirectory.DeviceRef;
import io.argos.server.integrations.spi.snmp.Oid;
import io.argos.server.integrations.spi.snmp.SnmpValue;
import io.argos.server.integrations.spi.snmp.VarBind;
import java.net.InetAddress;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/**
 * T-SV-343a~f: the device match of a notification (docs/24 section 8.4) in order: v3 engine ID, v1
 * agent-addr, {@code snmpTrapAddress.0}, UDP source = management or IP-MIB interface address; a
 * source that is the container gateway is marked {@code source_rewritten} and never matched by
 * address; the rest is unmatched (entity 0, bounded source list).
 */
@Tag("req:C-307")
class TrapMatcherTest {

  private static final Instant AT = Instant.parse("2026-12-08T10:00:00Z");
  private static final String LINK_DOWN = "1.3.6.1.6.3.1.1.5.3";
  private static final String ENGINE = "80001f8804a1b2c3d4e5f60718";

  private final DeviceRef engineDevice = device(11, "192.0.2.11", ENGINE);
  private final DeviceRef agentDevice = device(12, "192.0.2.12", null);
  private final DeviceRef addressDevice = device(13, "192.0.2.13", null);
  private final DeviceRef sourceDevice = device(14, "192.0.2.14", null);
  private final DeviceRef interfaceDevice = device(15, "192.0.2.15", null);
  private final TrapTestKit.Directory directory =
      new TrapTestKit.Directory()
          .add(engineDevice)
          .add(agentDevice)
          .add(addressDevice)
          .add(sourceDevice)
          .add(interfaceDevice)
          .interfaceAddress(interfaceDevice, "198.51.100.15");

  private ReceivedTrap trap(
      String source,
      @Nullable String engine,
      ReceivedTrap.@Nullable V1Fields v1,
      List<VarBind> varbinds) {
    return new ReceivedTrap(
        AT,
        ip(source),
        41000,
        engine != null ? TrapVersion.V3 : v1 != null ? TrapVersion.V1 : TrapVersion.V2C,
        UUID.randomUUID(),
        engine,
        false,
        false,
        Oid.parse(LINK_DOWN),
        100L,
        v1,
        varbinds,
        false);
  }

  private static VarBind trapAddress(String address) {
    return new VarBind(
        Oid.parse("1.3.6.1.6.3.18.1.3.0"), SnmpValue.ipAddress(ip(address).getAddress()));
  }

  @Test
  @DisplayName("T-SV-343a a v3 trap matches by its authoritative engine ID first")
  void engineId() {
    TrapMatcher m = new TrapMatcher(() -> directory, null);
    // The source is another device's address: the engine ID wins.
    TrapMatcher.Match r = m.match(trap("192.0.2.14", ENGINE, null, List.of()));
    assertThat(r.device()).isEqualTo(engineDevice);
    assertThat(r.method()).isEqualTo(MatchMethod.ENGINE_ID);
    // An unknown engine ID falls through to the source.
    TrapMatcher.Match other = m.match(trap("192.0.2.14", "80001f8804ffff", null, List.of()));
    assertThat(other.device()).isEqualTo(sourceDevice);
    assertThat(other.method()).isEqualTo(MatchMethod.SOURCE);
  }

  @Test
  @DisplayName("T-SV-343b a v1 trap matches by its agent-addr before the source")
  void agentAddr() {
    TrapMatcher m = new TrapMatcher(() -> directory, null);
    ReceivedTrap.V1Fields v1 =
        new ReceivedTrap.V1Fields(Oid.parse("1.3.6.1.4.1.99999"), 2, 0, ip("192.0.2.12"));
    TrapMatcher.Match r = m.match(trap("192.0.2.14", null, v1, List.of()));
    assertThat(r.device()).isEqualTo(agentDevice);
    assertThat(r.method()).isEqualTo(MatchMethod.AGENT_ADDR);
    // agent-addr 0.0.0.0 is stored as null and skipped.
    ReceivedTrap.V1Fields none =
        new ReceivedTrap.V1Fields(Oid.parse("1.3.6.1.4.1.99999"), 2, 0, null);
    assertThat(m.match(trap("192.0.2.14", null, none, List.of())).method())
        .isEqualTo(MatchMethod.SOURCE);
  }

  @Test
  @DisplayName("T-SV-343c snmpTrapAddress.0 matches before the source")
  void trapAddressVarbind() {
    TrapMatcher m = new TrapMatcher(() -> directory, null);
    TrapMatcher.Match r =
        m.match(trap("192.0.2.14", null, null, List.of(trapAddress("192.0.2.13"))));
    assertThat(r.device()).isEqualTo(addressDevice);
    assertThat(r.method()).isEqualTo(MatchMethod.TRAP_ADDRESS);
    assertThat(TrapMatcher.trapAddress(List.of(trapAddress("192.0.2.13"))))
        .isEqualTo(ip("192.0.2.13"));
    // A wrongly typed value is no address.
    assertThat(
            TrapMatcher.trapAddress(
                List.of(
                    new VarBind(Oid.parse("1.3.6.1.6.3.18.1.3.0"), SnmpValue.text("192.0.2.13")))))
        .isNull();
  }

  @Test
  @DisplayName("T-SV-343d the UDP source matches the management address, then an IP-MIB address")
  void source() {
    TrapMatcher m = new TrapMatcher(() -> directory, null);
    TrapMatcher.Match byManagement = m.match(trap("192.0.2.14", null, null, List.of()));
    assertThat(byManagement.device()).isEqualTo(sourceDevice);
    assertThat(byManagement.method()).isEqualTo(MatchMethod.SOURCE);
    TrapMatcher.Match byInterface = m.match(trap("198.51.100.15", null, null, List.of()));
    assertThat(byInterface.device()).isEqualTo(interfaceDevice);
    assertThat(byInterface.method()).isEqualTo(MatchMethod.SOURCE);
    // Two devices with one address: ambiguous, no match.
    DeviceRef twin = device(16, "192.0.2.14", null);
    TrapTestKit.Directory dup = new TrapTestKit.Directory().add(sourceDevice).add(twin);
    assertThat(new TrapMatcher(() -> dup, null).match(trap("192.0.2.14", null, null, List.of())))
        .extracting(TrapMatcher.Match::method)
        .isEqualTo(MatchMethod.UNMATCHED);
  }

  @Test
  @DisplayName(
      "T-SV-343e a source that is the container gateway is source_rewritten and skips step 4")
  void gateway() {
    // /proc/net/route: the default route's gateway 172.17.0.1 (little-endian hex 010011AC).
    InetAddress gw =
        ContainerGateway.parse(
            List.of(
                "Iface\tDestination\tGateway \tFlags\tRefCnt\tUse\tMetric\tMask",
                "eth0\t000011AC\t00000000\t0001\t0\t0\t0\t0000FFFF",
                "eth0\t00000000\t010011AC\t0003\t0\t0\t0\t00000000"));
    assertThat(gw).isEqualTo(ip("172.17.0.1"));
    assertThat(ContainerGateway.parse(List.of("Iface\tDestination\tGateway \tFlags"))).isNull();
    assertThat(ContainerGateway.read(java.nio.file.Path.of("no-such-route-file"))).isNull();

    DeviceRef atGateway = device(17, "172.17.0.1", null);
    TrapTestKit.Directory dir =
        new TrapTestKit.Directory().add(atGateway).add(engineDevice).add(addressDevice);
    TrapMatcher m = new TrapMatcher(() -> dir, gw);
    TrapMatcher.Match bySource = m.match(trap("172.17.0.1", null, null, List.of()));
    assertThat(bySource.device()).as("never matched by a rewritten source").isNull();
    assertThat(bySource.method()).isEqualTo(MatchMethod.UNMATCHED);
    assertThat(bySource.sourceRewritten()).isTrue();
    TrapMatcher.Match byEngine = m.match(trap("172.17.0.1", ENGINE, null, List.of()));
    assertThat(byEngine.device()).isEqualTo(engineDevice);
    assertThat(byEngine.sourceRewritten()).isTrue();
    TrapMatcher.Match byVarbind =
        m.match(trap("172.17.0.1", null, null, List.of(trapAddress("192.0.2.13"))));
    assertThat(byVarbind.method()).isEqualTo(MatchMethod.TRAP_ADDRESS);
    assertThat(byVarbind.sourceRewritten()).isTrue();
    // Without a known gateway nothing is marked.
    assertThat(new TrapMatcher(() -> dir, null).match(trap("172.17.0.1", null, null, List.of())))
        .extracting(TrapMatcher.Match::sourceRewritten)
        .isEqualTo(false);
  }

  @Test
  @DisplayName("T-SV-343f unmatched: entity 0 and no namespace, a bounded list of the top sources")
  void unmatched() {
    TrapTestKit.Recorder rec = new TrapTestKit.Recorder();
    TrapProcessor p =
        TrapTestKit.processor(
            directory,
            null,
            TrapTestKit.builtin(),
            rec,
            new TrapCounters(null),
            io.argos.server.ndm.NdmPrivacy.Mode.MASKED,
            TrapTestKit.clock(AT));
    p.process(TrapTestKit.v2c(AT, "203.0.113.9", LINK_DOWN, List.of()));
    p.process(
        TrapTestKit.v2c(AT.plusSeconds(1), "203.0.113.9", "1.3.6.1.4.1.99999.0.1", List.of()));
    p.process(TrapTestKit.v2c(AT, "203.0.113.8", LINK_DOWN, List.of()));
    assertThat(rec.rows).hasSize(3);
    assertThat(rec.rows)
        .allSatisfy(
            r -> {
              assertThat(r.deviceEntityId()).isZero();
              assertThat(r.namespace()).isEmpty();
              assertThat(r.matchMethod()).isEqualTo(MatchMethod.UNMATCHED);
            });
    assertThat(rec.events).isEmpty();
    assertThat(rec.polls).isEmpty();
    List<UnmatchedSources.Source> top = p.unmatched().top(10);
    assertThat(top)
        .extracting(s -> s.source().getHostAddress())
        .containsExactly("203.0.113.9", "203.0.113.8");
    assertThat(top.get(0).count()).isEqualTo(2);
    assertThat(top.get(0).lastTrapOid()).isEqualTo("1.3.6.1.4.1.99999.0.1");

    UnmatchedSources bounded = new UnmatchedSources(3);
    for (int i = 1; i <= 10; i++) {
      bounded.add(ip("203.0.113." + i), AT, LINK_DOWN, false);
    }
    assertThat(bounded.top(100)).hasSize(3);
    assertThat(bounded.top(100))
        .extracting(s -> s.source().getHostAddress())
        .containsExactlyInAnyOrder("203.0.113.8", "203.0.113.9", "203.0.113.10");
    assertThat(TrapLimits.UNMATCHED_SOURCES).isEqualTo(1_000);
  }
}
