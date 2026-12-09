/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.ndm.discovery;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.tuple;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import io.argos.server.api.error.ApiException;
import io.argos.server.api.error.ErrorBody;
import io.argos.server.api.error.ErrorCode;
import io.argos.server.audit.Actor;
import io.argos.server.audit.AuditService;
import io.argos.server.integrations.spi.snmp.AddressRange;
import io.argos.server.integrations.spi.snmp.AuthProtocol;
import io.argos.server.integrations.spi.snmp.DeviceDirectory;
import io.argos.server.integrations.spi.snmp.NdmEvent;
import io.argos.server.integrations.spi.snmp.Oid;
import io.argos.server.integrations.spi.snmp.PrivProtocol;
import io.argos.server.integrations.spi.snmp.SecretBytes;
import io.argos.server.integrations.spi.snmp.SnmpCredential;
import io.argos.server.integrations.spi.snmp.SnmpException;
import io.argos.server.integrations.spi.snmp.SnmpTable;
import io.argos.server.integrations.spi.snmp.SnmpValue;
import io.argos.server.integrations.spi.snmp.SnmpVersion;
import io.argos.server.integrations.spi.snmp.VarBind;
import io.argos.server.ndm.MapSession;
import io.argos.server.ndm.NdmEntities;
import io.argos.server.ndm.credentials.CredentialService;
import io.argos.server.ndm.credentials.StoredCredential;
import io.argos.server.ndm.device.AddressRules;
import io.argos.server.ndm.device.DeviceService;
import io.argos.server.ndm.device.NdmDevice;
import io.argos.server.ndm.discovery.DiscoveryModel.Range;
import io.argos.server.ndm.discovery.DiscoveryModel.Result;
import io.argos.server.ndm.discovery.DiscoveryModel.Run;
import io.argos.server.ndm.items.Mib;
import io.argos.server.ndm.poll.DeviceSession;
import io.argos.server.ndm.poll.DeviceTarget;
import io.argos.server.ndm.poll.EngineInfo;
import io.argos.server.ndm.poll.RequestPolicy;
import io.argos.server.ndm.poll.SnmpTransport;
import io.argos.server.ndm.poll.TransportStats;
import io.argos.server.storage.postgres.ndm.NdmDeviceRepository;
import io.argos.server.storage.postgres.ndm.NdmDiscoveryRepository;
import java.net.InetAddress;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

/**
 * Discovery runs (docs/24 section 7, T-SV-333, T-SV-334a and c) over a fake transport and mocked
 * repositories: pacing (measured with the same monotonic clock the run paces with), one run at a
 * time, credentials in order, duplicates, missing devices and {@code auto_monitor}. Addresses are
 * documentation ranges; nothing is sent.
 */
@Tag("req:C-307")
class DiscoveryRunnerTest {

  private static final Instant T0 = Instant.parse("2026-12-01T00:00:00Z");
  private static final UUID RANGE = UUID.fromString("00000000-0000-4000-8000-0000000d15c0");

  private final NdmDiscoveryRepository repository = mock(NdmDiscoveryRepository.class);
  private final NdmDeviceRepository devices = mock(NdmDeviceRepository.class);
  private final CredentialService credentials = mock(CredentialService.class);
  private final DeviceService deviceService = mock(DeviceService.class);
  private final DeviceDirectory directory = mock(DeviceDirectory.class);
  private final AuditService audit = mock(AuditService.class);
  private final FakeTransport transport = new FakeTransport();
  private final List<NdmEvent> events = new CopyOnWriteArrayList<>();
  private final List<Result> results = new CopyOnWriteArrayList<>();
  private final List<NdmDevice> created = new CopyOnWriteArrayList<>();
  private final List<StoredCredential> stored = new ArrayList<>();
  private DiscoveryService service;

