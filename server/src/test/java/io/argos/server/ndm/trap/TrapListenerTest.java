/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.ndm.trap;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import io.argos.server.auth.AuthTestProperties;
import io.argos.server.config.ArgosProperties;
import io.argos.server.integrations.spi.snmp.AuthProtocol;
import io.argos.server.integrations.spi.snmp.DeviceDirectory;
import io.argos.server.integrations.spi.snmp.NdmSink;
import io.argos.server.integrations.spi.snmp.Oid;
import io.argos.server.integrations.spi.snmp.PrivProtocol;
import io.argos.server.integrations.spi.snmp.SnmpCredential;
import io.argos.server.integrations.spi.snmp.SnmpPollTrigger;
import io.argos.server.integrations.spi.snmp.TrapSecurity;
import io.argos.server.metricstore.api.MetricSink;
import io.argos.server.ndm.NdmPrivacy;
import io.argos.server.ndm.snmp4j.notify.EngineBoots;
import io.argos.server.ndm.snmp4j.trap.Snmp4jTrapReceiverFactory;
import io.argos.server.storage.postgres.ndm.NdmSettingsRepository;
import io.argos.server.storage.postgres.ndm.NdmTrapOverrideRepository;
import io.argos.server.testing.snmp.FakeTrapSender;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.support.StaticListableBeanFactory;

/**
 * T-SV-340a~d: the trap listener (docs/24 section 8.1): off by default, bound and closed by the
 * settings without a restart, v1, v2c and v3 notifications received (T-SV-342c: the v1 agent-addr
 * is kept), a full processing queue counted {@code queue_full} and an inform then not answered.
 * Loopback only, the SNMP4J core as the sender.
 */
@Tag("req:C-307")
class TrapListenerTest {

  private static final InetAddress LO = InetAddress.getLoopbackAddress();
  private static final Oid LINK_DOWN = Oid.parse("1.3.6.1.6.3.1.1.5.3");
  private static final Duration WAIT = Duration.ofSeconds(5);

  @TempDir Path dir;

  private final List<AutoCloseable> closing = new ArrayList<>();
  private final String community = TrapTestKit.secret("c-");
  private final String engineHex = HexFormat.of().formatHex(FakeTrapSender.randomEngineId());

  @AfterEach
  void close() throws Exception {
    for (int i = closing.size() - 1; i >= 0; i--) {
      closing.get(i).close();
    }
  }

  private static <T> ObjectProvider<T> provider(Class<T> type, T value) {
    StaticListableBeanFactory f = new StaticListableBeanFactory(Map.of("bean", value));
    return f.getBeanProvider(type);
  }

  private static <T> ObjectProvider<T> none(Class<T> type) {
    return new StaticListableBeanFactory().getBeanProvider(type);
  }

  private TrapService service(NdmSettingsRepository settings) {
    ArgosProperties properties =
        AuthTestProperties.of(
            Map.of(
                "argos.ndm.trap-bind", "127.0.0.1",
                "argos.ndm.trap-port", "0",
                "argos.ndm.trap-dir", dir.toString()));
    TrapSecurity security =
        new TrapSecurity() {
          @Override
          public List<SnmpCredential> trapCredentials() {
            return List.of(TrapTestKit.community(community, "127.0.0.0/8"));
          }

          @Override
          public String localEngineIdHex() {
            return engineHex;
          }

          @Override
          public long generation() {
            return 1;
          }
        };
    EngineBoots boots = mock(EngineBoots.class);
    when(boots.boots()).thenReturn(2);
    when(boots.engineTimeSeconds()).thenReturn(100);
    TrapService s =
        new TrapService(
            properties,
            settings,
            mock(NdmTrapOverrideRepository.class),
            security,
            none(DeviceDirectory.class),
            SnmpPollTrigger.NOOP,
            none(NdmSink.class),
            new NdmPrivacy(settings, Clock.systemUTC()),
            none(MetricSink.class),
            provider(TrapReceiver.Factory.class, new Snmp4jTrapReceiverFactory(Clock.systemUTC())),
            provider(EngineBoots.class, boots),
            provider(MeterRegistry.class, new SimpleMeterRegistry()),
            Clock.systemUTC());
    closing.add(s::stop);
    return s;
  }

