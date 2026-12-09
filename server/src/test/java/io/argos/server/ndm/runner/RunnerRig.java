/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.ndm.runner;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.mockito.Mockito.withSettings;

import io.argos.server.integrations.spi.snmp.AddressRange;
import io.argos.server.integrations.spi.snmp.NdmEvent;
import io.argos.server.integrations.spi.snmp.NdmSink;
import io.argos.server.integrations.spi.snmp.Oid;
import io.argos.server.integrations.spi.snmp.SecretBytes;
import io.argos.server.integrations.spi.snmp.SnmpCredential;
import io.argos.server.integrations.spi.snmp.SnmpItem;
import io.argos.server.integrations.spi.snmp.SnmpValue;
import io.argos.server.integrations.spi.snmp.SnmpVersion;
import io.argos.server.metricstore.api.MetricPoint;
import io.argos.server.metricstore.api.MetricSink;
import io.argos.server.ndm.NdmEntities;
import io.argos.server.ndm.NdmPrivacy;
import io.argos.server.ndm.credentials.CredentialService;
import io.argos.server.ndm.credentials.StoredCredential;
import io.argos.server.ndm.device.NdmDevice;
import io.argos.server.ndm.device.NdmDirectory;
import io.argos.server.ndm.inventory.InterfaceRecord;
import io.argos.server.ndm.items.HealthItem;
import io.argos.server.ndm.items.IfStateItem;
import io.argos.server.ndm.items.InterfacesItem;
import io.argos.server.ndm.items.InventoryItem;
import io.argos.server.ndm.items.Mib;
import io.argos.server.ndm.items.ReachabilityItem;
import io.argos.server.ndm.profile.BuiltinProfileFiles;
import io.argos.server.ndm.profile.ProfileCatalog;
import io.argos.server.ndm.profile.VendorTable;
import io.argos.server.storage.postgres.ndm.NdmDeviceRepository;
import io.argos.server.storage.postgres.ndm.NdmInventoryRepository;
import io.argos.server.storage.postgres.ndm.NdmSettingsRepository;
import io.argos.server.testing.snmp.recording.SyntheticRecordings;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import java.util.SortedMap;
import java.util.TreeMap;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.LongAdder;
import java.util.function.BiFunction;
import java.util.function.UnaryOperator;

/**
 * A polling runner over the fake transport of {@link SnmpRunnerTest} with stub repositories, for
 * the runner tests that use the production items (T-SV-304, T-SV-313, T-SV-321). Every device
 * answers from the same in-memory values; nothing goes on the network. With {@code remember} the
 * rig keeps what the runner writes (interfaces, events, metric points, selected profiles); without
 * it the sinks keep nothing (the memory test counts the heap).
 */
final class RunnerRig {

  private static final Oid IF_ENTRY = Oid.parse("1.3.6.1.2.1.2.2.1");
  private static final Oid IFX_ENTRY = Oid.parse("1.3.6.1.2.1.31.1.1.1");

  private static volatile ProfileCatalog catalog;
  private static volatile SyntheticRecordings recordings;

  final SnmpRunnerTest.MutableClock clock = new SnmpRunnerTest.MutableClock(SnmpRunnerTest.T0);
  final SnmpRunnerTest.FakeTransport transport = new SnmpRunnerTest.FakeTransport();
  final NdmDeviceRepository repo = stub(NdmDeviceRepository.class);
  final NdmInventoryRepository inventory = stub(NdmInventoryRepository.class);
  final Map<UUID, List<InterfaceRecord>> stored = new ConcurrentHashMap<>();
  final AtomicInteger interfaceWrites = new AtomicInteger();
  final AtomicInteger addressWrites = new AtomicInteger();
  final AtomicInteger hardwareWrites = new AtomicInteger();
  final List<NdmEvent> events = new CopyOnWriteArrayList<>();
  final List<MetricPoint> points = new CopyOnWriteArrayList<>();
  final List<String> profiles = new CopyOnWriteArrayList<>();
  final List<NdmDevice> devices = new ArrayList<>();
  final SnmpRunner runner;

  /** The built-in profiles (read once). */
  static ProfileCatalog catalog() {
    ProfileCatalog c = catalog;
    if (c == null) {
      c = BuiltinProfileFiles.catalog();
      catalog = c;
    }
    return c;
  }