  @BeforeEach
  void setUp() {
    when(credentials.all()).thenAnswer(inv -> List.copyOf(stored));
    when(credentials.open(any())).thenAnswer(inv -> open(inv.getArgument(0)));
    when(credentials.candidates(any(), isNull(), isNull(), anyList()))
        .thenAnswer(
            inv ->
                new CredentialService.Candidates(
                    inv.<List<StoredCredential>>getArgument(3).stream()
                        .filter(c -> CredentialService.inScope(c, inv.getArgument(0)))
                        .limit(CredentialService.MAX_AUTO)
                        .toList(),
                    false));
    doAnswer(
            inv -> {
              results.add(inv.getArgument(1));
              return null;
            })
        .when(repository)
        .result(any(), any());
    when(devices.list()).thenReturn(List.of());
    when(directory.byEngineId(any())).thenReturn(Optional.empty());
    when(directory.byManagementAddress(any())).thenReturn(List.of());
    when(deviceService.create(any(), eq("discovery"), any(), isNull()))
        .thenAnswer(
            inv -> {
              DeviceService.Command c = inv.getArgument(0);
              NdmDevice d =
                  device(
                      UUID.randomUUID(),
                      c.address(),
                      c.namespace(),
                      "discovery",
                      RANGE,
                      c.name(),
                      null,
                      0);
              created.add(d);
              return d;
            });
    service =
        new DiscoveryService(
            repository,
            devices,
            credentials,
            deviceService,
            directory,
            transport,
            events::add,
            audit,
            Clock.fixed(T0, ZoneOffset.UTC),
            null,
            false);
  }

  @AfterEach
  void tearDown() {
    service.close();
  }

  // --- T-SV-333a pacing ---

  @Test
  @DisplayName(
      "T-SV-333a probes are paced to the range's rate: 62 silent addresses at 100 probes per second"
          + " are probed once each with the discovery policy (1 s timeout, one retry), the"
          + " measured rate over the run and in every half-second window at most 1.1 times the"
          + " setting, printed as [t-sv-333a]")
  void pacing() throws Exception {
    stored.add(v2c("lab", 1, "192.0.2.0/24"));
    Range r = range("192.0.2.0/26", 100, List.of(), true);

    runToEnd(r);

    List<Probe> opens = transport.opens;
    assertThat(opens).hasSize(62);
    assertThat(opens).extracting(Probe::address).doesNotHaveDuplicates();
    assertThat(opens)
        .extracting(Probe::policy)
        .containsOnly(RequestPolicy.DISCOVERY)
        .allSatisfy(
            p -> {
              assertThat(p.timeout()).isEqualTo(Duration.ofSeconds(1));
              assertThat(p.retries()).isEqualTo(1);
            });
    long first = opens.get(0).nanos();
    long last = opens.get(opens.size() - 1).nanos();
    double rate = (opens.size() - 1) / ((last - first) / 1e9);
    int busiest = 0;
    for (int i = 0; i < opens.size(); i++) {
      int inWindow = 0;
      for (int j = i;
          j < opens.size() && opens.get(j).nanos() - opens.get(i).nanos() < 500_000_000L;
          j++) {
        inWindow++;
      }
      busiest = Math.max(busiest, inWindow);
    }
    System.out.printf(
        Locale.ROOT,
        "[t-sv-333a] 62 probes at 100 pps: %.1f probes/s over the run, at most %d in 0.5 s%n",
        rate,
        busiest);
    assertThat(rate).isLessThanOrEqualTo(100 * 1.1);
    assertThat(busiest).isLessThanOrEqualTo(55);
    Run done = finished();
    assertThat(done.status()).isEqualTo("done");
    assertThat(done.probed()).isEqualTo(62);
    assertThat(done.found()).isZero();
    assertThat(results).isEmpty();
  }

  // --- T-SV-333b one run at a time ---