  @Test
  @DisplayName("T-SV-340a the listener is off by default: no UDP port is bound")
  void offByDefault() {
    NdmSettingsRepository settings = mock(NdmSettingsRepository.class);
    when(settings.get(TrapSettings.KEY)).thenReturn(Optional.empty());
    TrapService s = service(settings);
    s.start();
    assertThat(s.settings()).isEqualTo(TrapSettings.DEFAULT);
    assertThat(TrapSettings.DEFAULT.enabled()).isFalse();
    assertThat(s.boundPort()).isZero();
    TrapService.Status st = s.status(Instant.now());
    assertThat(st.listening()).isFalse();
    assertThat(st.error()).isNull();
    assertThat(st.engineIdHex()).isEqualTo(engineHex);
    assertThat(new TrapSettings(true, 30).json()).isNotBlank();
    assertThat(TrapSettings.parse(null)).isEqualTo(TrapSettings.DEFAULT);
  }

  @Test
  @DisplayName("T-SV-340b turned on it binds the port, turned off it closes it (no restart)")
  void onAndOff() throws Exception {
    NdmSettingsRepository settings = mock(NdmSettingsRepository.class);
    when(settings.get(TrapSettings.KEY)).thenReturn(Optional.empty());
    TrapService s = service(settings);
    s.start();
    assertThat(s.update(new TrapSettings(true, 30), UUID.randomUUID())).isTrue();
    verify(settings).put(eq(TrapSettings.KEY), any(), any());
    int port = s.boundPort();
    assertThat(port).isPositive();
    assertThat(s.status(Instant.now()).listening()).isTrue();
    try (FakeTrapSender sender = FakeTrapSender.loopback(port)) {
      sender.v2cTrap(community, LINK_DOWN, List.of());
      await().atMost(WAIT).until(() -> s.counters().total(TrapResult.ACCEPTED) == 1);
    }
    s.update(new TrapSettings(false, 30), null);
    assertThat(s.boundPort()).isZero();
    // The port is free again.
    try (DatagramSocket probe = new DatagramSocket(new InetSocketAddress(LO, port))) {
      assertThat(probe.getLocalPort()).isEqualTo(port);
    }
    // Stored settings that say on open it at start.
    NdmSettingsRepository on = mock(NdmSettingsRepository.class);
    when(on.get(TrapSettings.KEY)).thenReturn(Optional.of(new TrapSettings(true, 30).json()));
    TrapService started = service(on);
    started.start();
    assertThat(started.boundPort()).isPositive();
  }