  /** A mock that keeps no invocation history (the memory test counts the heap). */
  static <T> T stub(Class<T> type) {
    return mock(type, withSettings().stubOnly());
  }

  /**
   * A rig.
   *
   * @param count devices (192.0.2.1 and up)
   * @param workers the configured worker count
   * @param remember whether the stubs keep what the runner writes (the PG rows, events, points)
   * @param items the items over the rig's repositories
   */
  RunnerRig(
      int count,
      int workers,
      boolean remember,
      BiFunction<NdmDeviceRepository, NdmInventoryRepository, List<SnmpItem>> items) {
    this(count, workers, remember, items, UnaryOperator.identity());
  }

  /**
   * A rig whose device rows are changed by {@code device} (interface rules, for example).
   *
   * @param count devices (192.0.2.1 and up)
   * @param workers the configured worker count
   * @param remember whether the stubs keep what the runner writes (the PG rows, events, points)
   * @param items the items over the rig's repositories
   * @param device changes each device row
   */
  RunnerRig(
      int count,
      int workers,
      boolean remember,
      BiFunction<NdmDeviceRepository, NdmInventoryRepository, List<SnmpItem>> items,
      UnaryOperator<NdmDevice> device) {
    StoredCredential sc =
        new StoredCredential(
            UUID.randomUUID(),
            "c",
            SnmpVersion.V2C,
            true,
            false,
            "env",
            null,
            null,
            null,
            null,
            null,
            null,
            List.of(AddressRange.parse("192.0.2.0/24")),
            1,
            SnmpRunnerTest.T0,
            SnmpRunnerTest.T0);
    for (int i = 1; i <= count; i++) {
      devices.add(
          device.apply(
              SnmpRunnerTest.device(
                  UUID.nameUUIDFromBytes(("device-" + i).getBytes(StandardCharsets.UTF_8)),
                  "192.0.2." + i,
                  sc.id(),
                  Map.of(),
                  SnmpRunnerTest.T0)));
    }
    when(repo.list()).thenReturn(List.copyOf(devices));
    CredentialService creds = stub(CredentialService.class);
    when(creds.all()).thenReturn(List.of(sc));
    when(creds.candidates(any(), any(), any(), anyList()))
        .thenReturn(new CredentialService.Candidates(List.of(sc), false));
    when(creds.open(any()))
        .thenAnswer(
            inv ->
                new SnmpCredential(
                    sc.id(),
                    "c",
                    SnmpVersion.V2C,
                    true,
                    false,
                    sc.scope(),
                    SecretBytes.ofUtf8("community-" + UUID.randomUUID()),
                    null,
                    null,
                    null,
                    null,
                    null,
                    null,
                    1));
    when(inventory.interfaces(any(UUID.class)))
        .thenAnswer(inv -> stored.getOrDefault(inv.<UUID>getArgument(0), List.of()));
    doAnswer(
            inv -> {
              interfaceWrites.incrementAndGet();
              if (remember) {
                stored.put(
                    inv.getArgument(0), List.copyOf(inv.<List<InterfaceRecord>>getArgument(1)));
              }
              return null;
            })
        .when(inventory)
        .replaceInterfaces(any(), anyList(), any());
    doAnswer(
            inv -> {
              addressWrites.incrementAndGet();
              return null;
            })
        .when(inventory)
        .replaceAddresses(any(), any(), any());
    doAnswer(
            inv -> {
              hardwareWrites.incrementAndGet();
              return null;
            })
        .when(inventory)
        .replaceHardware(any(), anyList(), any());
    if (remember) {
      doAnswer(
              inv -> {
                String name = inv.getArgument(2);
                profiles.add(name == null ? "" : name);
                return null;
              })
          .when(repo)
          .updateInventory(any(), any(), any(), anyInt(), anyInt(), any());
    }
    transport.clock = clock;
    MetricSink metrics =
        batch -> {
          if (remember) {
            points.addAll(batch);
          }
          return new MetricSink.WriteResult(batch.size(), 0, 0);
        };
    NdmSink ndm =
        e -> {
          if (remember) {
            events.add(e);
          }
        };
    runner =
        new SnmpRunner(
            repo,
            creds,
            transport,
            items.apply(repo, inventory),
            RunnerRig::catalog,
            metrics,
            ndm,
            new NdmEntities(null),
            stub(NdmDirectory.class),
            clock,
            workers,
            false,
            new Random(1));
  }