  @Test
  @DisplayName(
      "T-SV-333b one discovery run at a time: a second manual start while a run probes is 409"
          + " invalid_state, a due schedule does not start another, one probe is in flight at a"
          + " time, and after the run ends a new one starts")
  void oneRunAtATime() throws Exception {
    stored.add(v2c("lab", 1, "192.0.2.0/24"));
    Range r = range("192.0.2.0/29", 500, List.of(), true);
    Range due =
        new Range(
            RANGE,
            r.name(),
            r.cidrs(),
            r.excludes(),
            false,
            r.pps(),
            r.port(),
            1,
            r.credentialIds(),
            true,
            r.namespace(),
            true,
            null,
            T0.minusSeconds(60),
            T0,
            T0);
    when(repository.range(RANGE)).thenReturn(Optional.of(due));
    when(repository.ranges()).thenReturn(List.of(due));
    transport.gate = new CountDownLatch(1);

    Run run = service.start(RANGE, "manual", Actor.system(), null);
    assertThat(run.status()).isEqualTo("running");
    assertThat(transport.entered.await(10, TimeUnit.SECONDS)).as("the first probe").isTrue();
    assertThat(service.busy()).isTrue();
    assertThatThrownBy(() -> service.start(RANGE, "manual", Actor.system(), null))
        .isInstanceOfSatisfying(
            ApiException.class,
            e -> {
              assertThat(e.errorCode()).isEqualTo(ErrorCode.INVALID_STATE);
              assertThat(e.details())
                  .extracting(ErrorBody.Detail::field, ErrorBody.Detail::reason)
                  .contains(tuple("run", "running"));
            });
    service.tick();
    verify(repository, times(1)).startRun(any(), any());

    transport.gate.countDown();
    awaitIdle();
    assertThat(transport.opens).hasSize(6);
    assertThat(transport.maxActive).hasValue(1);

    transport.gate = null;
    service.start(RANGE, "manual", Actor.system(), null);
    awaitIdle();
    verify(repository, times(2)).startRun(any(), any());
    verify(repository, times(2)).finishRun(any());
  }

  // --- T-SV-333c credentials ---

  @Test
  @DisplayName(
      "T-SV-333c credentials of a range are tried in their order, out-of-scope ones skipped, until"
          + " one answers; the one that answered is pinned on the registered device; without"
          + " listed credentials the scope and priority choice (at most 5) is used in its order;"
          + " a sixth listed credential is refused")
  void credentialsInOrder() throws Exception {
    StoredCredential c1 = v2c("c1", 1, "192.0.2.0/24");
    StoredCredential c2 = v2c("c2", 2, "192.0.2.0/24");
    StoredCredential c3 = v2c("c3", 3, "198.51.100.0/24"); // not this address
    StoredCredential c4 = v2c("c4", 4, "192.0.2.0/24");
    StoredCredential c5 = v2c("c5", 5, "192.0.2.0/24");
    stored.addAll(List.of(c1, c2, c3, c4, c5));
    InetAddress answering = ip("192.0.2.1");
    transport.agents.put(answering, agent(Set.of(c5.id()), null, "sw-a", "FOC0001"));

    runToEnd(
        range("192.0.2.0/30", 500, List.of(c1.id(), c2.id(), c3.id(), c4.id(), c5.id()), true));

    assertThat(transport.credentialsTried(answering))
        .containsExactly(c1.id(), c2.id(), c4.id(), c5.id());
    assertThat(transport.credentialsTried(ip("192.0.2.2")))
        .containsExactly(c1.id(), c2.id(), c4.id(), c5.id());
    assertThat(results)
        .singleElement()
        .satisfies(r -> assertThat(r.credentialId()).isEqualTo(c5.id()));
    ArgumentCaptor<DeviceService.Command> command =
        ArgumentCaptor.forClass(DeviceService.Command.class);
    verify(deviceService).create(command.capture(), eq("discovery"), any(), isNull());
    assertThat(command.getValue().credentialId()).isEqualTo(c5.id());

    // Without listed credentials: the choice of CredentialService (scope, priority, at most 5;
    // T-SV-305c) in its order.
    StoredCredential c6 = v2c("c6", 6, "192.0.2.0/24");
    stored.add(c6);
    transport.agents.put(answering, agent(Set.of(c2.id()), null, "sw-a", "FOC0001"));
    transport.opens.clear();
    created.clear();
    runToEnd(range("192.0.2.0/30", 500, List.of(), true));
    verify(credentials).candidates(eq(answering), isNull(), isNull(), anyList());
    assertThat(transport.credentialsTried(answering)).containsExactly(c1.id(), c2.id());
    assertThat(transport.credentialsTried(ip("192.0.2.2")))
        .containsExactly(c1.id(), c2.id(), c4.id(), c5.id(), c6.id());
    verify(deviceService, times(2)).create(command.capture(), eq("discovery"), any(), isNull());
    assertThat(command.getValue().credentialId()).as("not pinned: automatic choice").isNull();

    when(repository.ranges()).thenReturn(List.of());
    List<UUID> six = List.of(c1.id(), c2.id(), c3.id(), c4.id(), c5.id(), c6.id());
    assertThatThrownBy(
            () ->
                service.create(
                    new DiscoveryService.Command(
                        "lab",
                        List.of("10.20.0.0/24"),
                        null,
                        null,
                        null,
                        null,
                        null,
                        six,
                        null,
                        null,
                        null),
                    Actor.system(),
                    null))
        .isInstanceOfSatisfying(
            ApiException.class,
            e ->
                assertThat(e.details())
                    .extracting(ErrorBody.Detail::field, ErrorBody.Detail::reason)
                    .containsExactly(tuple("credential_ids", "max_" + CredentialService.MAX_AUTO)));
    verify(repository, never()).save(any(), any(), anyBoolean());
  }