  @Test
  @DisplayName(
      "T-SV-340c, T-SV-342c v1, v2c and v3 notifications are received; the v1 agent-addr is kept")
  void versions() throws Exception {
    String auth = TrapTestKit.secret("a-");
    String priv = TrapTestKit.secret("p-");
    List<ReceivedTrap> got = new CopyOnWriteArrayList<>();
    TrapCounters counters = new TrapCounters(null);
    TrapReceiver r =
        new Snmp4jTrapReceiverFactory(Clock.systemUTC())
            .open(
                new TrapReceiver.Config(
                    LO,
                    0,
                    1 << 20,
                    engineHex,
                    () -> 1,
                    () -> 10L,
                    new SourceGate(),
                    counters,
                    t -> got.add(t)),
                List.of(
                    TrapTestKit.community(community, "127.0.0.0/8"),
                    TrapTestKit.v3(
                        "v3user", AuthProtocol.SHA256, auth, PrivProtocol.AES128, priv)));
    closing.add(r);
    FakeTrapSender sender = FakeTrapSender.loopback(r.port());
    closing.add(sender);
    sender.v1Trap(
        community,
        Oid.parse("1.3.6.1.4.1.99999.3"),
        6,
        42,
        TrapTestKit.ip("192.0.2.77"),
        12_345,
        List.of(FakeTrapSender.text("1.3.6.1.4.1.99999.3.1.0", "fan 2")));
    await().atMost(WAIT).until(() -> got.size() == 1);
    sender.v2cTrap(
        community, LINK_DOWN, List.of(FakeTrapSender.integer("1.3.6.1.2.1.2.2.1.1.2", 2)));
    await().atMost(WAIT).until(() -> got.size() == 2);
    sender.v3Trap(
        new FakeTrapSender.V3User("v3user", AuthProtocol.SHA256, auth, PrivProtocol.AES128, priv),
        LINK_DOWN,
        List.of());
    await().atMost(WAIT).until(() -> got.size() == 3);

    ReceivedTrap v1 = got.get(0);
    assertThat(v1.version()).isEqualTo(TrapVersion.V1);
    assertThat(v1.trapOid()).hasToString("1.3.6.1.4.1.99999.3.0.42");
    assertThat(v1.v1()).isNotNull();
    assertThat(v1.v1().enterprise()).hasToString("1.3.6.1.4.1.99999.3");
    assertThat(v1.v1().generic()).isEqualTo(6);
    assertThat(v1.v1().specific()).isEqualTo(42);
    assertThat(v1.v1().agentAddr()).isEqualTo(TrapTestKit.ip("192.0.2.77"));
    assertThat(v1.uptimeTicks()).isEqualTo(12_345L);
    assertThat(v1.varbinds()).hasSize(1);
    ReceivedTrap v2 = got.get(1);
    assertThat(v2.version()).isEqualTo(TrapVersion.V2C);
    assertThat(v2.trapOid()).isEqualTo(LINK_DOWN);
    assertThat(v2.uptimeTicks()).isNotNull();
    assertThat(v2.varbinds()).as("sysUpTime.0 and snmpTrapOID.0 are not varbinds").hasSize(1);
    assertThat(v2.source()).isEqualTo(LO);
    assertThat(v2.sourcePort()).isEqualTo(sender.localPort());
    ReceivedTrap v3 = got.get(2);
    assertThat(v3.version()).isEqualTo(TrapVersion.V3);
    assertThat(v3.engineIdHex()).isEqualTo(sender.engineIdHex());
    assertThat(counters.total(TrapResult.ACCEPTED)).isEqualTo(3);
  }

  @Test
  @DisplayName(
      "T-SV-340d past 10,000 queued notifications: queue_full, and an inform is not answered")
  void queueFull() throws Exception {
    TrapTestKit.Recorder rec = new TrapTestKit.Recorder();
    TrapCounters counters = new TrapCounters(null);
    // Not started: nothing takes from the queue.
    TrapProcessor processor =
        TrapTestKit.processor(
            new TrapTestKit.Directory(),
            null,
            TrapTestKit.builtin(),
            rec,
            counters,
            NdmPrivacy.Mode.MASKED,
            Clock.systemUTC());
    for (int i = 0; i < TrapLimits.QUEUE; i++) {
      assertThat(
              processor.accept(
                  TrapTestKit.v2c(Instant.now(), "192.0.2.1", LINK_DOWN.toString(), List.of())))
          .isTrue();
    }
    assertThat(processor.queueDepth()).isEqualTo(TrapLimits.QUEUE);
    assertThat(
            processor.accept(
                TrapTestKit.v2c(Instant.now(), "192.0.2.1", LINK_DOWN.toString(), List.of())))
        .isFalse();
    TrapReceiver r =
        new Snmp4jTrapReceiverFactory(Clock.systemUTC())
            .open(
                new TrapReceiver.Config(
                    LO,
                    0,
                    1 << 20,
                    engineHex,
                    () -> 1,
                    () -> 10L,
                    new SourceGate(),
                    counters,
                    processor),
                List.of(TrapTestKit.community(community, "127.0.0.0/8")));
    closing.add(r);
    try (FakeTrapSender sender = FakeTrapSender.loopback(r.port())) {
      sender.v2cTrap(community, LINK_DOWN, List.of());
      await().atMost(WAIT).until(() -> counters.total(TrapResult.QUEUE_FULL) == 1);
      assertThat(sender.v2cInform(community, LINK_DOWN, List.of(), Duration.ofMillis(800)))
          .as("an inform that was not taken is not answered (the device sends it again)")
          .isNull();
      await().atMost(WAIT).until(() -> counters.total(TrapResult.QUEUE_FULL) == 2);
      assertThat(sender.datagramsReceived()).isZero();
    }
    assertThat(counters.total(TrapResult.ACCEPTED)).isZero();
  }
}