  /** Loads {@code values} into the fake device (every device answers the same). */
  void load(SortedMap<Oid, SnmpValue> values) {
    values.forEach((oid, value) -> transport.data.put(oid.toString(), value));
  }

  /** Runs {@code seconds} of fake time in 5-second scheduling passes. */
  void run(int seconds) {
    for (int t = 0; t < seconds; t += 5) {
      clock.advance(Duration.ofSeconds(5));
      runner.tick();
    }
  }

  ItemHealth health(UUID device, String item) {
    return runner.health(device).stream()
        .filter(h -> h.item().equals(item))
        .findFirst()
        .orElseThrow();
  }

  /** The items of the production runner that poll SNMP (ping and topology keep no device state). */
  static List<SnmpItem> pollingItems(NdmDeviceRepository repo, NdmInventoryRepository inventory) {
    return pollingItems(repo, inventory, new NdmEntities(null));
  }

  /**
   * The polling items with {@code entities} as the inventory's entity publisher: reachability,
   * interface state, interfaces, health, inventory (in this order).
   */
  static List<SnmpItem> pollingItems(
      NdmDeviceRepository repo, NdmInventoryRepository inventory, NdmEntities entities) {
    NdmPrivacy privacy = new NdmPrivacy(stub(NdmSettingsRepository.class), Clock.systemUTC());
    return List.of(
        new ReachabilityItem(),
        new IfStateItem(inventory),
        new InterfacesItem(new LongAdder(), new LongAdder()),
        new HealthItem(),
        new InventoryItem(
            repo, inventory, entities, privacy, RunnerRig::catalog, VendorTable::empty, Set::of));
  }

  /**
   * The synthetic {@code cisco-ios} device at {@code step} (counters grow from step to step) with
   * its first port copied to {@code ports} up Ethernet ports with their own names as Cisco IOS
   * reports them (ifName {@code Gi1/0/n}, ifDescr {@code GigabitEthernet1/0/n}), aliases and MAC
   * addresses.
   */
  static SortedMap<Oid, SnmpValue> ports(int ports, int step) {
    SyntheticRecordings r = recordings;
    if (r == null) {
      r = new SyntheticRecordings(catalog());
      recordings = r;
    }
    SortedMap<Oid, SnmpValue> base =
        r.generate(
            "cisco-ios",
            SyntheticRecordings.DEFAULT_SEED,
            SyntheticRecordings.Scenario.STEADY,
            step);
    SortedMap<Oid, SnmpValue> out = new TreeMap<>();
    for (Map.Entry<Oid, SnmpValue> e : base.entrySet()) {
      Oid oid = e.getKey();
      Oid entry =
          oid.startsWith(IF_ENTRY) ? IF_ENTRY : oid.startsWith(IFX_ENTRY) ? IFX_ENTRY : null;
      if (entry == null) {
        out.put(oid, e.getValue());
        continue;
      }
      if (oid.size() != entry.size() + 2 || oid.last() != 1) {
        continue; // only the first port is copied
      }
      Oid column = oid.prefix(entry.size() + 1);
      for (int n = 1; n <= ports; n++) {
        out.put(column.append(n), portValue(column, n, e.getValue()));
      }
    }
    out.put(Mib.IF_NUMBER, SnmpValue.integer(ports));
    return out;
  }

  private static SnmpValue portValue(Oid column, int n, SnmpValue first) {
    if (column.equals(Mib.IF_DESCR)) {
      return SnmpValue.text("GigabitEthernet1/0/" + n);
    }
    if (column.equals(Mib.IF_NAME)) {
      return SnmpValue.text("Gi1/0/" + n);
    }
    if (column.equals(Mib.IF_ALIAS)) {
      return SnmpValue.text("access port " + n + " rack B");
    }
    if (column.equals(Mib.IF_PHYS_ADDRESS)) {
      return SnmpValue.octets(new byte[] {0x02, 0x00, 0x5e, 0x10, (byte) (n >> 8), (byte) n});
    }
    if (column.equals(Mib.IF_TYPE)) {
      return SnmpValue.integer(6);
    }
    if (column.equals(Mib.IF_ADMIN_STATUS) || column.equals(Mib.IF_OPER_STATUS)) {
      return SnmpValue.integer(1);
    }
    return first;
  }
}