  // --- T-SV-333d duplicates ---

  @Test
  @DisplayName(
      "T-SV-333d duplicates: the same v3 engine ID or management address is the known device; a"
          + " v2c device with a registered sysName (any case) is a duplicate when the chassis serial"
          + " numbers match or one is unknown, a new device when they differ (two devices of one"
          + " default sysName), also against a device registered earlier in the same run")
  void duplicates() throws Exception {
    StoredCredential v3 = v3("v3", 1, "192.0.2.0/24");
    StoredCredential v2 = v2c("v2", 2, "192.0.2.0/24");
    stored.addAll(List.of(v3, v2));
    UUID byEngine = UUID.randomUUID();
    UUID byAddress = UUID.randomUUID();
    NdmDevice x =
        device(UUID.randomUUID(), "10.0.0.1", "default", "manual", null, "core-01", "FOC1111", 0);
    NdmDevice y =
        device(UUID.randomUUID(), "10.0.0.2", "default", "manual", null, "edge-01", "FOC9999", 0);
    NdmDevice w =
        device(UUID.randomUUID(), "10.0.0.3", "default", "manual", null, "dist-01", null, 0);
    when(devices.list()).thenReturn(List.of(x, y, w));
    String engine = "80000009030000c0ffee01";
    transport.agents.put(ip("192.0.2.1"), agent(Set.of(v3.id()), engine, "core-02", "FOC3333"));
    when(directory.byEngineId(engine))
        .thenReturn(Optional.of(ref(byEngine, "192.0.2.1", "default")));
    transport.agents.put(ip("192.0.2.2"), agent(Set.of(v2.id()), null, "CORE-01", "FOC1111"));
    transport.agents.put(ip("192.0.2.3"), agent(Set.of(v2.id()), null, "core-01", "FOC2222"));
    transport.agents.put(ip("192.0.2.4"), agent(Set.of(v2.id()), null, "edge-01", null));
    transport.agents.put(ip("192.0.2.5"), agent(Set.of(v2.id()), null, "dist-01", "FOC5555"));
    transport.agents.put(ip("192.0.2.6"), agent(Set.of(v2.id()), null, "core-01", "foc2222"));
    transport.agents.put(ip("192.0.2.7"), agent(Set.of(v2.id()), null, "access-07", "FOC7777"));
    when(directory.byManagementAddress(ip("192.0.2.7")))
        .thenReturn(
            List.of(
                ref(UUID.randomUUID(), "192.0.2.7", "other"),
                ref(byAddress, "192.0.2.7", "default")));

    runToEnd(range("192.0.2.0/28", 500, List.of(), true));

    Map<String, Result> byAddr = new HashMap<>();
    results.forEach(r -> byAddr.put(r.address().getHostAddress(), r));
    assertThat(byAddr).hasSize(7);
    assertThat(byAddr.get("192.0.2.1"))
        .satisfies(
            r -> {
              assertThat(r.outcome()).isEqualTo("known");
              assertThat(r.deviceId()).isEqualTo(byEngine);
              assertThat(r.engineId()).isEqualTo(engine);
            });
    assertThat(byAddr.get("192.0.2.2").outcome()).isEqualTo("duplicate");
    assertThat(byAddr.get("192.0.2.2").deviceId()).isEqualTo(x.id());
    assertThat(byAddr.get("192.0.2.3").outcome()).as("same name, other chassis").isEqualTo("new");
    assertThat(byAddr.get("192.0.2.4").outcome()).as("serial unknown").isEqualTo("duplicate");
    assertThat(byAddr.get("192.0.2.4").deviceId()).isEqualTo(y.id());
    assertThat(byAddr.get("192.0.2.5").outcome())
        .as("registered serial unknown")
        .isEqualTo("duplicate");
    assertThat(byAddr.get("192.0.2.5").deviceId()).isEqualTo(w.id());
    assertThat(byAddr.get("192.0.2.6").outcome()).isEqualTo("duplicate");
    assertThat(byAddr.get("192.0.2.6").deviceId()).isEqualTo(byAddr.get("192.0.2.3").deviceId());
    assertThat(byAddr.get("192.0.2.7").outcome()).isEqualTo("known");
    assertThat(byAddr.get("192.0.2.7").deviceId()).isEqualTo(byAddress);
    assertThat(created)
        .singleElement()
        .satisfies(d -> assertThat(d.address()).isEqualTo(ip("192.0.2.3")));
    assertThat(transport.serialReads.get(ip("192.0.2.1"))).as("v3: the engine ID decides").isNull();
    assertThat(transport.serialReads.get(ip("192.0.2.2")))
        .isLessThanOrEqualTo(DiscoveryService.SERIAL_ROWS);
  }

  // --- T-SV-334a missing ---

  @Test
  @DisplayName(
      "T-SV-334a a discovered device of the range that does not answer counts one missing run per"
          + " run and is marked missing (MISSING event) at the third run in a row; one that"
          + " answers is reset; devices of other ranges and manual devices are not counted")
  void missingAfterThreeRuns() throws Exception {
    stored.add(v2c("lab", 1, "192.0.2.0/24"));
    UUID silentId = UUID.randomUUID();
    NdmDevice back =
        device(UUID.randomUUID(), "192.0.2.2", "default", "discovery", RANGE, "sw-b", null, 2);
    NdmDevice other =
        device(
            UUID.randomUUID(),
            "192.0.2.3",
            "default",
            "discovery",
            UUID.randomUUID(),
            "sw-c",
            null,
            2);
    NdmDevice manual =
        device(UUID.randomUUID(), "192.0.2.4", "default", "manual", null, "sw-d", null, 0);
    transport.agents.put(ip("192.0.2.2"), agent(Set.of(stored.get(0).id()), null, "sw-b", null));
    when(directory.byManagementAddress(ip("192.0.2.2")))
        .thenReturn(List.of(ref(back.id(), "192.0.2.2", "default")));

    for (int run = 0; run < DiscoveryService.MISSING_RUNS; run++) {
      NdmDevice silent =
          device(silentId, "192.0.2.1", "default", "discovery", RANGE, "sw-a", null, run);
      when(devices.list()).thenReturn(List.of(silent, back, other, manual));
      results.clear();
      runToEnd(range("192.0.2.0/29", 500, List.of(), true));
      assertThat(results)
          .filteredOn(r -> r.outcome().equals("missing"))
          .singleElement()
          .satisfies(r -> assertThat(r.deviceId()).isEqualTo(silentId));
      assertThat(finished().missing()).isEqualTo(1);
      assertThat(events.stream().filter(e -> e.type() == NdmEvent.Type.MISSING).count())
          .as("run %d", run + 1)
          .isEqualTo(run == DiscoveryService.MISSING_RUNS - 1 ? 1 : 0);
    }
    assertThat(events)
        .filteredOn(e -> e.type() == NdmEvent.Type.MISSING)
        .singleElement()
        .satisfies(
            e ->
                assertThat(e.deviceEntityId())
                    .isEqualTo(NdmEntities.deviceId(identity("192.0.2.1", "default"))));
    verify(repository, times(3)).missing(silentId, false, T0);
    verify(repository, times(3)).missing(back.id(), true, T0);
    verify(repository, never()).missing(eq(other.id()), anyBoolean(), any());
    verify(repository, never()).missing(eq(manual.id()), anyBoolean(), any());
  }

  // --- T-SV-334c auto_monitor ---

  @Test
  @DisplayName(
      "T-SV-334c auto_monitor: a new device is registered from discovery in the range's namespace"
          + " and port with its sysName, linked to the range and announced (DISCOVERED); without"
          + " auto_monitor it is only listed; a registration refused as a duplicate is listed as"
          + " duplicate")
  void autoMonitor() throws Exception {
    stored.add(v2c("lab", 1, "192.0.2.0/24"));
    transport.agents.put(
        ip("192.0.2.1"), agent(Set.of(stored.get(0).id()), null, "sw-new", "FOC0101"));

    runToEnd(
        new Range(
            RANGE,
            "lab",
            List.of(AddressRange.parse("192.0.2.0/30")),
            List.of(),
            false,
            500,
            1161,
            null,
            List.of(),
            true,
            "lab",
            true,
            null,
            null,
            T0,
            T0));

    ArgumentCaptor<DeviceService.Command> command =
        ArgumentCaptor.forClass(DeviceService.Command.class);
    verify(deviceService).create(command.capture(), eq("discovery"), any(), isNull());
    assertThat(command.getValue().namespace()).isEqualTo("lab");
    assertThat(command.getValue().address()).isEqualTo("192.0.2.1");
    assertThat(command.getValue().port()).isEqualTo(1161);
    assertThat(command.getValue().name()).isEqualTo("sw-new");
    assertThat(transport.opens).extracting(Probe::port).containsOnly(1161);
    NdmDevice d = created.get(0);
    verify(repository).setRange(d.id(), RANGE);
    assertThat(results)
        .singleElement()
        .satisfies(
            r -> {
              assertThat(r.outcome()).isEqualTo("new");
              assertThat(r.deviceId()).isEqualTo(d.id());
            });
    assertThat(events)
        .singleElement()
        .satisfies(
            e -> {
              assertThat(e.type()).isEqualTo(NdmEvent.Type.DISCOVERED);
              assertThat(e.deviceEntityId()).isEqualTo(d.entityId());
            });
    assertThat(finished().newDevices()).isEqualTo(1);

    results.clear();
    events.clear();
    runToEnd(range("192.0.2.0/30", 500, List.of(), false));
    verify(deviceService, times(1)).create(any(), any(), any(), any());
    assertThat(results)
        .singleElement()
        .satisfies(
            r -> {
              assertThat(r.outcome()).isEqualTo("new");
              assertThat(r.deviceId()).isNull();
            });
    assertThat(events).isEmpty();
    assertThat(finished().newDevices()).isZero();

    results.clear();
    doThrow(new ApiException(ErrorCode.ALREADY_EXISTS).detail("address", "duplicate"))
        .when(deviceService)
        .create(any(), eq("discovery"), any(), isNull());
    runToEnd(range("192.0.2.0/30", 500, List.of(), true));
    assertThat(results)
        .singleElement()
        .satisfies(r -> assertThat(r.outcome()).isEqualTo("duplicate"));
    assertThat(events).isEmpty();
  }

  // --- helpers ---

  private void runToEnd(Range r) throws InterruptedException {
    when(repository.range(r.id())).thenReturn(Optional.of(r));
    service.start(r.id(), "manual", Actor.system(), null);
    awaitIdle();
  }

  private void awaitIdle() throws InterruptedException {
    long end = System.nanoTime() + TimeUnit.SECONDS.toNanos(30);
    while (service.busy()) {
      assertThat(System.nanoTime()).as("the run ends").isLessThan(end);
      Thread.sleep(2);
    }
  }

  /** The last finished run. */
  private Run finished() {
    ArgumentCaptor<Run> run = ArgumentCaptor.forClass(Run.class);
    verify(repository, org.mockito.Mockito.atLeastOnce()).finishRun(run.capture());
    return run.getValue();
  }

  private static InetAddress ip(String text) {
    return AddressRules.parse(text);
  }

  private static String identity(String address, String namespace) {
    return AddressRules.identity(namespace, ip(address), 161);
  }

  private static Range range(String cidr, int pps, List<UUID> creds, boolean auto) {
    return new Range(
        RANGE,
        "lab",
        List.of(AddressRange.parse(cidr)),
        List.of(),
        false,
        pps,
        161,
        null,
        creds,
        auto,
        "default",
        true,
        null,
        null,
        T0,
        T0);
  }

  private static StoredCredential v2c(String name, int priority, String scope) {
    return new StoredCredential(
        UUID.randomUUID(),
        name,
        SnmpVersion.V2C,
        true,
        false,
        "envelope",
        null,
        null,
        null,
        null,
        null,
        null,
        List.of(AddressRange.parse(scope)),
        priority,
        T0,
        T0);
  }

  private static StoredCredential v3(String name, int priority, String scope) {
    return new StoredCredential(
        UUID.randomUUID(),
        name,
        SnmpVersion.V3,
        true,
        false,
        null,
        "argos-disc",
        AuthProtocol.SHA256,
        "envelope",
        PrivProtocol.AES128,
        "envelope",
        null,
        List.of(AddressRange.parse(scope)),
        priority,
        T0,
        T0);
  }

  /** The opened credential with a random secret per call (never a real one). */
  private static SnmpCredential open(StoredCredential c) {
    boolean v3 = c.version() == SnmpVersion.V3;
    return new SnmpCredential(
        c.id(),
        c.name(),
        c.version(),
        true,
        false,
        c.scope(),
        v3 ? null : SecretBytes.ofUtf8("community-" + UUID.randomUUID()),
        c.user(),
        c.authProtocol(),
        v3 ? SecretBytes.ofUtf8("auth-" + UUID.randomUUID()) : null,
        c.privProtocol(),
        v3 ? SecretBytes.ofUtf8("priv-" + UUID.randomUUID()) : null,
        null,
        c.priority());
  }

  private static NdmDevice device(
      UUID id,
      String address,
      String namespace,
      String source,
      @Nullable UUID rangeId,
      @Nullable String sysName,
      @Nullable String serial,
      int missingCount) {
    InetAddress a = ip(address);
    String identity = AddressRules.identity(namespace, a, 161);
    return new NdmDevice(
        id,
        NdmEntities.deviceId(identity),
        identity,
        namespace,
        a,
        161,
        sysName == null ? address : sysName,
        null,
        null,
        null,
        Map.of(),
        NdmDevice.PingSettings.DEFAULT,
        NdmDevice.InterfaceRules.DEFAULT,
        Map.of(),
        true,
        source,
        false,
        rangeId,
        new NdmDevice.Inventory(null, sysName, null, null, null, null, null, null, serial),
        null,
        -1,
        null,
        0,
        0,
        "unknown",
        null,
        null,
        null,
        missingCount,
        null,
        T0,
        T0);
  }

  private static DeviceDirectory.DeviceRef ref(UUID id, String address, String namespace) {
    String identity = AddressRules.identity(namespace, ip(address), 161);
    return new DeviceDirectory.DeviceRef(
        id,
        NdmEntities.deviceId(identity),
        identity,
        namespace,
        ip(address),
        161,
        address,
        null,
        true);
  }

  private static Agent agent(
      Set<UUID> answers, @Nullable String engineId, String sysName, @Nullable String serial) {
    MapSession values =
        new MapSession(
            Map.of(
                Mib.SYS_OBJECT_ID,
                SnmpValue.oid(Oid.parse("1.3.6.1.4.1.9.1.2494")),
                Mib.SYS_NAME,
                SnmpValue.text(sysName),
                Mib.SYS_DESCR,
                SnmpValue.text("Cisco IOS Software")));
    if (serial != null) {
      values.put(Mib.ENT_SERIAL.append(1).toString(), SnmpValue.text(""));
      values.put(Mib.ENT_SERIAL.append(1001).toString(), SnmpValue.text(" " + serial + " "));
    }
    return new Agent(answers, engineId, values);
  }

  /** A fake device: the credentials it answers to, its engine ID (v3) and its values. */
  private record Agent(Set<UUID> answers, @Nullable String engineId, MapSession values) {}

  /** One {@code open}: when (monotonic), where, with which credential and policy. */
  private record Probe(
      long nanos, InetAddress address, int port, UUID credentialId, RequestPolicy policy) {}

  /** A transport over {@link Agent}s; an address without an agent or credential times out. */
  private static final class FakeTransport implements SnmpTransport {
    final Map<InetAddress, Agent> agents = new ConcurrentHashMap<>();
    final List<Probe> opens = new CopyOnWriteArrayList<>();
    final Map<InetAddress, Integer> serialReads = new ConcurrentHashMap<>();
    final AtomicInteger active = new AtomicInteger();
    final AtomicInteger maxActive = new AtomicInteger();
    final CountDownLatch entered = new CountDownLatch(1);
    volatile @Nullable CountDownLatch gate;

    List<UUID> credentialsTried(InetAddress a) {
      return opens.stream().filter(p -> p.address().equals(a)).map(Probe::credentialId).toList();
    }

    @Override
    public DeviceSession open(DeviceTarget target, Instant deadline, RequestPolicy policy) {
      opens.add(
          new Probe(
              System.nanoTime(),
              target.address(),
              target.port(),
              target.credential().id(),
              policy));
      Agent agent = agents.get(target.address());
      boolean answers = agent != null && agent.answers().contains(target.credential().id());
      return new FakeSession(target.address(), answers ? agent : null);
    }

    @Override
    public EngineInfo discoverEngine(UUID deviceId, InetAddress address, int port, Duration timeout)
        throws SnmpException {
      Agent agent = agents.get(address);
      if (agent == null || agent.engineId() == null) {
        throw new SnmpException("timeout", null);
      }
      return new EngineInfo(agent.engineId(), 1, 100);
    }

    @Override
    public void forget(UUID deviceId) {}

    @Override
    public TransportStats stats() {
      return TransportStats.ZERO;
    }

    @Override
    public void close() {}

    /** A session of one probe; counts concurrent requests and can hold the first one. */
    private final class FakeSession implements DeviceSession {
      private final InetAddress address;
      private final @Nullable Agent agent;

      FakeSession(InetAddress address, @Nullable Agent agent) {
        this.address = address;
        this.agent = agent;
      }

      private MapSession answer() throws SnmpException {
        int now = active.incrementAndGet();
        maxActive.accumulateAndGet(now, Math::max);
        try {
          entered.countDown();
          CountDownLatch g = gate;
          if (g != null && !g.await(30, TimeUnit.SECONDS)) {
            throw new SnmpException("timeout", null);
          }
        } catch (InterruptedException e) {
          Thread.currentThread().interrupt();
          throw new SnmpException("timeout", null);
        } finally {
          active.decrementAndGet();
        }
        if (agent == null) {
          throw new SnmpException("timeout", null);
        }
        return agent.values();
      }

      @Override
      public @Nullable String engineIdHex() {
        return agent == null ? null : agent.engineId();
      }

      @Override
      public long engineBoots() {
        return 1;
      }

      @Override
      public int timeouts() {
        return 0;
      }

      @Override
      public SnmpVersion version() {
        return SnmpVersion.V2C;
      }

      @Override
      public List<VarBind> get(List<Oid> oids) throws SnmpException {
        return answer().get(oids);
      }

      @Override
      public List<VarBind> getNext(List<Oid> oids) throws SnmpException {
        return answer().getNext(oids);
      }

      @Override
      public List<VarBind> walk(Oid root, int limit) throws SnmpException {
        if (root.equals(Mib.ENT_SERIAL)) {
          serialReads.put(address, limit);
        }
        return answer().walk(root, limit);
      }

      @Override
      public SnmpTable bulkTable(List<Oid> columns, int limit) throws SnmpException {
        return answer().bulkTable(columns, limit);
      }

      @Override
      public SnmpTable getRows(List<Oid> columns, List<Oid> indexes) throws SnmpException {
        return answer().getRows(columns, indexes);
      }

      @Override
      public int requests() {
        return 1;
      }

      @Override
      public int varBinds() {
        return 3;
      }

      @Override
      public int getBatch() {
        return 10;
      }

      @Override
      public int maxRepetitions() {
        return 10;
      }
    }
  }
}
